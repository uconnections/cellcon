package com.uconnection.cellcon.backup

import com.uconnection.cellcon.data.local.CallLogEntity
import com.uconnection.cellcon.data.local.ContactEntity
import com.uconnection.cellcon.data.local.SmsMessageEntity
import com.uconnection.cellcon.data.remote.ContactPhoneDto
import kotlinx.serialization.Serializable

data class BackupBundle(
    val sms: List<SmsMessageEntity> = emptyList(),
    val calls: List<CallLogEntity> = emptyList(),
    val contacts: List<ContactEntity> = emptyList(),
)

@Serializable
data class JsonBackupDocument(
    val formatVersion: Int = 2,
    val exportedAt: Long,
    val sms: List<JsonSmsRecord> = emptyList(),
    val calls: List<JsonCallRecord> = emptyList(),
    val contacts: List<JsonContactRecord> = emptyList(),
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
data class JsonContactRecord(
    val lookupKey: String,
    val displayName: String,
    val phones: List<ContactPhoneDto> = emptyList(),
    val emails: List<String> = emptyList(),
    val organization: String? = null,
    val note: String? = null,
    val updatedAt: Long,
)
