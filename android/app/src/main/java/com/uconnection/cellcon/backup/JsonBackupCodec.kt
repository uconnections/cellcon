package com.uconnection.cellcon.backup

import com.uconnection.cellcon.crypto.E2eeCrypto
import com.uconnection.cellcon.data.local.CallLogEntity
import com.uconnection.cellcon.data.local.ContactEntity
import com.uconnection.cellcon.data.local.SmsMessageEntity
import com.uconnection.cellcon.data.remote.ContactPhoneDto
import com.uconnection.cellcon.data.repo.PhoneNormalizer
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
            formatVersion = 2,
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
            contacts = bundle.contacts.map { c ->
                val phones = runCatching {
                    json.decodeFromString<List<ContactPhoneDto>>(c.phonesJson)
                }.getOrDefault(emptyList())
                val emails = runCatching {
                    json.decodeFromString<List<String>>(c.emailsJson)
                }.getOrDefault(emptyList())
                JsonContactRecord(
                    lookupKey = c.lookupKey,
                    displayName = c.displayName,
                    phones = phones,
                    emails = emails,
                    organization = c.organization,
                    note = c.note,
                    updatedAt = c.updatedAt,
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
        val contacts = doc.contacts.map { c ->
            ContactEntity(
                itemId = E2eeCrypto.opaqueItemId("cnt", "contact|${c.lookupKey}"),
                lookupKey = c.lookupKey,
                displayName = c.displayName,
                phonesJson = json.encodeToString(c.phones),
                emailsJson = json.encodeToString(c.emails),
                organization = c.organization,
                note = c.note,
                updatedAt = c.updatedAt,
            )
        }
        return BackupBundle(sms = sms, calls = calls, contacts = contacts)
    }
}
