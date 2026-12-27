package it.frafol.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.os.PowerManager
import android.os.SystemClock
import kotlin.math.abs

/**
 * Cinematic mode: 1080p30 video with a blurred background.
 *
 * The subject mask comes from the bundled u2netp salient-object model
 * ([BokehModels], the same one Portrait live preview uses) running on a
 * dedicated thread at low resolution. MiDaS is deliberately not run per
 * frame. The GL renderer never waits for inference: it composites with the
 * most recent mask, and frames offered while inference is busy replace the
 * pending one instead of queueing, so mask latency stays bounded.
 */
object CinematicMath {
    /** Mask updates per second the pipeline aims for; below [MIN_MASK_UPDATES_PER_SEC] quality degrades. */
    const val TARGET_MASK_UPDATES_PER_SEC = 15f
    const val MIN_MASK_UPDATES_PER_SEC = 12f

    /** Offer one analysis frame every N camera frames (30 fps / 2 = 15 offers/s). */
    const val ANALYSIS_EVERY_N_FRAMES = 2

    enum class Quality(val analysisLongSide: Int, val blurLongSide: Int, val blurRadiusScale: Float) {
        FULL(320, 480, 1f),
        REDUCED(256, 360, 0.8f),
        MINIMAL(192, 270, 0.6f)
    }

    /**
     * Quality policy from measured mask rate and thermal status. Severe
     * thermals or a mask rate under the 12-15/s floor step quality down
     * instead of dropping recorded frames; recovery steps back up only when
     * both signals are healthy, so it does not oscillate every second.
     */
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
            maskUpdatesPerSec in 0.1f..MIN_MASK_UPDATES_PER_SEC && current != Quality.MINIMAL ->
                if (current == Quality.FULL) Quality.REDUCED else Quality.MINIMAL
            inferenceMs > 80f && current == Quality.FULL -> Quality.REDUCED
            !moderate && maskUpdatesPerSec >= TARGET_MASK_UPDATES_PER_SEC && inferenceMs < 45f ->
                Quality.FULL
            else -> current
        }
    }

    /**
     * Motion-adaptive temporal smoothing of the subject mask. A still subject
     * gets a heavy EMA (no edge trembling); a moving subject raises the new
     * mask weight so the cut-out does not lag behind. Returns the smoothed
     * mask in [previous] (or a copy of [next] when sizes differ).
     */
    fun smoothMask(previous: FloatArray?, next: FloatArray): FloatArray {
        if (previous == null || previous.size != next.size) return next.copyOf()
        var diff = 0f
        for (i in next.indices) diff += abs(next[i] - previous[i])
        val meanDiff = if (next.isEmpty()) 0f else diff / next.size
        // 0.30 new weight when still, up to 0.85 when the subject moves a lot.
        val alpha = (0.30f + meanDiff * 2f).coerceIn(0.30f, 0.85f)
        for (i in next.indices) {
            previous[i] += (next[i] - previous[i]) * alpha
        }
        return previous
    }

    /** Blur radius in output pixels for an intensity 0..1 at 1080p. */
    fun blurRadiusPx(intensity: Float, outputHeight: Int): Float =
        intensity.coerceIn(0f, 1f) * outputHeight.coerceAtLeast(1) * 0.022f

    /** A rendered frame later than this at 30 fps counts as dropped. */
    fun isDroppedFrame(intervalNs: Long): Boolean = intervalNs > 50_000_000L
}

data class CinematicStats(
    val inferenceMs: Float = 0f,
    val maskUpdatesPerSec: Float = 0f,
    val droppedFrames: Long = 0L,
    val renderedFrames: Long = 0L,
    val quality: CinematicMath.Quality = CinematicMath.Quality.FULL,
    val thermalStatus: Int = PowerManager.THERMAL_STATUS_NONE
)

/**
 * Owns the inference thread. [offer] is called from the GL thread with a
 * low-resolution upright frame; it never blocks. The newest frame wins.
 */
class CinematicMaskEngine(private val context: Context) {
    @Volatile var onMask: ((FloatArray, Int, Int, CinematicStats) -> Unit)? = null
    @Volatile var onStats: ((CinematicStats) -> Unit)? = null

    private val lock = Object()
    private val lifecycleLock = Object()
    @Volatile private var generation = 0
    private var pending: Bitmap? = null
    @Volatile private var running = false
    private var thread: Thread? = null
    private var smoothed: FloatArray? = null
    private var smoothedW = 0
    private var smoothedH = 0

