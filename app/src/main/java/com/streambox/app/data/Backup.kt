package com.streambox.app.data

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException

/** Everything worth keeping when you reinstall or switch phones. Downloads themselves aren't included. */
@Serializable
data class BackupFile(
    val app: String = "",
    val version: Int = 1,
    val created: Long = 0,
    val strings: Map<String, String> = emptyMap(),
    val sets: Map<String, Set<String>> = emptyMap(),
    val bools: Map<String, Boolean> = emptyMap(),
)

private val BACKUP_KEYS = setOf(
    "profiles", "topics", "event_alerts", "progress", "live_format", "live_layout", "use_24h",
    "alerts_wifi_only", "downloads_wifi_only", "downloads_pause_watching",
    "subs_lang", "subs_show", "subs_user", "subs_pass",
)
private val BACKUP_PREFIXES = listOf("fav_", "presets_", "recents_", "multi_", "own_")

fun isBackupKey(k: String) = k in BACKUP_KEYS || BACKUP_PREFIXES.any { k.startsWith(it) }

object Backup {
    const val APP = "streambox"
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    fun fileName() = "streambox-backup-${fmtDate(nowSec(), "yyyy-MM-dd")}.json"

    suspend fun save(ctx: Context, to: Uri) = withContext(Dispatchers.IO) {
        val text = json.encodeToString(Repo.prefs.exportBackup(APP))
        val out = ctx.contentResolver.openOutputStream(to, "wt") ?: throw IOException("Couldn't open that file")
        out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
    }

    /** Reads and checks a backup without changing anything. */
    suspend fun read(ctx: Context, from: Uri): BackupFile = withContext(Dispatchers.IO) {
        val input = ctx.contentResolver.openInputStream(from) ?: throw IOException("Couldn't open that file")
        val bytes = input.use { it.readNBytesCompat(8 * 1024 * 1024) }
        parse(String(bytes, Charsets.UTF_8))
    }

    fun parse(text: String): BackupFile {
        val b = try {
            json.decodeFromString<BackupFile>(text)
        } catch (e: Exception) {
            throw IOException("That isn't a Streambox backup file")
        }
        if (b.app != APP) throw IOException("That isn't a Streambox backup file")
        val profiles = profilesIn(b) ?: throw IOException("The backup is damaged: its profiles can't be read")
        if (profiles.isEmpty()) throw IOException("The backup has no profiles in it")
        return b
    }

    fun profilesIn(b: BackupFile): List<Profile>? =
        runCatching { json.decodeFromString<List<Profile>>(b.strings["profiles"] ?: "[]") }.getOrNull()

    /** Replaces what's in the app with the backup. Downloads are left alone. */
    fun restore(ctx: Context, b: BackupFile) {
        Repo.prefs.eventAlerts.value.forEach { AlertAlarms.cancel(ctx, it.key) }
        Repo.prefs.importBackup(b)
        Repo.reload()
        AlertAlarms.schedule(ctx, Repo.prefs.eventAlerts.value)
        if (Repo.prefs.topics.value.any { it.enabled }) Alerts.scanNow(ctx)
    }

    private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = read(buf)
            if (n < 0) return out.toByteArray()
            out.write(buf, 0, n)
            if (out.size() > max) throw IOException("That file is too big to be a Streambox backup")
        }
    }
}
