package com.streambox.app.player

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.streambox.app.data.GuideCache
import com.streambox.app.data.LiveStream
import com.streambox.app.data.Repo
import com.streambox.app.data.SameShow
import com.streambox.app.data.nowSec
import com.streambox.app.ui.Pal
import kotlinx.coroutines.delay
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * What goes on playing in a small window after you back out of a channel or multiscreen. The players are
 * handed over still running, so nothing is reopened on the way out or back in.
 */
object Mini {
    var multi by mutableStateOf<MultiController?>(null)
        private set
    var single by mutableStateOf<PlayerController?>(null)
        private set
    val on get() = multi != null || single != null

    fun put(c: MultiController) {
        stop()
        c.fill(null)
        multi = c
    }

    fun put(c: PlayerController) {
        stop()
        c.onPlayingChanged = { if (c.casting) android.os.Handler(android.os.Looper.getMainLooper()).post { if (single === c) stop() } } // it moved to a TV
        c.onSleep = { stop() }
        single = c
    }

    fun takeMulti() = multi.also { multi = null }
    fun takeSingle() = single.also { single = null }

    /** Ends what's playing and closes its connections to the provider. */
    fun stop() {
        asleep = false
        multi?.stop()
        multi = null
        single?.release()
        single = null
        hangUp()
    }

    /** Closes connections that were being kept in case they're needed again. */
    fun hangUp() { thread { runCatching { Repo.http.connectionPool.evictAll() } } }

    // ---------- Leaving the app and coming back ----------

    private var asleep = false
    private var wasPlaying = false

    /** Another app is open or the screen is off: let go of the streams, but remember them. */
    fun sleep() {
        if (!on || asleep) return
        asleep = true
        multi?.stop()
        single?.let { it.saveProgress(); wasPlaying = it.player.playWhenReady; if (it.isLive) it.letGo() else it.player.stop(); it.visible = false }
    }

    fun wake() {
        if (!asleep) return
        asleep = false
        multi?.start()
        single?.let {
            it.visible = true
            if (!it.isLive) { it.player.prepare(); it.player.playWhenReady = wasPlaying }
        }
    }

    /** Back to full size. */
    fun open(ctx: Context) {
        val m = multi
        if (m != null) ctx.startActivity(Intent(ctx, MultiActivity::class.java).putExtra("pid", m.pid))
        else if (single != null) ctx.startActivity(Intent(ctx, PlayerActivity::class.java).putExtra("resume", true))
    }
}

/**
 * A player's own connections, so they can be hung up the moment it's done with them. The player closes them
 * itself, but only a little later, and a provider would count the old channel and the new one at once.
 */
class StreamCalls(private val http: okhttp3.OkHttpClient) : okhttp3.Call.Factory {
    private val open = ArrayList<okhttp3.Call>()
    override fun newCall(request: okhttp3.Request): okhttp3.Call =
        http.newCall(request).also { c -> synchronized(open) { open.removeAll { it.isCanceled() }; if (open.size > 40) open.subList(0, 20).clear(); open += c } }
    fun hangUp() = synchronized(open) { open.forEach { it.cancel() }; open.clear() }
}

/** Runs [c]'s queue while it's on screen anywhere, and asks before each switch. Returns the time, once a second. */
@Composable
fun rememberQueueClock(c: MultiController): Long {
    var now by remember { mutableLongStateOf(nowSec()) }
    var hidden by remember { mutableStateOf(emptyList<NextShow>()) } // questions closed without an answer
    LaunchedEffect(c) { while (true) { c.due(); now = nowSec(); delay(1000) } }
    val asks = c.setup.asks(now).filter { it.second !in hidden }
    if (asks.isNotEmpty()) SwitchDialog(c, asks, now) { hidden = hidden + asks.map { it.second } }
    return now
}

@OptIn(UnstableApi::class)
@Composable
private fun Picture(p: ExoPlayer, modifier: Modifier) = AndroidView(
    factory = { ctx ->
        PlayerView(ctx).apply {
            useController = false
            isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            setShutterBackgroundColor(android.graphics.Color.BLACK)
        }
    },
    update = { it.player = p }, onRelease = { it.player = null }, modifier = modifier,
)

