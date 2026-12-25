package com.streambox.app

import android.app.Application
import com.streambox.app.data.Repo

class StreamboxApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Repo.init(this)
        com.streambox.app.data.Alerts.ensurePeriodic(this)
    }
}
