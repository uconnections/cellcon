package com.cellcon.app

import android.app.Application
import com.cellcon.app.di.AppContainer
import com.cellcon.app.notifications.NotificationHelper
import com.cellcon.app.sync.SyncScheduler

class CellConApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.ensureChannels(this)
        container = AppContainer(this)
        if (container.vault.isSignedIn) {
            container.backupMonitor.start()
            SyncScheduler.schedulePeriodic(this)
        }
    }
}
