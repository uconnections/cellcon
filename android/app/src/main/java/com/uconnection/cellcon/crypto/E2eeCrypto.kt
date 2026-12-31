package com.uconnection.cellcon.crypto

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Zero-knowledge E2EE cryptography matching docs/E2EE_PROTOCOL.md (v1).
 *
 * Uses only standard JDK / Android crypto APIs:
 * - PBKDF2WithHmacSHA256 for password -> authKey & encKek (distinct salts)
 * - RFC 5869 HKDF-SHA256 for domain-separated subkeys
 * - AES/GCM/NoPadding (256-bit key, 96-bit nonce, 128-bit tag) with AAD binding
 */
object E2eeCrypto {
    private const val NONCE_BYTES = 12
    private const val TAG_BYTES = 16
    private const val TAG_BITS = TAG_BYTES * 8
    private const val KEY_BYTES = 32
    private const val SALT_BYTES = 16
    private val HKDF_SALT = "cellcon:v1:salt".toByteArray(StandardCharsets.UTF_8)
    private val rng = SecureRandom()

    fun randomBytes(length: Int): ByteArray = ByteArray(length).also { rng.nextBytes(it) }

    fun b64Encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun b64Decode(value: String): ByteArray = Base64.getDecoder().decode(value)

    fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** Generates a deterministic opaque item ID without leaking raw phone numbers or text. */
    fun opaqueItemId(prefix: String, canonicalIdentity: String): String {
        return "${prefix}_${sha256Hex(canonicalIdentity).take(32)}"
    }

    fun derivePasswordKey(password: CharArray, salt: ByteArray, params: KdfParams): ByteArray {
        val spec = PBEKeySpec(password, salt, params.iterations, params.hashLen * 8)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return factory.generateSecret(spec).encoded
    }

