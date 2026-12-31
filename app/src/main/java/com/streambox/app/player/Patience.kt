package com.streambox.app.player

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.streambox.app.Tv
import com.streambox.app.data.Repo

/**
 * How much to load ahead, and how much to have before starting. After a freeze it waits for more than last time,
 * so a poor connection gives one longer wait rather than one short one after another.
 */
@OptIn(UnstableApi::class)
class Patience(minMs: Int, maxMs: Int, private val cap: Int, private val room: DefaultAllocator = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE)) :
    DefaultLoadControl(room, minMs, maxMs, 1_500, 3_000, cap, false, 0, false) {
    private val freezes = ArrayList<Long>()
    private var waiting = false

    override fun shouldStartPlayback(p: LoadControl.Parameters): Boolean {
        val weak = Repo.prefs.weakWifi
        val now = SystemClock.elapsedRealtime()
        if (p.rebuffering && !waiting) {
            waiting = true
            freezes.removeAll { now - it > 300_000 }
            freezes += now
        }
        if (!super.shouldStartPlayback(p)) return false
        var need = if (waiting) hold(freezes.size, weak) else if (weak) 4_000L else 0L
        if (p.targetLiveOffsetUs != C.TIME_UNSET) need = minOf(need, p.targetLiveOffsetUs / 2000)
        if (p.bufferedDurationUs / 1000 < need && room.totalBytesAllocated < cap / 10 * 9) return false
        waiting = false
        return true
    }

    // Another channel: the wait was for the last one. A channel that was cut off carries on waiting instead.
    override fun onStopped(playerId: PlayerId) { waiting = false; super.onStopped(playerId) }

    companion object {
        /** How many ms to save up after this many freezes in the last few minutes. */
        fun hold(freezes: Int, weak: Boolean): Long = (if (weak) longArrayOf(8_000, 15_000, 20_000) else longArrayOf(3_000, 6_000, 10_000, 15_000)).let { it[(freezes - 1).coerceIn(0, it.size - 1)] }

        /** Minutes ahead for a movie, as far as there's memory: little on a streaming stick. */
        fun full() = Patience(120_000, 300_000, if (Tv.on) 48 shl 20 else (Runtime.getRuntime().maxMemory() / 4).coerceIn(48L shl 20, 160L shl 20).toInt())
        /** One of up to four at once. */
        fun small() = Patience(20_000, 30_000, 16 shl 20)
    }
}

/** Keeps trying through a dropout of a minute or so while there's still something to show, but not when the provider says no. */
@OptIn(UnstableApi::class)
class Persistent : DefaultLoadErrorHandlingPolicy(20) {
    override fun getRetryDelayMsFor(e: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
        if (e.exception is HttpDataSource.InvalidResponseCodeException && e.errorCount > 3) C.TIME_UNSET else super.getRetryDelayMsFor(e)
}

/** For live channels the player fetches by itself: on weak Wi-Fi, further behind. */
fun MediaItem.Builder.behindOnWeakWifi(): MediaItem.Builder = apply {
    if (Repo.prefs.weakWifi) setLiveConfiguration(MediaItem.LiveConfiguration.Builder().setTargetOffsetMs(25_000).build())
}
