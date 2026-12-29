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
import androidx.activity.compose.setContent
import androidx.annotation.OptIn
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import com.streambox.app.notFocusedFirst
import com.streambox.app.remoteTextField
import com.streambox.app.remoteLongPress
import com.streambox.app.tvRing
import com.streambox.app.tvFocus
import com.streambox.app.ui.Pal
import com.streambox.app.ui.StreamboxTheme
import com.streambox.app.ui.TvAlerts
import com.streambox.app.ui.TvPairPrompt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

const val MAX_SCREENS = 4

/** What multiscreen is showing: 2 to 4 places, some maybe empty. [big] is the one drawn larger, if any. */
@Serializable
data class MultiSetup(val channels: List<Preset?> = listOf(null, null), val sound: Int = 0, val big: Int? = null)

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
}

@OptIn(UnstableApi::class)
class MultiController(private val ctx: Context, val pid: String, setup: MultiSetup) {
    private var nextKey = 0
    var screens by mutableStateOf(setup.channels.ifEmpty { listOf(null, null) }.take(MAX_SCREENS).map { Screen(nextKey++, it) })
        private set
    var sound by mutableIntStateOf(setup.sound.coerceIn(0, screens.lastIndex))
        private set
    var big by mutableStateOf(setup.big?.takeIf { it in screens.indices })
        private set
    private var running = false

    val setup get() = MultiSetup(screens.map { it.channel }, sound, big)
    private fun save() { if (screens.any { it.channel != null }) Repo.prefs.saveMulti(pid, setup) }

    /** Shows exactly these channels, keeping any that are already playing. */
    fun show(channels: List<Preset>) {
        val keep = screens.filter { s -> channels.any { it.id == s.channel?.id } }
        val heard = screens.getOrNull(sound)?.channel?.id
        screens.filter { it !in keep }.forEach { close(it) }
        screens = channels.map { ch -> keep.firstOrNull { it.channel?.id == ch.id } ?: Screen(nextKey++, ch) }
        big = null
        sound = channels.indexOfFirst { it.id == heard }.coerceAtLeast(0)
        screens.filter { it !in keep }.forEach { open(it) }
        applySound()
        save()
    }

    fun start() { running = true; screens.forEach { open(it) }; save() }
    fun stop() { running = false; screens.forEach { close(it) } }

    fun set(i: Int, ch: Preset) {
        val s = screens[i]
        close(s)
        s.channel = ch
        // Sound goes to the first channel you add
        if (screens.count { it.channel != null } == 1) sound = i
        open(s)
        save()
        Repo.prefs.addRecent(pid, RecentItem("live", ch.id, ch.name, ch.icon))
    }

    fun retry(i: Int) { close(screens[i]); open(screens[i]) }
    fun hear(i: Int) { sound = i; applySound(); save() }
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
        s.player?.release()
        s.player = null
        s.error = null
        s.buffering = false
        updateWatching()
    }

    private fun open(s: Screen) {
        val ch = s.channel ?: return
        val client = Repo.client(pid) ?: return
        if (!running) return
        // Four full-size buffers wouldn't fit in a streaming stick's memory.
        val load = DefaultLoadControl.Builder().setBufferDurationsMs(8_000, 20_000, 1_200, 2_500)
            .setTargetBufferBytes(16 * 1024 * 1024).setPrioritizeTimeOverSizeThresholds(false).build()
        val p = ExoPlayer.Builder(ctx, DefaultRenderersFactory(ctx).setEnableDecoderFallback(true))
            .setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(Repo.http).setUserAgent(USER_AGENT)))
            .setLoadControl(load).build()
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) { s.buffering = state == Player.STATE_BUFFERING; if (state == Player.STATE_READY) s.error = null }
            override fun onIsPlayingChanged(on: Boolean) = updateWatching()
            override fun onPlayerError(e: PlaybackException) {
                if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) { p.seekToDefaultPosition(); p.prepare(); return }
                s.buffering = false
                s.error = if (e.errorCode in 4001..4006) "This device can't show another picture at the same time. Remove a screen and try again." else playerProblem(e)
            }
        })
        val url = client.liveUrl(ch.id, Repo.prefs.liveFormat)
        p.setMediaItem(MediaItem.Builder().setUri(url).apply { if (url.contains(".m3u8")) setMimeType(MimeTypes.APPLICATION_M3U8) }.build())
        s.player = p
        s.buffering = true
        applySound()
        p.prepare()
        p.playWhenReady = true
    }

    /** Silent pictures don't load any sound, which is easier on the device than turning them down. */
    private fun applySound() = screens.forEachIndexed { i, s ->
        s.player?.let { it.trackSelectionParameters = it.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, i != sound).build() }
    }

    private fun updateWatching() { Watching.playing = screens.any { it.player?.isPlaying == true } }
}

