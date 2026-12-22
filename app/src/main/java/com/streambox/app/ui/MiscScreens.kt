package com.streambox.app.ui

import android.app.DownloadManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.streambox.app.data.Downloads
import com.streambox.app.data.Repo
import com.streambox.app.data.fmtDate
import com.streambox.app.data.fmtTime
import com.streambox.app.data.nowSec
import com.streambox.app.player.PlayItem
import com.streambox.app.player.play
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

// ---------- Replay (catch-up) ----------

@Composable
fun ReplayChannelsScreen(pid: String, onBack: () -> Unit, onOpen: (String) -> Unit) {
    val client = remember(pid) { Repo.client(pid) } ?: return
    val loader = rememberLoader(pid) { client.liveStreams().filter { it.hasArchive } }
    var query by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    val searchTitle: (@Composable RowScope.() -> Unit)? =
        if (searching) { { SearchField(query) { query = it } } } else null

    Column(Modifier.fillMaxSize()) {
        AppBar("Replay", onBack, titleContent = searchTitle) {
            IconButton(onClick = { if (searching) { searching = false; query = "" } else searching = true }) {
                Icon(if (searching) Icons.Filled.Close else Icons.Filled.Search, "Search", tint = Color.White)
            }
        }
        LoaderBody(loader) { all ->
            val shown = remember(all, query) { all.filter { query.isBlank() || it.name.contains(query.trim(), true) } }
            if (all.isEmpty()) {
                MessageView(Icons.Filled.History, "No catch-up channels", "Your provider doesn't offer replay on any channel.")
            } else {
                LazyColumn(contentPadding = PaddingValues(vertical = 8.dp)) {
                    items(shown, key = { it.id }) { ch ->
                        FocusCard({ onOpen(ch.id) }, Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)) {
                            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                NetImage(ch.icon, Modifier.size(60.dp).clip(RoundedCornerShape(4.dp)))
                                Spacer(Modifier.width(16.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(ch.name, color = Color.White, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${ch.archiveDays} days of catch-up", color = Pal.Blue, fontSize = 14.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ReplayGuideScreen(pid: String, streamId: String, onBack: () -> Unit) {
    val client = remember(pid) { Repo.client(pid) } ?: return
    val ctx = LocalContext.current
    val loader = rememberLoader(pid, streamId) {
        val ch = client.liveStreams().firstOrNull { it.id == streamId } ?: error("Channel not found")
        val now = nowSec()
        val oldest = now - ch.archiveDays.coerceAtLeast(1) * 86_400L
        ch to client.fullEpg(streamId).filter { it.end <= now && it.start >= oldest }.sortedByDescending { it.start }
    }
    Column(Modifier.fillMaxSize()) {
        AppBar(loader.value?.first?.name ?: "Replay", onBack)
        LoaderBody(loader) { (ch, past) ->
            if (past.isEmpty()) {
                MessageView(Icons.Filled.History, "Nothing to replay", "There's no programme guide for the past few days on this channel.")
            } else {
                val byDay = remember(past) { past.groupBy { fmtDate(it.start, "EEEE, MMM d") } }
                LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                    byDay.forEach { (day, entries) ->
                        item(key = "h_$day") {
                            Text(day, color = Pal.Muted, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(start = 20.dp, top = 18.dp, bottom = 6.dp))
                        }
                        items(entries, key = { "${it.start}" }) { e ->
                            Column(
                                Modifier.fillMaxWidth().clickable {
                                    val minutes = ((e.end - e.start) / 60).coerceAtLeast(1)
                                    ctx.play(pid, listOf(
                                        PlayItem("replay", ch.id, e.title, ch.icon, client.timeshiftUrl(ch.id, e.start, minutes), subtitle = "${ch.name} · ${fmtDate(e.start, "MMM d")} ${fmtTime(e.start)}")
                                    ), 0)
                                }.padding(horizontal = 20.dp, vertical = 12.dp)
                            ) {
                                Text("${fmtTime(e.start)} – ${fmtTime(e.end)}", color = Pal.Blue, fontSize = 14.sp)
                                Text(e.title, color = Color.White, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (e.description.isNotBlank()) {
                                    Text(e.description, color = Pal.Muted, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------- Downloads ----------

@Composable
fun DownloadsScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var list by remember { mutableStateOf(emptyList<Downloads.Status>()) }
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(tick) {
        while (true) {
            list = withContext(Dispatchers.IO) { Downloads.query(ctx) }
            delay(1000)
        }
    }
    Column(Modifier.fillMaxSize()) {
        AppBar("Downloads", onBack)
        if (list.isEmpty()) {
            MessageView(Icons.Filled.Download, "No downloads", "Open a movie or episode and tap Download to watch it offline.")
        } else {
            LazyColumn(contentPadding = PaddingValues(vertical = 8.dp)) {
                items(list, key = { it.record.downloadId }) { d ->
                    val done = d.status == DownloadManager.STATUS_SUCCESSFUL
                    FocusCard(
                        onClick = {
                            if (done && d.localUri != null) {
                                ctx.play("", listOf(PlayItem("local", d.record.downloadId.toString(), d.record.name, d.record.icon, d.localUri)), 0)
                            }
                        },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                    ) {
                        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            NetImage(d.record.icon, Modifier.width(54.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(6.dp)),
                                fallback = Icons.Filled.Movie, contentScale = ContentScale.Crop, background = Color(0xFF1A1A1A))
                            Spacer(Modifier.width(14.dp))
                            Column(Modifier.weight(1f)) {
                                Text(d.record.name, color = Color.White, fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Spacer(Modifier.height(4.dp))
                                when (d.status) {
                                    DownloadManager.STATUS_SUCCESSFUL -> Text("Ready · ${mb(d.total)}", color = Pal.Blue, fontSize = 13.sp)
                                    DownloadManager.STATUS_FAILED -> Text("Failed — the provider may not allow downloads", color = Pal.Red, fontSize = 13.sp)
                                    DownloadManager.STATUS_PAUSED -> Text("Paused (waiting for network)", color = Pal.Muted, fontSize = 13.sp)
                                    -1 -> Text("Removed", color = Pal.Muted, fontSize = 13.sp)
                                    else -> {
                                        val p = if (d.total > 0) d.done.toFloat() / d.total else 0f
                                        LinearProgressIndicator(progress = { p }, color = Pal.Red, modifier = Modifier.fillMaxWidth())
                                        Text("${mb(d.done)} of ${if (d.total > 0) mb(d.total) else "?"}", color = Pal.Muted, fontSize = 12.sp)
                                    }
                                }
                            }
                            if (done) Icon(Icons.Filled.PlayArrow, null, tint = Color.White)
                            IconButton(onClick = { Downloads.remove(ctx, d.record.downloadId); tick++ }) {
                                Icon(Icons.Filled.Delete, "Delete download", tint = Pal.Red)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun mb(bytes: Long) = if (bytes >= 1_000_000_000) String.format("%.1f GB", bytes / 1e9) else String.format("%.0f MB", bytes / 1e6)

// ---------- Settings ----------

@Composable
fun SettingsScreen(onBack: () -> Unit) {
    var format by remember { mutableStateOf(Repo.prefs.liveFormat) }
    var use24h by remember { mutableStateOf(Repo.prefs.use24h) }
    var cleared by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        AppBar("Settings", onBack)
        Header("Live TV stream format")
        listOf("m3u8" to "HLS (.m3u8) — recommended", "ts" to "MPEG-TS (.ts) — try if channels won't start").forEach { (v, label) ->
            Row(
                Modifier.fillMaxWidth().clickable { format = v; Repo.prefs.liveFormat = v }.padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = format == v, onClick = { format = v; Repo.prefs.liveFormat = v },
                    colors = RadioButtonDefaults.colors(selectedColor = Pal.Red))
                Text(label, color = Color.White, fontSize = 16.sp)
            }
        }
        Header("Display")
        Row(
            Modifier.fillMaxWidth().clickable { use24h = !use24h; Repo.prefs.use24h = use24h }.padding(horizontal = 20.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("24-hour clock in the guide", color = Color.White, fontSize = 16.sp, modifier = Modifier.weight(1f))
            Switch(checked = use24h, onCheckedChange = { use24h = it; Repo.prefs.use24h = it },
                colors = SwitchDefaults.colors(checkedTrackColor = Pal.Red))
        }
        Header("Data")
        Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (cleared) "Channel and movie lists will reload." else "Reload channel, movie and series lists from the server.",
                color = Pal.Muted, fontSize = 14.sp, modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(12.dp))
            OutlinedButton(onClick = { Repo.clearCaches(); cleared = true }) { Text("Refresh", color = Color.White) }
        }
        Header("About")
        Text(
            "Streambox plays streams from an Xtream Codes compatible service you already subscribe to. It doesn't include any channels or content of its own.",
            color = Pal.Muted, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun Header(text: String) {
    Text(text, color = Pal.Red, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = 20.dp, top = 24.dp, bottom = 8.dp))
}
