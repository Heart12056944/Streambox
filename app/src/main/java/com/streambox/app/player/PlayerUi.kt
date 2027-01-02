@file:kotlin.OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.streambox.app.player

import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.streambox.app.Tv
import com.streambox.app.data.EpgEntry
import com.streambox.app.rememberFocusMemory
import com.streambox.app.tvFocus
import com.streambox.app.tvReadable
import com.streambox.app.tvRing
import com.streambox.app.data.ProgressItem
import com.streambox.app.data.RecentItem
import com.streambox.app.data.Repo
import com.streambox.app.data.WatchState
import com.streambox.app.data.Watching
import com.streambox.app.data.watchState
import com.streambox.app.data.fmtTime
import com.streambox.app.data.nowSec
import com.streambox.app.ui.NetImage
import com.streambox.app.ui.Pal
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import java.util.Locale

/** Holds the player (on the phone, or the TV when casting) and the bits of its state the UI reads. */
@OptIn(UnstableApi::class)
class PlayerController(
    val player: ExoPlayer,
    private val calls: StreamCalls,
    var onPlayingChanged: () -> Unit,
    var onSleep: () -> Unit,
) : CastManager.Listener {
    private val scope = MainScope() // outlives the screen that opened it, for the small window
    var pid by mutableStateOf("")
    var items by mutableStateOf(emptyList<PlayItem>())
    var index by mutableIntStateOf(0)
    var isPlaying by mutableStateOf(false)
    var buffering by mutableStateOf(true)
    var error by mutableStateOf<String?>(null)
    var tracks by mutableStateOf(Tracks.EMPTY)
    /** Short message over the video, such as "Resumed at 42:10". */
    var notice by mutableStateOf<String?>(null)
    /** The live channel you were on before this one. */
    var lastChannel by mutableStateOf<PlayItem?>(null)
        private set

    // ---------- On-screen controls ----------

    /** The controls (or, on a TV, the channel banner) are showing. */
    var overlay by mutableStateOf(true)
    /** Changes with every touch or key press, to restart the countdown that hides the controls. */
    var poke by mutableIntStateOf(0)
    /** TV: the remote is moving between the on-screen buttons. Otherwise its keys act on the video. */
    var inControls by mutableStateOf(false)
    /** TV: the presets panel is open and has the remote. */
    var tvPanel by mutableStateOf(false)
    var showTracks by mutableStateOf(false)

    fun show(controls: Boolean = inControls) { overlay = true; inControls = controls; poke++ }
    fun hideControls() { overlay = false; inControls = false }

    /** Where the remote is skipping to. Applied when you stop pressing, so the stream isn't reopened for every step. */
    var seekTarget by mutableStateOf<Long?>(null)
        private set
    private var seekJob: Job? = null

    /** Live channels go through this, so they can be paused and rewound. */
    val live = LiveShift(player, onFail = { code -> buffering = false; showPlaying(false); error = code?.let { httpProblem(it) } ?: NO_CONNECTION }, onDirect = { playDirect(it) })
    /** Found online, for movies and episodes. */
    val subs = PlayerSubs(this, scope)
    val canShift get() = isLive && !casting && live.on

    fun nudge(ms: Long) {
        if (isLive) {
            if (canShift) live.nudge(ms) else notice = if (casting) "Live channels can't be rewound on the TV" else "This channel can't be paused or rewound"
            show()
            return
        }
        val end = duration().let { if (it > 0) it - 2_000 else Long.MAX_VALUE }
        val to = ((seekTarget ?: position()) + ms).coerceIn(0, end.coerceAtLeast(0))
        seekTarget = to
        seekJob?.cancel()
        seekJob = scope.launch { delay(500); seekTo(to); seekTarget = null }
        show()
    }

    val current: PlayItem? get() = items.getOrNull(index)
    val isLive: Boolean get() = current?.kind == "live"
    val isLocal: Boolean get() = current?.kind == "local"
    /** Playing on the TV rather than here. Downloads always play on the phone. */
    val casting: Boolean get() = CastManager.connectedName != null && !isLocal

    /** False while the screen is off or another app is open. */
    var visible = true
        set(v) {
            field = v
            if (v && restartWhenVisible) { restartWhenVisible = false; playCurrent() }
        }
    private var restartWhenVisible = false

    private fun showPlaying(on: Boolean) {
        isPlaying = on
        Watching.playing = (on || live.on) && !casting && !isLocal // a paused channel still has its connection
        onPlayingChanged()
    }

    init {
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) { if (!casting) showPlaying(playing) }

            override fun onPlaybackStateChanged(state: Int) {
                if (casting) return
                buffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_READY) error = null
                if (state == Player.STATE_ENDED && !live.on) finished()
            }

            override fun onPlayerError(e: PlaybackException) {
                if (casting) return
                if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    player.seekToDefaultPosition()
                    player.prepare()
                    return
                }
                buffering = false
                error = describe(e)
            }

            override fun onTracksChanged(t: Tracks) {
                tracks = t
            }
        })
        CastManager.listener = this
        active = this
        scope.launch {
            while (true) {
                delay(10_000)
                if (isPlaying) saveProgress()
            }
        }
    }

    fun release() {
        saveProgress()
        if (CastManager.listener === this) CastManager.listener = null
        if (active === this) active = null
        Watching.playing = false
        scope.cancel()
        live.close()
        player.release()
        calls.hangUp()
    }

    companion object {
        /** The player that's open now, for a phone controlling this TV. */
        var active: PlayerController? = null
            private set
    }

    /** Which of a phone's requests this is playing; 0 when it was chosen here. */
    var stamp = 0L
        private set

    // ---------- Position, on whichever screen is playing ----------

    fun position(): Long = if (casting) CastManager.positionMs else player.currentPosition
    fun duration(): Long =
        if (casting) CastManager.durationMs else player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L

    fun seekTo(ms: Long) {
        if (casting) CastManager.seek(ms) else player.seekTo(ms.coerceAtLeast(0))
    }

    // ---------- Continue watching ----------

    /** Remembers where you are. Does nothing for live TV, or before the video has actually loaded. */
    fun saveProgress() {
        val ready = if (casting) CastManager.active else player.playbackState == Player.STATE_READY
        if (ready) saveProgressAt(position(), duration())
    }

    private fun saveProgressAt(pos: Long, dur: Long, ended: Boolean = false) {
        val item = current?.takeIf { it.resumable } ?: return
        val prefs = Repo.prefs
        val old = prefs.progressFor(pidFor(item), item.kind, item.id)
        val state = if (ended) WatchState.FINISHED else watchState(pos, dur)
        when {
            state == WatchState.FINISHED -> {
                prefs.clearProgress(pidFor(item), item.kind, item.id)
                // Line up the next episode, unless you've already started it.
                val next = items.getOrNull(index + 1)?.takeIf { it.kind == "episode" && it.seriesId == item.seriesId }
                if (item.kind == "episode" && next != null && prefs.progressFor(pid, next.kind, next.id) == null) {
                    prefs.saveProgress(progressOf(next, 0, 0))
                }
            }
            state == WatchState.IN_PROGRESS -> prefs.saveProgress(progressOf(item, pos, if (dur > 0) dur else old?.dur ?: 0))
            old != null -> prefs.saveProgress(progressOf(item, 0, if (dur > 0) dur else old.dur)) // went back to the start
        }
    }

    private fun pidFor(i: PlayItem) = if (i.kind == "local") "" else pid
    private fun progressOf(i: PlayItem, pos: Long, dur: Long) =
        ProgressItem(pidFor(i), i.kind, i.id, i.name, i.icon, i.subtitle, i.ext, i.seriesId, pos, dur)

    /** The movie or episode played to the end. */
    private fun finished() {
        saveProgressAt(0, 0, ended = true)
        when {
            stopAfterCurrent -> sleepNow()
            current?.kind == "episode" && index < items.lastIndex -> { index++; playCurrent() }
            else -> showPlaying(false)
        }
    }

    // ---------- Choosing what to play ----------

    fun loadQueue() {
        saveProgress()
        pid = PlayQueue.pid
        items = PlayQueue.items
        index = PlayQueue.index
        val item = current ?: return
        val at = PlayQueue.startMs
        stamp = PlayQueue.stamp
        val follow = PlayQueue.follow
        PlayQueue.startMs = null
        PlayQueue.stamp = 0
        PlayQueue.follow = false
        if (casting && follow) CastManager.nowOn(keyOf(item))
        if (casting && CastManager.loadedKey == keyOf(item)) { // back to what's already on the TV
            error = null
            findLastChannel(item)
            onCastStatus()
        } else {
            playCurrent(at)
        }
    }

    private fun keyOf(i: PlayItem) = "$pid|${i.kind}|${i.id}"

    /** Plays the current item from [at], or from where you left off. */
    fun playCurrent(at: Long? = null) {
        val item = current ?: return
        val saved = if (item.resumable) Repo.prefs.progressFor(pidFor(item), item.kind, item.id) else null
        // A few seconds early, to get your bearings.
        playFrom(item, at ?: saved?.pos?.takeIf { it >= 30_000 }?.minus(3_000) ?: 0L)
        if (pid.isNotEmpty() && (item.kind == "live" || item.kind == "movie")) {
            Repo.prefs.addRecent(pid, RecentItem(item.kind, item.id, item.name, item.icon))
        }
        findLastChannel(item)
    }

    private fun playFrom(item: PlayItem, start: Long) {
        seekJob?.cancel()
        seekTarget = null
        error = null
        buffering = true
        player.volume = 1f
        notice = if (start > 0) "Resumed at ${fmtMs(start)}" else null
        if (casting) {
            player.stop()
            live.close()
            subs.load(item, pid)
            if (CastManager.onStreamboxTv) CastManager.loadOnTv(keyOf(item), pid, items, index, start)
            else CastManager.load(keyOf(item), castUrl(item.kind, item.url), item.name, item.subtitle, item.icon, item.kind == "live", start)
            return
        }
        player.stop() // the last channel's connection goes before the next one's opens
        calls.hangUp()
        live.close()
        if (item.kind == "live") live.play(item.url) else playDirect(item.url, start)
        subs.load(item, pid)
    }

    /** Straight from the provider: everything but live channels, and live ones in a form that can't be saved. */
    private fun playDirect(url: String, start: Long = 0) {
        val media = MediaItem.Builder().setUri(url).apply {
            if (url.contains(".m3u8")) setMimeType(MimeTypes.APPLICATION_M3U8)
            if (isLive) behindOnWeakWifi()
        }.build()
        if (start > 0) player.setMediaItem(media, start) else player.setMediaItem(media)
        player.prepare()
        player.playWhenReady = true
    }

    private fun findLastChannel(item: PlayItem) {
        val client = if (item.kind == "live" && pid.isNotEmpty()) Repo.client(pid) else null
        lastChannel = if (client == null) null else
            Repo.prefs.recents(pid).firstOrNull { it.type == "live" && it.id != item.id }?.let {
                PlayItem("live", it.id, it.name, it.icon, client.liveUrl(it.id, Repo.prefs.liveFormat), favType = "live")
            }
    }

    /** Flips back to the previous live channel; again to return. */
    fun flipChannel() { lastChannel?.let { playItem(it) } }

    /** Jump to a specific item (used by presets); adds it to the queue if it isn't there. */
    fun playItem(item: PlayItem) {
        saveProgress()
        val i = items.indexOfFirst { it.kind == item.kind && it.id == item.id }
        if (i >= 0) {
            index = i
        } else {
            items = items + item
            index = items.lastIndex
        }
        playCurrent()
    }

    /** Another app is open or the screen is off: hang up a live channel. It starts again at live on return. */
    fun letGo() {
        if (!isLive || casting) return
        live.close()
        player.stop()
        showPlaying(false)
        restartWhenVisible = true
    }

    /** Next/previous channel (or episode). */
    fun step(delta: Int) {
        if (items.size < 2) return
        saveProgress()
        index = (index + delta).mod(items.size)
        playCurrent()
    }

    fun togglePlay() {
        if (casting) {
            if (CastManager.active) CastManager.toggle() else playCurrent()
            return
        }
        if (canShift) { live.toggle(); return }
        if (isLive && player.playbackState == Player.STATE_IDLE) { playCurrent(); return }
        if (player.isPlaying) { player.pause(); saveProgress() }
        else {
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            player.play()
        }
    }

    // ---------- Sleep timer ----------

    /** Clock time (epoch ms) when playback will stop, or null. */
    var sleepAt by mutableStateOf<Long?>(null)
        private set
    var stopAfterCurrent by mutableStateOf(false)
        private set
    private var sleepJob: Job? = null

    fun sleepAt(epochMs: Long) {
        cancelSleep()
        sleepAt = epochMs
        sleepJob = scope.launch {
            delay((epochMs - System.currentTimeMillis()).coerceAtLeast(0))
            for (i in 10 downTo 0) { player.volume = i / 10f; delay(500) } // fade out
            sleepNow()
        }
    }

    fun sleepAfterCurrent() { cancelSleep(); stopAfterCurrent = true }

    fun cancelSleep() {
        sleepJob?.cancel()
        sleepJob = null
        sleepAt = null
        stopAfterCurrent = false
        player.volume = 1f
    }

    private fun sleepNow() {
        saveProgress()
        sleepAt = null
        stopAfterCurrent = false
        if (casting) CastManager.disconnect() else player.pause()
        onSleep()
    }

    // ---------- Chromecast ----------

    override fun onCastConnected() {
        val item = current ?: return
        if (isLocal) { notice = "Downloads play on your phone only"; return }
        if (CastManager.loadedKey == keyOf(item)) { onCastStatus(); return } // reconnected to our own stream
        val ready = player.playbackState == Player.STATE_READY
        val pos = if (ready && !isLive) player.currentPosition else 0L
        if (ready) saveProgressAt(player.currentPosition, player.duration.coerceAtLeast(0))
        if (pos > 0) playFrom(item, pos) else playCurrent()
        notice = null
        Watching.playing = false
        onPlayingChanged()
    }

    override fun onCastDisconnected(positionMs: Long) {
        if (current == null || isLocal) return
        if (positionMs > 0) saveProgressAt(positionMs, 0)
        isPlaying = false
        onPlayingChanged()
        if (visible) playCurrent() else restartWhenVisible = true
    }

    private var castPos = 0L
    private var castDur = 0L

    override fun onCastItem(item: PlayItem) {
        if (!casting) return
        val old = current
        if (old == null || old.kind != item.kind || old.id != item.id) {
            if (castPos > 0) saveProgressAt(castPos, castDur) // how far the last one got
            val i = items.indexOfFirst { it.kind == item.kind && it.id == item.id }
            if (i < 0) items = items + item
            index = if (i < 0) items.lastIndex else i
            error = null
            notice = null
            findLastChannel(current!!)
        }
        CastManager.nowOn(keyOf(current!!))
        castPos = position()
        castDur = duration()
    }

    override fun onCastLeft(problem: String?) {
        if (current == null || isLocal) return
        if (castPos > 0) saveProgressAt(castPos, castDur)
        isPlaying = false
        buffering = false
        onPlayingChanged()
        if (problem != null) error = "$problem Or press Retry to play on this phone instead." else onSleep()
    }

    override fun onCastStatus() {
        if (!casting) return
        buffering = CastManager.buffering
        if (CastManager.playing) error = null
        showPlaying(CastManager.playing)
    }

    override fun onCastFinished() { if (casting) finished() }

    override fun onCastError(message: String) {
        if (!casting) return
        buffering = false
        showPlaying(false)
        error = message
    }

    private fun describe(e: PlaybackException) = playerProblem(e)
}

