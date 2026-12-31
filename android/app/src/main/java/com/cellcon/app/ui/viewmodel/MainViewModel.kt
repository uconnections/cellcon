package com.cellcon.app.ui.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.cellcon.app.CellConApp
import com.cellcon.app.backup.BackupBundle
import com.cellcon.app.backup.CsvBackupCodec
import com.cellcon.app.backup.JsonBackupCodec
import com.cellcon.app.backup.XmlBackupCodec
import com.cellcon.app.crypto.E2eeCrypto
import com.cellcon.app.data.local.AnnotationEntity
import com.cellcon.app.data.local.CallLogEntity
import com.cellcon.app.data.local.DeviceEntity
import com.cellcon.app.data.local.RemoteCommandEntity
import com.cellcon.app.data.local.SmsMessageEntity
import com.cellcon.app.data.remote.BackupChunkDto
import com.cellcon.app.data.remote.BackupStatusResponse
import com.cellcon.app.data.remote.WsEvent
import com.cellcon.app.data.repo.PhoneNormalizer
import com.cellcon.app.notifications.NotificationHelper
import com.cellcon.app.sync.SyncScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class TimelineFilter(val label: String) {
    ALL("All"),
    SMS("SMS"),
    CALLS("Calls"),
    UNREAD("Unread"),
    FOLLOW_UP("Follow-up"),
}

enum class BackupFormat(val extension: String, val mimeType: String, val label: String) {
    XML("xml", "text/xml", "XML (SMS Backup & Restore)"),
    CSV("csv", "text/csv", "CSV"),
    JSON("json", "application/json", "JSON (with labels/notes)"),
}

data class ThreadSummary(
    val normalizedKey: String,
    val displayAddress: String,
    val contactName: String?,
    val lastTimestamp: Long,
    val previewText: String,
    val lastIsCall: Boolean,
    val lastCallType: Int = 0,
    val lastCallDurationSec: Long = 0,
    val smsCount: Int,
    val callCount: Int,
    val unreadCount: Int,
    val labels: List<String>,
    val note: String,
    val followUp: Boolean,
    val pinned: Boolean,
)

sealed interface ThreadEvent {
    val timestamp: Long

    data class Sms(val item: SmsMessageEntity) : ThreadEvent {
        override val timestamp: Long get() = item.timestamp
    }

