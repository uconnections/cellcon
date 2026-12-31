package com.uconnection.cellcon.ui.viewmodel

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.uconnection.cellcon.CellConApp
import com.uconnection.cellcon.backup.BackupBundle
import com.uconnection.cellcon.backup.JsonBackupCodec
import com.uconnection.cellcon.backup.VcfBackupCodec
import com.uconnection.cellcon.data.local.CallLogEntity
import com.uconnection.cellcon.data.local.ContactEntity
import com.uconnection.cellcon.data.local.DeviceEntity
import com.uconnection.cellcon.data.local.SmsMessageEntity
import com.uconnection.cellcon.data.remote.VaultStatsResponse
import com.uconnection.cellcon.data.remote.WsEvent
import com.uconnection.cellcon.sync.SyncScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ExportTarget(val extension: String, val defaultFileName: String) {
    CONTACTS_VCF("vcf", "cellcon_contacts.vcf"),
    ALL_JSON("json", "cellcon_backup.json"),
}

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as CellConApp
    private val c = app.container

    private val _permissionsGranted = MutableStateFlow(checkAllReadPermissions())
    val permissionsGranted: StateFlow<Boolean> = _permissionsGranted.asStateFlow()

    private val _isSignedIn = MutableStateFlow(c.vault.isSignedIn)
    val isSignedIn: StateFlow<Boolean> = _isSignedIn.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _bannerMessage = MutableStateFlow<String?>(null)
    val bannerMessage: StateFlow<String?> = _bannerMessage.asStateFlow()

    private val _vaultStats = MutableStateFlow<VaultStatsResponse?>(null)
    val vaultStats: StateFlow<VaultStatsResponse?> = _vaultStats.asStateFlow()

    private val _lastBackupAtMs = MutableStateFlow(c.vault.lastBackupAtMs)
    val lastBackupAtMs: StateFlow<Long> = _lastBackupAtMs.asStateFlow()

    val wsConnected: StateFlow<Boolean> = c.webSocket.connected
    val calls: StateFlow<List<CallLogEntity>> =
        c.syncRepository.callsFlow.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val sms: StateFlow<List<SmsMessageEntity>> =
        c.syncRepository.smsFlow.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val contacts: StateFlow<List<ContactEntity>> =
        c.syncRepository.contactsFlow.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val devices: StateFlow<List<DeviceEntity>> =
        c.syncRepository.devicesFlow.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val pendingOutboxCount: StateFlow<Int> =
        c.syncRepository.pendingOutboxCount.stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    val username: String get() = c.vault.username.orEmpty()
    val deviceName: String get() = c.vault.deviceName

    init {
        observeWebSocket()
        if (c.vault.isSignedIn) {
            onAuthenticated()
        }
    }

    fun checkAllReadPermissions(): Boolean {
        val required = listOf(
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_SMS,
            Manifest.permission.READ_CONTACTS,
        )
        return required.all {
            ContextCompat.checkSelfPermission(app, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun refreshPermissionsState() {
        _permissionsGranted.value = checkAllReadPermissions()
        if (_permissionsGranted.value && c.vault.isSignedIn) {
            c.backupMonitor.start()
            backupNow()
        }
    }

    fun clearBanner() {
        _bannerMessage.value = null
    }

    fun showMessage(msg: String) {
        _bannerMessage.value = msg
    }

    // ---- Auth (hardcoded Cloudflare Worker — no URL field!) ----

    fun register(username: String, password: String, deviceName: String) =
        launchBusy("Account setup") {
            c.authRepository.register(username, password, deviceName)
            _isSignedIn.value = true
            _bannerMessage.value = "Private E2EE vault created — backing up now"
            onAuthenticated()
        }

    fun login(username: String, password: String, deviceName: String) =
        launchBusy("Sign in") {
            c.authRepository.login(username, password, deviceName)
            _isSignedIn.value = true
            _bannerMessage.value = "Signed in — syncing your encrypted vault"
            onAuthenticated()
        }

    fun logout(wipeLocal: Boolean = false) = launchBusy("Sign out") {
        c.backupMonitor.stop()
        c.webSocket.stop()
        c.authRepository.logout(clearLocalData = wipeLocal)
        _isSignedIn.value = false
        _vaultStats.value = null
        _lastBackupAtMs.value = 0L
    }

    fun revokeDevice(deviceId: String) = launchBusy("Revoke device") {
        c.syncRepository.revokeDevice(deviceId)
        _bannerMessage.value = "Device access revoked"
    }

    private fun onAuthenticated() {
        c.backupMonitor.start()
        c.webSocket.start()
        SyncScheduler.schedulePeriodic(app)
        backupNow()
    }

    private fun observeWebSocket() {
        viewModelScope.launch {
            c.webSocket.events.collect { ev ->
                when (ev) {
                    is WsEvent.Connected -> {
                        if (ev.latestSeq > c.vault.lastSyncSeq) {
                            c.webSocket.requestSync(c.vault.lastSyncSeq)
                        }
                    }
                    is WsEvent.SyncItems -> {
                        c.syncRepository.applyRemoteSyncItems(ev.items)
                        refreshVaultStatsSilent()
                    }
                    is WsEvent.DevicePresence -> runCatching { c.syncRepository.refreshDevices() }
                    is WsEvent.DeviceRevoked -> {
                        if (ev.deviceId == c.vault.deviceId) {
                            c.backupMonitor.stop()
                            c.webSocket.stop()
                            c.vault.clearSession()
                            _isSignedIn.value = false
                            _bannerMessage.value = "This device was revoked"
                        } else {
                            runCatching { c.syncRepository.refreshDevices() }
                        }
                    }
                }
            }
        }
    }

    // ---- Real-time batched backup ----

    fun backupNow() = launchBusy("Backup") {
        val summary = c.backupMonitor.syncAllDeltasNow()
        _lastBackupAtMs.value = c.vault.lastBackupAtMs
        refreshVaultStatsSilent()
        _bannerMessage.value =
            "Synced: ↑${summary.pushed} ↓${summary.pulled} (calls +${summary.newCalls}, sms +${summary.newSms}, contacts +${summary.newContacts})"
    }

    private suspend fun refreshVaultStatsSilent() {
        runCatching {
            val st = c.syncRepository.refreshVaultStats()
            _vaultStats.value = st
            st.lastBackupAt?.let { _lastBackupAtMs.value = maxOf(_lastBackupAtMs.value, it) }
        }
    }

    // ---- Exports & Imports (.vcf Contacts, .json Calls/SMS/Contacts) ----

    fun exportToUri(target: ExportTarget, uri: Uri) = launchBusy("Export") {
        withContext(Dispatchers.IO) {
            when (target) {
                ExportTarget.CONTACTS_VCF -> {
                    val list = c.db.contactDao().getAllOnce()
                    app.contentResolver.openOutputStream(uri)?.use { out ->
                        VcfBackupCodec.export(list, out)
                    } ?: error("Cannot open destination file")
                    _bannerMessage.value = "Exported ${list.size} contact(s) as .vcf"
                }
                ExportTarget.ALL_JSON -> {
                    val bundle = BackupBundle(
                        sms = c.db.smsDao().getAllOnce(),
                        calls = c.db.callLogDao().getAllOnce(),
                        contacts = c.db.contactDao().getAllOnce(),
                    )
                    app.contentResolver.openOutputStream(uri)?.use { out ->
                        JsonBackupCodec.export(bundle, out)
                    } ?: error("Cannot open destination file")
                    _bannerMessage.value =
                        "Exported ${bundle.calls.size} calls, ${bundle.sms.size} SMS, ${bundle.contacts.size} contacts (.json)"
                }
            }
        }
    }

    fun importFromUri(target: ExportTarget, uri: Uri) = launchBusy("Import") {
        withContext(Dispatchers.IO) {
            when (target) {
                ExportTarget.CONTACTS_VCF -> {
                    val list = app.contentResolver.openInputStream(uri)?.use { input ->
                        VcfBackupCodec.import(input)
                    } ?: error("Cannot open selected .vcf file")
                    c.syncRepository.ingestContactsBatch(list, enqueueSync = true)
                    if (c.vault.isSignedIn) runCatching { c.syncRepository.flushOutbox() }
                    _bannerMessage.value = "Imported ${list.size} contact(s) into encrypted vault"
                }
                ExportTarget.ALL_JSON -> {
                    val bundle = app.contentResolver.openInputStream(uri)?.use { input ->
                        JsonBackupCodec.import(input)
                    } ?: error("Cannot open selected .json file")
                    c.syncRepository.ingestCallBatch(bundle.calls, enqueueSync = true)
                    c.syncRepository.ingestSmsBatch(bundle.sms, enqueueSync = true)
                    c.syncRepository.ingestContactsBatch(bundle.contacts, enqueueSync = true)
                    if (c.vault.isSignedIn) runCatching { c.syncRepository.flushOutbox() }
                    _bannerMessage.value =
                        "Imported ${bundle.calls.size} calls, ${bundle.sms.size} SMS, ${bundle.contacts.size} contacts"
                }
            }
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
}
