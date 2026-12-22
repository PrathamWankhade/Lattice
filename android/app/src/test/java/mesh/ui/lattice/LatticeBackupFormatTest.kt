package mesh.ui.lattice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LatticeBackupFormatTest {
    private val passphrase = "correct horse battery staple"
    private val plaintext = "{\"hello\":\"world\"}".toByteArray(Charsets.UTF_8) +
        ByteArray(64) { (it * 7).toByte() }

    @Test
    fun base64MatchesRfc4648VectorsAndRejectsMalformedInput() {
        val vectors = listOf(
            "" to "",
            "f" to "Zg==",
            "fo" to "Zm8=",
            "foo" to "Zm9v",
            "foob" to "Zm9vYg==",
            "fooba" to "Zm9vYmE=",
            "foobar" to "Zm9vYmFy"
        )
        for ((raw, encoded) in vectors) {
            val bytes = raw.toByteArray(Charsets.US_ASCII)
            assertEquals(encoded, BackupBase64.encode(bytes))
            assertArrayEquals(bytes, BackupBase64.decode(encoded, 64))
        }
        val allBytes = ByteArray(256) { it.toByte() }
        val roundTrip = BackupBase64.decode(BackupBase64.encode(allBytes), 256)
        assertArrayEquals(allBytes, roundTrip)

        assertNull(BackupBase64.decode("Zg", 64))
        assertNull(BackupBase64.decode("Zg=", 64))
        assertNull(BackupBase64.decode("Z===", 64))
        assertNull(BackupBase64.decode("Zg==Zg==", 64))
        assertNull(BackupBase64.decode("Z g==", 64))
        assertNull(BackupBase64.decode("!!!!", 64))
        assertNull(BackupBase64.decode("Zm9vYmFy", 5))
        assertNull(BackupBase64.decode("Zg==", -1))
    }

    @Test
    fun encryptedEnvelopeRoundTripIsAuthenticatedAndUsesFreshRandomness() {
        val first = LatticeBackupEnvelope.encrypt(plaintext, passphrase, iterations = 10_000)
        val second = LatticeBackupEnvelope.encrypt(plaintext, passphrase, iterations = 10_000)
        assertTrue(LatticeBackupEnvelope.isEncrypted(first))
        assertFalse(first.contentEquals(second))
        assertEquals(LatticeBackupEnvelope.HEADER_SIZE + LatticeBackupEnvelope.TAG_BYTES +
            plaintext.size, first.size)

        val decrypted = LatticeBackupEnvelope.decrypt(first, passphrase)
        assertNotNull(decrypted)
        assertArrayEquals(plaintext, decrypted)

        assertNull(LatticeBackupEnvelope.decrypt(first, "wrong passphrase"))
        assertNull(LatticeBackupEnvelope.decrypt(first, ""))
        assertNull(LatticeBackupEnvelope.decrypt(first, null ?: ""))
    }

    @Test
    fun encryptedEnvelopeRejectsTamperedHeaderCiphertextAndBounds() {
        val envelope = LatticeBackupEnvelope.encrypt(plaintext, passphrase, iterations = 10_000)
        assertTrue(envelope.size > LatticeBackupEnvelope.HEADER_SIZE + 16)

        // Every header byte region is authenticated: magic, version, KDF,
        // cipher, flags, iteration count, salt, nonce, ciphertext length.
        for (index in 0 until LatticeBackupEnvelope.HEADER_SIZE) {
            if (index == 7) continue // reserved byte is checked explicitly below
            val tampered = envelope.copyOf()
            tampered[index] = (tampered[index].toInt() xor 0x01).toByte()
            assertNull("header byte $index must be authenticated",
                LatticeBackupEnvelope.decrypt(tampered, passphrase))
        }
        val badFlags = envelope.copyOf().also { it[7] = 1 }
        assertNull(LatticeBackupEnvelope.decrypt(badFlags, passphrase))

        val badMagic = envelope.copyOf().also { it[3] = '3'.code.toByte() }
        assertNull(LatticeBackupEnvelope.decrypt(badMagic, passphrase))

        // Ciphertext and tag tampering fail authentication.
        for (index in listOf(
            LatticeBackupEnvelope.HEADER_SIZE,
            LatticeBackupEnvelope.HEADER_SIZE + 5,
            envelope.size - 1
        )) {
            val tampered = envelope.copyOf()
            tampered[index] = (tampered[index].toInt() xor 0x80).toByte()
            assertNull(LatticeBackupEnvelope.decrypt(tampered, passphrase))
        }

        // Truncation, appended bytes, short frames and non-envelope input.
        assertNull(LatticeBackupEnvelope.decrypt(envelope.copyOf(envelope.size - 1), passphrase))
        assertNull(LatticeBackupEnvelope.decrypt(envelope + byteArrayOf(0), passphrase))
        assertNull(LatticeBackupEnvelope.decrypt(ByteArray(0), passphrase))
        assertNull(LatticeBackupEnvelope.decrypt(ByteArray(59), passphrase))
        assertNull(LatticeBackupEnvelope.decrypt("not an envelope".toByteArray(), passphrase))
        assertNull(LatticeBackupEnvelope.decrypt(envelope.copyOf(43), passphrase))

        // Out-of-range iteration counts are rejected before key derivation and
        // encryption refuses to produce them.
        assertTrue(runCatching {
            LatticeBackupEnvelope.encrypt(plaintext, passphrase, iterations = 9_999)
        }.isFailure)
        assertTrue(runCatching {
            LatticeBackupEnvelope.encrypt(plaintext, passphrase, iterations = 600_001)
        }.isFailure)
        assertTrue(runCatching {
            LatticeBackupEnvelope.encrypt(plaintext, "", iterations = 10_000)
        }.isFailure)
        assertTrue(runCatching {
            LatticeBackupEnvelope.encrypt(plaintext, "x".repeat(1025), iterations = 10_000)
        }.isFailure)
        assertTrue(runCatching {
            LatticeBackupEnvelope.encrypt(ByteArray(0), passphrase, iterations = 10_000)
        }.isFailure)

        val tooFewIterations = envelope.copyOf().also {
            putInt(it, 8, 9_999)
        }
        assertNull(LatticeBackupEnvelope.decrypt(tooFewIterations, passphrase))
        val tooManyIterations = envelope.copyOf().also {
            putInt(it, 8, 600_001)
        }
        assertNull(LatticeBackupEnvelope.decrypt(tooManyIterations, passphrase))

        // A length field that disagrees with the frame fails before decrypting.
        val wrongLength = envelope.copyOf().also {
            putInt(it, 40, it.size - LatticeBackupEnvelope.HEADER_SIZE + 1)
        }
        assertNull(LatticeBackupEnvelope.decrypt(wrongLength, passphrase))
    }

    @Test
    fun payloadContainerRoundTripsAndRejectsMalformedFraming() {
        val metadata = "{\"format\":\"lattice-backup\",\"version\":2,\"note\":\"caf\u00e9\"}"
        val snapshot = byteArrayOf('L'.code.toByte(), 'B'.code.toByte(), 'S'.code.toByte(), 'N'.code.toByte()) +
            ByteArray(32) { it.toByte() }
        val bytes = LatticeBackupPayload.encode(metadata, snapshot)
        val decoded = LatticeBackupPayload.decode(bytes)
        assertNotNull(decoded)
        assertEquals(metadata, decoded!!.metadataJson)
        assertArrayEquals(snapshot, decoded.snapshotBytes)

        assertNull(LatticeBackupPayload.decode(ByteArray(0)))
        assertNull(LatticeBackupPayload.decode(bytes.copyOf(bytes.size - 1)))
        assertNull(LatticeBackupPayload.decode(bytes + byteArrayOf(0)))
        assertNull(LatticeBackupPayload.decode(bytes.copyOf().also { it[0] = 'X'.code.toByte() }))
        assertNull(LatticeBackupPayload.decode(bytes.copyOf().also { it[4] = 2 }))
        assertNull(LatticeBackupPayload.decode(bytes.copyOf().also { it[5] = 1 }))
        assertNull(LatticeBackupPayload.decode(bytes.copyOf().also { putInt(it, 8, 0) }))
        assertNull(LatticeBackupPayload.decode(bytes.copyOf().also { putInt(it, 8, Int.MAX_VALUE) }))
        assertNull(LatticeBackupPayload.decode(bytes.copyOf().also { putInt(it, 12, 0) }))
        assertNull(LatticeBackupPayload.decode(bytes.copyOf().also { putInt(it, 12, -1) }))

        // Malformed UTF-8 metadata must be rejected rather than replaced.
        val raw = ByteBuffer.allocate(16 + 1 + 4)
            .order(ByteOrder.BIG_ENDIAN)
            .put(LatticeBackupPayload.MAGIC)
            .put(1)
            .put(byteArrayOf(0, 0, 0))
            .putInt(1)
            .putInt(4)
            .put(0xC3.toByte())
            .put("LBSN".toByteArray(Charsets.US_ASCII))
            .array()
        assertNull(LatticeBackupPayload.decode(raw))

        assertTrue(runCatching {
            LatticeBackupPayload.encode("{}", ByteArray(0))
        }.isFailure)
        assertTrue(runCatching {
            LatticeBackupPayload.encode("", snapshot)
        }.isFailure)
        assertTrue(runCatching {
            LatticeBackupPayload.encode("{}", ByteArray(LatticeBackupPayload.MAX_SNAPSHOT_BYTES + 1))
        }.isFailure)
    }

    @Test
    fun encryptedBackupEnvelopeCarriesPayloadEndToEnd() {
        val metadata = "{\"identityEd\":\"00\"}"
        val snapshot = "LBSNfake-snapshot".toByteArray()
        val payload = LatticeBackupPayload.encode(metadata, snapshot)
        val envelope = LatticeBackupEnvelope.encrypt(payload, passphrase, iterations = 10_000)
        val decryptedEnvelope = LatticeBackupEnvelope.decrypt(envelope, passphrase)
        assertNotNull(decryptedEnvelope)
        val decoded = LatticeBackupPayload.decode(decryptedEnvelope!!)
        assertNotNull(decoded)
        assertEquals(metadata, decoded!!.metadataJson)
        assertArrayEquals(snapshot, decoded.snapshotBytes)
    }

    @Test
    fun legacyMessageCodecMatchesNativeFrameAndValidatesFields() {
        val id = "00112233445566778899aabbccddeeff"
        val sender = "22".repeat(32)
        val peer = "33".repeat(32)
        val body = "hello \u2713"
        val bytes = LegacyBackupCodec.encode(
            listOf(
                LegacyBackupCodec.Record(
                    idHex = id,
                    senderHex = sender,
                    peerHex = peer,
                    body = body,
                    outgoing = true,
                    confirmed = false,
                    timestampMs = 1_700_000_000_000L
                )
            )
        )
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(4).also { buffer.get(it) }
        assertArrayEquals(LegacyBackupCodec.MAGIC, magic)
        assertEquals(1, buffer.int)
        val decodedId = ByteArray(16).also { buffer.get(it) }
        assertEquals(id, decodedId.joinToString("") { "%02x".format(it) })
        val decodedSender = ByteArray(32).also { buffer.get(it) }
        val decodedPeer = ByteArray(32).also { buffer.get(it) }
        assertEquals(sender, decodedSender.joinToString("") { "%02x".format(it) })
        assertEquals(peer, decodedPeer.joinToString("") { "%02x".format(it) })
        assertEquals(1, buffer.get().toInt())
        assertEquals(1_700_000_000_000L, buffer.long)
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        assertEquals(bodyBytes.size, buffer.int)
        val decodedBody = ByteArray(bodyBytes.size).also { buffer.get(it) }
        assertArrayEquals(bodyBytes, decodedBody)
        assertFalse(buffer.hasRemaining())

        // Zero messages still encodes a valid header.
        val empty = LegacyBackupCodec.encode(emptyList())
        assertEquals(8, empty.size)
        assertArrayEquals(LegacyBackupCodec.MAGIC, empty.copyOfRange(0, 4))
        assertEquals(0, ByteBuffer.wrap(empty, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int)

        // 500+ records are accepted and deterministic.
        val many = (0 until 600).map { index ->
            LegacyBackupCodec.Record(
                idHex = "%032x".format(index + 1),
                senderHex = if (index % 2 == 0) sender else peer,
                peerHex = if (index % 2 == 0) peer else sender,
                body = "message $index",
                outgoing = index % 2 == 0,
                confirmed = index % 3 == 0,
                timestampMs = 1_700_000_000_000L + index * 1_000L
            )
        }
        val encodedMany = LegacyBackupCodec.encode(many)
        assertArrayEquals(encodedMany, LegacyBackupCodec.encode(many))
        assertEquals(600, ByteBuffer.wrap(encodedMany, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int)

        assertTrue(runCatching {
            LegacyBackupCodec.encode(listOf(
                LegacyBackupCodec.Record("zz" + "00".repeat(15), sender, peer, "x", true, true, 1L)
            ))
        }.isFailure)
        assertTrue(runCatching {
            LegacyBackupCodec.encode(listOf(
                LegacyBackupCodec.Record("00".repeat(16), sender, peer, "x", true, true, 1L)
            ))
        }.isFailure)
        assertTrue(runCatching {
            LegacyBackupCodec.encode(listOf(
                LegacyBackupCodec.Record("11".repeat(16), sender, peer, "x", true, true, -1L)
            ))
        }.isFailure)
        assertTrue(runCatching {
            LegacyBackupCodec.encode(listOf(
                LegacyBackupCodec.Record("11".repeat(16), sender, "00".repeat(32), "x", true, true, 1L)
            ))
        }.isFailure)
        // Outgoing sender may be zero (older builds did not always record it).
        assertEquals(
            1,
            ByteBuffer.wrap(
                LegacyBackupCodec.encode(listOf(
                    LegacyBackupCodec.Record("11".repeat(16), "00".repeat(32), peer, "x", true, false, 5L)
                )),
                4,
                4
            ).order(ByteOrder.LITTLE_ENDIAN).int
        )
        assertTrue(runCatching {
            LegacyBackupCodec.encode(listOf(
                LegacyBackupCodec.Record("11".repeat(16), "00".repeat(32), peer, "x", false, true, 1L)
            ))
        }.isFailure)
    }

    @Test
    fun metadataJsonRoundTripsAllSectionsAndEnforcesStrictParsing() {
        val metadata = LatticeBackupMetadata(
            identityEdHex = "ab".repeat(32),
            createdAtMs = 1_700_000_000_000L,
            profile = BackupProfileData(
                displayName = "Alice",
                about = "On the mesh",
                photo = byteArrayOf(1, 2, 3, 4),
                revision = 7L
            ),
            peerProfiles = listOf(
                BackupPeerRevisionData(
                    senderHex = "cd".repeat(32),
                    revision = 3L,
                    signature = "sig",
                    contentDigest = "digest"
                )
            ),
            groups = listOf(
                BackupGroupData("mesh-broadcast", "Operation Alpha", emptyList(), 1000L),
                BackupGroupData("group-1", "Team", listOf("ef".repeat(32)), 2000L)
            ),
            groupMessages = listOf(
                BackupGroupMessageData(
                    id = "gm1",
                    groupId = "group-1",
                    body = "hello group",
                    isOutgoing = true,
                    confirmed = false,
                    timestampMs = 1234L,
                    senderKey = "ef".repeat(32),
                    senderName = "Bob"
                )
            ),
            threadMeta = mapOf(
                "node:${"cd".repeat(32)}" to
                    BackupThreadMetaData(pinned = true, clearedAtMs = 5L, deletedAtMs = 0L)
            ),
            localDeleted = mapOf("node:abc" to listOf("msg-1", "msg-2")),
            reactions = mapOf("msg-1" to listOf("\uD83D\uDC4D")),
            media = listOf(BackupFileData("media-1.jpg", byteArrayOf(9, 8, 7))),
            peerAvatars = listOf(BackupFileData("cd".repeat(32) + ".jpg", byteArrayOf(6, 5, 4)))
        )
        val json = LatticeBackupJson.encodeMetadata(metadata)
        val decoded = LatticeBackupJson.decodeMetadata(json)
        assertNotNull(decoded)
        decoded!!
        assertEquals(metadata.identityEdHex, decoded.identityEdHex)
        assertEquals(metadata.createdAtMs, decoded.createdAtMs)
        assertEquals("Alice", decoded.profile.displayName)
        assertEquals(7L, decoded.profile.revision)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), decoded.profile.photo)
        assertEquals(1, decoded.peerProfiles.size)
        assertEquals("cd".repeat(32), decoded.peerProfiles[0].senderHex)
        assertEquals(2, decoded.groups.size)
        assertEquals(listOf("ef".repeat(32)), decoded.groups[1].memberKeys)
        assertEquals(1, decoded.groupMessages.size)
        assertEquals("Bob", decoded.groupMessages[0].senderName)
        assertTrue(decoded.threadMeta.values.single().pinned)
        assertEquals(listOf("msg-1", "msg-2"), decoded.localDeleted["node:abc"])
        assertEquals(listOf("\uD83D\uDC4D"), decoded.reactions["msg-1"])
        assertArrayEquals(byteArrayOf(9, 8, 7), decoded.media.single().bytes)
        assertEquals("cd".repeat(32) + ".jpg", decoded.peerAvatars.single().name)

        assertNull(LatticeBackupJson.decodeMetadata(""))
        assertNull(LatticeBackupJson.decodeMetadata("{}"))
        assertNull(LatticeBackupJson.decodeMetadata(json.replace("\"version\":2", "\"version\":3")))
        assertNull(LatticeBackupJson.decodeMetadata(json.replace("\"version\":2", "\"version\":1")))
        assertNull(LatticeBackupJson.decodeMetadata(json.replace("ab".repeat(32), "zz".repeat(32))))
        assertNull(LatticeBackupJson.decodeMetadata(json.replace("ab".repeat(32), "00".repeat(32))))
        assertNull(LatticeBackupJson.decodeMetadata(json.replace("Alice", "Alice\u0000x".repeat(200))))
        assertNull(LatticeBackupJson.decodeMetadata(json.replace("media-1.jpg", "../evil.jpg")))
        assertNull(LatticeBackupJson.decodeMetadata(json.replace("media-1.jpg", "media-1.png")))
        assertNull(LatticeBackupJson.decodeMetadata(json.replace("\"data\":\"CQgH\"", "\"data\":\"not*base64\"")))
        assertNull(LatticeBackupJson.decodeMetadata(json.replace("\"pinned\":true", "\"pinned\":\"yes\"")))
        assertNull(LatticeBackupJson.decodeMetadata(json.replace("\"revision\":3", "\"revision\":0")))

        // Duplicate file names and oversized name/field lists are rejected.
        val duplicate = metadata.copy(
            media = listOf(
                BackupFileData("dup.jpg", byteArrayOf(1)),
                BackupFileData("dup.jpg", byteArrayOf(2))
            )
        )
        assertTrue(runCatching {
            LatticeBackupJson.encodeMetadata(duplicate)
        }.isFailure)
        val traversal = metadata.copy(media = listOf(BackupFileData("a/b.jpg", byteArrayOf(1))))
        assertTrue(runCatching {
            LatticeBackupJson.encodeMetadata(traversal)
        }.isFailure)
        val emptyPhoto = metadata.copy(profile = metadata.profile.copy(photo = ByteArray(0)))
        assertTrue(runCatching {
            LatticeBackupJson.encodeMetadata(emptyPhoto)
        }.isFailure)
        val badAvatarName = metadata.copy(peerAvatars = listOf(BackupFileData("avatar.jpg", byteArrayOf(1))))
        assertTrue(runCatching {
            LatticeBackupJson.encodeMetadata(badAvatarName)
        }.isFailure)
    }

    @Test
    fun legacyJsonBackupParsesValidMessagesAndSkipsMalformedRows() {
        val legacy = """
            {
              "format": "lattice-backup",
              "version": 1,
              "createdAtMs": 1700000000000,
              "profile": {"displayName": "Old User", "about": "hi", "photoBase64": "AQID"},
              "groups": [{"id":"mesh-broadcast","name":"Operation Alpha","members":[],"createdAtMs":100}],
              "groupMessages": [{"id":"g1","groupId":"mesh-broadcast","body":"gm","isOutgoing":false,"confirmed":true,"timestampMs":123}],
              "threadMeta": {"node:aa": {"pinned":true,"clearedAtMs":0,"deletedAtMs":0}},
              "reactions": {"gm1":["ok"]},
              "media": [{"name":"m1.jpg","data":"BAUG"}],
              "messages": [
                {"id":"00112233445566778899aabbccddeeff","sender":"${"22".repeat(32)}","peer":"${"33".repeat(32)}","body":"out","outgoing":true,"confirmed":true,"timestampMs":1000000},
                {"id":"11112233445566778899aabbccddeeff","sender":"${"44".repeat(32)}","peer":"","body":"in","outgoing":false,"confirmed":false,"timestampMs":2000000},
                {"id":"bad","sender":"${"22".repeat(32)}","peer":"${"33".repeat(32)}","body":"skip1","outgoing":true,"confirmed":false,"timestampMs":1},
                {"id":"${"00".repeat(16)}","sender":"${"22".repeat(32)}","peer":"${"33".repeat(32)}","body":"skip2","outgoing":true,"confirmed":false,"timestampMs":1},
                {"id":"22222222222222222222222222222222","sender":"${"22".repeat(32)}","peer":"","body":"skip3","outgoing":true,"confirmed":false,"timestampMs":1},
                {"id":"33333333333333333333333333333333","sender":"","peer":"${"33".repeat(32)}","body":"skip4","outgoing":false,"confirmed":false,"timestampMs":1}
              ]
            }
        """.trimIndent()
        val parsed = LatticeBackupJson.decodeLegacy(legacy)
        assertNotNull(parsed)
        parsed!!
        assertEquals(2, parsed.messages.size)
        assertEquals(4, parsed.skippedMessages)
        assertEquals("Old User", parsed.metadata.profile.displayName)
        assertArrayEquals(byteArrayOf(1, 2, 3), parsed.metadata.profile.photo)
        assertNull(parsed.metadata.identityEdHex)
        assertEquals(1, parsed.metadata.groups.size)
        assertEquals(1, parsed.metadata.groupMessages.size)
        assertTrue(parsed.metadata.threadMeta.values.single().pinned)
        assertEquals(listOf("ok"), parsed.metadata.reactions["gm1"])
        assertArrayEquals(byteArrayOf(4, 5, 6), parsed.metadata.media.single().bytes)
        assertTrue(parsed.metadata.peerProfiles.isEmpty())
        assertTrue(parsed.metadata.peerAvatars.isEmpty())

        val outgoing = parsed.messages[0]
        assertEquals("00112233445566778899aabbccddeeff", outgoing.idHex)
        assertEquals("22".repeat(32), outgoing.senderHex)
        assertEquals("33".repeat(32), outgoing.peerHex)
        assertTrue(outgoing.outgoing && outgoing.confirmed)
        assertEquals("out", outgoing.body)
        assertEquals(1_000_000L, outgoing.timestampMs)
        // Incoming message falls back to sender when peer is missing.
        val incoming = parsed.messages[1]
        assertEquals("44".repeat(32), incoming.senderHex)
        assertEquals("44".repeat(32), incoming.peerHex)
        assertFalse(incoming.outgoing)

        // The message list encodes directly into the native LBL1 frame.
        val frame = LegacyBackupCodec.encode(parsed.messages)
        assertEquals(2, ByteBuffer.wrap(frame, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int)

        assertNull(LatticeBackupJson.decodeLegacy("not json"))
        assertNull(LatticeBackupJson.decodeLegacy(legacy.replace("\"version\": 1", "\"version\": 2")))
        assertNull(LatticeBackupJson.decodeLegacy(legacy.replace("\"format\": \"lattice-backup\"", "\"format\": \"other\"")))
        assertNull(LatticeBackupJson.decodeLegacy(legacy.replace("m1.jpg", "m1.exe")))
        assertNull(LatticeBackupJson.decodeLegacy(
            legacy.replace("\"version\": 1,", "\"version\": 1, \"x\": \"" + "1".repeat(33 * 1024 * 1024) + "\",")
        ))
    }

    @Test
    fun sizeBoundsCoverEnvelopeTagAndPayloadHeader() {
        assertEquals(
            LatticeBackupEnvelope.HEADER_SIZE + LatticeBackupEnvelope.MAX_PAYLOAD_BYTES +
                LatticeBackupEnvelope.TAG_BYTES,
            LatticeBackupEnvelope.MAX_ENVELOPE_BYTES
        )
        val minEnvelope = LatticeBackupEnvelope.HEADER_SIZE + LatticeBackupEnvelope.TAG_BYTES
        assertTrue(LatticeBackupEnvelope.isValidEnvelopeSize(minEnvelope))
        assertTrue(
            LatticeBackupEnvelope.isValidEnvelopeSize(LatticeBackupEnvelope.MAX_ENVELOPE_BYTES)
        )
        assertFalse(LatticeBackupEnvelope.isValidEnvelopeSize(minEnvelope - 1))
        assertFalse(
            LatticeBackupEnvelope.isValidEnvelopeSize(LatticeBackupEnvelope.MAX_ENVELOPE_BYTES + 1)
        )

        assertTrue(LatticeBackupPayload.encodedSizeWithinLimit(1, 1))
        assertFalse(LatticeBackupPayload.encodedSizeWithinLimit(0, 1))
        assertFalse(LatticeBackupPayload.encodedSizeWithinLimit(1, 0))
        assertFalse(
            LatticeBackupPayload.encodedSizeWithinLimit(
                LatticeBackupPayload.MAX_METADATA_JSON_BYTES + 1, 1
            )
        )
        assertFalse(
            LatticeBackupPayload.encodedSizeWithinLimit(
                1, LatticeBackupPayload.MAX_SNAPSHOT_BYTES + 1
            )
        )
        val maxSnapshotWithMaxJson = LatticeBackupEnvelope.MAX_PAYLOAD_BYTES -
            LatticeBackupPayload.HEADER_SIZE - LatticeBackupPayload.MAX_METADATA_JSON_BYTES
        assertTrue(maxSnapshotWithMaxJson <= LatticeBackupPayload.MAX_SNAPSHOT_BYTES)
        assertTrue(
            LatticeBackupPayload.encodedSizeWithinLimit(
                LatticeBackupPayload.MAX_METADATA_JSON_BYTES, maxSnapshotWithMaxJson
            )
        )
        assertFalse(
            LatticeBackupPayload.encodedSizeWithinLimit(
                LatticeBackupPayload.MAX_METADATA_JSON_BYTES, maxSnapshotWithMaxJson + 1
            )
        )
    }

    @Test
    fun oversizedPayloadAndEnvelopeInputsAreRejectedBySize() {
        // A header claiming both maximum metadata and snapshot exceeds the
        // 80 MiB payload cap before any framing/UTF-8 work is attempted.
        val oversizedHeader = ByteBuffer.allocate(LatticeBackupPayload.HEADER_SIZE)
            .order(ByteOrder.BIG_ENDIAN)
            .put(LatticeBackupPayload.MAGIC)
            .put(1)
            .put(byteArrayOf(0, 0, 0))
            .putInt(LatticeBackupPayload.MAX_METADATA_JSON_BYTES)
            .putInt(LatticeBackupPayload.MAX_SNAPSHOT_BYTES)
            .array()
        assertNull(LatticeBackupPayload.decode(oversizedHeader))

        // Real oversized inputs are rejected by the top-level size checks
        // before allocation/copying or key derivation.
        assertNull(
            LatticeBackupPayload.decode(ByteArray(LatticeBackupEnvelope.MAX_PAYLOAD_BYTES + 1))
        )
        assertNull(
            LatticeBackupEnvelope.decrypt(
                ByteArray(LatticeBackupEnvelope.MAX_ENVELOPE_BYTES + 1),
                passphrase
            )
        )

        // Metadata JSON over the 16 MiB cap is refused with a clear error.
        val tooLargeMetadata = "x".repeat(LatticeBackupPayload.MAX_METADATA_JSON_BYTES + 1)
        assertTrue(runCatching {
            LatticeBackupPayload.encode(tooLargeMetadata, byteArrayOf(1))
        }.isFailure)
    }

    @Test
    fun metadataEnforcesCombinedEmbeddedFileBudget() {
        val base = LatticeBackupMetadata(
            identityEdHex = "ab".repeat(32),
            createdAtMs = 1L,
            profile = BackupProfileData("Alice", "hi", null, 0L),
            peerProfiles = emptyList(),
            groups = emptyList(),
            groupMessages = emptyList(),
            threadMeta = emptyMap(),
            localDeleted = emptyMap(),
            reactions = emptyMap(),
            media = listOf(
                BackupFileData("a.jpg", ByteArray(6 * 1024 * 1024) { 1 }),
                BackupFileData("b.jpg", ByteArray(6 * 1024 * 1024) { 2 })
            ),
            peerAvatars = emptyList()
        )
        assertTrue(runCatching { LatticeBackupJson.encodeMetadata(base) }.isFailure)
        // Each file remains under the 8 MiB per-file cap; the aggregate is what fails.
        assertTrue(runCatching {
            LatticeBackupJson.encodeMetadata(
                base.copy(media = listOf(BackupFileData("a.jpg", ByteArray(9 * 1024 * 1024))))
            )
        }.isFailure)
    }

    @Test
    fun peerAvatarRestoreNeverRollsBackNewerAcceptedRevision() {
        fun backup(revision: Long, digest: String = "digest-1") = BackupPeerRevisionData(
            senderHex = "cd".repeat(32),
            revision = revision,
            signature = "sig",
            contentDigest = digest
        )
        val local = LatticePeerProfileRevision(5L, "sig", "digest-1")

        assertTrue(shouldRestorePeerAvatar(backup(6L), local, localAvatarExists = true))
        assertFalse(shouldRestorePeerAvatar(backup(4L), local, localAvatarExists = false))
        assertFalse(shouldRestorePeerAvatar(backup(5L), local, localAvatarExists = true))
        assertTrue(shouldRestorePeerAvatar(backup(5L), local, localAvatarExists = false))
        assertFalse(
            shouldRestorePeerAvatar(
                backup(5L, digest = "digest-2"), local, localAvatarExists = false
            )
        )
        assertFalse(shouldRestorePeerAvatar(null, local, localAvatarExists = false))
        // No local accepted revision: nothing to roll back, restore the file.
        assertTrue(shouldRestorePeerAvatar(null, null, localAvatarExists = false))
        assertTrue(shouldRestorePeerAvatar(backup(1L), null, localAvatarExists = true))
    }

    private fun putInt(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value ushr 24).toByte()
        buf[offset + 1] = (value ushr 16).toByte()
        buf[offset + 2] = (value ushr 8).toByte()
        buf[offset + 3] = value.toByte()
    }
}
