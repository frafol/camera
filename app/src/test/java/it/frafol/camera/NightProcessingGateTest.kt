package it.frafol.camera

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NightProcessingGateTest {

    @Test
    fun singleJobActivatesAndClears() {
        val gate = NightProcessingGate()
        assertFalse(gate.isActive)
        assertTrue(gate.begin())
        assertTrue(gate.isActive)
        assertFalse(gate.end())
        assertFalse(gate.isActive)
    }

    @Test
    fun secondMultiShotKeepsGateUntilLastFinishes() {
        val gate = NightProcessingGate()
        gate.begin() // first multi-frame shot
        gate.begin() // second multi-frame shot overlaps stacking
        assertTrue(gate.end()) // first finishes: still processing
        assertTrue(gate.isActive)
        assertFalse(gate.end()) // last finishes: cleared
        assertFalse(gate.isActive)
    }

    @Test
    fun outOfOrderFinishStillClears() {
        val gate = NightProcessingGate()
        gate.begin()
        gate.begin()
        gate.begin()
        assertTrue(gate.end())
        assertTrue(gate.end())
        assertFalse(gate.end())
    }

    @Test
    fun extraEndNeverGoesNegative() {
        val gate = NightProcessingGate()
        assertFalse(gate.end())
        assertTrue(gate.begin())
        assertFalse(gate.end())
        assertFalse(gate.isActive)
    }
}
