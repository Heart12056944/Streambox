package com.streambox.app.player

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.streambox.app.Tv
import com.streambox.app.data.Repo
import com.streambox.app.data.USER_AGENT
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.concurrent.thread

private const val PACKET = 188
private const val SYNC: Byte = 0x47
private const val CHUNK = PACKET * 11_000 // about 2 MB
private const val IN_MEMORY = 3 * CHUNK

/** A place in the saved stream: [time] on its own clock in ms, and where that is in the bytes. */
class Mark(val time: Long, val at: Long, val key: Boolean)

/**
 * Reads one live channel from the provider and keeps the last part of it, so that it can be paused and
 * rewound. This is the only connection for the channel: the player reads from here, however far back it is.
 * Pieces are kept on disk, or with [disk] off just the last few seconds in memory.
 */
class LiveTap(private val http: OkHttpClient, private var url: String, private val dir: File, private val budget: Long, disk: Boolean, private val onFail: (code: Int?, unsupported: Boolean) -> Unit) {
    private class Chunk(val start: Long) { var size = 0; @Volatile var mem: ByteArray? = null; @Volatile var file: File? = null }
    private class NotTs : IOException()
    private class Unsupported : IOException()
    private class Refused(val code: Int) : IOException()

    private val lock = Object()
    private val chunks = ArrayDeque<Chunk>()
    private val marks = ArrayList<Mark>()
    private val breaks = ArrayList<Mark>() // where the channel's own clock jumped, such as after reconnecting
    @Volatile var disk = disk
    @Volatile var closed = false
        private set
    @Volatile private var call: Call? = null

    /** The newest and oldest times still here. */
    @Volatile var clock = 0L
        private set
    val begin: Long get() = synchronized(lock) { marks.firstOrNull()?.time ?: 0L }
    private var end = 0L

    fun start() { thread(name = "live") { try { run() } finally { drop() } } }

    /** Hangs up straight away. */
    fun close() {
        closed = true
        call?.cancel()
        synchronized(lock) { lock.notifyAll() }
    }

    /** The last picture that can be shown by itself at or before [time]. */
    fun mark(time: Long): Mark { synchronized(lock) {
        var i = marks.indexOfLast { it.time <= time }
        if (i < 0) return marks.firstOrNull() ?: Mark(0, chunks.firstOrNull()?.start ?: 0, false)
        val near = i
        while (i >= 0 && marks[near].time - marks[i].time < 12_000) { if (marks[i].key) return marks[i]; i-- }
        return marks[near]
    } }

    fun breakAfter(at: Long): Mark? = synchronized(lock) { breaks.firstOrNull { it.at > at } }

    /** Reads from byte [at] for a player that began at [from]. Waits for more at the live end; -1 at a break or once the place is gone. */
    fun read(from: Long, at: Long, buf: ByteArray, off: Int, len: Int, held: Held): Int {
        val c: Chunk; val n: Int
        synchronized(lock) {
            while (true) {
                if (closed) return -1
                val stop = breaks.firstOrNull { it.at > from }?.at ?: Long.MAX_VALUE
                if (at >= stop || at < (chunks.firstOrNull()?.start ?: 0)) return -1
                if (at < end) { c = chunks.last { it.start <= at }; n = minOf(len.toLong(), c.start + c.size - at, stop - at).toInt(); break }
                lock.wait(1000)
            }
        }
        val i = (at - c.start).toInt()
        c.mem?.let { System.arraycopy(it, i, buf, off, n); return n }
        return try { held.of(c.file ?: return -1).run { seek(i.toLong()); read(buf, off, n) } } catch (e: IOException) { -1 }
    }

    /** One reader's open piece. */
    class Held { private var f: File? = null; private var r: RandomAccessFile? = null
        fun of(file: File): RandomAccessFile { if (file != f) { close(); r = RandomAccessFile(file, "r"); f = file }; return r!! }
        fun close() { r?.close(); r = null; f = null }
    }

    // ---------- Reading from the provider ----------

    private fun run() {
        var hls = url.endsWith(".m3u8")
        var fails = 0
        while (!closed) {
            val before = end
            try { if (hls) pieces() else stream() } catch (e: NotTs) { hls = true; url = url.removeSuffix(".ts") + ".m3u8"; continue } catch (e: Unsupported) { fail(null, true); return } catch (e: Refused) {
                if (before == 0L && e.code in 400..499) { fail(e.code, false); return }
                if (fails >= 8) { fail(e.code, false); return }
            } catch (e: IOException) { }
            if (closed) return
            fails = if (end > before + PACKET * 1000) 0 else fails + 1
            if (fails >= if (end == 0L) 3 else 12) { fail(null, false); return }
            synchronized(lock) { if (!closed) lock.wait((400L + 800 * fails).coerceAtMost(5000)) }
        }
    }

