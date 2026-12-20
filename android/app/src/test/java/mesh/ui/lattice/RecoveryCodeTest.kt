package mesh.ui.lattice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryCodeTest {
    private val edSeed = ByteArray(32) { (it * 3 + 1).toByte() }
    private val xSeed = ByteArray(32) { (it * 5 + 7).toByte() }
    private val passphrase = "correct horse battery staple"

    @Test
    fun encryptedV2RoundTripRequiresTheSamePassphrase() {
        val code = RecoveryCode.encodeEncrypted(edSeed, xSeed, passphrase, iterations = 10_000)
        assertTrue(code.startsWith(RecoveryCode.PREFIX_V2))
        assertTrue(RecoveryCode.isEncrypted(code))

        val parsed = RecoveryCode.parse(code, passphrase)
        assertNotNull(parsed)
        assertArrayEquals(edSeed, parsed!!.first)
        assertArrayEquals(xSeed, parsed.second)

        assertNull(RecoveryCode.parse(code, "wrong passphrase"))
        assertNull(RecoveryCode.parse(code, null))
        assertNull(RecoveryCode.parse(code, ""))
    }

    @Test
    fun encryptedV2RejectsTamperedSchemeSaltIterationsAndCiphertext() {
        val code = RecoveryCode.encodeEncrypted(edSeed, xSeed, passphrase, iterations = 10_000)
        val parts = code.split(":").toMutableList()
        assertEquals(7, parts.size)

        val wrongScheme = parts.toMutableList().also { it[2] = "pbkdf2-sha256-aes-128-gcm" }
        assertNull(RecoveryCode.parse(wrongScheme.joinToString(":"), passphrase))

        val tamperedSalt = parts.toMutableList().also {
            it[4] = (if (it[4][0] == '0') "1" else "0") + it[4].substring(1)
        }
        assertNull(RecoveryCode.parse(tamperedSalt.joinToString(":"), passphrase))

        val tamperedIterations = parts.toMutableList().also { it[3] = "10001" }
        assertNull(RecoveryCode.parse(tamperedIterations.joinToString(":"), passphrase))

        val tamperedNonce = parts.toMutableList().also {
            it[5] = (if (it[5][0] == '0') "1" else "0") + it[5].substring(1)
        }
        assertNull(RecoveryCode.parse(tamperedNonce.joinToString(":"), passphrase))

        val tamperedCiphertext = parts.toMutableList().also {
            val last = it[6].last()
            it[6] = it[6].dropLast(1) + if (last == '0') '1' else '0'
        }
        assertNull(RecoveryCode.parse(tamperedCiphertext.joinToString(":"), passphrase))
    }

    @Test
    fun encryptedV2ValidatesIterationBoundsAndMalformedEnvelopes() {
        val code = RecoveryCode.encodeEncrypted(edSeed, xSeed, passphrase, iterations = 10_000)
        val parts = code.split(":").toMutableList()
        parts[3] = "9999"
        assertNull(RecoveryCode.parse(parts.joinToString(":"), passphrase))
        parts[3] = "300001"
        assertNull(RecoveryCode.parse(parts.joinToString(":"), passphrase))

        val shortCiphertext = code.dropLast(2)
        assertNull(RecoveryCode.parse(shortCiphertext, passphrase))
        assertNull(RecoveryCode.parse("lattice-key:v2:not-our-scheme", passphrase))

        val tooLow = runCatching {
            RecoveryCode.encodeEncrypted(edSeed, xSeed, passphrase, iterations = 9_999)
        }
        assertTrue(tooLow.isFailure)
        val emptyPass = runCatching {
            RecoveryCode.encodeEncrypted(edSeed, xSeed, "", iterations = 10_000)
        }
        assertTrue(emptyPass.isFailure)
    }

    @Test
    fun legacyV1CodeStillImportsWithOrWithoutAPassphrase() {
        val legacy = RecoveryCode.encode(edSeed, xSeed)
        assertTrue(legacy.startsWith(RecoveryCode.PREFIX))
        assertFalse(RecoveryCode.isEncrypted(legacy))

        val parsed = RecoveryCode.parse(legacy)
        assertNotNull(parsed)
        assertArrayEquals(edSeed, parsed!!.first)
        assertArrayEquals(xSeed, parsed.second)
        // Older codes are not encrypted, so a supplied passphrase is irrelevant.
        val parsedWithPass = RecoveryCode.parse(legacy, "ignored")
        assertNotNull(parsedWithPass)
        assertArrayEquals(edSeed, parsedWithPass!!.first)

        assertNull(RecoveryCode.parse("lattice-key:v1:abcd:ef01"))
        assertNull(RecoveryCode.parse(RecoveryCode.encode(ByteArray(32), xSeed)))
        assertNull(RecoveryCode.parse("not-a-recovery-code", passphrase))
    }

    @Test
    fun whitespaceInPastedCodesIsIgnored() {
        val code = RecoveryCode.encodeEncrypted(edSeed, xSeed, passphrase, iterations = 10_000)
        val wrapped = "  " + code.chunked(24).joinToString("\n") + "  "
        val parsed = RecoveryCode.parse(wrapped, passphrase)
        assertNotNull(parsed)
        assertArrayEquals(edSeed, parsed!!.first)
        assertArrayEquals(xSeed, parsed.second)
    }
}
