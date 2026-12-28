package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanStreamServerTest {
    @Test
    fun companionRejectsBrowserOrigin() {
        // Camera Link sends no Origin header; browsers always do on
        // WebSocket handshakes, including pages reaching loopback
        // through adb forward.
        assertTrue(LanStreamServer.companionOriginAllowed(null))
        assertTrue(LanStreamServer.companionOriginAllowed(""))
        assertFalse(LanStreamServer.companionOriginAllowed("https://example.com"))
        assertFalse(LanStreamServer.companionOriginAllowed("http://127.0.0.1:8765"))
        assertFalse(LanStreamServer.companionOriginAllowed("null"))
    }

    @Test
    fun headerLimitsCapCountAndTotalSize() {
        assertTrue(LanStreamServer.headersWithinLimits(0, 0))
        assertTrue(
            LanStreamServer.headersWithinLimits(
                LanStreamServer.MAX_HEADERS, LanStreamServer.MAX_HEADER_BYTES
            )
        )
        assertFalse(
            LanStreamServer.headersWithinLimits(LanStreamServer.MAX_HEADERS + 1, 100)
        )
        assertFalse(
            LanStreamServer.headersWithinLimits(1, LanStreamServer.MAX_HEADER_BYTES + 1)
        )
    }

    @Test
    fun bodyDeadlineRemainingNeverNegative() {
        val deadline = 1_000_000_000L
        assertEquals(500L, LanStreamServer.remainingMs(deadline, 500_000_000L))
        assertEquals(0L, LanStreamServer.remainingMs(deadline, deadline))
        assertEquals(0L, LanStreamServer.remainingMs(deadline, deadline + 5_000_000L))
    }
}
