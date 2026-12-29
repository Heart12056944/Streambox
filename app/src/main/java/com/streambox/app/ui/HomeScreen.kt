package com.streambox.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.streambox.app.data.AccountInfo
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import com.streambox.app.Tv
import com.streambox.app.player.CastDialog
import com.streambox.app.player.CastManager
import com.streambox.app.rememberFocusMemory
import com.streambox.app.tvFocus
import com.streambox.app.data.Repo
import com.streambox.app.data.fmtDate

@Composable
fun HomeScreen(
    pid: String,
    onBack: () -> Unit,
    onProfiles: () -> Unit,
    onSettings: () -> Unit,
    onSection: (String) -> Unit, // live / movie / series
    onDownloads: () -> Unit,
    onReplay: () -> Unit,
    onAlerts: () -> Unit,
    onSearch: () -> Unit,
) {
    val profile = Repo.profile(pid)
    if (profile == null) {
        LaunchedEffect(Unit) { onProfiles() }
        return
    }
    var refresh by remember { mutableIntStateOf(0) }
    val client = remember(profile, refresh) { Repo.client(profile) }

    val account = rememberLoader(client) { client.account() }
    val posters by produceState(emptyList<String>(), client) {
        value = runCatching {
            client.vodStreams().sortedByDescending { it.added }.mapNotNull { it.icon }.take(21)
        }.getOrDefault(emptyList())
    }
    val covers by produceState(emptyList<String>(), client) {
        value = runCatching {
            client.series().sortedByDescending { it.lastModified }.mapNotNull { it.cover }.take(21)
        }.getOrDefault(emptyList())
    }
    var menuOpen by remember { mutableStateOf(false) }
    var showAccount by remember { mutableStateOf(false) }
    var showCast by remember { mutableStateOf(false) }
    if (showCast) CastDialog { showCast = false }

    val subtitle = when (val s = account.state) {
        Load.Loading -> "Connecting…"
        is Load.Err -> "Offline — ${s.message}"
        is Load.Ok -> s.value.expDate?.let { "Expires: ${fmtDate(it)}" } ?: "No expiry date"
    }

    Column(Modifier.fillMaxSize()) {
        AppBar(
            title = null,
            onBack = onBack,
            titleContent = {
                Box(
                    Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xFF2A1416)),
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Filled.LiveTv, null, tint = Pal.Red, modifier = Modifier.size(26.dp)) }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(profile.name, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(subtitle, color = Pal.Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            },
            actions = {
                val topicHits = Repo.prefs.alertMatches.collectAsState().value
                val savedHits = Repo.prefs.eventAlerts.collectAsState().value
                val alertCount = (topicHits + savedHits).count { it.pid == pid && it.end > com.streambox.app.data.nowSec() }
                IconButton(onClick = onAlerts) {
                    BadgedBox(badge = { if (alertCount > 0) Badge(containerColor = Pal.Red) { Text("$alertCount") } }) {
                        Icon(Icons.Filled.Notifications, "Watch alerts", tint = Color.White)
                    }
                }
                IconButton(onClick = onProfiles) { Icon(Icons.Filled.People, "Profiles", tint = Color.White) }
                IconButton(onClick = onSettings) { Icon(Icons.Filled.Settings, "Settings", tint = Color.White) }
                Box {
                    IconButton(onClick = { menuOpen = true }) { Icon(Icons.Filled.MoreVert, "More", tint = Color.White) }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(text = { Text("Refresh channels & movies") }, onClick = {
                            menuOpen = false
                            Repo.clearCaches()
                            refresh++
                        })
                        DropdownMenuItem(text = { Text("Account info") }, onClick = {
                            menuOpen = false
                            showAccount = true
                        })
                    }
                }
            },
        )

        val watching = rememberContinueWatching(pid)
        val mem = rememberFocusMemory()
        BoxWithConstraints(Modifier.weight(1f)) {
        // The three tiles share whatever height is left; on short screens the page scrolls instead.
        val others = 16.dp * 2 + (48 + 16).dp + (72 + 16).dp + if (watching.isEmpty()) 0.dp else (114 + 16).dp
        val wide = Tv.on // side by side on a TV
        val tile = (if (wide) maxHeight - others else (maxHeight - others - 32.dp) / 3).coerceIn(110.dp, if (wide) 260.dp else 1000.dp)
        val tiles: @Composable (Modifier) -> Unit = { m ->
            HomeTile("LIVE TV", m.height(tile).tvFocus(mem, "live", first = true), { onSection("live") }) { LiveBackdrop() }
            HomeTile("MOVIES", m.height(tile).tvFocus(mem, "movie"), { onSection("movie") }) { PosterCollage(posters, 0.5f) }
            HomeTile("SERIES", m.height(tile).tvFocus(mem, "series"), { onSection("series") }) { PosterCollage(covers, 0.72f) }
        }
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            UpdateNotice()
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                SearchPill(Modifier.weight(1f), onSearch)
                if (CastManager.available) FocusCard({ showCast = true }, Modifier.size(48.dp), shape = CircleShape, color = Color(0xFF1E1E1E)) {
                    val on = CastManager.connectedName
                    Icon(if (on != null) Icons.Filled.CastConnected else Icons.Filled.Cast, if (on != null) "Playing on $on" else "Play on a TV",
                        tint = if (on != null) Pal.Blue else Color.White, modifier = Modifier.align(Alignment.Center))
                }
            }
            if (watching.isNotEmpty()) ContinueWatchingRow(watching)
            if (wide) Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) { tiles(Modifier.weight(1f)) } else tiles(Modifier.fillMaxWidth())

            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                BigButton("Downloads", Icons.Filled.Download, Pal.Red, Modifier.weight(1f), onDownloads)
                BigButton("Replay", Icons.Filled.Replay, Pal.Slate, Modifier.weight(1f), onReplay)
            }
        }
        }
    }

    if (showAccount) {
        AlertDialog(
            onDismissRequest = { showAccount = false },
            confirmButton = { TextButton(onClick = { showAccount = false }) { Text("Close") } },
            title = { Text(profile.name) },
            text = { AccountDetails(account.value) },
        )
    }
}

