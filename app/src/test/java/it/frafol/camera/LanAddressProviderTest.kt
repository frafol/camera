package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class LanAddressProviderTest {
    @Test
    fun streamUrlIncludesLocalAddressPortAndSessionToken() {
        assertEquals(
            "http://192.168.1.105:8765/?token=abc123",
            LanAddressProvider.streamUrl("192.168.1.105", 8765, "abc123")
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun streamUrlRejectsInvalidPort() {
        LanAddressProvider.streamUrl("192.168.1.105", 70000, "abc123")
    }

    @Test
    fun wiredModeRecognizesAndroidUsbAndEthernetInterfaces() {
        assertEquals(true, LanAddressProvider.isWiredNetworkInterface("rndis0"))
        assertEquals(true, LanAddressProvider.isWiredNetworkInterface("usb0"))
        assertEquals(true, LanAddressProvider.isWiredNetworkInterface("eth0"))
        assertEquals(false, LanAddressProvider.isWiredNetworkInterface("wlan0"))
    }
}
