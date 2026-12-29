@file:kotlin.OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.streambox.app.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.text.style.TextAlign
import kotlin.math.roundToInt
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.ui.platform.LocalContext
import com.streambox.app.data.AlertAlarms
import com.streambox.app.data.Alerts
import com.streambox.app.data.GuideCache
import com.streambox.app.data.Repo
import com.streambox.app.data.channelEvent
import com.streambox.app.data.isShow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.streambox.app.FocusMemory
import com.streambox.app.Tv
import com.streambox.app.data.EpgEntry
import com.streambox.app.remoteLongPress
import com.streambox.app.multiKeys
import com.streambox.app.tvFocus
import com.streambox.app.data.LiveStream
import com.streambox.app.data.XtreamClient
import com.streambox.app.data.fmtDate
import com.streambox.app.data.fmtTime
import com.streambox.app.data.nowSec
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val DP_PER_MINUTE = 4f        // 30 minutes = 120 dp
private const val WINDOW_HOURS = 24
private val ROW_HEIGHT = 72.dp
private val CHANNEL_WIDTH = 112.dp
private val NowFill = Color(0xFF243447)

private fun xOf(t: Long, winStart: Long): Dp = ((t - winStart) / 60f * DP_PER_MINUTE).dp

/**
 * TV-guide grid: channels down the left, time across the top. Every row shares one horizontal
 * scroll position, so swiping any row (or the time bar) moves the whole guide through time.
 */
