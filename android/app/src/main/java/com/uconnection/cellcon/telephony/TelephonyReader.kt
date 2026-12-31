package com.uconnection.cellcon.telephony

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import androidx.core.content.ContextCompat
import com.uconnection.cellcon.crypto.E2eeCrypto
import com.uconnection.cellcon.data.local.CallLogEntity
import com.uconnection.cellcon.data.local.SmsMessageEntity
import com.uconnection.cellcon.data.repo.PhoneNormalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class TelephonyReader(private val context: Context) {

    fun hasSmsPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED

    fun hasCallLogPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) ==
            PackageManager.PERMISSION_GRANTED

    fun hasContactsPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    suspend fun readSmsSince(sinceMs: Long, limit: Int = 2000): List<SmsMessageEntity> =
        withContext(Dispatchers.IO) {
            if (!hasSmsPermission()) return@withContext emptyList()
            val results = mutableListOf<SmsMessageEntity>()
            val projection = arrayOf(
                Telephony.Sms._ID,
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE,
                Telephony.Sms.TYPE,
                Telephony.Sms.READ,
            )
            val selection = "${Telephony.Sms.DATE} > ?"
            val selectionArgs = arrayOf(sinceMs.toString())
            // Android 11+ ContentProviders reject SQL LIMIT tokens inside sortOrder.
            val sortOrder = "${Telephony.Sms.DATE} ASC"

            val contactCache = mutableMapOf<String, String?>()

            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder,
            )?.use { cursor ->
                val idxAddr = cursor.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
                val idxBody = cursor.getColumnIndexOrThrow(Telephony.Sms.BODY)
                val idxDate = cursor.getColumnIndexOrThrow(Telephony.Sms.DATE)
                val idxType = cursor.getColumnIndexOrThrow(Telephony.Sms.TYPE)
                val idxRead = cursor.getColumnIndexOrThrow(Telephony.Sms.READ)

                while (cursor.moveToNext() && results.size < limit) {
                    val address = cursor.getString(idxAddr).orEmpty().ifBlank { "Unknown" }
                    val body = cursor.getString(idxBody).orEmpty()
                    val date = cursor.getLong(idxDate)
                    val type = cursor.getInt(idxType)
                    val isRead = cursor.getInt(idxRead) == 1
                    val norm = PhoneNormalizer.normalize(address)
                    val contactName = contactCache.getOrPut(norm) { lookupContactName(address) }
                    val canonical = "sms|$norm|$date|$type|${body.hashCode()}"
                    val itemId = E2eeCrypto.opaqueItemId("sms", canonical)

                    results.add(
                        SmsMessageEntity(
                            itemId = itemId,
                            address = address,
                            normalizedAddress = norm,
                            contactName = contactName,
                            body = body,
                            timestamp = date,
                            direction = type,
                            isRead = isRead,
                            updatedAt = date,
                        )
                    )
                }
            }
            results
        }

    suspend fun readCallsSince(sinceMs: Long, limit: Int = 2000): List<CallLogEntity> =
        withContext(Dispatchers.IO) {
            if (!hasCallLogPermission()) return@withContext emptyList()
            val results = mutableListOf<CallLogEntity>()
            val projection = arrayOf(
                CallLog.Calls.NUMBER,
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.DATE,
                CallLog.Calls.DURATION,
                CallLog.Calls.TYPE,
                CallLog.Calls.IS_READ,
            )
            val selection = "${CallLog.Calls.DATE} > ?"
            val selectionArgs = arrayOf(sinceMs.toString())
            // Android 11+ ContentProviders reject SQL LIMIT tokens inside sortOrder.
            val sortOrder = "${CallLog.Calls.DATE} ASC"

            val contactCache = mutableMapOf<String, String?>()

            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder,
            )?.use { cursor ->
                val idxNum = cursor.getColumnIndexOrThrow(CallLog.Calls.NUMBER)
                val idxName = cursor.getColumnIndexOrThrow(CallLog.Calls.CACHED_NAME)
                val idxDate = cursor.getColumnIndexOrThrow(CallLog.Calls.DATE)
                val idxDur = cursor.getColumnIndexOrThrow(CallLog.Calls.DURATION)
                val idxType = cursor.getColumnIndexOrThrow(CallLog.Calls.TYPE)
                val idxRead = cursor.getColumnIndexOrThrow(CallLog.Calls.IS_READ)

                while (cursor.moveToNext() && results.size < limit) {
                    val number = cursor.getString(idxNum).orEmpty().ifBlank { "Private" }
                    val cachedName = cursor.getString(idxName)
                    val date = cursor.getLong(idxDate)
                    val duration = cursor.getLong(idxDur)
                    val callType = cursor.getInt(idxType)
                    val isRead = cursor.getInt(idxRead) == 1
                    val norm = PhoneNormalizer.normalize(number)
                    val name = cachedName?.takeIf { it.isNotBlank() }
                        ?: contactCache.getOrPut(norm) { lookupContactName(number) }
                    val canonical = "call|$norm|$date|$callType|$duration"
                    val itemId = E2eeCrypto.opaqueItemId("call", canonical)

                    results.add(
                        CallLogEntity(
                            itemId = itemId,
                            number = number,
                            normalizedNumber = norm,
                            contactName = name,
                            timestamp = date,
                            durationSec = duration,
                            callType = callType,
                            isRead = isRead,
                            updatedAt = date,
                        )
                    )
                }
            }
            results
        }

    fun lookupContactName(phoneNumber: String): String? {
        if (!hasContactsPermission() || phoneNumber.isBlank()) return null
        return runCatching {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(phoneNumber),
            )
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
    }
}