    fun hkdfSha256(ikm: ByteArray, info: String, salt: ByteArray = HKDF_SALT, length: Int = KEY_BYTES): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)

        val infoBytes = info.toByteArray(StandardCharsets.UTF_8)
        val out = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            val stepMac = Mac.getInstance("HmacSHA256")
            stepMac.init(SecretKeySpec(prk, "HmacSHA256"))
            stepMac.update(t)
            stepMac.update(infoBytes)
            stepMac.update(counter.toByte())
            t = stepMac.doFinal()
            val copyLen = minOf(t.size, length - offset)
            System.arraycopy(t, 0, out, offset, copyLen)
            offset += copyLen
            counter++
        }
        return out
    }

    fun encryptAesGcm(
        key: ByteArray,
        plaintext: ByteArray,
        aad: String,
        keyVersion: Int = 1,
    ): EncryptedEnvelope {
        require(key.size == KEY_BYTES) { "AES-256-GCM key must be 32 bytes" }
        val nonce = randomBytes(NONCE_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(TAG_BITS, nonce),
        )
        cipher.updateAAD(aad.toByteArray(StandardCharsets.UTF_8))
        val combined = cipher.doFinal(plaintext)
        val ctLen = combined.size - TAG_BYTES
        val ciphertext = combined.copyOfRange(0, ctLen)
        val tag = combined.copyOfRange(ctLen, combined.size)
        return EncryptedEnvelope(
            ciphertext = b64Encode(ciphertext),
            nonce = b64Encode(nonce),
            tag = b64Encode(tag),
            keyVersion = keyVersion,
        )
    }

    fun decryptAesGcm(
        key: ByteArray,
        envelope: EncryptedEnvelope,
        aad: String,
    ): ByteArray {
        require(key.size == KEY_BYTES) { "AES-256-GCM key must be 32 bytes" }
        val nonce = b64Decode(envelope.nonce)
        val ciphertext = b64Decode(envelope.ciphertext)
        val tag = b64Decode(envelope.tag)
        require(nonce.size == NONCE_BYTES) { "Invalid GCM nonce length" }
        require(tag.size == TAG_BYTES) { "Invalid GCM tag length" }
        val combined = ByteArray(ciphertext.size + tag.size)
        System.arraycopy(ciphertext, 0, combined, 0, ciphertext.size)
        System.arraycopy(tag, 0, combined, ciphertext.size, tag.size)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(TAG_BITS, nonce),
        )
        cipher.updateAAD(aad.toByteArray(StandardCharsets.UTF_8))
        return cipher.doFinal(combined)
    }

    // ---- Protocol AAD helpers ----

    fun amkAad(username: String, keyVersion: Int): String =
        "cellcon:v1:amk:${username.trim().lowercase()}:kv=$keyVersion"

    fun syncItemAad(accountId: String, kind: String, itemId: String, keyVersion: Int): String =
        "cellcon:v1:item:$accountId:$kind:$itemId:kv=$keyVersion"

    fun commandAad(accountId: String, commandId: String, commandType: String, keyVersion: Int): String =
        "cellcon:v1:cmd:$accountId:$commandId:$commandType:kv=$keyVersion"

    fun commandResultAad(accountId: String, commandId: String, keyVersion: Int): String =
        "cellcon:v1:cmdres:$accountId:$commandId:kv=$keyVersion"

    // ---- High-level account & payload helpers ----

    fun createAccountKeyMaterial(
        username: String,
        password: String,
        params: KdfParams = KdfParams(),
    ): AccountKeyMaterial {
        val pwChars = password.toCharArray()
        return try {
            val authSalt = randomBytes(SALT_BYTES)
            val kdfSalt = randomBytes(SALT_BYTES)
            val authKey = derivePasswordKey(pwChars, authSalt, params)
            val encKek = derivePasswordKey(pwChars, kdfSalt, params)
            val amk = randomBytes(KEY_BYTES)
            val wrappedAmk = encryptAesGcm(
                key = encKek,
                plaintext = amk,
                aad = amkAad(username, 1),
                keyVersion = 1,
            )
            encKek.fill(0)
            AccountKeyMaterial(
                authKeyB64 = b64Encode(authKey),
                authSaltB64 = b64Encode(authSalt),
                kdfSaltB64 = b64Encode(kdfSalt),
                kdfParams = params,
                wrappedAmk = wrappedAmk,
                amkBytes = amk,
            )
        } finally {
            pwChars.fill('\u0000')
        }
    }

    fun unwrapAccountMasterKey(
        username: String,
        password: String,
        kdfSaltB64: String,
        kdfParams: KdfParams,
        wrappedAmk: EncryptedEnvelope,
    ): ByteArray {
        val pwChars = password.toCharArray()
        return try {
            val kek = derivePasswordKey(pwChars, b64Decode(kdfSaltB64), kdfParams)
            try {
                decryptAesGcm(kek, wrappedAmk, amkAad(username, wrappedAmk.keyVersion))
            } finally {
                kek.fill(0)
            }
        } finally {
            pwChars.fill('\u0000')
        }
    }

    fun encryptSyncPayload(
        amk: ByteArray,
        accountId: String,
        kind: String,
        itemId: String,
        jsonUtf8: String,
        keyVersion: Int = 1,
    ): EncryptedEnvelope {
        val subkey = hkdfSha256(amk, "sync-item:$kind:kv=$keyVersion")
        return try {
            encryptAesGcm(
                key = subkey,
                plaintext = jsonUtf8.toByteArray(StandardCharsets.UTF_8),
                aad = syncItemAad(accountId, kind, itemId, keyVersion),
                keyVersion = keyVersion,
            )
        } finally {
            subkey.fill(0)
        }
    }

    fun decryptSyncPayload(
        amk: ByteArray,
        accountId: String,
        kind: String,
        itemId: String,
        envelope: EncryptedEnvelope,
    ): String {
        val subkey = hkdfSha256(amk, "sync-item:$kind:kv=${envelope.keyVersion}")
        return try {
            val plain = decryptAesGcm(
                key = subkey,
                envelope = envelope,
                aad = syncItemAad(accountId, kind, itemId, envelope.keyVersion),
            )
            String(plain, StandardCharsets.UTF_8)
        } finally {
            subkey.fill(0)
        }
    }

    fun encryptCommandPayload(
        amk: ByteArray,
        accountId: String,
        commandId: String,
        commandType: String,
        jsonUtf8: String,
        keyVersion: Int = 1,
    ): EncryptedEnvelope {
        val subkey = hkdfSha256(amk, "remote-cmd:kv=$keyVersion")
        return try {
            encryptAesGcm(
                key = subkey,
                plaintext = jsonUtf8.toByteArray(StandardCharsets.UTF_8),
                aad = commandAad(accountId, commandId, commandType, keyVersion),
                keyVersion = keyVersion,
            )
        } finally {
            subkey.fill(0)
        }
    }

    fun decryptCommandPayload(
        amk: ByteArray,
        accountId: String,
        commandId: String,
        commandType: String,
        envelope: EncryptedEnvelope,
    ): String {
        val subkey = hkdfSha256(amk, "remote-cmd:kv=${envelope.keyVersion}")
        return try {
            val plain = decryptAesGcm(
                key = subkey,
                envelope = envelope,
                aad = commandAad(accountId, commandId, commandType, envelope.keyVersion),
            )
            String(plain, StandardCharsets.UTF_8)
        } finally {
            subkey.fill(0)
        }
    }

    fun encryptCommandResult(
        amk: ByteArray,
        accountId: String,
        commandId: String,
        jsonUtf8: String,
        keyVersion: Int = 1,
    ): EncryptedEnvelope {
        val subkey = hkdfSha256(amk, "remote-cmd:kv=$keyVersion")
        return try {
            encryptAesGcm(
                key = subkey,
                plaintext = jsonUtf8.toByteArray(StandardCharsets.UTF_8),
                aad = commandResultAad(accountId, commandId, keyVersion),
                keyVersion = keyVersion,
            )
        } finally {
            subkey.fill(0)
        }
    }

    fun decryptCommandResult(
        amk: ByteArray,
        accountId: String,
        commandId: String,
        envelope: EncryptedEnvelope,
    ): String {
        val subkey = hkdfSha256(amk, "remote-cmd:kv=${envelope.keyVersion}")
        return try {
            val plain = decryptAesGcm(
                key = subkey,
                envelope = envelope,
                aad = commandResultAad(accountId, commandId, envelope.keyVersion),
            )
            String(plain, StandardCharsets.UTF_8)
        } finally {
            subkey.fill(0)
        }
    }
}
