package it.frafol.camera

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Size
import android.view.Surface
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.app.NotificationManagerCompat
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Slow-motion capture rate; playback is always 30 fps, so 120 = 4x, 240 = 8x. */
enum class SlowMotionRate(val fps: Int) {
    FPS_120(120), FPS_240(240);
    val slowFactor: Int get() = fps / SlowMotionMath.PLAYBACK_FPS
    val label: String get() = "$fps fps"
}

/** Pure slow-motion math: retiming, frame counts, drops, interpolation plan. */
object SlowMotionMath {
    const val PLAYBACK_FPS = 30
    const val MAX_CLIP_SECONDS = 10

    /** Output PTS (us) for an input PTS (us): ptsOut = (ptsIn - first) * capture / 30. */
    fun retimeUs(ptsInUs: Long, firstPtsUs: Long, captureFps: Int): Long =
        ((ptsInUs - firstPtsUs).coerceAtLeast(0L) * captureFps) / PLAYBACK_FPS

    fun outputDurationUs(capturedSeconds: Double, captureFps: Int): Long =
        (capturedSeconds * 1_000_000.0 * captureFps / PLAYBACK_FPS).toLong()

    fun expectedFrames(capturedSeconds: Double, captureFps: Int): Long =
        (capturedSeconds * captureFps).roundToInt().toLong()

    /** Dropped share measured from sensor timestamps against the fixed interval. */
    fun droppedPercent(timestampsNs: List<Long>, captureFps: Int): Double {
        if (timestampsNs.size < 2) return 0.0
        val interval = 1_000_000_000.0 / captureFps
        var expected = 0L
        for (i in 1 until timestampsNs.size) {
            val gap = (timestampsNs[i] - timestampsNs[i - 1]).toDouble()
            if (gap > 0) expected += max(1L, (gap / interval).roundToInt().toLong())
        }
        if (expected <= 0L) return 0.0
        val received = (timestampsNs.size - 1).toLong()
        return ((expected - received).coerceAtLeast(0L) * 100.0) / expected
    }

    /**
     * Interpolation plan when native high speed is unavailable: capture at
     * 60 fps (or 30) and interpolate 2x/4x. Returns (captureFps, factor),
     * preferring the highest real capture rate, or null if impossible.
     */
    fun interpolationPlan(targetFps: Int, supports60: Boolean, supports30: Boolean): Pair<Int, Int>? {
        if (supports60 && targetFps % 60 == 0 && targetFps / 60 in 2..4) return 60 to targetFps / 60
        if (supports30 && targetFps % 30 == 0 && targetFps / 30 in 2..4) return 30 to targetFps / 30
        if (supports60 && targetFps == 240) return 60 to 4
        return null
    }

    /**
     * Interpolation plan from the fps the session actually negotiated.
     * Factor is target/actual (2x..8x: 240 from a real 30 fps session is
     * 8x), or null when the ratio is not a whole factor.
     */
    fun planForActualFps(targetFps: Int, actualFps: Int): Pair<Int, Int>? {
        if (actualFps <= 0 || targetFps % actualFps != 0) return null
        val factor = targetFps / actualFps
        return if (factor in 2..8) actualFps to factor else null
    }

    /** Intermediate positions for a factor: 4x -> t = 0.25 / 0.5 / 0.75. */
    fun intermediateTimes(factor: Int): List<Float> =
        (1 until factor).map { it.toFloat() / factor }

    /** Mean absolute luma difference 0..1 between two same-size ARGB frames. */
    fun frameDifference(a: IntArray, b: IntArray): Double {
        val n = min(a.size, b.size)
        if (n == 0) return 1.0
        var sum = 0L
        var i = 0
        while (i < n) {
            val pa = a[i]; val pb = b[i]
            sum += abs(((pa shr 16) and 0xFF) - ((pb shr 16) and 0xFF)) +
                abs(((pa shr 8) and 0xFF) - ((pb shr 8) and 0xFF)) +
                abs((pa and 0xFF) - (pb and 0xFF))
            i += 7 // sample: scene-cut detection does not need every pixel
        }
        val samples = (n + 6) / 7
        return sum.toDouble() / (samples * 3.0 * 255.0)
    }

    /** Scene cut or motion too large to invent: duplicate/blend instead. */
    fun shouldBlendInsteadOfInvent(diff: Double): Boolean = diff > 0.28
}


/**
 * Pure ARGB -> YUV420 conversion and colour sanity checks for the
 * interpolation encoder. Kept Android-free so stride handling is unit
 * tested: a flexible YUV image may be padded or semi-planar, and writing
 * chroma at the wrong offset leaves U/V at zero, which decodes as a
 * solid green video even though every source frame was fine.
 */
object SlowMotionColor {
    /** One encoder image plane: absolute byte offset of pixel (0,0). */
    class Plane(
        val buffer: ByteBuffer,
        val rowStride: Int,
        val pixelStride: Int,
        val offset: Int = 0
    )

    data class MeanRgb(val r: Double, val g: Double, val b: Double) {
        val greenDominance: Double get() = g - max(r, b)
        fun distanceTo(other: MeanRgb): Double =
            (abs(r - other.r) + abs(g - other.g) + abs(b - other.b)) / 3.0
    }

    fun meanRgb(pixels: IntArray): MeanRgb {
        if (pixels.isEmpty()) return MeanRgb(0.0, 0.0, 0.0)
        var r = 0L; var g = 0L; var b = 0L; var n = 0
        var i = 0
        while (i < pixels.size) {
            val px = pixels[i]
            r += (px shr 16) and 0xFF; g += (px shr 8) and 0xFF; b += px and 0xFF; n++
            i += 7
        }
        return MeanRgb(r.toDouble() / n, g.toDouble() / n, b.toDouble() / n)
    }

    /**
     * True when [candidate] turned into the flat green produced by zeroed
     * chroma while [reference] (the source frames) was not green. A real
     * green scene is not rejected: its reference is green too.
     */
    fun looksLikeZeroChromaGreen(candidate: MeanRgb, reference: MeanRgb): Boolean =
        candidate.greenDominance > 45.0 &&
            candidate.g > 70.0 &&
            reference.greenDominance < 25.0 &&
            candidate.distanceTo(reference) > 45.0

    /** BT.709 limited-range Y, U, V for one ARGB pixel. */
    fun yuv709(px: Int): IntArray {
        val r = (px shr 16) and 0xFF
        val g = (px shr 8) and 0xFF
        val b = px and 0xFF
        return intArrayOf(
            (((47 * r + 157 * g + 16 * b + 128) shr 8) + 16).coerceIn(16, 235),
            (((-26 * r - 86 * g + 112 * b + 128) shr 8) + 128).coerceIn(16, 240),
            (((112 * r - 102 * g - 10 * b + 128) shr 8) + 128).coerceIn(16, 240)
        )
    }

