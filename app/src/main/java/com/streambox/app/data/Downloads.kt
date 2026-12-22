package com.streambox.app.data

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment

/** Saves movies/episodes into the app's own Movies folder with Android's DownloadManager. */
object Downloads {

    data class Status(
        val record: DownloadRecord,
        val status: Int,      // DownloadManager.STATUS_*, or -1 if the download no longer exists
        val done: Long,
        val total: Long,
        val localUri: String?,
    )

    fun enqueue(ctx: Context, url: String, name: String, ext: String, icon: String?): Boolean = try {
        val dm = ctx.getSystemService(DownloadManager::class.java)
        val safe = name.replace(Regex("[^A-Za-z0-9 ._-]"), "").trim().ifEmpty { "video" }.take(80)
        val req = DownloadManager.Request(Uri.parse(url))
            .setTitle(name)
            .setDescription("Streambox")
            .addRequestHeader("User-Agent", USER_AGENT)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(ctx, Environment.DIRECTORY_MOVIES, "$safe.$ext")
        val id = dm.enqueue(req)
        Repo.prefs.addDownload(DownloadRecord(id, name, icon))
        true
    } catch (e: Exception) {
        false
    }

    fun query(ctx: Context): List<Status> {
        val records = Repo.prefs.downloads()
        if (records.isEmpty()) return emptyList()
        val dm = ctx.getSystemService(DownloadManager::class.java)
        val found = HashMap<Long, Status>()
        val q = DownloadManager.Query().setFilterById(*records.map { it.downloadId }.toLongArray())
        dm.query(q)?.use { c ->
            val idCol = c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)
            val stCol = c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
            val doneCol = c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
            val totCol = c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
            val uriCol = c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI)
            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                val rec = records.firstOrNull { it.downloadId == id } ?: continue
                found[id] = Status(rec, c.getInt(stCol), c.getLong(doneCol), c.getLong(totCol), c.getString(uriCol))
            }
        }
        return records.map { found[it.downloadId] ?: Status(it, -1, 0, 0, null) }
    }

    fun remove(ctx: Context, id: Long) {
        runCatching { ctx.getSystemService(DownloadManager::class.java).remove(id) }
        Repo.prefs.removeDownload(id)
    }
}
