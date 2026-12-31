package com.uconnection.cellcon

import com.uconnection.cellcon.crypto.E2eeCrypto
import com.uconnection.cellcon.crypto.KdfParams
import com.uconnection.cellcon.data.repo.PhoneNormalizer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import javax.crypto.AEADBadTagException

class E2eeCryptoTest {

    @Test
    fun amkWrapAndUnwrapRoundtrip() {
        val fastParams = KdfParams(iterations = 10_000, hashLen = 32)
        val material = E2eeCrypto.createAccountKeyMaterial("Alice", "correct horse battery", fastParams)
        val unwrapped = E2eeCrypto.unwrapAccountMasterKey(
            username = "alice",
            password = "correct horse battery",
            kdfSaltB64 = material.kdfSaltB64,
            kdfParams = material.kdfParams,
            wrappedAmk = material.wrappedAmk,
        )
        assertArrayEquals(material.amkBytes, unwrapped)
    }

    @Test(expected = AEADBadTagException::class)
    fun syncPayloadAadMismatchFails() {
        val amk = E2eeCrypto.randomBytes(32)
        val env = E2eeCrypto.encryptSyncPayload(
            amk = amk,
            accountId = "acc_1",
            kind = "sms",
            itemId = "sms_1234",
            jsonUtf8 = """{"body":"hello"}""",
        )
        // Decrypting with a different itemId MUST fail GCM authentication
        E2eeCrypto.decryptSyncPayload(
            amk = amk,
            accountId = "acc_1",
            kind = "sms",
            itemId = "sms_9999",
            envelope = env,
        )
    }

    @Test
    fun syncAndCommandRoundtrip() {
        val amk = E2eeCrypto.randomBytes(32)
        val env = E2eeCrypto.encryptSyncPayload(amk, "acc_1", "call", "call_abc1", """{"durationSec":42}""")
        val plain = E2eeCrypto.decryptSyncPayload(amk, "acc_1", "call", "call_abc1", env)
        assertEquals("""{"durationSec":42}""", plain)

        val cmdEnv = E2eeCrypto.encryptCommandPayload(amk, "acc_1", "cmd_1", "send_sms", """{"targetNumber":"+15551234567","messageBody":"Hi"}""")
        val cmdPlain = E2eeCrypto.decryptCommandPayload(amk, "acc_1", "cmd_1", "send_sms", cmdEnv)
        assertEquals("""{"targetNumber":"+15551234567","messageBody":"Hi"}""", cmdPlain)
    }

    @Test
    fun phoneNormalizationMatchesLastTenDigits() {
        assertEquals("5551234567", PhoneNormalizer.normalize("+1 (555) 123-4567"))
        assertEquals("5551234567", PhoneNormalizer.normalize("555-123-4567"))
        assertNotEquals(PhoneNormalizer.normalize("5551112222"), PhoneNormalizer.normalize("5551113333"))
    }
}
