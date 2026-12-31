package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraCapabilityPolicyTest {
    @Test
    fun nominalHalThresholdsMatchDetectedLensLabels() {
        assertEquals(0.6f, CameraCapabilityPolicy.inferredHalZoomFactor(0.7f, 0.6f), 0.0001f)
        assertEquals(3f, CameraCapabilityPolicy.inferredHalZoomFactor(2.8f, 0.6f), 0.0001f)
        assertEquals(10f, CameraCapabilityPolicy.inferredHalZoomFactor(9.7f, 0.6f), 0.0001f)
        // A genuinely non-nominal optical factor is not rounded away.
        assertEquals(3.2f, CameraCapabilityPolicy.inferredHalZoomFactor(3.2f, 0.6f), 0.0001f)
    }

    @Test
    fun displayLensFactorsReachHalThresholdsExactlyAndContinuously() {
        val anchors = listOf(
            CameraCapabilityPolicy.ZoomAnchor(0.6f, 0.7f),
            CameraCapabilityPolicy.ZoomAnchor(1f, 1f),
            CameraCapabilityPolicy.ZoomAnchor(3f, 2.8f),
            CameraCapabilityPolicy.ZoomAnchor(10f, 9.7f)
        )
        assertTrue(CameraCapabilityPolicy.anchorsDiffer(anchors))
        assertEquals(0.6f, CameraCapabilityPolicy.displayToHal(0.7f, anchors), 0.0001f)
        assertEquals(3f, CameraCapabilityPolicy.displayToHal(2.8f, anchors), 0.0001f)
        assertEquals(10f, CameraCapabilityPolicy.displayToHal(9.7f, anchors), 0.0001f)
        assertEquals(2.8f, CameraCapabilityPolicy.halToDisplay(3f, anchors), 0.0001f)
        assertEquals(9.7f, CameraCapabilityPolicy.halToDisplay(10f, anchors), 0.0001f)

        var previous = 0f
        var display = 0.6f
        while (display <= 12f) {
            val hal = CameraCapabilityPolicy.displayToHal(display, anchors)
            assertTrue("mapping must be monotonic at $display", hal > previous)
            previous = hal
            display *= 1.01f
        }
    }

    @Test
    fun video60DoesNotDependOnlyOnAeRange() {
        assertTrue(
            CameraCapabilityPolicy.supportsVideoFps(
                CameraCapabilityPolicy.VideoEvidence(aeMaxFps = 30, camcorderProfileMaxFps = 60),
                60
            )
        )
        assertTrue(
            CameraCapabilityPolicy.supportsVideoFps(
                CameraCapabilityPolicy.VideoEvidence(
                    aeMaxFps = 30,
                    recorderMinFrameDurationNs = 16_666_667L,
                    previewMinFrameDurationNs = 16_666_667L
                ),
                60
            )
        )
        assertFalse(
            CameraCapabilityPolicy.supportsVideoFps(
                CameraCapabilityPolicy.VideoEvidence(
                    aeMaxFps = 30,
                    recorderMinFrameDurationNs = 16_666_667L,
                    previewMinFrameDurationNs = 33_333_333L
                ),
                60
            )
        )
        assertFalse(
            CameraCapabilityPolicy.supportsVideoFps(
                CameraCapabilityPolicy.VideoEvidence(
                    aeMaxFps = 60,
                    encoderSupportsFormat = false
                ),
                60
            )
        )
    }
}
