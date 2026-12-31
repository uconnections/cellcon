package com.cellcon.app.data.remote

import com.cellcon.app.crypto.EncryptedEnvelope
import com.cellcon.app.crypto.KdfParams
import kotlinx.serialization.Serializable

@Serializable
data class HealthResponse(
    val ok: Boolean,
    val version: String,
    val time: Long,
)

@Serializable
data class PreloginRequest(val username: String)

@Serializable
data class PreloginResponse(
    val username: String,
    val authSalt: String,
    val kdfSalt: String,
    val kdfParams: KdfParams,
    val keyVersion: Int = 1,
)

@Serializable
data class DeviceInfoDto(
    val deviceId: String? = null,
    val name: String,
    val platform: String = "android",
    val publicKey: String? = null,
)

@Serializable
data class RegisterRequest(
    val username: String,
    val authKey: String,
    val authSalt: String,
    val kdfSalt: String,
    val kdfParams: KdfParams,
    val wrappedAmk: EncryptedEnvelope,
    val device: DeviceInfoDto,
)

@Serializable
data class LoginRequest(
    val username: String,
    val authKey: String,
    val device: DeviceInfoDto,
)

@Serializable
data class AuthResponse(
    val accountId: String,
    val username: String,
    val deviceId: String,
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: Long,
    val authSalt: String,
    val kdfSalt: String,
    val kdfParams: KdfParams,
    val wrappedAmk: EncryptedEnvelope,
    val keyVersion: Int = 1,
)

@Serializable
data class RefreshRequest(val refreshToken: String)

@Serializable
data class RefreshResponse(
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: Long,
    val deviceId: String,
)

@Serializable
data class DeviceDto(
    val deviceId: String,
    val name: String,
    val platform: String,
    val publicKey: String? = null,
    val createdAt: Long,
    val lastSeenAt: Long,
    val revokedAt: Long? = null,
    val online: Boolean = false,
    val isCurrent: Boolean = false,
)

@Serializable
data class DevicesResponse(val devices: List<DeviceDto>)

@Serializable
data class SyncPushItemDto(
    val itemId: String,
    val kind: String,
    val clientTimestamp: Long,
    val deleted: Boolean = false,
    val keyVersion: Int = 1,
    val envelope: EncryptedEnvelope,
)

@Serializable
data class SyncPushRequest(val items: List<SyncPushItemDto>)

@Serializable
data class SyncAcceptedDto(val itemId: String, val syncSeq: Long)

@Serializable
data class SyncSkippedDto(val itemId: String, val reason: String, val serverTimestamp: Long = 0)

@Serializable
data class SyncPushResponse(
    val accepted: List<SyncAcceptedDto>,
    val skipped: List<SyncSkippedDto>,
    val latestSeq: Long,
)

@Serializable
data class SyncItemDto(
    val itemId: String,
    val kind: String,
    val syncSeq: Long,
    val originDeviceId: String,
    val clientTimestamp: Long,
    val serverTimestamp: Long,
    val deleted: Boolean = false,
    val keyVersion: Int = 1,
    val envelope: EncryptedEnvelope,
)

@Serializable
data class SyncPullResponse(
    val items: List<SyncItemDto>,
    val nextSeq: Long,
    val hasMore: Boolean,
    val latestSeq: Long = nextSeq,
)

@Serializable
data class CreateCommandRequest(
    val commandId: String,
    val targetDeviceId: String,
    val commandType: String,
    val envelope: EncryptedEnvelope,
    val expiresAt: Long,
)

@Serializable
data class AckCommandRequest(
    val status: String,
    val resultEnvelope: EncryptedEnvelope? = null,
)

@Serializable
data class RemoteCommandDto(
    val commandId: String,
    val sourceDeviceId: String,
    val targetDeviceId: String,
    val commandType: String,
    val status: String,
    val envelope: EncryptedEnvelope,
    val resultEnvelope: EncryptedEnvelope? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val expiresAt: Long,
)

@Serializable
data class CommandsListResponse(val commands: List<RemoteCommandDto>)

@Serializable
data class BackupStatusResponse(
    val enabled: Boolean,
    val backend: String,
    val outerEncryptionEnabled: Boolean,
    val lastBackedUpSeq: Long,
    val pendingRecords: Int,
    val chunkCount: Int,
    val failedChunks: Int,
    val totalStoredBytes: Long,
    val lastBackupAt: Long? = null,
    val chunkMaxRecords: Int,
    val chunkMaxBytes: Int,
)

@Serializable
data class BackupChunkDto(
    val chunkId: String,
    val accountId: String,
    val startSeq: Long,
    val endSeq: Long,
    val recordCount: Int,
    val rawBytes: Long,
    val storedBytes: Long,
    val sha256: String,
    val encrypted: Boolean,
    val backend: String,
    val storageKey: String,
    val manifestKey: String,
    val status: String,
    val attempts: Int,
    val lastError: String? = null,
    val createdAt: Long,
    val uploadedAt: Long? = null,
)

@Serializable
data class BackupTriggerResponse(
    val createdChunks: List<BackupChunkDto> = emptyList(),
    val skipped: Boolean = false,
    val reason: String? = null,
)

@Serializable
data class BackupChunksResponse(val chunks: List<BackupChunkDto>)

@Serializable
data class BackupVerifyChunkDto(
    val chunkId: String,
    val ok: Boolean,
    val expectedSha256: String? = null,
    val actualSha256: String? = null,
    val storedBytes: Long? = null,
    val error: String? = null,
)

@Serializable
data class BackupVerifyResponse(
    val ok: Boolean,
    val checked: Int,
    val chunks: List<BackupVerifyChunkDto>,
)

@Serializable
data class BackupRestoreRequest(val chunkIds: List<String>? = null)

@Serializable
data class BackupRestoreResponse(
    val chunksProcessed: Int,
    val restoredRecords: Int,
    val skippedRecords: Int,
    val latestSeq: Long,
)

@Serializable
data class BackupRebuildIndexResponse(
    val manifestsFound: Int,
    val chunksIndexed: Int,
)

@Serializable
data class ErrorWrapper(val error: ErrorDetail? = null)

@Serializable
data class ErrorDetail(val code: String = "error", val message: String = "Request failed")

// ---- Encrypted inner payload JSON models (never visible to server) ----

@Serializable
data class SmsPayload(
    val address: String,
    val contactName: String? = null,
    val body: String,
    val timestamp: Long,
    val direction: Int,
    val isRead: Boolean = false,
    val simSlot: Int = 0,
)

@Serializable
data class CallPayload(
    val number: String,
    val contactName: String? = null,
    val timestamp: Long,
    val durationSec: Long,
    val callType: Int,
    val isRead: Boolean = true,
    val simSlot: Int = 0,
)

@Serializable
data class AnnotationPayload(
    val targetNumber: String,
    val labels: List<String> = emptyList(),
    val note: String = "",
    val isUnread: Boolean = false,
    val followUp: Boolean = false,
    val pinned: Boolean = false,
    val updatedAt: Long,
)

@Serializable
data class CommandPayload(
    val targetNumber: String = "",
    val messageBody: String = "",
)

@Serializable
data class CommandResultPayload(
    val ok: Boolean,
    val message: String,
)
