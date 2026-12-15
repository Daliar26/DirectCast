package com.directcast.sender.stream

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.LinkedHashMap

data class AssembledVideoFrame(
    val frameId: Int,
    val ptsUs: Long,
    val flags: Int,
    val payload: ByteArray
)

data class VideoFragment(
    val frameId: Int,
    val ptsUs: Long,
    val flags: Int,
    val index: Int,
    val count: Int,
    val payload: ByteArray
)

/**
 * Small MTU-safe UDP framing for low-latency H.264 frames.
 * A damaged/incomplete frame is discarded as a whole; callers should request an IDR.
 */
object UdpVideoProtocol {
    const val MAGIC = 0x44435631 // "DCV1"
    const val HEADER_BYTES = 21
    const val MAX_DATAGRAM_BYTES = 1200
    const val MAX_FRAGMENT_BYTES = MAX_DATAGRAM_BYTES - HEADER_BYTES
    const val MAX_FRAME_BYTES = 16 * 1024 * 1024
    const val MAX_FRAGMENTS = (MAX_FRAME_BYTES + MAX_FRAGMENT_BYTES - 1) / MAX_FRAGMENT_BYTES

    fun fragment(frameId: Int, ptsUs: Long, flags: Int, payload: ByteArray): List<ByteArray> {
        require(payload.isNotEmpty()) { "Empty video frame" }
        require(payload.size <= MAX_FRAME_BYTES) { "Video frame is too large" }
        val count = (payload.size + MAX_FRAGMENT_BYTES - 1) / MAX_FRAGMENT_BYTES
        return List(count) { index ->
            val start = index * MAX_FRAGMENT_BYTES
            val length = minOf(MAX_FRAGMENT_BYTES, payload.size - start)
            ByteBuffer.allocate(HEADER_BYTES + length).order(ByteOrder.BIG_ENDIAN)
                .putInt(MAGIC)
                .putInt(frameId)
                .putLong(ptsUs)
                .put(flags.toByte())
                .putShort(index.toShort())
                .putShort(count.toShort())
                .put(payload, start, length)
                .array()
        }
    }

    fun parse(datagram: ByteArray, length: Int = datagram.size): VideoFragment? {
        if (length !in (HEADER_BYTES + 1)..MAX_DATAGRAM_BYTES || length > datagram.size) return null
        return try {
            val input = ByteBuffer.wrap(datagram, 0, length).order(ByteOrder.BIG_ENDIAN)
            if (input.int != MAGIC) return null
            val frameId = input.int
            val ptsUs = input.long
            val flags = input.get().toInt() and 0xff
            val index = input.short.toInt() and 0xffff
            val count = input.short.toInt() and 0xffff
            if (count !in 1..MAX_FRAGMENTS || index !in 0 until count) return null
            val payload = ByteArray(input.remaining())
            input.get(payload)
            VideoFragment(frameId, ptsUs, flags, index, count, payload)
        } catch (_: Exception) {
            null
        }
    }
}

/** Bounded, timeout-based reassembly. It never waits for a missing UDP fragment. */
class UdpVideoFrameAssembler(
    private val maxPendingFrames: Int = 8,
    private val maxFrameAgeMs: Long = 150L
) {
    private data class PartialFrame(
        val ptsUs: Long,
        val flags: Int,
        val fragments: Array<ByteArray?>,
        val createdAtNs: Long,
        var receivedBytes: Int = 0,
        var receivedCount: Int = 0
    )

    private val pending = LinkedHashMap<Int, PartialFrame>()

    @Synchronized
    fun accept(fragment: VideoFragment, nowNs: Long = System.nanoTime()): AssembledVideoFrame? {
        expire(nowNs)
        var frame = pending[fragment.frameId]
        if (frame == null) {
            while (pending.size >= maxPendingFrames.coerceAtLeast(1)) {
                val oldest = pending.entries.iterator()
                if (oldest.hasNext()) { oldest.next(); oldest.remove() } else break
            }
            frame = PartialFrame(fragment.ptsUs, fragment.flags, arrayOfNulls(fragment.count), nowNs)
            pending[fragment.frameId] = frame
        }
        if (frame.ptsUs != fragment.ptsUs || frame.flags != fragment.flags ||
            frame.fragments.size != fragment.count) {
            pending.remove(fragment.frameId)
            return null
        }
        if (frame.fragments[fragment.index] != null) return null
        if (frame.receivedBytes + fragment.payload.size > UdpVideoProtocol.MAX_FRAME_BYTES) {
            pending.remove(fragment.frameId)
            return null
        }
        frame.fragments[fragment.index] = fragment.payload
        frame.receivedBytes += fragment.payload.size
        frame.receivedCount++
        if (frame.receivedCount != frame.fragments.size) return null

        val combined = ByteArray(frame.receivedBytes)
        var offset = 0
        frame.fragments.forEach { part ->
            val bytes = part ?: return null
            bytes.copyInto(combined, offset)
            offset += bytes.size
        }
        pending.remove(fragment.frameId)
        return AssembledVideoFrame(fragment.frameId, frame.ptsUs, frame.flags, combined)
    }

    @Synchronized
    fun expire(nowNs: Long = System.nanoTime()): Int {
        val maxAgeNs = maxFrameAgeMs * 1_000_000L
        val iterator = pending.values.iterator()
        var removed = 0
        while (iterator.hasNext()) {
            if (nowNs - iterator.next().createdAtNs > maxAgeNs) {
                iterator.remove()
                removed++
            }
        }
        return removed
    }

    @Synchronized
    fun clear() { pending.clear() }

    @Synchronized
    fun pendingCount(): Int = pending.size
}
