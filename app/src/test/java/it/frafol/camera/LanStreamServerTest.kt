package it.frafol.camera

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
}
