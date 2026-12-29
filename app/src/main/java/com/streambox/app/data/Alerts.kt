package com.streambox.app.data

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Xml
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.streambox.app.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.coroutines.cancellation.CancellationException

// ---------- Models ----------

/**
 * Something to watch for. [query] matches a programme title when every word of it appears in the
 * title. Alternatives are separated by "|", e.g. "Vancouver Canucks|NHL Canucks".
 */
@Serializable
data class Topic(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val query: String,
    val enabled: Boolean = true,
)

@Serializable
data class ChannelRef(val streamId: String, val name: String, val icon: String? = null)

@Serializable
data class AlertMatch(
    val key: String,
    val pid: String,
    val topicId: String,
    val topicLabel: String,
    val title: String,
    val start: Long,
    val end: Long,
    val channels: List<ChannelRef>,
)

@Serializable
data class ScanStatus(
    val at: Long = 0,
    val ok: Boolean = true,
    val message: String? = null,
)

private val accents = Regex("\\p{M}+")
private val gaps = Regex("[^a-z0-9]+")

/** Lower-case words with accents removed: "Montréal: Tiger-Cats" → [montreal, tiger, cats]. */
fun titleWords(text: String): List<String> {
    val low = text.lowercase()
    val plain = if (low.all { it.code < 128 }) low else accents.replace(java.text.Normalizer.normalize(low, java.text.Normalizer.Form.NFD), "")
    return plain.split(gaps).filter { it.isNotEmpty() }
}

/** Whole words, singular or plural either way: "juniors" finds "Junior", but "sun" doesn't find "Sunday". */
fun sameWord(a: String, b: String): Boolean {
    if (a == b) return true
    val (short, long) = if (a.length < b.length) a to b else b to a
    return short.length > 2 && (long == "${short}s" || long == "${short}es")
}

/**
 * The one rule for finding shows, in search and in alerts: every word has to be in the title.
 * While you're still typing, the last word may be unfinished ([typing]).
 */
fun titleHas(title: String, words: List<String>, typing: Boolean = false): Boolean {
    if (words.isEmpty()) return false
    val t = titleWords(title)
    return words.withIndex().all { (i, q) -> t.any { sameWord(q, it) || typing && i == words.lastIndex && it.startsWith(q) } }
}

private val queryPart = Regex("\"([^\"]+)\"|([^\\s\"]+)")

/**
 * Alternatives are separated by "|". Each part of one alternative must appear in the title as
 * whole words ("sun" doesn't match "sunday"); plurals still count ("junior" matches "juniors").
 * A part in quotes must appear as a phrase, words side by side, so "los angeles kings" doesn't
 * match "Sacramento Kings at Los Angeles Lakers".
 */
fun Topic.matches(title: String): Boolean {
    val t = titleWords(title)
    fun phraseAt(p: List<String>, at: Int) = p.indices.all { k ->
        if (k == p.lastIndex) sameWord(p[k], t[at + k]) else p[k] == t[at + k]
    }
    return query.split('|').any { alt ->
        val phrases = queryPart.findAll(alt).flatMap { m ->
            if (m.groupValues[1].isNotEmpty()) listOf(titleWords(m.groupValues[1])) else titleWords(m.groupValues[2]).map { listOf(it) }
        }.filter { it.isNotEmpty() }.toList()
        phrases.isNotEmpty() && phrases.all { p -> (0..t.size - p.size).any { phraseAt(p, it) } }
    }
}

