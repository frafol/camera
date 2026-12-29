package it.frafol.camera

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot

/**
 * Pure logic for the two-stage Cinematic architecture.
 *
 * Stage 1 records a sharp master and shows a delayed preview whose frame
 * and mask share the exact same timestamp. Stage 2 renders every master
 * frame offline with MODNet. Nothing here holds, warps or fades an old
 * mask onto a different preview frame.
 */
object CinematicTwoStage {
    const val PREVIEW_QUEUE_CAPACITY = 4
    const val POST_LOOKAHEAD_FRAMES = 3

    /** Exact timestamp matching for the delayed preview queue. */
    class PreviewFrameQueue<T>(private val capacity: Int = PREVIEW_QUEUE_CAPACITY) {
        data class Entry<T>(val timestampMs: Long, val generation: Int, val value: T)

        private val entries = ArrayDeque<Entry<T>>()

        val size: Int get() = entries.size

        /** Adds a frame, returning evicted entries so GL resources can be reused. */
        fun offer(timestampMs: Long, generation: Int, value: T): List<Entry<T>> {
            val evicted = mutableListOf<Entry<T>>()
            entries.removeAll { old ->
                (old.timestampMs == timestampMs && old.generation == generation)
                    .also { if (it) evicted += old }
            }
            entries.addLast(Entry(timestampMs, generation, value))
            while (entries.size > capacity.coerceAtLeast(1)) {
                evicted += entries.removeFirst()
            }
            return evicted
        }

        /** Removes only the frame captured at [timestampMs], never a neighbour. */
        fun takeExact(timestampMs: Long, generation: Int): Entry<T>? {
            val index = entries.indexOfFirst {
                it.timestampMs == timestampMs && it.generation == generation
            }
            if (index < 0) return null
            return entries.removeAt(index)
        }

        fun clear(): List<Entry<T>> {
            val old = entries.toList()
            entries.clear()
            return old
        }

        fun timestamps(): List<Long> = entries.map { it.timestampMs }
    }

    data class MaskFrame(
        val mask: FloatArray,
        val width: Int,
        val height: Int,
        val timestampUs: Long
    )

    /**
     * Bidirectional per-pixel temporal filter for offline rendering.
     *
     * [window] is ordered oldest to newest and [centerIndex] is the frame
     * being rendered. Neighbours on both sides contribute with a Gaussian
     * time weight, but a neighbour pixel that disagrees strongly with the
     * centre is down-weighted so a fast hand does not drag a ghost behind
     * it. An empty room stays empty: if every mask in the window is weak,
     * the result is forced to zero instead of inventing a subject.
     */
    fun bidirectionalMask(
        window: List<MaskFrame>,
        centerIndex: Int,
        sigmaFrames: Float = 1.35f
    ): FloatArray {
        require(window.isNotEmpty()) { "empty mask window" }
        require(centerIndex in window.indices) { "center outside mask window" }
        val center = window[centerIndex]
        val size = center.width * center.height
        require(center.mask.size >= size) { "center mask too small" }

        val anySubject = window.any { frame ->
            frame.width == center.width && frame.height == center.height &&
                !CinematicMath.subjectWeak(CinematicMath.subjectStats(frame.mask))
        }
        if (!anySubject) return FloatArray(size)

        // Per-pixel support on each side: a hole (weak centre, strong
        // past AND future) is filled; a fast move (strong past only)
        // must not drag a ghost into the centre frame.
        val pastSupport = FloatArray(size)
        val futureSupport = FloatArray(size)
        for ((index, frame) in window.withIndex()) {
            if (index == centerIndex) continue
            if (frame.width != center.width || frame.height != center.height) continue
            if (frame.mask.size < size) continue
            val target = if (index < centerIndex) pastSupport else futureSupport
            for (i in 0 until size) {
                val v = frame.mask[i].coerceIn(0f, 1f)
                if (v > target[i]) target[i] = v
            }
        }
        val out = FloatArray(size)
        val weights = FloatArray(size)
        val sigma = sigmaFrames.coerceAtLeast(0.25f)
        for ((index, frame) in window.withIndex()) {
            if (frame.width != center.width || frame.height != center.height) continue
            if (frame.mask.size < size) continue
            val distance = (index - centerIndex).toFloat()
            val timeWeight = exp(-(distance * distance) / (2f * sigma * sigma))
            for (i in 0 until size) {
                val value = frame.mask[i].coerceIn(0f, 1f)
                val centreValue = center.mask[i].coerceIn(0f, 1f)
                val disagreement = abs(value - centreValue)
                // Centre frame is authoritative. Neighbours only fill
                // holes / remove flicker where they broadly agree.
                val agreement = when {
                    index == centerIndex -> 1f
                    disagreement <= 0.18f -> 1f
                    // Neighbour stronger than centre: fill only a
                    // genuine hole supported from both sides.
                    value > centreValue ->
                        if (pastSupport[i] > 0.5f && futureSupport[i] > 0.5f) {
                            1f
                        } else {
                            0.10f
                        }
                    disagreement >= 0.72f -> 0.04f
                    else -> 1f - (disagreement - 0.18f) / 0.54f * 0.96f
                }
                val w = timeWeight * agreement
                out[i] += value * w
                weights[i] += w
            }
        }
        for (i in 0 until size) {
            out[i] = if (weights[i] > 0f) {
                (out[i] / weights[i]).coerceIn(0f, 1f)
            } else {
                center.mask[i].coerceIn(0f, 1f)
            }
        }
        return CinematicMath.calibrateMask(out)
    }

