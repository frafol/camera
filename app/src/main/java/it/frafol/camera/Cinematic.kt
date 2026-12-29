package it.frafol.camera

import android.content.Context
import android.graphics.Bitmap
import android.os.PowerManager
import android.os.SystemClock

/**
 * Cinematic two-stage mode.
 *
 * Stage 1 records a sharp master (video + audio, always saved) and
 * shows a delayed preview: each queued frame is composed only with
 * its own Selfie-segmenter mask, matched by exact timestamp. Stage 2
 * ([CinematicRenderService]) renders the blur offline from the master
 * with MODNet on every frame, bidirectional temporal filtering and
 * guided upsampling, copying the audio unchanged.
 *
 * The old realtime method (hold/warp/fade of stale masks, rate gate
 * pausing the effect) is gone: it smeared masks across frames and
 * turned the effect off mid-recording.
 */
object CinematicMath {
    // Offline-only analysis size. 224x384 upscaled 4.8x to the
    // 1080x1920 output made hair/ear edges visibly coarse in the
    // 2026-12-29 field render; stage 2 has no realtime budget, so
    // MODNet runs at 288x512 (3.75x upscale) and only render time
    // grows. Preview stays on the 256 Selfie model.
    const val MASK_SHORT_SIDE = 288
    const val MASK_LONG_SIDE = 512

    /** Offline MODNet analysis dimensions in output orientation. */
    fun analysisDimensions(portrait: Boolean): Pair<Int, Int> =
        if (portrait) MASK_SHORT_SIDE to MASK_LONG_SIDE
        else MASK_LONG_SIDE to MASK_SHORT_SIDE

    /**
     * Vertically flips RGBA rows from [src] into [dst] (GL readback is
     * bottom-up, Bitmap is top-down). Only [width] * 4 bytes per row
     * are copied: copying the whole long-side scratch row in portrait
     * underflowed the source buffer on every frame.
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

    /** Byte-array variant used by the offline renderer readback. */
    fun flipRgbaRows(rgba: ByteArray, width: Int, height: Int): ByteArray {
        val rowBytes = width * 4
        require(rgba.size >= rowBytes * height) { "RGBA buffer too small" }
        val out = ByteArray(rowBytes * height)
        for (y in 0 until height) {
            System.arraycopy(
                rgba, (height - 1 - y) * rowBytes, out, y * rowBytes, rowBytes
            )
        }
        return out
    }

    /**
     * Converts a top-down (bitmap-order) person mask to GL texture
     * bytes. GL v=0 is the first uploaded row and the compose quad's
     * vUv.y=0 is the frame bottom, so rows must be flipped on upload.
     * The preview always did this inline; the offline renderer did
     * not, so rendered masks were vertically flipped (wide torso
     * matte over the ceiling, narrow head matte over the chest:
     * hair, ears and shoulders blurred while the face stayed sharp,
     * field report 2026-12-29). Both stages share this one helper
     * so they can never diverge again.
     */
    fun maskToGlBytes(mask: FloatArray, width: Int, height: Int): ByteArray {
        require(width > 0 && height > 0 && mask.size >= width * height) {
            "mask buffer too small"
        }
        val out = ByteArray(width * height)
        for (y in 0 until height) {
            val srcRow = (height - 1 - y) * width
            val dstRow = y * width
            for (x in 0 until width) {
                out[dstRow + x] =
                    (mask[srcRow + x].coerceIn(0f, 1f) * 255f).toInt().toByte()
            }
        }
        return out
    }

    /**
     * Packs matte + CoC + foreground + disparity into one RGBA GL
     * texture (rows flipped like [maskToGlBytes]). One texture keeps
     * preview and offline compose on identical layer data.
     */
    fun packedMaskToGlBytes(
        mask: FloatArray,
        coc: FloatArray?,
        foreground: FloatArray?,
        depth: FloatArray?,
        width: Int,
        height: Int
    ): ByteArray {
        require(width > 0 && height > 0 && mask.size >= width * height) {
            "mask buffer too small"
        }
        val out = ByteArray(width * height * 4)
        fun byteAt(plane: FloatArray?, index: Int, fallback: Float): Byte {
            val v = plane?.getOrNull(index) ?: fallback
            return (v.coerceIn(0f, 1f) * 255f).toInt().toByte()
        }
        for (y in 0 until height) {
            val srcRow = (height - 1 - y) * width
            val dstRow = y * width * 4
            for (x in 0 until width) {
                val src = srcRow + x
                val dst = dstRow + x * 4
                out[dst] = byteAt(mask, src, 0f)
                out[dst + 1] = byteAt(coc, src, 1f)
                out[dst + 2] = byteAt(foreground, src, 0f)
                out[dst + 3] = byteAt(depth, src, 0f)
            }
        }
        return out
    }

