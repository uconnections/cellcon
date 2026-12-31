package com.uconnection.cellcon.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.uconnection.cellcon.CellConApp

/**
 * Safety-net WorkManager worker (offline retry, post-call wake, periodic check).
 * Collects Call Logs + SMS Logs + Contacts deltas and pushes in ONE batched E2EE request.
 */
class SyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? CellConApp ?: return Result.failure()
        if (!app.container.vault.isSignedIn) return Result.success()
        return try {
            app.container.backupMonitor.syncAllDeltasNow()
            Result.success()
        } catch (_: Exception) {
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }
}