    data class SubjectSelection(
        val mask: FloatArray,
        val centroidX: Float,
        val centroidY: Float,
        val areaFraction: Float,
        val found: Boolean
    )

    /**
     * Preview-only mask cleanup. The Selfie model regularly paints
     * bed linen / furniture blobs as a "subject" (field report: objects
     * on the bed kept sharp). With no tap seed the old code returned the
     * raw mask unchanged, so every blob survived. Here disconnected
     * components must earn their place: a solid core (p >= 0.5) of at
     * least 0.35% of the frame, mean probability >= 0.60, and either
     * the largest component, a substantial area (>= 1.2%), or at least
     * a quarter of the largest component (second person). Everything
     * else is zeroed; feather pixels next to a kept component survive
     * capped, so hair/edges are not clipped.
     */
    fun cleanPreviewMask(
        mask: FloatArray,
        width: Int,
        height: Int
    ): SubjectSelection {
        val size = width * height
        if (width <= 0 || height <= 0 || mask.size < size) {
            return SubjectSelection(FloatArray(size.coerceAtLeast(0)), 0.5f, 0.5f, 0f, false)
        }
        val labels = IntArray(size) { -1 }
        val components = mutableListOf<Component>()
        val stack = IntArray(size)
        for (start in 0 until size) {
            if (labels[start] >= 0 || mask[start] < 0.5f) continue
            val id = components.size
            var sp = 0
            stack[sp++] = start
            labels[start] = id
            var count = 0
            var sumX = 0.0
            var sumY = 0.0
            var sumP = 0.0
            while (sp > 0) {
                val px = stack[--sp]
                val x = px % width
                val y = px / width
                count++
                sumX += x
                sumY += y
                sumP += mask[px]
                if (x > 0) {
                    val q = px - 1
                    if (labels[q] < 0 && mask[q] >= 0.5f) { labels[q] = id; stack[sp++] = q }
                }
                if (x + 1 < width) {
                    val q = px + 1
                    if (labels[q] < 0 && mask[q] >= 0.5f) { labels[q] = id; stack[sp++] = q }
                }
                if (y > 0) {
                    val q = px - width
                    if (labels[q] < 0 && mask[q] >= 0.5f) { labels[q] = id; stack[sp++] = q }
                }
                if (y + 1 < height) {
                    val q = px + width
                    if (labels[q] < 0 && mask[q] >= 0.5f) { labels[q] = id; stack[sp++] = q }
                }
            }
            if (count > 0) {
                components += Component(
                    id = id, count = count,
                    centroidX = (sumX / count / width).toFloat(),
                    centroidY = (sumY / count / height).toFloat(),
                    meanProbability = (sumP / count).toFloat()
                )
            }
        }
        val largest = components.maxByOrNull { it.count }
            ?: return SubjectSelection(FloatArray(size), 0.5f, 0.5f, 0f, false)
        val kept = components.filter { component ->
            val area = component.count.toFloat() / size
            area >= 0.0035f && component.meanProbability >= 0.60f &&
                (component.id == largest.id || area >= 0.012f ||
                    component.count >= largest.count * 0.25f)
        }
        if (kept.isEmpty()) {
            return SubjectSelection(FloatArray(size), 0.5f, 0.5f, 0f, false)
        }
        val keptIds = kept.map { it.id }.toHashSet()
        val out = FloatArray(size)
        for (i in 0 until size) {
            if (labels[i] in keptIds) {
                out[i] = mask[i].coerceIn(0f, 1f)
            } else if (mask[i] > 0f) {
                val x = i % width
                val y = i / width
                val nearKept =
                    (x > 0 && labels[i - 1] in keptIds) ||
                        (x + 1 < width && labels[i + 1] in keptIds) ||
                        (y > 0 && labels[i - width] in keptIds) ||
                        (y + 1 < height && labels[i + width] in keptIds)
                if (nearKept) out[i] = mask[i].coerceIn(0f, 0.65f)
            }
        }
        val main = kept.maxByOrNull { it.count } ?: largest
        return SubjectSelection(
            out, main.centroidX, main.centroidY,
            kept.sumOf { it.count }.toFloat() / size, true
        )
    }