@OptIn(UnstableApi::class)
fun playerProblem(e: PlaybackException): String {
        val http = (e.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
        return when {
            http != null -> httpProblem(http)
            e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                NO_CONNECTION
            e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
                e.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ->
                "This stream's format isn't supported. For live TV, try the other stream format in Settings."
            else -> e.errorCodeName
        }
}

fun fmtMs(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec) else String.format(Locale.US, "%d:%02d", m, sec)
}

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(c: PlayerController, inPip: Boolean, onBack: () -> Unit, onPip: (() -> Unit)?, onMulti: () -> Unit, onKill: () -> Unit) {
    val item = c.current ?: return
    var resize by remember { mutableIntStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }
    var resizeLabel by remember { mutableStateOf<String?>(null) }
    var showGuide by remember { mutableStateOf(false) }
    var showCast by remember { mutableStateOf(false) }
    var showSleep by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf<PlayItem?>(null) }
    var pos by remember { mutableLongStateOf(0L) }
    var dur by remember { mutableLongStateOf(0L) }

    // Hide the controls 5 s after the last touch while playing.
    // On a TV they wait while a pop-up is open, as its key presses don't count here.
    val popup = Tv.on && (c.showTracks || showGuide || showSleep || recording != null)
    LaunchedEffect(c.overlay, c.poke, c.isPlaying, popup) {
        if (c.overlay && c.isPlaying && !popup && !c.casting) { delay(if (c.inControls) 8000 else 5000); c.hideControls() }
    }
    // Counted from when the video appears, not from when it started loading.
    LaunchedEffect(c.notice, c.buffering) { if (c.notice != null && !c.buffering) { delay(3000); c.notice = null } }
    LaunchedEffect(resizeLabel) { if (resizeLabel != null) { delay(1200); resizeLabel = null } }
    LaunchedEffect(c.index, c.items) { c.overlay = true; c.poke++ }
    LaunchedEffect(item, c.overlay) {
        while (c.overlay) {
            pos = c.position()
            dur = c.duration()
            delay(500)
        }
    }

    val client = remember(c.pid) { if (c.pid.isEmpty()) null else Repo.client(c.pid) }
    val epg by produceState(emptyList<EpgEntry>(), item.id, item.kind) {
        value = if (item.kind == "live" && client != null) client.shortEpg(item.id) else emptyList()
    }
    val favType = item.favType
    val favFlow = remember(c.pid, favType) {
        if (favType != null && c.pid.isNotEmpty()) Repo.prefs.favoritesFlow(c.pid, favType) else flowOf(emptySet<String>())
    }
    val favs by favFlow.collectAsState(initial = emptySet())

    fun seekBy(ms: Long) {
        c.seekTo((c.position() + ms).coerceAtLeast(0))
        c.poke++
    }

    // Foldables / tablets (Pixel Fold open): video on one side, channel presets on the other.
    val bigScreen = !Tv.on && LocalConfiguration.current.smallestScreenWidthDp >= 600
    // Follows the screen (unfold = panel on, fold = off) until you tap the panel button yourself.
    var presetsChoice by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var lastBigScreen by rememberSaveable { mutableStateOf(bigScreen) }
    if (bigScreen != lastBigScreen) { lastBigScreen = bigScreen; presetsChoice = null }
    val showPresets = if (Tv.on) c.tvPanel else presetsChoice ?: bigScreen
    // Double-tap the video to fill the screen; double-tap again to go back to the split layout.
    var fullscreen by rememberSaveable { mutableStateOf(false) }
    val panelOn = showPresets && !inPip && c.isLive && c.pid.isNotEmpty() && !fullscreen

    // On a TV something always has to hold the remote's focus: the buttons, the panel, or the video itself.
    val videoFocus = remember { FocusRequester() }
    val playFocus = remember { FocusRequester() }
    if (Tv.on) LaunchedEffect(c.inControls, c.tvPanel, c.error, item.kind) {
        withFrameNanos { }
        runCatching {
            if (c.inControls) playFocus.requestFocus() else if (!panelOn && c.error == null) videoFocus.requestFocus()
        }
    }

    val panelWidth = if (bigScreen) 320.dp else if (Tv.on) 300.dp else 260.dp
    BoxWithConstraints(
        Modifier.fillMaxSize().background(Color.Black).then(if (Tv.on) Modifier.focusRequester(videoFocus).focusable() else Modifier)
    ) {
    // Landscape: video on top, presets underneath. Portrait: video and presets side by side.
    val stacked = maxWidth > maxHeight && !Tv.on
    val videoHeight = minOf(maxWidth * 9f / 16f, maxHeight * 0.62f)
    val videoModifier = when {
        !panelOn -> Modifier.fillMaxSize()
        stacked -> Modifier.align(Alignment.TopCenter).fillMaxWidth().height(videoHeight)
        else -> Modifier.align(Alignment.CenterStart).fillMaxHeight().width(maxWidth - panelWidth)
    }
    Box(videoModifier) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    isFocusable = false
                    descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    setShutterBackgroundColor(android.graphics.Color.BLACK)
                    setKeepContentOnPlayerReset(true)
                    player = c.player
                }
            },
            update = { it.resizeMode = resize },
            modifier = Modifier.fillMaxSize(),
        )

        SubsOver(c)

        if (!inPip) {
            // Touch layer: tap toggles controls, double-tap seeks, swipe up/down changes channel.
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(c.isLive, showPresets, c.pid) {
                        detectTapGestures(
                            onTap = { c.overlay = !c.overlay; c.poke++ },
                            onDoubleTap = { off ->
                                if (c.isLive && showPresets && c.pid.isNotEmpty()) {
                                    fullscreen = !fullscreen
                                } else if (!c.isLive) {
                                    seekBy(if (off.x > size.width / 2) 10_000 else -10_000)
                                    c.overlay = true
                                }
                            },
                        )
                    }
                    .pointerInput(c.isLive, c.items.size) {
                        if (c.isLive && c.items.size > 1) {
                            var total = 0f
                            detectVerticalDragGestures(
                                onDragStart = { total = 0f },
                                onDragEnd = { if (total < -150f) c.step(1) else if (total > 150f) c.step(-1) },
                                onVerticalDrag = { _, dy -> total += dy },
                            )
                        }
                    }
            )
        }

        if (c.casting && !inPip) {
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Filled.CastConnected, null, tint = Color(0xFF777777), modifier = Modifier.size(56.dp))
                Spacer(Modifier.height(72.dp))
                Text("Playing on ${CastManager.connectedName}", color = Color.White, fontSize = 18.sp)
            }
        }

        if (c.buffering && c.error == null) {
            CircularProgressIndicator(
                Modifier.align(Alignment.Center).size(if (inPip) 24.dp else 56.dp),
                color = Pal.Red,
            )
        }

        val err = c.error
        if (err != null && !inPip) {
            Column(
                Modifier.align(Alignment.Center).padding(32.dp).widthIn(max = 480.dp)
                    .clip(RoundedCornerShape(16.dp)).background(Color(0xE61A1A1A)).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("Can't play this", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text(err, color = Pal.Muted, fontSize = 15.sp, textAlign = TextAlign.Center)
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { c.playCurrent() }, modifier = Modifier.tvRing().tvFocus(rememberFocusMemory(), "retry", first = true), colors = ButtonDefaults.buttonColors(containerColor = Pal.Red)) { Text("Retry") }
                    if (c.isLive && c.items.size > 1) TextButton(onClick = { c.step(1) }) { Text("Next channel", color = Color.White) }
                }
            }
        }

        (resizeLabel ?: c.notice?.takeIf { !c.buffering })?.let {
            Text(
                it,
                color = Color.White, fontSize = 18.sp,
                modifier = Modifier.align(Alignment.Center).clip(RoundedCornerShape(8.dp))
                    .background(Color(0xAA000000)).padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }

        if (!inPip) {
            AnimatedVisibility(visible = c.overlay && !(Tv.on && panelOn), enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
                // The channel banner shows on its own when the channel changes; its buttons only take
                // the remote after you press OK.
                Box(Modifier.fillMaxSize().then(if (Tv.on) Modifier.focusProperties { if (!c.inControls) canFocus = false } else Modifier)) {
                    Box(
                        Modifier.fillMaxWidth().height(120.dp)
                            .background(Brush.verticalGradient(listOf(Color(0x99000000), Color.Transparent)))
                    )
                    if (!Tv.on) CircleButton(Icons.AutoMirrored.Filled.ArrowBack, "Back", Modifier.align(Alignment.TopStart).padding(20.dp), onBack)

                    Row(Modifier.align(Alignment.TopEnd).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (CastManager.available && !c.isLocal) {
                        IconButton(onClick = { showCast = true }, modifier = Modifier.tvRing().size(60.dp)) {
                            Icon(
                                if (c.casting) Icons.Filled.CastConnected else Icons.Filled.Cast,
                                if (c.casting) "Casting to ${CastManager.connectedName}" else "Cast to a TV",
                                tint = if (c.casting) Pal.Blue else Color.White, modifier = Modifier.size(32.dp),
                            )
                        }
                    }
                    if (!c.casting) {
                        val timerOn = c.sleepAt != null || c.stopAfterCurrent
                        IconButton(onClick = { showSleep = true }, modifier = Modifier.tvRing().size(60.dp)) {
                            Icon(Icons.Filled.Bedtime, if (timerOn) "Sleep timer is on" else "Sleep timer",
                                tint = if (timerOn) Pal.Yellow else Color.White, modifier = Modifier.size(32.dp))
                        }
                    }
                    if (c.isLive && c.pid.isNotEmpty()) {
                        val recs by Repo.prefs.recordings.collectAsState()
                        val on = recs.firstOrNull { it.pid == c.pid && it.streamId == item.id && it.status == "recording" }
                        IconButton(onClick = { if (on != null) { com.streambox.app.data.Recordings.stop(on.id); c.notice = "Recording saved in Downloads"; c.poke++ } else recording = item },
                            modifier = Modifier.tvRing().size(60.dp)) {
                            Icon(if (on != null) Icons.Filled.StopCircle else Icons.Filled.FiberManualRecord, if (on != null) "Stop recording" else "Record",
                                tint = if (on != null) Pal.Red else Color.White, modifier = Modifier.size(32.dp))
                        }
                    }
                    IconButton(onClick = onKill, modifier = Modifier.tvRing().size(60.dp)) {
                        Icon(Icons.Filled.PowerSettingsNew, "Stop and disconnect", tint = Pal.Red, modifier = Modifier.size(32.dp))
                    }
                    if (favType != null && c.pid.isNotEmpty()) {
                        val fav = item.id in favs
                        IconButton(
                            onClick = { Repo.prefs.toggleFavorite(c.pid, favType, item.id); c.poke++ },
                            modifier = Modifier.tvRing().size(60.dp),
                        ) {
                            Icon(
                                if (fav) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                                if (fav) "Remove from favourites" else "Add to favourites",
                                tint = Pal.Pink, modifier = Modifier.size(38.dp),
                            )
                        }
                    }
                    }

                    val last = c.lastChannel
                    if (!Tv.on && c.isLive && (c.items.size > 1 || last != null)) { // a TV remote changes channel with up and down
                        Column(Modifier.align(Alignment.CenterEnd).padding(end = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (c.items.size > 1) CircleButton(Icons.Filled.KeyboardArrowUp, "Previous channel") { c.step(-1) }
                            if (last != null) CircleButton(Icons.Filled.SwapVert, "Back to ${last.name}") { c.flipChannel() }
                            if (c.items.size > 1) CircleButton(Icons.Filled.KeyboardArrowDown, "Next channel") { c.step(1) }
                        }
                    }

                    Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                        if (!c.isLive && dur > 0) SeekRow(c, c.seekTarget ?: pos, dur) { c.seekTo(it); c.poke++ }
                        if (c.canShift) LiveRow(c.live, pos) { c.poke++ }

                        BoxWithConstraints(Modifier.fillMaxWidth().background(Color(0xE6141414)).padding(horizontal = 16.dp, vertical = 10.dp)) {
                        val narrow = maxWidth < 620.dp
                        val titleBlock: @Composable (Modifier) -> Unit = { m ->
                            Row(m, verticalAlignment = Alignment.CenterVertically) {
                                NetImage(item.icon, Modifier.size(width = 76.dp, height = 52.dp).clip(RoundedCornerShape(4.dp)))
                                Spacer(Modifier.width(14.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(item.name, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.SemiBold,
                                        maxLines = 1, modifier = Modifier.basicMarquee(iterations = Int.MAX_VALUE))
                                    Text(subtitleFor(item, c.isLive, epg, c.seekTarget ?: pos, dur), color = Pal.Blue, fontSize = 16.sp,
                                        maxLines = 1, modifier = Modifier.basicMarquee(iterations = Int.MAX_VALUE))
                                }
                            }
                        }
                        Column {
                        if (narrow) titleBlock(Modifier.fillMaxWidth())
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = if (narrow) Arrangement.SpaceEvenly else Arrangement.Start) {
                            if (!narrow) titleBlock(Modifier.weight(1f))
                            if (c.isLive && epg.isNotEmpty()) BarButton(Icons.Filled.Schedule, "Programme guide") { showGuide = true }
                            if (!c.isLive || c.canShift) BarButton(Icons.Filled.Replay10, "Back 10 seconds") { if (c.isLive) c.nudge(-10_000) else seekBy(-10_000) }
                            BarButton(if (c.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (c.isPlaying) "Pause" else "Play", big = true, modifier = Modifier.focusRequester(playFocus)) {
                                c.togglePlay(); c.poke++
                            }
                            if (!c.isLive || c.canShift) BarButton(Icons.Filled.Forward10, "Forward 10 seconds") { if (c.isLive) c.nudge(10_000) else seekBy(10_000) }
                            if (!c.casting) BarButton(Icons.Filled.AspectRatio, "Aspect ratio", tint = Pal.Yellow) {
                                val (mode, label) = when (resize) {
                                    AspectRatioFrameLayout.RESIZE_MODE_FIT -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM to "Zoom"
                                    AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_FILL to "Stretch"
                                    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT to "Fit"
                                }
                                resize = mode; resizeLabel = label; c.poke++
                            }
                            if (!c.casting && onPip != null) BarButton(Icons.Filled.PictureInPictureAlt, "Picture in picture") { onPip() }
                            if (!c.casting && c.isLive && c.pid.isNotEmpty()) BarButton(Icons.Filled.GridView, "Multiscreen") { onMulti() }
                            if (Tv.on && c.isLive && last != null) BarButton(Icons.Filled.SwapVert, "Back to ${last.name}") { c.flipChannel() }
                            if (c.isLive && c.pid.isNotEmpty()) {
                                BarButton(Icons.Filled.Dashboard, if (showPresets) "Hide presets" else "Show presets",
                                    tint = if (showPresets) Pal.Red else Color.White) {
                                    if (Tv.on) { c.tvPanel = true; c.hideControls() }
                                    else { presetsChoice = !showPresets || fullscreen; fullscreen = false; c.poke++ }
                                }
                            }
                            if (!c.casting) BarButton(Icons.Filled.Subtitles, "Subtitles and audio") { c.showTracks = true }
                        }
                        }
                        }
                    }
                }
            }
        }
        }
        if (panelOn) {
            PresetPanel(
                c,
                if (stacked) Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(maxHeight - videoHeight)
                else Modifier.align(Alignment.CenterEnd).width(panelWidth).fillMaxHeight(),
            )
        }
    }

    if (c.showTracks) TracksDialog(c) { c.showTracks = false }
    if (showCast) CastDialog { showCast = false }
    if (showSleep) SleepDialog(c, epg) { showSleep = false }
    recording?.let { r ->
        com.streambox.app.ui.RecordDialog(c.pid, r.id, r.name, r.icon, null,
            // With a single connection, playing on would fight the recording for it
            onStarted = { limit -> if (limit == 1 && !c.casting) onKill() }) { recording = null }
    }
    if (showGuide) GuideDialog(item.name, epg) { showGuide = false }
}

