package it.frafol.camera

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import it.frafol.camera.AppLog as Log
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.FloatBuffer
import java.security.MessageDigest

/**
 * Monocular relative-disparity estimation for Cinematic depth of field.
 *
 * Model: Depth Anything V2 Small, quantized ONNX. Only the Small
 * weights are Apache-2.0; Base/Large/Giant are CC-BY-NC-4.0 and are
 * deliberately not used. The file is downloaded on first Cinematic
 * use, pinned by revision, byte size and SHA-256, verified before
 * use and cached for offline renders. It is never bundled in the APK.
 *
 * Providers are benchmarked on the device (NNAPI, XNNPACK, CPU) with
 * warmup discarded, exactly like the matte models: ORT Android has
 * no GPU execution provider in 1.19.2, and NNAPI may dispatch to
 * GPU/NPU or fall back per-op depending on the driver, so the log
 * names the provider that actually ran.
 */
class CinematicDepth(context: Context) {
    enum class State { NOT_STARTED, DOWNLOADING, READY, FAILED }

    data class Result(
        val disparity: FloatArray,
        val width: Int,
        val height: Int,
        val preprocessMs: Float,
        val inferenceMs: Float,
        val provider: String
    )

    private val appContext = context.applicationContext
    @Volatile var state: State = State.NOT_STARTED
        private set
    @Volatile var providerName: String = ""
        private set
    @Volatile var lastError: String? = null
        private set

    val downloadPercent: Int get() = sharedDownloadPercent

    private var session: OrtSession? = null
    private var sessionOptions: OrtSession.SessionOptions? = null
    private var providerIndex = 0
    private var benchmarking = true
    private var warmupDone = false
    private var trialRuns = 0
    private var trialMs = 0f
    private var bestProviderIndex = -1
    private var bestProviderMs = Float.MAX_VALUE
    @Volatile private var closed = false
    @Volatile private var nextRetryMs = 0L
    private var inputData = FloatArray(0)
    private var pixels = IntArray(0)

    private fun modelFile(): File =
        File(File(appContext.filesDir, "cinematic_models").apply { mkdirs() }, MODEL_FILE)

    private fun verified(file: File): Boolean =
        verificationCache.verified(file, MODEL_BYTES, MODEL_SHA256)

    fun prefetch() {
        desiredFile()
    }

    private fun desiredFile(): File? {
        val file = modelFile()
        if (verified(file)) {
            if (state == State.NOT_STARTED) state = State.READY
            return file
        }
        if (SystemClock.elapsedRealtime() >= sharedFailedUntilMs) {
            downloadAsync(file)
        }
        return null
    }

