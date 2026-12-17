package com.directcast.net

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.LinkedHashSet

object NetworkUtils {
    const val DISCOVERY_PORT = 5000
    const val PROBE_PAYLOAD = "DIRECTCAST_DISCOVER_V1"
    private const val RESPONSE_PAYLOAD = "DIRECTCAST_RECEIVER_V1"
    const val RECEIVER_BEACON = "DIRECTCAST_PEER_V1|RECEIVER"
    const val SENDER_BEACON = "DIRECTCAST_PEER_V1|SENDER"

    fun broadcastAddresses(): Set<InetAddress> {
        val targets = LinkedHashSet<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                for (interfaceAddress in networkInterface.interfaceAddresses) {
                    val broadcast = interfaceAddress.broadcast
                    if (broadcast != null && !broadcast.isLoopbackAddress) targets.add(broadcast)
                }
            }
        } catch (_: Exception) { }
        try { targets.add(InetAddress.getByName("255.255.255.255")) } catch (_: Exception) { }
        return targets
    }

    fun announce(rolePayload: String) {
        val data = rolePayload.toByteArray(Charsets.UTF_8)
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                for (target in broadcastAddresses()) {
                    try { socket.send(DatagramPacket(data, data.size, target, DISCOVERY_PORT)) }
                    catch (_: Exception) { }
                }
            }
        } catch (_: Exception) { }
    }

    fun normalizeIpInput(raw: String): String {
        return raw.trim().removePrefix("[").removeSuffix("]")
    }

    fun discoverReceiverIp(timeoutMs: Int = 2500): String? {
        if (timeoutMs <= 0) return null
        return try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = timeoutMs
                socket.receiveBufferSize = 4096
                val data = PROBE_PAYLOAD.toByteArray(Charsets.UTF_8)
                val targets = broadcastAddresses()

                for (target in targets) {
                    try {
                        socket.send(DatagramPacket(data, data.size, target, DISCOVERY_PORT))
                    } catch (_: Exception) {
                        // Continue probing other active interfaces.
                    }
                }

                val startedAt = System.nanoTime()
                val timeoutNs = timeoutMs.toLong() * 1_000_000L
                val buffer = ByteArray(256)
                var found: String? = null
                var timedOut = false
                while (found == null && !timedOut) {
                    val remainingMs = ((timeoutNs - (System.nanoTime() - startedAt)) / 1_000_000L).toInt()
                    if (remainingMs <= 0) {
                        timedOut = true
                    } else {
                        socket.soTimeout = remainingMs.coerceAtLeast(1)
                        val response = DatagramPacket(buffer, buffer.size)
                        try {
                            socket.receive(response)
                            val text = String(response.data, response.offset, response.length, Charsets.UTF_8)
                            if (text == RESPONSE_PAYLOAD || text == RECEIVER_BEACON) found = response.address?.hostAddress
                        } catch (_: SocketTimeoutException) {
                            timedOut = true
                        }
                    }
                }
                found
            }
        } catch (_: Exception) {
            null
        }
    }
}
