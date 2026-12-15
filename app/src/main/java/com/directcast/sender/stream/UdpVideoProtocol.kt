package com.directcast.sender.stream

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.LinkedHashMap

data class AssembledVideoFrame(val frameId: Int, val ptsUs: Long, val flags: Int, val payload: ByteArray)
data class VideoFragment(val frameId: Int, val ptsUs: Long, val flags: Int, val index: Int, val count: Int, val payload: ByteArray)

/** Small MTU-safe UDP framing for low-latency H.264 frames. */
object UdpVideoProtocol {
    const val MAGIC = 0x44435631 // "DCV1"
    const val HEADER_BYTES = 21
    const val MAX_DATAGRAM_BYTES = 1200
    const val MAX_FRAGMENT_BYTES = MAX_DATAGRAM_BYTES - HEADER_BYTES
    const val MAX_FRAME_BYTES = 16 * 1024 * 1024
    const val MAX_FRAGMENTS = (MAX_FRAME_BYTES + MAX_FRAGMENT_BYTES - 1) / MAX_FRAGMENT_BYTES

    /** Sequence comparison remains valid across signed Int wrap for nearby frame IDs. */
    fun isNewerFrameId(candidate: Int, previous: Int): Boolean = (candidate - previous) > 0

    fun forEachFragment(frameId: Int, ptsUs: Long, flags: Int, payload: ByteArray, send: (ByteArray) -> Unit): Int {
        require(payload.isNotEmpty()) { "Empty video frame" }
        require(payload.size <= MAX_FRAME_BYTES) { "Video frame is too large" }
        require((flags and 0xfc) == 0) { "Unknown video flags" }
        val count = (payload.size + MAX_FRAGMENT_BYTES - 1) / MAX_FRAGMENT_BYTES
        var totalBytes = 0
        for (index in 0 until count) {
            val start = index * MAX_FRAGMENT_BYTES
            val length = minOf(MAX_FRAGMENT_BYTES, payload.size - start)
            val datagram = ByteBuffer.allocate(HEADER_BYTES + length).order(ByteOrder.BIG_ENDIAN)
                .putInt(MAGIC).putInt(frameId).putLong(ptsUs).put(flags.toByte())
                .putShort(index.toShort()).putShort(count.toShort())
                .put(payload, start, length).array()
            send(datagram)
            totalBytes += datagram.size
        }
        return totalBytes
    }

    fun fragment(frameId: Int, ptsUs: Long, flags: Int, payload: ByteArray): List<ByteArray> {
        val result = ArrayList<ByteArray>()
        forEachFragment(frameId, ptsUs, flags, payload) { result.add(it) }
        return result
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
            if (count !in 1..MAX_FRAGMENTS || index !in 0 until count || (flags and 0xfc) != 0) return null
            val payload = ByteArray(input.remaining())
            input.get(payload)
            VideoFragment(frameId, ptsUs, flags, index, count, payload)
        } catch (_: Exception) { null }
    }
}

/** Bounded, timeout-based reassembly. Incomplete frames are discarded, never awaited. */
class UdpVideoFrameAssembler(
    private val maxPendingFrames: Int = 8,
    private val maxFrameAgeMs: Long = 150L,
    private val maxPendingBytes: Int = 24 * 1024 * 1024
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
    private var pendingBytes = 0

    @Synchronized
    fun accept(fragment: VideoFragment, nowNs: Long = System.nanoTime()): AssembledVideoFrame? {
        expire(nowNs)
        var frame = pending[fragment.frameId]
        if (frame == null) {
            while (pending.size >= maxPendingFrames.coerceAtLeast(1)) removeOldest()
            frame = PartialFrame(fragment.ptsUs, fragment.flags, arrayOfNulls(fragment.count), nowNs)
            pending[fragment.frameId] = frame
        }
        if (frame.ptsUs != fragment.ptsUs || frame.flags != fragment.flags || frame.fragments.size != fragment.count) {
            removeFrame(fragment.frameId)
            return null
        }
        if (fragment.index !in frame.fragments.indices || frame.fragments[fragment.index] != null) return null
        if (frame.receivedBytes + fragment.payload.size > UdpVideoProtocol.MAX_FRAME_BYTES ||
            pendingBytes + fragment.payload.size > maxPendingBytes) {
            removeFrame(fragment.frameId)
            return null
        }
        frame.fragments[fragment.index] = fragment.payload
        frame.receivedBytes += fragment.payload.size
        pendingBytes += fragment.payload.size
        frame.receivedCount++
        if (frame.receivedCount != frame.fragments.size) return null

        val combined = ByteArray(frame.receivedBytes)
        var offset = 0
        for (part in frame.fragments) {
            val bytes = part ?: run { removeFrame(fragment.frameId); return null }
            bytes.copyInto(combined, offset)
            offset += bytes.size
        }
        removeFrame(fragment.frameId)
        return AssembledVideoFrame(fragment.frameId, frame.ptsUs, frame.flags, combined)
    }

    private fun removeFrame(id: Int) {
        val removed = pending.remove(id) ?: return
        pendingBytes = (pendingBytes - removed.receivedBytes).coerceAtLeast(0)
    }

    private fun removeOldest() {
        val first = pending.entries.iterator()
        if (first.hasNext()) {
            val entry = first.next()
            pendingBytes = (pendingBytes - entry.value.receivedBytes).coerceAtLeast(0)
            first.remove()
        }
    }

    @Synchronized
    fun expire(nowNs: Long = System.nanoTime()): Int {
        val expired = pending.entries.filter { nowNs - it.value.createdAtNs > maxFrameAgeMs * 1_000_000L }.map { it.key }
        expired.forEach { removeFrame(it) }
        return expired.size
    }

    @Synchronized fun clear() { pending.clear(); pendingBytes = 0 }
    @Synchronized fun pendingCount(): Int = pending.size
    @Synchronized fun pendingByteCount(): Int = pendingBytes
}
