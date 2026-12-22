package it.frafol.camera

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.SystemClock
import it.frafol.camera.AppLog as Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.zip.ZipInputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Optional on-device NAFNet denoiser. The package is downloaded only after the user enables it. */
object NeuralPhotoDenoiser {
    private const val TAG = "NeuralPhotoDenoiser"
    private const val MODEL_URL = "https://huggingface.co/strangelab/NAFNet-Compact-Darktable/resolve/39773b296f706e947cd2aaabd36bd481cce1a485/denoise-nafnet-compact.dtmodel"
    private const val PACKAGE_BYTES = 54_037_371L
    private const val PACKAGE_SHA256 = "8e6b3e05cb4e99b48aae465b8d0039dd7a769c57483df23a209ee7c50e3af206"
    private const val MODEL_BYTES = 59_319_913L
    private const val MODEL_SHA256 = "d6e3fa110adf9df27b3aae29c1dbecaf2943ff22d0f4c66dc78fe2fe04270390"
    private const val TILE = 768
    private const val OVERLAP = 64
    private const val CORE = TILE - OVERLAP * 2
    private const val MAX_NEURAL_TILES = 40
    // Bound per-provider work; CPU fallback uses fewer tiles and restores only low-frequency
    // correction over the original full-resolution detail.
    private const val MAX_CPU_TILES = 8
    private const val MAX_INFERENCE_MS = 90_000L
    private const val MAX_SESSION_INIT_MS = 20_000L
    private const val MAX_TILE_INFERENCE_MS = 15_000L
    private const val MAX_CPU_INFERENCE_MS = 90_000L
    private const val MAX_CPU_SESSION_INIT_MS = 45_000L
    private const val MAX_CPU_TILE_INFERENCE_MS = 30_000L

    /** -1 idle/ready, 0..99 downloading, 100 ready, 101 failed. */
    var downloadProgress by mutableIntStateOf(-1)
        private set

