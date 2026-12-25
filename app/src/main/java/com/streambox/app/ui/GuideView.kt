@file:kotlin.OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.streambox.app.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.streambox.app.data.EpgEntry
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
    channels: List<LiveStream>,
    client: XtreamClient,
    favs: Set<String>,
    listState: LazyListState,
    onPlay: (Int) -> Unit,
    onToggleFav: (LiveStream) -> Unit,
    onAlert: ((String) -> Unit)? = null,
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

    fun nowOffsetPx() = with(density) { (xOf(nowSec(), winStart) - 40.dp).roundToPx().coerceAtLeast(0) }
    LaunchedEffect(Unit) { h.scrollTo(nowOffsetPx()) }

    Column(Modifier.fillMaxSize()) {
        // Time bar
        Row(Modifier.fillMaxWidth().height(40.dp).background(Pal.Bar)) {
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
                        val label = if ((local.hour == 0 && local.minute == 0) || t == winStart) "${fmtDate(t, "EEE")} ${fmtTime(t)}" else fmtTime(t)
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
                    fav = ch.id in favs,
                    h = h,
                    winStart = winStart,
                    winEnd = winEnd,
                    totalWidth = totalWidth,
                    now = now,
                    onPlay = { onPlay(i) },
                    onLong = { onToggleFav(ch) },
                    onDetail = { e -> detail = i to e },
                )
            }
        }
    }

    detail?.let { (i, e) ->
        val ch = channels.getOrNull(i)
        AlertDialog(
            onDismissRequest = { detail = null },
            title = { Text(e.title) },
            text = {
                Column {
                    Text(
                        "${ch?.name ?: ""} · ${fmtDate(e.start, "EEE MMM d")} · ${fmtTime(e.start)} – ${fmtTime(e.end)}",
                        color = Pal.Blue, fontSize = 14.sp,
                    )
                    if (e.description.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(e.description, fontSize = 14.sp)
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
    fav: Boolean,
    h: ScrollState,
    winStart: Long,
    winEnd: Long,
    totalWidth: Dp,
    now: Long,
    onPlay: () -> Unit,
    onLong: () -> Unit,
    onDetail: (EpgEntry) -> Unit,
) {
    val hasEpg = !ch.epgChannelId.isNullOrBlank()
    val epg by produceState(if (hasEpg) client.cachedEpg(ch.id) else emptyList(), ch.id) {
        if (value == null) value = client.shortEpg(ch.id)
    }

    Row(Modifier.fillMaxWidth().height(ROW_HEIGHT)) {
        FocusCard(
            onClick = onPlay,
            onLongClick = onLong,
            modifier = Modifier.width(CHANNEL_WIDTH).fillMaxHeight().padding(2.dp),
            shape = RoundedCornerShape(6.dp),
        ) {
            Column(
                Modifier.fillMaxSize().padding(horizontal = 6.dp, vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                NetImage(ch.icon, Modifier.fillMaxWidth().height(34.dp), background = Color.Transparent)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (fav) {
                        Icon(Icons.Filled.Favorite, null, tint = Pal.Pink, modifier = Modifier.size(11.dp))
                        Spacer(Modifier.width(3.dp))
                    }
                    Text(ch.name, color = Color.White, fontSize = 11.sp, maxLines = 1, modifier = Modifier.androidx.compose.foundation.basicMarquee(iterations = Int.MAX_VALUE))
                }
            }
        }

        Box(Modifier.weight(1f).fillMaxHeight().horizontalScroll(h)) {
            Box(Modifier.width(totalWidth).fillMaxHeight()) {
                val shown = epg?.filter { it.end > winStart && it.start < winEnd }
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
                        Text("No guide information", color = Pal.Muted, fontSize = 13.sp)
                    }
                    else -> shown.forEach { e ->
                        val s = maxOf(e.start, winStart)
                        val en = minOf(e.end, winEnd)
                        val onNow = e.start <= now && e.end > now
                        Box(
                            Modifier
                                .offset(x = xOf(s, winStart))
                                .width(xOf(en, winStart) - xOf(s, winStart))
                                .fillMaxHeight()
                                .padding(2.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (onNow) NowFill else Pal.Card)
                                .clickable { if (onNow) onPlay() else onDetail(e) }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        ) {
                            Column {
                                Text(
                                    e.title,
                                    color = if (onNow) Pal.Blue else Color.White,
                                    fontSize = 14.sp,
                                    fontWeight = if (onNow) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1, modifier = Modifier.androidx.compose.foundation.basicMarquee(iterations = Int.MAX_VALUE),
                                )
                                Text(
                                    "${fmtTime(e.start)} – ${fmtTime(e.end)}",
                                    color = Pal.Muted, fontSize = 12.sp,
                                    maxLines = 1, overflow = TextOverflow.Clip,
                                )
                            }
                        }
                    }
                }
                NowLine(now, winStart)
            }
        }
    }
}
