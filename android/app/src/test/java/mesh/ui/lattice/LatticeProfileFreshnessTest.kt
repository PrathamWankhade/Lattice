package mesh.ui.lattice

import mesh.transport.UiMessage
import mesh.ui.bytesToHex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LatticeProfileFreshnessTest {
    private val alice = ByteArray(32) { (it + 1).toByte() }
    private val aliceHex = bytesToHex(alice)

    private fun message(
        displayName: String,
        revision: Long,
        signature: String?,
        timestampMs: Long,
        about: String = "about",
        outgoing: Boolean = false
    ): UiMessage = UiMessage(
        id = "m$timestampMs",
        senderEd = alice,
        body = LatticePayload.encode(
            LatticePayload.Content.Profile(
                displayName = displayName,
                about = about,
                revision = revision,
                signature = signature
            )
        ),
        isOutgoing = outgoing,
        confirmed = true,
        timestampMs = timestampMs
    )

    @Test
    fun unsignedLegacyProfileRoundTripsWithoutNewFields() {
        val encoded = LatticePayload.encode(LatticePayload.Content.Profile("Alice", "about"))
        assertFalse(encoded.contains("\"rev\""))
        assertFalse(encoded.contains("\"sig\""))
        val decoded = LatticePayload.decode(encoded) as LatticePayload.Content.Profile
        assertFalse(decoded.isSigned)
        assertEquals(0L, decoded.revision)
        assertNull(decoded.signature)
        assertNull(LatticePayload.preview(encoded))
        assertNull(LatticePayload.activityPreview(encoded))
    }

    @Test
    fun signedProfileRoundTripsRevisionAndSignature() {
        val content = LatticePayload.Content.Profile(
            displayName = "Alice",
            about = "new about",
            photoBase64 = "cGhvdG8=",
            revision = 3L,
            signature = "c2ln"
        )
        val encoded = LatticePayload.encode(content)
        val decoded = LatticePayload.decode(encoded)
        assertEquals(content, decoded)
        assertTrue((decoded as LatticePayload.Content.Profile).isSigned)
        assertNull(LatticePayload.preview(encoded))
    }

    @Test
    fun signedProfilesRequireMatchingAcceptedDigestAndBlockRollbackAndUnsignedDowngrade() {
        val legacy = message("Alice Legacy", 0L, null, 100L)
        val rev1 = message("Alice", 1L, "sig1", 200L, about = "first")
        val rev2 = message("Alice", 2L, "sig2", 300L, about = "second")
        val unsignedLater = message("Alice Unsigned", 0L, null, 400L)

        val rev2Digest = LatticeProfileSigning.profileContentDigest(2L, "Alice", "second", null)!!
        val acceptedRev2 = LatticePeerProfileRevision(2L, "sig2", rev2Digest)

        val shown = latestPeerProfiles(listOf(legacy, rev1, rev2, unsignedLater)) {
            if (it == aliceHex) acceptedRev2 else null
        }
        assertEquals("Alice", shown[aliceHex]?.displayName)
        assertEquals(2L, shown[aliceHex]?.revision)
        assertEquals("second", shown[aliceHex]?.about)

        // Without a signed revision stored, legacy unsigned profiles still work
        // and signed messages are never displayed without acceptance state.
        val legacyOnly = latestPeerProfiles(listOf(legacy, rev1, rev2)) { null }
        assertEquals("Alice Legacy", legacyOnly[aliceHex]?.displayName)
        assertEquals(0L, legacyOnly[aliceHex]?.revision)

        // Once a signed revision is accepted, the newest unsigned profile is
        // ignored and the accepted revision is the only one shown.
        val blocked = latestPeerProfiles(listOf(legacy, rev2, unsignedLater)) {
            if (it == aliceHex) acceptedRev2 else null
        }
        assertEquals("Alice", blocked[aliceHex]?.displayName)
        assertEquals(2L, blocked[aliceHex]?.revision)
    }

    @Test
    fun tamperedHistoryWithSameRevisionAndSignatureIsRejectedByDigest() {
        val authentic = message("Alice", 2L, "sig2", 300L, about = "second")
        val tampered = message("Mallory", 2L, "sig2", 500L, about = "second")
        val digest = LatticeProfileSigning.profileContentDigest(2L, "Alice", "second", null)!!
        val accepted = LatticePeerProfileRevision(2L, "sig2", digest)

        val shown = latestPeerProfiles(listOf(authentic, tampered)) { accepted }
        assertEquals("Alice", shown[aliceHex]?.displayName)
    }

    @Test
    fun outgoingProfilesNeverOverridePeerProfiles() {
        val incoming = message("Alice", 1L, "sig1", 100L)
        val outgoing = message("Me", 9L, "sig9", 200L, outgoing = true)
        val digest = LatticeProfileSigning.profileContentDigest(1L, "Alice", "about", null)!!
        val shown = latestPeerProfiles(listOf(incoming, outgoing)) {
            LatticePeerProfileRevision(1L, "sig1", digest)
        }
        assertEquals("Alice", shown[aliceHex]?.displayName)
    }
}
