package mesh.ui.lattice

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject

/** Stable user-facing errors shared by the backup format and restore paths. */
internal object LatticeBackupErrors {
    const val FILE_TOO_LARGE = "Backup file is too large"
    const val DAMAGED = "Wrong passphrase or damaged backup"
    const val PAYLOAD_MALFORMED = "Backup payload is malformed"
    const val METADATA_MALFORMED = "Backup metadata is malformed"
    const val AGGREGATE_LIMIT =
        "Profile photo, media and peer avatars exceed the 11 MB combined limit for one backup"
}

/**
 * Strict RFC 4648 Base64 without whitespace tolerance. Implemented here rather
 * than using `android.util.Base64` so the backup format layer stays pure JVM
 * and can be exercised by local unit tests; `java.util.Base64` is API 26+ and
 * this app supports API 24.
 */
internal object BackupBase64 {
    private const val ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val DECODE = IntArray(128) { -1 }.also { table ->
        for (i in ALPHABET.indices) table[ALPHABET[i].code] = i
    }

    fun encode(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val out = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xFF else 0
            val triple = (b0 shl 16) or (b1 shl 8) or b2
            out.append(ALPHABET[(triple ushr 18) and 0x3F])
            out.append(ALPHABET[(triple ushr 12) and 0x3F])
            out.append(if (i + 1 < data.size) ALPHABET[(triple ushr 6) and 0x3F] else '=')
            out.append(if (i + 2 < data.size) ALPHABET[triple and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    /**
     * Validate strict Base64 and return the decoded byte count without
     * allocating the output. Used to reserve the aggregate embedded-file
     * budget before decoding any file bytes.
     */
    fun decodedLength(text: String, maxBytes: Int): Int? {
        if (maxBytes < 0) return null
        if (text.isEmpty()) return 0
        if (text.length % 4 != 0) return null
        // Every 4 chars decode to 3 bytes; reject oversize before allocating.
        val maxChars = ((maxBytes.toLong() + 2L) / 3L) * 4L
        if (text.length.toLong() > maxChars) return null
        var padding = 0
        if (text.endsWith("==")) padding = 2
        else if (text.endsWith("=")) padding = 1
        val dataChars = text.length - padding
        val outSizeLong = (text.length.toLong() / 4L) * 3L - padding.toLong()
        if (outSizeLong < 0L || outSizeLong > maxBytes.toLong()) return null
        for (i in 0 until dataChars) {
            val c = text[i]
            if (c.code >= 128 || DECODE[c.code] < 0) return null
        }
        for (i in dataChars until text.length) {
            if (text[i] != '=') return null
        }
        return outSizeLong.toInt()
    }

    /**
     * Decode strict Base64, rejecting invalid characters, bad padding, and
     * output larger than [maxBytes]. Returns null on any validation failure.
     */
    fun decode(text: String, maxBytes: Int): ByteArray? {
        val outSize = decodedLength(text, maxBytes) ?: return null
        if (outSize == 0) return ByteArray(0)
        var padding = 0
        if (text.endsWith("==")) padding = 2
        else if (text.endsWith("=")) padding = 1
        val dataChars = text.length - padding
        val out = ByteArray(outSize)
        var outPos = 0
        var i = 0
        while (i < text.length) {
            val c0 = DECODE[text[i].code]
            val c1 = DECODE[text[i + 1].code]
            val c2 = if (i + 2 < dataChars) DECODE[text[i + 2].code] else 0
            val c3 = if (i + 3 < dataChars) DECODE[text[i + 3].code] else 0
            val triple = (c0 shl 18) or (c1 shl 12) or (c2 shl 6) or c3
            if (outPos < out.size) out[outPos++] = (triple ushr 16).toByte()
            if (outPos < out.size) out[outPos++] = (triple ushr 8).toByte()
            if (outPos < out.size) out[outPos++] = triple.toByte()
            i += 4
        }
        if (outPos != out.size) return null
        return out
    }
}

/** UTF-8 byte length of a secret string without leaving a temp copy behind. */
internal fun utf8ByteLengthZeroing(text: String): Int {
    val bytes = text.toByteArray(Charsets.UTF_8)
    return try {
        bytes.size
    } finally {
        bytes.fill(0)
    }
}

/**
 * Authenticated encrypted backup envelope.
 *
 * Binary layout (all integers big-endian):
 * ```
 *  0..3   magic "LBK2"
 *  4      format version = 2
 *  5      KDF id = 1 (PBKDF2-HMAC-SHA256)
 *  6      cipher id = 1 (AES-256-GCM, 128-bit tag)
 *  7      reserved flags = 0 (must be zero)
 *  8..11  PBKDF2 iteration count (u32)
 * 12..27  16-byte random salt
 * 28..39  12-byte random GCM nonce
 * 40..43  ciphertext length including 16-byte tag (u32)
 * 44..    ciphertext || GCM tag
 * ```
 * The 44-byte header is authenticated as additional authenticated data, so
 * changing the version, iteration count, salt, nonce or length fails
 * decryption just like changing the ciphertext. Every length, count and
 * iteration value is checked against explicit bounds before any expensive work
 * or allocation. Plaintext is the `LBP2` payload container.
 */
internal object LatticeBackupEnvelope {
    val MAGIC = byteArrayOf('L'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte(), '2'.code.toByte())
    const val VERSION = 2
    const val KDF_PBKDF2_SHA256 = 1
    const val CIPHER_AES_256_GCM = 1
    const val HEADER_SIZE = 44
    const val SALT_BYTES = 16
    const val NONCE_BYTES = 12
    const val TAG_BYTES = 16
    const val MIN_ITERATIONS = 10_000
    const val MAX_ITERATIONS = 600_000
    const val DEFAULT_ITERATIONS = 210_000
    const val MAX_PASSPHRASE_BYTES = 1024
    const val MAX_PAYLOAD_BYTES = 80 * 1024 * 1024
    const val MAX_ENVELOPE_BYTES = HEADER_SIZE + MAX_PAYLOAD_BYTES + TAG_BYTES
    private const val AAD_SIZE = HEADER_SIZE
    private const val TAG_BITS = 128
    private val SECURE_RANDOM = SecureRandom()

    fun isEncrypted(bytes: ByteArray): Boolean =
        bytes.size >= MAGIC.size && (0 until MAGIC.size).all { bytes[it] == MAGIC[it] }

    /** Bounds check shared by encryption/decryption and the local unit tests. */
    internal fun isValidEnvelopeSize(size: Int): Boolean =
        size in (HEADER_SIZE + TAG_BYTES)..MAX_ENVELOPE_BYTES

    internal sealed interface HeaderCheck {
        data class Valid(val totalBytes: Int) : HeaderCheck
        object TooLarge : HeaderCheck
        object Invalid : HeaderCheck
    }

    /**
     * Validate the 44-byte header before any body allocation. All size math is
     * done in `Long` so adversarial u32 length fields cannot wrap. The checks
     * mirror [decrypt] exactly.
     */
    internal fun checkHeader(header: ByteArray): HeaderCheck {
        if (header.size < HEADER_SIZE) return HeaderCheck.Invalid
        if (!isEncrypted(header)) return HeaderCheck.Invalid
        if (header[4].toInt() and 0xFF != VERSION) return HeaderCheck.Invalid
        if (header[5].toInt() and 0xFF != KDF_PBKDF2_SHA256) return HeaderCheck.Invalid
        if (header[6].toInt() and 0xFF != CIPHER_AES_256_GCM) return HeaderCheck.Invalid
        if (header[7].toInt() and 0xFF != 0) return HeaderCheck.Invalid
        val iterations = readUnsignedInt(header, 8)
        if (iterations !in MIN_ITERATIONS.toLong()..MAX_ITERATIONS.toLong()) {
            return HeaderCheck.Invalid
        }
        val ciphertextLen = readUnsignedInt(header, 40)
        if (ciphertextLen < TAG_BYTES.toLong()) return HeaderCheck.Invalid
        if (ciphertextLen > MAX_PAYLOAD_BYTES.toLong() + TAG_BYTES.toLong()) {
            return HeaderCheck.TooLarge
        }
        val total = HEADER_SIZE.toLong() + ciphertextLen
        if (total > MAX_ENVELOPE_BYTES.toLong()) return HeaderCheck.TooLarge
        if (total < (HEADER_SIZE + TAG_BYTES).toLong()) return HeaderCheck.Invalid
        return HeaderCheck.Valid(total.toInt())
    }

    fun encrypt(
        plaintext: ByteArray,
        passphrase: String,
        iterations: Int = DEFAULT_ITERATIONS
    ): ByteArray {
        validatePassphrase(passphrase)
        require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) {
            "iterations must be between $MIN_ITERATIONS and $MAX_ITERATIONS"
        }
        require(plaintext.isNotEmpty() && plaintext.size <= MAX_PAYLOAD_BYTES) {
            "backup payload size is out of bounds"
        }
        val salt = ByteArray(SALT_BYTES).also(SECURE_RANDOM::nextBytes)
        val nonce = ByteArray(NONCE_BYTES).also(SECURE_RANDOM::nextBytes)
        val header = buildHeader(iterations, salt, nonce, plaintext.size + TAG_BYTES)
        val key = Pbkdf2HmacSha256.derive(passphrase, salt, iterations)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(TAG_BITS, nonce)
            )
            cipher.updateAAD(header)
            val ciphertext = cipher.doFinal(plaintext)
            val envelope = ByteArray(header.size + ciphertext.size)
            System.arraycopy(header, 0, envelope, 0, header.size)
            System.arraycopy(ciphertext, 0, envelope, header.size, ciphertext.size)
            return envelope
        } finally {
            key.fill(0)
            salt.fill(0)
        }
    }