    /**
     * Writes every row of Y, U and V honouring row/pixel stride and the
     * plane offset (crop origin). Returns false instead of writing a
     * partial frame when a plane cannot hold the image.
     */
    fun writePlanes(pixels: IntArray, w: Int, h: Int, planes: List<Plane>): Boolean {
        if (w <= 0 || h <= 0 || pixels.size < w * h || planes.size < 3) return false
        fun fits(plane: Plane, pw: Int, ph: Int): Boolean =
            plane.rowStride > 0 && plane.pixelStride > 0 && plane.offset >= 0 &&
                plane.offset + (ph - 1) * plane.rowStride + (pw - 1) * plane.pixelStride <
                plane.buffer.capacity()
        val yPlane = planes[0]
        if (!fits(yPlane, w, h) || !fits(planes[1], w / 2, h / 2) ||
            !fits(planes[2], w / 2, h / 2)
        ) return false
        // Absolute put() indexes from the start of the buffer, never from
        // a previously set position: the row offset must be in the index.
        for (y in 0 until h) {
            val rowStart = yPlane.offset + y * yPlane.rowStride
            for (x in 0 until w) {
                yPlane.buffer.put(
                    rowStart + x * yPlane.pixelStride,
                    yuv709(pixels[y * w + x])[0].toByte()
                )
            }
        }
        for (planeIndex in 1..2) {
            val plane = planes[planeIndex]
            var chromaY = 0
            var y = 0
            while (y < h) {
                val rowStart = plane.offset + chromaY * plane.rowStride
                var chromaX = 0
                var x = 0
                while (x < w) {
                    plane.buffer.put(
                        rowStart + chromaX * plane.pixelStride,
                        yuv709(pixels[y * w + x])[planeIndex].toByte()
                    )
                    x += 2; chromaX++
                }
                y += 2; chromaY++
            }
        }
        return true
    }

    /** Planar I420 fallback for encoders without an input Image. */
    fun writeI420(pixels: IntArray, w: Int, h: Int, out: ByteBuffer): Boolean {
        val ySize = w * h
        val uvSize = ySize / 4
        if (w <= 0 || h <= 0 || pixels.size < ySize ||
            out.capacity() < ySize + uvSize * 2
        ) return false
        val data = ByteArray(ySize + uvSize * 2)
        for (i in 0 until ySize) data[i] = yuv709(pixels[i])[0].toByte()
        var uvIndex = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val yuv = yuv709(pixels[y * w + x])
                data[ySize + uvIndex] = yuv[1].toByte()
                data[ySize + uvSize + uvIndex] = yuv[2].toByte()
                uvIndex++; x += 2
            }
            y += 2
        }
        out.clear()
        out.put(data)
        return true
    }
}

/** One native high-speed format the HAL really exposes. */
data class SlowMotionFormat(val cameraId: String, val size: Size, val fps: Int)

/**
 * Probe native slow motion: only fixed [fps, fps] high-speed ranges on a
 * camera with CONSTRAINED_HIGH_SPEED_VIDEO. Anything else falls back to
 * interpolation, never to a faked native label.
 */
fun probeSlowMotionFormats(context: Context, cameraIds: Collection<String>): List<SlowMotionFormat> {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return emptyList()
    val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    val out = mutableListOf<SlowMotionFormat>()
    for (id in cameraIds) {
        try {
            val c = manager.getCameraCharacteristics(id)
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: continue
            if (CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO !in caps) continue
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            for (size in map.highSpeedVideoSizes ?: emptyArray()) {
                for (range in map.getHighSpeedVideoFpsRangesFor(size)) {
                    if (range.lower == range.upper && range.upper in intArrayOf(120, 240)) {
                        out += SlowMotionFormat(id, size, range.upper)
                    }
                }
            }
        } catch (_: Exception) {
        }
    }
    return out.distinct().sortedWith(
        compareByDescending<SlowMotionFormat> { it.fps }
            .thenByDescending { it.size.width.toLong() * it.size.height }
    )
}

/**
 * MediaCodec (input Surface) + MediaMuxer slow-motion encoder, no audio.
 * Native mode retimes PTS by captureFps/30 while draining, so the MP4 is a
 * true 30 fps file 4x/8x longer. Original mode (interpolation fallback)
 * keeps real-time PTS at the capture rate and is saved first, untouched.
 */
class SlowMotionEngine(private val context: Context) {
    var error: String? = null
        private set
    @Volatile var framesWritten: Long = 0L
        private set

    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var inputSurface: Surface? = null
    private var drainThread: Thread? = null
    @Volatile private var draining = false
    private var outputUri: Uri? = null
    private var outputPfd: android.os.ParcelFileDescriptor? = null
    private var captureFps = 120
    private var orientationHintDegrees = 0
    private var retime = true
    private var label = "Native"