    private fun fail(code: Int?, unsupported: Boolean) { if (!closed) onFail(code, unsupported) }

    private fun open(u: String): Response {
        val c = http.newCall(Request.Builder().url(u).header("User-Agent", USER_AGENT).build())
        call = c
        if (closed) c.cancel()
        val r = c.execute()
        if (!r.isSuccessful) { r.close(); throw Refused(r.code) }
        return r
    }

    private fun stream() = open(url).use { r ->
        carry = 0
        pid = -1
        val input = r.body!!.byteStream(); val b = ByteArray(PACKET * 400); var first = true
        while (!closed) {
            val n = input.read(b)
            if (n < 0) throw IOException("the stream stopped")
            if (first && n > 0) { if (b[0] != 0x47.toByte()) throw NotTs(); first = false }
            feed(b, n)
        }
    }

    private var playlist: String? = null
    private var last = -1L

    /** For channels sent in short pieces: fetch each new one as it's listed. */
    private fun pieces() {
        while (!closed) {
            val (base, text) = open(playlist ?: url).use { it.request.url to it.body!!.string() }
            val lines = text.lines().map { it.trim() }
            if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) {
                val best = lines.indices.filter { lines[it].startsWith("#EXT-X-STREAM-INF") }.maxBy { Regex("BANDWIDTH=(\\d+)").find(lines[it])?.groupValues?.get(1)?.toLong() ?: 0 }
                playlist = base.resolve(lines.getOrNull(best + 1) ?: throw Unsupported())?.toString() ?: throw Unsupported()
                continue
            }
            if (lines.any { it.startsWith("#EXT-X-KEY") && "METHOD=NONE" !in it || it.startsWith("#EXT-X-MAP") }) throw Unsupported()
            val urls = lines.filter { it.isNotEmpty() && !it.startsWith("#") }
            if (urls.isEmpty()) throw IOException("empty playlist")
            val first = lines.firstOrNull { it.startsWith("#EXT-X-MEDIA-SEQUENCE:") }?.substringAfter(':')?.toLongOrNull() ?: 0
            val over = "#EXT-X-ENDLIST" in lines
            if (last >= first + urls.size) last = -1 // the channel restarted its count
            if (last < 0) last = first + (if (over) 0 else (urls.size - 3).coerceAtLeast(0)) - 1
            urls.forEachIndexed { i, u ->
                if (closed || first + i <= last) return@forEachIndexed
                open(base.resolve(u)?.toString() ?: return@forEachIndexed).use { r ->
                    carry = 0
                    val input = r.body!!.byteStream(); val b = ByteArray(PACKET * 400); var head = true
                    while (true) { val n = input.read(b); if (n < 0) break; if (head && n > 0) { if (b[0] != 0x47.toByte()) throw Unsupported(); head = false }; feed(b, n) }
                }
                last = first + i
            }
            val target = lines.firstOrNull { it.startsWith("#EXT-X-TARGETDURATION:") }?.substringAfter(':')?.toLongOrNull() ?: 6
            synchronized(lock) { if (!closed) lock.wait(target.coerceIn(2, 10) * 500) }
        }
    }

    // ---------- Saving it ----------

    private val part = ByteArray(PACKET); private var carry = 0 // the start of a packet whose rest hasn't come yet

    private fun feed(b: ByteArray, n: Int) {
        var i = 0
        if (carry > 0) {
            val k = minOf(PACKET - carry, n)
            if (k < PACKET - carry) { System.arraycopy(b, 0, part, carry, k); carry += k; return }
            // Whole only if the next packet begins where it should
            if (k == n || b[k] == SYNC) { System.arraycopy(b, 0, part, carry, k); append(part, 0, PACKET); i = k }
            carry = 0
        }
        while (i < n) {
            // A run of whole packets, then find the next start if the channel was cut mid-packet
            var e = i
            while (e + PACKET <= n && b[e] == SYNC) e += PACKET
            if (e > i) append(b, i, e - i)
            i = e
            if (i >= n) break
            if (b[i] == SYNC) { System.arraycopy(b, i, part, 0, n - i); carry = n - i; break }
            // What came before the gap may itself be broken, but only by one packet, which the player skips
            i++
            while (i < n && !(b[i] == SYNC && (i + PACKET >= n || b[i + PACKET] == SYNC))) i++
        }
    }

    private var pid = -1; private var lastPcr = -1L; private var noted = -1L; private var t0 = 0L

    private fun append(b: ByteArray, from: Int, n: Int) {
        val full = ArrayList<Chunk>()
        synchronized(lock) {
            var i = from
            while (i < from + n) {
                look(b, i)
                var c = chunks.lastOrNull()
                if (c == null || c.size + PACKET > CHUNK) { c?.let { full += it }; c = Chunk(end).also { it.mem = ByteArray(CHUNK) }; chunks += c }
                System.arraycopy(b, i, c.mem!!, c.size, PACKET)
                c.size += PACKET; end += PACKET; i += PACKET
            }
            lock.notifyAll()
        }
        if (full.isNotEmpty()) settle(full)
    }

    /** Follows the channel's clock and notes where pictures begin. */
    private fun look(b: ByteArray, i: Int) {
        if (t0 == 0L) t0 = System.currentTimeMillis()
        if (b[i] != 0x47.toByte() || (b[i + 3].toInt() and 0x20) == 0 || (b[i + 4].toInt() and 0xFF) == 0) return
        val flags = b[i + 5].toInt()
        val p = ((b[i + 1].toInt() and 0x1F) shl 8) or (b[i + 2].toInt() and 0xFF)
        if ((flags and 0x10) != 0 && (pid < 0 || p == pid)) {
            pid = p
            val pcr = (((b[i + 6].toLong() and 0xFF) shl 25) or ((b[i + 7].toLong() and 0xFF) shl 17) or ((b[i + 8].toLong() and 0xFF) shl 9) or ((b[i + 9].toLong() and 0xFF) shl 1) or ((b[i + 10].toLong() and 0x80) shr 7)) / 90
            val d = pcr - lastPcr
            if (lastPcr >= 0) { if (d in 0..10_000) clock += d else { clock += 40; breaks += Mark(clock, end, false); marks += Mark(clock, end, true); noted = clock } }
            lastPcr = pcr
        } else if (lastPcr < 0) clock = System.currentTimeMillis() - t0
        val key = (flags and 0x40) != 0 && (pid < 0 || p == pid)
        if (key || noted < 0 || clock - noted >= 500) { marks += Mark(clock, end, key); noted = clock }
    }

    private var name = 0

    /** Moves full pieces to disk, and lets go of the oldest. */
    private fun settle(full: List<Chunk>) {
        if (disk && !closed) for (c in full) try {
            dir.mkdirs()
            val f = File(dir, "${System.identityHashCode(this)}-${name++}.ts")
            f.outputStream().use { it.write(c.mem!!, 0, c.size) }
            c.file = f; c.mem = null
        } catch (e: IOException) { disk = false } // no room: carry on with what fits in memory
        val low = disk && dir.usableSpace < 250_000_000
        val gone = ArrayList<Chunk>()
        synchronized(lock) {
            var held = chunks.sumOf { if (it.mem != null) it.size.toLong() else 0 }
            var total = chunks.sumOf { it.size.toLong() }
            while (chunks.size > 2 && (total > budget || held > IN_MEMORY + CHUNK || low && chunks.first().file != null && gone.size < 2)) {
                val c = chunks.removeFirst(); gone += c; total -= c.size; if (c.mem != null) held -= c.size
            }
            val first = chunks.first().start
            val k = marks.indexOfFirst { it.at >= first }; if (k > 0) marks.subList(0, k).clear()
            breaks.removeAll { it.at < first }
        }
        gone.forEach { it.file?.delete() }
    }

    private fun drop() { closed = true; synchronized(lock) { lock.notifyAll(); chunks.forEach { it.file?.delete() }; chunks.clear() } }

    companion object {
        private val home by lazy { File(Repo.app.cacheDir, "live").also { it.deleteRecursively() } } // leftovers from last time
        fun folder() = home
        /** How much of a channel to keep: a good while on a phone, less on a stick with little storage. */
        fun room(): Long = minOf(if (Tv.on) 900_000_000L else 1_800_000_000L, (Repo.app.cacheDir.usableSpace - 300_000_000) / 2).coerceAtLeast(20_000_000)
    }
}

