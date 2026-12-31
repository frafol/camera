package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
