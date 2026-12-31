package com.uconnection.cellcon.crypto

import kotlinx.serialization.Serializable

@Serializable
data class EncryptedEnvelope(
    val ciphertext: String,
    val nonce: String,
    val tag: String,
    val keyVersion: Int = 1,
)

@Serializable
data class KdfParams(
    val alg: String = "PBKDF2-HMAC-SHA256",
    val iterations: Int = 210_000,
    val hashLen: Int = 32,
)

@Serializable
data class AccountKeyMaterial(
    val authKeyB64: String,
    val authSaltB64: String,
    val kdfSaltB64: String,
    val kdfParams: KdfParams,
    val wrappedAmk: EncryptedEnvelope,
    val amkBytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AccountKeyMaterial) return false
        return authKeyB64 == other.authKeyB64 &&
            authSaltB64 == other.authSaltB64 &&
            kdfSaltB64 == other.kdfSaltB64 &&
            kdfParams == other.kdfParams &&
            wrappedAmk == other.wrappedAmk &&
            amkBytes.contentEquals(other.amkBytes)
    }

    override fun hashCode(): Int {
        var result = authKeyB64.hashCode()
        result = 31 * result + authSaltB64.hashCode()
        result = 31 * result + kdfSaltB64.hashCode()
        result = 31 * result + kdfParams.hashCode()
        result = 31 * result + wrappedAmk.hashCode()
        result = 31 * result + amkBytes.contentHashCode()
        return result
    }
}
