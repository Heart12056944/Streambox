package com.streambox.app.player

import android.content.Context
import android.content.Intent

/** One thing the player can play. */
@kotlinx.serialization.Serializable
data class PlayItem(
    val kind: String,          // live, movie, episode, replay, local
    val id: String,
    val name: String,
    val icon: String?,
    val url: String,
    val favType: String? = null, // "live" / "movie" when it can be favourited from the player
    val subtitle: String? = null,
    val ext: String = "mp4",         // movies and episodes: file type, to rebuild the link later
    val seriesId: String? = null,    // episodes
) {
    /** Kinds that remember where you stopped. */
    val resumable: Boolean get() = kind == "movie" || kind == "episode" || kind == "local"
}

/**
 * The list being played, held in memory. Channel lists can hold thousands of entries,
 * which is too much to send through an Intent.
 */
object PlayQueue {
    var pid: String = ""
    var items: List<PlayItem> = emptyList()
    var index: Int = 0
    /** Where a phone asked this TV to start, and which request it was. Used once. */
    var startMs: Long? = null
    var stamp: Long = 0
    /** Open the player on what the TV is already showing, without starting it again. */
    var follow = false
}

fun Context.play(pid: String, items: List<PlayItem>, index: Int) {
    if (items.isEmpty()) return
    val want = items[index.coerceIn(0, items.lastIndex)]
    Mini.single?.takeIf { PlayQueue.startMs == null && it.pid == pid && it.error == null && it.current?.kind == want.kind && it.current?.id == want.id }?.let {
        it.items = items // already playing in the small window: just make it full size
        it.index = index.coerceIn(0, items.lastIndex)
        return Mini.open(this)
    }
    PlayQueue.pid = pid
    PlayQueue.items = items
    PlayQueue.index = index.coerceIn(0, items.lastIndex)
    startActivity(Intent(this, PlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
}
