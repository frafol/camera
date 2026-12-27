package it.frafol.camera

import kotlin.math.abs

/**
 * Pure logic for the photo self-timer: no Android types, unit-testable.
 *
 * The timer is selectable Off / 3s / 5s / 10s and applies to Photo and
 * Portrait only; every other mode shoots (or records) immediately, whatever
 * the saved value is. Values coming from an old install or an imported
 * config are snapped to the nearest selectable option instead of being
 * honoured verbatim.
 */
object PhotoTimer {
    /** Selectable delays in seconds; 0 = off. */
    val OPTIONS: List<Int> = listOf(0, 3, 5, 10)

    fun isValid(seconds: Int): Boolean = seconds in OPTIONS

    /** Nearest selectable option; ties go to the shorter delay, negatives to off. */
    fun normalize(seconds: Int): Int {
        if (seconds <= 0) return 0
        return OPTIONS.minWithOrNull(
            compareBy<Int> { abs(it - seconds) }.thenBy { it }
        ) ?: 0
    }

    /** The timer only delays stills in Photo and Portrait. */
    fun appliesTo(mode: CaptureMode): Boolean =
        mode == CaptureMode.PHOTO || mode == CaptureMode.PORTRAIT

    /** Effective delay for [mode]: the normalized setting, or 0 when it does not apply. */
    fun effectiveSeconds(mode: CaptureMode, settingSeconds: Int): Int =
        if (appliesTo(mode)) normalize(settingSeconds) else 0

    /** Countdown values to display, e.g. 3 -> [3, 2, 1]; off -> empty. */
    fun countdownSequence(seconds: Int): List<Int> {
        val normalized = normalize(seconds)
        return if (normalized == 0) emptyList() else (normalized downTo 1).toList()
    }
}
