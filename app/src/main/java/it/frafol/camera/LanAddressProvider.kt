package it.frafol.camera

import java.net.Inet4Address
import java.net.NetworkInterface

object LanAddressProvider {
    /**
     * Address the viewer URL points at. Wi-Fi uses the phone's LAN address; USB (ADB) is
     * loopback-only and reached from the computer through `adb reverse`, so it never
     * depends on tethering or on any network interface.
     */
    fun localIpv4(mode: LiveConnectionMode = LiveConnectionMode.WIFI): String? {
        if (mode == LiveConnectionMode.USB_ADB) return LOOPBACK_ADDRESS
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        } catch (_: Exception) {
            return null
        }
        val candidates = interfaces
            .filter { network ->
                try { network.isUp && !network.isLoopback } catch (_: Exception) { false }
            }
            .sortedBy { if (it.name.startsWith("wlan", ignoreCase = true)) 0 else 1 }
        return candidates
            .asSequence()
            .flatMap { it.inetAddresses.toList().asSequence() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress && it.isSiteLocalAddress }
            ?.hostAddress
    }

    fun streamUrl(address: String, port: Int, token: String): String {
        require(address.isNotBlank())
        require(port in 1..65535)
        require(token.isNotBlank())
        return "http://$address:$port/?token=$token"
    }

    const val LOOPBACK_ADDRESS = "127.0.0.1"
}
