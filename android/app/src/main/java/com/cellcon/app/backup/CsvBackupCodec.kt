package com.cellcon.app.backup

import com.cellcon.app.crypto.E2eeCrypto
import com.cellcon.app.data.local.CallLogEntity
import com.cellcon.app.data.local.SmsMessageEntity
import com.cellcon.app.data.repo.PhoneNormalizer
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter

/**
 * Unified RFC 4180 CSV export/import covering both SMS messages and call logs.
 * Header: record_type,address,contact_name,timestamp_ms,direction_or_call_type,duration_sec,is_read,body
 */
object CsvBackupCodec {
    private const val HEADER = "record_type,address,contact_name,timestamp_ms,direction_or_call_type,duration_sec,is_read,body"

    fun export(bundle: BackupBundle, out: OutputStream) {
        val writer = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8))
        writer.write(HEADER)
        writer.newLine()
        for (m in bundle.sms) {
            writer.write(
                listOf(
                    "sms",
                    m.address,
                    m.contactName.orEmpty(),
                    m.timestamp.toString(),
                    m.direction.toString(),
                    "0",
                    if (m.isRead) "1" else "0",
                    m.body,
                ).joinToString(",") { escape(it) }
            )
            writer.newLine()
        }
        for (c in bundle.calls) {
            writer.write(
                listOf(
                    "call",
                    c.number,
                    c.contactName.orEmpty(),
                    c.timestamp.toString(),
                    c.callType.toString(),
                    c.durationSec.toString(),
                    if (c.isRead) "1" else "0",
                    "",
                ).joinToString(",") { escape(it) }
            )
            writer.newLine()
        }
        writer.flush()
    }

    fun import(input: InputStream): BackupBundle {
        val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
        val text = reader.readText()
        val rows = parseCsv(text)
        if (rows.isEmpty()) return BackupBundle()

        val smsList = mutableListOf<SmsMessageEntity>()
        val callList = mutableListOf<CallLogEntity>()
        val startIdx = if (rows.first().firstOrNull() == "record_type") 1 else 0

        for (i in startIdx until rows.size) {
            val cols = rows[i]
            if (cols.size < 7) continue
            val kind = cols[0].trim().lowercase()
            val address = cols[1].ifBlank { "Unknown" }
            val contactName = cols[2].takeIf { it.isNotBlank() }
            val ts = cols[3].toLongOrNull() ?: continue
            val type = cols[4].toIntOrNull() ?: 1
            val duration = cols[5].toLongOrNull() ?: 0L
            val isRead = cols[6] == "1" || cols[6].equals("true", ignoreCase = true)
            val body = cols.getOrNull(7).orEmpty()
            val norm = PhoneNormalizer.normalize(address)

            when (kind) {
                "sms" -> smsList.add(
                    SmsMessageEntity(
                        itemId = E2eeCrypto.opaqueItemId("sms", "sms|$norm|$ts|$type|${body.hashCode()}"),
                        address = address,
                        normalizedAddress = norm,
                        contactName = contactName,
                        body = body,
                        timestamp = ts,
                        direction = type,
                        isRead = isRead,
                        updatedAt = ts,
                    )
                )
                "call" -> callList.add(
                    CallLogEntity(
                        itemId = E2eeCrypto.opaqueItemId("call", "call|$norm|$ts|$type|$duration"),
                        number = address,
                        normalizedNumber = norm,
                        contactName = contactName,
                        timestamp = ts,
                        durationSec = duration,
                        callType = type,
                        isRead = isRead,
                        updatedAt = ts,
                    )
                )
            }
        }
        return BackupBundle(sms = smsList, calls = callList)
    }

    private fun escape(value: String): String {
        val needsQuote = value.contains(',') || value.contains('"') || value.contains('\n') || value.contains('\r')
        return if (needsQuote) {
            "\"" + value.replace("\"", "\"\"") + "\""
        } else {
            value
        }
    }

    private fun parseCsv(input: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        val currentRow = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < input.length && input[i + 1] == '"') {
                        field.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    field.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    ',' -> {
                        currentRow.add(field.toString())
                        field.clear()
                    }
                    '\n' -> {
                        currentRow.add(field.toString())
                        field.clear()
                        if (currentRow.any { it.isNotEmpty() }) rows.add(currentRow.toList())
                        currentRow.clear()
                    }
                    '\r' -> Unit
                    else -> field.append(ch)
                }
            }
            i++
        }
        if (field.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow.add(field.toString())
            if (currentRow.any { it.isNotEmpty() }) rows.add(currentRow.toList())
        }
        return rows
    }
}
