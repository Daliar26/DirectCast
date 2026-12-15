package com.directcast.receiver

import com.directcast.sender.stream.UdpVideoFrameAssembler
import com.directcast.sender.stream.UdpVideoProtocol
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.LinkedHashSet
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
            val orderer = UdpVideoFrameOrderer()
            val completedFrameIds = LinkedHashSet<Int>()
            var lastLossSignalNs = 0L
            var expectedSenderPort: Int? = null
            fun signalLossThrottled() {
                val now = System.nanoTime()
                if (now - lastLossSignalNs >= 300_000_000L) {
                    lastLossSignalNs = now
                    onLoss()
                }
            }
            fun deliverOrdered(frames: List<com.directcast.sender.stream.AssembledVideoFrame>) {
                frames.forEach { onFrame(it.ptsUs, it.flags, it.payload) }
            }
            try {
                val listening = DatagramSocket(port).apply { soTimeout = 10 }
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
                        if (completedFrameIds.contains(fragment.frameId) || !orderer.canAccept(fragment.frameId)) continue
                        val frame = assembler.accept(fragment)
                        if (frame != null) {
                            completedFrameIds.add(frame.frameId)
                            while (completedFrameIds.size > 16) {
                                val iterator = completedFrameIds.iterator()
                                if (iterator.hasNext()) { iterator.next(); iterator.remove() } else break
                            }
                            val ordered = orderer.offer(frame)
                            if (ordered.skippedGap) signalLossThrottled()
                            deliverOrdered(ordered.frames)
                        }
                    } catch (_: SocketTimeoutException) {
                        val flushed = orderer.flush()
                        if (flushed.skippedGap) signalLossThrottled()
                        deliverOrdered(flushed.frames)
                    }
                    if (assembler.expire() > 0) signalLossThrottled()
                    val flushed = orderer.flush()
                    if (flushed.skippedGap) signalLossThrottled()
                    deliverOrdered(flushed.frames)
                }
            } catch (_: Exception) {
                if (running.get()) signalLossThrottled()
            } finally {
                assembler.clear()
                orderer.clear()
                completedFrameIds.clear()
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
