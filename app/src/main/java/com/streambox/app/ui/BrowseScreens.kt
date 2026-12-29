@file:kotlin.OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.streambox.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.CalendarViewWeek
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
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
import com.streambox.app.data.GuideCache
import com.streambox.app.data.channelEvent
import com.streambox.app.data.fmtDate
import com.streambox.app.data.OwnCategory
import com.streambox.app.remoteLongPress
import androidx.compose.foundation.combinedClickable
import com.streambox.app.data.Category
import com.streambox.app.rememberFocusMemory
import com.streambox.app.tvFocus
import com.streambox.app.data.LiveStream
import com.streambox.app.data.Repo
import com.streambox.app.data.XtreamClient
import com.streambox.app.data.fmtTime
import com.streambox.app.data.nowSec
import com.streambox.app.player.MultiActivity
import com.streambox.app.data.EpgEntry
import com.streambox.app.multiKeys
import com.streambox.app.player.PlayItem
import com.streambox.app.player.play

/** Long-press or heart tap: add or remove a favourite, and say which happened. */
fun toggleFav(ctx: android.content.Context, pid: String, type: String, id: String, name: String) {
    val wasFav = id in Repo.prefs.favorites(pid, type)
    Repo.prefs.toggleFavorite(pid, type, id)
    android.widget.Toast.makeText(
        ctx, if (wasFav) "Removed $name from favourites" else "Added $name to favourites", android.widget.Toast.LENGTH_SHORT,
    ).show()
}

const val CAT_ALL = "all"
const val CAT_FAV = "fav"
const val CAT_RECENT = "recent"

// ---------- Category list (Live TV Categories 4922) ----------

