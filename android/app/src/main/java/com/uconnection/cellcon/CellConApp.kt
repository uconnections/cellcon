package com.uconnection.cellcon

import android.app.Application
import com.uconnection.cellcon.di.AppContainer
import com.uconnection.cellcon.notifications.NotificationHelper
import com.uconnection.cellcon.sync.SyncScheduler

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
