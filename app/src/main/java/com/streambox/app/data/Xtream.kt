package com.streambox.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.DecodeSequenceMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeToSequence
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import android.os.Build
import android.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

// ---------- Models ----------

data class Category(val id: String, val name: String)

data class AccountInfo(
    val status: String?,
    val expDate: Long?,          // epoch seconds, null = never expires
    val maxConnections: String?,
    val activeConnections: String?,
    val createdAt: Long?,
    val isTrial: Boolean,
)

data class LiveStream(
    val id: String,
    val num: Int,
    val name: String,
    val icon: String?,
    val categoryId: String?,
    val epgChannelId: String?,
    val hasArchive: Boolean,
    val archiveDays: Int,
    val added: Long,
)

data class VodStream(
    val id: String,
    val name: String,
    val icon: String?,
    val categoryId: String?,
    val extension: String,
    val rating: String?,
    val added: Long,
)

data class SeriesItem(
    val id: String,
    val name: String,
    val cover: String?,
    val categoryId: String?,
    val plot: String?,
    val rating: String?,
    val lastModified: Long,
)

data class EpgEntry(
    val title: String,
    val description: String,
    val start: Long, // epoch seconds
    val end: Long,
    val hasArchive: Boolean = false,
)

data class VodInfo(
    val plot: String?,
    val cast: String?,
    val director: String?,
    val genre: String?,
    val releaseDate: String?,
    val rating: String?,
    val duration: String?,
    val backdrop: String?,
    val cover: String?,
    val extension: String?,
    val tmdb: String? = null,
)

data class Episode(
    val id: String,
    val title: String,
    val season: Int,
    val num: Int,
    val extension: String,
    val plot: String?,
    val image: String?,
    val duration: String?,
)

data class SeriesInfo(
    val name: String,
    val cover: String?,
    val backdrop: String?,
    val plot: String?,
    val genre: String?,
    val rating: String?,
    val releaseDate: String?,
    val cast: String?,
    val seasons: Map<Int, List<Episode>>,
    val tmdb: String? = null,
)

// ---------- JSON helpers (Xtream panels mix strings, numbers and nulls freely) ----------

private fun JsonElement?.str(): String? =
    (this as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }

private fun JsonObject.s(key: String): String? = this[key].str()
private fun JsonObject.l(key: String): Long? = s(key)?.let { it.toLongOrNull() ?: it.toDoubleOrNull()?.toLong() }
private fun JsonObject.i(key: String): Int? = s(key)?.let { it.toIntOrNull() ?: it.toDoubleOrNull()?.toInt() }
private fun JsonElement?.objects(): List<JsonObject> = (this as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()

private fun decodeB64(s: String?): String {
    if (s.isNullOrBlank()) return ""
    return try {
        val t = s.trim()
        // The older decoder skips odd characters instead of refusing them, so check for plain text first.
        if (!t.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '/' || it == '=' }) return s
        String(if (Build.VERSION.SDK_INT >= 26) java.util.Base64.getDecoder().decode(t) else Base64.decode(t, Base64.DEFAULT), Charsets.UTF_8)
    } catch (e: IllegalArgumentException) {
        s // some panels send plain text
    }
}

fun nowSec(): Long = System.currentTimeMillis() / 1000

/** Loads once, then serves from memory until the client is thrown away. */
private class Cached<T>(private val loader: suspend () -> T) {
    private val mutex = Mutex()
    @Volatile private var value: T? = null
    suspend fun get(): T = value ?: mutex.withLock { value ?: loader().also { value = it } }
}

// ---------- Client ----------

const val USER_AGENT = "Streambox/1.0 (Android)"

/** Talks to an Xtream Codes compatible panel (player_api.php). */
class XtreamClient(val profile: Profile, private val http: OkHttpClient) {

    private val base = profile.base
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Volatile var serverTimezone: String? = null
        private set

    private fun request(vararg params: Pair<String, String>): Request {
        val url = "$base/player_api.php".toHttpUrlOrNull()?.newBuilder()?.apply {
            addQueryParameter("username", profile.username)
            addQueryParameter("password", profile.password)
            params.forEach { (k, v) -> addQueryParameter(k, v) }
        }?.build() ?: throw IOException("The server URL isn't valid")
        return Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
    }