private fun subtitleFor(item: PlayItem, live: Boolean, epg: List<EpgEntry>, pos: Long, dur: Long): String {
    if (live) {
        val now = nowSec()
        val next = epg.firstOrNull { it.start >= now }
        val onNow = epg.firstOrNull { it.start <= now && it.end > now }
        return when {
            next != null -> "Next: ${fmtTime(next.start)} - ${next.title}"
            onNow != null -> "Now: ${onNow.title}"
            else -> "Live"
        }
    }
    val time = if (dur > 0) "${fmtMs(pos)} / ${fmtMs(dur)}" else ""
    return listOfNotNull(item.subtitle, time.ifBlank { null }).joinToString("  ·  ")
}

@Composable
private fun CircleButton(icon: ImageVector, desc: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.size(56.dp).clip(CircleShape).background(Color(0x88555555)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, desc, tint = Color.White, modifier = Modifier.size(30.dp)) }
}

@Composable
private fun BarButton(icon: ImageVector, desc: String, big: Boolean = false, tint: Color = Color.White, modifier: Modifier = Modifier, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = modifier.tvRing().size(52.dp)) {
        Icon(icon, desc, tint = tint, modifier = Modifier.size(if (big) 36.dp else 28.dp))
    }
}

/** How far back a live channel is, out of what's been saved. [now] only makes it redraw as time passes. */
@Composable
fun LiveRow(l: LiveShift, now: Long, onUse: () -> Unit) {
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(l) { while (true) { delay(500); tick++ } }
    val (begin, end, at) = remember(tick, now, l.target) { Triple(l.begin(), l.live(), l.position()) }
    val behind = remember(tick, now, l.target) { l.behind() }
    var dragging by remember { mutableStateOf<Float?>(null) }
    val span = (end - begin).coerceAtLeast(1)
    val frac = dragging ?: ((at - begin).toFloat() / span).coerceIn(0f, 1f)
    Row(Modifier.fillMaxWidth().background(Color(0x99000000)).padding(horizontal = 16.dp, vertical = if (Tv.on) 8.dp else 0.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(if (behind > 0) "-" + fmtMs(behind) else "Live", color = if (behind > 0) Pal.Yellow else Color.White, fontSize = 14.sp, modifier = Modifier.width(58.dp))
        if (Tv.on) Box(Modifier.weight(1f).padding(horizontal = 12.dp).height(4.dp).clip(CircleShape).background(Color(0x55FFFFFF))) { Box(Modifier.fillMaxWidth(frac).fillMaxHeight().background(Pal.Red)) }
        else Slider(value = frac, onValueChange = { dragging = it; onUse() }, onValueChangeFinished = { dragging?.let { l.seek(begin + (it * span).toLong()) }; dragging = null; onUse() },
            colors = SliderDefaults.colors(thumbColor = Pal.Red, activeTrackColor = Pal.Red, inactiveTrackColor = Color(0x55FFFFFF)), modifier = Modifier.weight(1f).padding(horizontal = 12.dp))
        TextButton(onClick = { if (behind > 0) l.goLive(); onUse() }, modifier = Modifier.tvRing(RoundedCornerShape(50))) { Text("● LIVE", color = if (behind > 0) Color.White else Pal.Red, fontSize = 13.sp) }
    }
}

@Composable
private fun SeekRow(c: PlayerController, pos: Long, dur: Long, onSeek: (Long) -> Unit) {
    if (Tv.on) { TvSeekRow(c, pos, dur); return }
    var dragging by remember { mutableStateOf<Float?>(null) }
    val frac = dragging ?: (pos.toFloat() / dur).coerceIn(0f, 1f)
    Row(
        Modifier.fillMaxWidth().background(Color(0x99000000)).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(fmtMs((frac * dur).toLong()), color = Color.White, fontSize = 13.sp)
        Slider(
            value = frac,
            onValueChange = { dragging = it },
            onValueChangeFinished = { dragging?.let { onSeek((it * dur).toLong()) }; dragging = null },
            colors = SliderDefaults.colors(thumbColor = Pal.Red, activeTrackColor = Pal.Red, inactiveTrackColor = Color(0x55FFFFFF)),
            modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
        )
        Text(fmtMs(dur), color = Color.White, fontSize = 13.sp)
    }
}

/** Left and right skip back and forward while this has focus; holding the button goes faster. */
@Composable
private fun TvSeekRow(c: PlayerController, pos: Long, dur: Long) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val frac = (pos.toFloat() / dur).coerceIn(0f, 1f)
    Row(
        Modifier.fillMaxWidth().background(Color(0x99000000))
            .onPreviewKeyEvent {
                val e = it.nativeKeyEvent
                val dir = when (e.keyCode) { KeyEvent.KEYCODE_DPAD_LEFT -> -1; KeyEvent.KEYCODE_DPAD_RIGHT -> 1; else -> 0 }
                if (dir != 0 && e.action == KeyEvent.ACTION_DOWN) c.nudge(dir * skipFor(e.repeatCount))
                dir != 0
            }
            .clickable(source, null) { c.togglePlay(); c.poke++ }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(fmtMs(pos), color = if (focused) Pal.Yellow else Color.White, fontSize = 15.sp)
        Box(Modifier.weight(1f).padding(horizontal = 14.dp).height(16.dp), contentAlignment = Alignment.CenterStart) {
            val h = if (focused) 8.dp else 4.dp
            Box(Modifier.fillMaxWidth().height(h).clip(CircleShape).background(Color(0x55FFFFFF)))
            Box(Modifier.fillMaxWidth(frac).height(h).clip(CircleShape).background(if (focused) Pal.Yellow else Pal.Red))
        }
        Text(fmtMs(dur), color = Color.White, fontSize = 15.sp)
    }
}

