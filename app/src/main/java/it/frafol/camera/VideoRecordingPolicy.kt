package it.frafol.camera

import androidx.camera.video.VideoRecordEvent

/**
 * Pure decisions for video recording limits and CameraX finalize errors,
 * kept separate so they can be unit tested without a device.
 */
object VideoRecordingPolicy {
    /**
     * Free-space margin kept back so the MP4 index can always be written.
     * There is no fixed recording cap: the per-file limit is the space
     * free at start minus this margin, so a recording grows into one
     * file past 4 GB (64-bit MP4 offsets) until storage runs low.
     * minSdk is 28, so MediaRecorder.setNextOutputFile (API 26+) is
     * always available as the seamless fallback on a device/filesystem
     * that still caps a single file below that limit.
     */
    const val STORAGE_SAFETY_MARGIN_BYTES: Long = 500L * 1024L * 1024L

    /** Smallest next segment worth switching to instead of stopping. */
    const val MIN_NEXT_SEGMENT_BYTES: Long = 64L * 1024L * 1024L

    /**
     * MediaRecorder max file size for [freeBytes] free at start.
     * Unknown free space (negative) gets a huge-but-safe limit; the
     * recorder error listener and storage checks remain the backstop.
     * With less than the margin free, keep a quarter back instead of
     * refusing to record at all.
     */
    fun maxFileSizeBytes(freeBytes: Long): Long = when {
        freeBytes < 0L -> 1L shl 62
        freeBytes > STORAGE_SAFETY_MARGIN_BYTES ->
            freeBytes - STORAGE_SAFETY_MARGIN_BYTES
        else -> (freeBytes * 3L / 4L).coerceAtLeast(1L)
    }

    /** True when free space has fallen into the safety margin. */
    fun shouldStopForStorage(freeBytes: Long): Boolean =
        freeBytes in 0L until STORAGE_SAFETY_MARGIN_BYTES

    /**
     * Seamless segment switch is worthwhile only while a useful amount
     * of space remains beyond the safety margin; otherwise stopping at
     * the limit preserves the margin for finalizing.
     */
    fun shouldPrepareNextSegment(freeBytes: Long): Boolean =
        freeBytes > STORAGE_SAFETY_MARGIN_BYTES + MIN_NEXT_SEGMENT_BYTES

    /**
     * A muxer recording is publishable when samples were written and
     * MediaMuxer.stop() returned normally (index written), even if an
     * encoder/drain error was recorded before that.
     */
    fun isMuxerRecordingPublishable(samplesWritten: Long, muxerClosedCleanly: Boolean): Boolean =
        samplesWritten > 0L && muxerClosedCleanly

    /** Playable means a retriever opened it and found video with duration. */
    fun isPlayableMetadata(durationMs: Long, hasVideo: Boolean, width: Int): Boolean =
        durationMs > 0L && (hasVideo || width > 0)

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
