package it.frafol.camera

import androidx.camera.video.VideoRecordEvent

/**
 * Pure decisions for video recording limits and CameraX finalize errors,
 * kept separate so they can be unit tested without a device.
 */
object VideoRecordingPolicy {
    /**
     * Free-space margin kept back so the MP4 index can always be written.
     * There is no fixed recording cap on Android 11+ (API 30+), where
     * AOSP MPEG4Writer uses 64-bit offsets: the per-file limit is the
     * space free at start minus this margin, so a recording grows into
     * one file past 4 GB until storage runs low. minSdk is 28, and
     * API 28/29 MPEG4Writer still starts from 32-bit offsets, so there
     * each file is capped below 4 GB and recording continues seamlessly
     * in the next segment (MediaRecorder.setNextOutputFile, API 26+, or
     * a keyframe muxer switch for LOG/Timelapse) instead of stopping.
     */
    const val STORAGE_SAFETY_MARGIN_BYTES: Long = 500L * 1024L * 1024L

    /** First API level whose AOSP MPEG4Writer guarantees 64-bit offsets. */
    const val MUXER_64BIT_MIN_SDK: Int = 30

    /**
     * Per-file ceiling on API 28/29, safely below the 32-bit MP4 limit
     * (2^32 - 1) with room for the moov index and one GOP past the
     * switch threshold.
     */
    const val LEGACY_SEGMENT_LIMIT_BYTES: Long = 3_750L * 1024L * 1024L

    /** Ask the encoder for a keyframe this far before the legacy ceiling. */
    const val LEGACY_SYNC_REQUEST_LEAD_BYTES: Long = 64L * 1024L * 1024L

    /** Smallest next segment worth switching to instead of stopping. */
    const val MIN_NEXT_SEGMENT_BYTES: Long = 64L * 1024L * 1024L

    /**
     * MediaRecorder max file size for [freeBytes] free at start.
     * Unknown free space (negative) gets a huge-but-safe limit; the
     * recorder error listener and storage checks remain the backstop.
     * With less than the margin free, keep a quarter back instead of
     * refusing to record at all.
     */
    fun maxFileSizeBytes(freeBytes: Long, sdkInt: Int = MUXER_64BIT_MIN_SDK): Long {
        val storageLimit = when {
            freeBytes < 0L -> 1L shl 62
            freeBytes > STORAGE_SAFETY_MARGIN_BYTES ->
                freeBytes - STORAGE_SAFETY_MARGIN_BYTES
            else -> (freeBytes * 3L / 4L).coerceAtLeast(1L)
        }
        // API 28/29 cannot be trusted past 4 GB in one MP4: cap the file
        // and let the seamless segment switch carry the recording on.
        return if (sdkInt < MUXER_64BIT_MIN_SDK) {
            minOf(storageLimit, LEGACY_SEGMENT_LIMIT_BYTES)
        } else {
            storageLimit
        }
    }

    /** Muxer segment ceiling for [sdkInt], or null when one file may pass 4 GB. */
    fun muxerSegmentLimitBytes(sdkInt: Int): Long? =
        if (sdkInt < MUXER_64BIT_MIN_SDK) LEGACY_SEGMENT_LIMIT_BYTES else null

    /** Switch muxer files at a keyframe once the legacy ceiling is reached. */
    fun shouldSwitchMuxerSegment(
        segmentBytes: Long,
        sdkInt: Int,
        isKeyframe: Boolean
    ): Boolean {
        val limit = muxerSegmentLimitBytes(sdkInt) ?: return false
        return isKeyframe && segmentBytes >= limit
    }

    /** Request a sync frame shortly before the legacy ceiling. */
    fun shouldRequestSyncFrame(segmentBytes: Long, sdkInt: Int): Boolean {
        val limit = muxerSegmentLimitBytes(sdkInt) ?: return false
        return segmentBytes >= limit - LEGACY_SYNC_REQUEST_LEAD_BYTES
    }

    /** True when free space has fallen into the safety margin. */
    fun shouldStopForStorage(freeBytes: Long): Boolean =
        freeBytes in 0L until STORAGE_SAFETY_MARGIN_BYTES

    /**
     * Seamless segment switch is worthwhile only while a useful amount
     * of space remains beyond the safety margin AFTER the current file
     * reaches its limit. [remainingToLimitBytes] is what the current
     * file may still write: when the limit itself was derived from free
     * space, free space minus that remainder is just the safety margin,
     * so no next segment is prepared and recording stops at the limit
     * instead of eating the margin. When the limit is a per-file cap
     * (legacy 32-bit ceiling) with plenty of space behind it, the next
     * segment is prepared. Unknown values keep the old free-space test.
     */
    fun shouldPrepareNextSegment(
        freeBytes: Long,
        remainingToLimitBytes: Long = 0L
    ): Boolean =
        freeBytes - remainingToLimitBytes.coerceAtLeast(0L) >
            STORAGE_SAFETY_MARGIN_BYTES + MIN_NEXT_SEGMENT_BYTES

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
