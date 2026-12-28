package it.frafol.camera

import android.content.Context
import android.graphics.Bitmap
import android.os.PowerManager
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.exp

/**
 * Cinematic mode: 1080p30 video with a blurred background.
 *
 * A person-specific MediaPipe Selfie Segmenter mask ([PersonSegmenter])
 * runs asynchronously on the newest offered frame only. The GL renderer
 * never waits for inference and fades the effect out when the mask is
 * stale, no person is present, or the measured mask rate is too slow for
 * the cut-out to stay registered with the scene.
 */
object CinematicMath {
    const val TARGET_MASK_UPDATES_PER_SEC = 15f
    const val MIN_MASK_UPDATES_PER_SEC = 10f
    const val MAX_MASK_AGE_MS = 250L
    const val MASK_SIZE = 256

    /**
     * Every level reduces a real cost: analysis cadence, blur passes and
     * guided-upsample taps. The model input is always 256x256; pretending
     * a smaller readback made inference cheaper was the old bug.
     */
    enum class Quality(
        val analysisEveryNFrames: Int,
        val blurPasses: Int,
        val blurDivisor: Int,
        val guidedTaps: Int
    ) {
        FULL(1, 4, 4, 9),
        REDUCED(2, 2, 4, 5),
        MINIMAL(3, 1, 8, 1)
    }

    fun qualityFor(
        current: Quality,
        maskUpdatesPerSec: Float,
        thermalStatus: Int,
        inferenceMs: Float
    ): Quality {
        val severe = thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        val moderate = thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
        return when {
            severe -> Quality.MINIMAL
            moderate && current == Quality.FULL -> Quality.REDUCED
            maskUpdatesPerSec in 0.1f..<TARGET_MASK_UPDATES_PER_SEC && current == Quality.FULL ->
                Quality.REDUCED
            maskUpdatesPerSec in 0.1f..<MIN_MASK_UPDATES_PER_SEC && current == Quality.REDUCED ->
                Quality.MINIMAL
            inferenceMs > 66f && current == Quality.FULL -> Quality.REDUCED
            inferenceMs > 100f && current == Quality.REDUCED -> Quality.MINIMAL
            // Stepwise recovery: MINIMAL analysis cadence caps the
            // measured rate at 10/s, so requiring 15/s there could never
            // recover after a transient thermal/slow period.
            !moderate && current == Quality.MINIMAL &&
                maskUpdatesPerSec >= 9.5f && inferenceMs < 66f -> Quality.REDUCED
            !moderate && current == Quality.REDUCED &&
                maskUpdatesPerSec >= 14.5f && inferenceMs < 50f -> Quality.FULL
            else -> current
        }
    }

    data class SubjectStats(val areaFraction: Float, val meanProbability: Float)

    fun subjectStats(mask: FloatArray): SubjectStats {
        if (mask.isEmpty()) return SubjectStats(0f, 0f)
        var area = 0
        var sum = 0.0
        for (v in mask) {
            val p = v.coerceIn(0f, 1f)
            sum += p
            if (p >= 0.5f) area++
        }
        return SubjectStats(area.toFloat() / mask.size, (sum / mask.size).toFloat())
    }

    /** Hysteresis so a person at the edge of detection does not flicker. */
    fun subjectPresent(previous: Boolean, stats: SubjectStats): Boolean =
        if (previous) {
            stats.areaFraction >= 0.004f && stats.meanProbability >= 0.035f
        } else {
            stats.areaFraction >= 0.010f && stats.meanProbability >= 0.070f
        }

    /**
     * Per-pixel, elapsed-time temporal smoothing. Stable pixels use a
     * 140 ms time constant; pixels whose probability changed a lot use
     * 28 ms, so a moving person is not dragged behind a global EMA.
     */
    fun smoothMask(previous: FloatArray?, next: FloatArray, dtMs: Long): FloatArray {
        if (previous == null || previous.size != next.size) return next.copyOf()
        val dt = dtMs.coerceIn(1L, 250L).toFloat()
        for (i in next.indices) {
            val target = next[i].coerceIn(0f, 1f)
            val diff = abs(target - previous[i])
            val tau = when {
                diff >= 0.35f -> 28f
                diff >= 0.15f -> 55f
                else -> 140f
            }
            val alpha = 1f - exp(-dt / tau)
            previous[i] += (target - previous[i]) * alpha
        }
        return previous
    }

