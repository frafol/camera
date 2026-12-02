package it.frafol.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.PointF
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.camera.core.ImageProxy
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Software portrait mode.
 *
 *  1. SUBJECT MATTE: person segmentation (ML Kit). If there is no person, or the user tapped something that is
 *     not a person, an edge-aware geodesic selection grown from the tap point is used instead.
 *  2. MATTE REFINEMENT: guided filter on the photo luminance, so hair and edges follow the real picture.
 *  3. BOKEH: disc blur gathered ONLY from background pixels (no halo of the subject's colours), bright spots
 *     are emphasised into bokeh discs, blur radius grows with distance from the subject.
 *  4. LIGHTING: Studio / Contour act on subject and background separately, using the matte.
 *
 * The very same pipeline (at low resolution) drives the live preview.
 */
object PortraitBokehProcessor {

    private const val WORK_LONG_SIDE = 800
    private const val MAX_OUTPUT_LONG_SIDE = 4600
    private const val LIVE_LONG_SIDE = 288
    private const val DISC_SAMPLES = 88

    class Matte(val w: Int, val h: Int, val alpha: FloatArray, val person: Boolean)

    class LiveOverlay(val bitmap: Bitmap, val person: Boolean)

    // ---------------------------------------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------------------------------------

    fun processAndSave(
        context: Context,
        imageProxy: ImageProxy,
        subjectNorm: PointF,
        subjectTapped: Boolean,
        previewMirrored: Boolean,
        aperture: Float,
        blurStrength: Float,
        lightingMode: PortraitLightingMode,
        jpegQuality: Int,
        mirrorHorizontal: Boolean,
        filePrefix: String,
        enhanceStrength: Float = 0f
    ): Uri? {
        val bytes: ByteArray
        val rotation: Int
        try {
            val buffer = imageProxy.planes[0].buffer
            bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            rotation = imageProxy.imageInfo.rotationDegrees
        } finally {
            imageProxy.close()
        }
        val fileName = "${filePrefix}_PORTRAIT_" +
            SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(System.currentTimeMillis())

        return try {
            val exifRotation = try {
                val exif = ExifInterface(ByteArrayInputStream(bytes))
                when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> rotation
                }
            } catch (_: Exception) { rotation }

            // Decode (bounded size, so a 50 MP frame cannot exhaust the heap)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val longSide = max(bounds.outWidth, bounds.outHeight)
            var sample = 1
            while (longSide / sample > MAX_OUTPUT_LONG_SIDE) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inMutable = true
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return saveBytes(context, bytes, fileName)
            var upright = transformBitmap(raw, exifRotation, mirrorHorizontal)
            if (upright !== raw) raw.recycle()
            if (!upright.isMutable) {
                val copy = upright.copy(Bitmap.Config.ARGB_8888, true)
                upright.recycle()
                upright = copy ?: return saveBytes(context, bytes, fileName)
            }

            // Tap coordinates are in preview space (mirrored for the front camera)
            val flip = previewMirrored != mirrorHorizontal
            val subject = PointF(if (flip) 1f - subjectNorm.x else subjectNorm.x, subjectNorm.y)

            applyPortrait(upright, subject, subjectTapped, aperture, blurStrength, lightingMode)

            if (enhanceStrength > 0f) {
                try { PhotoEnhancer.enhanceInPlace(upright, enhanceStrength) } catch (_: Throwable) {}
            }

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$fileName.jpg")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Camera")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    upright.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(75, 100), out)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                    context.contentResolver.update(uri, done, null, null)
                }
            }
            upright.recycle()
            uri
        } catch (t: Throwable) {
            t.printStackTrace()
            // never lose the shot: save the untouched photo
            saveBytes(context, bytes, fileName)
        }
    }

    /** Live preview: a frame from ImageAnalysis -> overlay (blurred background, transparent subject). */
    fun analyzeFrame(
        proxy: ImageProxy,
        subjectNorm: PointF,
        subjectTapped: Boolean,
        aperture: Float,
        blurStrength: Float
    ): LiveOverlay? {
        return try {
            val full = proxy.toBitmap()
            val rot = proxy.imageInfo.rotationDegrees
            val scale = LIVE_LONG_SIDE.toFloat() / max(full.width, full.height)
            val m = Matrix().apply {
                postScale(scale, scale)
                if (rot != 0) postRotate(rot.toFloat())
            }
            val frame = Bitmap.createBitmap(full, 0, 0, full.width, full.height, m, true)
            if (frame !== full) full.recycle()
            val seg = PortraitSegmenter.segment(frame, stream = true)
            val overlay = buildOverlay(frame, subjectNorm, subjectTapped, aperture, blurStrength, seg)
            frame.recycle()
            overlay
        } catch (_: Throwable) {
            null
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Pipeline
    // ---------------------------------------------------------------------------------------------

    private fun blurRadiusFraction(aperture: Float, blurStrength: Float): Float {
        val f = aperture.coerceIn(1.4f, 16f)
        val apertureFactor = (1.4f / f).pow(0.9f)           // f/1.4 -> 1.0, f/2 -> .72, f/4 -> .38, f/8 -> .20
        return 0.04f * apertureFactor * blurStrength.coerceIn(0f, 1f)
    }

    private fun applyPortrait(
        bmp: Bitmap,
        subjectNorm: PointF,
        tapped: Boolean,
        aperture: Float,
        blurStrength: Float,
        lighting: PortraitLightingMode
    ) {
        val bw = bmp.width
        val bh = bmp.height
        val ws = WORK_LONG_SIDE.toFloat() / max(bw, bh)
        val ww = max(32, (bw * min(1f, ws)).roundToInt())
        val wh = max(32, (bh * min(1f, ws)).roundToInt())
        val work = Bitmap.createScaledBitmap(bmp, ww, wh, true)
        val px = IntArray(ww * wh)
        work.getPixels(px, 0, ww, 0, 0, ww, wh)

        val seg = PortraitSegmenter.segment(work, stream = false)
        if (work !== bmp) work.recycle()
        val matte = buildMatte(px, ww, wh, subjectNorm, tapped, seg)

        val radius = blurRadiusFraction(aperture, blurStrength) * max(ww, wh)
        val bg: IntArray? = if (radius >= 1.2f) renderBackground(px, ww, wh, matte.alpha, radius) else null
        compositeFullRes(bmp, matte.alpha, bg, ww, wh, subjectNorm, lighting)
    }

    private fun buildOverlay(
        frame: Bitmap,
        subjectNorm: PointF,
        tapped: Boolean,
        aperture: Float,
        blurStrength: Float,
        seg: PortraitSegmenter.Mask?
    ): LiveOverlay? {
        val w = frame.width
        val h = frame.height
        val px = IntArray(w * h)
        frame.getPixels(px, 0, w, 0, 0, w, h)
        val matte = buildMatte(px, w, h, subjectNorm, tapped, seg)
        val radius = blurRadiusFraction(aperture, blurStrength) * max(w, h)
        if (radius < 0.8f) return null
        val bg = renderBackground(px, w, h, matte.alpha, radius)
        val out = IntArray(w * h)
        for (i in out.indices) {
            val a = ((1f - matte.alpha[i]) * 255f).roundToInt().coerceIn(0, 255)
            out[i] = (a shl 24) or (bg[i] and 0xFFFFFF)
        }
        return LiveOverlay(Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888), matte.person)
    }

    /** Subject matte (1 = subject, 0 = background) at the given resolution. */
    private fun buildMatte(
        px: IntArray, w: Int, h: Int,
        subjectNorm: PointF, tapped: Boolean,
        seg: PortraitSegmenter.Mask?
    ): Matte {
        val n = w * h
        val sx = (subjectNorm.x * (w - 1)).roundToInt().coerceIn(0, w - 1)
        val sy = (subjectNorm.y * (h - 1)).roundToInt().coerceIn(0, h - 1)

        var raw: FloatArray? = null
        var person = false
        if (seg != null) {
            val up = resizeBilinear(seg.data, seg.w, seg.h, w, h)
            var cnt = 0
            for (v in up) if (v > 0.5f) cnt++
            val coverage = cnt.toFloat() / n
            // is the tapped point (or its close surroundings) on the person?
            val r = max(3, (max(w, h) * 0.04f).roundToInt())
            var near = 0f
            for (y in max(0, sy - r)..min(h - 1, sy + r) step 2) {
                for (x in max(0, sx - r)..min(w - 1, sx + r) step 2) near = max(near, up[y * w + x])
            }
            if (coverage > 0.012f && (!tapped || near > 0.5f)) {
                raw = up
                person = true
            }
        }
        if (raw == null) raw = geodesicSubject(px, w, h, sx, sy)

        // guided filter: snap the matte to the real edges of the photo
        val luma = FloatArray(n)
        for (i in 0 until n) {
            val c = px[i]
            luma[i] = (0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)) / 255f
        }
        val r = max(3, (max(w, h) * 0.008f).roundToInt())
        val refined = guidedFilter(luma, raw, w, h, r, 2e-4f)
        for (i in 0 until n) refined[i] = smoothstep(0.28f, 0.72f, refined[i])
        return Matte(w, h, refined, person)
    }

    // ---------------------------------------------------------------------------------------------
    // Background (bokeh)
    // ---------------------------------------------------------------------------------------------

    private fun renderBackground(px: IntArray, w: Int, h: Int, matte: FloatArray, radiusPx: Float): IntArray {
        val n = w * h
        // distance (px) from the subject: blur ramps up away from it, like real depth
        val dist = FloatArray(n)
        val big = 1e6f
        for (i in 0 until n) dist[i] = if (matte[i] > 0.5f) 0f else big
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            var d = dist[i]
            if (x > 0) d = min(d, dist[i - 1] + 1f)
            if (y > 0) {
                d = min(d, dist[i - w] + 1f)
                if (x > 0) d = min(d, dist[i - w - 1] + 1.414f)
                if (x < w - 1) d = min(d, dist[i - w + 1] + 1.414f)
            }
            dist[i] = d
        }
        for (y in h - 1 downTo 0) for (x in w - 1 downTo 0) {
            val i = y * w + x
            var d = dist[i]
            if (x < w - 1) d = min(d, dist[i + 1] + 1f)
            if (y < h - 1) {
                d = min(d, dist[i + w] + 1f)
                if (x < w - 1) d = min(d, dist[i + w + 1] + 1.414f)
                if (x > 0) d = min(d, dist[i + w - 1] + 1.414f)
            }
            dist[i] = d
        }
        val ramp = max(w, h) * 0.06f

        val ox = FloatArray(DISC_SAMPLES)
        val oy = FloatArray(DISC_SAMPLES)
        val golden = 2.399963f
        for (k in 0 until DISC_SAMPLES) {
            val rr = sqrt((k + 0.5f) / DISC_SAMPLES)
            ox[k] = rr * cos(k * golden)
            oy[k] = rr * sin(k * golden)
        }

        val outR = FloatArray(n)
        val outG = FloatArray(n)
        val outB = FloatArray(n)
        IntStream.range(0, h).parallel().forEach { y ->
            for (x in 0 until w) {
                val i = y * w + x
                val c0 = px[i]
                if (matte[i] > 0.985f) {
                    outR[i] = ((c0 shr 16) and 0xFF).toFloat()
                    outG[i] = ((c0 shr 8) and 0xFF).toFloat()
                    outB[i] = (c0 and 0xFF).toFloat()
                    continue
                }
                val rad = radiusPx * (0.5f + 0.5f * smoothstep(0f, ramp, dist[i]))
                var aR = 0f; var aG = 0f; var aB = 0f; var aW = 0f
                for (k in 0 until DISC_SAMPLES) {
                    val sx = (x + ox[k] * rad).roundToInt().coerceIn(0, w - 1)
                    val sy = (y + oy[k] * rad).roundToInt().coerceIn(0, h - 1)
                    val j = sy * w + sx
                    val bgw = 1f - matte[j]
                    if (bgw < 0.03f) continue
                    val c = px[j]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    val luma = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
                    val hl = ((luma - 0.72f) / 0.28f).coerceIn(0f, 1f)
                    val wgt = bgw * bgw * (1f + 5f * hl * hl)   // bright spots become bokeh discs
                    aR += r * wgt; aG += g * wgt; aB += b * wgt; aW += wgt
                }
                if (aW > 1e-3f) {
                    outR[i] = aR / aW; outG[i] = aG / aW; outB[i] = aB / aW
                } else {
                    outR[i] = ((c0 shr 16) and 0xFF).toFloat()
                    outG[i] = ((c0 shr 8) and 0xFF).toFloat()
                    outB[i] = (c0 and 0xFF).toFloat()
                }
            }
        }
        // light smoothing removes the sampling pattern
        val sr = boxBlur(outR, w, h, 1)
        val sg = boxBlur(outG, w, h, 1)
        val sb = boxBlur(outB, w, h, 1)
        val out = IntArray(n)
        for (i in 0 until n) {
            out[i] = (0xFF shl 24) or
                (sr[i].roundToInt().coerceIn(0, 255) shl 16) or
                (sg[i].roundToInt().coerceIn(0, 255) shl 8) or
                sb[i].roundToInt().coerceIn(0, 255)
        }
        return out
    }

    // ---------------------------------------------------------------------------------------------
    // Final composition at full resolution (in horizontal bands, in place)
    // ---------------------------------------------------------------------------------------------

    private fun compositeFullRes(
        bmp: Bitmap, matte: FloatArray, bg: IntArray?, ww: Int, wh: Int,
        subjectNorm: PointF, lighting: PortraitLightingMode
    ) {
        val bw = bmp.width
        val bh = bmp.height
        val xi0 = IntArray(bw); val xi1 = IntArray(bw); val xf = FloatArray(bw)
        for (x in 0 until bw) {
            val fx = ((x + 0.5f) * ww / bw - 0.5f).coerceIn(0f, ww - 1f)
            val x0 = fx.toInt()
            xi0[x] = x0; xi1[x] = min(x0 + 1, ww - 1); xf[x] = fx - x0
        }
        val studio = lighting == PortraitLightingMode.STUDIO
        val contour = lighting == PortraitLightingMode.CONTOUR
        val relight = studio || contour
        val subjGain = if (studio) 1.07f else 1.0f
        val bgGain = if (studio) 0.90f else if (contour) 0.62f else 1f
        val contrast = if (contour) 1.14f else if (studio) 1.04f else 1f
        val vig = if (contour) 0.22f else if (studio) 0.08f else 0f
        val cx = subjectNorm.x * bw
        val cy = subjectNorm.y * bh
        val vigNorm = 1f / max(bw, bh)

        val band = 128
        val bands = (bh + band - 1) / band
        IntStream.range(0, bands).parallel().forEach { b ->
            val y0b = b * band
            val rows = min(band, bh - y0b)
            val buf = IntArray(rows * bw)
            synchronized(bmp) { bmp.getPixels(buf, 0, bw, 0, y0b, bw, rows) }
            for (ry in 0 until rows) {
                val y = y0b + ry
                val fy = ((y + 0.5f) * wh / bh - 0.5f).coerceIn(0f, wh - 1f)
                val y0 = fy.toInt()
                val y1 = min(y0 + 1, wh - 1)
                val yf = fy - y0
                val dy = (y - cy) * vigNorm
                for (x in 0 until bw) {
                    val x0 = xi0[x]; val x1 = xi1[x]; val fxw = xf[x]
                    val a00 = matte[y0 * ww + x0]; val a01 = matte[y0 * ww + x1]
                    val a10 = matte[y1 * ww + x0]; val a11 = matte[y1 * ww + x1]
                    val a = (a00 * (1 - fxw) + a01 * fxw) * (1 - yf) + (a10 * (1 - fxw) + a11 * fxw) * yf
                    val idx = ry * bw + x
                    val sp = buf[idx]
                    var r = ((sp shr 16) and 0xFF).toFloat()
                    var g = ((sp shr 8) and 0xFF).toFloat()
                    var bl = (sp and 0xFF).toFloat()
                    if (bg != null && a < 0.995f) {
                        val p00 = bg[y0 * ww + x0]; val p01 = bg[y0 * ww + x1]
                        val p10 = bg[y1 * ww + x0]; val p11 = bg[y1 * ww + x1]
                        val br = bil(p00 shr 16 and 0xFF, p01 shr 16 and 0xFF, p10 shr 16 and 0xFF, p11 shr 16 and 0xFF, fxw, yf)
                        val bgc = bil(p00 shr 8 and 0xFF, p01 shr 8 and 0xFF, p10 shr 8 and 0xFF, p11 shr 8 and 0xFF, fxw, yf)
                        val bb = bil(p00 and 0xFF, p01 and 0xFF, p10 and 0xFF, p11 and 0xFF, fxw, yf)
                        r = r * a + br * (1f - a)
                        g = g * a + bgc * (1f - a)
                        bl = bl * a + bb * (1f - a)
                    }
                    if (relight) {
                        val gain = bgGain + (subjGain - bgGain) * a
                        val c = 1f + (contrast - 1f) * a
                        val dx = (x - cx) * vigNorm
                        val v = 1f - vig * smoothstep(0.30f, 0.95f, sqrt(dx * dx + dy * dy))
                        val k = gain * v
                        r = ((r - 128f) * c + 128f) * k
                        g = ((g - 128f) * c + 128f) * k
                        bl = ((bl - 128f) * c + 128f) * k
                        if (contour) { r *= 1f + 0.03f * a; bl *= 1f - 0.03f * a }   // warm subject
                    }
                    buf[idx] = (0xFF shl 24) or
                        (r.roundToInt().coerceIn(0, 255) shl 16) or
                        (g.roundToInt().coerceIn(0, 255) shl 8) or
                        bl.roundToInt().coerceIn(0, 255)
                }
            }
            synchronized(bmp) { bmp.setPixels(buf, 0, bw, 0, y0b, bw, rows) }
        }
    }

    private fun bil(c00: Int, c01: Int, c10: Int, c11: Int, fx: Float, fy: Float): Float =
        (c00 * (1 - fx) + c01 * fx) * (1 - fy) + (c10 * (1 - fx) + c11 * fx) * fy

    // ---------------------------------------------------------------------------------------------
    // Fallback: subject selection grown from the tap point (non-person subjects)
    // ---------------------------------------------------------------------------------------------

    private fun geodesicSubject(px: IntArray, w: Int, h: Int, sx: Int, sy: Int): FloatArray {
        val gl = 192
        val sc = gl.toFloat() / max(w, h)
        val gw = max(8, (w * sc).roundToInt())
        val gh = max(8, (h * sc).roundToInt())
        val r = FloatArray(gw * gh); val g = FloatArray(gw * gh); val b = FloatArray(gw * gh)
        val bx = w.toFloat() / gw
        val by = h.toFloat() / gh
        for (y in 0 until gh) for (x in 0 until gw) {
            val xs = (x * bx).toInt(); val xe = min(w, max(xs + 1, ((x + 1) * bx).toInt()))
            val ys = (y * by).toInt(); val ye = min(h, max(ys + 1, ((y + 1) * by).toInt()))
            var ar = 0; var ag = 0; var ab = 0; var c = 0
            for (yy in ys until ye) for (xx in xs until xe) {
                val p = px[yy * w + xx]
                ar += (p shr 16) and 0xFF; ag += (p shr 8) and 0xFF; ab += p and 0xFF; c++
            }
            val i = y * gw + x
            r[i] = ar.toFloat() / c; g[i] = ag.toFloat() / c; b[i] = ab.toFloat() / c
        }
        val seedX = (sx.toFloat() / w * gw).toInt().coerceIn(0, gw - 1)
        val seedY = (sy.toFloat() / h * gh).toInt().coerceIn(0, gh - 1)
        val inf = 1e9f
        val dist = FloatArray(gw * gh) { inf }
        for (y in max(0, seedY - 2)..min(gh - 1, seedY + 2)) for (x in max(0, seedX - 2)..min(gw - 1, seedX + 2)) {
            dist[y * gw + x] = 0f
        }
        fun step(i: Int, j: Int, len: Float): Float {
            val d = (abs(r[i] - r[j]) + abs(g[i] - g[j]) + abs(b[i] - b[j])) / 765f
            return dist[j] + (0.45f + 120f * max(0f, d - 0.03f)) * len
        }
        repeat(3) {
            for (y in 0 until gh) for (x in 0 until gw) {
                val i = y * gw + x
                var d = dist[i]
                if (x > 0) d = min(d, step(i, i - 1, 1f))
                if (y > 0) {
                    d = min(d, step(i, i - gw, 1f))
                    if (x > 0) d = min(d, step(i, i - gw - 1, 1.414f))
                    if (x < gw - 1) d = min(d, step(i, i - gw + 1, 1.414f))
                }
                dist[i] = d
            }
            for (y in gh - 1 downTo 0) for (x in gw - 1 downTo 0) {
                val i = y * gw + x
                var d = dist[i]
                if (x < gw - 1) d = min(d, step(i, i + 1, 1f))
                if (y < gh - 1) {
                    d = min(d, step(i, i + gw, 1f))
                    if (x < gw - 1) d = min(d, step(i, i + gw + 1, 1.414f))
                    if (x > 0) d = min(d, step(i, i + gw - 1, 1.414f))
                }
                dist[i] = d
            }
        }
        val t0 = 0.07f * gl
        val t1 = 0.20f * gl
        val small = FloatArray(gw * gh)
        for (y in 0 until gh) for (x in 0 until gw) {
            val i = y * gw + x
            var m = 1f - smoothstep(t0, t1, dist[i])
            // keep the selection compact: soft ellipse around the tap
            val ex = (x - seedX).toFloat() / (gw * 0.34f)
            val ey = (y - seedY).toFloat() / (gh * 0.42f)
            m *= 1f - smoothstep(0.9f, 1.5f, sqrt(ex * ex + ey * ey))
            small[i] = m
        }
        return resizeBilinear(small, gw, gh, w, h)
    }

    // ---------------------------------------------------------------------------------------------
    // Math helpers
    // ---------------------------------------------------------------------------------------------

    private fun smoothstep(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun resizeBilinear(src: FloatArray, sw: Int, sh: Int, dw: Int, dh: Int): FloatArray {
        val out = FloatArray(dw * dh)
        for (y in 0 until dh) {
            val fy = ((y + 0.5f) * sh / dh - 0.5f).coerceIn(0f, sh - 1f)
            val y0 = fy.toInt(); val y1 = min(y0 + 1, sh - 1); val yf = fy - y0
            for (x in 0 until dw) {
                val fx = ((x + 0.5f) * sw / dw - 0.5f).coerceIn(0f, sw - 1f)
                val x0 = fx.toInt(); val x1 = min(x0 + 1, sw - 1); val xf = fx - x0
                out[y * dw + x] =
                    (src[y0 * sw + x0] * (1 - xf) + src[y0 * sw + x1] * xf) * (1 - yf) +
                    (src[y1 * sw + x0] * (1 - xf) + src[y1 * sw + x1] * xf) * yf
            }
        }
        return out
    }

    /** Mean over a (2r+1)^2 window, borders handled by shrinking the window. */
    private fun boxBlur(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            var sum = 0.0
            var cnt = 0
            for (x in 0..min(r, w - 1)) { sum += src[row + x]; cnt++ }
            for (x in 0 until w) {
                tmp[row + x] = (sum / cnt).toFloat()
                val add = x + r + 1
                if (add < w) { sum += src[row + add]; cnt++ }
                val rem = x - r
                if (rem >= 0) { sum -= src[row + rem]; cnt-- }
            }
        }
        for (x in 0 until w) {
            var sum = 0.0
            var cnt = 0
            for (y in 0..min(r, h - 1)) { sum += tmp[y * w + x]; cnt++ }
            for (y in 0 until h) {
                out[y * w + x] = (sum / cnt).toFloat()
                val add = y + r + 1
                if (add < h) { sum += tmp[add * w + x]; cnt++ }
                val rem = y - r
                if (rem >= 0) { sum -= tmp[rem * w + x]; cnt-- }
            }
        }
        return out
    }

    /** He et al. guided filter: edge-preserving smoothing of [p] using [guide] (grayscale 0..1). */
    private fun guidedFilter(guide: FloatArray, p: FloatArray, w: Int, h: Int, r: Int, eps: Float): FloatArray {
        val n = w * h
        val meanI = boxBlur(guide, w, h, r)
        val meanP = boxBlur(p, w, h, r)
        val corrIP = boxBlur(FloatArray(n) { guide[it] * p[it] }, w, h, r)
        val corrII = boxBlur(FloatArray(n) { guide[it] * guide[it] }, w, h, r)
        val a = FloatArray(n)
        val b = FloatArray(n)
        for (i in 0 until n) {
            val varI = corrII[i] - meanI[i] * meanI[i]
            val cov = corrIP[i] - meanI[i] * meanP[i]
            val ai = cov / (varI + eps)
            a[i] = ai
            b[i] = meanP[i] - ai * meanI[i]
        }
        val meanA = boxBlur(a, w, h, r)
        val meanB = boxBlur(b, w, h, r)
        return FloatArray(n) { (meanA[it] * guide[it] + meanB[it]).coerceIn(0f, 1f) }
    }

    // ---------------------------------------------------------------------------------------------
    // Misc
    // ---------------------------------------------------------------------------------------------

    private fun transformBitmap(src: Bitmap, rotationDeg: Int, mirror: Boolean): Bitmap {
        if (rotationDeg == 0 && !mirror) return src
        val m = Matrix()
        if (rotationDeg != 0) m.postRotate(rotationDeg.toFloat())
        if (mirror) m.postScale(-1f, 1f, src.width / 2f, src.height / 2f)
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    private fun saveBytes(context: Context, bytes: ByteArray, name: String): Uri? {
        return try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.jpg")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Camera")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                context.contentResolver.update(uri, done, null, null)
            }
            uri
        } catch (_: Throwable) { null }
    }
}
