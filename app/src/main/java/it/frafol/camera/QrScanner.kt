package it.frafol.camera

import android.graphics.Bitmap
import android.net.Uri
import androidx.camera.core.ImageProxy
import com.google.zxing.BinaryBitmap
import com.google.zxing.ChecksumException
import com.google.zxing.DecodeHintType
import com.google.zxing.FormatException
import com.google.zxing.NotFoundException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.Locale
import kotlin.math.max

/**
 * QR code detection on preview frames (ZXing, pure Java: no Google Play services needed).
 * Frames come from the live preview view, so it works the same on the CameraX and the Camera2/OpenGL path.
 */
object QrScanner {
    /** [cx]/[cy] = centre of the code as a fraction (0..1) of the frame. */
    data class Hit(val text: String, val cx: Float, val cy: Float)

    private const val MAX_SIDE = 1280
    private val reader = QRCodeReader()
    private val hints = mapOf(
        DecodeHintType.TRY_HARDER to true,
        DecodeHintType.CHARACTER_SET to "UTF-8"
    )

    /** Call from a background thread. Returns null if no QR code is in the frame. */
    @Synchronized
    fun decode(src: Bitmap): Hit? {
        val longest = max(src.width, src.height)
        val bmp = if (longest > MAX_SIDE) {
            val f = MAX_SIDE.toFloat() / longest
            Bitmap.createScaledBitmap(src, (src.width * f).toInt().coerceAtLeast(1), (src.height * f).toInt().coerceAtLeast(1), true)
        } else src
        try {
            val w = bmp.width
            val h = bmp.height
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            return decodeLuminance(RGBLuminanceSource(w, h, px))
        } finally {
            if (bmp !== src) bmp.recycle()
        }
    }

    /** Decodes a low-resolution CameraX Y plane without taking a bitmap of the preview on the UI thread. */
    @Synchronized
    fun decode(image: ImageProxy): Hit? {
        val plane = image.planes.firstOrNull() ?: return null
        val width = image.width
        val height = image.height
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val source = plane.buffer.duplicate()
        val base = source.position()
        val y = ByteArray(width * height)
        for (row in 0 until height) {
            val rowStart = base + row * rowStride
            val dstStart = row * width
            if (pixelStride == 1) {
                source.position(rowStart)
                source.get(y, dstStart, width)
            } else {
                for (column in 0 until width) {
                    y[dstStart + column] = source.get(rowStart + column * pixelStride)
                }
            }
        }

        val rotation = ((image.imageInfo.rotationDegrees % 360) + 360) % 360
        val rotated = when (rotation) {
            90 -> rotateY90(y, width, height)
            180 -> rotateY180(y, width, height)
            270 -> rotateY270(y, width, height)
            else -> y
        }
        val outWidth = if (rotation == 90 || rotation == 270) height else width
        val outHeight = if (rotation == 90 || rotation == 270) width else height
        return decodeLuminance(PlanarYUVLuminanceSource(rotated, outWidth, outHeight, 0, 0, outWidth, outHeight, false))
    }

    private fun rotateY90(src: ByteArray, width: Int, height: Int): ByteArray {
        val out = ByteArray(src.size)
        for (y in 0 until height) for (x in 0 until width) out[x * height + (height - 1 - y)] = src[y * width + x]
        return out
    }

    private fun rotateY180(src: ByteArray, width: Int, height: Int): ByteArray {
        val out = ByteArray(src.size)
        for (y in 0 until height) for (x in 0 until width) out[(height - 1 - y) * width + (width - 1 - x)] = src[y * width + x]
        return out
    }

    private fun rotateY270(src: ByteArray, width: Int, height: Int): ByteArray {
        val out = ByteArray(src.size)
        for (y in 0 until height) for (x in 0 until width) out[(width - 1 - x) * height + y] = src[y * width + x]
        return out
    }

    private fun decodeLuminance(source: com.google.zxing.LuminanceSource): Hit? {
        val width = source.width
        val height = source.height
        val result = try {
            reader.decode(BinaryBitmap(HybridBinarizer(source)), hints)
        } catch (_: NotFoundException) {
            null
        } catch (_: ChecksumException) {
            null
        } catch (_: FormatException) {
            null
        } finally {
            reader.reset()
        }
        val text = result?.text?.trim().orEmpty()
        if (result == null || text.isEmpty()) return null
        val pts = result.resultPoints
        var cx = 0.5f
        var cy = 0.5f
        if (pts != null && pts.isNotEmpty()) {
            cx = (pts.map { it.x }.average().toFloat() / width).coerceIn(0.05f, 0.95f)
            cy = (pts.map { it.y }.average().toFloat() / height).coerceIn(0.05f, 0.95f)
        }
        return Hit(text, cx, cy)
    }

    /** A link that can be opened by another app, or null for plain text, Wi-Fi codes, contacts, etc. */
    fun toOpenableUri(text: String): Uri? {
        val t = text.trim()
        val lower = t.lowercase(Locale.ROOT)
        return when {
            lower.startsWith("http://") || lower.startsWith("https://") -> Uri.parse(t)
            lower.startsWith("www.") && !t.contains(' ') -> Uri.parse("https://$t")
            lower.startsWith("mailto:") || lower.startsWith("tel:") || lower.startsWith("sms:") ||
                lower.startsWith("smsto:") || lower.startsWith("geo:") -> Uri.parse(t)
            else -> null
        }
    }

    fun isWebLink(text: String): Boolean {
        val s = toOpenableUri(text)?.scheme?.lowercase(Locale.ROOT)
        return s == "http" || s == "https"
    }

    /** Short text for the button: the host for links, otherwise the start of the content. */
    fun label(text: String): String {
        val uri = toOpenableUri(text)
        val host = uri?.host?.removePrefix("www.")
        if (!host.isNullOrBlank()) return host
        val t = text.trim().replace('\n', ' ')
        return if (t.length > 26) t.take(25) + "…" else t
    }
}