    /**
     * Keeps only the connected subject component at / nearest to a seed.
     *
     * The seed is the user's tap for the first frame and the previous
     * selected centroid afterwards, which is how two people stay
     * separated while the chosen one moves. Coordinates are normalized
     * 0..1 in output orientation. With no seed the mask is returned
     * unchanged (all people stay sharp).
     */
    fun selectSubject(
        mask: FloatArray,
        width: Int,
        height: Int,
        seedX: Float?,
        seedY: Float?,
        threshold: Float = 0.42f
    ): SubjectSelection {
        val size = width * height
        if (seedX == null || seedY == null) {
            // No tap: every substantial person stays sharp, but
            // disconnected furniture/bedding blobs are removed instead
            // of returning the raw mask (field false subjects).
            return cleanPreviewMask(mask, width, height)
        }
        if (width <= 0 || height <= 0 || mask.size < size) {
            return SubjectSelection(
                FloatArray(size.coerceAtLeast(0)), seedX, seedY, 0f, false
            )
        }
        val labels = IntArray(size) { -1 }
        val components = mutableListOf<Component>()
        val stack = IntArray(size)
        for (start in 0 until size) {
            if (labels[start] >= 0 || mask[start] < threshold) continue
            val id = components.size
            var sp = 0
            stack[sp++] = start
            labels[start] = id
            var count = 0
            var sumX = 0.0
            var sumY = 0.0
            var sumP = 0.0
            while (sp > 0) {
                val p = stack[--sp]
                val x = p % width
                val y = p / width
                count++
                sumX += x
                sumY += y
                sumP += mask[p]
                // 4-connectivity is enough at mask resolution and keeps
                // two people touching at a corner from merging.
                if (x > 0) {
                    val q = p - 1
                    if (labels[q] < 0 && mask[q] >= threshold) {
                        labels[q] = id; stack[sp++] = q
                    }
                }
                if (x + 1 < width) {
                    val q = p + 1
                    if (labels[q] < 0 && mask[q] >= threshold) {
                        labels[q] = id; stack[sp++] = q
                    }
                }
                if (y > 0) {
                    val q = p - width
                    if (labels[q] < 0 && mask[q] >= threshold) {
                        labels[q] = id; stack[sp++] = q
                    }
                }
                if (y + 1 < height) {
                    val q = p + width
                    if (labels[q] < 0 && mask[q] >= threshold) {
                        labels[q] = id; stack[sp++] = q
                    }
                }
            }
            if (count > 0) {
                components += Component(
                    id = id,
                    count = count,
                    centroidX = (sumX / count / width).toFloat(),
                    centroidY = (sumY / count / height).toFloat(),
                    meanProbability = (sumP / count).toFloat()
                )
            }
        }
        if (components.isEmpty()) {
            return SubjectSelection(FloatArray(size), seedX, seedY, 0f, false)
        }
        val seedPx = (seedX.coerceIn(0f, 1f) * (width - 1)).toInt()
        val seedPy = (seedY.coerceIn(0f, 1f) * (height - 1)).toInt()
        val seedLabel = labels[seedPy * width + seedPx]
        val chosen = if (seedLabel >= 0) {
            components[seedLabel]
        } else {
            // Tap landed just off the matte: choose by distance to the
            // component centroid, preferring substantial components over
            // noise specks near the tap.
            components.maxByOrNull { component ->
                val distance = hypot(
                    component.centroidX - seedX,
                    component.centroidY - seedY
                )
                val areaScore = (component.count.toFloat() / size)
                    .coerceAtMost(0.25f)
                areaScore * 2f + component.meanProbability * 0.25f -
                    distance * 1.6f
            } ?: components.first()
        }
        // Ignore specks: a chosen component under 0.35% of frame is noise,
        // not a person the user tapped.
        if (chosen.count < size * 0.0035f) {
            return SubjectSelection(FloatArray(size), seedX, seedY, 0f, false)
        }
        val out = FloatArray(size)
        for (i in 0 until size) {
            if (labels[i] == chosen.id) {
                out[i] = mask[i].coerceIn(0f, 1f)
            } else if (mask[i] > 0f) {
                // Feather pixels adjacent to the chosen component keep a
                // fraction of their alpha so hair/edge matting survives;
                // the other person's interior is fully suppressed.
                val x = i % width
                val y = i / width
                val nearChosen =
                    (x > 0 && labels[i - 1] == chosen.id) ||
                        (x + 1 < width && labels[i + 1] == chosen.id) ||
                        (y > 0 && labels[i - width] == chosen.id) ||
                        (y + 1 < height && labels[i + width] == chosen.id)
                if (nearChosen) out[i] = mask[i].coerceIn(0f, 0.65f)
            }
        }
        return SubjectSelection(
            out, chosen.centroidX, chosen.centroidY,
            chosen.count.toFloat() / size, true
        )
    }

