package com.streambox.app.ui

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.streambox.app.data.AlertAlarms
import com.streambox.app.rememberFocusMemory
import com.streambox.app.remoteLongPress
import com.streambox.app.tvFocus
import com.streambox.app.data.Alerts
import com.streambox.app.data.EpgEntry
import com.streambox.app.data.GuideCache
import com.streambox.app.data.LiveStream
import com.streambox.app.data.Repo
import com.streambox.app.data.SeriesItem
import com.streambox.app.data.VodStream
import com.streambox.app.data.fmtDate
import com.streambox.app.data.fmtTime
import com.streambox.app.data.nowSec
import com.streambox.app.player.PlayItem
import com.streambox.app.player.play
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** A programme from the guide, with every channel showing it at that time. */
private class ShowHit(val title: String, val start: Long, val end: Long, val channels: List<LiveStream>)

private class Results(
    val query: String,
    val channels: List<LiveStream>,
    val shows: List<ShowHit>,
    val movies: List<VodStream>,
    val series: List<SeriesItem>,
)

/** Items whose name has every word; names that start with the search come first. */
fun <T> searchByName(list: List<T>, words: List<String>, name: (T) -> String): List<T> {
    if (words.isEmpty()) return emptyList()
    val whole = words.joinToString(" ")
    return list.filter { i -> words.all { name(i).contains(it, ignoreCase = true) } }
        .sortedBy { i -> val n = name(i); if (n.startsWith(whole, true)) 0 else if (n.contains(whole, true)) 1 else 2 }
}

private const val SHORT = 3
private const val LONG = 200

