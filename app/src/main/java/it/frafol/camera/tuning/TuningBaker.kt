package it.frafol.camera.tuning

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.util.Log
import kotlin.math.abs
import kotlin.math.sqrt

/** Bakes image tuning into a saved photo. Neutral values never reach here (no cost). */
object TuningBaker {
    private const val TAG = "TuningBaker"

    fun bake(context: Context, uri: Uri, v: TuningValues, jpegQuality: Int): Boolean {
        if (!v.bakeActive) return false
        return try {
            val resolver = context.contentResolver
            val orientation = resolver.openInputStream(uri)?.use {
                androidx.exifinterface.media.ExifInterface(it).getAttributeInt(
                    androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION,
                    androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL
                )
            } ?: androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL
            val src = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: return false
            val rot = when (orientation) {
                androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            val upright = if (rot != 0f) {
                val mx = Matrix().apply { postRotate(rot) }
                Bitmap.createBitmap(src, 0, 0, src.width, src.height, mx, true).also { if (it !== src) src.recycle() }
            } else src
            val out = if (upright.isMutable) upright else upright.copy(Bitmap.Config.ARGB_8888, true).also { upright.recycle() }
            applyInPlace(out, v)
            resolver.openOutputStream(uri, "wt")?.use { os ->
                out.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(70, 100), os)
            } ?: return false
            out.recycle(); true
        } catch (t: Throwable) { Log.w(TAG, "bake failed", t); false }
    }

    fun applyInPlace(bmp: Bitmap, v: TuningValues) {
        val w = bmp.width; val h = bmp.height
        // Detail pass first on a blurred copy: NR blends toward blur, sharpness adds detail back.
        var blurred: Bitmap? = null
        if (v.detailActive) {
            val scale = (4f / v.sharpRadius).coerceIn(1.5f, 8f)
            val sw = (w / scale).toInt().coerceAtLeast(2); val sh = (h / scale).toInt().coerceAtLeast(2)
            blurred = Bitmap.createScaledBitmap(bmp, sw, sh, true)
                .let { Bitmap.createScaledBitmap(it, w, h, true) }
        }
        val lut = TuningMath.toneLut(v)
        val row = IntArray(w); val brow = IntArray(w)
        val rnd = java.util.Random(11)
        val grainA = (v.grain * 26f).toInt()
        val cx = w / 2f; val cy = h / 2f
        val maxD = sqrt((cx * cx + cy * cy).toDouble()).toFloat().coerceAtLeast(1f)
        for (y in 0 until h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            blurred?.getPixels(brow, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val p = row[x]
                var r = (p shr 16) and 0xFF; var g = (p shr 8) and 0xFF; var b = p and 0xFF
                if (blurred != null) {
                    val bp = brow[x]
                    val br = (bp shr 16) and 0xFF; val bg = (bp shr 8) and 0xFF; val bb = bp and 0xFF
                    val luma = (r * 299 + g * 587 + b * 114) / 1000
                    val bluma = (br * 299 + bg * 587 + bb * 114) / 1000
                    // Luma NR: pull luminance toward blur; chroma NR: pull colour toward blur colour.
                    val dl = ((bluma - luma) * v.lumaNr).toInt()
                    r += dl + ((br - r) * v.chromaNr).toInt()
                    g += dl + ((bg - g) * v.chromaNr).toInt()
                    b += dl + ((bb - b) * v.chromaNr).toInt()
                    if (abs(v.sharpness) > TuningValues.EPS) {
                        val s = v.sharpness
                        r += ((r - br) * s).toInt(); g += ((g - bg) * s).toInt(); b += ((b - bb) * s).toInt()
                    }
                }
                val c = TuningMath.applyColor(v, r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
                r = lut[c[0]]; g = lut[c[1]]; b = lut[c[2]]
                if (v.vignette > TuningValues.EPS) {
                    val d = sqrt(((x - cx) * (x - cx) + (y - cy) * (y - cy)).toDouble()).toFloat() / maxD
                    val f = 1f - v.vignette * 0.85f * ((d - 0.45f).coerceAtLeast(0f) / 0.55f).let { it * it }
                    r = (r * f).toInt(); g = (g * f).toInt(); b = (b * f).toInt()
                }
                if (grainA > 0) {
                    val n = rnd.nextInt(2 * grainA + 1) - grainA
                    r += n; g += n; b += n
                }
                row[x] = (p and 0xFF000000.toInt()) or
                    (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
            }
            bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
        blurred?.recycle()
    }
}
