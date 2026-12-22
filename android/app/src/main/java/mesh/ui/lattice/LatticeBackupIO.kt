package mesh.ui.lattice

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * Stable, bounded input reader for selected backup files.
 *
 * The whole file is never accumulated through an unbounded
 * `ByteArrayOutputStream`: encrypted envelopes are validated from their
 * 44-byte header and allocated once at their exact declared size, while
 * legacy JSON is accumulated with a cap enforced before every growth.
 * Oversized or mismatched inputs therefore fail with a user-readable error
 * before any database, preference or file mutation and without allocator
 * internals leaking into the UI.
 */
internal class BackupReadException(message: String) : Exception(message)

internal sealed class BackupFileRead {
    class EncryptedEnvelope(val bytes: ByteArray) : BackupFileRead()
    class LegacyJson(val bytes: ByteArray) : BackupFileRead()
}

internal object LatticeBackupInputReader {
    private const val CHUNK_BYTES = 64 * 1024

    /**
     * Read [input] exactly once and classify it as an encrypted envelope or a
     * bounded legacy JSON document. [declaredSize] is the provider-reported
     * byte length when reliably known (> 0); it is used only for early size
     * rejection and is verified against the envelope header before allocation.
     */
    fun readBackupFile(input: InputStream, declaredSize: Long? = null): BackupFileRead {
        val declared = declaredSize?.takeIf { it > 0L }
        if (declared != null && declared > LatticeBackupEnvelope.MAX_ENVELOPE_BYTES.toLong()) {
            throw BackupReadException(LatticeBackupErrors.FILE_TOO_LARGE)
        }
        val head = ByteArray(4)
        val headLen = readFully(input, head, 0, head.size)
        if (headLen == 4 && LatticeBackupEnvelope.isEncrypted(head)) {
            val header = ByteArray(LatticeBackupEnvelope.HEADER_SIZE)
            System.arraycopy(head, 0, header, 0, head.size)
            val rest = readFully(
                input, header, head.size, header.size - head.size
            )
            if (rest != header.size - head.size) {
                throw BackupReadException(LatticeBackupErrors.DAMAGED)
            }
            val total = when (val check = LatticeBackupEnvelope.checkHeader(header)) {
                is LatticeBackupEnvelope.HeaderCheck.Valid -> check.totalBytes
                LatticeBackupEnvelope.HeaderCheck.TooLarge ->
                    throw BackupReadException(LatticeBackupErrors.FILE_TOO_LARGE)
                LatticeBackupEnvelope.HeaderCheck.Invalid ->
                    throw BackupReadException(LatticeBackupErrors.DAMAGED)
            }
            if (declared != null && declared != total.toLong()) {
                throw BackupReadException(LatticeBackupErrors.DAMAGED)
            }
            val envelope = allocate(total)
            System.arraycopy(header, 0, envelope, 0, header.size)
            val bodyLen = total - header.size
            if (readFully(input, envelope, header.size, bodyLen) != bodyLen) {
                throw BackupReadException(LatticeBackupErrors.DAMAGED)
            }
            val trailing = readOneByte(input)
            if (trailing >= 0) {
                // A valid header cannot have bytes beyond its declared frame.
                // If the frame is already at the global cap, the input is over
                // the envelope limit as well.
                val message = if (total.toLong() >= LatticeBackupEnvelope.MAX_ENVELOPE_BYTES.toLong()) {
                    LatticeBackupErrors.FILE_TOO_LARGE
                } else {
                    LatticeBackupErrors.DAMAGED
                }
                throw BackupReadException(message)
            }
            return BackupFileRead.EncryptedEnvelope(envelope)
        }
        if (declared != null && declared > LatticeBackupJson.MAX_LEGACY_JSON_BYTES.toLong()) {
            throw BackupReadException(LatticeBackupErrors.FILE_TOO_LARGE)
        }
        val bytes = readBoundedLegacy(input, head, headLen)
        return BackupFileRead.LegacyJson(bytes)
    }

