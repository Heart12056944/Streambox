package com.streambox.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.work.ExistingPeriodicWorkPolicy
import com.streambox.app.Tv
import com.streambox.app.notFocusedFirst
import com.streambox.app.rememberFocusMemory
import com.streambox.app.remoteTextField
import com.streambox.app.tvFocus
import com.streambox.app.data.AlertMatch
import com.streambox.app.data.Alerts
import com.streambox.app.data.Repo
import com.streambox.app.data.Topic
import com.streambox.app.data.TopicPresets
import com.streambox.app.data.fmtDate
import com.streambox.app.data.fmtTime
import com.streambox.app.data.nowSec
import com.streambox.app.player.PlayItem
import com.streambox.app.player.play
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@Composable
fun AlertsScreen(pid: String, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val topics by Repo.prefs.topics.collectAsState()
    val matches by Repo.prefs.alertMatches.collectAsState()
    val events by Repo.prefs.eventAlerts.collectAsState()
    val status by Repo.prefs.scanStatus.collectAsState()
    val guide by Alerts.progress.collectAsState()
    val scanState by remember { Alerts.scanState(ctx) }.collectAsState(initial = null)
    var adding by remember { mutableStateOf(false) }
    var wifiOnly by remember { mutableStateOf(Repo.prefs.alertsWifiOnly) }
    val askNotifications = rememberNotificationAsk()

    var canNotify by remember { mutableStateOf(Alerts.canNotify(ctx)) }
    var exactOk by remember { mutableStateOf(Alerts.exactAlarmsAllowed(ctx)) }
    LifecycleResumeEffect(Unit) {
        canNotify = Alerts.canNotify(ctx)
        exactOk = Alerts.exactAlarmsAllowed(ctx)
        onPauseOrDispose { }
    }

    val now = nowSec()
    val enabledIds = topics.filter { it.enabled }.map { it.id }.toSet()
    val upcoming = (matches.filter { it.topicId in enabledIds } + events)
        .filter { it.pid == pid && it.end > now }
        .distinctBy { it.key }
        .sortedBy { it.start }

    fun addTopic(t: Topic) {
        if (Repo.prefs.addTopic(t)) Alerts.scanNow(ctx)
        askNotifications()
    }

    Column(Modifier.fillMaxSize()) {
        AppBar("Watch alerts", onBack) {
            IconButton(onClick = { Alerts.scanNow(ctx, fresh = true) }, enabled = topics.isNotEmpty() && scanState != "running" && guide == null) {
                Icon(Icons.Filled.Refresh, "Check the guide now", tint = Color.White)
            }
        }

        LazyColumn(contentPadding = PaddingValues(bottom = 32.dp)) {
            item {
                Text(
                    if (Tv.on) "A message appears ${com.streambox.app.data.AlertAlarms.MINUTES_BEFORE} minutes before a game or show starts, while Streambox is open. " +
                        "For alerts at any other time, add the same topics on your phone. The guide is checked every few hours."
                    else "Get a notification ${com.streambox.app.data.AlertAlarms.MINUTES_BEFORE} minutes before a game or show starts, " +
                        "with the channels it's on. The guide is checked every few hours.",
                    color = Pal.Muted, fontSize = 14.sp,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                )
            }

            if (!canNotify && !Tv.on) item {
                Banner("Notifications are off for Streambox, so alerts can't appear.", "Allow") {
                    askNotifications()
                    if (Build.VERSION.SDK_INT >= 33) {
                        // If the prompt was already declined, Android only allows it from Settings.
                        runCatching {
                            ctx.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName))
                        }
                    }
                }
            }
            if (canNotify && !exactOk && !Tv.on && Build.VERSION.SDK_INT >= 31) item {
                Banner("Alerts may arrive a few minutes late. Allow exact timing so they land right on time.", "Allow") {
                    runCatching {
                        ctx.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${ctx.packageName}")))
                    }
                }
            }

            // ----- Topics -----
            item { SectionHeader("Your topics") }
            if (topics.isEmpty()) item {
                Text("No topics yet. Add a league, a team or a show.", color = Pal.Muted, fontSize = 14.sp,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
            }
            items(topics, key = { it.id }) { t ->
                Row(
                    Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val toggle = { on: Boolean -> Repo.prefs.setTopicEnabled(t.id, on); if (on) Alerts.scanNow(ctx) }
                    Row(
                        Modifier.weight(1f).then(if (Tv.on) Modifier.clickable { toggle(!t.enabled) }.padding(6.dp) else Modifier),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                    Column(Modifier.weight(1f)) {
                        Text(t.label, color = Color.White, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val n = matches.count { it.topicId == t.id && it.pid == pid && it.end > now }
                        Text(
                            if (!t.enabled) "Off" else if (n == 1) "1 coming up" else "$n coming up",
                            color = Pal.Muted, fontSize = 12.sp,
                        )
                    }
                    Switch(
                        checked = t.enabled,
                        onCheckedChange = if (Tv.on) null else toggle,
                        colors = SwitchDefaults.colors(checkedTrackColor = Pal.Red),
                    )
                    }
                    IconButton(onClick = { Repo.prefs.removeTopic(t.id) }) {
                        Icon(Icons.Filled.Delete, "Remove ${t.label}", tint = Pal.Red)
                    }
                }
            }
            item {
                OutlinedButton(onClick = { adding = true }, modifier = Modifier.tvFocus(rememberFocusMemory(), "add", first = topics.isEmpty()).padding(horizontal = 20.dp, vertical = 8.dp)) {
                    Icon(Icons.Filled.Add, null, tint = Color.White)
                    Spacer(Modifier.width(8.dp))
                    Text("Add topic", color = Color.White)
                }
            }

            // ----- Coming up -----
            item { SectionHeader("Coming up") }
            item {
                val line = when {
                    guide != null -> guide!!
                    scanState == "running" -> "Checking the guide…"
                    scanState == "waiting" -> if (wifiOnly) "Waiting for Wi-Fi to check the guide…" else "Waiting for a connection to check the guide…"
                    status.at == 0L -> if (topics.isEmpty()) "Add a topic to start checking." else "Not checked yet."
                    else -> "Last checked ${fmtDate(status.at / 1000, "MMM d")} at ${fmtTime(status.at / 1000)}"
                }
                Column(Modifier.padding(horizontal = 20.dp, vertical = 4.dp)) {
                    Text(line, color = Pal.Muted, fontSize = 13.sp)
                    status.message?.let { Text(it, color = if (status.ok) Pal.Muted else Pal.Red, fontSize = 13.sp) }
                }
            }
            if (upcoming.isEmpty() && (topics.isNotEmpty() || events.isNotEmpty())) item {
                Text("Nothing matching your topics in the next 36 hours.", color = Pal.Muted, fontSize = 14.sp,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp))
            }
            items(upcoming, key = { it.key }) { m -> MatchRow(m, pid) }
            if (events.any { it.pid == pid }) item {
                Text(if (Tv.on) "Programmes you saved in the guide show as \"Saved from the guide\". Hold OK on one there to remove it."
                    else "Programmes you saved with the heart in the guide show as \"Saved from the guide\". Tap the heart there again to remove one.",
                    color = Pal.Muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
            }

            // ----- Settings -----
            item { SectionHeader("Options") }
            item {
                Row(
                    Modifier.fillMaxWidth().clickable {
                        wifiOnly = !wifiOnly
                        Repo.prefs.alertsWifiOnly = wifiOnly
                        Alerts.ensurePeriodic(ctx, ExistingPeriodicWorkPolicy.UPDATE)
                    }.padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Check the guide on Wi-Fi only", color = Color.White, fontSize = 16.sp)
                        Text("The full guide can be a large download.", color = Pal.Muted, fontSize = 12.sp)
                    }
                    Switch(
                        checked = wifiOnly,
                        onCheckedChange = if (Tv.on) null else ({
                            wifiOnly = it
                            Repo.prefs.alertsWifiOnly = it
                            Alerts.ensurePeriodic(ctx, ExistingPeriodicWorkPolicy.UPDATE)
                        }),
                        colors = SwitchDefaults.colors(checkedTrackColor = Pal.Red),
                    )
                }
            }
        }
    }

    if (adding) AddTopicDialog(onDismiss = { adding = false }) { t -> addTopic(t); adding = false }
}

