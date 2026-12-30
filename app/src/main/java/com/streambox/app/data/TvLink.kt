package com.streambox.app.data

import android.app.Activity
import android.app.Application
import android.content.Context
import android.media.AudioManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import com.streambox.app.Tv
import com.streambox.app.player.MultiActivity
import com.streambox.app.player.MultiSetup
import com.streambox.app.player.PlayItem
import com.streambox.app.player.PlayQueue
import com.streambox.app.player.PlayerController
import com.streambox.app.player.play
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Whether any of the app's screens is showing, and which. */
object Foreground : Application.ActivityLifecycleCallbacks {
    val visible = MutableStateFlow(false)
    private val started = LinkedHashSet<Activity>()
    /** The screen on top, for starting playback from outside it. */
    val top: Activity? get() = started.lastOrNull()

    override fun onActivityStarted(a: Activity) { started -= a; started += a; visible.value = true; com.streambox.app.player.Mini.wake() }
    override fun onActivityResumed(a: Activity) { started -= a; started += a }
    override fun onActivityStopped(a: Activity) { started -= a; visible.value = started.isNotEmpty(); if (started.isEmpty() && !a.isChangingConfigurations) com.streambox.app.player.Mini.sleep() }
    override fun onActivityCreated(a: Activity, b: Bundle?) {}
    override fun onActivityPaused(a: Activity) {}
    override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
    override fun onActivityDestroyed(a: Activity) {}
}

/** The name you gave this phone or TV, or its model. */
fun deviceName(ctx: Context): String =
    runCatching { Settings.Global.getString(ctx.contentResolver, "device_name") }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.take(40)
        ?: if (Tv.on) Tv.name else Build.MODEL

// ---------- What a phone and a TV say to each other ----------

/** On the phone: a TV it may control. */
@Serializable
data class LinkedTv(val id: String, val name: String, val token: String, val host: String, val port: Int)

@Serializable
data class LinkHello(val app: String = "streambox-tv", val id: String, val name: String)

@Serializable
data class PlayAsk(val stamp: Long, val pid: String, val server: String, val user: String, val items: List<PlayItem>, val index: Int, val startMs: Long? = null)

@Serializable
data class MultiAsk(val pid: String, val server: String, val user: String, val setup: MultiSetup)

@Serializable
data class LinkStatus(
    val stamp: Long = 0, val item: PlayItem? = null, val playing: Boolean = false, val buffering: Boolean = false,
    val pos: Long = 0, val dur: Long = 0, val error: String? = null,
)

/**
 * The TV's side: while Streambox is open there, phones that have been paired can choose what plays.
 * Pairing takes a code shown on the TV, once per phone.
 */
object TvLink {
    const val PORT = 47815
    const val SERVICE = "_streambox._tcp."
    private val json = Json { ignoreUnknownKeys = true }

    class Asking(val phone: String, val phoneId: String, val code: String, val until: Long) { var wrong = 0 }

    /** Set while a phone is waiting for you to type in the code from the TV. */
    val asking = MutableStateFlow<Asking?>(null)

    private var http: MiniHttp? = null
    private var announced: NsdManager.RegistrationListener? = null

