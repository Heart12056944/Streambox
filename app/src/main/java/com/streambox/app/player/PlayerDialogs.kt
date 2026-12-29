package com.streambox.app.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.streambox.app.Tv as ThisTv
import com.streambox.app.data.EpgEntry
import com.streambox.app.data.fmtTime
import com.streambox.app.data.nowSec
import com.streambox.app.ui.Pal
import kotlinx.coroutines.launch

/** Pick a TV to play on (a Chromecast, or one with Streambox open on it), or let go of the current one. */
@Composable
fun CastDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    DisposableEffect(Unit) {
        CastManager.startLooking(ctx)
        onDispose { CastManager.stopLooking(ctx) }
    }
    val connected = CastManager.connectedName
    var wasConnected by remember { mutableStateOf(connected != null) }
    LaunchedEffect(connected) {
        if (connected != null && !wasConnected) onDismiss() // just connected: get out of the way
        wasConnected = connected != null
    }
    val pairing = TvRemote.pairing
    var code by remember(pairing) { mutableStateOf("") }
    val busy = CastManager.connecting

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (connected != null) "Playing on $connected" else if (pairing != null) "Enter the code on your TV" else "Cast to a TV") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                when {
                    connected != null -> Text("Whatever you pick in Streambox plays there, and your phone is the remote. The volume buttons change the TV's volume.", color = Pal.Muted, fontSize = 14.sp)
                    pairing != null -> {
                        Text("${pairing.name} is showing a 4-digit code. You only need to do this once.", color = Pal.Muted, fontSize = 14.sp)
                        OutlinedTextField(
                            value = code, onValueChange = { t -> code = t.filter { it.isDigit() }.take(4); if (code.length == 4 && busy == null) CastManager.sendCode(code) },
                            singleLine = true, label = { Text("Code") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            textStyle = LocalTextStyle.current.copy(fontSize = 24.sp), modifier = Modifier.padding(top = 10.dp).fillMaxWidth(),
                        )
                        if (busy != null) Text("Checking…", color = Pal.Muted, modifier = Modifier.padding(top = 6.dp))
                        CastManager.problem?.let { Text(it, color = Pal.Red, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp)) }
                    }
                    else -> TvList(busy)
                }
            }
        },
        confirmButton = {
            if (connected != null) TextButton(onClick = { CastManager.disconnect(); onDismiss() }) { Text("Stop casting", color = Pal.Red) }
            else TextButton(onClick = { if (pairing != null) TvRemote.cancelPairing() else onDismiss() }) { Text(if (pairing != null) "Cancel" else "Close") }
        },
        dismissButton = {
            if (connected != null) Row {
                if (CastManager.onStreamboxTv) TextButton(onClick = { CastManager.leave(); onDismiss() }) { Text("Leave it playing") }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        },
    )
}

@Composable
private fun TvList(busy: String?) {
    val ctx = LocalContext.current
    CastManager.targets.forEach { t ->
        Row(
            Modifier.fillMaxWidth().clickable(enabled = busy == null) { CastManager.connect(ctx, t) }.padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.Tv, null, tint = Color.White)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(t.name, color = Color.White, fontSize = 17.sp)
                Text(if (t.tv != null) "Streambox is open on it" else "Chromecast", color = Pal.Muted, fontSize = 12.sp)
            }
            if (busy == t.name) CircularProgressIndicator(Modifier.size(20.dp), color = Pal.Red, strokeWidth = 2.dp)
        }
    }
    if (CastManager.targets.isEmpty()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(20.dp), color = Pal.Red, strokeWidth = 2.dp)
            Spacer(Modifier.width(14.dp))
            Text("Looking for TVs on this Wi-Fi…", color = Color.White, fontSize = 15.sp)
        }
    }
    CastManager.problem?.let { Text(it, color = Pal.Red, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp)) }

    // Some routers stop devices finding each other, but a typed address still works.
    var typing by remember { mutableStateOf(false) }
    var address by remember { mutableStateOf("") }
    var looking by remember { mutableStateOf(false) }
    var wrong by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Spacer(Modifier.height(10.dp))
    if (!typing) TextButton(onClick = { typing = true }, contentPadding = PaddingValues(0.dp)) { Text("Fire TV not listed?", color = Pal.Blue) }
    else {
        Text("Open Streambox on the Fire TV. If it still isn't listed, type the address from its Settings screen.", color = Pal.Muted, fontSize = 13.sp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = address, onValueChange = { address = it }, singleLine = true, placeholder = { Text("192.168.1.20") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.weight(1f))
            TextButton(enabled = address.isNotBlank() && !looking, onClick = {
                looking = true
                scope.launch {
                    wrong = try {
                        val t = TvRemote.findAt(address)
                        CastManager.connect(ctx, CastManager.Target("streambox:${t.id}", t.name, t)); null
                    } catch (e: java.io.IOException) { e.message }
                    looking = false
                }
            }) { Text(if (looking) "…" else "Connect") }
        }
        wrong?.let { Text(it, color = Pal.Red, fontSize = 13.sp) }
    }
    Spacer(Modifier.height(10.dp))
    Text(
        "The TV is sent your stream link, which contains your IPTV login. Other people on the same Wi-Fi could see it, so only cast on networks you trust.",
        color = Pal.Muted, fontSize = 13.sp,
    )
}

@Composable
fun SleepDialog(c: PlayerController, epg: List<EpgEntry>, onDismiss: () -> Unit) {
    val on = c.sleepAt != null || c.stopAfterCurrent
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Sleep timer") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val at = c.sleepAt
                Text(
                    when {
                        at != null -> "Playback stops at ${fmtTime(at / 1000)}."
                        c.stopAfterCurrent -> "Playback stops when this ends."
                        else -> "Stop playback and let the screen turn off."
                    },
                    color = if (on) Pal.Yellow else Pal.Muted, fontSize = 14.sp,
                )
                Spacer(Modifier.height(6.dp))
                val now = nowSec()
                val show = epg.firstOrNull { it.start <= now && it.end > now }
                if (c.isLive && show != null) {
                    Choice("When ${show.title} ends (${fmtTime(show.end)})") { c.sleepAt(show.end * 1000); onDismiss() }
                }
                if (!c.isLive) Choice("When this ends") { c.sleepAfterCurrent(); onDismiss() }
                listOf(15, 30, 45, 60, 90, 120).forEach { m ->
                    Choice(if (m < 60) "$m minutes" else if (m == 60) "1 hour" else if (m == 90) "1½ hours" else "2 hours") {
                        c.sleepAt(System.currentTimeMillis() + m * 60_000L); onDismiss()
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        dismissButton = { if (on) TextButton(onClick = { c.cancelSleep(); onDismiss() }) { Text("Turn off", color = Pal.Red) } },
    )
}

@Composable
private fun Choice(label: String, onClick: () -> Unit) {
    Text(label, color = Color.White, fontSize = 17.sp, modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = if (ThisTv.on) 10.dp else 0.dp, vertical = 11.dp))
}
