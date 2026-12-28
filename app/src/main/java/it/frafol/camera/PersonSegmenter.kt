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
 * Person segmentation for Cinematic, downloaded on first use.
 *
 * The model is Google's MediaPipe Selfie Segmentation network converted
 * to ONNX (Apache License 2.0), pinned by revision, byte size and
 * SHA-256 below. It runs on the ONNX Runtime already shipped for
 * Portrait/Slow Motion, so Cinematic adds no native runtime to the APK:
 * the previous MediaPipe Tasks dependency bundled tens of MB of native
 * libraries into every variant for this one 256x256 model. The model
 * itself (462,352 bytes) is fetched only when Cinematic is first opened,
 * verified before use and cached for offline use. Until it is ready
 * Cinematic stays sharp instead of falling back to a salient-object
 * mask that invents a subject in an empty room.
 *
 * Input is RGB scaled to 0..1 in NCHW order; output `alphas` is the raw
 * person probability. Probabilities are used as-is, never min-max
 * normalised. NNAPI is tried first, then XNNPACK, then plain CPU; a
 * provider that fails to create or run is dropped for the next one.
 */
class PersonSegmenter(context: Context) {
    enum class State { NOT_STARTED, DOWNLOADING, READY, FAILED }

    data class Result(
        val mask: FloatArray,
        val preprocessMs: Float,
        val inferenceMs: Float
    )

    private val appContext = context.applicationContext
    @Volatile var state: State = State.NOT_STARTED
        private set
    @Volatile var delegateName: String = ""
        private set