@Composable
fun SearchScreen(pid: String, onBack: () -> Unit, onMovie: (String) -> Unit, onSeries: (String) -> Unit) {
    val client = remember(pid) { Repo.client(pid) } ?: return
    val ctx = LocalContext.current
    val askNotifications = rememberNotificationAsk()
    var query by rememberSaveable { mutableStateOf("") }
    var open by rememberSaveable { mutableStateOf("") } // the section showing all its results
    val listState = rememberLazyListState()
    var detail by remember { mutableStateOf<ShowHit?>(null) }
    val mem = rememberFocusMemory()
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(listState.isScrollInProgress) { if (listState.isScrollInProgress) keyboard?.hide() }

    // Each list loads on its own, so a slow or missing one doesn't hold up the others.
    val live by produceState<List<LiveStream>?>(null, client) { value = runCatching { client.liveStreams() }.getOrDefault(emptyList()) }
    val movies by produceState<List<VodStream>?>(null, client) { value = runCatching { client.vodStreams() }.getOrDefault(emptyList()) }
    val series by produceState<List<SeriesItem>?>(null, client) { value = runCatching { client.series() }.getOrDefault(emptyList()) }
    val guideVersion by GuideCache.version.collectAsState()
    val hasGuide = remember(guideVersion) { GuideCache.ageHours(ctx, pid) != null }
    LaunchedEffect(pid) { if (!hasGuide) Alerts.scanNow(ctx, guide = true) }

    val results by produceState<Results?>(null, query, live, movies, series, guideVersion) {
        val words = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (query.trim().length < 2) { value = null; return@produceState }
        delay(250) // wait for a pause in typing
        value = withContext(Dispatchers.Default) {
            val byEpg = live.orEmpty().filter { !it.epgChannelId.isNullOrBlank() }.groupBy { it.epgChannelId!!.lowercase() }
            val shows = GuideCache.search(ctx, pid, words)
                .groupBy { it.title.lowercase() to it.start }.values
                .map { g -> ShowHit(g[0].title, g[0].start, g[0].end, g.flatMap { byEpg[it.channel].orEmpty() }.distinctBy { it.id }) }
                .filter { it.channels.isNotEmpty() }.take(LONG)
            Results(
                query.trim(),
                searchByName(live.orEmpty(), words) { it.name }.take(LONG),
                shows,
                searchByName(movies.orEmpty(), words) { it.name }.take(LONG),
                searchByName(series.orEmpty(), words) { it.name }.take(LONG),
            )
        }
    }

    fun watch(chans: List<LiveStream>, i: Int) {
        val fmt = Repo.prefs.liveFormat
        ctx.play(pid, chans.map { PlayItem("live", it.id, it.name, it.icon, client.liveUrl(it.id, fmt), favType = "live") }, i)
    }

    Column(Modifier.fillMaxSize()) {
        AppBar(title = null, onBack = onBack, titleContent = { SearchField(query) { query = it; open = "" } }) {
            if (query.isNotEmpty()) IconButton(onClick = { query = ""; open = "" }) {
                Icon(Icons.Filled.Close, "Clear search", tint = Color.White)
            }
        }
        val loading = live == null || movies == null || series == null
        if (loading && query.isNotBlank()) LinearProgressIndicator(color = Pal.Red, trackColor = Pal.Bar, modifier = Modifier.fillMaxWidth())
        val r = results
        when {
            r == null -> MessageView(Icons.Filled.Search, "Search everything", "Channels, movies, series, and what's coming up on TV.")
            r.channels.isEmpty() && r.shows.isEmpty() && r.movies.isEmpty() && r.series.isEmpty() ->
                if (loading) Box(Modifier.fillMaxSize()) else MessageView(Icons.Filled.Search, "Nothing matches \"${r.query}\"",
                    if (hasGuide) null else "The programme guide is still downloading, so TV listings aren't included yet.")
            else -> LazyColumn(state = listState, contentPadding = PaddingValues(bottom = 32.dp)) {
                item(key = "alert") {
                    TextButton(onClick = {
                        val added = Repo.prefs.addTopic(com.streambox.app.data.Topic(label = r.query, query = r.query))
                        if (added) { Alerts.scanNow(ctx); askNotifications() }
                        Toast.makeText(ctx, if (added) "You'll get an alert whenever \"${r.query}\" is on, on any channel" else "Already on your alert list", Toast.LENGTH_LONG).show()
                    }, modifier = Modifier.padding(start = 8.dp, top = 8.dp)) { Text("🔔  Alert me whenever \"${r.query}\" is on", color = Pal.Blue, fontSize = 15.sp) }
                }
                section("On TV", r.shows, open, { open = it }, { "${it.title}|${it.start}" }) { h ->
                    val on = h.start <= nowSec()
                    ResultRow(Modifier.tvFocus(mem, "t${h.title}|${h.start}"), h.channels[0].icon, Icons.Filled.Tv, false, h.title,
                        (if (on) "On now" else whenLabel(h.start)) + " · " + h.channels[0].name +
                            if (h.channels.size > 1) " +${h.channels.size - 1} more" else "",
                        subtitleColor = if (on) Pal.Blue else Pal.Muted) { if (on) watch(h.channels, 0) else detail = h }
                }
                section("Channels", r.channels, open, { open = it }, { it.id }) { ch ->
                    ResultRow(Modifier.tvFocus(mem, "c${ch.id}").remoteLongPress({ toggleFav(ctx, pid, "live", ch.id, ch.name) }, fav = true), ch.icon, Icons.Filled.Tv, false, ch.name, null) { watch(listOf(ch), 0) }
                }
                section("Movies", r.movies, open, { open = it }, { it.id }) { m ->
                    ResultRow(Modifier.tvFocus(mem, "m${m.id}").remoteLongPress({ toggleFav(ctx, pid, "movie", m.id, m.name) }, fav = true), m.icon, Icons.Filled.Movie, true, m.name, m.rating?.toDoubleOrNull()?.takeIf { it > 0 }?.let { "★ $it" }) { onMovie(m.id) }
                }
                section("Series", r.series, open, { open = it }, { it.id }) { s ->
                    ResultRow(Modifier.tvFocus(mem, "s${s.id}").remoteLongPress({ toggleFav(ctx, pid, "series", s.id, s.name) }, fav = true), s.cover, Icons.Filled.Movie, true, s.name, s.rating?.toDoubleOrNull()?.takeIf { it > 0 }?.let { "★ $it" }) { onSeries(s.id) }
                }
                if (!hasGuide) item {
                    Text("The programme guide is still downloading, so TV listings aren't included yet.", color = Pal.Muted, fontSize = 13.sp,
                        modifier = Modifier.padding(20.dp))
                }
            }
        }
    }

    detail?.let { h ->
        val ch = h.channels[0]
        AlertDialog(
            onDismissRequest = { detail = null },
            title = { Text(h.title) },
            text = { Text("${whenLabel(h.start)} – ${fmtTime(h.end)}\n" + h.channels.take(6).joinToString(", ") { it.name }, color = Pal.Blue, fontSize = 14.sp) },
            confirmButton = {
                TextButton(onClick = {
                    val added = AlertAlarms.toggleEvent(ctx, pid, ch, EpgEntry(h.title, "", h.start, h.end))
                    if (added) askNotifications()
                    Toast.makeText(ctx, if (added) "You'll be notified 15 min before it starts" else "Removed from your alerts", Toast.LENGTH_SHORT).show()
                    detail = null
                }) { Text("Alert me", color = Pal.Blue) }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { detail = null; watch(h.channels, 0) }) { Text("Watch channel", color = Pal.Red) }
                    TextButton(onClick = { detail = null }) { Text("Close") }
                }
            },
        )
    }
}

private fun whenLabel(start: Long) = "${fmtDate(start, "EEE")} ${fmtTime(start)}"

private fun <T> LazyListScope.section(
    name: String, list: List<T>, open: String, setOpen: (String) -> Unit, key: (T) -> String, row: @Composable (T) -> Unit,
) {
    if (list.isEmpty()) return
    val all = open == name
    item(key = "h_$name") {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(name, color = Pal.Red, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            if (list.size > SHORT) TextButton(onClick = { setOpen(if (all) "" else name) }) {
                Text(if (all) "Show fewer" else "Show all ${if (list.size >= LONG) "$LONG+" else list.size}", color = Pal.Blue)
            } else Spacer(Modifier.height(40.dp))
        }
    }
    items(if (all) list else list.take(SHORT), key = { "$name|${key(it)}" }) { row(it) }
}

@Composable
private fun ResultRow(
    modifier: Modifier, image: String?, fallback: ImageVector, poster: Boolean, title: String, subtitle: String?,
    subtitleColor: Color = Pal.Muted, onClick: () -> Unit,
) {
    Row(
        modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NetImage(
            image,
            (if (poster) Modifier.size(width = 40.dp, height = 58.dp) else Modifier.size(width = 58.dp, height = 40.dp)).clip(RoundedCornerShape(5.dp)),
            fallback = fallback, contentScale = if (poster) ContentScale.Crop else ContentScale.Fit, background = Color(0xFF1A1A1A),
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) Text(subtitle, color = subtitleColor, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
