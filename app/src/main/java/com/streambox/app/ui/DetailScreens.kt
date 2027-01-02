package com.streambox.app.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.streambox.app.Tv
import com.streambox.app.rememberFocusMemory
import com.streambox.app.tvFocus
import com.streambox.app.tvRing
import com.streambox.app.tvReadable
import com.streambox.app.data.Downloads
import com.streambox.app.data.Episode
import com.streambox.app.data.Repo
import com.streambox.app.player.PlayItem
import com.streambox.app.player.episodeQueue
import com.streambox.app.player.fmtMs
import com.streambox.app.player.play

/** Backdrop + poster header shared by the movie and series pages. */
@Composable
private fun DetailHeader(
    backdrop: String?,
    poster: String?,
    title: String,
    meta: String,
    onBack: () -> Unit,
    isFav: Boolean,
    onFav: () -> Unit,
) {
    Box(Modifier.fillMaxWidth().height(if (Tv.on) 220.dp else 300.dp)) {
        AsyncImage(
            model = backdrop ?: poster,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(listOf(Color(0x99000000), Color(0x33000000), Color.Black))
            )
        )
        Row(Modifier.statusBarsPadding().padding(8.dp).fillMaxWidth()) {
            if (!Tv.on) IconButton(onClick = onBack, modifier = Modifier.clip(RoundedCornerShape(50)).background(Color(0x66000000))) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White)
            }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = onFav, modifier = Modifier.clip(RoundedCornerShape(50)).background(Color(0x66000000))) {
                Icon(if (isFav) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder, "Favourite", tint = Pal.Pink)
            }
        }
        Row(Modifier.align(Alignment.BottomStart).padding(16.dp), verticalAlignment = Alignment.Bottom) {
            NetImage(
                poster,
                Modifier.width(110.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(10.dp)),
                fallback = Icons.Filled.Movie, contentScale = ContentScale.Crop, background = Pal.Card,
            )
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(title, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (meta.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(meta, color = Pal.Muted, fontSize = 14.sp)
                }
            }
        }
    }
}

private fun meta(vararg parts: String?) = parts.filterNot { it.isNullOrBlank() }.joinToString("  •  ")

@Composable
private fun Section(label: String, body: String?) {
    if (body.isNullOrBlank()) return
    Column(Modifier.tvReadable().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(label, color = Pal.Muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Text(body, color = Color.White, fontSize = 15.sp, lineHeight = 21.sp)
    }
}

// ---------- Movie ----------

@Composable
fun MovieDetailScreen(pid: String, id: String, onBack: () -> Unit) {
    val client = remember(pid) { Repo.client(pid) } ?: return
    val ctx = LocalContext.current
    val askNotifications = rememberNotificationAsk()
    val loader = rememberLoader(pid, id) {
        val stream = client.vodStreams().firstOrNull { it.id == id } ?: error("This movie is no longer available")
        stream to runCatching { client.vodInfo(id) }.getOrNull()
    }
    val favs by Repo.prefs.favoritesFlow(pid, "movie").collectAsState(initial = emptySet())

    LoaderBody(loader) { (m, info) ->
        val ext = info?.extension ?: m.extension
        val url = client.movieUrl(m.id, ext)
        val progress by Repo.prefs.progress.collectAsState()
        val resume = progress.firstOrNull { it.same(pid, "movie", m.id) && it.pos >= 30_000 }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            DetailHeader(
                backdrop = info?.backdrop,
                poster = info?.cover ?: m.icon,
                title = m.name,
                meta = meta(info?.releaseDate?.take(4), info?.duration, info?.rating?.let { "★ $it" }),
                onBack = onBack,
                isFav = m.id in favs,
                onFav = { Repo.prefs.toggleFavorite(pid, "movie", m.id) },
            )
            Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                fun start() = ctx.play(pid, listOf(PlayItem("movie", m.id, m.name, info?.cover ?: m.icon, url, favType = "movie", ext = ext)), 0)
                Button(
                    onClick = { start() },
                    colors = ButtonDefaults.buttonColors(containerColor = Pal.Red),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f).height(54.dp).tvRing(RoundedCornerShape(12.dp)).tvFocus(rememberFocusMemory(), "play", first = true),
                ) {
                    Icon(Icons.Filled.PlayArrow, null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (resume != null) "Resume" else "Play", fontSize = 18.sp)
                }
                OutlinedButton(
                    onClick = {
                        askNotifications()
                        toastAdded(ctx, Downloads.enqueue(ctx, url, m.name, ext, info?.cover ?: m.icon, info?.tmdb))
                    },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.height(54.dp),
                ) {
                    Icon(Icons.Filled.Download, null, tint = Color.White)
                    Spacer(Modifier.width(8.dp))
                    Text("Download", color = Color.White)
                }
            }
            if (resume != null) {
                Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Stopped at ${fmtMs(resume.pos)}, ${timeLeft(resume)}", color = Pal.Muted, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        Repo.prefs.clearProgress(pid, "movie", m.id)
                        ctx.play(pid, listOf(PlayItem("movie", m.id, m.name, info?.cover ?: m.icon, url, favType = "movie", ext = ext)), 0)
                    }) { Text("Start over", color = Pal.Blue) }
                }
            }
            Section("Genre", info?.genre)
            Section("Plot", info?.plot)
            Section("Cast", info?.cast)
            Section("Director", info?.director)
            Spacer(Modifier.height(32.dp))
        }
    }
}

