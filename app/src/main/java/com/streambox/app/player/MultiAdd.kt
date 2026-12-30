package com.streambox.app.player

import android.app.Activity
import android.view.Gravity
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogWindowProvider
import com.streambox.app.Tv
import com.streambox.app.data.Alerts
import com.streambox.app.data.Category
import com.streambox.app.data.EpgEntry
import com.streambox.app.data.GuideCache
import com.streambox.app.data.LiveStream
import com.streambox.app.data.Preset
import com.streambox.app.data.Repo
import com.streambox.app.data.fmtTime
import com.streambox.app.data.nowSec
import com.streambox.app.notFocusedFirst
import com.streambox.app.rememberFocusMemory
import com.streambox.app.remoteTextField
import com.streambox.app.tvFocus
import com.streambox.app.tvRing
import com.streambox.app.ui.CAT_ALL
import com.streambox.app.ui.CAT_FAV
import com.streambox.app.ui.CAT_RECENT
import com.streambox.app.ui.ChannelMenu
import com.streambox.app.ui.EpgGuide
import com.streambox.app.ui.MenuDialog
import com.streambox.app.ui.MenuLine
import com.streambox.app.ui.Pal
import com.streambox.app.ui.RecordDialog
import com.streambox.app.ui.ShowHit
import com.streambox.app.ui.channelsIn
import com.streambox.app.ui.findShows
import com.streambox.app.ui.toggleFav
import com.streambox.app.ui.whenLabel
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable

/** A programme that takes over a place in multiscreen when it starts. */
@Serializable
data class NextShow(
    val channel: Preset, val title: String, val start: Long, val end: Long,
    /** Put off until then with "Keep watching". */
    val hold: Long = 0,
) {
    /** When it takes over. */
    val at get() = maxOf(start, hold)
}

/** How long before a switch it asks, and how long "Keep watching" puts it off, in seconds. */
const val ASK_BEFORE = 30L
const val HOLD_FOR = 15 * 60L

/** What multiscreen is showing: 2 to 4 places, some maybe empty. [big] is the one drawn larger, if any. */
@Serializable
data class MultiSetup(
    val channels: List<Preset?> = listOf(null, null), val sound: Int = 0, val big: Int? = null,
    /** What each place switches to next, if anything. */
    val next: List<NextShow?> = emptyList(),
    /** When each place last got something new, to know which is the oldest. */
    val since: List<Long> = emptyList(),
    /** Added to from the guide and not watched yet, so opening multiscreen goes straight to it. */
    val fresh: Boolean = false,
    /** Anything queued behind [next], soonest first. */
    val more: List<List<NextShow>> = emptyList(),
) {
    /** Everything queued for place [i], soonest first. */
    fun queue(i: Int): List<NextShow> = listOfNotNull(next.getOrNull(i)) + more.getOrElse(i) { emptyList() }
    fun withQueues(q: List<List<NextShow>>) = copy(next = q.map { it.firstOrNull() }, more = q.map { it.drop(1) })

    fun used(i: Int) = channels.getOrNull(i) != null || next.getOrNull(i) != null

    /** An open place, or the one that has gone longest without a change. */
    fun free(): Int = channels.indices.firstOrNull { !used(it) }
        ?: if (channels.size < MAX_SCREENS) channels.size else channels.indices.minBy { since.getOrElse(it) { 0L } }

    /**
     * Puts [ch] in place [i] now, or queues [show] there for when it starts. A channel that's already showing
     * trades places. A place keeps its queue whatever is showing in it.
     */
    fun put(i: Int, ch: Preset, show: NextShow?, at: Long = System.currentTimeMillis()): MultiSetup {
        val n = maxOf(channels.size, i + 1, 2)
        val c = MutableList(n) { channels.getOrNull(it) }
        val q = MutableList(n) { queue(it) }
        val s = MutableList(n) { since.getOrElse(it) { 0L } }
        if (show != null) q[i] = (q[i].filter { it.start != show.start } + show).sortedBy { it.start } else {
            val from = c.indexOfFirst { it?.id == ch.id }
            if (from >= 0 && from != i) { c[from] = c[i]; s[from] = s[i] }
            c[i] = ch
        }
        s[i] = at
        return copy(channels = c, since = s).withQueues(q)
    }

    fun unqueue(i: Int, show: NextShow) = withQueues(channels.indices.map { k -> if (k == i) queue(k) - show else queue(k) })

    /** What's about to take over from something that's showing, with its place. */
    fun asks(now: Long = nowSec()): List<Pair<Int, NextShow>> = channels.indices.mapNotNull { i ->
        if (channels[i] == null) return@mapNotNull null
        queue(i).lastOrNull { n -> now in (n.at - ASK_BEFORE) until n.at && n.end > now && channels.none { it?.id == n.channel.id } }?.let { i to it }
    }

    /** Keeps what's showing, and asks again later while [show] is still on. */
    fun hold(i: Int, show: NextShow, now: Long = nowSec()): MultiSetup {
        val until = minOf(maxOf(now, show.start) + HOLD_FOR, show.end)
        return withQueues(channels.indices.map { k -> queue(k).map { if (k == i && it == show) it.copy(hold = until) else it } })
    }

    /** Switches to [show] without waiting. */
    fun take(i: Int, show: NextShow): MultiSetup =
        put(i, show.channel, null).let { r -> r.withQueues(r.channels.indices.map { k -> if (k == i) r.queue(k).filter { it.start > show.start } else r.queue(k) }) }

    /** Switches places whose next programme has started, and forgets any that are already over. */
    fun due(now: Long = nowSec()): MultiSetup {
        if (channels.indices.none { i -> queue(i).any { it.at <= now } }) return this
        val c = channels.toMutableList()
        val s = MutableList(c.size) { since.getOrElse(it) { 0L } }
        val q = c.indices.map { i ->
            val (started, waiting) = queue(i).partition { it.at <= now }
            val n = started.lastOrNull { it.end > now }
            n?.let { if (c.none { it?.id == n.channel.id }) { c[i] = n.channel; s[i] = System.currentTimeMillis() } }
            waiting.filter { n == null || it.start > n.start } // no going back to an earlier one that was put off
        }
        return copy(channels = c, since = s).withQueues(q)
    }
}