/** Ready-made topics for the Add topic dialog. */
object TopicPresets {
    val events = listOf(
        "NHL games" to "NHL Hockey",
        "IIHF World Juniors" to "World Junior",
        "AHL games" to "AHL|American Hockey League|FloHockey AHL",
        "Hockey Night in Canada" to "Hockey Night in Canada",
        "4 Nations / Olympic hockey" to "Olympic Hockey|4 Nations",
        "NFL" to "NFL Football",
        "NBA" to "NBA Basketball",
        "MLB" to "MLB Baseball",
        "CFL" to "CFL Football",
        "Premier League" to "Premier League",
        "Champions League" to "Champions League",
        "MLS" to "MLS Soccer",
        "UFC" to "UFC",
        "Formula 1" to "Formula 1|F1 Grand Prix",
        "PWHL" to "PWHL",
        "WNBA" to "WNBA Basketball",
        "NCAA football" to "College Football",
        "NCAA basketball" to "College Basketball",
        "Tennis Grand Slams" to "Australian Open|French Open|Roland Garros|Wimbledon|US Open Tennis",
        "Golf majors" to "Masters Tournament|PGA Championship|U.S. Open Golf|Open Championship",
        "Boxing" to "Boxing",
        "World Cup / international soccer" to "FIFA World Cup|World Cup Qualifier",
    )

    class TeamLeague(val name: String, val teams: List<Pair<String, String>>)

    /** Current query for a preset's label, used to upgrade topics saved by older versions. */
    fun queryFor(label: String): String? =
        events.firstOrNull { it.first == label }?.second
            ?: teamLeagues.asSequence().flatMap { it.teams.asSequence() }.firstOrNull { it.first == label }?.second

