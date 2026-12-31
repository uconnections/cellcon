package com.cellcon.app.telephony

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.cellcon.app.CellConApp
import com.cellcon.app.crypto.E2eeCrypto
import com.cellcon.app.data.local.SmsMessageEntity
import com.cellcon.app.data.repo.PhoneNormalizer
import com.cellcon.app.sync.SyncScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Captures incoming SMS messages, persists them locally, enqueues E2EE sync,
 * and triggers an expedited WorkManager push so paired devices see them right away.
 */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val app = context.applicationContext as? CellConApp ?: return
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (messages.isEmpty()) return

        // Concatenate multipart SMS chunks from the same sender
        val grouped = messages.groupBy { it.originatingAddress.orEmpty().ifBlank { "Unknown" } }
        val entities = grouped.map { (address, parts) ->
            val body = parts.joinToString("") { it.messageBody.orEmpty() }
            val ts = parts.minOfOrNull { it.timestampMillis } ?: System.currentTimeMillis()
            val norm = PhoneNormalizer.normalize(address)
            val contact = app.container.telephonyReader.lookupContactName(address)
            val itemId = E2eeCrypto.opaqueItemId("sms", "sms|$norm|$ts|1|${body.hashCode()}")
            SmsMessageEntity(
                itemId = itemId,
                address = address,
                normalizedAddress = norm,
                contactName = contact,
                body = body,
                timestamp = ts,
                direction = Telephony.Sms.MESSAGE_TYPE_INBOX,
                isRead = false,
                originDeviceId = app.container.vault.deviceId.orEmpty(),
                updatedAt = ts,
            )
        }

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                app.container.syncRepository.ingestSmsBatch(entities, enqueueSync = true)
                SyncScheduler.enqueueImmediate(context)
            } finally {
                pendingResult.finish()
            }
        }
    }
}