@Composable
private fun AccountDetails(a: AccountInfo?) {
    if (a == null) { Text("Account details aren't available right now."); return }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Status: ${a.status ?: "Unknown"}")
        Text("Expires: ${a.expDate?.let { fmtDate(it) } ?: "Never"}")
        a.createdAt?.let { Text("Created: ${fmtDate(it)}") }
        Text("Connections: ${a.activeConnections ?: "?"} of ${a.maxConnections ?: "?"} in use")
        if (a.isTrial) Text("Trial account")
    }
}

@Composable
private fun HomeTile(label: String, modifier: Modifier, onClick: () -> Unit, backdrop: @Composable BoxScope.() -> Unit) {
    FocusCard(onClick, modifier, shape = RoundedCornerShape(20.dp), color = Color(0xFF111111)) {
        backdrop()
        Text(
            label,
            modifier = Modifier.align(Alignment.Center),
            style = TextStyle(
                color = Color.White,
                fontSize = 40.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 6.sp,
                shadow = Shadow(Color(0xCCFF1744), Offset.Zero, 28f),
            ),
        )
    }
}

@Composable
private fun BoxScope.LiveBackdrop() {
    Box(
        Modifier.matchParentSize().background(
            Brush.linearGradient(listOf(Color(0xFF3B0E14), Color(0xFF1B0C2C), Color(0xFF0C1824)))
        )
    )
    Icon(
        Icons.Filled.LiveTv, null,
        tint = Color.White.copy(alpha = 0.08f),
        modifier = Modifier.align(Alignment.CenterEnd).padding(end = 12.dp).size(150.dp),
    )
    Row(
        Modifier.align(Alignment.TopStart).padding(14.dp)
            .clip(RoundedCornerShape(50)).background(Color(0x66000000))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(RoundedCornerShape(50)).background(Pal.Red))
        Spacer(Modifier.width(6.dp))
        Text("LIVE", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

/** 3 × 7 grid of the newest posters, dimmed so the label reads, like the Movies tile in the screenshot. */
@Composable
private fun BoxScope.PosterCollage(urls: List<String>, dim: Float) {
    if (urls.isEmpty()) {
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(Color(0xFF1E1E1E), Color(0xFF0E0E0E)))))
        return
    }
    Column(Modifier.matchParentSize()) {
        repeat(3) { r ->
            Row(Modifier.weight(1f).fillMaxWidth()) {
                repeat(7) { c ->
                    val u = urls.getOrNull((r * 7 + c) % urls.size)
                    AsyncImage(
                        model = u,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                }
            }
        }
    }
    Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = dim)))
}

@Composable
private fun BigButton(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, color: Color, modifier: Modifier, onClick: () -> Unit) {
    FocusCard(onClick, modifier.height(64.dp), shape = RoundedCornerShape(16.dp), color = color) {
        Row(Modifier.align(Alignment.Center), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = Color.White)
            Spacer(Modifier.width(12.dp))
            Text(label, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Medium)
        }
    }
}
