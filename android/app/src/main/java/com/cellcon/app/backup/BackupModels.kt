package com.cellcon.app.backup

import com.cellcon.app.data.local.AnnotationEntity
import com.cellcon.app.data.local.CallLogEntity
import com.cellcon.app.data.local.SmsMessageEntity
import kotlinx.serialization.Serializable

data class BackupBundle(
    val sms: List<SmsMessageEntity> = emptyList(),
    val calls: List<CallLogEntity> = emptyList(),
    val annotations: List<AnnotationEntity> = emptyList(),
)

@Serializable
data class JsonBackupDocument(
    val formatVersion: Int = 1,
    val exportedAt: Long,
    val sms: List<JsonSmsRecord> = emptyList(),
    val calls: List<JsonCallRecord> = emptyList(),
    val annotations: List<JsonAnnotationRecord> = emptyList(),
)

@Serializable
data class JsonSmsRecord(
    val address: String,
    val contactName: String? = null,
    val body: String,
    val timestamp: Long,
    val direction: Int,
    val isRead: Boolean = false,
)

@Serializable
data class JsonCallRecord(
    val number: String,
    val contactName: String? = null,
    val timestamp: Long,
    val durationSec: Long,
    val callType: Int,
    val isRead: Boolean = true,
)

@Serializable
data class JsonAnnotationRecord(
    val targetKey: String,
    val labels: List<String> = emptyList(),
    val note: String = "",
    val isUnread: Boolean = false,
    val followUp: Boolean = false,
    val pinned: Boolean = false,
    val updatedAt: Long,
)
