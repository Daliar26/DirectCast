package com.directcast.receiver

import com.directcast.sender.stream.UdpVideoFrameAssembler
import com.directcast.sender.stream.UdpVideoProtocol
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

class UdpVideoReceiver(
    private val port: Int = 5003,
    private val onFrame: (Long, Int, ByteArray) -> Unit,
    private val onLoss: () -> Unit
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var worker: Thread? = null

    fun start(expectedSender: InetAddress) {
        if (!running.compareAndSet(false, true)) return
        worker = Thread({
            val assembler = UdpVideoFrameAssembler()
            var lastLossSignalNs = 0L
            var lastDeliveredFrameId: Int? = null
            var expectedSenderPort: Int? = null
            fun signalLossThrottled() {
                val now = System.nanoTime()
                if (now - lastLossSignalNs >= 300_000_000L) {
                    lastLossSignalNs = now
                    onLoss()
                }
            }
            try {
                val listening = DatagramSocket(port).apply { soTimeout = 50 }
                socket = listening
                val buffer = ByteArray(UdpVideoProtocol.MAX_DATAGRAM_BYTES)
                while (running.get() && !listening.isClosed) {
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        listening.receive(packet)
                        if (packet.address != expectedSender) continue
                        val fragment = UdpVideoProtocol.parse(packet.data, packet.length) ?: continue
                        if (expectedSenderPort == null) expectedSenderPort = packet.port
                        if (packet.port != expectedSenderPort) continue
                        val previous = lastDeliveredFrameId
                        // Ignore remaining fragments/parity for frames already delivered or superseded.
                        if (previous != null && !UdpVideoProtocol.isNewerFrameId(fragment.frameId, previous)) continue
                        val frame = assembler.accept(fragment)
                        if (frame != null) {
                            if (previous == null || UdpVideoProtocol.isNewerFrameId(frame.frameId, previous)) {
                                if (previous != null && frame.frameId - previous > 1) signalLossThrottled()
                                lastDeliveredFrameId = frame.frameId
                                onFrame(frame.ptsUs, frame.flags, frame.payload)
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                        // Polling also expires incomplete frames so loss never stalls the stream.
                    }
                    if (assembler.expire() > 0) signalLossThrottled()
                }
            } catch (_: Exception) {
                if (running.get()) signalLossThrottled()
            } finally {
                assembler.clear()
                running.set(false)
            }
        }, "DirectCast-UdpVideoReceiver").apply { start() }
    }

    override fun close() {
        running.set(false)
        try { socket?.close() } catch (_: Exception) { }
        try { worker?.interrupt() } catch (_: Exception) { }
        try { worker?.join(500L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        worker = null
        socket = null
    }
}