    @Volatile var quality: CinematicMath.Quality = CinematicMath.Quality.FULL
        private set
    @Volatile private var inferenceMsEma = 0f
    @Volatile private var updatesPerSec = 0f
    @Volatile var droppedFrames = 0L
    @Volatile var renderedFrames = 0L

    fun noteRenderedFrame(intervalNs: Long) {
        renderedFrames++
        if (CinematicMath.isDroppedFrame(intervalNs)) droppedFrames++
    }

    fun stats(thermalStatus: Int): CinematicStats = CinematicStats(
        inferenceMs = inferenceMsEma,
        maskUpdatesPerSec = updatesPerSec,
        droppedFrames = droppedFrames,
        renderedFrames = renderedFrames,
        quality = quality,
        thermalStatus = thermalStatus
    )

    fun start() {
        synchronized(lifecycleLock) {
            if (running) return
            // Never run two inference threads: if a previous stop is still
            // draining an inference, wait for that thread to actually exit
            // before starting another. The generation guard also stops an
            // old loop from resurrecting when running flips back to true.
            val previous = thread
            if (previous != null && previous !== Thread.currentThread()) {
                previous.join()
            }
            running = true
            generation++
            val gen = generation
            smoothed = null
            droppedFrames = 0L
            renderedFrames = 0L
            thread = Thread({ loop(gen) }, "CinematicMask").apply { isDaemon = true; start() }
        }
    }

    fun stop() {
        val toJoin: Thread?
        synchronized(lifecycleLock) {
            running = false
            generation++
            synchronized(lock) {
                pending?.recycle()
                pending = null
                lock.notifyAll()
            }
            toJoin = thread
        }
        // Wait for the inference thread to exit instead of orphaning it:
        // repeated start/stop (mode switches, slider) must not accumulate
        // duplicate threads competing for the model.
        if (toJoin != null && toJoin !== Thread.currentThread()) {
            toJoin.join()
        }
        synchronized(lifecycleLock) {
            if (thread === toJoin) thread = null
        }
    }

    /** Non-blocking: replaces any frame inference has not picked up yet. */
    fun offer(frame: Bitmap) {
        if (!running) {
            frame.recycle()
            return
        }
        synchronized(lock) {
            pending?.recycle()
            pending = frame
            lock.notifyAll()
        }
    }

    private fun loop(gen: Int) {
        var lastDoneMs = 0L
        while (running && gen == generation) {
            val frame: Bitmap
            synchronized(lock) {
                while (running && gen == generation && pending == null) lock.wait(250L)
                frame = pending ?: continue
                pending = null
            }
            val t0 = SystemClock.elapsedRealtime()
            try {
                // Mask at half the analysis size: enough for a soft cut-out,
                // cheap to upload as a GL texture every update.
                val maskW = (frame.width / 2).coerceAtLeast(16)
                val maskH = (frame.height / 2).coerceAtLeast(16)
                val raw = BokehModels.segment(
                    context, frame, maskW, maskH, PointF(0.5f, 0.5f), highQuality = false
                )
                if (raw != null && running && gen == generation) {
                    if (smoothedW != maskW || smoothedH != maskH) {
                        smoothed = null
                        smoothedW = maskW
                        smoothedH = maskH
                    }
                    val mask = CinematicMath.smoothMask(smoothed, raw)
                    smoothed = mask
                    val now = SystemClock.elapsedRealtime()
                    val ms = (now - t0).toFloat()
                    inferenceMsEma = if (inferenceMsEma == 0f) ms else inferenceMsEma * 0.7f + ms * 0.3f
                    if (lastDoneMs > 0L && now > lastDoneMs) {
                        val rate = 1000f / (now - lastDoneMs)
                        updatesPerSec = if (updatesPerSec == 0f) rate else updatesPerSec * 0.7f + rate * 0.3f
                    }
                    lastDoneMs = now
                    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    val thermal = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
                    } else {
                        PowerManager.THERMAL_STATUS_NONE
                    }
                    quality = CinematicMath.qualityFor(quality, updatesPerSec, thermal, inferenceMsEma)
                    val snapshot = stats(thermal)
                    // Copy: the EMA buffer keeps mutating on this thread.
                    onMask?.invoke(mask.copyOf(), maskW, maskH, snapshot)
                    onStats?.invoke(snapshot)
                }
            } catch (_: Throwable) {
                // A failed inference keeps the previous mask; never crash recording.
            } finally {
                frame.recycle()
            }
        }
    }
}
