package com.streambox.app.player

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.CastStatusCodes
import com.google.android.gms.cast.HlsSegmentFormat
import com.google.android.gms.cast.HlsVideoSegmentFormat
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.framework.media.CastMediaOptions
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.images.WebImage
import com.streambox.app.data.Watching
import com.streambox.app.data.LinkStatus
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

private val RECEIVER = CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID

/** Tells the Cast library to use Google's standard video player on the TV. Named in the manifest. */
class CastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions =
        CastOptions.Builder()
            .setReceiverApplicationId(RECEIVER)
            .setCastMediaOptions(
                CastMediaOptions.Builder().setNotificationOptions(null).setMediaSessionEnabled(false).build()
            )
            .build()

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}

/**
 * Finds TVs, connects, and sends them a stream link. The TV then fetches the stream itself from the
 * provider; the phone is only the remote. Everything here runs on the main thread.
 */
object CastManager {
    interface Listener {
        fun onCastConnected()
        fun onCastDisconnected(positionMs: Long)
        fun onCastStatus()
        fun onCastFinished()
        fun onCastError(message: String)
        /** The TV is showing something else now, chosen with its own remote or by moving to the next episode. */
        fun onCastItem(item: PlayItem) {}
        /** Stopped controlling the TV without stopping what's on it, or lost touch with it. */
        fun onCastLeft(problem: String?) {}
    }

    /** [tv] is set for a TV with Streambox on it, and null for a Chromecast. */
    class Target(val id: String, val name: String, val tv: FoundTv? = null)

    /** Chromecast needs Google Play services. */
    private var castAvailable = false
    var available by mutableStateOf(false)
        private set
    private var castTargets by mutableStateOf(emptyList<Target>())
    val targets: List<Target> get() = TvRemote.found.map { Target("streambox:${it.id}", it.name, it) } + castTargets
    /** Controlling Streambox on a TV, rather than a Chromecast. */
    val onStreamboxTv: Boolean get() = TvRemote.tv != null
    var connectedName by mutableStateOf<String?>(null)
        private set
    var connecting by mutableStateOf<String?>(null)
        private set
    var problem by mutableStateOf<String?>(null)
        private set
    /** Title of what was last sent to the TV, for the bar on the other screens. */
    var title by mutableStateOf<String?>(null)
        private set
    /** Which item that was, so reopening the player doesn't restart it. */
    var loadedKey: String? = null
        private set

    var listener: Listener? = null

    private var started = false
    private var cast: CastContext? = null
    private var client: RemoteMediaClient? = null
    private var lastPosition = 0L
    private var sawPlaying = false
    private var loadNo = 0

    fun init(context: Context) {
        if (started || com.streambox.app.Tv.on) return // already on the TV
        started = true
        val app = context.applicationContext
        TvRemote.events = tvEvents
        available = true
        runCatching {
            CastContext.getSharedInstance(app, Executors.newSingleThreadExecutor())
                .addOnSuccessListener { cc ->
                    cast = cc
                    castAvailable = true
                    cc.sessionManager.addSessionManagerListener(sessions, CastSession::class.java)
                    cc.sessionManager.currentCastSession?.takeIf { it.isConnected }?.let { attach(it) }
                }
        }
    }

    // ---------- Finding TVs ----------

    private val selector = MediaRouteSelector.Builder()
        .addControlCategory(CastMediaControlIntent.categoryForCast(RECEIVER)).build()