    private fun downloadAsync(file: File) {
        if (closed) return
        synchronized(downloadLock) {
            if (!downloadsInProgress.add(MODEL_FILE)) return
        }
        if (state != State.READY) state = State.DOWNLOADING
        sharedDownloadPercent = 0
        Log.i(TAG, "depth model download started bytes=$MODEL_BYTES")
        Thread({
            var conn: HttpURLConnection? = null
            val part = File(file.parentFile, "$MODEL_FILE.part")
            try {
                conn = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 60_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "CameraEdge")
                }
                if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
                var got = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(part).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read < 0) break
                            got += read
                            if (got > MODEL_BYTES) error("depth model larger than pinned size")
                            sharedDownloadPercent =
                                (got * 100L / MODEL_BYTES).toInt().coerceIn(0, 100)
                            out.write(buf, 0, read)
                        }
                    }
                }
                if (!verified(part)) error("depth model SHA-256 mismatch")
                if (file.exists()) file.delete()
                if (!part.renameTo(file)) error("depth model rename failed")
                sharedDownloadPercent = -1
                lastError = null
                sharedLastError = null
                state = State.READY
                Log.i(TAG, "depth model ready bytes=$MODEL_BYTES")
            } catch (e: Throwable) {
                Log.w(TAG, "depth model download failed", e)
                sharedDownloadPercent = -1
                lastError = e.message ?: e.javaClass.simpleName
                sharedLastError = lastError
                part.delete()
                if (!closed) {
                    sharedFailedUntilMs =
                        SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
                    if (session == null) {
                        state = State.FAILED
                        nextRetryMs = sharedFailedUntilMs
                    }
                }
            } finally {
                conn?.disconnect()
                synchronized(downloadLock) {
                    downloadsInProgress.remove(MODEL_FILE)
                }
            }
        }, "CinematicDepthDownload").apply { isDaemon = true; start() }
    }

    fun ensureReadyBlocking(
        timeoutMs: Long = 180_000L,
        cancelled: () -> Boolean = { false },
        onProgress: (State, Int) -> Unit = { _, _ -> }
    ): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!closed && !cancelled() &&
            SystemClock.elapsedRealtime() < deadline
        ) {
            if (ensureSession() != null) return true
            onProgress(state, downloadPercent)
            try {
                Thread.sleep(200L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return false
    }

    private fun createSession(file: File, provider: String): OrtSession {
        val cores = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(if (provider == PROVIDER_XNNPACK) 1 else cores)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            when (provider) {
                PROVIDER_NNAPI -> addNnapi()
                PROVIDER_XNNPACK -> addXnnpack(
                    mapOf("intra_op_num_threads" to cores.toString())
                )
            }
        }
        return try {
            OrtEnvironment.getEnvironment()
                .createSession(file.absolutePath, options)
                .also { sessionOptions = options }
        } catch (e: Throwable) {
            try { options.close() } catch (_: Throwable) {}
            throw e
        }
    }

    private fun ensureSession(): OrtSession? {
        session?.let { return it }
        val file = desiredFile()
        if (file == null) {
            if (state != State.DOWNLOADING) state = State.DOWNLOADING
            return null
        }
        if (SystemClock.elapsedRealtime() < nextRetryMs) return null
        if (providerIndex !in PROVIDERS.indices) providerIndex = 0
        while (providerIndex in PROVIDERS.indices) {
            val provider = PROVIDERS[providerIndex]
            try {
                val created = createSession(file, provider)
                session = created
                providerName = provider
                state = State.READY
                trialRuns = 0
                trialMs = 0f
                warmupDone = false
                Log.i(TAG, "depth model=$MODEL_NAME provider=$provider")
                return created
            } catch (e: Throwable) {
                Log.w(TAG, "depth $provider init failed", e)
                providerIndex++
            }
        }
        state = State.FAILED
        nextRetryMs = SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
        return null
    }

    private fun resetSession() {
        try { session?.close() } catch (_: Throwable) {}
        session = null
        try { sessionOptions?.close() } catch (_: Throwable) {}
        sessionOptions = null
        providerName = ""
    }

    /**
     * Relative disparity for [src], aspect preserved. Input sides are
     * multiples of 14 (ViT patch size); the frame is letterboxed, not
     * stretched, and the output is cropped back to the content rect.
     * Returns null while downloading or on failure: callers fall back
     * to the labelled synthetic depth, never to a stale frame.
     */
    fun estimate(src: Bitmap): Result? {
        if (closed) return null
        var sess = ensureSession() ?: return null
        while (true) {
            try {
                val result = runOnce(sess, src)
                if (result != null) noteProviderTiming(result.inferenceMs)
                return result
            } catch (e: Throwable) {
                val failed = providerName
                Log.w(TAG, "depth inference failed provider=$failed", e)
                resetSession()
                val next = PROVIDERS.indexOf(failed) + 1
                if (next !in PROVIDERS.indices) {
                    state = State.FAILED
                    nextRetryMs = SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
                    return null
                }
                providerIndex = next
                benchmarking = false
                val file = desiredFile() ?: return null
                sess = try {
                    createSession(file, PROVIDERS[next]).also {
                        session = it
                        providerName = PROVIDERS[next]
                    }
                } catch (retry: Throwable) {
                    Log.w(TAG, "depth ${PROVIDERS[next]} init failed", retry)
                    state = State.FAILED
                    nextRetryMs = SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
                    return null
                }
            }
        }
    }

    private fun runOnce(sess: OrtSession, src: Bitmap): Result? {
        val (inW, inH) = CinematicRedesign.aspectModelSize(
            src.width, src.height, MODEL_LONG_SIDE,
            multiple = 14, minShortSide = 126
        )
        val box = CinematicRedesign.letterbox(src.width, src.height, inW, inH)
        val plane = inW * inH
        if (pixels.size < plane) {
            pixels = IntArray(plane)
            inputData = FloatArray(3 * plane)
        }
        val preprocessStart = SystemClock.elapsedRealtimeNanos()
        // Letterbox: scale into the content rect, pad with ImageNet
        // mean colour so padded texels normalise to ~0.
        val scaled = Bitmap.createScaledBitmap(
            src, box.content.width, box.content.height, true
        )
        val contentPixels = IntArray(box.content.width * box.content.height)
        try {
            scaled.getPixels(
                contentPixels, 0, box.content.width,
                0, 0, box.content.width, box.content.height
            )
        } finally {
            scaled.recycle()
        }
        for (i in 0 until plane) {
            inputData[i] = 0f
            inputData[plane + i] = 0f
            inputData[2 * plane + i] = 0f
        }
        for (y in 0 until box.content.height) {
            for (x in 0 until box.content.width) {
                val c = contentPixels[y * box.content.width + x]
                val i = (box.content.top + y) * inW + box.content.left + x
                inputData[i] =
                    (((c shr 16) and 0xFF) / 255f - MEAN_R) / STD_R
                inputData[plane + i] =
                    (((c shr 8) and 0xFF) / 255f - MEAN_G) / STD_G
                inputData[2 * plane + i] =
                    ((c and 0xFF) / 255f - MEAN_B) / STD_B
            }
        }
        val preprocessMs =
            (SystemClock.elapsedRealtimeNanos() - preprocessStart) / 1_000_000f
        val inferenceStart = SystemClock.elapsedRealtimeNanos()
        val inputName = sess.inputNames.iterator().next()
        val outputName = sess.outputNames.iterator().next()
        val tensor = OnnxTensor.createTensor(
            OrtEnvironment.getEnvironment(),
            FloatBuffer.wrap(inputData, 0, 3 * plane),
            longArrayOf(1, 3, inH.toLong(), inW.toLong())
        )
        val raw: FloatArray
        try {
            sess.run(mapOf(inputName to tensor), setOf(outputName)).use { result ->
                val out = result[0] as OnnxTensor
                val buffer = out.floatBuffer
                if (buffer.remaining() < plane) {
                    Log.w(
                        TAG,
                        "depth output ${buffer.remaining()} values, expected $plane"
                    )
                    return null
                }
                raw = FloatArray(plane)
                buffer.get(raw, 0, plane)
            }
        } finally {
            tensor.close()
        }
        val inferenceMs =
            (SystemClock.elapsedRealtimeNanos() - inferenceStart) / 1_000_000f
        val cropped = CinematicRedesign.cropPlane(raw, inW, inH, box.content)
        return Result(
            cropped, box.content.width, box.content.height,
            preprocessMs, inferenceMs, providerName
        )
    }

    private fun noteProviderTiming(inferenceMs: Float) {
        if (!benchmarking) return
        if (!warmupDone) {
            warmupDone = true
            return
        }
        trialRuns++
        trialMs += inferenceMs
        if (trialRuns < TRIAL_RUNS) return
        val avg = trialMs / trialRuns
        Log.i(
            TAG,
            "depth provider ${PROVIDERS[providerIndex]} " +
                "avgInferenceMs=%.1f".format(java.util.Locale.US, avg)
        )
        if (avg < bestProviderMs) {
            bestProviderMs = avg
            bestProviderIndex = providerIndex
        }
        val next = providerIndex + 1
        when {
            next in PROVIDERS.indices -> switchProvider(next)
            else -> {
                benchmarking = false
                if (bestProviderIndex in PROVIDERS.indices &&
                    bestProviderIndex != providerIndex
                ) {
                    switchProvider(bestProviderIndex)
                }
            }
        }
    }

    private fun switchProvider(index: Int) {
        resetSession()
        providerIndex = index
        trialRuns = 0
        trialMs = 0f
        warmupDone = false
        val file = desiredFile()
        if (file == null) {
            benchmarking = false
            return
        }
        try {
            session = createSession(file, PROVIDERS[index])
            providerName = PROVIDERS[index]
            Log.i(TAG, "depth model=$MODEL_NAME provider=${PROVIDERS[index]}")
        } catch (e: Throwable) {
            Log.w(TAG, "depth ${PROVIDERS[index]} init failed", e)
            benchmarking = false
            state = State.FAILED
            nextRetryMs = SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
        }
    }

    fun close() {
        closed = true
        resetSession()
    }

    companion object {
        private const val TAG = "CinematicDepth"
        private val verificationCache = ModelVerificationCache { file ->
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        digest.update(buf, 0, read)
                    }
                }
                digest.digest().joinToString("") { "%02x".format(it) }
            } catch (_: Throwable) {
                null
            }
        }
        private val downloadLock = Object()
        private val downloadsInProgress = HashSet<String>()
        @Volatile private var sharedFailedUntilMs = 0L
        @Volatile private var sharedDownloadPercent = -1
        @Volatile private var sharedLastError: String? = null

        fun clearDownloadBackoff() {
            sharedFailedUntilMs = 0L
            sharedLastError = null
        }

        private const val RETRY_BACKOFF_MS = 30_000L
        private const val TRIAL_RUNS = 3
        private const val PROVIDER_NNAPI = "NNAPI"
        private const val PROVIDER_XNNPACK = "XNNPACK"
        private const val PROVIDER_CPU = "CPU"
        private val PROVIDERS =
            listOf(PROVIDER_NNAPI, PROVIDER_XNNPACK, PROVIDER_CPU)
        private const val MEAN_R = 0.485f
        private const val MEAN_G = 0.456f
        private const val MEAN_B = 0.406f
        private const val STD_R = 0.229f
        private const val STD_G = 0.224f
        private const val STD_B = 0.225f

        const val MODEL_LONG_SIDE = 392
        const val MODEL_NAME = "DepthAnythingV2SmallQuantized"
        const val MODEL_FILE = "depth_anything_v2_small_quantized.onnx"
        const val MODEL_BYTES = 27_258_801L
        const val MODEL_SHA256 =
            "fcf51f1b230362b28690bb9d1809bf0431f29cad20534e3f589bd7285547f20d"
        const val MODEL_URL =
            "https://huggingface.co/onnx-community/" +
                "depth-anything-v2-small/resolve/" +
                "4472b7362082ad9968fee890ca0f1e5aca36b93d/" +
                "onnx/model_quantized.onnx"
    }
}
