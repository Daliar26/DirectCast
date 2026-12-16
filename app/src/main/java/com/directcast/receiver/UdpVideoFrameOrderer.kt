package com.directcast.receiver

import com.directcast.sender.stream.AssembledVideoFrame
import com.directcast.sender.stream.UdpVideoProtocol
import java.util.LinkedHashMap

data class OrderedVideoFrames(
    val frames: List<AssembledVideoFrame>,
    val skippedGap: Boolean = false
)

/** Very small bounded reorder window; missing frames are skipped after a short deadline. */
class UdpVideoFrameOrderer(
    private val maxPendingFrames: Int = 3,
    private val maxPendingBytes: Int = 16 * 1024 * 1024,
    private val maxDelayMs: Long = 12L
) {
    private data class Entry(val frame: AssembledVideoFrame, val arrivedAtNs: Long)

    private val pending = LinkedHashMap<Int, Entry>()
    private var nextExpectedFrameId: Int? = null
    private var pendingBytes = 0

    @Synchronized
    fun canAccept(frameId: Int): Boolean {
        val expected = nextExpectedFrameId ?: return true
        return frameId == expected || UdpVideoProtocol.isNewerFrameId(frameId, expected)
    }

    @Synchronized
    fun offer(frame: AssembledVideoFrame, nowNs: Long = System.nanoTime()): OrderedVideoFrames {
        val output = ArrayList<AssembledVideoFrame>()
        var skippedGap = false
        var expected = nextExpectedFrameId
        if (expected == null) {
            nextExpectedFrameId = frame.frameId + 1
            output.add(frame)
            return OrderedVideoFrames(output)
        }
        if (frame.frameId == expected) {
            output.add(frame)
            nextExpectedFrameId = frame.frameId + 1
            drainContiguous(output)
            return OrderedVideoFrames(output)
        }
        if (!UdpVideoProtocol.isNewerFrameId(frame.frameId, expected) || pending.containsKey(frame.frameId)) {
            return OrderedVideoFrames(emptyList())
        }

        val maxFrames = maxPendingFrames.coerceAtLeast(1)
        while (pending.isNotEmpty() &&
            (pending.size >= maxFrames || pendingBytes + frame.payload.size > maxPendingBytes)) {
            val flushed = flushNearest()
            output.addAll(flushed.frames)
            skippedGap = skippedGap || flushed.skippedGap
        }

        expected = nextExpectedFrameId
        if (expected == null || frame.frameId == expected) {
            output.add(frame)
            nextExpectedFrameId = frame.frameId + 1
            drainContiguous(output)
            return OrderedVideoFrames(output, skippedGap)
        }
        if (!UdpVideoProtocol.isNewerFrameId(frame.frameId, expected)) {
            return OrderedVideoFrames(output, skippedGap)
        }
        if (frame.payload.size > maxPendingBytes) {
            output.add(frame)
            nextExpectedFrameId = frame.frameId + 1
            drainContiguous(output)
            return OrderedVideoFrames(output, true)
        }

        pending[frame.frameId] = Entry(frame, nowNs)
        pendingBytes += frame.payload.size
        if (pending.size >= maxFrames) {
            val flushed = flushNearest()
            output.addAll(flushed.frames)
            skippedGap = skippedGap || flushed.skippedGap
        }
        return OrderedVideoFrames(output, skippedGap)
    }

    @Synchronized
    fun flush(nowNs: Long = System.nanoTime()): OrderedVideoFrames {
        if (pending.isEmpty()) return OrderedVideoFrames(emptyList())
        val oldest = pending.values.minOf { it.arrivedAtNs }
        if (nowNs - oldest < maxDelayMs * 1_000_000L && pending.size < maxPendingFrames.coerceAtLeast(1)) {
            return OrderedVideoFrames(emptyList())
        }
        return flushNearest()
    }

    private fun flushNearest(): OrderedVideoFrames {
        val expected = nextExpectedFrameId ?: return OrderedVideoFrames(emptyList())
        val nearest = pending.values
            .filter { UdpVideoProtocol.isNewerFrameId(it.frame.frameId, expected) }
            .minByOrNull { it.frame.frameId - expected }
            ?: return OrderedVideoFrames(emptyList())
        pending.remove(nearest.frame.frameId)
        pendingBytes = (pendingBytes - nearest.frame.payload.size).coerceAtLeast(0)
        val output = ArrayList<AssembledVideoFrame>()
        output.add(nearest.frame)
        nextExpectedFrameId = nearest.frame.frameId + 1
        drainContiguous(output)
        return OrderedVideoFrames(output, skippedGap = nearest.frame.frameId != expected)
    }

    private fun drainContiguous(output: MutableList<AssembledVideoFrame>) {
        while (true) {
            val expected = nextExpectedFrameId ?: return
            val entry = pending.remove(expected) ?: return
            pendingBytes = (pendingBytes - entry.frame.payload.size).coerceAtLeast(0)
            output.add(entry.frame)
            nextExpectedFrameId = expected + 1
        }
    }

    @Synchronized
    fun clear() {
        pending.clear()
        pendingBytes = 0
        nextExpectedFrameId = null
    }

    @Synchronized fun pendingCount(): Int = pending.size
    @Synchronized fun pendingByteCount(): Int = pendingBytes
}