@Composable
private fun SectionHeader(text: String) {
    Text(text, color = Pal.Red, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = 20.dp, top = 22.dp, bottom = 6.dp))
}

@Composable
private fun Banner(text: String, action: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(12.dp)).background(Color(0xFF2A1A12)).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = onClick) { Text(action, color = Pal.Yellow) }
    }
}

private fun zoneShort(epoch: Long): String =
    java.time.format.DateTimeFormatter.ofPattern("z").withZone(ZoneId.systemDefault()).format(Instant.ofEpochSecond(epoch))

private fun dayLabel(epoch: Long): String {
    val d = Instant.ofEpochSecond(epoch).atZone(ZoneId.systemDefault()).toLocalDate()
    val today = LocalDate.now()
    return when (d) {
        today -> "Today"
        today.plusDays(1) -> "Tomorrow"
        else -> fmtDate(epoch, "EEE MMM d")
    }
}

@Composable
private fun MatchRow(m: AlertMatch, pid: String) {
    val ctx = LocalContext.current
    val now = nowSec()
    val live = m.start <= now
    FocusCard(
        onClick = {
            val client = Repo.client(pid) ?: return@FocusCard
            val fmt = Repo.prefs.liveFormat
            ctx.play(pid, m.channels.map {
                PlayItem("live", it.streamId, it.name, it.icon, client.liveUrl(it.streamId, fmt), favType = "live")
            }, 0)
        },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.width(78.dp)) {
                Text(if (live) "ON NOW" else dayLabel(m.start), color = if (live) Pal.Red else Pal.Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Text(fmtTime(m.start), color = Pal.Blue, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                Text(zoneShort(m.start), color = Pal.Muted, fontSize = 11.sp)
            }
            Column(Modifier.weight(1f)) {
                Text(m.title, color = Color.White, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val names = m.channels.map { it.name }
                Text(
                    names.take(3).joinToString(", ") + if (names.size > 3) " +${names.size - 3} more" else "",
                    color = Pal.Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(m.topicLabel, color = Pal.Pink, fontSize = 11.sp, maxLines = 1)
            }
            Icon(Icons.Filled.NotificationsActive, null, tint = if (live) Pal.Red else Color(0xFF666666), modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun AddTopicDialog(onDismiss: () -> Unit, onAdd: (Topic) -> Unit) {
    var text by remember { mutableStateOf("") }
    var openLeague by remember { mutableStateOf<String?>(null) }
    val mem = rememberFocusMemory()
    val existing = Repo.prefs.topics.collectAsState().value.map { it.query.lowercase() }.toSet()

    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(16.dp), color = Color(0xFF1C1C1C), modifier = Modifier.fillMaxWidth().heightIn(max = 600.dp)) {
            Column(Modifier.padding(16.dp)) {
                Text("Add topic", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BasicTextField(
                        value = text,
                        onValueChange = { text = it },
                        singleLine = true,
                        textStyle = TextStyle(color = Color.White, fontSize = 17.sp),
                        cursorBrush = SolidColor(Pal.Red),
                        modifier = Modifier.weight(1f).notFocusedFirst().remoteTextField().clip(RoundedCornerShape(8.dp)).background(Color(0xFF2A2A2A)).padding(12.dp),
                        decorationBox = { inner ->
                            Box { if (text.isEmpty()) Text("Show, team or keyword", color = Color(0xFF777777), fontSize = 17.sp); inner() }
                        },
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = { val q = text.trim(); if (q.isNotEmpty()) onAdd(Topic(label = q, query = q)) },
                        enabled = text.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(containerColor = Pal.Red),
                    ) { Text("Add") }
                }
                Text(
                    "Anything works: a show, a team from any sport, a league or an event. Matches programme titles that contain all of these words.",
                    color = Pal.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp, bottom = 8.dp),
                )

                LazyColumn(Modifier.weight(1f, fill = false)) {
                    item { Text("Leagues & events", color = Pal.Red, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(vertical = 6.dp)) }
                    items(TopicPresets.events) { (label, query) ->
                        PresetRow(label, query.lowercase() in existing, Modifier.tvFocus(mem, label, first = query == TopicPresets.events[0].second)) { onAdd(Topic(label = label, query = query)) }
                    }
                    item {
                        Text("Teams", color = Pal.Red, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 12.dp, bottom = 2.dp))
                    }
                    TopicPresets.teamLeagues.forEach { lg ->
                        item(key = "league_${lg.name}") {
                            Row(
                                Modifier.fillMaxWidth().clickable { openLeague = if (openLeague == lg.name) null else lg.name }.padding(horizontal = if (Tv.on) 10.dp else 0.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("${lg.name} teams", color = Color.White, fontSize = 16.sp, modifier = Modifier.weight(1f))
                                Icon(if (openLeague == lg.name) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null, tint = Pal.Muted)
                            }
                        }
                        if (openLeague == lg.name) items(lg.teams, key = { "${lg.name}_${it.first}" }) { (label, query) ->
                            Box(Modifier.padding(start = 12.dp)) {
                                PresetRow(label, query.lowercase() in existing) { onAdd(Topic(label = label, query = query)) }
                            }
                        }
                    }
                }
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) { Text("Close") }
            }
        }
    }
}

@Composable
private fun PresetRow(label: String, added: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Row(
        modifier.fillMaxWidth().clickable(enabled = !added, onClick = onClick).padding(horizontal = if (Tv.on) 10.dp else 0.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = if (added) Pal.Muted else Color.White, fontSize = 16.sp, modifier = Modifier.weight(1f))
        Text(if (added) "Added" else "Add", color = if (added) Pal.Muted else Pal.Blue, fontSize = 14.sp)
    }
}
