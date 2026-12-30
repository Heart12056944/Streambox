package com.streambox.app.player

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.annotation.OptIn
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.streambox.app.Tv
import com.streambox.app.data.Preset
import com.streambox.app.data.RecentItem
import com.streambox.app.data.Repo
import com.streambox.app.data.USER_AGENT
import com.streambox.app.data.Watching
import com.streambox.app.rememberFocusMemory
import com.streambox.app.multiKeys
import com.streambox.app.data.fmtTime
import com.streambox.app.data.nowSec
import com.streambox.app.remoteLongPress
import com.streambox.app.tvRing
import com.streambox.app.tvFocus
import com.streambox.app.ui.Pal
import com.streambox.app.ui.StreamboxTheme
import com.streambox.app.ui.TvAlerts
import com.streambox.app.ui.TvPairPrompt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

const val MAX_SCREENS = 4

class Place(val x: Float, val y: Float, val w: Float, val h: Float)

/** Where each of [n] pictures goes in a [w] by [h] space. */
fun multiPlaces(n: Int, big: Int?, w: Float, h: Float): List<Place> {
    val wide = w >= h
    if (n <= 1) return listOf(Place(0f, 0f, w, h))
    if (big != null && big in 0 until n) {
        // One large picture, and the rest in a strip beside it (or underneath, when held upright).
        val main = if (wide) w * (if (n == 2) 0.7f else 0.75f) else h * 0.6f
        var k = 0
        return List(n) { i ->
            if (i == big) { if (wide) Place(0f, 0f, main, h) else Place(0f, 0f, w, main) }
            else {
                val at = k++
                if (wide) Place(main, h / (n - 1) * at, w - main, h / (n - 1)) else Place(w / (n - 1) * at, main, w / (n - 1), h - main)
            }
        }
    }
    return when (n) {
        2 -> List(2) { Place(0f, h / 2 * it, w, h / 2) }                       // one above the other
        3 -> List(3) { if (it == 0) Place(0f, 0f, w, h / 2) else Place(w / 2 * (it - 1), h / 2, w / 2, h / 2) } // one over two
        else -> List(n) { Place(w / 2 * (it % 2), h / 2 * (it / 2), w / 2, h / 2) } // quarters
    }
}

/** One picture and its own player. */
@OptIn(UnstableApi::class)
class Screen(val key: Int, channel: Preset?) {
    var channel by mutableStateOf(channel)
    var player by mutableStateOf<ExoPlayer?>(null)
    var error by mutableStateOf<String?>(null)
    var buffering by mutableStateOf(false)
    /** Not paused. */
    var playing by mutableStateOf(true)
    val calls = StreamCalls(Repo.http)
    /** For pausing and rewinding it at full size. */
    var live by mutableStateOf<LiveShift?>(null)
    /** What takes this place over later, soonest first. */
    var queue by mutableStateOf<List<NextShow>>(emptyList())
    val next get() = queue.minByOrNull { it.at }
    var since = 0L
    val used get() = channel != null || next != null
}

@OptIn(UnstableApi::class)
class MultiController(ctx: Context, val pid: String, setup: MultiSetup) {
    private val app = ctx.applicationContext
    private var nextKey = 0
    var screens by mutableStateOf(setup.channels.ifEmpty { listOf(null, null) }.take(MAX_SCREENS).map { Screen(nextKey++, it) })
        private set
    var sound by mutableIntStateOf(setup.sound.coerceIn(0, screens.lastIndex))
        private set
    var big by mutableStateOf(setup.big?.takeIf { it in screens.indices })
        private set
    private var running = false

    init { screens.forEachIndexed { i, s -> s.queue = setup.queue(i); s.since = setup.since.getOrElse(i) { 0L } } }

    val setup get() = MultiSetup(screens.map { it.channel }, sound, big, since = screens.map { it.since }).withQueues(screens.map { it.queue })
    private fun save() { if (screens.any { it.used }) Repo.prefs.saveMulti(pid, setup) }

