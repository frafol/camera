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

        // Small jitter is heavily damped.
        assertTrue(out[0] > 0.5f)
        assertTrue(out[0] < 0.52f)
        // Medium change moves, but does not jump.
        assertTrue(out[1] in 0.05f..0.13f)
        // Large change: most of the step in 33 ms.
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

        assertTrue(fast in 0.40f..0.60f)
        assertTrue(slow > 0.80f)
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
            areaFraction = 0.001f,
            meanProbability = 0.01f
        )
        assertFalse(CinematicMath.subjectPresent(true, gone))
    }

    @Test
    fun staleMaskFadesGraduallyNeverSnapsSharp() {
        assertEquals(1f, CinematicMath.staleFade(1_000L, 1_220L), 0.001f)
        val mid = CinematicMath.staleFade(1_000L, 1_500L)
        assertTrue(mid in 0.2f..0.8f)
        assertEquals(0f, CinematicMath.staleFade(1_000L, 2_900L), 0.001f)
        assertEquals(0f, CinematicMath.staleFade(0L, 1_000L), 0.001f)
        assertEquals(0f, CinematicMath.staleFade(1_100L, 1_000L), 0.001f)
    }

    @Test
    fun staleDeadlineAdaptsToMaskPeriod() {
        // 125 ms period (8 masks/s): no saw-tooth fade before the
        // successor mask is due.
        assertEquals(
            1f, CinematicMath.staleFade(1_000L, 1_200L, 125f), 0.001f
        )
        val mid = CinematicMath.staleFade(1_000L, 1_500L, 125f)
        assertTrue(mid in 0.2f..0.8f)
        assertEquals(
            0f, CinematicMath.staleFade(1_000L, 2_900L, 125f), 0.001f
        )
    }

    @Test
    fun rateStrengthFollowsTenMaskFloor() {
        assertEquals(0f, CinematicMath.rateStrength(0f), 0.001f)
        assertEquals(0f, CinematicMath.rateStrength(5f), 0.001f)
        assertEquals(0f, CinematicMath.rateStrength(9.9f), 0.001f)
        assertEquals(1f, CinematicMath.rateStrength(10f), 0.001f)
        assertEquals(1f, CinematicMath.rateStrength(15f), 0.001f)
    }

    @Test
    fun rateGatePausesBelowTenAndResumesWithHysteresis() {
        val gate = CinematicMath.RateGate()
        // Startup / brief dip: not paused.
        assertFalse(gate.update(6f, 1_000L))
        assertFalse(gate.update(6f, 2_999L))
        // Sustained below 10 masks/s for 2 s: effect off.
        assertTrue(gate.update(6f, 3_000L))
        // Hovering at the floor does not resume it.
        assertTrue(gate.update(10.5f, 4_000L))
        assertTrue(gate.update(10.5f, 6_000L))
        // Sustained recovery past the resume threshold resumes.
        assertTrue(gate.update(12f, 7_000L))
        assertFalse(gate.update(12f, 8_000L))
        // A healthy rate never pauses.
        assertFalse(gate.update(15f, 20_000L))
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
    fun presenceTrackerHoldsThroughBriefWeakMasks() {
        val tracker = CinematicMath.PresenceTracker()
        val strong = CinematicMath.SubjectStats(0.20f, 0.20f)
        val weak = CinematicMath.SubjectStats(0.001f, 0.010f)
        // One strong mask is not enough unless unmistakable; this one is.
        assertTrue(tracker.update(strong, 0L))
        // Brief dips (partial subject) do not drop the effect.
        assertTrue(tracker.update(weak, 100L))
        assertTrue(tracker.update(weak, 400L))
        assertTrue(tracker.update(strong, 500L))
        // Sustained weakness exits after the hold.
        assertTrue(tracker.update(weak, 600L))
        assertTrue(tracker.update(weak, 2_000L))
        assertFalse(tracker.update(weak, 2_150L))
    }

    @Test
    fun presenceTrackerNeedsTwoOrdinaryStrongMasks() {
        val tracker = CinematicMath.PresenceTracker()
        val strong = CinematicMath.SubjectStats(0.02f, 0.09f)
        assertFalse(tracker.update(strong, 0L))
        assertTrue(tracker.update(strong, 80L))
    }

    @Test
    fun calibrationSolidifiesInteriorWithoutInventingSubject() {
        val mask = floatArrayOf(0f, 0.05f, 0.5f, 0.9f, 1f)
        val out = CinematicMath.calibrateMask(mask)
        assertEquals(0f, out[0], 0.001f)
        assertTrue(out[1] < 0.01f)
        assertEquals(0.5f, out[2], 0.02f)
        assertTrue(out[3] > 0.98f)
        assertEquals(1f, out[4], 0.001f)
    }

    @Test
    fun releaseIsSlowerThanAcquisition() {
        val acquired = CinematicMath.smoothMask(
            floatArrayOf(0.2f), floatArrayOf(0.5f), dtMs = 66L
        )[0]
        val released = CinematicMath.smoothMask(
            floatArrayOf(0.5f), floatArrayOf(0.2f), dtMs = 66L
        )[0]
        assertTrue(acquired - 0.2f > 0.5f - released)
    }

    @Test
    fun translationEstimateFindsGlobalShift() {
        val size = 64
        val prev = FloatArray(size * size)
        val curr = FloatArray(size * size)
        for (y in 20 until 30) for (x in 20 until 30) {
            prev[y * size + x] = 1f
            curr[(y + 2) * size + (x + 3)] = 1f
        }
        val (dx, dy, confidence) =
            CinematicMath.estimateTranslation(prev, curr, size)
        assertEquals(3, dx)
        assertEquals(2, dy)
        assertTrue(confidence > 0.5f)
        val shifted = CinematicMath.shiftMask(prev, size, dx, dy)
        assertEquals(1f, shifted[27 * size + 28], 0.001f)
    }

    @Test
    fun qualityLevelsReduceRealCosts() {
        val full = CinematicMath.Quality.FULL
        val reduced = CinematicMath.Quality.REDUCED
        val minimal = CinematicMath.Quality.MINIMAL

        assertTrue(full.analysisEveryNFrames <= reduced.analysisEveryNFrames)
        assertTrue(reduced.analysisEveryNFrames < minimal.analysisEveryNFrames)
        assertTrue(full.blurPasses > reduced.blurPasses)
        assertTrue(reduced.blurPasses > minimal.blurPasses)
        assertTrue(full.guidedTaps > reduced.guidedTaps)
        assertTrue(reduced.guidedTaps >= minimal.guidedTaps)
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
        // Below the 10 masks/s floor REDUCED drops to MINIMAL: the
        // smaller model input is the real cost that can recover rate.
        assertEquals(
            CinematicMath.Quality.MINIMAL,
            CinematicMath.qualityFor(
                CinematicMath.Quality.REDUCED, 9f,
                PowerManager.THERMAL_STATUS_NONE, 30f
            )
        )
        assertEquals(
            CinematicMath.Quality.MINIMAL,
            CinematicMath.qualityFor(
                CinematicMath.Quality.REDUCED, 4f,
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
        assertTrue(CinematicMath.slowRateSustained(4f, 1_000L, 3_000L))
        // At/above the 10 masks/s floor the effect stays on.
        assertFalse(CinematicMath.slowRateSustained(10f, 1_000L, 9_000L))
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
        assertEquals("MODNet", PersonSegmenter.MODEL_NAME)
        assertEquals(25_888_640L, PersonSegmenter.MODEL_BYTES)
        assertEquals(64, PersonSegmenter.MODEL_SHA256.length)
        assertTrue(PersonSegmenter.MODEL_URL.contains("/resolve/fa2fa546"))
        assertTrue(PersonSegmenter.MODEL_URL.endsWith("onnx/model.onnx"))
        assertEquals(462_352L, PersonSegmenter.FALLBACK_MODEL_BYTES)
        assertEquals(224 to 384, CinematicMath.analysisDimensions(true))
        assertEquals(384 to 224, CinematicMath.analysisDimensions(false))
    }

    @Test
    fun heldMaskStrengthNeverSnaps() {
        assertEquals(1f, CinematicMath.heldStrength(0L), 0.001f)
        assertEquals(1f, CinematicMath.heldStrength(700L), 0.001f)
        assertTrue(CinematicMath.heldStrength(1_250L) in 0.4f..0.6f)
        assertEquals(0f, CinematicMath.heldStrength(1_800L), 0.001f)
        var previous = 1f
        for (age in 0L..1_800L step 50L) {
            val strength = CinematicMath.heldStrength(age)
            assertTrue(previous - strength < 0.06f)
            previous = strength
        }
    }

    @Test
    fun warpAndDilateRectangularMask() {
        val width = 8; val height = 12
        val mask = FloatArray(width * height)
        mask[6 * width + 4] = 1f
        val warped = CinematicMath.warpMask(mask, width, height, 1.5f, -2f)
        assertTrue(warped[4 * width + 5] > 0.4f)
        assertTrue(warped[4 * width + 6] > 0.4f)
        val dilated = CinematicMath.dilateMask(mask, width, height, 2)
        assertEquals(1f, dilated[4 * width + 2], 0.001f)
        assertEquals(0f, dilated[3 * width + 4], 0.001f)
        assertTrue(
            CinematicMath.motionDilationTexels(300f, 100L) >
                CinematicMath.motionDilationTexels(0f, 100L)
        )
    }
}
