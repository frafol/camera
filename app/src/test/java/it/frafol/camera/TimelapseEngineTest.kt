package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelapseEngineTest {

    @Test
    fun tenMinutesAtOneSecondGivesAbout600FramesAnd20Seconds() {
        val selector = TimelapseFrameSelector(TimelapseInterval.ONE_SECOND.intervalNs)
        val start = 1_000_000_000L
        var selected = 0L
        // Simulate a 30 fps sensor stream for exactly ten minutes.
        var sensorTs = start
        val end = start + 600_000_000_000L
        while (sensorTs <= end) {
            if (selector.offer(sensorTs) != null) selected++
            sensorTs += 33_333_333L
        }
        assertTrue("selected=$selected", selected in 600L..601L)
        assertEquals(selected, selector.frameCount)
        assertEquals(20.0, TimelapseMath.outputDurationSeconds(600L), 0.001)
        assertEquals(601L, TimelapseMath.expectedFrames(600.0, 1.0))
    }

    @Test
    fun ptsAreConsecutiveAt30Fps() {
        assertEquals(0L, TimelapseMath.ptsNs(0L))
        assertEquals(33_333_333L, TimelapseMath.ptsNs(1L))
        assertEquals(66_666_666L, TimelapseMath.ptsNs(2L))
        assertEquals(1_000_000_000L, TimelapseMath.ptsNs(30L))
        assertEquals(20_000_000_000L, TimelapseMath.ptsNs(600L))
    }

    @Test
    fun selectorUsesAbsoluteSensorDueTimesWithoutDriftOrBursts() {
        val selector = TimelapseFrameSelector(1_000_000_000L)
        val start = 5_000_000_000L
        assertEquals(0L, selector.offer(start))
        assertNull(selector.offer(start + 999_000_000L))
        assertEquals(TimelapseMath.ptsNs(1L), selector.offer(start + 1_020_000_000L))
        // A 3.5 s stall selects one frame, then waits for the next absolute
        // due time instead of bursting the missed frames.
        assertEquals(TimelapseMath.ptsNs(2L), selector.offer(start + 4_500_000_000L))
        assertNull(selector.offer(start + 4_900_000_000L))
        assertEquals(TimelapseMath.ptsNs(3L), selector.offer(start + 5_000_000_000L))
        assertEquals(4L, selector.frameCount)
    }

    @Test
    fun maxDurationStopsSelection() {
        val selector = TimelapseFrameSelector(
            intervalNs = TimelapseInterval.TEN_SECONDS.intervalNs,
            maxDurationNs = 60_000_000_000L
        )
        val start = 2_000_000_000L
        for (second in 0L..60L step 10L) {
            assertNotNull(selector.offer(start + second * 1_000_000_000L))
        }
        assertNull(selector.offer(start + 70_000_000_000L))
        assertTrue(selector.reachedMaxDuration)
        assertEquals(7L, selector.frameCount)
    }

    @Test
    fun zeroFreeBytesIsLowStorage() {
        assertTrue(TimelapseResourceCheck(0L, 100, true).lowStorage)
        assertTrue(TimelapseResourceCheck(1L, 100, true).lowStorage)
        assertTrue(!TimelapseResourceCheck(Long.MAX_VALUE, 100, true).lowStorage)
    }

    @Test
    fun storageStopUsesReserveNotStartThreshold() {
        val reserve = TimelapseRecordingPolicy.STOP_RESERVE_BYTES
        assertTrue(TimelapseRecordingPolicy.shouldStopForStorage(0L))
        assertTrue(TimelapseRecordingPolicy.shouldStopForStorage(reserve - 1L))
        assertTrue(!TimelapseRecordingPolicy.shouldStopForStorage(reserve))
        assertTrue(!TimelapseRecordingPolicy.shouldStopForStorage(Long.MAX_VALUE))
        // Unknown free space (StatFs failed) must not kill a recording.
        assertTrue(!TimelapseRecordingPolicy.shouldStopForStorage(-1L))

        // Between reserve and start threshold: too little to start a new
        // session, but a running one may continue and finalize gracefully.
        val between = TimelapseResourceCheck(200L * 1024L * 1024L, 100, true)
        assertTrue(between.lowStorage)
        assertTrue(!between.shouldStopForStorage)
        assertTrue(TimelapseResourceCheck(100L * 1024L * 1024L, 100, true).shouldStopForStorage)
        assertTrue(!TimelapseResourceCheck(-1L, 100, true).shouldStopForStorage)
    }

    @Test
    fun cleanlyClosedMuxerIsPublishableDespiteEncoderError() {
        // Frames muxed and muxer stopped cleanly: preserve the video even
        // though stop() only reaches this decision with a fatalError set.
        assertTrue(TimelapseRecordingPolicy.isPublishable(1L, muxerClosedCleanly = true))
        assertTrue(TimelapseRecordingPolicy.isPublishable(600L, muxerClosedCleanly = true))
        // No index (muxer never closed cleanly) or no frames: not playable.
        assertTrue(!TimelapseRecordingPolicy.isPublishable(600L, muxerClosedCleanly = false))
        assertTrue(!TimelapseRecordingPolicy.isPublishable(0L, muxerClosedCleanly = true))
        assertTrue(!TimelapseRecordingPolicy.isPublishable(0L, muxerClosedCleanly = false))
    }

    @Test
    fun allIntervalsAreExposed() {
        assertEquals(
            listOf(0.5, 1.0, 2.0, 5.0, 10.0, 30.0),
            TimelapseInterval.entries.map { it.seconds }
        )
        assertEquals("10:00", TimelapseMath.formatDuration(600L))
        assertEquals("1:02:03", TimelapseMath.formatDuration(3_723L))
    }
}