    /**
     * Teams as label → query. A team matches on its full name side by side, or on its league plus
     * nickname ('NHL "Kings"'), so teams that share a city or nickname don't trigger each other.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun league(name: String, code: String, sport: String?, teams: List<Pair<String, String>>) =
        TeamLeague(name, teams.map { (city, nick) ->
            if (city.isEmpty()) nick to "$code \"$nick\""
            else "$city $nick" to "\"$city $nick\"|$code \"$nick\""
        })

    val teamLeagues: List<TeamLeague> = listOf(
        league("NHL", "NHL", null, listOf(
            "Anaheim" to "Ducks", "Boston" to "Bruins", "Buffalo" to "Sabres", "Calgary" to "Flames",
            "Carolina" to "Hurricanes", "Chicago" to "Blackhawks", "Colorado" to "Avalanche",
            "Columbus" to "Blue Jackets", "Dallas" to "Stars", "Detroit" to "Red Wings",
            "Edmonton" to "Oilers", "Florida" to "Panthers", "Los Angeles" to "Kings",
            "Minnesota" to "Wild", "Montréal" to "Canadiens", "Nashville" to "Predators",
            "New Jersey" to "Devils", "New York" to "Islanders", "New York" to "Rangers",
            "Ottawa" to "Senators", "Philadelphia" to "Flyers", "Pittsburgh" to "Penguins",
            "San Jose" to "Sharks", "Seattle" to "Kraken", "St. Louis" to "Blues",
            "Tampa Bay" to "Lightning", "Toronto" to "Maple Leafs", "Utah" to "Mammoth",
            "Vancouver" to "Canucks", "Vegas" to "Golden Knights", "Washington" to "Capitals",
            "Winnipeg" to "Jets",
        )),
        league("AHL", "AHL", null, listOf(
            "Abbotsford" to "Canucks", "Bakersfield" to "Condors", "Belleville" to "Senators", "Calgary" to "Wranglers",
            "Charlotte" to "Checkers", "Chicago" to "Wolves", "Cleveland" to "Monsters", "Coachella Valley" to "Firebirds",
            "Colorado" to "Eagles", "Grand Rapids" to "Griffins", "Hamilton" to "Hammers", "Hartford" to "Wolf Pack",
            "Henderson" to "Silver Knights", "Hershey" to "Bears", "Iowa" to "Wild", "Laval" to "Rocket",
            "Lehigh Valley" to "Phantoms", "Manitoba" to "Moose", "Milwaukee" to "Admirals", "Ontario" to "Reign",
            "Providence" to "Bruins", "Rochester" to "Americans", "Rockford" to "IceHogs", "San Diego" to "Gulls",
            "San Jose" to "Barracuda", "Springfield" to "Thunderbirds", "Syracuse" to "Crunch", "Texas" to "Stars",
            "Toronto" to "Marlies", "Tucson" to "Roadrunners", "Utica" to "Comets", "Wilkes-Barre/Scranton" to "Penguins",
        )),
        league("PWHL", "PWHL", "Hockey", listOf(
            "Boston" to "Fleet", "Minnesota" to "Frost", "Montréal" to "Victoire", "New York" to "Sirens",
            "Ottawa" to "Charge", "Seattle" to "Torrent", "Toronto" to "Sceptres", "Vancouver" to "Goldeneyes",
        )),
        league("NFL", "NFL", "Football", listOf(
            "Arizona" to "Cardinals", "Atlanta" to "Falcons", "Baltimore" to "Ravens", "Buffalo" to "Bills",
            "Carolina" to "Panthers", "Chicago" to "Bears", "Cincinnati" to "Bengals", "Cleveland" to "Browns",
            "Dallas" to "Cowboys", "Denver" to "Broncos", "Detroit" to "Lions", "Green Bay" to "Packers",
            "Houston" to "Texans", "Indianapolis" to "Colts", "Jacksonville" to "Jaguars", "Kansas City" to "Chiefs",
            "Las Vegas" to "Raiders", "Los Angeles" to "Chargers", "Los Angeles" to "Rams", "Miami" to "Dolphins",
            "Minnesota" to "Vikings", "New England" to "Patriots", "New Orleans" to "Saints", "New York" to "Giants",
            "New York" to "Jets", "Philadelphia" to "Eagles", "Pittsburgh" to "Steelers", "San Francisco" to "49ers",
            "Seattle" to "Seahawks", "Tampa Bay" to "Buccaneers", "Tennessee" to "Titans", "Washington" to "Commanders",
        )),
        league("CFL", "CFL", "Football", listOf(
            "BC" to "Lions", "Calgary" to "Stampeders", "Edmonton" to "Elks", "Saskatchewan" to "Roughriders",
            "Winnipeg" to "Blue Bombers", "Hamilton" to "Tiger-Cats", "Toronto" to "Argonauts",
            "Ottawa" to "Redblacks", "Montréal" to "Alouettes",
        )),
        league("NBA", "NBA", "Basketball", listOf(
            "Atlanta" to "Hawks", "Boston" to "Celtics", "Brooklyn" to "Nets", "Charlotte" to "Hornets",
            "Chicago" to "Bulls", "Cleveland" to "Cavaliers", "Dallas" to "Mavericks", "Denver" to "Nuggets",
            "Detroit" to "Pistons", "Golden State" to "Warriors", "Houston" to "Rockets", "Indiana" to "Pacers",
            "LA" to "Clippers", "Los Angeles" to "Lakers", "Memphis" to "Grizzlies", "Miami" to "Heat",
            "Milwaukee" to "Bucks", "Minnesota" to "Timberwolves", "New Orleans" to "Pelicans", "New York" to "Knicks",
            "Oklahoma City" to "Thunder", "Orlando" to "Magic", "Philadelphia" to "76ers", "Phoenix" to "Suns",
            "Portland" to "Trail Blazers", "Sacramento" to "Kings", "San Antonio" to "Spurs", "Toronto" to "Raptors",
            "Utah" to "Jazz", "Washington" to "Wizards",
        )),
        league("WNBA", "WNBA", "Basketball", listOf(
            "Atlanta" to "Dream", "Chicago" to "Sky", "Connecticut" to "Sun", "Dallas" to "Wings",
            "Golden State" to "Valkyries", "Indiana" to "Fever", "Las Vegas" to "Aces", "Los Angeles" to "Sparks",
            "Minnesota" to "Lynx", "New York" to "Liberty", "Phoenix" to "Mercury", "Portland" to "Fire",
            "Seattle" to "Storm", "Toronto" to "Tempo", "Washington" to "Mystics",
        )),
        league("MLB", "MLB", "Baseball", listOf(
            "Arizona" to "Diamondbacks", "" to "Athletics", "Atlanta" to "Braves", "Baltimore" to "Orioles",
            "Boston" to "Red Sox", "Chicago" to "Cubs", "Chicago" to "White Sox", "Cincinnati" to "Reds",
            "Cleveland" to "Guardians", "Colorado" to "Rockies", "Detroit" to "Tigers", "Houston" to "Astros",
            "Kansas City" to "Royals", "Los Angeles" to "Angels", "Los Angeles" to "Dodgers", "Miami" to "Marlins",
            "Milwaukee" to "Brewers", "Minnesota" to "Twins", "New York" to "Mets", "New York" to "Yankees",
            "Philadelphia" to "Phillies", "Pittsburgh" to "Pirates", "San Diego" to "Padres", "San Francisco" to "Giants",
            "Seattle" to "Mariners", "St. Louis" to "Cardinals", "Tampa Bay" to "Rays", "Texas" to "Rangers",
            "Toronto" to "Blue Jays", "Washington" to "Nationals",
        )),
        // MLS names don't follow "City Nickname", so their queries are written out.
        TeamLeague("MLS", listOf(
            "Atlanta United", "Austin FC", "Charlotte FC", "Chicago Fire FC", "FC Cincinnati", "Colorado Rapids",
            "Columbus Crew", "D.C. United", "FC Dallas", "Houston Dynamo", "Inter Miami", "LA Galaxy", "LAFC",
            "Minnesota United", "CF Montréal", "Nashville SC", "New England Revolution", "New York City FC",
            "New York Red Bulls", "Orlando City", "Philadelphia Union", "Portland Timbers", "Real Salt Lake",
            "San Diego FC", "San Jose Earthquakes", "Seattle Sounders", "Sporting Kansas City", "St. Louis City",
            "Toronto FC", "Vancouver Whitecaps",
        ).map {
            it to when (it) {
                "Chicago Fire FC" -> "\"Chicago Fire FC\"|MLS \"Chicago Fire\"" // not the TV show
                "D.C. United" -> "\"D.C. United\"|\"DC United\""
                else -> "\"$it\""
            }
        }),
    )
}

// ---------- Scheduling the scan ----------

object Alerts {
    private const val PERIODIC = "epg-scan"
    private const val NOW = "epg-scan-now"

    private fun constraints() = Constraints.Builder()
        .setRequiredNetworkType(if (Repo.prefs.alertsWifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .build()

    /** Re-checks the guide every 8 hours while there are topics. */
    fun ensurePeriodic(ctx: Context, policy: ExistingPeriodicWorkPolicy = ExistingPeriodicWorkPolicy.KEEP) {
        val req = PeriodicWorkRequestBuilder<EpgScanWorker>(8, TimeUnit.HOURS).setConstraints(constraints()).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(PERIODIC, policy, req)
    }

