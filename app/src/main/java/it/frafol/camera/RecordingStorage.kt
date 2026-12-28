package it.frafol.camera

import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import it.frafol.camera.AppLog as Log

/**
 * Shared storage/output handling for the MediaRecorder and LOG muxer
 * pipelines: free-space measurement, pending MediaStore segments,
 * publishing, playability validation and quarantine of files that
 * could not be finalized (kept for recovery, never silently deleted
 * after a long recording and never reported as saved).
 */
object RecordingStorage {
    private const val TAG = "RecordingStorage"

    /** Free bytes on the volume MediaStore writes to, or -1 if unknown. */
    fun freeBytes(): Long = try {
        StatFs(Environment.getExternalStorageDirectory().absolutePath).availableBytes
    } catch (_: Exception) {
        -1L
    }

    /** Creates a pending Movies/Camera MP4 segment; null on any failure. */
    fun createPendingVideo(context: Context, displayName: String): Pair<Uri, ParcelFileDescriptor>? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Camera")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val uri = context.contentResolver.insert(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values
        ) ?: return null
        val pfd = context.contentResolver.openFileDescriptor(uri, "w")
        if (pfd == null) {
            try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            return null
        }
        return uri to pfd
    }

    /** Flips IS_PENDING off so the video appears in the Gallery. */
    fun publish(context: Context, uri: Uri) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            context.contentResolver.update(uri, values, null, null)
        }
    }

    /**
     * Keeps an unfinalized file visible for recovery under a clear name
     * instead of deleting a possibly long recording without a word.
     */
    fun quarantine(context: Context, uri: Uri, baseName: String) {
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "${baseName}_RECOVERY.mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
            }
            context.contentResolver.update(uri, values, null, null)
        } catch (e: Exception) {
            Log.w(TAG, "quarantine update failed, publishing as-is", e)
            try { publish(context, uri) } catch (_: Exception) {}
        }
    }

    /**
     * True only if MediaMetadataRetriever can open the file and finds a
     * video track with a positive duration. An MP4 whose moov index was
     * never written fails here even when it is large.
     */
    fun isPlayable(context: Context, uri: Uri): Boolean {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val durationMs = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val hasVideo = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            val width = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            VideoRecordingPolicy.isPlayableMetadata(durationMs, hasVideo, width)
        } catch (e: Exception) {
            Log.w(TAG, "recorded file is not playable: $uri", e)
            false
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }
}
