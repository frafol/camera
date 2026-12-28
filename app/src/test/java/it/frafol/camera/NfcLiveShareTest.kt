package it.frafol.camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NfcLiveShareTest {
    private fun hex(value: String): ByteArray =
        value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun type4TagServesUriAndReportsReadOnce() {
        var reads = 0
        val tag = NfcType4Tag(
            url = "http://192.168.1.20:8765/?token=abc",
            expiresAtElapsedMs = 10_000L,
            nowElapsedMs = { 1_000L },
            onRead = { reads++ }
        )

        assertArrayEquals(
            hex("9000"),
            tag.process(hex("00A4040007D276000085010100"))
        )
        assertArrayEquals(hex("9000"), tag.process(hex("00A4000C02E103")))
        val cc = tag.process(hex("00B000000F"))
        assertEquals(17, cc.size)
        assertEquals(0x0F, cc[1].toInt())
        assertArrayEquals(hex("9000"), cc.copyOfRange(cc.size - 2, cc.size))

        assertArrayEquals(hex("9000"), tag.process(hex("00A4000C02E104")))
        val nlen = tag.process(hex("00B0000002"))
        val messageLength = ((nlen[0].toInt() and 0xFF) shl 8) or
            (nlen[1].toInt() and 0xFF)
        assertTrue(messageLength > 4)
        assertEquals(0, reads)

        val file = tag.process(
            byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x00, (messageLength + 2).toByte())
        )
        assertEquals(messageLength + 4, file.size)
        assertEquals(0xD1.toByte(), file[2])
        assertEquals(0x55.toByte(), file[5]) // URI record type "U"
        assertEquals(0x03.toByte(), file[6]) // http:// prefix
        assertEquals(
            "192.168.1.20:8765/?token=abc",
            String(file.copyOfRange(7, 2 + messageLength), Charsets.UTF_8)
        )
        assertEquals(1, reads)

        // A second full read does not report success twice for one arm.
        tag.process(byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x00, 0x00))
        assertEquals(1, reads)
    }

    @Test
    fun chunkedReadReportsOnlyAtEnd() {
        var reads = 0
        val tag = NfcType4Tag(
            url = "http://10.0.0.2:8765/?token=xyz",
            expiresAtElapsedMs = 10_000L,
            nowElapsedMs = { 0L },
            onRead = { reads++ }
        )
        tag.process(hex("00A4040007D276000085010100"))
        tag.process(hex("00A4000C02E104"))
        tag.process(hex("00B000000A"))
        assertEquals(0, reads)
        tag.process(hex("00B0000A00"))
        assertEquals(1, reads)
    }

    @Test
    fun expiredTagServesNothing() {
        var now = 9_999L
        val tag = NfcType4Tag(
            url = "http://10.0.0.2:8765/?token=xyz",
            expiresAtElapsedMs = 10_000L,
            nowElapsedMs = { now }
        )
        assertArrayEquals(
            hex("9000"),
            tag.process(hex("00A4040007D276000085010100"))
        )
        now = 10_000L
        assertArrayEquals(
            hex("6A82"),
            tag.process(hex("00A4040007D276000085010100"))
        )
    }

    @Test
    fun unknownAidAndUnselectedReadAreRefused() {
        val tag = NfcType4Tag(
            url = "https://example.com/live",
            expiresAtElapsedMs = 10_000L,
            nowElapsedMs = { 0L }
        )
        assertArrayEquals(hex("6985"), tag.process(hex("00B000000F")))
        assertArrayEquals(
            hex("6A82"),
            tag.process(hex("00A4040007D276000085010200"))
        )
    }
}
