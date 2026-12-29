package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CinematicTest {


    @Test
    fun subjectStatsUseRawProbabilities() {
        val emptyRoomNoise = CinematicMath.subjectStats(FloatArray(100) { 0.2f })
        assertEquals(0f, emptyRoomNoise.areaFraction, 0.001f)
        assertEquals(0.2f, emptyRoomNoise.meanProbability, 0.001f)
        assertTrue(CinematicMath.subjectWeak(emptyRoomNoise))

        val person = FloatArray(100) { if (it < 10) 1f else 0f }
        val stats = CinematicMath.subjectStats(person)
        assertEquals(0.1f, stats.areaFraction, 0.001f)
        assertEquals(0.1f, stats.meanProbability, 0.001f)
        assertFalse(CinematicMath.subjectWeak(stats))
    }

    @Test
    fun flipRgbaRowsRectangularPortraitAndLandscape() {
        // Regression: portrait rows are 224*4 bytes while the scratch
        // row is sized for the 384 long side; copying the whole
        // scratch underflowed and no mask was ever produced.
        for ((width, height) in listOf(224 to 384, 384 to 224, 4 to 3)) {
            val src = java.nio.ByteBuffer.allocate(width * height * 4)
            for (y in 0 until height) {
                for (x in 0 until width * 4) {
                    src.put(((y * 31 + x) and 0xFF).toByte())
                }
            }
            val dst = java.nio.ByteBuffer.allocate(width * height * 4)
            val scratch = ByteArray(384 * 4)
            CinematicMath.flipRgbaRows(src, dst, scratch, width, height)
            for (y in 0 until height) {
                for (x in 0 until width * 4) {
                    val expected = (((height - 1 - y) * 31 + x) and 0xFF).toByte()
                    assertEquals(
                        "w=$width h=$height y=$y x=$x",
                        expected, dst.get(y * width * 4 + x)
                    )
                }
            }
        }
    }

    @Test
    fun modelVerificationIsCachedPerFileIdentity() {
        val file = java.io.File.createTempFile("modnet", ".onnx")
        try {
            file.writeBytes(ByteArray(16) { it.toByte() })
            var hashes = 0
            val cache = ModelVerificationCache { hashes++; "abc" }
            assertTrue(cache.verified(file, 16L, "abc"))
            // Per-mask calls must not re-hash the 25.9 MB model.
            repeat(50) { assertTrue(cache.verified(file, 16L, "abc")) }
            assertEquals(1, hashes)
            // Wrong size never verifies and does not hash.
            assertFalse(cache.verified(file, 17L, "abc"))
            assertEquals(1, hashes)
            // A replaced file (new mtime) is re-verified.
            file.setLastModified(file.lastModified() + 10_000L)
            assertTrue(cache.verified(file, 16L, "abc"))
            assertEquals(2, hashes)
        } finally {
            file.delete()
        }
    }

    @Test
    fun calibrationSolidifiesInteriorWithoutInventingSubject() {
        val mask = floatArrayOf(0f, 0.05f, 0.5f, 0.9f, 1f)
        val out = CinematicMath.calibrateMask(mask)
        assertEquals(0f, out[0], 0.001f)
        assertTrue(out[1] < 0.01f)
        assertEquals(0.5f, out[2], 0.02f)
        // Half-strength S-curve: interior solid but the feathered
        // edge band is no longer steepened into flicker.
        assertTrue(out[3] > 0.94f)
        assertEquals(1f, out[4], 0.001f)
    }

    @Test
    fun outputDimensionsFollowDisplayRotation() {
        assertEquals(1080 to 1920, CinematicMath.outputDimensions(0))
        assertEquals(1920 to 1080, CinematicMath.outputDimensions(90))
        assertEquals(1080 to 1920, CinematicMath.outputDimensions(180))
        assertEquals(1920 to 1080, CinematicMath.outputDimensions(270))
        assertEquals(1920 to 1080, CinematicMath.outputDimensions(-90))
        assertEquals(1920 to 1080, CinematicMath.outputDimensions(450))
    }

    @Test
    fun droppedFrameThreshold() {
        assertFalse(CinematicMath.isDroppedFrame(33_333_333L))
        assertTrue(CinematicMath.isDroppedFrame(66_666_666L))
    }

    @Test
    fun personModelIsPinned() {
        assertEquals("MODNet", PersonSegmenter.MODEL_NAME)
        assertEquals(25_888_640L, PersonSegmenter.MODEL_BYTES)
        assertEquals(64, PersonSegmenter.MODEL_SHA256.length)
        assertTrue(PersonSegmenter.MODEL_URL.contains("/resolve/fa2fa546"))
        assertTrue(PersonSegmenter.MODEL_URL.endsWith("onnx/model.onnx"))
        assertEquals(462_352L, PersonSegmenter.FALLBACK_MODEL_BYTES)
        assertEquals(288 to 512, CinematicMath.analysisDimensions(true))
        assertEquals(512 to 288, CinematicMath.analysisDimensions(false))
    }
}
