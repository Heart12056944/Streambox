package com.streambox.app.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * The provider's full XMLTV guide, saved on the phone as a small compressed file per profile
 * (channel, start, end, title per line), so the guide grid can show the next day and a half.
 */
object GuideCache {
    private val _version = MutableStateFlow(0)
    /** Changes whenever a new guide has been saved. */
    val version: StateFlow<Int> = _version

    private fun file(ctx: Context, pid: String) = File(ctx.filesDir, "guide_$pid.tsv.gz")

    /** Hours since the guide was saved, or null if there isn't one. */
    fun ageHours(ctx: Context, pid: String): Long? {
        val f = file(ctx, pid)
        if (!f.exists()) return null
        return (System.currentTimeMillis() - f.lastModified()) / 3_600_000
    }

    class Writer internal constructor(private val ctx: Context, private val pid: String) {
        private val tmp = File(ctx.filesDir, "guide_$pid.tmp")
        private val out = BufferedWriter(OutputStreamWriter(GZIPOutputStream(tmp.outputStream()), Charsets.UTF_8), 64 * 1024)
        var count = 0
            private set

        fun add(channel: String, start: Long, end: Long, title: String) {
            out.write(channel.lowercase().replace('\t', ' '))
            out.write("\t$start\t$end\t")
            out.write(title.replace('\t', ' ').replace('\n', ' '))
            out.write("\n")
            count++
        }

        fun commit() {
            out.close()
            if (count > 0) {
                val f = file(ctx, pid)
                f.delete()
                tmp.renameTo(f)
                _version.value = _version.value + 1
            } else {
                tmp.delete()
            }
        }

        fun abort() {
            runCatching { out.close() }
            tmp.delete()
        }
    }

    fun writer(ctx: Context, pid: String) = Writer(ctx, pid)

    /** Programmes for just these XMLTV channel ids (lower-case), sorted by start time. */
    suspend fun load(ctx: Context, pid: String, channels: Set<String>): Map<String, List<EpgEntry>> =
        withContext(Dispatchers.IO) {
            val f = file(ctx, pid)
            if (!f.exists() || channels.isEmpty()) return@withContext emptyMap()
            val now = nowSec()
            val map = HashMap<String, MutableList<EpgEntry>>()
            runCatching {
                BufferedReader(InputStreamReader(GZIPInputStream(f.inputStream()), Charsets.UTF_8), 64 * 1024).use { r ->
                    while (true) {
                        val line = r.readLine() ?: break
                        val t1 = line.indexOf('\t')
                        if (t1 <= 0) continue
                        val ch = line.substring(0, t1)
                        if (ch !in channels) continue
                        val parts = line.split('\t', limit = 4)
                        if (parts.size < 4) continue
                        val start = parts[1].toLongOrNull() ?: continue
                        val end = parts[2].toLongOrNull() ?: continue
                        if (end <= now - 3600) continue
                        map.getOrPut(ch) { mutableListOf() } += EpgEntry(parts[3], "", start, end)
                    }
                }
            }
            map.mapValues { (_, v) -> v.sortedBy { it.start }.distinctBy { it.start } }
        }
}
