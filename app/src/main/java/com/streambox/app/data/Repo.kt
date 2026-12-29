package com.streambox.app.data

import android.app.Application
import okhttp3.OkHttpClient
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/** Tiny service locator: one OkHttp client, the prefs, and one API client per profile. */
object Repo {
    lateinit var app: Application
        private set
    lateinit var prefs: Prefs
        private set

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val clients = HashMap<String, XtreamClient>()

    fun init(app: Application) {
        this.app = app
        prefs = Prefs(app)
    }

    /** After restoring a backup: read everything again from storage. */
    fun reload() {
        prefs = Prefs(app)
        clearCaches()
    }

    fun profile(id: String): Profile? = prefs.profile(id)

    fun client(p: Profile): XtreamClient = synchronized(clients) {
        clients.getOrPut(p.cacheKey) { XtreamClient(p, http) }
    }

    fun client(pid: String): XtreamClient? = profile(pid)?.let { client(it) }

    /** Drops cached channel/movie/series lists so they are fetched again. */
    fun clearCaches() = synchronized(clients) { clients.clear() }
}

fun fmtTime(epochSec: Long): String {
    val pattern = if (Repo.prefs.use24h) "HH:mm" else "h:mm a"
    return DateTimeFormatter.ofPattern(pattern).withZone(ZoneId.systemDefault())
        .format(Instant.ofEpochSecond(epochSec))
}

/** Time plus this phone's time-zone abbreviation, e.g. "19:00 CET" or "7:00 PM PST". */
fun fmtTimeZone(epochSec: Long): String {
    val pattern = if (Repo.prefs.use24h) "HH:mm z" else "h:mm a z"
    return DateTimeFormatter.ofPattern(pattern).withZone(ZoneId.systemDefault())
        .format(Instant.ofEpochSecond(epochSec))
}

fun fmtDate(epochSec: Long, pattern: String = "MMM d, yyyy"): String =
    DateTimeFormatter.ofPattern(pattern).withZone(ZoneId.systemDefault())
        .format(Instant.ofEpochSecond(epochSec))