    private val lock = Any()
    // Keep provider queues independent: some NNAPI drivers never return from a native call,
    // but that must not prevent a bounded CPU retry from running on its own worker.
    private val nnapiExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "nafnet-nnapi").apply { isDaemon = true }
    }
    private val cpuExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "nafnet-cpu").apply { isDaemon = true }
    }
    @Volatile private var downloading = false
    @Volatile private var activeSession: OrtSession? = null
    @Volatile private var activeSessionUsesNnapi = false
    @Volatile private var forceCpu = false
    @Volatile private var nnapiDisabledForProcess = false
    @Volatile private var cpuInferenceDisabledForProcess = false
    @Volatile private var nnapiCallTimedOut = false
    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }

    private fun modelFile(context: Context) = File(context.applicationContext.filesDir, "photo_ai/nafnet.onnx")

    fun isReady(context: Context): Boolean {
        val file = modelFile(context)
        return file.isFile && file.length() == MODEL_BYTES
    }

    /** Downloads a pinned, SHA-256 checked MIT model package on a background thread. */
    fun startDownloadIfNeeded(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            if (isReady(app)) { downloadProgress = 100; return }
            if (downloading) return
            downloading = true
            downloadProgress = 0
        }
        Thread({
            val dir = File(app.filesDir, "photo_ai").apply { mkdirs() }
            val archive = File(dir, "nafnet.dtmodel.part")
            val modelPart = File(dir, "nafnet.onnx.part")
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 45_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "CameraEdge/NAFNet")
                }
                if (connection.responseCode !in 200..299) error("Model download HTTP ${connection.responseCode}")
                val digest = MessageDigest.getInstance("SHA-256")
                connection.inputStream.use { input ->
                    FileOutputStream(archive).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        var lastReported = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            digest.update(buffer, 0, count)
                            total += count
                            if (total - lastReported >= 512 * 1024) {
                                downloadProgress = ((total * 100L) / PACKAGE_BYTES).toInt().coerceIn(0, 99)
                                lastReported = total
                            }
                        }
                    }
                }
                if (archive.length() != PACKAGE_BYTES || digest.digest().toHex() != PACKAGE_SHA256) {
                    error("Downloaded AI model failed integrity check")
                }

                val modelDigest = MessageDigest.getInstance("SHA-256")
                var found = false
                ZipInputStream(BufferedInputStream(FileInputStream(archive))).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        if (!entry.isDirectory && entry.name.endsWith("/model.onnx")) {
                            FileOutputStream(modelPart).use { output ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    val count = zip.read(buffer)
                                    if (count < 0) break
                                    output.write(buffer, 0, count)
                                    modelDigest.update(buffer, 0, count)
                                }
                            }
                            found = true
                            break
                        }
                        zip.closeEntry()
                    }
                }
                if (!found || modelPart.length() != MODEL_BYTES || modelDigest.digest().toHex() != MODEL_SHA256) {
                    error("AI model package is incomplete")
                }
                val target = modelFile(app)
                if (target.exists()) target.delete()
                if (!modelPart.renameTo(target)) error("Could not install AI model")
                archive.delete()
                downloadProgress = 100
            } catch (t: Throwable) {
                Log.w(TAG, "AI model download or install failed", t)
                archive.delete()
                modelPart.delete()
                downloadProgress = 101
            } finally {
                connection?.disconnect()
                synchronized(lock) { downloading = false }
            }
        }, "nafnet-model-download").apply { isDaemon = true; start() }
    }

    /** Returns true only after every tile has been denoised successfully. [bitmap] stays intact on failure. */
    fun denoiseInPlace(context: Context, bitmap: Bitmap, strength: Float, subjectMask: FloatArray?): Boolean {
        val startedAtMs = SystemClock.elapsedRealtime()
        val fullWidth = bitmap.width
        val fullHeight = bitmap.height
        if (nnapiDisabledForProcess && cpuInferenceDisabledForProcess) {
            Log.w(TAG, "AI unavailable for this app process after provider timeouts; standard denoise will be used")
            return false
        }
        if (!isReady(context)) {
            Log.i(TAG, "AI model is not ready; standard denoise will be used while download starts")
            startDownloadIfNeeded(context)
            return false
        }
        val fullTileCount = tileCount(fullWidth, fullHeight)
        var session = getSession(context) ?: return false
        val providerUsesNnapi = activeSessionUsesNnapi
        var workingBitmap = bitmap
        var resultBitmap: Bitmap? = null
        try {
            val maxWorkingTiles = if (providerUsesNnapi) MAX_NEURAL_TILES else MAX_CPU_TILES
            if (fullTileCount > maxWorkingTiles) {
                workingBitmap = createBoundedWorkingBitmap(bitmap, maxWorkingTiles)
                    ?: run {
                        Log.w(TAG, "Could not create bounded AI input; standard denoise will be used")
                        return false
                    }
                Log.i(TAG, "AI input scaled ${fullWidth}x${fullHeight} -> ${workingBitmap.width}x${workingBitmap.height} to fit the $maxWorkingTiles-tile budget")
            }
            val w = workingBitmap.width
            val h = workingBitmap.height
            val tileCount = tileCount(w, h)
            if (!providerUsesNnapi && tileCount > MAX_CPU_TILES) {
                Log.i(TAG, "Skipping CPU AI for $tileCount tiles; standard denoise will be used")
                return false
            }
            val inferenceBudgetMs = if (providerUsesNnapi) MAX_INFERENCE_MS else MAX_CPU_INFERENCE_MS
            val tileBudgetMs = if (providerUsesNnapi) MAX_TILE_INFERENCE_MS else MAX_CPU_TILE_INFERENCE_MS
            Log.i(TAG, "AI denoise started size=${w}x$h original=${fullWidth}x${fullHeight} tiles=$tileCount provider=${if (providerUsesNnapi) "NNAPI" else "CPU"}")
            PhotoProcessingMonitor.tileProgress(0, tileCount)
            // Write all output to a temporary bitmap; only copy it back after every inference succeeds.
            val outputBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            resultBitmap = outputBitmap
            val inputName = session.inputNames.firstOrNull() ?: return false
            val outputName = session.outputNames.firstOrNull() ?: return false
            val pixels = TILE * TILE
            val input = FloatArray(3 * pixels)
            val row = IntArray(TILE)
            val blendRow = IntArray(CORE)
            val originalRow = IntArray(CORE)
            val baseBlend = if (providerUsesNnapi) {
                (0.30f + 0.25f * strength.coerceIn(0.2f, 1.8f)).coerceIn(0.35f, 0.72f)
            } else {
                // CPU runs on the reduced image and returns only a low-frequency correction;
                // blend it strongly enough to make denoising visible while retaining full-res detail.
                (0.48f + 0.22f * strength.coerceIn(0.2f, 1.8f)).coerceIn(0.55f, 0.76f)
            }

            var completedTiles = 0
            for (coreY in 0 until h step CORE) {
                val tileY = coreY - OVERLAP
                val coreH = min(CORE, h - coreY)
                for (coreX in 0 until w step CORE) {
                    if (SystemClock.elapsedRealtime() - startedAtMs > inferenceBudgetMs) {
                        Log.i(TAG, "AI time budget reached; standard denoise will be used")
                        return false
                    }
                    val tileX = coreX - OVERLAP
                    val coreW = min(CORE, w - coreX)
                    val validLeft = max(0, tileX)
                    val validRight = min(w, tileX + TILE)
                    val leftPad = validLeft - tileX
                    val rightPadStart = validRight - tileX
                    val validWidth = (validRight - validLeft).coerceAtLeast(0)
                    for (ty in 0 until TILE) {
                        val imageY = (tileY + ty).coerceIn(0, h - 1)
                        if (validWidth > 0) {
                            workingBitmap.getPixels(row, leftPad, TILE, validLeft, imageY, validWidth, 1)
                            for (x in 0 until leftPad) row[x] = row[leftPad]
                            for (x in rightPadStart until TILE) row[x] = row[rightPadStart - 1]
                        } else {
                            workingBitmap.getPixels(row, 0, TILE, (tileX).coerceIn(0, w - 1), imageY, 1, 1)
                            for (x in 1 until TILE) row[x] = row[0]
                        }
                        val base = ty * TILE
                        for (x in 0 until TILE) {
                            val p = row[x]
                            input[base + x] = ((p shr 16) and 255) / 255f
                            input[pixels + base + x] = ((p shr 8) and 255) / 255f
                            input[2 * pixels + base + x] = (p and 255) / 255f
                        }
                    }

                    val tileStartedAtMs = SystemClock.elapsedRealtime()
                    Log.d(TAG, "tile ${completedTiles + 1}/$tileCount inference started")
                    var outputPixels = runBoundedNativeCall("tile ${completedTiles + 1}/$tileCount inference", tileBudgetMs, providerUsesNnapi) {
                        runTile(session, inputName, outputName, input)
                    }
                    if (outputPixels == null && activeSessionUsesNnapi) {
                        // Some vendor drivers reject or stall on valid model operators. CPU has a
                        // separate worker, so a timed-out NNAPI call cannot starve this retry.
                        session = getCpuFallbackSession(context) ?: return false
                        if (tileCount > MAX_CPU_TILES) {
                            // Restart on a smaller CPU input so fallback is possible at any photo size.
                            val cpuReference = createBoundedWorkingBitmap(bitmap, MAX_CPU_TILES) ?: return false
                            val cpuInput = try { cpuReference.copy(Bitmap.Config.ARGB_8888, true) } catch (_: Throwable) { null }
                            if (cpuInput == null) {
                                cpuReference.recycle()
                                return false
                            }
                            val cpuSucceeded = denoiseInPlace(context, cpuInput, strength, subjectMask)
                            if (cpuSucceeded) applyLowResolutionCorrection(bitmap, cpuReference, cpuInput)
                            try { cpuReference.recycle() } catch (_: Throwable) {}
                            try { cpuInput.recycle() } catch (_: Throwable) {}
                            return cpuSucceeded
                        }
                        outputPixels = runBoundedNativeCall("CPU tile ${completedTiles + 1}/$tileCount inference", MAX_CPU_TILE_INFERENCE_MS, useNnapi = false) {
                            runTile(session, inputName, outputName, input)
                        }
                    }
                    if (outputPixels == null) return false
                    completedTiles++
                    PhotoProcessingMonitor.tileProgress(completedTiles, tileCount)
                    Log.d(TAG, "tile $completedTiles/$tileCount inference finished in ${SystemClock.elapsedRealtime() - tileStartedAtMs} ms")
                    if (SystemClock.elapsedRealtime() - startedAtMs > inferenceBudgetMs) {
                        Log.i(TAG, "AI time budget reached; standard denoise will be used")
                        return false
                    }
                    for (dy in 0 until coreH) {
                        val imageY = coreY + dy
                        val modelY = dy + OVERLAP
                        workingBitmap.getPixels(originalRow, 0, coreW, coreX, imageY, coreW, 1)
                        for (dx in 0 until coreW) {
                            val imageX = coreX + dx
                            val modelX = dx + OVERLAP
                            val modelIndex = modelY * TILE + modelX
                            val p = originalRow[dx]
                            val subject = if (subjectMask != null && subjectMask.isNotEmpty()) {
                                val mx = (imageX.toLong() * 320L / w).toInt().coerceIn(0, 319)
                                val my = (imageY.toLong() * 320L / h).toInt().coerceIn(0, 319)
                                subjectMask[my * 320 + mx].coerceIn(0f, 1f)
                            } else 0f
                            val mix = baseBlend * (1f - 0.30f * subject)
                            val r = blend((p shr 16) and 255, outputPixels[modelIndex], mix)
                            val g = blend((p shr 8) and 255, outputPixels[pixels + modelIndex], mix)
                            val b = blend(p and 255, outputPixels[2 * pixels + modelIndex], mix)
                            blendRow[dx] = (p and -0x1000000) or (r shl 16) or (g shl 8) or b
                        }
                        outputBitmap.setPixels(blendRow, 0, coreW, coreX, imageY, coreW, 1)
                    }
                }
            }
            if (workingBitmap === bitmap) {
                Canvas(bitmap).drawBitmap(outputBitmap, 0f, 0f, null)
            } else {
                applyLowResolutionCorrection(bitmap, workingBitmap, outputBitmap)
                Log.i(TAG, "CPU AI low-frequency correction applied at original ${fullWidth}x${fullHeight} resolution")
            }
            Log.i(TAG, "AI denoise completed tiles=$completedTiles elapsed=${SystemClock.elapsedRealtime() - startedAtMs} ms")
            return true
        } catch (t: Throwable) {
            Log.w(TAG, "AI denoise failed; standard filter will be used", t)
            return false
        } finally {
            resultBitmap?.recycle()
            if (workingBitmap !== bitmap) workingBitmap.recycle()
        }
    }

    private fun runTile(session: OrtSession, inputName: String, outputName: String, input: FloatArray): FloatArray? {
        var tensor: OnnxTensor? = null
        var result: OrtSession.Result? = null
        return try {
            tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, TILE.toLong(), TILE.toLong()))
            result = session.run(mapOf(inputName to tensor), setOf(outputName))
            val output = result[0] as? OnnxTensor ?: return null
            val buffer = output.floatBuffer
            if (buffer.remaining() != 3 * TILE * TILE) return null
            FloatArray(buffer.remaining()).also { buffer.get(it) }
        } catch (t: Throwable) {
            Log.w(TAG, "AI tile inference failed", t)
            null
        } finally {
            try { result?.close() } catch (_: Throwable) {}
            try { tensor?.close() } catch (_: Throwable) {}
        }
    }

    private fun tileCount(width: Int, height: Int): Int =
        ((width + CORE - 1) / CORE) * ((height + CORE - 1) / CORE)

    private fun createBoundedWorkingBitmap(source: Bitmap, maxTiles: Int): Bitmap? {
        var scale = 1.0
        var width = source.width
        var height = source.height
        while (tileCount(width, height) > maxTiles && scale > 0.15) {
            scale *= 0.9
            width = (source.width * scale).roundToInt().coerceAtLeast(1)
            height = (source.height * scale).roundToInt().coerceAtLeast(1)
        }
        if (tileCount(width, height) > maxTiles) return null
        return try {
            Bitmap.createScaledBitmap(source, width, height, true)
        } catch (t: Throwable) {
            Log.w(TAG, "Could not downscale image for bounded inference", t)
            null
        }
    }

    /** Apply only the AI's low-frequency correction so full-resolution edges and texture remain. */
    private fun applyLowResolutionCorrection(original: Bitmap, lowResolution: Bitmap, denoised: Bitmap) {
        val fullWidth = original.width
        val fullHeight = original.height
        val lowWidth = lowResolution.width
        val lowHeight = lowResolution.height
        val pixelCount = lowWidth * lowHeight
        val correction = IntArray(pixelCount)
        val horizontal = IntArray(pixelCount)
        val sourceRow = IntArray(lowWidth)
        val denoisedRow = IntArray(lowWidth)

        // Bound and smooth the correction before scaling it up. This suppresses isolated model
        // speckles and tile seams that otherwise become rectangular patches in dark regions.
        for (y in 0 until lowHeight) {
            lowResolution.getPixels(sourceRow, 0, lowWidth, 0, y, lowWidth, 1)
            denoised.getPixels(denoisedRow, 0, lowWidth, 0, y, lowWidth, 1)
            val rowBase = y * lowWidth
            for (x in 0 until lowWidth) {
                val src = sourceRow[x]
                val clean = denoisedRow[x]
                val r = ((((clean shr 16) and 255) - ((src shr 16) and 255)).coerceIn(-20, 20) + 128)
                val g = ((((clean shr 8) and 255) - ((src shr 8) and 255)).coerceIn(-20, 20) + 128)
                val b = (((clean and 255) - (src and 255)).coerceIn(-20, 20) + 128)
                correction[rowBase + x] = (r shl 16) or (g shl 8) or b
            }
        }
        for (y in 0 until lowHeight) {
            val rowBase = y * lowWidth
            for (x in 0 until lowWidth) {
                val left = rowBase + max(0, x - 1)
                val center = rowBase + x
                val right = rowBase + min(lowWidth - 1, x + 1)
                val leftPixel = correction[left]
                val centerPixel = correction[center]
                val rightPixel = correction[right]
                val r = ((((leftPixel shr 16) and 255) + 2 * ((centerPixel shr 16) and 255) + ((rightPixel shr 16) and 255) + 2) / 4)
                val g = ((((leftPixel shr 8) and 255) + 2 * ((centerPixel shr 8) and 255) + ((rightPixel shr 8) and 255) + 2) / 4)
                val b = (((leftPixel and 255) + 2 * (centerPixel and 255) + (rightPixel and 255) + 2) / 4)
                horizontal[rowBase + x] = (r shl 16) or (g shl 8) or b
            }
        }
        // Reuse the first buffer for the vertical pass to keep peak memory bounded.
        for (y in 0 until lowHeight) {
            val rowBase = y * lowWidth
            val above = max(0, y - 1) * lowWidth
            val below = min(lowHeight - 1, y + 1) * lowWidth
            for (x in 0 until lowWidth) {
                val top = horizontal[above + x]
                val center = horizontal[rowBase + x]
                val bottom = horizontal[below + x]
                val r = ((((top shr 16) and 255) + 2 * ((center shr 16) and 255) + ((bottom shr 16) and 255) + 2) / 4)
                val g = ((((top shr 8) and 255) + 2 * ((center shr 8) and 255) + ((bottom shr 8) and 255) + 2) / 4)
                val b = (((top and 255) + 2 * (center and 255) + (bottom and 255) + 2) / 4)
                correction[rowBase + x] = (r shl 16) or (g shl 8) or b
            }
        }

        val correctionTop = IntArray(lowWidth)
        val correctionBottom = IntArray(lowWidth)
        val originalRow = IntArray(fullWidth)
        val resultRow = IntArray(fullWidth)

        for (y in 0 until fullHeight) {
            val sourceY = (((y + 0.5f) * lowHeight / fullHeight) - 0.5f).coerceIn(0f, (lowHeight - 1).toFloat())
            val y0 = sourceY.toInt()
            val y1 = min(y0 + 1, lowHeight - 1)
            val fy = sourceY - y0
            System.arraycopy(correction, y0 * lowWidth, correctionTop, 0, lowWidth)
            System.arraycopy(correction, y1 * lowWidth, correctionBottom, 0, lowWidth)
            original.getPixels(originalRow, 0, fullWidth, 0, y, fullWidth, 1)
            for (x in 0 until fullWidth) {
                val sourceX = (((x + 0.5f) * lowWidth / fullWidth) - 0.5f).coerceIn(0f, (lowWidth - 1).toFloat())
                val x0 = sourceX.toInt()
                val x1 = min(x0 + 1, lowWidth - 1)
                val fx = sourceX - x0
                val p = originalRow[x]
                val r = (((p shr 16) and 255) + sampleBilinear(correctionTop, correctionBottom, x0, x1, fx, fy, 16) - 128f).roundToInt().coerceIn(0, 255)
                val g = (((p shr 8) and 255) + sampleBilinear(correctionTop, correctionBottom, x0, x1, fx, fy, 8) - 128f).roundToInt().coerceIn(0, 255)
                val b = ((p and 255) + sampleBilinear(correctionTop, correctionBottom, x0, x1, fx, fy, 0) - 128f).roundToInt().coerceIn(0, 255)
                resultRow[x] = (p and -0x1000000) or (r shl 16) or (g shl 8) or b
            }
            original.setPixels(resultRow, 0, fullWidth, 0, y, fullWidth, 1)
        }
    }

    private fun sampleBilinear(
        top: IntArray,
        bottom: IntArray,
        x0: Int,
        x1: Int,
        fx: Float,
        fy: Float,
        shift: Int
    ): Float {
        val topValue = ((top[x0] shr shift) and 255) * (1f - fx) + ((top[x1] shr shift) and 255) * fx
        val bottomValue = ((bottom[x0] shr shift) and 255) * (1f - fx) + ((bottom[x1] shr shift) and 255) * fx
        return topValue * (1f - fy) + bottomValue * fy
    }

    private fun getSession(context: Context): OrtSession? = synchronized(lock) {
        activeSession?.let { return it }
        val file = modelFile(context)
        if (!isReady(context)) return null
        val knownNnapiHang = isKnownNnapiHangDevice()
        if (knownNnapiHang) {
            Log.i(TAG, "Motorola Edge 60 Pro NNAPI inference is unresponsive; using bounded CPU inference")
        }
        if (!forceCpu && !knownNnapiHang && !nnapiDisabledForProcess && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            createSession(file, useNnapi = true)?.let {
                activeSession = it
                activeSessionUsesNnapi = true
                return it
            }
        }
        createSession(file, useNnapi = false)?.let {
            activeSession = it
            activeSessionUsesNnapi = false
            return it
        }
        null
    }

    private fun isKnownNnapiHangDevice(): Boolean =
        Build.MANUFACTURER.equals("motorola", ignoreCase = true) &&
            Build.MODEL.contains("edge 60 pro", ignoreCase = true)

    private fun getCpuFallbackSession(context: Context): OrtSession? = synchronized(lock) {
        if (!activeSessionUsesNnapi) return activeSession
        // A timed-out driver may still be using its session on the NNAPI worker.
        if (!nnapiCallTimedOut) try { activeSession?.close() } catch (_: Throwable) {}
        activeSession = null
        activeSessionUsesNnapi = false
        forceCpu = true
        val file = modelFile(context)
        if (!isReady(context)) return null
        createSession(file, useNnapi = false)?.also { activeSession = it }
    }

    private fun createSession(file: File, useNnapi: Boolean): OrtSession? {
        val provider = if (useNnapi) "NNAPI" else "CPU"
        Log.i(TAG, "initializing NAFNet provider=$provider")
        val timeoutMs = if (useNnapi) MAX_SESSION_INIT_MS else MAX_CPU_SESSION_INIT_MS
        return runBoundedNativeCall("NAFNet $provider session initialization", timeoutMs, useNnapi) {
            val options = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(2, 4))
                setInterOpNumThreads(1)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                if (useNnapi) addNnapi()
            }
            try {
                env.createSession(file.absolutePath, options).also {
                    Log.i(TAG, "NAFNet session ready provider=$provider")
                }
            } finally {
                options.close()
            }
        }
    }

    /** Bounds native ONNX calls. A stuck NNAPI call disables only that provider; CPU runs on
     * a separate worker so the safe fallback remains available. */
    private fun <T> runBoundedNativeCall(label: String, timeoutMs: Long, useNnapi: Boolean, call: () -> T): T? {
        val providerDisabled = if (useNnapi) nnapiDisabledForProcess else cpuInferenceDisabledForProcess
        if (providerDisabled) return null
        val executor = if (useNnapi) nnapiExecutor else cpuExecutor
        val future = try {
            executor.submit<T> { call() }
        } catch (t: Throwable) {
            Log.w(TAG, "$label could not be queued", t)
            return null
        }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (t: TimeoutException) {
            if (useNnapi) {
                nnapiDisabledForProcess = true
                nnapiCallTimedOut = true
            } else {
                cpuInferenceDisabledForProcess = true
            }
            future.cancel(true)
            Log.e(TAG, "$label timed out after ${timeoutMs}ms; ${if (useNnapi) "switching to CPU" else "neural inference disabled until app restart"}", t)
            null
        } catch (t: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            Log.w(TAG, "$label was interrupted", t)
            null
        } catch (t: ExecutionException) {
            Log.w(TAG, "$label failed", t.cause ?: t)
            null
        } catch (t: Throwable) {
            future.cancel(true)
            Log.w(TAG, "$label failed", t)
            null
        }
    }

    private fun blend(original: Int, restored: Float, amount: Float): Int {
        val clean = if (restored.isFinite()) (restored * 255f).roundToInt().coerceIn(0, 255) else original
        return (original * (1f - amount) + clean * amount + 0.5f).toInt().coerceIn(0, 255)
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
