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
 * A person-specific Selfie Segmentation mask ([PersonSegmenter])
 * runs asynchronously on the newest offered frame only. The GL renderer
 * never waits for inference and fades the effect out when the mask is
 * stale, no person is present, or the measured mask rate is too slow for
 * the cut-out to stay registered with the scene.
 */
object CinematicMath {
    const val TARGET_MASK_UPDATES_PER_SEC = 15f
    const val MIN_MASK_UPDATES_PER_SEC = 5f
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
        // Analysis cadence is deliberately the last cost reduced:
        // skipping offered frames does not make a slow inference faster,
        // it only makes the displayed mask older. Backpressure in the
        // engine already prevents readback while inference is busy.
        FULL(1, 5, 4, 9),
        REDUCED(1, 3, 4, 5),
        MINIMAL(2, 2, 8, 5)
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
            stats.areaFraction >= 0.0025f && stats.meanProbability >= 0.022f
        } else {
            stats.areaFraction >= 0.010f && stats.meanProbability >= 0.070f
        }

    fun subjectStrong(stats: SubjectStats): Boolean =
        stats.areaFraction >= 0.012f && stats.meanProbability >= 0.075f

    fun subjectWeak(stats: SubjectStats): Boolean =
        stats.areaFraction < 0.0025f || stats.meanProbability < 0.022f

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
        private val exitHoldMs: Long = 700L,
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
                val unmistakable = stats.areaFraction >= 0.05f &&
                    stats.meanProbability >= 0.12f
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
     * Probability calibration for the selfie model. Its raw output is
     * soft around clothing/skin boundaries; a gentle S-curve makes the
     * subject interior solid (no semi-transparent legs) while keeping
     * a feathered edge for the guided upsample. This is a fixed curve,
     * not per-frame min-max normalisation, so an empty room stays empty.
     */
    fun calibrateMask(mask: FloatArray): FloatArray {
        for (i in mask.indices) {
            val p = ((mask[i].coerceIn(0f, 1f) - 0.10f) / 0.80f).coerceIn(0f, 1f)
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
                adiff >= 0.45f -> 34f
                adiff >= 0.25f -> 58f
                adiff >= 0.12f -> 95f
                adiff >= 0.04f -> 150f
                else -> 230f
            }
            if (diff < 0f && adiff < 0.45f) tau *= 1.9f
            val alpha = 1f - exp(-dt / tau)
            previous[i] += diff * alpha
        }
        return previous
    }

    /** Backwards-compatible helper for tests/callers without a timestamp. */
    fun smoothMask(previous: FloatArray?, next: FloatArray): FloatArray =
        smoothMask(previous, next, 66L)

    /**
     * Shifts a square mask by whole pixels (global camera-motion
     * compensation). Vacated borders replicate the nearest edge row or
     * column instead of injecting a hard zero seam.
     */
    fun shiftMask(mask: FloatArray, size: Int, dx: Int, dy: Int): FloatArray {
        if ((dx == 0 && dy == 0) || mask.size < size * size) return mask
        val out = FloatArray(size * size)
        for (y in 0 until size) {
            val sy = (y - dy).coerceIn(0, size - 1)
            for (x in 0 until size) {
                val sx = (x - dx).coerceIn(0, size - 1)
                out[y * size + x] = mask[sy * size + sx]
            }
        }
        return out
    }

    /**
     * Estimates integer global translation between two square luma
     * thumbnails by exhaustive SAD search. Returns (dx, dy) in
     * thumbnail pixels plus a confidence in 0..1: how much better the
     * best shift is than no shift. Low-confidence estimates (a subject
     * filling the frame, a featureless wall) must not move the mask.
     */
    fun estimateTranslation(
        previous: FloatArray,
        current: FloatArray,
        size: Int,
        maxShift: Int = 6
    ): Triple<Int, Int, Float> {
        if (previous.size < size * size || current.size < size * size) {
            return Triple(0, 0, 0f)
        }
        fun sad(dx: Int, dy: Int): Float {
            var sum = 0f
            var count = 0
            // (dx, dy) is the shift to apply to the previous frame to
            // align it with the current one: current[y][x] is compared
            // with previous[y - dy][x - dx].
            val x0 = maxOf(0, dx)
            val x1 = minOf(size, size + dx)
            val y0 = maxOf(0, dy)
            val y1 = minOf(size, size + dy)
            // Stride 2: a quarter of the samples is plenty for a
            // global-motion estimate and keeps this off the critical
            // path of the mask period.
            for (y in y0 until y1 step 2) {
                for (x in x0 until x1 step 2) {
                    sum += abs(
                        current[y * size + x] -
                            previous[(y - dy) * size + (x - dx)]
                    )
                    count++
                }
            }
            return if (count == 0) Float.MAX_VALUE else sum / count
        }
        val zero = sad(0, 0)
        var bestDx = 0
        var bestDy = 0
        var best = zero
        for (dy in -maxShift..maxShift) {
            for (dx in -maxShift..maxShift) {
                if (dx == 0 && dy == 0) continue
                val v = sad(dx, dy)
                if (v < best) {
                    best = v
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        val confidence = if (zero <= 1e-6f) 0f else
            ((zero - best) / zero).coerceIn(0f, 1f)
        return Triple(bestDx, bestDy, confidence)
    }

    /**
     * Effect strength for a mask captured at [maskTimestampMs].
     *
     * The deadline adapts to the measured mask period. A fixed
     * 180-250 ms fade saw-tooths whenever inference runs slower than
     * about 5.5 masks/s: every mask starts fading before its successor
     * arrives, which reads as flicker even when segmentation is stable.
     * Full strength now lasts 1.6 periods (clamped 180-420 ms) and the
     * fade completes at 2.4 periods (clamped 300-650 ms). A future
     * timestamp (clock-domain mistake) is treated as stale.
     */
    fun staleFade(
        maskTimestampMs: Long,
        nowMs: Long,
        maskPeriodMs: Float = 0f
    ): Float {
        if (maskTimestampMs <= 0L || nowMs < maskTimestampMs) return 0f
        val age = nowMs - maskTimestampMs
        val fullUntil = (maskPeriodMs * 1.6f).toLong().coerceIn(180L, 420L)
        val goneAt = maxOf(
            (maskPeriodMs * 2.4f).toLong().coerceIn(300L, 650L),
            fullUntil + 70L
        )
        return when {
            age <= fullUntil -> 1f
            age >= goneAt -> 0f
            else -> 1f - (age - fullUntil).toFloat() / (goneAt - fullUntil).toFloat()
        }
    }

    /**
     * Steady effect strength for a measured mask rate. A slow mask is
     * applied more weakly instead of being switched off outright, so
     * the transition is a gentle reduction in blur rather than the
     * whole room snapping sharp.
     */
    fun rateStrength(maskUpdatesPerSec: Float): Float = when {
        maskUpdatesPerSec <= 0f -> 0f
        maskUpdatesPerSec >= 12f -> 1f
        maskUpdatesPerSec <= 5f -> 0.45f
        else -> 0.45f + (maskUpdatesPerSec - 5f) / 7f * 0.55f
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
        requiredMs: Long = 2_500L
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
    val subjectArea: Float = 0f,
    val subjectMean: Float = 0f,
    val maskPeriodMs: Float = 0f,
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
    private val presence = CinematicMath.PresenceTracker()
    private var subjectPresent = false
    private var previousLuma: FloatArray? = null
    private var previousLumaTimestampMs = 0L
    @Volatile private var processing = false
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
            presence.reset()
            subjectPresent = false
            previousLuma = null
            previousLumaTimestampMs = 0L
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

    /**
     * True when a new analysis frame would be used immediately. The GL
     * thread checks this before paying the 256x256 readback: offering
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
                        presence.reset()
                        subjectPresent = false
                        previousLuma = null
                        previousLumaTimestampMs = 0L
                        lastMaskFrameTimestampMs = 0L
                    }
                    val subject = CinematicMath.subjectStats(result.mask)
                    subjectPresent = presence.update(subject, frame.timestampMs)
                    val dt = if (lastMaskFrameTimestampMs > 0L) {
                        frame.timestampMs - lastMaskFrameTimestampMs
                    } else {
                        66L
                    }
                    // Global camera-motion compensation: shift the
                    // previous mask by the dominant scene translation
                    // before smoothing, so a pan does not leave a sharp
                    // ghost where the subject was one mask ago. Only
                    // confident estimates move anything.
                    val luma = lumaThumbnail(frame.bitmap)
                    val prevLuma = previousLuma
                    var prior = smoothed
                    if (prior != null && prevLuma != null &&
                        frame.timestampMs - previousLumaTimestampMs in 1L..300L
                    ) {
                        val (tdx, tdy, confidence) =
                            CinematicMath.estimateTranslation(
                                prevLuma, luma, LUMA_SIZE
                            )
                        if (confidence >= 0.18f && (tdx != 0 || tdy != 0)) {
                            val scale = CinematicMath.MASK_SIZE / LUMA_SIZE
                            prior = CinematicMath.shiftMask(
                                prior, CinematicMath.MASK_SIZE,
                                tdx * scale, tdy * scale
                            )
                        }
                    }
                    previousLuma = luma
                    previousLumaTimestampMs = frame.timestampMs
                    val calibrated = CinematicMath.calibrateMask(result.mask)
                    val mask = CinematicMath.smoothMask(prior, calibrated, dt)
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
                        subjectArea = subject.areaFraction,
                        subjectMean = subject.meanProbability,
                        maskPeriodMs = if (updatesPerSec > 0f) {
                            1000f / updatesPerSec
                        } else {
                            0f
                        },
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
                                "subject=%s area=%.3f mean=%.3f effect=%s model=%s dropped=%d rendered=%d".format(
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
                                    snapshot.subjectArea,
                                    snapshot.subjectMean,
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
                    processing = false
                    frame.release()
                }
            }
        } finally {
            seg.close()
            if (segmenter === seg) segmenter = null
        }
    }

    /** 64x64 luma thumbnail sampled from the 256x256 analysis bitmap. */
    private fun lumaThumbnail(bitmap: Bitmap): FloatArray {
        val size = LUMA_SIZE
        val step = CinematicMath.MASK_SIZE / size
        val out = FloatArray(size * size)
        if (bitmap.width < CinematicMath.MASK_SIZE ||
            bitmap.height < CinematicMath.MASK_SIZE
        ) {
            return out
        }
        val row = IntArray(CinematicMath.MASK_SIZE)
        for (y in 0 until size) {
            bitmap.getPixels(
                row, 0, CinematicMath.MASK_SIZE,
                0, y * step, CinematicMath.MASK_SIZE, 1
            )
            for (x in 0 until size) {
                val c = row[x * step]
                out[y * size + x] = (
                    0.299f * ((c shr 16) and 0xFF) +
                        0.587f * ((c shr 8) and 0xFF) +
                        0.114f * (c and 0xFF)
                    ) / 255f
            }
        }
        return out
    }

    private companion object {
        const val LUMA_SIZE = 64
    }
}
