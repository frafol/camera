package it.frafol.camera

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Pure math for Horizon Lock and Dual recording: no Android types, unit-testable.
 *
 * Horizon Lock sign convention (used consistently by the sensor tracker, the GL
 * shader and the tests):
 * - roll > 0 means the phone is rolled clockwise as seen by the user looking at
 *   the screen (the top of the phone tilts to the right).
 * - In the captured frame the horizon then slopes up to the right, i.e. the
 *   scene content is rotated counter-clockwise by the roll angle.
 * - To level it, the GL pass rotates the *sampling* coordinates
 *   counter-clockwise by the roll angle (content appears rotated clockwise),
 *   in aspect-corrected space, and zooms in by [HorizonMath.cropScale] so the
 *   rotated frame still covers the whole output rectangle (no black corners).
 */
object HorizonMath {
    /** Hard limit of the correction, whatever the setting says. */
    const val MAX_ROLL_DEG = 30f

    fun clampRoll(rollDeg: Float, maxDeg: Float = MAX_ROLL_DEG): Float {
        if (!rollDeg.isFinite()) return 0f
        val limit = maxDeg.coerceIn(0f, MAX_ROLL_DEG)
        return rollDeg.coerceIn(-limit, limit)
    }

    /** Normalize an angle to (-180, 180]. */
    fun normalizeDeg(angleDeg: Float): Float {
        if (!angleDeg.isFinite()) return 0f
        var a = angleDeg % 360f
        if (a > 180f) a -= 360f
        if (a <= -180f) a += 360f
        return a
    }

    /**
     * Roll relative to the nearest 90-degree orientation bucket, in [-45, 45].
     * Holding the phone in landscape (roll ~90) therefore reads as ~0, matching
     * the upright frame the pipeline produces for that orientation.
     */
    fun rollRelativeToBucket(rollDeg: Float): Float {
        val normalized = normalizeDeg(rollDeg)
        val bucket = (normalized / 90f).roundToInt() * 90f
        return normalized - bucket
    }

    /**
     * Clockwise roll from the world-up vector expressed in device coordinates
     * (x right, y up the screen, z out of the screen). Upright: up = (0,1,0)
     * gives 0. Rolled clockwise by theta: up = (-sin theta, cos theta, 0),
     * so theta = atan2(-up.x, up.y).
     *
     * Returns null near the zenith/nadir (|up.z| close to 1, phone pointing
     * straight up or down), where the in-plane components vanish and any roll
     * value would be noise: callers hold the last good value there.
     */
    fun rollFromUpVector(upX: Float, upY: Float, upZ: Float): Float? {
        if (!upX.isFinite() || !upY.isFinite() || !upZ.isFinite()) return null
        if (abs(upZ) > 0.92f) return null
        if (abs(upX) < 1e-4f && abs(upY) < 1e-4f) return null
        return (atan2(-upX.toDouble(), upY.toDouble()) * 180.0 / PI).toFloat()
    }

    /**
     * World-up vector in device coordinates from a device->world unit
     * quaternion in (w, x, y, z) order, as produced by
     * SensorManager.getQuaternionFromVector and used by [StarsAstro].
     * This is the third row of the rotation matrix (R^T * (0,0,1)).
     */
    fun upVectorFromQuaternion(q: FloatArray): FloatArray {
        val w = q[0]; val x = q[1]; val y = q[2]; val z = q[3]
        return floatArrayOf(
            2f * (x * z - y * w),
            2f * (y * z + x * w),
            1f - 2f * (x * x + y * y)
        )
    }

    fun rollFromQuaternion(q: FloatArray): Float? {
        val up = upVectorFromQuaternion(q)
        return rollFromUpVector(up[0], up[1], up[2])
    }

    /**
     * Zoom-in factor (>= 1) so a frame rotated by [rollDeg] still covers a
     * [width] x [height] output rectangle: the rotated output corners must
     * stay inside the source rectangle.
     * s = max((W cos + H sin) / W, (W sin + H cos) / H)
     */
    fun cropScale(width: Int, height: Int, rollDeg: Float): Float {
        if (width <= 0 || height <= 0) return 1f
        val rad = abs(clampRoll(rollDeg)).toDouble() * PI / 180.0
        val c = cos(rad)
        val s = sin(rad)
        val w = width.toDouble()
        val h = height.toDouble()
        return max((w * c + h * s) / w, (w * s + h * c) / h).toFloat().coerceAtLeast(1f)
    }