private fun toastAdded(ctx: android.content.Context, r: Downloads.Added) = Toast.makeText(ctx, when (r) {
    Downloads.Added.NEW -> "Added to Downloads"
    Downloads.Added.ALREADY -> "Already in your downloads"
    Downloads.Added.FAILED -> "Couldn't start the download"
}, Toast.LENGTH_SHORT).show()

// ---------- Series ----------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SeriesDetailScreen(pid: String, id: String, onBack: () -> Unit) {
    val client = remember(pid) { Repo.client(pid) } ?: return
    val ctx = LocalContext.current
    val askNotifications = rememberNotificationAsk()
    val loader = rememberLoader(pid, id) {
        val item = client.series().firstOrNull { it.id == id }
        item to client.seriesInfo(id)
    }
    val favs by Repo.prefs.favoritesFlow(pid, "series").collectAsState(initial = emptySet())
    var season by rememberSaveable { mutableStateOf<Int?>(null) }
    val mem = rememberFocusMemory()

    LoaderBody(loader) { (item, info) ->
        val seasons = info.seasons.keys.toList()
        val current = season?.takeIf { it in info.seasons } ?: seasons.firstOrNull()
        val episodes = current?.let { info.seasons[it] }.orEmpty()

        val progress by Repo.prefs.progress.collectAsState()
        var confirmSeason by remember { mutableStateOf(false) }

        fun playEpisode(e: Episode) {
            val queue = episodeQueue(client, id, info, item?.name, item?.cover)
            ctx.play(pid, queue, queue.indexOfFirst { it.id == e.id }.coerceAtLeast(0))
        }
        fun request(e: Episode) = Downloads.Request(
            client.episodeUrl(e.id, e.extension),
            "${info.name.ifBlank { item?.name ?: "" }} S${e.season}E${e.num} ${e.title}".trim(), e.extension, e.image ?: info.cover, info.tmdb,
        )
        if (confirmSeason) {
            AlertDialog(
                onDismissRequest = { confirmSeason = false },
                title = { Text("Download season $current?") },
                text = { Text("${episodes.size} episodes, one after another. Any you already have are skipped.") },
                confirmButton = { TextButton(onClick = {
                    confirmSeason = false
                    askNotifications()
                    val n = Downloads.enqueueAll(ctx, episodes.map { request(it) })
                    Toast.makeText(ctx, if (n > 0) "$n episodes added to Downloads" else "You already have this season", Toast.LENGTH_SHORT).show()
                }) { Text("Download", color = Pal.Red) } },
                dismissButton = { TextButton(onClick = { confirmSeason = false }) { Text("Cancel") } },
            )
        }

        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 32.dp)) {
            item {
                DetailHeader(
                    backdrop = info.backdrop,
                    poster = info.cover ?: item?.cover,
                    title = info.name.ifBlank { item?.name ?: "Series" },
                    meta = meta(info.releaseDate?.take(4), info.genre, info.rating?.let { "★ $it" }),
                    onBack = onBack,
                    isFav = id in favs,
                    onFav = { Repo.prefs.toggleFavorite(pid, "series", id) },
                )
            }
            // On a TV the episodes come first, so they're on screen without scrolling past text.
            if (!Tv.on) {
                item { Section("Plot", info.plot ?: item?.plot) }
                item { Section("Cast", info.cast) }
            }
            if (seasons.isEmpty()) {
                item {
                    Text("No episodes yet.", color = Pal.Muted, modifier = Modifier.padding(16.dp))
                }
            } else {
                item {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(seasons) { s ->
                            FilterChip(
                                modifier = Modifier.tvFocus(mem, "s$s", first = s == current),
                                selected = s == current,
                                onClick = { season = s },
                                label = { Text("Season $s") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = Pal.Red,
                                    selectedLabelColor = Color.White,
                                    labelColor = Color.White,
                                ),
                            )
                        }
                    }
                }
                if (episodes.size > 1) item {
                    TextButton(onClick = { confirmSeason = true }, modifier = Modifier.padding(horizontal = 8.dp)) {
                        Icon(Icons.Filled.Download, null, tint = Pal.Blue)
                        Spacer(Modifier.width(8.dp))
                        Text("Download season $current (${episodes.size} episodes)", color = Pal.Blue)
                    }
                }
                items(episodes, key = { it.id }) { e ->
                    EpisodeRow(e, progress.firstOrNull { it.same(pid, "episode", e.id) }?.fraction ?: 0f, Modifier.tvFocus(mem, "e${e.id}"), onPlay = { playEpisode(e) }) {
                        askNotifications()
                        val r = request(e)
                        toastAdded(ctx, Downloads.enqueue(ctx, r.url, r.name, r.ext, r.icon))
                    }
                }
            }
            if (Tv.on) {
                item { Section("Plot", info.plot ?: item?.plot) }
                item { Section("Cast", info.cast) }
            }
        }
    }
}

