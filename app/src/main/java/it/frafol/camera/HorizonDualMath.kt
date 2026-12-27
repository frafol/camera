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
 *   in aspect-corrected space (see [HorizonMath.shaderAspectForRotation]:
 *   the aspect must be inverted when the texture quad is rotated 90/270
 *   degrees, or a 30-degree roll only corrects about 7 degrees in portrait
 *   and the horizon visibly rotates with the phone, 1.8.0 field report),
 *   pre-cropped by the *fixed*
 *   [HorizonMath.fixedCropScale] for the maximum correction angle, so the
 *   rotated frame still covers the whole output rectangle (no black corners)
 *   at any roll up to the clamp. The crop never follows the current roll:
 *   a per-frame crop made the zoom pump in and out while rotating (1.8.0
 *   field report), so only the counter-rotation moves, never the scale.
 * - Orientation is locked to portrait for the whole mode (like Stars):
 *   roll is measured against the locked portrait bucket, never re-based to
 *   the nearest 90-degree bucket. Re-basing snapped the correction from
 *   +30 to -30 when the phone crossed into landscape and rotated the whole
 *   camera view (1.8.0 field report).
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
     * Not used by Horizon Lock anymore (see [rollForLockedOrientation]): it is
     * kept for the level indicator semantics and its tests.
     */
    fun rollRelativeToBucket(rollDeg: Float): Float {
        val normalized = normalizeDeg(rollDeg)
        val bucket = (normalized / 90f).roundToInt() * 90f
        return normalized - bucket
    }

    /** Device rotation Horizon Lock locks to: portrait, like the recording. */
    const val LOCKED_BUCKET_DEG = 0f

    /**
     * Roll against the orientation locked at mode entry (portrait), in
     * (-180, 180]. Rotating the phone into landscape reads as ~90 and the
     * correction simply saturates at the clamp: no bucket flip, no snap of
     * the whole frame, and returning to portrait resumes from the same base.
     */
    fun rollForLockedOrientation(
        rollDeg: Float,
        lockedBucketDeg: Float = LOCKED_BUCKET_DEG
    ): Float = normalizeDeg(rollDeg - lockedBucketDeg)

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
     * Aspect value the vertex shader must use for its aspect correction.
     *
     * The shader rotates the *texture* coordinates (aTex), whose axes are
     * the screen axes only when the quad rotation is 0/180 degrees. At
     * 90/270 degrees (the normal rear-camera portrait case) aTex.x runs
     * along the screen's vertical axis, so the aspect correction
     * (d.x *= aspect) must use the reciprocal aspect. Passing the plain
     * width/height aspect there compresses the correction: simulating the
     * shader transform for a 1080x2336 frame, a -30 degree roll rotated
     * the content by only -7 degrees instead of -30, so the horizon
     * rotated with the phone (1.8.0 field report, badge at -30 degrees
     * with the wardrobe still tilted). With the reciprocal the simulated
     * content rotation equals the roll exactly at every quad rotation.
     */
    fun shaderAspectForRotation(aspect: Float, rotationDeg: Int): Float {
        if (!aspect.isFinite() || aspect <= 0f) return 1f
        val rot = ((rotationDeg % 360) + 360) % 360
        return if (rot == 90 || rot == 270) 1f / aspect else aspect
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
     * The one crop scale Horizon Lock uses for a whole session: computed once
     * from the output aspect and the *maximum* correction angle, then locked.
     * It covers every roll up to [maxRollDeg] (the correction is clamped
     * there), so the scale is constant across angles and only the
     * counter-rotation moves. A smaller maximum angle in Settings therefore
     * also means a permanently wider frame.
     */
    fun fixedCropScale(width: Int, height: Int, maxRollDeg: Float): Float =
        cropScale(width, height, maxRollDeg.coerceIn(0f, MAX_ROLL_DEG))

    /** Aspect-only form of [fixedCropScale] (the scale is size-invariant). */
    fun fixedCropScaleForAspect(aspect: Float, maxRollDeg: Float): Float {
        if (!aspect.isFinite() || aspect <= 0f) return 1f
        val rad = maxRollDeg.coerceIn(0f, MAX_ROLL_DEG).toDouble() * PI / 180.0
        val c = cos(rad)
        val s = sin(rad)
        val a = aspect.toDouble()
        return max(c + s / a, a * s + c).toFloat().coerceAtLeast(1f)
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

/**
 * How Dual recording reaches a rear lens without ever breaking the
 * concurrent front+rear sessions.
 *
 * Field report (1.8.0): Dual worked, then lens switching made the phone
 * reject front+rear simultaneous streaming ("Camera not available").
 * Reopening the rear device on a sensor the HAL did not list as concurrent
 * (or reopening it at all while the front camera streams) is what breaks
 * concurrency on real HALs, so Dual never does it:
 *
 * - At start, [startCandidates] only ever opens rear IDs from the HAL
 *   concurrent set, best first: a concurrent logical camera with the
 *   widest zoom range (native lens switching through its zoom ratio,
 *   below 1 for the ultra-wide), then concurrent physical sensors from
 *   the widest lens up. The caller tries each candidate in turn, so one
 *   refused combination falls back to the next guaranteed one instead of
 *   failing the whole mode.
 * - In session, [route] never changes the rear device. Lens switching is
 *   the zoom ratio alone: native on a logical camera, artificial
 *   (centre-crop zoom relative to the open sensor's own factor) on a
 *   physical sensor. Starting on the widest guaranteed sensor makes
 *   every lens reachable artificially by cropping; the only unreachable
 *   case is zooming wider than the open sensor when no concurrent
 *   logical/ultra-wide route exists, reported honestly via
 *   [Route.Artificial.reachable] instead of reopening anything.
 */
object DualLensRouting {

    /** A logical rear camera candidate with its advertised zoom-ratio range. */
    data class LogicalOption(
        val id: String,
        val minZoom: Float,
        val maxZoom: Float,
        /** Listed in a front+rear concurrent set by the HAL. */
        val concurrent: Boolean
    ) {
        /**
         * True when this logical camera's zoom range really reaches
         * [displayZoom] (same tolerances as the native-switching check in
         * Photo/Video: a minimum of 1.0 does not reach a 0.5x ultra-wide).
         */
        fun reaches(displayZoom: Float): Boolean =
            minZoom.isFinite() && maxZoom.isFinite() && minZoom > 0f && maxZoom >= minZoom &&
                minZoom <= displayZoom * 1.10f && maxZoom >= displayZoom * 0.90f

        fun ratioFor(displayZoom: Float): Float =
            displayZoom.coerceIn(minZoom.coerceAtLeast(0.1f), maxZoom.coerceAtLeast(minZoom))
    }

    sealed interface Route {
        val cameraId: String
        /** Zoom ratio to apply on [cameraId] (below 1 = ultra-wide on a logical camera). */
        val zoomRatio: Float
        /** True when [cameraId] is in the HAL concurrent set (or already open). */
        val guaranteed: Boolean
        /** False when the open sensor cannot really show the requested zoom. */
        val reachable: Boolean get() = true

        /** A physical rear sensor; ratio is relative to its own factor. */
        data class Physical(
            override val cameraId: String,
            override val zoomRatio: Float,
            override val guaranteed: Boolean,
            override val reachable: Boolean = true
        ) : Route

        /** Drive the lens through a logical camera's zoom ratio. */
        data class Logical(
            override val cameraId: String,
            override val zoomRatio: Float,
            override val guaranteed: Boolean,
            override val reachable: Boolean = true
        ) : Route

        /**
         * Artificial switch on the already-open rear device: no reopen, the
         * zoom ratio alone moves between lenses (crop zoom on a physical
         * sensor). [reachable] is false only when zooming wider than the
         * open sensor, which no crop can fake.
         */
        data class Artificial(
            override val cameraId: String,
            override val zoomRatio: Float,
            override val reachable: Boolean = true
        ) : Route {
            override val guaranteed: Boolean = true
        }
    }

    /** Lens owning [displayZoom]: switch at the sensor's own 1x boundary. */
    fun targetLens(lenses: List<CameraLens>, displayZoom: Float): CameraLens? {
        if (lenses.isEmpty()) return null
        val sorted = lenses.sortedBy { it.zoomFactor }
        return sorted.lastOrNull { displayZoom >= it.zoomFactor } ?: sorted.first()
    }

    /**
     * Ordered rear candidates for starting Dual, guaranteed concurrent IDs
     * only. Concurrent logical cameras first (widest zoom range first, so
     * lens switching stays native), then concurrent physical sensors from
     * the widest lens up (artificial crop zoom reaches every longer lens),
     * then any other concurrent rear ID. The caller tries them in order:
     * a HAL that refuses one combination gets the next, not a dead mode.
     */
    fun startCandidates(
        displayZoom: Float,
        lenses: List<CameraLens>,
        concurrentRearIds: Set<String>,
        logicalOptions: List<LogicalOption>
    ): List<Route> {
        val zoom = displayZoom.coerceAtLeast(0.1f)
        val out = mutableListOf<Route>()
        logicalOptions
            .filter { it.concurrent && it.id in concurrentRearIds }
            .sortedWith(compareBy<LogicalOption> { it.minZoom }.thenByDescending { it.maxZoom })
            .forEach {
                out += Route.Logical(it.id, it.ratioFor(zoom), true, it.reaches(zoom))
            }
        lenses
            .filter { it.id in concurrentRearIds }
            .sortedBy { it.zoomFactor }
            .forEach {
                out += Route.Physical(
                    it.id,
                    (zoom / it.zoomFactor).coerceAtLeast(0.1f),
                    true,
                    zoom >= it.zoomFactor * 0.90f
                )
            }
        concurrentRearIds
            .filter { id -> out.none { it.cameraId == id } }
            .forEach { out += Route.Physical(it, zoom, true) }
        return out.distinctBy { it.cameraId }
    }

    /**
     * In-session route for [displayZoom]: never changes the rear device,
     * so the concurrent sessions stay stable. On a logical camera the zoom
     * ratio switches lenses natively; on a physical sensor it is the
     * artificial crop-zoom switch relative to that sensor's factor.
     * With no rear device open yet this is the first start candidate.
     */
    fun route(
        displayZoom: Float,
        lenses: List<CameraLens>,
        currentRearId: String?,
        concurrentRearIds: Set<String>,
        logicalOptions: List<LogicalOption>
    ): Route? {
        val zoom = displayZoom.coerceAtLeast(0.1f)
        if (currentRearId != null) {
            logicalOptions.firstOrNull { it.id == currentRearId }?.let {
                return Route.Logical(it.id, it.ratioFor(zoom), true, it.reaches(zoom))
            }
            val currentLens = lenses.firstOrNull { it.id == currentRearId }
            val factor = currentLens?.zoomFactor?.takeIf { it > 0f } ?: 1f
            return Route.Artificial(
                cameraId = currentRearId,
                zoomRatio = (zoom / factor).coerceAtLeast(0.1f),
                reachable = zoom >= factor * 0.90f
            )
        }
        return startCandidates(zoom, lenses, concurrentRearIds, logicalOptions)
            .firstOrNull()
    }

    /**
     * Last guaranteed route when a start candidate was refused: a
     * concurrent logical camera reaching the zoom. Never an unlisted ID.
     */
    fun fallbackAfterPhysicalFailure(
        displayZoom: Float,
        logicalOptions: List<LogicalOption>
    ): Route.Logical? {
        val zoom = displayZoom.coerceAtLeast(0.1f)
        val option = logicalOptions.firstOrNull { it.concurrent && it.reaches(zoom) }
            ?: return null
        return Route.Logical(option.id, option.ratioFor(zoom), guaranteed = true)
    }
}
