package it.frafol.camera

import android.content.Context
import android.os.Build
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Measured logical-HAL lens-switch thresholds.
 *
 * The optical factor (focal/sensor) is only the initial estimate shown on a
 * chip. During normal use, when the HAL's active physical ID first changes,
 * the zoom ratio of that first capture result is the measured threshold for
 * that lens on this exact device/build/camera. Chips, slider and labels then
 * use the measured value, so tapping a chip requests exactly the ratio at
 * which the HAL was observed to switch. No UI zoom mapping and no nominal
 * threshold (3x/10x) is ever hardcoded or inferred.
 */
object LensThresholdPolicy {
    data class Sample(
        val fromId: String,
        val toId: String,
        val previousZoomRatio: Float,
        val zoomRatio: Float,
        val iso: Int,
        val exposureNs: Long,
        val focusDiopters: Float
    )

    enum class Discard { NONE, JUMP, LOW_LIGHT, CLOSE_FOCUS, IMPLAUSIBLE, UNKNOWN_CONDITIONS }

    /**
     * One fresh capture result on the logical route. Calibration must not
     * advance on wall-clock time alone: some HALs report the active ID and
     * returned zoom several results after a request, especially on a slow
     * telephoto. [sequence] is assigned by the UI layer in arrival order;
     * [consecutiveActiveResults] counts results for the same active ID.
     */
    data class Observation(
        val activeId: String?,
        val zoomRatio: Float,
        val iso: Int,
        val exposureNs: Long,
        val focusDiopters: Float,
        val sequence: Long = 0L,
        val consecutiveActiveResults: Int = 0
    )

    /** Zoom bracket must be tight: a chip jump proves nothing about the threshold. */
    const val MAX_BRACKET_RATIO = 1.12f
    const val MAX_ISO = 799
    const val MAX_EXPOSURE_NS = 33_333_333L
    /** Closer than ~50 cm the HAL may switch for focus/macro reasons. */
    const val MAX_FOCUS_DIOPTERS = 2.0f

    fun evaluate(sample: Sample, opticalFactor: Float): Pair<Float?, Discard> {
        if (sample.fromId == sample.toId || sample.zoomRatio <= 0f ||
            sample.previousZoomRatio <= 0f || opticalFactor <= 0f
        ) return null to Discard.IMPLAUSIBLE
        val bracket = max(sample.zoomRatio, sample.previousZoomRatio) /
            min(sample.zoomRatio, sample.previousZoomRatio)
        if (bracket > MAX_BRACKET_RATIO) return null to Discard.JUMP
        if (sample.iso <= 0 || sample.exposureNs <= 0L) {
            return null to Discard.UNKNOWN_CONDITIONS
        }
        if (sample.iso > MAX_ISO || sample.exposureNs > MAX_EXPOSURE_NS) {
            return null to Discard.LOW_LIGHT
        }
        if (sample.focusDiopters > MAX_FOCUS_DIOPTERS) {
            return null to Discard.CLOSE_FOCUS
        }
        // Sanity only: a measured threshold far from the optics is a
        // misattributed transition, not a calibration.
        if (abs(sample.zoomRatio - opticalFactor) / opticalFactor > 0.35f) {
            return null to Discard.IMPLAUSIBLE
        }
        return sample.zoomRatio to Discard.NONE
    }

    /** Coarse chip-calibration steps: at most +15% total. */
    val CALIBRATION_STEP_FACTORS = listOf(1.025f, 1.05f, 1.075f, 1.10f, 1.125f, 1.15f)

    fun calibrationSteps(requestedZoom: Float): List<Float> =
        if (requestedZoom <= 0f) emptyList()
        else CALIBRATION_STEP_FACTORS.map { requestedZoom * it }

    /**
     * Fine confirmation steps inside a coarse bracket. A coarse step can
     * overshoot the real switch by up to 2.5% (for example requesting
     * 10.19x when the HAL switched at 10.0x); saving that request would
     * make the chip itself overshoot. Re-crossing in 0.5% steps keeps the
     * saved first-active ratio within one fine step of the observed switch.
     */
    fun fineCalibrationSteps(lowerExclusive: Float, upperInclusive: Float): List<Float> {
        if (lowerExclusive <= 0f || upperInclusive <= lowerExclusive) return emptyList()
        val steps = mutableListOf<Float>()
        var candidate = lowerExclusive * 1.005f
        while (candidate < upperInclusive * 0.999f && steps.size < 40) {
            steps += candidate
            candidate *= 1.005f
        }
        steps += upperInclusive
        return steps
    }

