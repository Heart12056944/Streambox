package com.streambox.app.data

import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

@Serializable
data class Profile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val serverUrl: String,
    val username: String,
    val password: String,
    val isDefault: Boolean = false,
) {
    /** Server URL with a scheme and without a trailing slash. */
    val base: String get() = normalizeServer(serverUrl)

    /** Changes whenever anything that affects the API changes, so stale clients get dropped. */
    val cacheKey: String get() = "$id|$serverUrl|$username|$password"
}

fun normalizeServer(raw: String): String {
    var s = raw.trim().trimEnd('/')
    if (s.isNotEmpty() && !s.contains("://")) s = "http://$s"
    return s
}

@Serializable
data class RecentItem(
    val type: String, // "live" or "movie"
    val id: String,
    val name: String,
    val icon: String? = null,
    val ts: Long = System.currentTimeMillis(),
)

@Serializable
data class Preset(val id: String, val name: String, val icon: String? = null)

const val PRESET_SLOTS = 12

/** A live category you made yourself, such as "Hockey" with TSN 1 in it. */
@Serializable
data class OwnCategory(val id: String = "own:" + UUID.randomUUID(), val name: String, val channels: List<String> = emptyList())

@Serializable
data class DownloadItem(
    val id: String,
    val name: String,
    val icon: String? = null,
    val url: String,
    val path: String,             // final file on the device
    val status: String = "queued", // queued, running, done, failed
    val done: Long = 0,
    val total: Long = 0,          // 0 = unknown
    val error: String? = null,
    val created: Long = System.currentTimeMillis(),
    val tmdb: String? = null,     // finds the right subtitles
)

