package it.frafol.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import it.frafol.camera.AppLog as Log
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Semaphore
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Software night mode, used when the phone does not expose a night pipeline (CameraX NIGHT extension) to
 * third-party apps. Same idea as the neural portrait fallback: do it ourselves.
 *
 *  1. A burst of short JPEG frames is taken (see [grabFrame]).
 *  2. The sharpest frame becomes the reference; every other frame is aligned to it (coarse-to-fine
 *     translation search on luma pyramids, so hand shake is compensated).
 *  3. Frames are merged with a per-pixel weighted average. Pixels that differ too much from the reference
 *     (moving people, cars, misalignment) get a low weight, so there is no ghosting. Averaging N frames
 *     cuts noise by about sqrt(N).
 *  4. Night tone mapping in linear light: black point, exposure gain that lifts the scene to a night-time
 *     target (not to daylight), soft highlight roll-off so lamps do not clip to flat white.
 *  5. Chroma denoise (colour noise is what the gain amplifies most in the shadows), then the usual
 *     [PhotoEnhancer] local contrast / vibrance.
 *
 * Memory is bounded: frames are kept as JPEG bytes and decoded one at a time, pixels are read in rows,
 * and the accumulators are unsigned 16-bit channels + an unsigned 8-bit weight (same bytes as before,
 * but 30 tuning frames no longer overflow; see [NightMath]). Tone mapping reads the accumulators
 * directly, so shadow values are not rounded to 8 bit before the linear-light gain. Images above
 * ~16.8 MP are decoded at half size.
 */
object NightProcessor {
    private const val TAG = "NightProcessor"
    private const val MAX_PIXELS = 16_800_000L

    private const val W_FULL = NightMath.W_FULL

    /** Median linear luminance the tone mapping aims for (~sRGB 0.33): the shot stays a night shot. */
    private const val TARGET_MEDIAN = 0.09f
    private const val MAX_GAIN = 8f
    private const val KNEE = 0.5f

    class Frame(val jpeg: ByteArray, val rotationDeg: Int)

    data class FrameExposure(val exposureNs: Long, val iso: Int)

