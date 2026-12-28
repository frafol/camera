package it.frafol.camera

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
import androidx.camera.core.ImageProxy
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.pow
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Portrait engine: neural subject segmentation + neural depth + physically-inspired disc bokeh
 * (see [BokehModels] and [BokehRenderer]), then optional portrait lighting.
 * The heavy work happens at ~1280 px and is composited back onto the full-resolution photo,
 * so the subject keeps every original pixel.
 */
object PortraitBokehProcessor {

    /**
     * Aperture -> blur radius, as a fraction of the long side. Steep on purpose: f/1.4 must look clearly
     * different from f/2, f/2.8, f/4, f/5.6 and f/8 (the old curve only changed the radius by ~35% per stop).
     * f/1.4 = 1.00, f/2 = 0.66, f/2.8 = 0.45, f/4 = 0.30, f/5.6 = 0.20, f/8 = 0.13 of the widest blur.
     */
    fun apertureRadiusFraction(aperture: Float, blurStrength: Float): Float {
        val factor = (1.4f / aperture.coerceIn(1.4f, 16f)).toDouble().pow(1.15).toFloat()
        return 0.055f * factor * blurStrength.coerceIn(0f, 1f)
    }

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
        val fileName = "${filePrefix}_PORTRAIT_" +
            SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(System.currentTimeMillis()) + ".jpg"
        var originalBytes: ByteArray? = null
        var pendingUri: Uri? = null
        var finalBitmap: Bitmap? = null
        var uprightBitmap: Bitmap? = null
        return try {
            val buffer = imageProxy.planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            originalBytes = bytes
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

            val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: throw IllegalStateException("Portrait photo could not be decoded")
            val upright = transformBitmap(raw, exifRotation, mirrorHorizontal)
            uprightBitmap = upright
            if (upright !== raw) raw.recycle()

            finalBitmap = applyOpticalBokeh(
                context = context,
                source = upright,
                subjectNorm = subjectNorm,
                aperture = aperture,
                blurStrength = blurStrength,
                lightingMode = lightingMode
            )
            if (finalBitmap !== upright) { upright.recycle(); uprightBitmap = null }
            val processed = finalBitmap ?: throw IllegalStateException("Portrait processing produced no image")
            if (enhanceStrength > 0f) {
                try { PhotoEnhancer.enhanceInPlace(processed, enhanceStrength) } catch (_: Throwable) {}
            }

            val uri = PhotoEnhancer.createPendingUri(context, fileName)
                ?: throw IllegalStateException("Portrait photo could not be created in the Gallery")
            pendingUri = uri
            // A null stream or a false compress() must not publish an empty file:
            // both fall through to saving the untouched original below.
            val wrote = context.contentResolver.openOutputStream(uri)?.use { out ->
                processed.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(75, 100), out)
            } ?: false
            if (!wrote) throw IllegalStateException("Portrait photo could not be written")
            PhotoEnhancer.publish(context, uri)
            pendingUri = null
            uri
        } catch (e: Throwable) {
            e.printStackTrace()
            // Never lose the shot because bokeh/save failed: keep the original.
            pendingUri?.let { uri ->
                try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            }
            val original = originalBytes
            if (original != null && original.isNotEmpty()) {
                try { PhotoEnhancer.saveRaw(context, original, fileName) } catch (_: Throwable) { null }
            } else {
                null
            }
        } finally {
            if (uprightBitmap !== finalBitmap) uprightBitmap?.recycle()
            finalBitmap?.recycle()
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
        context: Context,
        source: Bitmap,
        subjectNorm: PointF,
        aperture: Float,
        blurStrength: Float,
        lightingMode: PortraitLightingMode
    ): Bitmap {
        val w = source.width
        val h = source.height

        // Aperture -> blur radius (fraction of the long side). f/1.4 = widest, f/8 = subtle.
        val longWork = 1280f
        val maxRadius = longWork * apertureRadiusFraction(aperture, blurStrength)

        val out: Bitmap = if (maxRadius >= 1.5f) {
            val scale = min(1f, longWork / max(w, h))
            val ww = max(64, (w * scale).roundToInt())
            val wh = max(64, (h * scale).roundToInt())
            val work = if (scale < 1f) Bitmap.createScaledBitmap(source, ww, wh, true) else source
            val workPx = IntArray(ww * wh)
            work.getPixels(workPx, 0, ww, 0, 0, ww, wh)
            if (work !== source) work.recycle()

            // The same low-res bitmap feeds both networks.
            val netInput = Bitmap.createBitmap(workPx, ww, wh, Bitmap.Config.ARGB_8888)
            var mask = BokehModels.segment(context, netInput, ww, wh, subjectNorm, highQuality = true)
            val depth = BokehModels.depth(context, netInput, ww, wh)
            netInput.recycle()

            // If the network found nothing salient, fall back to a soft centred region instead of blurring everything.
            if (mask == null || maskCoverage(mask) < 0.01f) {
                mask = BokehModels.fallbackMask(ww, wh, subjectNorm)
            }

            val r = BokehRenderer.render(workPx, ww, wh, mask, depth, maxRadius)
            compositeFullRes(source, r.blurred, r.alpha, ww, wh)
        } else {
            source.copy(Bitmap.Config.ARGB_8888, true)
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

    private fun maskCoverage(mask: FloatArray): Float {
        var c = 0
        for (v in mask) if (v > 0.5f) c++
        return c.toFloat() / mask.size
    }

    /**
     * Mixes the full-resolution sharp photo with the upsampled blurred layer using the upsampled subject alpha.
     * Works in horizontal bands on several threads; the subject (alpha ~ 1) is left untouched.
     */
    private fun compositeFullRes(src: Bitmap, blurred: IntArray, alpha: FloatArray, ww: Int, wh: Int): Bitmap {
        val w = src.width
        val h = src.height
        val out = src.copy(Bitmap.Config.ARGB_8888, true)

        val fx = if (w > 1) (ww - 1).toFloat() / (w - 1) else 0f
        val fy = if (h > 1) (wh - 1).toFloat() / (h - 1) else 0f
        val xi0 = IntArray(w)
        val xi1 = IntArray(w)
        val xw = FloatArray(w)
        for (x in 0 until w) {
            val sx = x * fx
            val i0 = sx.toInt().coerceIn(0, ww - 1)
            xi0[x] = i0
            xi1[x] = min(i0 + 1, ww - 1)
            xw[x] = sx - i0
        }

        val lock = Any()
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
        val band = 48
        val nextBand = java.util.concurrent.atomic.AtomicInteger(0)
        val bands = (h + band - 1) / band
        val workers = ArrayList<Thread>()
        repeat(threads) {
            val th = Thread {
                val buf = IntArray(w * band)
                while (true) {
                    val b = nextBand.getAndIncrement()
                    if (b >= bands) break
                    val y0 = b * band
                    val rows = min(band, h - y0)
                    synchronized(lock) { src.getPixels(buf, 0, w, 0, y0, w, rows) }
                    for (r in 0 until rows) {
                        val y = y0 + r
                        val sy = y * fy
                        val j0 = sy.toInt().coerceIn(0, wh - 1)
                        val j1 = min(j0 + 1, wh - 1)
                        val wy = sy - j0
                        val row0 = j0 * ww
                        val row1 = j1 * ww
                        for (x in 0 until w) {
                            val a00 = alpha[row0 + xi0[x]]
                            val a01 = alpha[row0 + xi1[x]]
                            val a10 = alpha[row1 + xi0[x]]
                            val a11 = alpha[row1 + xi1[x]]
                            val wx = xw[x]
                            val a = (a00 * (1 - wx) + a01 * wx) * (1 - wy) + (a10 * (1 - wx) + a11 * wx) * wy
                            if (a >= 0.999f) continue
                            val p00 = blurred[row0 + xi0[x]]
                            val p01 = blurred[row0 + xi1[x]]
                            val p10 = blurred[row1 + xi0[x]]
                            val p11 = blurred[row1 + xi1[x]]
                            val sp = buf[r * w + x]
                            var res = 0xFF shl 24
                            var shift = 16
                            while (shift >= 0) {
                                val c00 = (p00 shr shift) and 0xFF
                                val c01 = (p01 shr shift) and 0xFF
                                val c10 = (p10 shr shift) and 0xFF
                                val c11 = (p11 shr shift) and 0xFF
                                val bl = (c00 * (1 - wx) + c01 * wx) * (1 - wy) + (c10 * (1 - wx) + c11 * wx) * wy
                                val sc = (sp shr shift) and 0xFF
                                val v = (sc * a + bl * (1f - a) + 0.5f).toInt().coerceIn(0, 255)
                                res = res or (v shl shift)
                                shift -= 8
                            }
                            buf[r * w + x] = res
                        }
                    }
                    synchronized(lock) { out.setPixels(buf, 0, w, 0, y0, w, rows) }
                }
            }
            workers.add(th)
            th.start()
        }
        for (t in workers) t.join()
        return out
    }
}