/** One thing ticked for multiscreen: a channel, or a programme that starts later. */
class Pick(val ch: Preset, val show: NextShow? = null) {
    val key get() = ch.id + "|" + (show?.start ?: 0)
    val label get() = show?.let { "${it.title} · ${fmtTime(it.start)}" } ?: ch.name
}

fun LiveStream.preset() = Preset(id, name, icon)

/** [e] on [ch] if it hasn't started yet. What's on now is just the channel. */
fun laterShow(ch: LiveStream, e: EpgEntry?): NextShow? =
    e?.takeIf { it.start > nowSec() }?.let { NextShow(ch.preset(), it.title, it.start, it.end) }

fun ShowHit.entry(): EpgEntry? = if (timed) EpgEntry(title, "", start, end) else null

/**
 * Adds a channel or programme to multiscreen: asks where, or with quick = true uses an open place or the
 * oldest one. Works on [showing] when multiscreen is showing, otherwise on what it will open with.
 */
@Composable
fun rememberMultiAdd(pid: String, showing: MultiController? = null): (LiveStream, EpgEntry?, Boolean) -> Unit {
    val c = showing ?: Mini.multi?.takeIf { it.pid == pid } // in the small window counts too
    val ctx = LocalContext.current
    var asking by remember { mutableStateOf<Pick?>(null) }
    var placed by remember { mutableStateOf<Int?>(null) }
    fun setup() = c?.setup ?: (Repo.prefs.multi(pid) ?: MultiSetup()).due()
    fun put(i: Int, p: Pick) { if (c != null) c.put(i, p.ch, p.show) else Repo.prefs.saveMulti(pid, setup().put(i, p.ch, p.show).copy(fresh = true)) }
    fun said(i: Int, p: Pick) = p.show?.let { "Queued: place ${i + 1} switches to ${it.title} at ${fmtTime(it.start)}" } ?: "${p.ch.name} is in place ${i + 1}"

    asking?.let { p ->
        val at = placed
        if (at == null) PlaceDialog(setup(), p, onDismiss = { asking = null }, onOnly = if (c != null) null else ({
            Repo.prefs.saveMulti(pid, MultiSetup()); put(0, p); placed = 0
        })) { i ->
            put(i, p)
            if (c != null) { asking = null; if (p.show != null) Toast.makeText(ctx, said(i, p), Toast.LENGTH_LONG).show() } else placed = i
        } else AlertDialog(
            onDismissRequest = { asking = null },
            title = { Text("Added to multiscreen") },
            text = { Text(said(at, p) + if (p.show != null) ". Multiscreen has to be open then." else ".") },
            confirmButton = {
                TextButton(modifier = Modifier.tvFocus(rememberFocusMemory(), "watch", first = true), onClick = { asking = null; (ctx as? Activity)?.let { MultiActivity.open(it, pid) } }) { Text("Watch multiscreen", color = Pal.Red) }
            },
            dismissButton = { TextButton(onClick = { asking = null }) { Text("Keep looking") } },
        )
    }

    return { ch, e, quick ->
        val p = Pick(ch.preset(), laterShow(ch, e))
        if (!quick) { placed = null; asking = p } else {
            val s = setup()
            val there = if (p.show == null) s.channels.indexOfFirst { it?.id == ch.id } else s.channels.indices.indexOfFirst { k -> s.queue(k).any { it.channel.id == ch.id && it.start == p.show.start } }
            val i = if (there >= 0) there else s.free()
            if (there < 0) put(i, p)
            Toast.makeText(ctx, if (there >= 0) "Already in multiscreen, in place ${i + 1}" else said(i, p) + if (c == null) ". Open Multiscreen to watch." else "", Toast.LENGTH_LONG).show()
        }
    }
}

