package it.frafol.camera

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Software noise reduction for stills: edge-aware, scene-adaptive and memory-bounded (works on horizontal bands).
 *
 *  - Noise level comes from the shot itself: ISO and exposure time read from EXIF ([sigmaFor]).
 *  - Colour noise (the ugly blotchy kind of phone sensors) is removed with a guided filter that uses the luma as
 *    guide, so colour never bleeds across real edges.
 *  - Luminance grain is removed with a small self-guided (edge-preserving) filter; wherever the pixel clearly
 *    differs from its smoothed value (= real texture / edge, far above the noise level) the original detail is
 *    kept, so skin and fabric do not turn into plastic.
 *
 * The maths is pure Kotlin (no Android classes) and only touches ARGB int arrays, so it can be unit-tested.
 */
object PhotoDenoise {

    /** 0 = off, otherwise the strength factor (same scale as [EnhanceStrength.factor]). Set from the settings. */
    @Volatile var level: Float = 0f

    /** Below this noise level the shot is left alone (no pointless re-encode of a clean low-ISO photo). */
    const val MIN_SIGMA = 0.0045f

    private fun smoothstep(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Luma noise standard deviation (0..1 scale) expected for this ISO / exposure time (phone ISP already did some NR). */
    fun sigmaFor(iso: Int, exposureSeconds: Double): Float {
        val isoTerm = smoothstep(100f, 3200f, iso.toFloat())
        val slow = smoothstep(1f / 30f, 1f / 4f, exposureSeconds.toFloat())
        return 0.0035f + 0.020f * max(isoTerm, 0.8f * slow)
    }

    /** Rows of overlap needed around a band so the filters see the same data as on the full image. */
    fun haloFor(w: Int, h: Int): Int = 2 * radiiFor(max(w, h)).first + 4

    /** (chroma radius, luma radius) in pixels for an image whose long side is [longSide]. */
    private fun radiiFor(longSide: Int): Pair<Int, Int> =
        Pair(max(4, longSide / 600), max(1, longSide / 2200))

    /**
     * Denoises one band in place. [px] holds [w] x [bh] ARGB pixels; the first [skipTop] and last [skipBottom]
     * rows are halo (read, never trusted at the borders). [longSide] is the long side of the WHOLE image, so
     * radii are the same for every band.
     */
    fun denoiseBand(px: IntArray, w: Int, bh: Int, sigma: Float, strength: Float, longSide: Int) {
        if (sigma < MIN_SIGMA || strength <= 0f) return
        val n = w * bh
        val (rC, rY) = radiiFor(longSide)
        val s = strength.coerceIn(0.2f, 1.6f)

        // --- RGB -> YCbCr (BT.601, 0..1)
        val y = FloatArray(n)
        val cb = FloatArray(n)
        val cr = FloatArray(n)
        for (i in 0 until n) {
            val c = px[i]
            val r = ((c shr 16) and 0xFF) / 255f
            val g = ((c shr 8) and 0xFF) / 255f
            val b = (c and 0xFF) / 255f
            val yy = 0.299f * r + 0.587f * g + 0.114f * b
            y[i] = yy
            cb[i] = 0.5f + (b - yy) * 0.564f
            cr[i] = 0.5f + (r - yy) * 0.713f
        }

        // --- chroma: guided filter, guide = luma
        val sigC = sigma * 2.4f * s
        val epsC = sigC * sigC
        val meanI = BokehRenderer.boxFilter(y, w, bh, rC)
        val yy2 = FloatArray(n)
        for (i in 0 until n) yy2[i] = y[i] * y[i]
        val corrI = BokehRenderer.boxFilter(yy2, w, bh, rC)
        val a = FloatArray(n)
        for (i in 0 until n) a[i] = (corrI[i] - meanI[i] * meanI[i]).coerceAtLeast(0f)
        // a currently holds varI; convert per channel below
        val varI = a
        val chromaOut = arrayOf(cb, cr)
        for (ch in chromaOut) {
            val p = ch
            val ip = FloatArray(n)
            for (i in 0 until n) ip[i] = y[i] * p[i]
            val meanP = BokehRenderer.boxFilter(p, w, bh, rC)
            val pp = FloatArray(n)
            for (i in 0 until n) pp[i] = p[i] * p[i]
            val corrPP = BokehRenderer.boxFilter(pp, w, bh, rC) // colour variance: iso-luminant colour edges
            val corrIp = BokehRenderer.boxFilter(ip, w, bh, rC)
            val ca = FloatArray(n)
            val cbb = FloatArray(n)
            for (i in 0 until n) {
                val cov = corrIp[i] - meanI[i] * meanP[i]
                val aa = cov / (varI[i] + epsC)
                ca[i] = aa
                cbb[i] = meanP[i] - aa * meanI[i]
            }
            val ma = BokehRenderer.boxFilter(ca, w, bh, rC)
            val mb = BokehRenderer.boxFilter(cbb, w, bh, rC)
            // Where the guide is flat the filter degenerates to a plain box blur of the colour: exactly what
            // colour noise needs. Near luma edges (var >> eps) it follows the edge.
            for (i in 0 until n) {
                val f = ma[i] * y[i] + mb[i]
                // near strong luma edges keep the original colour (the guided filter's own halo is avoided)
                val varP = (corrPP[i] - meanP[i] * meanP[i]).coerceAtLeast(0f)
                val edge = max(smoothstep(epsC * 2f, epsC * 10f, varI[i]), smoothstep(epsC * 0.6f, epsC * 3f, varP))
                val wC = 0.9f * (1f - edge)
                p[i] = p[i] + wC * (f - p[i])
            }
        }

        // --- luma: self-guided filter + detail keeping
        val sigY = sigma * 1.1f * s
        val epsY = sigY * sigY
        val mY = BokehRenderer.boxFilter(y, w, bh, rY)
        val cY = BokehRenderer.boxFilter(yy2, w, bh, rY)
        val la = FloatArray(n)
        val lb = FloatArray(n)
        for (i in 0 until n) {
            val v = (cY[i] - mY[i] * mY[i]).coerceAtLeast(0f)
            val aa = v / (v + epsY)
            la[i] = aa
            lb[i] = mY[i] * (1f - aa)
        }
        val mla = BokehRenderer.boxFilter(la, w, bh, rY)
        val mlb = BokehRenderer.boxFilter(lb, w, bh, rY)

        // --- write back
        for (i in 0 until n) {
            val yo = y[i]
            val smooth = mla[i] * yo + mlb[i]
            val diff = yo - smooth
            // real detail (clearly above the noise level) is kept; flat noisy areas are smoothed
            val detail = smoothstep(1.5f * sigY, 4.0f * sigY, kotlin.math.abs(diff))
            val keep = 0.30f + 0.70f * detail
            val yn = smooth + diff * keep
            val bC = cb[i]
            val rC2 = cr[i]
            val b = yn + (bC - 0.5f) / 0.564f
            val r = yn + (rC2 - 0.5f) / 0.713f
            val g = (yn - 0.299f * r - 0.114f * b) / 0.587f
            val ri = (r * 255f + 0.5f).toInt().coerceIn(0, 255)
            val gi = (g * 255f + 0.5f).toInt().coerceIn(0, 255)
            val bi = (b * 255f + 0.5f).toInt().coerceIn(0, 255)
            px[i] = (px[i] and 0xFF000000.toInt()) or (ri shl 16) or (gi shl 8) or bi
        }
    }

    /**
     * Whole-image denoise through [read]/[write] callbacks that move rows between the image and an int array,
     * so a 50 MP photo never needs a full second copy. Bands go top to bottom; the halo rows above a band are the
     * ORIGINAL rows (saved before the previous band overwrote them), so the result equals a one-shot filter.
     * read(buf, y0, rows) fills buf with rows [y0, y0+rows); write(buf, y0, rows) stores them back.
     */
    fun denoiseRows(
        w: Int, h: Int, sigma: Float, strength: Float,
        subjectMask: FloatArray? = null,
        subjectMaskWidth: Int = 0,
        subjectMaskHeight: Int = 0,
        read: (IntArray, Int, Int) -> Unit,
        write: (IntArray, Int, Int) -> Unit,
        progress: ((completed: Int, total: Int) -> Unit)? = null
    ) {
        if (sigma < MIN_SIGMA || strength <= 0f) return
        val longSide = max(w, h)
        val halo = haloFor(w, h)
        val core = max(160, halo * 2)
        val totalBands = (h + core - 1) / core
        var tail: IntArray? = null // original rows [b0 - halo, b0) of the next band
        var y0 = 0
        while (y0 < h) {
            val y1 = min(h, y0 + core)
            val top = max(0, y0 - halo)
            val bottom = min(h, y1 + halo)
            val rows = bottom - top
            val buf = IntArray(w * rows)
            read(buf, top, rows)
            val t = tail
            if (t != null) System.arraycopy(t, 0, buf, 0, w * (y0 - top))
            val tStart = max(y0, y1 - halo)
            tail = IntArray(w * (y1 - tStart)).also { System.arraycopy(buf, (tStart - top) * w, it, 0, it.size) }
            // Keep the unfiltered core so an AI subject mask can preserve a little more texture
            // on the main subject while the background receives the full denoise strength.
            val coreRows = y1 - y0
            val coreOffset = (y0 - top) * w
            val originalCore = if (subjectMask != null && subjectMaskWidth > 0 && subjectMaskHeight > 0) {
                IntArray(w * coreRows).also { System.arraycopy(buf, coreOffset, it, 0, it.size) }
            } else null
            denoiseBand(buf, w, rows, sigma, strength, longSide)
            if (originalCore != null) {
                for (ry in 0 until coreRows) {
                    val imageY = y0 + ry
                    val my = ((imageY.toLong() * subjectMaskHeight) / h).toInt().coerceIn(0, subjectMaskHeight - 1)
                    for (x in 0 until w) {
                        val mx = ((x.toLong() * subjectMaskWidth) / w).toInt().coerceIn(0, subjectMaskWidth - 1)
                        val protect = (subjectMask!![my * subjectMaskWidth + mx].coerceIn(0f, 1f) * 0.32f)
                        if (protect <= 0.001f) continue
                        val i = coreOffset + ry * w + x
                        val before = originalCore[ry * w + x]
                        val after = buf[i]
                        val r = ((((after shr 16) and 255) * (1f - protect) + ((before shr 16) and 255) * protect) + 0.5f).toInt()
                        val g = ((((after shr 8) and 255) * (1f - protect) + ((before shr 8) and 255) * protect) + 0.5f).toInt()
                        val b = (((after and 255) * (1f - protect) + (before and 255) * protect) + 0.5f).toInt()
                        buf[i] = (after and -0x1000000) or (r shl 16) or (g shl 8) or b
                    }
                }
            }
            val out = IntArray(w * coreRows)
            System.arraycopy(buf, coreOffset, out, 0, out.size)
            write(out, y0, coreRows)
            progress?.invoke((y0 / core) + 1, totalBands)
            y0 = y1
        }
    }
}
