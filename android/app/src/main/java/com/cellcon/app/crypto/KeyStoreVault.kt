package com.cellcon.app.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed (when available) Android Keystore vault for storing the unwrapped
 * Account Master Key (AMK), session tokens, and device settings at rest.
 */
class KeyStoreVault(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun getOrCreateMasterKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    private fun encryptString(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateMasterKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8))
        val packed = ByteArray(1 + iv.size + ct.size)
        packed[0] = iv.size.toByte()
        System.arraycopy(iv, 0, packed, 1, iv.size)
        System.arraycopy(ct, 0, packed, 1 + iv.size, ct.size)
        return Base64.getEncoder().encodeToString(packed)
    }

    private fun decryptString(encoded: String): String? {
        return try {
            val packed = Base64.getDecoder().decode(encoded)
            val ivLen = packed[0].toInt() and 0xFF
            val iv = packed.copyOfRange(1, 1 + ivLen)
            val ct = packed.copyOfRange(1 + ivLen, packed.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateMasterKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), StandardCharsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    fun putSecret(key: String, value: String?) {
        prefs.edit().apply {
            if (value == null) remove(key) else putString(key, encryptString(value))
        }.apply()
    }

    fun getSecret(key: String): String? {
        val raw = prefs.getString(key, null) ?: return null
        return decryptString(raw)
    }

    fun putPlain(key: String, value: String?) {
        prefs.edit().apply {
            if (value == null) remove(key) else putString(key, value)
        }.apply()
    }

    fun getPlain(key: String): String? = prefs.getString(key, null)

    fun putBool(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    fun getBool(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)

    fun putLong(key: String, value: Long) {
        prefs.edit().putLong(key, value).apply()
    }

    fun getLong(key: String, default: Long = 0L): Long = prefs.getLong(key, default)

    // ---- Typed session properties ----

    var serverUrl: String
        get() = getPlain(K_SERVER_URL) ?: ""
        set(value) = putPlain(K_SERVER_URL, value.trim().trimEnd('/'))

    var accountId: String?
        get() = getPlain(K_ACCOUNT_ID)
        set(value) = putPlain(K_ACCOUNT_ID, value)

    var username: String?
        get() = getPlain(K_USERNAME)
        set(value) = putPlain(K_USERNAME, value)

    var deviceId: String?
        get() = getPlain(K_DEVICE_ID)
        set(value) = putPlain(K_DEVICE_ID, value)

    var deviceName: String
        get() = getPlain(K_DEVICE_NAME) ?: android.os.Build.MODEL ?: "Android Device"
        set(value) = putPlain(K_DEVICE_NAME, value)

    var accessToken: String?
        get() = getSecret(K_ACCESS_TOKEN)
        set(value) = putSecret(K_ACCESS_TOKEN, value)

    var refreshToken: String?
        get() = getSecret(K_REFRESH_TOKEN)
        set(value) = putSecret(K_REFRESH_TOKEN, value)

    var amkBytes: ByteArray?
        get() = getSecret(K_AMK)?.let { E2eeCrypto.b64Decode(it) }
        set(value) = putSecret(K_AMK, value?.let { E2eeCrypto.b64Encode(it) })

    var keyVersion: Int
        get() = getLong(K_KEY_VERSION, 1L).toInt()
        set(value) = putLong(K_KEY_VERSION, value.toLong())

    var lastSyncSeq: Long
        get() = getLong(K_LAST_SYNC_SEQ, 0L)
        set(value) = putLong(K_LAST_SYNC_SEQ, value)

    var lastSmsReadMs: Long
        get() = getLong(K_LAST_SMS_READ_MS, 0L)
        set(value) = putLong(K_LAST_SMS_READ_MS, value)

    var lastCallReadMs: Long
        get() = getLong(K_LAST_CALL_READ_MS, 0L)
        set(value) = putLong(K_LAST_CALL_READ_MS, value)

    /** Safety guard: require user confirmation before executing remote call/SMS commands. */
    var requireRemoteConfirmation: Boolean
        get() = getBool(K_REQUIRE_CONFIRM, true)
        set(value) = putBool(K_REQUIRE_CONFIRM, value)

    val isSignedIn: Boolean
        get() = !accessToken.isNullOrBlank() && accountId != null && deviceId != null && amkBytes != null

    fun clearSession(keepServerUrl: Boolean = true) {
        val savedUrl = serverUrl
        val savedDevice = deviceName
        prefs.edit().clear().apply()
        if (keepServerUrl) {
            serverUrl = savedUrl
            deviceName = savedDevice
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "cellcon_vault_master_key_v1"
        private const val PREFS_NAME = "cellcon_secure_prefs"

        private const val K_SERVER_URL = "server_url"
        private const val K_ACCOUNT_ID = "account_id"
        private const val K_USERNAME = "username"
        private const val K_DEVICE_ID = "device_id"
        private const val K_DEVICE_NAME = "device_name"
        private const val K_ACCESS_TOKEN = "access_token_enc"
        private const val K_REFRESH_TOKEN = "refresh_token_enc"
        private const val K_AMK = "amk_enc"
        private const val K_KEY_VERSION = "key_version"
        private const val K_LAST_SYNC_SEQ = "last_sync_seq"
        private const val K_LAST_SMS_READ_MS = "last_sms_read_ms"
        private const val K_LAST_CALL_READ_MS = "last_call_read_ms"
        private const val K_REQUIRE_CONFIRM = "require_remote_confirm"
    }
}