    /**
     * Validate and decrypt [envelope]. Returns null for a wrong passphrase,
     * tampered header or ciphertext, malformed framing, or any size outside the
     * declared bounds. No unauthenticated plaintext is ever returned.
     */
    fun decrypt(envelope: ByteArray, passphrase: String): ByteArray? {
        val passphraseBytes = passphrase.toByteArray(Charsets.UTF_8)
        val passphraseValid = try {
            passphraseBytes.isNotEmpty() && passphraseBytes.size <= MAX_PASSPHRASE_BYTES
        } finally {
            passphraseBytes.fill(0)
        }
        if (!passphraseValid) return null
        if (!isValidEnvelopeSize(envelope.size)) return null
        if (!isEncrypted(envelope)) return null
        val header = envelope.copyOfRange(0, HEADER_SIZE)
        val check = checkHeader(header)
        if (check !is HeaderCheck.Valid || check.totalBytes != envelope.size) return null
        val iterations = readUnsignedInt(header, 8).toInt()
        val salt = header.copyOfRange(12, 28)
        val nonce = header.copyOfRange(28, 40)
        val ciphertext = envelope.copyOfRange(HEADER_SIZE, envelope.size)
        val key = Pbkdf2HmacSha256.derive(passphrase, salt, iterations)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(TAG_BITS, nonce)
            )
            cipher.updateAAD(header)
            val plaintext = cipher.doFinal(ciphertext)
            if (plaintext.isEmpty() || plaintext.size > MAX_PAYLOAD_BYTES) {
                plaintext.fill(0)
                null
            } else {
                plaintext
            }
        } catch (_: Exception) {
            null
        } finally {
            key.fill(0)
            salt.fill(0)
            nonce.fill(0)
        }
    }

    private fun validatePassphrase(passphrase: String) {
        val bytes = passphrase.toByteArray(Charsets.UTF_8)
        try {
            require(bytes.isNotEmpty()) { "passphrase must not be empty" }
            require(bytes.size <= MAX_PASSPHRASE_BYTES) { "passphrase is too long" }
        } finally {
            bytes.fill(0)
        }
    }

    private fun buildHeader(
        iterations: Int,
        salt: ByteArray,
        nonce: ByteArray,
        ciphertextLen: Int
    ): ByteArray {
        val header = ByteArray(HEADER_SIZE)
        System.arraycopy(MAGIC, 0, header, 0, MAGIC.size)
        header[4] = VERSION.toByte()
        header[5] = KDF_PBKDF2_SHA256.toByte()
        header[6] = CIPHER_AES_256_GCM.toByte()
        header[7] = 0
        writeInt(header, 8, iterations)
        System.arraycopy(salt, 0, header, 12, SALT_BYTES)
        System.arraycopy(nonce, 0, header, 28, NONCE_BYTES)
        writeInt(header, 40, ciphertextLen)
        return header
    }

    private fun readUnsignedInt(buf: ByteArray, offset: Int): Long =
        (((buf[offset].toLong() and 0xFFL) shl 24) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 8) or
            (buf[offset + 3].toLong() and 0xFFL))

    private fun writeInt(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value ushr 24).toByte()
        buf[offset + 1] = (value ushr 16).toByte()
        buf[offset + 2] = (value ushr 8).toByte()
        buf[offset + 3] = value.toByte()
    }
}

/**
 * Authenticated backup payload container carried inside the encrypted envelope.
 *
 * Layout (integers big-endian):
 * ```
 *  0..3   magic "LBP2"
 *  4      payload version = 1
 *  5..7   reserved = 0
 *  8..11  metadata JSON length (u32)
 * 12..15  SQLCipher snapshot length (u32)
 * 16..    metadata JSON (UTF-8) followed by snapshot bytes
 * ```
 * Keeping the snapshot as raw bytes avoids base64 expansion and lets the
 * native importer enforce its own `LBSN` framing/limits on exactly the bytes
 * that were authenticated by the envelope.
 */
