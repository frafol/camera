package it.frafol.camera

/**
 * Pure video tuning decisions shared by the CameraX and Camera2 recording paths.
 *
 * Light-change lag at 4K is usually the auto-exposure trading frame rate for exposure time:
 * with a broad AE range such as [15, 30] the HAL may lengthen each exposure towards 1/15 s
 * when the scene darkens, so the recorded cadence collapses even though 30 FPS was selected.
 * Pinning the tightest advertised range that still reaches the target keeps the cadence and
 * lets ISO (gain) absorb the light change instead. The remaining noise in very low light is
 * then sensor/HAL physics, not an app setting.
 */
object VideoTuning {

    /**
     * Tightest advertised AE target FPS range reaching [target]: exact fixed range first,
     * then the range whose lower bound is closest to (but not below) the target, then the
     * containing range with the highest lower bound. Returns null when nothing reaches it.
     */
    fun chooseAeFpsRange(ranges: List<IntRange>, target: Int): IntRange? =
        ranges.firstOrNull { it.first == target && it.last == target }
            ?: ranges.filter { it.first >= target && it.last >= target }
                .minWithOrNull(compareBy<IntRange> { it.first - target }.thenBy { it.last - it.first })
            ?: ranges.filter { target in it }.maxByOrNull { it.first }

    /**
     * AE range to pin for [target], or null to omit the AE key entirely.
     * Never pin a range whose upper bound is below the target: on HALs that
     * advertise AE ranges only up to 30 while exposing a real 60 FPS
     * recorder format/profile, pinning [30,30] (or [15,30]) caps the very
     * session the format evidence says can run at 60. Omitting the key lets
     * the session frame-rate range / feature group own the cadence.
     */
    fun aeRangeForTarget(ranges: List<IntRange>, target: Int): IntRange? =
        chooseAeFpsRange(ranges, target)?.takeIf { it.last >= target }

    /** Measured cadence from a frame count over a sensor-timestamp window. */
    fun actualFps(frameCount: Int, windowNs: Long): Float =
        if (frameCount < 2 || windowNs <= 0L) 0f
        else (frameCount - 1) * 1_000_000_000f / windowNs.toFloat()

    /** Measured cadence from a finished file's frame count and duration. */
    fun fileFps(frameCount: Long, durationMs: Long): Float =
        if (frameCount < 2L || durationMs <= 0L) 0f
        else frameCount * 1000f / durationMs.toFloat()

    /**
     * True when a measured cadence is a real 60 FPS session (59.94 nominal,
     * small drops allowed), as opposed to a 30 FPS session wearing a 60 FPS
     * label. The threshold sits between the two nominal rates.
     */
    fun isSustained60(measuredFps: Float): Boolean = measuredFps >= 50f

    /** Default ("Auto") recording bitrate: explicit, so 4K is never starved by a recorder default. */
    fun defaultBitrateBps(height: Int, fps: Int): Int = when {
        height >= 2160 -> if (fps >= 60) 70_000_000 else 45_000_000
        height >= 1080 -> if (fps >= 60) 24_000_000 else 16_000_000
        else -> if (fps >= 60) 14_000_000 else 9_000_000
    }
}
