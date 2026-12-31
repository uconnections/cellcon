package com.uconnection.cellcon.data.repo

import com.uconnection.cellcon.crypto.E2eeCrypto
import com.uconnection.cellcon.crypto.KeyStoreVault
import com.uconnection.cellcon.data.local.CallLogEntity
import com.uconnection.cellcon.data.local.CellConDatabase
import com.uconnection.cellcon.data.local.ContactEntity
import com.uconnection.cellcon.data.local.DeviceEntity
import com.uconnection.cellcon.data.local.SmsMessageEntity
import com.uconnection.cellcon.data.local.SyncOutboxEntity
import com.uconnection.cellcon.data.remote.CallPayload
import com.uconnection.cellcon.data.remote.CellConApi
import com.uconnection.cellcon.data.remote.ContactPayload
import com.uconnection.cellcon.data.remote.ContactPhoneDto
import com.uconnection.cellcon.data.remote.SmsPayload
import com.uconnection.cellcon.data.remote.SyncItemDto
import com.uconnection.cellcon.data.remote.SyncPushItemDto
import com.uconnection.cellcon.data.remote.VaultStatsResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

object PhoneNormalizer {
    fun normalize(raw: String): String {
        val cleaned = raw.trim().filter { it.isDigit() || it == '+' }
        if (cleaned.isEmpty()) return "unknown"
        val digits = cleaned.filter { it.isDigit() }
        return if (digits.length >= 10) digits.takeLast(10) else cleaned.lowercase()
    }
}

