package it.frafol.camera

import android.content.ContentValues
import android.content.Context
import android.os.Bundle
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import android.view.Surface
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

/** Capture interval choices for Timelapse. Labels are deliberately numeric. */
enum class TimelapseInterval(val seconds: Double, val label: String) {
    HALF_SECOND(0.5, "0.5s"),
    ONE_SECOND(1.0, "1s"),
    TWO_SECONDS(2.0, "2s"),
    FIVE_SECONDS(5.0, "5s"),
    TEN_SECONDS(10.0, "10s"),
    THIRTY_SECONDS(30.0, "30s");

    val intervalNs: Long get() = (seconds * 1_000_000_000.0).toLong()
}

enum class TimelapseMaxDuration(private val labelKey: String, val seconds: Long?) {
    OFF("Off", null),
    TEN_MINUTES("10 min", 600L),
    THIRTY_MINUTES("30 min", 1_800L),
    ONE_HOUR("1 hour", 3_600L),
    TWO_HOURS("2 hours", 7_200L),
    SIX_HOURS("6 hours", 21_600L);

    val label: String get() = tr(labelKey)
}

enum class TimelapseCodec(private val labelKey: String, val mimeType: String) {
    H264("H.264", MediaFormat.MIMETYPE_VIDEO_AVC),
    HEVC("H.265 HEVC", MediaFormat.MIMETYPE_VIDEO_HEVC);

    val label: String get() = tr(labelKey)
}

/**
 * Pure frame selection for Timelapse.
 *
 * Selection is anchored to the first sensor timestamp and then to absolute
 * due times derived from it. It never accumulates a sleep/delay error: a late
 * frame advances the next due time by whole intervals until it is in the
 * future, while output PTS values remain strictly consecutive at 30 fps.
 */
class TimelapseFrameSelector(
    private val intervalNs: Long,
    private val maxDurationNs: Long? = null
) {
    init {
        require(intervalNs > 0L) { "Timelapse interval must be positive" }
        require(maxDurationNs == null || maxDurationNs > 0L) { "Maximum duration must be positive" }
    }

    private var firstSensorTimestampNs: Long? = null
    private var nextDueSensorTimestampNs: Long = Long.MIN_VALUE

    var frameCount: Long = 0L
        private set
    var lastSensorTimestampNs: Long? = null
        private set
    var reachedMaxDuration: Boolean = false
        private set

    val elapsedSensorNs: Long
        get() {
            val first = firstSensorTimestampNs ?: return 0L
            val last = lastSensorTimestampNs ?: return 0L
            return max(0L, last - first)
        }

    val outputDurationNs: Long get() = TimelapseMath.outputDurationNs(frameCount)

    /** Returns the output PTS in ns when this sensor frame is selected. */
    @Synchronized
    fun offer(sensorTimestampNs: Long): Long? {
        if (sensorTimestampNs <= 0L || reachedMaxDuration) return null
        val first = firstSensorTimestampNs
        if (first == null) {
            firstSensorTimestampNs = sensorTimestampNs
            lastSensorTimestampNs = sensorTimestampNs
            nextDueSensorTimestampNs = sensorTimestampNs + intervalNs
            val pts = TimelapseMath.ptsNs(frameCount)
            frameCount++
            return pts
        }
        if (sensorTimestampNs < first) return null
        lastSensorTimestampNs = sensorTimestampNs
        val maxDuration = maxDurationNs
        if (maxDuration != null && sensorTimestampNs - first > maxDuration) {
            reachedMaxDuration = true
            return null
        }
        if (sensorTimestampNs < nextDueSensorTimestampNs) return null

        // Skip whole missed intervals instead of bursting or drifting.
        val missed = (sensorTimestampNs - nextDueSensorTimestampNs) / intervalNs
        nextDueSensorTimestampNs += (missed + 1L) * intervalNs
        val pts = TimelapseMath.ptsNs(frameCount)
        frameCount++
        return pts
    }
}

object TimelapseMath {
    const val OUTPUT_FPS: Int = 30

    fun ptsNs(frameIndex: Long): Long {
        require(frameIndex >= 0L) { "Frame index must not be negative" }
        // Exact formula from the specification; Long multiplication is safe
        // for any realistic timelapse (centuries at 30 fps).
        return frameIndex * 1_000_000_000L / OUTPUT_FPS
    }

