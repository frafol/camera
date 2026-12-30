package it.frafol.camera

import android.content.Context
import android.graphics.Bitmap
import android.os.PowerManager
import android.os.SystemClock

/**
 * Cinematic two-stage mode.
 *
 * Stage 1 records a sharp master (video + audio, always saved) and
 * shows the current preview frame at camera rate, blurred on GPU
 * with the latest Selfie mask while it is at most 200 ms old; older
 * than that the preview is sharp and the effect is applied after
 * recording. Stage 2 ([CinematicRenderService]) renders the blur
 * offline from the master with MODNet on every frame, depth,
 * tracking, bidirectional temporal filtering and guided upsampling,
 * copying the audio unchanged. None of that heavy work runs in the
 * preview any more: queueing frames for their exact-timestamp mask
 * plus depth/tracker/guided/background estimation on the mask thread
 * made the preview move at about 1 fps (field report 2026-12-30).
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

/**
 * Latest preview mask. [frameTimestampMs] is when the analysed frame
 * was captured; the GL preview applies this mask to the current frame
 * only while its age stays within
 * [CinematicTwoStage.PREVIEW_MASK_MAX_AGE_MS]. No depth, CoC,
 * foreground layer or background estimate travels with it: those are
 * offline-render only.
 */
data class CinematicMaskUpdate(
    val mask: FloatArray,
    val width: Int,
    val height: Int,
    val frameTimestampMs: Long,
    val subjectPresent: Boolean,
    val effectEnabled: Boolean,
    val generation: Int = 0,
    val effectStrength: Float = 1f,
    val dilateTexels: Float = 1.5f,
    val stats: CinematicStats
)

data class CinematicStats(
    val inferenceMs: Float = 0f,
    val preprocessMs: Float = 0f,
    val readbackMs: Float = 0f,
    val uploadMs: Float = 0f,
    /** GPU preview compose time per camera frame (EMA, device). */
    val composeMs: Float = 0f,
    /** Preview frames actually drawn per second (EMA, device). */
    val previewFps: Float = 0f,
    /** Mean preview frame interval in ms (EMA, device). */
    val previewFrameMs: Float = 0f,
    val maskAgeMs: Long = 0L,
    /** True when the latest mask is older than the 200 ms limit. */
    val maskStale: Boolean = false,
    val previewEffectEnabled: Boolean = true,
    /** Masks discarded: completed too late or refused while busy. */
    val maskDiscarded: Long = 0L,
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
    val depthState: CinematicDepth.State = CinematicDepth.State.NOT_STARTED,
    val depthDownloadPercent: Int = -1,
    val subjectCentroidX: Float = 0.5f,
    val subjectCentroidY: Float = 0.5f
)

/**
 * Stage-1 preview mask engine: Selfie Segmenter only.
 *
 * Inference runs on its own thread and never blocks the preview: the
 * GL thread draws the current camera frame every frame and blurs it
 * with the latest mask while that mask is fresh. This engine does no
 * depth estimation, no identity tracking, no Kotlin guided filter and
 * no background-colour estimation; tap selection is a per-mask
 * connected-component choice, and all the heavy machinery stays in
 * the offline render. Provider benchmarking and model downloads also
 * stay off this thread (fixed XNNPACK provider; downloads are started
 * by a dedicated prefetch thread).
 */
class CinematicMaskEngine(private val context: Context) {
    @Volatile var onMask: ((CinematicMaskUpdate) -> Unit)? = null
    @Volatile var onStats: ((CinematicStats) -> Unit)? = null

    /** User tap seed in output-normalized coordinates, if any. */
    @Volatile var subjectSeedX: Float? = null
    @Volatile var subjectSeedY: Float? = null

    /**
     * "Preview effect" toggle. Off: preview is always the sharp
     * current frame (and no analysis frames are read back); the blur
     * is applied only by the offline render after recording.
     */
    @Volatile var previewEffectEnabled: Boolean = true

    /** Settings debug toggle: verbose per-second preview logs. */
    @Volatile var debugEnabled: Boolean = false

    /**
     * Render/depth model prefetchers, owned by the prefetch thread so
     * entering Cinematic starts every download visibly instead of the
     * render discovering a missing model after recording. Cached
     * models report READY immediately and the HUD says so.
     */
    @Volatile private var renderPrefetch: PersonSegmenter? = null
    @Volatile private var depthPrefetch: CinematicDepth? = null

    fun retryModelDownloads() {
        // Off the mask thread: clearing backoff + verified() hashing
        // must never stall inference or the preview.
        Thread({
            PersonSegmenter.clearDownloadBackoff()
            CinematicDepth.clearDownloadBackoff()
            prefetchModels()
        }, "CinematicModelPrefetch").apply { isDaemon = true; start() }
    }

