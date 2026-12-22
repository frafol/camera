package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class LiveStreamSettingsTest {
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
