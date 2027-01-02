package com.streambox.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.material.icons.filled.Tune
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
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.streambox.app.MainActivity
import com.streambox.app.Tv
import com.streambox.app.rememberFocusMemory
import com.streambox.app.tvFocus
import com.streambox.app.data.Backup
import com.streambox.app.data.BackupFile
import com.streambox.app.data.Downloads
import com.streambox.app.data.PairServer
import com.streambox.app.data.TvLink
import com.streambox.app.data.Subtitles
import com.streambox.app.data.Updates
import com.streambox.app.player.localItem
import com.streambox.app.player.recordingItem
import com.streambox.app.data.Recording
import com.streambox.app.data.Recordings
import androidx.compose.material.icons.filled.Stop
import kotlinx.coroutines.launch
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
    val mem = rememberFocusMemory()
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
                    itemsIndexed(shown, key = { _, ch -> ch.id }) { i, ch ->
                        FocusCard({ onOpen(ch.id) }, Modifier.tvFocus(mem, ch.id, i == 0).fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)) {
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
    val mem = rememberFocusMemory()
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
                                Modifier.tvFocus(mem, "${e.start}", e === past.first()).fillMaxWidth().clickable {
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
    val list by Repo.prefs.downloads.collectAsState()
    val progress by Repo.prefs.progress.collectAsState()
    var wifiOnly by remember { mutableStateOf(Repo.prefs.downloadsWifiOnly) }
    var pauseWatching by remember { mutableStateOf(Repo.prefs.pauseDownloadsWhileWatching) }
    var options by remember { mutableStateOf(false) }
    val recs = Repo.prefs.recordings.collectAsState().value.sortedWith(compareBy({ listOf("recording", "scheduled").indexOf(it.status).let { i -> if (i < 0) 9 else i } }, { if (it.status == "scheduled") it.start else -it.start }))
    val line = remember(list) { Downloads.pending(list).map { it.id } }
    val mem = rememberFocusMemory()
    Column(Modifier.fillMaxSize()) {
        AppBar("Downloads & recordings", onBack) {
            IconButton(onClick = { options = !options }) { Icon(Icons.Filled.Tune, "Download options", tint = if (options) Pal.Red else Color.White) }
        }
        if (options) {
            OptionRow("Download on Wi-Fi only", "Waits for Wi-Fi instead of using mobile data.", wifiOnly) { wifiOnly = it; Downloads.setWifiOnly(ctx, it) }
            OptionRow("Pause while I'm watching", "Most providers allow one connection at a time. Turn this off if yours allows more.", pauseWatching) {
                pauseWatching = it; Repo.prefs.pauseDownloadsWhileWatching = it
            }
        }
        if (list.isEmpty() && recs.isEmpty()) {
            MessageView(Icons.Filled.Download, "No downloads", if (Tv.on) "Open a movie or episode and choose Download to watch it offline." else "Open a movie or episode and tap Download to watch it offline.")
        } else {
            val subs by Subtitles.catchUp.collectAsState()
            val saved by Subtitles.saved.collectAsState()
            val without = remember(list, saved, subs) { Subtitles.missing().size }
            if (without > 0 || subs.busy || subs.note != null) Row(Modifier.padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (subs.busy) "Getting subtitles… ${subs.done} of ${subs.of}" else subs.note ?: if (without == 1) "1 download has no subtitles yet." else "$without downloads have no subtitles yet.",
                    color = Pal.Muted, fontSize = 14.sp, modifier = Modifier.weight(1f),
                )
                if (without > 0 && !subs.busy) {
                    Spacer(Modifier.width(12.dp))
                    OutlinedButton(onClick = { Subtitles.getAll(ctx) }) { Text("Get subtitles", color = Color.White) }
                }
            }
            LazyColumn(contentPadding = PaddingValues(vertical = 8.dp)) {
                itemsIndexed(recs, key = { _, r -> r.id }) { i, r -> RecordingRow(r, Modifier.tvFocus(mem, r.id, i == 0), progress.firstOrNull { it.same("", "local", r.id) && it.pos > 0 }) }
                itemsIndexed(list, key = { _, d -> d.id }) { i, d ->
                    val done = d.status == "done"
                    CardWithButton(
                        onClick = {
                            if (done) ctx.play("", listOf(localItem(d)), 0)
                            else if (Tv.on && d.status == "failed") Downloads.retry(ctx, d.id)
                        },
                        modifier = Modifier.tvFocus(mem, d.id, i == 0 && recs.isEmpty()),
                        vertical = 6.dp,
                        button = {
                            IconButton(onClick = { Downloads.remove(ctx, d.id) }) {
                                Icon(Icons.Filled.Delete, if (done) "Delete download" else "Cancel download", tint = Pal.Red)
                            }
                        },
                    ) { button ->
                        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            NetImage(d.icon, Modifier.width(54.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(6.dp)),
                                fallback = Icons.Filled.Movie, contentScale = ContentScale.Crop, background = Color(0xFF1A1A1A))
                            Spacer(Modifier.width(14.dp))
                            Column(Modifier.weight(1f)) {
                                Text(d.name, color = Color.White, fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Spacer(Modifier.height(4.dp))
                                when (d.status) {
                                    "done" -> {
                                        val p = progress.firstOrNull { it.same("", "local", d.id) && it.pos > 0 }
                                        Text("Ready · ${mb(d.total)}" + (if (remember(d.id, saved) { Subtitles.has(d) }) " · Subtitles" else "") + if (p != null) " · ${timeLeft(p)}" else "", color = Pal.Blue, fontSize = 13.sp)
                                    }
                                    "failed" -> {
                                        Text(d.error ?: "Download failed", color = Pal.Red, fontSize = 13.sp)
                                        if (Tv.on) Text("Press OK to retry", color = Pal.Blue, fontSize = 13.sp)
                                        else TextButton(onClick = { Downloads.retry(ctx, d.id) }, contentPadding = PaddingValues(0.dp)) {
                                            Text("Retry", color = Pal.Blue)
                                        }
                                    }
                                    "queued" -> {
                                        val ahead = line.indexOf(d.id)
                                        Text(
                                            if (ahead > 0) "Waiting · $ahead ahead of it" else if (wifiOnly && onMobileData(ctx)) "Waiting for Wi-Fi" else "Starting soon…",
                                            color = Pal.Muted, fontSize = 13.sp,
                                        )
                                    }
                                    else -> {
                                        if (d.total > 0) {
                                            LinearProgressIndicator(progress = { d.done.toFloat() / d.total }, color = Pal.Red, modifier = Modifier.fillMaxWidth())
                                        } else {
                                            LinearProgressIndicator(color = Pal.Red, modifier = Modifier.fillMaxWidth())
                                        }
                                        Text("${mb(d.done)} of ${if (d.total > 0) mb(d.total) else "?"}", color = Pal.Muted, fontSize = 12.sp)
                                        d.error?.let { Text(it, color = Pal.Yellow, fontSize = 12.sp) }
                                    }
                                }
                            }
                            if (done) Icon(Icons.Filled.PlayArrow, null, tint = Color.White)
                            button()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RecordingRow(r: Recording, modifier: Modifier, seen: com.streambox.app.data.ProgressItem?) {
    val ctx = LocalContext.current
    val busy = r.status == "recording"
    CardWithButton(
        onClick = { if (r.status == "done") ctx.play("", listOf(recordingItem(r)), 0) },
        modifier = modifier, vertical = 6.dp,
        button = {
            IconButton(onClick = { if (busy) Recordings.stop(r.id) else Recordings.remove(ctx, r.id) }) {
                if (busy) Icon(Icons.Filled.Stop, "Stop recording", tint = Color.White) else Icon(Icons.Filled.Delete, "Delete recording", tint = Pal.Red)
            }
        },
    ) { button ->
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            NetImage(r.icon, Modifier.size(width = 64.dp, height = 48.dp).clip(RoundedCornerShape(6.dp)))
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(r.title, color = Color.White, fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("${r.channel} · ${fmtDate(r.start, "EEE MMM d")} ${fmtTime(r.start)}", color = Pal.Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                when (r.status) {
                    "recording" -> Text("● Recording until ${fmtTime(r.end)} · ${mb(r.bytes)}", color = Pal.Red, fontSize = 13.sp)
                    "scheduled" -> Text("Will record until ${fmtTime(r.end)}", color = Pal.Yellow, fontSize = 13.sp)
                    "done" -> Text("Recorded · ${mb(r.bytes)}" + if (seen != null) " · ${timeLeft(seen)}" else "", color = Pal.Blue, fontSize = 13.sp)
                }
                r.error?.let { Text(it, color = if (r.status == "failed") Pal.Red else Pal.Yellow, fontSize = 12.sp) }
            }
            if (r.status == "done") Icon(Icons.Filled.PlayArrow, null, tint = Color.White)
            button()
        }
    }
}

private fun onMobileData(ctx: android.content.Context) =
    ctx.getSystemService(android.net.ConnectivityManager::class.java).isActiveNetworkMetered

@Composable
private fun OptionRow(title: String, detail: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!on) }.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 16.sp)
            Text(detail, color = Pal.Muted, fontSize = 12.sp)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = on, onCheckedChange = if (Tv.on) null else onChange, colors = SwitchDefaults.colors(checkedTrackColor = Pal.Red))
    }
}

private fun mb(bytes: Long) = if (bytes >= 1_000_000_000) String.format("%.1f GB", bytes / 1e9) else String.format("%.0f MB", bytes / 1e6)

// ---------- Settings ----------

@Composable
fun SettingsScreen(onBack: () -> Unit, onPair: () -> Unit, onFireTv: () -> Unit) {
    val mem = rememberFocusMemory()
    var format by remember { mutableStateOf(Repo.prefs.liveFormat) }
    var use24h by remember { mutableStateOf(Repo.prefs.use24h) }
    var cleared by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        AppBar("Settings", onBack)
        Header("Live TV stream format")
        listOf("m3u8" to "HLS (.m3u8) — recommended", "ts" to "MPEG-TS (.ts) — try if channels won't start").forEach { (v, label) ->
            Row(
                Modifier.tvFocus(mem, v, v == "m3u8").fillMaxWidth().clickable { format = v; Repo.prefs.liveFormat = v }.padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = format == v, onClick = if (Tv.on) null else ({ format = v; Repo.prefs.liveFormat = v }),
                    modifier = if (Tv.on) Modifier.padding(12.dp) else Modifier,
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
            Switch(checked = use24h, onCheckedChange = if (Tv.on) null else ({ use24h = it; Repo.prefs.use24h = it }),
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
        val ctx = LocalContext.current
        if (Tv.on) TvSetupSection(onPair) else {
            Header("Fire TV")
            Row(Modifier.padding(horizontal = 20.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Put Streambox on a Fire TV, or update it there, straight from this phone.", color = Pal.Muted, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(12.dp))
                OutlinedButton(onClick = onFireTv) { Text("Install on a Fire TV", color = Color.White) }
            }
            BackupSection()
        }
        SubtitlesSection()
        Header("About")
        val version = remember {
            runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"
        }
        UpdateRow(version)
        var weak by remember { mutableStateOf(Repo.prefs.weakWifi) }
        OptionRow("Weak Wi-Fi", "Plays live channels about 20 to 30 seconds behind, so short dropouts don't freeze the picture. Goals come that much later, and alerts or messages may tell you first.", weak) { weak = it; Repo.prefs.weakWifi = it }
        var mini by remember { mutableStateOf(Repo.prefs.miniPlayer) }
        OptionRow("Keep playing when you go back", "Leaves what you're watching in a small window. It goes on using your provider's connections until you stop it.", mini) { mini = it; Repo.prefs.miniPlayer = it }
        if (!Tv.on) {
            var auto by remember { mutableStateOf(Repo.prefs.autoUpdate) }
            if (Updates.canSelfUpdate(ctx)) OptionRow("Update automatically", "Downloads new versions on Wi-Fi and installs them while you're not using the app.", auto) { auto = it; Repo.prefs.autoUpdate = it }
        }
        Text(
            "Streambox plays streams from an Xtream Codes compatible service you already subscribe to. It doesn't include any channels or content of its own.",
            color = Pal.Muted, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun UpdateRow(version: String) {
    val ctx = LocalContext.current
    val get = rememberUpdateAction()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    val newer by Updates.newer.collectAsState()
    Row(Modifier.padding(horizontal = 20.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Version $version", color = Color.White, fontSize = 16.sp)
            Text(newer?.let { "Version 1.0.$it is out" } ?: result ?: "", color = if (newer != null) Pal.Blue else Pal.Muted, fontSize = 13.sp)
        }
        Spacer(Modifier.width(12.dp))
        if (newer != null) Button(onClick = get, colors = ButtonDefaults.buttonColors(containerColor = Pal.Red)) { Text(if (Tv.on) "How to update" else if (Updates.canSelfUpdate(ctx)) "Install" else "Download") }
        else OutlinedButton(enabled = !busy, onClick = {
            busy = true
            scope.launch {
                result = try {
                    Updates.check(ctx)
                    "You're up to date"
                } catch (e: Exception) {
                    "Couldn't check: ${friendlyError(e)}"
                }
                busy = false
            }
        }) { Text(if (busy) "Checking…" else "Check for updates", color = Color.White) }
    }
}

/** Fire TV has no file picker, so setup comes straight from the phone instead of a backup file. */
@Composable
private fun TvSetupSection(onPair: () -> Unit) {
    Header("Your phone")
    Row(Modifier.padding(horizontal = 20.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Copy your profiles, favourites, presets and alerts from Streambox on your phone, or type a login there.",
            color = Pal.Muted, fontSize = 14.sp, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(12.dp))
        OutlinedButton(onClick = onPair) { Text("Set up from your phone", color = Color.White) }
    }
    var phones by remember { mutableStateOf(Repo.prefs.linkedPhones.values.toList()) }
    val ctx = LocalContext.current
    val address = remember { PairServer.localAddress(ctx) }
    Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("To pick things on your phone and play them here, press the cast button in Streambox on your phone while this app is open.",
                color = Pal.Muted, fontSize = 14.sp)
            Text("This ${Tv.name}'s address: ${address ?: "no network"}" + (if (TvLink.port != TvLink.PORT) ":${TvLink.port}" else "") +
                if (phones.isEmpty()) "" else "\nPhones that can control it: ${phones.joinToString(", ")}", color = Color.White, fontSize = 14.sp)
        }
        if (phones.isNotEmpty()) {
            Spacer(Modifier.width(12.dp))
            OutlinedButton(onClick = { Repo.prefs.forgetPhones(); phones = emptyList() }) { Text("Forget phones", color = Color.White) }
        }
    }
}

@Composable
private fun BackupSection() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    var found by remember { mutableStateOf<BackupFile?>(null) }

    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch {
            failed = false
            message = try { Backup.save(ctx, uri); "Backup saved" } catch (e: Exception) { failed = true; "Couldn't save the backup: ${friendlyError(e)}" }
        }
    }
    val opener = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try { found = Backup.read(ctx, uri); message = null } catch (e: Exception) { failed = true; message = friendlyError(e) }
        }
    }

    Header("Backup")
    Column(Modifier.padding(horizontal = 20.dp, vertical = 4.dp)) {
        Text(
            "Saves your profiles, favourites, presets, alerts, watch progress and settings to a file, for a new phone or a reinstall. " +
                "Downloads aren't included. The file contains your IPTV login, so keep it private.",
            color = Pal.Muted, fontSize = 14.sp,
        )
        Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = { runCatching { saver.launch(Backup.fileName()) } }) { Text("Save backup", color = Color.White) }
            OutlinedButton(onClick = { runCatching { opener.launch(arrayOf("application/json", "application/octet-stream", "text/plain")) } }) { Text("Restore", color = Color.White) }
        }
        message?.let { Text(it, color = if (failed) Pal.Red else Pal.Blue, fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp)) }
    }

    found?.let { b ->
        val names = Backup.profilesIn(b).orEmpty().joinToString(", ") { it.name }
        AlertDialog(
            onDismissRequest = { found = null },
            title = { Text("Restore this backup?") },
            text = { Text("From ${fmtDate(b.created / 1000)}, with: $names.\n\nIt replaces the profiles, favourites, presets, alerts, watch progress and settings in the app now. Downloads stay.") },
            confirmButton = { TextButton(onClick = {
                found = null
                restoreAndRestart(ctx, b)
            }) { Text("Restore", color = Pal.Red) } },
            dismissButton = { TextButton(onClick = { found = null }) { Text("Cancel") } },
        )
    }
}