    /** Changes to [to], keeping every channel that's already playing. */
    private fun become(to: MultiSetup) {
        val old = screens
        val heard = old.getOrNull(sound)
        val kept = to.channels.map { ch -> if (ch == null) null else old.firstOrNull { it.channel?.id == ch.id } }
        val spare = old.filter { it !in kept }.toMutableList()
        val fill = ArrayList<Screen>()
        val now = to.channels.mapIndexed { i, ch ->
            val s = kept[i] ?: (old.getOrNull(i)?.takeIf { it in spare } ?: Screen(nextKey++, null)).also { spare.remove(it); fill += it; if (it.channel != null) close(it); it.channel = ch }
            s.queue = to.queue(i)
            s.since = to.since.getOrElse(i) { 0L }
            s
        }
        spare.forEach { close(it) }
        screens = now
        sound = now.indexOf(heard).coerceAtLeast(0)
        if (now[sound].channel == null) sound = now.indexOfFirst { it.channel != null }.coerceAtLeast(0) // the first one you add gets the sound
        big = to.big?.takeIf { it in now.indices }
        fill.forEach { open(it) }
        applySound()
        save()
    }

    /** Shows exactly these, keeping any that are already playing. */
    fun show(picks: List<Pick>) {
        val at = System.currentTimeMillis()
        val was = picks.map { p -> if (p.show == null) screens.firstOrNull { it.channel?.id == p.ch.id } else screens.firstOrNull { it.next == p.show } }
        become(MultiSetup(
            picks.map { if (it.show == null) it.ch else null }, sound, null, since = was.map { it?.since ?: at },
        ).withQueues(picks.mapIndexed { i, p -> was[i]?.queue ?: listOfNotNull(p.show) }))
    }

    /** Puts [ch] in place [i] now, or queues [show] there. */
    fun put(i: Int, ch: Preset, show: NextShow?) {
        become(setup.put(i, ch, show))
        if (show == null) Repo.prefs.addRecent(pid, RecentItem("live", ch.id, ch.name, ch.icon))
    }

    fun unqueue(i: Int, show: NextShow) {
        val s = screens.getOrNull(i) ?: return
        s.queue -= show
        if (!s.used && screens.size > 2) remove(i) else save()
    }

    /** Switches any place whose programme has started. */
    fun due() { val now = nowSec(); if (screens.any { s -> s.queue.any { it.at <= now } }) become(setup.due(now)) }
    fun hold(i: Int, show: NextShow) = become(setup.hold(i, show))
    fun take(i: Int, show: NextShow) {
        become(setup.take(i, show))
        Repo.prefs.addRecent(pid, RecentItem("live", show.channel.id, show.channel.name, show.channel.icon))
    }

    fun start() { running = true; screens.forEach { open(it) }; save() }
    fun stop() { running = false; screens.forEach { close(it) } }

    fun set(i: Int, ch: Preset) = put(i, ch, null)

    fun retry(i: Int) { close(screens[i]); open(screens[i]) }
    fun hear(i: Int) { sound = i; applySound(); save() }
    /** Two pictures trade places, each with its queue. The sound stays with the picture you're hearing. */
    fun swap(a: Int, b: Int) {
        if (a == b || a !in screens.indices || b !in screens.indices) return
        val heard = screens[sound]
        screens = screens.toMutableList().also { it[a] = screens[b]; it[b] = screens[a] }
        sound = screens.indexOf(heard)
        applySound()
        save()
    }

    /** The picture you're hearing trades places with the next one. */
    fun swapNext() = swap(sound, (sound + 1) % screens.size)

    fun makeBig(i: Int?) { big = i; save() }

    fun remove(i: Int) {
        close(screens[i])
        val heard = screens[sound]
        val large = big?.let { screens[it] }
        val left = screens.filterIndexed { k, _ -> k != i }
        screens = if (left.size < 2) left + Screen(nextKey++, null) else left
        sound = screens.indexOf(heard).takeIf { it >= 0 } ?: screens.indexOfFirst { it.channel != null }.coerceAtLeast(0)
        big = large?.let { screens.indexOf(it) }?.takeIf { it >= 0 }
        applySound()
        save()
    }

    private fun close(s: Screen) {
        s.live?.close()
        s.live = null
        s.player?.release()
        s.calls.hangUp()
        s.player = null
        s.error = null
        s.buffering = false
        updateWatching()
    }