@OptIn(UnstableApi::class)
class MultiActivity : ComponentActivity() {
    private lateinit var c: MultiController
    private val choosing = mutableStateOf(false)
    private var ticked: List<Preset> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pid = intent.getStringExtra("pid").orEmpty()
        if (Repo.client(pid) == null) { finish(); return }
        val asked = intent.getStringExtra("setup")?.takeIf { savedInstanceState == null }?.let { runCatching { Json.decodeFromString<MultiSetup>(it) }.getOrNull() }
        // Opened from a menu, or from one channel: choose what to show first.
        val choose = asked == null || asked.channels.any { it == null }
        ticked = (asked ?: Repo.prefs.multi(pid))?.channels.orEmpty().filterNotNull()
        choosing.value = choose && savedInstanceState == null
        c = MultiController(this, pid, if (choosing.value) MultiSetup() else asked ?: Repo.prefs.multi(pid) ?: MultiSetup())
        applyOrientation()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        setContent {
            StreamboxTheme {
                if (choosing.value) MultiPicker(c.pid, c.screens.mapNotNull { it.channel }.ifEmpty { ticked }, onCancel = {
                    choosing.value = false
                    if (c.screens.none { it.channel != null }) finish()
                }) { choosing.value = false; c.show(it) }
                MultiScreen(c, onChoose = { choosing.value = true }, onFull = { i ->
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

    @SuppressLint("SourceLockedOrientationActivity")
    private fun applyOrientation() {
        if (Tv.on) return
        val big = resources.configuration.smallestScreenWidthDp >= 600
        requestedOrientation = if (big) ActivityInfo.SCREEN_ORIENTATION_FULL_USER else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    override fun onConfigurationChanged(newConfig: Configuration) { super.onConfigurationChanged(newConfig); applyOrientation() }
    override fun onStart() { super.onStart(); if (::c.isInitialized) { c.start(); active = c } }
    override fun onDestroy() { super.onDestroy(); if (::c.isInitialized && active === c) active = null }
    override fun onStop() { super.onStop(); if (::c.isInitialized) c.stop() }
    /** Leaving with Back: let go of the streams now. Android may not get round to onStop for several seconds. */
    override fun onPause() { super.onPause(); if (isFinishing && ::c.isInitialized) c.stop() }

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

@OptIn(UnstableApi::class)
@Composable
private fun MultiScreen(c: MultiController, onChoose: () -> Unit, onFull: (Int) -> Unit, onSend: () -> Unit) {
    var menu by remember { mutableStateOf<Int?>(null) }
    var picking by remember { mutableStateOf<Int?>(null) }
    var poke by remember { mutableIntStateOf(0) }
    var names by remember { mutableStateOf(true) }
    LaunchedEffect(poke, c.screens.map { it.channel }) { names = true; delay(5000); names = false }
    val mem = rememberFocusMemory()

    val limit by produceState<Int?>(null, c.pid) {
        value = runCatching { Repo.client(c.pid)?.account()?.maxConnections?.toIntOrNull() }.getOrNull()?.takeIf { it > 0 }
    }
    val showing = c.screens.count { it.channel != null }

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val places = multiPlaces(c.screens.size, c.big, maxWidth.value, maxHeight.value)
        c.screens.forEachIndexed { i, s ->
            val r = places[i]
            key(s.key) {
                Tile(
                    s, heard = i == c.sound, names = names,
                    modifier = Modifier.offset(r.x.dp, r.y.dp).size(r.w.dp, r.h.dp)
                        .tvFocus(mem, "${s.key}", first = i == c.sound).remoteLongPress({ if (s.channel != null) menu = i else onChoose() }, menu = true),
                    onFocus = { poke++ },
                    onLong = { if (s.channel != null) menu = i else onChoose() },
                ) {
                    poke++
                    when {
                        s.channel == null -> onChoose()
                        s.error != null -> c.retry(i)
                        i != c.sound -> c.hear(i)
                        else -> menu = i
                    }
                }
            }
        }
        // Phones: a plain button, shown with the names
        if (names && !Tv.on && showing > 0) TextButton(onClick = onChoose, modifier = Modifier.align(Alignment.TopEnd).padding(12.dp).clip(RoundedCornerShape(50)).background(Color(0xCC1E1E1E))) {
            Icon(Icons.Filled.Add, null, tint = Color.White); Spacer(Modifier.width(6.dp)); Text("Choose channels", color = Color.White)
        }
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
            title = { Text(s.channel?.name ?: "Screen ${i + 1}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    if (i != c.sound) MenuRow("Listen to this one") { pick { c.hear(i) } }
                    MenuRow("Watch full screen", Modifier.tvFocus(rows, "full", first = true)) { pick { onFull(i) } }
                    MenuRow("Choose channels") { pick(onChoose) }
                    MenuRow("Swap just this channel") { pick { picking = i } }
                    if (c.big == i) MenuRow("Make all the same size") { pick { c.makeBig(null) } }
                    else MenuRow("Make this one bigger") { pick { c.makeBig(i) } }
                    MenuRow("Remove this screen", color = Pal.Red) { pick { c.remove(i) } }
                    val tv = TvRemote.tv
                    if (tv != null) MenuRow("Show all of these on ${tv.name}", color = Pal.Blue) { pick(onSend) }
                }
            },
            confirmButton = { TextButton(onClick = { menu = null }) { Text("Close") } },
        )
    }

    picking?.let { i ->
        ChannelPicker(c.pid, onDismiss = { picking = null }) { ch ->
            picking = null
            if (i <= c.screens.lastIndex) c.set(i, Preset(ch.id, ch.name, ch.icon))
        }
    }
}

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Tile(s: Screen, heard: Boolean, names: Boolean, modifier: Modifier, onFocus: () -> Unit, onLong: () -> Unit, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    LaunchedEffect(focused) { if (focused) onFocus() }
    val label = s.channel?.name ?: "Add a channel"
    Box(
        modifier.semantics { contentDescription = label + if (heard && s.channel != null) ", sound on" else "" }
            .combinedClickable(source, null, onLongClick = if (Tv.on) null else onLong, onClick = onClick).padding(1.dp),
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
                }
            },
            update = { it.player = p },
            onRelease = { it.player = null },
            modifier = Modifier.fillMaxSize(),
        )
        when {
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
            Text(label, color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (focused && Tv.on) Box(Modifier.matchParentSize().border(3.dp, Pal.Yellow))
        else if (heard && names && s.channel != null) Box(Modifier.matchParentSize().border(1.dp, Pal.Blue))
    }
}

/** Tick 2 to 4 channels in one list, then Watch. */
@Composable
private fun MultiPicker(pid: String, start: List<Preset>, onCancel: () -> Unit, onDone: (List<Preset>) -> Unit) {
    var ticked by remember { mutableStateOf(start.take(MAX_SCREENS)) }
    var query by remember { mutableStateOf("") }
    val mem = rememberFocusMemory()
    val all by produceState<List<com.streambox.app.data.LiveStream>?>(null, pid) {
        val favs = Repo.prefs.favorites(pid, "live")
        val mine = Repo.prefs.ownCategories(pid).flatMap { it.channels }.toSet()
        val first = start.map { it.id }.toSet()
        value = runCatching { Repo.client(pid)?.liveStreams() }.getOrNull().orEmpty()
            .sortedBy { if (it.id in first) 0 else if (it.id in favs) 1 else if (it.id in mine) 2 else 3 }
    }
    val shown = remember(all, query) { all.orEmpty().filter { ch -> query.trim().split(' ').all { ch.name.contains(it, ignoreCase = true) } }.take(300) }
    fun tick(p: Preset) { ticked = if (ticked.any { it.id == p.id }) ticked.filterNot { it.id == p.id } else if (ticked.size < MAX_SCREENS) ticked + p else ticked }

    androidx.compose.ui.window.Dialog(onDismissRequest = onCancel, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(color = Color(0xFF161616), shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth(0.94f).fillMaxHeight(0.94f)) {
            Row(Modifier.padding(16.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("Tick 2 to 4 channels", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    androidx.compose.foundation.text.BasicTextField(
                        query, { query = it }, singleLine = true, cursorBrush = androidx.compose.ui.graphics.SolidColor(Pal.Red),
                        textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 16.sp),
                        modifier = Modifier.padding(vertical = 8.dp).fillMaxWidth().notFocusedFirst().remoteTextField().clip(RoundedCornerShape(8.dp)).background(Color(0xFF2A2A2A)).padding(10.dp),
                        decorationBox = { inner -> Box { if (query.isEmpty()) Text("Search channels", color = Color(0xFF777777), fontSize = 16.sp); inner() } },
                    )
                    if (all == null) CircularProgressIndicator(color = Pal.Red, modifier = Modifier.padding(24.dp))
                    androidx.compose.foundation.lazy.LazyColumn {
                        items(shown.size, key = { shown[it].id }) { i ->
                            val ch = shown[i]
                            val n = ticked.indexOfFirst { it.id == ch.id }
                            Row(Modifier.tvFocus(mem, ch.id, first = i == 0).fillMaxWidth().clickable { tick(Preset(ch.id, ch.name, ch.icon)) }.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(26.dp).clip(RoundedCornerShape(50)).background(if (n >= 0) Pal.Red else Color(0xFF333333)), contentAlignment = Alignment.Center) {
                                    if (n >= 0) Text("${n + 1}", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                }
                                Spacer(Modifier.width(12.dp))
                                Text(ch.name, color = Color.White, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                                Text(ticked.getOrNull(i)?.name ?: "${i + 1}", color = Color.White, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, modifier = Modifier.padding(3.dp))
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
private fun MenuRow(text: String, modifier: Modifier = Modifier, color: Color = Color.White, onClick: () -> Unit) {
    Text(text, color = color, fontSize = 17.sp, modifier = modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 6.dp, vertical = 11.dp))
}
