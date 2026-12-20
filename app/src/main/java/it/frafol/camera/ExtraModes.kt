package it.frafol.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.net.Uri
import it.frafol.camera.AppLog as Log
import androidx.camera.core.Camera
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Semaphore
import kotlin.coroutines.resume
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Processing for the extra capture modes (Square, HDR, Burst, Long exposure, Document).
 * Every mode here changes the saved pixels for real; frames come from [NightProcessor.grabFrame].
 *
 *  - Square: centre 1:1 crop of the full-resolution frame (the preview is cropped the same way).
 *  - HDR: three exposures (-EV, 0, +EV) fused per pixel with "well-exposedness" weights taken from a
 *    low-resolution luma map, so shadows come from the bright frame and highlights from the dark one.
 *  - Burst: frames are saved untouched, one after the other, while the next one is being captured.
 *  - Long exposure: frames are accumulated as they arrive. SMOOTH averages them (silky water, ghosting
 *    crowds, less noise); TRAILS keeps the brightest value per pixel (light trails, star trails).
 *  - Document: removes uneven lighting by dividing by the estimated paper brightness, then applies a
 *    contrast curve: white paper, dark text, grayscale. With the "Color document mode" setting the same
 *    flattening is used, but the paper tint is neutralised and real colors (pen ink, stamps, highlights,
 *    logos) are kept instead of being turned into gray.
 *
 * Frames are not aligned: HDR and Long exposure need a steady phone or a tripod.
 */
object ExtraModes {
    private const val TAG = "ExtraModes"
    private const val STACK_MAX_PIXELS = 8_000_000L
    private const val HDR_MAX_PIXELS = 6_000_000L
    private const val FULL_MAX_PIXELS = 64_000_000L

    /** One extra-mode photo is processed at a time. */
    private val gate = Semaphore(1)

    fun newStamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(System.currentTimeMillis())

    private fun exifOf(frame: NightProcessor.Frame): ExifInterface? =
        try { ExifInterface(ByteArrayInputStream(frame.jpeg)) } catch (_: Exception) { null }