    private fun open(s: Screen) {
        val ch = s.channel ?: return
        val client = Repo.client(pid) ?: return
        if (!running || s.player != null) return
        // Four full-size buffers wouldn't fit in a streaming stick's memory.
        val load = DefaultLoadControl.Builder().setBufferDurationsMs(8_000, 20_000, 1_200, 2_500)
            .setTargetBufferBytes(16 * 1024 * 1024).setPrioritizeTimeOverSizeThresholds(false).build()
        val p = ExoPlayer.Builder(app, DefaultRenderersFactory(app).setEnableDecoderFallback(true))
            .setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(s.calls).setUserAgent(USER_AGENT)))
            .setLoadControl(load).build()
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) { s.buffering = state == Player.STATE_BUFFERING; if (state == Player.STATE_READY) s.error = null }
            override fun onIsPlayingChanged(on: Boolean) = updateWatching()
            override fun onPlayWhenReadyChanged(on: Boolean, reason: Int) { s.playing = on }
            override fun onPlayerError(e: PlaybackException) {
                if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) { p.seekToDefaultPosition(); p.prepare(); return }
                s.buffering = false
                s.error = if (e.errorCode in 4001..4006) "This device can't show another picture at the same time. Remove a screen and try again." else playerProblem(e)
            }
        })
        val url = client.liveUrl(ch.id, Repo.prefs.liveFormat)
        s.player = p
        s.buffering = true
        s.playing = true
        applySound()
        s.live = LiveShift(p, onFail = { code -> s.buffering = false; s.error = code?.let { httpProblem(it) } ?: NO_CONNECTION; updateWatching() }, onDirect = { u ->
            p.setMediaItem(MediaItem.Builder().setUri(u).apply { if (u.contains(".m3u8")) setMimeType(MimeTypes.APPLICATION_M3U8) }.build())
            p.prepare()
            p.playWhenReady = true
        }).also { it.play(url, disk = !Tv.on || full == s.key, share = MAX_SCREENS) } // four channels at once would wear out a stick's storage
    }

    /** Silent pictures don't load any sound, which is easier on the device than turning them down. */
    private fun applySound() = screens.forEachIndexed { i, s ->
        s.player?.let { it.trackSelectionParameters = it.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, i != sound).build() }
    }

    /** The [Screen.key] of the picture filling the screen, if any. The others go on playing out of sight. */
    var full by mutableStateOf<Int?>(null)
    val fullAt get() = screens.indexOfFirst { it.key == full && it.channel != null }
    fun fill(i: Int?) {
        full = i?.let { screens.getOrNull(it)?.takeIf { s -> s.channel != null }?.key }
        if (full != null) hear(i!!)
        if (Tv.on) screens.forEach { it.live?.toDisk(it.key == full) } // from here on there's more to rewind to
    }

    private var mine = false // so closing doesn't speak for whatever started playing after this
    private fun updateWatching() {
        val on = screens.any { it.player?.isPlaying == true || it.live?.on == true }
        if (on || mine) Watching.playing = on
        mine = on
    }
}

@OptIn(UnstableApi::class)
class MultiActivity : ComponentActivity() {
    private lateinit var c: MultiController
    private val choosing = mutableStateOf(false)
    private var ticked: List<Pick> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pid = intent.getStringExtra("pid").orEmpty()
        if (Repo.client(pid) == null) { finish(); return }
        val asked = intent.getStringExtra("setup")?.takeIf { savedInstanceState == null }?.let { runCatching { Json.decodeFromString<MultiSetup>(it) }.getOrNull() }
        // Opened from a menu, or from one channel: choose what to show first.
        val saved = Repo.prefs.multi(pid)?.due()
        val going = if (asked == null && Mini.multi?.pid == pid) Mini.takeMulti() else null // full size again
        val choose = going == null && if (asked == null) saved?.fresh != true else asked.channels.indices.any { !asked.used(it) }
        val on = Mini.single?.takeIf { it.isLive && it.pid == pid }?.current
        ticked = if (asked == null && on != null) listOf(Pick(Preset(on.id, on.name, on.icon))) else (asked ?: saved)?.picks().orEmpty()
        choosing.value = choose && savedInstanceState == null
        if (going == null && !choosing.value) Mini.stop() // its connections are needed
        c = going ?: MultiController(this, pid, if (choosing.value) MultiSetup() else asked ?: saved ?: MultiSetup())
        applyOrientation()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        onBackPressedDispatcher.addCallback(this) { leave() }
        setContent {
            StreamboxTheme {
                if (choosing.value) MultiPicker(c.pid, c.setup.picks().ifEmpty { ticked }, onCancel = {
                    choosing.value = false
                    if (c.screens.none { it.used }) finish()
                }) { choosing.value = false; Mini.stop(); c.show(it) }
                MultiScreen(c, onChoose = { choosing.value = true }, onKill = { finish(); Mini.hangUp() }, onFull = { i ->
                    val client = Repo.client(c.pid)
                    val list = c.screens.mapNotNull { it.channel }
                    c.stop() // let go of these first, or the provider may refuse one more
                    if (client != null) play(c.pid, list.map { PlayItem("live", it.id, it.name, it.icon, client.liveUrl(it.id, Repo.prefs.liveFormat), favType = "live") },
                        list.indexOf(c.screens[i].channel))
                }, onSend = {
                    lifecycleScope.launch {
                        try { TvRemote.multi(c.pid, c.setup); finish() } catch (e: java.io.IOException) {
                            Toast.makeText(this@MultiActivity, if (e is TvRefused) e.message else "Couldn't reach the TV", Toast.LENGTH_LONG).show()
                        }
                    }
                })
                TvAlerts()
                TvPairPrompt()
            }
        }
    }

    private var kept = false // playing on in the small window

    /** Back: leaves the pictures playing in the small window. */
    private fun leave() {
        if (isFinishing) return
        if (keepsPlaying(this) && c.screens.any { it.channel != null }) { kept = true; Mini.put(c) }
        finish()
    }

    @SuppressLint("SourceLockedOrientationActivity")
    private fun applyOrientation() {
        if (Tv.on) return
        val big = resources.configuration.smallestScreenWidthDp >= 600
        requestedOrientation = if (big) ActivityInfo.SCREEN_ORIENTATION_FULL_USER else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    override fun onConfigurationChanged(newConfig: Configuration) { super.onConfigurationChanged(newConfig); applyOrientation() }
    override fun onStart() { super.onStart(); if (::c.isInitialized) { c.start(); active = c } }
    override fun onDestroy() { super.onDestroy(); if (::c.isInitialized && active === c) active = null }
    override fun onStop() { super.onStop(); if (::c.isInitialized && !kept) c.stop() }
    /** Leaving with Back: let go of the streams now. Android may not get round to onStop for several seconds. */
    override fun onPause() { super.onPause(); if (isFinishing && !kept && ::c.isInitialized) c.stop() }

    companion object {
        /** What's on screen now. */
        var active: MultiController? = null
            private set

        /** [setup] null means whatever was showing last time. */
        fun open(from: Activity, pid: String, setup: MultiSetup? = null) {
            from.startActivity(Intent(from, MultiActivity::class.java).putExtra("pid", pid).apply { if (setup != null) putExtra("setup", Json.encodeToString(setup)) })
        }
    }
}