private fun trackLabel(f: Format, i: Int): String {
    val lang = f.language?.takeIf { it != "und" }?.let { Locale.forLanguageTag(it).displayLanguage }
    return listOfNotNull(f.label, lang).distinct().joinToString(" · ").ifBlank { "Track ${i + 1}" }
}

@Composable
private fun TracksDialog(c: PlayerController, onDismiss: () -> Unit) {
    val groups = c.tracks.groups
    val text = groups.filter { it.type == C.TRACK_TYPE_TEXT }
    val audio = groups.filter { it.type == C.TRACK_TYPE_AUDIO }
    val textOff = C.TRACK_TYPE_TEXT in c.player.trackSelectionParameters.disabledTrackTypes

    fun params() = c.player.trackSelectionParameters.buildUpon()

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
        title = { Text("Subtitles & audio") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Subtitles", color = Pal.Muted, fontWeight = FontWeight.SemiBold)
                TrackOption("Off", !c.subs.on && (textOff || text.none { it.isSelected })) {
                    c.subs.turnOff(false)
                    c.player.trackSelectionParameters = params().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                }
                text.forEach { g ->
                    for (i in 0 until g.length) {
                        TrackOption(trackLabel(g.getTrackFormat(i), i), !textOff && !c.subs.on && g.isTrackSelected(i)) {
                            c.subs.turnOff(true)
                            c.player.trackSelectionParameters = params()
                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
                                .build()
                        }
                    }
                }
                SubsOptions(c)
                if (text.isEmpty() && !c.subs.fits) Text("No subtitles in this stream.", color = Pal.Muted, fontSize = 14.sp, modifier = Modifier.padding(vertical = 6.dp))

                Spacer(Modifier.height(16.dp))
                Text("Audio", color = Pal.Muted, fontWeight = FontWeight.SemiBold)
                audio.forEach { g ->
                    for (i in 0 until g.length) {
                        TrackOption(trackLabel(g.getTrackFormat(i), i), g.isTrackSelected(i)) {
                            c.player.trackSelectionParameters = params()
                                .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
                                .build()
                        }
                    }
                }
                if (audio.isEmpty()) Text("No audio tracks found yet.", color = Pal.Muted, fontSize = 14.sp, modifier = Modifier.padding(vertical = 6.dp))
            }
        },
    )
}

@Composable
internal fun TrackOption(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = if (Tv.on) null else onClick, modifier = if (Tv.on) Modifier.padding(12.dp) else Modifier, colors = RadioButtonDefaults.colors(selectedColor = Pal.Red))
        Text(label, color = Color.White)
    }
}

@Composable
private fun GuideDialog(channel: String, epg: List<EpgEntry>, onDismiss: () -> Unit) {
    val now = nowSec()
    val mem = rememberFocusMemory()
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        title = { Text(channel, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                itemsIndexed(epg.filter { it.end > now }) { i, e ->
                    val onNow = e.start <= now
                    Column(Modifier.tvFocus(mem, "$i", first = i == 0).tvReadable().fillMaxWidth().padding(8.dp)) {
                        Text(
                            "${fmtTime(e.start)} – ${fmtTime(e.end)}${if (onNow) "  ·  ON NOW" else ""}",
                            color = if (onNow) Pal.Blue else Pal.Muted, fontSize = 13.sp,
                        )
                        Text(e.title, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                        if (e.description.isNotBlank()) Text(e.description, color = Pal.Muted, fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        },
    )
}
