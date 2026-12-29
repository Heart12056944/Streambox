package com.streambox.app.player

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.streambox.app.data.Foreground
import com.streambox.app.data.LinkHello
import com.streambox.app.data.LinkStatus
import com.streambox.app.data.LinkedTv
import com.streambox.app.data.MultiAsk
import com.streambox.app.data.PlayAsk
import com.streambox.app.data.Repo
import com.streambox.app.data.TvLink
import com.streambox.app.data.deviceName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** A TV on this Wi-Fi with Streambox open on it. */
data class FoundTv(val id: String, val name: String, val host: String, val port: Int)

/** The TV answered, but said no. */
class TvRefused(val code: Int, message: String) : IOException(message)

/**
 * The phone's side of playing on a TV that has Streambox open: finds it, pairs with it once, then
 * sends it what to play and keeps up with what it's doing. [CastManager] puts it alongside Chromecast.
 */
object TvRemote {
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val http by lazy {
        Repo.http.newBuilder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).retryOnConnectionFailure(true).build()
    }

    var found by mutableStateOf(emptyList<FoundTv>())
        private set
    /** The TV waiting for its code to be typed in here. */
    var pairing by mutableStateOf<FoundTv?>(null)
        private set
    /** The TV being controlled. */
    var tv by mutableStateOf<LinkedTv?>(null)
        private set
    var status by mutableStateOf(LinkStatus())
        private set
    private var statusAt = 0L

    interface Events {
        fun connected(name: String)
        fun lost()
        fun update(s: LinkStatus)
        fun problem(message: String)
    }
    lateinit var events: Events

    // ---------- Finding TVs ----------

    private var discovery: NsdManager.DiscoveryListener? = null
    private var checking: Job? = null
    private val toResolve = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    fun startLooking(ctx: Context) {
        if (discovery != null) return
        found = emptyList()
        // TVs this phone knows are tried at their last address too: some routers block discovery.
        checking = scope.launch {
            while (true) {
                Repo.prefs.linkedTvs.forEach { t -> launch { runCatching { hello(t.host, t.port) } } }
                delay(5_000)
            }
        }
        val nsd = ctx.applicationContext.getSystemService(NsdManager::class.java) ?: return
        val l = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(i: NsdServiceInfo) { scope.launch { toResolve += i; resolveNext(nsd) } }
            override fun onServiceLost(i: NsdServiceInfo) {}
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) {}
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
        }
        discovery = l
        runCatching { nsd.discoverServices(TvLink.SERVICE, NsdManager.PROTOCOL_DNS_SD, l) }
    }

    fun stopLooking(ctx: Context) {
        checking?.cancel()
        checking = null
        toResolve.clear()
        discovery?.let { l -> runCatching { ctx.applicationContext.getSystemService(NsdManager::class.java).stopServiceDiscovery(l) } }
        discovery = null
        pairing = null
    }

    /** Android can only look up one address at a time. */
    @Suppress("DEPRECATION")
    private fun resolveNext(nsd: NsdManager) {
        if (resolving) return
        val next = toResolve.removeFirstOrNull() ?: return
        resolving = true
        fun done() { scope.launch { resolving = false; resolveNext(nsd) } }
        runCatching {
            nsd.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, e: Int) = done()
                override fun onServiceResolved(i: NsdServiceInfo) {
                    val host = i.host?.hostAddress
                    if (host != null && ':' !in host) scope.launch { runCatching { hello(host, i.port) } }
                    done()
                }
            })
        }.onFailure { done() }
    }

    /** Asks who's there, and lists the TV if one answers. */
    private suspend fun hello(host: String, port: Int): FoundTv {
        val h = json.decodeFromString<LinkHello>(call(host, port, null, "/hello"))
        if (h.app != "streambox-tv") throw IOException("That isn't a TV with Streambox")
        val t = FoundTv(h.id, h.name, host, port)
        found = (found.filter { it.id != t.id } + t).sortedBy { it.name.lowercase() }
        return t
    }

    /** For routers that block discovery: the address shown in Settings on the TV. */
    suspend fun findAt(address: String): FoundTv {
        val a = address.trim().removePrefix("http://").trimEnd('/')
        return try {
            hello(a.substringBefore(':'), a.substringAfter(':', "").toIntOrNull() ?: TvLink.PORT)
        } catch (e: TvRefused) { throw e } catch (e: Exception) {
            throw IOException("No answer from that address. Check that Streambox is open on the TV and both are on the same Wi-Fi.")
        }
    }

    // ---------- Connecting ----------

    suspend fun connect(t: FoundTv) {
        val known = Repo.prefs.linkedTvs.firstOrNull { it.id == t.id }?.copy(name = t.name, host = t.host, port = t.port)
        if (known != null) {
            try {
                val s = json.decodeFromString<LinkStatus>(call(t.host, t.port, known.token, "/status"))
                Repo.prefs.saveTv(known)
                attach(known, s)
                return
            } catch (e: TvRefused) {
                if (e.code != 401) throw e
                Repo.prefs.forgetTv(t.id) // the TV has forgotten this phone
            }
        }
        call(t.host, t.port, null, "/pair", body = "{}")
        pairing = t
    }

    suspend fun finishPairing(code: String) {
        val t = pairing ?: return
        try {
            val l = json.decodeFromString<LinkedTv>(call(t.host, t.port, null, "/pair?code=${code.trim()}", body = "{}")).copy(host = t.host, port = t.port)
            Repo.prefs.saveTv(l)
            attach(l, json.decodeFromString(call(t.host, t.port, l.token, "/status")))
        } catch (e: TvRefused) {
            if (e.code == 410 || "Too many" in e.message.orEmpty()) pairing = null
            throw e
        }
    }

    fun cancelPairing() { pairing = null }

    private var polling: Job? = null
    /** The request the TV hasn't caught up with yet; its answers before that are about something older. */
    private var waitingFor = 0L
    private var waitUntil = 0L

    private fun attach(t: LinkedTv, s: LinkStatus) {
        pairing = null
        tv = t
        waitingFor = 0
        take(s)
        events.connected(t.name)
        polling?.cancel()
        polling = scope.launch {
            var misses = 0
            while (true) {
                delay(1_000)
                Foreground.visible.first { it } // nothing to keep up to date while the app is in the background
                try {
                    val r = json.decodeFromString<LinkStatus>(call(t.host, t.port, t.token, "/status"))
                    misses = 0
                    if (waitingFor == 0L || r.stamp == waitingFor || SystemClock.elapsedRealtime() > waitUntil) { waitingFor = 0; take(r); events.update(r) }
                } catch (e: IOException) {
                    if (++misses >= 4 || (e as? TvRefused)?.code == 401) { drop(); events.lost(); return@launch }
                }
            }
        }
    }

    private fun take(s: LinkStatus) { status = s; statusAt = SystemClock.elapsedRealtime() }

    /** Lets go of the TV without changing what it's playing. */
    fun drop() {
        polling?.cancel()
        polling = null
        tv = null
        status = LinkStatus()
    }

    // ---------- Control ----------

    val positionMs: Long get() = status.pos + if (status.playing) SystemClock.elapsedRealtime() - statusAt else 0

    /** Up to 200 items around the chosen one: enough to change channel from the TV's own remote. */
    fun play(pid: String, items: List<PlayItem>, index: Int, startMs: Long) {
        val t = tv ?: return
        val from = (index - 100).coerceAtLeast(0)
        val part = items.subList(from, (from + 200).coerceAtMost(items.size))
        val p = Repo.profile(pid)
        val ask = PlayAsk(System.currentTimeMillis(), pid, p?.base.orEmpty(), p?.username.orEmpty(), part, index - from, startMs)
        waitingFor = ask.stamp
        waitUntil = SystemClock.elapsedRealtime() + 8_000
        take(LinkStatus(ask.stamp, items[index], buffering = true, pos = startMs))
        scope.launch {
            try {
                call(t.host, t.port, t.token, "/play", json.encodeToString(ask))
            } catch (e: IOException) {
                if (waitingFor == ask.stamp) { take(LinkStatus()); events.problem(if (e is TvRefused) e.message!! else "Couldn't reach ${t.name}. Check that Streambox is still open on it.") }
            }
        }
    }

    suspend fun multi(pid: String, setup: MultiSetup) {
        val t = tv ?: return
        val p = Repo.profile(pid)
        call(t.host, t.port, t.token, "/multi", json.encodeToString(MultiAsk(pid, p?.base.orEmpty(), p?.username.orEmpty(), setup)))
    }

    fun toggle() { take(status.copy(playing = !status.playing, pos = positionMs)); tell("toggle") }
    fun seek(ms: Long) { take(status.copy(pos = ms)); tell("seek", ms) }
    fun volume(up: Boolean) = tell("volume", if (up) 1 else -1)
    fun stop() {
        waitingFor = 0 // whatever was asked for before this no longer matters
        take(LinkStatus())
        tell("stop")
    }

    private fun tell(what: String, value: Long = 0) {
        val t = tv ?: return
        scope.launch { runCatching { call(t.host, t.port, t.token, "/do?do=$what&v=$value", "") } }
    }

    private suspend fun call(host: String, port: Int, token: String?, path: String, body: String? = null): String = withContext(Dispatchers.IO) {
        val url = try { okhttp3.HttpUrl.Builder().scheme("http").host(host).port(port).build().resolve(path)!! } catch (e: RuntimeException) { throw IOException("That isn't an address") }
        val rq = Request.Builder().url(url).header("X-Streambox", "1").header("X-Phone-Id", Repo.prefs.tvId).header("X-Phone", deviceName(Repo.app).filter { it in ' '..'~' }.ifBlank { "Phone" })
        if (token != null) rq.header("X-Token", token)
        if (body != null) rq.post(body.toRequestBody("application/json".toMediaType()))
        http.newCall(rq.build()).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw TvRefused(r.code, text.take(200).ifBlank { "The TV said no (${r.code})" })
            text
        }
    }
}