/** What's in each place, as ticks for the picker. */
private fun MultiSetup.picks(): List<Pick> = channels.indices.mapNotNull { i -> channels[i]?.let { Pick(it) } ?: next.getOrNull(i)?.let { Pick(it.channel, it) } }

@OptIn(UnstableApi::class)
@Composable
private fun MultiScreen(c: MultiController, onChoose: () -> Unit, onKill: () -> Unit, onFull: (Int) -> Unit, onSend: () -> Unit) {
    var menu by remember { mutableStateOf<Int?>(null) }
    var picking by remember { mutableStateOf<Int?>(null) }
    var queue by remember { mutableStateOf<Int?>(null) }
    var queueing by remember { mutableStateOf<Int?>(null) }
    var poke by remember { mutableIntStateOf(0) }
    var names by remember { mutableStateOf(true) }
    var guide by remember { mutableStateOf(false) }
    var target by remember { mutableIntStateOf(c.sound) } // the place the guide changes
    val back = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    var second by remember { mutableStateOf<Pair<Int, Job>?>(null) } // the remote: a second OK soon after the first
    val now = rememberQueueClock(c)
    var swap by remember { mutableStateOf<Int?>(null) } // the picture waiting to trade places, by its key
    fun startSwap(i: Int) { if (c.screens.size == 2) c.swap(0, 1) else { c.fill(null); swap = c.screens.getOrNull(i)?.key } }
    LaunchedEffect(guide) { if (!guide && Tv.on) { withFrameNanos { }; runCatching { back.requestFocus() } } }
    LaunchedEffect(poke, c.screens.map { it.channel }) { names = true; delay(5000); names = false }
    val mem = rememberFocusMemory()
    fun fill(i: Int?) { if (i != null) { guide = false; target = i }; c.fill(i); poke++ }
    BackHandler(c.fullAt >= 0) { fill(null) }
    BackHandler(swap != null) { swap = null }

    val limit by produceState<Int?>(null, c.pid) {
        value = runCatching { Repo.client(c.pid)?.account()?.maxConnections?.toIntOrNull() }.getOrNull()?.takeIf { it > 0 }
    }
    val showing = c.screens.count { it.channel != null }

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val n = c.screens.size
        val at = target.coerceIn(c.screens.indices)
        // With the guide open the pictures go side by side above it, which is the largest they can be in that space.
        val wide = maxWidth >= maxHeight
        val short = maxHeight < 480.dp // a phone on its side
        val top = if (!guide) maxHeight else if (wide) minOf(maxWidth / n * (9f / 16f), maxHeight * if (short) 0.36f else 0.5f) else maxHeight * 0.42f
        val places = if (guide && wide) List(n) { Place(maxWidth.value / n * it, 0f, maxWidth.value / n, top.value) } else multiPlaces(n, c.big, maxWidth.value, top.value)
        val full = c.fullAt
        c.screens.forEachIndexed { i, s ->
            // Out of sight means off to the side: taking a picture away altogether would stop its video
            val r = if (full < 0) places[i] else if (i == full) Place(0f, 0f, maxWidth.value, maxHeight.value) else places[i].let { Place(it.x + maxWidth.value * 2, it.y, it.w, it.h) }
            key(s.key) {
                Tile(
                    s, heard = i == c.sound, names = (names || guide) && !(i == full && s.live?.on == true), chosen = guide && i == at || swap == s.key, full = i == full,
                    modifier = Modifier.offset(r.x.dp, r.y.dp).size(r.w.dp, r.h.dp)
                        .focusProperties { canFocus = full < 0 || i == full }
                        .then(if (i == at) Modifier.focusRequester(back) else Modifier)
                        .tvFocus(mem, "${s.key}", first = i == c.sound)
                        .onPreviewKeyEvent { e -> // at full size the remote's buttons are for the channel; otherwise ⏩ and ⏪ open the guide
                            val k = e.nativeKeyEvent; val l = s.live
                            val ours = Tv.on && i == full && l?.on == true && k.keyCode in setOf(android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, android.view.KeyEvent.KEYCODE_MEDIA_REWIND, android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
                            if (ours && k.action == android.view.KeyEvent.ACTION_DOWN) {
                                when (k.keyCode) {
                                    android.view.KeyEvent.KEYCODE_MEDIA_REWIND -> l!!.nudge(-skipFor(k.repeatCount))
                                    android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> l!!.nudge(skipFor(k.repeatCount))
                                    else -> if (k.repeatCount == 0) l!!.toggle()
                                }
                                poke++
                            }
                            ours
                        }
                        .multiKeys { fill(null); target = i; guide = true }
                        // Always here, whatever it does: adding or taking away a modifier would lose the remote's place
                        .onPreviewKeyEvent { e ->
                            val lowest = Tv.on && !guide && full < 0 && swap == null && r.y + r.h >= maxHeight.value - 1f // nothing further down but the guide
                            if (!lowest || e.nativeKeyEvent.keyCode != android.view.KeyEvent.KEYCODE_DPAD_DOWN) false
                            else { if (e.nativeKeyEvent.action == android.view.KeyEvent.ACTION_DOWN) { target = i; guide = true }; true }
                        }
                        .remoteLongPress({ if (s.used) menu = i else onChoose() }, menu = true),
                    onFocus = { poke++; target = i },
                    onLong = { if (s.used) menu = i else onChoose() },
                    onDouble = if (s.channel == null) null else ({ fill(if (i == full) null else i) }),
                ) {
                    swap?.let { k -> swap = null; c.swap(c.screens.indexOfFirst { it.key == k }, i); poke++; return@Tile }
                    val seen = names
                    poke++
                    target = i
                    val again = second?.takeIf { it.first == s.key && it.second.isActive }
                    second?.second?.cancel()
                    when {
                        again != null && s.channel != null -> fill(if (i == full) null else i)
                        Tv.on && s.channel != null && s.error == null -> { // the menu waits a moment, in case OK is pressed twice
                            val heard = i == c.sound
                            if (!heard) c.hear(i)
                            second = s.key to scope.launch { delay(400); if (heard) menu = i }
                        }
                        i == full && !seen -> {} // the first tap only brings back the name and button
                        s.channel == null -> if (guide) {} else if (s.used) menu = i else onChoose()
                        s.error != null -> c.retry(i)
                        i != c.sound -> c.hear(i)
                        else -> menu = i
                    }
                }
            }
        }
        // Phones: a plain button, shown with the names
        if (names && !Tv.on && full >= 0) Row(Modifier.align(Alignment.TopEnd).padding(12.dp)) {
            TextButton(onClick = { fill(null) }, modifier = Modifier.clip(RoundedCornerShape(50)).background(Color(0xCC1E1E1E))) { Text("All pictures", color = Color.White) }
            Spacer(Modifier.width(8.dp))
            StopPill(onKill)
        } else if (names && !Tv.on && !guide && c.screens.any { it.used }) Row(Modifier.align(Alignment.TopEnd).padding(12.dp)) {
            val pill = Modifier.clip(RoundedCornerShape(50)).background(Color(0xCC1E1E1E))
            TextButton(onClick = { guide = true }, modifier = pill) { Text("Guide", color = Color.White) }
            Spacer(Modifier.width(8.dp))
            IconButton(onClick = { startSwap(at) }, modifier = pill) { Icon(Icons.Filled.SwapHoriz, "Swap pictures", tint = Color.White) }
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = onChoose, modifier = pill) { Icon(Icons.Filled.Add, null, tint = Color.White); Spacer(Modifier.width(6.dp)); Text("Choose channels", color = Color.White) }
            Spacer(Modifier.width(8.dp))
            StopPill(onKill)
        }
        if (swap != null) Text("Choose the picture to swap it with", color = Color.White, fontSize = 16.sp, modifier = Modifier.align(Alignment.Center).clip(RoundedCornerShape(10.dp)).background(Color(0xE61E1E1E)).padding(horizontal = 18.dp, vertical = 10.dp))
        // A full-size channel can be paused and rewound
        val shown = c.screens.getOrNull(full)
        val shift = shown?.live?.takeIf { it.on }
        if (shift != null && (names || !shown.playing || shift.target != null)) Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
            Text(shown.channel?.name.orEmpty(), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.fillMaxWidth().background(Color(0x99000000)).padding(start = 16.dp, top = 8.dp))
            LiveRow(shift, now) { poke++ }
            if (!Tv.on) Row(Modifier.fillMaxWidth().background(Color(0x99000000)), horizontalArrangement = Arrangement.Center) {
                IconButton(onClick = { shift.nudge(-10_000); poke++ }) { Icon(Icons.Filled.Replay10, "Back 10 seconds", tint = Color.White) }
                IconButton(onClick = { shift.toggle(); poke++ }) { Icon(if (shown.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (shown.playing) "Pause" else "Play", tint = Color.White) }
                IconButton(onClick = { shift.nudge(10_000); poke++ }) { Icon(Icons.Filled.Forward10, "Forward 10 seconds", tint = Color.White) }
            }
        }
        if (guide) MultiGuide(c, at, short, Modifier.offset(y = top).size(maxWidth, maxHeight - top)) { guide = false }
        val max = limit
        if (max != null && showing > max) {
            var show by remember(showing) { mutableStateOf(true) }
            LaunchedEffect(showing) { delay(12_000); show = false }
            if (show) Text(
                if (max == 1) "Your provider allows 1 connection at a time, so only one picture may play."
                else "Your provider allows $max connections at a time, so only $max pictures may play.",
                color = Color.White, fontSize = 15.sp, textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.TopCenter).padding(16.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xE6402010)).padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }

    menu?.let { i ->
        val s = c.screens.getOrNull(i) ?: return@let
        val rows = rememberFocusMemory()
        fun pick(f: () -> Unit) { menu = null; f() }
        AlertDialog(
            onDismissRequest = { menu = null },
            title = { Text(s.channel?.name ?: s.next?.title ?: "Screen ${i + 1}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    s.next?.let { x -> Text("Next, at ${fmtTime(x.at)}: ${x.title} on ${x.channel.name}", color = Pal.Blue, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 6.dp)) }
                    if (i != c.sound && s.channel != null) MenuRow("Listen to this one") { pick { c.hear(i) } }
                    if (s.channel != null) MenuRow(if (i == c.fullAt) "Back to all pictures" else "Watch full screen", Modifier.tvFocus(rows, "full", first = true)) { pick { fill(if (i == c.fullAt) null else i) } }
                    if (s.channel != null) MenuRow("Open in the normal player") { pick { onFull(i) } }
                    MenuRow("TV guide", Modifier.tvFocus(rows, "guide", first = s.channel == null)) { pick { fill(null); target = i; guide = true } }
                    s.queue.lastOrNull { it.start <= now && it.end > now }?.let { x -> MenuRow("Switch to ${x.title}") { pick { c.take(i, x) } } } // put off earlier
                    MenuRow(if (s.queue.isEmpty()) "Queue a program for this place" else "Queue (${s.queue.size})") { pick { if (s.queue.isEmpty()) queueing = i else queue = i } }
                    MenuRow("Choose channels") { pick(onChoose) }
                    MenuRow("Change just this channel") { pick { picking = i } }
                    if (c.screens.size > 1) MenuRow("Swap places with another picture") { pick { startSwap(i) } }
                    if (c.big == i) MenuRow("Make all the same size") { pick { c.makeBig(null) } }
                    else MenuRow("Make this one bigger") { pick { c.makeBig(i) } }
                    MenuRow("Remove this screen", color = Pal.Red) { pick { c.remove(i) } }
                    MenuRow("Stop all and disconnect", color = Pal.Red) { pick(onKill) }
                    val tv = TvRemote.tv
                    if (tv != null) MenuRow("Show all of these on ${tv.name}", color = Pal.Blue) { pick(onSend) }
                }
            },
            confirmButton = { TextButton(onClick = { menu = null }) { Text("Close") } },
        )
    }

    queue?.let { i -> QueueDialog(c, i, onAdd = { queue = null; queueing = i }) { queue = null } }
    queueing?.let { i ->
        ChannelPicker(c.pid, onDismiss = { queueing = null }, queue = true, onShow = { h ->
            queueing = null
            laterShow(h.channel, h.entry())?.let { if (i <= c.screens.lastIndex) { c.put(i, h.channel.preset(), it); queue = i } }
        }) { }
    }
    picking?.let { i ->
        ChannelPicker(c.pid, onDismiss = { picking = null }, onShow = { h ->
            picking = null
            if (i <= c.screens.lastIndex) c.put(i, h.channel.preset(), laterShow(h.channel, h.entry()))
        }) { ch ->
            picking = null
            if (i <= c.screens.lastIndex) c.set(i, Preset(ch.id, ch.name, ch.icon))
        }
    }
}

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Tile(s: Screen, heard: Boolean, names: Boolean, chosen: Boolean, full: Boolean, modifier: Modifier, onFocus: () -> Unit, onLong: () -> Unit, onDouble: (() -> Unit)?, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    LaunchedEffect(focused) { if (focused) onFocus() }
    val label = s.channel?.name ?: "Add a channel"
    Box(
        modifier.semantics { contentDescription = label + if (heard && s.channel != null) ", sound on" else "" }
            .combinedClickable(source, null, onLongClick = if (Tv.on) null else onLong, onDoubleClick = if (Tv.on) null else onDouble, onClick = onClick).padding(1.dp),
        contentAlignment = Alignment.Center,
    ) {
        val p = s.player
        if (p != null) AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    isFocusable = false
                    descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    setShutterBackgroundColor(android.graphics.Color.BLACK)
                    setKeepContentOnPlayerReset(true)
                }
            },
            update = { it.player = p },
            onRelease = { it.player = null },
            modifier = Modifier.fillMaxSize(),
        )
        when {
            s.channel == null && s.next != null -> Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(s.next!!.title, color = Color.White, fontSize = 16.sp, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("Starts at ${fmtTime(s.next!!.start)} · ${s.next!!.channel.name}", color = Pal.Blue, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            s.channel == null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Filled.Add, null, tint = Color(0xFF888888), modifier = Modifier.size(44.dp))
                Text("Add a channel", color = Pal.Muted, fontSize = 16.sp)
            }
            s.error != null -> Column(Modifier.background(Color(0xCC000000)).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(s.channel?.name.orEmpty(), color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(s.error.orEmpty(), color = Pal.Muted, fontSize = 13.sp, textAlign = TextAlign.Center, maxLines = 5, overflow = TextOverflow.Ellipsis)
                Text(if (Tv.on) "Press OK to try again" else "Tap to try again", color = Pal.Blue, fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
            }
            s.buffering -> CircularProgressIndicator(color = Pal.Red)
        }
        if (s.channel != null && s.error == null && names) Row(
            Modifier.align(Alignment.BottomStart).padding(8.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xB3000000)).padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (heard) { Icon(Icons.AutoMirrored.Filled.VolumeUp, null, tint = Pal.Blue, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)) }
            Text(label + (s.next?.let { " · next ${fmtTime(it.at)} ${it.title}" + if (s.queue.size > 1) " +${s.queue.size - 1}" else "" } ?: ""), color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (full) {} else if (chosen || focused && Tv.on) Box(Modifier.matchParentSize().border(3.dp, Pal.Yellow))
        else if (heard && names && s.channel != null) Box(Modifier.matchParentSize().border(1.dp, Pal.Blue))
    }
}