    /**
     * Blur/compose cost levels. Both stages run FULL: preview cost is
     * bounded by the Selfie model, offline render has no realtime
     * budget. The enum stays so GL pass parameters have one home.
     */
    enum class Quality(
        val blurPasses: Int,
        val blurDivisor: Int,
        val guidedTaps: Int,
        val modelLongSide: Int
    ) {
        FULL(5, 4, 9, 384),
        REDUCED(3, 4, 5, 320),
        MINIMAL(2, 8, 5, 256)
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

    /** True when the mask is effectively an empty room. */
    fun subjectWeak(stats: SubjectStats): Boolean =
        stats.areaFraction < 0.0015f || stats.meanProbability < 0.012f

    /**
     * Preview Selfie calibration: suppress the lowest soft band
     * (bedding/furniture wash) without shrinking a moving subject.
     * The firmer 0.18/0.64 curve shipped in 1.10.15 clipped limbs and
     * hair in motion (field report: preview worse moving), so this
     * curve only removes p < 0.12 and keeps mid probabilities usable;
     * disconnected false subjects are component cleanup's job.
     */
    fun calibratePreviewMask(mask: FloatArray): FloatArray {
        for (i in mask.indices) {
            val p = ((mask[i].coerceIn(0f, 1f) - 0.12f) / 0.76f)
                .coerceIn(0f, 1f)
            mask[i] = p * p * (3f - 2f * p)
        }
        return mask
    }

    /**
     * Fixed alpha calibration. MODNet already returns a matting alpha;
     * only a gentle S-curve solidifies the interior while preserving
     * its feathered edge. Never per-frame min-max normalisation, so an
     * empty room stays empty.
     */
    fun calibrateMask(mask: FloatArray): FloatArray {
        for (i in mask.indices) {
            val p = ((mask[i].coerceIn(0f, 1f) - 0.03f) / 0.94f).coerceIn(0f, 1f)
            // Half-strength S-curve: the full smoothstep steepened
            // the feathered hair/ear band frame to frame (edge
            // flicker) and pushed mid-alpha edge texels toward
            // background. Interior still solidifies.
            val s = p * p * (3f - 2f * p)
            mask[i] = p * 0.5f + s * 0.5f
        }
        return mask
    }

    /** Canonical composed-frame dimensions for a display rotation. */
    fun outputDimensions(displayRotationDegrees: Int): Pair<Int, Int> =
        when (((displayRotationDegrees % 360) + 360) % 360) {
            90, 270 -> 1920 to 1080
            else -> 1080 to 1920
        }

    fun isDroppedFrame(intervalNs: Long): Boolean = intervalNs > 50_000_000L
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
    val coc: FloatArray? = null,
    val foreground: FloatArray? = null,
    val depth: FloatArray? = null,
    /** Local background estimate B RGB, GL row order, analysis size. */
    val backgroundColourGlBytes: ByteArray? = null,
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
    val modelDownloadPercent: Int = -1,
    val renderModelState: PersonSegmenter.State = PersonSegmenter.State.NOT_STARTED,
    val renderModelDownloadPercent: Int = -1,
    val delegate: String = "",
    val modelName: String = "",
    val maskWidth: Int = 0,
    val maskHeight: Int = 0,
    val effectStrength: Float = 1f,
    val depthMs: Float = 0f,
    val depthProvider: String = "",
    val depthState: CinematicDepth.State = CinematicDepth.State.NOT_STARTED,
    val depthDownloadPercent: Int = -1,
    val focusDisparity: Float = 0f,
    val subjectIdentity: Int = 0,
    val subjectLocked: Boolean = false,
    val subjectCentroidX: Float = 0.5f,
    val subjectCentroidY: Float = 0.5f,
    val subjectMissedFrames: Int = 0
)

/**
 * Stage-1 preview mask engine.
 *
 * Runs only the lightweight Selfie model. Every offered frame produces
 * exactly one update carrying that frame's own timestamp and
 * generation: a real mask, or an empty mask when the model is still
 * downloading / failed / sees no subject. The GL preview queue only
 * ever composes a frame with the update whose timestamp matches it
 * exactly. There is deliberately no hold, warp, fade, smoothing across
 * frames or rate gate here: those were the old realtime method and
 * they are what smeared masks across different frames. Temporal
 * stabilisation lives in the offline render, where future frames are
 * available. The preview simply runs at inference rate, delayed by
 * the queue, while the recorded master stays sharp at full rate.
 */
class CinematicMaskEngine(private val context: Context) {
    @Volatile var onMask: ((CinematicMaskUpdate) -> Unit)? = null
    @Volatile var onStats: ((CinematicStats) -> Unit)? = null

