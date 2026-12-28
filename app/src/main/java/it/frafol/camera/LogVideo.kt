package it.frafol.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.params.TonemapCurve
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.os.Build
import android.provider.MediaStore
import android.view.Surface
import it.frafol.camera.AppLog as Log
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/**
 * Video colour profile chosen in Settings > Video. This is not a capture
 * mode: it only changes how the normal Video pipeline records.
 *
 * [LOG10] is offered only when the whole real chain exists (API 33+,
 * DYNAMIC_RANGE_TEN_BIT + HLG10 on the camera, an HEVC Main10 encoder and a
 * 10-bit EGL config). [FLAT8] is the honest 8-bit fallback through a flat
 * Camera2 [TonemapCurve]; it is never labelled LOG.
 */
enum class VideoColorProfile(private val labelKey: String) {
    OFF("Off"),
    LOG10("LOG 10-bit"),
    FLAT8("Flat");

    val label: String get() = tr(labelKey)
}

/**
 * The documented Camera LOG curve and its paired Rec.709 LUT.
 *
 * Capture chain (LOG10): the camera delivers a BT.2020 HLG10 stream. The GL
 * shader linearizes HLG with the BT.2100 inverse OETF, then encodes the
 * scene-linear value x (nominal 0..1) with
 *
 *     y = 0.08 + 0.84 * ln(1 + 24x) / ln(25)
 *
 * Inverse:
 *
 *     x = (exp((y - 0.08) / 0.84 * ln(25)) - 1) / 24
 *
 * The file keeps BT.2020 primaries/matrix and limited range. Its transfer
 * tag is deliberately SDR video, never HLG: the code values are this log
 * curve, not an HLG signal. The .cube LUT maps those code values back
 * through the inverse curve, normalizes exposure on HLG diffuse white
 * (signal 0.75, scene-linear about 0.265) with a smooth highlight rolloff,
 * converts BT.2020 -> BT.709 primaries and applies Rec.709 gamma 2.4.
 * Without that normalization diffuse white displayed at only about 0.57
 * and 18% grey at about 0.28, which invited overexposure.
 */
object LogCurve {
    const val BLACK = 0.08
    const val WHITE = 0.92
    const val GAIN = 24.0
    const val LUT_FILE_NAME = "Camera_LOG_to_Rec709.cube"

    /** HLG diffuse-white signal; the exposure reference for the LUT. */
    const val HLG_DIFFUSE_WHITE_SIGNAL = 0.75

    /** Scene-linear value of HLG diffuse white: hlgInverse(0.75). */
    const val HLG_DIFFUSE_WHITE_LINEAR = 0.26496256

    /**
     * Highlight rolloff exponent. With f(z) = z / (1 + z^p)^(1/p),
     * diffuse white (z = 1 after normalization) maps to 0.80 linear
     * (about 0.91 display) while peak HLG (z about 3.77) approaches 1.
     */
    const val HIGHLIGHT_ROLLOFF_POWER = 3.1062837

    private val ln25 = ln(25.0)

    /** BT.2100 HLG inverse OETF: HLG signal E' -> scene-linear E. */
    fun hlgInverse(ePrime: Double): Double {
        val e = ePrime.coerceIn(0.0, 1.0)
        return if (e <= 0.5) {
            e * e / 3.0
        } else {
            (exp((e - 0.55991073) / 0.17883277) + 0.28466892) / 12.0
        }
    }

    /** BT.2100 HLG OETF: scene-linear E -> HLG signal E' (tests/preview). */
    fun hlgEncode(e: Double): Double {
        val x = e.coerceIn(0.0, 1.0)
        return if (x <= 1.0 / 12.0) {
            kotlin.math.sqrt(3.0 * x)
        } else {
            0.17883277 * ln(12.0 * x - 0.28466892) + 0.55991073
        }
    }

