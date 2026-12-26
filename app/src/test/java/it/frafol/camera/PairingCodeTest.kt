package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingCodeTest {
    @Test
    fun acceptsOnlyExactCode() {
        val pairing = PairingCode(code = "042069")
        assertTrue(pairing.verify("042069"))
        assertFalse(pairing.verify("42069"))
        assertFalse(pairing.verify("042068"))
        assertFalse(pairing.verify(null))
        assertFalse(pairing.verify(""))
    }

    @Test
    fun locksOutAfterRepeatedFailures() {
        var now = 0L
        val pairing = PairingCode(code = "123456", maxAttempts = 3, lockoutMs = 60_000) { now }
        repeat(3) { assertFalse(pairing.verify("000000")) }
        // Even the right code is refused during lockout.
        assertFalse(pairing.verify("123456"))
        now = 60_001
        assertTrue(pairing.verify("123456"))
    }

    @Test
    fun generatedCodeIsSixDigits() {
        repeat(50) {
            val code = PairingCode.generate()
            assertEquals(6, code.length)
            assertTrue(code.all { it.isDigit() })
        }
    }
}
