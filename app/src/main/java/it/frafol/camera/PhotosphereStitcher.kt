package it.frafol.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * On-device Photosphere stitcher.
 *
 * Method (chosen over a downloadable neural model and over OpenCV):
 * guided capture records a precise device pose per frame, so geometry is
 * known instead of guessed. Each frame is then refined by a local
 * yaw/pitch search that maximizes overlap agreement with the frames already
 * placed (rotation-error correction), per-frame RGB gains are solved from
 * overlap medians (exposure/white-balance compensation on top of the AE/AWB
 * lock), and the final equirectangular image is composed in horizontal
 * bands with center-weighted feather blending so seams fall in the
 * least-distorted part of each frame. Band processing bounds memory
 * independently of output size. No network, no model download, no native
 * library: the same code path runs on every phone and ABI variant.
 */
object PhotosphereStitcher {

    class FrameInput(
        val file: File,
        val rotationDeg: Int,
        val basis: PhotosphereMath.CameraBasis,
        val targetYawDeg: Double,
        val targetPitchDeg: Double
    )

    class Result(val uri: Uri?, val coverage: Double, val framesUsed: Int)

    // Only the pixel array is kept: the decoded Bitmap is recycled as soon
    // as its pixels are copied out, instead of holding both copies of every
    // frame (tens of frames) for the whole stitch.
    private class LoadedFrame(
        val width: Int,
        val height: Int,
        val pixels: IntArray,
        var basis: PhotosphereMath.CameraBasis,
        val tanHalfFovX: Double,
        val tanHalfFovY: Double,
        var gainR: Double = 1.0,
        var gainG: Double = 1.0,
        var gainB: Double = 1.0
    ) {
        fun sample(u: Double, v: Double): Int {
            val x = (u * (width - 1)).toInt().coerceIn(0, width - 1)
            val y = (v * (height - 1)).toInt().coerceIn(0, height - 1)
            return pixels[y * width + x]
        }
    }

    private const val MIN_OUTPUT_WIDTH = 2048
    private const val MAX_OUTPUT_WIDTH = 8192

    /**
     * Output widths to attempt, in order: the requested width (clamped),
     * then halved until the [MIN_OUTPUT_WIDTH] floor. A failed attempt
     * (OOM or any other error) is retried at the next width, which also
     * decodes the input frames smaller, so both sides shrink together.
     */
    fun retryWidths(requestedWidth: Int): List<Int> {
        val start = requestedWidth.coerceIn(MIN_OUTPUT_WIDTH, MAX_OUTPUT_WIDTH)
        val widths = mutableListOf(start)
        var next = start / 2
        while (next > MIN_OUTPUT_WIDTH) {
            widths += next
            next /= 2
        }
        if (widths.last() != MIN_OUTPUT_WIDTH) widths += MIN_OUTPUT_WIDTH
        return widths
    }

    /**
     * Stitch [frames] into a 2:1 equirectangular JPEG of [outputWidth] px,
     * save to Gallery with GPano XMP. [onProgress] receives 0..1.
     * Returns coverage fraction actually filled (honest partial panoramas).
     *
     * Never throws for a stitch failure and never deletes the input frame
     * files: an [OutOfMemoryError] or any other error (including one raised
     * inside a composition worker thread) is retried at reduced output
     * resolution per [retryWidths], and if every attempt fails the caller
     * still has the frames and can offer Finish again. Cancellation is not
     * retried.
     */
    fun stitchAndSave(
        context: Context,
        frames: List<FrameInput>,
        outputWidth: Int,
        jpegQuality: Int,
        filePrefix: String,
        headingDeg: Double,
        isCancelled: () -> Boolean,
        onProgress: (Float) -> Unit
    ): Result {
        if (frames.size < 3) return Result(null, 0.0, 0)
        val widths = retryWidths(outputWidth)
        var lastError: Throwable? = null
        for ((attempt, width) in widths.withIndex()) {
            if (isCancelled()) return Result(null, 0.0, 0)
            try {
                return stitchAtWidth(
                    context, frames, width, jpegQuality, filePrefix,
                    headingDeg, isCancelled, onProgress
                )
            } catch (error: OutOfMemoryError) {
                lastError = error
                AppLog.w(
                    "PhotosphereStitcher",
                    "Stitch at ${width}px ran out of memory " +
                        "(attempt ${attempt + 1}/${widths.size})",
                    error
                )
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                return Result(null, 0.0, 0)
            } catch (error: Exception) {
                lastError = error
                AppLog.w(
                    "PhotosphereStitcher",
                    "Stitch at ${width}px failed (attempt ${attempt + 1}/${widths.size})",
                    error
                )
            }
            if (isCancelled()) return Result(null, 0.0, 0)
            // The failed attempt's pixel arrays are unreachable now; ask for
            // them back before the smaller attempt allocates its own.
            try { System.gc() } catch (_: Exception) {}
        }
        lastError?.let {
            AppLog.e("PhotosphereStitcher", "Photosphere stitching failed at every resolution", it)
        }
        return Result(null, 0.0, 0)
    }

