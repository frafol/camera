package it.frafol.camera

import androidx.camera.video.VideoRecordEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoRecordingPolicyTest {
    @Test
    fun maxFileSizeIsFreeSpaceMinusMarginWithNoFixedCap() {
        val gb = 1_000_000_000L
        // 20 GB free records into one file far past 4 GB.
        assertEquals(
            20L * gb - VideoRecordingPolicy.STORAGE_SAFETY_MARGIN_BYTES,
            VideoRecordingPolicy.maxFileSizeBytes(20L * gb)
        )
        assertTrue(VideoRecordingPolicy.maxFileSizeBytes(20L * gb) > 4L * gb)
        // Unknown free space must not impose a small cap.
        assertTrue(VideoRecordingPolicy.maxFileSizeBytes(-1L) > 4L * gb)
        // Less than the margin free still allows a short recording.
        assertEquals(75L, VideoRecordingPolicy.maxFileSizeBytes(100L))
    }

    @Test
    fun storageStopAndSegmentDecisions() {
        val margin = VideoRecordingPolicy.STORAGE_SAFETY_MARGIN_BYTES
        assertTrue(VideoRecordingPolicy.shouldStopForStorage(margin - 1))
        assertFalse(VideoRecordingPolicy.shouldStopForStorage(margin))
        assertFalse(VideoRecordingPolicy.shouldStopForStorage(-1L))
        assertTrue(
            VideoRecordingPolicy.shouldPrepareNextSegment(
                margin + VideoRecordingPolicy.MIN_NEXT_SEGMENT_BYTES + 1
            )
        )
        assertFalse(VideoRecordingPolicy.shouldPrepareNextSegment(margin))
        // Storage-derived limit: free space minus what the current file
        // may still write is just the margin, so no next segment.
        assertFalse(
            VideoRecordingPolicy.shouldPrepareNextSegment(
                freeBytes = margin + 900_000_000L,
                remainingToLimitBytes = 900_000_000L
            )
        )
        // Per-file cap with space behind it: prepare the next segment.
        assertTrue(
            VideoRecordingPolicy.shouldPrepareNextSegment(
                freeBytes = 20_000_000_000L,
                remainingToLimitBytes = 380_000_000L
            )
        )
    }

    @Test
    fun legacyApiCapsFilesBelow32BitCeilingAndSegmentsAtKeyframes() {
        val gb = 1_000_000_000L
        // API 28/29: per-file limit below 4 GB even with 20 GB free.
        assertEquals(
            VideoRecordingPolicy.LEGACY_SEGMENT_LIMIT_BYTES,
            VideoRecordingPolicy.maxFileSizeBytes(20L * gb, sdkInt = 28)
        )
        assertTrue(VideoRecordingPolicy.LEGACY_SEGMENT_LIMIT_BYTES < 4L * 1024 * 1024 * 1024)
        // API 30+: no fixed cap.
        assertTrue(VideoRecordingPolicy.maxFileSizeBytes(20L * gb, sdkInt = 30) > 4L * gb)
        val limit = VideoRecordingPolicy.LEGACY_SEGMENT_LIMIT_BYTES
        assertTrue(VideoRecordingPolicy.shouldSwitchMuxerSegment(limit, 29, true))
        assertFalse(VideoRecordingPolicy.shouldSwitchMuxerSegment(limit, 29, false))
        assertFalse(VideoRecordingPolicy.shouldSwitchMuxerSegment(limit - 1, 29, true))
        assertFalse(VideoRecordingPolicy.shouldSwitchMuxerSegment(limit * 2, 30, true))
        assertTrue(
            VideoRecordingPolicy.shouldRequestSyncFrame(
                limit - VideoRecordingPolicy.LEGACY_SYNC_REQUEST_LEAD_BYTES, 28
            )
        )
        assertFalse(VideoRecordingPolicy.shouldRequestSyncFrame(limit, 33))
    }

    @Test
    fun muxerRecordingPublishableOnlyWithSamplesAndCleanClose() {
        assertTrue(VideoRecordingPolicy.isMuxerRecordingPublishable(10L, true))
        assertFalse(VideoRecordingPolicy.isMuxerRecordingPublishable(0L, true))
        assertFalse(VideoRecordingPolicy.isMuxerRecordingPublishable(10L, false))
    }

    @Test
    fun playableMetadataNeedsDurationAndVideo() {
        assertTrue(VideoRecordingPolicy.isPlayableMetadata(1_000L, true, 1920))
        assertTrue(VideoRecordingPolicy.isPlayableMetadata(1_000L, false, 1920))
        assertFalse(VideoRecordingPolicy.isPlayableMetadata(0L, true, 1920))
        assertFalse(VideoRecordingPolicy.isPlayableMetadata(1_000L, false, 0))
    }

    @Test
    fun earlyStopErrorsWithValidFileAreSaved() {
        for (error in listOf(
            VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE,
            VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE,
            VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED,
            VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED
        )) {
            assertTrue(VideoRecordingPolicy.isSavedDespiteError(error, true, 1024L))
        }
    }

    @Test
    fun realFailuresAndEmptyFilesAreNotSaved() {
        assertFalse(
            VideoRecordingPolicy.isSavedDespiteError(
                VideoRecordEvent.Finalize.ERROR_ENCODING_FAILED, true, 1024L
            )
        )
        assertFalse(
            VideoRecordingPolicy.isSavedDespiteError(
                VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA, true, 1024L
            )
        )
        assertFalse(
            VideoRecordingPolicy.isSavedDespiteError(
                VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE, true, 0L
            )
        )
        assertFalse(
            VideoRecordingPolicy.isSavedDespiteError(
                VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE, false, 1024L
            )
        )
    }

    @Test
    fun stopReasonsAreDistinct() {
        assertEquals(
            "storage ran out",
            VideoRecordingPolicy.stopReasonKey(
                VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE
            )
        )
        assertEquals(
            "file size limit reached",
            VideoRecordingPolicy.stopReasonKey(
                VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED
            )
        )
    }
}
