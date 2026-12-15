package com.directcast.sender.stream

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

class UdpVideoSender(
    host: String,
    private val port: Int = 5003
) : AutoCloseable {
    private val address = InetAddress.getByName(host)
    private val socket = DatagramSocket().apply { trafficClass = 0x10 }

    fun send(frameId: Int, ptsUs: Long, flags: Int, payload: ByteArray): Int {
        var sentBytes = 0
        val fragments = UdpVideoProtocol.fragment(frameId, ptsUs, flags, payload)
        for (fragment in fragments) {
            socket.send(DatagramPacket(fragment, fragment.size, address, port))
            sentBytes += fragment.size
        }
        return sentBytes
    }

    override fun close() {
        socket.close()
    }
}
