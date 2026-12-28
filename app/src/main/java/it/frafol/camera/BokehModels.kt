package it.frafol.camera

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.FloatBuffer
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Neural models used by the portrait mode (ONNX Runtime, runs on the phone, no cloud).
 *
 *  - u2netp  (4.5 MB, bundled in the APK): fast salient-object segmentation, used for Portrait live preview and as
 *    fallback for the final photo. Cinematic uses PersonSegmenter instead:
 *    a salient-object mask invents a subject in an empty room.
 *  - silueta (44 MB, downloaded once): more accurate segmentation, used for the final photo.
 *  - MiDaS small (67 MB, downloaded once): monocular depth, gives the progressive blur (far = blurrier).
 *
 * Every model is optional: if a download is missing the pipeline degrades gracefully.
 */
object BokehModels {

    private enum class Model(val file: String, val url: String?, val bytes: Long) {
        U2NETP("u2netp.onnx", null, 4_574_861L),
        SILUETA(
            "silueta.onnx",
            "https://github.com/danielgatis/rembg/releases/download/v0.0.0/silueta.onnx",
            44_173_029L
        ),
        MIDAS(
            "midas_small.onnx",
            "https://github.com/isl-org/MiDaS/releases/download/v2_1/model-small.onnx",
            66_764_249L
        )
    }

    /** -1 = nothing downloading, 0..100 = download progress, 101 = failed (will retry next time). */
    var downloadProgress by mutableIntStateOf(-1)
        private set