    /**
     * Exponential smoothing step for the roll angle, wrap-aware, so a jump
     * across the +-180 seam takes the short way around. [alpha] in [0,1].
     */
    fun smoothRoll(currentDeg: Float, targetDeg: Float, alpha: Float): Float {
        val a = alpha.coerceIn(0f, 1f)
        val delta = normalizeDeg(targetDeg - currentDeg)
        return normalizeDeg(currentDeg + delta * a)
    }
}

/** Where the small PiP window sits in Dual recording. */
enum class DualPipCorner(private val labelKey: String) {
    TOP_LEFT("Top left"),
    TOP_RIGHT("Top right"),
    BOTTOM_LEFT("Bottom left"),
    BOTTOM_RIGHT("Bottom right");
    val label: String get() = tr(labelKey)
}

/** Width of the PiP window as a fraction of the output width. */
enum class DualPipSize(private val labelKey: String, val widthFraction: Float) {
    SMALL("Small", 0.24f),
    MEDIUM("Medium", 0.32f),
    LARGE("Large", 0.42f);
    val label: String get() = tr(labelKey)
}

/** Maximum roll Horizon Lock will correct. */
enum class HorizonMaxRoll(private val labelKey: String, val degrees: Float) {
    DEG_10("10°", 10f),
    DEG_20("20°", 20f),
    DEG_30("30°", 30f);
    val label: String get() = tr(labelKey)
}

/**
 * PiP layout in output pixels. The same normalized layout is used for the
 * preview surface and the recorder surface, so the recorded composite matches
 * the preview exactly (only the pixel size differs).
 */
object DualPipLayout {
    /** PiP aspect: width / height of the small window (portrait 9:16-ish). */
    const val PIP_ASPECT = 9f / 16f

    data class Rect(val left: Int, val top: Int, val width: Int, val height: Int) {
        val right: Int get() = left + width
        val bottom: Int get() = top + height
    }

    /**
     * PiP rectangle inside an [outputWidth] x [outputHeight] frame.
     * [marginFraction] is relative to the output width. The rectangle is
     * always fully inside the frame, even for extreme sizes.
     */
    fun pipRect(
        outputWidth: Int,
        outputHeight: Int,
        corner: DualPipCorner,
        size: DualPipSize,
        marginFraction: Float = 0.035f
    ): Rect {
        if (outputWidth <= 0 || outputHeight <= 0) return Rect(0, 0, 0, 0)
        val margin = (outputWidth * marginFraction).roundToInt().coerceAtLeast(0)
        var pipW = (outputWidth * size.widthFraction).roundToInt()
            .coerceIn(1, (outputWidth - 2 * margin).coerceAtLeast(1))
        var pipH = (pipW / PIP_ASPECT).roundToInt()
        val maxH = (outputHeight - 2 * margin).coerceAtLeast(1)
        if (pipH > maxH) {
            pipH = maxH
            pipW = (pipH * PIP_ASPECT).roundToInt().coerceAtLeast(1)
        }
        val left = when (corner) {
            DualPipCorner.TOP_LEFT, DualPipCorner.BOTTOM_LEFT -> margin
            DualPipCorner.TOP_RIGHT, DualPipCorner.BOTTOM_RIGHT -> outputWidth - margin - pipW
        }
        // GL viewports are bottom-origin; this rect is top-origin like the UI.
        val top = when (corner) {
            DualPipCorner.TOP_LEFT, DualPipCorner.TOP_RIGHT -> margin
            DualPipCorner.BOTTOM_LEFT, DualPipCorner.BOTTOM_RIGHT -> outputHeight - margin - pipH
        }
        return Rect(left.coerceAtLeast(0), top.coerceAtLeast(0), pipW, pipH)
    }

    /** Which camera is fullscreen: swapping flips main and PiP. */
    fun mainIsFrontAfterSwap(mainIsFront: Boolean): Boolean = !mainIsFront

    /**
     * Dual recording is capped at 1080p30: two concurrent sensors plus the GL
     * composite and one encoder is already a heavy load, and many HALs only
     * advertise concurrent streams up to 1080p. Returns the record size
     * (width to height, portrait) for a requested resolution height.
     */
    fun cappedRecordSize(requestedHeight: Int): Pair<Int, Int> =
        if (requestedHeight <= 720) 720 to 1280 else 1080 to 1920
}