/** Tick 2 to 4 channels in one list, then Watch. */
@Composable
private fun MultiPicker(pid: String, start: List<Pick>, onCancel: () -> Unit, onDone: (List<Pick>) -> Unit) {
    var ticked by remember { mutableStateOf(start.take(MAX_SCREENS)) }
    var query by remember { mutableStateOf("") }
    var programs by remember { mutableStateOf(false) }
    val mem = rememberFocusMemory()
    val all by produceState<List<com.streambox.app.data.LiveStream>?>(null, pid) {
        val favs = Repo.prefs.favorites(pid, "live")
        val mine = Repo.prefs.ownCategories(pid).flatMap { it.channels }.toSet()
        val first = start.map { it.ch.id }.toSet()
        value = runCatching { Repo.client(pid)?.liveStreams() }.getOrNull().orEmpty()
            .sortedBy { if (it.id in first) 0 else if (it.id in favs) 1 else if (it.id in mine) 2 else 3 }
    }
    val shown = remember(all, query) { all.orEmpty().filter { ch -> query.trim().split(' ').all { ch.name.contains(it, ignoreCase = true) } }.take(300) }
    val hits = if (programs) rememberShowHits(pid, all, query) else null
    fun tick(p: Pick) { ticked = if (ticked.any { it.key == p.key }) ticked.filterNot { it.key == p.key } else if (ticked.size < MAX_SCREENS) ticked + p else ticked }

    androidx.compose.ui.window.Dialog(onDismissRequest = onCancel, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(color = Color(0xFF161616), shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth(0.94f).fillMaxHeight(0.94f)) {
            Row(Modifier.padding(16.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(if (programs) "Tick 2 to 4 programs or channels" else "Tick 2 to 4 channels", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    SearchTabs(programs) { programs = it }
                    PickerField(query, programs) { query = it }
                    if (all == null) CircularProgressIndicator(color = Pal.Red, modifier = Modifier.padding(24.dp))
                    else if (programs && hits.isNullOrEmpty()) NoShows(query, hits == null)
                    val list: List<Triple<Pick, com.streambox.app.ui.ShowHit?, String>> = if (programs) hits.orEmpty().map { Triple(Pick(it.channel.preset(), laterShow(it.channel, it.entry())), it, "p${it.channel.id}|${it.start}") }
                        else shown.map { Triple(Pick(it.preset()), null, it.id) }
                    androidx.compose.foundation.lazy.LazyColumn {
                        items(list.size, key = { list[it].third }) { i ->
                            val (p, h, key) = list[i]
                            val n = ticked.indexOfFirst { it.key == p.key }
                            Row(Modifier.tvFocus(mem, key, first = i == 0).fillMaxWidth().clickable { tick(p) }.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(26.dp).clip(RoundedCornerShape(50)).background(if (n >= 0) Pal.Red else Color(0xFF333333)), contentAlignment = Alignment.Center) {
                                    if (n >= 0) Text("${n + 1}", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                }
                                Spacer(Modifier.width(12.dp))
                                if (h != null) ShowLine(h) else Text(p.ch.name, color = Color.White, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                Spacer(Modifier.width(16.dp))
                Column(Modifier.width(210.dp).fillMaxHeight()) {
                    // How they'll be laid out
                    BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp)).background(Color.Black)) {
                        multiPlaces(ticked.size.coerceAtLeast(2), null, maxWidth.value, maxHeight.value).forEachIndexed { i, r ->
                            Box(Modifier.offset(r.x.dp, r.y.dp).size(r.w.dp, r.h.dp).padding(1.dp).background(if (i < ticked.size) Color(0xFF3A1518) else Color(0xFF222222)), contentAlignment = Alignment.Center) {
                                Text(ticked.getOrNull(i)?.label ?: "${i + 1}", color = Color.White, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, modifier = Modifier.padding(3.dp))
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Button(enabled = ticked.size >= 2, onClick = { onDone(ticked) }, colors = ButtonDefaults.buttonColors(containerColor = Pal.Red), modifier = Modifier.fillMaxWidth().tvRing()) {
                        Text(if (ticked.size >= 2) "Watch ${ticked.size}" else "Watch", fontSize = 16.sp)
                    }
                    TextButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
                    if (Tv.on) Text("OK ticks a channel. Press Right to get here.", color = Pal.Muted, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun StopPill(onKill: () -> Unit) = IconButton(onClick = onKill, modifier = Modifier.clip(RoundedCornerShape(50)).background(Color(0xCC1E1E1E))) {
    Icon(Icons.Filled.PowerSettingsNew, "Stop and disconnect", tint = Pal.Red)
}

@Composable
private fun MenuRow(text: String, modifier: Modifier = Modifier, color: Color = Color.White, onClick: () -> Unit) {
    Text(text, color = color, fontSize = 17.sp, modifier = modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 6.dp, vertical = 11.dp))
}
