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
        val consecutiveActiveResults: Int = 0,
        // Results since the HAL last reported a non-null active ID.
        // Intermittent nulls must neither reset a stable run nor let a
        // stale ID confirm a later step.
        val activeIdStaleResults: Int = 0,
        // Last non-null active IDs, oldest first. Some HALs flap between
        // the two sensors while fusing at the switch point; a majority
        // window confirms activation without accepting one stray result.
        val recentActiveIds: List<String> = emptyList()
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

    /**
     * One result can flap during a switch; require a short stable run or
     * a majority of the recent non-null results ending on the target.
     * A stale (null-omitted) active ID never confirms a step.
     */
    fun activationConfirmed(observation: Observation?, expectedId: String): Boolean {
        if (observation == null || observation.activeId != expectedId ||
            observation.activeIdStaleResults > 0
        ) return false
        if (observation.consecutiveActiveResults >= 3) return true
        val recent = observation.recentActiveIds.takeLast(5)
        return recent.size >= 3 && recent.count { it == expectedId } >= 3
    }

    /**
     * Repeated fresh sightings of the target at distinct calibration
     * steps. A HAL that reports the active ID only intermittently (or
     * flaps it during fusion) may never produce a stable run at one
     * step, yet sighting the target again at the next stepped request,
     * after a proven inactive bracket lower bound, is repeated
     * active-ID proof. One sighting alone is never proof.
     */
    fun repeatedActivationProof(
        sightingZooms: List<Float>,
        requestedZoom: Float
    ): Boolean {
        if (requestedZoom <= 0f) return false
        val distinct = sightingZooms.filter {
            it >= requestedZoom * 0.99f &&
                it <= requestedZoom * 1.15f * 1.001f
        }.distinct()
        return distinct.size >= 2
    }

    /** Stable absence of the target, for a confirmation re-cross. */
    fun inactiveConfirmed(observation: Observation?, expectedId: String): Boolean {
        if (observation == null || observation.activeId == null ||
            observation.activeId == expectedId ||
            observation.activeIdStaleResults > 0
        ) return false
        val recent = observation.recentActiveIds.takeLast(5)
        return observation.consecutiveActiveResults >= 3 &&
            (recent.size < 3 || recent.none { it == expectedId })
    }

    /**
     * Threshold proven by a controlled chip-calibration bracket: the
     * target was stably inactive at [previousInactiveZoom], then stably
     * active at [activationZoom] inside the +15% search cap. This is
     * stronger evidence than a passive transition sample, whose
     * low-light / close-focus / missing-metadata filters exist to reject
     * unattributed switches during normal zooming. Applying those
     * filters here discarded a sensor the user could see switch at
     * ~10x and sent the chip back to its 9.7x estimate, every tap.
     * The returned activation zoom is an upper bound on the switch:
     * tapping the latched chip is guaranteed to activate the sensor,
     * and the fine re-cross narrows it when the HAL lets it deactivate.
     * Optical sanity and the search cap still apply, so a macro/fusion
     * activation far from the lens factor is never latched.
     */
    fun controlledThreshold(
        requestedZoom: Float,
        opticalFactor: Float,
        previousInactiveZoom: Float,
        activationZoom: Float,
        inactiveConfirmed: Boolean,
        activationConfirmed: Boolean
    ): Float? {
        if (requestedZoom <= 0f || opticalFactor <= 0f || activationZoom <= 0f) {
            return null
        }
        if (!activationConfirmed) return null
        if (activationZoom < requestedZoom * 0.99f ||
            activationZoom > requestedZoom * 1.15f * 1.001f
        ) return null
        if (abs(activationZoom - opticalFactor) / opticalFactor > 0.35f) {
            return null
        }
        val bracketProven = inactiveConfirmed &&
            previousInactiveZoom > 0f && previousInactiveZoom < activationZoom
        val activeAtEstimate = activationZoom <= requestedZoom * 1.001f
        return if (bracketProven || activeAtEstimate) activationZoom else null
    }

    /**
     * Next reset zoom when the target is still active below the bracket.
     * Downward hysteresis can be far wider than the first reset; after
     * two shallow drops, go decisively below it (bounded by the previous
     * lens) instead of giving up and unlatching the chip. Returns null
     * when no lower reset exists above the previous lens.
     */
    fun nextCalibrationResetZoom(
        currentReset: Float,
        requestedZoom: Float,
        previousLensFactor: Float,
        dropAttempt: Int
    ): Float? {
        if (currentReset <= 0f || requestedZoom <= 0f) return null
        val floor = max(previousLensFactor * 1.08f, requestedZoom * 0.55f)
        // Previous lens too close below: no reset can clear hysteresis
        // without landing on it, so the coarse bracket latches instead.
        if (floor >= requestedZoom * 0.99f) return null
        if (currentReset <= floor * 1.001f) return null
        val next = when {
            dropAttempt <= 0 -> currentReset * 0.98f
            dropAttempt == 1 -> currentReset * 0.94f
            else -> max(floor, min(currentReset * 0.86f, requestedZoom * 0.78f))
        }
        return next.coerceAtLeast(floor).takeIf { it < currentReset * 0.999f }
    }

    /**
     * A filtered passive sample is not proof that calibration cannot
     * work: bracket width, transient AE/focus and missing metadata can all
     * clear on a controlled re-cross. Passive filters stay as they are;
     * a proven controlled bracket latches via [controlledThreshold].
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

/**
 * Display-zoom ceiling derived from hardware capability, never a fixed
 * number. The most zoomed sensor's factor is only its optical start:
 * beyond it, zoom continues proportionally by the digital allowance the
 * HAL advertises (logical range upper bound, or the per-lens zoom-ratio
 * range of the other sensors applied to the most zoomed one). A phone
 * whose telephoto physical ID reports a 1x..1x range therefore does not
 * collapse the slider/pinch ceiling to the telephoto factor (~10x)
 * after switching to it, and a phone with a smaller HAL range does not
 * inherit another phone's ceiling.
 */