/** Restores, then starts again from the first screen with the restored settings. */
fun restoreAndRestart(ctx: android.content.Context, b: BackupFile) {
    Backup.restore(ctx, b)
    ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
}

@Composable
private fun Header(text: String) {
    Text(text, color = Pal.Red, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = 20.dp, top = 24.dp, bottom = 8.dp))
}

/** The language to find subtitles in, and an account for more of them a day. */
@Composable
private fun SubtitlesSection() {
    var lang by remember { mutableStateOf(Repo.prefs.subsLang) }
    var user by remember { mutableStateOf(Repo.prefs.subsUser) }
    var choosing by remember { mutableStateOf(false) }
    var signing by remember { mutableStateOf(false) }
    Header("Subtitles")
    LineRow("Find subtitles for movies and shows", if (!Subtitles.ready) "Not set up in this version yet" else if (lang.isEmpty()) "Off" else Subtitles.nameOf(lang)) { choosing = true }
    if (lang.isNotEmpty() && Subtitles.ready) LineRow("OpenSubtitles account", user.ifEmpty { "None. 5 downloads a day, or 20 with a free account." }) { signing = true }
    if (choosing) MenuDialog("Find subtitles in", { choosing = false }) {
        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
            (listOf("" to "Off") + Subtitles.languages).forEach { (k, n) ->
                Text(n, color = if (k == lang) Pal.Blue else Color.White, fontSize = 17.sp, modifier = Modifier.fillMaxWidth().clickable { lang = k; Repo.prefs.subsLang = k; choosing = false }.padding(12.dp))
            }
        }
    }
    if (signing) SubsAccountDialog(user) { user = Repo.prefs.subsUser; signing = false }
}

