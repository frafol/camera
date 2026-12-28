package it.frafol.camera

import android.os.PowerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CinematicTest {

    @Test
    fun stablePixelsAreSmoothedMoreThanChangedPixels() {
        val previous = floatArrayOf(0.5f, 0f, 0f)
        val next = floatArrayOf(0.56f, 0.2f, 1f)

        val out = CinematicMath.smoothMask(previous, next, dtMs = 33L)

        // Small jitter: 140 ms time constant.
        assertTrue(out[0] > 0.5f)
        assertTrue(out[0] < 0.52f)
        // Medium change: 55 ms time constant, about 45% of the step.
        assertEquals(0.09f, out[1], 0.01f)
        // Large change: 28 ms time constant, most of the step in 33 ms.
        assertTrue(out[2] > 0.65f)
    }

    @Test
    fun temporalSmoothingUsesElapsedTime() {
        val fast = CinematicMath.smoothMask(
            floatArrayOf(0f), floatArrayOf(1f), dtMs = 16L
        )[0]
        val slow = CinematicMath.smoothMask(
            floatArrayOf(0f), floatArrayOf(1f), dtMs = 66L
        )[0]

        assertTrue(fast in 0.40f..0.47f)
        assertTrue(slow > 0.88f)
        assertTrue(slow > fast)
    }

    @Test
    fun smoothingClampsProbabilitiesAndResetsOnSizeChange() {
        val clamped = CinematicMath.smoothMask(
            floatArrayOf(0.5f, 0.5f),
            floatArrayOf(2f, -1f),
            dtMs = 250L
        )
        assertTrue(clamped[0] <= 1.001f)
        assertTrue(clamped[1] >= -0.001f)

        val reset = CinematicMath.smoothMask(
            FloatArray(10) { 1f },
            FloatArray(20) { 0.25f },
            dtMs = 33L
        )
        assertEquals(20, reset.size)
        assertEquals(0.25f, reset[0], 0.001f)
    }

    @Test
    fun subjectStatsUseRawProbabilities() {
        val emptyRoomNoise = CinematicMath.subjectStats(FloatArray(100) { 0.2f })
        assertEquals(0f, emptyRoomNoise.areaFraction, 0.001f)
        assertEquals(0.2f, emptyRoomNoise.meanProbability, 0.001f)
        assertFalse(CinematicMath.subjectPresent(false, emptyRoomNoise))

        val person = FloatArray(100) { if (it < 10) 1f else 0f }
        val stats = CinematicMath.subjectStats(person)
        assertEquals(0.1f, stats.areaFraction, 0.001f)
        assertEquals(0.1f, stats.meanProbability, 0.001f)
        assertTrue(CinematicMath.subjectPresent(false, stats))
    }

    @Test
    fun subjectPresenceHasHysteresis() {
        val borderline = CinematicMath.SubjectStats(
            areaFraction = 0.005f,
            meanProbability = 0.04f
        )
        assertFalse(CinematicMath.subjectPresent(false, borderline))
        assertTrue(CinematicMath.subjectPresent(true, borderline))

        val gone = CinematicMath.SubjectStats(
            areaFraction = 0.003f,
            meanProbability = 0.04f
        )
        assertFalse(CinematicMath.subjectPresent(true, gone))
    }

    @Test
    fun staleMaskFadesToZeroBy250Ms() {
        assertEquals(1f, CinematicMath.staleFade(1_000L, 1_180L), 0.001f)
        assertEquals(0.5f, CinematicMath.staleFade(1_000L, 1_215L), 0.001f)
        assertEquals(0f, CinematicMath.staleFade(1_000L, 1_250L), 0.001f)
        assertEquals(0f, CinematicMath.staleFade(1_000L, 1_500L), 0.001f)
        assertEquals(0f, CinematicMath.staleFade(0L, 1_000L), 0.001f)
        assertEquals(0f, CinematicMath.staleFade(1_100L, 1_000L), 0.001f)
    }

    @Test
    fun qualityLevelsReduceRealCosts() {
        val full = CinematicMath.Quality.FULL
        val reduced = CinematicMath.Quality.REDUCED
        val minimal = CinematicMath.Quality.MINIMAL

        assertTrue(full.analysisEveryNFrames < reduced.analysisEveryNFrames)
        assertTrue(reduced.analysisEveryNFrames < minimal.analysisEveryNFrames)
        assertTrue(full.blurPasses > reduced.blurPasses)
        assertTrue(reduced.blurPasses > minimal.blurPasses)
        assertTrue(full.guidedTaps > reduced.guidedTaps)
        assertTrue(reduced.guidedTaps > minimal.guidedTaps)
        assertTrue(minimal.blurDivisor > full.blurDivisor)
    }

    @Test
    fun slowMaskAndInferenceDegradeQuality() {
        assertEquals(
            CinematicMath.Quality.REDUCED,
            CinematicMath.qualityFor(
                CinematicMath.Quality.FULL, 9f,
                PowerManager.THERMAL_STATUS_NONE, 30f
            )
        )
        assertEquals(
            CinematicMath.Quality.MINIMAL,
            CinematicMath.qualityFor(
                CinematicMath.Quality.REDUCED, 9f,
                PowerManager.THERMAL_STATUS_NONE, 30f
            )
        )
        assertEquals(
            CinematicMath.Quality.REDUCED,
            CinematicMath.qualityFor(
                CinematicMath.Quality.FULL, 15f,
                PowerManager.THERMAL_STATUS_NONE, 70f
            )
        )
        assertEquals(
            CinematicMath.Quality.MINIMAL,
            CinematicMath.qualityFor(
                CinematicMath.Quality.REDUCED, 15f,
                PowerManager.THERMAL_STATUS_NONE, 101f
            )
        )
    }

    @Test
    fun thermalStateDegradesAndHealthyMaskRecovers() {
        assertEquals(
            CinematicMath.Quality.REDUCED,
            CinematicMath.qualityFor(
                CinematicMath.Quality.FULL, 15f,
                PowerManager.THERMAL_STATUS_MODERATE, 30f
            )
        )
        assertEquals(
            CinematicMath.Quality.MINIMAL,
            CinematicMath.qualityFor(
                CinematicMath.Quality.REDUCED, 15f,
                PowerManager.THERMAL_STATUS_SEVERE, 30f
            )
        )
        // MINIMAL cadence caps measured rate at 10/s: recovery is stepwise.
        assertEquals(
            CinematicMath.Quality.REDUCED,
            CinematicMath.qualityFor(
                CinematicMath.Quality.MINIMAL, 10f,
                PowerManager.THERMAL_STATUS_NONE, 30f
            )
        )
        assertEquals(
            CinematicMath.Quality.FULL,
            CinematicMath.qualityFor(
                CinematicMath.Quality.REDUCED, 15f,
                PowerManager.THERMAL_STATUS_NONE, 30f
            )
        )
    }

    @Test
    fun slowRateMustBeSustainedBeforeDisablingEffect() {
        assertFalse(CinematicMath.slowRateSustained(9f, 1_000L, 2_999L))
        assertTrue(CinematicMath.slowRateSustained(9f, 1_000L, 3_000L))
        assertFalse(CinematicMath.slowRateSustained(10f, 1_000L, 5_000L))
        assertFalse(CinematicMath.slowRateSustained(0f, 1_000L, 5_000L))
        assertFalse(CinematicMath.slowRateSustained(9f, 0L, 5_000L))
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
    fun blurRadiusScalesWithIntensity() {
        assertEquals(0f, CinematicMath.blurRadiusPx(0f, 1920), 0.001f)
        assertEquals(13.824f, CinematicMath.blurRadiusPx(0.45f, 1920), 0.001f)
        assertTrue(
            CinematicMath.blurRadiusPx(1f, 1920) >
                CinematicMath.blurRadiusPx(0.5f, 1920)
        )
    }

    @Test
    fun personModelIsPinned() {
        assertEquals(256, PersonSegmenter.INPUT_SIZE)
        assertEquals(CinematicMath.MASK_SIZE, PersonSegmenter.INPUT_SIZE)
        assertEquals(462_352L, PersonSegmenter.MODEL_BYTES)
        assertEquals(64, PersonSegmenter.MODEL_SHA256.length)
        assertTrue(PersonSegmenter.MODEL_URL.contains("/resolve/be49485c"))
        assertTrue(PersonSegmenter.MODEL_URL.endsWith("onnx/model.onnx"))
    }
}
