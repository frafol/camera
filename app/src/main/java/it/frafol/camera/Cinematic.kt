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
 * A MODNet person-matting mask ([PersonSegmenter], Selfie Segmentation
 * only as a download fallback) runs asynchronously on the newest
 * offered frame only. The GL renderer never waits for inference. Once
 * a subject has been seen, a weak, empty or failed mask never fails
 * open to the sharp original: the last good mask is motion-warped and
 * held, then faded gradually. That fail-open snap was the dominant
 * defect in field video.
 */
object CinematicMath {
    const val TARGET_MASK_UPDATES_PER_SEC = 15f
    const val MIN_MASK_UPDATES_PER_SEC = 10f
    const val RESUME_MASK_UPDATES_PER_SEC = 11f
    const val MAX_MASK_AGE_MS = 1_800L
    const val MASK_SHORT_SIDE = 224
    const val MASK_LONG_SIDE = 384
    /** Backwards-compatible name for the long analysis side. */
    const val MASK_SIZE = MASK_LONG_SIDE

    /** Analysis frame/mask dimensions in output orientation. */
    fun analysisDimensions(portrait: Boolean): Pair<Int, Int> =
        if (portrait) MASK_SHORT_SIDE to MASK_LONG_SIDE
        else MASK_LONG_SIDE to MASK_SHORT_SIDE

    /**
     * Vertically flips RGBA rows from [src] into [dst] (GL readback is
     * bottom-up, Bitmap is top-down). Only [width] * 4 bytes per row are
     * copied: the scratch row is sized for the long side, and copying
     * the whole scratch in portrait (224-wide rows, 384-wide scratch)
     * underflowed the source buffer on every frame, so no mask was
     * ever produced in the default orientation.
     */
    fun flipRgbaRows(
        src: java.nio.ByteBuffer,
        dst: java.nio.ByteBuffer,
        scratch: ByteArray,
        width: Int,
        height: Int
    ) {
        val rowBytes = width * 4
        require(scratch.size >= rowBytes) { "scratch row too small" }
        dst.clear()
        for (y in 0 until height) {
            src.position((height - 1 - y) * rowBytes)
            src.get(scratch, 0, rowBytes)
            dst.put(scratch, 0, rowBytes)
        }
        dst.position(0)
    }

    /**
     * Sustained mask-rate gate from the product specification: below
     * [MIN_MASK_UPDATES_PER_SEC] masks/s sustained, the effect turns
     * off (with a HUD warning) instead of showing a misregistered
     * cut-out; inference keeps probing and the effect resumes once the
     * rate recovers past [RESUME_MASK_UPDATES_PER_SEC] sustained, so a
     * rate hovering at the floor cannot flicker the effect.
     */
    class RateGate(
        private val pauseAfterMs: Long = 2_000L,
        private val resumeAfterMs: Long = 1_000L
    ) {
        var paused: Boolean = false
            private set
        private var slowSinceMs = 0L
        private var fastSinceMs = 0L

        fun reset() {
            paused = false
            slowSinceMs = 0L
            fastSinceMs = 0L
        }

        /** Returns the paused state after observing [rate] at [nowMs]. */
        fun update(rate: Float, nowMs: Long): Boolean {
            if (!paused) {
                if (rate in 0.1f..<MIN_MASK_UPDATES_PER_SEC) {
                    if (slowSinceMs == 0L) slowSinceMs = nowMs
                    if (nowMs - slowSinceMs >= pauseAfterMs) {
                        paused = true
                        fastSinceMs = 0L
                    }
                } else {
                    slowSinceMs = 0L
                }
            } else {
                if (rate >= RESUME_MASK_UPDATES_PER_SEC) {
                    if (fastSinceMs == 0L) fastSinceMs = nowMs
                    if (nowMs - fastSinceMs >= resumeAfterMs) {
                        paused = false
                        slowSinceMs = 0L
                    }
                } else {
                    fastSinceMs = 0L
                }
            }
            return paused
        }
    }

