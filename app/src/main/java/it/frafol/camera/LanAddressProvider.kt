package it.frafol.camera

import java.net.Inet4Address
import java.net.NetworkInterface

object LanAddressProvider {
    fun localIpv4(mode: LiveConnectionMode = LiveConnectionMode.WIFI): String? {
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        } catch (_: Exception) {
            return null
        }
        val active = interfaces.filter { network ->
            try { network.isUp && !network.isLoopback } catch (_: Exception) { false }
        }
        val candidates = when (mode) {
            LiveConnectionMode.WIFI -> active.sortedBy {
                if (it.name.startsWith("wlan", ignoreCase = true)) 0 else 1
            }
            LiveConnectionMode.USB_TETHERING -> active.filter { isWiredNetworkInterface(it.name) }
        }
        return candidates
            .asSequence()
            .flatMap { it.inetAddresses.toList().asSequence() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress && it.isSiteLocalAddress }
            ?.hostAddress
    }

    internal fun isWiredNetworkInterface(name: String): Boolean =
        name.startsWith("rndis", ignoreCase = true) ||
            name.startsWith("usb", ignoreCase = true) ||
            name.startsWith("eth", ignoreCase = true) ||
            name.startsWith("enx", ignoreCase = true)

    fun streamUrl(address: String, port: Int, token: String): String {
        require(address.isNotBlank())
        require(port in 1..65535)
        require(token.isNotBlank())
        return "http://$address:$port/?token=$token"
    }
}
