package com.streambox.app.player

import android.net.Uri
import com.streambox.app.data.DownloadItem
import com.streambox.app.data.ProgressItem
import com.streambox.app.data.Repo
import com.streambox.app.data.SeriesInfo
import com.streambox.app.data.XtreamClient
import java.io.File

/** Every episode of a series in order, so playback runs on into the next season. */
fun episodeQueue(client: XtreamClient, seriesId: String, info: SeriesInfo, seriesName: String?, cover: String?): List<PlayItem> =
    info.seasons.values.flatten().map { e ->
        PlayItem(
            "episode", e.id, "S${e.season} E${e.num} · ${e.title}", e.image ?: info.cover ?: cover,
            client.episodeUrl(e.id, e.extension), subtitle = info.name.ifBlank { seriesName },
            ext = e.extension, seriesId = seriesId,
        )
    }

fun localItem(d: DownloadItem) = PlayItem("local", d.id, d.name, d.icon, Uri.fromFile(File(d.path)).toString())

fun recordingItem(r: com.streambox.app.data.Recording) = PlayItem("local", r.id, r.title, r.icon, Uri.fromFile(File(r.path)).toString(), subtitle = r.channel)

/** What to play when something on Continue watching is tapped, or null if it's gone. */
suspend fun resumeQueue(p: ProgressItem): Pair<List<PlayItem>, Int>? {
    if (p.kind == "local") Repo.prefs.recording(p.id)?.takeIf { it.status == "done" }?.let { return listOf(recordingItem(it)) to 0 }
    if (p.kind == "local") return Repo.prefs.download(p.id)?.takeIf { it.status == "done" }?.let { listOf(localItem(it)) to 0 }
    val client = Repo.client(p.pid) ?: return null
    if (p.kind == "movie") {
        return listOf(PlayItem("movie", p.id, p.name, p.icon, client.movieUrl(p.id, p.ext), favType = "movie", ext = p.ext)) to 0
    }
    val sid = p.seriesId
    if (sid != null) {
        val queue = runCatching { episodeQueue(client, sid, client.seriesInfo(sid), p.subtitle, p.icon) }.getOrNull()
        val i = queue?.indexOfFirst { it.id == p.id } ?: -1
        if (queue != null && i >= 0) return queue to i
    }
    return listOf(PlayItem("episode", p.id, p.name, p.icon, client.episodeUrl(p.id, p.ext), subtitle = p.subtitle, ext = p.ext, seriesId = sid)) to 0
}
