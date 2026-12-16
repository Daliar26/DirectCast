package com.directcast.sender.stream

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

class UdpVideoSender(
    host: String,
    private val port: Int = 5003
) : AutoCloseable {
    private val address = InetAddress.getByName(host)
    private val socket = DatagramSocket().apply {
        try { trafficClass = 0x10 } catch (_: Exception) { }
    }

    fun send(frameId: Int, ptsUs: Long, flags: Int, payload: ByteArray): Int {
        return UdpVideoProtocol.forEachFragment(frameId, ptsUs, flags, payload) { fragment ->
            socket.send(DatagramPacket(fragment, fragment.size, address, port))
        }
    }

    override fun close() {
        socket.close()
    }
}
