package mesh.ui.lattice

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.Result
import mesh.transport.IdentityChangeWipe

class LatticeBackupReliabilityTest {
    private val passphrase = "correct horse battery staple"
    private val ourHex = "ab".repeat(32)

    // ---------------------------------------------------------------------
    // F1: aggregate embedded-file limit (below / at / above boundary)
    // ---------------------------------------------------------------------

    @Test
    fun aggregateFileBudgetAcceptsBelowAndAtLimitAcrossPhotoMediaAndAvatars() {
        val mib = 1024 * 1024
        val media = listOf(
            "a.jpg" to ByteArray(4 * mib) { 1 },
            "b.jpg" to ByteArray(2 * mib) { 2 }
        )

        val below = LatticeBackupJson.decodeMetadataForRestore(
            v2MetadataJson(
                identityHex = ourHex,
                photo = ByteArray(mib - 1) { 3 },
                media = media,
                avatars = listOf(avatarName() to ByteArray(4 * mib) { 4 })
            )
        )
        assertEquals(
            11 * mib - 1,
            (below.profile.photo?.size ?: 0) +
                below.media.sumOf { it.bytes.size } +
                below.peerAvatars.sumOf { it.bytes.size }
        )

        val atLimit = LatticeBackupJson.decodeMetadataForRestore(
            v2MetadataJson(
                identityHex = ourHex,
                photo = ByteArray(mib) { 3 },
                media = media,
                avatars = listOf(avatarName() to ByteArray(4 * mib) { 4 })
            )
        )
        assertEquals(
            11 * mib,
            (atLimit.profile.photo?.size ?: 0) +
                atLimit.media.sumOf { it.bytes.size } +
                atLimit.peerAvatars.sumOf { it.bytes.size }
        )
    }