    /**
     * Inspect only the header of an encrypted envelope (or a bounded legacy
     * JSON document) so selecting a file cannot allocate an oversized body.
     */
    fun inspectKind(
        input: InputStream,
        declaredSize: Long? = null
    ): LatticeBackupFileKind {
        val declared = declaredSize?.takeIf { it > 0L }
        if (declared != null && declared > LatticeBackupEnvelope.MAX_ENVELOPE_BYTES.toLong()) {
            throw BackupReadException(LatticeBackupErrors.FILE_TOO_LARGE)
        }
        val head = ByteArray(4)
        val headLen = readFully(input, head, 0, head.size)
        if (headLen == 4 && LatticeBackupEnvelope.isEncrypted(head)) {
            val header = ByteArray(LatticeBackupEnvelope.HEADER_SIZE)
            System.arraycopy(head, 0, header, 0, head.size)
            val rest = readFully(input, header, head.size, header.size - head.size)
            if (rest != header.size - head.size) {
                throw BackupReadException(LatticeBackupErrors.DAMAGED)
            }
            val total = when (val check = LatticeBackupEnvelope.checkHeader(header)) {
                is LatticeBackupEnvelope.HeaderCheck.Valid -> check.totalBytes
                LatticeBackupEnvelope.HeaderCheck.TooLarge ->
                    throw BackupReadException(LatticeBackupErrors.FILE_TOO_LARGE)
                LatticeBackupEnvelope.HeaderCheck.Invalid ->
                    throw BackupReadException(LatticeBackupErrors.DAMAGED)
            }
            if (declared != null && declared != total.toLong()) {
                throw BackupReadException(LatticeBackupErrors.DAMAGED)
            }
            return LatticeBackupFileKind.ENCRYPTED_V2
        }
        if (declared != null && declared > LatticeBackupJson.MAX_LEGACY_JSON_BYTES.toLong()) {
            throw BackupReadException(LatticeBackupErrors.FILE_TOO_LARGE)
        }
        val bytes = readBoundedLegacy(input, head, headLen)
        val text = decodeBackupUtf8Strict(bytes) ?: return LatticeBackupFileKind.UNKNOWN
        return if (LatticeBackupJson.isLegacyJson(text)) {
            LatticeBackupFileKind.LEGACY_PLAINTEXT_V1
        } else {
            LatticeBackupFileKind.UNKNOWN
        }
    }

    /**
     * Read a bounded plain byte stream (used for local export inputs, which
     * are not envelope/JSON framed) without unbounded buffer growth.
     */
    fun readPlainBounded(
        input: InputStream,
        maxBytes: Int,
        declaredSize: Long? = null
    ): ByteArray {
        val declared = declaredSize?.takeIf { it > 0L }
        if (declared != null && declared > maxBytes.toLong()) {
            throw BackupReadException(LatticeBackupErrors.FILE_TOO_LARGE)
        }
        return readBounded(input, 0, null, 0, maxBytes)
    }

    private fun allocate(size: Int): ByteArray = try {
        ByteArray(size)
    } catch (_: OutOfMemoryError) {
        throw BackupReadException(LatticeBackupErrors.FILE_TOO_LARGE)
    }

    private fun readBoundedLegacy(
        input: InputStream,
        prefix: ByteArray,
        prefixLen: Int
    ): ByteArray = readBounded(
        input = input,
        prefixOffset = 0,
        prefix = prefix,
        prefixLen = prefixLen,
        maxBytes = LatticeBackupJson.MAX_LEGACY_JSON_BYTES
    )