    data class Call(val item: CallLogEntity) : ThreadEvent {
        override val timestamp: Long get() = item.timestamp
    }
}

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as CellConApp
    private val c = app.container

    private val _isSignedIn = MutableStateFlow(c.vault.isSignedIn)
    val isSignedIn: StateFlow<Boolean> = _isSignedIn.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _bannerMessage = MutableStateFlow<String?>(null)
    val bannerMessage: StateFlow<String?> = _bannerMessage.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _filter = MutableStateFlow(TimelineFilter.ALL)
    val filter: StateFlow<TimelineFilter> = _filter.asStateFlow()

    private val _backupStatus = MutableStateFlow<BackupStatusResponse?>(null)
    val backupStatus: StateFlow<BackupStatusResponse?> = _backupStatus.asStateFlow()

    private val _backupChunks = MutableStateFlow<List<BackupChunkDto>>(emptyList())
    val backupChunks: StateFlow<List<BackupChunkDto>> = _backupChunks.asStateFlow()

    private val _pendingConfirmCommand = MutableStateFlow<RemoteCommandEntity?>(null)
    val pendingConfirmCommand: StateFlow<RemoteCommandEntity?> = _pendingConfirmCommand.asStateFlow()

    private val _requireRemoteConfirm = MutableStateFlow(c.vault.requireRemoteConfirmation)
    val requireRemoteConfirm: StateFlow<Boolean> = _requireRemoteConfirm.asStateFlow()

    val wsConnected: StateFlow<Boolean> = c.webSocket.connected
    val devices: StateFlow<List<DeviceEntity>> =
        c.syncRepository.devicesFlow.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val commands: StateFlow<List<RemoteCommandEntity>> =
        c.syncRepository.commandsFlow.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val pendingOutboxCount: StateFlow<Int> =
        c.syncRepository.pendingOutboxCount.stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    val allSms: StateFlow<List<SmsMessageEntity>> =
        c.syncRepository.smsFlow.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val allCalls: StateFlow<List<CallLogEntity>> =
        c.syncRepository.callsFlow.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val allAnnotations: StateFlow<List<AnnotationEntity>> =
        c.syncRepository.annotationsFlow.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val serverUrl: String get() = c.vault.serverUrl
    val username: String get() = c.vault.username.orEmpty()
    val deviceName: String get() = c.vault.deviceName
    val currentDeviceId: String get() = c.vault.deviceId.orEmpty()

    val threads: StateFlow<List<ThreadSummary>> = combine(
        allSms,
        allCalls,
        allAnnotations,
        _searchQuery,
        _filter,
    ) { smsList, callList, annList, query, activeFilter ->
        buildThreadSummaries(smsList, callList, annList, query, activeFilter)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        observeWebSocketEvents()
        if (c.vault.isSignedIn) {
            onAuthenticated()
        }
    }

    fun clearBanner() {
        _bannerMessage.value = null
    }

    fun showMessage(msg: String) {
        _bannerMessage.value = msg
    }

    fun setSearchQuery(q: String) {
        _searchQuery.value = q
    }

    fun setFilter(f: TimelineFilter) {
        _filter.value = f
    }

    fun setRequireRemoteConfirmation(enabled: Boolean) {
        c.vault.requireRemoteConfirmation = enabled
        _requireRemoteConfirm.value = enabled
    }

    // ---- Auth ----

    fun testServerConnection(url: String) = launchBusy("Server check") {
        val msg = c.authRepository.testServer(url)
        _bannerMessage.value = msg
    }

    fun register(serverUrl: String, user: String, pass: String, devName: String) =
        launchBusy("Account creation") {
            c.authRepository.register(serverUrl, user, pass, devName)
            _isSignedIn.value = true
            _bannerMessage.value = "Encrypted account created & paired"
            onAuthenticated()
        }

    fun login(serverUrl: String, user: String, pass: String, devName: String) =
        launchBusy("Sign in") {
            c.authRepository.login(serverUrl, user, pass, devName)
            _isSignedIn.value = true
            _bannerMessage.value = "Signed in — syncing E2EE data"
            onAuthenticated()
        }

    fun logout(clearLocal: Boolean = false) = launchBusy("Sign out") {
        c.webSocket.stop()
        c.authRepository.logout(clearLocalData = clearLocal)
        _isSignedIn.value = false
        _backupStatus.value = null
        _backupChunks.value = emptyList()
    }

    private fun onAuthenticated() {
        c.webSocket.start()
        SyncScheduler.schedulePeriodic(app)
        syncNow()
    }

    private fun observeWebSocketEvents() {
        viewModelScope.launch {
            c.webSocket.events.collect { event ->
                when (event) {
                    is WsEvent.Connected -> {
                        if (event.latestSeq > c.vault.lastSyncSeq) {
                            c.webSocket.requestSync(c.vault.lastSyncSeq)
                        }
                    }
                    is WsEvent.SyncItems -> {
                        c.syncRepository.applyRemoteSyncItems(event.items)
                    }
                    is WsEvent.CommandCreated -> {
                        val entity = c.syncRepository.ingestRemoteCommand(event.command)
                        if (entity.targetDeviceId == c.vault.deviceId && entity.status == "pending") {
                            handleIncomingRemoteCommand(entity)
                        }
                    }
                    is WsEvent.CommandUpdated -> {
                        c.syncRepository.ingestRemoteCommand(event.command)
                    }
                    is WsEvent.DevicePresence -> {
                        runCatching { c.syncRepository.refreshDevices() }
                    }
                    is WsEvent.DeviceRevoked -> {
                        if (event.deviceId == c.vault.deviceId) {
                            c.webSocket.stop()
                            c.vault.clearSession(keepServerUrl = true)
                            _isSignedIn.value = false
                            _bannerMessage.value = "This device session was revoked"
                        } else {
                            runCatching { c.syncRepository.refreshDevices() }
                        }
                    }
                    is WsEvent.BackupCompleted -> {
                        refreshBackupInfo()
                    }
                }
            }
        }
    }

    // ---- Sync ----

    fun syncNow() = launchBusy("Sync") {
        if (!c.vault.isSignedIn) return@launchBusy
        if (c.telephonyReader.hasSmsPermission()) {
            val sms = c.telephonyReader.readSmsSince(c.vault.lastSmsReadMs)
            if (sms.isNotEmpty()) {
                c.syncRepository.ingestSmsBatch(sms, enqueueSync = true)
                c.vault.lastSmsReadMs = sms.maxOf { it.timestamp }
            }
        }
        if (c.telephonyReader.hasCallLogPermission()) {
            val calls = c.telephonyReader.readCallsSince(c.vault.lastCallReadMs)
            if (calls.isNotEmpty()) {
                c.syncRepository.ingestCallBatch(calls, enqueueSync = true)
                c.vault.lastCallReadMs = calls.maxOf { it.timestamp }
            }
        }
        val pushed = c.syncRepository.flushOutbox()
        val pulled = c.syncRepository.pullDeltas()
        c.syncRepository.refreshDevices()
        c.syncRepository.refreshCommands()
        refreshBackupInfoSilent()
        _bannerMessage.value = "Synced (↑$pushed ↓$pulled)"
    }

    // ---- Threads, Annotations & Messaging ----

    fun eventsForThread(normalizedKey: String): List<ThreadEvent> {
        val sms = allSms.value.filter { it.normalizedAddress == normalizedKey }.map { ThreadEvent.Sms(it) }
        val calls = allCalls.value.filter { it.normalizedNumber == normalizedKey }.map { ThreadEvent.Call(it) }
        return (sms + calls).sortedBy { it.timestamp }
    }

    fun annotationForThread(normalizedKey: String): AnnotationEntity? =
        allAnnotations.value.firstOrNull { it.targetKey == normalizedKey }

    fun markThreadRead(address: String) {
        viewModelScope.launch {
            c.syncRepository.markThreadRead(address)
            runCatching { c.syncRepository.flushOutbox() }
        }
    }

    fun saveAnnotation(
        targetNumber: String,
        labels: List<String>,
        note: String,
        isUnread: Boolean,
        followUp: Boolean,
        pinned: Boolean,
    ) = launchBusy("Save annotation") {
        c.syncRepository.saveAnnotation(targetNumber, labels, note, isUnread, followUp, pinned)
        runCatching { c.syncRepository.flushOutbox() }
        _bannerMessage.value = "Shared annotation saved"
    }

    fun sendSms(recipient: String, body: String, targetDeviceId: String?) =
        launchBusy("Send SMS") {
            if (targetDeviceId == null || targetDeviceId == c.vault.deviceId) {
                val res = c.telephonyExecutor.sendSms(recipient, body)
                if (res.ok) {
                    val now = System.currentTimeMillis()
                    val norm = PhoneNormalizer.normalize(recipient)
                    val entity = SmsMessageEntity(
                        itemId = E2eeCrypto.opaqueItemId("sms", "sms|$norm|$now|2|${body.hashCode()}"),
                        address = recipient.trim(),
                        normalizedAddress = norm,
                        contactName = c.telephonyReader.lookupContactName(recipient),
                        body = body,
                        timestamp = now,
                        direction = 2, // sent
                        isRead = true,
                        originDeviceId = c.vault.deviceId.orEmpty(),
                        updatedAt = now,
                    )
                    c.syncRepository.ingestSmsBatch(listOf(entity), enqueueSync = true)
                    runCatching { c.syncRepository.flushOutbox() }
                }
                _bannerMessage.value = res.message
            } else {
                c.syncRepository.sendRemoteCommand(
                    targetDeviceId = targetDeviceId,
                    commandType = "send_sms",
                    targetNumber = recipient.trim(),
                    messageBody = body,
                )
                _bannerMessage.value = "Encrypted SMS command queued for paired device"
            }
        }

    fun triggerCall(number: String, targetDeviceId: String?, directCall: Boolean = false) =
        launchBusy("Place call") {
            if (targetDeviceId == null || targetDeviceId == c.vault.deviceId) {
                val res = c.telephonyExecutor.triggerCall(number, directCall = directCall)
                _bannerMessage.value = res.message
            } else {
                c.syncRepository.sendRemoteCommand(
                    targetDeviceId = targetDeviceId,
                    commandType = "place_call",
                    targetNumber = number.trim(),
                )
                _bannerMessage.value = "Encrypted call command queued for paired device"
            }
        }

    fun requestRemoteSync(targetDeviceId: String) = launchBusy("Remote sync") {
        c.syncRepository.sendRemoteCommand(targetDeviceId = targetDeviceId, commandType = "sync_now")
        _bannerMessage.value = "Sync request sent"
    }

    private fun handleIncomingRemoteCommand(cmd: RemoteCommandEntity) {
        if (cmd.commandType == "sync_now") {
            viewModelScope.launch {
                c.syncRepository.acknowledgeCommand(cmd.commandId, "executing", true, "Sync started")
                syncNow()
                runCatching {
                    c.syncRepository.acknowledgeCommand(cmd.commandId, "completed", true, "Sync finished")
                }
            }
            return
        }
        if (c.vault.requireRemoteConfirmation) {
            NotificationHelper.notifyRemoteCommand(
                app,
                cmd.commandId,
                if (cmd.commandType == "send_sms") "Remote SMS Request" else "Remote Call Request",
                "Tap to review request for ${cmd.targetNumber}",
            )
            _pendingConfirmCommand.value = cmd
        } else {
            executeRemoteCommand(cmd)
        }
    }

    fun approvePendingCommand() {
        val cmd = _pendingConfirmCommand.value ?: return
        _pendingConfirmCommand.value = null
        executeRemoteCommand(cmd)
    }

    fun rejectPendingCommand() {
        val cmd = _pendingConfirmCommand.value ?: return
        _pendingConfirmCommand.value = null
        viewModelScope.launch {
            runCatching {
                c.syncRepository.acknowledgeCommand(
                    cmd.commandId,
                    status = "rejected",
                    ok = false,
                    message = "Rejected on target device",
                )
            }
        }
    }

    private fun executeRemoteCommand(cmd: RemoteCommandEntity) {
        viewModelScope.launch {
            runCatching {
                c.syncRepository.acknowledgeCommand(cmd.commandId, "executing", true, "Executing")
            }
            val result = when (cmd.commandType) {
                "send_sms" -> c.telephonyExecutor.sendSms(cmd.targetNumber, cmd.messageBody)
                "place_call" -> c.telephonyExecutor.triggerCall(cmd.targetNumber, directCall = false)
                else -> com.cellcon.app.telephony.ExecutionResult(false, "Unknown command type")
            }
            runCatching {
                c.syncRepository.acknowledgeCommand(
                    cmd.commandId,
                    status = if (result.ok) "completed" else "failed",
                    ok = result.ok,
                    message = result.message,
                )
            }
            _bannerMessage.value = "Remote ${cmd.commandType}: ${result.message}"
        }
    }

    // ---- Devices ----

    fun revokeDevice(deviceId: String) = launchBusy("Revoke device") {
        c.syncRepository.revokeDevice(deviceId)
        _bannerMessage.value = "Device revoked"
    }

    // ---- Server Chunked Cloud Backup ----

    fun refreshBackupInfo() = launchBusy("Backup status") {
        refreshBackupInfoSilent()
    }

    private suspend fun refreshBackupInfoSilent() {
        runCatching {
            _backupStatus.value = c.backupRepository.getStatus()
            _backupChunks.value = c.backupRepository.listChunks()
        }
    }

    fun triggerCloudBackup() = launchBusy("Cloud backup") {
        val res = c.backupRepository.triggerChunkBackup()
        refreshBackupInfoSilent()
        _bannerMessage.value = if (res.skipped) {
            "Cloud backup up to date (no new records)"
        } else {
            "Uploaded ${res.createdChunks.size} encrypted backup chunk(s)"
        }
    }

    fun verifyCloudBackup() = launchBusy("Verify backup") {
        val res = c.backupRepository.verifyIntegrity()
        _bannerMessage.value = if (res.ok) {
            "Verified ${res.checked} chunk(s): all SHA-256 checksums match"
        } else {
            "Integrity check failed on one or more chunks!"
        }
    }

    fun restoreCloudBackup() = launchBusy("Restore backup") {
        val res = c.backupRepository.restoreAllChunks()
        val pulled = c.syncRepository.pullDeltas()
        refreshBackupInfoSilent()
        _bannerMessage.value =
            "Restored ${res.restoredRecords} record(s) from ${res.chunksProcessed} chunk(s) (pulled $pulled)"
    }

    fun rebuildBackupIndex() = launchBusy("Rebuild index") {
        val res = c.backupRepository.rebuildIndex()
        refreshBackupInfoSilent()
        _bannerMessage.value = "Indexed ${res.chunksIndexed} chunk(s) from ${res.manifestsFound} manifest(s)"
    }

    // ---- Local Import / Export (SAF) ----

    fun exportBackup(format: BackupFormat, uri: Uri) = launchBusy("Export ${format.extension}") {
        withContext(Dispatchers.IO) {
            val bundle = BackupBundle(
                sms = c.db.smsDao().getAllOnce(),
                calls = c.db.callLogDao().getAllOnce(),
                annotations = c.db.annotationDao().getAllOnce(),
            )
            app.contentResolver.openOutputStream(uri)?.use { out ->
                when (format) {
                    BackupFormat.XML -> XmlBackupCodec.export(bundle, out)
                    BackupFormat.CSV -> CsvBackupCodec.export(bundle, out)
                    BackupFormat.JSON -> JsonBackupCodec.export(bundle, out)
                }
            } ?: error("Unable to open destination file")
            _bannerMessage.value =
                "Exported ${bundle.sms.size} SMS & ${bundle.calls.size} calls (${format.extension.uppercase()})"
        }
    }

    fun importBackup(format: BackupFormat, uri: Uri) = launchBusy("Import ${format.extension}") {
        withContext(Dispatchers.IO) {
            val bundle = app.contentResolver.openInputStream(uri)?.use { input ->
                when (format) {
                    BackupFormat.XML -> XmlBackupCodec.import(input)
                    BackupFormat.CSV -> CsvBackupCodec.import(input)
                    BackupFormat.JSON -> JsonBackupCodec.import(input)
                }
            } ?: error("Unable to open selected file")

            c.syncRepository.ingestSmsBatch(bundle.sms, enqueueSync = true)
            c.syncRepository.ingestCallBatch(bundle.calls, enqueueSync = true)
            for (ann in bundle.annotations) {
                c.syncRepository.saveAnnotation(
                    targetNumber = ann.targetKey,
                    labels = ann.labelsCsv.split(",").filter { it.isNotBlank() },
                    note = ann.note,
                    isUnread = ann.isUnread,
                    followUp = ann.followUp,
                    pinned = ann.pinned,
                )
            }
            if (c.vault.isSignedIn) {
                runCatching { c.syncRepository.flushOutbox() }
            }
            _bannerMessage.value =
                "Imported ${bundle.sms.size} SMS, ${bundle.calls.size} calls, ${bundle.annotations.size} annotations"
        }
    }

    private fun launchBusy(label: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            _busy.value = true
            try {
                block()
            } catch (exc: Exception) {
                _bannerMessage.value = "$label failed: ${exc.message ?: exc::class.java.simpleName}"
            } finally {
                _busy.value = false
            }
        }
    }

    private fun buildThreadSummaries(
        smsList: List<SmsMessageEntity>,
        callList: List<CallLogEntity>,
        annList: List<AnnotationEntity>,
        rawQuery: String,
        filter: TimelineFilter,
    ): List<ThreadSummary> {
        val smsByKey = smsList.groupBy { it.normalizedAddress }
        val callsByKey = callList.groupBy { it.normalizedNumber }
        val annByKey = annList.associateBy { it.targetKey }
        val allKeys = (smsByKey.keys + callsByKey.keys).distinct()
        val q = rawQuery.trim().lowercase()

        return allKeys.mapNotNull { key ->
            val sList = smsByKey[key].orEmpty()
            val cList = callsByKey[key].orEmpty()
            val ann = annByKey[key]
            val latestSms = sList.maxByOrNull { it.timestamp }
            val latestCall = cList.maxByOrNull { it.timestamp }

            val lastIsCall = when {
                latestSms == null -> true
                latestCall == null -> false
                else -> latestCall.timestamp > latestSms.timestamp
            }
            val displayAddr = latestSms?.address ?: latestCall?.number ?: key
            val contactName = latestSms?.contactName ?: latestCall?.contactName
            val lastTs = maxOf(latestSms?.timestamp ?: 0L, latestCall?.timestamp ?: 0L)
            val preview = if (lastIsCall && latestCall != null) {
                when (latestCall.callType) {
                    1 -> "Incoming call (${latestCall.durationSec}s)"
                    2 -> "Outgoing call (${latestCall.durationSec}s)"
                    3 -> "Missed call"
                    5 -> "Rejected call"
                    6 -> "Blocked call"
                    else -> "Call (${latestCall.durationSec}s)"
                }
            } else {
                latestSms?.body.orEmpty()
            }
            val labels = ann?.labelsCsv?.split(",")?.filter { it.isNotBlank() }.orEmpty()
            val unreadCount = sList.count { !it.isRead } + (if (ann?.isUnread == true) 1 else 0)

            val summary = ThreadSummary(
                normalizedKey = key,
                displayAddress = displayAddr,
                contactName = contactName,
                lastTimestamp = lastTs,
                previewText = preview,
                lastIsCall = lastIsCall,
                lastCallType = latestCall?.callType ?: 0,
                lastCallDurationSec = latestCall?.durationSec ?: 0L,
                smsCount = sList.size,
                callCount = cList.size,
                unreadCount = unreadCount,
                labels = labels,
                note = ann?.note.orEmpty(),
                followUp = ann?.followUp ?: false,
                pinned = ann?.pinned ?: false,
            )

            val matchesFilter = when (filter) {
                TimelineFilter.ALL -> true
                TimelineFilter.SMS -> summary.smsCount > 0
                TimelineFilter.CALLS -> summary.callCount > 0
                TimelineFilter.UNREAD -> summary.unreadCount > 0
                TimelineFilter.FOLLOW_UP -> summary.followUp
            }
            if (!matchesFilter) return@mapNotNull null

            if (q.isNotEmpty()) {
                val hay = buildString {
                    append(summary.displayAddress).append(' ')
                    append(summary.contactName.orEmpty()).append(' ')
                    append(summary.previewText).append(' ')
                    append(summary.note).append(' ')
                    append(summary.labels.joinToString(" ")).append(' ')
                    sList.forEach { append(it.body).append(' ') }
                }.lowercase()
                if (!hay.contains(q)) return@mapNotNull null
            }

            summary
        }.sortedWith(compareByDescending<ThreadSummary> { it.pinned }.thenByDescending { it.lastTimestamp })
    }
}
