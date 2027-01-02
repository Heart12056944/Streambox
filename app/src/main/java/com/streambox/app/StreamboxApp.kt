package com.streambox.app

import android.app.Application
import com.streambox.app.data.Repo

class StreamboxApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Tv.init(this)
        Repo.init(this)
        com.streambox.app.data.TvLink.init(this)
        com.streambox.app.data.Updates.watch(this)
        com.streambox.app.data.Alerts.ensurePeriodic(this)
        com.streambox.app.data.Downloads.resumePending(this)
        com.streambox.app.data.Subtitles.keepUp(this)
        // Re-check straight away so old, looser matches (e.g. NFL Lions for BC Lions) are dropped.
        if (Repo.prefs.topicsUpgraded) com.streambox.app.data.Alerts.scanNow(this)
    }
}