    private data class Component(
        val id: Int,
        val count: Int,
        val centroidX: Float,
        val centroidY: Float,
        val meanProbability: Float
    )

    /**
     * Union fusion of two masks at the primary's resolution.
     *
     * Offline bench on the user's legs clips (98 frames): MODNet alone
     * produced 4.1% empty masks and collapsed on the bright feet
     * close-up; max(MODNet, Selfie) cut empty masks to 1.0% and fixed
     * the close-up, at negligible cost. The secondary mask is
     * bilinearly resized to the primary size before the max.
     */
    fun fuseMax(
        primary: FloatArray,
        primaryWidth: Int,
        primaryHeight: Int,
        secondary: FloatArray,
        secondaryWidth: Int,
        secondaryHeight: Int
    ): FloatArray {
        val out = primary.copyOf(primaryWidth * primaryHeight)
        if (secondaryWidth <= 0 || secondaryHeight <= 0 ||
            secondary.size < secondaryWidth * secondaryHeight
        ) return out
        for (y in 0 until primaryHeight) {
            val sy = (y + 0.5f) * secondaryHeight / primaryHeight - 0.5f
            val y0 = sy.toInt().coerceIn(0, secondaryHeight - 1)
            val y1 = (y0 + 1).coerceAtMost(secondaryHeight - 1)
            val fy = (sy - y0).coerceIn(0f, 1f)
            for (x in 0 until primaryWidth) {
                val sx = (x + 0.5f) * secondaryWidth / primaryWidth - 0.5f
                val x0 = sx.toInt().coerceIn(0, secondaryWidth - 1)
                val x1 = (x0 + 1).coerceAtMost(secondaryWidth - 1)
                val fx = (sx - x0).coerceIn(0f, 1f)
                val top = secondary[y0 * secondaryWidth + x0] * (1f - fx) +
                    secondary[y0 * secondaryWidth + x1] * fx
                val bottom = secondary[y1 * secondaryWidth + x0] * (1f - fx) +
                    secondary[y1 * secondaryWidth + x1] * fx
                val value = top * (1f - fy) + bottom * fy
                val index = y * primaryWidth + x
                if (value > out[index]) out[index] = value.coerceIn(0f, 1f)
            }
        }
        return out
    }

    /** Offline render progress; every decoded frame is rendered once. */
    fun renderPercent(renderedFrames: Long, totalFrames: Long): Int {
        if (totalFrames <= 0L) return 0
        return (renderedFrames.coerceIn(0L, totalFrames) * 100L / totalFrames)
            .toInt().coerceIn(0, 100)
    }

    /** Estimated total frames from duration/fps, never below decoded count. */
    fun estimatedFrames(durationUs: Long, fps: Float): Long {
        if (durationUs <= 0L || fps <= 0f) return 0L
        return (durationUs * fps / 1_000_000f).toLong().coerceAtLeast(1L)
    }
}