    /**
     * One stitch attempt at exactly [width] px. Throws on failure (OOM,
     * worker-thread error, encode/save failure) so [stitchAndSave] can
     * retry smaller; returns a null-uri [Result] only for cancellation or
     * too few decodable frames, which a smaller retry cannot fix.
     */
    private fun stitchAtWidth(
        context: Context,
        frames: List<FrameInput>,
        width: Int,
        jpegQuality: Int,
        filePrefix: String,
        headingDeg: Double,
        isCancelled: () -> Boolean,
        onProgress: (Float) -> Unit
    ): Result {
        val height = width / 2

        // Decode at a size matched to the output: a frame spans ~55 degrees
        // of the 360, so outputWidth * 55/360 px across is full detail. The
        // floor is low enough that a reduced-resolution retry also decodes
        // the frames smaller instead of repeating the same allocation.
        val maxFrameWidth = (width * 0.22).toInt().coerceIn(512, 2200)
        val loaded = ArrayList<LoadedFrame>()
        var out: Bitmap? = null
        try {
            for ((index, input) in frames.withIndex()) {
                if (isCancelled()) return Result(null, 0.0, loaded.size)
                val bmp = decodeDownscaled(input.file, maxFrameWidth, input.rotationDeg)
                    ?: continue
                try {
                    // Portrait main camera FOV estimate; refined by alignment search.
                    val aspect = bmp.width.toDouble() / bmp.height
                    val tanY = kotlin.math.tan(Math.toRadians(75.0 / 2))
                    val tanX = tanY * aspect
                    val pixels = IntArray(bmp.width * bmp.height)
                    bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                    loaded += LoadedFrame(bmp.width, bmp.height, pixels, input.basis, tanX, tanY)
                } finally {
                    bmp.recycle()
                }
                onProgress(0.05f + 0.15f * (index + 1) / frames.size)
            }
            if (loaded.size < 3) return Result(null, 0.0, loaded.size)

            refineAlignment(loaded, isCancelled)
            onProgress(0.35f)
            solveGains(loaded)
            onProgress(0.45f)

            val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            out = output
            val allPixels = IntArray(width * height)
            val covered = java.util.concurrent.atomic.AtomicLong(0)
            val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
            // First worker failure, if any. Workers must not let an
            // exception escape the thread: on Android an uncaught thread
            // exception kills the process, and silently joining a dead
            // worker would save a panorama with a missing band.
            val workerError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
            val framePitches = loaded.map { it.basis.yawPitch().second }
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
            val workers = (0 until threads).map { t ->
                Thread {
                    try {
                        val yStart = height * t / threads
                        val yEnd = height * (t + 1) / threads
                        for (py in yStart until yEnd) {
                            if (isCancelled()) { cancelled.set(true); return@Thread }
                            if (workerError.get() != null) return@Thread
                            val rowPitch = 90.0 - (py + 0.5) / height * 180.0
                            val candidates = loaded.indices.filter {
                                abs(framePitches[it] - rowPitch) < 68.0 || abs(rowPitch) > 72.0
                            }
                            for (px in 0 until width) {
                                val dir = PhotosphereMath.equirectDirection(px, py, width, height)
                                var r = 0.0; var g = 0.0; var b = 0.0; var wSum = 0.0
                                for (fi in candidates) {
                                    val frame = loaded[fi]
                                    if (dir.dot(frame.basis.forward) < 0.30) continue
                                    val uv = PhotosphereMath.projectToFrame(
                                        dir, frame.basis, frame.tanHalfFovX, frame.tanHalfFovY
                                    ) ?: continue
                                    val w = PhotosphereMath.blendWeight(uv.first, uv.second)
                                    if (w <= 0.0) continue
                                    val c = frame.sample(uv.first, uv.second)
                                    r += ((c shr 16) and 0xFF) * frame.gainR * w
                                    g += ((c shr 8) and 0xFF) * frame.gainG * w
                                    b += (c and 0xFF) * frame.gainB * w
                                    wSum += w
                                }
                                allPixels[py * width + px] = if (wSum > 0.0) {
                                    covered.incrementAndGet()
                                    val rr = (r / wSum).toInt().coerceIn(0, 255)
                                    val gg = (g / wSum).toInt().coerceIn(0, 255)
                                    val bb = (b / wSum).toInt().coerceIn(0, 255)
                                    (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
                                } else {
                                    0xFF000000.toInt()
                                }
                            }
                            if (t == 0) onProgress(0.45f + 0.45f * (py - yStart + 1) / max(1, yEnd - yStart))
                        }
                    } catch (error: Throwable) {
                        workerError.compareAndSet(null, error)
                    }
                }
            }
            workers.forEach { it.start() }
            workers.forEach { it.join() }
            if (cancelled.get()) return Result(null, 0.0, loaded.size)
            workerError.get()?.let { throw it }
            output.setPixels(allPixels, 0, width, 0, 0, width, height)
            val coveredPixels = covered.get()
            val coverage = coveredPixels.toDouble() / (width.toLong() * height)

            val jpeg = ByteArrayOutputStream().use { stream ->
                val encoded = output.compress(
                    Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(80, 100), stream
                )
                if (!encoded) throw IllegalStateException("Photosphere JPEG encode failed")
                stream.toByteArray()
            }
            val xmp = PhotosphereMath.gpanoXmp(width, height, headingDeg, loaded.size)
            val withXmp = PhotosphereMath.insertXmpIntoJpeg(jpeg, xmp)
            // A failed save (e.g. disk full) throws so the retry can try a
            // smaller JPEG instead of reporting a silent null.
            val uri = saveToGallery(context, withXmp, filePrefix)
                ?: throw IllegalStateException("Could not save photosphere to Gallery")
            // The panorama is saved; a progress-callback failure here must
            // not trigger a retry that would save a duplicate.
            try { onProgress(1f) } catch (error: Exception) {
                AppLog.w("PhotosphereStitcher", "Final progress callback failed", error)
            }
            return Result(uri, coverage, loaded.size)
        } finally {
            // Drop this attempt's allocations promptly, especially before a
            // reduced-resolution retry. Input frame files are untouched.
            out?.recycle()
            loaded.clear()
        }
    }

    /**
     * Local alignment refinement: for each frame after the first, search
     * small yaw/pitch corrections (coarse-to-fine) minimizing mean absolute
     * luminance difference against the already-placed frames in the overlap.
     * This absorbs compass/gyro bias and small hand rotation between the
     * pose sample and the shutter.
     */
    private fun refineAlignment(frames: List<LoadedFrame>, isCancelled: () -> Boolean) {
        // Sample directions on a coarse equirect grid once.
        val sampleDirs = ArrayList<PhotosphereMath.Vec3>()
        var yaw = 0.0
        while (yaw < 360.0) {
            var pitch = -80.0
            while (pitch <= 80.0) {
                sampleDirs += PhotosphereMath.direction(yaw, pitch)
                pitch += 4.0
            }
            yaw += 4.0
        }
        fun luminance(frame: LoadedFrame, dir: PhotosphereMath.Vec3, basis: PhotosphereMath.CameraBasis): Double? {
            val uv = PhotosphereMath.projectToFrame(dir, basis, frame.tanHalfFovX, frame.tanHalfFovY) ?: return null
            if (PhotosphereMath.blendWeight(uv.first, uv.second) < 0.25) return null
            val c = frame.sample(uv.first, uv.second)
            return 0.299 * ((c shr 16) and 0xFF) + 0.587 * ((c shr 8) and 0xFF) + 0.114 * (c and 0xFF)
        }
        for (i in 1 until frames.size) {
            if (isCancelled()) return
            val frame = frames[i]
            var bestYaw = 0.0
            var bestPitch = 0.0
            var step = 2.0
            while (step >= 0.24) {
                var improved = true
                var guard = 0
                while (improved && guard++ < 8) {
                    improved = false
                    val candidates = listOf(
                        bestYaw + step to bestPitch, bestYaw - step to bestPitch,
                        bestYaw to bestPitch + step, bestYaw to bestPitch - step
                    )
                    val baseCost = overlapCost(frames, i, sampleDirs, bestYaw, bestPitch, ::luminance)
                    for ((cy, cp) in candidates) {
                        if (abs(cy) > 6.0 || abs(cp) > 6.0) continue
                        val cost = overlapCost(frames, i, sampleDirs, cy, cp, ::luminance)
                        if (cost < baseCost - 0.05) {
                            bestYaw = cy; bestPitch = cp; improved = true; break
                        }
                    }
                }
                step /= 2.0
            }
            if (bestYaw != 0.0 || bestPitch != 0.0) {
                frame.basis = frame.basis.corrected(bestYaw, bestPitch)
            }
        }
    }

    private fun overlapCost(
        frames: List<LoadedFrame>,
        index: Int,
        sampleDirs: List<PhotosphereMath.Vec3>,
        yawCorr: Double,
        pitchCorr: Double,
        luminance: (LoadedFrame, PhotosphereMath.Vec3, PhotosphereMath.CameraBasis) -> Double?
    ): Double {
        val frame = frames[index]
        val basis = frame.basis.corrected(yawCorr, pitchCorr)
        var sum = 0.0
        var count = 0
        for (dir in sampleDirs) {
            val mine = luminance(frame, dir, basis) ?: continue
            var refSum = 0.0
            var refCount = 0
            for (j in 0 until index) {
                val ref = luminance(frames[j], dir, frames[j].basis) ?: continue
                refSum += ref; refCount++
            }
            if (refCount == 0) continue
            sum += abs(mine - refSum / refCount)
            count++
        }
        return if (count < 12) Double.MAX_VALUE else sum / count
    }

    /** Per-frame RGB gains from overlap medians against earlier frames. */
    private fun solveGains(frames: List<LoadedFrame>) {
        val sampleDirs = ArrayList<PhotosphereMath.Vec3>()
        var yaw = 0.0
        while (yaw < 360.0) {
            var pitch = -75.0
            while (pitch <= 75.0) {
                sampleDirs += PhotosphereMath.direction(yaw, pitch)
                pitch += 3.0
            }
            yaw += 3.0
        }
        fun rgb(frame: LoadedFrame, dir: PhotosphereMath.Vec3): IntArray? {
            val uv = PhotosphereMath.projectToFrame(dir, frame.basis, frame.tanHalfFovX, frame.tanHalfFovY) ?: return null
            if (PhotosphereMath.blendWeight(uv.first, uv.second) < 0.3) return null
            val c = frame.sample(uv.first, uv.second)
            return intArrayOf((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)
        }
        for (i in 1 until frames.size) {
            val ratios = Array(3) { ArrayList<Double>() }
            for (dir in sampleDirs) {
                val mine = rgb(frames[i], dir) ?: continue
                var ref: IntArray? = null
                for (j in 0 until i) {
                    val r = rgb(frames[j], dir) ?: continue
                    ref = intArrayOf(
                        (r[0] * frames[j].gainR).toInt(),
                        (r[1] * frames[j].gainG).toInt(),
                        (r[2] * frames[j].gainB).toInt()
                    )
                    break
                }
                if (ref == null) continue
                for (ch in 0..2) {
                    if (mine[ch] > 24 && ref[ch] > 24) ratios[ch] += ref[ch].toDouble() / mine[ch]
                }
            }
            val gains = DoubleArray(3) { ch ->
                val list = ratios[ch].sorted()
                if (list.size < 12) 1.0 else list[list.size / 2].coerceIn(0.65, 1.55)
            }
            frames[i].gainR = gains[0]; frames[i].gainG = gains[1]; frames[i].gainB = gains[2]
        }
    }

    private fun decodeDownscaled(file: File, maxWidth: Int, rotationDeg: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxWidth) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        var bmp = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        if (rotationDeg != 0) {
            val matrix = Matrix().apply { postRotate(rotationDeg.toFloat()) }
            val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
            if (rotated !== bmp) bmp.recycle()
            bmp = rotated
        }
        if (bmp.width > maxWidth) {
            val scale = maxWidth.toFloat() / bmp.width
            val scaled = Bitmap.createScaledBitmap(
                bmp, maxWidth, max(1, (bmp.height * scale).toInt()), true
            )
            if (scaled !== bmp) bmp.recycle()
            bmp = scaled
        }
        return bmp
    }

    private fun saveToGallery(context: Context, jpeg: ByteArray, filePrefix: String): Uri? {
        val name = "${filePrefix}_PANO_${System.currentTimeMillis()}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/Camera")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            // A null stream is a failed save, not an empty panorama.
            val output = resolver.openOutputStream(uri)
                ?: throw IllegalStateException("Could not open photosphere output")
            output.use { it.write(jpeg) }
            if (Build.VERSION.SDK_INT >= 29) {
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            uri
        } catch (error: Exception) {
            AppLog.e("PhotosphereStitcher", "Could not save photosphere", error)
            try { resolver.delete(uri, null, null) } catch (_: Exception) {}
            null
        }
    }

    /** Angular RMS helper kept for diagnostics/tests of pose quality. */
    fun poseSpreadDeg(frames: List<FrameInput>): Double {
        if (frames.size < 2) return 0.0
        var sum = 0.0
        for (f in frames) {
            val (yaw, pitch) = f.basis.yawPitch()
            sum += (yaw - f.targetYawDeg).let { d ->
                val wrapped = ((d + 540.0) % 360.0) - 180.0
                wrapped * wrapped
            } + (pitch - f.targetPitchDeg) * (pitch - f.targetPitchDeg)
        }
        return sqrt(sum / frames.size)
    }
}