@Composable
fun CategoriesScreen(pid: String, type: String, onBack: () -> Unit, onOpen: (String) -> Unit) {
    val ctx = LocalContext.current
    val client = remember(pid) { Repo.client(pid) } ?: return
    val loader = rememberLoader(pid, type) {
        when (type) {
            "live" -> client.liveCategories() to client.liveStreams().size
            "movie" -> client.vodCategories() to client.vodStreams().size
            else -> client.seriesCategories() to client.series().size
        }
    }
    val favs by Repo.prefs.favoritesFlow(pid, type).collectAsState(initial = emptySet())
    val allOwn by Repo.prefs.ownCategories.collectAsState()
    val own = allOwn[pid] ?: Repo.prefs.ownCategories(pid)
    var naming by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<OwnCategory?>(null) }
    var renaming by remember { mutableStateOf<OwnCategory?>(null) }
    var adding by remember { mutableStateOf<OwnCategory?>(null) }
    if (naming) NameDialog("New category", "", onDismiss = { naming = false }) { naming = false; onOpen(Repo.prefs.addOwnCategory(pid, it).id) }
    renaming?.let { c -> NameDialog("Rename ${c.name}", c.name, onDismiss = { renaming = null }) { renaming = null; Repo.prefs.renameOwnCategory(pid, c.id, it) } }
    adding?.let { c -> com.streambox.app.player.ChannelPicker(pid, onDismiss = { adding = null }) { ch -> adding = null; if (ch.id !in c.channels) Repo.prefs.toggleInOwn(pid, c.id, ch.id) } }
    editing?.let { c ->
        MenuDialog(c.name, { editing = null }) {
            MenuLine("Add a channel", first = true) { editing = null; adding = c }
            MenuLine("Rename") { editing = null; renaming = c }
            MenuLine("Delete this category", Pal.Red) { editing = null; Repo.prefs.removeOwnCategory(pid, c.id) }
        }
    }
    val label = when (type) { "live" -> "Live TV Categories"; "movie" -> "Movie Categories"; else -> "Series Categories" }
    val count = loader.value?.second

    Column(Modifier.fillMaxSize()) {
        AppBar(if (count != null) "$label $count" else label, onBack) {
            IconButton(onClick = { onOpen(CAT_FAV) }) {
                Icon(Icons.Filled.FavoriteBorder, "Favourites", tint = Color.White)
            }
        }
        LoaderBody(loader) { (cats, _) ->
            val mem = rememberFocusMemory()
            LazyColumn(state = rememberLazyListState(), contentPadding = PaddingValues(bottom = 24.dp)) {
                item { CategoryRow("All", Modifier.tvFocus(mem, CAT_ALL, first = true)) { onOpen(CAT_ALL) } }
                if (type == "live") item {
                    CategoryRow("🔲  Multiscreen", Modifier.tvFocus(mem, "multi")) { (ctx as? android.app.Activity)?.let { MultiActivity.open(it, pid) } }
                }
                item { CategoryRow("⭐  Favorites (${favs.size})", Modifier.tvFocus(mem, CAT_FAV)) { onOpen(CAT_FAV) } }
                if (type != "series") item { CategoryRow("🕘  Recently watched", Modifier.tvFocus(mem, CAT_RECENT)) { onOpen(CAT_RECENT) } }
                if (type == "live") {
                    items(own, key = { it.id }) { c ->
                        CategoryRow("📁  ${c.name} (${c.channels.size})", Modifier.tvFocus(mem, c.id), onLong = { editing = c }) { onOpen(c.id) }
                    }
                    item { CategoryRow("➕  New category", Modifier.tvFocus(mem, "new")) { naming = true } }
                }
                items(cats, key = { it.id }) { c -> CategoryRow(c.name, Modifier.tvFocus(mem, c.id)) { onOpen(c.id) } }
            }
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun CategoryRow(text: String, modifier: Modifier = Modifier, onLong: (() -> Unit)? = null, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val focused by src.collectIsFocusedAsState()
    Text(
        text,
        color = Color.White,
        fontSize = 21.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .fillMaxWidth()
            .background(if (focused) Pal.CardFocused else Color.Transparent)
            .remoteLongPress(onLong)
            .combinedClickable(src, androidx.compose.foundation.LocalIndication.current, onLongClick = if (Tv.on) null else onLong, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 20.dp),
    )
}

// ---------- Shared toolbar state for list screens ----------

private class BrowseState(grid: Boolean = false, guide: Boolean = false) {
    var guide by mutableStateOf(guide)
    var query by mutableStateOf("")
    var searching by mutableStateOf(false)
    var favOnly by mutableStateOf(false)
    var grid by mutableStateOf(grid)
    var sort by mutableStateOf(SortMode.DEFAULT)
}

/** Keeps search text, filters and layout when you open something and come back. */
private val BrowseStateSaver = listSaver<BrowseState, Any>(
    save = { listOf(it.query, it.searching, it.favOnly, it.grid, it.sort.name, it.guide) },
    restore = {
        BrowseState().apply {
            query = it[0] as String
            searching = it[1] as Boolean
            favOnly = it[2] as Boolean
            grid = it[3] as Boolean
            sort = SortMode.valueOf(it[4] as String)
            guide = it[5] as Boolean
        }
    },
)

@Composable
private fun BrowseBar(
    title: String,
    s: BrowseState,
    onBack: () -> Unit,
    layoutButton: (@Composable () -> Unit)? = null,
) {
    BackHandler(enabled = s.searching) { s.searching = false; s.query = "" }
    val searchTitle: (@Composable RowScope.() -> Unit)? =
        if (s.searching) { { SearchField(s.query) { s.query = it } } } else null
    AppBar(
        title = title,
        onBack = { if (s.searching) { s.searching = false; s.query = "" } else onBack() },
        titleContent = searchTitle,
    ) {
        if (s.searching) {
            IconButton(onClick = { if (s.query.isEmpty()) s.searching = false else s.query = "" }) {
                Icon(Icons.Filled.Close, "Clear search", tint = Color.White)
            }
        } else {
            IconButton(onClick = { s.searching = true }) { Icon(Icons.Filled.Search, "Search", tint = Color.White) }
        }
        IconButton(onClick = { s.favOnly = !s.favOnly }) {
            Icon(
                if (s.favOnly) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                "Only favourites", tint = Pal.Pink,
            )
        }
        SortButton(s.sort) { s.sort = it }
        if (layoutButton != null) {
            layoutButton()
        } else {
            IconButton(onClick = { s.grid = !s.grid }) {
                Icon(if (s.grid) Icons.AutoMirrored.Filled.ViewList else Icons.Filled.GridView, "Change layout", tint = Color.White)
            }
        }
    }
}

/** List / Tiles / Guide picker for live TV. The choice is remembered between visits. */
@Composable
private fun LiveLayoutButton(s: BrowseState) {
    var open by remember { mutableStateOf(false) }
    val current = when { s.guide -> "guide"; s.grid -> "tiles"; else -> "list" }
    fun pick(mode: String) {
        s.guide = mode == "guide"
        s.grid = mode == "tiles"
        Repo.prefs.liveLayout = mode
        open = false
    }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(
                when (current) {
                    "guide" -> Icons.Filled.CalendarViewWeek
                    "tiles" -> Icons.Filled.GridView
                    else -> Icons.AutoMirrored.Filled.ViewList
                },
                "Change layout", tint = Color.White,
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            listOf(
                Triple("list", "List", Icons.AutoMirrored.Filled.ViewList),
                Triple("tiles", "Tiles", Icons.Filled.GridView),
                Triple("guide", "Guide (TV grid)", Icons.Filled.CalendarViewWeek),
            ).forEach { (mode, label, icon) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    leadingIcon = { Icon(icon, null) },
                    trailingIcon = { if (mode == current) Icon(Icons.Filled.Check, null, tint = Pal.Red) },
                    onClick = { pick(mode) },
                )
            }
        }
    }
}