@Composable
fun EpgGuide(
    pid: String,
    channels: List<LiveStream>,
    client: XtreamClient,
    favs: Set<String>,
    listState: LazyListState,
    focus: FocusMemory,
    onPlay: (Int) -> Unit,
    onToggleFav: (LiveStream) -> Unit,
    onMenu: (LiveStream, EpgEntry?) -> Unit,
    onAlert: ((String) -> Unit)? = null,
    /** Adds to multiscreen; true means without asking where. */
    onAdd: ((LiveStream, EpgEntry?, Boolean) -> Unit)? = null,
    /** Choosing something that hasn't started, instead of its details. */
    onLater: ((LiveStream, EpgEntry) -> Unit)? = null,
    /** Lower rows without logos, for when there's little height. */
    compact: Boolean = false,
) {
    val now by produceState(nowSec()) {
        while (true) { delay(30_000); value = nowSec() }
    }
    // Window starts half an hour before the current half hour.
    val winStart = remember { (nowSec() / 1800) * 1800 - 1800 }
    val winEnd = winStart + WINDOW_HOURS * 3600L
    val totalWidth = xOf(winEnd, winStart)
    val h = rememberScrollState()
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    var detail by remember { mutableStateOf<Pair<Int, EpgEntry>?>(null) }
    var record by remember { mutableStateOf<Pair<LiveStream, EpgEntry>?>(null) }
    val ctx = LocalContext.current
    val askNotifications = rememberNotificationAsk()

    // The saved full guide (from the alerts download) reaches further ahead than per-channel requests.
    val guideVersion by GuideCache.version.collectAsState()
    val epgIds = remember(channels) { channels.mapNotNull { it.epgChannelId?.lowercase() }.toSet() }
    val saved by produceState<Map<String, List<EpgEntry>>?>(null, epgIds, guideVersion) {
        value = GuideCache.load(ctx, pid, epgIds)
    }
    LaunchedEffect(pid) {
        val age = GuideCache.ageHours(ctx, pid)
        if (age == null || age >= 10) Alerts.scanNow(ctx, guide = true)
    }
    val events by Repo.prefs.eventAlerts.collectAsState()

    fun nowOffsetPx() = with(density) { (xOf(nowSec(), winStart) - 40.dp).roundToPx().coerceAtLeast(0) }
    LaunchedEffect(Unit) { h.scrollTo(nowOffsetPx()) }

    Column(Modifier.fillMaxSize()) {
        // Time bar
        Row(Modifier.fillMaxWidth().height(if (compact) 30.dp else 40.dp).background(Pal.Bar)) {
            Box(
                Modifier.width(CHANNEL_WIDTH).fillMaxHeight()
                    .clickable { scope.launch { h.animateScrollTo(nowOffsetPx()) } },
                contentAlignment = Alignment.Center,
            ) {
                Text("Jump to now", color = Pal.Blue, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            }
            Box(Modifier.weight(1f).fillMaxHeight().horizontalScroll(h)) {
                Box(Modifier.width(totalWidth).fillMaxHeight()) {
                    var t = winStart
                    while (t < winEnd) {
                        val local = java.time.Instant.ofEpochSecond(t).atZone(java.time.ZoneId.systemDefault())
                        val label = when {
                            t == winStart -> "${fmtDate(t, "EEE")} ${com.streambox.app.data.fmtTimeZone(t)}"
                            local.hour == 0 && local.minute == 0 -> "${fmtDate(t, "EEE")} ${fmtTime(t)}"
                            else -> fmtTime(t)
                        }
                        Text(
                            label, color = Pal.Muted, fontSize = 13.sp,
                            modifier = Modifier.align(Alignment.CenterStart).offset(x = xOf(t, winStart) + 6.dp),
                        )
                        t += 1800
                    }
                    NowLine(now, winStart)
                }
            }
        }

        LazyColumn(state = listState, modifier = Modifier.weight(1f)) {
            itemsIndexed(channels, key = { _, c -> c.id }) { i, ch ->
                GuideRow(
                    ch = ch,
                    client = client,
                    saved = if (saved == null) null else saved!![ch.epgChannelId?.lowercase()].orEmpty(),
                    isSaved = { e -> events.any { it.isShow(pid, e) } },
                    onToggleEvent = { e ->
                        val added = AlertAlarms.toggleEvent(ctx, pid, ch, e)
                        if (added) askNotifications()
                        android.widget.Toast.makeText(
                            ctx,
                            if (added) "You'll be notified 15 min before ${e.title}" else "Removed from your alerts",
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    },
                    fav = ch.id in favs,
                    compact = compact,
                    cell = Modifier.tvFocus(focus, ch.id, i == 0),
                    h = h,
                    winStart = winStart,
                    winEnd = winEnd,
                    totalWidth = totalWidth,
                    now = now,
                    onPlay = { onPlay(i) },
                    onLong = { e -> onMenu(ch, e) },
                    onFav = { onToggleFav(ch) },
                    onDetail = { e -> if (onLater != null && e.start > nowSec()) onLater(ch, e) else detail = i to e },
                    onAdd = onAdd?.let { f -> { e, quick -> f(ch, e, quick) } },
                )
            }
        }
    }

    record?.let { (ch, e) -> RecordDialog(pid, ch.id, ch.name, ch.icon, e) { record = null } }

    detail?.let { (i, e) ->
        val ch = channels.getOrNull(i)
        AlertDialog(
            onDismissRequest = { detail = null },
            title = { Text(e.title) },
            text = {
                Column {
                    Text(
                        "${ch?.name ?: ""} · ${fmtDate(e.start, "EEE MMM d")} · ${fmtTime(e.start)} – ${com.streambox.app.data.fmtTimeZone(e.end)}",
                        color = Pal.Blue, fontSize = 14.sp,
                    )
                    if (e.description.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(e.description, fontSize = 14.sp)
                    }
                    if (ch != null && e.end > nowSec()) {
                        RecordButton { detail = null; record = ch to e }
                        if (onAdd != null) TextButton(onClick = { detail = null; onAdd(ch, e, false) }, contentPadding = PaddingValues(vertical = 8.dp)) { Text("Add to multiscreen", color = Color.White, fontSize = 16.sp) }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { detail = null; onPlay(i) }) { Text("Watch channel", color = Pal.Red) }
            },
            dismissButton = {
                Row {
                    if (onAlert != null) {
                        TextButton(onClick = { onAlert(e.title); detail = null }) { Text("Alert me", color = Pal.Blue) }
                    }
                    TextButton(onClick = { detail = null }) { Text("Close") }
                }
            },
        )
    }
}

@Composable
private fun BoxScope.NowLine(now: Long, winStart: Long) {
    Box(
        Modifier.align(Alignment.CenterStart).offset(x = xOf(now, winStart))
            .width(2.dp).fillMaxHeight().background(Pal.Red)
    )
}

@Composable
private fun GuideRow(
    ch: LiveStream,
    client: XtreamClient,
    saved: List<EpgEntry>?,          // null = saved guide still loading
    isSaved: (EpgEntry) -> Boolean,
    onToggleEvent: (EpgEntry) -> Unit,
    fav: Boolean,
    compact: Boolean,
    cell: Modifier,
    h: ScrollState,
    winStart: Long,
    winEnd: Long,
    totalWidth: Dp,
    now: Long,
    onPlay: () -> Unit,
    onLong: (EpgEntry?) -> Unit,
    onFav: () -> Unit,
    onDetail: (EpgEntry) -> Unit,
    onAdd: ((EpgEntry?, Boolean) -> Unit)?,
) {
    val hasEpg = !ch.epgChannelId.isNullOrBlank()
    val density = LocalDensity.current
    // Sports channels without a guide have the game in their name
    val event = remember(ch.name, now / 3600) { channelEvent(ch.name) }
    val epg by produceState(
        if (!hasEpg) emptyList() else saved?.takeIf { it.isNotEmpty() } ?: client.cachedGuide(ch.id),
        ch.id, saved,
    ) {
        if (!hasEpg) return@produceState
        if (!saved.isNullOrEmpty()) { value = saved; return@produceState }
        if (saved == null) return@produceState // wait for the saved guide before asking the server
        if (value == null) value = client.guideEpg(ch.id)
    }

    Row(Modifier.fillMaxWidth().height(if (compact) 56.dp else ROW_HEIGHT)) {
        FocusCard(
            onClick = onPlay,
            onLongClick = { onLong(null) },
            onFav = onFav,
            modifier = cell.multiKeys(onAdd?.let { f -> { quick -> f(null, quick) } }).width(CHANNEL_WIDTH).fillMaxHeight().padding(2.dp),
            shape = RoundedCornerShape(6.dp),
        ) {
            Column(
                Modifier.fillMaxSize().padding(horizontal = 6.dp, vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                if (!compact) NetImage(ch.icon, Modifier.fillMaxWidth().height(34.dp), background = Color.Transparent)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (fav) {
                        Icon(Icons.Filled.Favorite, null, tint = Pal.Pink, modifier = Modifier.size(11.dp))
                        Spacer(Modifier.width(3.dp))
                    }
                    Text(
                        if (event != null && epg?.isEmpty() == true) event.label else ch.name, color = Color.White, fontSize = 11.sp, lineHeight = 12.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                    )
                }
            }
        }

        // With a remote, a programme that's partly showing stays put; otherwise moving down to one that
        // began hours ago would drag the whole guide back in time.
        val keepPx = with(density) { 96.dp.toPx() }
        val steady = remember(keepPx) {
            object : BringIntoViewSpec {
                override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
                    val visible = minOf(offset + size, containerSize) - maxOf(offset, 0f)
                    return when {
                        visible >= minOf(size, keepPx) -> 0f
                        offset > 0 -> offset - containerSize * 0.25f
                        else -> offset + size - minOf(size, containerSize * 0.5f)
                    }
                }
            }
        }
        CompositionLocalProvider(LocalBringIntoViewSpec provides if (Tv.on) steady else LocalBringIntoViewSpec.current) {
        Box(Modifier.weight(1f).fillMaxHeight().horizontalScroll(h)) {
            Box(Modifier.width(totalWidth).fillMaxHeight()) {
                val guide = epg?.filter { it.end > winStart && it.start < winEnd }
                val timed = event?.entry?.takeIf { it.end > winStart && it.start < winEnd - 1800 }
                val fromName = guide != null && guide.isEmpty() && timed != null
                val shown = if (fromName) listOf(timed!!) else guide
                if (fromName) Box( // the rest of the bar still plays the channel
                    Modifier.fillMaxSize().padding(2.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xFF181818))
                        .then(if (Tv.on) Modifier else Modifier.clickable(onClick = onPlay)),
                )
                if (fromName && timed!!.start > now) Box( // a later game is off to the right, so name it here too
                    Modifier.width(xOf(maxOf(timed.start, winStart), winStart)).fillMaxHeight().padding(horizontal = 10.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Column(Modifier.padding(start = with(density) { h.value.toDp() }).widthIn(max = 460.dp)) {
                        Text(timed.title, color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("Starts at ${fmtTime(timed.start)}", color = Pal.Muted, fontSize = 12.sp, maxLines = 1)
                    }
                }
                when {
                    shown == null -> Box(
                        Modifier.fillMaxSize().padding(2.dp).clip(RoundedCornerShape(6.dp))
                            .background(Color(0xFF181818)).clickable(onClick = onPlay)
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Text("Loading guide…", color = Color(0xFF777777), fontSize = 13.sp)
                    }
                    shown.isEmpty() -> Box(
                        Modifier.fillMaxSize().padding(2.dp).clip(RoundedCornerShape(6.dp))
                            .background(Pal.Card).clickable(onClick = onPlay)
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        // Stays in view as the guide scrolls
                        Column(Modifier.offset { IntOffset(h.value, 0) }.widthIn(max = 460.dp)) {
                            val game = event?.title.orEmpty()
                            if (game.isNotEmpty()) {
                                SlidingText(game, Color.White, 15.sp, fontWeight = FontWeight.SemiBold)
                                Text(event?.start?.let { fmtDate(it, "EEE MMM d") + " · " + fmtTime(it) } ?: "From the channel name", color = Pal.Muted, fontSize = 12.sp)
                            } else Text(if (event != null) "Nothing scheduled" else "No guide information", color = Pal.Muted, fontSize = 13.sp)
                        }
                    }
                    else -> shown.forEach { e ->
                        val s = maxOf(e.start, winStart)
                        val en = minOf(e.end, winEnd)
                        val onNow = e.start <= now && e.end > now
                        val startPx = with(density) { xOf(s, winStart).toPx() }
                        val widthPx = with(density) { (xOf(en, winStart) - xOf(s, winStart)).toPx() }
                        val minLabelPx = with(density) { 96.dp.toPx() }
                        val touch = remember(e.start) { MutableInteractionSource() }
                        val focused by touch.collectIsFocusedAsState()
                        Box(
                            Modifier
                                // With a remote, going right from the channel starts at what's on now
                                .then(if (Tv.on && e.end <= now) Modifier.focusProperties { canFocus = false } else Modifier)
                                .remoteLongPress(if (e.start > now) ({ onToggleEvent(e) }) else ({ onLong(e) }), onFav = if (e.start > now) ({ onToggleEvent(e) }) else onFav)
                                .multiKeys(onAdd?.let { f -> { quick -> f(e, quick) } })
                                .offset(x = xOf(s, winStart))
                                .width(xOf(en, winStart) - xOf(s, winStart))
                                .fillMaxHeight()
                                .padding(2.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (onNow) NowFill else Pal.Card)
                                .combinedClickable(touch, LocalIndication.current, onLongClick = if (Tv.on) null else ({ onLong(e) })) { if (onNow) onPlay() else onDetail(e) }
                                .padding(horizontal = 8.dp, vertical = if (compact) 3.dp else 6.dp),
                        ) {
                            // Keep the title in view when the programme began off-screen to the left.
                            if (e.start > now && widthPx >= minLabelPx * 0.75f) {
                                val on = isSaved(e)
                                Icon(
                                    if (on) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                                    if (on) "Remove alert for ${e.title}" else "Alert me for ${e.title}",
                                    tint = if (on) Pal.Pink else Color(0xFF8A8A8A),
                                    modifier = Modifier.align(Alignment.TopEnd).offset(x = 6.dp, y = (-4).dp)
                                        .clip(RoundedCornerShape(50))
                                        .then(if (Tv.on) Modifier else Modifier.clickable { onToggleEvent(e) })
                                        .padding(4.dp).size(16.dp),
                                )
                            }
                            Column(
                                Modifier
                                    .padding(end = if (e.start > now) 18.dp else 0.dp)
                                    .offset {
                                        val stick = (h.value - startPx).coerceIn(0f, (widthPx - minLabelPx).coerceAtLeast(0f))
                                        IntOffset(stick.roundToInt(), 0)
                                    }
                                    .widthIn(max = 300.dp)
                            ) {
                                SlidingText(
                                    e.title,
                                    color = if (onNow) Pal.Blue else Color.White,
                                    fontSize = 14.sp,
                                    fontWeight = if (onNow) FontWeight.SemiBold else FontWeight.Normal,
                                    moving = !Tv.on || focused,
                                )
                                SlidingText("${fmtTime(e.start)} – ${fmtTime(e.end)}", Pal.Muted, 12.sp, moving = !Tv.on || focused)
                            }
                        }
                    }
                }
                NowLine(now, winStart)
            }
        }
        }
    }
}
