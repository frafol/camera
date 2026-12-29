package it.frafol.camera

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure computational core for the redesigned Cinematic pipeline.
 *
 * The Android/GL/ONNX layers own I/O. Everything here is deterministic
 * and unit-testable: geometry, subject identity, prompt-region
 * segmentation, optical-flow alignment, trimap/crop planning, guided
 * matte refinement, depth stabilisation, circle-of-confusion and the
 * acceptance metrics used by the offline harness.
 */
object CinematicRedesign {
    data class Rect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
        fun isEmpty(): Boolean = width == 0 || height == 0
    }

    data class Letterbox(
        val inputWidth: Int,
        val inputHeight: Int,
        val content: Rect,
        val scaleX: Float,
        val scaleY: Float
    )

    /**
     * Aspect-preserving placement of a source frame inside a fixed
     * model input. The old preview stretched a 9:16 frame into the
     * Selfie model's 256x256 square and the old offline path could
     * hand MODNet a landscape analysis bitmap for a portrait master;
     * both deformed the subject before inference. Callers now pad to
     * [content] and crop the model output back to the same rectangle.
     */
    fun letterbox(
        sourceWidth: Int,
        sourceHeight: Int,
        inputWidth: Int,
        inputHeight: Int
    ): Letterbox {
        require(sourceWidth > 0 && sourceHeight > 0)
        require(inputWidth > 0 && inputHeight > 0)
        val scale = min(
            inputWidth.toFloat() / sourceWidth,
            inputHeight.toFloat() / sourceHeight
        )
        val contentW = (sourceWidth * scale).roundToInt().coerceIn(1, inputWidth)
        val contentH = (sourceHeight * scale).roundToInt().coerceIn(1, inputHeight)
        val left = (inputWidth - contentW) / 2
        val top = (inputHeight - contentH) / 2
        return Letterbox(
            inputWidth, inputHeight,
            Rect(left, top, left + contentW, top + contentH),
            contentW.toFloat() / sourceWidth,
            contentH.toFloat() / sourceHeight
        )
    }

    /** Rectangular model size preserving aspect, sides multiple of [multiple]. */
    fun aspectModelSize(
        sourceWidth: Int,
        sourceHeight: Int,
        longSide: Int,
        multiple: Int = 32,
        minShortSide: Int = 128
    ): Pair<Int, Int> {
        require(sourceWidth > 0 && sourceHeight > 0 && longSide > 0)
        val m = multiple.coerceAtLeast(1)
        fun roundMultiple(v: Float): Int =
            ((v / m).roundToInt() * m).coerceAtLeast(m)
        val long = roundMultiple(longSide.toFloat())
        val shortRaw = if (sourceWidth >= sourceHeight) {
            long.toFloat() * sourceHeight / sourceWidth
        } else {
            long.toFloat() * sourceWidth / sourceHeight
        }
        val short = roundMultiple(shortRaw)
            .coerceAtLeast(roundMultiple(minShortSide.toFloat()))
        return if (sourceWidth >= sourceHeight) long to short else short to long
    }

    fun cropPlane(
        plane: FloatArray,
        width: Int,
        height: Int,
        rect: Rect
    ): FloatArray {
        val r = Rect(
            rect.left.coerceIn(0, width), rect.top.coerceIn(0, height),
            rect.right.coerceIn(0, width), rect.bottom.coerceIn(0, height)
        )
        if (r.isEmpty() || plane.size < width * height) return FloatArray(0)
        val out = FloatArray(r.width * r.height)
        for (y in 0 until r.height) {
            System.arraycopy(
                plane, (r.top + y) * width + r.left,
                out, y * r.width, r.width
            )
        }
        return out
    }

    fun resizePlane(
        plane: FloatArray,
        width: Int,
        height: Int,
        outWidth: Int,
        outHeight: Int
    ): FloatArray {
        if (width <= 0 || height <= 0 || outWidth <= 0 || outHeight <= 0 ||
            plane.size < width * height
        ) return FloatArray((outWidth * outHeight).coerceAtLeast(0))
        if (width == outWidth && height == outHeight) {
            return plane.copyOf(width * height)
        }
        val out = FloatArray(outWidth * outHeight)
        for (y in 0 until outHeight) {
            val sy = ((y + 0.5f) * height / outHeight - 0.5f)
                .coerceIn(0f, (height - 1).toFloat())
            val y0 = sy.toInt()
            val y1 = min(y0 + 1, height - 1)
            val fy = sy - y0
            for (x in 0 until outWidth) {
                val sx = ((x + 0.5f) * width / outWidth - 0.5f)
                    .coerceIn(0f, (width - 1).toFloat())
                val x0 = sx.toInt()
                val x1 = min(x0 + 1, width - 1)
                val fx = sx - x0
                val top = plane[y0 * width + x0] * (1f - fx) +
                    plane[y0 * width + x1] * fx
                val bottom = plane[y1 * width + x0] * (1f - fx) +
                    plane[y1 * width + x1] * fx
                out[y * outWidth + x] = top * (1f - fy) + bottom * fy
            }
        }
        return out
    }

    // ------------------------------------------------------------------
    // Subject identity (phase 1)
    // ------------------------------------------------------------------

    data class Component(
        val id: Int,
        val count: Int,
        val centroidX: Float,
        val centroidY: Float,
        val meanProbability: Float,
        val bounds: Rect,
        val meanRed: Float = 0f,
        val meanGreen: Float = 0f,
        val meanBlue: Float = 0f,
        val meanDepth: Float = Float.NaN
    ) {
        val areaFraction: Float get() = count.toFloat()
    }

    /**
     * Connected components over a soft mask. Colour/depth means are
     * appearance descriptors for identity assignment; they are not a
     * category classifier.
     */
    fun components(
        mask: FloatArray,
        width: Int,
        height: Int,
        threshold: Float = 0.42f,
        argb: IntArray? = null,
        depth: FloatArray? = null
    ): Pair<IntArray, List<Component>> {
        val size = width * height
        val labels = IntArray(size.coerceAtLeast(0)) { -1 }
        if (width <= 0 || height <= 0 || mask.size < size) {
            return labels to emptyList()
        }
        val out = mutableListOf<Component>()
        val stack = IntArray(size)
        for (start in 0 until size) {
            if (labels[start] >= 0 || mask[start] < threshold) continue
            val id = out.size
            var sp = 0
            stack[sp++] = start
            labels[start] = id
            var count = 0
            var sumX = 0.0; var sumY = 0.0; var sumP = 0.0
            var sumR = 0.0; var sumG = 0.0; var sumB = 0.0
            var sumD = 0.0; var depthCount = 0
            var minX = width; var maxX = -1; var minY = height; var maxY = -1
            while (sp > 0) {
                val p = stack[--sp]
                val x = p % width
                val y = p / width
                count++
                sumX += x; sumY += y; sumP += mask[p]
                if (argb != null && p < argb.size) {
                    val c = argb[p]
                    sumR += ((c shr 16) and 0xFF) / 255.0
                    sumG += ((c shr 8) and 0xFF) / 255.0
                    sumB += (c and 0xFF) / 255.0
                }
                if (depth != null && p < depth.size && depth[p].isFinite()) {
                    sumD += depth[p]; depthCount++
                }
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx; val ny = y + dy
                    if (nx !in 0 until width || ny !in 0 until height) continue
                    val q = ny * width + nx
                    if (labels[q] < 0 && mask[q] >= threshold) {
                        labels[q] = id
                        stack[sp++] = q
                    }
                }
            }
            if (count > 0) {
                out += Component(
                    id, count,
                    (sumX / count / width).toFloat(),
                    (sumY / count / height).toFloat(),
                    (sumP / count).toFloat(),
                    Rect(minX, minY, maxX + 1, maxY + 1),
                    (sumR / count).toFloat(),
                    (sumG / count).toFloat(),
                    (sumB / count).toFloat(),
                    if (depthCount > 0) (sumD / depthCount).toFloat()
                    else Float.NaN
                )
            }
        }
        return labels to out
    }

    data class TrackState(
        val identity: Int = 1,
        val centroidX: Float = 0.5f,
        val centroidY: Float = 0.5f,
        val velocityX: Float = 0f,
        val velocityY: Float = 0f,
        val areaFraction: Float = 0f,
        val meanRed: Float = 0f,
        val meanGreen: Float = 0f,
        val meanBlue: Float = 0f,
        val meanDepth: Float = Float.NaN,
        val missedFrames: Int = 0,
        val locked: Boolean = false,
        /** False when no colour was available (mask-only frames). */
        val appearanceKnown: Boolean = false
    )

    data class TrackResult(
        val mask: FloatArray,
        val state: TrackState,
        val found: Boolean,
        val component: Component?
    )

    /**
     * Persistent identity assignment. A tap creates a lock; afterwards
     * candidates are scored against predicted position, area,
     * appearance and depth. A challenger must beat the incumbent by a
     * margin (hysteresis), and a short occlusion keeps the identity
     * alive instead of jumping to the other person.
     */
    class SubjectTracker {
        var state: TrackState? = null
            private set

        fun reset() { state = null }

        fun update(
            mask: FloatArray,
            width: Int,
            height: Int,
            tapX: Float? = null,
            tapY: Float? = null,
            argb: IntArray? = null,
            depth: FloatArray? = null,
            autoSelectLargest: Boolean = true
        ): TrackResult {
            val size = width * height
            if (width <= 0 || height <= 0 || mask.size < size) {
                return TrackResult(FloatArray(size.coerceAtLeast(0)), state ?: TrackState(), false, null)
            }
            val (labels, comps) = components(mask, width, height, argb = argb, depth = depth)
            val usable = comps.filter { it.count >= max(8, (size * 0.0008f).toInt()) }
            if (usable.isEmpty()) {
                val old = state
                if (old != null) {
                    state = old.copy(missedFrames = old.missedFrames + 1)
                }
                return TrackResult(FloatArray(size), state ?: TrackState(), false, null)
            }
            val tapped = tapX != null && tapY != null &&
                (state == null || hypot(tapX - state!!.centroidX, tapY - state!!.centroidY) > 0.035f)
            val chosen: Component? = when {
                tapped -> {
                    val px = (tapX!!.coerceIn(0f, 1f) * (width - 1)).toInt()
                    val py = (tapY!!.coerceIn(0f, 1f) * (height - 1)).toInt()
                    val label = labels[py * width + px]
                    if (label >= 0) comps[label]
                    else usable.maxByOrNull { c ->
                        val d = hypot(c.centroidX - tapX, c.centroidY - tapY)
                        min(c.count.toFloat() / size, 0.25f) * 1.5f - d * 1.8f
                    }
                }
                state != null -> {
                    val s = state!!
                    val predictedX = s.centroidX + s.velocityX
                    val predictedY = s.centroidY + s.velocityY
                    fun score(c: Component): Float {
                        val d = hypot(c.centroidX - predictedX, c.centroidY - predictedY)
                        val area = c.count.toFloat() / size
                        val areaCost = if (s.areaFraction > 0f) {
                            abs(ln((area + 1e-5f) / (s.areaFraction + 1e-5f)))
                        } else 0f
                        val colourCost = sqrt(
                            (c.meanRed - s.meanRed) * (c.meanRed - s.meanRed) +
                                (c.meanGreen - s.meanGreen) * (c.meanGreen - s.meanGreen) +
                                (c.meanBlue - s.meanBlue) * (c.meanBlue - s.meanBlue)
                        )
                        val depthCost = if (c.meanDepth.isFinite() && s.meanDepth.isFinite()) {
                            abs(c.meanDepth - s.meanDepth)
                        } else 0f
                        return d * 2.4f + areaCost * 0.35f +
                            colourCost * 0.55f + depthCost * 0.45f -
                            c.meanProbability * 0.08f
                    }
                    val ranked = usable.sortedBy { score(it) }
                    val best = ranked.first()
                    // Occlusion / re-entry gate with a minimum
                    // similarity that NEVER expires: after 45 missed
                    // frames a different person must not inherit the
                    // identity just because the real subject stayed
                    // hidden. Appearance (area/colour/depth) must stay
                    // similar; a far re-entry is allowed only when the
                    // appearance match is strong.
                    val bestDistance = hypot(
                        best.centroidX - predictedX,
                        best.centroidY - predictedY
                    )
                    val bestArea = best.count.toFloat() / size
                    val areaCost = if (s.areaFraction > 0f) {
                        abs(ln((bestArea + 1e-5f) / (s.areaFraction + 1e-5f)))
                    } else 0f
                    val colourCost = sqrt(
                        (best.meanRed - s.meanRed) * (best.meanRed - s.meanRed) +
                            (best.meanGreen - s.meanGreen) *
                            (best.meanGreen - s.meanGreen) +
                            (best.meanBlue - s.meanBlue) *
                            (best.meanBlue - s.meanBlue)
                    )
                    val depthCost = if (best.meanDepth.isFinite() &&
                        s.meanDepth.isFinite()
                    ) abs(best.meanDepth - s.meanDepth) else 0f
                    val appearanceCost = areaCost * 0.35f +
                        colourCost * 0.55f + depthCost * 0.45f
                    // Unknown appearance (mask-only frames, colour
                    // all zero) is not a strong match: far
                    // candidates stay rejected without colour/depth
                    // evidence, at any missed-frame count.
                    val appearanceEvidence = s.appearanceKnown &&
                        argb != null
                    val similarEnough = if (appearanceEvidence) {
                        appearanceCost <= 0.30f &&
                            (bestDistance <= 0.24f ||
                                appearanceCost <= 0.12f)
                    } else {
                        bestDistance <= 0.24f && score(best) <= 0.55f
                    }
                    if (!similarEnough) null else best
                }
                autoSelectLargest -> usable.maxByOrNull {
                    it.count * (0.65f + 0.35f * it.meanProbability)
                }
                else -> null
            }
            if (chosen == null) {
                val old = state
                if (old != null) state = old.copy(missedFrames = old.missedFrames + 1)
                return TrackResult(FloatArray(size), state ?: TrackState(), false, null)
            }
            val out = FloatArray(size)
            for (i in 0 until size) {
                if (labels[i] == chosen.id) {
                    out[i] = mask[i].coerceIn(0f, 1f)
                } else if (mask[i] > 0f) {
                    val x = i % width; val y = i / width
                    var near = false
                    for (dy in -2..2) for (dx in -2..2) {
                        val nx = x + dx; val ny = y + dy
                        if (nx in 0 until width && ny in 0 until height &&
                            labels[ny * width + nx] == chosen.id
                        ) near = true
                    }
                    if (near) out[i] = mask[i].coerceIn(0f, 0.82f)
                }
            }
            val old = state
            val area = chosen.count.toFloat() / size
            val vx = if (old != null && !tapped) {
                (chosen.centroidX - old.centroidX) * 0.55f + old.velocityX * 0.45f
            } else 0f
            val vy = if (old != null && !tapped) {
                (chosen.centroidY - old.centroidY) * 0.55f + old.velocityY * 0.45f
            } else 0f
            val next = TrackState(
                identity = if (tapped) (old?.identity ?: 0) + 1 else old?.identity ?: 1,
                centroidX = chosen.centroidX,
                centroidY = chosen.centroidY,
                velocityX = vx.coerceIn(-0.08f, 0.08f),
                velocityY = vy.coerceIn(-0.08f, 0.08f),
                areaFraction = area,
                meanRed = chosen.meanRed,
                meanGreen = chosen.meanGreen,
                meanBlue = chosen.meanBlue,
                meanDepth = chosen.meanDepth,
                missedFrames = 0,
                locked = tapped || old?.locked == true,
                appearanceKnown = argb != null ||
                    old?.appearanceKnown == true
            )
            state = next
            return TrackResult(out, next, true, chosen)
        }
    }

    /**
     * Tap-any-object prompt region from colour + relative depth.
     * This is deliberately not presented as a foundation tracker:
     * EdgeTAM/EfficientTAM exports are Apache-2.0 but multi-graph,
     * hard-mask and unverified on the target phone in this PR. The
     * prompt region gives animals/objects a real seed today and the
     * identity tracker above carries it across frames; the matte is
     * then refined by guided filtering and flow alignment.
     */
    fun promptRegionMask(
        argb: IntArray,
        width: Int,
        height: Int,
        tapX: Float,
        tapY: Float,
        depth: FloatArray? = null
    ): FloatArray {
        val size = width * height
        val out = FloatArray(size.coerceAtLeast(0))
        if (width <= 0 || height <= 0 || argb.size < size) return out
        val seedX = (tapX.coerceIn(0f, 1f) * (width - 1)).toInt()
        val seedY = (tapY.coerceIn(0f, 1f) * (height - 1)).toInt()
        // Robust seed colour/depth from a 5x5 neighbourhood.
        var sr = 0.0; var sg = 0.0; var sb = 0.0; var sd = 0.0; var n = 0; var nd = 0
        for (dy in -2..2) for (dx in -2..2) {
            val x = seedX + dx; val y = seedY + dy
            if (x !in 0 until width || y !in 0 until height) continue
            val c = argb[y * width + x]
            sr += ((c shr 16) and 0xFF) / 255.0
            sg += ((c shr 8) and 0xFF) / 255.0
            sb += (c and 0xFF) / 255.0
            n++
            if (depth != null && depth.size >= size && depth[y * width + x].isFinite()) {
                sd += depth[y * width + x]; nd++
            }
        }
        if (n == 0) return out
        sr /= n; sg /= n; sb /= n
        val seedDepth = if (nd > 0) (sd / nd).toFloat() else Float.NaN
        val visited = BooleanArray(size)
        val stack = IntArray(size)
        var sp = 0
        val seed = seedY * width + seedX
        stack[sp++] = seed
        visited[seed] = true
        var accepted = 0
        val maxArea = (size * 0.72f).toInt()
        while (sp > 0 && accepted < maxArea) {
            val p = stack[--sp]
            val c = argb[p]
            val dr = ((c shr 16) and 0xFF) / 255.0 - sr
            val dg = ((c shr 8) and 0xFF) / 255.0 - sg
            val db = (c and 0xFF) / 255.0 - sb
            val colourDist = sqrt(dr * dr + dg * dg + db * db).toFloat()
            val depthDist = if (seedDepth.isFinite() && depth != null &&
                p < depth.size && depth[p].isFinite()
            ) abs(depth[p] - seedDepth) else 0f
            val score = colourDist * 1.15f + depthDist * 0.85f
            if (p != seed && score > 0.34f) continue
            out[p] = (1f - score / 0.42f).coerceIn(0.18f, 1f)
            accepted++
            val x = p % width; val y = p / width
            val neighbours = intArrayOf(
                if (x > 0) p - 1 else -1,
                if (x + 1 < width) p + 1 else -1,
                if (y > 0) p - width else -1,
                if (y + 1 < height) p + width else -1
            )
            for (q in neighbours) {
                if (q >= 0 && !visited[q]) {
                    visited[q] = true
                    stack[sp++] = q
                }
            }
        }
        // A one-pixel colour speck is not an object.
        if (accepted < max(12, size / 4000)) return FloatArray(size)
        return out
    }

    // ------------------------------------------------------------------
    // Optical flow + temporal matte (phase 2)
    // ------------------------------------------------------------------

    data class FlowField(
        val width: Int,
        val height: Int,
        val blockSize: Int,
        val dx: FloatArray,
        val dy: FloatArray,
        val confidence: FloatArray,
        val meanConfidence: Float,
        val sceneCut: Boolean
    )

    fun lumaPlane(argb: IntArray, width: Int, height: Int): FloatArray {
        val size = width * height
        val out = FloatArray(size.coerceAtLeast(0))
        for (i in 0 until min(size, argb.size)) {
            val c = argb[i]
            out[i] = (0.299f * ((c shr 16) and 0xFF) +
                0.587f * ((c shr 8) and 0xFF) +
                0.114f * (c and 0xFF)) / 255f
        }
        return out
    }

    /**
     * Pyramidal coarse-to-fine flow from [from] to [to] on luma.
     *
     * The previous exhaustive search evaluated (2r+1)^2 = 441
     * candidates per block at full resolution (measured 21.4 ms
     * median per neighbour pair at 288x512 on the host JVM). This
     * version searches a 5x5 neighbourhood around the propagated
     * offset at each pyramid level (quarter, half, full), with
     * early-terminated SAD: 75 candidates, most on downsampled
     * planes. On Android the identical algorithm runs in native
     * code ([CinematicNativeFlow]); this Kotlin path is the
     * fallback and the unit-test reference. Confidence comes from
     * the best/second-best ratio plus residual at the finest level,
     * so occlusions and scene cuts down-weight temporal fusion
     * instead of dragging ghosts.
     */
    fun estimateFlow(
        from: FloatArray,
        to: FloatArray,
        width: Int,
        height: Int,
        blockSize: Int = 16,
        searchRadius: Int = 10
    ): FlowField {
        val bw = max(1, (width + blockSize - 1) / blockSize)
        val bh = max(1, (height + blockSize - 1) / blockSize)
        val dx = FloatArray(bw * bh)
        val dy = FloatArray(bw * bh)
        val confidence = FloatArray(bw * bh)
        if (width <= 0 || height <= 0 || from.size < width * height ||
            to.size < width * height
        ) {
            return FlowField(bw, bh, blockSize, dx, dy, confidence, 0f, true)
        }
        // Native pyramidal implementation when the .so is present
        // (Android); identical maths, no per-candidate Kotlin loops.
        CinematicNativeFlow.estimate(
            from, to, width, height, blockSize, searchRadius
        )?.let { packed ->
            if (packed.size >= bw * bh * 3 + 2) {
                var confSum = 0f
                for (i in 0 until bw * bh) {
                    dx[i] = packed[i * 3]
                    dy[i] = packed[i * 3 + 1]
                    confidence[i] = packed[i * 3 + 2].coerceIn(0f, 1f)
                    confSum += confidence[i]
                }
                val meanConf = confSum / max(1, bw * bh)
                val meanResidual = packed[bw * bh * 3 + 1]
                return FlowField(
                    bw, bh, blockSize, dx, dy, confidence, meanConf,
                    sceneCut = meanResidual > 0.16f || meanConf < 0.18f
                )
            }
        }
        // Pyramid: level 0 = full, each next level halves both axes.
        val levels = ArrayList<Triple<FloatArray, FloatArray, Pair<Int, Int>>>()
        levels.add(Triple(from, to, width to height))
        while (levels.size < 3) {
            val (pf, pt, dims) = levels.last()
            val (pw, ph) = dims
            if (min(pw, ph) <= 64) break
            val nw = max(1, pw / 2); val nh = max(1, ph / 2)
            fun down(plane: FloatArray): FloatArray {
                val out = FloatArray(nw * nh)
                for (y in 0 until nh) for (x in 0 until nw) {
                    val sx = min(x * 2, pw - 1); val sy = min(y * 2, ph - 1)
                    val sx1 = min(sx + 1, pw - 1); val sy1 = min(sy + 1, ph - 1)
                    out[y * nw + x] = 0.25f * (
                        plane[sy * pw + sx] + plane[sy * pw + sx1] +
                            plane[sy1 * pw + sx] + plane[sy1 * pw + sx1]
                        )
                }
                return out
            }
            levels.add(Triple(down(pf), down(pt), nw to nh))
        }
        var confSum = 0f
        var residualSum = 0f
        for (by in 0 until bh) for (bx in 0 until bw) {
            val x0 = bx * blockSize
            val y0 = by * blockSize
            var offsetX = 0
            var offsetY = 0
            var best = Float.MAX_VALUE
            var second = Float.MAX_VALUE
            // Coarse to fine. At level L one plane pixel covers
            // 2^L full-resolution pixels; the 5x5 search around the
            // propagated offset covers +/-2*2^L full-res pixels,
            // so three levels reach the old +/-10..14 radius.
            for (level in levels.size - 1 downTo 0) {
                val (lf, lt, dims) = levels[level]
                val (lw, lh) = dims
                val scale = 1 shl level
                val lx0 = x0 / scale; val ly0 = y0 / scale
                val lBlock = max(4, blockSize / scale)
                val step = if (level == 0) 2 else 1
                val reach = if (level == levels.size - 1) {
                    max(2, searchRadius / scale + 1)
                } else 2
                var levelBest = Float.MAX_VALUE
                var levelSecond = Float.MAX_VALUE
                var levelBestDx = offsetX
                var levelBestDy = offsetY
                for (oy in -reach..reach) {
                    for (ox in -reach..reach) {
                        val candX = offsetX + ox * scale
                        val candY = offsetY + oy * scale
                        if (abs(candX) > searchRadius + scale ||
                            abs(candY) > searchRadius + scale
                        ) continue
                        val tx0 = lx0 + candX / scale
                        val ty0 = ly0 + candY / scale
                        var sad = 0f
                        var samples = 0
                        val abort = levelBest * 64f
                        var y = 0
                        while (y < lBlock && ly0 + y < lh) {
                            val ty = ty0 + y
                            if (ty in 0 until lh) {
                                var x = 0
                                while (x < lBlock && lx0 + x < lw) {
                                    val tx = tx0 + x
                                    if (tx in 0 until lw) {
                                        sad += abs(
                                            lf[(ly0 + y) * lw + lx0 + x] -
                                                lt[ty * lw + tx]
                                        )
                                        samples++
                                        if (sad > abort && samples > 8) break
                                    }
                                    x += step
                                }
                            }
                            if (sad > abort && samples > 8) break
                            y += step
                        }
                        if (samples < 8) continue
                        val score = sad / samples +
                            0.0015f * (abs(candX) + abs(candY))
                        if (score < levelBest) {
                            levelSecond = levelBest
                            levelBest = score
                            levelBestDx = candX; levelBestDy = candY
                        } else if (score < levelSecond) {
                            levelSecond = score
                        }
                    }
                }
                offsetX = levelBestDx
                offsetY = levelBestDy
                if (level == 0) {
                    best = levelBest
                    second = levelSecond
                }
            }
            val index = by * bw + bx
            dx[index] = offsetX.toFloat()
            dy[index] = offsetY.toFloat()
            val uniqueness = if (second.isFinite() && second > 1e-6f) {
                (1f - best / second).coerceIn(0f, 1f)
            } else 0f
            val residualConf = exp(-best * 14f)
            val conf = (0.25f + 0.75f * uniqueness) * residualConf
            confidence[index] = conf.coerceIn(0f, 1f)
            confSum += confidence[index]
            residualSum += best
        }
        val meanConf = confSum / max(1, bw * bh)
        val meanResidual = residualSum / max(1, bw * bh)
        return FlowField(
            bw, bh, blockSize, dx, dy, confidence, meanConf,
            sceneCut = meanResidual > 0.16f || meanConf < 0.18f
        )
    }

    /** Warps [plane] by flow defined on the destination grid. */
    fun warpPlane(
        plane: FloatArray,
        width: Int,
        height: Int,
        flow: FlowField,
        sign: Float = 1f
    ): FloatArray {
        val out = FloatArray(width * height)
        if (plane.size < width * height) return out
        for (y in 0 until height) {
            val by = min(y / flow.blockSize, flow.height - 1)
            for (x in 0 until width) {
                val bx = min(x / flow.blockSize, flow.width - 1)
                val bi = by * flow.width + bx
                val sx = x + sign * flow.dx[bi]
                val sy = y + sign * flow.dy[bi]
                out[y * width + x] = bilinear(plane, width, height, sx, sy)
            }
        }
        return out
    }

    fun flowConfidencePlane(flow: FlowField, width: Int, height: Int): FloatArray {
        val out = FloatArray(width * height)
        for (y in 0 until height) {
            val by = min(y / flow.blockSize, flow.height - 1)
            for (x in 0 until width) {
                val bx = min(x / flow.blockSize, flow.width - 1)
                out[y * width + x] = flow.confidence[by * flow.width + bx]
            }
        }
        return out
    }

    private fun bilinear(
        plane: FloatArray,
        width: Int,
        height: Int,
        x: Float,
        y: Float
    ): Float {
        if (x < 0f || y < 0f || x > width - 1 || y > height - 1) return 0f
        val x0 = x.toInt().coerceIn(0, width - 1)
        val y0 = y.toInt().coerceIn(0, height - 1)
        val x1 = min(x0 + 1, width - 1)
        val y1 = min(y0 + 1, height - 1)
        val fx = x - x0; val fy = y - y0
        val top = plane[y0 * width + x0] * (1f - fx) + plane[y0 * width + x1] * fx
        val bottom = plane[y1 * width + x0] * (1f - fx) + plane[y1 * width + x1] * fx
        return top * (1f - fy) + bottom * fy
    }

    data class TemporalFrame(
        val mask: FloatArray,
        val luma: FloatArray,
        val width: Int,
        val height: Int,
        val timestampUs: Long
    )

    /**
     * Flow-aligned bidirectional matte. Neighbour masks are warped
     * into centre coordinates before any fusion; unaligned max/mean
     * fusion (the old method) is not used. Confidence and agreement
     * gates reject occlusions, and a scene cut isolates the centre.
     */
    fun flowAlignedBidirectionalMask(
        window: List<TemporalFrame>,
        centerIndex: Int,
        sigmaFrames: Float = 1.45f
    ): FloatArray {
        require(window.isNotEmpty() && centerIndex in window.indices)
        val center = window[centerIndex]
        val size = center.width * center.height
        val anySubject = window.any {
            it.width == center.width && it.height == center.height &&
                !CinematicMath.subjectWeak(CinematicMath.subjectStats(it.mask))
        }
        if (!anySubject) return FloatArray(size)
        val out = FloatArray(size)
        val weights = FloatArray(size)
        val sigma = sigmaFrames.coerceAtLeast(0.25f)
        for ((index, frame) in window.withIndex()) {
            if (frame.width != center.width || frame.height != center.height ||
                frame.mask.size < size
            ) continue
            val distance = (index - centerIndex).toFloat()
            val timeWeight = exp(-(distance * distance) / (2f * sigma * sigma))
            val aligned: FloatArray
            val confidence: FloatArray
            if (index == centerIndex) {
                aligned = frame.mask
                confidence = FloatArray(size) { 1f }
            } else {
                // Flow centre -> neighbour; sampling neighbour at
                // centre+flow aligns it back to centre coordinates.
                val flow = estimateFlow(
                    center.luma, frame.luma, center.width, center.height,
                    blockSize = 16,
                    searchRadius = if (abs(index - centerIndex) > 1) 14 else 10
                )
                if (flow.sceneCut) continue
                aligned = warpPlane(frame.mask, center.width, center.height, flow, 1f)
                confidence = flowConfidencePlane(flow, center.width, center.height)
            }
            for (i in 0 until size) {
                val value = aligned[i].coerceIn(0f, 1f)
                val centreValue = center.mask[i].coerceIn(0f, 1f)
                val disagreement = abs(value - centreValue)
                val agreement = when {
                    index == centerIndex -> 1f
                    disagreement <= 0.16f -> 1f
                    disagreement >= 0.78f -> 0.03f
                    else -> 1f - (disagreement - 0.16f) / 0.62f * 0.97f
                }
                val w = timeWeight * agreement *
                    (0.15f + 0.85f * confidence[i])
                out[i] += value * w
                weights[i] += w
            }
        }
        for (i in 0 until size) {
            out[i] = if (weights[i] > 0f) {
                (out[i] / weights[i]).coerceIn(0f, 1f)
            } else center.mask[i].coerceIn(0f, 1f)
        }
        return CinematicMath.calibrateMask(out)
    }

    // ------------------------------------------------------------------
    // Trimap, crop/tile refinement, guided filter, decontamination
    // ------------------------------------------------------------------

    enum class TrimapClass { FOREGROUND, BACKGROUND, UNKNOWN }

    fun trimap(mask: FloatArray): Array<TrimapClass> =
        Array(mask.size) {
            when {
                mask[it] >= 0.92f -> TrimapClass.FOREGROUND
                mask[it] <= 0.06f -> TrimapClass.BACKGROUND
                else -> TrimapClass.UNKNOWN
            }
        }

    fun subjectBounds(
        mask: FloatArray,
        width: Int,
        height: Int,
        threshold: Float = 0.08f,
        padFraction: Float = 0.12f
    ): Rect? {
        var minX = width; var maxX = -1; var minY = height; var maxY = -1
        for (y in 0 until height) for (x in 0 until width) {
            if (mask[y * width + x] >= threshold) {
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
        if (maxX < 0) return null
        val padX = max(8, ((maxX - minX + 1) * padFraction).toInt())
        val padY = max(8, ((maxY - minY + 1) * padFraction).toInt())
        return Rect(
            max(0, minX - padX), max(0, minY - padY),
            min(width, maxX + 1 + padX), min(height, maxY + 1 + padY)
        )
    }

    /**
     * Tiles covering the uncertain trimap band, ranked by uncertainty
     * mass. The renderer re-runs the matte model on at most [maxTiles]
     * of these crops instead of spending a second full-frame pass.
     */
    fun uncertainTiles(
        mask: FloatArray,
        width: Int,
        height: Int,
        tileSize: Int = 192,
        maxTiles: Int = 4
    ): List<Rect> {
        val bounds = subjectBounds(mask, width, height, 0.04f, 0.04f)
            ?: return emptyList()
        val scored = mutableListOf<Pair<Float, Rect>>()
        var top = bounds.top
        while (top < bounds.bottom) {
            var left = bounds.left
            while (left < bounds.right) {
                val rect = Rect(
                    left, top,
                    min(width, left + tileSize),
                    min(height, top + tileSize)
                )
                var uncertainty = 0f
                for (y in rect.top until rect.bottom) {
                    for (x in rect.left until rect.right) {
                        val p = mask[y * width + x].coerceIn(0f, 1f)
                        uncertainty += 1f - abs(p - 0.5f) * 2f
                    }
                }
                if (uncertainty > rect.width * rect.height * 0.015f) {
                    scored += uncertainty to rect
                }
                left += tileSize / 2
            }
            top += tileSize / 2
        }
        return scored.sortedByDescending { it.first }
            .take(maxTiles.coerceAtLeast(0)).map { it.second }
    }

    /** Merges a refined crop matte only where the base matte is uncertain. */
    fun mergeRefinedCrop(
        base: FloatArray,
        width: Int,
        height: Int,
        refined: FloatArray,
        refinedWidth: Int,
        refinedHeight: Int,
        rect: Rect
    ): FloatArray {
        val out = base.copyOf(width * height)
        val resized = resizePlane(
            refined, refinedWidth, refinedHeight, rect.width, rect.height
        )
        for (y in 0 until rect.height) for (x in 0 until rect.width) {
            val gx = rect.left + x; val gy = rect.top + y
            if (gx !in 0 until width || gy !in 0 until height) continue
            val i = gy * width + gx
            val p = out[i].coerceIn(0f, 1f)
            val uncertainty = 1f - abs(p - 0.5f) * 2f
            val edgeDistance = min(
                min(x, rect.width - 1 - x), min(y, rect.height - 1 - y)
            )
            val feather = (edgeDistance / 10f).coerceIn(0f, 1f)
            val w = (0.25f + 0.75f * uncertainty) * feather
            out[i] = (p * (1f - w) + resized[y * rect.width + x] * w)
                .coerceIn(0f, 1f)
        }
        return out
    }

    /**
     * Fast guided filter (box-filter form) of [input] guided by luma.
     * Used to snap the matte to image edges at analysis resolution
     * before the GL compose; the shader keeps its own colour gate.
     */
    fun guidedFilter(
        guide: FloatArray,
        input: FloatArray,
        width: Int,
        height: Int,
        radius: Int = 4,
        epsilon: Float = 0.0015f
    ): FloatArray {
        val size = width * height
        if (guide.size < size || input.size < size) return input.copyOf(size)
        val meanI = boxBlur(guide, width, height, radius)
        val meanP = boxBlur(input, width, height, radius)
        val corrI = boxBlur(FloatArray(size) { guide[it] * guide[it] }, width, height, radius)
        val corrIp = boxBlur(FloatArray(size) { guide[it] * input[it] }, width, height, radius)
        val a = FloatArray(size)
        val b = FloatArray(size)
        for (i in 0 until size) {
            val variance = corrI[i] - meanI[i] * meanI[i]
            val covariance = corrIp[i] - meanI[i] * meanP[i]
            a[i] = covariance / (variance + epsilon)
            b[i] = meanP[i] - a[i] * meanI[i]
        }
        val meanA = boxBlur(a, width, height, radius)
        val meanB = boxBlur(b, width, height, radius)
        return FloatArray(size) {
            (meanA[it] * guide[it] + meanB[it]).coerceIn(0f, 1f)
        }
    }

    fun boxBlur(
        plane: FloatArray,
        width: Int,
        height: Int,
        radius: Int
    ): FloatArray {
        if (radius <= 0) return plane.copyOf(width * height)
        val tmp = FloatArray(width * height)
        val out = FloatArray(width * height)
        for (y in 0 until height) {
            var sum = 0f
            for (x in -radius..radius) {
                sum += plane[y * width + x.coerceIn(0, width - 1)]
            }
            for (x in 0 until width) {
                tmp[y * width + x] = sum / (2 * radius + 1)
                val remove = plane[y * width + (x - radius).coerceIn(0, width - 1)]
                val add = plane[y * width + (x + radius + 1).coerceIn(0, width - 1)]
                sum += add - remove
            }
        }
        for (x in 0 until width) {
            var sum = 0f
            for (y in -radius..radius) {
                sum += tmp[y.coerceIn(0, height - 1) * width + x]
            }
            for (y in 0 until height) {
                out[y * width + x] = sum / (2 * radius + 1)
                val remove = tmp[(y - radius).coerceIn(0, height - 1) * width + x]
                val add = tmp[(y + radius + 1).coerceIn(0, height - 1) * width + x]
                sum += add - remove
            }
        }
        return out
    }

    data class ForegroundColour(val red: Float, val green: Float, val blue: Float)

    /**
     * Decontaminated foreground colour with a LOCAL background
     * estimate. Observed = alpha*F + (1-alpha)*B; B is estimated
     * per pixel from nearby confident-background pixels (box-filtered
     * background-weighted colour divided by box-filtered background
     * weight, two radii so the estimate reaches across the subject
     * edge), not from one global background average. The returned
     * RGB planes are uploaded as a texture and the GL compose
     * blends them in only in the uncertain alpha band, so hair/ear
     * edges carry foreground colour instead of a background-tinted
     * halo. Confident foreground (alpha ~ 1) is returned unchanged.
     */
    fun decontaminateForeground(
        argb: IntArray,
        mask: FloatArray,
        width: Int,
        height: Int
    ): Triple<FloatArray, FloatArray, FloatArray> {
        val size = width * height
        val red = FloatArray(size); val green = FloatArray(size)
        val blue = FloatArray(size)
        if (width <= 0 || height <= 0 || argb.size < size ||
            mask.size < size
        ) return Triple(red, green, blue)
        // Confident-background weight and weighted colour planes.
        val bgWeight = FloatArray(size)
        val bgR = FloatArray(size); val bgG = FloatArray(size)
        val bgB = FloatArray(size)
        var globalR = 0.0; var globalG = 0.0; var globalB = 0.0
        var globalN = 0
        for (i in 0 until size) {
            val c = argb[i]
            val r = ((c shr 16) and 0xFF) / 255f
            val g = ((c shr 8) and 0xFF) / 255f
            val b = (c and 0xFF) / 255f
            red[i] = r; green[i] = g; blue[i] = b
            val w = (1f - mask[i].coerceIn(0f, 1f)).let {
                // Only confident background votes for B.
                if (mask[i] <= 0.05f) 1f else 0f
            }
            bgWeight[i] = w
            bgR[i] = r * w; bgG[i] = g * w; bgB[i] = b * w
            if (w > 0f) {
                globalR += r; globalG += g; globalB += b; globalN++
            }
        }
        if (globalN == 0) return Triple(red, green, blue)
        globalR /= globalN; globalG /= globalN; globalB /= globalN
        // Local estimate at two radii; the wider one fills pixels
        // whose neighbourhood has no confident background.
        val radius = max(6, min(width, height) / 24)
        val localW = boxBlur(bgWeight, width, height, radius)
        val localR = boxBlur(bgR, width, height, radius)
        val localG = boxBlur(bgG, width, height, radius)
        val localB = boxBlur(bgB, width, height, radius)
        val wideW = boxBlur(bgWeight, width, height, radius * 3)
        val wideR = boxBlur(bgR, width, height, radius * 3)
        val wideG = boxBlur(bgG, width, height, radius * 3)
        val wideB = boxBlur(bgB, width, height, radius * 3)
        for (i in 0 until size) {
            val a = mask[i].coerceIn(0f, 1f)
            // Only the uncertain band needs decontamination.
            if (a <= 0.03f || a >= 0.97f) continue
            val estR: Float; val estG: Float; val estB: Float
            when {
                localW[i] > 0.02f -> {
                    estR = localR[i] / localW[i]
                    estG = localG[i] / localW[i]
                    estB = localB[i] / localW[i]
                }
                wideW[i] > 0.01f -> {
                    estR = wideR[i] / wideW[i]
                    estG = wideG[i] / wideW[i]
                    estB = wideB[i] / wideW[i]
                }
                else -> {
                    estR = globalR.toFloat(); estG = globalG.toFloat()
                    estB = globalB.toFloat()
                }
            }
            val denom = max(a, 0.08f)
            red[i] = ((red[i] - (1f - a) * estR) / denom).coerceIn(0f, 1f)
            green[i] = ((green[i] - (1f - a) * estG) / denom)
                .coerceIn(0f, 1f)
            blue[i] = ((blue[i] - (1f - a) * estB) / denom)
                .coerceIn(0f, 1f)
        }
        return Triple(red, green, blue)
    }

    /** Packs decontaminated foreground RGB into GL bytes (rows flipped). */
    fun foregroundToGlBytes(
        foreground: Triple<FloatArray, FloatArray, FloatArray>,
        width: Int,
        height: Int
    ): ByteArray {
        val out = ByteArray(width * height * 4)
        val (r, g, b) = foreground
        for (y in 0 until height) {
            val srcRow = (height - 1 - y) * width
            val dstRow = y * width * 4
            for (x in 0 until width) {
                val src = srcRow + x
                val dst = dstRow + x * 4
                out[dst] = (r.getOrElse(src) { 0f }.coerceIn(0f, 1f) * 255f)
                    .toInt().toByte()
                out[dst + 1] = (g.getOrElse(src) { 0f }.coerceIn(0f, 1f) *
                    255f).toInt().toByte()
                out[dst + 2] = (b.getOrElse(src) { 0f }.coerceIn(0f, 1f) *
                    255f).toInt().toByte()
                out[dst + 3] = 255.toByte()
            }
        }
        return out
    }

    // ------------------------------------------------------------------
    // Depth, focus plane, CoC, aperture (phases 3-4)
    // ------------------------------------------------------------------

    fun percentile(values: FloatArray, fraction: Float): Float {
        val finite = values.filter { it.isFinite() }.sorted()
        if (finite.isEmpty()) return 0f
        val index = (fraction.coerceIn(0f, 1f) * (finite.size - 1)).roundToInt()
        return finite[index]
    }

    /** Robust 2..98 percentile normalisation of relative disparity. */
    fun normaliseDepth(depth: FloatArray): FloatArray {
        val lo = percentile(depth, 0.02f)
        val hi = percentile(depth, 0.98f)
        val span = max(hi - lo, 1e-6f)
        return FloatArray(depth.size) {
            if (depth[it].isFinite()) {
                ((depth[it] - lo) / span).coerceIn(0f, 1f)
            } else 0f
        }
    }

    data class DepthAlignment(val scale: Float, val offset: Float)

    /**
     * Affine alignment of [current] disparity to [reference] using
     * robust percentiles, preventing per-frame scale/offset pumping.
     */
    fun alignDepth(
        current: FloatArray,
        reference: FloatArray?
    ): Pair<FloatArray, DepthAlignment> {
        val normalised = normaliseDepth(current)
        if (reference == null || reference.size != current.size) {
            return normalised to DepthAlignment(1f, 0f)
        }
        val curLo = percentile(normalised, 0.10f)
        val curHi = percentile(normalised, 0.90f)
        val refLo = percentile(reference, 0.10f)
        val refHi = percentile(reference, 0.90f)
        val scale = ((refHi - refLo) / max(curHi - curLo, 1e-6f))
            .coerceIn(0.72f, 1.38f)
        val offset = (refLo - scale * curLo).coerceIn(-0.22f, 0.22f)
        val aligned = FloatArray(normalised.size) {
            (normalised[it] * scale + offset).coerceIn(0f, 1f)
        }
        // Temporal blend in disparity space; scene cuts are handled by
        // the caller resetting the reference.
        val blended = FloatArray(aligned.size) {
            aligned[it] * 0.72f + reference[it].coerceIn(0f, 1f) * 0.28f
        }
        return blended to DepthAlignment(scale, offset)
    }

    /** Robust focus disparity: median depth inside the subject matte. */
    fun focusDisparity(depth: FloatArray, mask: FloatArray): Float {
        val inside = ArrayList<Float>()
        for (i in 0 until min(depth.size, mask.size)) {
            if (mask[i] >= 0.55f && depth[i].isFinite()) inside += depth[i]
        }
        if (inside.isEmpty()) return percentile(depth, 0.65f)
        inside.sort()
        return inside[inside.size / 2]
    }

    /** Simulated aperture f/1.4..f/16 to maximum CoC radius in output pixels. */
    fun apertureToMaxCocPx(aperture: Float): Float {
        val f = aperture.coerceIn(1.4f, 16f)
        // Radius scales ~1/f; f/1.4 is the strong portrait look,
        // f/16 is nearly sharp everywhere.
        return (42f * 1.4f / f).coerceIn(2.5f, 42f)
    }

    fun apertureToIntensity(aperture: Float): Float {
        val f = aperture.coerceIn(1.4f, 16f)
        val t = (ln(16f / f) / ln(16f / 1.4f)).coerceIn(0f, 1f)
        return t
    }

    fun intensityToAperture(intensity: Float): Float {
        val t = intensity.coerceIn(0f, 1f)
        return (16f * exp(-t * ln(16f / 1.4f))).coerceIn(1.4f, 16f)
    }

    /**
     * Per-pixel circle of confusion, normalised 0..1. Disparity
     * difference from the focus plane drives blur, so floor and
     * objects at subject distance stay nearly sharp. Subject pixels
     * are pinned near zero; foreground (higher disparity than focus)
     * is flagged separately by [foregroundLayer].
     */
    fun circleOfConfusion(
        depth: FloatArray,
        mask: FloatArray,
        focus: Float,
        aperture: Float
    ): FloatArray {
        val maxCoc = apertureToMaxCocPx(aperture)
        val scale = (maxCoc / 42f).coerceIn(0f, 1f)
        return FloatArray(depth.size) { i ->
            val subject = mask.getOrElse(i) { 0f }.coerceIn(0f, 1f)
            val disparityDelta = abs(depth[i] - focus)
            val coc = (disparityDelta * 2.6f * scale).coerceIn(0f, 1f)
            coc * (1f - subject * 0.96f)
        }
    }

    /** 1 where a non-subject pixel is nearer than the focus plane. */
    fun foregroundLayer(
        depth: FloatArray,
        mask: FloatArray,
        focus: Float
    ): FloatArray = FloatArray(depth.size) { i ->
        val subject = mask.getOrElse(i) { 0f }.coerceIn(0f, 1f)
        val nearer = ((depth[i] - focus - 0.045f) * 7f).coerceIn(0f, 1f)
        nearer * (1f - subject)
    }

    /** Critically-damped rack-focus step toward a new focus plane. */
    class RackFocus(initial: Float = 0.65f) {
        var value: Float = initial
            private set
        private var velocity = 0f

        fun update(target: Float, dtSeconds: Float = 1f / 30f): Float {
            val dt = dtSeconds.coerceIn(0.001f, 0.1f)
            val omega = 7.5f
            val acceleration = omega * omega * (target - value) -
                2f * omega * velocity
            velocity += acceleration * dt
            value = (value + velocity * dt).coerceIn(0f, 1f)
            return value
        }

        fun reset(value: Float) {
            this.value = value.coerceIn(0f, 1f)
            velocity = 0f
        }
    }

    /**
     * Synthetic depth fallback when the depth model is unavailable:
     * distance-from-subject falloff. It is labelled as fallback in
     * logs/UI state and never presented as measured depth.
     */
    fun fallbackDepthFromMask(
        mask: FloatArray,
        width: Int,
        height: Int
    ): FloatArray {
        val blurred = boxBlur(boxBlur(mask, width, height, 6), width, height, 6)
        return FloatArray(mask.size) {
            (0.28f + 0.55f * blurred[it].coerceIn(0f, 1f)).coerceIn(0f, 1f)
        }
    }

    // ------------------------------------------------------------------
    // Acceptance metrics (phase 0)
    // ------------------------------------------------------------------

    fun maskIoU(
        predicted: FloatArray,
        groundTruth: FloatArray,
        threshold: Float = 0.5f
    ): Float {
        var intersection = 0L
        var union = 0L
        for (i in 0 until min(predicted.size, groundTruth.size)) {
            val p = predicted[i] >= threshold
            val g = groundTruth[i] >= threshold
            if (p && g) intersection++
            if (p || g) union++
        }
        return if (union == 0L) 1f else intersection.toFloat() / union
    }

    /**
     * Boundary F-score with a tolerance band, plus mean boundary
     * distance in pixels (chamfer approximation on the mask grid).
     */
    fun boundaryMetrics(
        predicted: FloatArray,
        groundTruth: FloatArray,
        width: Int,
        height: Int,
        tolerancePx: Int = 2
    ): Pair<Float, Float> {
        fun boundary(mask: FloatArray): BooleanArray {
            val out = BooleanArray(width * height)
            for (y in 0 until height) for (x in 0 until width) {
                val i = y * width + x
                if (mask[i] < 0.5f) continue
                val edge = x == 0 || y == 0 || x == width - 1 || y == height - 1 ||
                    mask[i - 1] < 0.5f || mask[i + 1] < 0.5f ||
                    mask[i - width] < 0.5f || mask[i + width] < 0.5f
                out[i] = edge
            }
            return out
        }
        val pred = boundary(predicted)
        val truth = boundary(groundTruth)
        fun distanceTo(target: BooleanArray): IntArray {
            val dist = IntArray(width * height) { Int.MAX_VALUE / 4 }
            val queue = ArrayDeque<Int>()
            for (i in dist.indices) if (target[i]) {
                dist[i] = 0; queue.addLast(i)
            }
            while (queue.isNotEmpty()) {
                val p = queue.removeFirst()
                val x = p % width; val y = p / width
                val neighbours = intArrayOf(
                    if (x > 0) p - 1 else -1,
                    if (x + 1 < width) p + 1 else -1,
                    if (y > 0) p - width else -1,
                    if (y + 1 < height) p + width else -1
                )
                for (q in neighbours) {
                    if (q >= 0 && dist[q] > dist[p] + 1) {
                        dist[q] = dist[p] + 1
                        queue.addLast(q)
                    }
                }
            }
            return dist
        }
        val distToTruth = distanceTo(truth)
        val distToPred = distanceTo(pred)
        var predCount = 0; var truthCount = 0
        var predHit = 0; var truthHit = 0
        var distanceSum = 0.0; var distanceCount = 0
        for (i in pred.indices) {
            if (pred[i]) {
                predCount++
                if (distToTruth[i] <= tolerancePx) predHit++
                distanceSum += distToTruth[i]; distanceCount++
            }
            if (truth[i]) {
                truthCount++
                if (distToPred[i] <= tolerancePx) truthHit++
            }
        }
        if (predCount == 0 && truthCount == 0) return 1f to 0f
        if (predCount == 0 || truthCount == 0) return 0f to Float.MAX_VALUE
        val precision = predHit.toFloat() / predCount
        val recall = truthHit.toFloat() / truthCount
        val f1 = if (precision + recall > 0f) {
            2f * precision * recall / (precision + recall)
        } else 0f
        return f1 to (distanceSum / max(1, distanceCount)).toFloat()
    }

    /**
     * Motion-compensated flicker: mean absolute matte change after
     * warping the previous matte into current coordinates. Lower is
     * better; uncompensated frame differencing would punish real
     * subject motion.
     */
    fun compensatedFlicker(
        previousMask: FloatArray,
        currentMask: FloatArray,
        previousLuma: FloatArray,
        currentLuma: FloatArray,
        width: Int,
        height: Int
    ): Float {
        val flow = estimateFlow(currentLuma, previousLuma, width, height)
        if (flow.sceneCut) return Float.NaN
        val warped = warpPlane(previousMask, width, height, flow, 1f)
        val confidence = flowConfidencePlane(flow, width, height)
        var sum = 0.0; var weight = 0.0
        for (i in 0 until width * height) {
            val w = 0.2f + 0.8f * confidence[i]
            sum += abs(warped[i] - currentMask[i]) * w
            weight += w
        }
        return if (weight > 0) (sum / weight).toFloat() else Float.NaN
    }

    data class StageTimings(
        val preprocessMs: Float = 0f,
        val matteMs: Float = 0f,
        val depthMs: Float = 0f,
        val temporalMs: Float = 0f,
        val composeMs: Float = 0f
    ) {
        val totalMs: Float get() =
            preprocessMs + matteMs + depthMs + temporalMs + composeMs
    }
}
