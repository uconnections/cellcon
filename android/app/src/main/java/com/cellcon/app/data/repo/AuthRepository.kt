package com.cellcon.app.data.repo

import com.cellcon.app.crypto.E2eeCrypto
import com.cellcon.app.crypto.KeyStoreVault
import com.cellcon.app.data.local.CellConDatabase
import com.cellcon.app.data.remote.AuthResponse
import com.cellcon.app.data.remote.CellConApi
import com.cellcon.app.data.remote.DeviceInfoDto
import com.cellcon.app.data.remote.LoginRequest
import com.cellcon.app.data.remote.RegisterRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class AuthRepository(
    private val vault: KeyStoreVault,
    private val api: CellConApi,
    private val db: CellConDatabase,
) {
    val isSignedIn: Boolean get() = vault.isSignedIn

    suspend fun testServer(serverUrl: String): String {
        val clean = serverUrl.trim().trimEnd('/')
        val health = api.health(clean)
        return "Connected to CellCon v${health.version}"
    }

    suspend fun register(
        serverUrl: String,
        username: String,
        password: String,
        deviceName: String,
    ): AuthResponse = withContext(Dispatchers.Default) {
        val cleanUrl = serverUrl.trim().trimEnd('/')
        val cleanUser = username.trim().lowercase()
        val material = E2eeCrypto.createAccountKeyMaterial(cleanUser, password)
        val res = api.register(
            cleanUrl,
            RegisterRequest(
                username = cleanUser,
                authKey = material.authKeyB64,
                authSalt = material.authSaltB64,
                kdfSalt = material.kdfSaltB64,
                kdfParams = material.kdfParams,
                wrappedAmk = material.wrappedAmk,
                device = DeviceInfoDto(
                    name = deviceName.trim().ifBlank { vault.deviceName },
                    platform = "android",
                ),
            ),
        )
        persistSession(cleanUrl, deviceName, res, material.amkBytes)
        res
    }

    suspend fun login(
        serverUrl: String,
        username: String,
        password: String,
        deviceName: String,
    ): AuthResponse = withContext(Dispatchers.Default) {
        val cleanUrl = serverUrl.trim().trimEnd('/')
        val cleanUser = username.trim().lowercase()
        val pre = api.prelogin(cleanUrl, cleanUser)
        val pwChars = password.toCharArray()
        val authKeyB64 = try {
            val authKey = E2eeCrypto.derivePasswordKey(
                pwChars,
                E2eeCrypto.b64Decode(pre.authSalt),
                pre.kdfParams,
            )
            E2eeCrypto.b64Encode(authKey)
        } finally {
            pwChars.fill('\u0000')
        }

        val res = api.login(
            cleanUrl,
            LoginRequest(
                username = cleanUser,
                authKey = authKeyB64,
                device = DeviceInfoDto(
                    deviceId = vault.deviceId,
                    name = deviceName.trim().ifBlank { vault.deviceName },
                    platform = "android",
                ),
            ),
        )

        val amk = E2eeCrypto.unwrapAccountMasterKey(
            username = cleanUser,
            password = password,
            kdfSaltB64 = res.kdfSalt,
            kdfParams = res.kdfParams,
            wrappedAmk = res.wrappedAmk,
        )
        persistSession(cleanUrl, deviceName, res, amk)
        res
    }

    private fun persistSession(
        serverUrl: String,
        deviceName: String,
        res: AuthResponse,
        amk: ByteArray,
    ) {
        vault.serverUrl = serverUrl
        vault.deviceName = deviceName.trim().ifBlank { vault.deviceName }
        vault.accountId = res.accountId
        vault.username = res.username
        vault.deviceId = res.deviceId
        vault.accessToken = res.accessToken
        vault.refreshToken = res.refreshToken
        vault.amkBytes = amk
        vault.keyVersion = res.keyVersion
        vault.lastSyncSeq = 0L
    }

    suspend fun logout(clearLocalData: Boolean = false) {
        runCatching { api.logout() }
        vault.clearSession(keepServerUrl = true)
        if (clearLocalData) {
            withContext(Dispatchers.IO) {
                db.clearAllTables()
            }
        }
    }
}
