package com.streambox.app.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/** Set by the player, so downloads know when the provider's connection is in use. */
object Watching {
    @Volatile var playing = false
    @Volatile var casting = false
    @Volatile var recording = false
    val now: Boolean get() = playing || casting || recording
}

/**
 * Saves movies/episodes into the app's own Movies folder, one at a time and oldest first.
 * Uses the same OkHttp client as the player (so if a stream plays, it downloads), run by
 * WorkManager so it keeps going in the background and resumes after a dropped connection.
 */
object Downloads {
    private const val QUEUE = "download-queue"

    enum class Added { NEW, ALREADY, FAILED }
    class Request(val url: String, val name: String, val ext: String, val icon: String?, val tmdb: String? = null)

    /** The transfer running right now, so removing it can stop it at once. */
    @Volatile internal var activeId: String? = null
    @Volatile internal var activeCall: Call? = null

    fun enqueue(ctx: Context, url: String, name: String, ext: String, icon: String?, tmdb: String? = null): Added {
        val r = add(ctx, Request(url, name, ext, icon, tmdb), System.currentTimeMillis())
        if (r == Added.NEW) start(ctx, ExistingWorkPolicy.APPEND_OR_REPLACE)
        return r
    }

    /** Queues several in order, skipping ones already downloaded or waiting. Returns how many were added. */
    fun enqueueAll(ctx: Context, items: List<Request>): Int {
        val now = System.currentTimeMillis()
        val n = items.withIndex().count { (i, r) -> add(ctx, r, now + i) == Added.NEW }
        if (n > 0) start(ctx, ExistingWorkPolicy.APPEND_OR_REPLACE)
        return n
    }

    fun has(url: String) = Repo.prefs.downloads.value.any { it.url == url && it.status != "failed" }

    private fun add(ctx: Context, r: Request, created: Long): Added = try {
        if (has(r.url)) Added.ALREADY else {
            Repo.prefs.downloads.value.filter { it.url == r.url }.forEach { remove(ctx, it.id) } // failed earlier
            val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: File(ctx.filesDir, "movies")
            dir.mkdirs()
            val safe = r.name.replace(Regex("[^A-Za-z0-9 ._-]"), "").trim().ifEmpty { "video" }.take(80)
            val taken = Repo.prefs.downloads.value.map { it.path }.toSet()
            var file = File(dir, "$safe.${r.ext}")
            var n = 2
            while (file.exists() || file.absolutePath in taken) file = File(dir, "${safe}_${n++}.${r.ext}")
            val id = UUID.randomUUID().toString()
            Repo.prefs.updateDownload(id, DownloadItem(id = id, name = r.name, icon = r.icon, url = r.url, path = file.absolutePath, created = created, tmdb = r.tmdb))
            Added.NEW
        }
    } catch (e: Exception) {
        Added.FAILED
    }

    fun retry(ctx: Context, id: String) {
        Repo.prefs.updateDownload(id) { it.copy(status = "queued", error = null) }
        start(ctx, ExistingWorkPolicy.APPEND_OR_REPLACE)
    }

    fun remove(ctx: Context, id: String) {
        val d = Repo.prefs.download(id)
        Repo.prefs.removeDownload(id)
        Repo.prefs.clearProgress("", "local", id)
        if (activeId == id) activeCall?.cancel()
        d?.let {
            File(it.path).delete()
            File(it.path + ".part").delete()
            Subtitles.removeBeside(it.path)
        }
    }

    fun setWifiOnly(ctx: Context, on: Boolean) {
        Repo.prefs.downloadsWifiOnly = on
        if (pending().isNotEmpty()) {
            start(ctx, ExistingWorkPolicy.REPLACE)
            activeCall?.cancel()
        }
    }

    /** Waiting or unfinished, in the order they'll run. */
    fun pending(list: List<DownloadItem> = Repo.prefs.downloads.value): List<DownloadItem> =
        list.filter { it.status == "queued" || it.status == "running" }.sortedBy { it.created }

