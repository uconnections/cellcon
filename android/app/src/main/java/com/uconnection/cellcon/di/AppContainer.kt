package com.uconnection.cellcon.di

import android.content.Context
import com.uconnection.cellcon.crypto.KeyStoreVault
import com.uconnection.cellcon.data.local.CellConDatabase
import com.uconnection.cellcon.data.remote.CellConApi
import com.uconnection.cellcon.data.remote.SyncWebSocket
import com.uconnection.cellcon.data.repo.AuthRepository
import com.uconnection.cellcon.data.repo.SyncRepository
import com.uconnection.cellcon.sync.RealtimeBackupMonitor
import com.uconnection.cellcon.telephony.ContactsReader
import com.uconnection.cellcon.telephony.TelephonyReader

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