@Composable
private fun LineRow(title: String, detail: String, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 10.dp)) {
        Text(title, color = Color.White, fontSize = 16.sp)
        Text(detail, color = Pal.Muted, fontSize = 13.sp)
    }
}

@Composable
private fun SubsAccountDialog(now: String, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    var user by remember { mutableStateOf(now) }
    var word by remember { mutableStateOf("") }
    var said by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("OpenSubtitles account") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Free at opensubtitles.com. It's kept on this device, and sent to your TV when you set that up from your phone.", color = Pal.Muted, fontSize = 13.sp)
                OutlinedTextField(user, { user = it }, label = { Text("Username") }, singleLine = true)
                OutlinedTextField(word, { word = it }, label = { Text("Password") }, singleLine = true, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password))
                said?.let { Text(it, color = Pal.Yellow, fontSize = 14.sp) }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && user.isNotBlank() && word.isNotEmpty(), onClick = {
                busy = true; said = "Signing in…"
                scope.launch {
                    try { Subtitles.check(user.trim(), word); Repo.prefs.setSubsAccount(user.trim(), word); onDone() }
                    catch (e: Subtitles.Trouble) { said = e.message } catch (e: java.io.IOException) { said = "Couldn't reach OpenSubtitles" }
                    busy = false
                }
            }) { Text("Sign in", color = Pal.Red) }
        },
        dismissButton = { TextButton(onClick = { if (now.isNotEmpty()) Repo.prefs.setSubsAccount("", ""); onDone() }) { Text(if (now.isNotEmpty()) "Sign out" else "Cancel") } },
    )
}
