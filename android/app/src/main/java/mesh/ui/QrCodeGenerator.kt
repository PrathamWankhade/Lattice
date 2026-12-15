package mesh.ui

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.WriterException
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import java.util.Hashtable

/** Prefix used by the Lattice QR format. */
const val QR_PREFIX = "lattice:"
/** Legacy prefix accepted for backward compatibility. */
const val QR_PREFIX_LEGACY = "onebitmesh:"

/**
 * Generates a QR code bitmap from text using ZXing.
 */
fun generateQrCode(text: String, size: Int): Bitmap {
    val writer = QRCodeWriter()
    val hints = Hashtable<EncodeHintType, Any>()
    hints[EncodeHintType.CHARACTER_SET] = "UTF-8"
    hints[EncodeHintType.MARGIN] = 1
    val bitMatrix: BitMatrix = try {
        writer.encode(text, BarcodeFormat.QR_CODE, size, size, hints)
    } catch (e: WriterException) {
        throw RuntimeException("QR code generation failed", e)
    }

    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    for (x in 0 until size) {
        for (y in 0 until size) {
            bitmap.setPixel(x, y, if (bitMatrix.get(x, y)) Color.BLACK else Color.WHITE)
        }
    }
    return bitmap
}

/** Formats a 60-bit safety number (8 bytes) as space-separated hex groups. */
fun formatSafetyNumber(bytes: ByteArray): String =
    bytes.joinToString(" ") { "%02x".format(it) }

/** First 6 hex characters, for a quick verbal comparison. */
fun shortVerificationCode(bytes: ByteArray): String =
    bytesToHex(bytes).take(6).uppercase()

fun bytesToHex(bytes: ByteArray): String =
    bytes.joinToString("") { "%02x".format(it) }

fun hexToBytes(hex: String): ByteArray {
    val clean = hex.trim()
    if (clean.isEmpty() || clean.length % 2 != 0) return ByteArray(0)
    val out = ByteArray(clean.length / 2)
    for (i in out.indices) {
        val hi = Character.digit(clean[i * 2], 16)
        val lo = Character.digit(clean[i * 2 + 1], 16)
        if (hi < 0 || lo < 0) return ByteArray(0)
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

/**
 * QR payload for one peer card: our own Ed25519 key plus the safety number we
 * computed for that peer. The other phone scans it, recomputes the safety
 * number with the same symmetric hash, and compares.
 */
fun buildPeerQrText(ourPublicKey: ByteArray, safetyNumber: ByteArray): String =
    "$QR_PREFIX${bytesToHex(ourPublicKey)}:${bytesToHex(safetyNumber)}"
