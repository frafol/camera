package it.frafol.camera

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Pure capability and zoom-scale rules shared by the logical-camera and
 * physical-sensor routes.
 *
 * A detected optical factor (for example 2.8x) and the value that must be
 * sent to a logical HAL to cross that lens threshold (for example 3.0x) are
 * different scales on many phones. Keeping both values explicit prevents the
 * UI label from promising a sensor switch that the HAL performs later.
 */
object CameraCapabilityPolicy {
    data class ZoomAnchor(val halRatio: Float, val displayRatio: Float)

    data class VideoEvidence(
        val aeMaxFps: Int = 0,
        val highSpeedMaxFps: Int = 0,
        val camcorderProfileMaxFps: Int = 0,
        val recorderMinFrameDurationNs: Long? = null,
        val previewMinFrameDurationNs: Long? = null,
        val encoderSupportsFormat: Boolean = true
    )

    /**
     * Nominal logical-HAL threshold inferred only when it is close to the
     * detected optical factor. This is a fallback for logical cameras whose
     * physical IDs cannot be opened directly; direct physical routing does
     * not need the inference and remains the exact path.
     */
    fun inferredHalZoomFactor(displayFactor: Float, logicalMinZoom: Float): Float {
        if (!displayFactor.isFinite() || displayFactor <= 0f) return displayFactor
        if (displayFactor < 0.9f && logicalMinZoom.isFinite() && logicalMinZoom > 0f) {
            return logicalMinZoom
        }
        if (displayFactor <= 1.35f) return displayFactor
        // Only round up: a 2.8x sensor behind a nominal 3x HAL threshold
        // is the observed pattern. A 3.2x sensor is genuinely past 3x and
        // must not be pulled back to a threshold it has already crossed.
        val nominal = kotlin.math.ceil(displayFactor.toDouble()).toFloat()
        return if (nominal >= 2f && nominal > displayFactor &&
            (nominal - displayFactor) / displayFactor <= 0.08f
        ) {
            nominal
        } else {
            displayFactor
        }
    }

    fun normalizedAnchors(anchors: List<ZoomAnchor>): List<ZoomAnchor> =
        anchors
            .filter { it.halRatio.isFinite() && it.displayRatio.isFinite() && it.halRatio > 0f && it.displayRatio > 0f }
            .sortedBy { it.halRatio }
            .fold(mutableListOf()) { out, anchor ->
                val previous = out.lastOrNull()
                if (previous == null ||
                    (anchor.halRatio > previous.halRatio * 1.001f &&
                        anchor.displayRatio > previous.displayRatio * 1.001f)
                ) {
                    out += anchor
                }
                out
            }

    fun anchorsDiffer(anchors: List<ZoomAnchor>): Boolean =
        normalizedAnchors(anchors).any { abs(it.halRatio - it.displayRatio) / it.displayRatio > 0.015f }

    fun displayToHal(displayRatio: Float, anchors: List<ZoomAnchor>): Float =
        mapRatio(displayRatio, normalizedAnchors(anchors), displayToHal = true)

    fun halToDisplay(halRatio: Float, anchors: List<ZoomAnchor>): Float =
        mapRatio(halRatio, normalizedAnchors(anchors), displayToHal = false)

    private fun mapRatio(value: Float, anchors: List<ZoomAnchor>, displayToHal: Boolean): Float {
        if (!value.isFinite() || value <= 0f || anchors.size < 2) return value
        fun input(anchor: ZoomAnchor) = if (displayToHal) anchor.displayRatio else anchor.halRatio
        fun output(anchor: ZoomAnchor) = if (displayToHal) anchor.halRatio else anchor.displayRatio

        val segment = when {
            value <= input(anchors.first()) -> anchors[0] to anchors[1]
            value >= input(anchors.last()) -> anchors[anchors.lastIndex - 1] to anchors.last()
            else -> {
                val upperIndex = anchors.indexOfFirst { value <= input(it) }.coerceAtLeast(1)
                anchors[upperIndex - 1] to anchors[upperIndex]
            }
        }
        val in0 = ln(input(segment.first).toDouble())
        val in1 = ln(input(segment.second).toDouble())
        val out0 = ln(output(segment.first).toDouble())
        val out1 = ln(output(segment.second).toDouble())
        if (abs(in1 - in0) < 1e-9) return output(segment.first)
        val fraction = (ln(value.toDouble()) - in0) / (in1 - in0)
        return exp(out0 + fraction * (out1 - out0)).toFloat()
    }

    /**
     * AE ranges alone are not a complete video capability description. Some
     * HALs cap the advertised AE range at 30 while their recorder stream,
     * high-speed ranges or CamcorderProfile expose a real 60 FPS format.
     * Conversely, a stream duration is only accepted together with a preview
     * stream that can sustain the same cadence and an encoder for the format.
     */
    fun supportsVideoFps(evidence: VideoEvidence, targetFps: Int): Boolean {
        if (targetFps <= 0 || !evidence.encoderSupportsFormat) return false
        if (evidence.aeMaxFps >= targetFps ||
            evidence.highSpeedMaxFps >= targetFps ||
            evidence.camcorderProfileMaxFps >= targetFps
        ) return true

        val maxFrameDurationNs = 1_000_000_000L / targetFps + 500_000L
        val recorderCanSustain = evidence.recorderMinFrameDurationNs?.let { it in 1..maxFrameDurationNs } == true
        val previewCanSustain = evidence.previewMinFrameDurationNs?.let { it in 1..maxFrameDurationNs } == true
        return recorderCanSustain && previewCanSustain
    }
}