internal object LatticeBackupPayload {
    val MAGIC = byteArrayOf('L'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte(), '2'.code.toByte())
    const val VERSION = 1
    const val HEADER_SIZE = 16
    const val MAX_METADATA_JSON_BYTES = 16 * 1024 * 1024
    const val MAX_SNAPSHOT_BYTES = 64 * 1024 * 1024

    data class Decoded(
        val metadataJson: String,
        val snapshotBytes: ByteArray
    )

    /** Bounds check for the container header fields and total encoded length. */
    internal fun encodedSizeWithinLimit(jsonBytes: Int, snapshotBytes: Int): Boolean =
        jsonBytes in 1..MAX_METADATA_JSON_BYTES &&
            snapshotBytes in 1..MAX_SNAPSHOT_BYTES &&
            HEADER_SIZE.toLong() + jsonBytes.toLong() + snapshotBytes.toLong() <=
            LatticeBackupEnvelope.MAX_PAYLOAD_BYTES.toLong()

    fun encode(metadataJson: String, snapshotBytes: ByteArray): ByteArray {
        val json = metadataJson.toByteArray(Charsets.UTF_8)
        try {
            require(json.isNotEmpty()) { "backup metadata is empty" }
            require(json.size <= MAX_METADATA_JSON_BYTES) {
                "backup metadata is too large (maximum 16 MB of JSON)"
            }
            require(snapshotBytes.isNotEmpty()) { "backup snapshot is empty" }
            require(snapshotBytes.size <= MAX_SNAPSHOT_BYTES) {
                "message database snapshot is too large (maximum 64 MB)"
            }
            require(
                HEADER_SIZE.toLong() + json.size.toLong() + snapshotBytes.size.toLong() <=
                    LatticeBackupEnvelope.MAX_PAYLOAD_BYTES.toLong()
            ) { "backup exceeds the 80 MB payload limit" }
            val out = ByteArray(HEADER_SIZE + json.size + snapshotBytes.size)
            System.arraycopy(MAGIC, 0, out, 0, MAGIC.size)
            out[4] = VERSION.toByte()
            writeInt(out, 8, json.size)
            writeInt(out, 12, snapshotBytes.size)
            System.arraycopy(json, 0, out, HEADER_SIZE, json.size)
            System.arraycopy(snapshotBytes, 0, out, HEADER_SIZE + json.size, snapshotBytes.size)
            return out
        } finally {
            json.fill(0)
        }
    }

    fun decode(bytes: ByteArray): Decoded? {
        if (bytes.size < HEADER_SIZE + 1) return null
        if (bytes.size > LatticeBackupEnvelope.MAX_PAYLOAD_BYTES) return null
        if (!(0 until MAGIC.size).all { bytes[it] == MAGIC[it] }) return null
        if (bytes[4].toInt() and 0xFF != VERSION) return null
        if (bytes[5].toInt() != 0 || bytes[6].toInt() != 0 || bytes[7].toInt() != 0) return null
        val jsonLenLong = readUnsignedInt(bytes, 8)
        val snapshotLenLong = readUnsignedInt(bytes, 12)
        if (jsonLenLong !in 1L..MAX_METADATA_JSON_BYTES.toLong()) return null
        if (snapshotLenLong !in 1L..MAX_SNAPSHOT_BYTES.toLong()) return null
        val totalLong = HEADER_SIZE.toLong() + jsonLenLong + snapshotLenLong
        if (totalLong > LatticeBackupEnvelope.MAX_PAYLOAD_BYTES.toLong()) return null
        if (totalLong != bytes.size.toLong()) return null
        val jsonLen = jsonLenLong.toInt()
        val snapshotStart = HEADER_SIZE + jsonLen
        val jsonBytes = bytes.copyOfRange(HEADER_SIZE, snapshotStart)
        val metadata = try {
            decodeStrictUtf8(jsonBytes)
        } finally {
            jsonBytes.fill(0)
        } ?: return null
        val snapshot = bytes.copyOfRange(snapshotStart, bytes.size)
        return Decoded(metadata, snapshot)
    }

    private fun decodeStrictUtf8(bytes: ByteArray): String? = try {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: Exception) {
        null
    }

    private fun readUnsignedInt(buf: ByteArray, offset: Int): Long =
        (((buf[offset].toLong() and 0xFFL) shl 24) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 8) or
            (buf[offset + 3].toLong() and 0xFFL))

    private fun writeInt(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value ushr 24).toByte()
        buf[offset + 1] = (value ushr 16).toByte()
        buf[offset + 2] = (value ushr 8).toByte()
        buf[offset + 3] = value.toByte()
    }
}

/**
 * Pure Kotlin encoder for the `LBL1` legacy v2.4.0 message list that the Rust
 * store imports into SQLCipher in one transaction. Mirrors
 * `mesh_store::backup::legacy_message_count` / `import_legacy_messages`.
 *
 * Layout (little-endian):
 * ```
 *  "LBL1"
 *  u32 count
 *  repeated count times:
 *    msg_id(16) sender(32) peer(32) flags(u8) timestamp_ms(i64)
 *    body_len(u32) body(UTF-8)
 * ```
 */
internal object LegacyBackupCodec {
    val MAGIC = byteArrayOf('L'.code.toByte(), 'B'.code.toByte(), 'L'.code.toByte(), '1'.code.toByte())
    const val MAX_MESSAGES = 200_000
    const val MAX_BODY_BYTES = 4 * 1024 * 1024
    const val MAX_ENCODED_BYTES = 64 * 1024 * 1024

    data class Record(
        val idHex: String,
        val senderHex: String,
        val peerHex: String,
        val body: String,
        val outgoing: Boolean,
        val confirmed: Boolean,
        val timestampMs: Long
    )

