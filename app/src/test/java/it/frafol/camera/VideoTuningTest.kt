package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun defaultBitrateScalesWithResolutionAndFps() {
        assertEquals(45_000_000, VideoTuning.defaultBitrateBps(2160, 30))
        assertEquals(70_000_000, VideoTuning.defaultBitrateBps(2160, 60))
        assertEquals(16_000_000, VideoTuning.defaultBitrateBps(1080, 30))
        assertEquals(9_000_000, VideoTuning.defaultBitrateBps(720, 30))
    }
}
