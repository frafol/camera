package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NightMathTest {

    @Test
    fun unsignedAccumulatorsHoldTuningThirtyFrames() {
        assertTrue(NightMath.accumulatorFits(15))
        assertTrue(NightMath.accumulatorFits(16))
        assertTrue(NightMath.accumulatorFits(30))
        assertTrue(NightMath.accumulatorFits(31))
        assertFalse(NightMath.accumulatorFits(32))

        var sum = NightMath.packUnsignedShort(0)
        var weight = NightMath.packUnsignedByte(0)
        repeat(30) {
            sum = NightMath.packUnsignedShort(
                NightMath.unpackUnsignedShort(sum) + 255 * NightMath.W_FULL
            )
            weight = NightMath.packUnsignedByte(
                NightMath.unpackUnsignedByte(weight) + NightMath.W_FULL
            )
        }
        assertEquals(255 * 8 * 30, NightMath.unpackUnsignedShort(sum))
        assertEquals(240, NightMath.unpackUnsignedByte(weight))
        assertEquals(
            255,
            NightMath.unpackUnsignedShort(sum) / NightMath.unpackUnsignedByte(weight)
        )
    }

    @Test
    fun stillHandsTradeIsoForLongerManualExposure() {
        val plan = NightMath.exposurePlan(
            sceneMode = false,
            manualSupported = true,
            aeExposureNs = 16_700_000L,
            aeIso = 1600,
            medianLuma = 0.12f,
            gyroRateRadPerSec = 0.01f,
            requestedFrames = 8,
            explicitFrames = false,
            isoMin = 50,
            isoMax = 6400,
            exposureMinNs = 100_000L,
            exposureMaxNs = 2_000_000_000L,
            evMax = 2f
        )
        assertTrue(plan.manual)
        assertFalse(plan.includeProbe)
        assertTrue(plan.exposureNs > 16_700_000L * 3)
        assertTrue(plan.iso < 1600)
        assertEquals(8, plan.frames)
    }

    @Test
    fun movingHandsCapExposureAndKeepAeProbe() {
        val plan = NightMath.exposurePlan(
            sceneMode = false,
            manualSupported = true,
            aeExposureNs = 33_000_000L,
            aeIso = 800,
            medianLuma = 0.12f,
            gyroRateRadPerSec = 0.30f,
            requestedFrames = 8,
            explicitFrames = false,
            isoMin = 50,
            isoMax = 6400,
            exposureMinNs = 100_000L,
            exposureMaxNs = 2_000_000_000L,
            evMax = 2f
        )
        assertFalse(plan.manual)
        assertTrue(plan.includeProbe)
        assertTrue(NightMath.gyroExposureCapNs(0.30f) <= 17_000_000L)
    }

    @Test
    fun sceneModeUsesEvInsteadOfForcingManualSensor() {
        val plan = NightMath.exposurePlan(
            sceneMode = true,
            manualSupported = true,
            aeExposureNs = 16_700_000L,
            aeIso = 1600,
            medianLuma = 0.10f,
            gyroRateRadPerSec = 0.01f,
            requestedFrames = 5,
            explicitFrames = false,
            isoMin = 50,
            isoMax = 6400,
            exposureMinNs = 100_000L,
            exposureMaxNs = 2_000_000_000L,
            evMax = 2f
        )
        assertFalse(plan.manual)
        assertTrue(plan.evBoost >= 0.15f)
        assertFalse(plan.includeProbe)
    }

    @Test
    fun explicitThirtyFramesRespectTotalExposureBudget() {
        val plan = NightMath.exposurePlan(
            sceneMode = false,
            manualSupported = true,
            aeExposureNs = 33_000_000L,
            aeIso = 3200,
            medianLuma = 0.05f,
            gyroRateRadPerSec = 0.005f,
            requestedFrames = 30,
            explicitFrames = true,
            isoMin = 50,
            isoMax = 6400,
            exposureMinNs = 100_000L,
            exposureMaxNs = 2_000_000_000L,
            evMax = 2f
        )
        assertTrue(plan.frames in 4..30)
        assertTrue(plan.frames * plan.exposureSeconds <= 12.5)
    }

    @Test
    fun tileAlignmentNeedsClearWinAndRejectsLocalMotion() {
        val local = NightMath.chooseTileShift(
            globalDx = 4, globalDy = 0, globalMeanAbsDiff = 34f,
            bestDx = 8, bestDy = 0, bestMeanAbsDiff = 12f,
            noiseSigmaLuma = 6f
        )
        assertEquals(8, local.dx)
        assertEquals(1f, local.weightScale, 0.001f)

        val weak = NightMath.chooseTileShift(
            globalDx = 4, globalDy = 0, globalMeanAbsDiff = 20f,
            bestDx = 8, bestDy = 0, bestMeanAbsDiff = 19f,
            noiseSigmaLuma = 6f
        )
        assertEquals(4, weak.dx)

        val moving = NightMath.chooseTileShift(
            globalDx = 0, globalDy = 0, globalMeanAbsDiff = 80f,
            bestDx = 4, bestDy = 0, bestMeanAbsDiff = 70f,
            noiseSigmaLuma = 6f
        )
        assertEquals(0f, moving.weightScale, 0.001f)
    }

    @Test
    fun denoiseSigmaFallsWithFramesAndEnhanceIsNotForced() {
        val one = NightMath.effectiveDenoiseSigma(0.02f, 1f, 4f)
        val eight = NightMath.effectiveDenoiseSigma(0.02f, 8f, 4f)
        assertTrue(eight < one)
        assertTrue(eight > 0.0045f)
        assertEquals(0f, NightMath.nightEnhanceStrength(0f), 0.001f)
        assertEquals(0.35f, NightMath.nightEnhanceStrength(1f), 0.001f)
        assertEquals(0.45f, NightMath.nightEnhanceStrength(1.4f), 0.001f)
    }
}