    private fun luma(p: Int): Int =
        (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000

    /** Decodes a JPEG, halving the size until it has at most [maxPixels] pixels. */
    private fun decode(jpeg: ByteArray, maxPixels: Long): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                null
            } else {
                var sample = 1
                while ((bounds.outWidth.toLong() / sample) * (bounds.outHeight.toLong() / sample) > maxPixels) sample *= 2
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "decode failed", t)
            null
        }
    }

    private fun saveBitmap(
        context: Context,
        bmp: Bitmap,
        name: String,
        quality: Int,
        ref: NightProcessor.Frame,
        mirror: Boolean
    ): Uri? {
        val uri = PhotoEnhancer.createPendingUri(context, name) ?: return null
        try {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(75, 100), out)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "compress failed", t)
            try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            return null
        }
        PhotoEnhancer.writeExif(context, uri, exifOf(ref), ref.rotationDeg, mirror)
        PhotoEnhancer.publish(context, uri)
        return uri
    }

    // ---------------------------------------------------------------------------------------------
    // Burst
    // ---------------------------------------------------------------------------------------------

    /** Saves one burst frame untouched (plus the front-camera mirror flag if needed). */
    fun saveBurstFrame(context: Context, frame: NightProcessor.Frame, name: String, mirror: Boolean): Uri? {
        val uri = PhotoEnhancer.createPendingUri(context, name) ?: return null
        try {
            context.contentResolver.openOutputStream(uri)?.use { it.write(frame.jpeg) }
        } catch (t: Throwable) {
            Log.w(TAG, "burst save failed", t)
            try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            return null
        }
        if (mirror) PhotoEnhancer.writeExif(context, uri, exifOf(frame), frame.rotationDeg, true)
        PhotoEnhancer.publish(context, uri)
        return uri
    }

    // ---------------------------------------------------------------------------------------------
    // Square
    // ---------------------------------------------------------------------------------------------

    fun squareAndSave(
        context: Context,
        frame: NightProcessor.Frame,
        mirror: Boolean,
        quality: Int,
        prefix: String,
        enhance: Float
    ): Uri? {
        gate.acquireUninterruptibly()
        try {
            val name = "${prefix}_SQUARE_${newStamp()}.jpg"
            val src = decode(frame.jpeg, FULL_MAX_PIXELS) ?: return PhotoEnhancer.saveRaw(context, frame.jpeg, name)
            val side = min(src.width, src.height)
            val out: Bitmap? = try {
                val dst = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
                val x = (src.width - side) / 2
                val y = (src.height - side) / 2
                Canvas(dst).drawBitmap(src, Rect(x, y, x + side, y + side), Rect(0, 0, side, side), null)
                dst
            } catch (t: Throwable) {
                Log.w(TAG, "square crop failed", t)
                null
            }
            src.recycle()
            if (out == null) return PhotoEnhancer.saveRaw(context, frame.jpeg, name)
            if (enhance > 0f) {
                try { PhotoEnhancer.enhanceInPlace(out, enhance) } catch (t: Throwable) { Log.w(TAG, "enhance failed", t) }
            }
            val uri = saveBitmap(context, out, name, quality, frame, mirror)
            out.recycle()
            return uri ?: PhotoEnhancer.saveRaw(context, frame.jpeg, name)
        } finally {
            gate.release()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Document
    // ---------------------------------------------------------------------------------------------

    fun documentAndSave(
        context: Context,
        frame: NightProcessor.Frame,
        mirror: Boolean,
        quality: Int,
        prefix: String,
        color: Boolean = false
    ): Uri? {
        gate.acquireUninterruptibly()
        try {
            val name = "${prefix}_DOC_${newStamp()}.jpg"
            val src = decode(frame.jpeg, FULL_MAX_PIXELS) ?: return PhotoEnhancer.saveRaw(context, frame.jpeg, name)
            val out: Bitmap? = try {
                val dst = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
                if (color) colorScanFilter(src, dst) else scanFilter(src, dst)
                dst
            } catch (t: Throwable) {
                Log.w(TAG, "document filter failed", t)
                null
            }
            src.recycle()
            if (out == null) return PhotoEnhancer.saveRaw(context, frame.jpeg, name)
            val uri = saveBitmap(context, out, name, quality, frame, mirror)
            out.recycle()
            return uri ?: PhotoEnhancer.saveRaw(context, frame.jpeg, name)
        } finally {
            gate.release()
        }
    }

    private fun maxFilter3(src: FloatArray, gw: Int, gh: Int): FloatArray {
        val dst = FloatArray(src.size)
        for (y in 0 until gh) for (x in 0 until gw) {
            var m = 0f
            for (dy in -1..1) for (dx in -1..1) {
                val xx = x + dx
                val yy = y + dy
                if (xx in 0 until gw && yy in 0 until gh) m = max(m, src[yy * gw + xx])
            }
            dst[y * gw + x] = m
        }
        return dst
    }

    private fun meanFilter3(src: FloatArray, gw: Int, gh: Int): FloatArray {
        val dst = FloatArray(src.size)
        for (y in 0 until gh) for (x in 0 until gw) {
            var s = 0f
            var n = 0
            for (dy in -1..1) for (dx in -1..1) {
                val xx = x + dx
                val yy = y + dy
                if (xx in 0 until gw && yy in 0 until gh) { s += src[yy * gw + xx]; n++ }
            }
            dst[y * gw + x] = s / n
        }
        return dst
    }

    private fun smooth(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /**
     * Coarse map of the paper brightness ([grid], one value per [cell] x [cell] block) plus the colour
     * of the paper itself ([tint], per channel, normalised so that its luma is 1: a yellowish lamp gives
     * something like 1.08 / 1.02 / 0.84).
     */
    private class PaperMap(
        val grid: FloatArray,
        val gw: Int,
        val gh: Int,
        val cell: Int,
        val tint: FloatArray
    )

    private fun buildPaperMap(src: Bitmap): PaperMap {
        val w = src.width
        val h = src.height
        val cell = max(8, max(w, h) / 64)
        val gw = (w + cell - 1) / cell
        val gh = (h + cell - 1) / cell
        val n = gw * gh
        val sum = FloatArray(n)
        val sumR = FloatArray(n)
        val sumG = FloatArray(n)
        val sumB = FloatArray(n)
        val cnt = IntArray(n)
        val row = IntArray(w)
        for (y in 0 until h) {
            src.getPixels(row, 0, w, 0, y, w, 1)
            val base = (y / cell) * gw
            for (x in 0 until w) {
                val k = base + x / cell
                val p = row[x]
                sum[k] += luma(p).toFloat()
                sumR[k] += ((p shr 16) and 0xFF).toFloat()
                sumG[k] += ((p shr 8) and 0xFF).toFloat()
                sumB[k] += (p and 0xFF).toFloat()
                cnt[k]++
            }
        }
        val raw = FloatArray(n) { i -> if (cnt[i] > 0) sum[i] / cnt[i] else 255f }

        // Paper colour: average colour of the brightest blocks (the top ~15%), which on a page photo are paper.
        val sorted = raw.copyOf().also { it.sort() }
        val threshold = sorted[(n * 0.85f).toInt().coerceIn(0, n - 1)]
        var ar = 0f
        var ag = 0f
        var ab = 0f
        var an = 0
        for (i in 0 until n) {
            if (cnt[i] > 0 && raw[i] >= threshold) {
                ar += sumR[i] / cnt[i]
                ag += sumG[i] / cnt[i]
                ab += sumB[i] / cnt[i]
                an++
            }
        }
        val tint = floatArrayOf(1f, 1f, 1f)
        if (an > 0) {
            ar /= an; ag /= an; ab /= an
            val l = (0.299f * ar + 0.587f * ag + 0.114f * ab).coerceAtLeast(1f)
            tint[0] = (ar / l).coerceIn(0.75f, 1.35f)
            tint[1] = (ag / l).coerceIn(0.75f, 1.35f)
            tint[2] = (ab / l).coerceIn(0.75f, 1.35f)
        }

        // Ink pulls the block average down: take the brightest neighbour (the paper), then smooth.
        var grid = maxFilter3(raw, gw, gh)
        grid = meanFilter3(grid, gw, gh)
        return PaperMap(grid, gw, gh, cell, tint)
    }

    /** Divides by the estimated paper brightness (flattens shadows and uneven light), then boosts contrast. */
    private fun scanFilter(src: Bitmap, dst: Bitmap) {
        val w = src.width
        val h = src.height
        val map = buildPaperMap(src)
        val cell = map.cell
        val gw = map.gw
        val gh = map.gh
        val grid = map.grid
        val row = IntArray(w)

        val x0s = IntArray(w)
        val x1s = IntArray(w)
        val fxs = FloatArray(w)
        for (x in 0 until w) {
            val gxf = ((x + 0.5f) / cell - 0.5f).coerceIn(0f, (gw - 1).toFloat())
            val x0 = gxf.toInt()
            x0s[x] = x0
            x1s[x] = min(x0 + 1, gw - 1)
            fxs[x] = gxf - x0
        }
        for (y in 0 until h) {
            src.getPixels(row, 0, w, 0, y, w, 1)
            val gyf = ((y + 0.5f) / cell - 0.5f).coerceIn(0f, (gh - 1).toFloat())
            val y0 = gyf.toInt()
            val y1 = min(y0 + 1, gh - 1)
            val fy = gyf - y0
            for (x in 0 until w) {
                val fx = fxs[x]
                val top = grid[y0 * gw + x0s[x]] * (1f - fx) + grid[y0 * gw + x1s[x]] * fx
                val bot = grid[y1 * gw + x0s[x]] * (1f - fx) + grid[y1 * gw + x1s[x]] * fx
                val bg = max(top * (1f - fy) + bot * fy, 24f)
                val ratio = luma(row[x]) / bg
                var v = ((ratio - 0.42f) / (0.90f - 0.42f)).coerceIn(0f, 1f)
                v = v * v * (3f - 2f * v)
                val g = (v * 255f).toInt()
                row[x] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
            }
            dst.setPixels(row, 0, w, 0, y, w, 1)
        }
    }

    /**
     * Colour version of [scanFilter]. Same idea (paper = reference white, shadows flattened) but:
     *  1. the paper colour is measured and removed, so a warm lamp does not leave a yellow page;
     *  2. the luminance goes through a slightly gentler contrast curve than the black & white one;
     *  3. only pixels that really are coloured (ink, stamps, highlighters, logos, photos on the page) keep
     *     their hue and get a small saturation boost and a lightness floor so they do not turn black;
     *     everything that is nearly neutral (paper, black text, shadows) is forced to pure gray, which is
     *     what makes it a scan and not just a normal photo.
     */
    private fun colorScanFilter(src: Bitmap, dst: Bitmap) {
        val w = src.width
        val h = src.height
        val map = buildPaperMap(src)
        val cell = map.cell
        val gw = map.gw
        val gh = map.gh
        val grid = map.grid
        val invTintR = 1f / map.tint[0]
        val invTintG = 1f / map.tint[1]
        val invTintB = 1f / map.tint[2]
        val row = IntArray(w)

        val x0s = IntArray(w)
        val x1s = IntArray(w)
        val fxs = FloatArray(w)
        for (x in 0 until w) {
            val gxf = ((x + 0.5f) / cell - 0.5f).coerceIn(0f, (gw - 1).toFloat())
            val x0 = gxf.toInt()
            x0s[x] = x0
            x1s[x] = min(x0 + 1, gw - 1)
            fxs[x] = gxf - x0
        }
        for (y in 0 until h) {
            src.getPixels(row, 0, w, 0, y, w, 1)
            val gyf = ((y + 0.5f) / cell - 0.5f).coerceIn(0f, (gh - 1).toFloat())
            val y0 = gyf.toInt()
            val y1 = min(y0 + 1, gh - 1)
            val fy = gyf - y0
            for (x in 0 until w) {
                val fx = fxs[x]
                val top = grid[y0 * gw + x0s[x]] * (1f - fx) + grid[y0 * gw + x1s[x]] * fx
                val bot = grid[y1 * gw + x0s[x]] * (1f - fx) + grid[y1 * gw + x1s[x]] * fx
                val bg = max(top * (1f - fy) + bot * fy, 24f)
                val inv = 1f / bg
                val p = row[x]
                // Colour relative to the local paper (1.0 = paper), tint removed.
                val rr = (((p shr 16) and 0xFF) * inv * invTintR).coerceAtMost(1.25f)
                val gg = (((p shr 8) and 0xFF) * inv * invTintG).coerceAtMost(1.25f)
                val bb = ((p and 0xFF) * inv * invTintB).coerceAtMost(1.25f)
                val lr = 0.299f * rr + 0.587f * gg + 0.114f * bb

                // Lightness: same contrast idea as the B/W scan, a bit softer so mid colours survive.
                val t = smooth(0.32f, 0.88f, lr)
                // Colourfulness (absolute, so noise on dark/neutral pixels does not count).
                val d = max(rr, max(gg, bb)) - min(rr, min(gg, bb))
                val k = smooth(0.07f, 0.22f, d) * smooth(0.04f, 0.14f, lr)
                // Coloured pixels keep (a bit more than) their own lightness instead of being pushed to black.
                val tl = t + (min(1f, lr * 1.12f) - t) * k
                val gain = (tl / max(lr, 0.02f)).coerceAtMost(6f)
                val sat = 1f + 0.2f * k
                val r = (tl + (rr * gain - tl) * k * sat).coerceIn(0f, 1f)
                val g = (tl + (gg * gain - tl) * k * sat).coerceIn(0f, 1f)
                val b = (tl + (bb * gain - tl) * k * sat).coerceIn(0f, 1f)
                row[x] = (0xFF shl 24) or
                    ((r * 255f + 0.5f).toInt() shl 16) or
                    ((g * 255f + 0.5f).toInt() shl 8) or
                    (b * 255f + 0.5f).toInt()
            }
            dst.setPixels(row, 0, w, 0, y, w, 1)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // HDR
    // ---------------------------------------------------------------------------------------------

    /** [frames] must be ordered darkest to brightest. The middle one is the EXIF/orientation reference. */
    fun hdrAndSave(
        context: Context,
        frames: List<NightProcessor.Frame>,
        mirror: Boolean,
        quality: Int,
        prefix: String,
        enhance: Float
    ): Uri? {
        if (frames.isEmpty()) return null
        gate.acquireUninterruptibly()
        val bmps = ArrayList<Bitmap>()
        try {
            val name = "${prefix}_HDR_${newStamp()}.jpg"
            val ref = frames[frames.size / 2]
            if (frames.size < 2) return PhotoEnhancer.saveRaw(context, ref.jpeg, name)
            for (f in frames) {
                val b = decode(f.jpeg, HDR_MAX_PIXELS) ?: continue
                if (bmps.isNotEmpty() && (b.width != bmps[0].width || b.height != bmps[0].height)) {
                    b.recycle()
                    continue
                }
                bmps.add(b)
            }
            if (bmps.size < 2) return PhotoEnhancer.saveRaw(context, ref.jpeg, name)
            val fused: Bitmap? = try { fuse(bmps) } catch (t: Throwable) {
                Log.w(TAG, "fusion failed", t)
                null
            }
            if (fused == null) return PhotoEnhancer.saveRaw(context, ref.jpeg, name)
            if (enhance > 0f) {
                try { PhotoEnhancer.enhanceInPlace(fused, enhance) } catch (t: Throwable) { Log.w(TAG, "enhance failed", t) }
            }
            val uri = saveBitmap(context, fused, name, quality, ref, mirror)
            fused.recycle()
            return uri ?: PhotoEnhancer.saveRaw(context, ref.jpeg, name)
        } finally {
            for (b in bmps) b.recycle()
            gate.release()
        }
    }

    private fun fuse(bmps: List<Bitmap>): Bitmap {
        val w = bmps[0].width
        val h = bmps[0].height
        val n = bmps.size
        val f = 4
        val lw = (w + f - 1) / f
        val lh = (h + f - 1) / f
        val low = Array(n) { FloatArray(lw * lh) }
        val cnt = IntArray(lw * lh)
        val row = IntArray(w)

        for (y in 0 until h) {
            val base = (y / f) * lw
            for (x in 0 until w) cnt[base + x / f]++
        }
        for (i in 0 until n) {
            val acc = low[i]
            for (y in 0 until h) {
                bmps[i].getPixels(row, 0, w, 0, y, w, 1)
                val base = (y / f) * lw
                for (x in 0 until w) acc[base + x / f] += luma(row[x]).toFloat()
            }
        }
        // Well-exposedness weight of each low-res cell: highest around mid grey
        val twoSigma2 = 2f * 0.22f * 0.22f
        for (i in 0 until n) {
            val a = low[i]
            for (k in a.indices) {
                val l = a[k] / cnt[k] / 255f
                a[k] = exp(-((l - 0.5f) * (l - 0.5f)) / twoSigma2) + 1e-4f
            }
        }

        val x0s = IntArray(w)
        val x1s = IntArray(w)
        val fxs = FloatArray(w)
        for (x in 0 until w) {
            val gxf = ((x + 0.5f) / f - 0.5f).coerceIn(0f, (lw - 1).toFloat())
            val x0 = gxf.toInt()
            x0s[x] = x0
            x1s[x] = min(x0 + 1, lw - 1)
            fxs[x] = gxf - x0
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val rows = Array(n) { IntArray(w) }
        val outRow = IntArray(w)
        for (y in 0 until h) {
            for (i in 0 until n) bmps[i].getPixels(rows[i], 0, w, 0, y, w, 1)
            val gyf = ((y + 0.5f) / f - 0.5f).coerceIn(0f, (lh - 1).toFloat())
            val y0 = gyf.toInt()
            val y1 = min(y0 + 1, lh - 1)
            val fy = gyf - y0
            for (x in 0 until w) {
                val fx = fxs[x]
                var sw = 0f
                var r = 0f
                var g = 0f
                var b = 0f
                for (i in 0 until n) {
                    val wg = low[i]
                    val top = wg[y0 * lw + x0s[x]] * (1f - fx) + wg[y0 * lw + x1s[x]] * fx
                    val bot = wg[y1 * lw + x0s[x]] * (1f - fx) + wg[y1 * lw + x1s[x]] * fx
                    val wt = top * (1f - fy) + bot * fy
                    val p = rows[i][x]
                    r += wt * ((p shr 16) and 0xFF)
                    g += wt * ((p shr 8) and 0xFF)
                    b += wt * (p and 0xFF)
                    sw += wt
                }
                val ir = (r / sw).roundToInt().coerceIn(0, 255)
                val ig = (g / sw).roundToInt().coerceIn(0, 255)
                val ib = (b / sw).roundToInt().coerceIn(0, 255)
                outRow[x] = (0xFF shl 24) or (ir shl 16) or (ig shl 8) or ib
            }
            out.setPixels(outRow, 0, w, 0, y, w, 1)
        }
        return out
    }

    // ---------------------------------------------------------------------------------------------
    // Exposure compensation helpers (HDR bracketing)
    // ---------------------------------------------------------------------------------------------

    fun currentEvIndex(camera: Camera?): Int? =
        try { camera?.cameraInfo?.exposureState?.exposureCompensationIndex } catch (_: Throwable) { null }

    private suspend fun applyEvIndex(context: Context, camera: Camera, index: Int) =
        suspendCancellableCoroutine<Unit> { cont ->
            try {
                val future = camera.cameraControl.setExposureCompensationIndex(index)
                future.addListener(
                    { if (cont.isActive) cont.resume(Unit) },
                    ContextCompat.getMainExecutor(context)
                )
            } catch (t: Throwable) {
                if (cont.isActive) cont.resume(Unit)
            }
        }

    /** Sets the exposure compensation to [stops] EV. Returns false if the camera does not support it. */
    suspend fun setEvStops(context: Context, camera: Camera?, stops: Float): Boolean {
        val cam = camera ?: return false
        val state = cam.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) return false
        val step = state.exposureCompensationStep.toFloat()
        if (step <= 0f) return false
        val range = state.exposureCompensationRange
        val index = (stops / step).roundToInt().coerceIn(range.lower, range.upper)
        applyEvIndex(context, cam, index)
        return true
    }

    suspend fun restoreEvIndex(context: Context, camera: Camera?, index: Int?) {
        if (camera == null || index == null) return
        applyEvIndex(context, camera, index)
    }

    // ---------------------------------------------------------------------------------------------
    // Long exposure
    // ---------------------------------------------------------------------------------------------

    /**
     * Accumulates frames one at a time (constant memory). [trails] = true keeps the brightest value of
     * every pixel (light trails); false averages (smooth water, crowds, less noise).
     * Up to ~120 frames fit the 16-bit sum.
     */
    class LongExposure(private val trails: Boolean) {
        private var w = 0
        private var h = 0
        private var sum: ShortArray? = null
        private var peak: ByteArray? = null
        private var ref: NightProcessor.Frame? = null

        var count = 0
            private set

        /** Adds a frame. Returns false if it could not be decoded or has a different size. */
        fun add(frame: NightProcessor.Frame): Boolean {
            val bmp = decode(frame.jpeg, STACK_MAX_PIXELS) ?: return false
            try {
                if (count == 0) {
                    w = bmp.width
                    h = bmp.height
                    if (trails) peak = ByteArray(w * h * 3) else sum = ShortArray(w * h * 3)
                    ref = frame
                } else if (bmp.width != w || bmp.height != h) {
                    return false
                }
                val s = sum
                val pk = peak
                val row = IntArray(w)
                for (y in 0 until h) {
                    bmp.getPixels(row, 0, w, 0, y, w, 1)
                    var i = y * w * 3
                    for (x in 0 until w) {
                        val p = row[x]
                        val r = (p shr 16) and 0xFF
                        val g = (p shr 8) and 0xFF
                        val b = p and 0xFF
                        if (pk != null) {
                            if (r > (pk[i].toInt() and 0xFF)) pk[i] = r.toByte()
                            if (g > (pk[i + 1].toInt() and 0xFF)) pk[i + 1] = g.toByte()
                            if (b > (pk[i + 2].toInt() and 0xFF)) pk[i + 2] = b.toByte()
                        } else if (s != null) {
                            s[i] = (s[i] + r).toShort()
                            s[i + 1] = (s[i + 1] + g).toShort()
                            s[i + 2] = (s[i + 2] + b).toShort()
                        }
                        i += 3
                    }
                }
                count++
                return true
            } finally {
                bmp.recycle()
            }
        }

        fun finish(context: Context, mirror: Boolean, quality: Int, prefix: String, enhance: Float): Uri? {
            val reference = ref ?: return null
            gate.acquireUninterruptibly()
            try {
                val name = "${prefix}_LONGEXP_${newStamp()}.jpg"
                val out: Bitmap = try {
                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                } catch (t: Throwable) {
                    Log.w(TAG, "long exposure alloc failed", t)
                    return PhotoEnhancer.saveRaw(context, reference.jpeg, name)
                }
                val s = sum
                val pk = peak
                val n = max(count, 1)
                val row = IntArray(w)
                for (y in 0 until h) {
                    var i = y * w * 3
                    for (x in 0 until w) {
                        val r: Int
                        val g: Int
                        val b: Int
                        if (pk != null) {
                            r = pk[i].toInt() and 0xFF
                            g = pk[i + 1].toInt() and 0xFF
                            b = pk[i + 2].toInt() and 0xFF
                        } else if (s != null) {
                            r = (s[i] / n).coerceIn(0, 255)
                            g = (s[i + 1] / n).coerceIn(0, 255)
                            b = (s[i + 2] / n).coerceIn(0, 255)
                        } else {
                            r = 0
                            g = 0
                            b = 0
                        }
                        row[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        i += 3
                    }
                    out.setPixels(row, 0, w, 0, y, w, 1)
                }
                sum = null
                peak = null
                if (enhance > 0f) {
                    try { PhotoEnhancer.enhanceInPlace(out, enhance) } catch (t: Throwable) { Log.w(TAG, "enhance failed", t) }
                }
                val uri = saveBitmap(context, out, name, quality, reference, mirror)
                out.recycle()
                return uri ?: PhotoEnhancer.saveRaw(context, reference.jpeg, name)
            } finally {
                gate.release()
            }
        }
    }
}