object ZoomRangePolicy {
    /**
     * @param lenses (optical factor, HAL max zoom ratio for that lens
     * ID, whether that ID is the logical camera itself). A logical ID
     * reports the absolute logical range; a physical ID reports its own
     * digital allowance.
     * @param logicalMaxZoom logical camera CONTROL_ZOOM_RATIO_RANGE upper
     * @param liveMaxZoom live session max when it is an absolute display
     * zoom (logical route), else 0
     */
    fun displayMaxZoom(
        lenses: List<Triple<Float, Float, Boolean>>,
        logicalMaxZoom: Float,
        liveMaxZoom: Float = 0f
    ): Float {
        val valid = lenses.filter { it.first > 0f && it.first.isFinite() }
        val mostFactor = valid.maxOfOrNull { it.first } ?: 1f
        val logical = logicalMaxZoom.takeIf { it > 0f && it.isFinite() } ?: 0f
        val live = liveMaxZoom.takeIf { it > 0f && it.isFinite() } ?: 0f
        // Proportional digital allowance beyond the most zoomed sensor:
        // its own HAL range, the other physical sensors' digital ranges,
        // or the logical range expressed relative to the most zoomed
        // sensor. The logical camera's own absolute range is not a
        // per-sensor allowance (it is already the logical candidate).
        var allowance = 1f
        for ((factor, halMax, isLogicalId) in valid) {
            if (halMax <= 1f || !halMax.isFinite() || isLogicalId) continue
            allowance = maxOf(allowance, halMax)
        }
        if (logical > mostFactor && mostFactor > 0f) {
            allowance = maxOf(allowance, logical / mostFactor)
        }
        val proportional = mostFactor * allowance
        return maxOf(proportional, logical, live, mostFactor)
            .coerceAtMost(1000f)
    }

    /** Software (GL/post) crop needed beyond the HAL ratio, capped. */
    fun softwareCropBeyondHal(
        wantedRatio: Float,
        halRatio: Float,
        maxSoftwareCrop: Float
    ): Float {
        if (wantedRatio <= 0f || halRatio <= 0f) return 1f
        return (wantedRatio / halRatio).coerceIn(
            1f, maxSoftwareCrop.coerceAtLeast(1f)
        )
    }
}
