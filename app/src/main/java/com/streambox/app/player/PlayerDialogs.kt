package com.streambox.app.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.streambox.app.data.EpgEntry
import com.streambox.app.data.fmtTime
import com.streambox.app.data.nowSec
import com.streambox.app.ui.Pal

/** Pick a TV to cast to, or disconnect from the current one. */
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

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (connected != null) "Casting to $connected" else "Cast to a TV") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (connected != null) {
                    Text("Your phone is the remote. The volume buttons change the TV's volume.", color = Pal.Muted, fontSize = 14.sp)
                } else {
                    CastManager.targets.forEach { t ->
                        val busy = CastManager.connecting == t.name
                        Row(
                            Modifier.fillMaxWidth().clickable(enabled = CastManager.connecting == null) { CastManager.connect(ctx, t) }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Filled.Tv, null, tint = Color.White)
                            Spacer(Modifier.width(14.dp))
                            Text(t.name, color = Color.White, fontSize = 17.sp, modifier = Modifier.weight(1f))
                            if (busy) CircularProgressIndicator(Modifier.size(20.dp), color = Pal.Red, strokeWidth = 2.dp)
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
                    Spacer(Modifier.height(14.dp))
                    Text(
                        "The TV is sent your stream link, which contains your IPTV login. Other people on the same Wi-Fi could see it, so only cast on networks you trust.",
                        color = Pal.Muted, fontSize = 13.sp,
                    )
                }
            }
        },
        confirmButton = {
            if (connected != null) TextButton(onClick = { CastManager.disconnect(); onDismiss() }) { Text("Stop casting", color = Pal.Red) }
            else TextButton(onClick = onDismiss) { Text("Close") }
        },
        dismissButton = { if (connected != null) TextButton(onClick = onDismiss) { Text("Close") } },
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
    Text(label, color = Color.White, fontSize = 17.sp, modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 11.dp))
}
