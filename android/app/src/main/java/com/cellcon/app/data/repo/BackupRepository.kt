package com.cellcon.app.data.repo

import com.cellcon.app.data.remote.BackupChunkDto
import com.cellcon.app.data.remote.BackupRebuildIndexResponse
import com.cellcon.app.data.remote.BackupRestoreResponse
import com.cellcon.app.data.remote.BackupStatusResponse
import com.cellcon.app.data.remote.BackupTriggerResponse
import com.cellcon.app.data.remote.BackupVerifyResponse
import com.cellcon.app.data.remote.CellConApi

class BackupRepository(private val api: CellConApi) {
    suspend fun getStatus(): BackupStatusResponse = api.backupStatus()
    suspend fun triggerChunkBackup(): BackupTriggerResponse = api.backupTrigger()
    suspend fun listChunks(): List<BackupChunkDto> = api.backupChunks().chunks
    suspend fun verifyIntegrity(): BackupVerifyResponse = api.backupVerify()
    suspend fun restoreAllChunks(): BackupRestoreResponse = api.backupRestore(null)
    suspend fun rebuildIndex(): BackupRebuildIndexResponse = api.backupRebuildIndex()
}
