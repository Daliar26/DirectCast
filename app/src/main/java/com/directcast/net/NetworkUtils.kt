package com.directcast.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

object NetworkUtils {
    const val DISCOVERY_PORT = 5000
    const val PROBE_PAYLOAD = "DIRECTCAST_DISCOVER_V1"

    fun normalizeIpInput(raw: String): String = raw.replace(',', '.')
        .replace(' ', '.').replace(Regex("\\.+"), ".").trim('.')

    fun isPrivateIpv4(raw: String): Boolean {
        val parts = raw.split('.')
        if (parts.size != 4 || parts.any { it.isEmpty() || !it.all { ch -> ch in '0'..'9' } || (it.length > 1 && it[0] == '0') }) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val a = octets[0]
        val b = octets[1]
        return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254) || (a == 100 && b in 64..127)
    }

    /** DNS-SD/mDNS first; legacy UDP broadcast is a fallback. */
    fun discoverReceiverIp(context: Context, timeoutMs: Int = 2500): String? {
        NsdDiscovery.discover(context, timeoutMs)?.let { return it }
        return discoverByUdpBroadcast(context, timeoutMs)
    }

    private fun discoverByUdpBroadcast(context: Context, timeoutMs: Int): String? {
        return try {
            DatagramSocket(null).use { socket ->
                socket.reuseAddress = true
                socket.broadcast = true
                val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val wifiNetwork = connectivity.allNetworks.firstOrNull { network ->
                    connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                }
                if (wifiNetwork != null) try { wifiNetwork.bindSocket(socket) } catch (_: Exception) { /* continue on the active default route */ }
                socket.bind(InetSocketAddress("0.0.0.0", 0))
                val targets = linkedSetOf<InetAddress>()
                try {
                    val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                    val dhcp = wifi.dhcpInfo
                    val ip = dhcp.ipAddress
                    val mask = dhcp.netmask
                    if (ip != 0 && mask != 0) {
                        val broadcast = ip or mask.inv()
                        targets.add(InetAddress.getByAddress(ByteArray(4) { i -> ((broadcast ushr (i * 8)) and 0xff).toByte() }))
                    }
                } catch (_: Exception) { }
                targets.add(InetAddress.getByName("255.255.255.255"))
                val data = PROBE_PAYLOAD.toByteArray(Charsets.UTF_8)
                targets.forEach { target -> try { socket.send(DatagramPacket(data, data.size, target, DISCOVERY_PORT)) } catch (_: Exception) { } }
                val deadline = System.currentTimeMillis() + timeoutMs
                val buffer = ByteArray(256)
                while (System.currentTimeMillis() < deadline) {
                    socket.soTimeout = (deadline - System.currentTimeMillis()).coerceIn(100L, timeoutMs.toLong()).toInt()
                    val packet = DatagramPacket(buffer, buffer.size)
                    try { socket.receive(packet) } catch (_: SocketTimeoutException) { break }
                    val reply = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                    val address = packet.address?.hostAddress
                    if (reply == "DIRECTCAST_RECEIVER_V1" && address != null && isPrivateIpv4(address)) return address
                }
                null
            }
        } catch (_: Exception) { null }
    }
}