    /**
     * Big lists (tens of thousands of movies) are read one entry at a time. Holding the whole reply
     * in memory first can crash a Fire TV Stick.
     */
    @OptIn(ExperimentalSerializationApi::class)
    private suspend fun <T : Any> list(action: String, map: (JsonObject) -> T?): List<T> = withContext(Dispatchers.IO) {
        http.newCall(request("action" to action)).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("The server returned HTTP ${resp.code}")
            val input = resp.body?.byteStream()?.buffered(64 * 1024) ?: throw IOException("The server sent an empty reply")
            input.mark(256)
            var c = input.read()
            while (c == ' '.code || c == '\n'.code || c == '\r'.code || c == '\t'.code) c = input.read()
            if (c < 0) throw IOException("The server sent an empty reply")
            input.reset()
            try {
                if (c != '['.code) { // an empty or error reply, not a list
                    json.parseToJsonElement(String(input.readBytes(), Charsets.UTF_8))
                    emptyList()
                } else {
                    json.decodeToSequence<JsonElement>(input, DecodeSequenceMode.ARRAY_WRAPPED)
                        .mapNotNull { (it as? JsonObject)?.let(map) }.toList()
                }
            } catch (e: IllegalArgumentException) {
                throw IOException("The server didn't send valid data — is this an Xtream Codes URL?")
            }
        }
    }

    private suspend fun call(vararg params: Pair<String, String>): JsonElement = withContext(Dispatchers.IO) {
        http.newCall(request(*params)).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("The server returned HTTP ${resp.code}")
            val text = resp.body?.string().orEmpty()
            if (text.isBlank()) throw IOException("The server sent an empty reply")
            try {
                json.parseToJsonElement(text)
            } catch (e: Exception) {
                throw IOException("The server didn't send valid data — is this an Xtream Codes URL?")
            }
        }
    }

    // ----- Account -----

    suspend fun account(): AccountInfo {
        val root = call() as? JsonObject ?: throw IOException("Login failed — check the username and password")
        val ui = root["user_info"] as? JsonObject ?: throw IOException("Login failed — check the username and password")
        if (ui.s("auth") == "0") throw IOException("Login failed — check the username and password")
        serverTimezone = (root["server_info"] as? JsonObject)?.s("timezone")
        return AccountInfo(
            status = ui.s("status"),
            expDate = ui.l("exp_date"),
            maxConnections = ui.s("max_connections"),
            activeConnections = ui.s("active_cons"),
            createdAt = ui.l("created_at"),
            isTrial = ui.s("is_trial") == "1",
        )
    }

    // ----- Catalogues -----

    private fun parseCats(e: JsonElement) = e.objects().mapNotNull { o ->
        val id = o.s("category_id") ?: return@mapNotNull null
        Category(id, o.s("category_name") ?: "Untitled")
    }.distinctBy { it.id }

    private val liveCats = Cached { parseCats(call("action" to "get_live_categories")) }
    private val vodCats = Cached { parseCats(call("action" to "get_vod_categories")) }
    private val seriesCats = Cached { parseCats(call("action" to "get_series_categories")) }

    private val live = Cached {
        list("get_live_streams") { o ->
            LiveStream(
                id = o.s("stream_id") ?: return@list null,
                num = o.i("num") ?: 0,
                name = o.s("name") ?: "Channel",
                icon = o.s("stream_icon"),
                categoryId = o.s("category_id"),
                epgChannelId = o.s("epg_channel_id"),
                hasArchive = o.s("tv_archive") == "1",
                archiveDays = o.i("tv_archive_duration") ?: 0,
                added = o.l("added") ?: 0,
            )
        }.distinctBy { it.id }
    }

    private val vod = Cached {
        list("get_vod_streams") { o ->
            VodStream(
                id = o.s("stream_id") ?: return@list null,
                name = o.s("name") ?: "Movie",
                icon = o.s("stream_icon"),
                categoryId = o.s("category_id"),
                extension = o.s("container_extension") ?: "mp4",
                rating = o.s("rating"),
                added = o.l("added") ?: 0,
            )
        }.distinctBy { it.id }
    }

    private val seriesList = Cached {
        list("get_series") { o ->
            SeriesItem(
                id = o.s("series_id") ?: return@list null,
                name = o.s("name") ?: "Series",
                cover = o.s("cover"),
                categoryId = o.s("category_id"),
                plot = o.s("plot"),
                rating = o.s("rating"),
                lastModified = o.l("last_modified") ?: 0,
            )
        }.distinctBy { it.id }
    }

    suspend fun liveCategories() = liveCats.get()
    suspend fun vodCategories() = vodCats.get()
    suspend fun seriesCategories() = seriesCats.get()
    suspend fun liveStreams() = live.get()
    suspend fun vodStreams() = vod.get()
    suspend fun series() = seriesList.get()

    // ----- EPG -----

    private val epgCache = ConcurrentHashMap<String, List<EpgEntry>>()
    private val epgGate = Semaphore(6) // don't hammer the panel while scrolling

    private fun parseEpg(e: JsonElement): List<EpgEntry> {
        val listings = (e as? JsonObject)?.get("epg_listings") ?: return emptyList()
        return listings.objects().mapNotNull { o ->
            val start = o.l("start_timestamp") ?: return@mapNotNull null
            val end = o.l("stop_timestamp") ?: o.l("end_timestamp") ?: return@mapNotNull null
            if (end <= start) return@mapNotNull null
            EpgEntry(
                title = decodeB64(o.s("title")).ifBlank { "Untitled" },
                description = decodeB64(o.s("description")),
                start = start,
                end = end,
                hasArchive = o.s("has_archive") == "1",
            )
        }.sortedBy { it.start }
    }

    /** Cached short EPG for a channel, or null if it hasn't been fetched (or has gone stale). */
    fun cachedEpg(streamId: String): List<EpgEntry>? =
        epgCache[streamId]?.takeIf { it.isEmpty() || it.last().end > nowSec() }

    /** Now and next few programmes. Never throws for network errors — returns an empty list. */
    suspend fun shortEpg(streamId: String): List<EpgEntry> {
        cachedEpg(streamId)?.let { return it }
        return epgGate.withPermit {
            cachedEpg(streamId) ?: run {
                val list = try {
                    parseEpg(call("action" to "get_short_epg", "stream_id" to streamId, "limit" to "60"))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emptyList()
                }
                epgCache[streamId] = list
                list
            }
        }
    }

    private val guideCache = ConcurrentHashMap<String, List<EpgEntry>>()

    fun cachedGuide(streamId: String): List<EpgEntry>? =
        guideCache[streamId]?.takeIf { it.isEmpty() || it.last().end > nowSec() + 6 * 3600 }

    /**
     * Schedule for the guide grid: the channel's full table (usually days ahead), trimmed to the
     * next ~30 hours. Falls back to the short EPG when the panel doesn't offer the full table.
     */
    suspend fun guideEpg(streamId: String): List<EpgEntry> {
        cachedGuide(streamId)?.let { return it }
        val now = nowSec()
        val full = epgGate.withPermit {
            try {
                parseEpg(call("action" to "get_simple_data_table", "stream_id" to streamId))
                    .filter { it.end > now - 3600 && it.start < now + 30 * 3600 }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            }
        }
        val result = if (full.any { it.end > now }) full else shortEpg(streamId)
        guideCache[streamId] = result
        return result
    }

    /** Full EPG including the past (used for catch-up). */
    suspend fun fullEpg(streamId: String): List<EpgEntry> {
        if (serverTimezone == null) runCatching { account() }
        return parseEpg(call("action" to "get_simple_data_table", "stream_id" to streamId))
    }

    // ----- Details -----

    suspend fun vodInfo(id: String): VodInfo {
        val root = call("action" to "get_vod_info", "vod_id" to id) as? JsonObject
            ?: throw IOException("No details for this movie")
        val info = root["info"] as? JsonObject
        val data = root["movie_data"] as? JsonObject
        return VodInfo(
            plot = info?.s("plot") ?: info?.s("description"),
            cast = info?.s("cast") ?: info?.s("actors"),
            director = info?.s("director"),
            genre = info?.s("genre"),
            releaseDate = info?.s("releasedate") ?: info?.s("release_date"),
            rating = info?.s("rating"),
            duration = info?.s("duration"),
            backdrop = (info?.get("backdrop_path") as? JsonArray)?.firstOrNull().str() ?: info?.s("backdrop_path"),
            cover = info?.s("movie_image") ?: info?.s("cover_big"),
            extension = data?.s("container_extension"),
            tmdb = info?.s("tmdb_id") ?: info?.s("tmdb") ?: data?.s("tmdb_id") ?: data?.s("tmdb"),
        )
    }

    suspend fun seriesInfo(id: String): SeriesInfo {
        val root = call("action" to "get_series_info", "series_id" to id) as? JsonObject
            ?: throw IOException("No details for this series")
        val info = root["info"] as? JsonObject
        val seasons = sortedMapOf<Int, MutableList<Episode>>()

        fun addEpisodes(seasonKey: Int?, arr: JsonElement) {
            arr.objects().forEach { o ->
                val epId = o.s("id") ?: return@forEach
                val season = o.i("season") ?: seasonKey ?: 1
                val epInfo = o["info"] as? JsonObject
                if (seasons[season]?.any { it.id == epId } == true) return@forEach
                seasons.getOrPut(season) { mutableListOf() } += Episode(
                    id = epId,
                    title = o.s("title") ?: "Episode",
                    season = season,
                    num = o.i("episode_num") ?: 0,
                    extension = o.s("container_extension") ?: "mp4",
                    plot = epInfo?.s("plot"),
                    image = epInfo?.s("movie_image") ?: epInfo?.s("cover_big"),
                    duration = epInfo?.s("duration"),
                )
            }
        }

        when (val eps = root["episodes"]) {
            is JsonObject -> eps.forEach { (k, v) -> addEpisodes(k.toIntOrNull(), v) }
            is JsonArray -> eps.forEach { addEpisodes(null, it) }
            else -> Unit
        }

        return SeriesInfo(
            name = info?.s("name") ?: "",
            cover = info?.s("cover"),
            backdrop = (info?.get("backdrop_path") as? JsonArray)?.firstOrNull().str(),
            plot = info?.s("plot"),
            genre = info?.s("genre"),
            rating = info?.s("rating"),
            releaseDate = info?.s("releaseDate") ?: info?.s("release_date"),
            cast = info?.s("cast"),
            seasons = seasons.mapValues { (_, list) -> list.sortedBy { it.num } },
            tmdb = info?.s("tmdb") ?: info?.s("tmdb_id"),
        )
    }

    // ----- Stream URLs -----

    private fun streamUrl(vararg segments: String): String {
        val b: HttpUrl.Builder = base.toHttpUrlOrNull()?.newBuilder() ?: return ""
        segments.forEach { b.addPathSegment(it) }
        return b.build().toString()
    }

    /** The panel's full programme guide (XMLTV), for watch alerts. */
    fun xmltvUrl(): String =
        "$base/xmltv.php".toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("username", profile.username)
            ?.addQueryParameter("password", profile.password)
            ?.build()?.toString() ?: ""

    fun liveUrl(id: String, format: String) =
        streamUrl("live", profile.username, profile.password, "$id.$format")

    fun movieUrl(id: String, ext: String) =
        streamUrl("movie", profile.username, profile.password, "$id.$ext")

    fun episodeUrl(id: String, ext: String) =
        streamUrl("series", profile.username, profile.password, "$id.$ext")

    /** Catch-up: start time is written in the panel's own time zone. */
    fun timeshiftUrl(id: String, startEpoch: Long, durationMin: Long): String {
        val zone = serverTimezone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneId.systemDefault()
        val start = DateTimeFormatter.ofPattern("yyyy-MM-dd:HH-mm").withZone(zone)
            .format(Instant.ofEpochSecond(startEpoch))
        return streamUrl("timeshift", profile.username, profile.password, durationMin.toString(), start, "$id.ts")
    }
}
