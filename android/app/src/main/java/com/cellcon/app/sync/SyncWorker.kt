package com.cellcon.app.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.cellcon.app.CellConApp

/**
 * Background sync worker:
 * 1. Reads new SMS & Call Log entries from Android ContentProviders.
 * 2. Encrypts & pushes pending outbox records (E2EE AES-256-GCM).
 * 3. Pulls delta updates from other paired devices and decrypts into Room DB.
 * 4. Refreshes device list & remote command queue.
 */
class SyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? CellConApp ?: return Result.failure()
        val c = app.container
        if (!c.vault.isSignedIn) return Result.success()

        return try {
            // Read local SMS & calls delta
            if (c.telephonyReader.hasSmsPermission()) {
                val sms = c.telephonyReader.readSmsSince(c.vault.lastSmsReadMs)
                if (sms.isNotEmpty()) {
                    c.syncRepository.ingestSmsBatch(sms, enqueueSync = true)
                    c.vault.lastSmsReadMs = sms.maxOf { it.timestamp }
                }
            }
            if (c.telephonyReader.hasCallLogPermission()) {
                val calls = c.telephonyReader.readCallsSince(c.vault.lastCallReadMs)
                if (calls.isNotEmpty()) {
                    c.syncRepository.ingestCallBatch(calls, enqueueSync = true)
                    c.vault.lastCallReadMs = calls.maxOf { it.timestamp }
                }
            }

            c.syncRepository.flushOutbox()
            c.syncRepository.pullDeltas()
            c.syncRepository.refreshDevices()
            c.syncRepository.refreshCommands()
            Result.success()
        } catch (_: Exception) {
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }
}
