package com.streambox.app.player

import android.view.KeyEvent
import com.streambox.app.Tv

/** How far one press skips. Holding the button goes further each time. */
fun skipFor(repeats: Int): Long = when {
    repeats < 8 -> 10_000L
    repeats < 25 -> 30_000L
    else -> 60_000L
}

/**
 * What a TV remote does while something plays.
 *  - Nothing on screen (or just the channel banner): OK shows the controls, up/down changes channel,
 *    left/right skips through a movie, Back leaves.
 *  - Controls showing: the arrows move between buttons and Back hides them.
 *  - Presets panel open: the arrows move around it and Back closes it.
 */
class RemoteKeys(private val c: PlayerController, private val kill: () -> Unit, private val leave: () -> Unit) {
    private val taken = HashSet<Int>() // presses used up here, whose release must be too

    fun handle(e: KeyEvent): Boolean {
        val key = e.keyCode
        if (e.action == KeyEvent.ACTION_UP) {
            val ours = taken.remove(key)
            if (ours && key == KeyEvent.KEYCODE_BACK && !e.isCanceled) back()
            return ours
        }
        if (e.action != KeyEvent.ACTION_DOWN) return false
        if (c.inControls) c.poke++
        if (e.repeatCount > 0 && key in taken) { held(key, e.repeatCount); return true }
        val used = press(key)
        if (used) taken += key
        return used
    }

    private fun back() {
        if (c.tvPanel) c.tvPanel = false
        else if (c.inControls) c.hideControls()
        else leave()
    }

    private fun held(key: Int, repeats: Int) {
        when (key) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> c.nudge(-skipFor(repeats))
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> c.nudge(skipFor(repeats))
        }
    }

    private fun press(key: Int): Boolean {
        when (key) {
            KeyEvent.KEYCODE_BACK -> return true // acts when released
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_SPACE -> { c.togglePlay(); c.show(); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { if (!c.isPlaying) c.togglePlay(); c.show(); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (c.isPlaying) c.togglePlay(); c.show(); return true }
            KeyEvent.KEYCODE_MEDIA_STOP -> { kill(); return true }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { if (c.isLive) c.show() else c.nudge(-10_000); return true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { if (c.isLive) c.show() else c.nudge(10_000); return true }
            KeyEvent.KEYCODE_MEDIA_NEXT -> { c.step(1); return true }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { c.step(-1); return true }
            KeyEvent.KEYCODE_MENU -> {
                if (c.isLive && c.pid.isNotEmpty()) { c.tvPanel = !c.tvPanel; c.hideControls() } else c.showTracks = true
                return true
            }
        }
        if (c.inControls || c.tvPanel) return false
        val up = key == KeyEvent.KEYCODE_DPAD_UP
        if (up || key == KeyEvent.KEYCODE_DPAD_DOWN) {
            if (c.isLive && c.items.size > 1) { c.step(if (up) -1 else 1); return true }
            if (c.error != null) return false
            c.show(controls = true)
            return true
        }
        if (c.error != null) return false // Retry and Next channel have the remote
        if (Tv.isOk(key)) { c.show(controls = true); return true }
        if (key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (c.isLive) c.show(controls = true) else c.nudge(if (key == KeyEvent.KEYCODE_DPAD_LEFT) -10_000 else 10_000)
            return true
        }
        return false
    }
}
