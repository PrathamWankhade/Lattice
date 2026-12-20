package mesh.ui.lattice

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encoding and parsing for the offline identity recovery code.
 *
 * Legacy v1 format:
 * `lattice-key:v1:<ed25519_seed_hex>:<x25519_seed_hex>`
 *
 * New backups use the passphrase-encrypted v2 envelope:
 * `lattice-key:v2:pbkdf2-sha256-aes-256-gcm:<iterations>:<salt_hex>:<nonce_hex>:<ciphertext_hex>`
 *
 * The v2 envelope derives a 256-bit key with PBKDF2-HMAC-SHA256 (implemented
 * with `Mac` so it works on minSdk 24, before the JCA PBKDF2-SHA256 provider
 * arrived in API 26), then encrypts and authenticates the 64-byte seed pair
 * with AES-256-GCM. A wrong passphrase, tampered header, or modified
 * ciphertext fails authentication and returns null. The legacy v1 format is
 * still accepted on import so earlier backups can be restored.
 *
 * The code contains raw private key material once decrypted: anyone who reads
 * it (and knows the passphrase) can impersonate this identity and decrypt
 * messages addressed to it.
 */
object RecoveryCode {
    const val PREFIX = "lattice-key:v1:"
    const val PREFIX_V2 = "lattice-key:v2:"
    const val V2_SCHEME = "pbkdf2-sha256-aes-256-gcm"
    const val DEFAULT_ITERATIONS = 120_000

    private const val MIN_ITERATIONS = 10_000
    private const val MAX_ITERATIONS = 300_000
    private const val SALT_BYTES = 16
    private const val NONCE_BYTES = 12
    private const val TAG_BITS = 128
    private const val SEED_PLAINTEXT_BYTES = 64
    private const val AAD = "lattice-key:v2"
    private val HEX_64 = Regex("^[0-9a-fA-F]{64}$")
    private val SECURE_RANDOM = SecureRandom()

    /**
     * Legacy unencrypted v1 encoding. Kept for tests and import
     * compatibility; new backups must use [encodeEncrypted].
     */
    fun encode(edSeed: ByteArray, xSeed: ByteArray): String {
        require(edSeed.size == 32 && xSeed.size == 32) { "identity seeds must be 32 bytes" }
        return PREFIX + bytesToHex(edSeed) + ":" + bytesToHex(xSeed)
    }

    /** Encrypt the seed pair under [passphrase] in the v2 envelope. */
    fun encodeEncrypted(
        edSeed: ByteArray,
        xSeed: ByteArray,
        passphrase: String,
        iterations: Int = DEFAULT_ITERATIONS
    ): String {
        require(edSeed.size == 32 && xSeed.size == 32) { "identity seeds must be 32 bytes" }
        require(passphrase.isNotEmpty()) { "passphrase must not be empty" }
        require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) {
            "iterations must be between $MIN_ITERATIONS and $MAX_ITERATIONS"
        }

        val salt = ByteArray(SALT_BYTES).also(SECURE_RANDOM::nextBytes)
        val nonce = ByteArray(NONCE_BYTES).also(SECURE_RANDOM::nextBytes)
        val plaintext = ByteArray(SEED_PLAINTEXT_BYTES)
        val key = deriveKey(passphrase, salt, iterations)
        try {
            System.arraycopy(edSeed, 0, plaintext, 0, 32)
            System.arraycopy(xSeed, 0, plaintext, 32, 32)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(TAG_BITS, nonce)
            )
            cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))
            val ciphertext = cipher.doFinal(plaintext)
            return PREFIX_V2 + V2_SCHEME + ":" + iterations + ":" +
                bytesToHex(salt) + ":" + bytesToHex(nonce) + ":" + bytesToHex(ciphertext)
        } finally {
            plaintext.fill(0)
            key.fill(0)
        }
    }

    /** True when [code] is a v2 passphrase-encrypted recovery code. */
    fun isEncrypted(code: String): Boolean = normalize(code).startsWith(PREFIX_V2)

    /** Parse a legacy v1 recovery code. */
    fun parse(code: String): Pair<ByteArray, ByteArray>? = parse(code, null)

    /**
     * Parse either a legacy v1 code or a v2 passphrase-encrypted code.
     *
     * [passphrase] is ignored for legacy v1 codes and required for v2 codes.
     * Returns null when the code is malformed, the passphrase is wrong, or the
     * authenticated ciphertext fails verification.
     */
    fun parse(code: String, passphrase: String?): Pair<ByteArray, ByteArray>? {
        val trimmed = normalize(code)
        return when {
            trimmed.startsWith(PREFIX) -> parseLegacy(trimmed)
            trimmed.startsWith(PREFIX_V2) -> {
                if (passphrase.isNullOrEmpty()) return null
                parseEncrypted(trimmed, passphrase)
            }
            else -> null
        }
    }

    private fun parseLegacy(code: String): Pair<ByteArray, ByteArray>? {
        val parts = code.substring(PREFIX.length).split(":")
        if (parts.size != 2) return null
        if (!HEX_64.matches(parts[0]) || !HEX_64.matches(parts[1])) return null
        val ed = hexToBytes(parts[0]) ?: return null
        val x = hexToBytes(parts[1]) ?: return null
        if (ed.all { it == 0.toByte() } || x.all { it == 0.toByte() }) {
            ed.fill(0)
            x.fill(0)
            return null
        }
        return ed to x
    }

    private fun parseEncrypted(code: String, passphrase: String): Pair<ByteArray, ByteArray>? {
        val parts = code.substring(PREFIX_V2.length).split(":")
        if (parts.size != 5 || parts[0] != V2_SCHEME) return null
        val iterations = parts[1].toIntOrNull() ?: return null
        if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) return null
        val salt = hexToBytesExact(parts[2], SALT_BYTES) ?: return null
        val nonce = hexToBytesExact(parts[3], NONCE_BYTES) ?: return null
        val ciphertext = hexToBytesExact(parts[4], SEED_PLAINTEXT_BYTES + TAG_BITS / 8)
            ?: return null

        val key = deriveKey(passphrase, salt, iterations)
        val plaintext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(TAG_BITS, nonce)
            )
            cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))
            cipher.doFinal(ciphertext)
        } catch (_: Exception) {
            null
        } finally {
            key.fill(0)
        }
        if (plaintext == null || plaintext.size != SEED_PLAINTEXT_BYTES) {
            plaintext?.fill(0)
            return null
        }
        val ed = plaintext.copyOfRange(0, 32)
        val x = plaintext.copyOfRange(32, 64)
        plaintext.fill(0)
        if (ed.all { it == 0.toByte() } || x.all { it == 0.toByte() }) {
            ed.fill(0)
            x.fill(0)
            return null
        }
        return ed to x
    }

    /**
     * PBKDF2-HMAC-SHA256 for a single 32-byte output block. Implemented
     * directly over `Mac` because PBKDF2WithHmacSHA256 is API 26+ while this
     * app supports API 24.
     */
    private fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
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

    private fun normalize(code: String): String = code.filterNot { it.isWhitespace() }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun hexToBytesExact(hex: String, length: Int): ByteArray? {
        if (hex.length != length * 2) return null
        return hexToBytes(hex)
    }
}
