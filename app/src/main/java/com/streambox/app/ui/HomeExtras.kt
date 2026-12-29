package com.streambox.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.Movie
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
import com.streambox.app.Tv
import com.streambox.app.data.ProgressItem
import com.streambox.app.data.Repo
import com.streambox.app.data.Updates
import com.streambox.app.data.continueWatching
import com.streambox.app.player.CastManager
import com.streambox.app.player.PlayQueue
import com.streambox.app.player.TvRemote
import com.streambox.app.player.PlayerActivity
import com.streambox.app.player.play
import com.streambox.app.player.resumeQueue
import kotlinx.coroutines.launch

@Composable
fun SearchPill(modifier: Modifier, onClick: () -> Unit) {
    FocusCard(onClick, modifier.fillMaxWidth().height(48.dp), shape = RoundedCornerShape(50), color = Color(0xFF1E1E1E)) {
        Row(Modifier.fillMaxSize().padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Search, null, tint = Pal.Muted)
            Spacer(Modifier.width(12.dp))
            Text("Search everything", color = Pal.Muted, fontSize = 16.sp, maxLines = 1)
        }
    }
}

/** What this profile is partway through, newest first. */
@Composable
fun rememberContinueWatching(pid: String): List<ProgressItem> {
    val progress by Repo.prefs.progress.collectAsState()
    val downloads by Repo.prefs.downloads.collectAsState()
    val recordings by Repo.prefs.recordings.collectAsState()
    return remember(progress, downloads, recordings, pid) {
        continueWatching(progress, pid, (downloads.filter { it.status == "done" }.map { it.id } + recordings.filter { it.status == "done" }.map { it.id }).toSet())
    }
}

fun timeLeft(p: ProgressItem): String {
    if (p.pos <= 0) return "Up next"
    if (p.dur <= 0) return "Started"
    val min = ((p.dur - p.pos) / 60_000).coerceAtLeast(1)
    return if (min >= 60) "${min / 60} h ${min % 60} min left" else "$min min left"
}

@Composable
fun ContinueWatchingRow(list: List<ProgressItem>) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var opening by remember { mutableStateOf<ProgressItem?>(null) }
    var removing by remember { mutableStateOf<ProgressItem?>(null) }

    Column {
        Text("Continue watching", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(list, key = { "${it.pid}|${it.kind}|${it.id}" }) { p ->
                FocusCard(
                    onClick = {
                        if (opening != null) return@FocusCard
                        opening = p
                        scope.launch {
                            val q = resumeQueue(p)
                            opening = null
                            if (q != null) ctx.play(if (p.kind == "local") "" else p.pid, q.first, q.second)
                            else Toast.makeText(ctx, "That's no longer available", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onLongClick = { removing = p },
                    modifier = Modifier.width(250.dp).height(84.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                        NetImage(p.icon, Modifier.width(58.dp).fillMaxHeight(), fallback = Icons.Filled.Movie,
                            contentScale = ContentScale.Crop, background = Color(0xFF1A1A1A))
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                            Text(p.subtitle ?: p.name, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (p.subtitle != null) Text(p.name, color = Pal.Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(timeLeft(p), color = Pal.Blue, fontSize = 13.sp, maxLines = 1)
                        }
                        if (opening === p) CircularProgressIndicator(Modifier.padding(end = 10.dp).size(20.dp), color = Pal.Red, strokeWidth = 2.dp)
                    }
                    ProgressLine(p.fraction, Modifier.align(Alignment.BottomStart))
                }
            }
        }
    }

    removing?.let { p ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove ${p.subtitle ?: p.name}?") },
            text = { Text("It comes off Continue watching, and starts from the beginning next time.") },
            confirmButton = { TextButton(onClick = { Repo.prefs.forgetProgress(p); removing = null }) { Text("Remove", color = Pal.Red) } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
        )
    }
}

/** Thin red bar showing how far through something you are. */
@Composable
fun ProgressLine(fraction: Float, modifier: Modifier = Modifier) {
    if (fraction <= 0f) return
    Box(modifier.fillMaxWidth().height(3.dp).background(Color(0x55FFFFFF))) {
        Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(Pal.Red))
    }
}

/** Starts the update download. A TV usually has no browser, so there it says how to get it instead. */
@Composable
fun rememberUpdateAction(): () -> Unit {
    val ctx = LocalContext.current
    var how by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    if (how) AlertDialog(
        onDismissRequest = { how = false },
        title = { Text("Updating on your ${Tv.name}") },
        text = { Text("Easiest: in Streambox on your phone, open Settings and choose \"Install on a Fire TV\".\n\nOr open the Downloader app and enter the same address or code you used to install Streambox:\n\n${Updates.APK_URL.removePrefix("https://")}\n\nIt installs over this version and keeps everything.") },
        confirmButton = { TextButton(onClick = { how = false }) { Text("OK") } },
    )
    return {
        val ready = Updates.ready.value
        when {
            Tv.on -> how = true
            !Updates.canSelfUpdate(ctx) -> openUpdate(ctx)
            Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls() -> {
                Toast.makeText(ctx, "Turn this on for Streambox, then press Install again", Toast.LENGTH_LONG).show()
                runCatching { ctx.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))) }
            }
            ready != null -> Updates.install(ctx.applicationContext, ready)
            else -> scope.launch { Updates.newer.value?.let { n -> Updates.download(ctx.applicationContext, n); Updates.ready.value?.let { Updates.install(ctx.applicationContext, it) } } }
        }
    }
}

private fun openUpdate(ctx: Context) {
    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Updates.PHONE_URL))) }
        .onFailure { Toast.makeText(ctx, "Couldn't open your browser", Toast.LENGTH_SHORT).show() }
}

