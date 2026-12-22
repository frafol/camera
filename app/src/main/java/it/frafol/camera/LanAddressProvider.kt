package it.frafol.camera

import java.net.Inet4Address
import java.net.NetworkInterface

object LanAddressProvider {
    fun localIpv4(): String? {
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        } catch (_: Exception) {
            return null
        }
        return interfaces
            .filter { network ->
                try { network.isUp && !network.isLoopback } catch (_: Exception) { false }
            }
            .sortedBy { if (it.name.startsWith("wlan", ignoreCase = true)) 0 else 1 }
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
}