/** The screen in miniature: pick where [p] goes. */
@Composable
private fun PlaceDialog(s: MultiSetup, p: Pick, onDismiss: () -> Unit, onOnly: (() -> Unit)?, onPlace: (Int) -> Unit) {
    val mem = rememberFocusMemory()
    val n = if (s.channels.indices.any { !s.used(it) }) s.channels.size else minOf(s.channels.size + 1, MAX_SCREENS)
    val start = s.free()
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(16.dp), color = Color(0xFF1C1C1C)) {
            Column(Modifier.padding(16.dp)) {
                Text("Where should it go?", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                Text(p.show?.let { "${it.title}, ${p.ch.name}. That place switches at ${fmtTime(it.start)}." } ?: p.ch.name, color = Pal.Blue, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(10.dp))
                BoxWithConstraints(Modifier.widthIn(max = 420.dp).fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp)).background(Color.Black)) {
                    multiPlaces(n, null, maxWidth.value, maxHeight.value).forEachIndexed { i, r ->
                        val now = s.channels.getOrNull(i)?.name
                        val later = s.queue(i).takeIf { it.isNotEmpty() }?.joinToString("\nthen ") { "${fmtTime(it.start)} ${it.title}" }
                        Box(
                            Modifier.offset(r.x.dp, r.y.dp).size(r.w.dp, r.h.dp).padding(2.dp).background(if (now != null || later != null) Color(0xFF3A1518) else Color(0xFF2A2A2A))
                                .tvFocus(mem, "$i", first = i == start).semantics { contentDescription = "Place ${i + 1}" }.clickable { onPlace(i) }.padding(6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(listOfNotNull(now, later).joinToString("\nthen ").ifEmpty { "${i + 1} · Open" }, color = Color.White, fontSize = 13.sp, maxLines = 4, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.End) {
                    if (onOnly != null && s.channels.indices.any { s.used(it) }) TextButton(onClick = onOnly) { Text("Clear the others first") }
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                }
            }
        }
    }
}

// ---------- The two searches ----------

/** Channels or Programs. */
@Composable
fun SearchTabs(programs: Boolean, onChange: (Boolean) -> Unit) = Row(Modifier.padding(top = 6.dp)) {
    listOf(false to "Channels", true to "Programs").forEach { (v, name) ->
        Text(name, color = Color.White, fontSize = 15.sp, fontWeight = if (v == programs) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(end = 8.dp).tvRing(RoundedCornerShape(50)).clip(RoundedCornerShape(50)).background(if (v == programs) Pal.Red else Color(0xFF2A2A2A)).clickable { onChange(v) }.padding(horizontal = 16.dp, vertical = 7.dp))
    }
}

@Composable
fun PickerField(query: String, programs: Boolean, onChange: (String) -> Unit) = BasicTextField(
    query, onChange, singleLine = true, cursorBrush = SolidColor(Pal.Red), textStyle = TextStyle(color = Color.White, fontSize = 16.sp),
    modifier = Modifier.padding(vertical = 8.dp).fillMaxWidth().notFocusedFirst().remoteTextField().clip(RoundedCornerShape(8.dp)).background(Color(0xFF2A2A2A)).padding(10.dp),
    decorationBox = { inner -> Box { if (query.isEmpty()) Text(if (programs) "Search programs, such as world juniors" else "Search channels", color = Color(0xFF777777), fontSize = 16.sp); inner() } },
)

/** Programmes on now or later matching [query], by the same rule as the main search. Null while looking. */
@Composable
fun rememberShowHits(pid: String, live: List<LiveStream>?, query: String): List<ShowHit>? {
    val ctx = LocalContext.current
    val version by GuideCache.version.collectAsState()
    LaunchedEffect(pid) { if (GuideCache.ageHours(ctx, pid) == null) Alerts.scanNow(ctx, guide = true) }
    val hits by produceState<List<ShowHit>?>(emptyList(), live, query, version) {
        if (query.trim().length < 2) { value = emptyList(); return@produceState }
        value = null
        if (live == null) return@produceState
        delay(250)
        value = findShows(ctx, pid, live, query).take(300)
    }
    return hits
}

@Composable
fun ShowLine(h: ShowHit, modifier: Modifier = Modifier) = Column(modifier) {
    val on = h.timed && h.start <= nowSec()
    Text(h.title, color = Color.White, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    Text((if (!h.timed) "" else if (on) "On now · " else whenLabel(h.start) + " · ") + h.channel.name, color = if (on) Pal.Blue else Pal.Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
fun NoShows(query: String, looking: Boolean) = Text(
    Alerts.progress.collectAsState().value?.let { "$it. Programs appear here when it's done." } ?: if (looking) "Looking…" else if (query.trim().length < 2) "Type a team, show or event to see every channel it's on, now and later." else "Nothing on now or later matches \"${query.trim()}\".",
    color = Pal.Muted, fontSize = 14.sp, modifier = Modifier.padding(vertical = 16.dp),
)

// ---------- The guide under the pictures ----------

/** The guide, with multiscreen still playing above it. Choosing a channel puts it in place [target]. */
@Composable
fun MultiGuide(c: MultiController, target: Int, compact: Boolean, modifier: Modifier, onClose: () -> Unit) {
    val pid = c.pid
    val ctx = LocalContext.current
    val client = remember(pid) { Repo.client(pid) } ?: return
    val favs by remember(pid) { Repo.prefs.favoritesFlow(pid, "live") }.collectAsState(initial = Repo.prefs.favorites(pid, "live"))
    val data by produceState<Pair<List<LiveStream>, List<Category>>?>(null, pid) {
        value = runCatching { client.liveStreams() to client.liveCategories() }.getOrDefault(emptyList<LiveStream>() to emptyList())
    }
    var cat by remember { mutableStateOf(Repo.prefs.multiCategory(pid) ?: if (Repo.prefs.favorites(pid, "live").isEmpty()) CAT_ALL else CAT_FAV) }
    var pickCat by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf<Pair<LiveStream, EpgEntry?>?>(null) }
    var later by remember { mutableStateOf<Pair<LiveStream, EpgEntry>?>(null) }
    var record by remember { mutableStateOf<Pair<LiveStream, EpgEntry?>?>(null) }
    val add = rememberMultiAdd(pid, c)
    val own = Repo.prefs.ownCategories(pid)
    val names = listOf(CAT_ALL to "All channels", CAT_FAV to "Favourites", CAT_RECENT to "Recently watched") + own.map { it.id to it.name } + data?.second.orEmpty().map { it.id to it.name }
    val shown = remember(data, cat, favs) { channelsIn(pid, cat, data?.first.orEmpty(), favs, own.firstOrNull { it.id == cat }) }
    BackHandler { onClose() }

    Column(modifier.background(Color(0xFF0C0C0C))) {
        Row(Modifier.fillMaxWidth().height(if (compact) 34.dp else 38.dp).background(Pal.Bar), verticalAlignment = Alignment.CenterVertically) {
            Text((names.firstOrNull { it.first == cat }?.second ?: "All channels") + "  ▾", color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 220.dp).clickable { pickCat = true }.padding(horizontal = 12.dp, vertical = if (compact) 4.dp else 8.dp))
            Text("Choosing for place ${target + 1}" + if (Tv.on) "   ·   ⏩ another place   ·   ⏪ open or oldest place" else "", color = Pal.Yellow, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(horizontal = 8.dp))
            Text("Close guide", color = Pal.Blue, fontSize = 14.sp, modifier = Modifier.clickable(onClick = onClose).padding(horizontal = 12.dp, vertical = if (compact) 4.dp else 8.dp))
        }
        when {
            data == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Pal.Red) }
            shown.isEmpty() -> Text("No channels here. Choose another category above.", color = Pal.Muted, fontSize = 15.sp, modifier = Modifier.padding(20.dp))
            else -> key(cat) {
                EpgGuide(
                    pid = pid, channels = shown, client = client, favs = favs, listState = rememberLazyListState(), focus = rememberFocusMemory(),
                    onPlay = { i -> c.set(target.coerceIn(c.screens.indices), shown[i].preset()) },
                    onToggleFav = { toggleFav(ctx, pid, "live", it.id, it.name) },
                    onMenu = { ch, e -> menu = ch to e },
                    onAdd = add, compact = compact,
                    onLater = { ch, e -> later = ch to e },
                )
            }
        }
    }

    if (pickCat) AlertDialog(
        onDismissRequest = { pickCat = false }, title = { Text("Guide category") },
        text = { LazyColumn { items(names, key = { it.first }) { (id, name) -> MenuLine(name, if (id == cat) Pal.Blue else Color.White, first = id == cat) { pickCat = false; cat = id; Repo.prefs.setMultiCategory(pid, id) } } } },
        confirmButton = { TextButton(onClick = { pickCat = false }) { Text("Close") } },
    )
    menu?.let { (ch, e) -> ChannelMenu(pid, ch, e, onMulti = { menu = null; add(ch, e, false) }, onRecord = { menu = null; record = ch to e }) { menu = null } }
    record?.let { (ch, e) -> RecordDialog(pid, ch.id, ch.name, ch.icon, e) { record = null } }
    later?.let { (ch, e) ->
        val i = target.coerceIn(c.screens.indices)
        MenuDialog(e.title, { later = null }) {
            Text("${whenLabel(e.start)} – ${fmtTime(e.end)} · ${ch.name}", color = Pal.Blue, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 8.dp))
            MenuLine("Queue for place ${i + 1}, to switch when it starts", first = true) { later = null; c.put(i, ch.preset(), laterShow(ch, e)) }
            MenuLine("Choose another place") { later = null; add(ch, e, false) }
            MenuLine("Show this channel now") { later = null; c.set(i, ch.preset()) }
            MenuLine("Record") { later = null; record = ch to e }
        }
    }
}

