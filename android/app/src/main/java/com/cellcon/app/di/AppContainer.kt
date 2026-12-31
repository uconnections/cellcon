package com.cellcon.app.di

import android.content.Context
import com.cellcon.app.crypto.KeyStoreVault
import com.cellcon.app.data.local.CellConDatabase
import com.cellcon.app.data.remote.CellConApi
import com.cellcon.app.data.remote.SyncWebSocket
import com.cellcon.app.data.repo.AuthRepository
import com.cellcon.app.data.repo.SyncRepository
import com.cellcon.app.sync.RealtimeBackupMonitor
import com.cellcon.app.telephony.ContactsReader
import com.cellcon.app.telephony.TelephonyReader

class AppContainer(context: Context) {
    val appContext: Context = context.applicationContext
    val vault = KeyStoreVault(appContext)
    val db = CellConDatabase.getInstance(appContext)
    val api = CellConApi(vault)
    val webSocket = SyncWebSocket(vault, api.okHttpClient, api.json)
    val authRepository = AuthRepository(vault, api, db)
    val syncRepository = SyncRepository(vault, api, db)
    val telephonyReader = TelephonyReader(appContext)
    val contactsReader = ContactsReader(appContext)
    val backupMonitor: RealtimeBackupMonitor by lazy { RealtimeBackupMonitor(appContext, this) }
}
