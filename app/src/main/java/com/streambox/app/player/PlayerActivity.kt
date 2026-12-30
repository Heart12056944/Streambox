package com.streambox.app.player

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.PictureInPictureModeChangedInfo
import androidx.core.util.Consumer
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.streambox.app.Tv
import com.streambox.app.data.Preset
import com.streambox.app.data.Repo
import com.streambox.app.data.USER_AGENT
import com.streambox.app.ui.StreamboxTheme
import com.streambox.app.ui.TvAlerts
import com.streambox.app.ui.TvPairPrompt

@OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity() {

    private lateinit var player: ExoPlayer
    private lateinit var controller: PlayerController
    private val inPip = mutableStateOf(false)
    private val remote by lazy { RemoteKeys(controller, kill = { kill() }) { leave() } }

    private val pipListener = Consumer<PictureInPictureModeChangedInfo> { info ->
        inPip.value = info.isInPictureInPictureMode
        // Closing the PiP window leaves the activity stopped and not in PiP: finish it.
        if (!info.isInPictureInPictureMode && lifecycle.currentState == Lifecycle.State.CREATED) {
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val going = if (intent.getBooleanExtra("resume", false)) Mini.takeSingle() else null // full size again
        if (going == null) Mini.stop() // its connection is needed
        loadDeepLink(intent)
        if (going == null && PlayQueue.items.isEmpty()) { finish(); return } // process was restarted; nothing to play
        applyOrientation()

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        onBackPressedDispatcher.addCallback(this) { leave() }
        val calls = StreamCalls(Repo.http)
        val httpFactory = OkHttpDataSource.Factory(calls).setUserAgent(USER_AGENT)
        val dataSource = DefaultDataSource.Factory(applicationContext, httpFactory) // also handles file:// for downloads
        player = going?.player ?: ExoPlayer.Builder(applicationContext)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSource))
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(15_000, 50_000, 1_500, 3_000)
                    // Streaming sticks have little memory to spare
                    .apply { if (Tv.on) setTargetBufferBytes(48 * 1024 * 1024).setPrioritizeTimeOverSizeThresholds(false) }
                    .build()
            )
            .build()

        CastManager.init(this)
        controller = going ?: PlayerController(player, calls, {}, {})
        controller.onPlayingChanged = { playbackChanged() }
        controller.onSleep = { finish() }
        if (going == null) controller.loadQueue()
        addOnPictureInPictureModeChangedListener(pipListener)
        updatePipParams(true)

        setContent {
            StreamboxTheme {
                PlayerScreen(
                    c = controller,
                    inPip = inPip.value,
                    onBack = { leave() },
                    onKill = { kill() },
                    onPip = if (pipSupported()) ({ enterPip() }) else null,
                    onMulti = {
                        val now = controller.current
                        if (now != null) {
                            MultiActivity.open(this, controller.pid, MultiSetup(listOf(Preset(now.id, now.name, now.icon), null)))
                            finish()
                        }
                    },
                )
                TvAlerts()
                TvPairPrompt()
            }
        }
    }

    private var kept = false // playing on in the small window

    /** Back: leaves it playing in the small window, if there's something to see. */
    private fun leave() {
        if (isFinishing) return
        if (keepsPlaying(this) && !controller.casting && controller.error == null && player.playbackState.let { it == androidx.media3.common.Player.STATE_READY || it == androidx.media3.common.Player.STATE_BUFFERING }) {
            kept = true
            controller.saveProgress()
            Mini.put(controller)
        }
        finish()
    }

    /** Ends it and closes the connection. */
    private fun kill() {
        if (controller.casting) CastManager.disconnect()
        kept = true // nothing left to look after
        controller.release()
        finish()
        Mini.hangUp()
    }

    /** Keep the screen on and offer picture-in-picture only while the video is on this phone. */
    private fun playbackChanged() {
        val here = !controller.casting
        if (here) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        updatePipParams(controller.isPlaying && here)
    }

    override fun onStart() {
        super.onStart()
        if (::controller.isInitialized) controller.visible = true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!intent.getBooleanExtra("resume", false)) Mini.stop()
        loadDeepLink(intent)
        if (::controller.isInitialized) controller.loadQueue()
    }

    /** Phones: landscape only. Unfolded foldables and tablets: any way you hold them. */
    private fun applyOrientation() {
        if (Tv.on) return
        val big = resources.configuration.smallestScreenWidthDp >= 600
        val wanted = if (big) ActivityInfo.SCREEN_ORIENTATION_FULL_USER else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        if (requestedOrientation != wanted) requestedOrientation = wanted
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyOrientation()
    }

    /**
     * streambox://watch?key=<alert>&i=<n> — plays the channels of a saved alert.
     * streambox://watch?pid=<profile>&id=<stream>  — plays one live channel.
     * Everything needed is stored on the phone, so this works even if the app wasn't running.
     */
    private fun loadDeepLink(i: Intent?) {
        val uri = i?.data ?: return
        if (uri.scheme != "streambox" || uri.host != "watch") return
        val prefs = Repo.prefs
        val fmt = prefs.liveFormat
        val key = uri.getQueryParameter("key")
        if (key != null) {
            val m = (prefs.alertMatches.value + prefs.eventAlerts.value).firstOrNull { it.key == key } ?: return
            val client = Repo.client(m.pid) ?: return
            PlayQueue.pid = m.pid
            PlayQueue.items = m.channels.map {
                PlayItem("live", it.streamId, it.name, it.icon, client.liveUrl(it.streamId, fmt), favType = "live")
            }
            PlayQueue.index = (uri.getQueryParameter("i")?.toIntOrNull() ?: 0).coerceIn(0, (PlayQueue.items.size - 1).coerceAtLeast(0))
            return
        }
        val pid = uri.getQueryParameter("pid") ?: return
        val id = uri.getQueryParameter("id") ?: return
        val client = Repo.client(pid) ?: return
        PlayQueue.pid = pid
        PlayQueue.items = listOf(PlayItem("live", id, uri.getQueryParameter("name") ?: "Live TV", null, client.liveUrl(id, fmt), favType = "live"))
        PlayQueue.index = 0
    }

    private fun pipSupported() = !Tv.on && Build.VERSION.SDK_INT >= 26 && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    @RequiresApi(26)
    private fun pipParams(autoEnter: Boolean): PictureInPictureParams =
        PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setAutoEnterEnabled(autoEnter)
                    setSeamlessResizeEnabled(true)
                }
            }
            .build()

    private fun updatePipParams(playing: Boolean) {
        if (Build.VERSION.SDK_INT >= 26 && pipSupported()) runCatching { setPictureInPictureParams(pipParams(playing)) }
    }

    fun enterPip() {
        if (Build.VERSION.SDK_INT >= 26 && pipSupported()) runCatching { enterPictureInPictureMode(pipParams(player.isPlaying)) }
    }

    /** Pressing Home while something plays drops it into a small window (Android 8–11; 12+ does it automatically). */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && ::player.isInitialized && player.isPlaying) enterPip()
    }

    /** Leaving with Back: stop now. Android may not get round to onStop for several seconds. */
    override fun onPause() {
        super.onPause()
        if (isFinishing && !kept && ::controller.isInitialized) {
            controller.visible = false
            controller.saveProgress()
            controller.live.close()
            player.stop() // closes the connection too, so whatever opens next can use it
        }
    }

    override fun onStop() {
        super.onStop()
        if (::controller.isInitialized && !kept && !isInPictureInPictureMode) {
            controller.visible = false
            controller.saveProgress()
            player.pause()
            controller.letGo()
        }
    }

    override fun onDestroy() {
        if (::controller.isInitialized) {
            removeOnPictureInPictureModeChangedListener(pipListener)
            if (!kept) controller.release()
        }
        super.onDestroy()
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (Tv.on && ::controller.isInitialized && remote.handle(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (!::controller.isInitialized) return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> { controller.step(-1); return true }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> { controller.step(1); return true }
            KeyEvent.KEYCODE_LAST_CHANNEL -> { controller.flipChannel(); return true }
            KeyEvent.KEYCODE_VOLUME_UP -> if (controller.casting && CastManager.volume(0.05)) return true
            KeyEvent.KEYCODE_VOLUME_DOWN -> if (controller.casting && CastManager.volume(-0.05)) return true
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> { controller.togglePlay(); return true }
        }
        return super.onKeyDown(keyCode, event)
    }
}