@Composable
fun UpdateNotice() {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { Updates.checkQuietly(ctx) }
    val newer by Updates.newer.collectAsState()
    var dismissed by remember { mutableIntStateOf(Repo.prefs.updateDismissed) }
    val n = newer?.takeIf { it > dismissed } ?: return
    val get = rememberUpdateAction()
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFF14283A)).padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val got by Updates.downloading.collectAsState()
        val bad by Updates.problem.collectAsState()
        Text(bad ?: got?.let { "Downloading version 1.0.$n: ${(it * 100).toInt()}%" } ?: "Version 1.0.$n is out", color = Color.White, fontSize = 15.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = { Repo.prefs.updateDismissed = n; dismissed = n }) { Text("Later", color = Pal.Muted) }
        TextButton(onClick = get) { Text(if (Tv.on) "How to update" else if (Updates.canSelfUpdate(ctx)) "Install" else "Download", color = Pal.Blue) }
    }
}

/** Shown on every screen outside the player while something is on the TV. */
@Composable
fun CastingBar() {
    val tv = CastManager.connectedName ?: return
    val ctx = LocalContext.current
    Row(
        Modifier.fillMaxWidth().background(Color(0xFF1B2733))
            .clickable(enabled = CastManager.title != null && (PlayQueue.items.isNotEmpty() || CastManager.onStreamboxTv)) {
                val on = TvRemote.status.item
                if (CastManager.onStreamboxTv && on != null) { // show what's on the TV, without starting it again
                    val i = PlayQueue.items.indexOfFirst { it.kind == on.kind && it.id == on.id }
                    if (i >= 0) PlayQueue.index = i else { PlayQueue.pid = ""; PlayQueue.items = listOf(on); PlayQueue.index = 0 }
                    PlayQueue.follow = true
                }
                ctx.startActivity(Intent(ctx, PlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            }
            .padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.CastConnected, null, tint = Pal.Blue)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
            Text(CastManager.title ?: "Pick something to play", color = Color.White, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("On $tv", color = Pal.Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        TextButton(onClick = { CastManager.disconnect() }) { Text("Stop", color = Pal.Red) }
    }
}
