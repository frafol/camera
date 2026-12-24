package it.frafol.camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UsbH264StreamerTest {
    @Test
    fun avcLevelCoversSelectedFormat() {
        assertEquals(
            android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel52,
            avcLevelFor(3840, 2160, 60)
        )
        assertEquals(
            android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel42,
            avcLevelFor(1920, 1080, 60)
        )
        assertEquals(
            android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel41,
            avcLevelFor(1280, 720, 30)
        )
    }

    @Test
    fun configPacketCarriesDimensionsFrameRateAndCodecConfig() {
        val packet = usbConfigPacket(1080, 1920, 60, byteArrayOf(0, 0, 0, 1, 0x67))
        assertEquals(1, packet[0].toInt())
        assertEquals(1080, ((packet[1].toInt() and 0xFF) shl 8) or (packet[2].toInt() and 0xFF))
        assertEquals(1920, ((packet[3].toInt() and 0xFF) shl 8) or (packet[4].toInt() and 0xFF))
        assertEquals(60, packet[5].toInt())
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x67), packet.copyOfRange(6, packet.size))
    }

    @Test
    fun framePacketCarriesTypeAndPresentationTime() {
        val packet = usbFramePacket(keyFrame = true, presentationTimeUs = 1_234_567L, data = byteArrayOf(9, 8))
        assertEquals(2, packet[0].toInt())
        var timestamp = 0L
        for (i in 1..8) timestamp = (timestamp shl 8) or (packet[i].toLong() and 0xFF)
        assertEquals(1_234_567L, timestamp)
        assertArrayEquals(byteArrayOf(9, 8), packet.copyOfRange(9, packet.size))
        assertEquals(3, usbFramePacket(false, 0L, ByteArray(0))[0].toInt())
    }

    @Test
    fun webSocketAcceptKeyMatchesRfc6455Example() {
        assertEquals(
            "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=",
            webSocketAcceptKey("dGhlIHNhbXBsZSBub25jZQ==")
        )
    }

    @Test
    fun webSocketFrameHeadersCoverAllLengthForms() {
        val small = webSocketFrame(0x2, ByteArray(125))
        assertEquals(0x82, small[0].toInt() and 0xFF)
        assertEquals(125, small[1].toInt() and 0xFF)

        val medium = webSocketFrame(0x2, ByteArray(126))
        assertEquals(126, medium[1].toInt() and 0xFF)
        assertEquals(126, ((medium[2].toInt() and 0xFF) shl 8) or (medium[3].toInt() and 0xFF))

        val large = webSocketFrame(0x2, ByteArray(70_000))
        assertEquals(127, large[1].toInt() and 0xFF)
        var length = 0L
        for (i in 2..9) length = (length shl 8) or (large[i].toLong() and 0xFF)
        assertEquals(70_000L, length)
    }

    @Test
    fun audioConfigPacketMatchesSharedProtocol() {
        // [19][sample_rate u32 BE][channels u8]
        assertArrayEquals(
            byteArrayOf(19, 0, 0, 0xBB.toByte(), 0x80.toByte(), 1),
            usbAudioConfigPacket(48_000, 1)
        )
    }

    @Test
    fun audioFramePacketMatchesSharedProtocol() {
        // [20][pts_us i64 BE][PCM s16le interleaved]
        val packet = usbAudioFramePacket(1_234_567_890L, byteArrayOf(1, 0, 0xFF.toByte(), 0x7F))
        assertEquals(20, packet[0].toInt())
        var pts = 0L
        for (i in 1..8) pts = (pts shl 8) or (packet[i].toLong() and 0xFF)
        assertEquals(1_234_567_890L, pts)
        assertArrayEquals(byteArrayOf(1, 0, 0xFF.toByte(), 0x7F), packet.copyOfRange(9, packet.size))
    }

    @Test
    fun requestKeyframeParsing() {
        assertEquals(true, parseRequestKeyframe(byteArrayOf(17)))
        assertEquals(false, parseRequestKeyframe(byteArrayOf(17, 0)))
        assertEquals(false, parseRequestKeyframe(byteArrayOf(18)))
        assertEquals(false, parseRequestKeyframe(ByteArray(0)))
    }

    @Test
    fun setBitrateParsing() {
        // [18][bitrate bps u32 BE]
        assertEquals(36_000_000, parseSetBitrate(byteArrayOf(18, 0x02, 0x25, 0x51, 0x00)))
        assertEquals(24_000_000, parseSetBitrate(byteArrayOf(18, 0x01, 0x6E, 0x36, 0x00)))
        // Out-of-range requests are clamped to the encoder limits.
        assertEquals(50_000_000, parseSetBitrate(byteArrayOf(18, 0x7F, 0x7F, 0x7F, 0x7F)))
        assertEquals(1_000_000, parseSetBitrate(byteArrayOf(18, 0, 0, 0, 1)))
        assertNull(parseSetBitrate(byteArrayOf(17, 0, 0, 0, 1)))
        assertNull(parseSetBitrate(byteArrayOf(18, 0, 1)))
        assertNull(parseSetBitrate(ByteArray(0)))
    }

    @Test
    fun setAudioEnabledParsing() {
        assertEquals(true, parseSetAudioEnabled(byteArrayOf(21, 1)))
        assertEquals(false, parseSetAudioEnabled(byteArrayOf(21, 0)))
        assertNull(parseSetAudioEnabled(byteArrayOf(21, 2)))
        assertNull(parseSetAudioEnabled(byteArrayOf(20, 1)))
        assertNull(parseSetAudioEnabled(byteArrayOf(21)))
        assertNull(parseSetAudioEnabled(ByteArray(0)))
    }
}