    fun logEncode(linear: Double): Double {
        val x = linear.coerceAtLeast(0.0)
        return BLACK + (WHITE - BLACK) * ln(1.0 + GAIN * x) / ln25
    }

    fun logDecode(code: Double): Double {
        val y = code.coerceIn(BLACK, WHITE)
        return (exp((y - BLACK) / (WHITE - BLACK) * ln25) - 1.0) / GAIN
    }

    fun rec709Encode(linear: Double): Double =
        linear.coerceIn(0.0, 1.0).pow(1.0 / 2.4)

    /** Linear BT.2020 -> linear BT.709 (D65), row-major. */
    val BT2020_TO_BT709 = doubleArrayOf(
        1.6604910, -0.5876411, -0.0728499,
        -0.1245505, 1.1328999, -0.0083494,
        -0.0181508, -0.1005789, 1.1187297
    )

    /**
     * Exposure normalization + highlight rolloff in scene-linear BT.2020.
     * Scales diffuse white to z = 1, then applies a luminance-preserving
     * soft shoulder so saturated highlights keep their hue ratios.
     * Mirrored exactly in the GL preview-LUT shader.
     */
    fun normalizeForRec709(r: Double, g: Double, b: Double): DoubleArray {
        val sr = r / HLG_DIFFUSE_WHITE_LINEAR
        val sg = g / HLG_DIFFUSE_WHITE_LINEAR
        val sb = b / HLG_DIFFUSE_WHITE_LINEAR
        val lum = 0.2627 * sr + 0.6780 * sg + 0.0593 * sb
        if (lum <= 1e-12) return doubleArrayOf(sr, sg, sb)
        val p = HIGHLIGHT_ROLLOFF_POWER
        val rolled = lum / (1.0 + lum.coerceAtLeast(0.0).pow(p)).pow(1.0 / p)
        val scale = rolled / lum
        return doubleArrayOf(sr * scale, sg * scale, sb * scale)
    }

    /** One LUT sample: LOG code values -> Rec.709 display values. */
    fun lutRgb(r: Double, g: Double, b: Double): DoubleArray {
        val normalized = normalizeForRec709(logDecode(r), logDecode(g), logDecode(b))
        val lr = normalized[0]
        val lg = normalized[1]
        val lb = normalized[2]
        val m = BT2020_TO_BT709
        return doubleArrayOf(
            rec709Encode(m[0] * lr + m[1] * lg + m[2] * lb),
            rec709Encode(m[3] * lr + m[4] * lg + m[5] * lb),
            rec709Encode(m[6] * lr + m[7] * lg + m[8] * lb)
        )
    }

    /** Paired .cube LUT (33^3 by default), exportable/shareable from Settings. */
    fun cubeText(size: Int = 33): String {
        require(size in 2..64) { "LUT size out of range" }
        val out = StringBuilder(size * size * size * 24)
        out.appendLine("TITLE \"Camera LOG to Rec.709\"")
        out.appendLine("# Camera LOG curve: y = 0.08 + 0.84 * ln(1 + 24x) / ln(25)")
        out.appendLine("# Input: BT.2020 primaries, limited range, log code values (not HLG)")
        out.appendLine("# Output: Rec.709 primaries, gamma 2.4")
        out.appendLine("# Exposure normalized on HLG diffuse white (signal 0.75) with highlight rolloff")
        out.appendLine("LUT_3D_SIZE $size")
        out.appendLine("DOMAIN_MIN 0.0 0.0 0.0")
        out.appendLine("DOMAIN_MAX 1.0 1.0 1.0")
        for (b in 0 until size) {
            for (g in 0 until size) {
                for (r in 0 until size) {
                    val rgb = lutRgb(
                        r.toDouble() / (size - 1),
                        g.toDouble() / (size - 1),
                        b.toDouble() / (size - 1)
                    )
                    out.appendLine(
                        String.format(Locale.US, "%.6f %.6f %.6f", rgb[0], rgb[1], rgb[2])
                    )
                }
            }
        }
        return out.toString()
    }

