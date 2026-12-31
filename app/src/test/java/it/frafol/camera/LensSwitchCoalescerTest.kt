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
    fun knownDestinationChipTapExecutesImmediately() {
        assertEquals(
            LensSwitchCoalescer.Decision.EXECUTE,
            LensSwitchCoalescer.decide("ultra", target("tele10", 9.7f), false, true)
        )
    }
}
