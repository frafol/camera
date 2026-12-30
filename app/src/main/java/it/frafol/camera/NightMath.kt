package it.frafol.camera

import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure decisions for the software/scene Night stack.
 *
 * The accumulator arrays stay at their old size (three ShortArray + one
 * ByteArray per pixel), but their bits are interpreted as unsigned values.
 * With a full-match weight of 8, 30 tuning frames need at most
 * 255 * 8 * 30 = 61,200 per channel and a weight sum of 240: both fit the
 * unsigned 16-bit / 8-bit ranges. Thirty-one frames is the hard ceiling (the weight byte fills first);
 * signed interpretation overflowed the weight at frame 16 and the channel
 * sums at frame 17.
 */
object NightMath {
    const val W_FULL = 8
    const val MAX_STACK_FRAMES = 31

    fun accumulatorFits(frames: Int): Boolean =
        frames in 1..MAX_STACK_FRAMES &&
            255 * W_FULL * frames <= 0xFFFF &&
            W_FULL * frames <= 0xFF

    fun packUnsignedShort(value: Int): Short = value.coerceIn(0, 0xFFFF).toShort()
    fun unpackUnsignedShort(value: Short): Int = value.toInt() and 0xFFFF
    fun packUnsignedByte(value: Int): Byte = value.coerceIn(0, 0xFF).toByte()
    fun unpackUnsignedByte(value: Byte): Int = value.toInt() and 0xFF

    data class ExposurePlan(
        val manual: Boolean,
        val exposureNs: Long,
        val iso: Int,
        val evBoost: Float,
        val frames: Int,
        val includeProbe: Boolean,
        val gyroRateRadPerSec: Float,
        val aeExposureNs: Long,
        val aeIso: Int,
        val reason: String
    ) {
        val changesCapture: Boolean get() = manual || evBoost >= 0.15f
        val exposureSeconds: Double get() = exposureNs / 1_000_000_000.0
    }

    /**
     * Longest per-frame exposure the measured hand motion can tolerate.
     * The constant is an angular blur budget, not a fixed shutter speed:
     * still hands may use about half a second, a walking shake is capped
     * near 1/60 s. OIS and tile alignment absorb the residual translation;
     * they cannot undo intra-frame blur, so this cap stays conservative.
     */
    fun gyroExposureCapNs(gyroRateRadPerSec: Float): Long {
        val rate = gyroRateRadPerSec.takeIf { it.isFinite() && it > 0f } ?: 0.025f
        val seconds = (0.004f / max(rate, 0.008f)).coerceIn(1f / 60f, 0.5f)
        return (seconds * 1_000_000_000f).toLong()
    }

    /**
     * Builds the Night capture plan from the AE probe frame.
     *
     * Software Night uses a real manual sensor exposure when the HAL exposes
     * one: exposure time is traded against ISO (same scene brightness, less
     * gain noise), with a small extra EV lift only when the probe median is
     * genuinely dark. Scene-mode Night keeps the HAL scene pipeline and gets
     * the equivalent EV compensation instead, because forcing AE off would
     * discard the scene mode the user is relying on. The same EV fallback is
     * used on software Night without MANUAL_SENSOR.
     */
    fun exposurePlan(
        sceneMode: Boolean,
        manualSupported: Boolean,
        aeExposureNs: Long,
        aeIso: Int,
        medianLuma: Float,
        gyroRateRadPerSec: Float,
        requestedFrames: Int,
        explicitFrames: Boolean,
        isoMin: Int,
        isoMax: Int,
        exposureMinNs: Long,
        exposureMaxNs: Long,
        evMax: Float
    ): ExposurePlan {
        val framesWanted = requestedFrames.coerceIn(1, MAX_STACK_FRAMES)
        val fallback = ExposurePlan(
            manual = false,
            exposureNs = aeExposureNs.coerceAtLeast(0L),
            iso = aeIso.coerceAtLeast(0),
            evBoost = 0f,
            frames = framesWanted,
            includeProbe = true,
            gyroRateRadPerSec = gyroRateRadPerSec,
            aeExposureNs = aeExposureNs,
            aeIso = aeIso,
            reason = "ae-probe"
        )
        if (aeExposureNs <= 0L || aeIso <= 0) return fallback.copy(reason = "ae-metadata-missing")
        if (medianLuma.isFinite() && medianLuma > 0.45f) {
            return fallback.copy(reason = "scene-bright")
        }

        val darkBoost = when {
            !medianLuma.isFinite() -> 1f
            medianLuma < 0.07f -> 1.55f
            medianLuma < 0.14f -> 1.30f
            medianLuma < 0.24f -> 1.12f
            else -> 1f
        }
        // Trade gain for time. ISO 320 per frame is a good Night stack
        // operating point: the merge then removes most of the remaining
        // noise without asking for multi-second handheld exposures.
        val targetIso = 320f
        var desiredNs = aeExposureNs.toDouble() * (aeIso / targetIso) * darkBoost
        val gyroCapNs = gyroExposureCapNs(gyroRateRadPerSec)
        desiredNs = min(desiredNs, gyroCapNs.toDouble())
        desiredNs = min(desiredNs, if (sceneMode) 250_000_000.0 else 500_000_000.0)
        if (desiredNs <= aeExposureNs * 1.15) {
            return fallback.copy(reason = "gyro-or-ae-already-long")
        }

        val totalBudgetSeconds = if (explicitFrames) 12.0 else 8.0
        val framesByBudget = floor(totalBudgetSeconds / (desiredNs / 1e9)).toInt()
        val frames = min(framesWanted, max(4, framesByBudget)).coerceAtLeast(1)

        if (sceneMode || !manualSupported) {
            val ev = (ln(desiredNs / aeExposureNs) / ln(2.0)).toFloat()
                .coerceIn(0f, min(2f, max(0f, evMax)))
            if (ev < 0.15f) return fallback.copy(reason = "ev-headroom-missing")
            return ExposurePlan(
                manual = false,
                exposureNs = desiredNs.toLong(),
                iso = aeIso,
                evBoost = ev,
                frames = frames,
                includeProbe = false,
                gyroRateRadPerSec = gyroRateRadPerSec,
                aeExposureNs = aeExposureNs,
                aeIso = aeIso,
                reason = if (sceneMode) "scene-ev" else "software-ev"
            )
        }

        val loIso = min(isoMin, isoMax).coerceAtLeast(1)
        val hiIso = max(isoMin, isoMax).coerceAtLeast(loIso)
        val loNs = min(exposureMinNs, exposureMaxNs).coerceAtLeast(1L)
        val hiNs = max(exposureMinNs, exposureMaxNs).coerceAtLeast(loNs)
        var exposureNs = desiredNs.toLong().coerceIn(loNs, hiNs)
        var iso = (aeIso.toDouble() * aeExposureNs / exposureNs * darkBoost)
            .roundToInt().coerceIn(loIso, hiIso)
        if (iso == loIso) {
            // Do not overexpose just because the sensor cannot go below its
            // minimum ISO: shorten the exposure back to the same EV.
            val evNs = aeExposureNs.toDouble() * aeIso / loIso * darkBoost
            exposureNs = min(exposureNs.toDouble(), evNs).toLong().coerceIn(loNs, hiNs)
            iso = (aeIso.toDouble() * aeExposureNs / exposureNs * darkBoost)
                .roundToInt().coerceIn(loIso, hiIso)
        }
        if (exposureNs <= aeExposureNs * 1.15) {
            return fallback.copy(reason = "manual-range-too-short")
        }
        return ExposurePlan(
            manual = true,
            exposureNs = exposureNs,
            iso = iso,
            evBoost = 0f,
            frames = frames,
            includeProbe = false,
            gyroRateRadPerSec = gyroRateRadPerSec,
            aeExposureNs = aeExposureNs,
            aeIso = aeIso,
            reason = "manual-long-exposure"
        )
    }

