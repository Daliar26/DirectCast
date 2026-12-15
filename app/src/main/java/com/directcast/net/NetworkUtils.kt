package com.directcast.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

object NetworkUtils {
    const val DISCOVERY_PORT = 5000
    const val PROBE_PAYLOAD = "DIRECTCAST_DISCOVER_V1"

    fun normalizeIpInput(raw: String): String {
        return raw.replace(',', '.')
            .replace(' ', '.')
            .replace(Regex("\\.+"), ".")
            .trim('.')
    }

    /** Accept only canonical RFC1918 or link-local IPv4 literals; never hostnames/public IPs. */
    fun isPrivateIpv4(raw: String): Boolean {
        val parts = raw.split('.')
        if (parts.size != 4) return false
        if (parts.any { it.isEmpty() || !it.all { ch -> ch in '0'..'9' } || (it.length > 1 && it[0] == '0') }) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val a = octets[0]
        val b = octets[1]
        return when {
            a == 10 -> true
            a == 172 && b in 16..31 -> true
            a == 192 && b == 168 -> true
            a == 169 && b == 254 -> true
            else -> false
        }
    }

    /**
     * Discover on the Wi-Fi network itself, not merely the Android default route.
     * Send to both the subnet-directed broadcast and limited broadcast because
     * routers/Android builds differ in how they route 255.255.255.255.
     */
    fun discoverReceiverIp(context: Context, timeoutMs: Int = 1400): String? {
        return try {
            DatagramSocket(null).use { socket ->
                socket.reuseAddress = true
                socket.broadcast = true
                val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val wifiNetwork = connectivity.allNetworks.firstOrNull { network ->
                    connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                }
                if (wifiNetwork != null) {
                    try { wifiNetwork.bindSocket(socket) } catch (_: Exception) { }
                }

                val targets = linkedSetOf<InetAddress>()
                try {
                    val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                    val dhcp = wifi.dhcpInfo
                    val ip = dhcp.ipAddress
                    val mask = dhcp.netmask
                    if (ip != 0 && mask != 0) {
                        val broadcast = ip or mask.inv()
                        val bytes = ByteArray(4) { i -> ((broadcast ushr (i * 8)) and 0xff).toByte() }
                        targets.add(InetAddress.getByAddress(bytes))
                    }
                } catch (_: Exception) { }
                targets.add(InetAddress.getByName("255.255.255.255"))

                socket.bind(java.net.InetSocketAddress(0))
                val data = PROBE_PAYLOAD.toByteArray(Charsets.UTF_8)
                targets.forEach { target ->
                    try { socket.send(DatagramPacket(data, data.size, target, DISCOVERY_PORT)) }
                    catch (_: Exception) { }
                }

                val deadline = System.currentTimeMillis() + timeoutMs
                val buf = ByteArray(256)
                while (System.currentTimeMillis() < deadline) {
                    socket.soTimeout = (deadline - System.currentTimeMillis()).coerceIn(100L, timeoutMs.toLong()).toInt()
                    val response = DatagramPacket(buf, buf.size)
                    try { socket.receive(response) } catch (_: SocketTimeoutException) { break }
                    val reply = String(response.data, response.offset, response.length, Charsets.UTF_8)
                    val address = response.address?.hostAddress
                    if (reply == "DIRECTCAST_RECEIVER_V1" && response.port == DISCOVERY_PORT &&
                        address != null && isPrivateIpv4(address)) return address
                }
                null
            }
        } catch (_: Exception) { null }
    }
}