    private fun readBounded(
        input: InputStream,
        prefixOffset: Int,
        prefix: ByteArray?,
        prefixLen: Int,
        maxBytes: Int
    ): ByteArray {
        if (prefixLen < 0 || prefixLen > maxBytes) {
            throw BackupReadException(LatticeBackupErrors.FILE_TOO_LARGE)
        }
        val initial = when {
            maxBytes <= 0 -> 0
            else -> minOf(maxBytes.toLong(), maxOf(4096L, prefixLen.toLong())).toInt()
        }
        var buffer = allocate(initial)
        if (prefix != null && prefixLen > 0) {
            System.arraycopy(prefix, prefixOffset, buffer, 0, prefixLen)
        }
        var total = prefixLen
        val chunk = ByteArray(CHUNK_BYTES)
        while (true) {
            val read = try {
                input.read(chunk)
            } catch (_: Exception) {
                throw BackupReadException(LatticeBackupErrors.DAMAGED)
            }
            if (read < 0) break
            if (read == 0) continue
            val nextTotal = total.toLong() + read.toLong()
            if (nextTotal > maxBytes.toLong()) {
                throw BackupReadException(LatticeBackupErrors.FILE_TOO_LARGE)
            }
            val needed = nextTotal.toInt()
            if (needed > buffer.size) {
                var grown = maxOf(buffer.size.toLong() * 2L, needed.toLong())
                if (grown > maxBytes.toLong()) grown = maxBytes.toLong()
                if (grown < needed.toLong()) grown = needed.toLong()
                val resized = try {
                    buffer.copyOf(grown.toInt())
                } catch (_: OutOfMemoryError) {
                    throw BackupReadException(LatticeBackupErrors.FILE_TOO_LARGE)
                }
                buffer = resized
            }
            System.arraycopy(chunk, 0, buffer, total, read)
            total = needed
        }
        if (total == buffer.size) return buffer
        return try {
            buffer.copyOf(total)
        } catch (_: OutOfMemoryError) {
            throw BackupReadException(LatticeBackupErrors.FILE_TOO_LARGE)
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray, offset: Int, length: Int): Int {
        var total = 0
        while (total < length) {
            val read = try {
                input.read(buffer, offset + total, length - total)
            } catch (_: Exception) {
                break
            }
            if (read < 0) break
            if (read == 0) {
                // Guard against a pathological stream that never makes progress.
                val single = try {
                    input.read()
                } catch (_: Exception) {
                    -1
                }
                if (single < 0) break
                buffer[offset + total] = single.toByte()
                total++
                continue
            }
            total += read
        }
        return total
    }

    private fun readOneByte(input: InputStream): Int = try {
        input.read()
    } catch (_: Exception) {
        throw BackupReadException(LatticeBackupErrors.DAMAGED)
    }
}

internal fun decodeBackupUtf8Strict(bytes: ByteArray): String? = try {
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
} catch (_: Exception) {
    null
}

/** Pure file transaction helpers used by metadata application and recovery. */
internal object LatticeBackupFiles {
    const val RESTORE_TEMP_PREFIX = ".restore-"
    const val RESTORE_TEMP_SUFFIX = ".tmp"

    fun isRestoreTempName(name: String): Boolean {
        if (!name.startsWith(RESTORE_TEMP_PREFIX) || !name.endsWith(RESTORE_TEMP_SUFFIX)) {
            return false
        }
        val token = name.substring(
            RESTORE_TEMP_PREFIX.length,
            name.length - RESTORE_TEMP_SUFFIX.length
        )
        return token.isNotEmpty() && token.all { it.isDigit() }
    }

    /** Remove orphan restore temp files a killed process left behind. */
    fun cleanupRestoreTemps(filesDir: File, subdirectories: List<String>): Int {
        var removed = 0
        for (name in subdirectories) {
            val dir = File(filesDir, name)
            if (!dir.isDirectory) continue
            val files = dir.listFiles() ?: continue
            for (file in files) {
                if (!file.isFile || !isRestoreTempName(file.name)) continue
                if (runCatching { file.delete() }.getOrDefault(false) || !file.exists()) {
                    removed++
                }
            }
        }
        return removed
    }

    /**
     * Atomically replace [name] inside [dir] on filesystems where rename
     * replaces the destination. A delete+rename fallback exists only for
     * platforms where rename-to-existing is refused. The temporary sibling is
     * always removed on ordinary failures.
     */
    fun writeFileAtomically(
        dir: File,
        name: String,
        bytes: ByteArray,
        token: Long = System.nanoTime()
    ): File {
        if (!dir.exists() && !dir.mkdirs()) error("Could not create restore directory")
        val target = File(dir, name)
        if (target.canonicalFile.parentFile != dir.canonicalFile) {
            error("Invalid restore file path")
        }
        val tmp = File(dir, "$RESTORE_TEMP_PREFIX$token$RESTORE_TEMP_SUFFIX")
        try {
            FileOutputStream(tmp).use { output ->
                output.write(bytes)
                output.flush()
            }
            if (!tmp.renameTo(target)) {
                if (target.exists() && !target.delete()) {
                    error("Could not replace restored file")
                }
                if (!tmp.renameTo(target)) {
                    target.delete()
                    if (!tmp.renameTo(target)) error("Could not write restored file")
                }
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
        return target
    }
}
