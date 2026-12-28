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