    /** What the guide download is up to, or null when it isn't running. */
    val progress = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
    private var job: kotlinx.coroutines.Job? = null
    private var again = false

    /**
     * Checks topics against the guide, downloading it first if the saved one is old. [guide] = also run
     * when there are no topics, just to refresh the saved guide; [fresh] = download it whatever its age.
     *
     * A download that's under way is never restarted: on a slow stick it would never get to the end. While
     * the app is open it runs here, because Android stops background jobs after ten minutes.
     */
    @Synchronized
    fun scanNow(ctx: Context, guide: Boolean = false, fresh: Boolean = false) {
        val app = ctx.applicationContext
        val metered = app.getSystemService(android.net.ConnectivityManager::class.java).isActiveNetworkMetered
        if (Foreground.visible.value && !(Repo.prefs.alertsWifiOnly && metered)) {
            if (job?.isActive == true) { if (!guide) again = true; return }
            job = scope.launch {
                AlertScanner.scan(app, guide, fresh)
                while (synchronized(Alerts) { again.also { again = false } }) AlertScanner.scan(app, guide)
            }
            return
        }
        val req = OneTimeWorkRequestBuilder<EpgScanWorker>()
            .setInputData(androidx.work.workDataOf("guide" to guide))
            .setConstraints(constraints()).build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(NOW, if (guide) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }

    /** "running", "waiting" (for a network) or null. */
    fun scanState(ctx: Context): Flow<String?> =
        WorkManager.getInstance(ctx).getWorkInfosForUniqueWorkFlow(NOW).map { list ->
            when {
                list.any { it.state == WorkInfo.State.RUNNING } -> "running"
                list.any { it.state == WorkInfo.State.ENQUEUED } -> "waiting"
                else -> null
            }
        }

    fun canNotify(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun exactAlarmsAllowed(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 31 || ctx.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
}

class EpgScanWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        AlertScanner.scan(applicationContext, inputData.getBoolean("guide", false))
        return Result.success()
    }
}

// ---------- Finding matches ----------

object AlertScanner {
    private const val HORIZON_HOURS = 36

