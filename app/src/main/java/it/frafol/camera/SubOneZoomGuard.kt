package it.frafol.camera

import android.content.SharedPreferences
import it.frafol.camera.AppLog as Log
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Some camera HALs expose a logical camera whose zoom range starts below 1.0x (ultra-wide, e.g. 0.6x) but do NOT
 * crop the ultra-wide frame between that minimum and 1.0x: the viewfinder stays frozen on the full ultra-wide frame
 * while the zoom label moves, then jumps to the main lens at 1.0x.
 *
 * The behaviour cannot be read from the camera metadata (the HAL echoes the requested zoom ratio), so it is learned
 * from the viewfinder itself: while the user zooms inside the sub-1.0x range, a few tiny luma thumbnails taken at
 * different zoom ratios are compared. Two hypotheses are tested for each pair:
 *   - the HAL crops  -> the narrower frame is a centre crop of the wider one;
 *   - the HAL ignores -> both frames are the same picture.
 * Only a clear winner counts as a vote, so on a normal phone nothing ever changes.
 *
 * When the HAL is found to ignore the zoom, the zoom ratio is pinned to the lens minimum and the crop is requested
 * through SCALER_CROP_REGION instead ([compensating]). The same sampling then verifies that the crop really is
 * honoured; if it is not, compensation is switched off for good ([State.COMP_FAILED]) and the phone behaves as before.
 * The verdict is stored in SharedPreferences, so the learning happens once per phone.
 */
class SubOneZoomGuard(private val prefs: SharedPreferences?, private val key: String) {

    enum class State { UNKNOWN, HAL_OK, HAL_IGNORES, COMP_OK, COMP_FAILED }

    @Volatile var state: State = load()
        private set

    /** True while the sub-1.0x zoom must be produced with SCALER_CROP_REGION instead of CONTROL_ZOOM_RATIO. */
    val compensating: Boolean get() = state == State.HAL_IGNORES || state == State.COMP_OK

    /** No more sampling needed. */
    val finished: Boolean get() = state == State.HAL_OK || state == State.COMP_OK || state == State.COMP_FAILED

    private class Sample(val ratio: Float, val z: FloatArray)

    private val samples = ArrayList<Sample>()
    private var sampleW = 0
    private var sampleH = 0
    private var ignoreVotes = 0
    private var cropVotes = 0

    private fun load(): State = try {
        State.valueOf(prefs?.getString(key, null) ?: State.UNKNOWN.name)
    } catch (_: Exception) { State.UNKNOWN }

    private fun setState(next: State) {
        Log.i(TAG, "sub-1x zoom [$key]: $state -> $next")
        state = next
        samples.clear()
        ignoreVotes = 0
        cropVotes = 0
        try {
            if (next == State.UNKNOWN) prefs?.edit()?.remove(key)?.apply()
            else prefs?.edit()?.putString(key, next.name)?.apply()
        } catch (_: Exception) {}
    }

    /**
     * Adds a luma thumbnail ([w] x [h], values 0..255) taken once the viewfinder had settled at the requested zoom
     * [ratio] (the zoom the user asked for, in HAL units).
     */
    fun addSample(ratio: Float, w: Int, h: Int, luma: IntArray) {
        if (finished || w < 8 || h < 8 || luma.size != w * h) return
        if (w != sampleW || h != sampleH) {
            samples.clear()
            sampleW = w
            sampleH = h
        }
        val z = zScore(luma) ?: return // flat / dark scene: nothing to compare
        val cur = Sample(ratio, z)
        for (old in samples) {
            val (a, b) = if (old.ratio <= cur.ratio) old to cur else cur to old
            if (b.ratio / a.ratio < MIN_RATIO_GAP) continue
            when (compare(a, b)) {
                Verdict.IGNORE -> ignoreVotes++
                Verdict.CROP -> cropVotes++
                Verdict.UNSURE -> Unit
            }
        }
        samples.add(cur)
        if (samples.size > MAX_SAMPLES) samples.removeAt(0)
        decide()
    }

