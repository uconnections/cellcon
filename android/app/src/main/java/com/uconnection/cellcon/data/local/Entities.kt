package com.uconnection.cellcon.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "sms_messages",
    indices = [
        Index(value = ["normalizedAddress", "timestamp"]),
        Index(value = ["timestamp"]),
    ],
)
data class SmsMessageEntity(
    @PrimaryKey val itemId: String,
    val address: String,
    val normalizedAddress: String,
    val contactName: String? = null,
    val body: String,
    val timestamp: Long,
    /** 1 = received, 2 = sent, 3 = draft, 4 = outbox, 5 = failed */
    val direction: Int,
    val isRead: Boolean = false,
    val originDeviceId: String = "",
    val deleted: Boolean = false,
    val updatedAt: Long = timestamp,
)

@Entity(
    tableName = "call_logs",
    indices = [
        Index(value = ["normalizedNumber", "timestamp"]),
        Index(value = ["timestamp"]),
    ],
)
data class CallLogEntity(
    @PrimaryKey val itemId: String,
    val number: String,
    val normalizedNumber: String,
    val contactName: String? = null,
    val timestamp: Long,
    val durationSec: Long,
    /** 1 = incoming, 2 = outgoing, 3 = missed, 4 = voicemail, 5 = rejected, 6 = blocked */
    val callType: Int,
    val isRead: Boolean = true,
    val originDeviceId: String = "",
    val deleted: Boolean = false,
    val updatedAt: Long = timestamp,
)

@Entity(
    tableName = "contacts",
    indices = [Index(value = ["displayName"])],
)
data class ContactEntity(
    @PrimaryKey val itemId: String,
    val lookupKey: String,
    val displayName: String,
    /** JSON-encoded List<ContactPhoneDto> */
    val phonesJson: String = "[]",
    /** JSON-encoded List<String> */
    val emailsJson: String = "[]",
    val organization: String? = null,
    val note: String? = null,
    val originDeviceId: String = "",
    val deleted: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "devices")
data class DeviceEntity(
    @PrimaryKey val deviceId: String,
    val name: String,
    val platform: String,
    val online: Boolean,
    val isCurrent: Boolean,
    val lastSeenAt: Long,
    val revokedAt: Long? = null,
)

/** Persistent outbox of E2EE items awaiting batched push to Cloudflare UserVault. */
@Entity(tableName = "sync_outbox")
data class SyncOutboxEntity(
    @PrimaryKey val itemId: String,
    val kind: String, // call | sms | contact
    val payloadJson: String,
    val clientTimestamp: Long,
    val deleted: Boolean = false,
    val queuedAt: Long = System.currentTimeMillis(),
)