    fun outputDurationNs(frameCount: Long): Long =
        if (frameCount <= 0L) 0L else ptsNs(frameCount)

    fun outputDurationSeconds(frameCount: Long): Double =
        outputDurationNs(frameCount) / 1_000_000_000.0

    fun expectedFrames(realDurationSeconds: Double, intervalSeconds: Double): Long {
        require(realDurationSeconds >= 0.0 && intervalSeconds > 0.0)
        return (realDurationSeconds / intervalSeconds).toLong() + 1L
    }

    fun formatDuration(totalSeconds: Long): String {
        val safe = max(0L, totalSeconds)
        val hours = safe / 3_600L
        val minutes = (safe % 3_600L) / 60L
        val seconds = safe % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }
}

data class TimelapseResourceCheck(
    val freeBytes: Long,
    val batteryPercent: Int?,
    val charging: Boolean
) {
    /** Too little space to be worth starting a new timelapse. */
    val lowStorage: Boolean get() = freeBytes < MIN_FREE_BYTES
    val lowBattery: Boolean get() = !charging && (batteryPercent ?: 100) < MIN_BATTERY_PERCENT
    val canStart: Boolean get() = !lowStorage && !lowBattery

    /** A running timelapse must stop now to finish before the disk is full. */
    val shouldStopForStorage: Boolean
        get() = TimelapseRecordingPolicy.shouldStopForStorage(freeBytes)

    companion object {
        const val MIN_FREE_BYTES: Long = 512L * 1024L * 1024L
        const val MIN_BATTERY_PERCENT: Int = 15
    }
}

/**
 * Pure stop/publish decisions for a timelapse recording, kept separate from
 * MediaCodec/MediaMuxer so they can be unit-tested.
 */
object TimelapseRecordingPolicy {
    /**
     * Free-space reserve at which a running recording stops gracefully.
     * Worst-case write rate is a 15 fps hyperlapse at the 45 Mbps encoder
     * ceiling (~2.8 MB/s of real time), so with a check every
     * [STORAGE_CHECK_INTERVAL_MS] this leaves far more than the muxer needs
     * to write its index, while still letting a session use most of the
     * space that was free when it started.
     */
    const val STOP_RESERVE_BYTES: Long = 128L * 1024L * 1024L
    const val STORAGE_CHECK_INTERVAL_MS: Long = 2_000L

    /**
     * True only for a measured free-space value below the reserve. An
     * unknown value (negative, StatFs failed) must not kill a healthy
     * recording: if the disk really fills, the muxer write fails and
     * [isPublishable] still preserves whatever was finalized.
     */
    fun shouldStopForStorage(freeBytes: Long): Boolean =
        freeBytes in 0L until STOP_RESERVE_BYTES

    /**
     * A recording is publishable when at least one frame was muxed and the
     * muxer was stopped cleanly (its index/moov was written), even if the
     * encoder reported a fatal error before that. Without a clean muxer
     * stop the MP4 has no index and is not a playable video.
     */
    fun isPublishable(framesEncoded: Long, muxerClosedCleanly: Boolean): Boolean =
        framesEncoded > 0L && muxerClosedCleanly
}

/**
 * MediaCodec (input Surface) + MediaMuxer timelapse recorder.
 *
 * The camera/GL pipeline draws only selector-approved frames into [surface];
 * no JPEG is created per frame and no audio track is added. The output is a
 * pending MediaStore MP4 that is published only after the muxer stops cleanly.
 */
class TimelapseEngine(private val context: Context) {
    private val drainRunning = AtomicBoolean(false)
    private val framesEncoded = AtomicLong(0L)

    @Volatile private var codec: MediaCodec? = null
    @Volatile private var muxer: MediaMuxer? = null
    @Volatile private var inputSurface: Surface? = null
    @Volatile private var outputUri: Uri? = null
    @Volatile private var outputPfd: ParcelFileDescriptor? = null
    @Volatile private var drainThread: Thread? = null
    @Volatile private var fatalError: String? = null