    /** Starts/verifies every Cinematic model download. Prefetch thread only. */
    private fun prefetchModels() {
        PersonSegmenter(
            context, PersonSegmenter.Preference.PREVIEW_SELFIE
        ).prefetch()
        val render = renderPrefetch ?: PersonSegmenter(
            context, PersonSegmenter.Preference.POST_MODNET
        ).also { renderPrefetch = it }
        render.prefetch()
        val depth = depthPrefetch ?: CinematicDepth(context)
            .also { depthPrefetch = it }
        depth.prefetch()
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
    @Volatile private var composeMsEma = 0f
    @Volatile private var previewFpsEma = 0f
    @Volatile private var previewFrameMsEma = 0f
    @Volatile private var updatesPerSec = 0f
    @Volatile var droppedFrames = 0L
    @Volatile var renderedFrames = 0L
    @Volatile private var maskDiscarded = 0L
    @Volatile private var lastStats = CinematicStats()
    @Volatile private var lastMaskFrameTimestampMs = 0L

    /** Called by the GL thread once per drawn preview frame. */
    fun noteRenderedFrame(intervalNs: Long) {
        renderedFrames++
        if (CinematicMath.isDroppedFrame(intervalNs)) droppedFrames++
        if (intervalNs > 0L) {
            val frameMs = intervalNs / 1_000_000f
            previewFrameMsEma = ema(previewFrameMsEma, frameMs)
            previewFpsEma = ema(previewFpsEma, 1000f / frameMs)
        }
        // Keep HUD FPS honest even when masks arrive slowly.
        if (renderedFrames % 30L == 0L) onStats?.invoke(stats())
    }

    fun noteUploadMs(ms: Float) {
        uploadMsEma = ema(uploadMsEma, ms)
    }

    fun noteComposeMs(ms: Float) {
        composeMsEma = ema(composeMsEma, ms)
    }

    fun stats(): CinematicStats {
        // Age/stale recomputed at read time: if inference stalls, the
        // HUD must flip to "effect after recording" on its own instead
        // of keeping the last mask's fresh verdict forever.
        val ageMs = if (lastMaskFrameTimestampMs > 0L) {
            CinematicTwoStage.previewMaskAgeMs(
                SystemClock.elapsedRealtime(), lastMaskFrameTimestampMs
            )
        } else lastStats.maskAgeMs
        return lastStats.copy(
        maskAgeMs = ageMs,
        maskStale = ageMs > CinematicTwoStage.PREVIEW_MASK_MAX_AGE_MS,
        effectEnabled = CinematicTwoStage.previewMaskUsable(
            ageMs, lastStats.subjectPresent, previewEffectEnabled
        ),
        uploadMs = uploadMsEma,
        composeMs = composeMsEma,
        previewFps = previewFpsEma,
        previewFrameMs = previewFrameMsEma,
        maskDiscarded = maskDiscarded,
        previewEffectEnabled = previewEffectEnabled,
        droppedFrames = droppedFrames,
        renderedFrames = renderedFrames
        )
    }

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
            maskDiscarded = 0L
            inferenceMsEma = 0f
            preprocessMsEma = 0f
            readbackMsEma = 0f
            uploadMsEma = 0f
            composeMsEma = 0f
            previewFpsEma = 0f
            previewFrameMsEma = 0f
            updatesPerSec = 0f
            thread = Thread({ loop(gen) }, "CinematicPreviewMask").apply {
                isDaemon = true
                start()
            }
        }
        // Downloads/verification on their own thread, never on the
        // mask thread and never on the UI thread.
        Thread({ prefetchModels() }, "CinematicModelPrefetch").apply {
            isDaemon = true
            start()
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
        renderPrefetch?.close()
        renderPrefetch = null
        depthPrefetch?.close()
        depthPrefetch = null
    }

    /**
     * True only when the next offered frame will be processed next.
     * The GL thread checks this before reading back an analysis frame,
     * so readback work is never spent on a frame inference cannot take.
     * The preview itself never waits for this: it draws the current
     * frame with the latest fresh mask, or sharp.
     */
    fun canAcceptFrame(): Boolean {
        if (!running || !previewEffectEnabled || processing) return false
        synchronized(lock) { return pending == null }
    }

