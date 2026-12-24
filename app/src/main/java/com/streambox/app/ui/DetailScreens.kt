package com.streambox.app.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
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
import com.streambox.app.data.Downloads
import com.streambox.app.data.Episode
import com.streambox.app.data.Repo
import com.streambox.app.player.PlayItem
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
    Box(Modifier.fillMaxWidth().height(300.dp)) {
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
            IconButton(onClick = onBack, modifier = Modifier.clip(RoundedCornerShape(50)).background(Color(0x66000000))) {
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
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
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
                Button(
                    onClick = { ctx.play(pid, listOf(PlayItem("movie", m.id, m.name, info?.cover ?: m.icon, url, favType = "movie")), 0) },
                    colors = ButtonDefaults.buttonColors(containerColor = Pal.Red),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f).height(54.dp),
                ) {
                    Icon(Icons.Filled.PlayArrow, null)
                    Spacer(Modifier.width(8.dp))
                    Text("Play", fontSize = 18.sp)
                }
                OutlinedButton(
                    onClick = {
                        askNotifications()
                        val ok = Downloads.enqueue(ctx, url, m.name, ext, info?.cover ?: m.icon)
                        Toast.makeText(ctx, if (ok) "Downloading — see Downloads on the home screen" else "Couldn't start the download", Toast.LENGTH_SHORT).show()
                    },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.height(54.dp),
                ) {
                    Icon(Icons.Filled.Download, null, tint = Color.White)
                    Spacer(Modifier.width(8.dp))
                    Text("Download", color = Color.White)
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
    var season by remember { mutableStateOf<Int?>(null) }

    LoaderBody(loader) { (item, info) ->
        val seasons = info.seasons.keys.toList()
        val current = season?.takeIf { it in info.seasons } ?: seasons.firstOrNull()
        val episodes = current?.let { info.seasons[it] }.orEmpty()

        fun playEpisode(i: Int) {
            val queue = episodes.map { e ->
                PlayItem(
                    "episode", e.id, "S${e.season} E${e.num} · ${e.title}", e.image ?: info.cover ?: item?.cover,
                    client.episodeUrl(e.id, e.extension), subtitle = info.name.ifBlank { item?.name },
                )
            }
            ctx.play(pid, queue, i)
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
            item { Section("Plot", info.plot ?: item?.plot) }
            item { Section("Cast", info.cast) }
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
                itemsIndexed(episodes, key = { _, e -> e.id }) { i, e ->
                    EpisodeRow(e, onPlay = { playEpisode(i) }) {
                        askNotifications()
                        val ok = Downloads.enqueue(
                            ctx, client.episodeUrl(e.id, e.extension),
                            "${info.name} S${e.season}E${e.num} ${e.title}", e.extension, e.image ?: info.cover,
                        )
                        Toast.makeText(ctx, if (ok) "Downloading — see Downloads on the home screen" else "Couldn't start the download", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }
}

@Composable
private fun EpisodeRow(e: Episode, onPlay: () -> Unit, onDownload: () -> Unit) {
    FocusCard(onPlay, Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp)) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box {
                NetImage(
                    e.image, Modifier.width(132.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp)),
                    fallback = Icons.Filled.Movie, contentScale = ContentScale.Crop, background = Color(0xFF1A1A1A),
                )
                Icon(Icons.Filled.PlayArrow, null, tint = Color.White, modifier = Modifier.align(Alignment.Center).size(30.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("E${e.num} · ${e.title}", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                e.duration?.let { Text(it, color = Pal.Muted, fontSize = 13.sp) }
                e.plot?.let { Text(it, color = Pal.Muted, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            }
            IconButton(onClick = onDownload) { Icon(Icons.Filled.Download, "Download episode", tint = Color.White) }
        }
    }
}
