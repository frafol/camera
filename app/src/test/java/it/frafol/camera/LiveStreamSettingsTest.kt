package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class LiveStreamSettingsTest {
    @Test
    fun streamBufferDimensionsFollowEffectiveCameraOrientation() {
        assertEquals(1080 to 1920, streamBufferDimensions(1080, 1920, 0))
        assertEquals(1080 to 1920, streamBufferDimensions(1920, 1080, 90))
        assertEquals(1920 to 1080, streamBufferDimensions(1920, 1080, 0))
        assertEquals(1080 to 1920, streamBufferDimensions(1920, 1080, 270))
    }

    @Test
    fun surfaceTextureRotationIsCorrectedWhenHandsetTurnsToLandscape() {
        assertEquals(0, cameraTextureRotationDegrees(90, 0, surfaceTextureIncludesSensorRotation = true))
        assertEquals(270, cameraTextureRotationDegrees(90, 90, surfaceTextureIncludesSensorRotation = true))
        assertEquals(90, cameraTextureRotationDegrees(90, 0, surfaceTextureIncludesSensorRotation = false))
        assertEquals(0, cameraTextureRotationDegrees(90, 90, surfaceTextureIncludesSensorRotation = false))
    }

    @Test
    fun unsupportedResolutionAndFrameRateFallBackToDeviceCapabilities() {
        val normalized = LiveStreamSettings.supported(
            LiveStreamSettings(resolution = LiveStreamResolution.UHD_4K, fps = 60),
            setOf(LiveStreamResolution.HD_720),
            supports60fps = false
        )

        assertEquals(LiveStreamResolution.HD_720, normalized.resolution)
        assertEquals(30, normalized.fps)
    }

    @Test(expected = IllegalArgumentException::class)
    fun settingsRejectUnsupportedFrameRates() {
        LiveStreamSettings(fps = 61)
    }
}
