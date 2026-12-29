package com.streambox.app.player

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed as listItemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.streambox.app.FocusMemory
import com.streambox.app.Tv
import com.streambox.app.data.LiveStream
import com.streambox.app.notFocusedFirst
import com.streambox.app.rememberFocusMemory
import com.streambox.app.remoteLongPress
import com.streambox.app.remoteTextField
import com.streambox.app.tvFocus
import com.streambox.app.data.Preset
import com.streambox.app.data.Repo
import com.streambox.app.ui.NetImage
import com.streambox.app.ui.Pal

/** Side panel of channel buttons. Tap to switch channel, long-press to set or clear a slot. */
@Composable
fun PresetPanel(c: PlayerController, modifier: Modifier = Modifier) {
    val pid = c.pid
    val client = remember(pid) { Repo.client(pid) }
    var slots by remember(pid) { mutableStateOf(Repo.prefs.presets(pid)) }
    var editing by remember { mutableStateOf<Int?>(null) }
    var picking by remember { mutableStateOf<Int?>(null) }
    val current = c.current
    val mem = remember { FocusMemory(slots.indexOfFirst { it != null && it.id == current?.id }.takeIf { it >= 0 }?.toString()) }

    fun set(i: Int, p: Preset?) {
        Repo.prefs.setPreset(pid, i, p)
        slots = Repo.prefs.presets(pid)
    }

    fun go(p: Preset) {
        val cl = client ?: return
        c.playItem(PlayItem("live", p.id, p.name, p.icon, cl.liveUrl(p.id, Repo.prefs.liveFormat), favType = "live"))
    }

    Column(modifier.background(Color(0xFF0E0E0E)).padding(12.dp)) {
        Text("Presets", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        Text(if (Tv.on) "OK to switch · hold OK to change" else "Tap to switch · long-press to change", color = Pal.Muted, fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))
        LazyVerticalGrid(
            columns = GridCells.Adaptive(130.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f),
        ) {
            itemsIndexed(slots) { i, p ->
                PresetButton(
                    number = i + 1,
                    preset = p,
                    modifier = Modifier.tvFocus(mem, "$i", first = i == 0).remoteLongPress({ editing = i }),
                    active = p != null && current?.kind == "live" && current?.id == p.id,
                    onClick = { if (p != null) go(p) else editing = i },
                    onLongClick = { editing = i },
                )
            }
        }
    }

    editing?.let { i ->
        val p = slots.getOrNull(i)
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text("Preset ${i + 1}") },
            text = {
                Column {
                    if (current != null && current.kind == "live") {
                        TextButton(onClick = { set(i, Preset(current.id, current.name, current.icon)); editing = null }) {
                            Text("Set to ${current.name}", color = Pal.Blue, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    TextButton(onClick = { picking = i; editing = null }) { Text("Choose a channel…", color = Pal.Blue) }
                    if (p != null) {
                        TextButton(onClick = { set(i, null); editing = null }) { Text("Clear this preset", color = Pal.Red) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { editing = null }) { Text("Close") } },
        )
    }

    picking?.let { i ->
        ChannelPicker(pid, onDismiss = { picking = null }) { ch ->
            set(i, Preset(ch.id, ch.name, ch.icon))
            picking = null
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PresetButton(number: Int, preset: Preset?, active: Boolean, modifier: Modifier, onClick: () -> Unit, onLongClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier
            .fillMaxWidth()
            .height(92.dp)
            .clip(shape)
            .background(if (active) Color(0xFF3A1518) else Color(0xFF1E1E1E))
            .then(if (active) Modifier.border(2.dp, Pal.Red, shape) else Modifier)
            .combinedClickable(onClick = onClick, onLongClick = if (Tv.on) null else onLongClick)
            .padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (preset == null) {
            Icon(Icons.Filled.Add, null, tint = Color(0xFF666666), modifier = Modifier.size(26.dp))
            Text("Preset $number", color = Color(0xFF777777), fontSize = 12.sp)
        } else {
            NetImage(preset.icon, Modifier.fillMaxWidth().height(40.dp), background = Color.Transparent)
            Spacer(Modifier.height(6.dp))
            Text(
                "$number · ${preset.name}", color = Color.White, fontSize = 12.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
            )
        }
    }
}

/** Search across every live channel in the profile and pick one. */
@Composable
fun ChannelPicker(pid: String, onDismiss: () -> Unit, onShow: ((com.streambox.app.ui.ShowHit) -> Unit)? = null, queue: Boolean = false, onPick: (LiveStream) -> Unit) {
    val mem = rememberFocusMemory()
    val client = remember(pid) { Repo.client(pid) }
    val all by produceState(emptyList<LiveStream>(), client) {
        // Favourites first: they're the ones you're most likely to want
        val favs = Repo.prefs.favorites(pid, "live")
        value = runCatching { client?.liveStreams() ?: emptyList() }.getOrDefault(emptyList()).sortedBy { if (it.id in favs) 0 else 1 }
    }
    var query by remember { mutableStateOf("") }
    var programs by remember { mutableStateOf(queue) }
    val found = if (programs) rememberShowHits(pid, all, query) else null
    val hits = if (queue) found?.filter { it.timed && it.start > com.streambox.app.data.nowSec() } else found // only what hasn't started can wait
    val shown = remember(all, query) {
        val q = query.trim()
        (if (q.isEmpty()) all else all.filter { it.name.contains(q, ignoreCase = true) }).take(300)
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(16.dp), color = Color(0xFF1C1C1C), modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp)) {
            Column(Modifier.padding(16.dp)) {
                Text(if (queue) "Queue a program" else if (onShow != null) "Choose a channel or program" else "Choose a channel", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                if (onShow != null && !queue) SearchTabs(programs) { programs = it }
                Spacer(Modifier.height(10.dp))
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    textStyle = TextStyle(color = Color.White, fontSize = 17.sp),
                    cursorBrush = SolidColor(Pal.Red),
                    modifier = Modifier.fillMaxWidth().notFocusedFirst().remoteTextField().clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF2A2A2A)).padding(12.dp),
                    decorationBox = { inner ->
                        Box { if (query.isEmpty()) Text(if (programs) "Search programs, such as world juniors" else "Search channels", color = Color(0xFF777777), fontSize = 17.sp); inner() }
                    },
                )
                Spacer(Modifier.height(8.dp))
                if (all.isEmpty()) {
                    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = Pal.Red)
                    }
                } else if (programs) {
                    if (hits.isNullOrEmpty()) NoShows(query, hits == null)
                    LazyColumn(Modifier.weight(1f, fill = false)) {
                        listItemsIndexed(hits.orEmpty(), key = { _, h -> "${h.channel.id}|${h.start}" }) { _, h -> ShowLine(h, Modifier.fillMaxWidth().clickable { onShow?.invoke(h) }.padding(8.dp)) }
                    }
                } else {
                    LazyColumn(Modifier.weight(1f, fill = false)) {
                        listItemsIndexed(shown, key = { _, ch -> ch.id }) { i, ch ->
                            Row(
                                Modifier.tvFocus(mem, ch.id, first = i == 0).fillMaxWidth().clickable { onPick(ch) }.padding(horizontal = if (Tv.on) 8.dp else 0.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                NetImage(ch.icon, Modifier.size(width = 52.dp, height = 36.dp).clip(RoundedCornerShape(4.dp)))
                                Spacer(Modifier.width(12.dp))
                                Text(ch.name, color = Color.White, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) { Text("Cancel") }
            }
        }
    }
}