    private val one = kotlinx.coroutines.sync.Mutex()

    suspend fun scan(ctx: Context, refreshGuide: Boolean = false, fresh: Boolean = false) {
        one.lock()
        try { scanOnce(ctx, refreshGuide, fresh) } finally { Alerts.progress.value = null; one.unlock() }
    }

    private suspend fun scanOnce(ctx: Context, refreshGuide: Boolean, fresh: Boolean) {
        val prefs = Repo.prefs
        val topics = prefs.topics.value.filter { it.enabled }
        if (topics.isEmpty() && !refreshGuide) {
            prefs.setAlertMatches(emptyList())
            prefs.setScanStatus(ScanStatus(System.currentTimeMillis(), true, "No topics turned on"))
            return
        }
        val now = nowSec()
        val horizon = now + HORIZON_HOURS * 3600L
        val found = LinkedHashMap<String, AlertMatch>()
        val notes = mutableListOf<String>()
        var anyOk = false

        for (p in prefs.profiles.value) {
            val client = Repo.client(p)
            val streams = try {
                client.liveStreams()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notes += "${p.name}: couldn't load channels"
                continue
            }
            val favs = prefs.favorites(p.id, "live")
            val byEpg = streams.filter { !it.epgChannelId.isNullOrBlank() }
                .groupBy { it.epgChannelId!!.lowercase() }

            fun add(topic: Topic, title: String, start: Long, end: Long, chans: List<LiveStream>) {
                if (end <= now || start > horizon || chans.isEmpty()) return
                val key = "${p.id}|${title.lowercase().replace(Regex("[^a-z0-9]"), "")}|$start"
                val refs = chans.map { ChannelRef(it.id, it.name, it.icon) }
                val old = found[key]
                val merged = ((old?.channels ?: emptyList()) + refs).distinctBy { it.streamId }
                    .sortedWith(compareBy({ it.streamId !in favs }, { it.name.lowercase() }))
                    .distinctBy { it.name.lowercase() }
                    .take(25)
                found[key] = old?.copy(channels = merged)
                    ?: AlertMatch(key, p.id, topic.id, topic.label, title, start, end, merged)
            }

            // The same titles come up again and again, so each is only compared once.
            val known = HashMap<String, Topic?>()
            fun check(channel: String, title: String, start: Long, end: Long) {
                if (topics.isEmpty() || end <= now) return
                if (known.size > 20_000) known.clear()
                val topic = known.getOrPut(title) { topics.firstOrNull { it.matches(title) } } ?: return
                add(topic, title, start, end, byEpg[channel.lowercase()] ?: emptyList())
            }

            val age = GuideCache.ageHours(ctx, p.id)
            if (!fresh && age != null && age < 6) { // recent enough: no need for another big download
                GuideCache.forEach(ctx, p.id, ::check)
                anyOk = true
                continue
            }

            val saved = GuideCache.writer(ctx, p.id)
            try {
                var programmes = 0
                Alerts.progress.value = "Downloading the TV guide…"
                readXmltv(client.xmltvUrl()) { channel, title, start, end ->
                    if (++programmes % 5000 == 0) Alerts.progress.value = "Downloading the TV guide: ${"%,d".format(programmes)} listings so far"
                    if (end <= now - 3600 || start >= horizon) return@readXmltv
                    saved.add(channel, start, end, title)
                    check(channel, title, start, end)
                }
                if (programmes == 0) throw IOException("the full guide was empty")
                saved.commit()
                anyOk = true
            } catch (e: CancellationException) {
                saved.abort()
                throw e
            } catch (e: Exception) {
                // Cut off part-way: what did arrive is better than nothing.
                if (saved.count > 0 && age == null) {
                    saved.commit(partial = true)
                    notes += "${p.name}: the guide download was cut off (${e.message}), so some channels are missing"
                    anyOk = true
                    continue
                }
                saved.abort()
                // Fall back to the per-channel guide for favourite channels.
                val favStreams = streams.filter { it.id in favs }
                for (s in favStreams) {
                    client.shortEpg(s.id).forEach { e2 ->
                        val topic = topics.firstOrNull { it.matches(e2.title) } ?: return@forEach
                        add(topic, e2.title, e2.start, e2.end, listOf(s))
                    }
                }
                anyOk = anyOk || favStreams.isNotEmpty()
                notes += if (favStreams.isEmpty()) {
                    "${p.name}: the full guide isn't available (${e.message}). Favourite some channels so they can be checked instead."
                } else {
                    "${p.name}: full guide unavailable, checked your ${favStreams.size} favourite channels only"
                }
            }
        }

        // Games written in channel names. Where the guide has the same game, the channel joins that alert.
        for (p in prefs.profiles.value) {
            val streams = runCatching { Repo.client(p).liveStreams() }.getOrNull() ?: continue
            for (s in streams) {
                val ev = channelEvent(s.name, now)?.takeIf { it.title.isNotEmpty() } ?: continue
                val ref = ChannelRef(s.id, s.name, s.icon)
                val same = found.values.filter { it.pid == p.id && ev.sameGame(it.title) && (ev.start == null || kotlin.math.abs(it.start - ev.start) < 7200) }.minByOrNull { it.start }
                if (same != null) {
                    if (same.channels.none { it.streamId == s.id }) found[same.key] = same.copy(channels = (same.channels + ref).take(25))
                    continue
                }
                val at = ev.start ?: continue
                if (at + 3 * 3600 <= now || at > horizon) continue
                val topic = topics.firstOrNull { it.matches(ev.title) } ?: continue
                val key = "${p.id}|${ev.title.lowercase().replace(Regex("[^a-z0-9]"), "")}|$at"
                found[key] = AlertMatch(key, p.id, topic.id, topic.label, ev.title, at, at + 3 * 3600, listOf(ref))
            }
        }

        val matches = found.values.sortedBy { it.start }
        prefs.setAlertMatches(matches)
        prefs.setScanStatus(
            ScanStatus(
                at = System.currentTimeMillis(),
                ok = anyOk,
                message = notes.joinToString("\n").ifBlank { null },
            )
        )
        AlertAlarms.schedule(ctx, matches + prefs.eventAlerts.value)
    }