    fun init(app: Application) {
        app.registerActivityLifecycleCallbacks(Foreground)
        if (!Tv.on) return
        // Only while the app is on screen: Android doesn't let it start playing from the background anyway.
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks by Foreground {
            override fun onActivityStarted(a: Activity) { start(app) }
            override fun onActivityStopped(a: Activity) { if (Foreground.top == null) stop(app) }
            override fun onActivityResumed(a: Activity) {}
        })
    }

    @Synchronized
    private fun start(ctx: Context) {
        if (http != null) return
        val h = MiniHttp(PORT) { answer(it) }
        val port = h.port ?: return
        h.start()
        http = h
        val info = NsdServiceInfo().apply {
            serviceName = "Streambox on ${deviceName(ctx)}"
            serviceType = SERVICE
            setPort(port)
            setAttribute("id", Repo.prefs.tvId)
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) {}
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
        }
        runCatching { ctx.getSystemService(NsdManager::class.java).registerService(info, NsdManager.PROTOCOL_DNS_SD, l); announced = l }
    }

    @Synchronized
    private fun stop(ctx: Context) {
        http?.stop()
        http = null
        asking.value = null
        announced?.let { l -> runCatching { ctx.getSystemService(NsdManager::class.java).unregisterService(l) } }
        announced = null
    }

    val port: Int get() = http?.port ?: PORT

    /** Lets a phone in without the code, because it has just set this TV up. */
    fun inviteJson(phone: String, phoneId: String, host: String): String {
        val token = randomText(24)
        Repo.prefs.addPhone(token, phone.take(40), phoneId.take(60))
        return json.encodeToString(LinkedTv(Repo.prefs.tvId, deviceName(Repo.app), token, host, port))
    }

    private fun answer(ask: HttpAsk): HttpReply = try {
        // Web pages can't add this header without asking first, so they can't poke at the TV.
        if (ask.headers["x-streambox"] == null) HttpReply(403, "Use the Streambox app")
        else when (ask.path) {
            "/hello" -> HttpReply(200, json.encodeToString(LinkHello(id = Repo.prefs.tvId, name = deviceName(Repo.app))))
            "/pair" -> pair(ask)
            else -> {
                val token = ask.headers["x-token"].orEmpty()
                if (token.isEmpty() || token !in Repo.prefs.linkedPhones) HttpReply(401, "Pair first")
                else runBlocking(Dispatchers.Main) { control(ask) }
            }
        }
    } catch (e: Exception) {
        HttpReply(400, e.message ?: "Something went wrong")
    }

    @Synchronized
    private fun pair(ask: HttpAsk): HttpReply {
        val now = System.currentTimeMillis()
        val open = asking.value?.takeIf { it.until > now }
        val phone = ask.headers["x-phone"]?.take(40) ?: "A phone"
        val phoneId = ask.headers["x-phone-id"].orEmpty()
        val code = ask.query["code"]
        if (code == null) {
            asking.value = open?.takeIf { it.phone == phone && it.phoneId == phoneId } ?: Asking(phone, phoneId, randomText(4, "0123456789"), now + 180_000)
            return HttpReply(200, "OK")
        }
        if (open == null) return HttpReply(410, "That code has expired. Try again for a new one.")
        if (open.phoneId != phoneId) return HttpReply(410, "Another phone is pairing now. Try again for a new code.")
        if (code != open.code) {
            if (++open.wrong >= 5) asking.value = null // no guessing your way in
            return HttpReply(403, if (open.wrong >= 5) "Too many wrong codes. Try again for a new one." else "That isn't the code on the TV.")
        }
        asking.value = null
        return HttpReply(200, inviteJson(phone, phoneId, ""))
    }

    /** The profile here with the same login, so favourites and Continue watching work on the TV too. */
    private fun localPid(pid: String, server: String, user: String): String = Repo.prefs.profiles.value.let { all ->
        fun same(p: Profile) = p.base == normalizeServer(server) && p.username == user
        (all.firstOrNull { it.id == pid && same(it) } ?: all.firstOrNull { same(it) })?.id.orEmpty()
    }

    private fun control(ask: HttpAsk): HttpReply {
        val c = PlayerController.active
        when (ask.path) {
            "/status" -> {}
            "/play" -> {
                val p = json.decodeFromString<PlayAsk>(ask.body)
                val items = p.items.filter { it.kind != "local" && (it.url.startsWith("http://") || it.url.startsWith("https://")) }
                if (items.size != p.items.size || items.isEmpty()) return HttpReply(400, "Nothing to play")
                val top = Foreground.top ?: return HttpReply(409, "Open Streambox on your TV first.")
                PlayQueue.startMs = p.startMs ?: 0
                PlayQueue.stamp = p.stamp
                top.play(localPid(p.pid, p.server, p.user), items, p.index)
                if (top is MultiActivity) top.finish()
                return HttpReply(200, json.encodeToString(LinkStatus(stamp = p.stamp, item = items[p.index.coerceIn(0, items.lastIndex)], buffering = true)))
            }
            "/multi" -> {
                val m = json.decodeFromString<MultiAsk>(ask.body)
                val pid = localPid(m.pid, m.server, m.user)
                if (pid.isEmpty()) return HttpReply(400, "Your TV needs the same IPTV profile for multiscreen. Use \"Set up from your phone\" in its settings.")
                val top = Foreground.top ?: return HttpReply(409, "Open Streambox on your TV first.")
                MultiActivity.open(top, pid, m.setup)
                if (top is com.streambox.app.player.PlayerActivity || top is MultiActivity) top.finish() // let go of its streams
                return HttpReply(200, "{}")
            }
            "/do" -> {
                val value = ask.query["v"]?.toLongOrNull() ?: 0
                if (ask.query["do"] == "volume") volume(value.toInt())
                else if (c == null) return HttpReply(409, "Nothing is playing on the TV")
                else when (ask.query["do"]) {
                    "toggle" -> { c.togglePlay(); c.show() }
                    "seek" -> { c.seekTo(value); c.show() }
                    "stop" -> (Foreground.top as? com.streambox.app.player.PlayerActivity)?.finish() ?: com.streambox.app.player.Mini.stop()
                    else -> return HttpReply(400, "Unknown command")
                }
            }
            else -> return HttpReply(404, "Not found")
        }
        return HttpReply(200, json.encodeToString(statusOf(PlayerController.active)))
    }

    private fun statusOf(c: PlayerController?): LinkStatus {
        val item = c?.current ?: return LinkStatus()
        return LinkStatus(c.stamp, item, c.isPlaying, c.buffering, c.position(), c.duration(), c.error)
    }

    private fun volume(step: Int) {
        val am = Repo.app.getSystemService(AudioManager::class.java)
        if (am.isVolumeFixed) { // some TVs only take volume from their own remote, so change the picture's own sound
            PlayerController.active?.player?.let { it.volume = (it.volume + if (step > 0) 0.1f else -0.1f).coerceIn(0f, 1f) }
            return
        }
        val dir = if (step > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
    }
}