    private val sessions = HashMap<Model, OrtSession>()
    private val lock = Any()
    @Volatile private var downloading = false
    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }

    // ------------------------------------------------------------------ files / download

    private fun modelDir(context: Context) = File(context.applicationContext.filesDir, "bokeh_models").apply { mkdirs() }

    private fun fileOf(context: Context, m: Model) = File(modelDir(context), m.file)

    private fun isReady(context: Context, m: Model): Boolean {
        if (m == Model.U2NETP) return true
        val f = fileOf(context, m)
        return f.exists() && f.length() == m.bytes
    }

    fun hasHighQualityModels(context: Context): Boolean =
        isReady(context, Model.SILUETA) && isReady(context, Model.MIDAS)

    /** Starts the one-time download of the big models in the background (no-op if already present). */
    fun startDownloadIfNeeded(context: Context) {
        val app = context.applicationContext
        if (hasHighQualityModels(app) || downloading) return
        downloading = true
        Thread {
            try {
                val todo = listOf(Model.MIDAS, Model.SILUETA).filter { !isReady(app, it) }
                val total = todo.sumOf { it.bytes }.coerceAtLeast(1L)
                var done = 0L
                downloadProgress = 0
                for (m in todo) {
                    download(app, m) { got -> downloadProgress = (((done + got) * 100L) / total).toInt().coerceIn(0, 99) }
                    done += m.bytes
                }
                downloadProgress = -1
            } catch (_: Throwable) {
                downloadProgress = 101
            } finally {
                downloading = false
            }
        }.also { it.isDaemon = true }.start()
    }

    private fun download(context: Context, m: Model, onBytes: (Long) -> Unit) {
        val target = fileOf(context, m)
        val part = File(target.parentFile, m.file + ".part")
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(m.url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "CameraEdge")
            }
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            conn.inputStream.use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var got = 0L
                    var lastReport = 0L
                    while (true) {
                        val r = input.read(buf)
                        if (r < 0) break
                        out.write(buf, 0, r)
                        got += r
                        if (got - lastReport > 512 * 1024) { lastReport = got; onBytes(got) }
                    }
                }
            }
            if (part.length() != m.bytes) error("size mismatch ${part.length()} != ${m.bytes}")
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) error("rename failed")
        } finally {
            conn?.disconnect()
            if (part.exists() && !target.exists()) part.delete()
        }
    }

    // ------------------------------------------------------------------ sessions

    private fun session(context: Context, m: Model): OrtSession? = synchronized(lock) {
        sessions[m]?.let { return it }
        try {
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(max(2, min(4, Runtime.getRuntime().availableProcessors() / 2)))
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            val s = if (m == Model.U2NETP) {
                val bytes = context.applicationContext.assets.open("bokeh/${m.file}").use { it.readBytes() }
                env.createSession(bytes, opts)
            } else {
                if (!isReady(context, m)) return null
                env.createSession(fileOf(context, m).absolutePath, opts)
            }
            sessions[m] = s
            s
        } catch (_: Throwable) {
            null
        }
    }

    // ------------------------------------------------------------------ inference

    /**
     * Subject mask for [src] (any size). Returns a FloatArray [outW]x[outH] (1 = subject), or null if no
     * segmentation network could run. [subject] is the tapped point (normalised); the mask keeps the salient
     * object under/near it plus other objects of comparable size (e.g. a second person).
     */
    fun segment(context: Context, src: Bitmap, outW: Int, outH: Int, subject: PointF, highQuality: Boolean): FloatArray? {
        val model = if (highQuality && isReady(context, Model.SILUETA)) Model.SILUETA else Model.U2NETP
        val sess = session(context, model) ?: (if (model != Model.U2NETP) session(context, Model.U2NETP) else null) ?: return null
        return try {
            val size = 320
            val input = toTensorData(src, size, size)
            val raw = runModel(sess, input, longArrayOf(1, 3, size.toLong(), size.toLong())) ?: return null
            var lo = Float.MAX_VALUE
            var hi = -Float.MAX_VALUE
            for (v in raw) { if (v < lo) lo = v; if (v > hi) hi = v }
            val range = max(1e-6f, hi - lo)
            val m = FloatArray(size * size) { (raw[it] - lo) / range }
            val picked = pickSubject(m, size, size, subject)
            resizeBilinear(picked, size, size, outW, outH)
        } catch (_: Throwable) {
            null
        }
    }

    /** Relative depth (higher = nearer) resized to [outW]x[outH], or null if the depth model is missing. */
    fun depth(context: Context, src: Bitmap, outW: Int, outH: Int): FloatArray? {
        val sess = session(context, Model.MIDAS) ?: return null
        return try {
            val size = 256
            val input = toTensorData(src, size, size)
            val raw = runModel(sess, input, longArrayOf(1, 3, size.toLong(), size.toLong())) ?: return null
            if (raw.size != size * size) return null
            resizeBilinear(raw, size, size, outW, outH)
        } catch (_: Throwable) {
            null
        }
    }

    private fun runModel(sess: OrtSession, data: FloatArray, shape: LongArray): FloatArray? {
        val inputName = sess.inputNames.iterator().next()
        val outputName = sess.outputNames.iterator().next()
        val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)
        try {
            val result = sess.run(mapOf(inputName to tensor), setOf(outputName))
            try {
                val out = result[0] as OnnxTensor
                val fb = out.floatBuffer
                val arr = FloatArray(fb.remaining())
                fb.get(arr)
                return arr
            } finally {
                result.close()
            }
        } finally {
            tensor.close()
        }
    }

    /** Bitmap -> normalised CHW float tensor data (ImageNet mean/std) at [tw]x[th]. */
    private fun toTensorData(src: Bitmap, tw: Int, th: Int): FloatArray {
        val scaled = if (src.width == tw && src.height == th) src else Bitmap.createScaledBitmap(src, tw, th, true)
        val px = IntArray(tw * th)
        scaled.getPixels(px, 0, tw, 0, 0, tw, th)
        if (scaled !== src) scaled.recycle()
        val plane = tw * th
        val out = FloatArray(3 * plane)
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        for (i in 0 until plane) {
            val c = px[i]
            out[i] = (((c shr 16) and 0xFF) / 255f - mean[0]) / std[0]
            out[plane + i] = (((c shr 8) and 0xFF) / 255f - mean[1]) / std[1]
            out[2 * plane + i] = ((c and 0xFF) / 255f - mean[2]) / std[2]
        }
        return out
    }

    // ------------------------------------------------------------------ mask post-processing

    /** Keeps the connected salient region(s) belonging to the tapped subject. */
    private fun pickSubject(m: FloatArray, w: Int, h: Int, subject: PointF): FloatArray {
        val n = w * h
        val label = IntArray(n)
        val areas = ArrayList<Int>()
        val cxs = ArrayList<Float>()
        val cys = ArrayList<Float>()
        val stack = IntArray(n)
        var count = 0
        for (start in 0 until n) {
            if (m[start] <= 0.5f || label[start] != 0) continue
            count++
            var sp = 0
            stack[sp++] = start
            label[start] = count
            var area = 0
            var sx = 0L
            var sy = 0L
            while (sp > 0) {
                val p = stack[--sp]
                area++
                val x = p % w
                val y = p / w
                sx += x
                sy += y
                if (x > 0 && m[p - 1] > 0.5f && label[p - 1] == 0) { label[p - 1] = count; stack[sp++] = p - 1 }
                if (x < w - 1 && m[p + 1] > 0.5f && label[p + 1] == 0) { label[p + 1] = count; stack[sp++] = p + 1 }
                if (y > 0 && m[p - w] > 0.5f && label[p - w] == 0) { label[p - w] = count; stack[sp++] = p - w }
                if (y < h - 1 && m[p + w] > 0.5f && label[p + w] == 0) { label[p + w] = count; stack[sp++] = p + w }
            }
            areas.add(area)
            cxs.add(sx.toFloat() / area / w)
            cys.add(sy.toFloat() / area / h)
        }
        if (count == 0) return m // nothing salient: let the caller decide

        val tx = (subject.x * (w - 1)).toInt().coerceIn(0, w - 1)
        val ty = (subject.y * (h - 1)).toInt().coerceIn(0, h - 1)
        var chosen = label[ty * w + tx] - 1
        if (chosen < 0) {
            var best = -1f
            for (i in 0 until count) {
                val d = hypot(cxs[i] - subject.x, cys[i] - subject.y)
                val score = areas[i] / (1f + 6f * d)
                if (score > best) { best = score; chosen = i }
            }
        }
        val keepFlag = BooleanArray(count) { it == chosen || areas[it] >= 0.35f * areas[chosen] }

        val out = FloatArray(n)
        val keep = BooleanArray(n)
        for (i in 0 until n) {
            val l = label[i]
            if (l > 0 && keepFlag[l - 1]) { keep[i] = true; out[i] = m[i] }
        }
        // grow into the soft edge pixels (0.05..0.5) of the kept regions
        for (iter in 0 until 4) {
            val add = ArrayList<Int>()
            for (y in 0 until h) for (x in 0 until w) {
                val p = y * w + x
                if (keep[p] || m[p] < 0.05f) continue
                if ((x > 0 && keep[p - 1]) || (x < w - 1 && keep[p + 1]) || (y > 0 && keep[p - w]) || (y < h - 1 && keep[p + w])) add.add(p)
            }
            for (p in add) { keep[p] = true; out[p] = m[p] }
        }
        return out
    }

    /** Old-style ellipse mask used only when no network can run at all. */
    fun fallbackMask(w: Int, h: Int, subject: PointF): FloatArray {
        val out = FloatArray(w * h)
        val cx = subject.x * w
        val cy = subject.y * h
        val rx = w * 0.30f
        val ry = h * 0.30f
        for (y in 0 until h) for (x in 0 until w) {
            val d = hypot((x - cx) / rx, (y - cy) / ry)
            out[y * w + x] = (1f - ((d - 0.85f) / 0.3f).coerceIn(0f, 1f))
        }
        return out
    }

    fun resizeBilinear(src: FloatArray, sw: Int, sh: Int, dw: Int, dh: Int): FloatArray {
        if (sw == dw && sh == dh) return src
        val out = FloatArray(dw * dh)
        val fx = if (dw > 1) (sw - 1).toFloat() / (dw - 1) else 0f
        val fy = if (dh > 1) (sh - 1).toFloat() / (dh - 1) else 0f
        for (y in 0 until dh) {
            val sy = y * fy
            val y0 = sy.toInt().coerceIn(0, sh - 1)
            val y1 = min(y0 + 1, sh - 1)
            val wy = sy - y0
            for (x in 0 until dw) {
                val sx = x * fx
                val x0 = sx.toInt().coerceIn(0, sw - 1)
                val x1 = min(x0 + 1, sw - 1)
                val wx = sx - x0
                val a = src[y0 * sw + x0] * (1 - wx) + src[y0 * sw + x1] * wx
                val b = src[y1 * sw + x0] * (1 - wx) + src[y1 * sw + x1] * wx
                out[y * dw + x] = a * (1 - wy) + b * wy
            }
        }
        return out
    }
}
