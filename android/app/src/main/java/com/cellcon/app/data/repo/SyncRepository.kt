package com.cellcon.app.data.repo

import com.cellcon.app.crypto.E2eeCrypto
import com.cellcon.app.crypto.KeyStoreVault
import com.cellcon.app.data.local.AnnotationEntity
import com.cellcon.app.data.local.CallLogEntity
import com.cellcon.app.data.local.CellConDatabase
import com.cellcon.app.data.local.DeviceEntity
import com.cellcon.app.data.local.RemoteCommandEntity
import com.cellcon.app.data.local.SmsMessageEntity
import com.cellcon.app.data.local.SyncOutboxEntity
import com.cellcon.app.data.remote.AckCommandRequest
import com.cellcon.app.data.remote.AnnotationPayload
import com.cellcon.app.data.remote.CallPayload
import com.cellcon.app.data.remote.CellConApi
import com.cellcon.app.data.remote.CommandPayload
import com.cellcon.app.data.remote.CommandResultPayload
import com.cellcon.app.data.remote.CreateCommandRequest
import com.cellcon.app.data.remote.RemoteCommandDto
import com.cellcon.app.data.remote.SmsPayload
import com.cellcon.app.data.remote.SyncItemDto
import com.cellcon.app.data.remote.SyncPushItemDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.util.UUID

object PhoneNormalizer {
    /** Keeps leading '+' if present and digits only; compares last 10 digits for local/intl match. */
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
    val annotationsFlow: Flow<List<AnnotationEntity>> = db.annotationDao().observeAll()
    val devicesFlow: Flow<List<DeviceEntity>> = db.deviceDao().observeAll()
    val commandsFlow: Flow<List<RemoteCommandEntity>> = db.remoteCommandDao().observeAll()
    val pendingOutboxCount: Flow<Int> = db.syncOutboxDao().observeCount()

    // ---- Local ingest + enqueue E2EE sync ----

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
                        simSlot = m.simSlot,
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
                        simSlot = c.simSlot,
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

    suspend fun saveAnnotation(
        targetNumber: String,
        labels: List<String>,
        note: String,
        isUnread: Boolean,
        followUp: Boolean,
        pinned: Boolean,
    ) = withContext(Dispatchers.IO) {
        val norm = PhoneNormalizer.normalize(targetNumber)
        val itemId = E2eeCrypto.opaqueItemId("ann", norm)
        val now = System.currentTimeMillis()
        val cleanLabels = labels.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val entity = AnnotationEntity(
            targetKey = norm,
            itemId = itemId,
            labelsCsv = cleanLabels.joinToString(","),
            note = note.trim(),
            isUnread = isUnread,
            followUp = followUp,
            pinned = pinned,
            updatedAt = now,
            originDeviceId = vault.deviceId.orEmpty(),
        )
        db.annotationDao().upsert(entity)
        val payload = AnnotationPayload(
            targetNumber = targetNumber,
            labels = cleanLabels,
            note = entity.note,
            isUnread = isUnread,
            followUp = followUp,
            pinned = pinned,
            updatedAt = now,
        )
        db.syncOutboxDao().enqueue(
            SyncOutboxEntity(
                itemId = itemId,
                kind = "annotation",
                payloadJson = api.json.encodeToString(payload),
                clientTimestamp = now,
            )
        )
    }

    suspend fun markThreadRead(targetNumber: String) = withContext(Dispatchers.IO) {
        val norm = PhoneNormalizer.normalize(targetNumber)
        db.smsDao().markThreadRead(norm)
        db.callLogDao().markThreadRead(norm)
        val existing = db.annotationDao().getByKey(norm)
        if (existing != null && existing.isUnread) {
            saveAnnotation(
                targetNumber = targetNumber,
                labels = existing.labelsCsv.split(",").filter { it.isNotBlank() },
                note = existing.note,
                isUnread = false,
                followUp = existing.followUp,
                pinned = existing.pinned,
            )
        }
    }

    // ---- Push & Pull E2EE Sync ----

