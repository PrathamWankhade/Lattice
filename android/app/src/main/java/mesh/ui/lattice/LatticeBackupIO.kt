package mesh.ui.lattice

import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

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
    // Max consecutive zero-byte reads before treating as EOF to prevent infinite loops.
    private const val MAX_ZERO_READS = 10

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
        var consecutiveZeroReads = 0
        while (true) {
            val read = try {
                input.read(chunk)
            } catch (_: Exception) {
                throw BackupReadException(LatticeBackupErrors.DAMAGED)
            }
            if (read < 0) break
            if (read == 0) {
                consecutiveZeroReads++
                if (consecutiveZeroReads >= MAX_ZERO_READS) {
                    // Stream is not making progress; this is not a valid EOF condition.
                    throw BackupReadException(LatticeBackupErrors.DAMAGED)
                }
                continue
            }
            consecutiveZeroReads = 0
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
        var consecutiveZeroReads = 0
        while (total < length) {
            val read = try {
                input.read(buffer, offset + total, length - total)
            } catch (_: Exception) {
                throw BackupReadException(LatticeBackupErrors.DAMAGED)
            }
            if (read < 0) break
            if (read == 0) {
                consecutiveZeroReads++
                if (consecutiveZeroReads >= MAX_ZERO_READS) {
                    throw BackupReadException(LatticeBackupErrors.DAMAGED)
                }
                continue
            }
            consecutiveZeroReads = 0
            total += read
        }
        if (total < length) {
            throw BackupReadException(LatticeBackupErrors.DAMAGED)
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
        // Accept UUID tokens (with hyphens) and numeric tokens (including negative).
        if (token.isEmpty()) return false
        if (token.all { it.isDigit() || it == '-' }) return true
        return runCatching { UUID.fromString(token) }.isSuccess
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
     * Atomically replace [name] inside [dir] on the same filesystem.
     *
     * Strategy:
     * 1. Write to a temporary file in the same directory.
     * 2. Sync the temporary file to ensure data is on disk.
     * 3. On API 26+ (Android 8.0+), use Files.move with ATOMIC_MOVE | REPLACE_EXISTING
     *    for guaranteed atomic replacement.
     * 4. On older APIs, use File.renameTo() which is atomic on POSIX filesystems
     *    when source and destination are on the same filesystem.
     * 5. If rename fails because the destination exists, DO NOT delete the destination.
     *    Instead, fail with a clear error - the original file remains intact.
     * 6. Clean up temporary file on any failure without touching the original target.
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
        // Use UUID for temp name to avoid collisions and negative timestamp issues.
        val tempName = "$RESTORE_TEMP_PREFIX${UUID.randomUUID()}$RESTORE_TEMP_SUFFIX"
        val tmp = File(dir, tempName)
        try {
            FileOutputStream(tmp).use { output ->
                output.write(bytes)
                output.flush()
                // Sync to ensure data is on disk before rename.
                output.fd.sync()
            }
            // Attempt atomic replacement.
            val success = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // API 26+: Files.move with ATOMIC_MOVE guarantees atomic replacement
                // on the same filesystem. REPLACE_EXISTING allows overwriting.
                try {
                    Files.move(
                        tmp.toPath(),
                        target.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING
                    )
                    true
                } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
                    // Filesystem doesn't support atomic move. Fall back to renameTo
                    // but do NOT delete the target on failure.
                    tmp.renameTo(target)
                } catch (_: Exception) {
                    false
                }
            } else {
                // API 24-25: File.renameTo() is atomic on Android's POSIX filesystems
                // when source and destination are on the same filesystem.
                // If destination exists, renameTo returns false on some filesystems.
                // We do NOT delete the destination - we fail and preserve the original.
                tmp.renameTo(target)
            }
            if (!success) {
                // Rename failed. On API 26+, this could be cross-filesystem or permission issue.
                // On older APIs, this commonly means destination exists and filesystem
                // doesn't support atomic replace. We MUST NOT delete the existing target.
                throw IllegalStateException(
                    "Atomic file replacement failed; original file preserved. " +
                    "Ensure target is on the same filesystem and destination does not exist " +
                    "or use API 26+ for atomic replacement."
                )
            }
        } finally {
            // Clean up temp file on any failure path.
            // IMPORTANT: Only delete the temp file, never the original target.
            if (tmp.exists()) tmp.delete()
        }
        return target
    }
}