    /**
     * Every level reduces a real cost: model input long side first
     * (inference dominates), then blur passes and guided taps.
     * Analysis cadence is the last cost reduced: skipping offered
     * frames does not make a slow inference faster, it only makes the
     * displayed mask older. Backpressure already prevents readback
     * while inference is busy.
     */
    enum class Quality(
        val analysisEveryNFrames: Int,
        val blurPasses: Int,
        val blurDivisor: Int,
        val guidedTaps: Int,
        val modelLongSide: Int
    ) {
        FULL(1, 5, 4, 9, 384),
        REDUCED(1, 3, 4, 5, 320),
        MINIMAL(2, 2, 8, 5, 256)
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
            stats.areaFraction >= 0.0015f && stats.meanProbability >= 0.012f
        } else {
            stats.areaFraction >= 0.008f && stats.meanProbability >= 0.045f
        }

    fun subjectStrong(stats: SubjectStats): Boolean =
        stats.areaFraction >= 0.010f && stats.meanProbability >= 0.050f

    fun subjectWeak(stats: SubjectStats): Boolean =
        stats.areaFraction < 0.0015f || stats.meanProbability < 0.012f

    /**
     * Temporal presence state machine. A partial subject (legs filling
     * the frame, a person turning away) can dip below the raw threshold
     * for a few masks; dropping the effect on the first weak mask is
     * what made the room snap sharp in field video. Entry needs two
     * strong masks (or one unmistakable one), exit needs weakness
     * sustained for [exitHoldMs]. Intermediate evidence keeps the
     * current state and clears the exit timer.
     */
    class PresenceTracker(
        private val exitHoldMs: Long = 1_500L,
        private val enterMasks: Int = 2
    ) {
        var present: Boolean = false
            private set
        private var strongStreak = 0
        private var weakSinceMs = 0L

        fun reset() {
            present = false
            strongStreak = 0
            weakSinceMs = 0L
        }

        fun update(stats: SubjectStats, nowMs: Long): Boolean {
            if (!present) {
                val unmistakable = stats.areaFraction >= 0.04f &&
                    stats.meanProbability >= 0.09f
                strongStreak = if (subjectStrong(stats)) strongStreak + 1 else 0
                if (unmistakable || strongStreak >= enterMasks) {
                    present = true
                    weakSinceMs = 0L
                }
            } else if (subjectWeak(stats)) {
                if (weakSinceMs == 0L) weakSinceMs = nowMs
                if (nowMs - weakSinceMs >= exitHoldMs) {
                    present = false
                    strongStreak = 0
                    weakSinceMs = 0L
                }
            } else {
                weakSinceMs = 0L
            }
            return present
        }
    }

    /**
     * Fixed alpha calibration. MODNet already returns a matting alpha;
     * only a gentle S-curve solidifies the interior while preserving
     * its feathered edge. Never per-frame min-max normalisation, so an
     * empty room stays empty.
     */
    fun calibrateMask(mask: FloatArray): FloatArray {
        for (i in mask.indices) {
            val p = ((mask[i].coerceIn(0f, 1f) - 0.04f) / 0.92f).coerceIn(0f, 1f)
            mask[i] = p * p * (3f - 2f * p)
        }
        return mask
    }

