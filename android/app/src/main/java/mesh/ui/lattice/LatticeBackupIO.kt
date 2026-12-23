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
     * 1. Write the complete new content to a temporary file in [dir] (same
     *    filesystem as [name]).
     * 2. Sync the temporary file before replacement so its contents are durable.
     * 3. On API 26+ (Android 8.0+), call Files.move with ATOMIC_MOVE |
     *    REPLACE_EXISTING. If the provider reports AtomicMoveNotSupported,
     *    fall back to same-directory File.renameTo, which maps to POSIX rename.
     * 4. On API 24-25, use same-directory File.renameTo (POSIX rename).
     * 5. Never delete or overwrite the existing destination to force a rename.
     *    If replacement fails, throw while preserving the original target.
     * 6. Always delete only the temporary file on success or failure.
     *
     * Guarantees and limits:
     * - On same-filesystem Android app storage (ext4/f2fs), POSIX rename and
     *   Files.move(ATOMIC_MOVE) replace the destination atomically: either the
     *   old bytes or the complete new bytes are visible, never a partial file.
     * - The temporary file is synced, but the parent directory entry is not
     *   fsynced (no portable Android Java API for directory fsync); process
     *   death is covered, while power-loss durability of the rename itself is
     *   best-effort.
     * - If the filesystem/provider does not support atomic replacement, the
     *   operation fails closed and leaves the original destination intact.
     */
    fun writeFileAtomically(
        dir: File,
        name: String,
        bytes: ByteArray,
        token: Long = System.nanoTime()
    ): File = writeFileAtomicallyWithOps(dir, name, bytes, DefaultAtomicFileWriteOps, token)

    internal fun writeFileAtomicallyWithOps(
        dir: File,
        name: String,
        bytes: ByteArray,
        ops: AtomicFileWriteOps,
        @Suppress("UNUSED_PARAMETER") token: Long = System.nanoTime()
    ): File {
        if (!dir.exists() && !dir.mkdirs()) error("Could not create restore directory")
        val target = File(dir, name)
        if (target.canonicalFile.parentFile != dir.canonicalFile) {
            error("Invalid restore file path")
        }
        // UUID temp names avoid collisions and negative-timestamp issues. The
        // temp file always lives in the same directory/filesystem as target.
        val tempName = "$RESTORE_TEMP_PREFIX${UUID.randomUUID()}$RESTORE_TEMP_SUFFIX"
        val tmp = File(dir, tempName)
        try {
            ops.writeAndSync(tmp, bytes)
            val success = try {
                ops.replace(tmp, target)
            } catch (_: Exception) {
                false
            }
            if (!success) {
                // Fail closed. The original destination was never deleted or
                // truncated by this operation.
                throw IllegalStateException(
                    "Atomic file replacement failed; original file preserved. " +
                        "The destination was not deleted and the temporary file was cleaned up."
                )
            }
        } finally {
            // Clean up only the temporary file, never the original target.
            if (tmp.exists()) tmp.delete()
        }
        return target
    }
}

/** Testable boundary around the temp-file write/sync and atomic replacement steps. */
internal interface AtomicFileWriteOps {
    fun writeAndSync(tmp: File, bytes: ByteArray)
    fun replace(tmp: File, target: File): Boolean
}

private object DefaultAtomicFileWriteOps : AtomicFileWriteOps {
    override fun writeAndSync(tmp: File, bytes: ByteArray) {
        FileOutputStream(tmp).use { output ->
            output.write(bytes)
            output.flush()
            output.fd.sync()
        }
    }

    override fun replace(tmp: File, target: File): Boolean =
        replaceAtomicallyForApi(tmp, target, Build.VERSION.SDK_INT)
}

/**
 * Testable boundary around the platform-specific atomic replacement calls.
 * Production uses [DefaultAtomicReplaceOps]; JVM tests inject recorders and
 * failures to verify API-level routing and fail-closed behavior.
 */
internal interface AtomicReplaceOps {
    fun atomicMove(tmp: File, target: File)
    fun rename(tmp: File, target: File): Boolean
}

private object DefaultAtomicReplaceOps : AtomicReplaceOps {
    override fun atomicMove(tmp: File, target: File) {
        Files.move(
            tmp.toPath(),
            target.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING
        )
    }

    override fun rename(tmp: File, target: File): Boolean = tmp.renameTo(target)
}

/**
 * Platform strategy used by [LatticeBackupFiles.writeFileAtomically].
 *
 * API 26+: Files.move(ATOMIC_MOVE, REPLACE_EXISTING), with a same-directory
 * rename fallback only when the provider reports atomic move unsupported.
 * API 24-25: same-directory File.renameTo. The target is never deleted to make
 * a rename succeed; false means the caller must preserve the original target.
 */
internal fun replaceAtomicallyForApi(
    tmp: File,
    target: File,
    apiLevel: Int
): Boolean = replaceAtomicallyForApi(tmp, target, apiLevel, DefaultAtomicReplaceOps)

internal fun replaceAtomicallyForApi(
    tmp: File,
    target: File,
    apiLevel: Int,
    ops: AtomicReplaceOps
): Boolean =
    if (apiLevel >= Build.VERSION_CODES.O) {
        try {
            ops.atomicMove(tmp, target)
            true
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            ops.rename(tmp, target)
        } catch (_: Exception) {
            false
        }
    } else {
        ops.rename(tmp, target)
    }