    /** Actual per-frame exposure/ISO the HAL wrote into the JPEG EXIF. */
    fun exposureOf(frame: Frame): FrameExposure {
        val exif = try {
            ExifInterface(ByteArrayInputStream(frame.jpeg))
        } catch (_: Exception) {
            return FrameExposure(0L, 0)
        }
        val seconds = try {
            exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
        } catch (_: Throwable) {
            0.0
        }
        val iso = try {
            exif.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0)
                .takeIf { it > 0 }
                ?: exif.getAttributeInt(ExifInterface.TAG_ISO_SPEED_RATINGS, 0)
        } catch (_: Throwable) {
            0
        }
        return FrameExposure(
            exposureNs = if (seconds > 0.0) (seconds * 1_000_000_000.0).toLong() else 0L,
            iso = iso
        )
    }

    /** Median sRGB luma (0..1) of a small decode: the light estimate for the exposure plan. */
    fun medianLumaOf(frame: Frame): Float {
        val bmp = decode(frame.jpeg, 8) ?: return Float.NaN
        try {
            val plane = lumaPlane(bmp)
            if (plane.d.isEmpty()) return Float.NaN
            val hist = IntArray(256)
            for (value in plane.d) hist[value.toInt() and 0xFF]++
            val target = plane.d.size / 2
            var acc = 0
            for (i in hist.indices) {
                acc += hist[i]
                if (acc >= target) return i / 255f
            }
            return 1f
        } finally {
            bmp.recycle()
        }
    }

    /** One night photo is processed at a time. */
    private val gate = Semaphore(1)

    fun framesFor(sceneMode: Boolean): Int = if (sceneMode) 5 else 8

    /** Takes one JPEG frame (must be called from the main thread). Returns null on error. */
    suspend fun grabFrame(context: Context, capture: ImageCapture): Frame? =
        suspendCancellableCoroutine { cont ->
            capture.takePicture(
                ContextCompat.getMainExecutor(context),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        val frame = try {
                            val buffer = image.planes[0].buffer
                            val bytes = ByteArray(buffer.remaining())
                            buffer.get(bytes)
                            Frame(bytes, image.imageInfo.rotationDegrees)
                        } catch (_: Throwable) {
                            null
                        } finally {
                            image.close()
                        }
                        if (cont.isActive) cont.resume(frame)
                    }

                    override fun onError(exception: ImageCaptureException) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            )
        }

    /**
     * Aligns, merges, tone maps and saves [frames] to the Gallery. Returns the Uri, or null on failure.
     * If the stack cannot be built (e.g. out of memory) the first frame is saved untouched instead.
     */
    fun stackAndSave(
        context: Context,
        frames: List<Frame>,
        mirrorHorizontal: Boolean,
        jpegQuality: Int,
        filePrefix: String,
        enhanceStrength: Float,
        capturePlan: NightMath.ExposurePlan? = null
    ): Uri? {
        if (frames.isEmpty()) return null
        gate.acquireUninterruptibly()
        try {
            val name = "${filePrefix}_NIGHT_" +
                SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(System.currentTimeMillis()) + ".jpg"

            val stacked = try { stack(frames) } catch (t: Throwable) {
                Log.w(TAG, "stack failed", t)
                null
            }
            if (stacked == null) return PhotoEnhancer.saveRaw(context, frames[0].jpeg, name)

            // Tone map straight from the accumulators: no 8-bit rounding of
            // the stacked shadows before the linear-light gain.
            val (bmp, toneGain) = try {
                stacked.toneMappedBitmap()
            } catch (t: Throwable) {
                Log.w(TAG, "tone mapping failed", t)
                stacked.averageBitmap() to 1f
            }
            val refExposure = exposureOf(frames[stacked.refIndex])
            val denoiseApplied = try {
                applyNightDenoise(bmp, refExposure, stacked.effectiveFrames, toneGain)
            } catch (t: Throwable) {
                Log.w(TAG, "night denoise failed", t)
                false
            }
            if (!denoiseApplied) {
                try {
                    chromaDenoise(bmp)
                } catch (t: Throwable) {
                    Log.w(TAG, "chroma denoise failed", t)
                }
            }
            // No forced 0.5 enhance: Night tone mapping already lifted the
            // scene, and a second auto-exposure/levels pass on the same
            // scene washed it toward daylight. Only the user's enhancement,
            // reduced and without its exposure/levels stages.
            val nightEnhance = NightMath.nightEnhanceStrength(enhanceStrength)
            if (nightEnhance > 0f) {
                try {
                    PhotoEnhancer.enhanceInPlace(
                        bmp,
                        nightEnhance,
                        PhotoEnhancer.EnhanceLook(
                            autoExposure = false,
                            levels = false,
                            fixedGamma = 1f,
                            contrastScale = 0.35f,
                            shadowScale = 0.35f,
                            clarityScale = 0.5f,
                            vibranceScale = 0.6f
                        )
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "enhance failed", t)
                }
            }
            Log.i(
                TAG,
                "night stack frames=${frames.size} effective=${stacked.effectiveFrames} " +
                    "toneGain=$toneGain denoise=$denoiseApplied enhance=$nightEnhance " +
                    "plan=${capturePlan?.reason} requestedNs=${capturePlan?.exposureNs} " +
                    "requestedIso=${capturePlan?.iso} exifNs=${refExposure.exposureNs} " +
                    "exifIso=${refExposure.iso}"
            )

            val ref = frames[stacked.refIndex]
            val uri = PhotoEnhancer.createPendingUri(context, name) ?: run {
                bmp.recycle()
                return PhotoEnhancer.saveRaw(context, ref.jpeg, name)
            }
            try {
                // A null stream or a false compress() must not publish an empty file.
                val wrote = context.contentResolver.openOutputStream(uri)?.use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(75, 100), out)
                } ?: false
                if (!wrote) throw IllegalStateException("Night photo could not be written")
            } catch (t: Throwable) {
                Log.w(TAG, "compress failed", t)
                bmp.recycle()
                try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                return PhotoEnhancer.saveRaw(context, ref.jpeg, name)
            }
            bmp.recycle()
            val srcExif = try { ExifInterface(ByteArrayInputStream(ref.jpeg)) } catch (_: Exception) { null }
            // Verify EXIF against the requested manual exposure: keep the
            // HAL's values when they match, override only when they are
            // missing or clearly stale (some HALs keep the AE values).
            val overrideExposure = capturePlan?.takeIf { it.manual }?.let { plan ->
                val actual = refExposure.exposureNs
                if (actual <= 0L || actual < plan.exposureNs * 0.75 ||
                    actual > plan.exposureNs * 1.33
                ) {
                    plan.exposureSeconds
                } else {
                    null
                }
            }
            val overrideIso = capturePlan?.takeIf { it.manual }?.let { plan ->
                val actual = refExposure.iso
                if (actual <= 0 || actual < plan.iso * 0.75 || actual > plan.iso * 1.33) {
                    plan.iso
                } else {
                    null
                }
            }
            val totalSeconds = frames.sumOf { exposureOf(it).exposureNs } / 1_000_000_000.0
            PhotoEnhancer.writeExif(
                context, uri, srcExif, ref.rotationDeg, mirrorHorizontal,
                overrideExposureSeconds = overrideExposure,
                overrideIso = overrideIso,
                userComment = "Multi-frame night: ${frames.size} frames, " +
                    "total exposure ${String.format(Locale.US, "%.2f", totalSeconds)} s"
            )
            PhotoEnhancer.publish(context, uri)
            return uri
        } finally {
            gate.release()
        }
    }

    /**
     * Daylight multi-frame shot (no night tone mapping): aligns and merges [frames] (the sharpest one is the
     * reference), then sharpens and applies the color boost. Returns null if stacking is not possible, so the
     * caller can save a single frame instead.
     */
    fun stackDetailAndSave(
        context: Context,
        frames: List<Frame>,
        jpegQuality: Int,
        namePrefix: String,
        sharpen: Float,
        colorBoost: Float,
        colorBoostExtra: Float
    ): Uri? {
        if (frames.size < 2) return null
        gate.acquireUninterruptibly()
        try {
            val name = "$namePrefix.jpg"
            val stacked = try { stack(frames) } catch (t: Throwable) {
                Log.w(TAG, "detail stack failed", t)
                null
            } ?: return null

            val bmp = stacked.averageBitmap()
            val ref = frames[stacked.refIndex]
            val srcExif = try { ExifInterface(ByteArrayInputStream(ref.jpeg)) } catch (_: Exception) { null }
            try {
                if (sharpen > 0f) PhotoEnhancer.sharpenInPlace(bmp, sharpen)
            } catch (t: Throwable) {
                Log.w(TAG, "sharpen failed", t)
            }
            try {
                if (colorBoost > 0f) {
                    PhotoEnhancer.colorBoostInPlace(bmp, PhotoEnhancer.adaptiveBoost(colorBoost, colorBoostExtra, srcExif))
                }
            } catch (t: Throwable) {
                Log.w(TAG, "color boost failed", t)
            }

            val uri = PhotoEnhancer.createPendingUri(context, name) ?: run {
                bmp.recycle()
                return null
            }
            try {
                // A null stream or a false compress() must not publish an empty file;
                // returning null lets the caller save a single frame instead.
                val wrote = context.contentResolver.openOutputStream(uri)?.use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(75, 100), out)
                } ?: false
                if (!wrote) throw IllegalStateException("Stacked photo could not be written")
            } catch (t: Throwable) {
                Log.w(TAG, "compress failed", t)
                bmp.recycle()
                try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                return null
            }
            bmp.recycle()
            PhotoEnhancer.writeExif(context, uri, srcExif, ref.rotationDeg, false)
            PhotoEnhancer.publish(context, uri)
            return uri
        } finally {
            gate.release()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Decoding helpers
    // ---------------------------------------------------------------------------------------------

    private class Plane(val w: Int, val h: Int, val d: ByteArray)
    private class Pyr(val l0: Plane, val l2: Plane, val l1: Plane)
    /**
     * Unsigned accumulators, kept unrounded until the final materialisation:
     * Night tone mapping divides by the weight sum in Float and linearises
     * the fractional average, instead of rounding shadows to 8 bit first.
     */
    private class Stacked(
        val w: Int,
        val h: Int,
        val sumR: ShortArray,
        val sumG: ShortArray,
        val sumB: ShortArray,
        val wsum: ByteArray,
        val refIndex: Int,
        val hist: IntArray,
        val effectiveFrames: Float
    ) {
        fun averageBitmap(): Bitmap {
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val row = IntArray(w)
            for (y in 0 until h) {
                val b = y * w
                for (x in 0 until w) {
                    val idx = b + x
                    val ws = NightMath.unpackUnsignedByte(wsum[idx]).coerceAtLeast(1)
                    val half = ws shr 1
                    val r = (NightMath.unpackUnsignedShort(sumR[idx]) + half) / ws
                    val g = (NightMath.unpackUnsignedShort(sumG[idx]) + half) / ws
                    val bl = (NightMath.unpackUnsignedShort(sumB[idx]) + half) / ws
                    row[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
                }
                out.setPixels(row, 0, w, 0, y, w, 1)
            }
            return out
        }

        /** Linear-light Night tone map directly from the accumulators. */
        fun toneMappedBitmap(): Pair<Bitmap, Float> {
            val (blackPoint, gain) = toneParams(hist)
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val row = IntArray(w)
            for (y in 0 until h) {
                val b = y * w
                for (x in 0 until w) {
                    val idx = b + x
                    val ws = NightMath.unpackUnsignedByte(wsum[idx]).coerceAtLeast(1).toFloat()
                    val lr = linearFromSrgb255(NightMath.unpackUnsignedShort(sumR[idx]) / ws)
                    val lg = linearFromSrgb255(NightMath.unpackUnsignedShort(sumG[idx]) / ws)
                    val lb = linearFromSrgb255(NightMath.unpackUnsignedShort(sumB[idx]) / ws)
                    val lum = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb
                    val boosted = max(lum - blackPoint, 0f) * gain
                    val mapped = softKnee(boosted)
                    val scale = if (lum > 1e-6f) mapped / lum else 0f
                    var nr = lr * scale
                    var ng = lg * scale
                    var nb = lb * scale
                    val peak = max(nr, max(ng, nb))
                    if (peak > 1f) {
                        val k = 1f / peak
                        nr *= k; ng *= k; nb *= k
                    }
                    val r = LIN_TO_SRGB[(nr * (LUT_SIZE - 1) + 0.5f).toInt().coerceIn(0, LUT_SIZE - 1)]
                    val g = LIN_TO_SRGB[(ng * (LUT_SIZE - 1) + 0.5f).toInt().coerceIn(0, LUT_SIZE - 1)]
                    val bl = LIN_TO_SRGB[(nb * (LUT_SIZE - 1) + 0.5f).toInt().coerceIn(0, LUT_SIZE - 1)]
                    row[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
                }
                out.setPixels(row, 0, w, 0, y, w, 1)
            }
            return out to gain
        }
    }

    private fun luma(p: Int): Int =
        (77 * ((p shr 16) and 0xFF) + 150 * ((p shr 8) and 0xFF) + 29 * (p and 0xFF)) shr 8

    private fun boundsOf(jpeg: ByteArray): IntArray {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, o)
        return intArrayOf(o.outWidth, o.outHeight)
    }

    private fun sampleFor(w: Int, h: Int): Int {
        var s = 1
        while ((w / s).toLong() * (h / s).toLong() > MAX_PIXELS) s *= 2
        return s
    }

    private fun decode(jpeg: ByteArray, sample: Int): Bitmap? {
        val o = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, o)
    }

    /** Gradient energy of a small decode: motion blur and defocus lower it. */
    private fun sharpness(jpeg: ByteArray, sample: Int): Long {
        val bmp = decode(jpeg, sample * 4) ?: return 0L
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        bmp.recycle()
        var e = 0L
        for (y in 0 until h - 1) {
            val r = y * w
            for (x in 0 until w - 1) {
                val a = luma(px[r + x])
                e += abs(a - luma(px[r + x + 1])) + abs(a - luma(px[r + w + x]))
            }
        }
        return e
    }

    private fun lumaPlane(bmp: Bitmap): Plane {
        val w = bmp.width
        val h = bmp.height
        val out = ByteArray(w * h)
        val row = IntArray(w)
        for (y in 0 until h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            val b = y * w
            for (x in 0 until w) out[b + x] = luma(row[x]).toByte()
        }
        return Plane(w, h, out)
    }

    private fun down(p: Plane, f: Int): Plane {
        val nw = p.w / f
        val nh = p.h / f
        val out = ByteArray(nw * nh)
        val div = f * f
        for (y in 0 until nh) {
            for (x in 0 until nw) {
                var s = 0
                for (j in 0 until f) {
                    val base = (y * f + j) * p.w + x * f
                    for (i in 0 until f) s += p.d[base + i].toInt() and 0xFF
                }
                out[y * nw + x] = (s / div).toByte()
            }
        }
        return Plane(nw, nh, out)
    }

    private fun pyramid(l0: Plane): Pyr {
        val l2 = down(l0, 2)
        return Pyr(l0, l2, down(l2, 4))
    }

    // ---------------------------------------------------------------------------------------------
    // Alignment
    // ---------------------------------------------------------------------------------------------

    /**
     * Finds (dx, dy) around the guess (cx, cy) so that cur(x + dx, y + dy) best matches ref(x, y)
     * (sum of absolute differences on a sparse grid).
     */
    private fun search(ref: Plane, cur: Plane, cx: Int, cy: Int, range: Int, step: Int): IntArray {
        val w = ref.w
        val h = ref.h
        val mx = abs(cx) + range
        val my = abs(cy) + range
        if (w - 2 * mx < 16 || h - 2 * my < 16) return intArrayOf(cx, cy)
        val rd = ref.d
        val cd = cur.d
        var best = Long.MAX_VALUE
        var bx = cx
        var by = cy
        for (dy in (cy - range)..(cy + range)) {
            for (dx in (cx - range)..(cx + range)) {
                var sad = 0L
                var y = my
                while (y < h - my) {
                    val rb = y * w
                    val cb = (y + dy) * w + dx
                    var x = mx
                    while (x < w - mx) {
                        sad += abs((rd[rb + x].toInt() and 0xFF) - (cd[cb + x].toInt() and 0xFF))
                        x += step
                    }
                    y += step
                }
                if (sad < best) {
                    best = sad
                    bx = dx
                    by = dy
                }
            }
        }
        return intArrayOf(bx, by)
    }

    /** Coarse (1/8) -> medium (1/2) -> full resolution translation search. */
    private fun align(ref: Pyr, cur: Pyr): IntArray {
        val a = search(ref.l1, cur.l1, 0, 0, 12, 2)
        val b = search(ref.l2, cur.l2, a[0] * 4, a[1] * 4, 5, 4)
        return search(ref.l0, cur.l0, b[0] * 2, b[1] * 2, 2, 5)
    }

    // ---------------------------------------------------------------------------------------------
    // Stacking
    // ---------------------------------------------------------------------------------------------

    private fun stack(allFrames: List<Frame>): Stacked? {
        // Unsigned accumulators hold 31 full-weight frames; tuning allows 30.
        val frames = allFrames.take(NightMath.MAX_STACK_FRAMES)
        if (frames.size < allFrames.size) {
            Log.w(TAG, "stack capped ${allFrames.size} -> ${frames.size} frames")
        }
        val bounds = boundsOf(frames[0].jpeg)
        if (bounds[0] <= 0 || bounds[1] <= 0) return null
        val sample = sampleFor(bounds[0], bounds[1])

        // Reference = sharpest frame
        var refIdx = 0
        if (frames.size > 1) {
            var best = -1L
            for (i in frames.indices) {
                val s = sharpness(frames[i].jpeg, sample)
                if (s > best) {
                    best = s
                    refIdx = i
                }
            }
        }

        val refBmp = decode(frames[refIdx].jpeg, sample) ?: return null
        val w = refBmp.width
        val h = refBmp.height
        val n = w * h
        val sumR = ShortArray(n)
        val sumG = ShortArray(n)
        val sumB = ShortArray(n)
        val wsum = ByteArray(n)
        val row = IntArray(w)

        for (y in 0 until h) {
            refBmp.getPixels(row, 0, w, 0, y, w, 1)
            val b = y * w
            for (x in 0 until w) {
                val p = row[x]
                sumR[b + x] = NightMath.packUnsignedShort(((p shr 16) and 0xFF) * W_FULL)
                sumG[b + x] = NightMath.packUnsignedShort(((p shr 8) and 0xFF) * W_FULL)
                sumB[b + x] = NightMath.packUnsignedShort((p and 0xFF) * W_FULL)
                wsum[b + x] = NightMath.packUnsignedByte(W_FULL)
            }
        }
        val refLuma = lumaPlane(refBmp)
        refBmp.recycle()
        val refPyr = pyramid(refLuma)
        val refExposure = exposureOf(frames[refIdx])
        val noiseSigmaLuma = if (refExposure.iso > 0) {
            PhotoDenoise.sigmaFor(
                refExposure.iso,
                refExposure.exposureNs / 1_000_000_000.0
            ) * 255f
        } else {
            8f
        }
        var rejectedTilePixels = 0L
        var mergedFrames = 0

        for (i in frames.indices) {
            if (i == refIdx) continue
            val bmp = decode(frames[i].jpeg, sample) ?: continue
            if (bmp.width != w || bmp.height != h) {
                bmp.recycle()
                continue
            }
            try {
                val curLuma = lumaPlane(bmp)
                val shift = align(refPyr, pyramid(curLuma))
                rejectedTilePixels += mergeFrame(
                    bmp, shift[0], shift[1], refLuma, curLuma,
                    noiseSigmaLuma, sumR, sumG, sumB, wsum
                )
                mergedFrames++
            } finally {
                bmp.recycle()
            }
        }
        if (mergedFrames > 0) {
            Log.i(
                TAG,
                "stack merged=$mergedFrames noiseSigmaLuma=$noiseSigmaLuma " +
                    "tileRejectedPct=${100.0 * rejectedTilePixels / (n.toLong() * mergedFrames)}"
            )
        }

        // Histogram/effective frames from the unrounded averages.
        val hist = IntArray(256)
        var weightTotal = 0L
        for (idx in 0 until n) {
            val ws = NightMath.unpackUnsignedByte(wsum[idx]).coerceAtLeast(1)
            weightTotal += ws
            val r = NightMath.unpackUnsignedShort(sumR[idx]).toFloat() / ws
            val g = NightMath.unpackUnsignedShort(sumG[idx]).toFloat() / ws
            val bl = NightMath.unpackUnsignedShort(sumB[idx]).toFloat() / ws
            val lum = (77f * r + 150f * g + 29f * bl) / 256f
            hist[lum.roundToInt().coerceIn(0, 255)]++
        }
        val effectiveFrames = if (n > 0) {
            weightTotal.toFloat() / n / W_FULL
        } else {
            1f
        }
        return Stacked(w, h, sumR, sumG, sumB, wsum, refIdx, hist, effectiveFrames)
    }

    /**
     * Adds [bmp] into the accumulators. A global translation is refined per
     * 192 px tile (local parallax / subject motion): a tile shift is used
     * only when it clearly beats the global one, and tiles whose residual
     * stays far above the noise are rejected for this frame instead of
     * ghosting. Per-pixel ghost weights then handle the remaining edges.
     * Returns the number of tile-rejected pixels.
     */
    private fun mergeFrame(
        bmp: Bitmap, globalDx: Int, globalDy: Int,
        refLuma: Plane, curLuma: Plane, noiseSigmaLuma: Float,
        sumR: ShortArray, sumG: ShortArray, sumB: ShortArray, wsum: ByteArray
    ): Long {
        val w = bmp.width
        val h = bmp.height
        val tile = 192
        val tilesX = (w + tile - 1) / tile
        val tilesY = (h + tile - 1) / tile
        val tileDx = IntArray(tilesX * tilesY) { globalDx }
        val tileDy = IntArray(tilesX * tilesY) { globalDy }
        val tileScale = FloatArray(tilesX * tilesY) { 1f }

        // Tile search on the 1/4 luma planes: candidate offsets are full-res
        // multiples of 4 px around the global shift, sampled every 8 px.
        val refDown = down(refLuma, 4)
        val curDown = down(curLuma, 4)
        fun tileMeanAbsDiff(tx: Int, ty: Int, dxFull: Int, dyFull: Int): Float {
            val dx = (dxFull / 4f).roundToInt()
            val dy = (dyFull / 4f).roundToInt()
            val x0 = tx * tile / 4
            val x1 = min(refDown.w, (tx + 1) * tile / 4)
            val y0 = ty * tile / 4
            val y1 = min(refDown.h, (ty + 1) * tile / 4)
            var sad = 0L
            var count = 0
            var y = y0
            while (y < y1) {
                val sy = y + dy
                if (sy in 0 until curDown.h) {
                    val rb = y * refDown.w
                    val cb = sy * curDown.w
                    var x = x0
                    while (x < x1) {
                        val sx = x + dx
                        if (sx in 0 until curDown.w) {
                            sad += abs(
                                (refDown.d[rb + x].toInt() and 0xFF) -
                                    (curDown.d[cb + sx].toInt() and 0xFF)
                            )
                            count++
                        }
                        x += 2
                    }
                }
                y += 2
            }
            return if (count >= 16) sad.toFloat() / count else Float.MAX_VALUE
        }
        for (ty in 0 until tilesY) {
            for (tx in 0 until tilesX) {
                val globalSad = tileMeanAbsDiff(tx, ty, globalDx, globalDy)
                var bestDx = globalDx
                var bestDy = globalDy
                var bestSad = globalSad
                for (oy in intArrayOf(-8, -4, 0, 4, 8)) {
                    for (ox in intArrayOf(-8, -4, 0, 4, 8)) {
                        if (ox == 0 && oy == 0) continue
                        val sad = tileMeanAbsDiff(tx, ty, globalDx + ox, globalDy + oy)
                        if (sad < bestSad) {
                            bestSad = sad
                            bestDx = globalDx + ox
                            bestDy = globalDy + oy
                        }
                    }
                }
                val decision = NightMath.chooseTileShift(
                    globalDx, globalDy, globalSad,
                    bestDx, bestDy, bestSad, noiseSigmaLuma
                )
                val ti = ty * tilesX + tx
                tileDx[ti] = decision.dx
                tileDy[ti] = decision.dy
                tileScale[ti] = decision.weightScale
            }
        }

        val (ghostT1, ghostT2) = NightMath.ghostThresholds(noiseSigmaLuma)
        var rejectedPixels = 0L
        val rowCache = HashMap<Int, IntArray>(4)
        for (y in 0 until h) {
            val ty = y / tile
            rowCache.clear()
            for (tx in 0 until tilesX) {
                val ti = ty * tilesX + tx
                val scale = tileScale[ti]
                val xStart = tx * tile
                val xEnd = min(w, xStart + tile)
                if (scale <= 0f) {
                    rejectedPixels += (xEnd - xStart).toLong()
                    continue
                }
                val dx = tileDx[ti]
                val dy = tileDy[ti]
                val sy = y + dy
                if (sy < 0 || sy >= h) continue
                val row = rowCache.getOrPut(sy) {
                    IntArray(w).also { bmp.getPixels(it, 0, w, 0, sy, w, 1) }
                }
                val xs = max(xStart, -dx)
                val xe = min(xEnd, w - dx)
                val b = y * w
                for (x in xs until xe) {
                    val p = row[x + dx]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val bl = p and 0xFF
                    val idx = b + x
                    val d = abs(
                        ((77 * r + 150 * g + 29 * bl) shr 8) -
                            (refLuma.d[idx].toInt() and 0xFF)
                    )
                    val baseWeight = when {
                        d <= ghostT1 -> W_FULL
                        d >= ghostT2 -> 0
                        else -> W_FULL * (ghostT2 - d) / (ghostT2 - ghostT1)
                    }
                    val wt = (baseWeight * scale).roundToInt()
                    if (wt > 0) {
                        sumR[idx] = NightMath.packUnsignedShort(
                            NightMath.unpackUnsignedShort(sumR[idx]) + r * wt
                        )
                        sumG[idx] = NightMath.packUnsignedShort(
                            NightMath.unpackUnsignedShort(sumG[idx]) + g * wt
                        )
                        sumB[idx] = NightMath.packUnsignedShort(
                            NightMath.unpackUnsignedShort(sumB[idx]) + bl * wt
                        )
                        wsum[idx] = NightMath.packUnsignedByte(
                            NightMath.unpackUnsignedByte(wsum[idx]) + wt
                        )
                    }
                }
            }
        }
        return rejectedPixels
    }

    // ---------------------------------------------------------------------------------------------
    // Night tone mapping
    // ---------------------------------------------------------------------------------------------

    private val SRGB_TO_LIN = FloatArray(256) { i ->
        val c = i / 255f
        if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()
    }

    private const val LUT_SIZE = 4096
    private val LIN_TO_SRGB = IntArray(LUT_SIZE) { i ->
        val v = i / (LUT_SIZE - 1).toFloat()
        val c = if (v <= 0.0031308f) v * 12.92f else 1.055f * v.toDouble().pow(1.0 / 2.4).toFloat() - 0.055f
        (c * 255f + 0.5f).toInt().coerceIn(0, 255)
    }

    /** Identity below [KNEE], then an exponential roll-off that asymptotically reaches 1. */
    private fun softKnee(x: Float): Float =
        if (x <= KNEE) x else KNEE + (1f - KNEE) * (1f - exp(-(x - KNEE) / (1f - KNEE)))

    /** Fractional sRGB value (0..255) to linear light, interpolated. */
    private fun linearFromSrgb255(value: Float): Float {
        val v = value.coerceIn(0f, 255f)
        val lo = v.toInt().coerceIn(0, 255)
        val hi = min(255, lo + 1)
        val frac = v - lo
        return SRGB_TO_LIN[lo] + (SRGB_TO_LIN[hi] - SRGB_TO_LIN[lo]) * frac
    }

    /** (black point, gain) for the Night tone map, from the stack histogram. */
    private fun toneParams(hist: IntArray): Pair<Float, Float> {
        var total = 0L
        for (c in hist) total += c
        fun pct(p: Float): Int {
            val target = (total * p).toLong()
            var acc = 0L
            for (i in 0..255) {
                acc += hist[i]
                if (acc >= target) return i
            }
            return 255
        }
        val median = SRGB_TO_LIN[pct(0.5f)]
        val blackPoint = SRGB_TO_LIN[pct(0.01f)] * 0.8f
        val gain = (TARGET_MEDIAN / max(median - blackPoint, 0.0005f)).coerceIn(1f, MAX_GAIN)
        return blackPoint to gain
    }

    /**
     * Luminance+chroma denoise for the stacked Night result. The sigma is
     * the per-frame estimate divided by sqrt(effective frames) and scaled by
     * the tone-map gain, so a clean 30-frame stack is left alone while a
     * short high-ISO stack still gets help. Respects the user's denoise
     * level; returns false when nothing was applied (caller then runs the
     * lighter chroma-only pass).
     */
    private fun applyNightDenoise(
        bmp: Bitmap,
        exposure: FrameExposure,
        effectiveFrames: Float,
        toneGain: Float
    ): Boolean {
        val level = PhotoDenoise.level
        if (level <= 0f || exposure.iso <= 0) return false
        val baseSigma = PhotoDenoise.sigmaFor(
            exposure.iso,
            exposure.exposureNs / 1_000_000_000.0
        )
        val sigma = NightMath.effectiveDenoiseSigma(baseSigma, effectiveFrames, toneGain)
        // Below this the stack is already cleaner than the filter's floor.
        if (sigma < PhotoDenoise.MIN_SIGMA * 0.75f) return false
        val strength = level * if (effectiveFrames >= 8f) 0.85f else 1f
        PhotoDenoise.denoiseRows(
            bmp.width, bmp.height,
            sigma.coerceAtLeast(PhotoDenoise.MIN_SIGMA),
            strength,
            read = { buf, y0, rows -> bmp.getPixels(buf, 0, bmp.width, 0, y0, bmp.width, rows) },
            write = { buf, y0, rows -> bmp.setPixels(buf, 0, bmp.width, 0, y0, bmp.width, rows) }
        )
        Log.i(
            TAG,
            "night denoise iso=${exposure.iso} baseSigma=$baseSigma sigma=$sigma " +
                "effectiveFrames=$effectiveFrames toneGain=$toneGain strength=$strength"
        )
        return true
    }

    // ---------------------------------------------------------------------------------------------
    // Chroma denoise
    // ---------------------------------------------------------------------------------------------

    private fun blur3(src: FloatArray, gw: Int, gh: Int): FloatArray {
        val out = FloatArray(src.size)
        for (y in 0 until gh) {
            for (x in 0 until gw) {
                var s = 0f
                var c = 0
                for (j in -1..1) {
                    val yy = y + j
                    if (yy < 0 || yy >= gh) continue
                    for (i in -1..1) {
                        val xx = x + i
                        if (xx < 0 || xx >= gw) continue
                        s += src[yy * gw + xx]
                        c++
                    }
                }
                out[y * gw + x] = s / c
            }
        }
        return out
    }

    /**
     * Smooths colour noise (not luminance detail): the chroma of 8x8 cells is blurred and blended back,
     * strongly in the shadows, weakly in the highlights and not across strong colour edges.
     */
    private fun chromaDenoise(bmp: Bitmap) {
        val w = bmp.width
        val h = bmp.height
        val cell = 8
        val gw = (w + cell - 1) / cell
        val gh = (h + cell - 1) / cell
        val cbG = FloatArray(gw * gh)
        val crG = FloatArray(gw * gh)
        val cnt = IntArray(gw * gh)
        val row = IntArray(w)

        for (y in 0 until h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            val gy = (y / cell) * gw
            for (x in 0 until w) {
                val p = row[x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val yy = 0.299f * r + 0.587f * g + 0.114f * b
                val gi = gy + x / cell
                cbG[gi] += b - yy
                crG[gi] += r - yy
                cnt[gi]++
            }
        }
        for (i in cnt.indices) {
            if (cnt[i] > 0) {
                cbG[i] /= cnt[i]
                crG[i] /= cnt[i]
            }
        }
        val cbS = blur3(cbG, gw, gh)
        val crS = blur3(crG, gw, gh)

        val gx0 = IntArray(w)
        val gx1 = IntArray(w)
        val fx = FloatArray(w)
        for (x in 0 until w) {
            val gx = (x + 0.5f) / cell - 0.5f
            val x0 = floor(gx).toInt()
            fx[x] = gx - x0
            gx0[x] = x0.coerceIn(0, gw - 1)
            gx1[x] = (x0 + 1).coerceIn(0, gw - 1)
        }

        for (y in 0 until h) {
            val gy = (y + 0.5f) / cell - 0.5f
            val y0 = floor(gy).toInt()
            val fy = gy - y0
            val r0 = y0.coerceIn(0, gh - 1) * gw
            val r1 = (y0 + 1).coerceIn(0, gh - 1) * gw
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val p = row[x]
                val r = ((p shr 16) and 0xFF).toFloat()
                val g = ((p shr 8) and 0xFF).toFloat()
                val b = (p and 0xFF).toFloat()
                val yy = 0.299f * r + 0.587f * g + 0.114f * b

                val a0 = gx0[x]
                val a1 = gx1[x]
                val f = fx[x]
                val sb0 = cbS[r0 + a0] + (cbS[r0 + a1] - cbS[r0 + a0]) * f
                val sb1 = cbS[r1 + a0] + (cbS[r1 + a1] - cbS[r1 + a0]) * f
                val sr0 = crS[r0 + a0] + (crS[r0 + a1] - crS[r0 + a0]) * f
                val sr1 = crS[r1 + a0] + (crS[r1 + a1] - crS[r1 + a0]) * f
                val sb = sb0 + (sb1 - sb0) * fy
                val sr = sr0 + (sr1 - sr0) * fy

                var amt = when {
                    yy < 70f -> 0.92f
                    yy > 190f -> 0.25f
                    else -> 0.92f - (yy - 70f) / 120f * 0.67f
                }
                val dev = abs((b - yy) - sb) + abs((r - yy) - sr)
                if (dev > 70f) amt *= 0.25f else if (dev > 35f) amt *= 0.6f

                val ncb = (b - yy) * (1f - amt) + sb * amt
                val ncr = (r - yy) * (1f - amt) + sr * amt
                val nr = (yy + ncr).coerceIn(0f, 255f)
                val nb = (yy + ncb).coerceIn(0f, 255f)
                val ng = ((yy - 0.299f * nr - 0.114f * nb) / 0.587f).coerceIn(0f, 255f)
                row[x] = (0xFF shl 24) or
                    ((nr + 0.5f).toInt() shl 16) or ((ng + 0.5f).toInt() shl 8) or (nb + 0.5f).toInt()
            }
            bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
    }
}