    /** Backwards-compatible helper for tests/callers without a timestamp. */
    fun smoothMask(previous: FloatArray?, next: FloatArray): FloatArray =
        smoothMask(previous, next, 66L)

    /**
     * Effect strength for a mask captured at [maskTimestampMs]. Full
     * strength through 180 ms, then a linear fade to zero at 250 ms.
     * A future timestamp (clock-domain mistake) is treated as stale.
     */
    fun staleFade(maskTimestampMs: Long, nowMs: Long): Float {
        if (maskTimestampMs <= 0L || nowMs < maskTimestampMs) return 0f
        val age = nowMs - maskTimestampMs
        return when {
            age <= 180L -> 1f
            age >= MAX_MASK_AGE_MS -> 0f
            else -> 1f - (age - 180L).toFloat() / (MAX_MASK_AGE_MS - 180L).toFloat()
        }
    }

    /** Canonical composed-frame dimensions for a display rotation. */
    fun outputDimensions(displayRotationDegrees: Int): Pair<Int, Int> =
        when (((displayRotationDegrees % 360) + 360) % 360) {
            90, 270 -> 1920 to 1080
            else -> 1080 to 1920
        }

    /** Blur radius in output pixels; moderate by default at intensity .45. */
    fun blurRadiusPx(intensity: Float, outputHeight: Int): Float =
        intensity.coerceIn(0f, 1f) * outputHeight.coerceAtLeast(1) * 0.016f

    fun isDroppedFrame(intervalNs: Long): Boolean = intervalNs > 50_000_000L

    /**
     * Sustained-rate gate. Returns true only after the rate has stayed
     * below the floor for [requiredMs], so startup and one slow frame do
     * not disable the effect.
     */
    fun slowRateSustained(
        maskUpdatesPerSec: Float,
        slowSinceMs: Long,
        nowMs: Long,
        requiredMs: Long = 2_000L
    ): Boolean =
        maskUpdatesPerSec in 0.1f..<MIN_MASK_UPDATES_PER_SEC &&
            slowSinceMs > 0L && nowMs - slowSinceMs >= requiredMs
}

data class CinematicFrame(
    val bitmap: Bitmap,
    val timestampMs: Long,
    val readbackMs: Float,
    val generation: Int = 0,
    val release: () -> Unit = { bitmap.recycle() }
)

data class CinematicMaskUpdate(
    val mask: FloatArray,
    val width: Int,
    val height: Int,
    val frameTimestampMs: Long,
    val subjectPresent: Boolean,
    val effectEnabled: Boolean,
    val generation: Int = 0,
    val stats: CinematicStats
)

data class CinematicStats(
    val inferenceMs: Float = 0f,
    val preprocessMs: Float = 0f,
    val readbackMs: Float = 0f,
    val uploadMs: Float = 0f,
    val maskAgeMs: Long = 0L,
    val maskUpdatesPerSec: Float = 0f,
    val droppedFrames: Long = 0L,
    val renderedFrames: Long = 0L,
    val quality: CinematicMath.Quality = CinematicMath.Quality.FULL,
    val thermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
    val subjectPresent: Boolean = false,
    val effectEnabled: Boolean = true,
    val modelState: PersonSegmenter.State = PersonSegmenter.State.NOT_STARTED,
    val delegate: String = ""
)

/**
 * Owns the inference thread. [offer] is called from the GL thread with a
 * low-resolution upright frame; it never blocks. The newest frame wins,
 * and its capture timestamp travels with the resulting mask.
 */
class CinematicMaskEngine(private val context: Context) {
    @Volatile var onMask: ((CinematicMaskUpdate) -> Unit)? = null
    @Volatile var onStats: ((CinematicStats) -> Unit)? = null

    private val lock = Object()
    private val lifecycleLock = Object()
    @Volatile private var generation = 0
    private var pending: CinematicFrame? = null
    @Volatile private var running = false
    private var thread: Thread? = null
    private var segmenter: PersonSegmenter? = null
    private var smoothed: FloatArray? = null
    private var lastGeneration: Int? = null
    private var lastMaskFrameTimestampMs = 0L
    private var subjectPresent = false
    private var slowSinceMs = 0L
    private var effectDisabledUntilMs = 0L
    private var lastStatsLogMs = 0L