    private val finder = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh(router)
        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh(router)
        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh(router)
    }

    private fun usable(r: MediaRouter.RouteInfo) = r.isEnabled && !r.isDefault && !r.isBluetooth && r.matchesSelector(selector)

    private fun refresh(router: MediaRouter) {
        castTargets = router.routes.filter { usable(it) }.map { Target(it.id, it.name) }.sortedBy { it.name.lowercase() }
    }

    private val scope = MainScope()

    fun startLooking(context: Context) {
        if (!available) return
        problem = null
        TvRemote.startLooking(context)
        if (!castAvailable) return
        val router = MediaRouter.getInstance(context.applicationContext)
        router.addCallback(selector, finder, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
        refresh(router)
    }

    fun stopLooking(context: Context) {
        TvRemote.stopLooking(context)
        if (castAvailable) MediaRouter.getInstance(context.applicationContext).removeCallback(finder)
    }

    fun connect(context: Context, t: Target) {
        problem = null
        if (t.tv != null) { linking(t.name) { TvRemote.connect(t.tv) }; return }
        val route = MediaRouter.getInstance(context.applicationContext).routes.firstOrNull { it.id == t.id }
        if (route == null) { problem = "${t.name} isn't available any more"; return }
        connecting = t.name
        route.select()
    }

    fun sendCode(code: String) = linking(TvRemote.pairing?.name ?: "your TV") { TvRemote.finishPairing(code) }

    private fun linking(name: String, work: suspend () -> Unit) {
        problem = null
        connecting = name
        scope.launch {
            try { work() } catch (e: java.io.IOException) {
                problem = if (e is TvRefused) e.message else "Couldn't connect to $name. Check that Streambox is open on it."
            } finally { connecting = null }
        }
    }

    private val tvEvents = object : TvRemote.Events {
        override fun connected(name: String) {
            connecting = null
            connectedName = name
            loadedKey = null
            // Something may already be on there: show that, rather than replacing it.
            title = TvRemote.status.item?.name
            updateWatching()
            listener?.onCastConnected()
        }
        override fun lost() = left("Lost touch with ${connectedName ?: "your TV"}. If Streambox is still open there, connect again.")
        override fun problem(message: String) { listener?.onCastError(message) }
        override fun update(s: LinkStatus) {
            title = s.item?.name
            if (s.item != null) { listener?.onCastItem(s.item); if (s.pos > 0) lastPosition = s.pos }
            if (s.error != null) listener?.onCastError(s.error) else listener?.onCastStatus()
        }
    }

    /** Stops controlling the TV and leaves it playing. */
    fun leave() { TvRemote.drop(); left(null) }

    private fun left(why: String?) {
        if (connectedName == null) return
        connectedName = null
        title = null
        loadedKey = null
        updateWatching()
        listener?.onCastLeft(why)
    }

    fun disconnect() {
        connecting = null
        if (onStreamboxTv) {
            rememberPosition()
            TvRemote.stop()
            scope.launch { delay(300); TvRemote.drop(); detach() } // time for the TV to let go of the stream
            return
        }
        cast?.sessionManager?.endCurrentSession(true)
    }

    private fun attach(s: CastSession) {
        connecting = null
        client?.unregisterCallback(status)
        client = s.remoteMediaClient?.also { it.registerCallback(status) }
        connectedName = s.castDevice?.friendlyName ?: "your TV"
        updateWatching()
        listener?.onCastConnected()
    }

    private fun detach() {
        connecting = null
        if (connectedName == null) return
        client?.unregisterCallback(status)
        client = null
        connectedName = null
        title = null
        loadedKey = null
        updateWatching()
        listener?.onCastDisconnected(lastPosition)
    }

    private fun updateWatching() { Watching.casting = connectedName != null && loadedKey != null }

    /** Streambox on a TV gets the whole list, so channel up and next episode work there too. */
    fun loadOnTv(key: String, pid: String, items: List<PlayItem>, index: Int, positionMs: Long) {
        loadedKey = key
        title = items[index].name
        lastPosition = positionMs
        updateWatching()
        TvRemote.play(pid, items, index, positionMs)
    }

    fun nowOn(key: String) { loadedKey = key; updateWatching() }

    private val sessions = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(s: CastSession) {}
        override fun onSessionStarted(s: CastSession, id: String) = attach(s)
        override fun onSessionStartFailed(s: CastSession, error: Int) {
            problem = "Couldn't connect to ${connecting ?: "that TV"}. Check that it's on, then try again."
            connecting = null
        }
        override fun onSessionEnding(s: CastSession) { rememberPosition() }
        override fun onSessionEnded(s: CastSession, error: Int) = detach()
        override fun onSessionResuming(s: CastSession, id: String) {}
        override fun onSessionResumed(s: CastSession, wasSuspended: Boolean) = attach(s)
        override fun onSessionResumeFailed(s: CastSession, error: Int) = detach()
        override fun onSessionSuspended(s: CastSession, reason: Int) {}
    }

    // ---------- Playing ----------

    private val status = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            val c = client ?: return
            when (c.playerState) {
                MediaStatus.PLAYER_STATE_PLAYING -> { sawPlaying = true; rememberPosition() }
                MediaStatus.PLAYER_STATE_IDLE -> if (sawPlaying) when (c.idleReason) {
                    MediaStatus.IDLE_REASON_FINISHED -> { sawPlaying = false; listener?.onCastFinished(); return }
                    MediaStatus.IDLE_REASON_ERROR -> { sawPlaying = false; listener?.onCastError(CANT_PLAY); return }
                }
            }
            listener?.onCastStatus()
        }
    }

    private const val CANT_PLAY =
        "Your TV couldn't play this. Either it doesn't support the format, or your provider doesn't allow TVs to open the stream directly."

    fun load(key: String, url: String, name: String, subtitle: String?, image: String?, live: Boolean, positionMs: Long) {
        val c = client ?: return
        val type = castType(url)
        val meta = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            putString(MediaMetadata.KEY_TITLE, name)
            subtitle?.let { putString(MediaMetadata.KEY_SUBTITLE, it) }
            if (!image.isNullOrBlank()) addImage(WebImage(Uri.parse(image)))
        }
        val info = MediaInfo.Builder(url)
            .setContentUrl(url)
            .setContentType(type)
            .setStreamType(if (live) MediaInfo.STREAM_TYPE_LIVE else MediaInfo.STREAM_TYPE_BUFFERED)
            .setMetadata(meta)
            .apply {
                if (type == HLS) {
                    setHlsSegmentFormat(HlsSegmentFormat.TS)
                    setHlsVideoSegmentFormat(HlsVideoSegmentFormat.MPEG2_TS)
                }
            }
            .build()
        val req = MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true)
            .apply { if (!live && positionMs > 0) setCurrentTime(positionMs) }
            .build()
        loadedKey = key
        title = name
        lastPosition = positionMs
        sawPlaying = false
        updateWatching()
        val no = ++loadNo
        c.load(req).setResultCallback { r ->
            val code = r.status.statusCode
            val superseded = no != loadNo || code == CastStatusCodes.REPLACED || code == CastStatusCodes.CANCELED
            if (!r.status.isSuccess && !superseded) listener?.onCastError(CANT_PLAY)
        }
    }

    val playing: Boolean get() = if (onStreamboxTv) TvRemote.status.playing else client?.playerState == MediaStatus.PLAYER_STATE_PLAYING
    val buffering: Boolean get() = if (onStreamboxTv) TvRemote.status.buffering else client?.playerState.let {
        it == MediaStatus.PLAYER_STATE_BUFFERING || it == MediaStatus.PLAYER_STATE_LOADING
    }
    /** True once the TV has something loaded (playing, paused or buffering). */
    val active: Boolean get() = if (onStreamboxTv) TvRemote.status.item != null else client?.playerState.let { it != null && it != MediaStatus.PLAYER_STATE_IDLE && it != MediaStatus.PLAYER_STATE_UNKNOWN }
    val positionMs: Long get() = if (onStreamboxTv) TvRemote.positionMs else client?.approximateStreamPosition ?: 0L
    val durationMs: Long get() = if (onStreamboxTv) TvRemote.status.dur else client?.streamDuration?.coerceAtLeast(0) ?: 0L

    private fun rememberPosition() { positionMs.takeIf { it > 0 }?.let { lastPosition = it } }

    fun toggle() { if (onStreamboxTv) TvRemote.toggle() else client?.togglePlayback() }
    fun seek(ms: Long) {
        if (onStreamboxTv) TvRemote.seek(ms) else client?.seek(MediaSeekOptions.Builder().setPosition(ms.coerceAtLeast(0)).build())
        lastPosition = ms
    }

    fun volume(step: Double): Boolean = runCatching {
        if (onStreamboxTv) { TvRemote.volume(step > 0); return true }
        val s = cast?.sessionManager?.currentCastSession ?: return false
        s.volume = (s.volume + step).coerceIn(0.0, 1.0)
        true
    }.getOrDefault(false)
}

private const val HLS = "application/x-mpegURL"

/** Content type the TV is told to expect, from the link's file ending. */
fun castType(url: String): String = when (url.substringBefore('?').substringAfterLast('.', "").lowercase()) {
    "m3u8" -> HLS
    "ts" -> "video/mp2t"
    "mkv" -> "video/x-matroska"
    "webm" -> "video/webm"
    "avi" -> "video/x-msvideo"
    else -> "video/mp4"
}

/** TVs need HLS for live channels and catch-up; the phone may be using raw .ts for the same stream. */
fun castUrl(kind: String, url: String): String =
    if ((kind == "live" || kind == "replay") && url.endsWith(".ts")) url.removeSuffix(".ts") + ".m3u8" else url
