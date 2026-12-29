package com.streambox.app.data

import kotlinx.serialization.Serializable

/** Where you left off in a movie, episode or download. */
@Serializable
data class ProgressItem(
    val pid: String,              // "" for downloads, which don't belong to a profile
    val kind: String,             // movie, episode, local
    val id: String,
    val name: String,
    val icon: String? = null,
    val subtitle: String? = null, // series name
    val ext: String = "mp4",
    val seriesId: String? = null,
    val pos: Long = 0,            // ms
    val dur: Long = 0,            // ms, 0 = unknown
    val ts: Long = System.currentTimeMillis(),
) {
    fun same(pid: String, kind: String, id: String) = this.pid == pid && this.kind == kind && this.id == id
    val fraction: Float get() = if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f
}

enum class WatchState { TOO_EARLY, IN_PROGRESS, FINISHED }

/** The first 30 seconds don't count as started; the last 5% (credits) counts as finished. */
fun watchState(pos: Long, dur: Long): WatchState = when {
    dur > 0 && pos >= dur * 0.95 -> WatchState.FINISHED
    pos < 30_000 -> WatchState.TOO_EARLY
    else -> WatchState.IN_PROGRESS
}

/** Most recent first, one entry per series, and only downloads that still exist. */
fun continueWatching(all: List<ProgressItem>, pid: String, downloadIds: Set<String>): List<ProgressItem> =
    all.filter { it.pid == pid || (it.kind == "local" && it.id in downloadIds) }
        .sortedByDescending { it.ts }
        .distinctBy { it.seriesId?.let { s -> "series|$s" } ?: "${it.kind}|${it.id}" }
        .take(20)
