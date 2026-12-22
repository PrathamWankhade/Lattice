package mesh.ui.lattice

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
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