    /**
     * Per-pixel, elapsed-time temporal smoothing, asymmetric on purpose:
     * acquiring subject pixels is fast, releasing them is slower, and
     * small probability jitter is heavily damped. Symmetric fast
     * smoothing made edges crawl and holes open in the subject whenever
     * one mask dipped; a slower release trades a faint, brief edge
     * feather for a stable cut-out. Large changes still move quickly
     * in both directions so a genuinely moving person is not dragged.
     */
    fun smoothMask(previous: FloatArray?, next: FloatArray, dtMs: Long): FloatArray {
        if (previous == null || previous.size != next.size) return next.copyOf()
        val dt = dtMs.coerceIn(1L, 250L).toFloat()
        for (i in next.indices) {
            val target = next[i].coerceIn(0f, 1f)
            val diff = target - previous[i]
            val adiff = abs(diff)
            var tau = when {
                adiff >= 0.45f -> 22f
                adiff >= 0.25f -> 38f
                adiff >= 0.12f -> 68f
                adiff >= 0.04f -> 105f
                else -> 160f
            }
            if (diff < 0f && adiff < 0.45f) tau *= 1.55f
            val alpha = 1f - exp(-dt / tau)
            previous[i] += diff * alpha
        }
        return previous
    }

    /** Backwards-compatible helper for tests/callers without a timestamp. */
    fun smoothMask(previous: FloatArray?, next: FloatArray): FloatArray =
        smoothMask(previous, next, 66L)

    /** Shifts a mask by whole pixels; borders replicate nearest edge. */
    fun shiftMask(mask: FloatArray, width: Int, height: Int, dx: Int, dy: Int): FloatArray {
        if ((dx == 0 && dy == 0) || mask.size < width * height) return mask
        val out = FloatArray(width * height)
        for (y in 0 until height) {
            val sy = (y - dy).coerceIn(0, height - 1)
            for (x in 0 until width) {
                val sx = (x - dx).coerceIn(0, width - 1)
                out[y * width + x] = mask[sy * width + sx]
            }
        }
        return out
    }

    fun shiftMask(mask: FloatArray, size: Int, dx: Int, dy: Int): FloatArray =
        shiftMask(mask, size, size, dx, dy)

    /**
     * Sub-pixel bilinear warp by global camera translation. Held masks
     * are warped on every offered frame while inference is weak/failed,
     * so the cut-out follows a pan instead of freezing in place.
     */
    fun warpMask(
        mask: FloatArray, width: Int, height: Int, dx: Float, dy: Float
    ): FloatArray {
        if ((dx == 0f && dy == 0f) || mask.size < width * height) return mask
        val out = FloatArray(width * height)
        for (y in 0 until height) {
            val sy = (y - dy).coerceIn(0f, (height - 1).toFloat())
            val y0 = sy.toInt(); val y1 = minOf(y0 + 1, height - 1); val fy = sy - y0
            for (x in 0 until width) {
                val sx = (x - dx).coerceIn(0f, (width - 1).toFloat())
                val x0 = sx.toInt(); val x1 = minOf(x0 + 1, width - 1); val fx = sx - x0
                val a = mask[y0 * width + x0]; val b = mask[y0 * width + x1]
                val c = mask[y1 * width + x0]; val d = mask[y1 * width + x1]
                out[y * width + x] =
                    (a * (1f - fx) + b * fx) * (1f - fy) +
                        (c * (1f - fx) + d * fx) * fy
            }
        }
        return out
    }

