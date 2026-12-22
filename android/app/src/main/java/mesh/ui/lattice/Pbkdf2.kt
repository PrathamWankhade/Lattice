package mesh.ui.lattice

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * PBKDF2-HMAC-SHA256 for a single 32-byte output block.
 *
 * Implemented directly over `Mac` because `PBKDF2WithHmacSHA256` is API 26+
 * while Lattice supports API 24. Callers validate the iteration bounds and
 * zeroize the returned key when finished.
 */
internal object Pbkdf2HmacSha256 {
    fun derive(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        require(iterations >= 1) { "iterations must be positive" }
        require(salt.isNotEmpty() && salt.size <= 1024) { "invalid salt length" }
        val password = passphrase.toByteArray(Charsets.UTF_8)
        try {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(password, "HmacSHA256"))
            val block = ByteArray(salt.size + 4)
            System.arraycopy(salt, 0, block, 0, salt.size)
            block[salt.size + 3] = 1
            var u = mac.doFinal(block)
            val result = u.copyOf()
            for (round in 1 until iterations) {
                u = mac.doFinal(u)
                for (i in result.indices) {
                    result[i] = (result[i].toInt() xor u[i].toInt()).toByte()
                }
            }
            u.fill(0)
            return result
        } finally {
            password.fill(0)
        }
    }
}