/** What's queued for one place: OK or a tap takes something off. */
@Composable
fun QueueDialog(c: MultiController, i: Int, onAdd: () -> Unit, onDismiss: () -> Unit) {
    val s = c.screens.getOrNull(i) ?: return
    MenuDialog("Queue for place ${i + 1}", onDismiss) {
        Text(if (s.queue.isEmpty()) "Nothing queued. Add a program and this place switches to it when it starts." else "It asks just before each one starts, then switches unless you choose Keep watching. Multiscreen has to be open. Choose one to take it off.",
            color = Pal.Muted, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
        MenuLine("+  Add a program", Pal.Blue, first = true) { onAdd() }
        s.queue.forEach { x -> MenuLine("✕  ${whenLabel(x.start)}  ${x.title} · ${x.channel.name}" + if (x.hold > 0) " (put off to ${fmtTime(x.at)})" else "") { c.unqueue(i, x) } }
    }
}

/**
 * Shown just before a queued programme takes over. With no answer it switches by itself; closing this only
 * hides the question.
 */
@Composable
fun SwitchDialog(c: MultiController, asks: List<Pair<Int, NextShow>>, now: Long, onDismiss: () -> Unit) {
    val mem = rememberFocusMemory()
    Dialog(onDismissRequest = onDismiss) {
        (LocalView.current.parent as? DialogWindowProvider)?.window?.let { w ->
            SideEffect { w.setGravity(Gravity.BOTTOM); w.setDimAmount(0f) } // the game stays in view
        }
        Surface(shape = RoundedCornerShape(16.dp), color = Color(0xF01C1C1C), modifier = Modifier.padding(bottom = 12.dp)) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                asks.forEachIndexed { k, (i, x) ->
                    if (k > 0) Spacer(Modifier.height(10.dp))
                    Text("${x.title} ${if (x.start > now) "is about to start" else "is on"}, ${x.channel.name}", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text("Place ${i + 1} switches in ${(x.at - now).coerceAtLeast(0)} seconds. It's showing ${c.screens.getOrNull(i)?.channel?.name.orEmpty()}.", color = Pal.Blue, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Row(Modifier.padding(top = 6.dp)) {
                        Button(onClick = { c.hold(i, x) }, colors = ButtonDefaults.buttonColors(containerColor = Pal.Red, contentColor = Color.White), modifier = Modifier.tvRing(RoundedCornerShape(50)).tvFocus(mem, "keep$i", first = k == 0)) { Text("Keep watching") }
                        Spacer(Modifier.width(10.dp))
                        OutlinedButton(onClick = { c.take(i, x) }, modifier = Modifier.tvRing(RoundedCornerShape(50))) { Text("Switch now", color = Color.White) }
                    }
                }
                Text("Keep watching asks again in 15 minutes.", color = Pal.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            }
        }
    }
}
