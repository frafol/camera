package it.frafol.camera

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin (no Android dependency) depth-of-field renderer.
 *
 * Input: working-resolution ARGB image, a subject mask (neural network output, 1 = subject)
 * and optionally a relative depth map (neural network output, 1 = near).
 *
 * What it does (similar to what a phone's portrait mode does):
 *  1. refines the soft network mask with a guided filter, so hair / finger edges follow the real image edges;
 *  2. builds a per-pixel circle of confusion (CoC): 0 on the subject, growing smoothly with the depth distance
 *     from the subject plane;
 *  3. gathers a real disc-shaped bokeh in LINEAR light with occlusion-aware weights, so the sharp subject never
 *     bleeds into the background (no halos) and bright highlights turn into round bokeh balls.
 */
object BokehRenderer {

    class Result(
        /** Fully blurred background (ARGB, opaque) at working resolution. */
        val blurred: IntArray,
        /** Refined subject alpha (1 = keep sharp) at working resolution. */
        val alpha: FloatArray
    )

    // ------------------------------------------------------------------ public API

    /**
     * @param rgb        working-resolution ARGB pixels
     * @param maskRaw    subject mask, same size as [rgb] (values 0..1, 1 = subject)
     * @param depth      optional relative depth, same size as [rgb] (values 0..1, 1 = near); may be null
     * @param maxRadius  maximum bokeh radius in working pixels
     * @param quality    1.0 = full quality, 0.5 = fast (live preview)
     */
    fun render(
        rgb: IntArray,
        w: Int,
        h: Int,
        maskRaw: FloatArray,
        depth: FloatArray?,
        maxRadius: Float,
        quality: Float = 1f,
        refineRadius: Int = max(2, (max(w, h) * 0.007f).roundToInt()),
        threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
    ): Result {
        val n = w * h
        val luma = FloatArray(n)
        for (i in 0 until n) {
            val c = rgb[i]
            luma[i] = (0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)) / 255f
        }

        // 1. mask refinement
        val alpha = refineMask(maskRaw, luma, w, h, refineRadius)

        // 2. circle of confusion
        val coc = buildCoc(alpha, depth, w, h, maxRadius)

        // 3. gather bokeh in linear light
        val blurred = gatherBokeh(rgb, coc, w, h, maxRadius, quality, threads)
        return Result(blurred, alpha)
    }

    // ------------------------------------------------------------------ mask refinement

    private fun refineMask(mask: FloatArray, guide: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        // Guided filter (He et al.), grey guide. Makes the soft network mask snap to real image edges.
        val eps = 4e-4f
        val meanI = boxFilter(guide, w, h, r)
        val meanP = boxFilter(mask, w, h, r)
        val n = w * h
        val ii = FloatArray(n)
        val ip = FloatArray(n)
        for (i in 0 until n) {
            ii[i] = guide[i] * guide[i]
            ip[i] = guide[i] * mask[i]
        }
        val corrI = boxFilter(ii, w, h, r)
        val corrIp = boxFilter(ip, w, h, r)
        val a = FloatArray(n)
        val b = FloatArray(n)
        for (i in 0 until n) {
            val varI = corrI[i] - meanI[i] * meanI[i]
            val covIp = corrIp[i] - meanI[i] * meanP[i]
            a[i] = covIp / (varI + eps)
            b[i] = meanP[i] - a[i] * meanI[i]
        }
        val meanA = boxFilter(a, w, h, r)
        val meanB = boxFilter(b, w, h, r)
        val out = FloatArray(n)
        for (i in 0 until n) {
            val q = (meanA[i] * guide[i] + meanB[i]).coerceIn(0f, 1f)
            // tighten the transition so the subject is crisp and the background fully blurred
            out[i] = smoothstep(0.30f, 0.70f, q)
        }
        return out
    }

    /** Mean filter with a (2r+1)^2 window, edge-clamped, O(N). */
    fun boxFilter(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        val win = (2 * r + 1).toFloat()
        // horizontal
        for (y in 0 until h) {
            val row = y * w
            var sum = 0f
            for (k in -r..r) sum += src[row + k.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[row + x] = sum / win
                val add = (x + r + 1).coerceAtMost(w - 1)
                val rem = (x - r).coerceAtLeast(0)
                sum += src[row + add] - src[row + rem]
            }
        }
        // vertical
        for (x in 0 until w) {
            var sum = 0f
            for (k in -r..r) sum += tmp[k.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                out[y * w + x] = sum / win
                val add = (y + r + 1).coerceAtMost(h - 1)
                val rem = (y - r).coerceAtLeast(0)
                sum += tmp[add * w + x] - tmp[rem * w + x]
            }
        }
        return out
    }

    // ------------------------------------------------------------------ circle of confusion

    private fun buildCoc(alpha: FloatArray, depth: FloatArray?, w: Int, h: Int, maxRadius: Float): FloatArray {
        val n = w * h
        val coc = FloatArray(n)

        if (depth != null) {
            // robust normalisation (2%..98% percentile) of the relative depth
            val lo: Float
            val hi: Float
            run {
                val step = max(1, n / 20000)
                val samples = FloatArray((n + step - 1) / step)
                var k = 0
                var i = 0
                while (i < n) { samples[k++] = depth[i]; i += step }
                samples.sort()
                lo = samples[(samples.size * 0.02f).toInt().coerceIn(0, samples.size - 1)]
                hi = samples[(samples.size * 0.98f).toInt().coerceIn(0, samples.size - 1)]
            }
            val range = max(1e-4f, hi - lo)

            // focus plane = median depth of the subject
            val hist = IntArray(256)
            var cnt = 0
            for (i in 0 until n) {
                if (alpha[i] > 0.6f) {
                    val d = ((depth[i] - lo) / range).coerceIn(0f, 1f)
                    hist[(d * 255f).toInt()]++
                    cnt++
                }
            }
            var focus = 0.7f
            if (cnt > 0) {
                var acc = 0
                for (b in 0 until 256) {
                    acc += hist[b]
                    if (acc >= cnt / 2) { focus = b / 255f; break }
                }
            }

            // Smooth the normalised depth a little: network depth maps are noisy.
            val dn = FloatArray(n)
            for (i in 0 until n) dn[i] = ((depth[i] - lo) / range).coerceIn(0f, 1f)
            val dSmooth = boxFilter(dn, w, h, max(2, (max(w, h) * 0.006f).roundToInt()))

            for (i in 0 until n) {
                val diff = abs(focus - dSmooth[i])
                // dead zone around the focus plane, then smooth growth. Background (behind) is blurred more
                // than the foreground (in front of the subject), like a real lens at portrait distances.
                val behind = dSmooth[i] < focus
                val t = ((diff - 0.04f) / (if (behind) 0.42f else 0.60f)).coerceIn(0f, 1f)
                val depthTerm = smoothstep(0f, 1f, t)
                // never less than 40% of max blur on anything that is not the subject
                val c = maxRadius * (0.40f + 0.60f * depthTerm)
                coc[i] = c * (1f - alpha[i])
            }
        } else {
            // No depth model available: uniform blur, softly ramped near the subject.
            val near = boxFilter(alpha, w, h, max(4, (maxRadius * 1.2f).roundToInt()))
            for (i in 0 until n) {
                val ramp = smoothstep(0f, 1f, (1f - near[i] * 1.6f).coerceIn(0f, 1f))
                coc[i] = maxRadius * (0.45f + 0.55f * ramp) * (1f - alpha[i])
            }
        }
        return coc
    }

    // ------------------------------------------------------------------ gather bokeh

    private val toLinear = FloatArray(256) { ((it / 255f).toDouble().pow(2.2)).toFloat() }

    private fun gatherBokeh(
        rgb: IntArray, coc: FloatArray, w: Int, h: Int,
        maxRadius: Float, quality: Float, threads: Int
    ): IntArray {
        val n = w * h
        val lr = FloatArray(n)
        val lg = FloatArray(n)
        val lb = FloatArray(n)
        for (i in 0 until n) {
            val c = rgb[i]
            lr[i] = toLinear[(c shr 16) and 0xFF]
            lg[i] = toLinear[(c shr 8) and 0xFF]
            lb[i] = toLinear[c and 0xFF]
        }

        val out = IntArray(n)
        val maxTaps = (96 * quality).roundToInt().coerceIn(20, 160)
        val minTaps = (20 * quality).roundToInt().coerceIn(10, 40)
        val golden = 2.39996323f

        // Unit-disc spiral (Vogel) tables, one per tap count (minTaps..maxTaps, step 8), scaled by CoC per pixel.
        // All tables are built BEFORE the worker threads start, so threads only read them.
        val tables = HashMap<Int, Array<FloatArray>>()
        fun table(nt: Int): Array<FloatArray> = synchronized(tables) {
            tables.getOrPut(nt) {
                val tx = FloatArray(nt)
                val ty = FloatArray(nt)
                val tr = FloatArray(nt)
                for (k in 0 until nt) {
                    val r = sqrt((k + 0.5f) / nt)
                    val a = k * golden
                    tx[k] = cos(a) * r
                    ty[k] = sin(a) * r
                    tr[k] = r
                }
                arrayOf(tx, ty, tr)
            }
        }
        for (nt in minTaps..maxTaps step 8) table(nt)
        table(maxTaps)

        val rowsPerThread = (h + threads - 1) / threads
        val workers = ArrayList<Thread>()
        for (t in 0 until threads) {
            val y0 = t * rowsPerThread
            val y1 = min(h, y0 + rowsPerThread)
            if (y0 >= y1) continue
            val th = Thread {
                for (y in y0 until y1) {
                    for (x in 0 until w) {
                        val idx = y * w + x
                        val c = coc[idx]
                        if (c < 0.6f) {
                            val col = rgb[idx]
                            out[idx] = col or (0xFF shl 24)
                            continue
                        }
                        var nt = (c * 2.4f).roundToInt().coerceIn(minTaps, maxTaps)
                        nt = minTaps + ((nt - minTaps) / 8) * 8
                        nt = nt.coerceIn(minTaps, maxTaps)
                        val tb = tables[nt] ?: tables[maxTaps]!!
                        val tx = tb[0]
                        val ty = tb[1]
                        val ntReal = tx.size
                        // per-pixel rotation (interleaved gradient noise) hides the sampling pattern
                        val ign = (52.9829189f * ((0.06711056f * x + 0.00583715f * y) % 1f)) % 1f
                        val rot = ign * (2f * PI.toFloat())
                        val cs = cos(rot)
                        val sn = sin(rot)

                        var accR = 0f
                        var accG = 0f
                        var accB = 0f
                        var accW = 0f
                        for (k in 0 until ntReal) {
                            val ux = tx[k]
                            val uy = ty[k]
                            val ox = (ux * cs - uy * sn) * c
                            val oy = (ux * sn + uy * cs) * c
                            val sx = (x + ox).roundToInt().coerceIn(0, w - 1)
                            val sy = (y + oy).roundToInt().coerceIn(0, h - 1)
                            val si = sy * w + sx
                            val dist = sqrt(ox * ox + oy * oy)
                            // Occlusion-aware weight: a sample only contributes if its own CoC reaches this pixel.
                            // In-focus subject pixels (CoC 0) therefore never bleed into the background.
                            val cs2 = coc[si]
                            val wgt0 = (cs2 - dist + 1.0f).coerceIn(0f, 1f)
                            if (wgt0 <= 0f) continue
                            val r = lr[si]
                            val g = lg[si]
                            val b = lb[si]
                            // highlights become brighter bokeh balls
                            val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b
                            val hi = max(0f, lum - 0.55f)
                            val boost = 1f + 12f * hi * hi
                            val wgt = wgt0 * boost
                            accR += r * wgt
                            accG += g * wgt
                            accB += b * wgt
                            accW += wgt
                        }
                        if (accW < 1e-4f) {
                            out[idx] = rgb[idx] or (0xFF shl 24)
                        } else {
                            val inv = 1f / accW
                            out[idx] = packLinear(accR * inv, accG * inv, accB * inv)
                        }
                    }
                }
            }
            workers.add(th)
            th.start()
        }
        for (th in workers) th.join()
        return out
    }

    private fun packLinear(r: Float, g: Float, b: Float): Int {
        val inv = (1.0 / 2.2).toFloat()
        val ri = (r.coerceIn(0f, 1f).pow(inv) * 255f + 0.5f).toInt()
        val gi = (g.coerceIn(0f, 1f).pow(inv) * 255f + 0.5f).toInt()
        val bi = (b.coerceIn(0f, 1f).pow(inv) * 255f + 0.5f).toInt()
        return (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
    }

    private fun smoothstep(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
