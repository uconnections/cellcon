package com.uconnection.cellcon.data.repo

import com.uconnection.cellcon.crypto.E2eeCrypto
import com.uconnection.cellcon.crypto.KeyStoreVault
import com.uconnection.cellcon.data.local.CellConDatabase
import com.uconnection.cellcon.data.remote.AuthResponse
import com.uconnection.cellcon.data.remote.CellConApi
import com.uconnection.cellcon.data.remote.DeviceInfoDto
import com.uconnection.cellcon.data.remote.LoginRequest
import com.uconnection.cellcon.data.remote.RegisterRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class AuthRepository(
    private val vault: KeyStoreVault,
    private val api: CellConApi,
    private val db: CellConDatabase,
) {
    val isSignedIn: Boolean get() = vault.isSignedIn

    suspend fun register(username: String, password: String, deviceName: String): AuthResponse =
        withContext(Dispatchers.Default) {
            val cleanUser = username.trim().lowercase()
            val material = E2eeCrypto.createAccountKeyMaterial(cleanUser, password)
            val res = api.register(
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
            persistSession(deviceName, res, material.amkBytes)
            res
        }

    suspend fun login(username: String, password: String, deviceName: String): AuthResponse =
        withContext(Dispatchers.Default) {
            val cleanUser = username.trim().lowercase()
            val pre = api.prelogin(cleanUser)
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
            persistSession(deviceName, res, amk)
            res
        }

    private fun persistSession(deviceName: String, res: AuthResponse, amk: ByteArray) {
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
        vault.clearSession()
        if (clearLocalData) {
            withContext(Dispatchers.IO) { db.clearAllTables() }
        }
    }
}