    @Test
    fun aggregateFileBudgetRejectsAboveLimitForV2Metadata() {
        val mib = 1024 * 1024
        val json = v2MetadataJson(
            identityHex = ourHex,
            photo = ByteArray(mib + 1) { 3 },
            media = listOf(
                "a.jpg" to ByteArray(4 * mib) { 1 },
                "b.jpg" to ByteArray(2 * mib) { 2 }
            ),
            avatars = listOf(avatarName() to ByteArray(4 * mib) { 4 })
        )
        val error = runCatching {
            LatticeBackupJson.decodeMetadataForRestore(json)
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertEquals(LatticeBackupErrors.AGGREGATE_LIMIT, error!!.message)
        // Nullable compatibility API still rejects without changing signature.
        assertNull(LatticeBackupJson.decodeMetadata(json))
    }

    @Test
    fun aggregateFileBudgetRejectsBeforeDecodingBytesAndUsesStableErrors() {
        val mib = 1024 * 1024
        // 8 MiB media first, then 3 MiB + 1 avatar: the second reservation must
        // fail without allocating/decoding that avatar payload.
        val json = v2MetadataJson(
            identityHex = ourHex,
            photo = null,
            media = listOf("a.jpg" to ByteArray(8 * mib) { 1 }),
            avatars = listOf(avatarName() to ByteArray(3 * mib + 1) { 2 })
        )
        val error = runCatching {
            LatticeBackupJson.decodeMetadataForRestore(json)
        }.exceptionOrNull()
        assertEquals(LatticeBackupErrors.AGGREGATE_LIMIT, error?.message)

        val malformed = runCatching {
            LatticeBackupJson.decodeMetadataForRestore("{}")
        }.exceptionOrNull()
        assertEquals(LatticeBackupErrors.METADATA_MALFORMED, malformed?.message)
    }

    @Test
    fun legacyFormatEnforcesSameAggregateBudgetAtBoundary() {
        val mib = 1024 * 1024
        val media = listOf("m.jpg" to ByteArray(8 * mib) { 1 })
        val atLimit = LatticeBackupJson.decodeLegacyForRestore(
            legacyJson(photo = ByteArray(3 * mib) { 2 }, media = media)
        )
        assertEquals(
            11 * mib,
            (atLimit.metadata.profile.photo?.size ?: 0) +
                atLimit.metadata.media.sumOf { it.bytes.size }
        )

        val below = LatticeBackupJson.decodeLegacyForRestore(
            legacyJson(photo = ByteArray(3 * mib - 1) { 2 }, media = media)
        )
        assertEquals(11 * mib - 1, below.metadata.profile.photo!!.size + 8 * mib)

        val above = runCatching {
            LatticeBackupJson.decodeLegacyForRestore(
                legacyJson(photo = ByteArray(3 * mib + 1) { 2 }, media = media)
            )
        }.exceptionOrNull()
        assertTrue(above is IllegalArgumentException)
        assertEquals(LatticeBackupErrors.AGGREGATE_LIMIT, above!!.message)
        assertNull(
            LatticeBackupJson.decodeLegacy(
                legacyJson(photo = ByteArray(3 * mib + 1) { 2 }, media = media)
            )
        )
    }

    @Test
    fun oversizedAggregateBackupIsRejectedBeforeRestoreMutationForBothFormats() {
        val mib = 1024 * 1024
        val metadataJson = v2MetadataJson(
            identityHex = ourHex,
            photo = ByteArray(mib + 1) { 3 },
            media = listOf("a.jpg" to ByteArray(8 * mib) { 1 }),
            avatars = listOf(avatarName() to ByteArray(2 * mib) { 4 })
        )
        val envelope = encryptMetadata(metadataJson)
        val v2Storage = FakeRestoreStorage()
        var importCalls = 0
        var applyCalls = 0
        var cleanupCalls = 0
        var purgeCalls = 0
        val v2Error = runCatching {
            restoreEncryptedBackupFlow(
                bytes = envelope,
                passphrase = passphrase,
                ourHex = ourHex,
                tracker = RestoreProgressTracker(v2Storage),
                cleanupOrphanTemps = { cleanupCalls++ },
                importMessages = { importCalls++; 0 },
                importFailureMessage = { "unused" },
                purgeLegacyPlaintext = { purgeCalls++ },
                applyMetadata = { applyCalls++ }
            )
        }.exceptionOrNull()
        assertEquals(LatticeBackupErrors.AGGREGATE_LIMIT, v2Error?.message)
        assertNoRestoreMutation(v2Storage, importCalls, applyCalls, cleanupCalls, purgeCalls)

        val legacy = legacyJson(
            photo = ByteArray(3 * mib + 1) { 2 },
            media = listOf("m.jpg" to ByteArray(8 * mib) { 1 })
        ).toByteArray(Charsets.UTF_8)
        val legacyStorage = FakeRestoreStorage()
        importCalls = 0
        applyCalls = 0
        cleanupCalls = 0
        purgeCalls = 0
        val legacyError = runCatching {
            restoreLegacyBackupFlow(
                bytes = legacy,
                tracker = RestoreProgressTracker(legacyStorage),
                cleanupOrphanTemps = { cleanupCalls++ },
                importMessages = { importCalls++; 0 },
                importFailureMessage = { "unused" },
                purgeLegacyPlaintext = { purgeCalls++ },
                applyMetadata = { applyCalls++ }
            )
        }.exceptionOrNull()
        assertEquals(LatticeBackupErrors.AGGREGATE_LIMIT, legacyError?.message)
        assertNoRestoreMutation(legacyStorage, importCalls, applyCalls, cleanupCalls, purgeCalls)
    }

    // ---------------------------------------------------------------------
    // F2: bounded input validation and stable rejection errors
    // ---------------------------------------------------------------------

    @Test
    fun inputReaderRejectsOversizedDeclaredEnvelopeWithoutReadingOrAllocatingBody() {
        val untouched = object : InputStream() {
            override fun read(): Int = error("oversized declared input must not be read")
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                error("oversized declared input must not be read")
        }
        val declaredError = runCatching {
            LatticeBackupInputReader.readBackupFile(
                untouched,
                declaredSize = LatticeBackupEnvelope.MAX_ENVELOPE_BYTES.toLong() + 1
            )
        }.exceptionOrNull()
        assertTrue(declaredError is BackupReadException)
        assertEquals(LatticeBackupErrors.FILE_TOO_LARGE, declaredError!!.message)

        val inspectError = runCatching {
            LatticeBackupInputReader.inspectKind(
                untouched,
                declaredSize = LatticeBackupEnvelope.MAX_ENVELOPE_BYTES.toLong() + 1
            )
        }.exceptionOrNull()
        assertEquals(LatticeBackupErrors.FILE_TOO_LARGE, inspectError?.message)
    }

    @Test
    fun inputReaderRejectsOversizedEnvelopeHeaderBeforeReadingBody() {
        val header = ByteArray(LatticeBackupEnvelope.HEADER_SIZE)
        System.arraycopy(LatticeBackupEnvelope.MAGIC, 0, header, 0, 4)
        header[4] = LatticeBackupEnvelope.VERSION.toByte()
        header[5] = LatticeBackupEnvelope.KDF_PBKDF2_SHA256.toByte()
        header[6] = LatticeBackupEnvelope.CIPHER_AES_256_GCM.toByte()
        header[7] = 0
        putInt(header, 8, LatticeBackupEnvelope.DEFAULT_ITERATIONS)
        putInt(header, 40, 0x7FFF_FFFF)
        val headerOnly = FailPastInputStream(header)
        val error = runCatching {
            LatticeBackupInputReader.readBackupFile(headerOnly)
        }.exceptionOrNull()
        assertTrue(error is BackupReadException)
        assertEquals(LatticeBackupErrors.FILE_TOO_LARGE, error!!.message)

        // Unsigned u32 max must not wrap negative or to a small allocation.
        val unsignedMax = header.copyOf().also { putInt(it, 40, -1) }
        val unsignedError = runCatching {
            LatticeBackupInputReader.readBackupFile(FailPastInputStream(unsignedMax))
        }.exceptionOrNull()
        assertEquals(LatticeBackupErrors.FILE_TOO_LARGE, unsignedError?.message)
        assertTrue(LatticeBackupEnvelope.checkHeader(unsignedMax) is LatticeBackupEnvelope.HeaderCheck.TooLarge)
    }

    @Test
    fun inputReaderRejectsTruncatedMalformedAdversarialAndTrailingInputs() {
        val envelope = encryptMetadata(v2MetadataJson(ourHex, null, emptyList(), emptyList()))
        val valid = LatticeBackupInputReader.readBackupFile(ByteArrayInputStream(envelope))
        assertTrue(valid is BackupFileRead.EncryptedEnvelope)
        assertArrayEquals(envelope, (valid as BackupFileRead.EncryptedEnvelope).bytes)
        assertEquals(
            LatticeBackupFileKind.ENCRYPTED_V2,
            LatticeBackupInputReader.inspectKind(ByteArrayInputStream(envelope))
        )

        val truncated = runCatching {
            LatticeBackupInputReader.readBackupFile(
                ByteArrayInputStream(envelope.copyOf(envelope.size - 1))
            )
        }.exceptionOrNull()
        assertEquals(LatticeBackupErrors.DAMAGED, truncated?.message)

        val shortHeader = runCatching {
            LatticeBackupInputReader.readBackupFile(ByteArrayInputStream(envelope.copyOf(20)))
        }.exceptionOrNull()
        assertEquals(LatticeBackupErrors.DAMAGED, shortHeader?.message)

        val trailing = runCatching {
            LatticeBackupInputReader.readBackupFile(
                ByteArrayInputStream(envelope + byteArrayOf(1))
            )
        }.exceptionOrNull()
        assertEquals(LatticeBackupErrors.DAMAGED, trailing?.message)

        val mismatchedDeclared = runCatching {
            LatticeBackupInputReader.readBackupFile(
                ByteArrayInputStream(envelope),
                declaredSize = envelope.size.toLong() + 1
            )
        }.exceptionOrNull()
        assertEquals(LatticeBackupErrors.DAMAGED, mismatchedDeclared?.message)

        val badVersion = envelope.copyOf().also { it[4] = 3 }
        val badVersionError = runCatching {
            LatticeBackupInputReader.readBackupFile(ByteArrayInputStream(badVersion))
        }.exceptionOrNull()
        assertEquals(LatticeBackupErrors.DAMAGED, badVersionError?.message)

        val badIterations = envelope.copyOf().also { putInt(it, 8, 1) }
        val badIterationsError = runCatching {
            LatticeBackupInputReader.readBackupFile(ByteArrayInputStream(badIterations))
        }.exceptionOrNull()
        assertEquals(LatticeBackupErrors.DAMAGED, badIterationsError?.message)

        val oversizedLegacyDeclared = runCatching {
            LatticeBackupInputReader.readBackupFile(
                FailPastInputStream("    ".toByteArray()),
                declaredSize = LatticeBackupJson.MAX_LEGACY_JSON_BYTES.toLong() + 1
            )
        }.exceptionOrNull()
        assertEquals(LatticeBackupErrors.FILE_TOO_LARGE, oversizedLegacyDeclared?.message)

        val actualLegacyOverLimit = runCatching {
            LatticeBackupInputReader.readPlainBounded(
                ByteArrayInputStream(ByteArray(11) { ' '.code.toByte() }),
                maxBytes = 10
            )
        }.exceptionOrNull()
        assertEquals(LatticeBackupErrors.FILE_TOO_LARGE, actualLegacyOverLimit?.message)
    }

    @Test
    fun payloadRejectsAdversarialUnsignedLengthsWithoutOverflow() {
        val header = ByteBuffer.allocate(LatticeBackupPayload.HEADER_SIZE)
            .order(ByteOrder.BIG_ENDIAN)
            .put(LatticeBackupPayload.MAGIC)
            .put(1)
            .put(byteArrayOf(0, 0, 0))
            .putInt(-1)
            .putInt(-1)
            .array()
        assertNull(LatticeBackupPayload.decode(header))

        val sumOverflow = header.copyOf().also {
            putInt(it, 8, LatticeBackupPayload.MAX_METADATA_JSON_BYTES)
            putInt(it, 12, LatticeBackupPayload.MAX_SNAPSHOT_BYTES)
        }
        assertNull(LatticeBackupPayload.decode(sumOverflow))

        val headerOnly = ByteBuffer.allocate(16 + 1)
            .put(LatticeBackupPayload.MAGIC)
            .put(1)
            .put(byteArrayOf(0, 0, 0))
            .putInt(1)
            .putInt(1)
            .put(0x7B)
            .array()
        // The frame claims 1 byte metadata and 1 byte snapshot but only 1 total byte follows.
        assertNull(LatticeBackupPayload.decode(headerOnly))

        assertNull(decodeBackupUtf8Strict(byteArrayOf(0xC3.toByte())))
        assertEquals("hello", decodeBackupUtf8Strict("hello".toByteArray()))
    }

    @Test
    fun wrongPassphraseMalformedPayloadAndWrongIdentityLeaveNoTrackedMutation() {
        val metadataJson = v2MetadataJson(ourHex, null, emptyList(), emptyList())
        val envelope = encryptMetadata(metadataJson)

        val wrongPassphraseStorage = FakeRestoreStorage()
        var calls = 0
        val wrongPass = runCatching {
            restoreEncryptedBackupFlow(
                bytes = envelope,
                passphrase = "wrong passphrase",
                ourHex = ourHex,
                tracker = RestoreProgressTracker(wrongPassphraseStorage),
                cleanupOrphanTemps = { calls++ },
                importMessages = { calls++; 0 },
                importFailureMessage = { "unused" },
                purgeLegacyPlaintext = { calls++ },
                applyMetadata = { calls++ }
            )
        }.exceptionOrNull()
        assertEquals(LatticeBackupErrors.DAMAGED, wrongPass?.message)
        assertEquals(0, calls)
        assertNoRestoreMutation(wrongPassphraseStorage, 0, 0, 0, 0)

        val malformedStorage = FakeRestoreStorage()
        val malformedEnvelope = envelope.copyOf().also {
            it[LatticeBackupEnvelope.HEADER_SIZE + 2] =
                (it[LatticeBackupEnvelope.HEADER_SIZE + 2].toInt() xor 0x55).toByte()
        }
        val tampered = runCatching {
            restoreEncryptedBackupFlow(
                bytes = malformedEnvelope,
                passphrase = passphrase,
                ourHex = ourHex,
                tracker = RestoreProgressTracker(malformedStorage),
                cleanupOrphanTemps = {},
                importMessages = { 0 },
                importFailureMessage = { "unused" },
                purgeLegacyPlaintext = {},
                applyMetadata = {}
            )
        }.exceptionOrNull()
        assertEquals(LatticeBackupErrors.DAMAGED, tampered?.message)
        assertNoRestoreMutation(malformedStorage, 0, 0, 0, 0)

        val wrongIdentityStorage = FakeRestoreStorage()
        val otherIdentity = "cd".repeat(32)
        val wrongIdentityEnvelope = encryptMetadata(
            v2MetadataJson(otherIdentity, null, emptyList(), emptyList())
        )
        val identityError = runCatching {
            restoreEncryptedBackupFlow(
                bytes = wrongIdentityEnvelope,
                passphrase = passphrase,
                ourHex = ourHex,
                tracker = RestoreProgressTracker(wrongIdentityStorage),
                cleanupOrphanTemps = {},
                importMessages = { 0 },
                importFailureMessage = { "unused" },
                purgeLegacyPlaintext = {},
                applyMetadata = {}
            )
        }.exceptionOrNull()
        assertTrue(identityError?.message?.contains("different identity") == true)
        assertNoRestoreMutation(wrongIdentityStorage, 0, 0, 0, 0)
    }

    @Test
    fun malformedMetadataAndPayloadRejectedBeforeMutationWithStableErrors() {
        val malformedMetadataEnvelope = encryptMetadata("{}")
        val storage = FakeRestoreStorage()
        val metadataError = runCatching {
            restoreEncryptedBackupFlow(
                bytes = malformedMetadataEnvelope,
                passphrase = passphrase,
                ourHex = ourHex,
                tracker = RestoreProgressTracker(storage),
                cleanupOrphanTemps = {},
                importMessages = { 0 },
                importFailureMessage = { "unused" },
                purgeLegacyPlaintext = {},
                applyMetadata = {}
            )
        }.exceptionOrNull()
        assertEquals(LatticeBackupErrors.METADATA_MALFORMED, metadataError?.message)
        assertNoRestoreMutation(storage, 0, 0, 0, 0)

        val badPayload = encryptPayload(byteArrayOf(1, 2, 3, 4, 5))
        val payloadError = runCatching { validateEncryptedBackupForRestore(badPayload, passphrase, ourHex) }
            .exceptionOrNull()
        assertEquals(LatticeBackupErrors.PAYLOAD_MALFORMED, payloadError?.message)

        val wrongPassError = runCatching {
            validateEncryptedBackupForRestore(
                encryptMetadata(v2MetadataJson(ourHex, null, emptyList(), emptyList())),
                "wrong",
                ourHex
            )
        }.exceptionOrNull()
        assertEquals(LatticeBackupErrors.DAMAGED, wrongPassError?.message)

        val oversizedBytes = ByteArray(LatticeBackupEnvelope.MAX_ENVELOPE_BYTES + 1)
        val sizeError = runCatching {
            validateEncryptedBackupForRestore(oversizedBytes, passphrase, ourHex)
        }.exceptionOrNull()
        assertEquals(LatticeBackupErrors.FILE_TOO_LARGE, sizeError?.message)
    }

    // ---------------------------------------------------------------------
    // F3: durable restore progress, temp cleanup, retry/idempotence
    // ---------------------------------------------------------------------

    @Test
    fun restoreProgressSurvivesProcessDeathAtEachDurableStage() {
        val storage = FakeRestoreStorage()
        val state = SmallRestoreFixture(this)

        // Process death after begin/before import (during cleanup).
        runCatching {
            restoreEncryptedBackupFlow(
                bytes = state.envelope,
                passphrase = passphrase,
                ourHex = ourHex,
                tracker = RestoreProgressTracker(storage),
                cleanupOrphanTemps = { throw SimulatedProcessDeath() },
                importMessages = { 1 },
                importFailureMessage = { "unused" },
                purgeLegacyPlaintext = {},
                applyMetadata = {}
            )
        }
        assertEquals(RestoreProgressStage.SNAPSHOT_PENDING, storage.getProgressForTest()?.stage)
        assertEquals(RestoreProgressStage.SNAPSHOT_PENDING, RestoreProgressTracker(storage).current()?.stage)
        assertFalse(storage.getProgressForTest()!!.legacy)

        // Process death after snapshot import committed, before metadata stage.
        runCatching {
            restoreEncryptedBackupFlow(
                bytes = state.envelope,
                passphrase = passphrase,
                ourHex = ourHex,
                tracker = RestoreProgressTracker(storage),
                cleanupOrphanTemps = {},
                importMessages = { 1 },
                importFailureMessage = { "unused" },
                purgeLegacyPlaintext = { throw SimulatedProcessDeath() },
                applyMetadata = {}
            )
        }
        assertEquals(RestoreProgressStage.SNAPSHOT_COMMITTED, storage.getProgressForTest()?.stage)
        assertEquals(RestoreProgressStage.SNAPSHOT_COMMITTED, RestoreProgressTracker(storage).current()?.stage)

        // Process death while metadata is being applied.
        runCatching {
            restoreEncryptedBackupFlow(
                bytes = state.envelope,
                passphrase = passphrase,
                ourHex = ourHex,
                tracker = RestoreProgressTracker(storage),
                cleanupOrphanTemps = {},
                importMessages = { 1 },
                importFailureMessage = { "unused" },
                purgeLegacyPlaintext = {},
                applyMetadata = { throw SimulatedProcessDeath() }
            )
        }
        assertEquals(RestoreProgressStage.METADATA_APPLYING, storage.getProgressForTest()?.stage)
        assertEquals(RestoreProgressStage.METADATA_APPLYING, RestoreProgressTracker(storage).current()?.stage)
    }

    @Test
    fun restoreProgressFailsClosedWhenJournalWriteOrClearFails() {
        val storage = FakeRestoreStorage()
        storage.failSave = true
        val beginError = runCatching {
            RestoreProgressTracker(storage).begin(legacy = false)
        }.exceptionOrNull()
        assertEquals("Could not record restore progress", beginError?.message)
        assertNull(storage.getProgressForTest())

        storage.failSave = false
        val state = SmallRestoreFixture(this)
        var metadataApplied = false
        runCatching {
            restoreEncryptedBackupFlow(
                bytes = state.envelope,
                passphrase = passphrase,
                ourHex = ourHex,
                tracker = RestoreProgressTracker(storage),
                cleanupOrphanTemps = {},
                importMessages = { 1 },
                importFailureMessage = { "unused" },
                purgeLegacyPlaintext = {},
                applyMetadata = { metadataApplied = true }
            )
        }.let { /* run with clear success first */ }
        assertTrue(metadataApplied)
        assertNull(storage.getProgressForTest())

        // Re-run with a failing clear: metadata applied, but completion throws
        // and the durable marker remains so the UI never reports full completion.
        storage.failClear = true
        val clearError = runCatching {
            restoreEncryptedBackupFlow(
                bytes = state.envelope,
                passphrase = passphrase,
                ourHex = ourHex,
                tracker = RestoreProgressTracker(storage),
                cleanupOrphanTemps = {},
                importMessages = { 1 },
                importFailureMessage = { "unused" },
                purgeLegacyPlaintext = {},
                applyMetadata = {}
            )
        }.exceptionOrNull()
        assertTrue(clearError?.message?.contains("marker could not be cleared") == true)
        assertEquals(RestoreProgressStage.METADATA_APPLYING, storage.progress?.stage)
    }

    @Test
    fun metadataApplyFailureRetainsIncompleteMarkerAndRetryDoesNotDuplicateSnapshot() {
        val storage = FakeRestoreStorage()
        val state = SmallRestoreFixture(this)
        val importedSnapshots = mutableSetOf<String>()
        var applyAttempts = 0
        var importCalls = 0

        fun import(snapshot: ByteArray): Int {
            importCalls++
            importedSnapshots.add(snapshot.joinToString("") { "%02x".format(it.toInt() and 0xFF) })
            return importedSnapshots.size
        }

        val failure = runCatching {
            restoreEncryptedBackupFlow(
                bytes = state.envelope,
                passphrase = passphrase,
                ourHex = ourHex,
                tracker = RestoreProgressTracker(storage),
                cleanupOrphanTemps = {},
                importMessages = ::import,
                importFailureMessage = { "unused" },
                purgeLegacyPlaintext = {},
                applyMetadata = {
                    applyAttempts++
                    throw IllegalStateException("disk full")
                }
            )
        }.exceptionOrNull()
        assertEquals("disk full", failure?.message)
        assertEquals(RestoreProgressStage.METADATA_APPLYING, storage.progress?.stage)
        assertEquals(1, importCalls)
        assertEquals(1, applyAttempts)
        assertEquals(1, importedSnapshots.size)

        val trackerOnRestart = RestoreProgressTracker(storage)
        assertNotNull(trackerOnRestart.current())
        assertEquals(RestoreProgressStage.METADATA_APPLYING, trackerOnRestart.current()?.stage)

        val retried = restoreEncryptedBackupFlow(
            bytes = state.envelope,
            passphrase = passphrase,
            ourHex = ourHex,
            tracker = trackerOnRestart,
            cleanupOrphanTemps = {},
            importMessages = ::import,
            importFailureMessage = { "unused" },
            purgeLegacyPlaintext = {},
            applyMetadata = { applyAttempts++ }
        )
        assertEquals(1, retried.messageCount)
        assertEquals(2, importCalls)
        assertEquals(2, applyAttempts)
        assertEquals(1, importedSnapshots.size) // no duplicate snapshot rows
        assertNull(storage.getProgressForTest())
        assertEquals(1, storage.clears)
    }

    @Test
    fun restoreProgressAcceptsOnlyCurrentCodecAndStages() {
        for (stage in RestoreProgressStage.entries) {
            val progress = RestoreProgress(stage, legacy = true, updatedAtMs = 42L)
            val decoded = RestoreProgressCodec.decode(RestoreProgressCodec.encode(progress))
            assertEquals(progress, decoded)
        }
        assertNull(RestoreProgressCodec.decode(null))
        assertNull(RestoreProgressCodec.decode(""))
        assertNull(RestoreProgressCodec.decode("{}"))
        assertNull(RestoreProgressCodec.decode("{\"version\":2,\"stage\":\"snapshot_pending\",\"updatedAtMs\":1}"))
        assertNull(RestoreProgressCodec.decode("{\"version\":1,\"stage\":\"unknown\",\"updatedAtMs\":1}"))
        assertNull(RestoreProgressCodec.decode("{\"version\":1,\"stage\":\"snapshot_pending\",\"updatedAtMs\":-1}"))
    }

    @Test
    fun tempFileCleanupRemovesOnlyOrphanRestoreTempsAndAtomicWriteReplacesFile() {
        // Test isRestoreTempName with numeric tokens (legacy), UUID tokens, and negative numeric.
        assertTrue(LatticeBackupFiles.isRestoreTempName(".restore-123.tmp"))
        assertTrue(LatticeBackupFiles.isRestoreTempName(".restore--456.tmp"))
        // UUID format (what writeFileAtomically now generates)
        assertTrue(LatticeBackupFiles.isRestoreTempName(".restore-550e8400-e29b-41d4-a716-446655440000.tmp"))
        assertFalse(LatticeBackupFiles.isRestoreTempName(".restore-abc.tmp"))
        assertFalse(LatticeBackupFiles.isRestoreTempName(".restore-123.tmp.bak"))
        assertFalse(LatticeBackupFiles.isRestoreTempName("restore-123.tmp"))

        val root = Files.createTempDirectory("lattice-restore-test").toFile()
        val media = java.io.File(root, "chat_media").apply { mkdirs() }
        val avatar = java.io.File(root, "peer_avatars").apply { mkdirs() }
        val normal = java.io.File(media, "keep.jpg").apply { writeBytes(byteArrayOf(1)) }
        // Use numeric tokens for orphan files (legacy format that cleanup should recognize)
        val orphan1 = java.io.File(media, ".restore-123.tmp").apply { writeBytes(byteArrayOf(2)) }
        val orphan2 = java.io.File(avatar, ".restore-456.tmp").apply { writeBytes(byteArrayOf(3)) }
        // Non-digit token should not be cleaned up
        val nonTemp = java.io.File(media, ".restore-notdigits.tmp").apply { writeBytes(byteArrayOf(4)) }

        val removed = LatticeBackupFiles.cleanupRestoreTemps(
            root,
            listOf("chat_media", "peer_avatars")
        )
        assertEquals(2, removed)
        assertTrue(normal.exists())
        assertTrue(nonTemp.exists())
        assertFalse(orphan1.exists())
        assertFalse(orphan2.exists())

        // Atomic individual replacement: on platforms with atomic move support (Android API 26+,
        // POSIX filesystems), replacement succeeds. On platforms without (Windows JVM),
        // the function fails safely without corrupting the original file.
        val bytes1 = byteArrayOf(1, 2, 3)
        val bytes2 = byteArrayOf(4, 5, 6, 7)
        val written1 = LatticeBackupFiles.writeFileAtomically(media, "target.jpg", bytes1)
        assertArrayEquals(bytes1, written1.readBytes())

        // Attempt to replace existing file. On Android API 26+ / POSIX this succeeds.
        // On Windows JVM (this test environment), atomic replacement is not guaranteed,
        // so the function fails with IllegalStateException and preserves the original.
        val replacementResult = runCatching {
            LatticeBackupFiles.writeFileAtomically(media, "target.jpg", bytes2)
        }
        val targetFile = File(media, "target.jpg")
        val finalBytes = targetFile.readBytes()
        if (replacementResult.isFailure) {
            // On platforms without atomic replacement support, the function fails safely.
            assertTrue(replacementResult.exceptionOrNull() is IllegalStateException)
            // Original file must be preserved (bytes1).
            assertArrayEquals("Original file must be preserved on replacement failure", bytes1, finalBytes)
        } else {
            // On platforms with atomic replacement support, the replacement succeeds.
            assertArrayEquals(bytes2, finalBytes)
        }
        // No temp files should remain after atomic writes (success or failure).
        val mediaFiles = media.listFiles() ?: emptyArray()
        val tempFiles = mediaFiles.filter { LatticeBackupFiles.isRestoreTempName(it.name) }
        assertTrue("Temp files remain after atomic write: ${tempFiles.map { it.name }}", tempFiles.isEmpty())

        val traversal = runCatching {
            LatticeBackupFiles.writeFileAtomically(media, "../escape.jpg", bytes1)
        }.exceptionOrNull()
        assertTrue(traversal is IllegalStateException)
        assertFalse(java.io.File(root, "escape.jpg").exists())

        root.deleteRecursively()
    }

    // ---------------------------------------------------------------------
    // F6: durable identity restore phases and recovery bookkeeping
    // ---------------------------------------------------------------------

    @Test
    fun identityRestoreJournalPersistsExplicitPhasesAcrossRestarts() {
        for (stage in IdentityRestoreStage.entries) {
            val progress = IdentityRestoreProgress(stage, 123L)
            assertEquals(progress, IdentityRestoreCodec.decode(IdentityRestoreCodec.encode(progress)))
        }
        assertNull(IdentityRestoreCodec.decode(null))
        assertNull(IdentityRestoreCodec.decode("not json"))
        assertNull(IdentityRestoreCodec.decode("{\"version\":1,\"stage\":\"wiping\",\"updatedAtMs\":-1}"))
        assertNull(IdentityRestoreCodec.decode("{\"version\":2,\"stage\":\"wiping\",\"updatedAtMs\":1}"))

        val storage = FakeIdentityStorage()
        IdentityRestoreTracker(storage).markBeforeWipe()
        assertEquals(IdentityRestoreStage.BEFORE_WIPE, IdentityRestoreTracker(storage).current()?.stage)

        IdentityRestoreTracker(storage).markWiping()
        assertEquals(IdentityRestoreStage.WIPING, IdentityRestoreTracker(storage).current()?.stage)

        IdentityRestoreTracker(storage).markRebuilding()
        assertEquals(IdentityRestoreStage.REBUILDING, IdentityRestoreTracker(storage).current()?.stage)

        IdentityRestoreTracker(storage).markRestored()
        assertEquals(IdentityRestoreStage.RESTORED, IdentityRestoreTracker(storage).current()?.stage)

        storage.failSave = true
        assertTrue(runCatching {
            IdentityRestoreTracker(storage).markWiping()
        }.isFailure)
        assertEquals(IdentityRestoreStage.RESTORED, storage.getProgressForTest()?.stage)

        assertTrue(IdentityRestoreTracker(storage).clear())
        assertNull(IdentityRestoreTracker(storage).current())
    }

    @Test
    fun identityCompletionWritesMigrationMarkerBeforeClearingJournal() {
        val storage = FakeIdentityStorage(IdentityRestoreProgress(IdentityRestoreStage.RESTORED, 1L))
        var markerWrites = 0
        var stageDuringMarker: IdentityRestoreStage? = null
        val completed = completeIdentityRestoreTracking(
            tracker = IdentityRestoreTracker(storage),
            profileOnboarded = false,
            markMigrationIdentityRestored = {
                markerWrites++
                stageDuringMarker = storage.getProgressForTest()?.stage
                true
            }
        )
        assertTrue(completed)
        assertEquals(1, markerWrites)
        assertEquals(IdentityRestoreStage.RESTORED, stageDuringMarker)
        assertNull(storage.getProgressForTest())
        assertEquals(1, storage.clears)

        // Marker persistence failure must leave the durable RESTORED marker.
        val markerFailureStorage =
            FakeIdentityStorage(IdentityRestoreProgress(IdentityRestoreStage.RESTORED, 1L))
        val markerFailure = completeIdentityRestoreTracking(
            tracker = IdentityRestoreTracker(markerFailureStorage),
            profileOnboarded = false,
            markMigrationIdentityRestored = { false }
        )
        assertFalse(markerFailure)
        assertEquals(IdentityRestoreStage.RESTORED, markerFailureStorage.progress?.stage)
        assertEquals(0, markerFailureStorage.clears)

        // Journal clear failure must be reported, not silently ignored.
        val clearFailureStorage =
            FakeIdentityStorage(IdentityRestoreProgress(IdentityRestoreStage.RESTORED, 1L))
        clearFailureStorage.failClear = true
        val clearFailure = completeIdentityRestoreTracking(
            tracker = IdentityRestoreTracker(clearFailureStorage),
            profileOnboarded = false,
            markMigrationIdentityRestored = { true }
        )
        assertFalse(clearFailure)
        assertEquals(IdentityRestoreStage.RESTORED, clearFailureStorage.progress?.stage)

        // Already-onboarded normal-app restore does not touch the migration marker.
        val onboardedStorage =
            FakeIdentityStorage(IdentityRestoreProgress(IdentityRestoreStage.RESTORED, 1L))
        var markerCalled = false
        val onboardedCompleted = completeIdentityRestoreTracking(
            tracker = IdentityRestoreTracker(onboardedStorage),
            profileOnboarded = true,
            markMigrationIdentityRestored = {
                markerCalled = true
                true
            }
        )
        assertTrue(onboardedCompleted)
        assertFalse(markerCalled)
        assertNull(onboardedStorage.progress)
    }

    @Test
    fun migrationStateRecoveryResumesAfterDeathDuringMarkerOrJournalClear() {
        // Crash after restore rebuilt node and persisted RESTORED, before marker.
        val storage = FakeIdentityStorage(IdentityRestoreProgress(IdentityRestoreStage.RESTORED, 1L))
        var markerPersisted = false
        assertFalse(
            completeIdentityRestoreTracking(
                tracker = IdentityRestoreTracker(storage),
                profileOnboarded = false,
                markMigrationIdentityRestored = { false }
            )
        )
        assertFalse(markerPersisted)
        assertEquals(IdentityRestoreStage.RESTORED, IdentityRestoreTracker(storage).current()?.stage)

        // Next startup: marker now succeeds, journal clears, migration can resume.
        assertTrue(
            completeIdentityRestoreTracking(
                tracker = IdentityRestoreTracker(storage),
                profileOnboarded = false,
                markMigrationIdentityRestored = {
                    markerPersisted = true
                    true
                }
            )
        )
        assertTrue(markerPersisted)
        assertNull(storage.getProgressForTest())

        // Crash after marker write but before journal clear: journal still
        // RESTORED and migration marker is already true; next completion is
        // idempotent and clears the journal without reporting incomplete.
        val afterMarkerStorage =
            FakeIdentityStorage(IdentityRestoreProgress(IdentityRestoreStage.RESTORED, 1L))
        val retried = completeIdentityRestoreTracking(
            tracker = IdentityRestoreTracker(afterMarkerStorage),
            profileOnboarded = false,
            markMigrationIdentityRestored = { true }
        )
        assertTrue(retried)
        assertNull(afterMarkerStorage.progress)

        // Wipe/rebuild crash states remain recoverable and are never mistaken
        // for a completed restore.
        for (stage in listOf(
            IdentityRestoreStage.BEFORE_WIPE,
            IdentityRestoreStage.WIPING,
            IdentityRestoreStage.REBUILDING
        )) {
            val interrupted = FakeIdentityStorage(IdentityRestoreProgress(stage, 1L))
            val current = IdentityRestoreTracker(interrupted).current()
            assertEquals(stage, current?.stage)
            assertTrue(current!!.stage.needsRecovery)
        }
    }

    @Test
    fun identityWipeExplicitlyPreservesOnlyIdentityRestoreJournal() {
        assertTrue(IdentityChangeWipe.isPreservedPrefsName(IDENTITY_RESTORE_PREFS))
        for (name in listOf(
            "lattice_profile",
            "lattice_restore_progress",
            "lattice_migration",
            "lattice_backup_messages",
            "lattice_peer_profiles",
            "mesh_keystore"
        )) {
            assertFalse(IdentityChangeWipe.isPreservedPrefsName(name))
        }
    }

    // ---------------------------------------------------------------------
    // Final blocker pass: corrupt recovery journal states
    // ---------------------------------------------------------------------

    @Test
    fun journalStoragesDistinguishAbsentFromBlankAndWhitespace() {
        for (raw in listOf(null, "", "   \t\n")) {
            val restorePrefs = FakeJournalPreferences(rawValue = raw, present = raw != null)
            val identityPrefs = FakeJournalPreferences(rawValue = raw, present = raw != null)
            val restoreResult = PrefsRestoreProgressStorage(restorePrefs).load()
            val identityResult = PrefsIdentityRestoreStorage(identityPrefs).load()
            if (raw == null) {
                assertEquals(JournalLoadResult.Absent<RestoreProgress>(), restoreResult)
                assertEquals(JournalLoadResult.Absent<IdentityRestoreProgress>(), identityResult)
            } else {
                assertTrue("blank restore journal must be corrupt", restoreResult is JournalLoadResult.Corrupt)
                assertTrue("blank identity journal must be corrupt", identityResult is JournalLoadResult.Corrupt)
            }
            assertEquals(0, restorePrefs.writes)
            assertEquals(0, restorePrefs.removes)
            assertEquals(0, identityPrefs.writes)
            assertEquals(0, identityPrefs.removes)
        }

        // A contained key with a null value is unreadable, not absent.
        val containedNull = FakeJournalPreferences(rawValue = null, present = true)
        assertTrue(PrefsRestoreProgressStorage(containedNull).load() is JournalLoadResult.Corrupt)
        assertTrue(PrefsIdentityRestoreStorage(containedNull).load() is JournalLoadResult.Corrupt)
        assertEquals(0, containedNull.removes)
    }

    @Test
    fun journalStoragesTreatMalformedUnsupportedAndInvalidStageAsCorrupt() {
        val badRawValues = listOf(
            "{not-json",
            "{\"version\":2,\"stage\":\"snapshot_pending\",\"updatedAtMs\":1}",
            "{\"version\":1,\"stage\":\"unknown_stage\",\"updatedAtMs\":1}",
            "{\"version\":1,\"stage\":\"snapshot_pending\",\"updatedAtMs\":-1}"
        )
        for (raw in badRawValues) {
            val restorePrefs = FakeJournalPreferences(rawValue = raw)
            val identityPrefs = FakeJournalPreferences(rawValue = raw)
            val restoreResult = PrefsRestoreProgressStorage(restorePrefs).load()
            val identityResult = PrefsIdentityRestoreStorage(identityPrefs).load()
            assertTrue("restore should be corrupt for $raw", restoreResult is JournalLoadResult.Corrupt)
            assertTrue("identity should be corrupt for $raw", identityResult is JournalLoadResult.Corrupt)
            assertEquals(0, restorePrefs.writes)
            assertEquals(0, restorePrefs.removes)
            assertEquals(0, identityPrefs.writes)
            assertEquals(0, identityPrefs.removes)
        }
    }

    @Test
    fun journalStoragesTreatWrongPreferenceTypeAndReadFailuresAsCorrupt() {
        for (wrongValue in listOf<Any>(42, true, listOf("not", "a", "string"))) {
            val restorePrefs = FakeJournalPreferences(rawValue = wrongValue)
            val identityPrefs = FakeJournalPreferences(rawValue = wrongValue)
            val restoreResult = PrefsRestoreProgressStorage(restorePrefs).load()
            val identityResult = PrefsIdentityRestoreStorage(identityPrefs).load()
            assertTrue("wrong-type restore journal must be corrupt", restoreResult is JournalLoadResult.Corrupt)
            assertTrue("wrong-type identity journal must be corrupt", identityResult is JournalLoadResult.Corrupt)
            assertEquals(0, restorePrefs.removes)
            assertEquals(0, identityPrefs.removes)
        }

        for (failure in listOf<Throwable>(SecurityException("denied"), ClassCastException("wrong type"))) {
            val readFailurePrefs = FakeJournalPreferences(
                rawValue = "{\"version\":1}",
                readFailure = failure
            )
            val restoreReadFailure =
                PrefsRestoreProgressStorage(readFailurePrefs).load()
            val identityReadFailure =
                PrefsIdentityRestoreStorage(readFailurePrefs).load()
            assertTrue(restoreReadFailure is JournalLoadResult.Corrupt)
            assertTrue(identityReadFailure is JournalLoadResult.Corrupt)
            assertEquals(0, readFailurePrefs.removes)

            val containsFailurePrefs = FakeJournalPreferences(
                rawValue = "{\"version\":1}",
                containsFailure = failure
            )
            assertTrue(
                PrefsRestoreProgressStorage(containsFailurePrefs).load() is JournalLoadResult.Corrupt
            )
            assertTrue(
                PrefsIdentityRestoreStorage(containsFailurePrefs).load() is JournalLoadResult.Corrupt
            )
            assertEquals(0, containsFailurePrefs.removes)
        }
    }

    @Test
    fun journalStoragesRoundTripValidProgressAndClearExplicitly() {
        val restorePrefs = FakeJournalPreferences(present = false)
        val restoreStorage = PrefsRestoreProgressStorage(restorePrefs)
        val restoreProgress = RestoreProgress(
            RestoreProgressStage.METADATA_APPLYING,
            legacy = true,
            updatedAtMs = 77L
        )
        assertTrue(restoreStorage.save(restoreProgress))
        val restoreLoaded = restoreStorage.load()
        assertTrue(restoreLoaded is JournalLoadResult.Valid)
        assertEquals(restoreProgress, (restoreLoaded as JournalLoadResult.Valid).value)
        assertTrue(restoreStorage.clear())
        assertEquals(JournalLoadResult.Absent<RestoreProgress>(), restoreStorage.load())

        val identityPrefs = FakeJournalPreferences(present = false)
        val identityStorage = PrefsIdentityRestoreStorage(identityPrefs)
        val identityProgress = IdentityRestoreProgress(IdentityRestoreStage.REBUILDING, 88L)
        assertTrue(identityStorage.save(identityProgress))
        val identityLoaded = identityStorage.load()
        assertTrue(identityLoaded is JournalLoadResult.Valid)
        assertEquals(identityProgress, (identityLoaded as JournalLoadResult.Valid).value)
        assertTrue(identityStorage.clear())
        assertEquals(JournalLoadResult.Absent<IdentityRestoreProgress>(), identityStorage.load())
    }

    @Test
    fun loadOutcomePreservesAbsentValidCorruptAndNeverClearsCorruptJournal() {
        val absentRestorePrefs = FakeJournalPreferences(present = false)
        assertTrue(
            loadRestoreProgress(PrefsRestoreProgressStorage(absentRestorePrefs)) is
                JournalLoadOutcome.Absent
        )

        val validRestore = RestoreProgress(
            RestoreProgressStage.SNAPSHOT_COMMITTED,
            legacy = false,
            updatedAtMs = 5L
        )
        val validRestorePrefs = FakeJournalPreferences(
            rawValue = RestoreProgressCodec.encode(validRestore)
        )
        val validRestoreOutcome =
            loadRestoreProgress(PrefsRestoreProgressStorage(validRestorePrefs))
        assertTrue(validRestoreOutcome is JournalLoadOutcome.Valid)
        assertEquals(validRestore, (validRestoreOutcome as JournalLoadOutcome.Valid).value)

        val corruptRestorePrefs = FakeJournalPreferences(rawValue = "   ")
        val corruptRestoreOutcome =
            loadRestoreProgress(PrefsRestoreProgressStorage(corruptRestorePrefs))
        assertTrue(corruptRestoreOutcome is JournalLoadOutcome.Corrupt)
        assertTrue((corruptRestoreOutcome as JournalLoadOutcome.Corrupt).reason.isNotBlank())
        assertEquals(0, corruptRestorePrefs.writes)
        assertEquals(0, corruptRestorePrefs.removes)

        val absentIdentityPrefs = FakeJournalPreferences(present = false)
        assertTrue(
            loadIdentityRestore(PrefsIdentityRestoreStorage(absentIdentityPrefs)) is
                JournalLoadOutcome.Absent
        )

        val validIdentity = IdentityRestoreProgress(IdentityRestoreStage.RESTORED, 6L)
        val validIdentityPrefs = FakeJournalPreferences(
            rawValue = IdentityRestoreCodec.encode(validIdentity)
        )
        val validIdentityOutcome =
            loadIdentityRestore(PrefsIdentityRestoreStorage(validIdentityPrefs))
        assertTrue(validIdentityOutcome is JournalLoadOutcome.Valid)
        assertEquals(validIdentity, (validIdentityOutcome as JournalLoadOutcome.Valid).value)

        val corruptIdentityPrefs = FakeJournalPreferences(rawValue = 42)
        val corruptIdentityOutcome =
            loadIdentityRestore(PrefsIdentityRestoreStorage(corruptIdentityPrefs))
        assertTrue(corruptIdentityOutcome is JournalLoadOutcome.Corrupt)
        assertTrue((corruptIdentityOutcome as JournalLoadOutcome.Corrupt).reason.isNotBlank())
        assertEquals(0, corruptIdentityPrefs.writes)
        assertEquals(0, corruptIdentityPrefs.removes)
    }

    @Test
    fun corruptIdentityJournalOnColdStartupBlocksBeforeIdentityOrWipeAction() {
        val prefs = FakeJournalPreferences(
            rawValue = "{\"version\":1,\"stage\":\"unknown_stage\",\"updatedAtMs\":1}"
        )
        val result = PrefsIdentityRestoreStorage(prefs).load()
        assertTrue(result is JournalLoadResult.Corrupt)
        assertEquals(
            RecoveryStartupDecision.BLOCK_CORRUPT,
            identityRestoreStartupDecision(result)
        )
        // The corrupt state must never be treated as permission to proceed.
        assertTrue(identityRestoreStartupDecision(result) != RecoveryStartupDecision.PROCEED)
        // Loading/recovery gating performs no write, clear, or wipe.
        assertEquals(0, prefs.writes)
        assertEquals(0, prefs.removes)

        // Only a genuinely absent journal allows normal startup; a valid
        // journal still defers startup to the explicit recovery UI.
        assertEquals(
            RecoveryStartupDecision.PROCEED,
            identityRestoreStartupDecision(JournalLoadResult.Absent())
        )
        assertEquals(
            RecoveryStartupDecision.AWAIT_RECOVERY,
            identityRestoreStartupDecision(
                JournalLoadResult.Valid(
                    IdentityRestoreProgress(IdentityRestoreStage.WIPING, 1L)
                )
            )
        )
    }

    @Test
    fun corruptMetadataJournalOnColdStartupBlocksWithoutClearingJournal() {
        val prefs = FakeJournalPreferences(rawValue = mapOf("unexpected" to "type"))
        val outcome = loadRestoreProgress(PrefsRestoreProgressStorage(prefs))
        assertTrue(outcome is JournalLoadOutcome.Corrupt)
        assertEquals(
            RecoveryStartupDecision.BLOCK_CORRUPT,
            restoreProgressStartupDecision(outcome)
        )
        assertEquals(0, prefs.writes)
        assertEquals(0, prefs.removes)

        // Reloading remains corrupt and does not throw or clear the journal.
        val reloaded = loadRestoreProgress(PrefsRestoreProgressStorage(prefs))
        assertTrue(reloaded is JournalLoadOutcome.Corrupt)
        assertEquals(0, prefs.writes)
        assertEquals(0, prefs.removes)

        assertEquals(
            RecoveryStartupDecision.PROCEED,
            restoreProgressStartupDecision(
                JournalLoadOutcome.Valid(
                    RestoreProgress(
                        RestoreProgressStage.SNAPSHOT_PENDING,
                        legacy = false,
                        updatedAtMs = 1L
                    )
                )
            )
        )
        assertEquals(
            RecoveryStartupDecision.PROCEED,
            restoreProgressStartupDecision(JournalLoadOutcome.Absent())
        )
    }

    // ---------------------------------------------------------------------
    // Final metadata recovery service gate
    // ---------------------------------------------------------------------

    @Test
    fun corruptMetadataJournalBlocksServiceStartupWithoutSideEffectsOrMutation() {
        val corruptMetadata = "{\"version\":1,\"stage\":\"unknown_stage\",\"updatedAtMs\":1}"
        val metadataPrefs = FakeJournalPreferences(rawValue = corruptMetadata)
        val identityPrefs = FakeJournalPreferences(present = false)
        val recorder = StartupSideEffectRecorder()
        val deps = recorder.deps(
            loadIdentity = {
                IdentityRestoreTracker(PrefsIdentityRestoreStorage(identityPrefs))
                    .currentOrCorrupt()
            },
            loadRestore = {
                loadRestoreProgress(PrefsRestoreProgressStorage(metadataPrefs))
            }
        )

        repeat(3) {
            assertEquals(
                MeshServiceStartupOutcome.BLOCKED_CORRUPT_METADATA,
                runMeshServiceStartup(deps)
            )
        }

        assertEquals(3, recorder.stopped)
        assertEquals(3, recorder.corruptMetadataReasons.size)
        assertTrue(recorder.corruptMetadataReasons.all { it.isNotBlank() })
        assertEquals(0, recorder.dbKeyInitializations)
        assertEquals(0, recorder.openNodeCalls)
        assertEquals(0, recorder.gattCalls)
        assertEquals(0, recorder.advertiseCalls)
        assertEquals(0, recorder.scanCalls)
        assertEquals(0, recorder.backgroundLoopCalls)
        assertEquals(0, recorder.restoreMessagesCalls)
        assertEquals(0, recorder.refreshNodesCalls)
        assertEquals(listOf("stop", "stop", "stop"), recorder.events)
        assertEquals(0, identityPrefs.writes)
        assertEquals(0, identityPrefs.removes)
        assertEquals(0, metadataPrefs.writes)
        assertEquals(0, metadataPrefs.removes)
        assertEquals(corruptMetadata, metadataPrefs.rawValue)
        assertTrue(metadataPrefs.present)
    }

    @Test
    fun bothCorruptJournalsBlockStartupAndPreserveBoth() {
        val corruptIdentity = "   "
        val corruptMetadata = 42
        val identityPrefs = FakeJournalPreferences(rawValue = corruptIdentity)
        val metadataPrefs = FakeJournalPreferences(rawValue = corruptMetadata)
        val recorder = StartupSideEffectRecorder()
        val deps = recorder.deps(
            loadIdentity = {
                IdentityRestoreTracker(PrefsIdentityRestoreStorage(identityPrefs))
                    .currentOrCorrupt()
            },
            loadRestore = {
                loadRestoreProgress(PrefsRestoreProgressStorage(metadataPrefs))
            }
        )

        repeat(2) {
            assertEquals(
                MeshServiceStartupOutcome.BLOCKED_CORRUPT_IDENTITY,
                runMeshServiceStartup(deps)
            )
        }

        assertEquals(2, recorder.stopped)
        assertEquals(2, recorder.corruptIdentityReasons.size)
        assertTrue(recorder.corruptIdentityReasons.all { it.isNotBlank() })
        assertEquals(0, recorder.dbKeyInitializations)
        assertEquals(0, recorder.openNodeCalls)
        assertEquals(0, recorder.gattCalls)
        assertEquals(0, recorder.advertiseCalls)
        assertEquals(0, recorder.scanCalls)
        assertEquals(0, recorder.backgroundLoopCalls)
        assertEquals(0, identityPrefs.writes)
        assertEquals(0, identityPrefs.removes)
        assertEquals(0, metadataPrefs.writes)
        assertEquals(0, metadataPrefs.removes)
        assertEquals(corruptIdentity, identityPrefs.rawValue)
        assertEquals(corruptMetadata, metadataPrefs.rawValue)
    }

    @Test
    fun absentMetadataJournalAllowsNormalStartupWhenIdentityAbsent() {
        val identityPrefs = FakeJournalPreferences(present = false)
        val metadataPrefs = FakeJournalPreferences(present = false)
        val recorder = StartupSideEffectRecorder()
        val deps = recorder.deps(
            loadIdentity = {
                IdentityRestoreTracker(PrefsIdentityRestoreStorage(identityPrefs))
                    .currentOrCorrupt()
            },
            loadRestore = {
                loadRestoreProgress(PrefsRestoreProgressStorage(metadataPrefs))
            }
        )

        assertEquals(MeshServiceStartupOutcome.STARTED, runMeshServiceStartup(deps))
        assertEquals(0, recorder.stopped)
        assertEquals(1, recorder.dbKeyInitializations)
        assertEquals(1, recorder.openNodeCalls)
        assertEquals(1, recorder.gattCalls)
        assertEquals(1, recorder.advertiseCalls)
        assertEquals(1, recorder.scanCalls)
        assertEquals(1, recorder.backgroundLoopCalls)
        assertEquals(1, recorder.restoreMessagesCalls)
        assertEquals(1, recorder.refreshNodesCalls)
        assertEquals(
            listOf(
                "dbKey",
                "openNode",
                "gatt",
                "advertise",
                "scan",
                "loops",
                "restore",
                "refresh"
            ),
            recorder.events
        )
        assertTrue(recorder.dbKeys.single().all { it == 0.toByte() })
        assertEquals(0, identityPrefs.writes + identityPrefs.removes)
        assertEquals(0, metadataPrefs.writes + metadataPrefs.removes)
    }

    @Test
    fun validIdentityJournalKeepsAwaitRecoveryBehavior() {
        val identityProgress = IdentityRestoreProgress(
            IdentityRestoreStage.WIPING,
            updatedAtMs = 12L
        )
        val identityRaw = IdentityRestoreCodec.encode(identityProgress)
        val identityPrefs = FakeJournalPreferences(rawValue = identityRaw)
        val metadataPrefs = FakeJournalPreferences(present = false)
        val recorder = StartupSideEffectRecorder()
        val deps = recorder.deps(
            loadIdentity = {
                IdentityRestoreTracker(PrefsIdentityRestoreStorage(identityPrefs))
                    .currentOrCorrupt()
            },
            loadRestore = {
                loadRestoreProgress(PrefsRestoreProgressStorage(metadataPrefs))
            }
        )

        assertEquals(
            MeshServiceStartupOutcome.AWAITING_IDENTITY_RECOVERY,
            runMeshServiceStartup(deps)
        )
        assertEquals(identityProgress, recorder.identityRecoveryProgress)
        assertEquals(0, recorder.stopped)
        assertEquals(0, recorder.dbKeyInitializations)
        assertEquals(0, recorder.openNodeCalls)
        assertEquals(0, recorder.gattCalls)
        assertEquals(0, recorder.advertiseCalls)
        assertEquals(0, recorder.scanCalls)
        assertEquals(0, recorder.backgroundLoopCalls)
        assertEquals(0, identityPrefs.writes + identityPrefs.removes)
        assertEquals(0, metadataPrefs.writes + metadataPrefs.removes)
        assertEquals(identityRaw, identityPrefs.rawValue)

        // Valid identity recovery still takes precedence when metadata is
        // corrupt: no node starts and neither journal is mutated.
        val corruptMetadata = "not-json"
        val corruptMetadataPrefs = FakeJournalPreferences(rawValue = corruptMetadata)
        val secondRecorder = StartupSideEffectRecorder()
        val secondDeps = secondRecorder.deps(
            loadIdentity = {
                IdentityRestoreTracker(PrefsIdentityRestoreStorage(identityPrefs))
                    .currentOrCorrupt()
            },
            loadRestore = {
                loadRestoreProgress(PrefsRestoreProgressStorage(corruptMetadataPrefs))
            }
        )
        assertEquals(
            MeshServiceStartupOutcome.AWAITING_IDENTITY_RECOVERY,
            runMeshServiceStartup(secondDeps)
        )
        assertEquals(0, secondRecorder.stopped)
        assertEquals(0, secondRecorder.dbKeyInitializations)
        assertEquals(0, secondRecorder.openNodeCalls)
        assertEquals(0, secondRecorder.gattCalls)
        assertEquals(0, secondRecorder.advertiseCalls)
        assertEquals(0, secondRecorder.scanCalls)
        assertEquals(0, secondRecorder.backgroundLoopCalls)
        assertEquals(0, corruptMetadataPrefs.writes + corruptMetadataPrefs.removes)
        assertEquals(corruptMetadata, corruptMetadataPrefs.rawValue)
    }

    @Test
    fun validMetadataJournalAllowsStartupForIncompleteRestoreRetry() {
        val validProgress = RestoreProgress(
            RestoreProgressStage.SNAPSHOT_COMMITTED,
            legacy = false,
            updatedAtMs = 5L
        )
        val metadataRaw = RestoreProgressCodec.encode(validProgress)
        val identityPrefs = FakeJournalPreferences(present = false)
        val metadataPrefs = FakeJournalPreferences(rawValue = metadataRaw)
        val recorder = StartupSideEffectRecorder()
        val deps = recorder.deps(
            loadIdentity = {
                IdentityRestoreTracker(PrefsIdentityRestoreStorage(identityPrefs))
                    .currentOrCorrupt()
            },
            loadRestore = {
                loadRestoreProgress(PrefsRestoreProgressStorage(metadataPrefs))
            }
        )

        assertEquals(MeshServiceStartupOutcome.STARTED, runMeshServiceStartup(deps))
        assertEquals(1, recorder.dbKeyInitializations)
        assertEquals(1, recorder.openNodeCalls)
        assertEquals(1, recorder.gattCalls)
        assertEquals(1, recorder.backgroundLoopCalls)
        assertEquals(0, recorder.stopped)
        assertEquals(0, metadataPrefs.writes + metadataPrefs.removes)
        assertEquals(metadataRaw, metadataPrefs.rawValue)
    }

    @Test
    fun serviceStartupDecisionCoversAllJournalStatesAndPrecedence() {
        val absentIdentity = JournalLoadResult.Absent<IdentityRestoreProgress>()
        val validIdentity = JournalLoadResult.Valid(
            IdentityRestoreProgress(IdentityRestoreStage.REBUILDING, 1L)
        )
        val corruptIdentity = JournalLoadResult.Corrupt("bad identity")
        val absentMetadata = JournalLoadOutcome.Absent<RestoreProgress>()
        val validMetadata = JournalLoadOutcome.Valid(
            RestoreProgress(RestoreProgressStage.METADATA_APPLYING, true, 2L)
        )
        val corruptMetadata = JournalLoadOutcome.Corrupt("bad metadata")

        assertEquals(
            MeshServiceStartupDecision.BLOCK_CORRUPT_IDENTITY,
            meshServiceStartupDecision(corruptIdentity, corruptMetadata)
        )
        assertEquals(
            MeshServiceStartupDecision.BLOCK_CORRUPT_IDENTITY,
            meshServiceStartupDecision(corruptIdentity, absentMetadata)
        )
        assertEquals(
            MeshServiceStartupDecision.AWAIT_IDENTITY_RECOVERY,
            meshServiceStartupDecision(validIdentity, corruptMetadata)
        )
        assertEquals(
            MeshServiceStartupDecision.AWAIT_IDENTITY_RECOVERY,
            meshServiceStartupDecision(validIdentity, validMetadata)
        )
        assertEquals(
            MeshServiceStartupDecision.AWAIT_IDENTITY_RECOVERY,
            meshServiceStartupDecision(validIdentity, absentMetadata)
        )
        assertEquals(
            MeshServiceStartupDecision.BLOCK_CORRUPT_METADATA,
            meshServiceStartupDecision(absentIdentity, corruptMetadata)
        )
        assertEquals(
            MeshServiceStartupDecision.PROCEED,
            meshServiceStartupDecision(absentIdentity, absentMetadata)
        )
        assertEquals(
            MeshServiceStartupDecision.PROCEED,
            meshServiceStartupDecision(absentIdentity, validMetadata)
        )
    }

    // ---------------------------------------------------------------------
    // Final blocker pass: atomic replacement failure injection
    // ---------------------------------------------------------------------

    @Test
    fun atomicWriteCreatesNewDestinationAndReplacesExistingWithCompleteContent() {
        val root = Files.createTempDirectory("lattice-atomic-test").toFile()
        try {
            val bytes1 = ByteArray(4096) { 1 }
            val bytes2 = ByteArray(8192) { 2 }

            val firstOps = TestAtomicWriteOps()
            val first = LatticeBackupFiles.writeFileAtomicallyWithOps(
                root,
                "target.bin",
                bytes1,
                firstOps
            )
            assertTrue(first.isFile)
            assertArrayEquals(bytes1, first.readBytes())
            val firstTemp = requireNotNull(firstOps.capturedTemp)
            assertEquals(root.canonicalFile, requireNotNull(firstTemp.parentFile).canonicalFile)
            assertTrue(LatticeBackupFiles.isRestoreTempName(firstTemp.name))
            assertFalse(firstTemp.exists())
            assertTrue(tempFilesIn(root).isEmpty())

            val secondOps = TestAtomicWriteOps()
            LatticeBackupFiles.writeFileAtomicallyWithOps(
                root,
                "target.bin",
                bytes2,
                secondOps
            )
            assertArrayEquals(bytes2, File(root, "target.bin").readBytes())
            assertArrayEquals(bytes2, secondOps.capturedBytesAtReplace)
            val secondTemp = requireNotNull(secondOps.capturedTemp)
            assertEquals(root.canonicalFile, requireNotNull(secondTemp.parentFile).canonicalFile)
            assertFalse(secondTemp.exists())
            assertTrue(tempFilesIn(root).isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun atomicWriteFailedReplacementPreservesOriginalBytesAndCleansTemp() {
        val root = Files.createTempDirectory("lattice-atomic-fail").toFile()
        try {
            val oldBytes = ByteArray(1024) { 3 }
            val newBytes = ByteArray(2048) { 4 }
            val target = File(root, "target.bin").apply { writeBytes(oldBytes) }

            for (failureOps in listOf(
                TestAtomicWriteOps(replaceAction = { _, _ -> false }),
                TestAtomicWriteOps(
                    replaceAction = { _, _ ->
                        throw UnsupportedOperationException("atomic replacement unsupported")
                    }
                )
            )) {
                val result = runCatching {
                    LatticeBackupFiles.writeFileAtomicallyWithOps(
                        root,
                        "target.bin",
                        newBytes,
                        failureOps
                    )
                }
                assertTrue(result.exceptionOrNull() is IllegalStateException)
                assertArrayEquals("original bytes must be preserved", oldBytes, target.readBytes())
                val temp = requireNotNull(failureOps.capturedTemp)
                assertEquals(root.canonicalFile, requireNotNull(temp.parentFile).canonicalFile)
                assertArrayEquals(newBytes, failureOps.capturedBytesAtReplace)
                assertFalse(temp.exists())
                assertTrue(tempFilesIn(root).isEmpty())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun atomicWriteInterruptedWritePreservesOriginalAndCleansTemp() {
        val root = Files.createTempDirectory("lattice-atomic-interrupt").toFile()
        try {
            val oldBytes = ByteArray(512) { 5 }
            val newBytes = ByteArray(1024) { 6 }
            val target = File(root, "target.bin").apply { writeBytes(oldBytes) }
            val interruptedOps = TestAtomicWriteOps(failWriteAfter = 4)

            val existingResult = runCatching {
                LatticeBackupFiles.writeFileAtomicallyWithOps(
                    root,
                    "target.bin",
                    newBytes,
                    interruptedOps
                )
            }
            assertTrue(existingResult.exceptionOrNull() is IOException)
            assertArrayEquals(oldBytes, target.readBytes())
            assertFalse(interruptedOps.replaceCalled)
            val temp = requireNotNull(interruptedOps.capturedTemp)
            assertEquals(root.canonicalFile, requireNotNull(temp.parentFile).canonicalFile)
            assertFalse(temp.exists())
            assertTrue(tempFilesIn(root).isEmpty())

            val newTargetOps = TestAtomicWriteOps(failWriteAfter = 2)
            val newResult = runCatching {
                LatticeBackupFiles.writeFileAtomicallyWithOps(
                    root,
                    "new.bin",
                    newBytes,
                    newTargetOps
                )
            }
            assertTrue(newResult.exceptionOrNull() is IOException)
            assertFalse(File(root, "new.bin").exists())
            assertFalse(newTargetOps.replaceCalled)
            assertTrue(tempFilesIn(root).isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun atomicReplacementStrategyPreservesOriginalWhenUnsupportedAndMatchesHostPlatform() {
        val root = Files.createTempDirectory("lattice-atomic-api").toFile()
        try {
            val oldBytes = ByteArray(300) { 7 }
            val newBytes = ByteArray(600) { 8 }
            for (api in listOf(24, 25, 26)) {
                // New destination: either complete new file or unchanged absence.
                val newTarget = File(root, "new-$api.bin")
                val newTmp = File(root, ".restore-100$api.tmp").apply { writeBytes(newBytes) }
                val created = replaceAtomicallyForApi(newTmp, newTarget, api)
                if (created) {
                    assertArrayEquals(newBytes, newTarget.readBytes())
                    assertFalse(newTmp.exists())
                } else {
                    assertFalse(newTarget.exists())
                    assertTrue(newTmp.exists())
                }
                newTmp.delete()

                // Existing destination: either complete new bytes or untouched
                // old bytes; never partial content and never a deleted target.
                val target = File(root, "existing-$api.bin").apply { writeBytes(oldBytes) }
                val tmp = File(root, ".restore-200$api.tmp").apply { writeBytes(newBytes) }
                val replaced = replaceAtomicallyForApi(tmp, target, api)
                if (replaced) {
                    assertArrayEquals(newBytes, target.readBytes())
                    assertFalse(tmp.exists())
                } else {
                    assertArrayEquals(oldBytes, target.readBytes())
                    assertTrue(tmp.exists())
                    tmp.delete()
                }
                assertTrue(target.exists())
                val current = target.readBytes()
                assertTrue(
                    "target must hold either complete old or complete new bytes",
                    current.contentEquals(oldBytes) || current.contentEquals(newBytes)
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun atomicReplacementStrategyRoutesByApiLevelAndFailsClosedWhenUnsupported() {
        val events = mutableListOf<String>()
        val successPlatform = object : AtomicReplaceOps {
            override fun atomicMove(tmp: File, target: File) {
                events += "atomicMove"
            }

            override fun rename(tmp: File, target: File): Boolean {
                events += "rename"
                return true
            }
        }

        // API 26+ must use atomic move and must not attempt a rename fallback
        // when the atomic move succeeded.
        assertTrue(replaceAtomicallyForApi(File("tmp"), File("target"), 26, successPlatform))
        assertEquals(listOf("atomicMove"), events)
        events.clear()

        // API 24-25 use same-directory rename only.
        for (api in listOf(24, 25)) {
            assertTrue(replaceAtomicallyForApi(File("tmp"), File("target"), api, successPlatform))
            assertEquals(listOf("rename"), events)
            events.clear()
        }

        // API 26 provider reports ATOMIC_MOVE unsupported: try same-directory
        // rename; when rename fails, return false so the caller preserves the
        // original instead of deleting it.
        val unsupportedEvents = mutableListOf<String>()
        val unsupported = object : AtomicReplaceOps {
            override fun atomicMove(tmp: File, target: File) {
                unsupportedEvents += "atomicMove"
                throw java.nio.file.AtomicMoveNotSupportedException(
                    tmp.path,
                    target.path,
                    "simulated unsupported atomic move"
                )
            }

            override fun rename(tmp: File, target: File): Boolean {
                unsupportedEvents += "rename"
                return false
            }
        }
        assertFalse(replaceAtomicallyForApi(File("tmp"), File("target"), 26, unsupported))
        assertEquals(listOf("atomicMove", "rename"), unsupportedEvents)

        val fallbackSuccessEvents = mutableListOf<String>()
        val fallbackSuccess = object : AtomicReplaceOps {
            override fun atomicMove(tmp: File, target: File) {
                fallbackSuccessEvents += "atomicMove"
                throw java.nio.file.AtomicMoveNotSupportedException(
                    tmp.path,
                    target.path,
                    "simulated unsupported atomic move"
                )
            }

            override fun rename(tmp: File, target: File): Boolean {
                fallbackSuccessEvents += "rename"
                return true
            }
        }
        assertTrue(replaceAtomicallyForApi(File("tmp"), File("target"), 26, fallbackSuccess))
        assertEquals(listOf("atomicMove", "rename"), fallbackSuccessEvents)

        // Any other API 26 replacement exception fails closed without a
        // destructive delete or rename fallback.
        val otherFailureEvents = mutableListOf<String>()
        val otherFailure = object : AtomicReplaceOps {
            override fun atomicMove(tmp: File, target: File) {
                otherFailureEvents += "atomicMove"
                throw IOException("simulated I/O failure")
            }

            override fun rename(tmp: File, target: File): Boolean {
                otherFailureEvents += "rename"
                return true
            }
        }
        assertFalse(replaceAtomicallyForApi(File("tmp"), File("target"), 26, otherFailure))
        assertEquals(listOf("atomicMove"), otherFailureEvents)

        // End-to-end with real files: unsupported atomic replacement preserves
        // the original bytes and removes only the same-directory temp file.
        val root = Files.createTempDirectory("lattice-atomic-unsupported").toFile()
        try {
            val oldBytes = ByteArray(300) { 9 }
            val newBytes = ByteArray(600) { 10 }
            val target = File(root, "target.bin").apply { writeBytes(oldBytes) }
            val writeOps = TestAtomicWriteOps(
                replaceAction = { tmp, destination ->
                    replaceAtomicallyForApi(tmp, destination, 26, unsupported)
                }
            )
            val error = runCatching {
                LatticeBackupFiles.writeFileAtomicallyWithOps(
                    root,
                    "target.bin",
                    newBytes,
                    writeOps
                )
            }.exceptionOrNull()
            assertTrue(error is IllegalStateException)
            assertTrue(target.exists())
            assertArrayEquals(oldBytes, target.readBytes())
            val temp = requireNotNull(writeOps.capturedTemp)
            assertEquals(root.canonicalFile, requireNotNull(temp.parentFile).canonicalFile)
            assertFalse(temp.exists())
            assertTrue(tempFilesIn(root).isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------------
    // Test helpers
    // ---------------------------------------------------------------------

    private class SmallRestoreFixture(test: LatticeBackupReliabilityTest) {
        val metadataJson = test.v2MetadataJson(test.ourHex, null, emptyList(), emptyList())
        val envelope = test.encryptMetadata(metadataJson)
    }

    private class FakeRestoreStorage(
        var progress: RestoreProgress? = null
    ) : RestoreProgressStorage {
        var saves = 0
        var clears = 0
        var failSave = false
        var failClear = false

        override fun load(): JournalLoadResult<RestoreProgress> {
            val p = progress
            return if (p != null) JournalLoadResult.Valid(p)
            else JournalLoadResult.Absent()
        }

        override fun save(progress: RestoreProgress): Boolean {
            saves++
            if (failSave) return false
            this.progress = progress
            return true
        }

        override fun clear(): Boolean {
            clears++
            if (failClear) return false
            progress = null
            return true
        }

        // Test helper to get raw progress value
        fun getProgressForTest(): RestoreProgress? = progress
    }

    private class FakeIdentityStorage(
        var progress: IdentityRestoreProgress? = null
    ) : IdentityRestoreStorage {
        var clears = 0
        var failSave = false
        var failClear = false

        override fun load(): JournalLoadResult<IdentityRestoreProgress> {
            val p = progress
            return if (p != null) JournalLoadResult.Valid(p)
            else JournalLoadResult.Absent()
        }

        override fun save(progress: IdentityRestoreProgress): Boolean {
            if (failSave) return false
            this.progress = progress
            return true
        }

        override fun clear(): Boolean {
            clears++
            if (failClear) return false
            progress = null
            return true
        }

        // Test helper to get raw progress value
        fun getProgressForTest(): IdentityRestoreProgress? = progress
    }

    private class SimulatedProcessDeath : Error("simulated process death")

    private class FailPastInputStream(bytes: ByteArray) : InputStream() {
        private val delegate = ByteArrayInputStream(bytes)
        override fun read(): Int {
            val value = delegate.read()
            check(value >= 0) { "read past validated header" }
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            check(delegate.available() > 0) { "read past validated header" }
            return delegate.read(b, off, minOf(len, delegate.available()))
        }
    }

    private fun assertNoRestoreMutation(
        storage: FakeRestoreStorage,
        importCalls: Int,
        applyCalls: Int,
        cleanupCalls: Int,
        purgeCalls: Int
    ) {
        assertEquals(0, storage.saves)
        assertEquals(0, storage.clears)
        assertNull(storage.getProgressForTest())
        assertEquals(0, importCalls)
        assertEquals(0, applyCalls)
        assertEquals(0, cleanupCalls)
        assertEquals(0, purgeCalls)
    }

    private class FakeJournalPreferences(
        var rawValue: Any? = null,
        var present: Boolean = rawValue != null,
        var containsFailure: Throwable? = null,
        var readFailure: Throwable? = null
    ) : JournalPreferences {
        var writes = 0
        var removes = 0

        override fun contains(key: String): Boolean {
            containsFailure?.let { throw it }
            return present
        }

        override fun read(key: String): Any? {
            readFailure?.let { throw it }
            return rawValue
        }

        override fun putString(key: String, value: String): Boolean {
            writes++
            rawValue = value
            present = true
            return true
        }

        override fun remove(key: String): Boolean {
            removes++
            rawValue = null
            present = false
            return true
        }
    }

    private class StartupSideEffectRecorder {
        val events = mutableListOf<String>()
        val dbKeys = mutableListOf<ByteArray>()
        val corruptIdentityReasons = mutableListOf<String>()
        val corruptMetadataReasons = mutableListOf<String>()
        var stopped = 0
        var dbKeyInitializations = 0
        var openNodeCalls = 0
        var gattCalls = 0
        var advertiseCalls = 0
        var scanCalls = 0
        var backgroundLoopCalls = 0
        var restoreMessagesCalls = 0
        var refreshNodesCalls = 0
        var identityRecoveryProgress: IdentityRestoreProgress? = null

        fun deps(
            loadIdentity: () -> JournalLoadResult<IdentityRestoreProgress>,
            loadRestore: () -> JournalLoadOutcome<RestoreProgress>,
            dbKey: ByteArray = byteArrayOf(1, 2, 3, 4)
        ) = MeshServiceStartupDeps(
            loadIdentityJournal = loadIdentity,
            loadRestoreProgressJournal = loadRestore,
            initializeDatabaseKey = {
                dbKeyInitializations++
                events += "dbKey"
                dbKey
            },
            openNode = { key ->
                openNodeCalls++
                events += "openNode"
                dbKeys += key
            },
            onIdentityRecoveryRequired = {
                identityRecoveryProgress = it
                events += "await"
            },
            onCorruptIdentityJournal = { corruptIdentityReasons += it },
            onCorruptRestoreProgressJournal = { corruptMetadataReasons += it },
            stopService = {
                stopped++
                events += "stop"
            },
            setupGattServer = {
                gattCalls++
                events += "gatt"
            },
            startAdvertising = {
                advertiseCalls++
                events += "advertise"
            },
            startScanning = {
                scanCalls++
                events += "scan"
            },
            startBackgroundLoops = {
                backgroundLoopCalls++
                events += "loops"
            },
            restoreMessages = {
                restoreMessagesCalls++
                events += "restore"
            },
            refreshNodes = {
                refreshNodesCalls++
                events += "refresh"
            }
        )
    }

    private class TestAtomicWriteOps(
        var failWriteAfter: Int? = null,
        var replaceAction: (File, File) -> Boolean = { tmp, target ->
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            true
        }
    ) : AtomicFileWriteOps {
        var capturedTemp: File? = null
        var capturedBytesAtReplace: ByteArray? = null
        var replaceCalled = false

        override fun writeAndSync(tmp: File, bytes: ByteArray) {
            capturedTemp = tmp
            val failAfter = failWriteAfter
            if (failAfter != null) {
                FileOutputStream(tmp).use { output ->
                    output.write(bytes, 0, minOf(failAfter, bytes.size))
                    output.flush()
                }
                throw IOException("simulated interrupted write")
            }
            FileOutputStream(tmp).use { output ->
                output.write(bytes)
                output.flush()
                output.fd.sync()
            }
        }

        override fun replace(tmp: File, target: File): Boolean {
            replaceCalled = true
            capturedBytesAtReplace = tmp.readBytes()
            return replaceAction(tmp, target)
        }
    }

    private fun tempFilesIn(dir: File): List<File> =
        dir.listFiles().orEmpty().filter { LatticeBackupFiles.isRestoreTempName(it.name) }

    private fun encryptMetadata(metadataJson: String): ByteArray {
        val snapshot = "LBSNtest-snapshot".toByteArray(Charsets.UTF_8)
        val payload = LatticeBackupPayload.encode(metadataJson, snapshot)
        return LatticeBackupEnvelope.encrypt(payload, passphrase, iterations = 10_000)
    }

    private fun encryptPayload(payload: ByteArray): ByteArray =
        LatticeBackupEnvelope.encrypt(payload, passphrase, iterations = 10_000)

    private fun v2MetadataJson(
        identityHex: String,
        photo: ByteArray?,
        media: List<Pair<String, ByteArray>>,
        avatars: List<Pair<String, ByteArray>>
    ): String {
        val root = JSONObject()
        root.put("format", LatticeBackupJson.FORMAT)
        root.put("version", LatticeBackupJson.VERSION_V2)
        root.put("createdAtMs", 1L)
        root.put("identityEd", identityHex)
        root.put("profile", JSONObject().apply {
            put("displayName", "Alice")
            put("about", "hi")
            put("photoBase64", photo?.let(BackupBase64::encode) ?: "")
            put("revision", 0L)
        })
        root.put("peerProfiles", JSONArray())
        root.put("groups", JSONArray())
        root.put("groupMessages", JSONArray())
        root.put("threadMeta", JSONObject())
        root.put("localDeleted", JSONObject())
        root.put("reactions", JSONObject())
        root.put("media", filesJson(media))
        root.put("peerAvatars", filesJson(avatars))
        return root.toString()
    }

    private fun legacyJson(
        photo: ByteArray?,
        media: List<Pair<String, ByteArray>>
    ): String {
        val root = JSONObject()
        root.put("format", LatticeBackupJson.FORMAT)
        root.put("version", LatticeBackupJson.VERSION_LEGACY)
        root.put("createdAtMs", 1L)
        root.put("profile", JSONObject().apply {
            put("displayName", "Old User")
            put("about", "hi")
            put("photoBase64", photo?.let(BackupBase64::encode) ?: "")
        })
        root.put("groups", JSONArray())
        root.put("groupMessages", JSONArray())
        root.put("threadMeta", JSONObject())
        root.put("reactions", JSONObject())
        root.put("media", filesJson(media))
        root.put("messages", JSONArray())
        return root.toString()
    }

    private fun filesJson(files: List<Pair<String, ByteArray>>): JSONArray {
        val array = JSONArray()
        for ((name, bytes) in files) {
            array.put(JSONObject().apply {
                put("name", name)
                put("data", BackupBase64.encode(bytes))
            })
        }
        return array
    }

    private fun avatarName(): String = "cd".repeat(32) + ".jpg"

    private fun putInt(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value ushr 24).toByte()
        buf[offset + 1] = (value ushr 16).toByte()
        buf[offset + 2] = (value ushr 8).toByte()
        buf[offset + 3] = value.toByte()
    }
}
