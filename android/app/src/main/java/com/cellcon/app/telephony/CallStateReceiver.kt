package com.cellcon.app.telephony

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import com.cellcon.app.CellConApp
import com.cellcon.app.sync.SyncScheduler

/**
 * Triggers a debounced read-only backup when a phone call ends (PHONE_STATE -> IDLE).
 */
class CallStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        if (intent.getStringExtra(TelephonyManager.EXTRA_STATE) == TelephonyManager.EXTRA_STATE_IDLE) {
            val app = context.applicationContext as? CellConApp
            if (app != null && app.container.vault.isSignedIn) {
                app.container.backupMonitor.scheduleDebouncedSync(debounceMs = 6_000L)
            }
            SyncScheduler.enqueueImmediate(context)
        }
    }
}
