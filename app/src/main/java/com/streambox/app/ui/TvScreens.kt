package com.streambox.app.ui

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.streambox.app.Tv
import com.streambox.app.data.AlertAlarms
import com.streambox.app.data.AlertMatch
import com.streambox.app.data.Backup
import com.streambox.app.data.BackupFile
import com.streambox.app.data.PairServer
import com.streambox.app.data.Profile
import com.streambox.app.data.Repo
import com.streambox.app.data.SendTarget
import com.streambox.app.data.TvLink
import com.streambox.app.data.fmtTime
import com.streambox.app.data.nowSec
import com.streambox.app.player.PlayerActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun qrBitmap(text: String): Bitmap {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 2))
    val px = IntArray(m.width * m.height) { if (m.get(it % m.width, it / m.width)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
    return Bitmap.createBitmap(px, m.width, m.height, Bitmap.Config.ARGB_8888)
}

/** On the TV: shows a code to scan, and waits for a phone to send a login or everything in its app. */
@Composable
fun PairScreen(onBack: () -> Unit, onSignedIn: (Profile) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var event by remember { mutableStateOf<PairServer.Event?>(null) }
    var round by remember { mutableIntStateOf(0) }
    val server = remember(round) { PairServer(ctx) { e -> scope.launch { event = e } } }
    DisposableEffect(server) {
        server.start()
        // Keep the code on screen while someone fetches their phone.
        val window = (ctx as? ComponentActivity)?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { server.stop(); window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    LaunchedEffect(event) {
        when (val e = event) {
            is PairServer.Event.LoggedIn -> { delay(700); onSignedIn(e.profile) } // let the phone get its reply
            is PairServer.Event.Received -> if (Repo.prefs.profiles.value.isEmpty()) { delay(700); restoreAndRestart(ctx, e.backup) }
            else -> {}
        }
    }

    Column(Modifier.fillMaxSize()) {
        AppBar("Set up from your phone", onBack)
        val url = server.url
        if (url == null) {
            MessageView(Icons.Filled.WifiOff, "No network", "Connect this ${Tv.name} to the same Wi-Fi as your phone, then try again.", actionLabel = "Try again", onAction = { round++ })
            return@Column
        }
        Row(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 32.dp), verticalAlignment = Alignment.CenterVertically) {
            val qr = remember(url) { qrBitmap(url).asImageBitmap() }
            Image(qr, "Code to scan with your phone", Modifier.size(260.dp).clip(RoundedCornerShape(12.dp)), filterQuality = FilterQuality.None)
            Spacer(Modifier.width(40.dp))
            Column {
                listOf(
                    "1.  Put your phone on the same Wi-Fi as this ${Tv.name}.",
                    "2.  Point its camera at the code and open the link.",
                    "3.  Send everything from Streambox on your phone, or type your login there.",
                ).forEach { Text(it, color = Color.White, fontSize = 19.sp, modifier = Modifier.padding(vertical = 5.dp)) }
                Spacer(Modifier.height(16.dp))
                Text("Code", color = Pal.Muted, fontSize = 14.sp)
                Text(server.code, color = Pal.Yellow, fontSize = 34.sp, fontWeight = FontWeight.Bold, letterSpacing = 4.sp)
                Text(url.substringBefore("/?"), color = Pal.Muted, fontSize = 14.sp)
                Spacer(Modifier.height(12.dp))
                when (val e = event) {
                    PairServer.Event.Working -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp), color = Pal.Red, strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                        Text("Checking…", color = Color.White, fontSize = 17.sp)
                    }
                    is PairServer.Event.Failed -> Text(e.message, color = Pal.Red, fontSize = 16.sp)
                    is PairServer.Event.LoggedIn, is PairServer.Event.Received -> if (e is PairServer.Event.LoggedIn || Repo.prefs.profiles.value.isEmpty()) Text("Done. Opening Streambox…", color = Pal.Blue, fontSize = 17.sp)
                    null -> {}
                }
            }
        }
    }

    val received = (event as? PairServer.Event.Received)?.backup
    if (received != null && Repo.prefs.profiles.value.isNotEmpty()) ReplaceDialog(received, { event = null; round++ }) { restoreAndRestart(ctx, received) }
}

@Composable
private fun ReplaceDialog(b: BackupFile, onCancel: () -> Unit, onReplace: () -> Unit) {
    val names = Backup.profilesIn(b).orEmpty().joinToString(", ") { it.name }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Use your phone's setup?") },
        text = { Text("Your phone sent: $names.\n\nIt replaces the profiles, favourites, presets, alerts, watch progress and settings on this ${Tv.name}. Downloads stay.") },
        confirmButton = { TextButton(onClick = onReplace) { Text("Replace", color = Pal.Red) } },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } },
    )
}

