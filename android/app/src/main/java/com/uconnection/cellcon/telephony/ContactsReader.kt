package com.uconnection.cellcon.telephony

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import com.uconnection.cellcon.crypto.E2eeCrypto
import com.uconnection.cellcon.data.local.ContactEntity
import com.uconnection.cellcon.data.remote.ContactPhoneDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Strictly read-only Android Contacts reader using delta timestamps
 * (CONTACT_LAST_UPDATED_TIMESTAMP) so only changed contacts are re-encrypted & synced.
 */
class ContactsReader(private val context: Context) {
    private val json = Json { encodeDefaults = true }

    fun hasContactsPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    suspend fun readContactsSince(sinceMs: Long, limit: Int = 2000): List<ContactEntity> =
        withContext(Dispatchers.IO) {
            if (!hasContactsPermission()) return@withContext emptyList()
            val contacts = mutableListOf<ContactEntity>()
            val projection = arrayOf(
                ContactsContract.Contacts._ID,
                ContactsContract.Contacts.LOOKUP_KEY,
                ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
                ContactsContract.Contacts.CONTACT_LAST_UPDATED_TIMESTAMP,
            )
            val selection = "${ContactsContract.Contacts.CONTACT_LAST_UPDATED_TIMESTAMP} > ?"
            val selectionArgs = arrayOf(sinceMs.toString())
            val sortOrder = "${ContactsContract.Contacts.CONTACT_LAST_UPDATED_TIMESTAMP} ASC"

            context.contentResolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder,
            )?.use { cursor ->
                val idxId = cursor.getColumnIndexOrThrow(ContactsContract.Contacts._ID)
                val idxLookup = cursor.getColumnIndexOrThrow(ContactsContract.Contacts.LOOKUP_KEY)
                val idxName = cursor.getColumnIndexOrThrow(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
                val idxUpdated = cursor.getColumnIndexOrThrow(
                    ContactsContract.Contacts.CONTACT_LAST_UPDATED_TIMESTAMP
                )

                while (cursor.moveToNext() && contacts.size < limit) {
                    val contactId = cursor.getLong(idxId)
                    val lookupKey = cursor.getString(idxLookup).orEmpty().ifBlank { "id:$contactId" }
                    val displayName = cursor.getString(idxName).orEmpty().ifBlank { "Unnamed" }
                    val updatedAt = cursor.getLong(idxUpdated)

                    val phones = readPhones(contactId)
                    val emails = readEmails(contactId)
                    val org = readOrganization(contactId)
                    val note = readNote(contactId)
                    val itemId = E2eeCrypto.opaqueItemId("cnt", "contact|$lookupKey")

                    contacts.add(
                        ContactEntity(
                            itemId = itemId,
                            lookupKey = lookupKey,
                            displayName = displayName,
                            phonesJson = json.encodeToString(phones),
                            emailsJson = json.encodeToString(emails),
                            organization = org,
                            note = note,
                            updatedAt = updatedAt.coerceAtLeast(1L),
                        )
                    )
                }
            }
            contacts
        }

    private fun readPhones(contactId: Long): List<ContactPhoneDto> {
        val out = mutableListOf<ContactPhoneDto>()
        val seen = mutableSetOf<String>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.TYPE,
                ContactsContract.CommonDataKinds.Phone.LABEL,
            ),
            "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?",
            arrayOf(contactId.toString()),
            null,
        )?.use { c ->
            while (c.moveToNext()) {
                val num = c.getString(0)?.trim().orEmpty()
                if (num.isEmpty() || !seen.add(num)) continue
                val type = c.getInt(1)
                val customLabel = c.getString(2)
                val label = ContactsContract.CommonDataKinds.Phone.getTypeLabel(
                    context.resources,
                    type,
                    customLabel,
                ).toString()
                out.add(ContactPhoneDto(number = num, label = label))
            }
        }
        return out
    }

    private fun readEmails(contactId: Long): List<String> {
        val out = mutableListOf<String>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Email.ADDRESS),
            "${ContactsContract.CommonDataKinds.Email.CONTACT_ID} = ?",
            arrayOf(contactId.toString()),
            null,
        )?.use { c ->
            while (c.moveToNext()) {
                val email = c.getString(0)?.trim().orEmpty()
                if (email.isNotEmpty() && !out.contains(email)) out.add(email)
            }
        }
        return out
    }

    private fun readOrganization(contactId: Long): String? {
        return context.contentResolver.query(
            ContactsContract.Data.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Organization.COMPANY),
            "${ContactsContract.Data.CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
            arrayOf(contactId.toString(), ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE),
            null,
        )?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null
        }
    }

    private fun readNote(contactId: Long): String? {
        return context.contentResolver.query(
            ContactsContract.Data.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Note.NOTE),
            "${ContactsContract.Data.CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
            arrayOf(contactId.toString(), ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE),
            null,
        )?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null
        }
    }
}
