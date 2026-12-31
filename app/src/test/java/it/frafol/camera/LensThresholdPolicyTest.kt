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
