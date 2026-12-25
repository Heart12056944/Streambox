@file:kotlin.OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.streambox.app.player

import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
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
import com.streambox.app.data.EpgEntry
import com.streambox.app.data.RecentItem
import com.streambox.app.data.Repo
import com.streambox.app.data.fmtTime
import com.streambox.app.data.nowSec
import com.streambox.app.ui.NetImage
import com.streambox.app.ui.Pal
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import java.util.Locale

/** Holds the player and the bits of its state the UI reads. */
@OptIn(UnstableApi::class)
class PlayerController(val player: ExoPlayer, private val onPlayingChanged: (Boolean) -> Unit) {
    var pid by mutableStateOf("")
    var items by mutableStateOf(emptyList<PlayItem>())
    var index by mutableIntStateOf(0)
    var isPlaying by mutableStateOf(false)
    var buffering by mutableStateOf(true)
    var error by mutableStateOf<String?>(null)
    var tracks by mutableStateOf(Tracks.EMPTY)

    val current: PlayItem? get() = items.getOrNull(index)
    val isLive: Boolean get() = current?.kind == "live"

    init {
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                onPlayingChanged(playing)
            }

            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_READY) error = null
                if (state == Player.STATE_ENDED && current?.kind == "episode" && index < items.lastIndex) step(1)
            }

            override fun onPlayerError(e: PlaybackException) {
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
    }

    fun loadQueue() {
        pid = PlayQueue.pid
        items = PlayQueue.items
        index = PlayQueue.index
        playCurrent()
    }

    fun playCurrent() {
        val item = current ?: return
        error = null
        buffering = true
        val media = MediaItem.Builder().setUri(item.url).apply {
            if (item.url.contains(".m3u8")) setMimeType(MimeTypes.APPLICATION_M3U8)
        }.build()
        player.setMediaItem(media)
        player.prepare()
        player.playWhenReady = true
        if (pid.isNotEmpty() && (item.kind == "live" || item.kind == "movie")) {
            Repo.prefs.addRecent(pid, RecentItem(item.kind, item.id, item.name, item.icon))
        }
    }

    /** Jump to a specific item (used by presets); adds it to the queue if it isn't there. */
    fun playItem(item: PlayItem) {
        val i = items.indexOfFirst { it.kind == item.kind && it.id == item.id }
        if (i >= 0) {
            index = i
        } else {
            items = items + item
            index = items.lastIndex
        }
        playCurrent()
    }

    /** Next/previous channel (or episode). */
    fun step(delta: Int) {
        if (items.size < 2) return
        index = (index + delta).mod(items.size)
        playCurrent()
    }

    fun togglePlay() {
        if (player.isPlaying) player.pause()
        else {
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            player.play()
        }
    }

    private fun describe(e: PlaybackException): String {
        val http = (e.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
        return when {
            http == 401 || http == 403 ->
                "The provider refused the stream (HTTP $http). Your account may have reached its connection limit, or this channel isn't in your package."
            http == 404 -> "The provider says this stream doesn't exist (HTTP 404). The channel may be offline."
            http != null -> "The provider returned HTTP $http."
            e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                "Couldn't connect to the stream. Check your connection."
            e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
                e.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ->
                "This stream's format isn't supported. For live TV, try the other stream format in Settings."
            else -> e.errorCodeName
        }
    }
}