    /** Streams the provider's XMLTV guide (often 50–200 MB) without holding it in memory. */
    private suspend fun readXmltv(url: String, onProgramme: (String, String, Long, Long) -> Unit) =
        withContext(Dispatchers.IO) {
            if (url.isBlank()) throw IOException("no guide address")
            val http = Repo.http.newBuilder().readTimeout(3, TimeUnit.MINUTES).build()
            val req = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                val body = resp.body ?: throw IOException("no data")
                var input: InputStream = BufferedInputStream(body.byteStream(), 64 * 1024)
                input.mark(4)
                val b1 = input.read()
                val b2 = input.read()
                input.reset()
                if (b1 == 0x1f && b2 == 0x8b) input = GZIPInputStream(input, 64 * 1024)

                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(input, null)
                var inProgramme = false
                var channel = ""
                var start = 0L
                var end = 0L
                var title: String? = null
                var event = parser.eventType
                var n = 0
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (++n % 5000 == 0) ensureActive()
                    when (event) {
                        XmlPullParser.START_TAG -> when (parser.name) {
                            "programme" -> {
                                inProgramme = true
                                channel = parser.getAttributeValue(null, "channel") ?: ""
                                start = parseXmltvTime(parser.getAttributeValue(null, "start"))
                                end = parseXmltvTime(parser.getAttributeValue(null, "stop"))
                                title = null
                            }
                            "title" -> if (inProgramme && title == null) title = parser.nextText()
                        }
                        XmlPullParser.END_TAG -> if (parser.name == "programme") {
                            inProgramme = false
                            val t = title
                            if (t != null && start > 0 && end > start) onProgramme(channel, t, start, end)
                        }
                    }
                    event = parser.next()
                }
            }
        }

    private val days = HashMap<String, Long>()
    private val offsets = HashMap<String, Int>()

    /** "20261225180000 +0000" → epoch seconds (no offset = UTC). Runs a million times per guide, so it's kept quick. */
    private fun parseXmltvTime(s: String?): Long {
        if (s.isNullOrBlank() || s.length < 14) return 0
        return try {
            fun two(i: Int) = (s[i] - '0') * 10 + (s[i + 1] - '0')
            val day = days.getOrPut(s.substring(0, 8)) {
                java.time.LocalDate.of(s.substring(0, 4).toInt(), two(4), two(6)).toEpochDay()
            }
            val off = s.substring(14).trim()
            val offset = if (off.isEmpty()) 0 else offsets.getOrPut(off) { ZoneOffset.of(off).totalSeconds }
            day * 86_400 + two(8) * 3600 + two(10) * 60 + two(12) - offset
        } catch (e: Exception) {
            0
        }
    }
}

