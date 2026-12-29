package com.streambox.app.data

import android.content.Context
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.IOException

/**
 * Looks at the GitHub releases page for a newer build. On a phone it's then downloaded, and installed
 * while the app isn't in use. Android only installs it if it's signed with the same key as this one.
 */
object Updates {
    private const val REPO = "Heart12056944/Streambox"
    const val APK_URL = "https://github.com/$REPO/releases/latest/download/Streambox.apk"
    const val PHONE_URL = "https://github.com/$REPO/releases/latest/download/Streambox-phone.apk"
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

    // ---------- Installing it ----------

    /** False in the TV download, which can't install apps. */
    fun canSelfUpdate(ctx: Context): Boolean = !com.streambox.app.Tv.on && runCatching {
        @Suppress("DEPRECATION")
        ctx.packageManager.getPackageInfo(ctx.packageName, android.content.pm.PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty().contains(android.Manifest.permission.REQUEST_INSTALL_PACKAGES)
    }.getOrDefault(false)

    private val _ready = MutableStateFlow<Int?>(null)
    /** The build that's downloaded and waiting. */
    val ready: StateFlow<Int?> = _ready
    val problem = MutableStateFlow<String?>(null)
    /** Download progress, 0 to 1, or null. */
    val downloading = MutableStateFlow<Float?>(null)
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private val one = kotlinx.coroutines.sync.Mutex()

    private fun file(ctx: Context, build: Int) = java.io.File(ctx.cacheDir, "update-$build.apk")

    suspend fun download(ctx: Context, build: Int) = withContext(Dispatchers.IO) {
        if (!one.tryLock()) return@withContext
        try {
            val out = file(ctx, build)
            ctx.cacheDir.listFiles { f -> f.name.startsWith("update-") && f != out }?.forEach { it.delete() }
            if (!out.exists()) {
                val part = java.io.File(ctx.cacheDir, "update-part")
                downloadTo(PHONE_URL, part)
                @Suppress("DEPRECATION")
                val got = ctx.packageManager.getPackageArchiveInfo(part.path, 0)
                if (got?.packageName != ctx.packageName || PackageInfoCompat.getLongVersionCode(got).toInt() < build) throw IOException("the download was damaged")
                part.renameTo(out)
            }
            problem.value = null
            _ready.value = build
        } catch (e: IOException) {
            problem.value = "Couldn't download the update: ${e.message}"
        } finally {
            downloading.value = null
            one.unlock()
        }
    }

    internal fun downloadTo(url: String, to: java.io.File, progress: (Float) -> Unit = { downloading.value = it }) {
        Repo.http.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("GitHub returned HTTP ${r.code}")
            val total = r.body!!.contentLength()
            var done = 0L
            to.outputStream().use { o ->
                val buf = ByteArray(64 * 1024)
                val i = r.body!!.byteStream()
                while (true) {
                    val n = i.read(buf)
                    if (n < 0) break
                    o.write(buf, 0, n)
                    done += n
                    if (total > 0) progress(done.toFloat() / total)
                }
            }
            if (total > 0 && done != total) throw IOException("the connection dropped")
        }
    }

    /** Hands the downloaded build to Android. The first time, Android asks you; after that it needn't. */
    fun install(ctx: Context, build: Int) {
        val apk = file(ctx, build).takeIf { it.exists() } ?: return
        scope.launch {
            try {
                val pi = ctx.packageManager.packageInstaller
                val params = android.content.pm.PackageInstaller.SessionParams(android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(ctx.packageName)
                if (android.os.Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(android.content.pm.PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                pi.openSession(pi.createSession(params)).use { s ->
                    s.openWrite("app", 0, apk.length()).use { o -> apk.inputStream().use { it.copyTo(o) }; s.fsync(o) }
                    val flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or if (android.os.Build.VERSION.SDK_INT >= 31) android.app.PendingIntent.FLAG_MUTABLE else 0
                    s.commit(android.app.PendingIntent.getBroadcast(ctx, 9, android.content.Intent(ctx, UpdateReceiver::class.java), flags).intentSender)
                }
            } catch (e: Exception) {
                problem.value = "Couldn't install the update: ${e.message}"
            }
        }
    }

    private var waiting: kotlinx.coroutines.Job? = null

    /** Watches for the app being put away, which is the moment to swap in a new build. */
    fun watch(app: android.app.Application) {
        if (!canSelfUpdate(app)) return
        scope.launch {
            Foreground.visible.collect { showing ->
                waiting?.cancel()
                if (showing) return@collect
                waiting = scope.launch {
                    kotlinx.coroutines.delay(20_000)
                    val b = _ready.value ?: return@launch
                    val quiet = android.os.Build.VERSION.SDK_INT >= 31 && app.packageManager.canRequestPackageInstalls() &&
                        runCatching { app.packageManager.getInstallSourceInfo(app.packageName).installingPackageName }.getOrNull() == app.packageName
                    if (Repo.prefs.autoUpdate && quiet && !Watching.now && Downloads.activeId == null) install(app, b)
                }
            }
        }
    }

    /** At most every few hours, and quiet when offline. */
    suspend fun checkQuietly(ctx: Context) {
        if (System.currentTimeMillis() - Repo.prefs.lastUpdateCheck < EVERY_MS) {
            _newer.value = Repo.prefs.latestBuild.takeIf { it > installed(ctx) }
        } else runCatching { check(ctx) }
        val n = _newer.value ?: return
        val metered = ctx.getSystemService(android.net.ConnectivityManager::class.java).isActiveNetworkMetered
        if (Repo.prefs.autoUpdate && canSelfUpdate(ctx) && !metered) download(ctx.applicationContext, n)
    }
}

class UpdateReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: android.content.Intent) {
        when (i.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, -1)) {
            android.content.pm.PackageInstaller.STATUS_SUCCESS -> {}
            android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val ask = i.getParcelableExtra<android.content.Intent>(android.content.Intent.EXTRA_INTENT) ?: return
                if (Foreground.visible.value) runCatching { ctx.startActivity(ask.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            android.content.pm.PackageInstaller.STATUS_FAILURE_ABORTED -> {}
            else -> Updates.problem.value = "Android didn't install the update: ${i.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE)}"
        }
    }
}