    /**
     * Flat 8-bit tonemap: lifted black, compressed highlights, monotonic.
     * y = 0.08 + 0.84 * x^0.55 over the HAL's curve-point budget.
     */
    fun flatTonemapPoints(maxPoints: Int): FloatArray {
        val n = maxPoints.coerceIn(2, 256)
        val points = FloatArray(n * 2)
        for (i in 0 until n) {
            val x = i.toDouble() / (n - 1)
            points[i * 2] = x.toFloat()
            points[i * 2 + 1] = (BLACK + (WHITE - BLACK) * x.pow(0.55)).toFloat()
        }
        return points
    }

    fun flatTonemapCurve(maxPoints: Int): TonemapCurve {
        val points = flatTonemapPoints(maxPoints)
        return TonemapCurve(points, points.copyOf(), points.copyOf())
    }
}

/** Real-support probes for LOG/Flat. Pure rules are unit-tested. */
object LogVideoSupport {
    private const val TAG = "LogVideoSupport"
    private val encoderCache = mutableMapOf<Triple<Int, Int, Int>, String?>()

    fun log10Rule(
        sdkInt: Int,
        hasTenBitCapability: Boolean,
        hasHlg10Profile: Boolean,
        hasHevcMain10Encoder: Boolean,
        hasEgl10Config: Boolean
    ): Boolean = sdkInt >= 33 && hasTenBitCapability && hasHlg10Profile &&
        hasHevcMain10Encoder && hasEgl10Config

    fun flatRule(hasContrastCurveMode: Boolean, maxCurvePoints: Int): Boolean =
        hasContrastCurveMode && maxCurvePoints >= 2

    /**
     * Name of an HEVC encoder that really advertises Main10 and the exact
     * size/rate, or null. A generic HEVC encoder is not enough.
     */
    fun findHevcMain10Encoder(width: Int, height: Int, fps: Int): String? {
        val key = Triple(width, height, fps)
        synchronized(encoderCache) {
            if (encoderCache.containsKey(key)) return encoderCache[key]
        }
        val found = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
                if (!info.isEncoder) return@firstOrNull false
                val caps = try {
                    info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                } catch (_: Exception) {
                    return@firstOrNull false
                }
                val main10 = caps.profileLevels.any {
                    it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                }
                main10 && caps.videoCapabilities?.areSizeAndRateSupported(
                    width, height, fps.toDouble()
                ) == true
            }?.name
        } catch (e: Exception) {
            Log.w(TAG, "HEVC Main10 probe failed", e)
            null
        }
        synchronized(encoderCache) { encoderCache[key] = found }
        return found
    }

    fun supportsHevcMain10(width: Int, height: Int, fps: Int): Boolean =
        findHevcMain10Encoder(width, height, fps) != null

    /**
     * Exact encoder dimensions the LOG recorder configures. Recording is
     * portrait: width is the sensor stream height, height is the stream
     * width, or 4:3 of the width when that aspect is selected. Probing the
     * landscape stream size instead approved combinations (notably 4K and
     * 4:3 portrait) the encoder may not actually support.
     */
    fun encoderSizeFor(streamWidth: Int, streamHeight: Int, aspect43: Boolean): Pair<Int, Int> {
        val width = streamHeight
        val height = if (aspect43) (width * 4 / 3) / 2 * 2 else streamWidth
        return width to height
    }

    fun encoderSizeForResolution(res: VideoRes, aspect43: Boolean): Pair<Int, Int> =
        when (res) {
            VideoRes.UHD_4K -> encoderSizeFor(3840, 2160, aspect43)
            VideoRes.FHD_1080 -> encoderSizeFor(1920, 1080, aspect43)
            VideoRes.HD_720 -> encoderSizeFor(1280, 720, aspect43)
        }

    /**
     * True when EGL offers a recordable RGB10_A2 window/pbuffer config for
     * OpenGL ES 3. The display is intentionally not terminated: this probe
     * must never tear down a display the GL pipeline may already use.
     */
    fun hasEgl10Config(): Boolean {
        return try {
            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return false
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) return false
            val attribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 10,
                EGL14.EGL_GREEN_SIZE, 10,
                EGL14.EGL_BLUE_SIZE, 10,
                EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_RENDERABLE_TYPE, 0x40, // EGL_OPENGL_ES3_BIT
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                0x3142, 1, // EGL_RECORDABLE_ANDROID
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) &&
                num[0] > 0 && configs[0] != null
        } catch (e: Exception) {
            Log.w(TAG, "EGL 10-bit probe failed", e)
            false
        }
    }
}

