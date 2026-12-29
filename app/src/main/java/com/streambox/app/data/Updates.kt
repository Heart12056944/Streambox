package com.streambox.app.data

import android.content.Context
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.IOException

/** Looks at the GitHub releases page for a newer build. Installing is still up to you. */
object Updates {
    private const val REPO = "Heart12056944/Streambox"
    const val APK_URL = "https://github.com/$REPO/releases/latest/download/Streambox.apk"
    private const val EVERY_MS = 6 * 3_600_000L

    private val _newer = MutableStateFlow<Int?>(null)
    /** Build number of a newer version, or null when up to date (or not checked yet). */
    val newer: StateFlow<Int?> = _newer

    fun installed(ctx: Context): Int = runCatching {
        PackageInfoCompat.getLongVersionCode(ctx.packageManager.getPackageInfo(ctx.packageName, 0)).toInt()
    }.getOrDefault(0)

    /** "build-23" → 23 */
    fun buildNumber(tag: String?): Int? = tag?.removePrefix("build-")?.toIntOrNull()

    /** Returns the newest build number. Throws when GitHub can't be reached. */
    suspend fun check(ctx: Context): Int = withContext(Dispatchers.IO) {
        // The web address of the newest release ends in its name. GitHub's API would say too, but it
        // turns away busy networks after 60 questions an hour.
        val req = Request.Builder().url("https://github.com/$REPO/releases/latest").head().header("User-Agent", USER_AGENT).build()
        Repo.http.newBuilder().followRedirects(false).build().newCall(req).execute().use { resp ->
            val to = resp.header("Location") ?: throw IOException("GitHub returned HTTP ${resp.code}")
            val latest = buildNumber(to.substringAfterLast('/'))
                ?: throw IOException("GitHub's reply didn't name a build")
            Repo.prefs.lastUpdateCheck = System.currentTimeMillis()
            Repo.prefs.latestBuild = latest
            _newer.value = latest.takeIf { it > installed(ctx) }
            latest
        }
    }

    /** At most every few hours, and quiet when offline. */
    suspend fun checkQuietly(ctx: Context) {
        if (System.currentTimeMillis() - Repo.prefs.lastUpdateCheck < EVERY_MS) {
            _newer.value = Repo.prefs.latestBuild.takeIf { it > installed(ctx) }
            return
        }
        runCatching { check(ctx) }
    }
}
