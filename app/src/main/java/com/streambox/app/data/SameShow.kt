package com.streambox.app.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs

// Finding every channel with the same thing on. Kept in step with games() and the rest in desktop/core.py.

private val between = Regex("\\s*@\\s*|\\s+(?:vs?\\.?|at)\\s+", RegexOption.IGNORE_CASE)
private val parts = Regex("\\s*[|–—]\\s*|\\s+-\\s+|\\s*:\\s+|,\\s+")
private val extras = Regex(
    "\\([^)]*\\)|\\[[^]]*]|\\b(?:[UF]?HD|SD|[48]K|HEVC|\\d{2}FPS)\\b" +
        "|\\b\\d{1,2}(?::\\d{2}\\s*(?:[AP]M)?|\\s*[AP]M)(?:\\s*(?:ET|EST|EDT|CT|CST|CDT|MT|MST|MDT|PT|PST|PDT|GMT|UTC|UK|BST|CET|CEST))?\\b" +
        "|\\b(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\\.?\\s+\\d{1,2}\\b|\\b\\d{1,2}\\s+(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\\b|\\b\\d{4}-\\d{2}-\\d{2}\\b",
    RegexOption.IGNORE_CASE,
)
private val clubs = setOf("fc", "cf", "sc", "afc", "hc", "club")
/** Words that many teams' names end in. */
private val shared = setOf("united", "city", "state", "town", "county", "university", "rovers", "wanderers", "athletic")
/** Titles that say too little to be the same show. */
private val vague = setOf("nhl hockey", "nba basketball", "nfl football", "mlb baseball", "mls soccer", "college football", "college basketball", "hockey", "basketball",
    "football", "baseball", "soccer", "sports", "live", "news", "local news", "movie", "paid programming", "programming", "to be announced", "tba", "off air", "no information", "no epg info", "no data")

typealias Sides = Pair<List<String>, List<String>>

/** Who's playing whom, if the title says so: "NHL Hockey : Dallas Stars at Ottawa Senators". */
fun gameIn(title: String): Sides? {
    val halves = title.replace(extras, " ").split(between, limit = 3)
    if (halves.size < 2) return null
    val a = halves[0].split(parts).map { titleWords(it) - clubs }.lastOrNull { it.isNotEmpty() } ?: return null
    val b = halves[1].split(parts).map { titleWords(it) - clubs }.firstOrNull { it.isNotEmpty() } ?: return null
    return if (a.size > 6 || b.size > 6) null else a to b
}

/** 2: the same team. 1: could be, if the other team is surely the same. */
private fun like(a: List<String>, b: List<String>): Int {
    val (s, l) = if (a.size <= b.size) a to b else b to a
    if (s.size > 1 && l.containsAll(s) || s == l) return 2
    val end = sameWord(s.last(), l.last()) && s.last() !in shared
    if (s.size == 1) return if (end) 2 else if (s[0] in l) 1 else 0
    if (!end) return 0
    // "NY Rangers" is "New York Rangers", but the Carolina Panthers aren't the Florida Panthers
    fun short(x: List<String>, y: List<String>) = x.size == 2 && y.size > 2 && x[0] == y.dropLast(1).joinToString("") { it.take(1) }
    return if (short(s, l) || short(l, s)) 2 else 1
}

fun sameGame(a: Sides, b: Sides): Boolean =
    maxOf(like(a.first, b.first) + like(a.second, b.second), like(a.first, b.second) + like(a.second, b.first)) >= 3

object SameShow {
    private class Airing(val pid: String, val version: Int, val until: Long, val shows: Map<String, List<EpgEntry>>)
    private var kept: Airing? = null
    private val one = Mutex()

    /** What's on in the next few hours, kept in memory: reading the whole guide each time is slow on a stick. */
    private suspend fun airing(ctx: Context, pid: String, now: Long): Map<String, List<EpgEntry>> = one.withLock {
        val v = GuideCache.version.value
        kept?.takeIf { it.pid == pid && it.version == v && now < it.until }?.let { return it.shows }
        val map = HashMap<String, MutableList<EpgEntry>>()
        GuideCache.forEach(ctx, pid) { ch, title, start, end -> if (end > now && start < now + 3 * 3600) map.getOrPut(ch) { ArrayList(4) } += EpgEntry(title, "", start, end) }
        kept = Airing(pid, v, now + 3600, map)
        map
    }

    /**
     * Every channel showing what channel [id] is, itself included, in the provider's order. Goes by the guide
     * and by games written in channel names. Null if what's on isn't known.
     */
    suspend fun find(ctx: Context, pid: String, id: String, name: String, now: Long = nowSec()): List<LiveStream>? = withContext(Dispatchers.Default) {
        val client = Repo.client(pid) ?: return@withContext null
        val live = runCatching { client.liveStreams() }.getOrNull() ?: return@withContext null
        val shows = airing(ctx, pid, now)
        fun List<EpgEntry>.on() = firstOrNull { now in it.start until it.end }
        val me = live.firstOrNull { it.id == id }
        val mine = shows[me?.epgChannelId?.lowercase()]?.on() ?: runCatching { client.shortEpg(id) }.getOrNull()?.on()
        val event = channelEvent(name, now)
        val later = mine != null && (event?.start ?: 0) > now + 5400 // its game isn't for a while yet, and something else is on
        val games = listOfNotNull(if (later) null else gameIn(event?.title ?: name), mine?.title?.let { gameIn(it) }).take(1) // its own name knows best
        val title = mine?.title?.takeIf { t -> games.isEmpty() && titleWords(t).joinToString(" ").let { it.isNotEmpty() && it !in vague } }
        if (games.isEmpty() && title == null) return@withContext null
        val soon = event?.start?.takeIf { it > now && !later } // a channel that's waiting for its game

        fun fits(s: LiveStream): Boolean {
            val theirs = shows[s.epgChannelId?.lowercase()].orEmpty()
            for (e in theirs) {
                if (now !in e.start until e.end && (soon == null || abs(e.start - soon) > 5400)) continue
                if (title != null && now >= e.start && sameTitle(e.title, title)) return true
                val g = if (games.isEmpty()) null else gameIn(e.title)
                if (g != null && games.any { sameGame(it, g) }) return true
            }
            if (games.isEmpty() || !between.containsMatchIn(s.name)) return false
            val ev = channelEvent(s.name, now)
            if (ev?.start != null && abs(ev.start - (event?.start ?: now)) > 4 * 3600) return false // they meet again another day
            return gameIn(ev?.title ?: s.name)?.let { g -> games.any { sameGame(it, g) } } == true
        }
        live.filter { it.id == id || fits(it) }.take(60)
    }
}