/** Hands the player the saved stream from byte [from] on. */
@OptIn(UnstableApi::class)
private class TapSource(private val tap: LiveTap, private val from: Long) : BaseDataSource(true) {
    private var at = 0L; private var uri: Uri? = null; private val held = LiveTap.Held()
    override fun open(spec: DataSpec): Long { transferInitializing(spec); uri = spec.uri; at = from + spec.position; transferStarted(spec); return C.LENGTH_UNSET.toLong() }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val n = tap.read(from, at, buffer, offset, length, held)
        if (n <= 0) return C.RESULT_END_OF_INPUT
        at += n; bytesTransferred(n); return n
    }
    override fun getUri() = uri
    override fun close() { held.close(); if (uri != null) { uri = null; transferEnded() } }
}

/** Plays a live channel on [player] in a way that can be paused, rewound and brought back to live. */
@OptIn(UnstableApi::class)
class LiveShift(private val player: ExoPlayer, private val onFail: (code: Int?) -> Unit, private val onDirect: (url: String) -> Unit) {
    private var tap by mutableStateOf<LiveTap?>(null)
    private val main = Handler(Looper.getMainLooper())
    private var from = Mark(0, 0, true)
    /** How far behind the provider's newest the picture normally runs, which counts as live. */
    private var lag = 0L
    /** You've paused or gone back since it was last live. Until then it's live, whatever the network does. */
    private var moved = false

