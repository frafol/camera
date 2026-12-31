package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoTuningTest {
    @Test
    fun fixedRangeWinsOverBroadRange() {
        val ranges = listOf(15..30, 30..30, 15..60)
        assertEquals(30..30, VideoTuning.chooseAeFpsRange(ranges, 30))
    }

    @Test
    fun broadRangeUsesHighestLowerBound() {
        // No fixed 30: [24,30] keeps cadence far better than [15,30] in changing light.
        val ranges = listOf(15..30, 24..30, 15..15)
        assertEquals(24..30, VideoTuning.chooseAeFpsRange(ranges, 30))
    }

    @Test
    fun unreachableTargetReturnsNull() {
        assertNull(VideoTuning.chooseAeFpsRange(listOf(15..30), 60))
    }

    @Test
    fun aePinNeverCapsBelowTarget() {
        // HAL advertises AE only to 30 but the format can run 60: omit the
        // AE key instead of pinning a 30 FPS ceiling on a 60 FPS session.
        assertNull(VideoTuning.aeRangeForTarget(listOf(15..30, 30..30), 60))
        assertEquals(60..60, VideoTuning.aeRangeForTarget(listOf(15..30, 30..60, 60..60), 60))
        assertEquals(30..60, VideoTuning.aeRangeForTarget(listOf(15..30, 30..60), 60))
        assertEquals(30..30, VideoTuning.aeRangeForTarget(listOf(15..30, 30..30), 30))
    }

    @Test
    fun actualFpsMeasurementSeparates30From60() {
        // 121 frames over 2 s of sensor timestamps = 60 FPS cadence.
        assertEquals(60f, VideoTuning.actualFps(121, 2_000_000_000L), 0.01f)
        assertEquals(30f, VideoTuning.actualFps(61, 2_000_000_000L), 0.01f)
        assertEquals(0f, VideoTuning.actualFps(1, 2_000_000_000L), 0.01f)
        assertEquals(59.94f, VideoTuning.fileFps(5994L, 100_000L), 0.01f)
        assertTrue(VideoTuning.isSustained60(59.94f))
        assertFalse(VideoTuning.isSustained60(30f))
    }

    @Test
    fun defaultBitrateScalesWithResolutionAndFps() {
        assertEquals(45_000_000, VideoTuning.defaultBitrateBps(2160, 30))
        assertEquals(70_000_000, VideoTuning.defaultBitrateBps(2160, 60))
        assertEquals(16_000_000, VideoTuning.defaultBitrateBps(1080, 30))
        assertEquals(9_000_000, VideoTuning.defaultBitrateBps(720, 30))
    }
}