/**
 * LOG10 recorder: MediaCodec HEVC Main10 (input Surface, fed by the GL
 * pipeline) + optional AAC audio + MediaMuxer. MediaRecorder cannot be
 * asked for Main10 or for the colour metadata this profile promises, so
 * LOG never goes through it and never falls back to an 8-bit file.
 *
 * Metadata written on purpose: BT.2020 standard, limited range, SDR-video
 * transfer tag. The transfer tag is not HLG because the code values are
 * the Camera LOG curve (see [LogCurve]).
 */
class LogVideoRecorder(private val context: Context) {
    var error: String? = null
        private set

    /** Storage entered the safety margin or a drain failed; owner must stop and warn. */
    @Volatile var onStopRequested: ((String) -> Unit)? = null
    /** File could not be finalized but was kept in Gallery for recovery. */
    @Volatile var onUnplayableKept: (() -> Unit)? = null
    /**
     * Stop had to defer finalization because a drain/capture thread
     * outlived its join timeout; invoked with the published Uri once
     * the deferred muxer close actually saved the file.
     */
    @Volatile var onDeferredSaved: ((Uri) -> Unit)? = null
    private val stopStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var stopRequested = false
    private val samplesWritten = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var outputBaseName: String = "CAMERA_LOG"

    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null
    private var inputSurface: Surface? = null
    private var outputUri: Uri? = null
    private var outputPfd: android.os.ParcelFileDescriptor? = null

    private var videoDrainThread: Thread? = null
    private var audioDrainThread: Thread? = null
    private var audioCaptureThread: Thread? = null

    @Volatile private var draining = false
    @Volatile private var audioRunning = false
    private var startNs = 0L
    private var audioEnabled = false
    private var audioSampleRate = 48_000

    private val muxerLock = Any()
    private var videoTrack = -1
    private var audioTrack = -1
    private var muxerStarted = false
    private val pendingVideo = ArrayDeque<Pair<ByteArray, MediaCodec.BufferInfo>>()
    private val pendingAudio = ArrayDeque<Pair<ByteArray, MediaCodec.BufferInfo>>()

