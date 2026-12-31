package com.cellcon.app.data.local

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
    /** 1 = inbox (received), 2 = sent, 3 = draft, 4 = outbox, 5 = failed */
    val direction: Int,
    val isRead: Boolean = false,
    val simSlot: Int = 0,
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
    val simSlot: Int = 0,
    val originDeviceId: String = "",
    val deleted: Boolean = false,
    val updatedAt: Long = timestamp,
)

/**
 * Shared per-thread/contact annotation synced across all devices via E2EE.
 * Uses normalized phone number as key (`targetKey`) and deterministic opaque itemId.
 */
@Entity(
    tableName = "thread_annotations",
    indices = [Index(value = ["followUp"]), Index(value = ["isUnread"])],
)
data class AnnotationEntity(
    @PrimaryKey val targetKey: String, // normalized phone number
    val itemId: String,
    val labelsCsv: String = "",
    val note: String = "",
    val isUnread: Boolean = false,
    val followUp: Boolean = false,
    val pinned: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis(),
    val originDeviceId: String = "",
)

@Entity(tableName = "remote_commands")
data class RemoteCommandEntity(
    @PrimaryKey val commandId: String,
    val sourceDeviceId: String,
    val targetDeviceId: String,
    val commandType: String, // send_sms | place_call | sync_now
    val status: String,      // pending | delivered | executing | completed | failed | rejected | cancelled
    val targetNumber: String = "",
    val messageBody: String = "",
    val resultMessage: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val expiresAt: Long,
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

/** Persistent outbox of E2EE items awaiting upload to the sync server. */
@Entity(tableName = "sync_outbox")
data class SyncOutboxEntity(
    @PrimaryKey val itemId: String,
    val kind: String, // sms | call | annotation | thread_meta
    val payloadJson: String,
    val clientTimestamp: Long,
    val deleted: Boolean = false,
    val attempts: Int = 0,
    val queuedAt: Long = System.currentTimeMillis(),
)
