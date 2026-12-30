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
 * Person matting for Cinematic, downloaded on first use.
 *
 * Primary model is MODNet (Apache License 2.0), pinned by revision,
 * byte size and SHA-256. Offline tests on the user's own Cinematic
 * clips showed the previous MediaPipe Selfie model collapsing on
 * legs without a face in frame (holes, empty masks, fail-open sharp
 * room), while MODNet produced solid mattes with clean edges. MODNet
 * is 25.9 MB, so it is fetched only when Cinematic is first opened,
 * verified before use and cached for offline use; it is never bundled
 * in the APK. While it downloads (or if the download fails) the small
 * Selfie model is used when already cached / downloadable, so the
 * mode still works on first open; the engine holds/warps its mask
 * through weak results either way.
 *
 * MODNet input is RGB normalised to -1..1, NCHW, portrait 224x384 /
 * landscape 384x224 at full quality (multiples of 32, no square
 * stretch crushing legs); lower quality levels shrink the long side,
 * which is the real inference cost. Output is the raw matting alpha,
 * never min-max normalised. Selfie fallback input is 256x256 RGB
 * 0..1. Both run on the ONNX Runtime already shipped for
 * Portrait/Slow Motion. The offline stage times providers and keeps
 * the fastest; the preview stage never benchmarks on the mask thread
 * (provider trials/session switches stalled the 1 fps preview): it
 * uses XNNPACK, falling back to CPU only on failure.
 */
/**
 * SHA-256 verification cache keyed by file identity (path, length,
 * last-modified). Verification runs once per downloaded file, not
 * once per mask: re-hashing 25.9 MB on every inference call cost
 * hundreds of MB/s of hashing on the inference thread and alone
 * could keep the mask rate under target. A replaced file (different
 * length or mtime) is re-verified.
 */
internal class ModelVerificationCache(
    private val hashFile: (File) -> String?
) {
    private data class Entry(
        val length: Long,
        val lastModified: Long,
        val sha256: String,
        val verified: Boolean
    )

    private val entries = HashMap<String, Entry>()

    @Synchronized
    fun verified(file: File, expectedBytes: Long, expectedSha256: String): Boolean {
        if (!file.exists() || file.length() != expectedBytes) return false
        val key = file.absolutePath
        val cached = entries[key]
        if (cached != null && cached.length == file.length() &&
            cached.lastModified == file.lastModified() &&
            cached.sha256 == expectedSha256
        ) {
            return cached.verified
        }
        val ok = hashFile(file) == expectedSha256
        entries[key] = Entry(
            file.length(), file.lastModified(), expectedSha256, ok
        )
        return ok
    }
}