class SyncRepository(
    private val vault: KeyStoreVault,
    private val api: CellConApi,
    private val db: CellConDatabase,
) {
    val smsFlow: Flow<List<SmsMessageEntity>> = db.smsDao().observeAll()
    val callsFlow: Flow<List<CallLogEntity>> = db.callLogDao().observeAll()
    val contactsFlow: Flow<List<ContactEntity>> = db.contactDao().observeAll()
    val devicesFlow: Flow<List<DeviceEntity>> = db.deviceDao().observeAll()
    val pendingOutboxCount: Flow<Int> = db.syncOutboxDao().observeCount()

    // ---- Ingest read-only deltas into local Room DB + E2EE outbox ----

    suspend fun ingestSmsBatch(messages: List<SmsMessageEntity>, enqueueSync: Boolean = true) =
        withContext(Dispatchers.IO) {
            if (messages.isEmpty()) return@withContext
            val origin = vault.deviceId.orEmpty()
            val entities = messages.map { if (it.originDeviceId.isEmpty()) it.copy(originDeviceId = origin) else it }
            db.smsDao().upsertAll(entities)
            if (enqueueSync) {
                val outbox = entities.map { m ->
                    val payload = SmsPayload(
                        address = m.address,
                        contactName = m.contactName,
                        body = m.body,
                        timestamp = m.timestamp,
                        direction = m.direction,
                        isRead = m.isRead,
                    )
                    SyncOutboxEntity(
                        itemId = m.itemId,
                        kind = "sms",
                        payloadJson = api.json.encodeToString(payload),
                        clientTimestamp = m.updatedAt,
                        deleted = m.deleted,
                    )
                }
                db.syncOutboxDao().enqueueAll(outbox)
            }
        }

    suspend fun ingestCallBatch(calls: List<CallLogEntity>, enqueueSync: Boolean = true) =
        withContext(Dispatchers.IO) {
            if (calls.isEmpty()) return@withContext
            val origin = vault.deviceId.orEmpty()
            val entities = calls.map { if (it.originDeviceId.isEmpty()) it.copy(originDeviceId = origin) else it }
            db.callLogDao().upsertAll(entities)
            if (enqueueSync) {
                val outbox = entities.map { c ->
                    val payload = CallPayload(
                        number = c.number,
                        contactName = c.contactName,
                        timestamp = c.timestamp,
                        durationSec = c.durationSec,
                        callType = c.callType,
                        isRead = c.isRead,
                    )
                    SyncOutboxEntity(
                        itemId = c.itemId,
                        kind = "call",
                        payloadJson = api.json.encodeToString(payload),
                        clientTimestamp = c.updatedAt,
                        deleted = c.deleted,
                    )
                }
                db.syncOutboxDao().enqueueAll(outbox)
            }
        }

    suspend fun ingestContactsBatch(contacts: List<ContactEntity>, enqueueSync: Boolean = true) =
        withContext(Dispatchers.IO) {
            if (contacts.isEmpty()) return@withContext
            val origin = vault.deviceId.orEmpty()
            val entities = contacts.map { if (it.originDeviceId.isEmpty()) it.copy(originDeviceId = origin) else it }
            db.contactDao().upsertAll(entities)
            if (enqueueSync) {
                val outbox = entities.map { c ->
                    val phones = runCatching {
                        api.json.decodeFromString<List<ContactPhoneDto>>(c.phonesJson)
                    }.getOrDefault(emptyList())
                    val emails = runCatching {
                        api.json.decodeFromString<List<String>>(c.emailsJson)
                    }.getOrDefault(emptyList())
                    val payload = ContactPayload(
                        lookupKey = c.lookupKey,
                        displayName = c.displayName,
                        phones = phones,
                        emails = emails,
                        organization = c.organization,
                        note = c.note,
                        updatedAt = c.updatedAt,
                    )
                    SyncOutboxEntity(
                        itemId = c.itemId,
                        kind = "contact",
                        payloadJson = api.json.encodeToString(payload),
                        clientTimestamp = c.updatedAt,
                        deleted = c.deleted,
                    )
                }
                db.syncOutboxDao().enqueueAll(outbox)
            }
        }

    // ---- Batched E2EE Push & Delta Pull (single HTTPS request per coalesced flush!) ----

    suspend fun flushOutbox(): Int = withContext(Dispatchers.IO) {
        val amk = vault.amkBytes ?: return@withContext 0
        val accountId = vault.accountId ?: return@withContext 0
        var totalPushed = 0
        while (true) {
            val batch = db.syncOutboxDao().getBatch(200)
            if (batch.isEmpty()) break
            val pushDtos = batch.map { item ->
                val env = E2eeCrypto.encryptSyncPayload(
                    amk = amk,
                    accountId = accountId,
                    kind = item.kind,
                    itemId = item.itemId,
                    jsonUtf8 = item.payloadJson,
                    keyVersion = vault.keyVersion,
                )
                SyncPushItemDto(
                    itemId = item.itemId,
                    kind = item.kind,
                    clientTimestamp = item.clientTimestamp,
                    deleted = item.deleted,
                    keyVersion = vault.keyVersion,
                    envelope = env,
                )
            }
            api.pushSync(pushDtos)
            db.syncOutboxDao().deleteByIds(batch.map { it.itemId })
            totalPushed += batch.size
        }
        if (totalPushed > 0) {
            vault.lastBackupAtMs = System.currentTimeMillis()
        }
        totalPushed
    }

    suspend fun pullDeltas(): Int = withContext(Dispatchers.IO) {
        var totalPulled = 0
        while (true) {
            val res = api.pullSync(sinceSeq = vault.lastSyncSeq, limit = 200)
            if (res.items.isNotEmpty()) {
                applyRemoteSyncItems(res.items)
                totalPulled += res.items.size
            }
            if (res.nextSeq > vault.lastSyncSeq) {
                vault.lastSyncSeq = res.nextSeq
            }
            if (!res.hasMore) break
        }
        totalPulled
    }

    suspend fun applyRemoteSyncItems(items: List<SyncItemDto>) = withContext(Dispatchers.IO) {
        val amk = vault.amkBytes ?: return@withContext
        val accountId = vault.accountId ?: return@withContext

        for (item in items) {
            runCatching {
                val plainJson = E2eeCrypto.decryptSyncPayload(
                    amk = amk,
                    accountId = accountId,
                    kind = item.kind,
                    itemId = item.itemId,
                    envelope = item.envelope,
                )
                when (item.kind) {
                    "sms" -> {
                        val p = api.json.decodeFromString<SmsPayload>(plainJson)
                        val existing = db.smsDao().getById(item.itemId)
                        if (existing == null || item.clientTimestamp >= existing.updatedAt) {
                            db.smsDao().upsert(
                                SmsMessageEntity(
                                    itemId = item.itemId,
                                    address = p.address,
                                    normalizedAddress = PhoneNormalizer.normalize(p.address),
                                    contactName = p.contactName,
                                    body = p.body,
                                    timestamp = p.timestamp,
                                    direction = p.direction,
                                    isRead = p.isRead,
                                    originDeviceId = item.originDeviceId,
                                    deleted = item.deleted,
                                    updatedAt = item.clientTimestamp,
                                )
                            )
                        }
                    }
                    "call" -> {
                        val p = api.json.decodeFromString<CallPayload>(plainJson)
                        val existing = db.callLogDao().getById(item.itemId)
                        if (existing == null || item.clientTimestamp >= existing.updatedAt) {
                            db.callLogDao().upsert(
                                CallLogEntity(
                                    itemId = item.itemId,
                                    number = p.number,
                                    normalizedNumber = PhoneNormalizer.normalize(p.number),
                                    contactName = p.contactName,
                                    timestamp = p.timestamp,
                                    durationSec = p.durationSec,
                                    callType = p.callType,
                                    isRead = p.isRead,
                                    originDeviceId = item.originDeviceId,
                                    deleted = item.deleted,
                                    updatedAt = item.clientTimestamp,
                                )
                            )
                        }
                    }
                    "contact" -> {
                        val p = api.json.decodeFromString<ContactPayload>(plainJson)
                        val existing = db.contactDao().getById(item.itemId)
                        if (existing == null || p.updatedAt >= existing.updatedAt) {
                            db.contactDao().upsert(
                                ContactEntity(
                                    itemId = item.itemId,
                                    lookupKey = p.lookupKey,
                                    displayName = p.displayName,
                                    phonesJson = api.json.encodeToString(p.phones),
                                    emailsJson = api.json.encodeToString(p.emails),
                                    organization = p.organization,
                                    note = p.note,
                                    originDeviceId = item.originDeviceId,
                                    deleted = item.deleted,
                                    updatedAt = p.updatedAt,
                                )
                            )
                        }
                    }
                }
            }
            if (item.syncSeq > vault.lastSyncSeq) {
                vault.lastSyncSeq = item.syncSeq
            }
        }
    }

    suspend fun refreshVaultStats(): VaultStatsResponse = api.vaultStats()

    suspend fun refreshDevices() = withContext(Dispatchers.IO) {
        val res = api.listDevices()
        val entities = res.devices.map {
            DeviceEntity(
                deviceId = it.deviceId,
                name = it.name,
                platform = it.platform,
                online = it.online,
                isCurrent = it.isCurrent,
                lastSeenAt = it.lastSeenAt,
                revokedAt = it.revokedAt,
            )
        }
        db.deviceDao().clearAll()
        db.deviceDao().upsertAll(entities)
    }

    suspend fun revokeDevice(deviceId: String) {
        api.revokeDevice(deviceId)
        refreshDevices()
    }
}
