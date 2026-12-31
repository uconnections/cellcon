package com.cellcon.app.backup

import android.util.Xml
import com.cellcon.app.crypto.E2eeCrypto
import com.cellcon.app.data.local.CallLogEntity
import com.cellcon.app.data.local.SmsMessageEntity
import com.cellcon.app.data.repo.PhoneNormalizer
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.io.OutputStream

/**
 * Compatible with the widely used Android "SMS Backup & Restore" XML format
 * (<smses> with <sms .../> elements and <calls> with <call .../> elements).
 */
object XmlBackupCodec {

    fun export(bundle: BackupBundle, out: OutputStream) {
        val serializer = Xml.newSerializer()
        serializer.setOutput(out, "UTF-8")
        serializer.startDocument("UTF-8", true)
        serializer.text("\n")

        serializer.startTag("", "smses")
        serializer.attribute("", "count", bundle.sms.size.toString())
        serializer.text("\n")
        for (m in bundle.sms) {
            serializer.startTag("", "sms")
            serializer.attribute("", "protocol", "0")
            serializer.attribute("", "address", m.address)
            serializer.attribute("", "date", m.timestamp.toString())
            serializer.attribute("", "type", m.direction.toString())
            serializer.attribute("", "body", m.body)
            serializer.attribute("", "read", if (m.isRead) "1" else "0")
            serializer.attribute("", "contact_name", m.contactName ?: "(Unknown)")
            serializer.endTag("", "sms")
            serializer.text("\n")
        }
        serializer.startTag("", "calls")
        serializer.attribute("", "count", bundle.calls.size.toString())
        serializer.text("\n")
        for (c in bundle.calls) {
            serializer.startTag("", "call")
            serializer.attribute("", "number", c.number)
            serializer.attribute("", "date", c.timestamp.toString())
            serializer.attribute("", "duration", c.durationSec.toString())
            serializer.attribute("", "type", c.callType.toString())
            serializer.attribute("", "contact_name", c.contactName ?: "(Unknown)")
            serializer.endTag("", "call")
            serializer.text("\n")
        }
        serializer.endTag("", "calls")
        serializer.text("\n")
        serializer.endTag("", "smses")
        serializer.endDocument()
        out.flush()
    }

    fun import(input: InputStream): BackupBundle {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(input, "UTF-8")

        val smsList = mutableListOf<SmsMessageEntity>()
        val callList = mutableListOf<CallLogEntity>()

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            if (eventType == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "sms" -> {
                        val address = parser.getAttributeValue(null, "address").orEmpty().ifBlank { "Unknown" }
                        val body = parser.getAttributeValue(null, "body").orEmpty()
                        val date = parser.getAttributeValue(null, "date")?.toLongOrNull() ?: 0L
                        val type = parser.getAttributeValue(null, "type")?.toIntOrNull() ?: 1
                        val read = parser.getAttributeValue(null, "read") == "1"
                        val name = parser.getAttributeValue(null, "contact_name")
                            ?.takeIf { it.isNotBlank() && it != "(Unknown)" }
                        val norm = PhoneNormalizer.normalize(address)
                        val itemId = E2eeCrypto.opaqueItemId("sms", "sms|$norm|$date|$type|${body.hashCode()}")
                        smsList.add(
                            SmsMessageEntity(
                                itemId = itemId,
                                address = address,
                                normalizedAddress = norm,
                                contactName = name,
                                body = body,
                                timestamp = date,
                                direction = type,
                                isRead = read,
                                updatedAt = date,
                            )
                        )
                    }
                    "call" -> {
                        val number = parser.getAttributeValue(null, "number").orEmpty().ifBlank { "Private" }
                        val date = parser.getAttributeValue(null, "date")?.toLongOrNull() ?: 0L
                        val duration = parser.getAttributeValue(null, "duration")?.toLongOrNull() ?: 0L
                        val type = parser.getAttributeValue(null, "type")?.toIntOrNull() ?: 1
                        val name = parser.getAttributeValue(null, "contact_name")
                            ?.takeIf { it.isNotBlank() && it != "(Unknown)" }
                        val norm = PhoneNormalizer.normalize(number)
                        val itemId = E2eeCrypto.opaqueItemId("call", "call|$norm|$date|$type|$duration")
                        callList.add(
                            CallLogEntity(
                                itemId = itemId,
                                number = number,
                                normalizedNumber = norm,
                                contactName = name,
                                timestamp = date,
                                durationSec = duration,
                                callType = type,
                                updatedAt = date,
                            )
                        )
                    }
                }
            }
            eventType = parser.next()
        }
        return BackupBundle(sms = smsList, calls = callList)
    }
}