    data class TileDecision(val dx: Int, val dy: Int, val weightScale: Float)

    /**
     * Chooses a tile-local shift only when it clearly beats the global shift,
     * and rejects tiles whose best residual is still far above the expected
     * noise: those are local motion / occlusion, and keeping the reference
     * pixels is better than ghosting them.
     */
    fun chooseTileShift(
        globalDx: Int,
        globalDy: Int,
        globalMeanAbsDiff: Float,
        bestDx: Int,
        bestDy: Int,
        bestMeanAbsDiff: Float,
        noiseSigmaLuma: Float
    ): TileDecision {
        val sigma = noiseSigmaLuma.takeIf { it.isFinite() && it > 0f } ?: 8f
        val useLocal = (bestDx != globalDx || bestDy != globalDy) &&
            bestMeanAbsDiff < globalMeanAbsDiff * 0.92f - 0.5f
        val residual = if (useLocal) bestMeanAbsDiff else globalMeanAbsDiff
        val clean = max(15f, 1.9f * sigma)
        val mild = max(27f, 3.1f * sigma)
        val severe = max(42f, 4.6f * sigma)
        val scale = when {
            residual <= clean -> 1f
            residual <= mild -> 0.65f
            residual <= severe -> 0.35f
            else -> 0f
        }
        return if (useLocal) {
            TileDecision(bestDx, bestDy, scale)
        } else {
            TileDecision(globalDx, globalDy, scale)
        }
    }

    /** Ghost-rejection thresholds grow with the measured per-frame noise. */
    fun ghostThresholds(noiseSigmaLuma: Float): Pair<Int, Int> {
        val sigma = noiseSigmaLuma.takeIf { it.isFinite() && it > 0f } ?: 8f
        val t1 = max(24f, 2.4f * sigma).roundToInt().coerceIn(20, 64)
        val t2 = max(64f, 5.2f * sigma).roundToInt().coerceIn(t1 + 16, 140)
        return t1 to t2
    }

    /**
     * Noise left after stacking and Night tone mapping. Averaging divides
     * sigma by sqrt(effective frames); the linear-light gain re-amplifies
     * shadow noise by roughly gain^(1/2.4) once back in sRGB values.
     */
    fun effectiveDenoiseSigma(
        baseSigma: Float,
        effectiveFrames: Float,
        toneGain: Float
    ): Float {
        if (baseSigma <= 0f || !baseSigma.isFinite()) return 0f
        val frames = effectiveFrames.takeIf { it.isFinite() && it > 0f } ?: 1f
        val gain = toneGain.takeIf { it.isFinite() && it > 0f } ?: 1f
        val gainFactor = 0.75f + 0.45f * sqrt(max(1f, gain))
        return baseSigma / sqrt(frames) * gainFactor
    }

    /**
     * Night already tone-maps in linear light. The old forced 0.5 enhance
     * ran a second auto-exposure/levels/local-tone pass on the same scene;
     * now enhancement is only what the user asked for, reduced and without
     * its exposure/levels stages (see NightProcessor).
     */
    fun nightEnhanceStrength(userStrength: Float): Float =
        if (userStrength <= 0f || !userStrength.isFinite()) 0f
        else min(userStrength * 0.35f, 0.45f)
}