/** Everything the app keeps on the device. All of it is private to the app. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("streambox", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    // ---------- Profiles ----------

    private val _profiles = MutableStateFlow(loadProfiles())
    val profiles: StateFlow<List<Profile>> = _profiles

    private fun loadProfiles(): List<Profile> = runCatching {
        json.decodeFromString<List<Profile>>(sp.getString("profiles", "[]") ?: "[]")
    }.getOrDefault(emptyList())

    private fun saveProfiles(list: List<Profile>) {
        sp.edit().putString("profiles", json.encodeToString(list)).apply()
        _profiles.value = list
    }

    fun profile(id: String): Profile? = _profiles.value.firstOrNull { it.id == id }
    fun defaultProfile(): Profile? = _profiles.value.firstOrNull { it.isDefault }

    fun upsert(p: Profile) {
        val list = _profiles.value.toMutableList()
        val i = list.indexOfFirst { it.id == p.id }
        if (i >= 0) list[i] = p else list += p
        saveProfiles(list)
    }

    fun delete(id: String) {
        saveProfiles(_profiles.value.filterNot { it.id == id })
        sp.edit().remove("recents_$id").apply()
        saveProgressList(_progress.value.filterNot { it.pid == id })
    }

    /** The starred profile opens automatically on launch. Only one can be starred. */
    fun toggleDefault(id: String) {
        saveProfiles(_profiles.value.map { it.copy(isDefault = it.id == id && !it.isDefault) })
    }

    // ---------- Favorites (per profile, per type: live / movie / series) ----------

    private val favState = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    private fun favKey(pid: String, type: String) = "$pid|$type"

    private fun ensureFav(k: String) {
        if (!favState.value.containsKey(k)) {
            val stored = sp.getStringSet("fav_$k", emptySet())?.toSet() ?: emptySet()
            favState.update { it + (k to stored) }
        }
    }

    fun favoritesFlow(pid: String, type: String): Flow<Set<String>> {
        val k = favKey(pid, type)
        ensureFav(k)
        return favState.map { it[k] ?: emptySet() }
    }

    fun favorites(pid: String, type: String): Set<String> {
        val k = favKey(pid, type)
        ensureFav(k)
        return favState.value[k] ?: emptySet()
    }

    fun toggleFavorite(pid: String, type: String, id: String) {
        val k = favKey(pid, type)
        ensureFav(k)
        val cur = favState.value[k] ?: emptySet()
        val next = if (id in cur) cur - id else cur + id
        sp.edit().putStringSet("fav_$k", next).apply()
        favState.update { it + (k to next) }
    }

    // ---------- Your own live categories ----------

    private val _own = MutableStateFlow<Map<String, List<OwnCategory>>>(emptyMap())
    val ownCategories: StateFlow<Map<String, List<OwnCategory>>> = _own

    fun ownCategories(pid: String): List<OwnCategory> = _own.value[pid] ?: runCatching {
        json.decodeFromString<List<OwnCategory>>(sp.getString("own_$pid", "[]") ?: "[]")
    }.getOrDefault(emptyList()).also { l -> _own.update { it + (pid to l) } }

    private fun saveOwn(pid: String, list: List<OwnCategory>) {
        sp.edit().putString("own_$pid", json.encodeToString(list)).apply()
        _own.update { it + (pid to list) }
    }

    /** Returns the category, or the one already there with that name. */
    fun addOwnCategory(pid: String, name: String): OwnCategory {
        val all = ownCategories(pid)
        return all.firstOrNull { it.name.equals(name.trim(), true) } ?: OwnCategory(name = name.trim()).also { saveOwn(pid, all + it) }
    }
    fun renameOwnCategory(pid: String, id: String, name: String) = saveOwn(pid, ownCategories(pid).map { if (it.id == id) it.copy(name = name.trim()) else it })
    fun removeOwnCategory(pid: String, id: String) = saveOwn(pid, ownCategories(pid).filterNot { it.id == id })
    fun toggleInOwn(pid: String, id: String, stream: String) = saveOwn(pid, ownCategories(pid).map {
        if (it.id != id) it else it.copy(channels = if (stream in it.channels) it.channels - stream else it.channels + stream)
    })

    // ---------- Recordings ----------

    private val _recordings = MutableStateFlow(
        runCatching { json.decodeFromString<List<Recording>>(sp.getString("recordings", "[]") ?: "[]") }.getOrDefault(emptyList())
    )
    val recordings: StateFlow<List<Recording>> = _recordings

    @Synchronized
    private fun saveRecordings(list: List<Recording>) {
        sp.edit().putString("recordings", json.encodeToString(list)).apply()
        _recordings.value = list
    }
    fun recording(id: String) = _recordings.value.firstOrNull { it.id == id }
    @Synchronized fun addRecording(r: Recording) = saveRecordings(_recordings.value + r)
    @Synchronized fun updateRecording(id: String, f: (Recording) -> Recording) = saveRecordings(_recordings.value.map { if (it.id == id) f(it) else it })
    @Synchronized fun removeRecording(id: String) = saveRecordings(_recordings.value.filterNot { it.id == id })

    // ---------- Recently watched ----------

    fun recents(pid: String): List<RecentItem> = runCatching {
        json.decodeFromString<List<RecentItem>>(sp.getString("recents_$pid", "[]") ?: "[]")
    }.getOrDefault(emptyList())

    fun addRecent(pid: String, item: RecentItem) {
        val list = (listOf(item) + recents(pid).filterNot { it.type == item.type && it.id == item.id }).take(60)
        sp.edit().putString("recents_$pid", json.encodeToString(list)).apply()
    }

    // ---------- Continue watching ----------

    private val _progress = MutableStateFlow(
        runCatching { json.decodeFromString<List<ProgressItem>>(sp.getString("progress", "[]") ?: "[]") }.getOrDefault(emptyList())
    )
    val progress: StateFlow<List<ProgressItem>> = _progress

    private fun saveProgressList(list: List<ProgressItem>) {
        if (list == _progress.value) return
        sp.edit().putString("progress", json.encodeToString(list)).apply()
        _progress.value = list
    }

    fun progressFor(pid: String, kind: String, id: String): ProgressItem? =
        _progress.value.firstOrNull { it.same(pid, kind, id) }

    fun saveProgress(p: ProgressItem) =
        saveProgressList((listOf(p) + _progress.value.filterNot { it.same(p.pid, p.kind, p.id) }).take(200))

    fun clearProgress(pid: String, kind: String, id: String) =
        saveProgressList(_progress.value.filterNot { it.same(pid, kind, id) })

    /** Takes something off Continue watching: for a series, every episode of it. */
    fun forgetProgress(p: ProgressItem) = saveProgressList(_progress.value.filterNot {
        it.same(p.pid, p.kind, p.id) || (p.seriesId != null && it.pid == p.pid && it.seriesId == p.seriesId)
    })

    // ---------- Downloads ----------

    private val dlLock = Any()
    private val _downloads = MutableStateFlow(loadDownloads())
    val downloads: StateFlow<List<DownloadItem>> = _downloads

    private fun loadDownloads(): List<DownloadItem> = runCatching {
        json.decodeFromString<List<DownloadItem>>(sp.getString("downloads_v2", "[]") ?: "[]")
    }.getOrDefault(emptyList())

    fun download(id: String): DownloadItem? = _downloads.value.firstOrNull { it.id == id }

    /** Adds a download, or changes one in place. Safe to call from the download worker. */
    fun updateDownload(id: String, item: DownloadItem? = null, change: (DownloadItem) -> DownloadItem = { it }) {
        synchronized(dlLock) {
            val list = _downloads.value.toMutableList()
            val i = list.indexOfFirst { it.id == id }
            when {
                i >= 0 -> list[i] = change(list[i])
                item != null -> list.add(0, item)
                else -> return
            }
            sp.edit().putString("downloads_v2", json.encodeToString(list)).apply()
            _downloads.value = list
        }
    }

    fun removeDownload(id: String) {
        synchronized(dlLock) {
            val list = _downloads.value.filterNot { it.id == id }
            sp.edit().putString("downloads_v2", json.encodeToString(list)).remove("downloads").apply()
            _downloads.value = list
        }
    }

    // ---------- Channel presets (per profile) ----------

    fun presets(pid: String): List<Preset?> {
        val saved = runCatching {
            json.decodeFromString<List<Preset?>>(sp.getString("presets_$pid", "[]") ?: "[]")
        }.getOrDefault(emptyList())
        return List(PRESET_SLOTS) { saved.getOrNull(it) }
    }

    fun setPreset(pid: String, slot: Int, preset: Preset?) {
        val list = presets(pid).toMutableList()
        if (slot !in list.indices) return
        list[slot] = preset
        sp.edit().putString("presets_$pid", json.encodeToString(list)).apply()
    }

    // ---------- Watch alerts ----------

    /** True when topics saved by an older version were updated to stricter matching this launch. */
    var topicsUpgraded = false
        private set

    private val _topics = MutableStateFlow(
        runCatching { json.decodeFromString<List<Topic>>(sp.getString("topics", "[]") ?: "[]") }
            .getOrDefault(emptyList())
            .let { saved ->
                val upgraded = saved.map { t -> TopicPresets.queryFor(t.label)?.let { q -> t.copy(query = q) } ?: t }
                if (upgraded != saved) {
                    topicsUpgraded = true
                    sp.edit().putString("topics", json.encodeToString(upgraded)).apply()
                }
                upgraded
            }
    )
    val topics: StateFlow<List<Topic>> = _topics

    private fun saveTopics(list: List<Topic>) {
        sp.edit().putString("topics", json.encodeToString(list)).apply()
        _topics.value = list
    }

    /** Returns false if an identical topic already exists. */
    fun addTopic(t: Topic): Boolean {
        if (_topics.value.any { it.query.equals(t.query, ignoreCase = true) }) return false
        saveTopics(_topics.value + t)
        return true
    }

    fun setTopicEnabled(id: String, enabled: Boolean) =
        saveTopics(_topics.value.map { if (it.id == id) it.copy(enabled = enabled) else it })

    fun removeTopic(id: String) = saveTopics(_topics.value.filterNot { it.id == id })

    private val _matches = MutableStateFlow(
        runCatching { json.decodeFromString<List<AlertMatch>>(sp.getString("alert_matches", "[]") ?: "[]") }.getOrDefault(emptyList())
    )
    val alertMatches: StateFlow<List<AlertMatch>> = _matches

    fun setAlertMatches(list: List<AlertMatch>) {
        sp.edit().putString("alert_matches", json.encodeToString(list)).apply()
        _matches.value = list
    }

    private val _scanStatus = MutableStateFlow(
        runCatching { json.decodeFromString<ScanStatus>(sp.getString("scan_status", "") ?: "") }.getOrDefault(ScanStatus())
    )
    val scanStatus: StateFlow<ScanStatus> = _scanStatus

    fun setScanStatus(s: ScanStatus) {
        sp.edit().putString("scan_status", json.encodeToString(s)).apply()
        _scanStatus.value = s
    }

    private val _events = MutableStateFlow(
        runCatching { json.decodeFromString<List<AlertMatch>>(sp.getString("event_alerts", "[]") ?: "[]") }
            .getOrDefault(emptyList()).filter { it.end > System.currentTimeMillis() / 1000 }
    )
    /** Single programmes saved with the heart in the guide. */
    val eventAlerts: StateFlow<List<AlertMatch>> = _events

    private fun saveEvents(list: List<AlertMatch>) {
        val now = System.currentTimeMillis() / 1000
        val kept = list.filter { it.end > now }
        sp.edit().putString("event_alerts", json.encodeToString(kept)).apply()
        _events.value = kept
    }

    fun addEventAlert(m: AlertMatch) = saveEvents(_events.value.filterNot { it.key == m.key } + m)
    fun removeEventAlert(key: String) = saveEvents(_events.value.filterNot { it.key == key })

    fun wasNotified(key: String): Boolean = sp.getStringSet("notified", emptySet())?.contains(key) == true

    fun markNotified(key: String) {
        val set = (sp.getStringSet("notified", emptySet()) ?: emptySet()).toMutableList()
        set += key
        sp.edit().putStringSet("notified", set.takeLast(400).toSet()).apply()
    }

    // ---------- Backup ----------

    fun exportBackup(app: String): BackupFile {
        val all = sp.all.filterKeys { isBackupKey(it) }
        return BackupFile(
            app = app,
            created = System.currentTimeMillis(),
            strings = all.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap(),
            sets = all.mapNotNull { (k, v) -> (v as? Set<*>)?.let { k to it.filterIsInstance<String>().toSet() } }.toMap(),
            bools = all.mapNotNull { (k, v) -> (v as? Boolean)?.let { k to it } }.toMap(),
        )
    }

    /** Swaps the backed-up settings in. Call [Repo.reload] afterwards. */
    fun importBackup(b: BackupFile) {
        val e = sp.edit()
        sp.all.keys.filter { isBackupKey(it) }.forEach { e.remove(it) }
        b.strings.filterKeys { isBackupKey(it) }.forEach { (k, v) -> e.putString(k, v) }
        b.sets.filterKeys { isBackupKey(it) }.forEach { (k, v) -> e.putStringSet(k, v) }
        b.bools.filterKeys { isBackupKey(it) }.forEach { (k, v) -> e.putBoolean(k, v) }
        e.remove("alert_matches")
        e.commit()
    }

    // ---------- Phone and TV on the same Wi-Fi ----------

    /** Identifies this TV or phone to the other, even if its address or name changes. */
    val tvId: String get() = sp.getString("tv_id", null) ?: UUID.randomUUID().toString().also { sp.edit().putString("tv_id", it).apply() }

    /** On a TV: phones allowed to play things here, as token to name. */
    val linkedPhones: Map<String, String> get() = readMap("linked_phones")
    fun addPhone(token: String, name: String, phoneId: String) {
        // One entry per phone: pairing again replaces the old one. Not by name, as two phones can share one.
        val ids = readMap("linked_phone_ids")
        val m = linkedPhones.filterKeys { phoneId.isEmpty() || ids[it] != phoneId } + (token to name)
        sp.edit().putString("linked_phones", json.encodeToString(m))
            .putString("linked_phone_ids", json.encodeToString(ids.filterKeys { it in m } + (token to phoneId))).apply()
    }
    fun forgetPhones() = sp.edit().remove("linked_phones").apply()
    private fun readMap(key: String): Map<String, String> =
        runCatching { json.decodeFromString<Map<String, String>>(sp.getString(key, "{}")!!) }.getOrDefault(emptyMap())

    /** On a phone: TVs it has been paired with. */
    val linkedTvs: List<LinkedTv> get() = runCatching { json.decodeFromString<List<LinkedTv>>(sp.getString("linked_tvs", "[]")!!) }.getOrDefault(emptyList())
    fun saveTv(tv: LinkedTv) = sp.edit().putString("linked_tvs", json.encodeToString(linkedTvs.filter { it.id != tv.id } + tv)).apply()
    fun forgetTv(id: String) = sp.edit().putString("linked_tvs", json.encodeToString(linkedTvs.filter { it.id != id })).apply()

    // ---------- Multiscreen ----------

    fun multi(pid: String): com.streambox.app.player.MultiSetup? =
        sp.getString("multi_$pid", null)?.let { runCatching { json.decodeFromString<com.streambox.app.player.MultiSetup>(it) }.getOrNull() }
    fun saveMulti(pid: String, m: com.streambox.app.player.MultiSetup) = sp.edit().putString("multi_$pid", json.encodeToString(m)).apply()

    /** The category the guide in multiscreen was last on. */
    fun multiCategory(pid: String): String? = sp.getString("multicat_$pid", null)
    fun setMultiCategory(pid: String, id: String) = sp.edit().putString("multicat_$pid", id).apply()

    /** Backing out of a channel leaves it playing in a small window. */
    var miniPlayer: Boolean
        get() = sp.getBoolean("mini_player", true)
        set(v) = sp.edit().putBoolean("mini_player", v).apply()

    /** Plays live channels further behind, so that short dropouts don't show. */
    var weakWifi: Boolean
        get() = sp.getBoolean("weak_wifi", false)
        set(v) = sp.edit().putBoolean("weak_wifi", v).apply()

    // ---------- Subtitles ----------

    /** The language to find subtitles in, or "" for none. */
    var subsLang: String
        get() = sp.getString("subs_lang", null) ?: Subtitles.deviceLanguage()
        set(v) = sp.edit().putString("subs_lang", v).apply()
    /** Whether they're on, as last chosen while watching. */
    var subsShow: Boolean
        get() = sp.getBoolean("subs_show", true)
        set(v) = sp.edit().putBoolean("subs_show", v).apply()
    /** An OpenSubtitles account, which allows more downloads a day. */
    val subsUser: String get() = sp.getString("subs_user", "") ?: ""
    val subsPass: String get() = sp.getString("subs_pass", "") ?: ""
    fun setSubsAccount(user: String, word: String) = sp.edit().putString("subs_user", user).putString("subs_pass", word).apply()

    // ---------- Updates ----------

    var lastUpdateCheck: Long
        get() = sp.getLong("update_checked", 0)
        set(v) = sp.edit().putLong("update_checked", v).apply()

    var latestBuild: Int
        get() = sp.getInt("update_latest", 0)
        set(v) = sp.edit().putInt("update_latest", v).apply()

    /** Download new versions by themselves, and install them while the app isn't in use. */
    var autoUpdate: Boolean
        get() = sp.getBoolean("auto_update", true)
        set(v) = sp.edit().putBoolean("auto_update", v).apply()

    /** A Fire TV this phone has put Streambox on. */
    var fireTvAddress: String
        get() = sp.getString("fire_tv", "") ?: ""
        set(v) = sp.edit().putString("fire_tv", v).apply()

    /** This phone's identity for Android's debugging connection; a Fire TV remembers it once you allow it. */
    var adbKey: String?
        get() = sp.getString("adb_key", null)
        set(v) = sp.edit().putString("adb_key", v).apply()

    /** The build you tapped "Later" on, so the notice doesn't nag. */
    var updateDismissed: Int
        get() = sp.getInt("update_dismissed", 0)
        set(v) = sp.edit().putInt("update_dismissed", v).apply()

    // ---------- Download options ----------

    var downloadsWifiOnly: Boolean
        get() = sp.getBoolean("downloads_wifi_only", false)
        set(v) = sp.edit().putBoolean("downloads_wifi_only", v).apply()

    /** Most providers allow one connection, so downloads step aside while something is playing. */
    var pauseDownloadsWhileWatching: Boolean
        get() = sp.getBoolean("downloads_pause_watching", true)
        set(v) = sp.edit().putBoolean("downloads_pause_watching", v).apply()

    var alertsWifiOnly: Boolean
        get() = sp.getBoolean("alerts_wifi_only", false)
        set(v) = sp.edit().putBoolean("alerts_wifi_only", v).apply()

    // ---------- Settings ----------

    /** "m3u8" (HLS) or "ts" (MPEG-TS) for live channels. */
    var liveFormat: String
        get() = sp.getString("live_format", "m3u8") ?: "m3u8"
        set(v) = sp.edit().putString("live_format", v).apply()

    /** Live TV layout: "list", "tiles" or "guide". */
    var liveLayout: String
        get() = sp.getString("live_layout", "list") ?: "list"
        set(v) = sp.edit().putString("live_layout", v).apply()

    var use24h: Boolean
        get() = sp.getBoolean("use_24h", true)
        set(v) = sp.edit().putBoolean("use_24h", v).apply()
}