    val on get() = tap != null
    /** Where the remote is skipping to; applied once you stop pressing. */
    var target by mutableStateOf<Long?>(null)
        private set

    init {
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                val t = tap ?: return
                if (state == Player.STATE_READY && lag == 0L) lag = (t.clock - at()).coerceIn(2_000, 20_000)
                if (state == Player.STATE_ENDED) { // a jump in the channel's clock, or a place that's no longer kept
                    val next = t.breakAfter(from.at)
                    if (next != null && next.time >= t.begin) open(next) else seek(t.begin)
                }
            }
        })
    }

    fun play(url: String, disk: Boolean = true, share: Int = 1) {
        close()
        lag = 0
        moved = false
        var t: LiveTap? = null
        t = LiveTap(Repo.http, url, LiveTap.folder(), LiveTap.room() / share, disk) { code, unsupported ->
            main.post { if (t === tap) { if (unsupported) { close(); onDirect(url) } else { player.stop(); close(); onFail(code) } } }
        }
        tap = t
        t.start()
        open(Mark(0, 0, true))
        player.playWhenReady = true
    }

    /** With this on, there's more to rewind to. */
    fun toDisk(on: Boolean) { tap?.disk = on }

    fun close() {
        main.removeCallbacksAndMessages(null)
        target = null
        tap?.close()
        tap = null
    }

    private fun open(m: Mark) {
        val t = tap ?: return
        from = m
        player.setMediaSource(ProgressiveMediaSource.Factory(DataSource.Factory { TapSource(t, m.at) }).createMediaSource(MediaItem.fromUri("live://saved")))
        player.prepare()
    }

    // ---------- Where it is, in ms on the channel's own clock ----------

    private fun at() = from.time + player.currentPosition
    fun position() = target ?: at()
    fun begin() = tap?.begin ?: 0L
    fun live() = ((tap?.clock ?: 0L) - lag).coerceAtLeast(begin())
    /** How far behind live, or 0 when it's close enough to call it live. */
    fun behind(): Long {
        val t = tap ?: return 0
        if (!moved) {
            if (lag > 0) lag = maxOf(lag, t.clock - at()).coerceAtMost(20_000) // channels in pieces come in bursts
            return 0
        }
        return (live() - position()).let { if (it < 4_000) 0 else it }
    }

    fun seek(time: Long) {
        val t = tap ?: return
        behind() // settles what counts as live before leaving it
        moved = time < live() - 500
        open(t.mark(time.coerceIn(t.begin, live().coerceAtLeast(t.begin))))
    }

    fun goLive() { seek(live()); player.playWhenReady = true }

    /** Skips by [ms]. Several presses in a row add up, and are applied together. */
    fun nudge(ms: Long) {
        if (tap == null) return
        behind()
        moved = true
        val to = (position() + ms).coerceIn(begin(), live().coerceAtLeast(begin()))
        target = to
        main.removeCallbacksAndMessages(null)
        main.postDelayed({ seek(to); target = null }, 450)
    }

    /** Pausing keeps saving the channel, so carrying on picks up where you left it. */
    fun toggle() {
        if (player.playWhenReady) { behind(); moved = true; player.pause() } else {
            if (at() < begin()) seek(begin()) // it was paused for longer than is kept
            player.play()
        }
    }
}

fun httpProblem(code: Int): String = when (code) {
    401, 403 -> "The provider refused the stream (HTTP $code). Your account may have reached its connection limit, or this channel isn't in your package."
    404 -> "The provider says this stream doesn't exist (HTTP 404). The channel may be offline."
    else -> "The provider returned HTTP $code."
}
const val NO_CONNECTION = "Couldn't connect to the stream. Check your connection."
