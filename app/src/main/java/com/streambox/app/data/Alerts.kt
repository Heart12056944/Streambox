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
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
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

fun Topic.matches(title: String): Boolean {
    val t = title.lowercase()
    return query.split('|').any { alt ->
        val words = alt.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        words.isNotEmpty() && words.all { t.contains(it) }
    }
}

/** Ready-made topics for the Add topic dialog. */
object TopicPresets {
    val events = listOf(
        "NHL games" to "NHL Hockey",
        "IIHF World Juniors" to "World Junior",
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
    )

    private val nhl = listOf(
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
    )

    /** Full name, or "NHL"/"Hockey" plus the nickname, so "Jets" doesn't catch NFL games. */
    val nhlTeams: List<Pair<String, String>> = nhl.map { (city, nick) ->
        val full = "$city $nick"
        val cityAscii = city.replace("é", "e")
        full to "$full|$cityAscii $nick|NHL $nick|Hockey $nick"
    }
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

    fun scanNow(ctx: Context) {
        val req = OneTimeWorkRequestBuilder<EpgScanWorker>().setConstraints(constraints()).build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(NOW, ExistingWorkPolicy.REPLACE, req)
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
        AlertScanner.scan(applicationContext)
        return Result.success()
    }
}

// ---------- Finding matches ----------

object AlertScanner {
    private const val HORIZON_HOURS = 36

    suspend fun scan(ctx: Context) {
        val prefs = Repo.prefs
        val topics = prefs.topics.value.filter { it.enabled }
        if (topics.isEmpty()) {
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

            try {
                var programmes = 0
                readXmltv(client.xmltvUrl()) { channel, title, start, end ->
                    programmes++
                    val topic = topics.firstOrNull { it.matches(title) } ?: return@readXmltv
                    add(topic, title, start, end, byEpg[channel.lowercase()] ?: emptyList())
                }
                if (programmes == 0) throw IOException("the full guide was empty")
                anyOk = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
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

        val matches = found.values.sortedBy { it.start }
        prefs.setAlertMatches(matches)
        prefs.setScanStatus(
            ScanStatus(
                at = System.currentTimeMillis(),
                ok = anyOk,
                message = notes.joinToString("\n").ifBlank { null },
            )
        )
        AlertAlarms.schedule(ctx, matches)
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

    private val xmltvFormat = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")

    /** "20261225180000 +0000" → epoch seconds (no offset = UTC). */
    private fun parseXmltvTime(s: String?): Long {
        if (s.isNullOrBlank() || s.length < 14) return 0
        return try {
            val local = LocalDateTime.parse(s.substring(0, 14), xmltvFormat)
            val off = s.substring(14).trim()
            val offset = if (off.isEmpty()) ZoneOffset.UTC else ZoneOffset.of(off)
            local.toEpochSecond(offset)
        } catch (e: Exception) {
            0
        }
    }
}

// ---------- Alarms & notifications ----------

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

    fun notify(ctx: Context, m: AlertMatch) {
        if (!Alerts.canNotify(ctx)) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("alerts", "Watch alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Shows and games starting soon"
            }
        )
        val mins = ((m.start - nowSec()) / 60).coerceAtLeast(0)
        val whenText = if (mins <= 0) "Starting now" else "Starts in $mins min (${fmtTime(m.start)})"
        val names = m.channels.map { it.name }
        val onText = "On " + names.take(4).joinToString(", ") + if (names.size > 4) " +${names.size - 4} more" else ""
        val ids = ArrayList(m.channels.map { it.streamId })

        fun watchIntent(first: Int, code: Int): PendingIntent = PendingIntent.getActivity(
            ctx, code,
            Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(MainActivity.EXTRA_PID, m.pid)
                .putStringArrayListExtra(MainActivity.EXTRA_STREAMS, ids)
                .putExtra(MainActivity.EXTRA_INDEX, first),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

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
        val m = prefs.alertMatches.value.firstOrNull { it.key == key } ?: return
        if (prefs.topics.value.none { it.id == m.topicId && it.enabled }) return
        if (prefs.wasNotified(key)) return
        prefs.markNotified(key)
        AlertAlarms.notify(ctx, m)
    }
}

/** Alarms are wiped on reboot and app updates: put them back and refresh the guide. */
class AlertBootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        AlertAlarms.schedule(ctx, Repo.prefs.alertMatches.value)
        if (Repo.prefs.topics.value.any { it.enabled }) Alerts.scanNow(ctx)
    }
}