    /** User tap seed in output-normalized coordinates, if any. */
    @Volatile var subjectSeedX: Float? = null
    @Volatile var subjectSeedY: Float? = null

    /** Simulated aperture for depth-of-field CoC, f/1.4..f/16. */
    @Volatile var aperture: Float = 2.8f

    /** Settings debug toggle: verbose per-second preview logs. */
    @Volatile var debugEnabled: Boolean = false

    /**
     * Render-model (MODNet) prefetcher, created with the engine so
     * entering Cinematic starts BOTH downloads visibly instead of the
     * render discovering a missing 26 MB model after recording.
     * Cached models report READY immediately: no download is asked
     * for again, and the HUD says so.
     */
    @Volatile private var renderPrefetch: PersonSegmenter? = null
    @Volatile private var depthPrefetch: CinematicDepth? = null

    fun retryModelDownloads() {
        PersonSegmenter.clearDownloadBackoff()
        CinematicDepth.clearDownloadBackoff()
        renderPrefetch?.prefetch()
        depthPrefetch?.prefetch()
    }

    private val lock = Object()
    private val lifecycleLock = Object()
    @Volatile private var generation = 0
    private var pending: CinematicFrame? = null
    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile private var processing = false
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
            if (previous != null && previous !== Thread.currentThread()) {
                previous.join(STOP_JOIN_TIMEOUT_MS)
                if (previous.isAlive) {
                    AppLog.w("Cinematic", "previous preview mask thread still stopping")
                }
            }
            running = true
            generation++
            val gen = generation
            lastStatsLogMs = 0L
            droppedFrames = 0L
            renderedFrames = 0L
            inferenceMsEma = 0f
            preprocessMsEma = 0f
            readbackMsEma = 0f
            updatesPerSec = 0f
            thread = Thread({ loop(gen) }, "CinematicPreviewMask").apply {
                isDaemon = true
                start()
            }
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
            toJoin.join(STOP_JOIN_TIMEOUT_MS)
            if (toJoin.isAlive) {
                AppLog.w("Cinematic", "preview mask thread did not stop in time")
            }
        }
        synchronized(lifecycleLock) {
            if (thread === toJoin) thread = null
        }
    }

    /**
     * True only when the next offered frame will be processed next.
     * The GL thread checks this before queueing a preview frame, so a
     * queued frame is never replaced by a newer one and its mask can
     * never land on a different frame.
     */
    fun canAcceptFrame(): Boolean {
        if (!running || processing) return false
        synchronized(lock) { return pending == null }
    }

    /**
     * Offers one frame. Returns false (and releases the frame) when
     * inference is busy; the caller must then not queue that frame for
     * preview either. Accepted frames always produce one update with
     * the same timestamp/generation.
     */
    fun offer(frame: CinematicFrame): Boolean {
        if (!running) {
            frame.release()
            return false
        }
        synchronized(lock) {
            if (processing || pending != null) {
                frame.release()
                return false
            }
            pending = frame
            lock.notifyAll()
            return true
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
        val seg = PersonSegmenter(
            context, PersonSegmenter.Preference.PREVIEW_SELFIE
        )
        val renderSeg = PersonSegmenter(
            context, PersonSegmenter.Preference.POST_MODNET
        )
        renderPrefetch = renderSeg
        renderSeg.prefetch()
        seg.prefetch()
        val depthEstimator = CinematicDepth(context)
        depthPrefetch = depthEstimator
        depthEstimator.prefetch()
        val tracker = CinematicRedesign.SubjectTracker()
        val rackFocus = CinematicRedesign.RackFocus()
        var previousDepth: FloatArray? = null
        var tapConsumedX: Float? = null
        var tapConsumedY: Float? = null
        var lastDoneMs = 0L
        var seedX = subjectSeedX
        var seedY = subjectSeedY
        var seedGeneration = -1
        try {
            while (running && gen == generation) {
                val frame: CinematicFrame
                synchronized(lock) {
                    while (running && gen == generation && pending == null) {
                        lock.wait(250L)
                    }
                    frame = pending ?: continue
                    pending = null
                    processing = true
                }
                try {
                    // A new tap (or lens/rotation generation change)
                    // re-seeds subject selection; tracking then follows
                    // the selected component centroid frame to frame.
                    if (subjectSeedX != seedX || subjectSeedY != seedY ||
                        seedGeneration != frame.generation
                    ) {
                        seedX = subjectSeedX
                        seedY = subjectSeedY
                        seedGeneration = frame.generation
                        if (subjectSeedX == null) {
                            tracker.reset()
                            tapConsumedX = null
                            tapConsumedY = null
                        }
                    }
                    readbackMsEma = ema(readbackMsEma, frame.readbackMs)
                    val result = try {
                        seg.segment(frame.bitmap, PREVIEW_MODEL_LONG_SIDE)
                    } catch (e: Throwable) {
                        AppLog.w("Cinematic", "preview segmentation failed", e)
                        null
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (lastDoneMs > 0L && now > lastDoneMs) {
                        val instant = 1000f / (now - lastDoneMs)
                        updatesPerSec = ema(updatesPerSec, instant)
                    }
                    lastDoneMs = now

                    var mask: FloatArray
                    var maskW: Int
                    var maskH: Int
                    var present: Boolean
                    var area = 0f
                    var mean = 0f
                    var depthMs = 0f
                    var coc: FloatArray? = null
                    var foreground: FloatArray? = null
                    var depthPlane: FloatArray? = null
                    var focusDisparity = rackFocus.value
                    var subjectIdentity = 0
                    var subjectLocked = false
                    var subjectCentroidX = 0.5f
                    var subjectCentroidY = 0.5f
                    var subjectMissedFrames = 0
                    var backgroundColourGlBytes: ByteArray? = null
                    // Depth for this exact frame. While the model
                    // downloads this returns null and the labelled
                    // synthetic fallback is used; a stale depth map
                    // from another frame is never substituted.
                    val depthResult = try {
                        depthEstimator.estimate(frame.bitmap)
                    } catch (e: Throwable) {
                        AppLog.w("Cinematic", "preview depth failed", e)
                        null
                    }
                    if (depthResult != null) depthMs = depthResult.inferenceMs
                    val framePixels = IntArray(
                        frame.bitmap.width * frame.bitmap.height
                    )
                    frame.bitmap.getPixels(
                        framePixels, 0, frame.bitmap.width,
                        0, 0, frame.bitmap.width, frame.bitmap.height
                    )
                    if (result == null && seedX == null) {
                        maskW = PREVIEW_MASK_SIZE
                        maskH = PREVIEW_MASK_SIZE
                        mask = FloatArray(maskW * maskH)
                        present = false
                    } else {
                        val baseMask: FloatArray
                        if (result == null) {
                            // Tap-any-object can still seed from
                            // colour/depth while the person model
                            // downloads.
                            maskW = frame.bitmap.width
                            maskH = frame.bitmap.height
                            baseMask = FloatArray(maskW * maskH)
                        } else {
                            inferenceMsEma = ema(inferenceMsEma, result.inferenceMs)
                            preprocessMsEma = ema(preprocessMsEma, result.preprocessMs)
                            val rawStats = CinematicMath.subjectStats(result.mask)
                            area = rawStats.areaFraction
                            mean = rawStats.meanProbability
                            maskW = result.width
                            maskH = result.height
                            baseMask = result.mask
                        }
                        val argb = if (frame.bitmap.width == maskW &&
                            frame.bitmap.height == maskH
                        ) framePixels else null
                        val depthForMask = depthResult?.let {
                            CinematicRedesign.resizePlane(
                                it.disparity, it.width, it.height, maskW, maskH
                            )
                        }
                        val newTap = seedX != null && seedY != null &&
                            (seedX != tapConsumedX || seedY != tapConsumedY)
                        var tracked = tracker.update(
                            baseMask, maskW, maskH,
                            tapX = if (newTap) seedX else null,
                            tapY = if (newTap) seedY else null,
                            argb = argb,
                            depth = depthForMask?.let {
                                CinematicRedesign.normaliseDepth(it)
                            }
                        )
                        // Tap outside the person matte: prompt-region
                        // segmentation (animal/object) from colour +
                        // depth, then the same identity tracker.
                        val tapMaskValue = if (seedX != null && seedY != null) {
                            val tx = (seedX!!.coerceIn(0f, 1f) * (maskW - 1)).toInt()
                            val ty = (seedY!!.coerceIn(0f, 1f) * (maskH - 1)).toInt()
                            baseMask.getOrElse(ty * maskW + tx) { 0f }
                        } else 1f
                        if (seedX != null && seedY != null &&
                            (!tracked.found || tapMaskValue < 0.20f)
                        ) {
                            val promptPixels = if (argb != null) argb else {
                                val scaled = Bitmap.createScaledBitmap(
                                    frame.bitmap, maskW, maskH, true
                                )
                                val px = IntArray(maskW * maskH)
                                try {
                                    scaled.getPixels(px, 0, maskW, 0, 0, maskW, maskH)
                                } finally {
                                    scaled.recycle()
                                }
                                px
                            }
                            val prompt = CinematicRedesign.promptRegionMask(
                                promptPixels, maskW, maskH, seedX!!, seedY!!,
                                depthForMask?.let {
                                    CinematicRedesign.normaliseDepth(it)
                                }
                            )
                            if (CinematicMath.subjectStats(prompt).areaFraction > 0.0008f) {
                                tracker.reset()
                                tracked = tracker.update(
                                    prompt, maskW, maskH,
                                    tapX = seedX, tapY = seedY,
                                    argb = promptPixels,
                                    depth = depthForMask?.let {
                                        CinematicRedesign.normaliseDepth(it)
                                    }
                                )
                            }
                        }
                        if (newTap) {
                            tapConsumedX = seedX
                            tapConsumedY = seedY
                        }
                        present = tracked.found
                        subjectIdentity = tracked.state.identity
                        subjectLocked = tracked.state.locked
                        subjectCentroidX = tracked.state.centroidX
                        subjectCentroidY = tracked.state.centroidY
                        subjectMissedFrames = tracked.state.missedFrames
                        area = tracked.state.areaFraction
                        mask = if (present) {
                            val luma = if (argb != null) {
                                CinematicRedesign.lumaPlane(argb, maskW, maskH)
                            } else {
                                val scaled = Bitmap.createScaledBitmap(
                                    frame.bitmap, maskW, maskH, true
                                )
                                val px = IntArray(maskW * maskH)
                                try {
                                    scaled.getPixels(px, 0, maskW, 0, 0, maskW, maskH)
                                } finally {
                                    scaled.recycle()
                                }
                                CinematicRedesign.lumaPlane(px, maskW, maskH)
                            }
                            val guided = CinematicRedesign.guidedFilter(
                                luma, tracked.mask, maskW, maskH,
                                radius = 3, epsilon = 0.002f
                            )
                            CinematicMath.calibratePreviewMask(guided)
                        } else {
                            FloatArray(maskW * maskH)
                        }
                        // Local background estimate B only; the GL
                        // compose solves F from the full-res sharp
                        // pixel, so no analysis-res colour replaces
                        // hair/finger detail.
                        if (present) {
                            val pixels = if (argb != null) argb else {
                                val scaled = Bitmap.createScaledBitmap(
                                    frame.bitmap, maskW, maskH, true
                                )
                                val px = IntArray(maskW * maskH)
                                try {
                                    scaled.getPixels(
                                        px, 0, maskW, 0, 0, maskW, maskH
                                    )
                                } finally {
                                    scaled.recycle()
                                }
                                px
                            }
                            backgroundColourGlBytes =
                                CinematicRedesign.backgroundColourToGlBytes(
                                    CinematicRedesign
                                        .estimateBackgroundColour(
                                            pixels, mask, maskW, maskH
                                        ),
                                    maskW, maskH
                                )
                        }
                        // Depth -> focus plane -> CoC for this frame.
                        val rawDepth = depthForMask
                        val alignedDepth = if (rawDepth != null) {
                            val (aligned, _) = CinematicRedesign.alignDepth(
                                rawDepth,
                                previousDepth?.takeIf { it.size == rawDepth.size }
                            )
                            previousDepth = aligned
                            // Edge-align depth to the matte guide.
                            val luma = if (argb != null) {
                                CinematicRedesign.lumaPlane(argb, maskW, maskH)
                            } else aligned
                            CinematicRedesign.guidedFilter(
                                luma, aligned, maskW, maskH,
                                radius = 3, epsilon = 0.004f
                            )
                        } else {
                            previousDepth = null
                            CinematicRedesign.fallbackDepthFromMask(
                                mask, maskW, maskH
                            )
                        }
                        depthPlane = alignedDepth
                        val targetFocus = CinematicRedesign.focusDisparity(
                            alignedDepth, mask
                        )
                        focusDisparity = rackFocus.update(targetFocus)
                        coc = CinematicRedesign.circleOfConfusion(
                            alignedDepth, mask, focusDisparity, aperture
                        )
                        foreground = CinematicRedesign.foregroundLayer(
                            alignedDepth, mask, focusDisparity
                        )
                    }
                    val stats = CinematicStats(
                        inferenceMs = inferenceMsEma,
                        preprocessMs = preprocessMsEma,
                        readbackMs = readbackMsEma,
                        uploadMs = uploadMsEma,
                        maskAgeMs = 0L,
                        maskUpdatesPerSec = updatesPerSec,
                        droppedFrames = droppedFrames,
                        renderedFrames = renderedFrames,
                        quality = CinematicMath.Quality.FULL,
                        thermalStatus = thermalStatus(),
                        subjectPresent = present,
                        subjectArea = area,
                        subjectMean = mean,
                        maskPeriodMs = if (updatesPerSec > 0f) {
                            1000f / updatesPerSec
                        } else 0f,
                        effectEnabled = present,
                        modelState = seg.state,
                        modelDownloadPercent = seg.downloadPercent,
                        renderModelState = renderSeg.state,
                        renderModelDownloadPercent = renderSeg.downloadPercent,
                        delegate = seg.delegateName,
                        modelName = seg.modelName,
                        maskWidth = maskW,
                        maskHeight = maskH,
                        effectStrength = if (present) 1f else 0f,
                        depthMs = depthMs,
                        depthProvider = depthEstimator.providerName,
                        depthState = depthEstimator.state,
                        depthDownloadPercent = depthEstimator.downloadPercent,
                        focusDisparity = focusDisparity,
                        subjectIdentity = subjectIdentity,
                        subjectLocked = subjectLocked,
                        subjectCentroidX = subjectCentroidX,
                        subjectCentroidY = subjectCentroidY,
                        subjectMissedFrames = subjectMissedFrames
                    )
                    lastStats = stats
                    if (running && gen == generation) {
                        onMask?.invoke(
                            CinematicMaskUpdate(
                                mask = mask,
                                width = maskW,
                                height = maskH,
                                frameTimestampMs = frame.timestampMs,
                                subjectPresent = present,
                                effectEnabled = present,
                                generation = frame.generation,
                                effectStrength = if (present) 1f else 0f,
                                // Same exclusion dilation as the
                                // offline render; 1 texel eroded
                                // hair/ears in the preview matte.
                                dilateTexels = 1.5f,
                                coc = coc,
                                foreground = foreground,
                                depth = depthPlane,
                                backgroundColourGlBytes =
                                    backgroundColourGlBytes,
                                stats = stats
                            )
                        )
                        onStats?.invoke(stats)
                    }
                    if (now - lastStatsLogMs >=
                        if (debugEnabled) 1_000L else 5_000L
                    ) {
                        lastStatsLogMs = now
                        AppLog.i(
                            "Cinematic",
                            "preview model=${seg.modelName} provider=${seg.delegateName} " +
                                "state=${seg.state} inferenceMs=$inferenceMsEma " +
                                "preprocessMs=$preprocessMsEma readbackMs=$readbackMsEma " +
                                "maskRate=$updatesPerSec subject=$present area=$area " +
                                "previewModel=${seg.state}/${seg.downloadPercent}% " +
                                "renderModel=${renderSeg.state}/${renderSeg.downloadPercent}% " +
                                "depth=${depthEstimator.state}/${depthEstimator.providerName} " +
                                "depthMs=$depthMs focus=$focusDisparity " +
                                "identity=$subjectIdentity locked=$subjectLocked " +
                                "centroid=$subjectCentroidX,$subjectCentroidY " +
                                "missed=$subjectMissedFrames aperture=$aperture " +
                                "flowNative=${CinematicNativeFlow.available}"
                        )
                    }
                } finally {
                    processing = false
                    frame.release()
                }
            }
        } finally {
            seg.close()
            renderSeg.close()
            depthEstimator.close()
            if (renderPrefetch === renderSeg) renderPrefetch = null
            if (depthPrefetch === depthEstimator) depthPrefetch = null
        }
    }

    private companion object {
        const val STOP_JOIN_TIMEOUT_MS = 1_500L
        const val PREVIEW_MASK_SIZE = 256
        const val PREVIEW_MODEL_LONG_SIDE = 256
    }
}
