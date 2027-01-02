package com.streambox.app.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.streambox.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs

// Subtitles from OpenSubtitles.com. The naming rules and the choice of file are kept in step with desktop/subs.py.

/** A movie or episode, as a subtitle site would know it. */
@Serializable
data class SubsFor(val title: String, val year: Int? = null, val season: Int? = null, val episode: Int? = null, val tmdb: String? = null)

private val notTitle = Regex("\\[[^]]*]|\\b(?:4K|8K|UHD|FHD|HDR10?|HEVC|[xh]\\.?26[45]|2160p|1080p|720p|480p|MULTI|BluRay|BRRip|WEB-?DL|WEB-?Rip|HDTV)\\b", RegexOption.IGNORE_CASE)
private val langFirst = Regex("^\\s*(?:\\|\\s*[A-Z0-9]{2,4}\\s*\\||[A-Z]{2,3}(?:[-/][A-Z0-9]{2,3})?\\s*(?:\\||-\\s|★|✪|»))\\s*")
private val yearIn = Regex("\\((19\\d{2}|20\\d{2})\\)|[-–—]\\s*(19\\d{2}|20\\d{2})\\s*$")
private val episodeIn = Regex("^(.*?)[\\s._-]+S(\\d{1,2})\\s*[._-]?\\s*E(\\d{1,3})\\b.*$", RegexOption.IGNORE_CASE)

/** "EN - The Matrix (1999) [4K]" is The Matrix, from 1999. "Lost S1E2 Pilot" is season 1, episode 2 of Lost. */
fun subsFor(name: String, tmdb: String? = null): SubsFor {
    val ep = episodeIn.find(name)
    var t = (ep?.groupValues?.get(1) ?: name).replace(langFirst, "").replace(notTitle, " ")
    val y = yearIn.findAll(t).lastOrNull()
    val year = y?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.toInt()?.takeIf { it <= Calendar.getInstance()[Calendar.YEAR] + 1 }
    if (y != null && t.replace(y.value, "").isNotBlank()) t = t.replace(y.value, " ")
    t = t.replace(Regex("\\([^)]*\\)"), " ").replace(Regex("\\s+"), " ").trim(' ', '-', '–', '—', '|', ':', '.', ',')
    return SubsFor(t.ifBlank { name }, year, ep?.groupValues?.get(2)?.toInt(), ep?.groupValues?.get(3)?.toInt(), tmdb?.takeIf { (it.toLongOrNull() ?: 0L) > 0L })
}

/** One line (or two) on the screen, in ms. */
class Cue(val start: Long, val end: Long, val text: String)

class SubsFile(val file: File, val cues: List<Cue>) {
    fun at(ms: Long): String {
        // The last one that has started, and any before it still on
        var lo = 0; var hi = cues.size
        while (lo < hi) { val m = (lo + hi) / 2; if (cues[m].start <= ms) lo = m + 1 else hi = m }
        return (maxOf(0, lo - 4) until lo).map { cues[it] }.filter { ms < it.end }.joinToString("\n") { it.text }
    }

    private val sync get() = File(file.path + ".sync")
    /** How many ms later than written they're shown, as you last set it. */
    var shift: Long
        get() = runCatching { sync.readText().trim().toLong() }.getOrDefault(0)
        set(v) { runCatching { if (v == 0L) sync.delete() else sync.writeText("$v") } }

    companion object {
        private val times = Regex("(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})\\s*-->\\s*(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})")

        fun parse(text: String): List<Cue> {
            val out = ArrayList<Cue>()
            val lines = text.removePrefix("\uFEFF").lines()
            var i = 0
            while (i < lines.size) {
                val m = times.find(lines[i++])?.groupValues?.drop(1) ?: continue
                fun ms(k: Int) = ((m[k].toLong() * 60 + m[k + 1].toLong()) * 60 + m[k + 2].toLong()) * 1000 + m[k + 3].padEnd(3, '0').toLong()
                val said = ArrayList<String>()
                while (i < lines.size && lines[i].isNotBlank()) said += lines[i++]
                val t = said.joinToString("\n") { it.replace(Regex("<[^>]*>|\\{\\\\[^}]*\\}"), "").trim() }.trim()
                if (t.isNotEmpty() && ms(4) > ms(0)) out += Cue(ms(0), ms(4), t)
            }
            return out.sortedBy { it.start }
        }

        fun read(f: File): SubsFile? = runCatching {
            val b = f.readBytes()
            val text = try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b)).toString() } catch (e: CharacterCodingException) { String(b, charset("windows-1252")) }
            parse(text).takeIf { it.isNotEmpty() }?.let { SubsFile(f, it) }
        }.getOrNull()
    }
}

