package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LensSwitchCoalescerTest {
    private fun target(id: String, zoom: Float) = LensSwitchCoalescer.Target(id, zoom)

    @Test
    fun rapidFourSensorGestureOpensOnlyFinalSensor() {
        // 0.7x active; gesture crosses 1x and 2.8x on the way to 9.7x.
        assertEquals(
            LensSwitchCoalescer.Decision.COALESCE,
            LensSwitchCoalescer.decide("ultra", target("wide", 1f), false, false)
        )
        assertEquals(
            LensSwitchCoalescer.Decision.PENDING_LATEST,
            LensSwitchCoalescer.decide("ultra", target("tele3", 2.8f), true, false)
        )
        assertEquals(
            LensSwitchCoalescer.Decision.PENDING_LATEST,
            LensSwitchCoalescer.decide("ultra", target("tele10", 9.7f), true, false)
        )
        assertEquals(
            target("tele10", 9.7f),
            LensSwitchCoalescer.targetAfterWindow("ultra", target("tele10", 9.7f))
        )
        assertEquals(
            2,
            LensSwitchCoalescer.skippedIntermediates(
                listOf("wide", "tele3", "tele10"), "tele10"
            )
        )
    }

    @Test
    fun gestureReturningToActiveSensorOpensNothing() {
        assertNull(LensSwitchCoalescer.targetAfterWindow("wide", target("wide", 1.2f)))
        assertEquals(
            LensSwitchCoalescer.Decision.ALREADY_ACTIVE,
            LensSwitchCoalescer.decide("wide", target("wide", 1.2f), false, false)
        )
    }

    @Test
    fun hysteresisPreventsThresholdFlapping() {
        val factors = listOf(0.7f, 1f, 2.8f, 9.7f)
        // Crossing up switches exactly at the optical factor.
        assertEquals(2, LensSwitchCoalescer.desiredLensIndex(factors, 2.8f, 1))
        assertEquals(3, LensSwitchCoalescer.desiredLensIndex(factors, 9.7f, 2))
        // Hovering just below the active factor stays on the active sensor.
        assertEquals(2, LensSwitchCoalescer.desiredLensIndex(factors, 2.75f, 2))
        assertEquals(3, LensSwitchCoalescer.desiredLensIndex(factors, 9.5f, 3))
        // Dropping clearly below switches down.
        assertEquals(1, LensSwitchCoalescer.desiredLensIndex(factors, 2.6f, 2))
        assertEquals(0, LensSwitchCoalescer.desiredLensIndex(factors, 0.7f, 1))
    }

    @Test
    fun stalePendingGenerationIsRejected() {
        assertEquals(true, LensSwitchCoalescer.isCurrentGeneration(7L, 7L))
        assertEquals(false, LensSwitchCoalescer.isCurrentGeneration(6L, 7L))
    }

    @Test
    fun knownDestinationChipTapExecutesImmediately() {
        assertEquals(
            LensSwitchCoalescer.Decision.EXECUTE,
            LensSwitchCoalescer.decide("ultra", target("tele10", 9.7f), false, true)
        )
    }
}
