package com.streambox.app.data

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.math.abs

/**
 * Sports packages often have no guide: the game is written in the channel's name instead, such as
 * "NHL 02 : Dallas Stars @ Ottawa Senators". [start] is set only when the name gives a time with its
 * zone, because guessing the zone would put alerts at the wrong hour.
 */
class ChannelEvent(val label: String, val title: String, val start: Long?) {
    val entry: EpgEntry? get() = start?.let { EpgEntry(title, "", it, it + 3 * 3600) }

    /** The guide's title names both sides of this game: "NHL Hockey : Dallas Stars at Ottawa Senators". */
    fun sameGame(other: String): Boolean {
        val sides = title.split(versus).map { titleWords(it) }.filter { it.isNotEmpty() }
        val have = titleWords(other).toSet()
        return sides.size == 2 && sides.all { have.containsAll(it) }
    }
}

private val versus = Regex("\\s+(?:@|vs?\\.?|at)\\s+", RegexOption.IGNORE_CASE)
private val numbered = Regex("^(.{1,30}?\\d{1,3})\\s*[:|\\-–—]\\s*(.*)$")
private const val ZONES = "ET|EST|EDT|CT|CST|CDT|MT|MST|MDT|PT|PST|PDT|GMT|UTC|UK|BST|CET|CEST"
private val clock = Regex("\\b(\\d{1,2})(?::(\\d{2}))?\\s*([AP]M)?\\s*\\(?($ZONES)\\b\\)?", RegexOption.IGNORE_CASE)
private const val MONTHS = "Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec"
private val monthDay = Regex("\\b($MONTHS)[a-z]*\\.?\\s+(\\d{1,2})(?:st|nd|rd|th)?\\b", RegexOption.IGNORE_CASE)
private val dayMonth = Regex("\\b(\\d{1,2})(?:st|nd|rd|th)?\\s+($MONTHS)[a-z]*\\b", RegexOption.IGNORE_CASE)
private val iso = Regex("\\b\\d{4}-(\\d{2})-(\\d{2})\\b")
private val slashed = Regex("\\b(\\d{1,2})/(\\d{1,2})(?:/\\d{2,4})?\\b")

private fun zoneOf(z: String): ZoneId = ZoneId.of(when (z.uppercase()) {
    "ET", "EST", "EDT" -> "America/New_York"
    "CT", "CST", "CDT" -> "America/Chicago"
    "MT", "MST", "MDT" -> "America/Denver"
    "PT", "PST", "PDT" -> "America/Los_Angeles"
    "UK", "BST" -> "Europe/London"
    "CET", "CEST" -> "Europe/Paris"
    else -> "UTC"
})

/** Null for an ordinary channel. An unused slot ("NHL 14 :") has an empty title. */
fun channelEvent(name: String, now: Long = nowSec()): ChannelEvent? {
    val m = numbered.find(name.trim()) ?: return null
    val label = m.groupValues[1].trim()
    val raw = m.groupValues[2].trim()
    if (raw.isEmpty()) return ChannelEvent(label, "", null)
    if (raw.count { it.isLetter() } < 5) return null // "Sports 1 : FHD"
    val plain = ChannelEvent(label, raw, null)
    val c = clock.find(raw) ?: return plain
    if (c.groupValues[2].isEmpty() && c.groupValues[3].isEmpty()) return plain
    val zone = zoneOf(c.groupValues[4])
    val today = Instant.ofEpochSecond(now).atZone(zone).toLocalDate()
    fun month(s: String) = MONTHS.split('|').indexOfFirst { it.equals(s, true) } + 1
    var date: MatchResult? = null
    val day: LocalDate = try {
        val md = iso.find(raw)?.let { date = it; it.groupValues[1].toInt() to it.groupValues[2].toInt() }
            ?: monthDay.find(raw)?.let { date = it; month(it.groupValues[1]) to it.groupValues[2].toInt() }
            ?: dayMonth.find(raw)?.let { date = it; month(it.groupValues[2]) to it.groupValues[1].toInt() }
            ?: slashed.find(raw)?.let {
                if (!zone.id.startsWith("America")) return plain // could be day/month or month/day
                date = it; it.groupValues[1].toInt() to it.groupValues[2].toInt()
            }
        if (md == null) today
        else (-1L..1L).map { LocalDate.of(today.year + it.toInt(), md.first, md.second) }.minBy { abs(it.toEpochDay() - today.toEpochDay()) }
    } catch (e: java.time.DateTimeException) { return plain }
    var hour = c.groupValues[1].toInt()
    val half = c.groupValues[3].uppercase()
    if (half.isNotEmpty()) { if (hour !in 1..12) return plain; hour = hour % 12 + if (half == "PM") 12 else 0 }
    val minute = c.groupValues[2].ifEmpty { "0" }.toInt()
    if (hour > 23 || minute > 59) return plain
    val said = day.atTime(LocalTime.of(hour, minute)).atZone(zone)
    // No date, and long past: late in the evening, a game just after midnight
    val start = (if (date == null && said.toEpochSecond() < now - 18 * 3600) said.plusDays(1) else said).toEpochSecond()
    var title = raw.replace(c.value, " ")
    date?.let { title = title.replace(it.value, " ") }
    title = title.replace(Regex("\\(\\s*\\)|\\[\\s*]"), " ").replace(Regex("\\s+"), " ").trim(' ', '@', '|', ':', '-', '–', '—', ',', '(', ')')
    return ChannelEvent(label, title.ifEmpty { raw }, start.takeIf { it + 5 * 3600 > now })
}

/** Titles compared without punctuation or capitals. */
fun sameTitle(a: String, b: String) = titleWords(a) == titleWords(b)