    @Volatile var quality: CinematicMath.Quality = CinematicMath.Quality.FULL
        private set
    @Volatile private var inferenceMsEma = 0f
    @Volatile private var preprocessMsEma = 0f
    @Volatile private var readbackMsEma = 0f
    @Volatile private var uploadMsEma = 0f
    @Volatile private var updatesPerSec = 0f
    @Volatile var droppedFrames = 0L
    @Volatile var renderedFrames = 0L
    @Volatile private var lastStats = CinematicStats()

    fun noteRenderedFrame(intervalNs: Long) {
        renderedFrames++
        if (CinematicMath.isDroppedFrame(intervalNs)) droppedFrames++
    }

    fun noteUploadMs(ms: Float) {
        uploadMsEma = ema(uploadMsEma, ms)
    }

    fun stats(): CinematicStats = lastStats.copy(
        uploadMs = uploadMsEma,
        droppedFrames = droppedFrames,
        renderedFrames = renderedFrames
    )

    fun start() {
        synchronized(lifecycleLock) {
            if (running) return
            val previous = thread
            if (previous != null && previous !== Thread.currentThread()) previous.join()
            running = true
            generation++
            val gen = generation
            smoothed = null
            lastGeneration = null
            subjectPresent = false
            slowSinceMs = 0L
            effectDisabledUntilMs = 0L
            lastStatsLogMs = 0L
            droppedFrames = 0L
            renderedFrames = 0L
            inferenceMsEma = 0f
            preprocessMsEma = 0f
            readbackMsEma = 0f
            updatesPerSec = 0f
            thread = Thread({ loop(gen) }, "CinematicMask").apply { isDaemon = true; start() }
        }
    }

    fun stop() {
        val toJoin: Thread?
        synchronized(lifecycleLock) {
            running = false
            generation++
            synchronized(lock) {
                pending?.release?.invoke()
                pending = null
                lock.notifyAll()
            }
            toJoin = thread
        }
        if (toJoin != null && toJoin !== Thread.currentThread()) toJoin.join()
        synchronized(lifecycleLock) {
            if (thread === toJoin) thread = null
        }
    }

    /** Non-blocking: replaces any frame inference has not picked up yet. */
    fun offer(frame: CinematicFrame) {
        if (!running) {
            frame.release()
            return
        }
        synchronized(lock) {
            pending?.release?.invoke()
            pending = frame
            lock.notifyAll()
        }
    }

    private fun ema(previous: Float, value: Float): Float =
        if (previous == 0f) value else previous * 0.7f + value * 0.3f

