package it.frafol.camera

import androidx.camera.video.VideoRecordEvent

/**
 * Pure decisions for video recording limits and CameraX finalize errors,
 * kept separate so they can be unit tested without a device.
 */
object VideoRecordingPolicy {
    /**
     * Stop MediaRecorder recordings before the ~4 GB MP4 ceiling some
     * filesystems/HALs still enforce, while there is room to finalize.
     */
    const val MAX_FILE_SIZE_BYTES: Long = 3_800_000_000L

    /**
     * CameraX finalize errors where a valid, playable file is normally
     * left behind: the recording stopped early, it did not fail to exist.
     */
    private val SAVED_DESPITE_ERROR = setOf(
        VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE,
        VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE,
        VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED,
        VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED
    )

    fun isSavedDespiteError(error: Int, hasUri: Boolean, sizeBytes: Long): Boolean =
        hasUri && sizeBytes > 0L && error in SAVED_DESPITE_ERROR

    /** Translation key explaining why a saved recording stopped early. */
    fun stopReasonKey(error: Int): String = when (error) {
        VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE -> "storage ran out"
        VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED -> "file size limit reached"
        VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED -> "duration limit reached"
        VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE -> "camera source became inactive"
        else -> "recording stopped early"
    }
}