@Composable
private fun EpisodeRow(e: Episode, watched: Float, modifier: Modifier, onPlay: () -> Unit, onDownload: () -> Unit) {
    CardWithButton(onPlay, modifier, vertical = 5.dp, button = {
        IconButton(onClick = onDownload) { Icon(Icons.Filled.Download, "Download episode", tint = Color.White) }
    }) { button ->
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box {
                NetImage(
                    e.image, Modifier.width(132.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp)),
                    fallback = Icons.Filled.Movie, contentScale = ContentScale.Crop, background = Color(0xFF1A1A1A),
                )
                Icon(Icons.Filled.PlayArrow, null, tint = Color.White, modifier = Modifier.align(Alignment.Center).size(30.dp))
                Box(Modifier.align(Alignment.BottomStart).width(132.dp)) { ProgressLine(watched) }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("E${e.num} · ${e.title}", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                e.duration?.let { Text(it, color = Pal.Muted, fontSize = 13.sp) }
                e.plot?.let { Text(it, color = Pal.Muted, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            }
            button()
        }
    }
}

/**
 * A card with its own button. On a phone the button sits inside the card; on a TV it sits beside it,
 * because a remote can't step inside something it can also press.
 */
@Composable
fun CardWithButton(
    onClick: () -> Unit, modifier: Modifier, vertical: androidx.compose.ui.unit.Dp,
    button: @Composable () -> Unit, content: @Composable (inside: @Composable () -> Unit) -> Unit,
) {
    if (!Tv.on) {
        FocusCard(onClick, modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = vertical)) { content(button) }
    } else Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = vertical), verticalAlignment = Alignment.CenterVertically) {
        FocusCard(onClick, modifier.weight(1f)) { content { } }
        Spacer(Modifier.width(8.dp))
        button()
    }
}
