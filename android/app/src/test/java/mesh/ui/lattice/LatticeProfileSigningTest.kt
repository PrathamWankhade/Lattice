package mesh.ui.lattice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LatticeProfileSigningTest {
    @Test
    fun canonicalMessageMatchesRustVector() {
        val actual = LatticeProfileSigning.canonicalMessage(
            7L,
            "Alice",
            "on the mesh",
            "jpeg-bytes".toByteArray(Charsets.UTF_8)
        )
        val expectedHex = "6d6573682f70726f66696c652f7631" +
            "0000000000000007" +
            "00000005" + "416c696365" +
            "0000000b" + "6f6e20746865206d657368" +
            "0000000a" + "6a7065672d6279746573"
        assertEquals(expectedHex, actual.joinToString("") { "%02x".format(it.toInt() and 0xFF) })
    }

    @Test
    fun unicodeFieldsUseUtf8ByteLengths() {
        val bytes = LatticeProfileSigning.canonicalMessage(
            1L,
            "Zoë",
            "café",
            ByteArray(0)
        )
        assertEquals(15 + 8 + 4 + 4 + 4 + 5 + 4, bytes.size)
        assertEquals(4, bytes[26].toInt() and 0xFF) // "Zoë" is 4 UTF-8 bytes
        assertEquals(5, bytes[34].toInt() and 0xFF) // "café" is 5 UTF-8 bytes
        assertEquals(0, bytes[43].toInt() and 0xFF) // empty photo
    }

    @Test
    fun contentDigestIsStableAndBindsEveryField() {
        val base = LatticeProfileSigning.profileContentDigest(2L, "Alice", "about", null)
        val same = LatticeProfileSigning.profileContentDigest(2L, "Alice", "about", "")
        val differentRevision = LatticeProfileSigning.profileContentDigest(3L, "Alice", "about", null)
        val differentName = LatticeProfileSigning.profileContentDigest(2L, "Alicf", "about", null)
        val differentAbout = LatticeProfileSigning.profileContentDigest(2L, "Alice", "abouu", null)

        assertTrue(base != null)
        assertEquals(base, same)
        assertTrue(base != differentRevision)
        assertTrue(base != differentName)
        assertTrue(base != differentAbout)
        assertEquals(null, LatticeProfileSigning.profileContentDigest(0L, "Alice", "about", null))
    }
}
