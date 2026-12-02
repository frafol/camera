package it.frafol.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RadialGradient
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.camera.core.ImageProxy
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * High-resolution optical Bokeh blur and Portrait lighting engine.
 * Generates a soft circular bokeh proportional to the aperture (f/1.4 - f/16),
 * preserving the sharpness of the detected subject (face / focus point) and of high-contrast edges.
 */
object PortraitBokehProcessor {

    fun processAndSave(
        context: Context,
        imageProxy: ImageProxy,
        subjectNorm: PointF,
        aperture: Float,
        blurStrength: Float,
        lightingMode: PortraitLightingMode,
        jpegQuality: Int,
        mirrorHorizontal: Boolean,
        filePrefix: String,
        enhanceStrength: Float = 0f
    ): Uri? {
        return try {
            val buffer = imageProxy.planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            val rotation = imageProxy.imageInfo.rotationDegrees

            val exifRotation = try {
                val exif = ExifInterface(ByteArrayInputStream(bytes))
                when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> rotation
                }
            } catch (_: Exception) { rotation }

            val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            val upright = transformBitmap(raw, exifRotation, mirrorHorizontal)
            if (upright !== raw) raw.recycle()

            val finalBitmap = applyOpticalBokeh(
                source = upright,
                subjectNorm = subjectNorm,
                aperture = aperture,
                blurStrength = blurStrength,
                lightingMode = lightingMode
            )
            if (finalBitmap !== upright) upright.recycle()
            if (enhanceStrength > 0f) {
                try { PhotoEnhancer.enhanceInPlace(finalBitmap, enhanceStrength) } catch (_: Throwable) {}
            }

            val fileName = "${filePrefix}_PORTRAIT_" +
                SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(System.currentTimeMillis())
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$fileName.jpg")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Camera")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    finalBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(75, 100), out)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                    context.contentResolver.update(uri, done, null, null)
                }
            }
            finalBitmap.recycle()
            uri
        } catch (e: Exception) {
            e.printStackTrace()
            null
        } finally {
            imageProxy.close()
        }
    }

    private fun transformBitmap(src: Bitmap, rotationDeg: Int, mirror: Boolean): Bitmap {
        if (rotationDeg == 0 && !mirror) return src
        val m = Matrix()
        if (rotationDeg != 0) m.postRotate(rotationDeg.toFloat())
        if (mirror) m.postScale(-1f, 1f, src.width / 2f, src.height / 2f)
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    private fun applyOpticalBokeh(
        source: Bitmap,
        subjectNorm: PointF,
        aperture: Float,
        blurStrength: Float,
        lightingMode: PortraitLightingMode
    ): Bitmap {
        val w = source.width
        val h = source.height
        val out = source.copy(Bitmap.Config.ARGB_8888, true)

        // Aperture factor: f/1.4 -> 1.0, f/16 -> ~0.05
        val apertureFactor = ((16f - aperture.coerceIn(1.4f, 16f)) / (16f - 1.4f)).coerceIn(0f, 1f)
        val effectiveStrength = (apertureFactor * blurStrength.coerceIn(0f, 1f)).coerceIn(0f, 1f)

        if (effectiveStrength > 0.03f) {
            // Downscale to compute the circular bokeh disc very fast and creamy
            val scale = 0.22f
            val bw = max(64, (w * scale).roundToInt())
            val bh = max(64, (h * scale).roundToInt())
            val small = Bitmap.createScaledBitmap(source, bw, bh, true)
            val bokehSmall = diskBokehBlur(small, radiusPx = (3f + effectiveStrength * 14f).roundToInt())
            small.recycle()
            val bokehFull = Bitmap.createScaledBitmap(bokehSmall, w, h, true)
            bokehSmall.recycle()

            val srcPixels = IntArray(w * h)
            val blurPixels = IntArray(w * h)
            out.getPixels(srcPixels, 0, w, 0, 0, w, h)
            bokehFull.getPixels(blurPixels, 0, w, 0, 0, w, h)
            bokehFull.recycle()

            // Portrait silhouette: head (upper ellipse) + torso/shoulders (lower ellipse) centered on the subject
            val cx = subjectNorm.x.coerceIn(0.15f, 0.85f) * w
            val cy = subjectNorm.y.coerceIn(0.15f, 0.80f) * h
            val headRx = w * 0.23f
            val headRy = h * 0.22f
            val torsoCy = min(h * 0.92f, cy + h * 0.34f)
            val torsoRx = w * 0.42f
            val torsoRy = h * 0.34f

            for (y in 0 until h) {
                val dyHead = (y - cy) / headRy
                val dyTorso = (y - torsoCy) / torsoRy
                val dyHeadSq = dyHead * dyHead
                val dyTorsoSq = dyTorso * dyTorso
                val rowOffset = y * w
                for (x in 0 until w) {
                    val dxHead = (x - cx) / headRx
                    val dxTorso = (x - cx) / torsoRx
                    val dHead = hypot(dxHead, dyHead)
                    val dTorso = hypot(dxTorso, dyTorso)
                    val subjectDist = min(dHead, dTorso)

                    // Gradual depth-of-field (DOF) transition
                    val rawMask = ((subjectDist - 0.82f) / 0.65f).coerceIn(0f, 1f)
                    val smoothMask = rawMask * rawMask * (3f - 2f * rawMask) * effectiveStrength

                    if (smoothMask > 0.005f) {
                        val idx = rowOffset + x
                        val sp = srcPixels[idx]
                        val bp = blurPixels[idx]
                        val sr = (sp shr 16) and 0xFF
                        val sg = (sp shr 8) and 0xFF
                        val sb = sp and 0xFF
                        val br = (bp shr 16) and 0xFF
                        val bg = (bp shr 8) and 0xFF
                        val bb = bp and 0xFF

                        // Fine edge protection (hair/shoulders) in the transition band
                        val lumaDiff = abs((sr + sg + sb) - (br + bg + bb)) / 765f
                        val edgeGuard = if (subjectDist < 1.25f) (1f - lumaDiff * 1.4f).coerceIn(0.35f, 1f) else 1f
                        val wBlur = (smoothMask * edgeGuard).coerceIn(0f, 1f)
                        val wSrc = 1f - wBlur

                        val r = (sr * wSrc + br * wBlur).roundToInt().coerceIn(0, 255)
                        val g = (sg * wSrc + bg * wBlur).roundToInt().coerceIn(0, 255)
                        val b = (sb * wSrc + bb * wBlur).roundToInt().coerceIn(0, 255)
                        srcPixels[idx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
            }
            out.setPixels(srcPixels, 0, w, 0, 0, w, h)
        }

        // Portrait lighting (Studio / Contour)
        if (lightingMode != PortraitLightingMode.NATURAL) {
            val canvas = Canvas(out)
            val cx = subjectNorm.x.coerceIn(0.15f, 0.85f) * w
            val cy = subjectNorm.y.coerceIn(0.15f, 0.80f) * h
            val radius = max(w, h) * 0.72f
            when (lightingMode) {
                PortraitLightingMode.STUDIO -> {
                    val cm = ColorMatrix().apply {
                        setScale(1.04f, 1.03f, 1.01f, 1f)
                    }
                    val p = Paint().apply { colorFilter = ColorMatrixColorFilter(cm) }
                    canvas.drawBitmap(out, 0f, 0f, p)
                    val vig = Paint().apply {
                        shader = RadialGradient(
                            cx, cy, radius,
                            intArrayOf(Color.TRANSPARENT, Color.argb(48, 12, 12, 18)),
                            floatArrayOf(0.55f, 1.0f),
                            Shader.TileMode.CLAMP
                        )
                    }
                    canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), vig)
                }
                PortraitLightingMode.CONTOUR -> {
                    val vig = Paint().apply {
                        shader = RadialGradient(
                            cx, cy, radius * 0.92f,
                            intArrayOf(Color.argb(18, 255, 232, 200), Color.argb(115, 10, 8, 14)),
                            floatArrayOf(0.38f, 1.0f),
                            Shader.TileMode.CLAMP
                        )
                    }
                    canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), vig)
                }
                PortraitLightingMode.NATURAL -> Unit
            }
        }

        return out
    }

    /** Multi-ring circular bokeh with slight emphasis on highlights (specular bokeh). */
    private fun diskBokehBlur(src: Bitmap, radiusPx: Int): Bitmap {
        val w = src.width
        val h = src.height
        val r = radiusPx.coerceIn(2, 18)
        val pixels = IntArray(w * h)
        val dst = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        // Precompute sampling disc offsets (center + 2 concentric rings)
        val offsets = ArrayList<Pair<Int, Int>>(25)
        offsets.add(0 to 0)
        for (ring in 1..2) {
            val rad = r * (ring / 2f)
            val samples = ring * 8
            for (i in 0 until samples) {
                val angle = (2.0 * Math.PI * i) / samples
                offsets.add((cos(angle) * rad).roundToInt() to (sin(angle) * rad).roundToInt())
            }
        }

        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var accR = 0f
                var accG = 0f
                var accB = 0f
                var accW = 0f
                for ((ox, oy) in offsets) {
                    val sx = (x + ox).coerceIn(0, w - 1)
                    val sy = (y + oy).coerceIn(0, h - 1)
                    val c = pixels[sy * w + sx]
                    val cr = (c shr 16) and 0xFF
                    val cg = (c shr 8) and 0xFF
                    val cb = c and 0xFF
                    // Highlight emphasis for natural bokeh discs
                    val luma = (cr + cg + cb) / 765f
                    val weight = 1f + luma * luma * 0.85f
                    accR += cr * weight
                    accG += cg * weight
                    accB += cb * weight
                    accW += weight
                }
                val fr = (accR / accW).roundToInt().coerceIn(0, 255)
                val fg = (accG / accW).roundToInt().coerceIn(0, 255)
                val fb = (accB / accW).roundToInt().coerceIn(0, 255)
                dst[row + x] = (0xFF shl 24) or (fr shl 16) or (fg shl 8) or fb
            }
        }
        return Bitmap.createBitmap(dst, w, h, Bitmap.Config.ARGB_8888)
    }
}