    // True only after MediaMuxer.stop() returned normally in the drain
    // thread, i.e. the MP4 index was written. Read by stop() after the
    // drain thread has been joined; reset by start(), not by clearState().
    @Volatile private var muxerClosedCleanly = false
    private val lowStorageNotified = AtomicBoolean(false)
    @Volatile private var onLowStorage: (() -> Unit)? = null
    @Volatile private var onSegmentNotice: ((String) -> Unit)? = null
    // Legacy (API 28/29) muxer segmentation: AOSP MPEG4Writer only
    // guarantees 64-bit MP4 offsets from Android 11 (API 30), and
    // minSdk is 28, so below API 30 the recording switches to a new
    // file at a keyframe before the 32-bit ceiling instead of
    // stopping or corrupting the MP4. On API 30+ one file passes 4 GB.
    @Volatile private var outputBaseName: String = "CAMERA_TIMELAPSE"
    private val segmentFramesEncoded = AtomicLong(0L)

    val surface: Surface? get() = inputSurface
    val isRunning: Boolean get() = drainRunning.get()
    val encodedFrameCount: Long get() = framesEncoded.get()
    val error: String? get() = fatalError

    /** Free bytes on the volume MediaStore writes to, or -1 if unknown. */
    private fun freeBytes(): Long = try {
        val path = Environment.getExternalStorageDirectory().absolutePath
        StatFs(path).availableBytes
    } catch (_: Exception) {
        -1L
    }

    fun checkResources(): TimelapseResourceCheck {
        val freeBytes = freeBytes()
        val battery = try {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Exception) {
            null
        }
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else null
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return TimelapseResourceCheck(freeBytes, percent, charging)
    }