    /** Separable max-filter dilation; radius in mask texels. */
    fun dilateMask(mask: FloatArray, width: Int, height: Int, radius: Int): FloatArray {
        if (radius <= 0 || mask.size < width * height) return mask
        val tmp = FloatArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            var m = 0f
            for (k in -radius..radius) {
                m = maxOf(m, mask[y * width + (x + k).coerceIn(0, width - 1)])
            }
            tmp[y * width + x] = m
        }
        val out = FloatArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            var m = 0f
            for (k in -radius..radius) {
                m = maxOf(m, tmp[(y + k).coerceIn(0, height - 1) * width + x])
            }
            out[y * width + x] = m
        }
        return out
    }

    /**
     * Mask dilation (texels) proportional to subject/camera speed and
     * mask age: a fast pan needs a wider safety margin so the subject
     * is never eaten by its own background blur, a still scene keeps
     * tight edges.
     */
    fun motionDilationTexels(speedMaskPxPerSec: Float, maskAgeMs: Long): Float {
        val travel = speedMaskPxPerSec.coerceAtLeast(0f) *
            maskAgeMs.coerceAtLeast(0L) / 1000f
        return (1f + travel * 0.55f).coerceIn(1f, 7f)
    }

    /**
     * Strength of a held mask after evidence turned weak/failed:
     * full through the 700 ms presence hold, then a gradual fade to
     * zero at 1.8 s. Never a one-frame snap to the sharp original.
     */
    fun heldStrength(weakAgeMs: Long): Float = when {
        weakAgeMs <= 700L -> 1f
        weakAgeMs >= 1_800L -> 0f
        else -> 1f - (weakAgeMs - 700L) / 1_100f
    }

    /**
     * Estimates integer global translation between rectangular luma
     * thumbnails by exhaustive SAD search. Returns (dx, dy) in
     * thumbnail pixels plus confidence 0..1. Low-confidence estimates
     * (subject filling frame, featureless wall) must not move mask.
     */
    fun estimateTranslation(
        previous: FloatArray,
        current: FloatArray,
        width: Int,
        height: Int,
        maxShift: Int = 6
    ): Triple<Int, Int, Float> {
        if (previous.size < width * height || current.size < width * height) {
            return Triple(0, 0, 0f)
        }
        fun sad(dx: Int, dy: Int): Float {
            var sum = 0f; var count = 0
            val x0 = maxOf(0, dx); val x1 = minOf(width, width + dx)
            val y0 = maxOf(0, dy); val y1 = minOf(height, height + dy)
            for (y in y0 until y1 step 2) {
                for (x in x0 until x1 step 2) {
                    sum += abs(current[y * width + x] -
                        previous[(y - dy) * width + (x - dx)])
                    count++
                }
            }
            return if (count == 0) Float.MAX_VALUE else sum / count
        }
        val zero = sad(0, 0)
        var bestDx = 0; var bestDy = 0; var best = zero
        for (dy in -maxShift..maxShift) for (dx in -maxShift..maxShift) {
            if (dx == 0 && dy == 0) continue
            val v = sad(dx, dy)
            if (v < best) { best = v; bestDx = dx; bestDy = dy }
        }
        val confidence = if (zero <= 1e-6f) 0f else
            ((zero - best) / zero).coerceIn(0f, 1f)
        return Triple(bestDx, bestDy, confidence)
    }

    fun estimateTranslation(
        previous: FloatArray, current: FloatArray, size: Int, maxShift: Int = 6
    ): Triple<Int, Int, Float> =
        estimateTranslation(previous, current, size, size, maxShift)

    /**
     * Effect strength for a mask captured at [maskTimestampMs]. The
     * deadline adapts to measured period and is deliberately long:
     * held/warped updates normally refresh the timestamp, and if the
     * whole pipeline stalls the fade completes gradually by 1.8 s
     * instead of snapping sharp. Future timestamp is stale.
     */
    fun staleFade(
        maskTimestampMs: Long,
        nowMs: Long,
        maskPeriodMs: Float = 0f
    ): Float {
        if (maskTimestampMs <= 0L || nowMs < maskTimestampMs) return 0f
        val age = nowMs - maskTimestampMs
        val fullUntil = (maskPeriodMs * 1.8f).toLong().coerceIn(220L, 650L)
        val goneAt = maxOf(
            (maskPeriodMs * 3.2f).toLong().coerceIn(700L, 1_800L),
            fullUntil + 250L
        )
        return when {
            age <= fullUntil -> 1f
            age >= goneAt -> 0f
            else -> 1f - (age - fullUntil).toFloat() / (goneAt - fullUntil).toFloat()
        }
    }

    /**
     * Steady effect strength for measured mask rate. Below
     * [MIN_MASK_UPDATES_PER_SEC] the effect is off (the engine's
     * [RateGate] adds the sustained/hysteresis timing and ramps the
     * strength so the switch itself never snaps); at or above the
     * floor it is full.
     */
    fun rateStrength(maskUpdatesPerSec: Float): Float =
        if (maskUpdatesPerSec >= MIN_MASK_UPDATES_PER_SEC) 1f else 0f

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
    val effectStrength: Float = 1f,
    val dilateTexels: Float = 1f,
    val held: Boolean = false,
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
    val subjectArea: Float = 0f,
    val subjectMean: Float = 0f,
    val maskPeriodMs: Float = 0f,
    val effectEnabled: Boolean = true,
    val modelState: PersonSegmenter.State = PersonSegmenter.State.NOT_STARTED,
    val delegate: String = "",
    val modelName: String = "",
    val maskWidth: Int = 0,
    val maskHeight: Int = 0,
    val held: Boolean = false,
    val effectStrength: Float = 1f,
    val motionPxPerSec: Float = 0f,
    val maskTooSlow: Boolean = false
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
    private val presence = CinematicMath.PresenceTracker()
    private var subjectPresent = false
    private var previousLuma: FloatArray? = null
    private var previousLumaTimestampMs = 0L
    @Volatile private var processing = false
    private val rateGate = CinematicMath.RateGate()
    private var rateGateStrength = 1f
    private var lastGateFrameTimestampMs = 0L
    private var lastStatsLogMs = 0L
    private var maskWidth = 0
    private var maskHeight = 0
    private var weakSinceMs = 0L
    private var lastGoodMaskTimestampMs = 0L
    private var motionPxPerSec = 0f
    private var loggedSubjectPresent = false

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
            if (previous != null && previous !== Thread.currentThread()) {
                previous.join(STOP_JOIN_TIMEOUT_MS)
                if (previous.isAlive) AppLog.w("Cinematic", "previous mask thread still stopping")
            }
            running = true
            generation++
            val gen = generation
            smoothed = null
            lastGeneration = null
            presence.reset()
            subjectPresent = false
            previousLuma = null
            previousLumaTimestampMs = 0L
            rateGate.reset(); rateGateStrength = 1f
            lastGateFrameTimestampMs = 0L
            lastStatsLogMs = 0L
            maskWidth = 0; maskHeight = 0; weakSinceMs = 0L
            lastGoodMaskTimestampMs = 0L; motionPxPerSec = 0f
            loggedSubjectPresent = false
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
        if (toJoin != null && toJoin !== Thread.currentThread()) {
            // Bounded: a stuck inference/download must not hang mode
            // teardown. The generation bump above already invalidates
            // its callbacks; the daemon thread exits on its own.
            toJoin.join(STOP_JOIN_TIMEOUT_MS)
            if (toJoin.isAlive) {
                AppLog.w("Cinematic", "mask thread did not stop in time")
            }
        }
        synchronized(lifecycleLock) {
            if (thread === toJoin) thread = null
        }
    }

    /**
     * True when a new analysis frame would be used immediately. The GL
     * thread checks this before paying the analysis readback: offering
     * frames faster than inference consumes them only stalls rendering
     * and ages the mask that is actually displayed.
     */
    fun canAcceptFrame(): Boolean {
        if (!running || processing) return false
        synchronized(lock) { return pending == null }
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
                    processing = true
                }
                try {
                    if (lastGeneration != frame.generation) {
                        // Lens/front/rotation/zoom changed: never hold or
                        // smooth a mask from the previous scene.
                        lastGeneration = frame.generation
                        smoothed = null; maskWidth = 0; maskHeight = 0
                        presence.reset(); subjectPresent = false
                        previousLuma = null; previousLumaTimestampMs = 0L
                        lastMaskFrameTimestampMs = 0L; weakSinceMs = 0L
                        rateGate.reset(); rateGateStrength = 1f
                        lastGateFrameTimestampMs = 0L
                        lastGoodMaskTimestampMs = 0L; motionPxPerSec = 0f
                        loggedSubjectPresent = false
                    }
                    // Motion estimate + warp of the prior mask happen for
                    // every offered frame, including weak/failed ones:
                    // a held mask must follow the pan, not freeze.
                    val (lumaW, lumaH) = lumaDimensions(frame.bitmap)
                    val luma = lumaThumbnail(frame.bitmap, lumaW, lumaH)
                    var prior = smoothed
                    val prevLuma = previousLuma
                    val lumaDtMs = frame.timestampMs - previousLumaTimestampMs
                    if (prior != null && prevLuma != null && maskWidth > 0 &&
                        lumaDtMs in 1L..400L
                    ) {
                        val (tdx, tdy, confidence) =
                            CinematicMath.estimateTranslation(
                                prevLuma, luma, lumaW, lumaH
                            )
                        if (confidence >= 0.14f && (tdx != 0 || tdy != 0)) {
                            val dx = tdx * maskWidth.toFloat() / lumaW
                            val dy = tdy * maskHeight.toFloat() / lumaH
                            prior = CinematicMath.warpMask(
                                prior, maskWidth, maskHeight, dx, dy
                            )
                            val speed = kotlin.math.hypot(dx, dy) *
                                1000f / lumaDtMs
                            motionPxPerSec = ema(motionPxPerSec, speed)
                        } else {
                            motionPxPerSec = ema(motionPxPerSec, 0f)
                        }
                    }
                    previousLuma = luma
                    previousLumaTimestampMs = frame.timestampMs

                    val result = seg.segment(frame.bitmap, quality.modelLongSide)
                    val now = SystemClock.elapsedRealtime()
                    readbackMsEma = ema(readbackMsEma, frame.readbackMs)
                    if (!running || gen != generation) continue

                    var held = false
                    var effectStrength = 0f
                    var subject = CinematicMath.SubjectStats(0f, 0f)
                    val mask: FloatArray
                    val outWidth: Int
                    val outHeight: Int
                    if (result == null) {
                        // Download/inference failure after a subject was
                        // seen: hold/warp, never fail open sharp.
                        if (prior == null || maskWidth == 0 ||
                            (!subjectPresent && weakSinceMs == 0L)
                        ) {
                            val snapshot = CinematicStats(
                                readbackMs = readbackMsEma,
                                uploadMs = uploadMsEma,
                                droppedFrames = droppedFrames,
                                renderedFrames = renderedFrames,
                                quality = quality,
                                thermalStatus = thermalStatus(),
                                subjectPresent = false,
                                effectEnabled = false,
                                effectStrength = 0f,
                                modelState = seg.state,
                                delegate = seg.delegateName,
                                modelName = seg.modelName
                            )
                            lastStats = snapshot
                            onStats?.invoke(snapshot)
                            continue
                        }
                        if (weakSinceMs == 0L) weakSinceMs = frame.timestampMs
                        held = true
                        effectStrength = CinematicMath.heldStrength(
                            frame.timestampMs - weakSinceMs
                        )
                        subjectPresent = effectStrength > 0f
                        mask = prior; outWidth = maskWidth; outHeight = maskHeight
                    } else {
                        preprocessMsEma = ema(preprocessMsEma, result.preprocessMs)
                        inferenceMsEma = ema(inferenceMsEma, result.inferenceMs)
                        if (lastDoneMs > 0L && now > lastDoneMs) {
                            updatesPerSec = ema(
                                updatesPerSec, 1000f / (now - lastDoneMs)
                            )
                        }
                        lastDoneMs = now
                        subject = CinematicMath.subjectStats(result.mask)
                        val wasPresent = subjectPresent
                        subjectPresent = presence.update(subject, frame.timestampMs)
                        val weak = CinematicMath.subjectWeak(subject)
                        if (weak && prior != null && maskWidth > 0 &&
                            (wasPresent || subjectPresent || weakSinceMs != 0L)
                        ) {
                            // Empty/weak mask with a known subject: keep
                            // the warped last good mask. Smoothing toward
                            // empty is exactly the room-snaps-sharp defect.
                            if (weakSinceMs == 0L) weakSinceMs = frame.timestampMs
                            held = true
                            effectStrength = CinematicMath.heldStrength(
                                frame.timestampMs - weakSinceMs
                            )
                            subjectPresent = effectStrength > 0f
                            mask = prior; outWidth = maskWidth; outHeight = maskHeight
                        } else {
                            if (!weak) weakSinceMs = 0L
                            val dt = if (lastMaskFrameTimestampMs > 0L) {
                                frame.timestampMs - lastMaskFrameTimestampMs
                            } else 66L
                            val usablePrior = if (prior != null &&
                                maskWidth == result.width &&
                                maskHeight == result.height
                            ) prior else null
                            val calibrated = CinematicMath.calibrateMask(result.mask)
                            mask = CinematicMath.smoothMask(usablePrior, calibrated, dt)
                            outWidth = result.width; outHeight = result.height
                            effectStrength = if (subjectPresent) 1f else 0f
                            if (subjectPresent && !weak) {
                                lastGoodMaskTimestampMs = frame.timestampMs
                            }
                        }
                    }
                    smoothed = mask; maskWidth = outWidth; maskHeight = outHeight
                    lastMaskFrameTimestampMs = frame.timestampMs
                    if (subjectPresent != loggedSubjectPresent) {
                        loggedSubjectPresent = subjectPresent
                        AppLog.i(
                            "Cinematic",
                            "subject ${if (subjectPresent) "acquired" else "lost"} " +
                                "held=$held strength=%.2f area=%.3f mean=%.3f model=%s"
                                    .format(
                                        java.util.Locale.US, effectStrength,
                                        subject.areaFraction,
                                        subject.meanProbability, seg.modelName
                                    )
                        )
                    }

                    val thermal = thermalStatus()
                    quality = CinematicMath.qualityFor(
                        quality, updatesPerSec, thermal, inferenceMsEma
                    )
                    // Specification gate: sustained below 10 masks/s
                    // turns the effect off with a HUD warning. The
                    // strength ramps over ~400 ms of frame time so
                    // neither pausing nor resuming snaps, and inference
                    // keeps probing while paused.
                    val wasPaused = rateGate.paused
                    val maskTooSlow = rateGate.update(updatesPerSec, now)
                    if (maskTooSlow != wasPaused) {
                        AppLog.w(
                            "Cinematic",
                            "mask rate gate paused=%s mask/s=%.1f quality=%s"
                                .format(
                                    java.util.Locale.US,
                                    maskTooSlow, updatesPerSec, quality
                                )
                        )
                    }
                    val gateDtMs = if (lastGateFrameTimestampMs > 0L) {
                        (frame.timestampMs - lastGateFrameTimestampMs)
                            .coerceIn(0L, 250L)
                    } else {
                        33L
                    }
                    lastGateFrameTimestampMs = frame.timestampMs
                    val gateTarget = if (maskTooSlow) 0f else 1f
                    val gateStep = gateDtMs / 400f
                    rateGateStrength = when {
                        rateGateStrength < gateTarget ->
                            minOf(gateTarget, rateGateStrength + gateStep)
                        rateGateStrength > gateTarget ->
                            maxOf(gateTarget, rateGateStrength - gateStep)
                        else -> rateGateStrength
                    }
                    effectStrength *= rateGateStrength
                    val effectEnabled = effectStrength > 0.001f && !maskTooSlow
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
                        subjectArea = subject.areaFraction,
                        subjectMean = subject.meanProbability,
                        maskPeriodMs = if (updatesPerSec > 0f) {
                            1000f / updatesPerSec
                        } else 0f,
                        effectEnabled = effectEnabled,
                        modelState = seg.state,
                        delegate = seg.delegateName,
                        modelName = seg.modelName,
                        maskWidth = outWidth,
                        maskHeight = outHeight,
                        held = held,
                        effectStrength = effectStrength,
                        motionPxPerSec = motionPxPerSec,
                        maskTooSlow = maskTooSlow
                    )
                    lastStats = snapshot
                    if (now - lastStatsLogMs >= 5_000L) {
                        lastStatsLogMs = now
                        AppLog.i(
                            "Cinematic",
                            "mask/s=%.1f ageMs=%d readbackMs=%.2f preprocessMs=%.2f " +
                                "inferenceMs=%.2f uploadMs=%.2f delegate=%s model=%s " +
                                "mask=%dx%d quality=%s subject=%s held=%s strength=%.2f " +
                                "area=%.3f mean=%.3f motionPxS=%.0f effect=%s state=%s " +
                                "dropped=%d rendered=%d".format(
                                    java.util.Locale.US,
                                    snapshot.maskUpdatesPerSec, snapshot.maskAgeMs,
                                    snapshot.readbackMs, snapshot.preprocessMs,
                                    snapshot.inferenceMs, snapshot.uploadMs,
                                    snapshot.delegate, snapshot.modelName,
                                    snapshot.maskWidth, snapshot.maskHeight,
                                    snapshot.quality, snapshot.subjectPresent,
                                    snapshot.held, snapshot.effectStrength,
                                    snapshot.subjectArea, snapshot.subjectMean,
                                    snapshot.motionPxPerSec,
                                    snapshot.effectEnabled, snapshot.modelState,
                                    snapshot.droppedFrames, snapshot.renderedFrames
                                )
                        )
                    }
                    onMask?.invoke(
                        CinematicMaskUpdate(
                            mask = mask.copyOf(),
                            width = outWidth,
                            height = outHeight,
                            frameTimestampMs = frame.timestampMs,
                            subjectPresent = subjectPresent,
                            effectEnabled = effectEnabled,
                            generation = frame.generation,
                            effectStrength = effectStrength,
                            dilateTexels = CinematicMath.motionDilationTexels(
                                motionPxPerSec,
                                (now - frame.timestampMs).coerceAtLeast(0L) +
                                    snapshot.maskPeriodMs.toLong()
                            ),
                            held = held,
                            stats = snapshot
                        )
                    )
                    onStats?.invoke(snapshot)
                } catch (e: Throwable) {
                    // Never crash recording; GL stale fade is gradual and
                    // the next offered frame retries the held mask.
                    AppLog.w("Cinematic", "mask engine frame failed", e)
                } finally {
                    processing = false
                    frame.release()
                }
            }
        } finally {
            seg.close()
            if (segmenter === seg) segmenter = null
        }
    }

    private fun lumaDimensions(bitmap: Bitmap): Pair<Int, Int> =
        if (bitmap.height >= bitmap.width) LUMA_SHORT to LUMA_LONG
        else LUMA_LONG to LUMA_SHORT

    /** Rectangular luma thumbnail in analysis orientation. */
    private fun lumaThumbnail(bitmap: Bitmap, width: Int, height: Int): FloatArray {
        val out = FloatArray(width * height)
        if (bitmap.width <= 0 || bitmap.height <= 0) return out
        val row = IntArray(bitmap.width)
        for (y in 0 until height) {
            val sy = (y * bitmap.height / height).coerceIn(0, bitmap.height - 1)
            bitmap.getPixels(row, 0, bitmap.width, 0, sy, bitmap.width, 1)
            for (x in 0 until width) {
                val sx = (x * bitmap.width / width).coerceIn(0, bitmap.width - 1)
                val c = row[sx]
                out[y * width + x] = (
                    0.299f * ((c shr 16) and 0xFF) +
                        0.587f * ((c shr 8) and 0xFF) +
                        0.114f * (c and 0xFF)
                    ) / 255f
            }
        }
        return out
    }

    private companion object {
        const val STOP_JOIN_TIMEOUT_MS = 1_500L
        const val LUMA_SHORT = 48
        const val LUMA_LONG = 84
    }
}
