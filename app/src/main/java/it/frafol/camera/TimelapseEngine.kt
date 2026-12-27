package it.frafol.camera

import android.content.ContentValues
import android.content.Context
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
    val lowStorage: Boolean get() = freeBytes in 1 until MIN_FREE_BYTES
    val lowBattery: Boolean get() = !charging && (batteryPercent ?: 100) < MIN_BATTERY_PERCENT
    val canStart: Boolean get() = !lowStorage && !lowBattery

    companion object {
        const val MIN_FREE_BYTES: Long = 512L * 1024L * 1024L
        const val MIN_BATTERY_PERCENT: Int = 15
    }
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

    val surface: Surface? get() = inputSurface
    val isRunning: Boolean get() = drainRunning.get()
    val encodedFrameCount: Long get() = framesEncoded.get()
    val error: String? get() = fatalError

    fun checkResources(): TimelapseResourceCheck {
        val freeBytes = try {
            val path = Environment.getExternalStorageDirectory().absolutePath
            StatFs(path).availableBytes
        } catch (_: Exception) {
            -1L
        }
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
     */
    fun start(
        width: Int,
        height: Int,
        codecSetting: TimelapseCodec,
        filePrefix: String
    ): Surface? {
        if (isRunning) return inputSurface
        require(width > 0 && height > 0) { "Timelapse dimensions must be positive" }
        val evenWidth = width - (width % 2)
        val evenHeight = height - (height % 2)
        fatalError = null
        framesEncoded.set(0L)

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
     */
    fun stop(): Uri? {
        val localCodec = codec
        val localMuxer = muxer
        val uri = outputUri
        if (localCodec == null || localMuxer == null) {
            clearState()
            return null
        }
        try {
            try { localCodec.signalEndOfInputStream() } catch (error: Exception) {
                AppLog.w("TimelapseEngine", "signalEndOfInputStream failed", error)
            }
            // The drain thread exits on EOS. Long timelapses have few frames,
            // so this is normally immediate; the bound only guards a wedged codec.
            drainThread?.join(10_000L)
            if (drainThread?.isAlive == true) {
                fatalError = "Timelapse encoder did not finish"
                drainRunning.set(false)
                drainThread?.join(2_000L)
            }
        } finally {
            try { localCodec.stop() } catch (_: Exception) {}
            try { localCodec.release() } catch (_: Exception) {}
            // drainLoop owns muxer.stop()/release() after EOS.
            try { inputSurface?.release() } catch (_: Exception) {}
            try { outputPfd?.close() } catch (_: Exception) {}
            clearState()
        }

        if (uri == null || fatalError != null || framesEncoded.get() <= 0L) {
            uri?.let { try { context.contentResolver.delete(it, null, null) } catch (_: Exception) {} }
            return null
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                context.contentResolver.update(uri, values, null, null)
            }
            uri
        } catch (error: Exception) {
            AppLog.e("TimelapseEngine", "Could not publish timelapse", error)
            try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            null
        }
    }

    private fun drainLoop(localCodec: MediaCodec, localMuxer: MediaMuxer) {
        val info = MediaCodec.BufferInfo()
        var trackIndex = -1
        var muxerStarted = false
        try {
            while (drainRunning.get()) {
                val outputIndex = localCodec.dequeueOutputBuffer(info, 10_000L)
                when {
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (muxerStarted) throw IllegalStateException("Timelapse format changed twice")
                        trackIndex = localMuxer.addTrack(localCodec.outputFormat)
                        localMuxer.start()
                        muxerStarted = true
                    }
                    outputIndex >= 0 -> {
                        val buffer: ByteBuffer? = localCodec.getOutputBuffer(outputIndex)
                        if (buffer != null && info.size > 0 && muxerStarted) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            // BufferInfo PTS is in microseconds, derived by the
                            // codec from eglPresentationTimeANDROID nanoseconds.
                            localMuxer.writeSampleData(trackIndex, buffer, info)
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                framesEncoded.incrementAndGet()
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
                try { localMuxer.stop() } catch (error: Exception) {
                    if (fatalError == null) fatalError = error.localizedMessage
                    AppLog.e("TimelapseEngine", "Timelapse muxer stop failed", error)
                }
            } else if (fatalError == null) {
                fatalError = "Timelapse encoder produced no format"
            }
            try { localMuxer.release() } catch (_: Exception) {}
        }
    }

    private fun clearState() {
        codec = null
        muxer = null
        inputSurface = null
        outputUri = null
        outputPfd = null
        drainThread = null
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
