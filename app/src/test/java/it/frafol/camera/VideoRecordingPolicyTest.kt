package it.frafol.camera

import androidx.camera.video.VideoRecordEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoRecordingPolicyTest {
    @Test
    fun maxFileSizeStaysBelowFourGigabytes() {
        assertTrue(VideoRecordingPolicy.MAX_FILE_SIZE_BYTES in 1 until 4_000_000_000L)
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
