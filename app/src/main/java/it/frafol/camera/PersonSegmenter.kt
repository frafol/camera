package it.frafol.camera

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import it.frafol.camera.AppLog as Log
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * MediaPipe Selfie Segmenter (person/background), 256x256 float16 model.
 *
 * Model: Google MediaPipe `selfie_segmenter.tflite`, Apache License 2.0,
 * 249,537 bytes, SHA-256 pinned below. It is downloaded once from
 * Google's pinned model URL and verified before use, like the large
 * Portrait models; the binary cannot travel through the repository
 * snapshot push. Until it is ready Cinematic stays sharp instead of
 * falling back to a salient-object mask that invents a subject in an
 * empty room.
 *
 * The official MediaPipe Tasks runtime is required: the model contains
 * MediaPipe's `Convolution2DTransposeBias` custom op, which a plain
 * LiteRT Interpreter does not register. GPU delegate first, CPU retry
 * on creation or inference failure. Output is the person confidence
 * mask; probabilities are used as-is, never min-max normalised.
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

    private var segmenter: ImageSegmenter? = null
    private var downloadThread: Thread? = null
    @Volatile private var closed = false
    @Volatile private var nextRetryMs = 0L
    private val mask = FloatArray(INPUT_SIZE * INPUT_SIZE)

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
                conn.inputStream.use { input ->
                    FileOutputStream(part).use { out -> input.copyTo(out) }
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

    private fun createSegmenter(delegate: Delegate): ImageSegmenter {
        val bytes = modelFile().readBytes()
        val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        buffer.put(bytes).rewind()
        val base = BaseOptions.builder()
            .setModelAssetBuffer(buffer)
            .setDelegate(delegate)
            .build()
        val options = ImageSegmenter.ImageSegmenterOptions.builder()
            .setBaseOptions(base)
            .setRunningMode(RunningMode.IMAGE)
            .setOutputConfidenceMasks(true)
            .setOutputCategoryMask(false)
            .build()
        return ImageSegmenter.createFromOptions(appContext, options)
    }

    private fun ensureSegmenter(): ImageSegmenter? {
        segmenter?.let { return it }
        if (SystemClock.elapsedRealtime() < nextRetryMs) return null
        ensureModelAsync()
        if (state != State.READY) return null
        for (delegate in listOf(Delegate.GPU, Delegate.CPU)) {
            try {
                val created = createSegmenter(delegate)
                segmenter = created
                delegateName = delegate.name
                Log.i(TAG, "person segmenter delegate=$delegateName")
                return created
            } catch (e: Throwable) {
                Log.w(TAG, "person segmenter $delegate init failed", e)
            }
        }
        state = State.FAILED
        nextRetryMs = SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
        return null
    }

    private fun resetSegmenter() {
        try { segmenter?.close() } catch (_: Throwable) {}
        segmenter = null
        delegateName = ""
    }

    private fun runOnce(seg: ImageSegmenter, src: Bitmap): Result? {
        val preprocessStart = SystemClock.elapsedRealtimeNanos()
        val scaled = if (src.width == INPUT_SIZE && src.height == INPUT_SIZE) {
            src
        } else {
            Bitmap.createScaledBitmap(src, INPUT_SIZE, INPUT_SIZE, true)
        }
        val image = BitmapImageBuilder(scaled).build()
        val preprocessMs =
            (SystemClock.elapsedRealtimeNanos() - preprocessStart) / 1_000_000f
        try {
            val inferenceStart = SystemClock.elapsedRealtimeNanos()
            val result = seg.segment(image)
            val inferenceMs =
                (SystemClock.elapsedRealtimeNanos() - inferenceStart) / 1_000_000f
            val masks = result.confidenceMasks().orElse(null) ?: return null
            try {
                if (masks.isEmpty()) return null
                // This model has one output channel (person probability).
                // If a future model returns per-class masks, the person
                // class is last (labels: background, person).
                val confidence = masks.last()
                if (confidence.width != INPUT_SIZE || confidence.height != INPUT_SIZE) {
                    Log.w(
                        TAG,
                        "confidence mask ${confidence.width}x${confidence.height}, " +
                            "expected ${INPUT_SIZE}x$INPUT_SIZE"
                    )
                    return null
                }
                val buffer = ByteBufferExtractor.extract(confidence)
                buffer.order(ByteOrder.nativeOrder()).rewind()
                for (i in mask.indices) {
                    mask[i] = buffer.float.coerceIn(0f, 1f)
                }
                return Result(mask, preprocessMs, inferenceMs)
            } finally {
                masks.forEach { try { it.close() } catch (_: Throwable) {} }
                try { result.categoryMask().orElse(null)?.close() } catch (_: Throwable) {}
            }
        } finally {
            try { image.close() } catch (_: Throwable) {}
            if (scaled !== src) scaled.recycle()
        }
    }

    /**
     * Segments [src] (any aspect; stretched to the square model input so
     * mask coordinates map back to the full output frame). Returns null
     * while the model downloads or if inference fails.
     */
    fun segment(src: Bitmap): Result? {
        if (closed) return null
        val seg = ensureSegmenter() ?: return null
        return try {
            runOnce(seg, src)
        } catch (e: Throwable) {
            Log.w(TAG, "person inference failed delegate=$delegateName", e)
            val wasGpu = delegateName == Delegate.GPU.name
            resetSegmenter()
            if (!wasGpu) {
                state = State.FAILED
                nextRetryMs = SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
                return null
            }
            // One immediate CPU retry when the GPU delegate was the cause.
            val retry = try {
                createSegmenter(Delegate.CPU).also {
                    segmenter = it
                    delegateName = Delegate.CPU.name
                }
            } catch (retryError: Throwable) {
                Log.w(TAG, "person CPU init failed", retryError)
                state = State.FAILED
                nextRetryMs = SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
                return null
            }
            try {
                runOnce(retry, src)
            } catch (retryError: Throwable) {
                Log.w(TAG, "person CPU retry failed", retryError)
                resetSegmenter()
                state = State.FAILED
                nextRetryMs = SystemClock.elapsedRealtime() + RETRY_BACKOFF_MS
                null
            }
        }
    }

    fun close() {
        closed = true
        resetSegmenter()
        // Download is bounded by connect/read timeouts and checks state on
        // completion; do not block mode teardown on the network.
        downloadThread = null
    }

    companion object {
        private const val TAG = "PersonSegmenter"
        private const val RETRY_BACKOFF_MS = 30_000L
        const val INPUT_SIZE = 256
        const val MODEL_FILE = "selfie_segmenter.tflite"
        const val MODEL_BYTES = 249_537L
        const val MODEL_SHA256 =
            "191ac9529ae506ee0beefa6b2c945a172dab9d07d1e802a290a4e4038226658b"
        const val MODEL_URL =
            "https://storage.googleapis.com/mediapipe-models/image_segmenter/" +
                "selfie_segmenter/float16/1/selfie_segmenter.tflite"
    }
}
