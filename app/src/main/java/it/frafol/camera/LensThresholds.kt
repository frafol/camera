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

    /** Chip calibration steps: small increments, at most +15% total. */
    val CALIBRATION_STEP_FACTORS = listOf(1.025f, 1.05f, 1.075f, 1.10f, 1.125f, 1.15f)

    fun calibrationSteps(requestedZoom: Float): List<Float> =
        if (requestedZoom <= 0f) emptyList()
        else CALIBRATION_STEP_FACTORS.map { requestedZoom * it }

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
