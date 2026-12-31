package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    fun springFramesUseDestinationLensOnly() {
        // Real flow: chip tap 0.7 -> 9.7, destination sensor opens early,
        // spring frames then cross 1x/2.8x. Desired lens must stay tele10
        // for every frame, never the intermediate lens being crossed.
        val factors = listOf(0.7f, 1f, 2.8f, 9.7f)
        val springTarget = 9.7f
        var activeIndex = 3 // destination already opened
        for (frameZoom in listOf(0.8f, 1.0f, 1.6f, 2.8f, 4.5f, 7f, 9.7f)) {
            assertEquals(
                "frame $frameZoom must not change desired lens",
                3,
                LensSwitchCoalescer.springDesiredLensIndex(factors, springTarget, activeIndex)
            )
            activeIndex = 3
        }
        // While the switch is still in flight, pending target is the
        // destination too, not the frame value.
        assertEquals(
            3,
            LensSwitchCoalescer.springDesiredLensIndex(factors, springTarget, 0)
        )
    }

    @Test
    fun pinchDebounceRestartsOnlyWhenDesiredLensChanges() {
        // Real flow: pinch crosses wide -> tele3 -> tele10 inside the
        // coalesce window; each lens change restarts the debounce, zoom
        // movement within the same lens does not.
        assertTrue(LensSwitchCoalescer.shouldRestartDebounce(true, "wide", "tele3"))
        assertTrue(LensSwitchCoalescer.shouldRestartDebounce(true, "tele3", "tele10"))
        assertFalse(LensSwitchCoalescer.shouldRestartDebounce(true, "tele10", "tele10"))
        assertFalse(LensSwitchCoalescer.shouldRestartDebounce(false, "wide", "tele3"))
        assertFalse(LensSwitchCoalescer.shouldRestartDebounce(true, "wide", null))
        // Restarting goes through decide() as a fresh coalesce (not a
        // pending-latest overwrite) because switchInFlight excludes the
        // debounce window.
        assertEquals(
            LensSwitchCoalescer.Decision.COALESCE,
            LensSwitchCoalescer.decide("ultra", target("tele10", 9.7f), false, false)
        )
    }

    @Test
    fun wideTeleWideDuringDebounceOpensNothing() {
        // Real flow: wide active, pinch to tele (coalesce starts), back to
        // wide inside the window. Desired lens changed, debounce restarts
        // through switchLens, decision is ALREADY_ACTIVE and the pending
        // tele target is cancelled: no sensor is opened.
        assertEquals(
            LensSwitchCoalescer.Decision.COALESCE,
            LensSwitchCoalescer.decide("wide", target("tele", 2.8f), false, false)
        )
        assertTrue(LensSwitchCoalescer.shouldRestartDebounce(true, "tele", "wide"))
        assertEquals(
            LensSwitchCoalescer.Decision.ALREADY_ACTIVE,
            LensSwitchCoalescer.decide("wide", target("wide", 1f), false, false)
        )
        assertNull(LensSwitchCoalescer.targetAfterWindow("wide", target("wide", 1f)))
    }

    @Test
    fun knownDestinationChipTapExecutesImmediately() {
        assertEquals(
            LensSwitchCoalescer.Decision.EXECUTE,
            LensSwitchCoalescer.decide("ultra", target("tele10", 9.7f), false, true)
        )
    }
}
