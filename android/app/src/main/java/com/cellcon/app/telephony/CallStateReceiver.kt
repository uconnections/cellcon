package com.cellcon.app.telephony

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import com.cellcon.app.sync.SyncScheduler

/**
 * Triggers a call log delta read + E2EE sync when a call finishes (PHONE_STATE -> IDLE).
 */
class CallStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
        if (state == TelephonyManager.EXTRA_STATE_IDLE) {
            SyncScheduler.enqueueImmediate(context)
        }
    }
}