    private fun decide() {
        when (state) {
            State.UNKNOWN -> when {
                cropVotes >= VOTES_NEEDED && ignoreVotes == 0 -> setState(State.HAL_OK)
                ignoreVotes >= VOTES_NEEDED && cropVotes == 0 -> setState(State.HAL_IGNORES)
                ignoreVotes + cropVotes >= 8 -> { ignoreVotes = 0; cropVotes = 0 } // contradictory: start over
                else -> Unit
            }
            State.HAL_IGNORES -> when {
                cropVotes >= VOTES_NEEDED && ignoreVotes == 0 -> setState(State.COMP_OK)
                ignoreVotes >= VOTES_NEEDED && cropVotes == 0 -> setState(State.COMP_FAILED)
                ignoreVotes + cropVotes >= 8 -> { ignoreVotes = 0; cropVotes = 0 }
                else -> Unit
            }
            else -> Unit
        }
    }

    private enum class Verdict { IGNORE, CROP, UNSURE }

    /** [a] was taken at the wider (lower) zoom, [b] at the narrower one. */
    private fun compare(a: Sample, b: Sample): Verdict {
        val f = a.ratio / b.ratio // fraction of [a] that [b] shows if the zoom is real
        val w = sampleW
        val h = sampleH
        val crop = FloatArray(w * h)
        val cx = (w - 1) / 2f
        val cy = (h - 1) / 2f
        for (y in 0 until h) {
            val sy = cy + (y - cy) * f
            for (x in 0 until w) {
                val sx = cx + (x - cx) * f
                crop[y * w + x] = bilinear(a.z, w, h, sx, sy)
            }
        }
        var eStatic = 0f
        var eCrop = 0f
        // Re-normalise the cropped reference so brightness/contrast changes do not matter
        normalise(crop)
        for (i in 0 until w * h) {
            eStatic += abs(b.z[i] - a.z[i])
            eCrop += abs(b.z[i] - crop[i])
        }
        eStatic /= (w * h)
        eCrop /= (w * h)
        return when {
            eStatic < eCrop * DECISIVE && eStatic < MAX_ERR -> Verdict.IGNORE
            eCrop < eStatic * DECISIVE && eCrop < MAX_ERR -> Verdict.CROP
            else -> Verdict.UNSURE
        }
    }

    private fun bilinear(src: FloatArray, w: Int, h: Int, x: Float, y: Float): Float {
        val xc = x.coerceIn(0f, (w - 1).toFloat())
        val yc = y.coerceIn(0f, (h - 1).toFloat())
        val x0 = xc.toInt().coerceAtMost(w - 2)
        val y0 = yc.toInt().coerceAtMost(h - 2)
        val fx = xc - x0
        val fy = yc - y0
        val i = y0 * w + x0
        val top = src[i] * (1 - fx) + src[i + 1] * fx
        val bot = src[i + w] * (1 - fx) + src[i + w + 1] * fx
        return top * (1 - fy) + bot * fy
    }

    private fun normalise(v: FloatArray) {
        var mean = 0f
        for (x in v) mean += x
        mean /= v.size
        var sq = 0f
        for (x in v) sq += (x - mean) * (x - mean)
        val std = sqrt(sq / v.size).coerceAtLeast(1e-3f)
        for (i in v.indices) v[i] = (v[i] - mean) / std
    }

    /** Zero-mean / unit-variance copy, or null when the picture has too little contrast to be compared. */
    private fun zScore(luma: IntArray): FloatArray? {
        var mean = 0f
        for (x in luma) mean += x
        mean /= luma.size
        var sq = 0f
        for (x in luma) sq += (x - mean) * (x - mean)
        val std = sqrt(sq / luma.size)
        if (std < MIN_STD) return null
        return FloatArray(luma.size) { (luma[it] - mean) / std }
    }

    companion object {
        private const val TAG = "SubOneZoomGuard"
        private const val MIN_RATIO_GAP = 1.12f
        private const val MAX_SAMPLES = 6
        private const val VOTES_NEEDED = 2
        private const val DECISIVE = 0.65f
        private const val MAX_ERR = 0.9f
        private const val MIN_STD = 8f
    }
}