    fun start(
        width: Int,
        height: Int,
        captureFps: Int,
        retimeTo30: Boolean,
        nativeLabel: Boolean,
        orientationHintDegrees: Int = 0
    ): Surface? {
        error = null
        framesWritten = 0L
        this.captureFps = captureFps
        this.orientationHintDegrees = ((orientationHintDegrees % 360) + 360) % 360
        this.retime = retimeTo30
        this.label = if (nativeLabel) "Native" else "Interpolated"
        return try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(System.currentTimeMillis())
            val name = "SLOWMO_${captureFps}fps_${label}_$stamp"
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.mp4")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Camera")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert failed")
            val pfd = context.contentResolver.openFileDescriptor(uri, "w")
                ?: throw IllegalStateException("MediaStore open failed")
            outputUri = uri
            outputPfd = pfd

            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                // Adequate bitrate for high frame rates: ~0.25 bit/px/frame at capture rate.
                val bitrate = (width.toLong() * height * captureFps / 4)
                    .coerceIn(8_000_000L, 100_000_000L).toInt()
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, SlowMotionMath.PLAYBACK_FPS)
                // writeYuv420 converts to BT.709 limited range; say so, or
                // players guess a matrix/range for the interpolated file.
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    setInteger(MediaFormat.KEY_CAPTURE_RATE, captureFps)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    setInteger(MediaFormat.KEY_OPERATING_RATE, captureFps)
                }
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = c.createInputSurface()
            c.start()
            codec = c
            inputSurface = surface
            muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            // Native high-speed frames are sensor-oriented; the hint keeps
            // portrait clips upright in players (fallback GL frames are
            // already upright and pass 0).
            muxer!!.setOrientationHint(this.orientationHintDegrees)
            draining = true
            drainThread = Thread({ drainLoop() }, "slowmo-drain").apply { start() }
            surface
        } catch (e: Exception) {
            error = e.message
            abort()
            null
        }
    }

    private fun drainLoop() {
        val c = codec ?: return
        val m = muxer ?: return
        val info = MediaCodec.BufferInfo()
        var track = -1
        var muxerStarted = false
        var firstPtsUs = -1L
        var lastOutUs = -1L
        try {
            while (draining) {
                val index = c.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = m.addTrack(c.outputFormat)
                        m.start()
                        muxerStarted = true
                    }
                    index >= 0 -> {
                        val buffer: ByteBuffer? = c.getOutputBuffer(index)
                        if (buffer != null && info.size > 0 && muxerStarted) {
                            if (firstPtsUs < 0L) firstPtsUs = info.presentationTimeUs
                            val outUs = if (retime) {
                                SlowMotionMath.retimeUs(info.presentationTimeUs, firstPtsUs, captureFps)
                            } else {
                                (info.presentationTimeUs - firstPtsUs).coerceAtLeast(0L)
                            }
                            // Muxer needs strictly increasing PTS.
                            val safeUs = max(outUs, lastOutUs + 1)
                            lastOutUs = safeUs
                            val outInfo = MediaCodec.BufferInfo().apply {
                                set(info.offset, info.size, safeUs, info.flags)
                            }
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            m.writeSampleData(track, buffer, outInfo)
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) framesWritten++
                        }
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        c.releaseOutputBuffer(index, false)
                        if (eos) break
                    }
                }
            }
        } catch (e: Exception) {
            error = e.message
        }
    }

    /** Stop and finalize; returns the saved Uri or null. */
    fun stop(): Uri? {
        // EOS first, while the drain thread is still running: clearing the
        // flag first lost the last frames the encoder had not emitted yet.
        // The drain loop exits on the EOS output buffer.
        try { codec?.signalEndOfInputStream() } catch (_: Exception) {}
        val deadline = System.currentTimeMillis() + 3_000
        while (drainThread?.isAlive == true && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        draining = false
        try { drainThread?.interrupt() } catch (_: Exception) {}
        var ok = framesWritten > 0
        try { codec?.stop() } catch (_: Exception) { ok = false }
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        try { inputSurface?.release() } catch (_: Exception) {}
        inputSurface = null
        try { muxer?.stop() } catch (_: Exception) { ok = false }
        try { muxer?.release() } catch (_: Exception) {}
        muxer = null
        try { outputPfd?.close() } catch (_: Exception) {}
        outputPfd = null
        val uri = outputUri
        outputUri = null
        if (uri != null) {
            try {
                if (ok) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val v = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                        context.contentResolver.update(uri, v, null, null)
                    }
                } else {
                    context.contentResolver.delete(uri, null, null)
                }
            } catch (_: Exception) {}
        }
        return if (ok) uri else null
    }

    private fun abort() {
        draining = false
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        try { muxer?.release() } catch (_: Exception) {}
        muxer = null
        try { outputPfd?.close() } catch (_: Exception) {}
        outputPfd = null
        outputUri?.let { try { context.contentResolver.delete(it, null, null) } catch (_: Exception) {} }
        outputUri = null
    }
}

/**
 * Frame interpolation for the non-native slow-motion fallback.
 *
 * Preferred: RIFE 4.25 lite (Practical-RIFE by hzwer, MIT code and weights)
 * as ONNX, downloaded on first use (22,677,513 bytes) and verified against
 * its published SHA-256 before any session opens. ONNX Runtime is already
 * in the project (portrait/denoise); NNAPI is tried first, XNNPACK/CPU is
 * the fallback. Flow runs at reduced resolution, composition at up to
 * 1080p. If the model cannot download or load, a classical block-matching
 * optical-flow warp runs instead, so the feature never hard-fails offline.
 * Scene cuts / huge motion blend or duplicate instead of inventing.
 */
object FrameInterpolator {
    const val MODEL_URL =
        "https://huggingface.co/t9749/rife-4.25-lite-onnx/resolve/main/rife_v425lite.onnx"
    const val MODEL_SHA256 = "702802d0862ab78f2d72133c6bc3768e7e89b81756f7cd51d1055a2fe3d06577"
    const val MODEL_BYTES = 22_677_513L
    private const val WORK_W = 640
    private const val WORK_H = 384 // multiple of 64, as the model requires