    private var session: OrtSession? = null
    private var sessionOptions: OrtSession.SessionOptions? = null
    private var downloadThread: Thread? = null
    @Volatile private var closed = false
    @Volatile private var nextRetryMs = 0L
    private val mask = FloatArray(INPUT_SIZE * INPUT_SIZE)
    private val inputData = FloatArray(3 * INPUT_SIZE * INPUT_SIZE)
    private val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)

    private fun modelFile(): File =
        File(File(appContext.filesDir, "cinematic_models").apply { mkdirs() }, MODEL_FILE)

    private fun verified(file: File): Boolean {
        if (!file.exists() || file.length() != MODEL_BYTES) return false
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    digest.update(buf, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) } == MODEL_SHA256
        } catch (_: Throwable) {
            false
        }
    }

    private fun ensureModelAsync() {
        if (state == State.READY || state == State.DOWNLOADING || closed) return
        if (SystemClock.elapsedRealtime() < nextRetryMs) return
        val file = modelFile()
        if (verified(file)) {
            state = State.READY
            return
        }
        state = State.DOWNLOADING
        downloadThread = Thread({
            var conn: HttpURLConnection? = null
            val part = File(file.parentFile, "$MODEL_FILE.part")
            try {
                conn = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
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
                            if (got > MODEL_BYTES) error("model larger than pinned size")
                            out.write(buf, 0, read)
                        }
                    }
                }
                if (!verified(part)) error("model SHA-256 mismatch")
                if (file.exists()) file.delete()
                if (!part.renameTo(file)) error("model rename failed")
                state = State.READY
                Log.i(TAG, "person model ready bytes=$MODEL_BYTES")
            } catch (e: Throwable) {
                Log.w(TAG, "person model download failed", e)
                part.delete()
                if (!closed) {
                    state = State.FAILED
                    nextRetryMs = SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
                }
            } finally {
                conn?.disconnect()
            }
        }, "CinematicModelDownload").apply { isDaemon = true; start() }
    }

    private fun createSession(provider: String): OrtSession {
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(
                Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
            )
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            when (provider) {
                PROVIDER_NNAPI -> addNnapi()
                PROVIDER_XNNPACK -> addXnnpack(emptyMap())
            }
        }
        return try {
            OrtEnvironment.getEnvironment()
                .createSession(modelFile().absolutePath, options)
                .also { sessionOptions = options }
        } catch (e: Throwable) {
            try { options.close() } catch (_: Throwable) {}
            throw e
        }
    }

    private fun ensureSession(): OrtSession? {
        session?.let { return it }
        if (SystemClock.elapsedRealtime() < nextRetryMs) return null
        ensureModelAsync()
        if (state != State.READY) return null
        for (provider in PROVIDERS) {
            try {
                val created = createSession(provider)
                session = created
                delegateName = provider
                Log.i(TAG, "person segmenter provider=$provider")
                return created
            } catch (e: Throwable) {
                Log.w(TAG, "person segmenter $provider init failed", e)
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

    private fun runOnce(sess: OrtSession, src: Bitmap): Result? {
        val preprocessStart = SystemClock.elapsedRealtimeNanos()
        val scaled = if (src.width == INPUT_SIZE && src.height == INPUT_SIZE) {
            src
        } else {
            Bitmap.createScaledBitmap(src, INPUT_SIZE, INPUT_SIZE, true)
        }
        try {
            scaled.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        } finally {
            if (scaled !== src) scaled.recycle()
        }
        val plane = INPUT_SIZE * INPUT_SIZE
        for (i in 0 until plane) {
            val c = pixels[i]
            inputData[i] = ((c shr 16) and 0xFF) / 255f
            inputData[plane + i] = ((c shr 8) and 0xFF) / 255f
            inputData[2 * plane + i] = (c and 0xFF) / 255f
        }
        val preprocessMs =
            (SystemClock.elapsedRealtimeNanos() - preprocessStart) / 1_000_000f
        val inferenceStart = SystemClock.elapsedRealtimeNanos()
        val inputName = sess.inputNames.iterator().next()
        val outputName = sess.outputNames.iterator().next()
        val tensor = OnnxTensor.createTensor(
            OrtEnvironment.getEnvironment(),
            FloatBuffer.wrap(inputData),
            longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())
        )
        try {
            sess.run(mapOf(inputName to tensor), setOf(outputName)).use { result ->
                val out = result[0] as OnnxTensor
                val buffer = out.floatBuffer
                if (buffer.remaining() < mask.size) {
                    Log.w(
                        TAG,
                        "person mask ${buffer.remaining()} values, " +
                            "expected ${mask.size}"
                    )
                    return null
                }
                for (i in mask.indices) {
                    mask[i] = buffer.get(i).coerceIn(0f, 1f)
                }
            }
        } finally {
            tensor.close()
        }
        val inferenceMs =
            (SystemClock.elapsedRealtimeNanos() - inferenceStart) / 1_000_000f
        return Result(mask, preprocessMs, inferenceMs)
    }

    /**
     * Segments [src] (any aspect; stretched to the square model input so
     * mask coordinates map back to the full output frame). Returns null
     * while the model downloads or if inference fails.
     */
    fun segment(src: Bitmap): Result? {
        if (closed) return null
        var sess = ensureSession() ?: return null
        while (true) {
            try {
                return runOnce(sess, src)
            } catch (e: Throwable) {
                val failedProvider = delegateName
                Log.w(TAG, "person inference failed provider=$failedProvider", e)
                resetSession()
                val nextIndex = PROVIDERS.indexOf(failedProvider) + 1
                if (nextIndex !in PROVIDERS.indices) {
                    state = State.FAILED
                    nextRetryMs =
                        SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
                    return null
                }
                // One immediate retry on the next provider: an NNAPI
                // driver that rejects this graph must not kill the mode.
                sess = try {
                    createSession(PROVIDERS[nextIndex]).also {
                        session = it
                        delegateName = PROVIDERS[nextIndex]
                    }
                } catch (retryError: Throwable) {
                    Log.w(
                        TAG,
                        "person ${PROVIDERS[nextIndex]} init failed",
                        retryError
                    )
                    state = State.FAILED
                    nextRetryMs =
                        SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
                    return null
                }
            }
        }
    }

    fun close() {
        closed = true
        resetSession()
        // Download is bounded by connect/read timeouts and checks state on
        // completion; do not block mode teardown on the network.
        downloadThread = null
    }

    companion object {
        private const val TAG = "PersonSegmenter"
        private const val RETRY_BACKOFF_MS = 30_000L
        private const val PROVIDER_NNAPI = "NNAPI"
        private const val PROVIDER_XNNPACK = "XNNPACK"
        private const val PROVIDER_CPU = "CPU"
        private val PROVIDERS =
            listOf(PROVIDER_NNAPI, PROVIDER_XNNPACK, PROVIDER_CPU)
        const val INPUT_SIZE = 256
        const val MODEL_FILE = "mediapipe_selfie_segmentation.onnx"
        const val MODEL_BYTES = 462_352L
        const val MODEL_SHA256 =
            "3241ac4ad8aa35bdaf33946776db29f7c283a413aa0b0dacb9483594b4531aad"
        const val MODEL_URL =
            "https://huggingface.co/onnx-community/" +
                "mediapipe_selfie_segmentation/resolve/" +
                "be49485c8e027524be38591817fc5cd31bd9d00e/onnx/model.onnx"
    }
}