    fun encode(records: List<Record>): ByteArray {
        require(records.size <= MAX_MESSAGES) { "too many legacy messages" }
        var totalSize = 4L + 4L
        val parsed = ArrayList<EncodedEntry>(records.size)
        for (record in records) {
            val id = hexExact(record.idHex, 16) ?: error("invalid legacy message id")
            val sender = hexExact(record.senderHex, 32) ?: error("invalid legacy sender")
            val peer = hexExact(record.peerHex, 32) ?: error("invalid legacy peer")
            if (id.all { it == 0.toByte() }) error("legacy message id must not be all zero")
            if (record.timestampMs < 0L) error("legacy timestamp must not be negative")
            val body = record.body.toByteArray(Charsets.UTF_8)
            require(body.size <= MAX_BODY_BYTES) { "legacy message body is too large" }
            if (record.outgoing) {
                if (peer.all { it == 0.toByte() }) error("legacy outgoing message has no recipient")
            } else {
                if (sender.all { it == 0.toByte() }) error("legacy incoming message has no sender")
            }
            totalSize += 16L + 32L + 32L + 1L + 8L + 4L + body.size
            require(totalSize <= MAX_ENCODED_BYTES) { "legacy message list is too large" }
            parsed += EncodedEntry(id, sender, peer, record.outgoing, record.confirmed, record.timestampMs, body)
        }
        val out = ByteBuffer.allocate(totalSize.toInt()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        out.put(MAGIC)
        out.putInt(parsed.size)
        for (entry in parsed) {
            out.put(entry.id)
            out.put(entry.sender)
            out.put(entry.peer)
            var flags = 0
            if (entry.outgoing) flags = flags or 0x01
            if (entry.confirmed) flags = flags or 0x02
            out.put(flags.toByte())
            out.putLong(entry.timestampMs)
            out.putInt(entry.body.size)
            out.put(entry.body)
        }
        return out.array()
    }

    private data class EncodedEntry(
        val id: ByteArray,
        val sender: ByteArray,
        val peer: ByteArray,
        val outgoing: Boolean,
        val confirmed: Boolean,
        val timestampMs: Long,
        val body: ByteArray
    )

    private fun hexExact(hex: String, bytes: Int): ByteArray? {
        val trimmed = hex.trim()
        if (trimmed.length != bytes * 2) return null
        val out = ByteArray(bytes)
        for (i in 0 until bytes) {
            val hi = Character.digit(trimmed[i * 2], 16)
            val lo = Character.digit(trimmed[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}

data class BackupProfileData(
    val displayName: String,
    val about: String,
    val photo: ByteArray?,
    val revision: Long
)

data class BackupPeerRevisionData(
    val senderHex: String,
    val revision: Long,
    val signature: String,
    val contentDigest: String
)

data class BackupGroupData(
    val id: String,
    val name: String,
    val memberKeys: List<String>,
    val createdAtMs: Long
)

data class BackupGroupMessageData(
    val id: String,
    val groupId: String,
    val body: String,
    val isOutgoing: Boolean,
    val confirmed: Boolean,
    val timestampMs: Long,
    val senderKey: String?,
    val senderName: String?
)

data class BackupThreadMetaData(
    val pinned: Boolean,
    val clearedAtMs: Long,
    val deletedAtMs: Long
)

data class BackupFileData(
    val name: String,
    val bytes: ByteArray
)

data class LatticeBackupMetadata(
    /** Exporting identity's Ed25519 public key, or null for legacy v1 files. */
    val identityEdHex: String?,
    val createdAtMs: Long,
    val profile: BackupProfileData,
    val peerProfiles: List<BackupPeerRevisionData>,
    val groups: List<BackupGroupData>,
    val groupMessages: List<BackupGroupMessageData>,
    val threadMeta: Map<String, BackupThreadMetaData>,
    val localDeleted: Map<String, List<String>>,
    val reactions: Map<String, List<String>>,
    val media: List<BackupFileData>,
    val peerAvatars: List<BackupFileData>
)

internal data class LegacyBackupData(
    val metadata: LatticeBackupMetadata,
    val messages: List<LegacyBackupCodec.Record>,
    val skippedMessages: Int
)

/**
 * Decide whether a peer avatar file from a backup may replace the local one.
 * Signed peer-profile revisions never move backwards, so an older backup must
 * not overwrite a newer accepted avatar just because its metadata merge is
 * refused. A same-revision avatar is only restored when the local file is
 * missing and the signed content digest matches; an avatar with no local
 * accepted revision is restored because there is nothing to roll back.
 */
internal fun shouldRestorePeerAvatar(
    backupRevision: BackupPeerRevisionData?,
    localRevision: LatticePeerProfileRevision?,
    localAvatarExists: Boolean
): Boolean {
    if (localRevision == null) return true
    if (backupRevision == null) return false
    if (backupRevision.revision > localRevision.revision) return true
    if (backupRevision.revision < localRevision.revision) return false
    return !localAvatarExists &&
        backupRevision.contentDigest.equals(localRevision.contentDigest, ignoreCase = true)
}

/**
 * Pure JSON codec for the metadata half of a backup. It is shared by the
 * encrypted v2 payload and the v1 plaintext importer so both enforce exactly
 * the same field/size/list bounds. Every malformed file returns null; nothing
 * is applied to local stores until the whole metadata object has parsed.
 */
internal object LatticeBackupJson {
    const val FORMAT = "lattice-backup"
    const val VERSION_V2 = 2
    const val VERSION_LEGACY = 1
    const val MAX_LEGACY_JSON_BYTES = 32 * 1024 * 1024
    const val MAX_LEGACY_MESSAGES = LegacyBackupCodec.MAX_MESSAGES
    const val MAX_GROUPS = 2000
    const val MAX_GROUP_MESSAGES = 2000
    const val MAX_GROUP_MEMBERS = 2000
    const val MAX_MEDIA_FILES = 256
    const val MAX_AVATAR_FILES = 1024
    const val MAX_FILE_BYTES = 8 * 1024 * 1024
    /**
     * Aggregate raw size of the profile photo, chat media and peer avatars
     * embedded (base64) inside the 16 MiB metadata JSON. Keeps export and
     * restore memory bounded before we allocate the JSON document.
     */
    const val MAX_TOTAL_EMBEDDED_FILE_BYTES = 11 * 1024 * 1024
    private const val MAX_BASE64_CHARS = ((MAX_FILE_BYTES + 2) / 3) * 4
    private const val MAX_TEXT_CHARS = 1_000_000
    private const val MAX_NAME_CHARS = 512
    private const val MAX_META_ENTRIES = 50_000
    private const val MAX_IDS_PER_THREAD = 10_000
    private const val MAX_DELETED_TOTAL = 200_000
    private const val MAX_REACTION_EMOJIS = 64

    fun encodeMetadata(metadata: LatticeBackupMetadata): String {
        val identity = metadata.identityEdHex ?: error("v2 backup requires identityEd")
        val identityBytes = parseHex(identity, 32) ?: error("invalid identityEd")
        if (identityBytes.all { it == 0.toByte() }) error("invalid identityEd")
        if (metadata.createdAtMs < 0L) error("invalid createdAtMs")
        require(metadata.groups.size <= MAX_GROUPS) { "too many groups" }
        require(metadata.groupMessages.size <= MAX_GROUP_MESSAGES) { "too many group messages" }
        require(metadata.peerProfiles.size <= MAX_META_ENTRIES) { "too many peer profiles" }
        require(metadata.threadMeta.size <= MAX_META_ENTRIES) { "too many thread metadata entries" }
        require(metadata.localDeleted.size <= MAX_META_ENTRIES) { "too many deleted message lists" }
        require(metadata.reactions.size <= MAX_META_ENTRIES) { "too many reaction entries" }
        require(metadata.media.size <= MAX_MEDIA_FILES) { "too many media files" }
        require(metadata.peerAvatars.size <= MAX_AVATAR_FILES) { "too many peer avatars" }
        val embeddedBytes = (metadata.profile.photo?.size ?: 0).toLong() +
            metadata.media.sumOf { it.bytes.size.toLong() } +
            metadata.peerAvatars.sumOf { it.bytes.size.toLong() }
        require(embeddedBytes <= MAX_TOTAL_EMBEDDED_FILE_BYTES.toLong()) {
            LatticeBackupErrors.AGGREGATE_LIMIT
        }

        val root = JSONObject()
        root.put("format", FORMAT)
        root.put("version", VERSION_V2)
        root.put("createdAtMs", metadata.createdAtMs)
        root.put("identityEd", bytesToHex(identityBytes))
        root.put("profile", profileToJson(metadata.profile))

        val peers = JSONArray()
        for (peer in metadata.peerProfiles) {
            val sender = parseHex(peer.senderHex, 32) ?: error("invalid peer profile sender")
            require(peer.revision > 0L) { "invalid peer profile revision" }
            require(peer.signature.isNotBlank() && peer.signature.length <= 2048) {
                "invalid peer profile signature"
            }
            require(peer.contentDigest.isNotBlank() && peer.contentDigest.length <= 2048) {
                "invalid peer profile digest"
            }
            peers.put(JSONObject().apply {
                put("sender", bytesToHex(sender))
                put("revision", peer.revision)
                put("signature", peer.signature)
                put("contentDigest", peer.contentDigest)
            })
        }
        root.put("peerProfiles", peers)

        val groups = JSONArray()
        for (group in metadata.groups) {
            validateGroup(group)
            groups.put(JSONObject().apply {
                put("id", group.id)
                put("name", group.name)
                put("members", JSONArray().apply { group.memberKeys.forEach { put(it) } })
                put("createdAtMs", group.createdAtMs)
            })
        }
        root.put("groups", groups)

        val groupMessages = JSONArray()
        for (message in metadata.groupMessages) {
            validateGroupMessage(message)
            groupMessages.put(JSONObject().apply {
                put("id", message.id)
                put("groupId", message.groupId)
                put("body", message.body)
                put("isOutgoing", message.isOutgoing)
                put("confirmed", message.confirmed)
                put("timestampMs", message.timestampMs)
                message.senderKey?.let { put("senderKey", it) }
                message.senderName?.let { put("senderName", it) }
            })
        }
        root.put("groupMessages", groupMessages)

        val threadMeta = JSONObject()
        for ((key, value) in metadata.threadMeta) {
            validateMetaKey(key)
            require(value.clearedAtMs >= 0L && value.deletedAtMs >= 0L) { "invalid thread meta" }
            threadMeta.put(key, JSONObject().apply {
                put("pinned", value.pinned)
                put("clearedAtMs", value.clearedAtMs)
                put("deletedAtMs", value.deletedAtMs)
            })
        }
        root.put("threadMeta", threadMeta)

        val localDeleted = JSONObject()
        var deletedTotal = 0
        for ((key, ids) in metadata.localDeleted) {
            validateMetaKey(key)
            require(ids.size <= MAX_IDS_PER_THREAD) { "too many locally deleted ids" }
            deletedTotal += ids.size
            require(deletedTotal <= MAX_DELETED_TOTAL) { "too many locally deleted ids" }
            localDeleted.put(key, JSONArray().apply {
                ids.forEach { id ->
                    require(id.isNotBlank() && id.length <= 256) { "invalid deleted message id" }
                    put(id)
                }
            })
        }
        root.put("localDeleted", localDeleted)

        val reactions = JSONObject()
        for ((id, emojis) in metadata.reactions) {
            require(id.isNotBlank() && id.length <= 256) { "invalid reaction id" }
            require(emojis.size <= MAX_REACTION_EMOJIS) { "too many reactions" }
            reactions.put(id, JSONArray().apply {
                emojis.forEach { emoji ->
                    require(emoji.isNotBlank() && emoji.length <= 64) { "invalid reaction emoji" }
                    put(emoji)
                }
            })
        }
        root.put("reactions", reactions)

        root.put("media", filesToJson(metadata.media, ::isSafeMediaName))
        root.put("peerAvatars", filesToJson(metadata.peerAvatars, ::isSafeAvatarName))
        return root.toString()
    }

    /**
     * Strict parser for the metadata carried in an encrypted v2 backup.
     * Returns null on any malformed input or when the aggregate embedded-file
     * budget is exceeded, so callers that only need a nullable parse can stay
     * unchanged. Restore callers use [decodeMetadataForRestore] to get stable
     * user-facing errors.
     */
    fun decodeMetadata(json: String): LatticeBackupMetadata? = runCatching {
        parseMetadata(json)
    }.getOrNull()

    /**
     * Restore-path parser. Every file's strict Base64 length is summed against
     * the shared 11 MiB raw-byte budget before any file bytes are allocated.
     */
    fun decodeMetadataForRestore(json: String): LatticeBackupMetadata = try {
        parseMetadata(json)
    } catch (_: EmbeddedBudgetExceeded) {
        throw IllegalArgumentException(LatticeBackupErrors.AGGREGATE_LIMIT)
    } catch (e: IllegalArgumentException) {
        if (e.message == LatticeBackupErrors.AGGREGATE_LIMIT) throw e
        throw IllegalArgumentException(LatticeBackupErrors.METADATA_MALFORMED)
    } catch (_: Exception) {
        throw IllegalArgumentException(LatticeBackupErrors.METADATA_MALFORMED)
    }

    private fun parseMetadata(json: String): LatticeBackupMetadata {
        if (json.length > LatticeBackupPayload.MAX_METADATA_JSON_BYTES) failParse()
        val root = JSONObject(json)
        if (root.str("format", 64) != FORMAT) failParse()
        if (root.integer("version") != VERSION_V2) failParse()
        val createdAtMs = root.nonNegativeLong("createdAtMs")
        val identityHex = root.hex32("identityEd")
        if (parseHex(identityHex, 32)!!.all { it == 0.toByte() }) failParse()
        preflightEmbeddedFiles(
            root,
            includePeerAvatars = true,
            budget = EmbeddedFileBudget()
        )
        val profile = parseProfile(root.obj("profile"), requireRevision = true)
        val peerProfiles = parsePeerProfiles(root.optJSONArray("peerProfiles"))
        val groups = parseGroups(root.optJSONArray("groups"))
        val groupMessages = parseGroupMessages(root.optJSONArray("groupMessages"))
        val threadMeta = parseThreadMeta(root.optJSONObject("threadMeta"))
        val localDeleted = parseLocalDeleted(root.optJSONObject("localDeleted"))
        val reactions = parseReactions(root.optJSONObject("reactions"))
        val media = parseFiles(
            root.optJSONArray("media"), MAX_MEDIA_FILES, ::isSafeMediaName
        )
        val peerAvatars = parseFiles(
            root.optJSONArray("peerAvatars"), MAX_AVATAR_FILES, ::isSafeAvatarName
        )
        return LatticeBackupMetadata(
            identityEdHex = identityHex,
            createdAtMs = createdAtMs,
            profile = profile,
            peerProfiles = peerProfiles,
            groups = groups,
            groupMessages = groupMessages,
            threadMeta = threadMeta,
            localDeleted = localDeleted,
            reactions = reactions,
            media = media,
            peerAvatars = peerAvatars
        )
    }

    fun isLegacyJson(json: String): Boolean = runCatching {
        if (json.length > MAX_LEGACY_JSON_BYTES) return false
        val root = JSONObject(json)
        root.str("format", 64) == FORMAT && root.integer("version") == VERSION_LEGACY
    }.getOrDefault(false)

    /** Lenient-but-bounded parser for the v2.4.0 plaintext JSON backup. */
    fun decodeLegacy(json: String): LegacyBackupData? = runCatching {
        parseLegacy(json)
    }.getOrNull()

    /**
     * Restore-path legacy parser. The same aggregate raw-byte budget applies to
     * the legacy profile photo plus media files before any bytes are allocated.
     */
    fun decodeLegacyForRestore(json: String): LegacyBackupData = try {
        parseLegacy(json)
    } catch (_: EmbeddedBudgetExceeded) {
        throw IllegalArgumentException(LatticeBackupErrors.AGGREGATE_LIMIT)
    } catch (e: IllegalArgumentException) {
        if (e.message == LatticeBackupErrors.AGGREGATE_LIMIT) throw e
        throw IllegalArgumentException(LatticeBackupErrors.METADATA_MALFORMED)
    } catch (_: Exception) {
        throw IllegalArgumentException(LatticeBackupErrors.METADATA_MALFORMED)
    }

    private fun parseLegacy(json: String): LegacyBackupData {
        if (json.length > MAX_LEGACY_JSON_BYTES) failParse()
        val root = JSONObject(json)
        if (root.str("format", 64) != FORMAT) failParse()
        if (root.integer("version") != VERSION_LEGACY) failParse()
        val createdAtMs = root.opt("createdAtMs")?.let { value ->
            if (value is Number) {
                val ts = value.toLong()
                if (ts < 0L) failParse()
                ts
            } else {
                0L
            }
        } ?: 0L
        preflightEmbeddedFiles(
            root,
            includePeerAvatars = false,
            budget = EmbeddedFileBudget()
        )
        val profile = root.optJSONObject("profile")?.let {
            parseProfile(it, requireRevision = false)
        } ?: BackupProfileData("", "", null, 0L)
        val groups = parseGroups(root.optJSONArray("groups"))
        val groupMessages = parseGroupMessages(root.optJSONArray("groupMessages"))
        val threadMeta = parseThreadMeta(root.optJSONObject("threadMeta"))
        val reactions = parseReactions(root.optJSONObject("reactions"))
        val media = parseFiles(
            root.optJSONArray("media"), MAX_MEDIA_FILES, ::isSafeMediaName
        )
        val messages = ArrayList<LegacyBackupCodec.Record>()
        var skipped = 0
        val array = root.optJSONArray("messages")
        if (array != null) {
            if (array.length() > MAX_LEGACY_MESSAGES) failParse()
            for (i in 0 until array.length()) {
                val record = parseLegacyMessage(array.optJSONObject(i))
                if (record == null) skipped++ else messages += record
            }
        }
        val metadata = LatticeBackupMetadata(
            identityEdHex = null,
            createdAtMs = createdAtMs,
            profile = profile,
            peerProfiles = emptyList(),
            groups = groups,
            groupMessages = groupMessages,
            threadMeta = threadMeta,
            localDeleted = emptyMap(),
            reactions = reactions,
            media = media,
            peerAvatars = emptyList()
        )
        return LegacyBackupData(metadata, messages, skipped)
    }

    private fun parseLegacyMessage(obj: JSONObject?): LegacyBackupCodec.Record? {
        if (obj == null) return null
        val idText = (obj.opt("id") as? String)?.trim() ?: return null
        val id = parseHex(idText, 16) ?: return null
        if (id.all { it == 0.toByte() }) return null
        val senderText = (obj.opt("sender") as? String)?.trim()
        val peerText = (obj.opt("peer") as? String)?.trim()
        val outgoing = (obj.opt("outgoing") as? Boolean) ?: false
        val confirmed = (obj.opt("confirmed") as? Boolean) ?: false
        val timestampMs = (obj.opt("timestampMs") as? Number)?.toLong() ?: 0L
        if (timestampMs < 0L) return null
        val body = (obj.opt("body") as? String) ?: ""
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        if (bodyBytes.size > LegacyBackupCodec.MAX_BODY_BYTES) return null
        val sender = senderText?.let { parseHex(it, 32) }
        var peer = peerText?.let { parseHex(it, 32) }
        val senderBytes: ByteArray
        val peerBytes: ByteArray
        if (outgoing) {
            senderBytes = if (sender != null) sender else ByteArray(32)
            peerBytes = peer ?: return null
            if (peerBytes.all { it == 0.toByte() }) return null
        } else {
            senderBytes = sender ?: return null
            if (senderBytes.all { it == 0.toByte() }) return null
            if (peer == null || peer.all { it == 0.toByte() }) peer = senderBytes
            peerBytes = peer
        }
        return LegacyBackupCodec.Record(
            idHex = bytesToHex(id),
            senderHex = bytesToHex(senderBytes),
            peerHex = bytesToHex(peerBytes),
            body = body,
            outgoing = outgoing,
            confirmed = confirmed,
            timestampMs = timestampMs
        )
    }

    private fun profileToJson(profile: BackupProfileData): JSONObject {
        require(profile.displayName.length <= MAX_NAME_CHARS) { "display name too long" }
        require(profile.about.length <= 2048) { "about text too long" }
        require(profile.revision >= 0L) { "invalid profile revision" }
        val photo = profile.photo
        if (photo != null) {
            require(photo.isNotEmpty() && photo.size <= MAX_FILE_BYTES) {
                "invalid profile photo"
            }
        }
        return JSONObject().apply {
            put("displayName", profile.displayName)
            put("about", profile.about)
            put("photoBase64", photo?.let { BackupBase64.encode(it) } ?: "")
            put("revision", profile.revision)
        }
    }

    private fun filesToJson(files: List<BackupFileData>, nameOk: (String) -> Boolean): JSONArray {
        val array = JSONArray()
        val seen = HashSet<String>()
        for (file in files) {
            require(nameOk(file.name) && seen.add(file.name)) { "invalid or duplicate file name" }
            require(file.bytes.isNotEmpty() && file.bytes.size <= MAX_FILE_BYTES) {
                "invalid file size"
            }
            array.put(JSONObject().apply {
                put("name", file.name)
                put("data", BackupBase64.encode(file.bytes))
            })
        }
        return array
    }

    private fun validateGroup(group: BackupGroupData) {
        require(group.id.isNotBlank() && group.id.length <= 256) { "invalid group id" }
        require(group.name.length <= MAX_NAME_CHARS) { "group name too long" }
        require(group.memberKeys.size <= MAX_GROUP_MEMBERS) { "too many group members" }
        require(group.createdAtMs >= 0L) { "invalid group timestamp" }
        group.memberKeys.forEach {
            require(it.isNotBlank() && it.length <= 256) { "invalid group member" }
        }
    }

    private fun validateGroupMessage(message: BackupGroupMessageData) {
        require(message.id.isNotBlank() && message.id.length <= 256) { "invalid group message id" }
        require(message.groupId.isNotBlank() && message.groupId.length <= 256) {
            "invalid group message group id"
        }
        require(message.body.length <= MAX_TEXT_CHARS) { "group message body too long" }
        require(message.timestampMs >= 0L) { "invalid group message timestamp" }
        require(message.senderKey == null || message.senderKey.length <= 256) {
            "invalid group message sender key"
        }
        require(message.senderName == null || message.senderName.length <= 256) {
            "invalid group message sender name"
        }
    }

    private class EmbeddedFileBudget(
        limit: Long = MAX_TOTAL_EMBEDDED_FILE_BYTES.toLong()
    ) {
        private var remaining = limit

        fun reserve(size: Int) {
            if (size <= 0) failParse()
            if (size.toLong() > remaining) throw EmbeddedBudgetExceeded()
            remaining -= size.toLong()
        }
    }

    private class EmbeddedBudgetExceeded : RuntimeException()

    /**
     * Validate and total every embedded file length before decoding any bytes.
     * A malformed or over-budget backup therefore never allocates decoded
     * profile/media/avatar payloads merely to discover the total is too large.
     */
    private fun preflightEmbeddedFiles(
        root: JSONObject,
        includePeerAvatars: Boolean,
        budget: EmbeddedFileBudget
    ) {
        val profile = root.optJSONObject("profile")
        if (profile != null) {
            val photoBase64 = profile.str("photoBase64", MAX_BASE64_CHARS, default = "")
            if (photoBase64.isNotEmpty()) {
                val size = BackupBase64.decodedLength(photoBase64, MAX_FILE_BYTES)
                    ?: failParse()
                budget.reserve(size)
            }
        }
        preflightFiles(root.optJSONArray("media"), MAX_MEDIA_FILES, ::isSafeMediaName, budget)
        if (includePeerAvatars) {
            preflightFiles(
                root.optJSONArray("peerAvatars"),
                MAX_AVATAR_FILES,
                ::isSafeAvatarName,
                budget
            )
        }
    }

    private fun preflightFiles(
        array: JSONArray?,
        maxFiles: Int,
        nameOk: (String) -> Boolean,
        budget: EmbeddedFileBudget
    ) {
        if (array == null) return
        if (array.length() > maxFiles) failParse()
        val seen = HashSet<String>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: failParse()
            val name = obj.str("name", 128)
            if (!nameOk(name) || !seen.add(name)) failParse()
            val data = obj.str("data", MAX_BASE64_CHARS)
            val size = BackupBase64.decodedLength(data, MAX_FILE_BYTES) ?: failParse()
            budget.reserve(size)
        }
    }

    private fun parseProfile(
        obj: JSONObject,
        requireRevision: Boolean
    ): BackupProfileData {
        val displayName = obj.str("displayName", MAX_NAME_CHARS, default = "")
        val about = obj.str("about", 2048, default = "")
        val photoBase64 = obj.str("photoBase64", MAX_BASE64_CHARS, default = "")
        val photo = if (photoBase64.isEmpty()) {
            null
        } else {
            val bytes = BackupBase64.decode(photoBase64, MAX_FILE_BYTES) ?: failParse()
            if (bytes.isEmpty()) failParse()
            bytes
        }
        val revision = if (requireRevision) {
            obj.nonNegativeLong("revision")
        } else {
            obj.opt("revision")?.let { value ->
                if (value is Number) {
                    val rev = value.toLong()
                    if (rev < 0L) failParse()
                    rev
                } else {
                    failParse()
                }
            } ?: 0L
        }
        return BackupProfileData(displayName, about, photo, revision)
    }

    private fun parsePeerProfiles(array: JSONArray?): List<BackupPeerRevisionData> {
        if (array == null) return emptyList()
        if (array.length() > MAX_META_ENTRIES) failParse()
        val out = ArrayList<BackupPeerRevisionData>(array.length())
        val seen = HashSet<String>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: failParse()
            val sender = obj.hex32("sender")
            if (!seen.add(sender)) failParse()
            val revision = obj.integer64("revision")
            if (revision <= 0L) failParse()
            val signature = obj.str("signature", 2048)
            val contentDigest = obj.str("contentDigest", 2048)
            if (signature.isBlank() || contentDigest.isBlank()) failParse()
            out += BackupPeerRevisionData(sender, revision, signature, contentDigest)
        }
        return out
    }

    private fun parseGroups(array: JSONArray?): List<BackupGroupData> {
        if (array == null) return emptyList()
        if (array.length() > MAX_GROUPS) failParse()
        val out = ArrayList<BackupGroupData>(array.length())
        val seen = HashSet<String>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: failParse()
            val id = obj.str("id", 256)
            if (id.isBlank() || !seen.add(id)) failParse()
            val name = obj.str("name", MAX_NAME_CHARS, default = "")
            val createdAtMs = obj.nonNegativeLong("createdAtMs")
            val membersArray = obj.optJSONArray("members")
            val members = ArrayList<String>()
            if (membersArray != null) {
                if (membersArray.length() > MAX_GROUP_MEMBERS) failParse()
                for (j in 0 until membersArray.length()) {
                    val key = membersArray.opt(j) as? String ?: failParse()
                    if (key.isBlank() || key.length > 256) failParse()
                    members += key
                }
            }
            out += BackupGroupData(id, name, members, createdAtMs)
        }
        return out
    }

    private fun parseGroupMessages(array: JSONArray?): List<BackupGroupMessageData> {
        if (array == null) return emptyList()
        if (array.length() > MAX_GROUP_MESSAGES) failParse()
        val out = ArrayList<BackupGroupMessageData>(array.length())
        val seen = HashSet<String>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: failParse()
            val id = obj.str("id", 256)
            val groupId = obj.str("groupId", 256)
            if (id.isBlank() || groupId.isBlank() || !seen.add(id)) failParse()
            val body = obj.str("body", MAX_TEXT_CHARS, default = "")
            val isOutgoing = obj.bool("isOutgoing", default = true)
            val confirmed = obj.bool("confirmed", default = false)
            val timestampMs = obj.nonNegativeLong("timestampMs", default = 0L)
            val senderKey = obj.optStringStrict("senderKey", 256)?.takeIf { it.isNotBlank() }
            val senderName = obj.optStringStrict("senderName", 256)?.takeIf { it.isNotBlank() }
            out += BackupGroupMessageData(
                id, groupId, body, isOutgoing, confirmed, timestampMs, senderKey, senderName
            )
        }
        return out
    }

    private fun parseThreadMeta(obj: JSONObject?): Map<String, BackupThreadMetaData> {
        if (obj == null) return emptyMap()
        if (obj.length() > MAX_META_ENTRIES) failParse()
        val out = LinkedHashMap<String, BackupThreadMetaData>()
        for (key in obj.keys()) {
            validateMetaKey(key)
            val value = obj.optJSONObject(key) ?: failParse()
            val pinned = value.bool("pinned", default = false)
            val cleared = value.nonNegativeLong("clearedAtMs", default = 0L)
            val deleted = value.nonNegativeLong("deletedAtMs", default = 0L)
            out[key] = BackupThreadMetaData(pinned, cleared, deleted)
        }
        return out
    }

    private fun parseLocalDeleted(obj: JSONObject?): Map<String, List<String>> {
        if (obj == null) return emptyMap()
        if (obj.length() > MAX_META_ENTRIES) failParse()
        val out = LinkedHashMap<String, List<String>>()
        var total = 0
        for (key in obj.keys()) {
            validateMetaKey(key)
            val array = obj.optJSONArray(key) ?: failParse()
            if (array.length() > MAX_IDS_PER_THREAD) failParse()
            total += array.length()
            if (total > MAX_DELETED_TOTAL) failParse()
            val ids = LinkedHashSet<String>()
            for (i in 0 until array.length()) {
                val id = array.opt(i) as? String ?: failParse()
                if (id.isBlank() || id.length > 256) failParse()
                ids += id
            }
            out[key] = ids.toList()
        }
        return out
    }

    private fun parseReactions(obj: JSONObject?): Map<String, List<String>> {
        if (obj == null) return emptyMap()
        if (obj.length() > MAX_META_ENTRIES) failParse()
        val out = LinkedHashMap<String, List<String>>()
        for (id in obj.keys()) {
            if (id.isBlank() || id.length > 256) failParse()
            val array = obj.optJSONArray(id) ?: failParse()
            if (array.length() > MAX_REACTION_EMOJIS) failParse()
            val emojis = ArrayList<String>(array.length())
            for (i in 0 until array.length()) {
                val emoji = array.opt(i) as? String ?: failParse()
                if (emoji.isBlank() || emoji.length > 64) failParse()
                emojis += emoji
            }
            out[id] = emojis
        }
        return out
    }

    private fun parseFiles(
        array: JSONArray?,
        maxFiles: Int,
        nameOk: (String) -> Boolean
    ): List<BackupFileData> {
        if (array == null) return emptyList()
        if (array.length() > maxFiles) failParse()
        val out = ArrayList<BackupFileData>(array.length())
        val seen = HashSet<String>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: failParse()
            val name = obj.str("name", 128)
            if (!nameOk(name) || !seen.add(name)) failParse()
            val data = obj.str("data", MAX_BASE64_CHARS)
            val bytes = BackupBase64.decode(data, MAX_FILE_BYTES) ?: failParse()
            if (bytes.isEmpty()) failParse()
            out += BackupFileData(name, bytes)
        }
        return out
    }