/** On the phone, after scanning the TV's code and choosing to send from the app. */
@Composable
fun SendToTvDialog(target: SendTarget, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var sent by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val names = remember { Repo.prefs.profiles.value.joinToString(", ") { it.name } }
    AlertDialog(
        onDismissRequest = { if (!busy) onDone() },
        title = { Text(if (sent) "Sent to your TV" else "Send to your TV?") },
        text = {
            Column {
                when {
                    sent -> Text("If the TV already had a profile, it asks before replacing it.\n\nThis phone can now play things there too. While Streambox is open on the TV, press the cast button and pick it.")
                    names.isEmpty() -> Text("There's no profile in Streambox on this phone yet, so there's nothing to send. Go back to the web page and type your login there.")
                    else -> {
                        Text("Check that your TV shows this code:")
                        Text(target.code, color = Pal.Yellow, fontSize = 28.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp, modifier = Modifier.padding(vertical = 8.dp))
                        Text("Copies $names, with your favourites, presets, alerts and settings. That includes your IPTV login, so only do this on Wi-Fi you trust.")
                    }
                }
                problem?.let { Text(it, color = Pal.Red, modifier = Modifier.padding(top = 10.dp)) }
            }
        },
        confirmButton = {
            if (sent || names.isEmpty()) TextButton(onClick = onDone) { Text("OK") }
            else TextButton(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    problem = try { target.send(); sent = true; null } catch (e: Exception) { friendlyError(e) }
                    busy = false
                }
            }) { Text(if (busy) "Sending…" else "Send", color = Pal.Red) }
        },
        dismissButton = { if (!sent && names.isNotEmpty()) TextButton(enabled = !busy, onClick = onDone) { Text("Cancel") } },
    )
}

/** On the TV: the code a phone needs before it may control what plays here. */
@Composable
fun TvPairPrompt() {
    if (!Tv.on) return
    val ask by TvLink.asking.collectAsState()
    val a = ask ?: return
    LaunchedEffect(a) { delay((a.until - System.currentTimeMillis()).coerceAtLeast(0)); if (TvLink.asking.value === a) TvLink.asking.value = null }
    AlertDialog(
        onDismissRequest = { TvLink.asking.value = null },
        title = { Text("${a.phone} wants to play things here") },
        text = {
            Column {
                Text("Type this code on that phone. You only do this once.")
                Text(a.code, color = Pal.Yellow, fontSize = 44.sp, fontWeight = FontWeight.Bold, letterSpacing = 8.sp, modifier = Modifier.padding(top = 10.dp))
            }
        },
        confirmButton = { TextButton(onClick = { TvLink.asking.value = null }) { Text("Don't allow", color = Pal.Red) } },
    )
}

private val alertsShown = HashSet<String>()

/** A Fire TV doesn't pop up notifications, so while the app is open it shows watch alerts itself. */
@Composable
fun TvAlerts() {
    if (!Tv.on) return
    val ctx = LocalContext.current
    var showing by remember { mutableStateOf<AlertMatch?>(null) }
    LaunchedEffect(Unit) {
        while (true) {
            if (showing == null) {
                val now = nowSec()
                val prefs = Repo.prefs
                val topics = prefs.topics.value.filter { it.enabled }.map { it.id }.toSet()
                showing = (prefs.alertMatches.value.filter { it.topicId in topics } + prefs.eventAlerts.value)
                    .filter { it.start - AlertAlarms.MINUTES_BEFORE * 60 <= now && it.start > now - 300 && it.channels.isNotEmpty() && it.key !in alertsShown }
                    .minByOrNull { it.start }?.also { alertsShown += it.key }
            }
            delay(20_000)
        }
    }
    val m = showing ?: return
    LaunchedEffect(m) { delay(60_000); showing = null }
    val mins = ((m.start - nowSec()) / 60).coerceAtLeast(0)
    AlertDialog(
        onDismissRequest = { showing = null },
        title = { Text(m.title) },
        text = {
            Text((if (mins <= 0) "Starting now" else "Starts in $mins min") + " (${fmtTime(m.start)})\nOn " +
                m.channels.take(4).joinToString(", ") { it.name } + if (m.channels.size > 4) " +${m.channels.size - 4} more" else "")
        },
        confirmButton = {
            TextButton(onClick = {
                showing = null
                val uri = Uri.Builder().scheme("streambox").authority("watch").appendQueryParameter("key", m.key).build()
                ctx.startActivity(Intent(Intent.ACTION_VIEW, uri, ctx, PlayerActivity::class.java))
            }) { Text("Watch", color = Pal.Red) }
        },
        dismissButton = { TextButton(onClick = { showing = null }) { Text("Dismiss") } },
    )
}