    /** On app start: carry on with anything left over, including items queued by older versions. */
    fun resumePending(ctx: Context) {
        val left = pending()
        if (left.isEmpty()) return
        left.forEach { WorkManager.getInstance(ctx).cancelUniqueWork(it.id) } // older versions used one job each
        start(ctx, ExistingWorkPolicy.KEEP)
    }

    private fun start(ctx: Context, policy: ExistingWorkPolicy) {
        val net = if (Repo.prefs.downloadsWifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
        val req = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(net).build())
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(QUEUE, policy, req)
    }
}

private class HttpStatus(val code: Int) : IOException("HTTP $code")
/** Stepping aside for the player; carries on later from the same place. */
private class PausedForPlayer : Exception()
/** The download was deleted while it was running. */
private class Removed : Exception()
/** No point retrying; the message is shown as is. */
private class GiveUp(message: String) : Exception(message)

class DownloadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    companion object {
        private val oneAtATime = Mutex()
    }

    override suspend fun doWork(): Result = oneAtATime.withLock {
        while (true) {
            val next = Downloads.pending().firstOrNull() ?: break
            process(next)
        }
        Result.success()
    }

    private suspend fun process(item: DownloadItem) = withContext(Dispatchers.IO) {
        val id = item.id
        val part = File(item.path + ".part")
        val out = File(item.path)
        Downloads.activeId = id
        try {
            runCatching { setForeground(notification(id, item.name, item.done, item.total)) }
            ensureActive()
            Repo.prefs.updateDownload(id) { it.copy(status = "running", error = null) }

            // Providers often cut long transfers ("unexpected end of stream"). Keep reconnecting
            // and resuming from where the file stopped, as long as each attempt makes progress.
            var stalls = 0
            var attempt = 0
            while (true) {
                ensureActive()
                if (Repo.prefs.download(id) == null) throw Removed()
                if (Watching.now && Repo.prefs.pauseDownloadsWhileWatching) waitForPlayer(id)
                val before = if (part.exists()) part.length() else 0L
                try {
                    downloadOnce(id, item, part)
                    break
                } catch (e: PausedForPlayer) {
                    waitForPlayer(id)
                    continue
                } catch (e: HttpStatus) {
                    when {
                        e.code == 416 -> { part.delete(); stalls++ } // stale partial file: start over
                        e.code in 500..599 -> stalls++
                        // Refused while you're watching: the provider's connection limit. Wait it out.
                        Watching.now && e.code != 404 -> { waitForPlayer(id); continue }
                        else -> throw e
                    }
                } catch (e: IOException) {
                    val after = if (part.exists()) part.length() else 0L
                    if (after > before) stalls = 0 else stalls++
                }
                ensureActive()
                if (Repo.prefs.download(id) == null) throw Removed()
                if (stalls >= 6) throw IOException(
                    "Your provider keeps cutting the download off and it isn't getting any further"
                )
                attempt++
                Repo.prefs.updateDownload(id) { it.copy(status = "running", error = "Reconnecting (attempt $attempt)…") }
                delay((1500L * (stalls + 1)).coerceAtMost(15_000L))
            }

            if (Repo.prefs.download(id) == null) throw Removed()
            if (out.exists()) out.delete()
            if (!part.renameTo(out)) throw IOException("Couldn't save the file")
            val size = out.length()
            Repo.prefs.updateDownload(id) { it.copy(status = "done", done = size, total = size, error = null) }
            Subtitles.forDownload(item)
        } catch (e: CancellationException) {
            // Stopped by Android (lost Wi-Fi, for example): back in line, keeping what's saved.
            Repo.prefs.updateDownload(id) { it.copy(status = "queued", error = null) }
            throw e
        } catch (e: Removed) {
            part.delete()
            out.delete()
        } catch (e: Exception) {
            Repo.prefs.updateDownload(id) { it.copy(status = "failed", error = describe(e)) }
        } finally {
            Downloads.activeId = null
            Downloads.activeCall = null
        }
        Unit
    }

    private suspend fun waitForPlayer(id: String) {
        Repo.prefs.updateDownload(id) { it.copy(status = "running", error = "Paused while you're watching") }
        while (Watching.now) {
            if (Repo.prefs.download(id) == null) throw Removed()
            delay(2000)
        }
        delay(3000) // give the provider a moment to free the connection
        Repo.prefs.updateDownload(id) { it.copy(error = null) }
    }

    /** One connection's worth of downloading. Returns when the file is complete, throws if cut short. */
    private suspend fun downloadOnce(id: String, item: DownloadItem, part: File) = coroutineScope {
        val start = if (part.exists()) part.length() else 0L
        val req = Request.Builder()
            .url(item.url)
            .header("User-Agent", USER_AGENT)
            .apply { if (start > 0) header("Range", "bytes=$start-") }
            .build()

        val call = Repo.http.newCall(req)
        Downloads.activeCall = call
        call.execute().use { resp ->
            if (!resp.isSuccessful) throw HttpStatus(resp.code)
            val body = resp.body ?: throw IOException("The server sent nothing")
            val resumed = start > 0 && resp.code == 206 // 200 means the server ignored Range: start over
            // Only pause for the player when the server can carry on from the middle of the file.
            val canPause = resp.code == 206 || resp.header("Accept-Ranges")?.contains("bytes") == true
            val length = body.contentLength()
            val total = if (length < 0) 0L else if (resumed) start + length else length
            var done = if (resumed) start else 0L
            var lastUpdate = 0L
            part.parentFile?.mkdirs()
            val free = part.parentFile?.usableSpace ?: Long.MAX_VALUE
            if (total > 0 && total - part.length() > free) throw GiveUp(
                "Not enough space on your phone. This needs ${gb(total)} and ${gb(free)} is free. Free some up, then tap Retry."
            )

            FileOutputStream(part, resumed).use { os ->
                body.byteStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        os.write(buf, 0, n)
                        done += n
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastUpdate > 1000) {
                            lastUpdate = now
                            val d = done
                            if (Repo.prefs.download(id) == null) throw Removed()
                            Repo.prefs.updateDownload(id) { it.copy(status = "running", done = d, total = total, error = null) }
                            runCatching { setForeground(notification(id, item.name, d, total)) }
                            if (canPause && Watching.now && Repo.prefs.pauseDownloadsWhileWatching) throw PausedForPlayer()
                        }
                    }
                }
            }
            if (total > 0 && done < total) throw IOException("unexpected end of stream")
        }
    }

    private fun gb(b: Long) = String.format(java.util.Locale.US, "%.1f GB", b / 1e9)

    private fun describe(e: Exception): String = when {
        e is GiveUp -> e.message.orEmpty()
        e is HttpStatus && (e.code == 401 || e.code == 403) ->
            "Your provider refused the download (HTTP ${e.code}). Many only allow one connection at a time — stop any playback and tap Retry. Some don't allow downloads at all."
        e is HttpStatus && e.code == 404 -> "Your provider says this file doesn't exist (HTTP 404)."
        e is HttpStatus -> "Your provider returned HTTP ${e.code}."
        e is java.net.UnknownHostException -> "Couldn't reach the server. Check your connection and tap Retry."
        e is java.net.SocketTimeoutException -> "The server stopped responding. Tap Retry to resume."
        else -> (e.message ?: e.javaClass.simpleName) + ". Tap Retry to try again from where it stopped."
    }

    private fun notification(dlId: String, name: String, done: Long, total: Long): ForegroundInfo {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("downloads", "Downloads", NotificationManager.IMPORTANCE_LOW))
        val pct = if (total > 0) (done * 100 / total).toInt() else 0
        val others = Downloads.pending().count { it.id != dlId }
        val waiting = if (others > 0) " · $others more waiting" else ""
        val n = NotificationCompat.Builder(applicationContext, "downloads")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(name)
            .setContentText((if (total > 0) "$pct%" else "Downloading…") + waiting)
            .setProgress(100, pct, total <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .build()
        val nid = 7001 // one notification for the whole queue
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(nid, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(nid, n)
        }
    }
}
