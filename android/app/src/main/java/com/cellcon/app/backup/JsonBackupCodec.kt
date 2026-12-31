package com.cellcon.app.backup

import com.cellcon.app.crypto.E2eeCrypto
import com.cellcon.app.data.local.AnnotationEntity
import com.cellcon.app.data.local.CallLogEntity
import com.cellcon.app.data.local.SmsMessageEntity
import com.cellcon.app.data.repo.PhoneNormalizer
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.OutputStream

object JsonBackupCodec {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun export(bundle: BackupBundle, out: OutputStream) {
        val doc = JsonBackupDocument(
            formatVersion = 1,
            exportedAt = System.currentTimeMillis(),
            sms = bundle.sms.map {
                JsonSmsRecord(
                    address = it.address,
                    contactName = it.contactName,
                    body = it.body,
                    timestamp = it.timestamp,
                    direction = it.direction,
                    isRead = it.isRead,
                )
            },
            calls = bundle.calls.map {
                JsonCallRecord(
                    number = it.number,
                    contactName = it.contactName,
                    timestamp = it.timestamp,
                    durationSec = it.durationSec,
                    callType = it.callType,
                    isRead = it.isRead,
                )
            },
            annotations = bundle.annotations.map {
                JsonAnnotationRecord(
                    targetKey = it.targetKey,
                    labels = it.labelsCsv.split(",").filter { l -> l.isNotBlank() },
                    note = it.note,
                    isUnread = it.isUnread,
                    followUp = it.followUp,
                    pinned = it.pinned,
                    updatedAt = it.updatedAt,
                )
            },
        )
        out.write(json.encodeToString(doc).toByteArray(Charsets.UTF_8))
        out.flush()
    }

    fun import(input: InputStream): BackupBundle {
        val raw = input.bufferedReader(Charsets.UTF_8).readText()
        val doc = json.decodeFromString<JsonBackupDocument>(raw)
        val sms = doc.sms.map {
            val norm = PhoneNormalizer.normalize(it.address)
            SmsMessageEntity(
                itemId = E2eeCrypto.opaqueItemId("sms", "sms|$norm|${it.timestamp}|${it.direction}|${it.body.hashCode()}"),
                address = it.address,
                normalizedAddress = norm,
                contactName = it.contactName,
                body = it.body,
                timestamp = it.timestamp,
                direction = it.direction,
                isRead = it.isRead,
                updatedAt = it.timestamp,
            )
        }
        val calls = doc.calls.map {
            val norm = PhoneNormalizer.normalize(it.number)
            CallLogEntity(
                itemId = E2eeCrypto.opaqueItemId("call", "call|$norm|${it.timestamp}|${it.callType}|${it.durationSec}"),
                number = it.number,
                normalizedNumber = norm,
                contactName = it.contactName,
                timestamp = it.timestamp,
                durationSec = it.durationSec,
                callType = it.callType,
                isRead = it.isRead,
                updatedAt = it.timestamp,
            )
        }
        val annotations = doc.annotations.map {
            val norm = PhoneNormalizer.normalize(it.targetKey)
            AnnotationEntity(
                targetKey = norm,
                itemId = E2eeCrypto.opaqueItemId("ann", norm),
                labelsCsv = it.labels.joinToString(","),
                note = it.note,
                isUnread = it.isUnread,
                followUp = it.followUp,
                pinned = it.pinned,
                updatedAt = it.updatedAt,
            )
        }
        return BackupBundle(sms = sms, calls = calls, annotations = annotations)
    }
}
