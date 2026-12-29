package com.streambox.app.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.streambox.app.data.EpgEntry
import com.streambox.app.data.LiveStream
import com.streambox.app.data.Recordings
import com.streambox.app.data.Repo
import com.streambox.app.data.fmtDate
import com.streambox.app.data.fmtTime
import com.streambox.app.data.nowSec
import com.streambox.app.remoteTextField
import com.streambox.app.rememberFocusMemory
import com.streambox.app.tvFocus

@Composable
fun MenuDialog(title: String, onDismiss: () -> Unit, rows: @Composable ColumnScope.() -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
    text = { Column(Modifier.verticalScroll(rememberScrollState()), content = rows) },
    confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
)

@Composable
fun MenuLine(text: String, color: Color = Color.White, first: Boolean = false, onClick: () -> Unit) = Text(
    text, color = color, fontSize = 17.sp,
    modifier = Modifier.tvFocus(rememberFocusMemory(), text, first).fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 12.dp),
)

@Composable
fun NameDialog(title: String, start: String, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    var name by remember { mutableStateOf(start) }
    fun done() { if (name.isNotBlank()) onDone(name) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(name, { name = it.take(40) }, singleLine = true, placeholder = { Text("Hockey") },
                keyboardActions = KeyboardActions(onDone = { done() }), modifier = Modifier.fillMaxWidth().remoteTextField())
        },
        confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = { done() }) { Text("Save", color = Pal.Red) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Long press on a channel: favourites, your own categories, and recording. */
@Composable
fun ChannelMenu(pid: String, ch: LiveStream, show: EpgEntry?, onMulti: () -> Unit, onRecord: () -> Unit, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val all by Repo.prefs.ownCategories.collectAsState()
    val own = all[pid] ?: Repo.prefs.ownCategories(pid)
    val favs by remember(pid) { Repo.prefs.favoritesFlow(pid, "live") }.collectAsState(initial = Repo.prefs.favorites(pid, "live"))
    var naming by remember { mutableStateOf(false) }
    if (naming) {
        NameDialog("New category", "", onDismiss = { naming = false }) {
            val c = Repo.prefs.addOwnCategory(pid, it)
            if (ch.id !in c.channels) Repo.prefs.toggleInOwn(pid, c.id, ch.id)
            Toast.makeText(ctx, "Added ${ch.name} to ${c.name}", Toast.LENGTH_SHORT).show()
            onDismiss()
        }
        return
    }
    MenuDialog(show?.title ?: ch.name, onDismiss) {
        if (show != null) Text("${fmtTime(show.start)} – ${fmtTime(show.end)} · ${ch.name}", color = Pal.Blue, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 8.dp))
        MenuLine(if (ch.id in favs) "Remove from favourites" else "Add to favourites", first = true) { toggleFav(ctx, pid, "live", ch.id, ch.name); onDismiss() }
        MenuLine("Add to multiscreen") { onMulti() }
        MenuLine("Record") { onRecord() }
        Text("Your categories", color = Pal.Red, fontSize = 14.sp, modifier = Modifier.padding(start = 8.dp, top = 12.dp, bottom = 2.dp))
        own.forEach { c -> MenuLine((if (ch.id in c.channels) "✓  " else "+  ") + c.name, if (ch.id in c.channels) Pal.Blue else Color.White) { Repo.prefs.toggleInOwn(pid, c.id, ch.id) } }
        MenuLine("New category…") { naming = true }
    }
}

@Composable
fun RecordButton(onClick: () -> Unit) = TextButton(onClick = onClick, contentPadding = PaddingValues(vertical = 8.dp)) {
    Box(Modifier.size(12.dp).background(Pal.Red, CircleShape))
    Spacer(Modifier.width(8.dp))
    Text("Record", color = Color.White, fontSize = 16.sp)
}

/** Record a channel: [show] when you picked it, otherwise whatever is on now. */
@Composable
fun RecordDialog(pid: String, streamId: String, channel: String, icon: String?, show: EpgEntry?, onStarted: (limit: Int?) -> Unit = {}, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val ask = rememberNotificationAsk()
    val now = remember { nowSec() }
    val on by produceState(show, streamId) {
        if (value == null) value = Repo.client(pid)?.shortEpg(streamId)?.firstOrNull { it.start <= now && it.end > now }
    }
    val limit by produceState<Int?>(null, pid) { value = runCatching { Repo.client(pid)?.account()?.maxConnections?.toIntOrNull() }.getOrNull()?.takeIf { it > 0 } }
    val e = on?.takeIf { it.end > now }
    val later = e != null && e.start > now + 60

    fun go(end: Long) {
        val start = if (later) e!!.start - 60 else nowSec()
        Recordings.add(ctx, pid, streamId, channel, icon, e?.title ?: channel, start, end)
        ask()
        Toast.makeText(ctx, if (later) "It will record at ${fmtTime(e!!.start)}. Find it in Downloads." else "Recording. Find it in Downloads.", Toast.LENGTH_LONG).show()
        onStarted(limit)
        onDismiss()
    }

    MenuDialog("Record ${e?.title ?: channel}", onDismiss) {
        if (later) Text("${fmtDate(e!!.start, "EEE MMM d")} at ${fmtTime(e.start)} on $channel", color = Pal.Blue, fontSize = 14.sp)
        val free = remember { ((ctx.getExternalFilesDir(null) ?: ctx.filesDir).usableSpace / 1e9) }
        Text(
            "Expect roughly 2 to 4 GB an hour in HD. This device has ${"%.0f".format(free)} GB free." +
                (if (limit == 1) " Your provider allows 1 connection at a time, so you can't watch another channel while it records." else "") +
                if (later) " Keep this device switched on and connected." else "",
            color = Pal.Muted, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
        )
        if (e != null) {
            MenuLine("Until it ends (${fmtTime(e.end)})", first = true) { go(e.end + 60) }
            MenuLine("30 minutes extra, in case it runs over") { go(e.end + 1800) }
            MenuLine("1 hour extra") { go(e.end + 3600) }
        }
        if (!later) listOf(1, 2, 3).forEach { h -> MenuLine(if (h == 1) "For 1 hour" else "For $h hours", first = e == null && h == 1) { go(nowSec() + h * 3600L) } }
    }
}