private fun categoryTitle(catId: String, cats: List<Category>, total: Int) = when (catId) {
    CAT_ALL -> "All $total"
    CAT_FAV -> "Favorites"
    CAT_RECENT -> "Recently watched"
    else -> cats.firstOrNull { it.id == catId }?.name ?: "Channels"
}

/** The channels of a category, one of your own, or one of the built-in lists. */
fun channelsIn(pid: String, catId: String, streams: List<LiveStream>, favs: Set<String>, own: OwnCategory?): List<LiveStream> = when (catId) {
    CAT_ALL -> streams
    CAT_FAV -> streams.filter { it.id in favs }
    CAT_RECENT -> {
        val byId = streams.associateBy { it.id }
        Repo.prefs.recents(pid).filter { it.type == "live" }.mapNotNull { byId[it.id] }
    }
    else -> if (own != null) { // in the order you added them
        val byId = streams.associateBy { it.id }
        own.channels.mapNotNull { byId[it] }
    } else streams.filter { it.categoryId == catId }
}

// ---------- Live channels with EPG ----------

@Composable
fun LiveChannelsScreen(pid: String, catId: String, onBack: () -> Unit) {
    val client = remember(pid) { Repo.client(pid) } ?: return
    val ctx = LocalContext.current
    val loader = rememberLoader(pid, catId) { client.liveStreams() to client.liveCategories() }
    val favs by Repo.prefs.favoritesFlow(pid, "live").collectAsState(initial = emptySet())
    val s = rememberSaveable(saver = BrowseStateSaver) {
        val mode = Repo.prefs.liveLayout
        BrowseState(grid = mode == "tiles", guide = mode == "guide")
    }
    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()

    val data = loader.value
    val allOwn by Repo.prefs.ownCategories.collectAsState()
    val own = (allOwn[pid] ?: Repo.prefs.ownCategories(pid)).firstOrNull { it.id == catId }
    val title = own?.name ?: data?.let { categoryTitle(catId, it.second, it.first.size) } ?: "Channels"

    // Searching looks at what's on, from the saved guide: guide channel id to its next matching show.
    val guideVersion by GuideCache.version.collectAsState()
    val hits by produceState<Map<String, GuideCache.Hit>>(emptyMap(), s.query, guideVersion) {
        val words = s.query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (s.query.trim().length < 2) { value = emptyMap(); return@produceState }
        kotlinx.coroutines.delay(250) // wait for a pause in typing
        value = GuideCache.search(ctx, pid, words, limit = 20_000).asReversed().associateBy { it.channel } // soonest wins
    }
    fun hit(c: LiveStream) = if (s.query.isBlank()) null else hits[c.epgChannelId?.lowercase()]

    val shown = remember(data, catId, favs, s.query, s.sort, s.favOnly, hits, own) {
        val streams = data?.first ?: return@remember emptyList<LiveStream>()
        var list = channelsIn(pid, catId, streams, favs, own)
        if (s.favOnly) list = list.filter { it.id in favs }
        list = list.applySort(s.sort, { it.name }, { it.added })
        val q = s.query.trim()
        if (q.isEmpty()) list else {
            // Shows first, soonest first. Games written in a channel's name count as shows; plain names come last.
            val words = q.split(Regex("\\s+"))
            fun has(t: String) = words.all { t.contains(it, ignoreCase = true) }
            val typed = com.streambox.app.data.titleWords(q)
            val shows = list.filter { hit(it) != null }.sortedBy { hit(it)!!.start }
            val games = list.filter { hit(it) == null && channelEvent(it.name)?.let { e -> com.streambox.app.data.titleHas(e.title, typed, typing = true) } == true }
            (shows + games + list.filter { has(it.name) }).distinctBy { it.id }
        }
    }

    val mem = rememberFocusMemory()
    var menu by remember { mutableStateOf<Pair<LiveStream, EpgEntry?>?>(null) }
    val add = com.streambox.app.player.rememberMultiAdd(pid)
    var picking by remember { mutableStateOf(false) }
    var record by remember { mutableStateOf<Pair<LiveStream, EpgEntry?>?>(null) }
    menu?.let { (ch, e) -> ChannelMenu(pid, ch, e, onMulti = { menu = null; add(ch, e, false) }, onRecord = { menu = null; record = ch to e }) { menu = null } }
    record?.let { (ch, e) -> RecordDialog(pid, ch.id, ch.name, ch.icon, e) { record = null } }
    if (picking && own != null) com.streambox.app.player.ChannelPicker(pid, onDismiss = { picking = false }) { ch ->
        picking = false
        if (ch.id !in own.channels) Repo.prefs.toggleInOwn(pid, own.id, ch.id)
    }
    fun found(ch: LiveStream) = hit(ch)?.let { EpgEntry(it.title, "", it.start, it.end) }
    fun playAt(i: Int) {
        val fmt = Repo.prefs.liveFormat
        ctx.play(pid, shown.map {
            PlayItem("live", it.id, it.name, it.icon, client.liveUrl(it.id, fmt), favType = "live")
        }, i)
    }

    Column(Modifier.fillMaxSize()) {
        BrowseBar(title, s, onBack, layoutButton = { LiveLayoutButton(s) })
        LoaderBody(loader) {
            when {
                own != null && own.channels.isEmpty() -> MessageView(
                    Icons.Filled.Tv, "No channels in ${own.name} yet",
                    if (Tv.on) "Add one here, or hold OK on any channel." else "Add one here, or long-press any channel.",
                    actionLabel = "Add a channel", onAction = { picking = true },
                )
                shown.isEmpty() -> MessageView(
                    Icons.Filled.Tv,
                    if (s.query.isNotBlank()) "Nothing on matches \"${s.query}\"" else "Nothing here yet",
                    if (catId == CAT_FAV && s.query.isBlank()) { if (Tv.on) "Press ⏯ on a channel to add it to favourites." else "Long-press a channel and choose Add to favourites." } else null,
                )
                s.guide && s.query.isBlank() -> EpgGuide( // results show as a list, with the show that matched
                    pid = pid,
                    channels = shown,
                    client = client,
                    favs = favs,
                    listState = listState,
                    focus = mem,
                    onPlay = { playAt(it) },
                    onToggleFav = { toggleFav(ctx, pid, "live", it.id, it.name) },
                    onMenu = { ch, e -> menu = ch to e },
                    onAdd = add,
                    onAlert = { title ->
                        val added = Repo.prefs.addTopic(com.streambox.app.data.Topic(label = title, query = title))
                        if (added) com.streambox.app.data.Alerts.scanNow(ctx)
                        android.widget.Toast.makeText(
                            ctx,
                            if (added) "You'll be notified 15 min before \"$title\" airs" else "Already on your alert list",
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    },
                )
                s.grid -> LazyVerticalGrid(
                    state = gridState,
                    columns = GridCells.Adaptive(160.dp),
                    contentPadding = PaddingValues(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    itemsIndexed(shown, key = { _, c -> c.id }) { i, ch ->
                        ChannelTile(ch, client, ch.id in favs, hit(ch), Modifier.tvFocus(mem, ch.id, i == 0).multiKeys { quick -> add(ch, found(ch), quick) }, { playAt(i) }, { toggleFav(ctx, pid, "live", ch.id, ch.name) }) { menu = ch to found(ch) }
                    }
                }
                else -> LazyColumn(state = listState, contentPadding = PaddingValues(vertical = 8.dp)) {
                    itemsIndexed(shown, key = { _, c -> c.id }) { i, ch ->
                        ChannelRow(ch, client, ch.id in favs, hit(ch), Modifier.tvFocus(mem, ch.id, i == 0).multiKeys { quick -> add(ch, found(ch), quick) }, { playAt(i) }, { toggleFav(ctx, pid, "live", ch.id, ch.name) }) { menu = ch to found(ch) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChannelRow(ch: LiveStream, client: XtreamClient, fav: Boolean, hit: GuideCache.Hit?, modifier: Modifier, onClick: () -> Unit, onFav: () -> Unit, onLong: () -> Unit) {
    FocusCard(onClick, modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), onLongClick = onLong, onFav = onFav) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            NetImage(ch.icon, Modifier.size(width = 76.dp, height = 76.dp).clip(RoundedCornerShape(4.dp)))
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SlidingText(ch.name, Color.White, 18.sp, Modifier.weight(1f, fill = false), FontWeight.Medium)
                    if (fav) {
                        Spacer(Modifier.width(6.dp))
                        Icon(Icons.Filled.Favorite, "Remove from favourites", tint = Pal.Pink,
                            modifier = Modifier.clip(RoundedCornerShape(50)).clickable(onClick = onFav).padding(4.dp).size(18.dp))
                    }
                }
                Spacer(Modifier.height(4.dp))
                hit?.let { MatchLine(it) }
                EpgLines(ch, client, max = 4)
            }
        }
    }
}

@Composable
private fun ChannelTile(ch: LiveStream, client: XtreamClient, fav: Boolean, hit: GuideCache.Hit?, modifier: Modifier, onClick: () -> Unit, onFav: () -> Unit, onLong: () -> Unit) {
    FocusCard(onClick, modifier.fillMaxWidth(), onLongClick = onLong, onFav = onFav) {
        Column(Modifier.padding(12.dp)) {
            Box {
                NetImage(ch.icon, Modifier.fillMaxWidth().height(90.dp).clip(RoundedCornerShape(6.dp)))
                if (fav) Icon(Icons.Filled.Favorite, "Remove from favourites", tint = Pal.Pink,
                    modifier = Modifier.align(Alignment.TopEnd).clip(RoundedCornerShape(50)).background(Color(0x88000000)).clickable(onClick = onFav).padding(6.dp).size(18.dp))
            }
            Spacer(Modifier.height(8.dp))
            SlidingText(ch.name, Color.White, 15.sp, fontWeight = FontWeight.Medium)
            hit?.let { MatchLine(it) }
            EpgLines(ch, client, max = 1)
        }
    }
}

/** "18:00 - SC" in blue for what's on now, then the next few in grey. Loads lazily as rows appear. */
@Composable
private fun EpgLines(ch: LiveStream, client: XtreamClient, max: Int) {
    val none = channelEvent(ch.name)?.title?.ifEmpty { null } ?: "No EPG info"
    if (ch.epgChannelId.isNullOrBlank()) {
        SlidingText(none, Pal.Muted, 15.sp)
        return
    }
    val epg by produceState(client.cachedEpg(ch.id), ch.id) {
        if (value == null) value = client.shortEpg(ch.id)
    }
    val now = nowSec()
    val upcoming = epg?.filter { it.end > now }?.take(max)
    when {
        upcoming == null -> Text("…", color = Pal.Muted, fontSize = 15.sp)
        upcoming.isEmpty() -> SlidingText(none, Pal.Muted, 15.sp)
        else -> upcoming.forEachIndexed { i, e ->
            SlidingText(
                "${fmtTime(e.start)} - ${e.title}",
                color = if (i == 0) Pal.Blue else Pal.Muted,
                fontSize = if (i == 0) 16.sp else 15.sp,
                fontWeight = if (i == 0) FontWeight.Medium else FontWeight.Normal,
            )
        }
    }
}

// ---------- Movies & series ----------

private data class Poster(
    val id: String,
    val name: String,
    val image: String?,
    val categoryId: String?,
    val rating: String?,
    val added: Long,
)

@Composable
fun PosterBrowseScreen(pid: String, type: String, catId: String, onBack: () -> Unit, onOpen: (String) -> Unit) {
    val client = remember(pid) { Repo.client(pid) } ?: return
    val ctx = LocalContext.current
    val loader = rememberLoader(pid, type, catId) {
        if (type == "movie") {
            client.vodStreams().map { Poster(it.id, it.name, it.icon, it.categoryId, it.rating, it.added) } to client.vodCategories()
        } else {
            client.series().map { Poster(it.id, it.name, it.cover, it.categoryId, it.rating, it.lastModified) } to client.seriesCategories()
        }
    }
    val favs by Repo.prefs.favoritesFlow(pid, type).collectAsState(initial = emptySet())
    val s = rememberSaveable(saver = BrowseStateSaver) { BrowseState(grid = true) }
    val mem = rememberFocusMemory()
    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()
    val data = loader.value
    val title = data?.let { categoryTitle(catId, it.second, it.first.size) } ?: if (type == "movie") "Movies" else "Series"

    val shown = remember(data, catId, favs, s.query, s.sort, s.favOnly) {
        val all = data?.first ?: return@remember emptyList<Poster>()
        var list = when (catId) {
            CAT_ALL -> all
            CAT_FAV -> all.filter { it.id in favs }
            CAT_RECENT -> {
                val byId = all.associateBy { it.id }
                Repo.prefs.recents(pid).filter { it.type == type }.mapNotNull { byId[it.id] }
            }
            else -> all.filter { it.categoryId == catId }
        }
        if (s.favOnly) list = list.filter { it.id in favs }
        if (s.query.isNotBlank()) list = list.filter { it.name.contains(s.query.trim(), ignoreCase = true) }
        list.applySort(s.sort, { it.name }, { it.added })
    }

    Column(Modifier.fillMaxSize()) {
        BrowseBar(title, s, onBack)
        LoaderBody(loader) {
            when {
                shown.isEmpty() -> MessageView(
                    Icons.Filled.Movie,
                    if (s.query.isNotBlank()) "Nothing matches \"${s.query}\"" else "Nothing here yet",
                    if (catId == CAT_FAV && s.query.isBlank()) { if (Tv.on) "Press ⏯ on a poster to add it to favourites." else "Long-press a poster to add it to favourites." } else null,
                )
                s.grid -> LazyVerticalGrid(
                    state = gridState,
                    columns = GridCells.Adaptive(112.dp),
                    contentPadding = PaddingValues(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    itemsIndexed(shown, key = { _, p -> p.id }) { i, p ->
                        PosterTile(p, p.id in favs, Modifier.tvFocus(mem, p.id, i == 0), { onOpen(p.id) }) { toggleFav(ctx, pid, type, p.id, p.name) }
                    }
                }
                else -> LazyColumn(state = listState, contentPadding = PaddingValues(vertical = 8.dp)) {
                    itemsIndexed(shown, key = { _, p -> p.id }) { i, p ->
                        PosterRow(p, p.id in favs, Modifier.tvFocus(mem, p.id, i == 0), { onOpen(p.id) }) { toggleFav(ctx, pid, type, p.id, p.name) }
                    }
                }
            }
        }
    }
}

@Composable
private fun PosterTile(p: Poster, fav: Boolean, modifier: Modifier, onClick: () -> Unit, onLong: () -> Unit) {
    FocusCard(onClick, modifier.fillMaxWidth(), onLongClick = onLong, onFav = onLong, shape = RoundedCornerShape(10.dp), color = Color.Transparent) {
        Column {
            Box {
                NetImage(
                    p.image,
                    Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(RoundedCornerShape(10.dp)),
                    fallback = Icons.Filled.Movie,
                    contentScale = ContentScale.Crop,
                    background = Pal.Card,
                )
                if (fav) Icon(Icons.Filled.Favorite, "Remove from favourites", tint = Pal.Pink,
                    modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).clip(RoundedCornerShape(50)).background(Color(0x88000000)).clickable(onClick = onLong).padding(6.dp).size(18.dp))
                RatingBadge(p.rating, Modifier.align(Alignment.BottomStart).padding(6.dp))
            }
            Spacer(Modifier.height(6.dp))
            Text(p.name, color = Color.White, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 2.dp, vertical = 2.dp))
        }
    }
}

@Composable
private fun PosterRow(p: Poster, fav: Boolean, modifier: Modifier, onClick: () -> Unit, onLong: () -> Unit) {
    FocusCard(onClick, modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), onLongClick = onLong, onFav = onLong) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            NetImage(p.image, Modifier.width(60.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(6.dp)),
                fallback = Icons.Filled.Movie, contentScale = ContentScale.Crop, background = Color(0xFF1A1A1A))
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(p.name, color = Color.White, fontSize = 17.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                RatingBadge(p.rating, Modifier.padding(top = 4.dp))
            }
            if (fav) IconButton(onClick = onLong) { Icon(Icons.Filled.Favorite, "Remove from favourites", tint = Pal.Pink) }
        }
    }
}

@Composable
fun RatingBadge(rating: String?, modifier: Modifier = Modifier) {
    val r = rating?.toDoubleOrNull()?.takeIf { it > 0 } ?: return
    Row(
        modifier.clip(RoundedCornerShape(6.dp)).background(Color(0xCC000000)).padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.Star, null, tint = Pal.Yellow, modifier = Modifier.size(12.dp))
        Spacer(Modifier.width(3.dp))
        Text(String.format("%.1f", r), color = Color.White, fontSize = 12.sp)
    }
}

/** The show that made a channel match a search. */
@Composable
private fun MatchLine(h: GuideCache.Hit) {
    val now = nowSec()
    val at = if (h.start <= now) "On now" else (if (h.start - now > 20 * 3600) fmtDate(h.start, "EEE") + " " else "") + fmtTime(h.start)
    SlidingText("$at - ${h.title}", Pal.Yellow, 16.sp, fontWeight = FontWeight.Medium)
}
