package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LensThresholdPolicyTest {
    private fun sample(
        prev: Float = 2.95f, zoom: Float = 3.0f, iso: Int = 100,
        exposureNs: Long = 8_000_000L, focus: Float = 0.5f
    ) = LensThresholdPolicy.Sample("wide", "tele", prev, zoom, iso, exposureNs, focus)

    @Test
    fun firstZoomRatioWithNewActiveIdIsThreshold() {
        val (threshold, discard) = LensThresholdPolicy.evaluate(sample(), 2.8f)
        assertEquals(3.0f, threshold!!, 0.0001f)
        assertEquals(LensThresholdPolicy.Discard.NONE, discard)
    }

    @Test
    fun chipJumpIsDiscarded() {
        val (threshold, discard) = LensThresholdPolicy.evaluate(
            sample(prev = 0.7f, zoom = 9.7f), 9.7f
        )
        assertNull(threshold)
        assertEquals(LensThresholdPolicy.Discard.JUMP, discard)
    }

    @Test
    fun chipCalibrationStepsAreSmallAndCappedAtPlus15Percent() {
        val steps = LensThresholdPolicy.calibrationSteps(2.8f)
        assertEquals(6, steps.size)
        assertTrue(steps.zipWithNext().all { (a, b) -> b > a })
        assertTrue(steps.first() > 2.8f)
        assertEquals(2.8f * 1.15f, steps.last(), 0.0001f)
        // 2.8 estimate reaches the ~3.0 HAL threshold within the steps.
        assertTrue(steps.any { it >= 3.0f })
        assertTrue(LensThresholdPolicy.calibrationSteps(0f).isEmpty())
        assertTrue(LensThresholdPolicy.calibrationSteps(-1f).isEmpty())
    }

    @Test
    fun fineConfirmationNarrowsCoarseBracket() {
        // Generic bracket shape, not a device value: a coarse activation
        // step overshoots the switch, fine steps re-cross it tightly.
        val steps = LensThresholdPolicy.fineCalibrationSteps(9.94f, 10.185f)
        assertTrue(steps.isNotEmpty())
        assertTrue(steps.zipWithNext().all { (a, b) -> b > a })
        assertTrue(steps.zipWithNext().all { (a, b) -> b / a <= 1.0051f })
        assertEquals(10.185f, steps.last(), 0.0001f)
        assertTrue(LensThresholdPolicy.needsFineConfirmation(9.94f, 10.185f))
        assertTrue(!LensThresholdPolicy.needsFineConfirmation(9.99f, 10.04f))
        assertTrue(LensThresholdPolicy.fineCalibrationSteps(10f, 10f).isEmpty())
    }

    @Test
    fun resetZoomClearsHysteresisWithoutReachingPreviousLens() {
        val reset = LensThresholdPolicy.calibrationResetZoom(
            requestedZoom = 9.7f,
            previousInactiveZoom = 9.94f,
            activationZoom = 10.185f,
            previousLensFactor = 3.0f
        )
        assertTrue(reset < 9.94f)
        assertTrue(reset < 10.185f / 1.05f)
        assertTrue(reset > 3.0f * 1.03f)
        // A previous lens close below bounds the reset from underneath.
        val bounded = LensThresholdPolicy.calibrationResetZoom(
            requestedZoom = 2.8f,
            previousInactiveZoom = 2.94f,
            activationZoom = 3.01f,
            previousLensFactor = 2.7f
        )
        assertTrue(bounded >= 2.7f * 1.03f)
        assertTrue(bounded < 3.01f)
    }

    @Test
    fun dwellWaitsForFreshResultsAndReturnedZoom() {
        fun obs(seq: Long, zoom: Float, active: String = "tele3", run: Int = 1) =
            LensThresholdPolicy.Observation(active, zoom, 100, 8_000_000L, 0.5f, seq, run)
        // Wall-clock alone is not enough while results lag the request.
        assertTrue(!LensThresholdPolicy.dwellSatisfied(10, obs(12, 10.18f), 400, 10.18f))
        assertTrue(!LensThresholdPolicy.dwellSatisfied(10, obs(20, 9.7f), 400, 10.18f))
        assertTrue(LensThresholdPolicy.dwellSatisfied(10, obs(20, 10.18f), 400, 10.18f))
        // A HAL that never reports a matching returned zoom cannot stall forever.
        assertTrue(LensThresholdPolicy.dwellSatisfied(10, obs(11, 9.7f), 1_000, 10.18f))
        assertTrue(!LensThresholdPolicy.dwellSatisfied(10, null, 400, 10.18f))
        // Activation needs a stable run, not a single flapping result.
        assertTrue(!LensThresholdPolicy.activationConfirmed(obs(20, 10f, "tele10", 1), "tele10"))
        assertTrue(LensThresholdPolicy.activationConfirmed(obs(22, 10f, "tele10", 3), "tele10"))
    }

    @Test
    fun filteredActivationSamplesRetryButImplausibleOnesDoNot() {
        assertTrue(LensThresholdPolicy.shouldRetryAfterDiscard(LensThresholdPolicy.Discard.JUMP))
        assertTrue(LensThresholdPolicy.shouldRetryAfterDiscard(LensThresholdPolicy.Discard.LOW_LIGHT))
        assertTrue(LensThresholdPolicy.shouldRetryAfterDiscard(LensThresholdPolicy.Discard.CLOSE_FOCUS))
        assertTrue(
            LensThresholdPolicy.shouldRetryAfterDiscard(
                LensThresholdPolicy.Discard.UNKNOWN_CONDITIONS
            )
        )
        assertTrue(!LensThresholdPolicy.shouldRetryAfterDiscard(LensThresholdPolicy.Discard.IMPLAUSIBLE))
        assertTrue(!LensThresholdPolicy.shouldRetryAfterDiscard(null))
    }

    @Test
    fun lowLightAndCloseFocusAreDiscarded() {
        assertEquals(
            LensThresholdPolicy.Discard.LOW_LIGHT,
            LensThresholdPolicy.evaluate(sample(iso = 1600), 2.8f).second
        )
        assertEquals(
            LensThresholdPolicy.Discard.LOW_LIGHT,
            LensThresholdPolicy.evaluate(sample(exposureNs = 66_000_000L), 2.8f).second
        )
        assertEquals(
            LensThresholdPolicy.Discard.CLOSE_FOCUS,
            LensThresholdPolicy.evaluate(sample(focus = 5f), 2.8f).second
        )
        assertEquals(
            LensThresholdPolicy.Discard.UNKNOWN_CONDITIONS,
            LensThresholdPolicy.evaluate(sample(iso = 0), 2.8f).second
        )
    }
}
