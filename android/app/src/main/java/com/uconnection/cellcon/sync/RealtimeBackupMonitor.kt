package com.uconnection.cellcon.sync

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import com.uconnection.cellcon.di.AppContainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Watches Call Logs, SMS Logs, and Contacts in real time using read-only ContentObservers.
 *
 * Debounces & coalesces all changes within a short window (12s debounce, 30s max wait)
 * so simultaneous call end + SMS + contact updates are encrypted and pushed together in
 * ONE single HTTPS request — keeping internet usage tiny and avoiding redundant writes.
 */
class RealtimeBackupMonitor(
    private val context: Context,
    private val container: AppContainer,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var debounceJob: Job? = null
    private var firstChangeAtMs: Long = 0L
    private var registered = false

    private val observer = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            scheduleDebouncedSync()
        }
    }

    fun start() {
        if (registered) return
        val cr = context.contentResolver
        if (container.telephonyReader.hasCallLogPermission()) {
            runCatching { cr.registerContentObserver(CallLog.Calls.CONTENT_URI, true, observer) }
        }
        if (container.telephonyReader.hasSmsPermission()) {
            runCatching { cr.registerContentObserver(Telephony.Sms.CONTENT_URI, true, observer) }
        }
        if (container.contactsReader.hasContactsPermission()) {
            runCatching { cr.registerContentObserver(ContactsContract.Contacts.CONTENT_URI, true, observer) }
        }
        registered = true
    }

    fun stop() {
        if (!registered) return
        runCatching { context.contentResolver.unregisterContentObserver(observer) }
        debounceJob?.cancel()
        debounceJob = null
        firstChangeAtMs = 0L
        registered = false
    }

    /** Called by ContentObservers whenever Call Logs, SMS, or Contacts change. */
    fun scheduleDebouncedSync(debounceMs: Long = DEBOUNCE_MS) {
        if (!container.vault.isSignedIn) return
        val now = System.currentTimeMillis()
        if (firstChangeAtMs == 0L) {
            firstChangeAtMs = now
        }
        val elapsed = now - firstChangeAtMs
        val delayMs = (MAX_WAIT_MS - elapsed).coerceIn(0L, debounceMs)

        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(delayMs)
            firstChangeAtMs = 0L
            runCatching { syncAllDeltasNow() }
                .onFailure { SyncScheduler.enqueueImmediate(context) }
        }
    }

    /** Collects changed Calls + SMS + Contacts together and pushes in ONE batched HTTPS call. */
    suspend fun syncAllDeltasNow(): SyncBatchSummary = syncMutex.withLock {
        val c = container
        if (!c.vault.isSignedIn) return@withLock SyncBatchSummary()

        var newCalls = 0
        var newSms = 0
        var newContacts = 0

        if (c.telephonyReader.hasCallLogPermission()) {
            val calls = c.telephonyReader.readCallsSince(c.vault.lastCallReadMs)
            if (calls.isNotEmpty()) {
                c.syncRepository.ingestCallBatch(calls, enqueueSync = true)
                c.vault.lastCallReadMs = calls.maxOf { it.timestamp }
                newCalls = calls.size
            }
        }
        if (c.telephonyReader.hasSmsPermission()) {
            val sms = c.telephonyReader.readSmsSince(c.vault.lastSmsReadMs)
            if (sms.isNotEmpty()) {
                c.syncRepository.ingestSmsBatch(sms, enqueueSync = true)
                c.vault.lastSmsReadMs = sms.maxOf { it.timestamp }
                newSms = sms.size
            }
        }
        if (c.contactsReader.hasContactsPermission()) {
            val contacts = c.contactsReader.readContactsSince(c.vault.lastContactReadMs)
            if (contacts.isNotEmpty()) {
                c.syncRepository.ingestContactsBatch(contacts, enqueueSync = true)
                c.vault.lastContactReadMs = contacts.maxOf { it.updatedAt }
                newContacts = contacts.size
            }
        }

        val pushed = c.syncRepository.flushOutbox()
        val pulled = c.syncRepository.pullDeltas()
        runCatching { c.syncRepository.refreshDevices() }
        SyncBatchSummary(
            newCalls = newCalls,
            newSms = newSms,
            newContacts = newContacts,
            pushed = pushed,
            pulled = pulled,
        )
    }

    companion object {
        const val DEBOUNCE_MS = 12_000L
        const val MAX_WAIT_MS = 30_000L
    }
}

data class SyncBatchSummary(
    val newCalls: Int = 0,
    val newSms: Int = 0,
    val newContacts: Int = 0,
    val pushed: Int = 0,
    val pulled: Int = 0,
)