    private fun validateMetaKey(key: String) {
        if (key.isBlank() || key.length > MAX_NAME_CHARS) failParse()
    }

    internal fun isSafeMediaName(name: String): Boolean =
        isSafeJpgName(name)

    internal fun isSafeAvatarName(name: String): Boolean {
        if (!name.endsWith(".jpg")) return false
        val base = name.removeSuffix(".jpg")
        return base.length == 64 && base.all { it in '0'..'9' || it in 'a'..'f' }
    }

    private fun isSafeJpgName(name: String): Boolean {
        if (name.length !in 5..128 || !name.endsWith(".jpg", ignoreCase = true)) return false
        if (name.contains("..")) return false
        return name.dropLast(4).all {
            it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' || it == '.'
        }
    }

    private fun failParse(): Nothing = throw IllegalArgumentException("malformed backup")

    private fun JSONObject.str(key: String, maxChars: Int, default: String? = null): String {
        if (!has(key) || isNull(key)) {
            return default ?: failParse()
        }
        val value = opt(key) as? String ?: failParse()
        if (value.length > maxChars) failParse()
        return value
    }

    private fun JSONObject.optStringStrict(key: String, maxChars: Int): String? {
        if (!has(key) || isNull(key)) return null
        val value = opt(key) as? String ?: failParse()
        if (value.length > maxChars) failParse()
        return value
    }