private fun fmtMs(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec) else String.format(Locale.US, "%d:%02d", m, sec)
}

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(c: PlayerController, inPip: Boolean, onBack: () -> Unit, onPip: () -> Unit) {
    val item = c.current ?: return
    var resize by remember { mutableIntStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }
    var resizeLabel by remember { mutableStateOf<String?>(null) }
    var overlay by remember { mutableStateOf(true) }
    var poke by remember { mutableIntStateOf(0) }
    var showTracks by remember { mutableStateOf(false) }
    var showGuide by remember { mutableStateOf(false) }
    var pos by remember { mutableLongStateOf(0L) }
    var dur by remember { mutableLongStateOf(0L) }

    // Hide the controls 5 s after the last touch while playing.
    LaunchedEffect(overlay, poke, c.isPlaying) {
        if (overlay && c.isPlaying) { delay(5000); overlay = false }
    }
    LaunchedEffect(resizeLabel) { if (resizeLabel != null) { delay(1200); resizeLabel = null } }
    LaunchedEffect(c.index, c.items) { overlay = true; poke++ }
    LaunchedEffect(item, overlay) {
        while (overlay) {
            pos = c.player.currentPosition
            dur = c.player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L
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
        c.player.seekTo((c.player.currentPosition + ms).coerceAtLeast(0))
        poke++
    }

    // Foldables / tablets (Pixel Fold open): video on one side, channel presets on the other.
    val bigScreen = LocalConfiguration.current.smallestScreenWidthDp >= 600
    // Follows the screen (unfold = panel on, fold = off) until you tap the panel button yourself.
    var presetsChoice by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var lastBigScreen by rememberSaveable { mutableStateOf(bigScreen) }
    if (bigScreen != lastBigScreen) { lastBigScreen = bigScreen; presetsChoice = null }
    val showPresets = presetsChoice ?: bigScreen
    // Double-tap the video to fill the screen; double-tap again to go back to the split layout.
    var fullscreen by rememberSaveable { mutableStateOf(false) }
    val panelOn = showPresets && !inPip && c.isLive && c.pid.isNotEmpty() && !fullscreen

    val panelWidth = if (bigScreen) 320.dp else 260.dp
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
    // Landscape: video on top, presets underneath. Portrait: video and presets side by side.
    val stacked = maxWidth > maxHeight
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
                    setShutterBackgroundColor(android.graphics.Color.BLACK)
                    setKeepContentOnPlayerReset(true)
                    player = c.player
                }
            },
            update = { it.resizeMode = resize },
            modifier = Modifier.fillMaxSize(),
        )

        if (!inPip) {
            // Touch layer: tap toggles controls, double-tap seeks, swipe up/down changes channel.
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(c.isLive, showPresets, c.pid) {
                        detectTapGestures(
                            onTap = { overlay = !overlay; poke++ },
                            onDoubleTap = { off ->
                                if (c.isLive && showPresets && c.pid.isNotEmpty()) {
                                    fullscreen = !fullscreen
                                } else if (!c.isLive) {
                                    seekBy(if (off.x > size.width / 2) 10_000 else -10_000)
                                    overlay = true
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
                    Button(onClick = { c.playCurrent() }, colors = ButtonDefaults.buttonColors(containerColor = Pal.Red)) { Text("Retry") }
                    if (c.isLive && c.items.size > 1) TextButton(onClick = { c.step(1) }) { Text("Next channel", color = Color.White) }
                }
            }
        }

        resizeLabel?.let {
            Text(
                it,
                color = Color.White, fontSize = 18.sp,
                modifier = Modifier.align(Alignment.Center).clip(RoundedCornerShape(8.dp))
                    .background(Color(0xAA000000)).padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }

        if (!inPip) {
            AnimatedVisibility(visible = overlay, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize()) {
                    Box(
                        Modifier.fillMaxWidth().height(120.dp)
                            .background(Brush.verticalGradient(listOf(Color(0x99000000), Color.Transparent)))
                    )
                    CircleButton(Icons.AutoMirrored.Filled.ArrowBack, "Back", Modifier.align(Alignment.TopStart).padding(20.dp), onBack)

                    if (favType != null && c.pid.isNotEmpty()) {
                        val fav = item.id in favs
                        IconButton(
                            onClick = { Repo.prefs.toggleFavorite(c.pid, favType, item.id); poke++ },
                            modifier = Modifier.align(Alignment.TopEnd).padding(16.dp).size(60.dp),
                        ) {
                            Icon(
                                if (fav) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                                if (fav) "Remove from favourites" else "Add to favourites",
                                tint = Pal.Pink, modifier = Modifier.size(38.dp),
                            )
                        }
                    }

                    if (c.isLive && c.items.size > 1) {
                        Column(Modifier.align(Alignment.CenterEnd).padding(end = 20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            CircleButton(Icons.Filled.KeyboardArrowUp, "Previous channel") { c.step(-1) }
                            CircleButton(Icons.Filled.KeyboardArrowDown, "Next channel") { c.step(1) }
                        }
                    }

                    Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                        if (!c.isLive && dur > 0) SeekRow(pos, dur) { c.player.seekTo(it); poke++ }

                        Row(
                            Modifier.fillMaxWidth().background(Color(0xE6141414))
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            NetImage(item.icon, Modifier.size(width = 76.dp, height = 52.dp).clip(RoundedCornerShape(4.dp)))
                            Spacer(Modifier.width(14.dp))
                            Column(Modifier.weight(1f)) {
                                Text(item.name, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.SemiBold,
                                    maxLines = 1, modifier = Modifier.androidx.compose.foundation.basicMarquee(iterations = Int.MAX_VALUE))
                                Text(subtitleFor(item, c.isLive, epg, pos, dur), color = Pal.Blue, fontSize = 16.sp,
                                    maxLines = 1, modifier = Modifier.androidx.compose.foundation.basicMarquee(iterations = Int.MAX_VALUE))
                            }
                            if (c.isLive && epg.isNotEmpty()) BarButton(Icons.Filled.Schedule, "Programme guide") { showGuide = true }
                            if (!c.isLive) BarButton(Icons.Filled.Replay10, "Back 10 seconds") { seekBy(-10_000) }
                            BarButton(if (c.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (c.isPlaying) "Pause" else "Play", big = true) {
                                c.togglePlay(); poke++
                            }
                            if (!c.isLive) BarButton(Icons.Filled.Forward10, "Forward 10 seconds") { seekBy(10_000) }
                            BarButton(Icons.Filled.AspectRatio, "Aspect ratio", tint = Pal.Yellow) {
                                val (mode, label) = when (resize) {
                                    AspectRatioFrameLayout.RESIZE_MODE_FIT -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM to "Zoom"
                                    AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_FILL to "Stretch"
                                    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT to "Fit"
                                }
                                resize = mode; resizeLabel = label; poke++
                            }
                            BarButton(Icons.Filled.PictureInPictureAlt, "Picture in picture") { onPip() }
                            if (c.isLive && c.pid.isNotEmpty()) {
                                BarButton(Icons.Filled.Dashboard, if (showPresets) "Hide presets" else "Show presets",
                                    tint = if (showPresets) Pal.Red else Color.White) { presetsChoice = !showPresets || fullscreen; fullscreen = false; poke++ }
                            }
                            BarButton(Icons.Filled.Subtitles, "Subtitles and audio") { showTracks = true }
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

    if (showTracks) TracksDialog(c) { showTracks = false }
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
private fun BarButton(icon: ImageVector, desc: String, big: Boolean = false, tint: Color = Color.White, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(52.dp)) {
        Icon(icon, desc, tint = tint, modifier = Modifier.size(if (big) 36.dp else 28.dp))
    }
}

@Composable
private fun SeekRow(pos: Long, dur: Long, onSeek: (Long) -> Unit) {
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
                TrackOption("Off", textOff || text.none { it.isSelected }) {
                    c.player.trackSelectionParameters = params().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                }
                text.forEach { g ->
                    for (i in 0 until g.length) {
                        TrackOption(trackLabel(g.getTrackFormat(i), i), !textOff && g.isTrackSelected(i)) {
                            c.player.trackSelectionParameters = params()
                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
                                .build()
                        }
                    }
                }
                if (text.isEmpty()) Text("No subtitles in this stream.", color = Pal.Muted, fontSize = 14.sp, modifier = Modifier.padding(vertical = 6.dp))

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
private fun TrackOption(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick, colors = RadioButtonDefaults.colors(selectedColor = Pal.Red))
        Text(label, color = Color.White)
    }
}

@Composable
private fun GuideDialog(channel: String, epg: List<EpgEntry>, onDismiss: () -> Unit) {
    val now = nowSec()
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        title = { Text(channel, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(epg.filter { it.end > now }) { e ->
                    val onNow = e.start <= now
                    Column(Modifier.padding(vertical = 8.dp)) {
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
