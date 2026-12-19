package mesh.ui.lattice

import mesh.ui.bytesToHex

/**
 * Encoding and parsing for the offline identity recovery code.
 *
 * Format: `lattice-key:v1:<ed25519_seed_hex>:<x25519_seed_hex>` where each
 * seed is 32 bytes encoded as 64 hexadecimal characters. The code contains raw
 * private key material: anyone who reads it can impersonate this identity and
 * decrypt messages addressed to it.
 */
object RecoveryCode {
    const val PREFIX = "lattice-key:v1:"
    private val HEX_64 = Regex("^[0-9a-fA-F]{64}$")

    fun encode(edSeed: ByteArray, xSeed: ByteArray): String {
        require(edSeed.size == 32 && xSeed.size == 32) { "identity seeds must be 32 bytes" }
        return PREFIX + bytesToHex(edSeed) + ":" + bytesToHex(xSeed)
    }

    /** Returns the seed pair, or null when the code is malformed. */
    fun parse(code: String): Pair<ByteArray, ByteArray>? {
        val trimmed = code.filterNot { it.isWhitespace() }
        if (!trimmed.startsWith(PREFIX)) return null
        val parts = trimmed.substring(PREFIX.length).split(":")
        if (parts.size != 2) return null
        if (!HEX_64.matches(parts[0]) || !HEX_64.matches(parts[1])) return null
        val ed = hexToBytes(parts[0]) ?: return null
        val x = hexToBytes(parts[1]) ?: return null
        if (ed.all { it == 0.toByte() } || x.all { it == 0.toByte() }) return null
        return ed to x
    }

    private fun hexToBytes(hex: String): ByteArray? {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val value = hex.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null
            out[i] = value.toByte()
        }
        return out
    }
}
