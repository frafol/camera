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

    /** Default ("Auto") recording bitrate: explicit, so 4K is never starved by a recorder default. */
    fun defaultBitrateBps(height: Int, fps: Int): Int = when {
        height >= 2160 -> if (fps >= 60) 70_000_000 else 45_000_000
        height >= 1080 -> if (fps >= 60) 24_000_000 else 16_000_000
        else -> if (fps >= 60) 14_000_000 else 9_000_000
    }
}
