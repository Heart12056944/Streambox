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
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/**
 * Saves movies/episodes into the app's own Movies folder.
 * Uses the same OkHttp client as the player (so if a stream plays, it downloads), run by
 * WorkManager so it keeps going in the background and resumes after a dropped connection.
 */
object Downloads {

    fun enqueue(ctx: Context, url: String, name: String, ext: String, icon: String?): Boolean = try {
        val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: File(ctx.filesDir, "movies")
        dir.mkdirs()
        val safe = name.replace(Regex("[^A-Za-z0-9 ._-]"), "").trim().ifEmpty { "video" }.take(80)
        val taken = Repo.prefs.downloads.value.map { it.path }.toSet()
        var file = File(dir, "$safe.$ext")
        var n = 2
        while (file.exists() || file.absolutePath in taken) file = File(dir, "${safe}_${n++}.$ext")

        val id = UUID.randomUUID().toString()
        Repo.prefs.updateDownload(id, DownloadItem(id = id, name = name, icon = icon, url = url, path = file.absolutePath))
        start(ctx, id, ExistingWorkPolicy.KEEP)
        true
    } catch (e: Exception) {
        false
    }

    fun retry(ctx: Context, id: String) {
        Repo.prefs.updateDownload(id) { it.copy(status = "queued", error = null) }
        start(ctx, id, ExistingWorkPolicy.REPLACE)
    }

    fun remove(ctx: Context, id: String) {
        WorkManager.getInstance(ctx).cancelUniqueWork(id)
        Repo.prefs.download(id)?.let { d ->
            File(d.path).delete()
            File(d.path + ".part").delete()
        }
        Repo.prefs.removeDownload(id)
    }

    private fun start(ctx: Context, id: String, policy: ExistingWorkPolicy) {
        val req = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(workDataOf("id" to id))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(id, policy, req)
    }
}

private class HttpStatus(val code: Int) : IOException("HTTP $code")

class DownloadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val dlId = inputData.getString("id") ?: return Result.failure()
        val item = Repo.prefs.download(dlId) ?: return Result.failure()
        runCatching { setForeground(notification(dlId, item.name, 0, 0)) }
        Repo.prefs.updateDownload(dlId) { it.copy(status = "running", error = null) }

        val part = File(item.path + ".part")
        val out = File(item.path)

        return withContext(Dispatchers.IO) {
            try {
                // Providers often cut long transfers ("unexpected end of stream"). Keep reconnecting
                // and resuming from where the file stopped, as long as each attempt makes progress.
                var stalls = 0
                var attempt = 0
                while (true) {
                    ensureActive()
                    val before = if (part.exists()) part.length() else 0L
                    try {
                        downloadOnce(dlId, item, part)
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: HttpStatus) {
                        if (e.code == 416) { part.delete(); stalls++ } // stale partial file: start over
                        else if (e.code in 500..599) stalls++
                        else throw e
                    } catch (e: IOException) {
                        val after = if (part.exists()) part.length() else 0L
                        if (after > before) stalls = 0 else stalls++
                    }
                    if (stalls >= 6) throw IOException(
                        "Your provider keeps cutting the download off and it isn't getting any further"
                    )
                    attempt++
                    Repo.prefs.updateDownload(dlId) { it.copy(status = "running", error = "Reconnecting (attempt $attempt)…") }
                    delay((1500L * (stalls + 1)).coerceAtMost(15_000L))
                }

                if (out.exists()) out.delete()
                if (!part.renameTo(out)) throw IOException("Couldn't save the file")
                val size = out.length()
                Repo.prefs.updateDownload(dlId) { it.copy(status = "done", done = size, total = size, error = null) }
                Result.success()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Repo.prefs.updateDownload(dlId) { it.copy(status = "failed", error = describe(e)) }
                Result.failure()
            }
        }
    }

    /** One connection's worth of downloading. Returns when the file is complete, throws if cut short. */
    private suspend fun downloadOnce(dlId: String, item: DownloadItem, part: File) = coroutineScope {
        val start = if (part.exists()) part.length() else 0L
        val req = Request.Builder()
            .url(item.url)
            .header("User-Agent", USER_AGENT)
            .apply { if (start > 0) header("Range", "bytes=$start-") }
            .build()

        Repo.http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw HttpStatus(resp.code)
            val body = resp.body ?: throw IOException("The server sent nothing")
            val resumed = start > 0 && resp.code == 206 // 200 means the server ignored Range: start over
            val length = body.contentLength()
            val total = if (length < 0) 0L else if (resumed) start + length else length
            var done = if (resumed) start else 0L
            var lastUpdate = 0L
            part.parentFile?.mkdirs()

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
                            Repo.prefs.updateDownload(dlId) { it.copy(status = "running", done = d, total = total, error = null) }
                            runCatching { setForeground(notification(dlId, item.name, d, total)) }
                        }
                    }
                }
            }
            if (total > 0 && done < total) throw IOException("unexpected end of stream")
        }
    }

    private fun describe(e: Exception): String = when {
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
        nm.createNotificationChannel(NotificationChannel("downloads", "Downloads", NotificationManager.IMPORTANCE_LOW))
        val pct = if (total > 0) (done * 100 / total).toInt() else 0
        val n = NotificationCompat.Builder(applicationContext, "downloads")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(name)
            .setContentText(if (total > 0) "$pct%" else "Downloading…")
            .setProgress(100, pct, total <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .build()
        val nid = dlId.hashCode()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(nid, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(nid, n)
        }
    }
}
