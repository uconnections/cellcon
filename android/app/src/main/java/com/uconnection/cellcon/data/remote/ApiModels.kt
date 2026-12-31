package com.uconnection.cellcon.data.remote

import com.uconnection.cellcon.crypto.EncryptedEnvelope
import com.uconnection.cellcon.crypto.KdfParams
import kotlinx.serialization.Serializable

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
data class VaultStatsResponse(
    val calls: Int = 0,
    val sms: Int = 0,
    val contacts: Int = 0,
    val total: Int = 0,
    val latestSeq: Long = 0,
    val lastBackupAt: Long? = null,
)

@Serializable
data class ErrorWrapper(val error: ErrorDetail? = null)

@Serializable
data class ErrorDetail(val code: String = "error", val message: String = "Request failed")

// ---- Encrypted inner payload JSON models (never visible to Cloudflare D1 / DO) ----

@Serializable
data class SmsPayload(
    val address: String,
    val contactName: String? = null,
    val body: String,
    val timestamp: Long,
    val direction: Int,
    val isRead: Boolean = false,
)

@Serializable
data class CallPayload(
    val number: String,
    val contactName: String? = null,
    val timestamp: Long,
    val durationSec: Long,
    val callType: Int,
    val isRead: Boolean = true,
)

@Serializable
data class ContactPhoneDto(
    val number: String,
    val label: String = "MOBILE",
)

@Serializable
data class ContactPayload(
    val lookupKey: String,
    val displayName: String,
    val phones: List<ContactPhoneDto> = emptyList(),
    val emails: List<String> = emptyList(),
    val organization: String? = null,
    val note: String? = null,
    val updatedAt: Long,
)