    fun modelFile(context: Context) = File(context.filesDir, "slowmo/rife_v425lite.onnx")

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Download + verify the model; returns the file or null (classical fallback). */
    fun ensureModel(
        context: Context,
        isCancelled: () -> Boolean = { false },
        onProgress: (Float) -> Unit
    ): File? {
        val file = modelFile(context)
        if (file.exists() && file.length() == MODEL_BYTES && sha256(file) == MODEL_SHA256) return file
        var connection: HttpURLConnection? = null
        var part: File? = null
        return try {
            if (isCancelled()) return null
            file.parentFile?.mkdirs()
            part = File(file.parentFile, file.name + ".part")
            connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
            }
            connection.inputStream.use { input ->
                FileOutputStream(part).use { output ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        // Cancel must stop the download, not only the
                        // interpolation loop after it: the caller then
                        // falls back to the classical algorithm.
                        if (isCancelled()) {
                            part.delete()
                            return null
                        }
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        done += n
                        onProgress((done.toFloat() / MODEL_BYTES).coerceIn(0f, 1f))
                    }
                }
            }
            if (isCancelled() || part.length() != MODEL_BYTES || sha256(part) != MODEL_SHA256) {
                part.delete()
                return null
            }
            if (file.exists()) file.delete()
            if (part.renameTo(file)) file else null
        } catch (error: Exception) {
            AppLog.e("SlowMotion", "model download failed; classical fallback", error)
            part?.delete()
            null
        } catch (error: OutOfMemoryError) {
            AppLog.e("SlowMotion", "model download out of memory; classical fallback", error)
            part?.delete()
            null
        } finally {
            try { connection?.disconnect() } catch (_: Exception) {}
        }
    }

    /** Classical block-matching flow warp at reduced resolution. */
    fun classicalInterpolate(a: Bitmap, b: Bitmap, t: Float): Bitmap {
        val w = WORK_W
        val h = WORK_H
        val sa = Bitmap.createScaledBitmap(a, w, h, true)
        val sb = Bitmap.createScaledBitmap(b, w, h, true)
        val pa = IntArray(w * h); val pb = IntArray(w * h)
        sa.getPixels(pa, 0, w, 0, 0, w, h)
        sb.getPixels(pb, 0, w, 0, 0, w, h)
        val diff = SlowMotionMath.frameDifference(pa, pb)
        val out = IntArray(w * h)
        if (SlowMotionMath.shouldBlendInsteadOfInvent(diff)) {
            for (i in out.indices) out[i] = blend(pa[i], pb[i], t)
        } else {
            // 16x16 blocks, search +-12 px: flow at reduced resolution,
            // backward warp from both frames, cross-faded by t.
            val block = 16
            val search = 12
            for (by in 0 until h step block) {
                for (bx in 0 until w step block) {
                    var bestDx = 0; var bestDy = 0; var bestCost = Long.MAX_VALUE
                    var dy = -search
                    while (dy <= search) {
                        var dx = -search
                        while (dx <= search) {
                            var cost = 0L
                            var y = 0
                            while (y < block && by + y < h) {
                                val sy = (by + y + dy).coerceIn(0, h - 1)
                                var x = 0
                                while (x < block && bx + x < w) {
                                    val sx = (bx + x + dx).coerceIn(0, w - 1)
                                    val ca = pa[(by + y) * w + bx + x]
                                    val cb = pb[sy * w + sx]
                                    cost += abs(((ca shr 16) and 0xFF) - ((cb shr 16) and 0xFF)) +
                                        abs(((ca shr 8) and 0xFF) - ((cb shr 8) and 0xFF)) +
                                        abs((ca and 0xFF) - (cb and 0xFF))
                                    x += 4
                                }
                                y += 4
                            }
                            if (cost < bestCost) { bestCost = cost; bestDx = dx; bestDy = dy }
                            dx += 2
                        }
                        dy += 2
                    }
                    for (y in 0 until block) {
                        val yy = by + y
                        if (yy >= h) break
                        for (x in 0 until block) {
                            val xx = bx + x
                            if (xx >= w) break
                            val ax = (xx - bestDx * t).roundToInt().coerceIn(0, w - 1)
                            val ay = (yy - bestDy * t).roundToInt().coerceIn(0, h - 1)
                            val bx2 = (xx + bestDx * (1f - t)).roundToInt().coerceIn(0, w - 1)
                            val by2 = (yy + bestDy * (1f - t)).roundToInt().coerceIn(0, h - 1)
                            out[yy * w + xx] = blend(pa[ay * w + ax], pb[by2 * w + bx2], t)
                        }
                    }
                }
            }
        }
        val small = Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
        return Bitmap.createScaledBitmap(small, a.width, a.height, true)
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        fun ch(shift: Int): Int {
            val ca = (a shr shift) and 0xFF
            val cb = (b shr shift) and 0xFF
            return (ca + (cb - ca) * t).roundToInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** RIFE session wrapper; null when the model/runtime cannot run here. */
    class RifeSession private constructor(
        private val env: OrtEnvironment,
        private val session: OrtSession
    ) : AutoCloseable {
        fun interpolate(a: Bitmap, b: Bitmap, t: Float): Bitmap? {
            val w = WORK_W; val h = WORK_H
            val sa = Bitmap.createScaledBitmap(a, w, h, true)
            val sb = Bitmap.createScaledBitmap(b, w, h, true)
            val pa = IntArray(w * h); val pb = IntArray(w * h)
            sa.getPixels(pa, 0, w, 0, 0, w, h)
            sb.getPixels(pb, 0, w, 0, 0, w, h)
            if (SlowMotionMath.shouldBlendInsteadOfInvent(SlowMotionMath.frameDifference(pa, pb))) {
                return classicalInterpolate(a, b, t)
            }
            fun tensor(pixels: IntArray): OnnxTensor {
                val data = FloatArray(3 * w * h)
                for (i in pixels.indices) {
                    data[i] = ((pixels[i] shr 16) and 0xFF) / 255f
                    data[w * h + i] = ((pixels[i] shr 8) and 0xFF) / 255f
                    data[2 * w * h + i] = (pixels[i] and 0xFF) / 255f
                }
                return OnnxTensor.createTensor(
                    env, FloatBuffer.wrap(data), longArrayOf(1, 3, h.toLong(), w.toLong())
                )
            }
            var ta: OnnxTensor? = null
            var tb: OnnxTensor? = null
            var tt: OnnxTensor? = null
            return try {
                ta = tensor(pa); tb = tensor(pb)
                tt = OnnxTensor.createTensor(
                    env, FloatBuffer.wrap(floatArrayOf(t)), longArrayOf(1, 1, 1, 1)
                )
                val result = session.run(mapOf("img0" to ta, "img1" to tb, "timestep" to tt))
                val out = result[0] as OnnxTensor
                val buf = out.floatBuffer
                val pixels = IntArray(w * h)
                for (i in pixels.indices) {
                    val r = (buf.get(i) * 255f).roundToInt().coerceIn(0, 255)
                    val g = (buf.get(w * h + i) * 255f).roundToInt().coerceIn(0, 255)
                    val bl = (buf.get(2 * w * h + i) * 255f).roundToInt().coerceIn(0, 255)
                    pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
                }
                result.close()
                val small = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
                Bitmap.createScaledBitmap(small, a.width, a.height, true)
            } catch (_: Exception) {
                null
            } finally {
                try { ta?.close() } catch (_: Exception) {}
                try { tb?.close() } catch (_: Exception) {}
                try { tt?.close() } catch (_: Exception) {}
            }
        }

        override fun close() {
            try { session.close() } catch (_: Exception) {}
        }

        companion object {
            fun open(model: File): RifeSession? {
                val env = OrtEnvironment.getEnvironment()
                // NNAPI first, then XNNPACK, then plain CPU.
                for (provider in listOf("nnapi", "xnnpack", "cpu")) {
                    try {
                        val options = OrtSession.SessionOptions()
                        when (provider) {
                            "nnapi" -> options.addNnapi()
                            "xnnpack" -> options.addXnnpack(emptyMap())
                        }
                        return RifeSession(env, env.createSession(model.absolutePath, options))
                    } catch (_: Exception) {
                    }
                }
                return null
            }
        }
    }
}

/**
 * Pure progress policy for the system Live Update. Kept separate from the
 * notification builder so throttling and ETA behaviour are unit-testable.
 */
object SlowMotionLiveNotificationPolicy {
    const val UPDATE_INTERVAL_MS = 500L
    const val ETA_REFRESH_MS = 1_000L

    fun shouldUpdate(
        lastPercent: Int,
        lastUpdatedAtMs: Long,
        percent: Int,
        nowMs: Long,
        force: Boolean
    ): Boolean {
        if (force || lastPercent < 0 || percent >= 100) return true
        val elapsed = nowMs - lastUpdatedAtMs
        return if (percent != lastPercent) {
            elapsed >= UPDATE_INTERVAL_MS
        } else {
            elapsed >= ETA_REFRESH_MS
        }
    }

    fun estimateRemainingMs(startedAtMs: Long, nowMs: Long, percent: Int): Long? {
        if (percent !in 5..99) return null
        val elapsed = nowMs - startedAtMs
        if (elapsed <= 0L) return null
        return elapsed * (100L - percent) / percent
    }

    fun formatRemaining(remainingMs: Long): String {
        val totalSeconds = ((remainingMs + 999L) / 1_000L).coerceAtLeast(1L)
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return if (minutes == 0L) {
            "${seconds}s"
        } else {
            "${minutes}m ${seconds.toString().padStart(2, '0')}s"
        }
    }
}

/**
 * Foreground service that interpolates a saved slow-motion original after
 * recording (never in real time). The original is always kept; progress,
 * cancellation and restart-without-losing-the-original are supported.
 * Only the two frames being interpolated are held in memory.
 */
class SlowMotionInterpolationService : Service() {
    @Volatile private var cancelled = false
    private var worker: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var foregroundStarted = false
    @Volatile private var currentPercent = 0
    @Volatile private var jobStartedAtMs = 0L
    @Volatile private var lastNotificationPercent = -1
    @Volatile private var lastNotificationAtMs = 0L
    @Volatile private var promotionCapabilityLogged = false
    @Volatile private var promotionAvailable = false

    private data class Job(val source: Uri, val captureFps: Int, val factor: Int)

    // Clips recorded while an interpolation is running queue up instead of
    // being discarded (and stopSelf must not drop the foreground state of
    // the job still processing).
    private val queue = ArrayDeque<Job>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            cancelled = true
            if (foregroundStarted) updateProgress(currentPercent, force = true)
            return START_NOT_STICKY
        }
        val source = intent?.getStringExtra(EXTRA_SOURCE)?.let { Uri.parse(it) }
        val captureFps = intent?.getIntExtra(EXTRA_CAPTURE_FPS, 60) ?: 60
        val factor = intent?.getIntExtra(EXTRA_FACTOR, 2) ?: 2
        if (source == null) {
            if (worker?.isAlive != true) stopSelf()
            return START_NOT_STICKY
        }
        synchronized(queue) { queue.addLast(Job(source, captureFps, factor)) }
        PhotoProcessingMonitor.slowMotionStarted()
        if (worker?.isAlive == true) {
            // Refresh the waiting count in the existing Live Update.
            updateProgress(currentPercent, force = true)
            return START_NOT_STICKY
        }
        resetProgressState()
        startForegroundWith(0, force = true)
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "camera:slowmo-interpolate")
            .apply { acquire(30 * 60 * 1000L) }
        worker = Thread({
            try {
                while (true) {
                    val job = synchronized(queue) {
                        if (queue.isEmpty()) null else queue.removeFirst()
                    } ?: break
                    cancelled = false
                    resetProgressState()
                    updateProgress(0, force = true)
                    var completedUri: Uri? = null
                    try {
                        completedUri = process(job.source, job.captureFps, job.factor)
                    } finally {
                        PhotoProcessingMonitor.slowMotionFinished()
                    }
                    when {
                        completedUri != null -> notifyCompletion(completedUri)
                        cancelled -> notifyCancelled()
                    }
                    val hasNext = synchronized(queue) { queue.isNotEmpty() }
                    if (hasNext) {
                        resetProgressState()
                        updateProgress(0, force = true)
                    }
                }
            } finally {
                try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
                foregroundStarted = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }, "slowmo-interpolate").apply { start() }
        return START_NOT_STICKY
    }

    private fun resetProgressState() {
        currentPercent = 0
        jobStartedAtMs = SystemClock.elapsedRealtime()
        lastNotificationPercent = -1
        lastNotificationAtMs = 0L
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL,
                    tr("Slow motion"),
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = tr("Interpolating slow motion")
                    // Default importance is needed for the status-bar Live
                    // Update chip on some Android 16 builds; keep it silent.
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
            )
        }
    }

    /**
     * Updates both progress surfaces: the in-app processing pill and the
     * system Live Update. The latter is a promoted ongoing notification
     * (Android 16+ status-bar chip / lock-screen card); on older Android,
     * or when the user has disabled promotion, the same notification is
     * the ordinary foreground-service progress notification.
     */
    private fun updateProgress(percent: Int, force: Boolean = false) {
        val boundedPercent = percent.coerceIn(0, 100)
        currentPercent = boundedPercent
        PhotoProcessingMonitor.slowMotionProgress(boundedPercent)

        val nowMs = SystemClock.elapsedRealtime()
        if (!SlowMotionLiveNotificationPolicy.shouldUpdate(
                lastNotificationPercent,
                lastNotificationAtMs,
                boundedPercent,
                nowMs,
                force
            )
        ) {
            return
        }
        lastNotificationPercent = boundedPercent
        lastNotificationAtMs = nowMs

        ensureNotificationChannel()
        if (!promotionCapabilityLogged) {
            promotionCapabilityLogged = true
            try {
                val canPromote = Build.VERSION.SDK_INT >= 36 &&
                    NotificationManagerCompat.from(this).canPostPromotedNotifications()
                promotionAvailable = canPromote
                AppLog.i(
                    "SlowMotion",
                    "live update promotion available=$canPromote sdk=${Build.VERSION.SDK_INT}"
                )
            } catch (error: Exception) {
                AppLog.w("SlowMotion", "could not check live update promotion", error)
            }
        }

        try {
            val notification = buildLiveNotification(boundedPercent, nowMs)
            if (!foregroundStarted) {
                // Mirror PhotoProcessingService: some vendor builds reject
                // mediaProcessing even when declared; fall back to dataSync
                // instead of crashing the app on resumePending at startup.
                val type = when {
                    Build.VERSION.SDK_INT >= 35 ->
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    else -> 0
                }
                try {
                    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
                } catch (error: Exception) {
                // InvalidForegroundServiceTypeException exists only on
                // API 34+; match by name so minSdk 28 lint/runtime stay
                // safe and other failures still propagate.
                if (error.javaClass.simpleName !=
                    "InvalidForegroundServiceTypeException"
                ) throw error
                    if (type != ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING) throw error
                    AppLog.w("SlowMotion", "mediaProcessing foreground type rejected; retrying with dataSync", error)
                    ServiceCompat.startForeground(
                        this, NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    )
                }
                foregroundStarted = true
            } else {
                NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification)
            }
        } catch (error: Throwable) {
            // Notification/promotion failures must never crash startup or
            // interpolation; the in-app pill remains available. If the
            // foreground start itself was refused, stop cleanly rather
            // than letting the system kill the process for a missed FGS.
            AppLog.w("SlowMotion", "live update notification unavailable", error)
            if (!foregroundStarted) {
                cancelled = true
                stopSelf()
            }
        }
    }

    // Kept as the call-site name used by model download and frame progress.
    private fun startForegroundWith(percent: Int, force: Boolean = false) =
        updateProgress(percent, force)

    private fun buildLiveNotification(percent: Int, nowMs: Long): Notification {
        val waiting = synchronized(queue) { queue.size }
        val remainingMs = SlowMotionLiveNotificationPolicy.estimateRemainingMs(
            jobStartedAtMs,
            nowMs,
            percent
        )
        var text = when {
            cancelled -> tr("{0}% · Cancelling…", percent)
            remainingMs != null -> tr(
                "{0}% · about {1} left",
                percent,
                SlowMotionLiveNotificationPolicy.formatRemaining(remainingMs)
            )
            else -> "$percent%"
        }
        if (waiting > 0) {
            text += " · " + tr("{0} waiting", waiting)
        }

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SlowMotionInterpolationService::class.java)
                .setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val progressStyle = NotificationCompat.ProgressStyle()
        if (percent == 0) {
            progressStyle.setProgressIndeterminate(true)
        } else {
            progressStyle.setProgress(percent)
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(tr("Interpolating slow motion"))
            .setContentText(text)
            .setContentIntent(openIntent)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setRequestPromotedOngoing(promotionAvailable)
            .setShortCriticalText("$percent%")
            .setStyle(progressStyle)
            .setForegroundServiceBehavior(
                NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                tr("Cancel"),
                cancelIntent
            )
            .build()
    }

    private fun notifyTerminal(
        title: String,
        text: String,
        icon: Int,
        contentUri: Uri? = null
    ) {
        try {
            ensureNotificationChannel()
            val contentIntent = if (contentUri != null) {
                PendingIntent.getActivity(
                    this,
                    2,
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(contentUri, "video/mp4")
                        .addFlags(
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                Intent.FLAG_ACTIVITY_NEW_TASK
                        ),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            } else {
                PendingIntent.getActivity(
                    this,
                    3,
                    Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            val notification = NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(icon)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(contentIntent)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setAutoCancel(true)
                .build()
            NotificationManagerCompat.from(this)
                .notify(TERMINAL_NOTIFICATION_ID, notification)
        } catch (error: Exception) {
            AppLog.w("SlowMotion", "could not post interpolation result notification", error)
        }
    }

    private fun notifyCompletion(uri: Uri) {
        // The interpolated file is published at this point: it becomes the
        // gallery dock's latest item (thumbnail/open/share), replacing the
        // original that was shown while interpolation was processing.
        LatestMediaBus.publish(
            CapturedMedia(uri, true, tr("Slow motion interpolation complete. Video saved to Gallery"))
        )
        notifyTerminal(
            tr("Slow motion"),
            tr("Slow motion interpolation complete. Video saved to Gallery"),
            android.R.drawable.ic_media_play,
            uri
        )
    }

    private fun notifyCancelled() {
        notifyTerminal(
            tr("Slow motion"),
            tr("Slow motion interpolation cancelled. The original video is saved."),
            android.R.drawable.ic_menu_close_clear_cancel
        )
    }

    /** Failure must never be silent: log it and notify, original is safe. */
    private fun notifyFailure(reason: String, error: Throwable? = null) {
        if (error != null) AppLog.e("SlowMotion", "interpolation stopped: $reason", error)
        else AppLog.e("SlowMotion", "interpolation stopped: $reason")
        notifyTerminal(
            tr("Slow motion"),
            reason,
            android.R.drawable.ic_dialog_alert
        )
    }

    private fun process(source: Uri, captureFps: Int, factor: Int): Uri? {
        // Resource guards: space, battery, thermal state.
        val free = filesDir.usableSpace
        if (free < 500L * 1024 * 1024) {
            notifyFailure(tr("Slow motion interpolation stopped: not enough free storage. The original video is saved."))
            return null
        }
        val battery = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100) ?: 100
        val charging = (battery?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        if (!charging && level in 0..15) {
            notifyFailure(tr("Slow motion interpolation stopped: battery too low. The original video is saved."))
            return null
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
                notifyFailure(tr("Slow motion interpolation stopped: the phone is too hot. The original video is saved."))
                return null
            }
        }

        val retriever = MediaMetadataRetriever()
        var rife: FrameInterpolator.RifeSession? = null
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var outUri: Uri? = null
        var outPfd: android.os.ParcelFileDescriptor? = null
        try {
            retriever.setDataSource(this, source)
            val durationMs = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull()
                ?: throw IllegalStateException("source duration unreadable")
            val srcW = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
            )?.toIntOrNull() ?: 1920
            val srcH = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
            )?.toIntOrNull() ?: 1080
            // Compose at up to 1080p.
            val scaleFactor = min(1f, 1920f / max(srcW, srcH))
            val outW = ((srcW * scaleFactor).roundToInt() / 2) * 2
            val outH = ((srcH * scaleFactor).roundToInt() / 2) * 2
            val frameCount = min(
                (durationMs * captureFps / 1000L).toInt(),
                SlowMotionMath.MAX_CLIP_SECONDS * captureFps
            )
            if (frameCount < 2) throw IllegalStateException("source clip too short")

            val model = FrameInterpolator.ensureModel(this, { cancelled }) { p ->
                startForegroundWith((p * 10).roundToInt())
            }
            if (model != null) rife = FrameInterpolator.RifeSession.open(model)

            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(System.currentTimeMillis())
            val values = ContentValues().apply {
                put(
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    "SLOWMO_${captureFps * factor}fps_Interpolated_$stamp.mp4"
                )
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Camera")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            outUri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("could not create the output video")
            outPfd = contentResolver.openFileDescriptor(outUri, "w")
                ?: throw IllegalStateException("could not open the output video")

            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
                )
                setInteger(MediaFormat.KEY_BIT_RATE, 24_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, SlowMotionMath.PLAYBACK_FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(outPfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            var track = -1
            var muxerStarted = false
            var samplesWritten = 0L
            val info = MediaCodec.BufferInfo()
            fun drain(endOfStream: Boolean) {
                // At end of stream TRY_AGAIN_LATER is not completion: keep
                // waiting for the EOS output buffer, with a hard deadline
                // so a wedged encoder cannot hang the service forever.
                val deadline = System.currentTimeMillis() + 15_000
                while (true) {
                    val index = codec!!.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
                    when {
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            track = muxer!!.addTrack(codec.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                        index >= 0 -> {
                            val buffer = codec.getOutputBuffer(index)
                            if (buffer != null && info.size > 0 && muxerStarted) {
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                muxer.writeSampleData(track, buffer, info)
                                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                    samplesWritten++
                                }
                            }
                            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            codec.releaseOutputBuffer(index, false)
                            if (eos) return
                        }
                        endOfStream -> {
                            if (System.currentTimeMillis() >= deadline) {
                                throw IllegalStateException("encoder did not emit end of stream")
                            }
                        }
                        else -> return
                    }
                }
            }

            var outputIndex = 0L
            fun emit(frame: Bitmap) {
                // ByteBuffer input with explicit PTS: output is exactly
                // 30 fps regardless of processing speed. Total output
                // frames = input * factor, duration 4x/8x the original.
                val ptsUs = outputIndex * 1_000_000L / SlowMotionMath.PLAYBACK_FPS
                var inputIndex = codec!!.dequeueInputBuffer(100_000)
                while (inputIndex < 0) {
                    drain(false)
                    inputIndex = codec.dequeueInputBuffer(100_000)
                }
                // COLOR_FormatYUV420Flexible layout is vendor-defined (it
                // may be semi-planar or strided): write through the Image
                // planes honouring row/pixel stride, never assume I420.
                val image = codec.getInputImage(inputIndex)
                val written = if (image != null) {
                    writeYuv420(frame, outW, outH, image)
                } else {
                    val buffer = codec.getInputBuffer(inputIndex)!!
                    writeYuv420(frame, outW, outH, buffer)
                }
                if (!written) {
                    throw IllegalStateException(
                        "encoder YUV input layout cannot hold ${outW}x$outH"
                    )
                }
                codec.queueInputBuffer(inputIndex, 0, outW * outH * 3 / 2, ptsUs, 0)
                outputIndex++
                drain(false)
            }

            var previous: Bitmap? = null
            val sourceMeans = mutableListOf<SlowMotionColor.MeanRgb>()
            for (i in 0 until frameCount) {
                if (cancelled) break
                val timeUs = i * 1_000_000L / captureFps
                val frame = retriever.getFrameAtTime(
                    timeUs, MediaMetadataRetriever.OPTION_CLOSEST
                ) ?: continue
                val scaled = if (frame.width == outW && frame.height == outH) frame
                else Bitmap.createScaledBitmap(frame, outW, outH, true)
                if (i % 30 == 0 || i == frameCount - 1) {
                    sourceMeans += bitmapMean(scaled)
                }
                val prev = previous
                if (prev != null) {
                    for (t in SlowMotionMath.intermediateTimes(factor)) {
                        var mid = rife?.interpolate(prev, scaled, t)
                            ?: FrameInterpolator.classicalInterpolate(prev, scaled, t)
                        // A model/runtime colour failure must not reach the
                        // encoder: fall back to the classical warp for this
                        // frame instead of publishing a green video.
                        val reference = bitmapMean(prev)
                        if (SlowMotionColor.looksLikeZeroChromaGreen(
                                bitmapMean(mid), reference
                            )
                        ) {
                            AppLog.e(
                                "SlowMotion",
                                "interpolated frame failed colour check; classical fallback"
                            )
                            mid = FrameInterpolator.classicalInterpolate(prev, scaled, t)
                        }
                        emit(mid)
                    }
                }
                emit(scaled)
                previous = scaled
                // Resume state: last completed input frame (original kept).
                File(filesDir, "slowmo/resume.txt").apply {
                    parentFile?.mkdirs()
                    writeText("$source $captureFps $factor $i")
                }
                startForegroundWith(10 + (90f * i / frameCount).roundToInt())
            }
            if (!cancelled) {
                // A negative index is TRY_AGAIN_LATER, not permission to
                // skip EOS: retry, draining meanwhile, with a deadline.
                var eosIndex = codec.dequeueInputBuffer(100_000)
                val eosDeadline = System.currentTimeMillis() + 10_000
                while (eosIndex < 0) {
                    if (System.currentTimeMillis() >= eosDeadline) {
                        throw IllegalStateException("encoder did not accept end of stream")
                    }
                    drain(false)
                    eosIndex = codec.dequeueInputBuffer(100_000)
                }
                codec.queueInputBuffer(
                    eosIndex, 0, 0,
                    outputIndex * 1_000_000L / SlowMotionMath.PLAYBACK_FPS,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
                drain(true)
            }
            var ok = !cancelled && outputIndex > 0 && samplesWritten > 0 && muxerStarted
            var muxerClosed = false
            try {
                muxer.stop()
                muxerClosed = true
            } catch (error: Exception) {
                // A muxer that did not close cleanly may have left an
                // unplayable MP4: never publish it as a saved video.
                AppLog.e("SlowMotion", "interpolation muxer did not close", error)
                ok = false
            }
            if (ok && !muxerClosed) ok = false
            if (ok && outUri != null && !isPlayable(outUri)) ok = false
            if (ok && outUri != null && !outputColourIsSane(outUri, sourceMeans)) {
                // Never publish the flat-green failure: delete the output
                // and tell the user the original is saved.
                AppLog.e("SlowMotion", "interpolated video failed colour validation")
                ok = false
            }
            if (outUri != null) {
                if (ok && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val v = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    contentResolver.update(outUri, v, null, null)
                } else if (!ok) {
                    contentResolver.delete(outUri, null, null)
                    if (!cancelled) {
                        notifyFailure(
                            tr("Slow motion interpolation failed. The original video is saved.")
                        )
                    }
                }
            }
            if (ok && outUri != null) {
                updateProgress(100, force = true)
                return outUri
            }
            return null
        } catch (error: OutOfMemoryError) {
            outUri?.let { try { contentResolver.delete(it, null, null) } catch (_: Exception) {} }
            if (!cancelled) {
                notifyFailure(
                    tr("Slow motion interpolation stopped: out of memory. The original video is saved."),
                    error
                )
            }
            return null
        } catch (error: Exception) {
            // Original is untouched whatever happens here.
            outUri?.let { try { contentResolver.delete(it, null, null) } catch (_: Exception) {} }
            if (!cancelled) {
                notifyFailure(
                    tr("Slow motion interpolation failed. The original video is saved."),
                    error
                )
            }
            return null
        } finally {
            try { rife?.close() } catch (_: Exception) {}
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { outPfd?.close() } catch (_: Exception) {}
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    /** Publish only a closed file that really opens as a video. */
    private fun isPlayable(uri: Uri): Boolean {
        val check = MediaMetadataRetriever()
        return try {
            check.setDataSource(this, uri)
            val duration = check.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull() ?: 0L
            val width = check.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
            )?.toIntOrNull() ?: 0
            val height = check.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
            )?.toIntOrNull() ?: 0
            duration > 0L && width > 0 && height > 0
        } catch (error: Exception) {
            AppLog.e("SlowMotion", "interpolated video is not playable", error)
            false
        } finally {
            try { check.release() } catch (_: Exception) {}
        }
    }

    private fun bitmapMean(frame: Bitmap): SlowMotionColor.MeanRgb {
        val small = Bitmap.createScaledBitmap(frame, 32, 32, true)
        val pixels = IntArray(32 * 32)
        small.getPixels(pixels, 0, 32, 0, 0, 32, 32)
        return SlowMotionColor.meanRgb(pixels)
    }

    /**
     * Decodes frames from the finished file and compares their colour to
     * the source frames that were encoded. Catches encoder-input layout
     * failures (zeroed chroma = flat green) before anything is published.
     */
    private fun outputColourIsSane(
        uri: Uri,
        sourceMeans: List<SlowMotionColor.MeanRgb>
    ): Boolean {
        if (sourceMeans.isEmpty()) return true
        val reference = SlowMotionColor.MeanRgb(
            sourceMeans.map { it.r }.average(),
            sourceMeans.map { it.g }.average(),
            sourceMeans.map { it.b }.average()
        )
        val check = MediaMetadataRetriever()
        return try {
            check.setDataSource(this, uri)
            val durationMs = check.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull() ?: return false
            var checked = 0
            for (fraction in listOf(0.1, 0.5, 0.9)) {
                val frame = check.getFrameAtTime(
                    (durationMs * 1000 * fraction).toLong(),
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                ) ?: continue
                checked++
                if (SlowMotionColor.looksLikeZeroChromaGreen(bitmapMean(frame), reference)) {
                    return false
                }
            }
            checked > 0
        } catch (error: Exception) {
            AppLog.e("SlowMotion", "interpolated colour validation failed", error)
            false
        } finally {
            try { check.release() } catch (_: Exception) {}
        }
    }

    /** ARGB bitmap -> YUV420 through Image planes, honouring strides/crop. */
    private fun writeYuv420(
        frame: Bitmap, w: Int, h: Int, image: android.media.Image
    ): Boolean {
        val pixels = IntArray(w * h)
        val scaled = if (frame.width == w && frame.height == h) frame
        else Bitmap.createScaledBitmap(frame, w, h, true)
        scaled.getPixels(pixels, 0, w, 0, 0, w, h)
        val crop = image.cropRect
        val planes = image.planes.mapIndexed { index, plane ->
            val left = if (index == 0) crop.left else crop.left / 2
            val top = if (index == 0) crop.top else crop.top / 2
            SlowMotionColor.Plane(
                plane.buffer, plane.rowStride, plane.pixelStride,
                top * plane.rowStride + left * plane.pixelStride
            )
        }
        return SlowMotionColor.writePlanes(pixels, w, h, planes)
    }

    /** Fallback when getInputImage is unavailable: planar I420 buffer. */
    private fun writeYuv420(frame: Bitmap, w: Int, h: Int, out: ByteBuffer): Boolean {
        val pixels = IntArray(w * h)
        val scaled = if (frame.width == w && frame.height == h) frame
        else Bitmap.createScaledBitmap(frame, w, h, true)
        scaled.getPixels(pixels, 0, w, 0, 0, w, h)
        return SlowMotionColor.writeI420(pixels, w, h, out)
    }

    companion object {
        private const val CHANNEL = "slowmo-interpolate-live"
        private const val NOTIFICATION_ID = 4711
        private const val TERMINAL_NOTIFICATION_ID = 4712
        private const val ACTION_CANCEL = "it.frafol.camera.SLOWMO_CANCEL"
        private const val EXTRA_SOURCE = "source"
        private const val EXTRA_CAPTURE_FPS = "captureFps"
        private const val EXTRA_FACTOR = "factor"

        /**
         * Starts interpolation, or preserves the clip for later when the
         * foreground service cannot start right now. This is called from
         * ON_PAUSE and Activity destruction too: by then the app may
         * already be in the background, where Android 12+ throws
         * ForegroundServiceStartNotAllowedException (an
         * IllegalStateException) from startForegroundService. Crashing
         * there would lose the clip handoff entirely, so on failure the
         * job is persisted and [resumePending] retries it the next time
         * the app is in the foreground; the original is already saved in
         * the gallery either way. Returns true when the service started.
         */
        fun start(context: Context, source: Uri, captureFps: Int, factor: Int): Boolean =
            startInternal(context, source, captureFps, factor, persistOnFailure = true)

        private fun startInternal(
            context: Context,
            source: Uri,
            captureFps: Int,
            factor: Int,
            persistOnFailure: Boolean
        ): Boolean {
            val app = context.applicationContext
            return try {
                val intent = Intent(app, SlowMotionInterpolationService::class.java)
                    .putExtra(EXTRA_SOURCE, source.toString())
                    .putExtra(EXTRA_CAPTURE_FPS, captureFps)
                    .putExtra(EXTRA_FACTOR, factor)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    app.startForegroundService(intent)
                } else {
                    app.startService(intent)
                }
                true
            } catch (error: Exception) {
                AppLog.e(
                    "SlowMotion",
                    "interpolation service could not start; clip kept for resume",
                    error
                )
                // On resume the job file already exists; persisting again
                // would accumulate duplicates processed multiple times.
                if (persistOnFailure) persistPending(app, source, captureFps, factor)
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(
                        app,
                        tr("Slow motion interpolation will resume when you reopen the app; the original is saved"),
                        Toast.LENGTH_LONG
                    ).show()
                }
                false
            }
        }

        /**
         * Retries interpolation jobs whose foreground-service start was
         * refused while the app was backgrounded. Call only while the
         * Activity is visible, like PhotoProcessingQueue.resumePending.
         * A job file is removed only once its start succeeds, so a
         * still-refused start keeps the clip queued instead of dropping
         * it; the service itself queues duplicates behind a running job.
         */
        fun resumePending(context: Context) {
            val app = context.applicationContext
            val files = pendingDir(app).listFiles()
                ?.filter { it.isFile && it.extension == "json" }
                ?.sortedBy { it.name }
                .orEmpty()
            val seen = mutableSetOf<Triple<String, Int, Int>>()
            for (file in files) {
                val job = try {
                    val json = JSONObject(file.readText(Charsets.UTF_8))
                    Triple(
                        Uri.parse(json.getString("source")),
                        json.getInt("captureFps"),
                        json.getInt("factor")
                    )
                } catch (error: Exception) {
                    AppLog.e("SlowMotion", "dropping unreadable pending interpolation", error)
                    file.delete()
                    continue
                }
                val key = Triple(job.first.toString(), job.second, job.third)
                if (!seen.add(key)) {
                    file.delete()
                    continue
                }
                if (startInternal(app, job.first, job.second, job.third, persistOnFailure = false)) {
                    file.delete()
                }
            }
        }

        private fun pendingDir(context: Context): File =
            File(context.filesDir, "slowmo-pending")

        private fun persistPending(context: Context, source: Uri, captureFps: Int, factor: Int) {
            try {
                val dir = pendingDir(context)
                if (!dir.exists()) dir.mkdirs()
                val duplicate = dir.listFiles()?.any { existing ->
                    try {
                        val json = JSONObject(existing.readText(Charsets.UTF_8))
                        json.optString("source") == source.toString() &&
                            json.optInt("captureFps") == captureFps &&
                            json.optInt("factor") == factor
                    } catch (_: Exception) {
                        false
                    }
                } == true
                if (duplicate) return
                val file = File(dir, "job-${System.currentTimeMillis()}.json")
                val json = JSONObject()
                    .put("source", source.toString())
                    .put("captureFps", captureFps)
                    .put("factor", factor)
                FileOutputStream(file).use { out ->
                    out.write(json.toString().toByteArray(Charsets.UTF_8))
                    out.fd.sync()
                }
            } catch (error: Exception) {
                AppLog.e("SlowMotion", "could not persist pending interpolation", error)
            }
        }
    }
}