/** Every picture that's playing, laid out as it is at full size. */
@Composable
private fun Pictures(modifier: Modifier) {
    val m = Mini.multi
    val s = Mini.single
    BoxWithConstraints(modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black)) {
        if (m != null) {
            val places = multiPlaces(m.screens.size, m.big, maxWidth.value, maxHeight.value)
            m.screens.forEachIndexed { i, sc ->
                key(sc.key) {
                    val r = places[i]
                    Box(Modifier.offset(r.x.dp, r.y.dp).size(r.w.dp, r.h.dp).padding(1.dp).then(if (i == m.sound) Modifier.border(1.dp, Pal.Blue) else Modifier), contentAlignment = Alignment.Center) {
                        sc.player?.let { Picture(it, Modifier.fillMaxSize().padding(1.dp)) }
                        if (sc.player == null || sc.error != null) Text(sc.error?.let { "Not playing" } ?: sc.next?.title ?: "", color = Pal.Muted, fontSize = 10.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        } else if (s != null) {
            Picture(s.player, Modifier.fillMaxSize())
            if (s.error != null) Text("Not playing", color = Pal.Muted, fontSize = 13.sp, modifier = Modifier.align(Alignment.Center))
        }
    }
}

private fun title(): String {
    val m = Mini.multi ?: return Mini.single?.current?.name.orEmpty()
    val names = m.screens.mapNotNull { it.channel?.name }
    val first = m.screens.getOrNull(m.sound)?.channel?.name ?: names.firstOrNull() ?: "Multiscreen"
    return if (names.size > 1) "$first + ${names.size - 1} more" else first
}

/** Keeps the queue going and the screen on while the small window is up. */
@Composable
private fun MiniUpkeep() {
    val m = Mini.multi
    if (m != null) {
        rememberQueueClock(m)
        if (m.screens.none { it.used }) SideEffect { Mini.stop() }
    }
    val view = LocalView.current
    DisposableEffect(Unit) { view.keepScreenOn = true; onDispose { view.keepScreenOn = false } }
}

/** On a phone: a small window over whatever you're browsing. Drag it anywhere; tap it for full size. */
@Composable
fun MiniWindow() {
    if (!Mini.on) return
    val ctx = LocalContext.current
    MiniUpkeep()
    var off by remember { mutableStateOf(Offset.Zero) } // from the bottom right corner
    var size by remember { mutableStateOf(IntSize.Zero) }
    BoxWithConstraints(Modifier.fillMaxSize().padding(12.dp)) {
        val w = constraints.maxWidth; val h = constraints.maxHeight
        fun keepIn(o: Offset) = Offset(o.x.coerceIn(-(w - size.width).coerceAtLeast(0).toFloat(), 0f), o.y.coerceIn(-(h - size.height).coerceAtLeast(0).toFloat(), 0f))
        Column(
            Modifier.align(Alignment.BottomEnd).offset { keepIn(off).let { IntOffset(it.x.roundToInt(), it.y.roundToInt()) } }
                .width(minOf(maxWidth * 0.62f, 320.dp)).onSizeChanged { size = it }
                .clip(RoundedCornerShape(10.dp)).background(Color(0xFF1E1E1E)).border(1.dp, Color(0xFF3A3A3A), RoundedCornerShape(10.dp))
                .pointerInput(w, h) { detectDragGestures { change, d -> change.consume(); off = keepIn(off + d) } }
        ) {
            Pictures(Modifier.semantics { contentDescription = "Playing now, open full screen" }.clickable { Mini.open(ctx) })
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title(), color = Color.White, fontSize = 13.sp, maxLines = 1, modifier = Modifier.weight(1f).padding(start = 10.dp).basicMarquee(iterations = Int.MAX_VALUE))
                if ((Mini.multi?.screens?.size ?: 0) > 1) IconButton(onClick = { Mini.multi?.swapNext() }, modifier = Modifier.size(42.dp)) { Icon(Icons.Filled.SwapHoriz, "Swap pictures", tint = Color.White) }
                IconButton(onClick = { Mini.open(ctx) }, modifier = Modifier.size(42.dp)) { Icon(Icons.Filled.OpenInFull, "Full screen", tint = Color.White, modifier = Modifier.size(20.dp)) }
                IconButton(onClick = { Mini.stop() }, modifier = Modifier.size(42.dp)) { Icon(Icons.Filled.PowerSettingsNew, "Stop and disconnect", tint = Pal.Red) }
            }
        }
    }
}

/** On a TV: a panel beside the lists, reached by pressing Right past the end of them. */
@Composable
fun MiniPanel(modifier: Modifier) {
    if (!Mini.on) return
    val ctx = LocalContext.current
    MiniUpkeep()
    Column(modifier.padding(start = 16.dp)) {
        Text("Playing now", color = Pal.Muted, fontSize = 13.sp, modifier = Modifier.padding(bottom = 6.dp))
        Pictures(Modifier)
        Text(title(), color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(vertical = 8.dp))
        val stop = remember { FocusRequester() }
        // Up from the top goes round to Stop, as there can be a long list on the way down
        PanelButton("Full screen", modifier = Modifier.focusProperties { up = stop }) { Mini.open(ctx) }
        AlsoOn(Modifier.weight(1f, fill = false))
        if ((Mini.multi?.screens?.size ?: 0) > 1) PanelButton("Swap pictures") { Mini.multi?.swapNext() }
        PanelButton("Stop and disconnect", Pal.Red, Modifier.focusRequester(stop)) { Mini.stop() }
    }
}

/** Every channel with the same thing on as the one you're hearing. Choosing one puts it in the small picture. */
@Composable
private fun AlsoOn(modifier: Modifier) {
    val ctx = LocalContext.current
    val m = Mini.multi; val s = Mini.single
    val pid = m?.pid ?: s?.pid ?: return
    val (id, name) = (if (m != null) m.screens.getOrNull(m.sound)?.channel?.let { it.id to it.name } else s?.current?.takeIf { it.kind == "live" }?.let { it.id to it.name }) ?: return
    val version by GuideCache.version.collectAsState()
    var minute by remember { mutableLongStateOf(nowSec() / 60) }
    LaunchedEffect(Unit) { while (true) { delay(5000); minute = nowSec() / 60 } }
    var looked by remember { mutableStateOf(false) }
    val found by produceState<List<LiveStream>?>(null, pid, id, version, minute) { value = SameShow.find(ctx, pid, id, name); looked = true }
    val list = found?.takeIf { l -> l.any { it.id == id } } ?: emptyList()
    val note = when {
        !looked -> "Looking for other channels…"
        found == null -> "No guide for this channel"
        list.size < 2 -> "Not on any other channel"
        else -> "On ${list.size} channels"
    }
    Column(modifier.padding(bottom = 6.dp)) {
        Text(note, color = Pal.Muted, fontSize = 13.sp, modifier = Modifier.padding(start = 2.dp, top = 2.dp, bottom = 4.dp))
        if (list.size > 1) LazyColumn(Modifier.clip(RoundedCornerShape(8.dp)).background(Color(0xFF1A1A1A))) {
            items(list, key = { it.id }) { ch ->
                val on = ch.id == id
                Row(Modifier.fillMaxWidth().clickable {
                    if (on) Mini.open(ctx)
                    else if (m != null) m.put(m.sound, ch.preset(), null)
                    else Repo.client(pid)?.let { s?.playItem(PlayItem("live", ch.id, ch.name, ch.icon, it.liveUrl(ch.id, Repo.prefs.liveFormat), favType = "live")) }
                }.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(ch.name, color = if (on) Pal.Blue else Color.White, fontSize = 14.sp, maxLines = 1, modifier = Modifier.weight(1f).basicMarquee(iterations = Int.MAX_VALUE))
                    if (on) Icon(Icons.Filled.PlayArrow, "Playing here", tint = Pal.Blue, modifier = Modifier.padding(start = 6.dp).size(16.dp))
                }
            }
        }
    }
}

@Composable
private fun PanelButton(text: String, color: Color = Color.White, modifier: Modifier = Modifier, onClick: () -> Unit) = Text(
    text, color = color, fontSize = 16.sp,
    modifier = modifier.padding(bottom = 6.dp).fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Color(0xFF242424)).clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 11.dp),
)

/** Whether backing out of [a] should leave the picture in the small window: there has to be a page behind it to show it on. */
fun keepsPlaying(a: Activity) = Repo.prefs.miniPlayer && !a.isTaskRoot && !(a is PlayerActivity && MultiActivity.active != null)