object Subtitles {
    /** Set by the tests. */
    @Volatile var api = "https://api.opensubtitles.com/api/v1"
    @Volatile var key = BuildConfig.SUBS_KEY
    val ready get() = key.isNotEmpty()

    /** A reason worth showing. */
    class Trouble(message: String, val stop: Boolean = false) : IOException(message) // stop: the next one would fail the same way

    val languages = listOf(
        "en" to "English", "fr" to "French", "es" to "Spanish", "de" to "German", "it" to "Italian", "pt-pt" to "Portuguese", "pt-br" to "Portuguese (Brazil)",
        "nl" to "Dutch", "pl" to "Polish", "sv" to "Swedish", "no" to "Norwegian", "da" to "Danish", "fi" to "Finnish", "cs" to "Czech", "sk" to "Slovak", "hu" to "Hungarian",
        "ro" to "Romanian", "hr" to "Croatian", "sr" to "Serbian", "sl" to "Slovenian", "el" to "Greek", "tr" to "Turkish", "ru" to "Russian", "uk" to "Ukrainian",
        "ar" to "Arabic", "he" to "Hebrew", "hi" to "Hindi", "zh-cn" to "Chinese", "ja" to "Japanese", "ko" to "Korean", "vi" to "Vietnamese", "id" to "Indonesian",
    )
    fun nameOf(lang: String) = languages.firstOrNull { it.first == lang }?.second ?: lang
    fun deviceLanguage() = Locale.getDefault().language.let { l -> languages.firstOrNull { it.first == l || it.first.startsWith("$l-") }?.first ?: "en" }

    private val http = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
    private val json = Json { ignoreUnknownKeys = true }
    private val one = Mutex()
    private var token: String? = null; private var tokenFor = ""; private var tokenAt = 0L; private var home: String? = null
    private var badLogin = ""

    // ---------- Where they're kept ----------

    /** Beside a download, so that it's there without internet and goes when the download does. */
    fun besides(path: String, lang: String) = File(path.substringBeforeLast('.') + ".$lang.srt")
    fun forStream(ctx: Context, pid: String, kind: String, id: String, lang: String) =
        File(File(ctx.filesDir, "subs").apply { mkdirs() }, "$kind-$pid-$id.$lang.srt".replace(Regex("[^A-Za-z0-9._-]"), "_"))

    fun removeBeside(path: String) {
        val f = File(path); val start = f.name.substringBeforeLast('.') + "."
        f.parentFile?.listFiles { _, n -> n.startsWith(start) && Regex("[a-z-]{2,5}\\.srt(\\.sync|\\.list|\\.none)?").matches(n.removePrefix(start)) }?.forEach { it.delete() }
    }

    private fun tidy(f: File) {
        val dir = f.parentFile?.takeIf { it.name == "subs" } ?: return
        dir.listFiles { _, n -> n.endsWith(".srt") }?.sortedByDescending { it.lastModified() }?.drop(300)?.forEach { it.delete(); File(it.path + ".sync").delete(); File(it.path + ".list").delete() }
    }

    // ---------- OpenSubtitles ----------

