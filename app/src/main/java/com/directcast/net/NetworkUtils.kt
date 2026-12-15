package com.directcast.net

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

    fun discoverReceiverIp(timeoutMs: Int = 1200): String? {
        return try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = timeoutMs
                val data = PROBE_PAYLOAD.toByteArray(Charsets.UTF_8)
                val broadcastAddr = InetAddress.getByName("255.255.255.255")
                socket.send(DatagramPacket(data, data.size, broadcastAddr, DISCOVERY_PORT))
                val buf = ByteArray(256)
                val response = DatagramPacket(buf, buf.size)
                socket.receive(response)
                val reply = String(response.data, response.offset, response.length, Charsets.UTF_8)
                val address = response.address?.hostAddress
                if (reply != "DIRECTCAST_RECEIVER_V1" || response.port != DISCOVERY_PORT ||
                    address == null || !isPrivateIpv4(address)) null else address
            }
        } catch (_: SocketTimeoutException) { null }
        catch (_: Exception) { null }
    }
}
