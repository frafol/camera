package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.abs

class SlowMotionColorTest {
    private fun argb(r: Int, g: Int, b: Int) =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    /** BT.709 limited YUV back to RGB, for synthetic round-trip checks. */
    private fun rgb(y: Int, u: Int, v: Int): Triple<Int, Int, Int> {
        val yy = (y - 16) * 255.0 / 219.0
        val uu = (u - 128) * 255.0 / 224.0
        val vv = (v - 128) * 255.0 / 224.0
        fun clamp(value: Double) = value.toInt().coerceIn(0, 255)
        return Triple(
            clamp(yy + 1.5748 * vv),
            clamp(yy - 0.1873 * uu - 0.4681 * vv),
            clamp(yy + 1.8556 * uu)
        )
    }

    private fun assertColourNear(expected: Triple<Int, Int, Int>, actual: Triple<Int, Int, Int>) {
        assertTrue(abs(expected.first - actual.first) <= 12)
        assertTrue(abs(expected.second - actual.second) <= 12)
        assertTrue(abs(expected.third - actual.third) <= 12)
    }

    @Test
    fun paddedSemiPlanarPlanesWriteEveryRow() {
        // 8x8 red frame into padded Y and one shared semi-planar chroma
        // buffer (U at offset 0, V at offset 1, pixelStride 2), the layout
        // that produced flat green when rows overwrote the plane start.
        val w = 8
        val h = 8
        val pixels = IntArray(w * h) { argb(200, 40, 30) }
        val yBuffer = ByteBuffer.allocate(16 * h)
        val chroma = ByteBuffer.allocate(16 * (h / 2))
        val planes = listOf(
            SlowMotionColor.Plane(yBuffer, rowStride = 16, pixelStride = 1),
            SlowMotionColor.Plane(chroma, rowStride = 16, pixelStride = 2, offset = 0),
            SlowMotionColor.Plane(chroma, rowStride = 16, pixelStride = 2, offset = 1)
        )
        assertTrue(SlowMotionColor.writePlanes(pixels, w, h, planes))
        for (row in 0 until h) {
            assertTrue(yBuffer.get(row * 16 + w - 1).toInt() and 0xFF > 16)
        }
        for (row in 0 until h / 2) {
            val u = chroma.get(row * 16 + (w / 2 - 1) * 2).toInt() and 0xFF
            val v = chroma.get(row * 16 + (w / 2 - 1) * 2 + 1).toInt() and 0xFF
            assertTrue("chroma row $row must be written, not zero", u > 0 && v > 0)
            val y = yBuffer.get(row * 2 * 16).toInt() and 0xFF
            assertColourNear(Triple(200, 40, 30), rgb(y, u, v))
        }
    }

    @Test
    fun cropOffsetPlanesWriteInsideCropOnly() {
        val w = 4
        val h = 4
        val pixels = IntArray(w * h) { argb(30, 60, 210) }
        val yBuffer = ByteBuffer.allocate(8 * 8)
        val uBuffer = ByteBuffer.allocate(4 * 4)
        val vBuffer = ByteBuffer.allocate(4 * 4)
        val planes = listOf(
            SlowMotionColor.Plane(yBuffer, 8, 1, offset = 2 * 8 + 2),
            SlowMotionColor.Plane(uBuffer, 4, 1, offset = 1 * 4 + 1),
            SlowMotionColor.Plane(vBuffer, 4, 1, offset = 1 * 4 + 1)
        )
        assertTrue(SlowMotionColor.writePlanes(pixels, w, h, planes))
        assertEquals(0, yBuffer.get(0).toInt())
        val y = yBuffer.get(2 * 8 + 2).toInt() and 0xFF
        val u = uBuffer.get(1 * 4 + 1).toInt() and 0xFF
        val v = vBuffer.get(1 * 4 + 1).toInt() and 0xFF
        assertColourNear(Triple(30, 60, 210), rgb(y, u, v))
    }

    @Test
    fun i420RoundTripsSyntheticColours() {
        for (colour in listOf(
            Triple(200, 40, 30), Triple(30, 60, 210),
            Triple(128, 128, 128), Triple(240, 220, 180)
        )) {
            val pixels = IntArray(16) { argb(colour.first, colour.second, colour.third) }
            val out = ByteBuffer.allocate(16 + 8)
            assertTrue(SlowMotionColor.writeI420(pixels, 4, 4, out))
            val y = out.get(0).toInt() and 0xFF
            val u = out.get(16).toInt() and 0xFF
            val v = out.get(20).toInt() and 0xFF
            assertColourNear(colour, rgb(y, u, v))
        }
    }

    @Test
    fun undersizedPlaneIsRejectedInsteadOfPartiallyWritten() {
        val pixels = IntArray(64) { argb(200, 40, 30) }
        val planes = listOf(
            SlowMotionColor.Plane(ByteBuffer.allocate(8), 8, 1),
            SlowMotionColor.Plane(ByteBuffer.allocate(64), 8, 1),
            SlowMotionColor.Plane(ByteBuffer.allocate(64), 8, 1)
        )
        assertFalse(SlowMotionColor.writePlanes(pixels, 8, 8, planes))
    }

    @Test
    fun zeroChromaGreenIsDetectedButRealGreenSceneIsNot() {
        val room = SlowMotionColor.MeanRgb(150.0, 120.0, 95.0)
        val flatGreen = SlowMotionColor.MeanRgb(35.0, 150.0, 35.0)
        val realGreen = SlowMotionColor.MeanRgb(45.0, 140.0, 55.0)
        assertTrue(SlowMotionColor.looksLikeZeroChromaGreen(flatGreen, room))
        assertFalse(SlowMotionColor.looksLikeZeroChromaGreen(realGreen, realGreen))
        assertFalse(SlowMotionColor.looksLikeZeroChromaGreen(room, room))
    }
}
