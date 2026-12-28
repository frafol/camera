package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SlowMotionTest {
    @Test
    fun retime120Is4xAnd240Is8x() {
        // 1 s captured becomes 4 s at 120 fps, 8 s at 240 fps, played at 30.
        assertEquals(4_000_000L, SlowMotionMath.retimeUs(1_000_000L, 0L, 120))
        assertEquals(8_000_000L, SlowMotionMath.retimeUs(1_000_000L, 0L, 240))
        assertEquals(4_000_000L, SlowMotionMath.outputDurationUs(1.0, 120))
        assertEquals(8_000_000L, SlowMotionMath.outputDurationUs(1.0, 240))
        // First PTS is the origin.
        assertEquals(0L, SlowMotionMath.retimeUs(5_000_000L, 5_000_000L, 120))
    }

    @Test
    fun frameCounts() {
        assertEquals(1200L, SlowMotionMath.expectedFrames(10.0, 120))
        assertEquals(2400L, SlowMotionMath.expectedFrames(10.0, 240))
        // Interpolated output frame count: input * factor.
        assertEquals(600L * 2, SlowMotionMath.expectedFrames(10.0, 60) * 2)
        assertEquals(600L * 4, SlowMotionMath.expectedFrames(10.0, 60) * 4)
    }

    @Test
    fun droppedFramesMeasuredFromTimestamps() {
        val interval = 1_000_000_000L / 120
        val perfect = (0 until 121).map { it * interval }
        assertEquals(0.0, SlowMotionMath.droppedPercent(perfect, 120), 0.01)
        // Every second frame missing: about 50% dropped.
        val half = (0 until 61).map { it * interval * 2 }
        assertTrue(SlowMotionMath.droppedPercent(half, 120) > 49.0)
        assertEquals(0.0, SlowMotionMath.droppedPercent(emptyList(), 120), 0.0)
    }

    @Test
    fun interpolationPlanPrefers60() {
        assertEquals(60 to 2, SlowMotionMath.interpolationPlan(120, true, true))
        assertEquals(60 to 4, SlowMotionMath.interpolationPlan(240, true, true))
        assertEquals(30 to 4, SlowMotionMath.interpolationPlan(120, false, true))
        assertNull(SlowMotionMath.interpolationPlan(240, false, true))
        assertNull(SlowMotionMath.interpolationPlan(120, false, false))
    }

    @Test
    fun planUsesActualSessionFps() {
        assertEquals(60 to 2, SlowMotionMath.planForActualFps(120, 60))
        assertEquals(60 to 4, SlowMotionMath.planForActualFps(240, 60))
        // A 60 fps request that landed on a 30 fps session: factor follows
        // the real capture, up to 8x for 240.
        assertEquals(30 to 4, SlowMotionMath.planForActualFps(120, 30))
        assertEquals(30 to 8, SlowMotionMath.planForActualFps(240, 30))
        assertNull(SlowMotionMath.planForActualFps(120, 50))
        assertNull(SlowMotionMath.planForActualFps(120, 0))
    }

    @Test
    fun intermediateTimes() {
        assertEquals(listOf(0.5f), SlowMotionMath.intermediateTimes(2))
        assertEquals(listOf(0.25f, 0.5f, 0.75f), SlowMotionMath.intermediateTimes(4))
        assertEquals(7, SlowMotionMath.intermediateTimes(8).size)
    }

    @Test
    fun sceneCutBlendsInsteadOfInventing() {
        val black = IntArray(1000) { 0xFF000000.toInt() }
        val white = IntArray(1000) { 0xFFFFFFFF.toInt() }
        assertTrue(SlowMotionMath.shouldBlendInsteadOfInvent(
            SlowMotionMath.frameDifference(black, white)
        ))
        assertFalse(SlowMotionMath.shouldBlendInsteadOfInvent(
            SlowMotionMath.frameDifference(black, black)
        ))
    }

    @Test
    fun liveNotificationUpdatesAreThrottled() {
        assertTrue(
            SlowMotionLiveNotificationPolicy.shouldUpdate(-1, 0L, 0, 0L, false)
        )
        assertFalse(
            SlowMotionLiveNotificationPolicy.shouldUpdate(10, 1_000L, 11, 1_499L, false)
        )
        assertTrue(
            SlowMotionLiveNotificationPolicy.shouldUpdate(10, 1_000L, 11, 1_500L, false)
        )
        // Same percent still refreshes ETA once a second.
        assertFalse(
            SlowMotionLiveNotificationPolicy.shouldUpdate(10, 1_000L, 10, 1_999L, false)
        )
        assertTrue(
            SlowMotionLiveNotificationPolicy.shouldUpdate(10, 1_000L, 10, 2_000L, false)
        )
        assertTrue(
            SlowMotionLiveNotificationPolicy.shouldUpdate(99, 1_000L, 100, 1_001L, false)
        )
        assertTrue(
            SlowMotionLiveNotificationPolicy.shouldUpdate(10, 1_000L, 10, 1_001L, true)
        )
    }

    @Test
    fun liveNotificationEtaAndFormatting() {
        assertNull(SlowMotionLiveNotificationPolicy.estimateRemainingMs(0L, 10_000L, 4))
        assertEquals(
            30_000L,
            SlowMotionLiveNotificationPolicy.estimateRemainingMs(0L, 30_000L, 50)
        )
        assertEquals(
            10_000L,
            SlowMotionLiveNotificationPolicy.estimateRemainingMs(0L, 90_000L, 90)
        )
        assertNull(SlowMotionLiveNotificationPolicy.estimateRemainingMs(0L, 90_000L, 100))
        assertEquals("1s", SlowMotionLiveNotificationPolicy.formatRemaining(1L))
        assertEquals("59s", SlowMotionLiveNotificationPolicy.formatRemaining(58_001L))
        assertEquals("2m 05s", SlowMotionLiveNotificationPolicy.formatRemaining(125_000L))
    }
}
