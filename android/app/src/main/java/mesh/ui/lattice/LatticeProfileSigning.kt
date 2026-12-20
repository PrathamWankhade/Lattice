package mesh.ui.lattice

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * Canonical profile-signing bytes shared with the Rust FFI.
 *
 * A signed profile revision is authenticated with the sender's Ed25519 key
 * over:
 *
 * `"mesh/profile/v1" || revision_be64 || name_len_be32 || name ||
 *  about_len_be32 || about || photo_len_be32 || photo`
 *
 * Lengths are byte lengths (UTF-8 for text, raw decoded bytes for the photo),
 * so Unicode names and non-ASCII about lines sign identically on both sides.
 * Rust builds the same message in `profile_signing_message`; the unit tests
 * pin a known vector so the two encodings cannot drift silently.
 */
object LatticeProfileSigning {
    private const val DOMAIN = "mesh/profile/v1"
    const val SIGNATURE_BYTES = 64

    fun canonicalMessage(
        revision: Long,
        displayName: String,
        about: String,
        photoBytes: ByteArray
    ): ByteArray {
        require(revision > 0L) { "profile revision must be positive" }
        val name = displayName.toByteArray(Charsets.UTF_8)
        val aboutBytes = about.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream(
            15 + 8 + 4 + name.size + 4 + aboutBytes.size + 4 + photoBytes.size
        )
        out.write(DOMAIN.toByteArray(Charsets.UTF_8))
        for (shift in 56 downTo 0 step 8) {
            out.write(((revision ushr shift) and 0xFFL).toInt())
        }
        writeU32(out, name.size)
        out.write(name)
        writeU32(out, aboutBytes.size)
        out.write(aboutBytes)
        writeU32(out, photoBytes.size)
        out.write(photoBytes)
        return out.toByteArray()
    }

    /**
     * SHA-256 digest of the canonical signed bytes for a profile, or null when
     * the photo field is not valid base64. Stored alongside the accepted
     * revision so history replay cannot substitute different fields under a
     * copied signature/revision pair.
     */
    fun profileContentDigest(
        revision: Long,
        displayName: String,
        about: String,
        photoBase64: String?
    ): String? {
        if (revision <= 0L) return null
        val photoBytes = decodePhoto(photoBase64) ?: return null
        val message = canonicalMessage(revision, displayName, about, photoBytes)
        val digest = MessageDigest.getInstance("SHA-256").digest(message)
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /** Decode the transmitted base64 photo to the raw bytes the signature covers. */
    fun decodePhoto(photoBase64: String?): ByteArray? {
        val value = photoBase64?.takeIf { it.isNotBlank() } ?: return ByteArray(0)
        return runCatching { Base64.decode(value, Base64.DEFAULT) }.getOrNull()
    }

    /** Decode a detached Ed25519 signature, rejecting anything not exactly 64 bytes. */
    fun decodeSignature(signatureBase64: String?): ByteArray? {
        if (signatureBase64.isNullOrBlank()) return null
        return runCatching {
            Base64.decode(signatureBase64, Base64.DEFAULT)
        }.getOrNull()?.takeIf { it.size == SIGNATURE_BYTES }
    }

    fun encodeSignature(signature: ByteArray): String {
        require(signature.size == SIGNATURE_BYTES) { "signature must be 64 bytes" }
        return Base64.encodeToString(signature, Base64.NO_WRAP)
    }

    private fun writeU32(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }
}