    /**
     * Starts the encoder and returns its input Surface, or null on failure.
     * Dimensions must already be the upright output dimensions.
     *
     * Free space is re-checked periodically on the drain thread while
     * recording; when it falls below the stop reserve, [onLowStorage] is
     * invoked once (on that thread) so the owner can stop gracefully —
     * detach the GL gate, then call [stop] — before the disk fills and a
     * muxer write fails mid-file.
     */
    fun start(
        width: Int,
        height: Int,
        codecSetting: TimelapseCodec,
        filePrefix: String,
        onLowStorage: (() -> Unit)? = null,
        onSegmentNotice: ((String) -> Unit)? = null
    ): Surface? {
        if (isRunning) return inputSurface
        require(width > 0 && height > 0) { "Timelapse dimensions must be positive" }
        val evenWidth = width - (width % 2)
        val evenHeight = height - (height % 2)
        fatalError = null
        framesEncoded.set(0L)
        segmentFramesEncoded.set(0L)
        muxerClosedCleanly = false
        lowStorageNotified.set(false)
        this.onLowStorage = onLowStorage
        this.onSegmentNotice = onSegmentNotice

        var localCodec: MediaCodec? = null
        var localMuxer: MediaMuxer? = null
        var localPfd: ParcelFileDescriptor? = null
        var localUri: Uri? = null
        try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(System.currentTimeMillis())
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "${filePrefix}_TIMELAPSE_$stamp.mp4")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Camera")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            outputBaseName = "${filePrefix}_TIMELAPSE_$stamp"
            localUri = context.contentResolver.insert(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values
            ) ?: throw IllegalStateException("Could not create timelapse file")
            localPfd = context.contentResolver.openFileDescriptor(localUri, "w")
                ?: throw IllegalStateException("Could not open timelapse file")
            localMuxer = MediaMuxer(localPfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            // GL renders upright frames, so no rotation metadata is needed.
            localMuxer.setOrientationHint(0)

            val format = MediaFormat.createVideoFormat(codecSetting.mimeType, evenWidth, evenHeight).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateFor(evenWidth, evenHeight))
                setInteger(MediaFormat.KEY_FRAME_RATE, TimelapseMath.OUTPUT_FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                }
            }
            localCodec = MediaCodec.createEncoderByType(codecSetting.mimeType)
            localCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = localCodec.createInputSurface()
            localCodec.start()

            codec = localCodec
            muxer = localMuxer
            outputPfd = localPfd
            outputUri = localUri
            inputSurface = surface
            drainRunning.set(true)
            drainThread = Thread({ drainLoop(localCodec, localMuxer) }, "TimelapseEncoder").apply {
                isDaemon = true
                start()
            }
            return surface
        } catch (error: Exception) {
            fatalError = error.localizedMessage ?: error.javaClass.simpleName
            AppLog.e("TimelapseEngine", "Could not start timelapse encoder", error)
            try { localCodec?.release() } catch (_: Exception) {}
            try { localMuxer?.release() } catch (_: Exception) {}
            try { localPfd?.close() } catch (_: Exception) {}
            localUri?.let { try { context.contentResolver.delete(it, null, null) } catch (_: Exception) {} }
            clearState()
            return null
        }
    }

    /**
     * Signals end of stream, drains the encoder, stops the muxer and publishes
     * the MP4. Returns the gallery URI, or null if no readable file was made.
     *
     * An encoder [fatalError] alone does not discard the recording: if the
     * drain thread still stopped the muxer cleanly, the file is a playable
     * MP4 up to the failure and is preserved and published. The file is
     * deleted only when nothing was muxed or the muxer never closed cleanly
     * (no index, not playable).
     */
    fun stop(): Uri? {
        val localCodec = codec
        val localMuxer = muxer
        // outputUri is read only after the drain thread has been joined
        // below: on API 28/29 the drain thread can switch to a new
        // segment file (publishing the previous one itself) while stop()
        // waits, and a URI captured here would publish the old segment
        // again and leave the new one pending forever.
        var uri: Uri? = null
        if (localCodec == null || localMuxer == null) {
            clearState()
            return null
        }
        val localDrainThread = drainThread
        try {
            try { localCodec.signalEndOfInputStream() } catch (error: Exception) {
                AppLog.w("TimelapseEngine", "signalEndOfInputStream failed", error)
            }
            // The drain thread exits on EOS. Long timelapses have few frames,
            // so this is normally immediate; the bound only guards a wedged codec.
            localDrainThread?.join(10_000L)
            if (localDrainThread?.isAlive == true) {
                if (fatalError == null) fatalError = "Timelapse encoder did not finish"
                drainRunning.set(false)
                localDrainThread.join(2_000L)
            }
        } finally {
            try { localCodec.stop() } catch (_: Exception) {}
            try { localCodec.release() } catch (_: Exception) {}
            // drainLoop owns muxer.stop()/release() after EOS. Stopping the
            // codec unblocks a wedged dequeue, so give the drain thread a
            // last chance to close the muxer before deciding the file's
            // fate and before closing the descriptor it writes through.
            try { localDrainThread?.join(2_000L) } catch (_: Exception) {}
            // Drain thread joined (or wedged past every bound): no segment
            // switch can still change outputUri, and clearState() is about
            // to null it. Capture the final segment's URI now.
            uri = outputUri
            try { inputSurface?.release() } catch (_: Exception) {}
            try { outputPfd?.close() } catch (_: Exception) {}
            clearState()
        }

        val publishable = uri != null && TimelapseRecordingPolicy.isPublishable(
            framesEncoded = segmentFramesEncoded.get(),
            muxerClosedCleanly = muxerClosedCleanly
        )
        if (!publishable) {
            AppLog.w(
                "TimelapseEngine",
                "Discarding timelapse: frames=${segmentFramesEncoded.get()} " +
                    "muxerClosedCleanly=$muxerClosedCleanly error=$fatalError"
            )
            uri?.let { try { context.contentResolver.delete(it, null, null) } catch (_: Exception) {} }
            return null
        }
        if (fatalError != null) {
            AppLog.w(
                "TimelapseEngine",
                "Preserving timelapse finalized despite encoder error: $fatalError"
            )
        }
        // publishable implies uri != null; restate it for the compiler.
        val publishedUri = uri ?: return null
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                val updated = context.contentResolver.update(publishedUri, values, null, null)
                if (updated == 0) {
                    AppLog.w("TimelapseEngine", "IS_PENDING update matched no row, keeping file")
                }
            }
            publishedUri
        } catch (error: Exception) {
            // The MP4 itself is complete; a failed IS_PENDING flip must not
            // delete it. The URI stays valid for this app either way.
            AppLog.e("TimelapseEngine", "Could not publish timelapse, keeping file", error)
            publishedUri
        }
    }

    private fun drainLoop(localCodec: MediaCodec, firstMuxer: MediaMuxer) {
        val info = MediaCodec.BufferInfo()
        var currentMuxer = firstMuxer
        var trackIndex = -1
        var muxerStarted = false
        var trackFormat: MediaFormat? = null
        var segmentIndex = 1
        var segmentBytes = 0L
        var segmentPtsOffsetUs = 0L
        var syncFrameRequested = false
        // First check one interval in: start() has just been gated on free
        // space by the caller, and the owner needs a moment to publish its
        // recording state before a stop request can be acted on.
        var nextStorageCheckNs = System.nanoTime() +
            TimelapseRecordingPolicy.STORAGE_CHECK_INTERVAL_MS * 1_000_000L
        try {
            while (drainRunning.get()) {
                if (!lowStorageNotified.get() &&
                    System.nanoTime() >= nextStorageCheckNs
                ) {
                    nextStorageCheckNs = System.nanoTime() +
                        TimelapseRecordingPolicy.STORAGE_CHECK_INTERVAL_MS * 1_000_000L
                    val free = freeBytes()
                    if (TimelapseRecordingPolicy.shouldStopForStorage(free) &&
                        lowStorageNotified.compareAndSet(false, true)
                    ) {
                        AppLog.w(
                            "TimelapseEngine",
                            "Free storage $free bytes below reserve, requesting graceful stop"
                        )
                        // Owner detaches the GL gate and calls stop(), which
                        // finalizes the muxer while space remains. A broken
                        // callback must not kill the drain thread; the UI's
                        // own periodic check is the backstop.
                        try { onLowStorage?.invoke() } catch (error: Exception) {
                            AppLog.w("TimelapseEngine", "onLowStorage callback failed", error)
                        }
                    }
                }
                val outputIndex = localCodec.dequeueOutputBuffer(info, 10_000L)
                when {
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (muxerStarted) throw IllegalStateException("Timelapse format changed twice")
                        trackFormat = localCodec.outputFormat
                        trackIndex = currentMuxer.addTrack(trackFormat)
                        currentMuxer.start()
                        muxerStarted = true
                    }
                    outputIndex >= 0 -> {
                        val buffer: ByteBuffer? = localCodec.getOutputBuffer(outputIndex)
                        val isKeyframe = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        val isCodecConfig =
                            info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (buffer != null && info.size > 0 && muxerStarted && !isCodecConfig &&
                            VideoRecordingPolicy.shouldSwitchMuxerSegment(
                                segmentBytes, Build.VERSION.SDK_INT, isKeyframe
                            )
                        ) {
                            // API 28/29 only: close this file below the
                            // 32-bit MP4 ceiling and continue seamlessly
                            // in the next segment, starting at this
                            // keyframe with rebased timestamps. The
                            // encoder and GL gate never stop.
                            val format = trackFormat
                                ?: throw IllegalStateException("Timelapse track format missing")
                            val previousUri = outputUri
                            val previousPfd = outputPfd
                            var previousClosedCleanly = false
                            try {
                                currentMuxer.stop()
                                previousClosedCleanly = true
                            } catch (error: Exception) {
                                AppLog.e("TimelapseEngine", "segment muxer stop failed", error)
                            }
                            try { currentMuxer.release() } catch (_: Exception) {}
                            muxerStarted = false
                            try { previousPfd?.close() } catch (_: Exception) {}
                            if (previousUri != null) {
                                if (previousClosedCleanly) {
                                    try {
                                        RecordingStorage.publish(context, previousUri)
                                    } catch (_: Exception) {}
                                } else {
                                    RecordingStorage.quarantine(
                                        context, previousUri, outputBaseName
                                    )
                                    try {
                                        onSegmentNotice?.invoke(
                                            "Recording could not be finalized. " +
                                                "The file was kept in Gallery for recovery"
                                        )
                                    } catch (_: Exception) {}
                                }
                            }
                            // Previous segment is published/quarantined:
                            // detach it so a failure creating the next
                            // segment cannot make stop() delete it.
                            outputUri = null
                            outputPfd = null
                            segmentFramesEncoded.set(0L)
                            segmentIndex++
                            val next = RecordingStorage.createPendingVideo(
                                context, "${outputBaseName}_part$segmentIndex.mp4"
                            ) ?: throw IllegalStateException(
                                "Could not create next timelapse segment"
                            )
                            val nextMuxer = MediaMuxer(
                                next.second.fileDescriptor,
                                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
                            )
                            nextMuxer.setOrientationHint(0)
                            trackIndex = nextMuxer.addTrack(format)
                            nextMuxer.start()
                            currentMuxer = nextMuxer
                            muxer = nextMuxer
                            outputUri = next.first
                            outputPfd = next.second
                            muxerStarted = true
                            muxerClosedCleanly = false
                            segmentFramesEncoded.set(0L)
                            segmentBytes = 0L
                            segmentPtsOffsetUs = info.presentationTimeUs
                            syncFrameRequested = false
                            AppLog.i(
                                "TimelapseEngine",
                                "continued in segment $segmentIndex at keyframe"
                            )
                            try {
                                onSegmentNotice?.invoke("Recording continued in a new file")
                            } catch (_: Exception) {}
                        }
                        if (buffer != null && info.size > 0 && muxerStarted) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            // BufferInfo PTS is in microseconds, derived by the
                            // codec from eglPresentationTimeANDROID nanoseconds.
                            // Rebase onto the current segment so each file
                            // starts near zero.
                            val adjusted = MediaCodec.BufferInfo().apply {
                                set(
                                    info.offset, info.size,
                                    (info.presentationTimeUs - segmentPtsOffsetUs)
                                        .coerceAtLeast(0L),
                                    info.flags
                                )
                            }
                            currentMuxer.writeSampleData(trackIndex, buffer, adjusted)
                            // Sample bytes plus per-sample MP4 overhead;
                            // close enough against a ceiling with hundreds
                            // of MB of headroom.
                            segmentBytes += info.size + 64L
                            if (!isCodecConfig) {
                                framesEncoded.incrementAndGet()
                                segmentFramesEncoded.incrementAndGet()
                            }
                            if (!syncFrameRequested &&
                                VideoRecordingPolicy.shouldRequestSyncFrame(
                                    segmentBytes, Build.VERSION.SDK_INT
                                )
                            ) {
                                syncFrameRequested = true
                                try {
                                    localCodec.setParameters(Bundle().apply {
                                        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                                    })
                                } catch (_: Exception) {}
                            }
                        }
                        val endOfStream = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        localCodec.releaseOutputBuffer(outputIndex, false)
                        if (endOfStream) break
                    }
                    outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    else -> Unit
                }
            }
        } catch (error: Exception) {
            fatalError = error.localizedMessage ?: error.javaClass.simpleName
            AppLog.e("TimelapseEngine", "Timelapse encoder drain failed", error)
        } finally {
            drainRunning.set(false)
            if (muxerStarted) {
                try {
                    currentMuxer.stop()
                    // Index written: the MP4 is playable even if an encoder
                    // error brought us here. stop() preserves it.
                    muxerClosedCleanly = true
                } catch (error: Exception) {
                    if (fatalError == null) {
                        fatalError = error.localizedMessage ?: error.javaClass.simpleName
                    }
                    AppLog.e("TimelapseEngine", "Timelapse muxer stop failed", error)
                }
            } else if (fatalError == null) {
                fatalError = "Timelapse encoder produced no format"
            }
            try { currentMuxer.release() } catch (_: Exception) {}
        }
    }

    private fun clearState() {
        codec = null
        muxer = null
        inputSurface = null
        outputUri = null
        outputPfd = null
        drainThread = null
        onLowStorage = null
        onSegmentNotice = null
        drainRunning.set(false)
    }

    private fun bitrateFor(width: Int, height: Int): Int {
        val pixels = width.toLong() * height.toLong()
        return when {
            pixels >= 3840L * 2160L / 2L -> 45_000_000
            pixels >= 1920L * 1080L / 2L -> 24_000_000
            pixels >= 1280L * 720L / 2L -> 12_000_000
            else -> 8_000_000
        }
    }
}
