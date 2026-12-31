package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LensThresholdPolicyTest {
    private fun sample(
        prev: Float = 2.95f, zoom: Float = 3.0f, iso: Int = 100,
        exposureNs: Long = 8_000_000L, focus: Float = 0.5f
    ) = LensThresholdPolicy.Sample("wide", "tele", prev, zoom, iso, exposureNs, focus)

    @Test
    fun firstZoomRatioWithNewActiveIdIsThreshold() {
        val (threshold, discard) = LensThresholdPolicy.evaluate(sample(), 2.8f)
        assertEquals(3.0f, threshold!!, 0.0001f)
        assertEquals(LensThresholdPolicy.Discard.NONE, discard)
    }

    @Test
    fun chipJumpIsDiscarded() {
        val (threshold, discard) = LensThresholdPolicy.evaluate(
            sample(prev = 0.7f, zoom = 9.7f), 9.7f
        )
        assertNull(threshold)
        assertEquals(LensThresholdPolicy.Discard.JUMP, discard)
    }

    @Test
    fun chipCalibrationStepsAreSmallAndCappedAtPlus15Percent() {
        val steps = LensThresholdPolicy.calibrationSteps(2.8f)
        assertEquals(6, steps.size)
        assertTrue(steps.zipWithNext().all { (a, b) -> b > a })
        assertTrue(steps.first() > 2.8f)
        assertEquals(2.8f * 1.15f, steps.last(), 0.0001f)
        // 2.8 estimate reaches the ~3.0 HAL threshold within the steps.
        assertTrue(steps.any { it >= 3.0f })
        assertTrue(LensThresholdPolicy.calibrationSteps(0f).isEmpty())
        assertTrue(LensThresholdPolicy.calibrationSteps(-1f).isEmpty())
    }

    @Test
    fun fineConfirmationNarrowsCoarseBracket() {
        // Generic bracket shape, not a device value: a coarse activation
        // step overshoots the switch, fine steps re-cross it tightly.
        val steps = LensThresholdPolicy.fineCalibrationSteps(9.94f, 10.185f)
        assertTrue(steps.isNotEmpty())
        assertTrue(steps.zipWithNext().all { (a, b) -> b > a })
        assertTrue(steps.zipWithNext().all { (a, b) -> b / a <= 1.0051f })
        assertEquals(10.185f, steps.last(), 0.0001f)
        assertTrue(LensThresholdPolicy.needsFineConfirmation(9.94f, 10.185f))
        assertTrue(!LensThresholdPolicy.needsFineConfirmation(9.99f, 10.04f))
        assertTrue(LensThresholdPolicy.fineCalibrationSteps(10f, 10f).isEmpty())
    }

    @Test
    fun resetZoomClearsHysteresisWithoutReachingPreviousLens() {
        val reset = LensThresholdPolicy.calibrationResetZoom(
            requestedZoom = 9.7f,
            previousInactiveZoom = 9.94f,
            activationZoom = 10.185f,
            previousLensFactor = 3.0f
        )
        assertTrue(reset < 9.94f)
        assertTrue(reset < 10.185f / 1.05f)
        assertTrue(reset > 3.0f * 1.03f)
        // A previous lens close below bounds the reset from underneath.
        val bounded = LensThresholdPolicy.calibrationResetZoom(
            requestedZoom = 2.8f,
            previousInactiveZoom = 2.94f,
            activationZoom = 3.01f,
            previousLensFactor = 2.7f
        )
        assertTrue(bounded >= 2.7f * 1.03f)
        assertTrue(bounded < 3.01f)
    }

    @Test
    fun dwellWaitsForFreshResultsAndReturnedZoom() {
        fun obs(seq: Long, zoom: Float, active: String = "tele3", run: Int = 1) =
            LensThresholdPolicy.Observation(active, zoom, 100, 8_000_000L, 0.5f, seq, run)
        // Wall-clock alone is not enough while results lag the request.
        assertTrue(!LensThresholdPolicy.dwellSatisfied(10, obs(12, 10.18f), 400, 10.18f))
        assertTrue(!LensThresholdPolicy.dwellSatisfied(10, obs(20, 9.7f), 400, 10.18f))
        assertTrue(LensThresholdPolicy.dwellSatisfied(10, obs(20, 10.18f), 400, 10.18f))
        // A HAL that never reports a matching returned zoom cannot stall forever.
        assertTrue(LensThresholdPolicy.dwellSatisfied(10, obs(11, 9.7f), 1_000, 10.18f))
        assertTrue(!LensThresholdPolicy.dwellSatisfied(10, null, 400, 10.18f))
        // Activation needs a stable run, not a single flapping result.
        assertTrue(!LensThresholdPolicy.activationConfirmed(obs(20, 10f, "tele10", 1), "tele10"))
        assertTrue(LensThresholdPolicy.activationConfirmed(obs(22, 10f, "tele10", 3), "tele10"))
    }

    @Test
    fun filteredActivationSamplesRetryButImplausibleOnesDoNot() {
        assertTrue(LensThresholdPolicy.shouldRetryAfterDiscard(LensThresholdPolicy.Discard.JUMP))
        assertTrue(LensThresholdPolicy.shouldRetryAfterDiscard(LensThresholdPolicy.Discard.LOW_LIGHT))
        assertTrue(LensThresholdPolicy.shouldRetryAfterDiscard(LensThresholdPolicy.Discard.CLOSE_FOCUS))
        assertTrue(
            LensThresholdPolicy.shouldRetryAfterDiscard(
                LensThresholdPolicy.Discard.UNKNOWN_CONDITIONS
            )
        )
        assertTrue(!LensThresholdPolicy.shouldRetryAfterDiscard(LensThresholdPolicy.Discard.IMPLAUSIBLE))
        assertTrue(!LensThresholdPolicy.shouldRetryAfterDiscard(null))
    }

    @Test
    fun lowLightAndCloseFocusAreDiscarded() {
        assertEquals(
            LensThresholdPolicy.Discard.LOW_LIGHT,
            LensThresholdPolicy.evaluate(sample(iso = 1600), 2.8f).second
        )
        assertEquals(
            LensThresholdPolicy.Discard.LOW_LIGHT,
            LensThresholdPolicy.evaluate(sample(exposureNs = 66_000_000L), 2.8f).second
        )
        assertEquals(
            LensThresholdPolicy.Discard.CLOSE_FOCUS,
            LensThresholdPolicy.evaluate(sample(focus = 5f), 2.8f).second
        )
        assertEquals(
            LensThresholdPolicy.Discard.UNKNOWN_CONDITIONS,
            LensThresholdPolicy.evaluate(sample(iso = 0), 2.8f).second
        )
    }

    @Test
    fun controlledBracketLatchesDespiteFilteredPassiveSample() {
        // Passive sample rejected for low light / close focus (subject
        // close to the phone), but the controlled inactive->active
        // bracket is repeated active-ID proof, not sample quality.
        assertEquals(
            LensThresholdPolicy.Discard.LOW_LIGHT,
            LensThresholdPolicy.evaluate(
                sample(prev = 9.99f, zoom = 10.04f, iso = 1600, focus = 5f),
                9.7f
            ).second
        )
        assertEquals(
            10.04f,
            LensThresholdPolicy.controlledThreshold(
                requestedZoom = 9.7f,
                opticalFactor = 9.7f,
                previousInactiveZoom = 9.99f,
                activationZoom = 10.04f,
                inactiveConfirmed = true,
                activationConfirmed = true
            )!!,
            0.0001f
        )
        // No proven inactive side, no latch.
        assertNull(
            LensThresholdPolicy.controlledThreshold(
                9.7f, 9.7f, 9.99f, 10.04f,
                inactiveConfirmed = false, activationConfirmed = true
            )
        )
        // Unconfirmed activation, no latch.
        assertNull(
            LensThresholdPolicy.controlledThreshold(
                9.7f, 9.7f, 9.99f, 10.04f,
                inactiveConfirmed = true, activationConfirmed = false
            )
        )
        // Beyond the +15% search cap or far from the optics: no latch.
        assertNull(
            LensThresholdPolicy.controlledThreshold(
                9.7f, 9.7f, 11.0f, 11.2f,
                inactiveConfirmed = true, activationConfirmed = true
            )
        )
        assertNull(
            LensThresholdPolicy.controlledThreshold(
                2.8f, 2.8f, 3.9f, 4.0f,
                inactiveConfirmed = true, activationConfirmed = true
            )
        )
        // Already active at the estimate latches the estimate itself.
        assertEquals(
            9.7f,
            LensThresholdPolicy.controlledThreshold(
                9.7f, 9.7f, 9.7f / 1.025f, 9.7f,
                inactiveConfirmed = false, activationConfirmed = true
            )!!,
            0.0001f
        )
    }

    @Test
    fun activationConfirmationSurvivesFlappingAndNullIds() {
        fun obs(
            active: String?, run: Int, stale: Int = 0,
            recent: List<String> = emptyList()
        ) = LensThresholdPolicy.Observation(
            active, 10.0f, 1600, 66_000_000L, 5f, 20, run, stale, recent
        )
        // Fusion flapping: majority of recent results, ending on target.
        assertTrue(
            LensThresholdPolicy.activationConfirmed(
                obs("tele10", 1, recent = listOf(
                    "tele3", "tele10", "tele3", "tele10", "tele10"
                )),
                "tele10"
            )
        )
        // One stray sighting is not proof.
        assertTrue(
            !LensThresholdPolicy.activationConfirmed(
                obs("tele10", 1, recent = listOf(
                    "tele3", "tele3", "tele3", "tele3", "tele10"
                )),
                "tele10"
            )
        )
        // A stale ID carried over null results never confirms.
        assertTrue(
            !LensThresholdPolicy.activationConfirmed(
                obs("tele10", 5, stale = 2, recent = listOf(
                    "tele10", "tele10", "tele10"
                )),
                "tele10"
            )
        )
        // Inactive proof needs the target gone from the recent window.
        assertTrue(
            LensThresholdPolicy.inactiveConfirmed(
                obs("tele3", 3, recent = listOf("tele3", "tele3", "tele3")),
                "tele10"
            )
        )
        assertTrue(
            !LensThresholdPolicy.inactiveConfirmed(
                obs("tele3", 3, recent = listOf(
                    "tele10", "tele3", "tele3", "tele3"
                )),
                "tele10"
            )
        )
    }

    @Test
    fun resetDropsDecisivelyBelowWideHysteresis() {
        var reset = 9.61f
        val drops = mutableListOf<Float>()
        for (attempt in 0..5) {
            reset = LensThresholdPolicy.nextCalibrationResetZoom(
                reset, requestedZoom = 9.7f, previousLensFactor = 3.0f,
                dropAttempt = attempt
            ) ?: break
            drops += reset
        }
        assertTrue(drops.zipWithNext().all { (a, b) -> b < a })
        // Reaches well below the old 0.90x floor that gave up.
        assertTrue(drops.last() < 9.7f * 0.85f)
        assertTrue(drops.last() > 3.0f * 1.08f)
        // Previous lens too close below: no reset, coarse bracket latches.
        assertNull(
            LensThresholdPolicy.nextCalibrationResetZoom(
                2.75f, requestedZoom = 2.8f, previousLensFactor = 2.7f,
                dropAttempt = 0
            )
        )
    }

    @Test
    fun repeatedSightingsAtDistinctStepsAreProof() {
        assertTrue(
            !LensThresholdPolicy.repeatedActivationProof(listOf(10.18f), 9.7f)
        )
        assertTrue(
            !LensThresholdPolicy.repeatedActivationProof(
                listOf(10.18f, 10.18f), 9.7f
            )
        )
        assertTrue(
            LensThresholdPolicy.repeatedActivationProof(
                listOf(9.94f, 10.18f), 9.7f
            )
        )
        // Sightings beyond the search cap do not count.
        assertTrue(
            !LensThresholdPolicy.repeatedActivationProof(
                listOf(10.18f, 11.5f), 9.7f
            )
        )
    }

    @Test
    fun maxZoomDerivedFromHalCapabilityNotFixedTen() {
        // Logical range beyond the most zoomed sensor is authoritative.
        assertEquals(
            100f,
            ZoomRangePolicy.displayMaxZoom(
                listOf(
                    Triple(0.6f, 1f, false), Triple(1f, 100f, true),
                    Triple(2.8f, 1f, false), Triple(9.7f, 1f, false)
                ),
                logicalMaxZoom = 100f
            ),
            0.001f
        )
        // Smaller HAL range on another phone: smaller ceiling.
        assertEquals(
            30f,
            ZoomRangePolicy.displayMaxZoom(
                listOf(
                    Triple(0.6f, 1f, false), Triple(1f, 30f, true),
                    Triple(3f, 1f, false)
                ),
                logicalMaxZoom = 30f
            ),
            0.001f
        )
        // No logical range beyond tele: proportional allowance from the
        // main sensor digital range applied to the most zoomed sensor,
        // so switching to a 1x..1x tele ID does not collapse to ~10x.
        assertEquals(
            97f,
            ZoomRangePolicy.displayMaxZoom(
                listOf(
                    Triple(0.6f, 1f, false), Triple(1f, 10f, false),
                    Triple(2.8f, 1f, false), Triple(9.7f, 1f, false)
                ),
                logicalMaxZoom = 10f
            ),
            0.001f
        )
        // Most zoomed sensor own digital range counts proportionally.
        assertEquals(
            50f,
            ZoomRangePolicy.displayMaxZoom(
                listOf(Triple(1f, 4f, false), Triple(5f, 10f, false)),
                logicalMaxZoom = 0f
            ),
            0.001f
        )
        // No digital allowance anywhere: ceiling is the optical factor.
        assertEquals(
            3f,
            ZoomRangePolicy.displayMaxZoom(
                listOf(
                    Triple(0.6f, 1f, false), Triple(1f, 1f, false),
                    Triple(3f, 1f, false)
                ),
                logicalMaxZoom = 0f
            ),
            0.001f
        )
        // Live logical session max can extend, never shrink, capability.
        assertEquals(
            100f,
            ZoomRangePolicy.displayMaxZoom(
                listOf(Triple(1f, 10f, false), Triple(9.7f, 1f, false)),
                logicalMaxZoom = 100f, liveMaxZoom = 10f
            ),
            0.001f
        )
    }

    @Test
    fun softwareCropBeyondHalIsProportionalAndCapped() {
        assertEquals(
            5f, ZoomRangePolicy.softwareCropBeyondHal(5f, 1f, 10f), 0.001f
        )
        assertEquals(
            10f, ZoomRangePolicy.softwareCropBeyondHal(20f, 1f, 10f), 0.001f
        )
        assertEquals(
            1f, ZoomRangePolicy.softwareCropBeyondHal(0.9f, 1f, 10f), 0.001f
        )
    }
}