    private fun JsonObject.t(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
    private fun JsonObject.o(k: String) = this[k] as? JsonObject

    private class Refused(val code: Int, val said: JsonObject?) : IOException("OpenSubtitles returned HTTP $code")

    private suspend fun call(path: String, params: Map<String, String> = emptyMap(), body: JsonObject? = null, base: String = api, auth: String? = null): JsonObject {
        // Sorted and lower case, as the service asks, or it sends each request round twice
        val url = "$base/$path".toHttpUrl().newBuilder().apply { params.toSortedMap().forEach { (k, v) -> addQueryParameter(k, v.lowercase()) } }.build()
        val req = Request.Builder().url(url).header("Api-Key", key).header("User-Agent", "Streambox v${BuildConfig.VERSION_NAME}").header("Accept", "application/json")
            .apply { if (auth != null) header("Authorization", "Bearer $auth"); if (body != null) post(body.toString().toRequestBody("application/json".toMediaType())) }.build()
        for (attempt in 0..2) {
            http.newCall(req).execute().use { r ->
                val said = runCatching { json.parseToJsonElement(r.body?.string().orEmpty()) as? JsonObject }.getOrNull()
                if (r.isSuccessful) return said ?: throw IOException("OpenSubtitles sent something unexpected")
                if (r.code != 429 && r.code < 500 || attempt == 2) throw Refused(r.code, said)
            }
            delay(1500L * (attempt + 1)) // asked too quickly, or it's busy
        }
        throw IOException()
    }

    /** Signs in if you've given an account, which allows more downloads a day. Carries on without if that fails. */
    private suspend fun signIn(): String? {
        val user = Repo.prefs.subsUser; val word = Repo.prefs.subsPass
        val who = "$user\n$word"
        if (user.isEmpty() || word.isEmpty() || who == badLogin) return null
        if (token != null && tokenFor == who && System.currentTimeMillis() - tokenAt < 20 * 3600_000) return token
        return try { login(user, word); token } catch (e: Refused) { if (e.code == 401 || e.code == 400) badLogin = who; null }
    }

    private suspend fun login(user: String, word: String): Int {
        val r = call("login", body = JsonObject(mapOf("username" to JsonPrimitive(user), "password" to JsonPrimitive(word))))
        token = r.t("token"); tokenFor = "$user\n$word"; tokenAt = System.currentTimeMillis(); badLogin = ""
        home = r.t("base_url")?.takeIf { it.endsWith("opensubtitles.com") && '/' !in it }?.let { "https://$it/api/v1" }
        return r.o("user")?.t("allowed_downloads")?.toIntOrNull() ?: 0
    }

    /** Checks an account before it's kept. Returns how many downloads a day it allows. */
    suspend fun check(user: String, word: String): Int = withContext(Dispatchers.IO) {
        try { one.withLock { login(user, word) } } catch (e: Refused) {
            throw Trouble(if (e.code == 401 || e.code == 400) "OpenSubtitles didn't accept that username and password" else "OpenSubtitles returned HTTP ${e.code}")
        }
    }

    class Choice(val id: Long, val release: String, val score: Long)

    /** Files that fit, best first. */
    private suspend fun search(w: SubsFor, lang: String, hash: String?): List<Choice> {
        val about = HashMap<String, String>()
        about["languages"] = lang
        if (w.season != null && w.episode != null) { about["season_number"] = "${w.season}"; about["episode_number"] = "${w.episode}"; about["type"] = "episode" } else about["type"] = "movie"
        hash?.let { about["moviehash"] = it }
        if (w.tmdb != null) best(call("subtitles", about + ((if (w.episode != null) "parent_tmdb_id" else "tmdb_id") to w.tmdb)), w, lang, sure = true).let { if (it.isNotEmpty()) return it }
        return best(call("subtitles", about + ("query" to w.title) + (w.year?.takeIf { w.episode == null }?.let { mapOf("year" to "$it") } ?: emptyMap())), w, lang, sure = false)
    }

    private fun best(r: JsonObject, w: SubsFor, lang: String, sure: Boolean): List<Choice> {
        val want = plain(w.title)
        return (r["data"] as? JsonArray).orEmpty().mapNotNull { x ->
            val a = (x as? JsonObject)?.o("attributes") ?: return@mapNotNull null
            val f = a.o("feature_details")
            val file = (a["files"] as? JsonArray)?.takeIf { it.size == 1 }?.firstOrNull() as? JsonObject ?: return@mapNotNull null // not one in two halves
            val id = file.t("file_id")?.toLongOrNull() ?: return@mapNotNull null
            val matched = a.t("moviehash_match") == "true"
            if (a.t("language")?.lowercase() != lang || a.t("foreign_parts_only") == "true") return@mapNotNull null
            if (w.episode != null && (f?.t("season_number")?.toIntOrNull() != w.season || f?.t("episode_number")?.toIntOrNull() != w.episode)) return@mapNotNull null
            if (!sure && !matched) {
                val titles = listOfNotNull(f?.t("parent_title"), f?.t("title").takeIf { w.episode == null }, f?.t("movie_name").takeIf { w.episode == null })
                if (titles.none { plain(it) == want }) return@mapNotNull null
                val y = f?.t("year")?.toIntOrNull()
                if (w.episode == null && w.year != null && y != null && abs(y - w.year) > 1) return@mapNotNull null
            }
            var score = a.t("download_count")?.toLongOrNull() ?: 0
            if (matched) score += 1_000_000_000_000
            if (a.t("machine_translated") != "true" && a.t("ai_translated") != "true") score += 100_000_000_000
            if (a.t("hearing_impaired") != "true") score += 10_000_000_000
            if (a.t("from_trusted") == "true") score += 1_000_000
            Choice(id, a.t("release") ?: "", score)
        }.sortedByDescending { it.score }
    }

    private fun plain(t: String): List<String> = t.replace(Regex("^\\d{4}\\s*-\\s*"), "").let { s ->
        titleWords(s).filter { it != "the" && it != "and" }.ifEmpty { listOf(s.trim().lowercase()) } // in another alphabet
    }

    private suspend fun download(id: Long, to: File) {
        val body = JsonObject(mapOf("file_id" to JsonPrimitive(id), "sub_format" to JsonPrimitive("srt")))
        var t = signIn()
        val r = try {
            try { call("download", body = body, base = home.takeIf { t != null } ?: api, auth = t) } catch (e: Refused) {
                if (e.code != 401 || t == null) throw e
                token = null; t = signIn()
                call("download", body = body, base = home.takeIf { t != null } ?: api, auth = t)
            }
        } catch (e: Refused) {
            throw Trouble(stop = true, message = when (e.code) {
                406 -> "Today's subtitle downloads are used up" + (e.said?.t("reset_time")?.let { ". More in $it" } ?: "") + if (t == null) ". Signing in under Settings allows more." else "."
                401, 403 -> "OpenSubtitles didn't accept this app's key"
                else -> "OpenSubtitles returned HTTP ${e.code}"
            })
        }
        left = r.t("remaining")?.toIntOrNull() ?: left
        val link = r.t("link") ?: throw Trouble("OpenSubtitles didn't send the file")
        val bytes = http.newCall(Request.Builder().url(link).header("User-Agent", "Streambox v${BuildConfig.VERSION_NAME}").build()).execute().use {
            if (!it.isSuccessful) throw Trouble("The subtitles couldn't be downloaded")
            it.body!!.bytes()
        }
        val part = File(to.path + ".part")
        part.writeBytes(bytes)
        if (SubsFile.read(part) == null) { part.delete(); throw Trouble("Those subtitles couldn't be read") }
        File(to.path + ".sync").delete()
        if (!part.renameTo(to)) { to.delete(); part.renameTo(to) }
        tidy(to)
    }

    /**
     * Finds the best subtitles and saves them in [to]; with [another], the next best after the ones there.
     * Returns false if there are none. [video] is the movie itself if it's on the device, which finds ones timed to match.
     */
    suspend fun fetch(w: SubsFor, lang: String, to: File, another: Boolean = false, video: File? = null): Boolean = withContext(Dispatchers.IO) {
        if (!ready) throw Trouble("This version of Streambox has no OpenSubtitles key yet")
        one.withLock {
            if (to.exists() && !another) return@withLock true
            val list = File(to.path + ".list") // the ones found, with the one in use first
            val kept = if (another) runCatching { json.decodeFromString<List<Long>>(list.readText()) }.getOrNull() else null
            val ids = try { kept ?: search(w, lang, video?.let { hash(it) }).map { it.id }.take(12) } catch (e: Refused) {
                throw Trouble(if (e.code == 401 || e.code == 403) "OpenSubtitles didn't accept this app's key" else "OpenSubtitles returned HTTP ${e.code}", stop = true)
            }
            if (ids.isEmpty()) return@withLock false
            if (another && ids.size < 2) throw Trouble("No other version was found")
            val order = if (another) ids.drop(1) + ids.first() else ids
            download(order.first(), to)
            list.writeText(json.encodeToString(order))
            saved.value++
            true
        }
    }

    /** OpenSubtitles' own fingerprint of a video: its size plus the sums of its first and last 64 KB. */
    fun hash(f: File): String? = runCatching {
        val n = 65536
        if (f.length() < n * 2) return null
        RandomAccessFile(f, "r").use { r ->
            var sum = f.length()
            for (at in longArrayOf(0, f.length() - n)) {
                val b = ByteArray(n)
                r.seek(at); r.readFully(b)
                val l = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asLongBuffer()
                while (l.hasRemaining()) sum += l.get()
            }
            String.format(Locale.ROOT, "%016x", sum)
        }
    }.getOrNull()

    /** For a finished download. Quiet if it can't: playing it tries again. */
    suspend fun forDownload(d: DownloadItem) {
        val lang = Repo.prefs.subsLang
        if (!ready || lang.isEmpty()) return
        runCatching { one(d, lang) }
    }

    private suspend fun one(d: DownloadItem, lang: String): Boolean {
        val to = besides(d.path, lang)
        val found = fetch(subsFor(d.name, d.tmdb), lang, to, video = File(d.path))
        File(to.path + ".none").let { if (found) it.delete() else it.writeText("") }
        return found
    }

    // ---------- Everything that was downloaded before ----------

    /** Goes up each time some are saved. */
    val saved = MutableStateFlow(0)
    class CatchUp(val busy: Boolean = false, val done: Int = 0, val of: Int = 0, val note: String? = null)
    val catchUp = MutableStateFlow(CatchUp())
    /** Downloads left today, once the service has said. */
    @Volatile private var left = Int.MAX_VALUE

    fun has(d: DownloadItem) = Repo.prefs.subsLang.let { it.isNotEmpty() && besides(d.path, it).exists() }
    fun missing(): List<DownloadItem> =
        if (!ready || Repo.prefs.subsLang.isEmpty()) emptyList() else Repo.prefs.downloads.value.filter { it.status == "done" && !has(it) && File(it.path).exists() }

    /** Gets them for every download that has none. */
    fun getAll(ctx: Context) {
        catchUp.value = CatchUp(busy = true, of = missing().size)
        val req = OneTimeWorkRequestBuilder<SubtitlesWorker>().setInputData(workDataOf("asked" to true)).build()
        WorkManager.getInstance(ctx).enqueueUniqueWork("subtitles-now", ExistingWorkPolicy.REPLACE, req)
    }

    /** Twice a day, a few more of them, as the service only allows so many. */
    fun keepUp(ctx: Context) {
        if (!ready) return
        val req = PeriodicWorkRequestBuilder<SubtitlesWorker>(12, TimeUnit.HOURS).setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("subtitles", ExistingPeriodicWorkPolicy.KEEP, req)
    }

    /** When it wasn't [asked] for, it leaves some of the day's downloads for what you watch, and doesn't keep asking for ones nobody has. */
    internal suspend fun workThrough(asked: Boolean) {
        val lang = Repo.prefs.subsLang
        val all = missing().filter { asked || File(besides(it.path, lang).path + ".none").let { n -> !n.exists() || System.currentTimeMillis() - n.lastModified() > 14 * 86_400_000L } }
        var got = 0; var none = 0; var bad = 0; var why: String? = null
        for ((i, d) in all.withIndex()) {
            if (asked) catchUp.value = CatchUp(true, i, all.size)
            else if (left < 4) break
            if (Repo.prefs.download(d.id) == null) continue
            try { if (one(d, lang)) got++ else none++ } catch (e: CancellationException) { throw e } catch (e: Trouble) {
                if (e.stop) { why = e.message; break }
                bad++
            } catch (e: IOException) { why = "Couldn't reach OpenSubtitles."; break }
        }
        left = Int.MAX_VALUE // counted afresh next time
        if (!asked) return
        val rest = all.size - got - none - bad
        catchUp.value = CatchUp(note = listOfNotNull(
            if (got > 0) "Got subtitles for $got." else null,
            if (none + bad > 0) "None were found for ${none + bad}." else null,
            why, if (why != null && rest > 0 && got + none > 0) (if (rest == 1) "The last one will follow by itself." else "The other $rest will follow by themselves.") else null,
        ).joinToString(" ").ifEmpty { null })
    }
}

/** Gets subtitles for downloads that have none. */
class SubtitlesWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        Subtitles.workThrough(inputData.getBoolean("asked", false))
        return Result.success()
    }
}