    suspend fun flushOutbox(): Int = withContext(Dispatchers.IO) {
        val amk = vault.amkBytes ?: return@withContext 0
        val accountId = vault.accountId ?: return@withContext 0
        var totalPushed = 0
        while (true) {
            val batch = db.syncOutboxDao().getBatch(100)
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
                                    simSlot = p.simSlot,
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
                                    simSlot = p.simSlot,
                                    originDeviceId = item.originDeviceId,
                                    deleted = item.deleted,
                                    updatedAt = item.clientTimestamp,
                                )
                            )
                        }
                    }
                    "annotation" -> {
                        val p = api.json.decodeFromString<AnnotationPayload>(plainJson)
                        val norm = PhoneNormalizer.normalize(p.targetNumber)
                        val existing = db.annotationDao().getByKey(norm)
                        if (existing == null || p.updatedAt >= existing.updatedAt) {
                            db.annotationDao().upsert(
                                AnnotationEntity(
                                    targetKey = norm,
                                    itemId = item.itemId,
                                    labelsCsv = p.labels.joinToString(","),
                                    note = p.note,
                                    isUnread = p.isUnread,
                                    followUp = p.followUp,
                                    pinned = p.pinned,
                                    updatedAt = p.updatedAt,
                                    originDeviceId = item.originDeviceId,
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

    // ---- Devices ----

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

    // ---- Remote Commands (E2EE) ----

    suspend fun sendRemoteCommand(
        targetDeviceId: String,
        commandType: String,
        targetNumber: String = "",
        messageBody: String = "",
    ): RemoteCommandEntity = withContext(Dispatchers.IO) {
        val amk = vault.amkBytes ?: error("Missing AMK")
        val accountId = vault.accountId ?: error("Not signed in")
        val commandId = "cmd_${UUID.randomUUID().toString().replace("-", "")}"
        val payloadJson = api.json.encodeToString(CommandPayload(targetNumber, messageBody))
        val envelope = E2eeCrypto.encryptCommandPayload(
            amk = amk,
            accountId = accountId,
            commandId = commandId,
            commandType = commandType,
            jsonUtf8 = payloadJson,
            keyVersion = vault.keyVersion,
        )
        val dto = api.createCommand(
            CreateCommandRequest(
                commandId = commandId,
                targetDeviceId = targetDeviceId,
                commandType = commandType,
                envelope = envelope,
                expiresAt = System.currentTimeMillis() + 5 * 60_000L,
            )
        )
        val entity = decryptCommandDto(dto)
        db.remoteCommandDao().upsert(entity)
        entity
    }

    suspend fun refreshCommands() = withContext(Dispatchers.IO) {
        val res = api.listCommands(scope = "all")
        val entities = res.commands.map { decryptCommandDto(it) }
        db.remoteCommandDao().upsertAll(entities)
    }

    suspend fun ingestRemoteCommand(dto: RemoteCommandDto): RemoteCommandEntity =
        withContext(Dispatchers.IO) {
            val entity = decryptCommandDto(dto)
            db.remoteCommandDao().upsert(entity)
            entity
        }

    suspend fun acknowledgeCommand(
        commandId: String,
        status: String,
        ok: Boolean,
        message: String,
    ) = withContext(Dispatchers.IO) {
        val amk = vault.amkBytes ?: return@withContext
        val accountId = vault.accountId ?: return@withContext
        val resultJson = api.json.encodeToString(CommandResultPayload(ok = ok, message = message))
        val resEnv = E2eeCrypto.encryptCommandResult(
            amk = amk,
            accountId = accountId,
            commandId = commandId,
            jsonUtf8 = resultJson,
            keyVersion = vault.keyVersion,
        )
        val updated = api.ackCommand(commandId, AckCommandRequest(status = status, resultEnvelope = resEnv))
        db.remoteCommandDao().upsert(decryptCommandDto(updated))
    }

    private fun decryptCommandDto(dto: RemoteCommandDto): RemoteCommandEntity {
        val amk = vault.amkBytes
        val accountId = vault.accountId
        var targetNumber = ""
        var messageBody = ""
        var resultMessage: String? = null
        if (amk != null && accountId != null) {
            runCatching {
                val plain = E2eeCrypto.decryptCommandPayload(
                    amk, accountId, dto.commandId, dto.commandType, dto.envelope
                )
                val p = api.json.decodeFromString<CommandPayload>(plain)
                targetNumber = p.targetNumber
                messageBody = p.messageBody
            }
            dto.resultEnvelope?.let { rEnv ->
                runCatching {
                    val plain = E2eeCrypto.decryptCommandResult(amk, accountId, dto.commandId, rEnv)
                    val r = api.json.decodeFromString<CommandResultPayload>(plain)
                    resultMessage = r.message
                }
            }
        }
        return RemoteCommandEntity(
            commandId = dto.commandId,
            sourceDeviceId = dto.sourceDeviceId,
            targetDeviceId = dto.targetDeviceId,
            commandType = dto.commandType,
            status = dto.status,
            targetNumber = targetNumber,
            messageBody = messageBody,
            resultMessage = resultMessage,
            createdAt = dto.createdAt,
            updatedAt = dto.updatedAt,
            expiresAt = dto.expiresAt,
        )
    }
}