// ---------- Alarms & notifications ----------

const val EVENT_TOPIC = "event"

/** A saved show belongs to its title and time, whichever channel you saved it from. */
fun eventKey(pid: String, title: String, start: Long) = "$pid|event|${titleWords(title).joinToString("")}|$start"

fun AlertMatch.isShow(pid: String, e: EpgEntry) = this.pid == pid && start == e.start && sameTitle(title, e.title)

object AlertAlarms {
    const val MINUTES_BEFORE = 15

    fun schedule(ctx: Context, matches: List<AlertMatch>) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val nowMs = System.currentTimeMillis()
        for (m in matches) {
            if (m.start * 1000 <= nowMs || Repo.prefs.wasNotified(m.key)) continue
            val at = maxOf(m.start * 1000 - MINUTES_BEFORE * 60_000L, nowMs + 3_000)
            val pi = PendingIntent.getBroadcast(
                ctx, m.key.hashCode(),
                Intent(ctx, AlertReceiver::class.java).putExtra("key", m.key),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            try {
                if (Alerts.exactAlarmsAllowed(ctx)) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
                else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            } catch (e: SecurityException) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            }
        }
    }

    fun cancel(ctx: Context, key: String) {
        val pi = PendingIntent.getBroadcast(
            ctx, key.hashCode(), Intent(ctx, AlertReceiver::class.java),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        ) ?: return
        ctx.getSystemService(AlarmManager::class.java).cancel(pi)
    }

    private val background = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main)

    /**
     * Heart on a programme: notify for this showing, on every channel that has it. [ch] is where you
     * saved it; the other channels are looked up in the guide. Returns true if now added.
     */
    fun toggleEvent(ctx: Context, pid: String, ch: LiveStream, e: EpgEntry): Boolean {
        val existing = Repo.prefs.eventAlerts.value.filter { it.isShow(pid, e) }
        if (existing.isNotEmpty()) {
            existing.forEach { Repo.prefs.removeEventAlert(it.key); cancel(ctx, it.key) }
            return false
        }
        val key = eventKey(pid, e.title, e.start)
        val m = AlertMatch(key, pid, EVENT_TOPIC, "Saved from the guide", e.title, e.start, e.end,
            listOf(ChannelRef(ch.id, ch.name, ch.icon)))
        Repo.prefs.addEventAlert(m)
        schedule(ctx, listOf(m))
        val app = ctx.applicationContext
        background.launch {
            val ids = GuideCache.search(app, pid, titleWords(e.title), limit = 5000)
                .filter { it.start == e.start && sameTitle(it.title, e.title) }.map { it.channel }.toSet()
            val others = runCatching { Repo.client(pid)?.liveStreams() }.getOrNull().orEmpty()
                .filter { it.id != ch.id && it.epgChannelId?.lowercase() in ids }.map { ChannelRef(it.id, it.name, it.icon) }
            // Not if it was removed again meanwhile
            if (others.isNotEmpty() && Repo.prefs.eventAlerts.value.any { it.key == key })
                Repo.prefs.addEventAlert(m.copy(channels = (m.channels + others).distinctBy { it.name.lowercase() }.take(25)))
        }
        return true
    }

    fun notify(ctx: Context, m: AlertMatch) {
        if (!Alerts.canNotify(ctx)) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(
            NotificationChannel("alerts", "Watch alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Shows and games starting soon"
            }
        )
        val mins = ((m.start - nowSec()) / 60).coerceAtLeast(0)
        val whenText = if (mins <= 0) "Starting now (${fmtTimeZone(m.start)})" else "Starts in $mins min (${fmtTimeZone(m.start)})"
        val names = m.channels.map { it.name }
        val onText = "On " + names.take(4).joinToString(", ") + if (names.size > 4) " +${names.size - 4} more" else ""

        // Deep link straight into the player (streambox://watch?key=…&i=…), with the app's home
        // screen underneath so Back lands in Streambox rather than leaving it.
        fun watchIntent(first: Int, code: Int): PendingIntent {
            val uri = android.net.Uri.Builder().scheme("streambox").authority("watch")
                .appendQueryParameter("key", m.key)
                .appendQueryParameter("i", first.toString())
                .build()
            val player = Intent(Intent.ACTION_VIEW, uri, ctx, com.streambox.app.player.PlayerActivity::class.java)
            val home = Intent(ctx, MainActivity::class.java)
            return androidx.core.app.TaskStackBuilder.create(ctx)
                .addNextIntent(home)
                .addNextIntent(player)
                .getPendingIntent(code, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)!!
        }

        val base = m.key.hashCode()
        val b = NotificationCompat.Builder(ctx, "alerts")
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(m.title)
            .setContentText("$whenText · $onText")
            .setStyle(NotificationCompat.BigTextStyle().bigText("$whenText\n${m.topicLabel}\n\n$onText"))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setAutoCancel(true)
            .setContentIntent(watchIntent(0, base))
        m.channels.take(3).forEachIndexed { i, ch ->
            b.addAction(0, "Watch ${ch.name}".take(30), watchIntent(i, base + i + 1))
        }
        try {
            NotificationManagerCompat.from(ctx).notify(base, b.build())
        } catch (e: SecurityException) {
            // notifications turned off
        }
    }
}

class AlertReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val key = intent.getStringExtra("key") ?: return
        val prefs = Repo.prefs
        val m = (prefs.alertMatches.value + prefs.eventAlerts.value).firstOrNull { it.key == key } ?: return
        if (m.topicId != EVENT_TOPIC && prefs.topics.value.none { it.id == m.topicId && it.enabled }) return
        if (prefs.wasNotified(key)) return
        prefs.markNotified(key)
        AlertAlarms.notify(ctx, m)
    }
}

/** Alarms are wiped on reboot and app updates: put them back and refresh the guide. */
class AlertBootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        AlertAlarms.schedule(ctx, Repo.prefs.alertMatches.value + Repo.prefs.eventAlerts.value)
        if (Repo.prefs.topics.value.any { it.enabled }) Alerts.scanNow(ctx)
        Recordings.resume(ctx)
    }
}