class PersonSegmenter(
    context: Context,
    private val preference: Preference = Preference.POST_MODNET
) {
    enum class State { NOT_STARTED, DOWNLOADING, READY, FAILED }

    /**
     * Two-stage Cinematic model split: the preview only ever runs the
     * lightweight Selfie model, the offline render only ever runs
     * MODNet. Neither stage silently substitutes the other model:
     * preview quality is indicative, render quality is the product.
     */
    enum class Preference { PREVIEW_SELFIE, POST_MODNET }

    data class Result(
        val mask: FloatArray,
        val width: Int,
        val height: Int,
        val preprocessMs: Float,
        val inferenceMs: Float,
        val modelName: String
    )

    private data class ModelSpec(
        val name: String,
        val fileName: String,
        val bytes: Long,
        val sha256: String,
        val url: String,
        val modnet: Boolean
    )

    private val appContext = context.applicationContext
    @Volatile var state: State = State.NOT_STARTED
        private set
    @Volatile var delegateName: String = ""
        private set

    /** 0..100 while this stage's model downloads, -1 otherwise. */
    val downloadPercent: Int
        get() = when (preference) {
            Preference.PREVIEW_SELFIE -> selfieDownloadPercent
            Preference.POST_MODNET -> modnetDownloadPercent
        }

    /** Last download/session failure for this stage, for UI + logs. */
    val lastError: String?
        get() = when (preference) {
            Preference.PREVIEW_SELFIE -> selfieLastError
            Preference.POST_MODNET -> modnetLastError
        }
    @Volatile var modelName: String = ""
        private set

    private var session: OrtSession? = null
    private var sessionOptions: OrtSession.SessionOptions? = null
    private var activeModel: ModelSpec? = null
    private var providerIndex = 0
    private var trialRuns = 0
    private var trialMs = 0f
    private var warmupDone = false
    private var bestProviderIndex = -1
    private var bestProviderMs = Float.MAX_VALUE
    private var benchmarking = preference == Preference.POST_MODNET
    private val providers: List<String>
        get() = if (preference == Preference.PREVIEW_SELFIE) {
            PREVIEW_PROVIDERS
        } else {
            PROVIDERS
        }
    private var downloadThread: Thread? = null
    @Volatile private var closed = false
    @Volatile private var nextRetryMs = 0L
    private var mask = FloatArray(0)
    private var inputData = FloatArray(0)
    private var pixels = IntArray(0)

    private fun modelFile(spec: ModelSpec): File =
        File(File(appContext.filesDir, "cinematic_models").apply { mkdirs() }, spec.fileName)

    private fun verified(spec: ModelSpec, file: File): Boolean =
        verificationCache.verified(file, spec.bytes, spec.sha256)

    private fun downloadAsync(spec: ModelSpec) {
        if (closed) return
        // One download per model file across segmenter instances:
        // leaving and re-entering Cinematic creates a new segmenter,
        // and two writers on the same .part file corrupted each
        // other's download.
        synchronized(downloadLock) {
            if (!downloadsInProgress.add(spec.fileName)) return
        }
        if (state != State.READY) state = State.DOWNLOADING
        setDownloadPercent(spec, 0)
        Log.i(TAG, "model download started name=${spec.name} bytes=${spec.bytes}")
        downloadThread = Thread({
            var conn: HttpURLConnection? = null
            val file = modelFile(spec)
            val part = File(file.parentFile, "${spec.fileName}.part")
            try {
                conn = (URL(spec.url).openConnection() as HttpURLConnection).apply {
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
                            if (got > spec.bytes) error("model larger than pinned size")
                            setDownloadPercent(
                                spec,
                                (got * 100L / spec.bytes).toInt().coerceIn(0, 100)
                            )
                            out.write(buf, 0, read)
                        }
                    }
                }
                if (!verified(spec, part)) error("model SHA-256 mismatch")
                if (file.exists()) file.delete()
                if (!part.renameTo(file)) error("model rename failed")
                setDownloadPercent(spec, -1)
                setLastError(spec, null)
                state = State.READY
                Log.i(TAG, "model ready name=${spec.name} bytes=${spec.bytes}")
            } catch (e: Throwable) {
                Log.w(TAG, "model download failed name=${spec.name}", e)
                setDownloadPercent(spec, -1)
                setLastError(spec, e.message ?: e.javaClass.simpleName)
                part.delete()
                if (!closed) {
                    // Backoff per model, shared across instances, so
                    // offline re-entry does not retry in a tight loop.
                    if (spec.modnet) {
                        modnetFailedUntilMs =
                            SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
                    } else {
                        selfieFailedUntilMs =
                            SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
                    }
                    if (activeModel == null) {
                        state = State.FAILED
                        nextRetryMs = SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
                    }
                }
            } finally {
                conn?.disconnect()
                synchronized(downloadLock) {
                    downloadsInProgress.remove(spec.fileName)
                }
            }
        }, "CinematicModelDownload").apply { isDaemon = true; start() }
    }

    /** Preferred model for this stage, downloading it on first use. */
    private fun desiredModel(startDownload: Boolean = true): ModelSpec? {
        val now = SystemClock.elapsedRealtime()
        return when (preference) {
            Preference.PREVIEW_SELFIE -> {
                if (verified(SELFIE, modelFile(SELFIE))) {
                    if (state == State.NOT_STARTED) state = State.READY
                    SELFIE
                }
                else {
                    if (startDownload && now >= selfieFailedUntilMs) {
                        downloadAsync(SELFIE)
                    }
                    null
                }
            }
            Preference.POST_MODNET -> {
                if (verified(MODNET, modelFile(MODNET))) {
                    if (state == State.NOT_STARTED) state = State.READY
                    MODNET
                }
                else {
                    if (startDownload && now >= modnetFailedUntilMs) {
                        downloadAsync(MODNET)
                    }
                    null
                }
            }
        }
    }

    /**
     * Starts this stage's model download now (or confirms the cached
     * file) without creating a session. Callers must run this off the
     * preview mask thread: entering Cinematic prefetches both models
     * on a dedicated thread so the download is visible in the HUD up
     * front and the offline render never discovers a missing model
     * at 0%.
     */
    fun prefetch() {
        desiredModel(startDownload = true)
    }

    private fun setDownloadPercent(spec: ModelSpec, percent: Int) {
        if (spec.modnet) modnetDownloadPercent = percent
        else selfieDownloadPercent = percent
    }

    private fun setLastError(spec: ModelSpec, error: String?) {
        if (spec.modnet) modnetLastError = error else selfieLastError = error
    }

    /**
     * Blocks until the preferred model is downloaded, verified and a
     * session exists. Used by the offline render, which must not start
     * with the preview model or skip frames while MODNet downloads.
     */
    fun ensureReadyBlocking(
        timeoutMs: Long = 180_000L,
        cancelled: () -> Boolean = { false },
        onProgress: (State, Int) -> Unit = { _, _ -> }
    ): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var lastLoggedState: State? = null
        while (!closed && !cancelled() &&
            SystemClock.elapsedRealtime() < deadline
        ) {
            if (ensureSession() != null) return true
            if (state != lastLoggedState) {
                lastLoggedState = state
                Log.i(
                    TAG,
                    "ensureReady preference=$preference state=$state " +
                        "downloadPercent=$downloadPercent error=$lastError"
                )
            }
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

    private fun createSession(spec: ModelSpec, provider: String): OrtSession {
        val cores = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val options = OrtSession.SessionOptions().apply {
            // XNNPACK runs the Convs on its own pool: give it the cores
            // and keep the ORT pool at 1 for fallback ops. An empty
            // XNNPACK map defaults to a single thread, which made the
            // provider look slow for the wrong reason.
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
                .createSession(modelFile(spec).absolutePath, options)
                .also { sessionOptions = options }
        } catch (e: Throwable) {
            try { options.close() } catch (_: Throwable) {}
            throw e
        }
    }

    private fun ensureSession(startDownload: Boolean = true): OrtSession? {
        val desired = desiredModel(startDownload)
        if (desired == null) {
            if (state != State.DOWNLOADING) state = State.DOWNLOADING
            return null
        }
        if (session != null && activeModel == desired) return session
        if (session != null && activeModel != desired) {
            // MODNet finished downloading: upgrade from fallback.
            Log.i(TAG, "upgrading model ${activeModel?.name} -> ${desired.name}")
            resetSession()
            providerIndex = 0
            benchmarking = preference == Preference.POST_MODNET
            bestProviderIndex = -1
            bestProviderMs = Float.MAX_VALUE
        }
        if (SystemClock.elapsedRealtime() < nextRetryMs) return null
        if (providerIndex !in providers.indices) {
            providerIndex = 0
            benchmarking = preference == Preference.POST_MODNET
            bestProviderIndex = -1
            bestProviderMs = Float.MAX_VALUE
        }
        while (providerIndex in providers.indices) {
            val provider = providers[providerIndex]
            try {
                val created = createSession(desired, provider)
                session = created
                activeModel = desired
                delegateName = provider
                modelName = desired.name
                state = State.READY
                trialRuns = 0
                trialMs = 0f
                warmupDone = false
                Log.i(TAG, "segmenter model=${desired.name} provider=$provider")
                return created
            } catch (e: Throwable) {
                Log.w(TAG, "segmenter ${desired.name} $provider init failed", e)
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
        delegateName = ""
    }

    /** Model input dimensions for [src] at [longSide] quality. */
    private fun inputDimensions(spec: ModelSpec, src: Bitmap, longSide: Int): Pair<Int, Int> {
        if (!spec.modnet) return INPUT_SIZE to INPUT_SIZE
        // Aspect comes from the actual frame/crop, not an assumed
        // 9:16: a subject crop or a landscape master must not be
        // stretched into a portrait-shaped tensor.
        return CinematicRedesign.aspectModelSize(
            src.width, src.height, longSide.coerceIn(192, 640),
            multiple = 32, minShortSide = 128
        )
    }

    private fun runOnce(sess: OrtSession, spec: ModelSpec, src: Bitmap, longSide: Int): Result? {
        val (inW, inH) = inputDimensions(spec, src, longSide)
        val plane = inW * inH
        if (pixels.size < plane) {
            pixels = IntArray(plane)
            inputData = FloatArray(3 * plane)
            mask = FloatArray(plane)
        }
        val preprocessStart = SystemClock.elapsedRealtimeNanos()
        // Aspect-preserving letterbox for both models. Stretching a
        // 9:16 frame into Selfie's 256x256 square (the old preview
        // path) deformed the subject before inference; MODNet crops
        // likewise keep their real aspect. Padding normalises to
        // the model's neutral value and the output mask is cropped
        // back to the content rectangle below.
        val box = CinematicRedesign.letterbox(src.width, src.height, inW, inH)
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
        val pad = if (spec.modnet) 0f else 0.5f
        for (i in 0 until plane) {
            inputData[i] = pad
            inputData[plane + i] = pad
            inputData[2 * plane + i] = pad
        }
        for (y in 0 until box.content.height) {
            for (x in 0 until box.content.width) {
                val c = contentPixels[y * box.content.width + x]
                val i = (box.content.top + y) * inW + box.content.left + x
                if (spec.modnet) {
                    inputData[i] = MODNET_LUT[(c shr 16) and 0xFF]
                    inputData[plane + i] = MODNET_LUT[(c shr 8) and 0xFF]
                    inputData[2 * plane + i] = MODNET_LUT[c and 0xFF]
                } else {
                    inputData[i] = BYTE_TO_FLOAT[(c shr 16) and 0xFF]
                    inputData[plane + i] = BYTE_TO_FLOAT[(c shr 8) and 0xFF]
                    inputData[2 * plane + i] = BYTE_TO_FLOAT[c and 0xFF]
                }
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
        try {
            sess.run(mapOf(inputName to tensor), setOf(outputName)).use { result ->
                val out = result[0] as OnnxTensor
                val buffer = out.floatBuffer
                if (buffer.remaining() < plane) {
                    Log.w(
                        TAG,
                        "mask ${buffer.remaining()} values, expected $plane model=${spec.name}"
                    )
                    return null
                }
                buffer.get(mask, 0, plane)
                for (i in 0 until plane) mask[i] = mask[i].coerceIn(0f, 1f)
            }
        } finally {
            tensor.close()
        }
        val inferenceMs =
            (SystemClock.elapsedRealtimeNanos() - inferenceStart) / 1_000_000f
        val cropped = CinematicRedesign.cropPlane(mask, inW, inH, box.content)
        return Result(
            cropped, box.content.width, box.content.height,
            preprocessMs, inferenceMs, spec.name
        )
    }

    /**
     * Segments [src] (output-orientation analysis frame). Returns null
     * while the model downloads or if inference fails; callers must not
     * substitute another frame's mask.
     */
    fun segment(src: Bitmap, longSide: Int = 384): Result? {
        if (closed) return null
        // Preview inference never starts a model download on the mask
        // thread; the prefetch thread owns downloads and this call
        // simply returns null until the cached file is verified.
        var sess = ensureSession(
            startDownload = preference == Preference.POST_MODNET
        ) ?: return null
        var spec = activeModel ?: return null
        while (true) {
            try {
                val result = runOnce(sess, spec, src, longSide)
                if (result != null) noteProviderTiming(spec, result.inferenceMs)
                return result
            } catch (e: Throwable) {
                val failedProvider = delegateName
                Log.w(TAG, "inference failed model=${spec.name} provider=$failedProvider", e)
                resetSession()
                val nextIndex = providers.indexOf(failedProvider) + 1
                if (nextIndex !in providers.indices) {
                    // No cross-model substitution in the two-stage
                    // architecture: preview stays Selfie, render stays
                    // MODNet, and failure is reported honestly.
                    state = State.FAILED
                    nextRetryMs =
                        SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
                    return null
                }
                providerIndex = nextIndex
                benchmarking = false
                sess = try {
                    createSession(spec, providers[nextIndex]).also {
                        session = it
                        delegateName = providers[nextIndex]
                    }
                } catch (retryError: Throwable) {
                    Log.w(TAG, "${spec.name} ${providers[nextIndex]} init failed", retryError)
                    state = State.FAILED
                    nextRetryMs =
                        SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
                    return null
                }
            }
        }
    }

    /**
     * Times the current provider over [TRIAL_RUNS] inferences. A
     * provider averaging over [FAST_ENOUGH_MS] is challenged by the
     * next one; after the last trial the fastest measured wins.
     */
    private fun noteProviderTiming(spec: ModelSpec, inferenceMs: Float) {
        if (!benchmarking) return
        // Discard each provider's first run: graph compilation /
        // NNAPI partition setup made the first provider (NNAPI) look
        // slowest for a one-off reason and skewed the choice.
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
            "provider model=${spec.name} ${providers[providerIndex]} " +
                "avgInferenceMs=%.1f".format(java.util.Locale.US, avg)
        )
        if (avg < bestProviderMs) {
            bestProviderMs = avg
            bestProviderIndex = providerIndex
        }
        val next = providerIndex + 1
        when {
            // Measure every provider (NNAPI, which may dispatch to
            // GPU/NPU, XNNPACK and plain CPU) and keep the fastest on
            // this device; stopping at the first "fast enough" provider
            // never actually compared GPU against CPU.
            next in providers.indices -> switchProvider(spec, next)
            else -> {
                benchmarking = false
                if (bestProviderIndex in providers.indices &&
                    bestProviderIndex != providerIndex
                ) {
                    switchProvider(spec, bestProviderIndex)
                }
            }
        }
    }

    private fun switchProvider(spec: ModelSpec, index: Int) {
        resetSession()
        providerIndex = index
        trialRuns = 0
        trialMs = 0f
        warmupDone = false
        try {
            session = createSession(spec, providers[index])
            activeModel = spec
            delegateName = providers[index]
            modelName = spec.name
            Log.i(TAG, "segmenter model=${spec.name} provider=${providers[index]}")
        } catch (e: Throwable) {
            Log.w(TAG, "${spec.name} ${providers[index]} init failed", e)
            benchmarking = false
            state = State.FAILED
            nextRetryMs = SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
        }
    }

    fun close() {
        closed = true
        resetSession()
        downloadThread = null
    }

    companion object {
        private const val TAG = "PersonSegmenter"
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
        @Volatile private var modnetFailedUntilMs = 0L
        @Volatile private var selfieFailedUntilMs = 0L
        @Volatile private var modnetDownloadPercent = -1
        @Volatile private var selfieDownloadPercent = -1
        @Volatile private var modnetLastError: String? = null
        @Volatile private var selfieLastError: String? = null

        /** User retry: forget failure backoff so downloads restart now. */
        fun clearDownloadBackoff() {
            modnetFailedUntilMs = 0L
            selfieFailedUntilMs = 0L
            modnetLastError = null
            selfieLastError = null
        }
        private const val RETRY_BACKOFF_MS = 30_000L
        private const val TRIAL_RUNS = 5
        private const val FAST_ENOUGH_MS = 30f
        private val BYTE_TO_FLOAT = FloatArray(256) { it / 255f }
        private val MODNET_LUT = FloatArray(256) { it / 127.5f - 1f }
        private const val PROVIDER_NNAPI = "NNAPI"
        private const val PROVIDER_XNNPACK = "XNNPACK"
        private const val PROVIDER_CPU = "CPU"
        private val PROVIDERS =
            listOf(PROVIDER_NNAPI, PROVIDER_XNNPACK, PROVIDER_CPU)
        // Preview: fixed provider, no on-thread benchmark trials.
        private val PREVIEW_PROVIDERS =
            listOf(PROVIDER_XNNPACK, PROVIDER_CPU)

        const val INPUT_SIZE = 256
        const val MODEL_NAME = "MODNet"
        const val MODEL_FILE = "modnet_fp32.onnx"
        const val MODEL_BYTES = 25_888_640L
        const val MODEL_SHA256 =
            "07c308cf0fc7e6e8b2065a12ed7fc07e1de8febb7dc7839d7b7f15dd66584df9"
        const val MODEL_URL =
            "https://huggingface.co/Xenova/modnet/resolve/" +
                "fa2fa546052fba4c08921230a26cc69a333fca12/onnx/model.onnx"
        const val FALLBACK_MODEL_NAME = "SelfieSegmentation"
        const val FALLBACK_MODEL_FILE = "mediapipe_selfie_segmentation.onnx"
        const val FALLBACK_MODEL_BYTES = 462_352L
        const val FALLBACK_MODEL_SHA256 =
            "3241ac4ad8aa35bdaf33946776db29f7c283a413aa0b0dacb9483594b4531aad"
        const val FALLBACK_MODEL_URL =
            "https://huggingface.co/onnx-community/" +
                "mediapipe_selfie_segmentation/resolve/" +
                "be49485c8e027524be38591817fc5cd31bd9d00e/onnx/model.onnx"

        private val MODNET = ModelSpec(
            MODEL_NAME, MODEL_FILE, MODEL_BYTES, MODEL_SHA256, MODEL_URL, true
        )
        private val SELFIE = ModelSpec(
            FALLBACK_MODEL_NAME, FALLBACK_MODEL_FILE, FALLBACK_MODEL_BYTES,
            FALLBACK_MODEL_SHA256, FALLBACK_MODEL_URL, false
        )
    }
}
