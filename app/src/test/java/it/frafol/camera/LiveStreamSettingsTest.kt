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

    @Test
    fun recommendedBitrateScalesWithResolutionAndFrameRate() {
        val hd30 = recommendedBitrateBps(LiveStreamResolution.HD_720, 30)
        val fhd30 = recommendedBitrateBps(LiveStreamResolution.FHD_1080, 30)
        val fhd60 = recommendedBitrateBps(LiveStreamResolution.FHD_1080, 60)
        val uhd30 = recommendedBitrateBps(LiveStreamResolution.UHD_4K, 30)
        val uhd60 = recommendedBitrateBps(LiveStreamResolution.UHD_4K, 60)
        assertEquals(true, hd30 < fhd30 && fhd30 < fhd60 && fhd60 < uhd30 && uhd30 < uhd60)
        // 4K must not be capped at the old fixed 12 Mbps ceiling.
        assertEquals(true, bitrateOptionsBps(LiveStreamResolution.UHD_4K, 60).max() > 12_000_000)
    }

    @Test
    fun bitrateFromSmallerFormatSnapsToRecommendedForBiggerFormat() {
        val normalized = LiveStreamSettings.supported(
            LiveStreamSettings(
                resolution = LiveStreamResolution.UHD_4K,
                fps = 60,
                bitrateBps = 8_000_000
            ),
            setOf(LiveStreamResolution.UHD_4K),
            supports60fps = true
        )
        assertEquals(
            recommendedBitrateBps(LiveStreamResolution.UHD_4K, 60),
            normalized.bitrateBps
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun settingsRejectUnsupportedFrameRates() {
        LiveStreamSettings(fps = 61)
    }

    @Test
    fun companionEncoderRestartsOnRotationInBothTransports() {
        // Portrait -> landscape and back must restart in Wi-Fi exactly as
        // over USB (ADB): both serve the desktop from the same encoder.
        for (mode in LiveConnectionMode.entries) {
            assertEquals(true, companionEncoderNeedsRestart(mode, 1080, 1920, 1920, 1080))
            assertEquals(true, companionEncoderNeedsRestart(mode, 1920, 1080, 1080, 1920))
            assertEquals(false, companionEncoderNeedsRestart(mode, 1080, 1920, 1080, 1920))
        }
    }

    @Test
    fun legacyUsbOrdinalMigratesToUsbAdb() {
        assertEquals(LiveConnectionMode.WIFI, liveConnectionModeFromOrdinal(0))
        assertEquals(LiveConnectionMode.USB_ADB, liveConnectionModeFromOrdinal(1))
        // Ordinal 2 was the removed legacy USB mode: migrate, don't fall back to Wi-Fi.
        assertEquals(LiveConnectionMode.USB_ADB, liveConnectionModeFromOrdinal(2))
        assertEquals(LiveConnectionMode.WIFI, liveConnectionModeFromOrdinal(99))
    }
}
