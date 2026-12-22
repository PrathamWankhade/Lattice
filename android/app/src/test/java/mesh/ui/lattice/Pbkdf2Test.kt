package mesh.ui.lattice

import org.junit.Assert.assertEquals
import org.junit.Test

class Pbkdf2Test {
    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    @Test
    fun matchesPublishedPbkdf2HmacSha256Vectors() {
        // RFC-style PBKDF2-HMAC-SHA256 vectors (password, salt, iterations).
        val password = "password"
        val salt = "salt".toByteArray(Charsets.UTF_8)
        val vectors = mapOf(
            1 to "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b",
            2 to "ae4d0c95af6b46d32d0adff928f06dd02a303f8ef3c251dfd6e2d85a95474c43",
            4096 to "c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a"
        )
        for ((iterations, expected) in vectors) {
            val key = Pbkdf2HmacSha256.derive(password, salt, iterations)
            try {
                assertEquals(
                    "PBKDF2 mismatch at $iterations iterations",
                    expected,
                    hex(key)
                )
            } finally {
                key.fill(0)
            }
        }
    }

    @Test
    fun supportsLongPassphrasesAndRejectsInvalidInputs() {
        val key = Pbkdf2HmacSha256.derive(
            "passphrase longer than one SHA-256 block ".repeat(4),
            ByteArray(16) { it.toByte() },
            10
        )
        try {
            org.junit.Assert.assertEquals(32, key.size)
        } finally {
            key.fill(0)
        }
        org.junit.Assert.assertTrue(runCatching {
            Pbkdf2HmacSha256.derive("x", byteArrayOf(1), 0)
        }.isFailure)
        org.junit.Assert.assertTrue(runCatching {
            Pbkdf2HmacSha256.derive("x", ByteArray(0), 1)
        }.isFailure)
    }
}