    private fun thermalStatus(): Int {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) {
            return PowerManager.THERMAL_STATUS_NONE
        }
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
    }

    private fun loop(gen: Int) {
        val seg = PersonSegmenter(context)
        segmenter = seg
        var lastDoneMs = 0L
        try {
            while (running && gen == generation) {
                val frame: CinematicFrame
                synchronized(lock) {
                    while (running && gen == generation && pending == null) lock.wait(250L)
                    frame = pending ?: continue
                    pending = null
                }
                try {
                    val result = seg.segment(frame.bitmap)
                    val now = SystemClock.elapsedRealtime()
                    readbackMsEma = ema(readbackMsEma, frame.readbackMs)
                    if (result == null) {
                        val snapshot = CinematicStats(
                            readbackMs = readbackMsEma,
                            uploadMs = uploadMsEma,
                            droppedFrames = droppedFrames,
                            renderedFrames = renderedFrames,
                            quality = quality,
                            thermalStatus = thermalStatus(),
                            subjectPresent = false,
                            effectEnabled = false,
                            modelState = seg.state,
                            delegate = seg.delegateName
                        )
                        lastStats = snapshot
                        onStats?.invoke(snapshot)
                        continue
                    }
                    if (!running || gen != generation) continue
                    preprocessMsEma = ema(preprocessMsEma, result.preprocessMs)
                    inferenceMsEma = ema(inferenceMsEma, result.inferenceMs)
                    if (lastDoneMs > 0L && now > lastDoneMs) {
                        updatesPerSec = ema(updatesPerSec, 1000f / (now - lastDoneMs))
                    }
                    lastDoneMs = now

                    if (lastGeneration != frame.generation) {
                        // Lens/front/rotation/zoom changed: never smooth a
                        // mask from the previous scene into the new one.
                        lastGeneration = frame.generation
                        smoothed = null
                        subjectPresent = false
                        lastMaskFrameTimestampMs = 0L
                    }
                    val subject = CinematicMath.subjectStats(result.mask)
                    subjectPresent = CinematicMath.subjectPresent(subjectPresent, subject)
                    val dt = if (lastMaskFrameTimestampMs > 0L) {
                        frame.timestampMs - lastMaskFrameTimestampMs
                    } else {
                        66L
                    }
                    val mask = CinematicMath.smoothMask(smoothed, result.mask, dt)
                    smoothed = mask
                    lastMaskFrameTimestampMs = frame.timestampMs

                    val thermal = thermalStatus()
                    quality = CinematicMath.qualityFor(
                        quality, updatesPerSec, thermal, inferenceMsEma
                    )
                    if (updatesPerSec in 0.1f..<CinematicMath.MIN_MASK_UPDATES_PER_SEC) {
                        if (slowSinceMs == 0L) slowSinceMs = now
                    } else {
                        slowSinceMs = 0L
                    }
                    if (updatesPerSec >= CinematicMath.MIN_MASK_UPDATES_PER_SEC) {
                        effectDisabledUntilMs = 0L
                    }
                    if (CinematicMath.slowRateSustained(updatesPerSec, slowSinceMs, now)) {
                        // Better a sharp video than a misregistered cut-out.
                        // Inference keeps probing while the effect is off;
                        // the pause extends until the measured rate recovers.
                        effectDisabledUntilMs = now + 5_000L
                        slowSinceMs = now
                    }
                    val effectEnabled = now >= effectDisabledUntilMs
                    val snapshot = CinematicStats(
                        inferenceMs = inferenceMsEma,
                        preprocessMs = preprocessMsEma,
                        readbackMs = readbackMsEma,
                        uploadMs = uploadMsEma,
                        maskAgeMs = (now - frame.timestampMs).coerceAtLeast(0L),
                        maskUpdatesPerSec = updatesPerSec,
                        droppedFrames = droppedFrames,
                        renderedFrames = renderedFrames,
                        quality = quality,
                        thermalStatus = thermal,
                        subjectPresent = subjectPresent,
                        effectEnabled = effectEnabled,
                        modelState = seg.state,
                        delegate = seg.delegateName
                    )
                    lastStats = snapshot
                    if (now - lastStatsLogMs >= 5_000L) {
                        lastStatsLogMs = now
                        AppLog.i(
                            "Cinematic",
                            "mask/s=%.1f ageMs=%d readbackMs=%.2f preprocessMs=%.2f " +
                                "inferenceMs=%.2f uploadMs=%.2f delegate=%s quality=%s " +
                                "subject=%s effect=%s model=%s dropped=%d rendered=%d".format(
                                    java.util.Locale.US,
                                    snapshot.maskUpdatesPerSec,
                                    snapshot.maskAgeMs,
                                    snapshot.readbackMs,
                                    snapshot.preprocessMs,
                                    snapshot.inferenceMs,
                                    snapshot.uploadMs,
                                    snapshot.delegate,
                                    snapshot.quality,
                                    snapshot.subjectPresent,
                                    snapshot.effectEnabled,
                                    snapshot.modelState,
                                    snapshot.droppedFrames,
                                    snapshot.renderedFrames
                                )
                        )
                    }
                    onMask?.invoke(
                        CinematicMaskUpdate(
                            mask = mask.copyOf(),
                            width = CinematicMath.MASK_SIZE,
                            height = CinematicMath.MASK_SIZE,
                            frameTimestampMs = frame.timestampMs,
                            subjectPresent = subjectPresent,
                            effectEnabled = effectEnabled,
                            generation = frame.generation,
                            stats = snapshot
                        )
                    )
                    onStats?.invoke(snapshot)
                } catch (_: Throwable) {
                    // A failed inference fades via mask age; never crash recording.
                } finally {
                    frame.release()
                }
            }
        } finally {
            seg.close()
            if (segmenter === seg) segmenter = null
        }
    }
}