    /**
     * Offers one analysis frame. Returns false (and releases the
     * frame) when inference is busy or the preview effect is off;
     * refused frames count as discarded masks in the log/stats.
     */
    fun offer(frame: CinematicFrame): Boolean {
        if (!running || !previewEffectEnabled) {
            frame.release()
            return false
        }
        synchronized(lock) {
            if (processing || pending != null) {
                maskDiscarded++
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
        var lastDoneMs = 0L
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
                    var present = false
                    var area = 0f
                    var mean = 0f
                    var centroidX = 0.5f
                    var centroidY = 0.5f
                    if (result == null) {
                        // Model downloading/failed: empty mask, sharp
                        // preview. Pace the loop so analysis readback
                        // is not spent at camera rate for nothing.
                        maskW = PREVIEW_MASK_SIZE
                        maskH = PREVIEW_MASK_SIZE
                        mask = FloatArray(maskW * maskH)
                        try {
                            Thread.sleep(MODEL_WAIT_PACE_MS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                    } else {
                        inferenceMsEma = ema(inferenceMsEma, result.inferenceMs)
                        preprocessMsEma = ema(preprocessMsEma, result.preprocessMs)
                        val rawStats = CinematicMath.subjectStats(result.mask)
                        mean = rawStats.meanProbability
                        maskW = result.width
                        maskH = result.height
                        // Per-mask component choice only: no tracker,
                        // no depth, no guided filter, no background
                        // estimate in the preview. Tap picks one
                        // person component; no tap keeps every person
                        // and drops disconnected furniture blobs.
                        val selected = CinematicTwoStage.selectSubject(
                            result.mask, maskW, maskH,
                            subjectSeedX, subjectSeedY,
                            previewCleanup = true
                        )
                        present = selected.found
                        area = selected.areaFraction
                        centroidX = selected.centroidX
                        centroidY = selected.centroidY
                        mask = if (present) {
                            CinematicMath.calibratePreviewMask(selected.mask)
                        } else {
                            FloatArray(maskW * maskH)
                        }
                    }
                    val maskAgeMs = CinematicTwoStage.previewMaskAgeMs(
                        SystemClock.elapsedRealtime(), frame.timestampMs
                    )
                    val stale = maskAgeMs >
                        CinematicTwoStage.PREVIEW_MASK_MAX_AGE_MS
                    if (stale && present) {
                        // Completed too late to blur the current frame:
                        // counted and logged, never applied stale.
                        maskDiscarded++
                    }
                    val effectEnabled = CinematicTwoStage.previewMaskUsable(
                        maskAgeMs, present, previewEffectEnabled
                    )
                    val renderSeg = renderPrefetch
                    val depth = depthPrefetch
                    val stats = CinematicStats(
                        inferenceMs = inferenceMsEma,
                        preprocessMs = preprocessMsEma,
                        readbackMs = readbackMsEma,
                        uploadMs = uploadMsEma,
                        composeMs = composeMsEma,
                        previewFps = previewFpsEma,
                        previewFrameMs = previewFrameMsEma,
                        maskAgeMs = maskAgeMs,
                        maskStale = stale,
                        previewEffectEnabled = previewEffectEnabled,
                        maskDiscarded = maskDiscarded,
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
                        effectEnabled = effectEnabled,
                        modelState = seg.state,
                        modelDownloadPercent = seg.downloadPercent,
                        renderModelState = renderSeg?.state
                            ?: PersonSegmenter.State.NOT_STARTED,
                        renderModelDownloadPercent =
                            renderSeg?.downloadPercent ?: -1,
                        delegate = seg.delegateName,
                        modelName = seg.modelName,
                        maskWidth = maskW,
                        maskHeight = maskH,
                        effectStrength = if (effectEnabled) 1f else 0f,
                        depthState = depth?.state
                            ?: CinematicDepth.State.NOT_STARTED,
                        depthDownloadPercent = depth?.downloadPercent ?: -1,
                        subjectCentroidX = centroidX,
                        subjectCentroidY = centroidY
                    )
                    lastStats = stats
                    lastMaskFrameTimestampMs = frame.timestampMs
                    if (running && gen == generation) {
                        onMask?.invoke(
                            CinematicMaskUpdate(
                                mask = mask,
                                width = maskW,
                                height = maskH,
                                frameTimestampMs = frame.timestampMs,
                                subjectPresent = present,
                                effectEnabled = effectEnabled,
                                generation = frame.generation,
                                effectStrength = if (effectEnabled) 1f else 0f,
                                // Same exclusion dilation as the
                                // offline render; 1 texel eroded
                                // hair/ears in the preview matte.
                                dilateTexels = 1.5f,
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
                            "preview fps=$previewFpsEma frameMs=$previewFrameMsEma " +
                                "composeMs=$composeMsEma readbackMs=$readbackMsEma " +
                                "preprocessMs=$preprocessMsEma inferenceMs=$inferenceMsEma " +
                                "uploadMs=$uploadMsEma maskRate=$updatesPerSec " +
                                "maskAgeMs=$maskAgeMs stale=$stale " +
                                "subject=$present area=$area mean=$mean " +
                                "discarded=$maskDiscarded effect=$effectEnabled " +
                                "previewEffect=$previewEffectEnabled " +
                                "model=${seg.modelName} provider=${seg.delegateName} " +
                                "state=${seg.state} " +
                                "previewModel=${seg.state}/${seg.downloadPercent}% " +
                                "renderModel=${renderSeg?.state}/" +
                                "${renderSeg?.downloadPercent}% " +
                                "depthModel=${depth?.state}/" +
                                "${depth?.downloadPercent}%"
                        )
                    }
                } finally {
                    processing = false
                    frame.release()
                }
            }
        } finally {
            seg.close()
        }
    }

    private companion object {
        const val STOP_JOIN_TIMEOUT_MS = 1_500L
        const val PREVIEW_MASK_SIZE = 256
        const val PREVIEW_MODEL_LONG_SIDE = 256
        const val MODEL_WAIT_PACE_MS = 100L
    }
}