    fun start(
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
        audio: Boolean,
        settings: CameraSettingsState?
    ): Surface? {
        error = null
        stopRequested = false
        samplesWritten.set(0L)
        return try {
            // Probe the exact portrait dimensions configured below, never
            // the landscape transpose.
            val encoderName = LogVideoSupport.findHevcMain10Encoder(width, height, fps)
                ?: throw IllegalStateException("No HEVC Main10 encoder for ${width}x$height@$fps")

            val prefix = settings?.filePrefix?.videoPrefix ?: "CAMERA"
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(System.currentTimeMillis())
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "${prefix}_LOG_$stamp.mp4")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Camera")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            outputBaseName = "${prefix}_LOG_$stamp"
            val uri = context.contentResolver.insert(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values
            ) ?: throw IllegalStateException("MediaStore insert failed")
            outputUri = uri
            val pfd = context.contentResolver.openFileDescriptor(uri, "w")
                ?: throw IllegalStateException("MediaStore open failed")
            outputPfd = pfd

            val codec = MediaCodec.createByCodecName(encoderName)
            val caps = codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
            val clampedBitrate = caps.videoCapabilities?.bitrateRange?.clamp(bitrate) ?: bitrate
            val format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_HEVC, width, height
            ).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, clampedBitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
                }
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setInteger(
                    MediaFormat.KEY_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                )
                levelFor(caps, width, height, fps)?.let {
                    setInteger(MediaFormat.KEY_LEVEL, it)
                }
                // Coherent, documented metadata: BT.2020 primaries/matrix,
                // limited range, and explicitly NOT HLG transfer.
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            codec.start()
            videoCodec = codec
            inputSurface = surface

            muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            audioEnabled = audio && startAudio(settings)
            startNs = System.nanoTime()
            draining = true
            videoDrainThread = Thread({ drainVideo() }, "log-video-drain").apply { start() }
            if (audioEnabled) {
                audioDrainThread = Thread({ drainAudio() }, "log-audio-drain").apply { start() }
                audioCaptureThread = Thread({ captureAudio() }, "log-audio-capture").apply { start() }
            }
            Log.i(
                TAG,
                "LOG10 recording ${width}x$height@$fps encoder=$encoderName " +
                    "bitrate=$clampedBitrate audio=$audioEnabled"
            )
            surface
        } catch (e: Exception) {
            error = e.message
            Log.e(TAG, "LOG10 recorder start failed", e)
            abort()
            null
        }
    }

    private fun levelFor(
        caps: MediaCodecInfo.CodecCapabilities,
        width: Int,
        height: Int,
        fps: Int
    ): Int? {
        val levels = caps.profileLevels
            .filter { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 }
            .map { it.level }
        if (levels.isEmpty()) return null
        val pixels = width.toLong() * height
        val desired = when {
            pixels > 1920L * 1080 && fps > 30 ->
                MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
            pixels > 1920L * 1080 ->
                MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5
            fps > 30 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41
            else -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4
        }
        return levels.filter { it >= desired }.minOrNull() ?: levels.maxOrNull()
    }

    @SuppressLint("MissingPermission") // Main checks RECORD_AUDIO before enabling audio.
    private fun startAudio(settings: CameraSettingsState?): Boolean {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) return false
        return try {
            val sampleRate = (settings?.audioSampleRate ?: 48_000)
                .let { if (it in intArrayOf(44_100, 48_000)) it else 48_000 }
            audioSampleRate = sampleRate
            val channelConfig = AudioFormat.CHANNEL_IN_STEREO
            val minBuffer = AudioRecord.getMinBufferSize(
                sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuffer <= 0) return false
            val record = AudioRecord(
                settings?.audioSource?.source ?: MediaRecorder.AudioSource.CAMCORDER,
                sampleRate,
                channelConfig,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, sampleRate / 5)
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                return false
            }
            MicDevices.deviceFor(context, settings?.micDeviceId ?: -1)
                ?.let { record.setPreferredDevice(it) }
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2
            ).apply {
                setInteger(
                    MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC
                )
                setInteger(MediaFormat.KEY_BIT_RATE, settings?.audioBitrate ?: 192_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                codec.stop()
                codec.release()
                record.release()
                return false
            }
            audioCodec = codec
            audioRecord = record
            audioRunning = true
            true
        } catch (e: Exception) {
            Log.w(TAG, "LOG audio unavailable; recording video only", e)
            try { audioCodec?.release() } catch (_: Exception) {}
            try { audioRecord?.release() } catch (_: Exception) {}
            audioCodec = null
            audioRecord = null
            audioRunning = false
            false
        }
    }

    private fun captureAudio() {
        val record = audioRecord ?: return
        val codec = audioCodec ?: return
        val buffer = ByteArray(4096)
        while (audioRunning) {
            val read = try {
                record.read(buffer, 0, buffer.size)
            } catch (_: Exception) {
                break
            }
            if (read <= 0) {
                if (!audioRunning) break
                continue
            }
            val chunkUs = read.toLong() * 1_000_000L / (audioSampleRate.toLong() * 2 * 2)
            val ptsUs = ((System.nanoTime() - startNs) / 1_000L - chunkUs)
                .coerceAtLeast(0L)
            try {
                val index = codec.dequeueInputBuffer(10_000)
                if (index >= 0) {
                    val input = codec.getInputBuffer(index)
                    if (input != null) {
                        input.clear()
                        input.put(buffer, 0, read)
                        codec.queueInputBuffer(index, 0, read, ptsUs, 0)
                    }
                }
            } catch (e: Exception) {
                if (audioRunning) Log.w(TAG, "LOG audio encode failed", e)
                break
            }
        }
        try {
            val index = codec.dequeueInputBuffer(100_000)
            if (index >= 0) {
                codec.queueInputBuffer(
                    index, 0, 0,
                    ((System.nanoTime() - startNs) / 1_000L).coerceAtLeast(0L),
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
            }
        } catch (_: Exception) {}
    }

    /** Asks the owner to stop through the normal path, once, with a reason key. */
    private fun requestStop(reasonKey: String) {
        if (stopRequested) return
        stopRequested = true
        try { onStopRequested?.invoke(reasonKey) } catch (_: Exception) {}
    }

    private fun drainVideo() {
        val codec = videoCodec ?: return
        val info = MediaCodec.BufferInfo()
        var lastPtsUs = -1L
        var nextStorageCheckNs = System.nanoTime() + 2_000_000_000L
        try {
            while (draining) {
                // MediaMuxer has no max-file-size. Past 4 GB is safe
                // here specifically: LOG10 is gated to API 33+, and AOSP
                // MPEG4Writer has used 64-bit offsets since Android 11
                // (API 30), so storage is the only ceiling. (Timelapse,
                // which runs on API 28/29 too, segments instead.) Stop
                // gracefully inside the safety margin instead of failing
                // a muxer write on a full disk.
                if (System.nanoTime() >= nextStorageCheckNs) {
                    nextStorageCheckNs = System.nanoTime() + 2_000_000_000L
                    if (VideoRecordingPolicy.shouldStopForStorage(
                            RecordingStorage.freeBytes()
                        )
                    ) {
                        error = "storage ran out"
                        requestStop("storage ran out")
                    }
                }
                val index = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val out = codec.outputFormat
                        val profile = if (out.containsKey(MediaFormat.KEY_PROFILE)) {
                            out.getInteger(MediaFormat.KEY_PROFILE)
                        } else null
                        Log.i(TAG, "LOG10 encoder output format: $out")
                        if (profile != null &&
                            profile != MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                        ) {
                            error = "Encoder did not produce HEVC Main10 (profile=$profile)"
                            Log.e(TAG, error ?: "Main10 verification failed")
                        }
                        synchronized(muxerLock) {
                            if (videoTrack < 0) {
                                videoTrack = muxer?.addTrack(out) ?: -1
                                tryStartMuxerLocked()
                            }
                        }
                    }
                    index >= 0 -> {
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null && info.size > 0 &&
                            info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                        ) {
                            val bytes = ByteArray(info.size)
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            buffer.get(bytes)
                            var ptsUs = info.presentationTimeUs - startNs / 1_000L
                            if (ptsUs <= lastPtsUs) ptsUs = lastPtsUs + 1
                            lastPtsUs = ptsUs
                            val copy = MediaCodec.BufferInfo().apply {
                                set(0, bytes.size, ptsUs, info.flags)
                            }
                            writeOrQueue(video = true, bytes, copy)
                        }
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        codec.releaseOutputBuffer(index, false)
                        if (eos) break
                    }
                }
            }
        } catch (e: Exception) {
            if (draining) {
                error = e.message
                Log.e(TAG, "LOG10 video drain failed", e)
                requestStop("recorder error")
            }
        }
    }

    private fun drainAudio() {
        val codec = audioCodec ?: return
        val info = MediaCodec.BufferInfo()
        var lastPtsUs = -1L
        try {
            while (draining) {
                val index = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(muxerLock) {
                            if (audioTrack < 0) {
                                audioTrack = muxer?.addTrack(codec.outputFormat) ?: -1
                                tryStartMuxerLocked()
                            }
                        }
                    }
                    index >= 0 -> {
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null && info.size > 0 &&
                            info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                        ) {
                            val bytes = ByteArray(info.size)
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            buffer.get(bytes)
                            var ptsUs = info.presentationTimeUs.coerceAtLeast(0L)
                            if (ptsUs <= lastPtsUs) ptsUs = lastPtsUs + 1
                            lastPtsUs = ptsUs
                            val copy = MediaCodec.BufferInfo().apply {
                                set(0, bytes.size, ptsUs, info.flags)
                            }
                            writeOrQueue(video = false, bytes, copy)
                        }
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        codec.releaseOutputBuffer(index, false)
                        if (eos) break
                    }
                }
            }
        } catch (e: Exception) {
            if (draining) {
                if (error == null) error = e.message
                Log.w(TAG, "LOG audio drain failed", e)
                requestStop("recorder error")
            }
        }
    }

    private fun tryStartMuxerLocked() {
        val m = muxer ?: return
        if (muxerStarted || videoTrack < 0) return
        if (audioEnabled && audioTrack < 0) return
        m.start()
        muxerStarted = true
        while (pendingVideo.isNotEmpty()) {
            val (bytes, info) = pendingVideo.removeFirst()
            m.writeSampleData(videoTrack, ByteBuffer.wrap(bytes), info)
            samplesWritten.incrementAndGet()
        }
        if (audioTrack >= 0) {
            while (pendingAudio.isNotEmpty()) {
                val (bytes, info) = pendingAudio.removeFirst()
                m.writeSampleData(audioTrack, ByteBuffer.wrap(bytes), info)
                samplesWritten.incrementAndGet()
            }
        }
    }

    private fun writeOrQueue(video: Boolean, bytes: ByteArray, info: MediaCodec.BufferInfo) {
        synchronized(muxerLock) {
            val m = muxer ?: return
            if (!muxerStarted) {
                val queue = if (video) pendingVideo else pendingAudio
                if (queue.size < 600) queue.addLast(bytes to info)
                return
            }
            val track = if (video) videoTrack else audioTrack
            if (track >= 0) {
                m.writeSampleData(track, ByteBuffer.wrap(bytes), info)
                samplesWritten.incrementAndGet()
            }
        }
    }

    fun stop(): Uri? {
        if (!stopStarted.compareAndSet(false, true)) return null
        audioRunning = false
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioCaptureThread?.join(700) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try { videoCodec?.signalEndOfInputStream() } catch (e: Exception) {
            // EOS failure alone must not delete a long recording: if the
            // muxer still closes cleanly below, the file is published.
            if (error == null) error = e.message
            Log.w(TAG, "LOG10 EOS failed", e)
        }
        try { videoDrainThread?.join(3_000) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try { audioDrainThread?.join(1_500) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        val liveThreads = listOfNotNull(
            videoDrainThread, audioDrainThread, audioCaptureThread
        ).filter { it.isAlive && it !== Thread.currentThread() }
        if (liveThreads.isNotEmpty()) {
            // Never stop/release the muxer, codecs or AudioRecord under
            // threads still using them. Ownership of finalization moves
            // to a reaper that joins them first; draining stays on so
            // EOS samples are still written before the muxer closes.
            Log.w(
                TAG,
                "LOG10 drain/capture threads still alive; deferring finalization"
            )
            Thread({
                liveThreads.forEach { thread ->
                    var interrupted = false
                    while (thread.isAlive) {
                        try {
                            thread.join()
                        } catch (_: InterruptedException) {
                            interrupted = true
                        }
                    }
                    if (interrupted) Thread.currentThread().interrupt()
                }
                finalizeStop(deferred = true)
            }, "log-finalize-reaper").apply { isDaemon = true; start() }
            return null
        }
        return finalizeStop(deferred = false)
    }

    /** Muxer close + release + publish; only with all threads dead. */
    private fun finalizeStop(deferred: Boolean): Uri? {
        draining = false
        var muxerClosedCleanly = false
        synchronized(muxerLock) {
            if (muxerStarted) {
                try {
                    muxer?.stop()
                    muxerClosedCleanly = true
                } catch (e: Exception) {
                    Log.w(TAG, "LOG10 muxer stop failed", e)
                }
            }
        }
        releaseCodecs()
        val uri = outputUri
        val size = try { outputPfd?.statSize ?: 0L } catch (_: Exception) { 0L }
        try { outputPfd?.close() } catch (_: Exception) {}
        outputPfd = null
        outputUri = null
        if (uri == null) return null
        val publishable = VideoRecordingPolicy.isMuxerRecordingPublishable(
            samplesWritten.get(), muxerClosedCleanly
        )
        val saved = when {
            publishable -> {
                if (error != null) {
                    Log.w(TAG, "LOG10 published despite recorded error: $error")
                }
                try { RecordingStorage.publish(context, uri) } catch (_: Exception) {}
                uri
            }
            // Muxer did not close cleanly: keep the file only if a
            // retriever can actually play it, otherwise quarantine it
            // for recovery instead of deleting a long recording or
            // claiming it was saved.
            RecordingStorage.isPlayable(context, uri) -> {
                try { RecordingStorage.publish(context, uri) } catch (_: Exception) {}
                uri
            }
            size > 0L -> {
                RecordingStorage.quarantine(context, uri, outputBaseName)
                try { onUnplayableKept?.invoke() } catch (_: Exception) {}
                null
            }
            else -> {
                try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                null
            }
        }
        if (deferred && saved != null) {
            try { onDeferredSaved?.invoke(saved) } catch (_: Exception) {}
        }
        return saved
    }

    private fun releaseCodecs() {
        try { inputSurface?.release() } catch (_: Exception) {}
        inputSurface = null
        try { videoCodec?.stop() } catch (_: Exception) {}
        try { videoCodec?.release() } catch (_: Exception) {}
        videoCodec = null
        try { audioCodec?.stop() } catch (_: Exception) {}
        try { audioCodec?.release() } catch (_: Exception) {}
        audioCodec = null
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        try { muxer?.release() } catch (_: Exception) {}
        muxer = null
    }

    private fun abort() {
        draining = false
        audioRunning = false
        try { audioRecord?.stop() } catch (_: Exception) {}
        val liveThreads = listOfNotNull(
            videoDrainThread, audioDrainThread, audioCaptureThread
        ).filter { it.isAlive && it !== Thread.currentThread() }
        val cleanup = {
            releaseCodecs()
            try { outputPfd?.close() } catch (_: Exception) {}
            outputPfd = null
            outputUri?.let {
                try { context.contentResolver.delete(it, null, null) } catch (_: Exception) {}
            }
            outputUri = null
        }
        if (liveThreads.isEmpty()) {
            cleanup()
        } else {
            // Same ownership rule as stop(): release/delete only after
            // the threads using the codecs/muxer have terminated.
            Thread({
                liveThreads.forEach { thread ->
                    var interrupted = false
                    while (thread.isAlive) {
                        try {
                            thread.join()
                        } catch (_: InterruptedException) {
                            interrupted = true
                        }
                    }
                    if (interrupted) Thread.currentThread().interrupt()
                }
                cleanup()
            }, "log-abort-reaper").apply { isDaemon = true; start() }
        }
    }

    companion object {
        private const val TAG = "LogVideoRecorder"
    }
}