    /**
     * Zoom to drop to before a confirmation re-cross. It must clear the
     * HAL's downward hysteresis (hence below both the last inactive coarse
     * step and the activation step), without dropping onto the previous
     * lens. The caller verifies from fresh capture results that the target
     * really became inactive; this value alone is never treated as proof.
     */
    fun calibrationResetZoom(
        requestedZoom: Float,
        previousInactiveZoom: Float,
        activationZoom: Float,
        previousLensFactor: Float
    ): Float {
        if (requestedZoom <= 0f || activationZoom <= 0f) return requestedZoom
        val belowBracket = min(
            previousInactiveZoom.takeIf { it > 0f }?.times(0.97f) ?: activationZoom / 1.06f,
            activationZoom / 1.06f
        )
        val floor = max(requestedZoom * 0.94f, previousLensFactor * 1.03f)
        return if (floor < belowBracket) belowBracket
        else min(floor, activationZoom * 0.99f)
    }

    /** A coarse activation is worth refining unless it is already tight. */
    fun needsFineConfirmation(previousInactiveZoom: Float, activationZoom: Float): Boolean =
        previousInactiveZoom > 0f && activationZoom / previousInactiveZoom > 1.0075f

    /**
     * Dwell for one calibration step. Advancing requires fresh capture
     * results and a returned zoom that has caught up with the request;
     * otherwise requests stack up while results lag and the transition
     * sample gets a wide bracket that the filters correctly discard.
     * The maximum bound keeps a HAL that quantizes its returned zoom (or
     * stops reporting it) from stalling calibration forever.
     */
    fun dwellSatisfied(
        startSequence: Long,
        observation: Observation?,
        elapsedMs: Long,
        requestedZoom: Float,
        minMs: Long = 350L,
        maxMs: Long = 1_000L,
        minFreshResults: Int = 5
    ): Boolean {
        if (elapsedMs >= maxMs) return true
        if (observation == null || elapsedMs < minMs) return false
        if (observation.sequence - startSequence < minFreshResults) return false
        if (requestedZoom <= 0f || observation.zoomRatio <= 0f) return elapsedMs >= minMs * 2
        return abs(observation.zoomRatio - requestedZoom) / requestedZoom <= 0.02f
    }

    /** One result can flap during a switch; require a short stable run. */
    fun activationConfirmed(observation: Observation?, expectedId: String): Boolean =
        observation?.activeId == expectedId && observation.consecutiveActiveResults >= 3

    /**
     * A filtered activation sample is not proof that calibration cannot
     * work: bracket width, transient AE/focus and missing metadata can all
     * clear on a controlled re-cross. The filters themselves are not
     * relaxed; only the measurement is retried once.
     */
    fun shouldRetryAfterDiscard(discard: Discard?): Boolean = when (discard) {
        Discard.JUMP, Discard.LOW_LIGHT, Discard.CLOSE_FOCUS,
        Discard.UNKNOWN_CONDITIONS -> true
        Discard.NONE, Discard.IMPLAUSIBLE, null -> false
    }

    /** Only upward transitions define a lens chip factor. */
    fun isUpward(previousZoomRatio: Float, zoomRatio: Float): Boolean =
        zoomRatio >= previousZoomRatio
}

/** Persisted per device/build/camera; a build update re-measures. */
class LensThresholdStore(context: Context) {
    private val prefs = context.getSharedPreferences("lens_thresholds_v1", Context.MODE_PRIVATE)

    private fun key(logicalCameraId: String?, physicalId: String): String =
        listOf(
            Build.MANUFACTURER, Build.MODEL, Build.DEVICE,
            Build.VERSION.INCREMENTAL ?: "", logicalCameraId ?: "", physicalId
        ).joinToString("|")

    fun load(logicalCameraId: String?, physicalIds: Collection<String>): Map<String, Float> =
        physicalIds.mapNotNull { id ->
            val value = prefs.getFloat(key(logicalCameraId, id), 0f)
            if (value > 0f) id to value else null
        }.toMap()

    fun save(logicalCameraId: String?, physicalId: String, threshold: Float) {
        prefs.edit().putFloat(key(logicalCameraId, physicalId), threshold).apply()
    }
}
