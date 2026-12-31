package it.frafol.camera

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Pure capability and zoom-scale rules shared by the logical-camera and
 * physical-sensor routes.
 *
 * A detected optical factor (for example 2.8x) is derived from focal length
 * and sensor size; it is not evidence for a nominal HAL switch threshold
 * (for example 3.0x). Thresholds are never inferred here: the active
 * physical ID reported by the HAL is the evidence.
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
    /**
     * Ultra-wide chip factor aligned with the zoom the user can actually
     * reach. The optical factor derived from focal length/sensor size
     * (for example 0.7x) is an estimate; the logical camera's advertised
     * minimum zoom ratio (for example 0.6x) is the value the slider stops
     * at and the ratio the HAL accepts. When both describe the same lens
     * (plausibly close), the chip, its click target and the slider minimum
     * must all be the HAL minimum, not two different numbers. An explicit
     * zoom-calibration profile remaps HAL zoom to optical display values,
     * so there the optical factor stays the display factor. A HAL minimum
     * far from the optical estimate is not trusted as this lens.
     */
    fun alignedUltraWideFactor(
        opticalFactor: Float,
        halMinZoom: Float,
        calibrationActive: Boolean
    ): Float {
        if (calibrationActive) return opticalFactor
        if (!opticalFactor.isFinite() || opticalFactor <= 0f || opticalFactor >= 0.95f) {
            return opticalFactor
        }
        if (!halMinZoom.isFinite() || halMinZoom < 0.3f || halMinZoom > 0.95f) {
            return opticalFactor
        }
        val ratio = halMinZoom / opticalFactor
        return if (ratio in 0.65f..1.45f) halMinZoom else opticalFactor
    }

    fun supportsVideoFps(evidence: VideoEvidence, targetFps: Int): Boolean {
        if (targetFps <= 0 || !evidence.encoderSupportsFormat) return false
        val maxFrameDurationNs = 1_000_000_000L / targetFps + 500_000L
        // A known minimum frame duration for this exact size is a hard
        // cadence limit: an AE range (or profile) advertising 60 cannot
        // make a 33 ms stream run at 60 FPS.
        if ((evidence.recorderMinFrameDurationNs ?: 0L) > maxFrameDurationNs ||
            (evidence.previewMinFrameDurationNs ?: 0L) > maxFrameDurationNs
        ) return false
        if (evidence.aeMaxFps >= targetFps ||
            evidence.highSpeedMaxFps >= targetFps ||
            evidence.camcorderProfileMaxFps >= targetFps
        ) return true

        val recorderCanSustain = evidence.recorderMinFrameDurationNs?.let { it in 1..maxFrameDurationNs } == true
        val previewCanSustain = evidence.previewMinFrameDurationNs?.let { it in 1..maxFrameDurationNs } == true
        return recorderCanSustain && previewCanSustain
    }
}