    private fun JSONObject.bool(key: String, default: Boolean? = null): Boolean {
        if (!has(key) || isNull(key)) {
            return default ?: failParse()
        }
        return opt(key) as? Boolean ?: failParse()
    }

    private fun JSONObject.integer(key: String): Int {
        val value = integer64(key)
        if (value !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) failParse()
        return value.toInt()
    }

    private fun JSONObject.integer64(key: String): Long {
        val value = opt(key) as? Number ?: failParse()
        val long = value.toLong()
        if (value is Double || value is Float) {
            if (value.toDouble() != long.toDouble()) failParse()
        }
        return long
    }

    private fun JSONObject.nonNegativeLong(key: String, default: Long? = null): Long {
        if (!has(key) || isNull(key)) return default ?: failParse()
        val value = integer64(key)
        if (value < 0L) failParse()
        return value
    }

    private fun JSONObject.obj(key: String): JSONObject =
        optJSONObject(key) ?: failParse()

    private fun JSONObject.hex32(key: String): String {
        val bytes = parseHex(str(key, 64), 32) ?: failParse()
        return bytesToHex(bytes)
    }

    private fun parseHex(hex: String, size: Int): ByteArray? {
        if (hex.length != size * 2) return null
        val out = ByteArray(size)
        for (i in 0 until size) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
