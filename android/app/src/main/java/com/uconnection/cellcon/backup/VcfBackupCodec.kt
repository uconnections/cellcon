package com.uconnection.cellcon.backup

import com.uconnection.cellcon.crypto.E2eeCrypto
import com.uconnection.cellcon.data.local.ContactEntity
import com.uconnection.cellcon.data.remote.ContactPhoneDto
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.OutputStream

/**
 * Standard vCard 3.0 (.vcf) exporter & importer for Contacts.
 * Keeps CellCon 100% read-only (no WRITE_CONTACTS permission needed!).
 */
object VcfBackupCodec {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun export(contacts: List<ContactEntity>, out: OutputStream) {
        val sb = StringBuilder()
        for (c in contacts) {
            val phones = runCatching {
                json.decodeFromString<List<ContactPhoneDto>>(c.phonesJson)
            }.getOrDefault(emptyList())
            val emails = runCatching {
                json.decodeFromString<List<String>>(c.emailsJson)
            }.getOrDefault(emptyList())

            sb.append("BEGIN:VCARD\r\n")
            sb.append("VERSION:3.0\r\n")
            sb.append("FN:").append(escapeVcard(c.displayName)).append("\r\n")
            sb.append("N:").append(escapeVcard(c.displayName)).append(";;;;\r\n")
            for (p in phones) {
                val typeTag = p.label.uppercase().filter { it.isLetter() }.ifBlank { "CELL" }
                sb.append("TEL;TYPE=").append(typeTag).append(":").append(p.number).append("\r\n")
            }
            for (e in emails) {
                sb.append("EMAIL:").append(e).append("\r\n")
            }
            c.organization?.takeIf { it.isNotBlank() }?.let {
                sb.append("ORG:").append(escapeVcard(it)).append("\r\n")
            }
            c.note?.takeIf { it.isNotBlank() }?.let {
                sb.append("NOTE:").append(escapeVcard(it)).append("\r\n")
            }
            sb.append("END:VCARD\r\n")
        }
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
        out.flush()
    }

    fun import(input: InputStream): List<ContactEntity> {
        val raw = input.bufferedReader(Charsets.UTF_8).readText()
        val unfolded = raw.replace("\r\n ", "").replace("\r\n\t", "").replace("\n ", "")
        val cards = unfolded.split("BEGIN:VCARD", ignoreCase = true).drop(1)
        val out = mutableListOf<ContactEntity>()
        val now = System.currentTimeMillis()

        for (card in cards) {
            var fn = ""
            val phones = mutableListOf<ContactPhoneDto>()
            val emails = mutableListOf<String>()
            var org: String? = null
            var note: String? = null

            for (rawLine in card.lines()) {
                val line = rawLine.trim()
                if (line.equals("END:VCARD", ignoreCase = true)) break
                val colonIdx = line.indexOf(':')
                if (colonIdx <= 0) continue
                val keyPart = line.substring(0, colonIdx).uppercase()
                val value = unescapeVcard(line.substring(colonIdx + 1).trim())

                when {
                    keyPart == "FN" || keyPart.startsWith("FN;") -> fn = value
                    keyPart == "N" || keyPart.startsWith("N;") -> {
                        if (fn.isBlank()) fn = value.replace(";", " ").trim()
                    }
                    keyPart == "TEL" || keyPart.startsWith("TEL;") -> {
                        val label = keyPart.substringAfter("TYPE=", "CELL").substringBefore(";")
                        if (value.isNotBlank()) phones.add(ContactPhoneDto(number = value, label = label))
                    }
                    keyPart == "EMAIL" || keyPart.startsWith("EMAIL;") -> {
                        if (value.isNotBlank()) emails.add(value)
                    }
                    keyPart == "ORG" || keyPart.startsWith("ORG;") -> {
                        org = value.takeIf { it.isNotBlank() }
                    }
                    keyPart == "NOTE" || keyPart.startsWith("NOTE;") -> {
                        note = value.takeIf { it.isNotBlank() }
                    }
                }
            }

            if (fn.isBlank() && phones.isEmpty()) continue
            val name = fn.ifBlank { phones.firstOrNull()?.number ?: "Unnamed" }
            val lookupKey = "vcf:${E2eeCrypto.sha256Hex("$name|${phones.joinToString(",") { it.number }}").take(16)}"
            out.add(
                ContactEntity(
                    itemId = E2eeCrypto.opaqueItemId("cnt", "contact|$lookupKey"),
                    lookupKey = lookupKey,
                    displayName = name,
                    phonesJson = json.encodeToString(phones),
                    emailsJson = json.encodeToString(emails),
                    organization = org,
                    note = note,
                    updatedAt = now,
                )
            )
        }
        return out
    }

    private fun escapeVcard(value: String): String =
        value.replace("\\", "\\\\").replace("\n", "\\n").replace(";", "\\;").replace(",", "\\,")

    private fun unescapeVcard(value: String): String =
        value.replace("\\n", "\n").replace("\\,", ",").replace("\\;", ";").replace("\\\\", "\\")
}
