package it.frafol.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PointF
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import it.frafol.camera.AppLog as Log
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Post-processing applied to photos after capture (Settings -> Photo -> "Photo enhancement").
 *
 * Everything is automatic and scene-adaptive (no fixed filter):
 *  1. Auto levels: gentle black/white point from the luma histogram (never a hard stretch).
 *  2. Auto exposure: gamma that moves the average brightness towards a pleasant target (limited range,
 *     so night shots stay night shots).
 *  3. Mild S-curve for contrast.
 *  4. Local tone mapping from a heavily blurred luma map: lifts shadows, recovers highlights.
 *  5. Local contrast ("clarity") from the same map.
 *  6. Vibrance: boosts dull colors more than saturated ones, with reduced effect on skin-like tones.
 *
 * Pixels are processed in row blocks on several threads, so a 50 MP photo does not need a second full copy.
 */
object PhotoEnhancer {
    private const val TAG = "PhotoEnhancer"
    private const val MAX_QUEUE_WAIT_MS = 300_000L

    /** Only one photo at a time is processed: bursts queue instead of exhausting memory. */
    private val gate = Semaphore(1)

    /**
     * Decodes [jpegBytes], enhances, and saves to the Gallery. Returns the Uri, or null on failure.
     * If the image cannot be processed (e.g. out of memory) the untouched original is saved instead.
     */
    fun processAndSave(
        context: Context,
        jpegBytes: ByteArray,
        fallbackRotationDeg: Int,
        mirrorHorizontal: Boolean,
        strength: Float,
        jpegQuality: Int,
        displayNamePrefix: String,
        colorBoost: Float = 0f,
        colorBoostExtra: Float = 0f,
        cropZoom: Float = 1f,
        neuralDenoise: Boolean = false,
        fallbackSensorIso: Int = 0,
        fallbackExposureSeconds: Double = 0.0
    ): Uri? {
        val queuedAtMs = SystemClock.elapsedRealtime()
        Log.i(TAG, "postprocess queued bytes=${jpegBytes.size} neural=$neuralDenoise enhancement=$strength colorBoost=$colorBoost")
        PhotoProcessingMonitor.queued(neuralDenoise)
        val name = displayNamePrefix + ".jpg"
        val acquired = try {
            gate.tryAcquire(MAX_QUEUE_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (t: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.w(TAG, "postprocess interrupted while waiting for queue; saving original", t)
            false
        }
        if (!acquired) {
            Log.e(TAG, "postprocess queue wait exceeded ${MAX_QUEUE_WAIT_MS}ms; saving original without processing")
            return try { saveRaw(context, jpegBytes, name) } finally { PhotoProcessingMonitor.finishQueued() }
        }
        val startedAtMs = SystemClock.elapsedRealtime()
        Log.i(TAG, "postprocess started after ${startedAtMs - queuedAtMs} ms in queue")
        PhotoProcessingMonitor.started(neuralDenoise)
        try {
            PhotoProcessingMonitor.stage("Preparing photo")
            val srcExif = try { ExifInterface(ByteArrayInputStream(jpegBytes)) } catch (_: Exception) { null }
            val photoSensitivity = try {
                srcExif?.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0) ?: 0
            } catch (_: Throwable) { 0 }
            val legacySensitivity = try {
                srcExif?.getAttributeInt(ExifInterface.TAG_ISO_SPEED_RATINGS, 0) ?: 0
            } catch (_: Throwable) { 0 }
            val denoiseIso = photoSensitivity.takeIf { it > 0 }
                ?: legacySensitivity.takeIf { it > 0 }
                ?: fallbackSensorIso.coerceAtLeast(0)
            val photoExposure = try { srcExif?.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0) ?: 0.0 }
                catch (_: Throwable) { 0.0 }
            val denoiseExpo = photoExposure.takeIf { it > 0.0 } ?: fallbackExposureSeconds.coerceAtLeast(0.0)
            val denoiseSigma = if (PhotoDenoise.level > 0f) PhotoDenoise.sigmaFor(denoiseIso, denoiseExpo) else 0f
            Log.i(TAG, "noise estimate iso=$denoiseIso exposureMs=${(denoiseExpo * 1000.0).toInt()} sigma=$denoiseSigma level=${PhotoDenoise.level}")
            // Nothing to do (clean low-ISO shot, no enhancement, no crop): keep the original file untouched
            if (strength <= 0f && colorBoost <= 0f && cropZoom <= 1.01f && !mirrorHorizontal &&
                denoiseSigma < PhotoDenoise.MIN_SIGMA) {
                Log.i(TAG, "postprocess skipped: clean low-ISO shot")
                PhotoProcessingMonitor.stage("Saving photo")
                return saveRaw(context, jpegBytes, name)
            }

            PhotoProcessingMonitor.stage("Preparing photo")
            val bmp: Bitmap? = try {
                val opts = BitmapFactory.Options().apply {
                    inMutable = true
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
            } catch (t: Throwable) {
                Log.w(TAG, "decode failed", t)
                null
            }
            if (bmp == null) {
                PhotoProcessingMonitor.stage("Saving photo")
                return saveRaw(context, jpegBytes, name)
            }
            Log.i(TAG, "decoded photo ${bmp.width}x${bmp.height}")

            // Digital zoom between a lens and the next one: same center crop as the viewfinder shows
            var work: Bitmap = bmp
            if (cropZoom > 1.01f) {
                try {
                    val cw = (bmp.width / cropZoom).toInt().coerceAtLeast(16)
                    val ch = (bmp.height / cropZoom).toInt().coerceAtLeast(16)
                    val cropped = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
                    val x = (bmp.width - cw) / 2
                    val y = (bmp.height - ch) / 2
                    android.graphics.Canvas(cropped).drawBitmap(
                        bmp, android.graphics.Rect(x, y, x + cw, y + ch), android.graphics.Rect(0, 0, cw, ch), null
                    )
                    bmp.recycle()
                    work = cropped
                } catch (t: Throwable) {
                    Log.w(TAG, "crop failed", t)
                }
            }

            // The portrait segmentation network is useful for the spatial filter, but adds a second
            // neural inference to the optional NAFNet path without helping its denoising result.
            val subjectMask = if (denoiseSigma >= PhotoDenoise.MIN_SIGMA && !neuralDenoise) {
                try {
                    BokehModels.segment(context, work, 320, 320, PointF(0.5f, 0.42f), highQuality = false)
                } catch (t: Throwable) {
                    Log.i(TAG, "AI subject mask unavailable; using standard denoise", t)
                    null
                }
            } else null

            // The optional neural model replaces the spatial denoiser when it completes successfully.
            // Missing, unsupported, oversized, or failed model runs fall back to the existing filter.
            if (denoiseSigma >= PhotoDenoise.MIN_SIGMA) {
                val bw = work.width
                val neuralApplied = if (neuralDenoise) {
                    try {
                        Log.i(TAG, "neural denoise requested size=${work.width}x${work.height}")
                        PhotoProcessingMonitor.stage("Starting AI denoiser")
                        NeuralPhotoDenoiser.denoiseInPlace(context, work, PhotoDenoise.level, subjectMask)
                    } catch (t: Throwable) {
                        Log.w(TAG, "AI denoise failed; using standard filter", t)
                        false
                    }
                } else false
                if (!neuralApplied) {
                    Log.i(TAG, "using standard edge-aware denoise")
                    PhotoProcessingMonitor.stage("Standard noise reduction")
                    try {
                        PhotoDenoise.denoiseRows(
                            bw, work.height, denoiseSigma, PhotoDenoise.level,
                            subjectMask = subjectMask,
                            subjectMaskWidth = if (subjectMask != null) 320 else 0,
                            subjectMaskHeight = if (subjectMask != null) 320 else 0,
                            read = { buf, y0, rows -> work.getPixels(buf, 0, bw, 0, y0, bw, rows) },
                            write = { buf, y0, rows -> work.setPixels(buf, 0, bw, 0, y0, bw, rows) },
                            progress = { completed, total -> PhotoProcessingMonitor.progress("Standard noise reduction", completed, total) }
                        )
                    } catch (t: Throwable) {
                        Log.w(TAG, "denoise failed", t)
                    }
                }
            }

            val ok = try {
                if (strength > 0f) enhanceInPlace(work, strength)
                else if (colorBoost > 0f) colorBoostInPlace(work, adaptiveBoost(colorBoost, colorBoostExtra, srcExif))
                true
            } catch (t: Throwable) {
                Log.w(TAG, "enhance failed", t)
                false
            }
            if (!ok) {
                work.recycle()
                PhotoProcessingMonitor.stage("Saving photo")
                return saveRaw(context, jpegBytes, name)
            }

            PhotoProcessingMonitor.stage("Saving photo")
            val uri = createPendingUri(context, name) ?: run {
                work.recycle()
                return saveRaw(context, jpegBytes, name)
            }
            try {
                val stream = context.contentResolver.openOutputStream(uri)
                    ?: throw IllegalStateException("Photo output stream unavailable")
                val wrote = stream.use { out ->
                    work.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(75, 100), out)
                }
                if (!wrote) throw IllegalStateException("JPEG compress failed")
            } catch (t: Throwable) {
                Log.w(TAG, "compress failed", t)
                work.recycle()
                try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                return saveRaw(context, jpegBytes, name)
            }
            work.recycle()
            writeExif(context, uri, srcExif, fallbackRotationDeg, mirrorHorizontal)
            publish(context, uri)
            Log.i(TAG, "postprocess saved elapsed=${SystemClock.elapsedRealtime() - startedAtMs} ms")
            return uri
        } finally {
            gate.release()
            PhotoProcessingMonitor.finishActive()
            Log.i(TAG, "postprocess released queue after ${SystemClock.elapsedRealtime() - startedAtMs} ms")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Saving helpers
    // ---------------------------------------------------------------------------------------------

    internal fun createPendingUri(context: Context, displayName: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Camera")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        return try {
            context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        } catch (t: Throwable) {
            Log.w(TAG, "insert failed", t)
            null
        }
    }

    internal fun publish(context: Context, uri: Uri) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            try { context.contentResolver.update(uri, done, null, null) } catch (_: Exception) {}
        }
    }

    /** Saves the original bytes untouched (they already carry correct EXIF orientation). */
    internal fun saveRaw(context: Context, bytes: ByteArray, displayName: String): Uri? {
        if (bytes.isEmpty()) return null
        val uri = createPendingUri(context, displayName) ?: return null
        return try {
            // A null stream must fail loudly here: publishing anyway would leave an
            // empty file in the Gallery and report success for a lost photo.
            val stream = context.contentResolver.openOutputStream(uri)
                ?: throw IllegalStateException("Photo output stream unavailable")
            stream.use { it.write(bytes) }
            publish(context, uri)
            uri
        } catch (t: Throwable) {
            Log.w(TAG, "saveRaw failed", t)
            try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            null
        }
    }

    private val COPIED_TAGS = arrayOf(
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME,
        ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
        ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
        ExifInterface.TAG_FLASH,
        ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
        ExifInterface.TAG_LENS_MODEL,
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_GPS_DATESTAMP
    )

    /**
     * Re-encoding drops EXIF: copy the useful tags back and restore the
     * orientation. [overrideExposureSeconds]/[overrideIso] replace the copied
     * values only when the caller verified the HAL wrote missing/stale ones
     * (manual Night exposure); [userComment] records composite captures.
     */
    internal fun writeExif(
        context: Context,
        uri: Uri,
        src: ExifInterface?,
        fallbackRotationDeg: Int,
        mirror: Boolean,
        overrideExposureSeconds: Double? = null,
        overrideIso: Int? = null,
        userComment: String? = null
    ) {
        try {
            context.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val dst = ExifInterface(pfd.fileDescriptor)
                if (src != null) {
                    for (tag in COPIED_TAGS) {
                        val v = src.getAttribute(tag)
                        if (v != null) dst.setAttribute(tag, v)
                    }
                }
                val srcOrientation = src?.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED)
                    ?: ExifInterface.ORIENTATION_UNDEFINED
                dst.setAttribute(
                    ExifInterface.TAG_ORIENTATION,
                    if (srcOrientation != ExifInterface.ORIENTATION_UNDEFINED) srcOrientation.toString()
                    else ExifInterface.ORIENTATION_NORMAL.toString()
                )
                if (srcOrientation == ExifInterface.ORIENTATION_UNDEFINED && fallbackRotationDeg != 0) {
                    dst.rotate(fallbackRotationDeg)
                }
                if (mirror) dst.flipHorizontally()
                if (overrideExposureSeconds != null && overrideExposureSeconds > 0.0) {
                    dst.setAttribute(
                        ExifInterface.TAG_EXPOSURE_TIME,
                        overrideExposureSeconds.toString()
                    )
                }
                if (overrideIso != null && overrideIso > 0) {
                    dst.setAttribute(
                        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
                        overrideIso.toString()
                    )
                }
                if (!userComment.isNullOrBlank()) {
                    dst.setAttribute(ExifInterface.TAG_USER_COMMENT, userComment)
                }
                dst.setAttribute(ExifInterface.TAG_SOFTWARE, "CameraEdge Enhance")
                dst.saveAttributes()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "writeExif failed", t)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Image processing
    // ---------------------------------------------------------------------------------------------

    private fun smoothstep(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun percentile(hist: IntArray, total: Int, p: Float): Float {
        val target = (total * p).toInt()
        var acc = 0
        for (i in hist.indices) {
            acc += hist[i]
            if (acc >= target) return i / 255f
        }
        return 1f
    }

    /** Box-blur (separable, clamped edges) on a small float map. */
    private fun blurMap(src: FloatArray, w: Int, h: Int, radius: Int, passes: Int): FloatArray {
        var a = src
        var b = FloatArray(src.size)
        repeat(passes) {
            // horizontal
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    var sum = 0f
                    for (k in -radius..radius) sum += a[row + (x + k).coerceIn(0, w - 1)]
                    b[row + x] = sum / (2 * radius + 1)
                }
            }
            // vertical
            val c = FloatArray(src.size)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    var sum = 0f
                    for (k in -radius..radius) sum += b[(y + k).coerceIn(0, h - 1) * w + x]
                    c[y * w + x] = sum / (2 * radius + 1)
                }
            }
            a = c
            b = FloatArray(src.size)
        }
        return a
    }

    private fun downscaled(bmp: Bitmap, targetW: Int): Bitmap {
        var cur = bmp
        while (cur.width / 2 >= targetW) {
            val next = Bitmap.createScaledBitmap(cur, cur.width / 2, cur.height / 2, true)
            if (cur !== bmp) cur.recycle()
            cur = next
        }
        if (cur.width > targetW) {
            val h = max(1, (cur.height.toLong() * targetW / cur.width).toInt())
            val next = Bitmap.createScaledBitmap(cur, targetW, h, true)
            if (cur !== bmp) cur.recycle()
            cur = next
        }
        return cur
    }

    // ---------------------------------------------------------------------------------------------
    // Color boost + sharpening (lightweight, used when the full enhancement is off)
    // ---------------------------------------------------------------------------------------------

    /**
     * Scene-adaptive color boost strength: [base] is the user's setting, [lensExtra] is added for lenses
     * that come out flatter (ultra-wide, tele) and the result grows with low light (high ISO or a slow
     * shutter, read from EXIF), where sensors and noise reduction wash colors out the most.
     */
    fun adaptiveBoost(base: Float, lensExtra: Float, exif: ExifInterface?): Float {
        val iso = try { exif?.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0) ?: 0 } catch (_: Throwable) { 0 }
        val expo = try { exif?.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0) ?: 0.0 } catch (_: Throwable) { 0.0 }
        val low = max(smoothstep(150f, 1600f, iso.toFloat()), smoothstep(1f / 60f, 1f / 8f, expo.toFloat()))
        return base * (1f + lensExtra.coerceAtLeast(0f) + 0.35f * low)
    }

    /**
     * Color boost, calibrated against the stock camera app on the same scene (see the tuning notes in the
     * project history): lifts shadows and midtones a little, adds local contrast (clarity) and saturation,
     * including warm tones, without changing the overall exposure or darkening shadows.
     * [amount] ~0.8 = natural (matches the stock look), ~1.3 = vivid. [bmp] must be mutable ARGB_8888.
     */
    fun colorBoostInPlace(bmp: Bitmap, amount: Float): Bitmap {
        val a = amount.coerceIn(0.1f, 1.8f)
        val d = a - 0.8f
        val look = EnhanceLook(
            autoExposure = false,
            levels = false,
            fixedGamma = (0.95f - 0.04f * d).coerceIn(0.85f, 1f),
            contrastScale = 0f,
            shadowScale = 1.6f,
            clarityScale = 0.8f + 0.4f * d,
            vibranceScale = 0.8f + 0.4f * d,
            extraSat = (0.10f + 0.12f * d).coerceIn(0.02f, 0.30f),
            warmScale = 1.0f
        )
        return enhanceInPlace(bmp, (0.6f + 0.5f * d).coerceIn(0.25f, 1.2f), look)
    }

    /**
     * Unsharp mask on luma with coring (tiny differences, i.e. noise, are left alone) and a limit on the
     * correction, so it brings back fine detail without halos or amplified grain.
     * [amount] ~0.5 = light, ~1.0 = strong. [bmp] must be mutable ARGB_8888.
     */
    fun sharpenInPlace(bmp: Bitmap, amount: Float): Bitmap {
        if (!bmp.isMutable || bmp.config != Bitmap.Config.ARGB_8888 || amount <= 0f) return bmp
        val amt = amount.coerceIn(0.05f, 1.5f)
        val w = bmp.width
        val h = bmp.height
        val row = IntArray(w)

        val lum = ByteArray(w * h)
        for (y in 0 until h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            val b = y * w
            for (x in 0 until w) {
                val p = row[x]
                lum[b + x] = ((77 * ((p shr 16) and 0xFF) + 150 * ((p shr 8) and 0xFF) + 29 * (p and 0xFF)) shr 8).toByte()
            }
        }

        // 5x5 box blur, separable, sliding window
        val radius = 2
        val div = 2 * radius + 1
        val tmp = ByteArray(w * h)
        for (y in 0 until h) {
            val b = y * w
            var s = 0
            for (k in -radius..radius) s += lum[b + k.coerceIn(0, w - 1)].toInt() and 0xFF
            for (x in 0 until w) {
                tmp[b + x] = (s / div).toByte()
                val out = (x - radius).coerceIn(0, w - 1)
                val inn = (x + radius + 1).coerceIn(0, w - 1)
                s += (lum[b + inn].toInt() and 0xFF) - (lum[b + out].toInt() and 0xFF)
            }
        }
        val blur = ByteArray(w * h)
        val colSum = IntArray(w)
        for (k in -radius..radius) {
            val base = k.coerceIn(0, h - 1) * w
            for (x in 0 until w) colSum[x] += tmp[base + x].toInt() and 0xFF
        }
        for (y in 0 until h) {
            val b = y * w
            for (x in 0 until w) blur[b + x] = (colSum[x] / div).toByte()
            val outBase = (y - radius).coerceIn(0, h - 1) * w
            val inBase = (y + radius + 1).coerceIn(0, h - 1) * w
            for (x in 0 until w) {
                colSum[x] += (tmp[inBase + x].toInt() and 0xFF) - (tmp[outBase + x].toInt() and 0xFF)
            }
        }

        for (y in 0 until h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            val b = y * w
            for (x in 0 until w) {
                val yl = lum[b + x].toInt() and 0xFF
                val d = yl - (blur[b + x].toInt() and 0xFF)
                val m = abs(d)
                if (m <= 2 || yl < 6) continue
                val core = (m - 2).toFloat() * (if (d > 0) 1f else -1f)
                val delta = (amt * 1.1f * core).coerceIn(-48f, 48f)
                val ratio = (yl + delta) / yl
                val p = row[x]
                val r = (((p shr 16) and 0xFF) * ratio + 0.5f).toInt().coerceIn(0, 255)
                val g = (((p shr 8) and 0xFF) * ratio + 0.5f).toInt().coerceIn(0, 255)
                val bl = ((p and 0xFF) * ratio + 0.5f).toInt().coerceIn(0, 255)
                row[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
            }
            bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
        return bmp
    }

    /**
     * Enhances [bmp] in place. [strength] 1.0 = default, ~0.6 light, ~1.4 strong.
     * [bmp] must be mutable ARGB_8888 (otherwise it is returned untouched).
     */
    /**
     * Tuning of [enhanceInPlace]. The defaults are the classic "Photo enhancement" look (auto exposure, levels,
     * contrast). The color boost uses a different one: no exposure/levels change, no contrast curve (it darkens
     * shadows, which is the opposite of what the camera app does), a fixed slight midtone lift, more shadow lift
     * and clarity, and saturation that also reaches warm tones.
     */
    data class EnhanceLook(
        val autoExposure: Boolean = true,
        val levels: Boolean = true,
        val fixedGamma: Float = 1f,
        val contrastScale: Float = 1f,
        val shadowScale: Float = 1f,
        val clarityScale: Float = 1f,
        val vibranceScale: Float = 1f,
        val extraSat: Float = 0f,
        val warmScale: Float = 0.45f
    )

    fun enhanceInPlace(bmp: Bitmap, strength: Float, look: EnhanceLook = EnhanceLook()): Bitmap {
        if (!bmp.isMutable || bmp.config != Bitmap.Config.ARGB_8888) return bmp
        val s = strength.coerceIn(0.2f, 1.8f)
        val w = bmp.width
        val h = bmp.height

        // ---- 1. Analysis on a small copy ----
        val small = downscaled(bmp, 480)
        val sw = small.width
        val sh = small.height
        val spx = IntArray(sw * sh)
        small.getPixels(spx, 0, sw, 0, 0, sw, sh)
        if (small !== bmp) small.recycle()

        val luma = FloatArray(sw * sh)
        val hist = IntArray(256)
        for (i in spx.indices) {
            val p = spx[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val y = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
            luma[i] = y
            hist[(y * 255f + 0.5f).toInt().coerceIn(0, 255)]++
        }
        val total = spx.size

        val low = percentile(hist, total, 0.004f)
        val high = percentile(hist, total, 0.996f)
        val bp = if (look.levels) min(low, 0.05f) * 0.6f * min(1f, s) else 0f
        val wp = if (look.levels) 1f - (1f - max(high, 0.88f)) * min(1f, s) else 1f
        val range = max(wp - bp, 0.5f)

        var meanAfterLevels = 0.0
        for (i in 0 until 256) {
            val t = ((i / 255f - bp) / range).coerceIn(0f, 1f)
            meanAfterLevels += t.toDouble() * hist[i]
        }
        meanAfterLevels /= total.toDouble()

        // Keep the midtones natural: phone ISPs already lift them before delivering a JPEG.
        val target = 0.43
        val rawGamma = if (meanAfterLevels in 0.02..0.98) (ln(target) / ln(meanAfterLevels)).toFloat() else 1f
        val gamma = if (look.autoExposure) 1f + (rawGamma.coerceIn(0.86f, 1.10f) - 1f) * min(1f, 0.85f * s) else look.fixedGamma
        val contrast = (0.22f * s * look.contrastScale).coerceAtMost(0.42f)

        // ---- 2. Global tone: ratio output/input luma, per 8-bit luma value ----
        val ratioLut = FloatArray(256)
        val curveLut = FloatArray(256)
        for (i in 0 until 256) {
            val y = i / 255f
            val t = ((y - bp) / range).coerceIn(0f, 1f)
            val gm = t.pow(gamma)
            val sc = gm + contrast * (gm * gm * (3f - 2f * gm) - gm)
            curveLut[i] = sc
            var ratio = if (i == 0) 1f else (sc / y).coerceIn(0.5f, 2.4f)
            ratio = 1f + (ratio - 1f) * smoothstep(0.0f, 0.07f, y)
            ratioLut[i] = ratio
        }

        // ---- 3. Low-resolution base (heavily blurred) luma map for local tone/contrast ----
        val mw = max(8, sw / 3)
        val mh = max(8, sh / 3)
        val base = FloatArray(mw * mh)
        for (my in 0 until mh) {
            val y0 = my * sh / mh
            val y1 = max(y0 + 1, (my + 1) * sh / mh)
            for (mx in 0 until mw) {
                val x0 = mx * sw / mw
                val x1 = max(x0 + 1, (mx + 1) * sw / mw)
                var sum = 0f
                var n = 0
                for (yy in y0 until min(y1, sh)) for (xx in x0 until min(x1, sw)) {
                    sum += luma[yy * sw + xx]; n++
                }
                base[my * mw + mx] = if (n > 0) sum / n else 0f
            }
        }
        val blurred = blurMap(base, mw, mh, 3, 2)
        // base brightness AFTER the global curve (this is what local adjustments react to)
        for (i in blurred.indices) {
            blurred[i] = curveLut[(blurred[i] * 255f + 0.5f).toInt().coerceIn(0, 255)]
        }

        // Local gain as function of local brightness (256 entries)
        val shadowAmt = 0.30f * s * look.shadowScale
        val highlightAmt = 0.16f * s
        val localLut = FloatArray(256)
        for (i in 0 until 256) {
            val b = i / 255f
            var g = 1f
            if (b < 0.42f) {
                val k = (0.42f - b) / 0.42f
                g += shadowAmt * k * sqrt(k)
            }
            if (b > 0.70f) {
                val k = (b - 0.70f) / 0.30f
                g -= highlightAmt * k
            }
            localLut[i] = g
        }
        val clarity = 0.16f * s * look.clarityScale
        val vibrance = 0.22f * s * look.vibranceScale
        val baseSat = 0.02f * s + look.extraSat
        val warmScale = look.warmScale

        // x interpolation tables (shared by all threads)
        val xi0 = IntArray(w)
        val xf = FloatArray(w)
        val sx = mw.toFloat() / w
        for (x in 0 until w) {
            val fx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, (mw - 1).toFloat())
            val i0 = fx.toInt().coerceAtMost(mw - 2)
            xi0[x] = i0
            xf[x] = fx - i0
        }
        val sy = mh.toFloat() / h

        // ---- 4. Per-pixel pass, block-parallel ----
        val blockRows = 128
        val nBlocks = (h + blockRows - 1) / blockRows
        val nextBlock = AtomicInteger(0)
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val nThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)

        val worker = Runnable {
            try {
                val buf = IntArray(w * blockRows)
                while (failure.get() == null) {
                    val bi = nextBlock.getAndIncrement()
                    if (bi >= nBlocks) break
                    val y0 = bi * blockRows
                    val rows = min(blockRows, h - y0)
                    bmp.getPixels(buf, 0, w, 0, y0, w, rows)
                    for (ry in 0 until rows) {
                        val y = y0 + ry
                        val fy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, (mh - 1).toFloat())
                        val j0 = fy.toInt().coerceAtMost(mh - 2)
                        val wy = fy - j0
                        val rowA = j0 * mw
                        val rowB = (j0 + 1) * mw
                        val off = ry * w
                        for (x in 0 until w) {
                            val p = buf[off + x]
                            val a = p ushr 24
                            var r = ((p shr 16) and 0xFF).toFloat()
                            var g = ((p shr 8) and 0xFF).toFloat()
                            var b = (p and 0xFF).toFloat()

                            val yi = ((0.299f * r + 0.587f * g + 0.114f * b) + 0.5f).toInt().coerceIn(0, 255)
                            val y1n = yi / 255f

                            // local base brightness (bilinear)
                            val i0 = xi0[x]
                            val wx = xf[x]
                            val top = blurred[rowA + i0] * (1f - wx) + blurred[rowA + i0 + 1] * wx
                            val bot = blurred[rowB + i0] * (1f - wx) + blurred[rowB + i0 + 1] * wx
                            val bl = top * (1f - wy) + bot * wy

                            val ratio = ratioLut[yi]
                            val yG = y1n * ratio                          // luma after global tone
                            var gain = ratio * localLut[(bl * 255f + 0.5f).toInt().coerceIn(0, 255)]

                            // clarity: boost deviation from local base, faded in the deep shadows (no noise boost)
                            if (yG > 0.001f) {
                                val fade = smoothstep(0.02f, 0.16f, yG)
                                val cf = 1f + clarity * fade * (yG - bl) / yG
                                gain *= cf.coerceIn(0.75f, 1.30f)
                            }

                            // keep hue: never let a channel exceed 255
                            val mx = max(r, max(g, b))
                            if (mx > 0f) gain = min(gain, 255f / mx)
                            r *= gain; g *= gain; b *= gain

                            // vibrance (less on skin-like warm tones)
                            val cmax = max(r, max(g, b))
                            val cmin = min(r, min(g, b))
                            if (cmax > 1f) {
                                val sat = (cmax - cmin) / cmax
                                var boost = 1f + baseSat + vibrance * (1f - sat) * (1f - sat)
                                if (r > g && g > b && sat < 0.62f) boost = 1f + (boost - 1f) * warmScale
                                val yy = 0.299f * r + 0.587f * g + 0.114f * b
                                r = (yy + (r - yy) * boost).coerceIn(0f, 255f)
                                g = (yy + (g - yy) * boost).coerceIn(0f, 255f)
                                b = (yy + (b - yy) * boost).coerceIn(0f, 255f)
                            }
                            buf[off + x] = (a shl 24) or
                                ((r + 0.5f).toInt() shl 16) or
                                ((g + 0.5f).toInt() shl 8) or
                                (b + 0.5f).toInt()
                        }
                    }
                    bmp.setPixels(buf, 0, w, 0, y0, w, rows)
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }
        val threads = List(nThreads) { Thread(worker, "PhotoEnhance-$it").apply { start() } }
        threads.forEach { it.join() }
        failure.get()?.let { throw it }
        return bmp
    }
}
