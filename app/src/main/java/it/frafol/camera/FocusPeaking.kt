package it.frafol.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.camera.core.ImageProxy
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Macro helpers:
 *  - [analyze]: real focus peaking. A cell is "in focus" only if the NATIVE-resolution luma gradient inside it is
 *    strong, so a defocused frame shows (almost) nothing instead of highlighting random strong edges.
 *  - [sharpness]: Laplacian-energy score of a JPEG, used to pick the sharpest of a short burst.
 */
object FocusPeaking {

    private const val GRID_LONG = 240

    /** Returns an ARGB overlay in DISPLAY orientation (already rotated), or null on failure. */
    fun analyze(image: ImageProxy, colorArgb: Int): Bitmap? {
        return try {
            val plane = image.planes[0]
            val buf = plane.buffer
            val w = image.width
            val h = image.height
            val stride = plane.rowStride
            val cell = max(2, max(w, h) / GRID_LONG)
            val gw = w / cell
            val gh = h / cell
            if (gw < 8 || gh < 8) return null
            val grad = FloatArray(gw * gh)
            val limit = buf.limit()

            for (gy in 0 until gh) {
                for (gx in 0 until gw) {
                    var best = 0
                    val y0 = max(1, gy * cell)
                    val y1 = min(h - 2, gy * cell + cell - 1)
                    val x0 = max(1, gx * cell)
                    val x1 = min(w - 2, gx * cell + cell - 1)
                    var y = y0
                    while (y <= y1) {
                        val row = y * stride
                        if ((y + 1) * stride + x1 + 1 >= limit) break
                        var x = x0
                        while (x <= x1) {
                            val l = buf.get(row + x - 1).toInt() and 0xFF
                            val r = buf.get(row + x + 1).toInt() and 0xFF
                            val u = buf.get(row - stride + x).toInt() and 0xFF
                            val d = buf.get(row + stride + x).toInt() and 0xFF
                            val gmag = max(abs(r - l), abs(d - u))
                            if (gmag > best) best = gmag
                            x++
                        }
                        y++
                    }
                    grad[gy * gw + gx] = best.toFloat()
                }
            }

            // adaptive threshold: absolute floor (noise / blur) + relative to the sharpest content of the frame
            val sorted = grad.copyOf().also { it.sort() }
            val p98 = sorted[(sorted.size * 0.98f).toInt().coerceIn(0, sorted.size - 1)]
            val thr = max(34f, 0.40f * p98)

            val rot = image.imageInfo.rotationDegrees
            val ow = if (rot == 90 || rot == 270) gh else gw
            val oh = if (rot == 90 || rot == 270) gw else gh
            val out = IntArray(ow * oh)
            val solid = (0xE0 shl 24) or (colorArgb and 0xFFFFFF)
            for (gy in 0 until gh) {
                for (gx in 0 until gw) {
                    val g0 = grad[gy * gw + gx]
                    if (g0 < thr) continue
                    // drop isolated cells (noise): at least one neighbour must be sharp too
                    var neighbours = 0
                    for (dy in -1..1) for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nx = gx + dx; val ny = gy + dy
                        if (nx in 0 until gw && ny in 0 until gh && grad[ny * gw + nx] >= thr * 0.8f) neighbours++
                    }
                    if (neighbours < 1) continue
                    val (tx, ty) = when (rot) {
                        90 -> (gh - 1 - gy) to gx
                        180 -> (gw - 1 - gx) to (gh - 1 - gy)
                        270 -> gy to (gw - 1 - gx)
                        else -> gx to gy
                    }
                    out[ty * ow + tx] = solid
                }
            }
            Bitmap.createBitmap(out, ow, oh, Bitmap.Config.ARGB_8888)
        } catch (_: Throwable) {
            null
        }
    }

    /** Higher = sharper. Measured on the central 60% of the frame (where a macro subject is). */
    fun sharpness(jpeg: ByteArray): Float {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
            var sample = 1
            while (max(bounds.outWidth, bounds.outHeight) / sample > 1400) sample *= 2
            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return 0f
            val w = bmp.width
            val h = bmp.height
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            bmp.recycle()
            val luma = IntArray(w * h) { i ->
                val c = px[i]
                (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
            }
            val xs = (w * 0.2f).toInt().coerceAtLeast(1)
            val xe = (w * 0.8f).toInt().coerceAtMost(w - 2)
            val ys = (h * 0.2f).toInt().coerceAtLeast(1)
            val ye = (h * 0.8f).toInt().coerceAtMost(h - 2)
            var acc = 0.0
            var n = 0
            for (y in ys..ye) for (x in xs..xe) {
                val i = y * w + x
                val lap = 4 * luma[i] - luma[i - 1] - luma[i + 1] - luma[i - w] - luma[i + w]
                acc += lap.toDouble() * lap
                n++
            }
            if (n == 0) 0f else (acc / n).toFloat()
        } catch (_: Throwable) {
            0f
        }
    }
}
