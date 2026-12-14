package com.directcast.net

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

object NetworkUtils {
    const val DISCOVERY_PORT = 5000
    const val PROBE_PAYLOAD = "DIRECTCAST_DISCOVER_V1"

    fun normalizeIpInput(raw: String): String {
        return raw
            .replace(',', '.')
            .replace(' ', '.')
            .replace(Regex("\\.+"), ".")
            .trim('.')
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
                if (reply != "DIRECTCAST_RECEIVER_V1" || response.port != DISCOVERY_PORT) null else response.address?.hostAddress
            }
        } catch (_: SocketTimeoutException) {
            null
        } catch (_: Exception) {
            null
        }
    }
}
