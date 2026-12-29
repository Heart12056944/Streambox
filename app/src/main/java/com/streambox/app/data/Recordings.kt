package com.streambox.app.data

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

@Serializable
data class Recording(
    val id: String = UUID.randomUUID().toString(),
    val pid: String, val streamId: String, val channel: String, val title: String, val icon: String? = null,
    val start: Long, val end: Long,            // epoch seconds
    val path: String,
    val status: String = "scheduled",          // scheduled, recording, done, failed
    val bytes: Long = 0,
    val error: String? = null,
)

/** Saves live channels to this device, now or at a set time. */
object Recordings {
    internal val calls = ConcurrentHashMap<String, Call>()

    fun activeOn(pid: String, streamId: String) = Repo.prefs.recordings.value.firstOrNull { it.pid == pid && it.streamId == streamId && it.status == "recording" }

    fun add(ctx: Context, pid: String, streamId: String, channel: String, icon: String?, title: String, start: Long, end: Long): Recording {
        val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES)?.let { File(it, "recordings") } ?: File(ctx.filesDir, "recordings")
        dir.mkdirs()
        val safe = title.replace(Regex("[^A-Za-z0-9 ._-]"), "").trim().ifEmpty { "recording" }.take(60)
        val r = Recording(pid = pid, streamId = streamId, channel = channel, title = title, icon = icon, start = start, end = end,
            path = File(dir, "$safe ${fmtDate(start, "yyyy-MM-dd HHmm")} ${randomText(3)}.ts").absolutePath)
        Repo.prefs.addRecording(r)
        if (start <= nowSec() + 5) begin(ctx) else alarm(ctx, r)
        return r
    }

    /** Ends it now and keeps what's there. */
    fun stop(id: String) {
        Repo.prefs.updateRecording(id) { it.copy(end = minOf(it.end, nowSec())) }
        calls[id]?.cancel()
    }

    fun remove(ctx: Context, id: String) {
        val r = Repo.prefs.recording(id) ?: return
        Repo.prefs.removeRecording(id)
        Repo.prefs.clearProgress("", "local", id)
        calls[id]?.cancel()
        ctx.getSystemService(AlarmManager::class.java).cancel(intent(ctx, id))
        File(r.path).delete()
    }

    /** After a restart: carry on with anything still running, and set the alarms again. */
    fun resume(ctx: Context) {
        val now = nowSec()
        for (r in Repo.prefs.recordings.value) when (r.status) {
            "scheduled" -> if (r.end <= now) Repo.prefs.updateRecording(r.id) { it.copy(status = "failed", error = "This device was off or asleep at the time") } else alarm(ctx, r)
            "recording" -> if (r.end > now) alarm(ctx, r) else if (!RecordService.running) finish(r.id)
        }
    }

    internal fun finish(id: String, why: String? = null) {
        val file = File((Repo.prefs.recording(id) ?: return).path)
        val size = file.length().let { it - it % 188 } // stopping can leave half a packet at the end
        if (size > 0) runCatching { RandomAccessFile(file, "rw").use { it.setLength(size) } }
        Repo.prefs.updateRecording(id) {
            if (size > 50_000) it.copy(status = "done", bytes = size, error = why)
            else it.copy(status = "failed", bytes = 0, error = why ?: it.error ?: "Nothing came through on that channel")
        }
    }

    internal fun begin(ctx: Context) {
        try {
            ContextCompat.startForegroundService(ctx, Intent(ctx, RecordService::class.java))
        } catch (e: IllegalStateException) { // not allowed from the background; tried again when the app opens
            val now = nowSec()
            Repo.prefs.recordings.value.filter { it.status == "scheduled" && it.start <= now }
                .forEach { r -> Repo.prefs.updateRecording(r.id) { it.copy(error = "Couldn't start by itself. Open Streambox to begin.") } }
        }
    }

    private fun intent(ctx: Context, id: String) = PendingIntent.getBroadcast(
        ctx, id.hashCode(), Intent(ctx, RecordReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun alarm(ctx: Context, r: Recording) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val at = maxOf(r.start * 1000, System.currentTimeMillis() + 1500)
        try {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent(ctx, r.id))
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent(ctx, r.id))
        }
    }
}

class RecordReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) = Recordings.begin(ctx)
}

/** Does the recording. Runs with a notification so it carries on when you leave the app. */
class RecordService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = HashMap<String, Job>()
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "streambox:record").also { it.acquire(12 * 3_600_000L) }
        @Suppress("DEPRECATION")
        wifi = runCatching {
            (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "streambox:record").also { it.acquire() }
        }.getOrNull()
    }

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        ServiceCompat.startForeground(this, NOTE, note(), type)
        val now = nowSec()
        Repo.prefs.recordings.value.filter { (it.status == "scheduled" || it.status == "recording") && it.start <= now + 5 && it.end > now && it.id !in jobs }
            .forEach { r -> jobs[r.id] = scope.launch { try { record(r) } finally { launch(Dispatchers.Main) { jobs -= r.id; refresh() } } } }
        refresh()
        return START_STICKY
    }

    private fun refresh() {
        Watching.recording = jobs.isNotEmpty()
        if (jobs.isEmpty()) stopSelf() else getSystemService(NotificationManager::class.java).notify(NOTE, note())
    }

    private fun note(): android.app.Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("recording", "Recording", NotificationManager.IMPORTANCE_LOW))
        val on = Repo.prefs.recordings.value.filter { it.id in jobs }
        return NotificationCompat.Builder(this, "recording").setSmallIcon(android.R.drawable.presence_video_online).setOngoing(true)
            .setContentTitle("Recording ${on.joinToString(", ") { it.title }}")
            .setContentText(on.firstOrNull()?.let { "Until ${fmtTime(on.maxOf { r -> r.end })}" })
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, com.streambox.app.MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .build()
    }

    /** Android 15 limits this kind of service to six hours a day. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        jobs.keys.toList().forEach { Recordings.stop(it) }
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        Watching.recording = false
        scope.cancel()
        runCatching { wake?.release() }
        runCatching { wifi?.release() }
        super.onDestroy()
    }

    private class NotTs : IOException("not a plain stream")
    private class Stop(message: String?) : Exception(message)

    private val http by lazy { Repo.http.newBuilder().readTimeout(20, TimeUnit.SECONDS).build() }

    private suspend fun record(r: Recording) {
        val client = Repo.client(r.pid)
        if (client == null) { Repo.prefs.updateRecording(r.id) { it.copy(status = "failed", error = "Its profile was deleted") }; return }
        Repo.prefs.updateRecording(r.id) { it.copy(status = "recording", error = null) }
        val file = File(r.path)
        file.parentFile?.mkdirs()
        val state = Hls()
        var hls = false
        var fails = 0
        var why: String? = null
        try {
            while (alive(r.id)) {
                val before = file.length()
                try {
                    // A cut-off connection can leave half a packet at the end
                    if (before % 188 != 0L) RandomAccessFile(file, "rw").use { it.setLength(before - before % 188) }
                    FileOutputStream(file, true).use { out ->
                        if (hls) segments(r, client.liveUrl(r.streamId, "m3u8"), state, out) else stream(r, client.liveUrl(r.streamId, "ts"), out)
                    }
                } catch (e: NotTs) {
                    hls = true
                    continue
                } catch (e: IOException) {
                    if (!alive(r.id)) break
                    fails = if (file.length() > before + 188 * 1000) 0 else fails + 1
                    if (fails == 3 && before == 0L) hls = !hls // try the other kind of stream
                    Repo.prefs.updateRecording(r.id) { it.copy(error = "Reconnecting: ${e.message}") }
                }
                delay((1000L * (fails + 1)).coerceAtMost(10_000))
            }
        } catch (e: Stop) {
            why = e.message
        } finally {
            Recordings.calls.remove(r.id)
        }
        if (Repo.prefs.recording(r.id) == null) file.delete() else Recordings.finish(r.id, why)
    }

    private fun alive(id: String) = (Repo.prefs.recording(id)?.end ?: 0) > nowSec()

    private fun open(r: Recording, url: String): Response {
        val call = http.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build())
        Recordings.calls[r.id] = call
        val resp = call.execute()
        if (!resp.isSuccessful) { resp.close(); throw IOException(if (resp.code == 401 || resp.code == 403) "refused by your provider, maybe its connection limit" else "HTTP ${resp.code}") }
        return resp
    }

    private var noted = 0L
    private fun wrote(r: Recording, out: FileOutputStream) {
        val now = System.currentTimeMillis()
        if (now - noted < 3000) return
        noted = now
        val size = out.channel.position()
        Repo.prefs.updateRecording(r.id) { it.copy(bytes = size, error = null) }
        if ((File(r.path).parentFile?.usableSpace ?: Long.MAX_VALUE) < 300_000_000L) throw Stop("Stopped early: this device is out of space")
    }

    private fun stream(r: Recording, url: String, out: FileOutputStream) = open(r, url).use { resp ->
        val input = resp.body!!.byteStream()
        val buf = ByteArray(64 * 1024)
        var first = true
        while (alive(r.id)) {
            val n = input.read(buf)
            if (n < 0) throw IOException("the stream stopped")
            if (first && n > 0) { if (buf[0] != 0x47.toByte()) throw NotTs(); first = false }
            out.write(buf, 0, n)
            wrote(r, out)
        }
    }

    private class Hls { var playlist: String? = null; var last = -1L }

    /** For providers that only send channels in short pieces: fetch each new piece as it's listed. */
    private suspend fun segments(r: Recording, url: String, s: Hls, out: FileOutputStream) {
        while (alive(r.id)) {
            val (base, text) = open(r, s.playlist ?: url).use { it.request.url to it.body!!.string() }
            val lines = text.lines().map { it.trim() }
            if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) {
                val best = lines.indices.filter { lines[it].startsWith("#EXT-X-STREAM-INF") }
                    .maxBy { Regex("BANDWIDTH=(\\d+)").find(lines[it])?.groupValues?.get(1)?.toLong() ?: 0 }
                s.playlist = base.resolve(lines[best + 1])?.toString() ?: throw IOException("bad playlist")
                continue
            }
            if (lines.any { it.startsWith("#EXT-X-KEY") && "METHOD=NONE" !in it || it.startsWith("#EXT-X-MAP") }) throw Stop("This channel's format can't be recorded")
            val urls = lines.filter { it.isNotEmpty() && !it.startsWith("#") }
            if (urls.isEmpty()) throw IOException("empty playlist")
            val first = lines.firstOrNull { it.startsWith("#EXT-X-MEDIA-SEQUENCE:") }?.substringAfter(':')?.toLongOrNull() ?: 0
            if (s.last >= first + urls.size) s.last = -1 // the channel restarted its count
            // Begin near the live edge, not with everything the server still has
            if (s.last < 0) s.last = first + (urls.size - 3).coerceAtLeast(0) - 1
            urls.forEachIndexed { i, u ->
                if (first + i <= s.last || !alive(r.id)) return@forEachIndexed
                open(r, base.resolve(u)?.toString() ?: return@forEachIndexed).use { it.body!!.byteStream().copyTo(out) }
                s.last = first + i
                wrote(r, out)
            }
            val target = lines.firstOrNull { it.startsWith("#EXT-X-TARGETDURATION:") }?.substringAfter(':')?.toLongOrNull() ?: 6
            delay(target.coerceIn(2, 10) * 500)
        }
    }

    companion object {
        private const val NOTE = 7707
        @Volatile var running = false
            private set
    }
}
