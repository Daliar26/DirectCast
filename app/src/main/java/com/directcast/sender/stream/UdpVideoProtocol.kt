package com.directcast.sender.stream

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.LinkedHashMap

data class AssembledVideoFrame(val frameId: Int, val ptsUs: Long, val flags: Int, val payload: ByteArray)
data class VideoFragment(val frameId: Int, val ptsUs: Long, val flags: Int, val index: Int, val count: Int, val payload: ByteArray)

/** MTU-safe UDP framing with one XOR parity datagram per complete group of eight data fragments. */
object UdpVideoProtocol {
    const val MAGIC = 0x44435631 // "DCV1"
    const val HEADER_BYTES = 21
    const val MAX_DATAGRAM_BYTES = 1200
    const val MAX_FRAGMENT_BYTES = MAX_DATAGRAM_BYTES - HEADER_BYTES
    const val MAX_FRAME_BYTES = 16 * 1024 * 1024
    const val MAX_FRAGMENTS = (MAX_FRAME_BYTES + MAX_FRAGMENT_BYTES - 1) / MAX_FRAGMENT_BYTES
    const val PARITY_FLAG = 4
    const val FEC_GROUP_SIZE = 8

    fun isNewerFrameId(candidate: Int, previous: Int): Boolean = (candidate - previous) > 0

    private fun makeDatagram(frameId: Int, ptsUs: Long, flags: Int, index: Int, count: Int, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(HEADER_BYTES + payload.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(MAGIC).putInt(frameId).putLong(ptsUs).put(flags.toByte())
            .putShort(index.toShort()).putShort(count.toShort()).put(payload).array()

    fun forEachFragment(frameId: Int, ptsUs: Long, flags: Int, payload: ByteArray, send: (ByteArray) -> Unit): Int {
        require(payload.isNotEmpty()) { "Empty video frame" }
        require(payload.size <= MAX_FRAME_BYTES) { "Video frame is too large" }
        require((flags and 0xfc) == 0) { "Unknown video flags" }
        val count = (payload.size + MAX_FRAGMENT_BYTES - 1) / MAX_FRAGMENT_BYTES
        var totalBytes = 0
        var groupStart = 0
        while (groupStart < count) {
            val groupEnd = minOf(groupStart + FEC_GROUP_SIZE, count)
            val fullGroup = groupEnd - groupStart == FEC_GROUP_SIZE &&
                (groupStart until groupEnd).all { payload.size - it * MAX_FRAGMENT_BYTES >= MAX_FRAGMENT_BYTES }
            val parity = if (fullGroup) ByteArray(MAX_FRAGMENT_BYTES) else null
            for (index in groupStart until groupEnd) {
                val start = index * MAX_FRAGMENT_BYTES
                val length = minOf(MAX_FRAGMENT_BYTES, payload.size - start)
                val part = payload.copyOfRange(start, start + length)
                val datagram = makeDatagram(frameId, ptsUs, flags, index, count, part)
                send(datagram)
                totalBytes += datagram.size
                if (parity != null) {
                    for (i in part.indices) parity[i] = (parity[i].toInt() xor part[i].toInt()).toByte()
                }
            }
            if (parity != null) {
                val parityPacket = makeDatagram(frameId, ptsUs, flags or PARITY_FLAG, groupStart, count, parity)
                send(parityPacket)
                totalBytes += parityPacket.size
            }
            groupStart = groupEnd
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
            if (count !in 1..MAX_FRAGMENTS || (flags and 0xf8) != 0) return null
            val payload = ByteArray(input.remaining())
            input.get(payload)
            val parity = (flags and PARITY_FLAG) != 0
            if (parity) {
                if (index % FEC_GROUP_SIZE != 0 || index + FEC_GROUP_SIZE > count ||
                    payload.size != MAX_FRAGMENT_BYTES) return null
            } else if (index !in 0 until count || payload.size > MAX_FRAGMENT_BYTES) return null
            VideoFragment(frameId, ptsUs, flags, index, count, payload)
        } catch (_: Exception) { null }
    }
}

/** Bounded, timeout-based reassembly with single-datagram XOR recovery. */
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
        val parity: MutableMap<Int, ByteArray> = HashMap(),
        var receivedBytes: Int = 0,
        var receivedCount: Int = 0,
        var bufferedBytes: Int = 0
    )

    private val pending = LinkedHashMap<Int, PartialFrame>()
    private var pendingBytes = 0

    @Synchronized
    fun accept(fragment: VideoFragment, nowNs: Long = System.nanoTime()): AssembledVideoFrame? {
        expire(nowNs)
        val isParity = (fragment.flags and UdpVideoProtocol.PARITY_FLAG) != 0
        val baseFlags = fragment.flags and 0x03
        var frame = pending[fragment.frameId]
        if (frame == null) {
            while (pending.size >= maxPendingFrames.coerceAtLeast(1)) removeOldest()
            frame = PartialFrame(fragment.ptsUs, baseFlags, arrayOfNulls(fragment.count), nowNs)
            pending[fragment.frameId] = frame
        }
        if (frame.ptsUs != fragment.ptsUs || frame.flags != baseFlags || frame.fragments.size != fragment.count) {
            removeFrame(fragment.frameId)
            return null
        }

        if (isParity) {
            val groupStart = fragment.index
            if (groupStart % UdpVideoProtocol.FEC_GROUP_SIZE != 0 ||
                groupStart + UdpVideoProtocol.FEC_GROUP_SIZE > frame.fragments.size ||
                fragment.payload.size != UdpVideoProtocol.MAX_FRAGMENT_BYTES ||
                frame.parity.containsKey(groupStart)) return null
            if (pendingBytes + fragment.payload.size > maxPendingBytes) {
                removeFrame(fragment.frameId)
                return null
            }
            frame.parity[groupStart] = fragment.payload
            frame.bufferedBytes += fragment.payload.size
            pendingBytes += fragment.payload.size
            recoverGroup(frame, groupStart)
        } else {
            if (fragment.index !in frame.fragments.indices || frame.fragments[fragment.index] != null ||
                fragment.payload.isEmpty() || fragment.payload.size > UdpVideoProtocol.MAX_FRAGMENT_BYTES) return null
            if (frame.receivedBytes + fragment.payload.size > UdpVideoProtocol.MAX_FRAME_BYTES ||
                pendingBytes + fragment.payload.size > maxPendingBytes) {
                removeFrame(fragment.frameId)
                return null
            }
            frame.fragments[fragment.index] = fragment.payload
            frame.receivedBytes += fragment.payload.size
            frame.receivedCount++
            frame.bufferedBytes += fragment.payload.size
            pendingBytes += fragment.payload.size
            val groupStart = (fragment.index / UdpVideoProtocol.FEC_GROUP_SIZE) * UdpVideoProtocol.FEC_GROUP_SIZE
            recoverGroup(frame, groupStart)
        }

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

    private fun recoverGroup(frame: PartialFrame, groupStart: Int) {
        val parity = frame.parity[groupStart] ?: return
        val groupEnd = groupStart + UdpVideoProtocol.FEC_GROUP_SIZE
        val missing = (groupStart until groupEnd).filter { frame.fragments[it] == null }
        when (missing.size) {
            0 -> {
                frame.parity.remove(groupStart)
                frame.bufferedBytes -= parity.size
                pendingBytes -= parity.size
            }
            1 -> {
                val missingIndex = missing[0]
                val recovered = parity.copyOf()
                for (index in groupStart until groupEnd) {
                    if (index == missingIndex) continue
                    val part = frame.fragments[index] ?: return
                    if (part.size != UdpVideoProtocol.MAX_FRAGMENT_BYTES) return
                    for (i in recovered.indices) {
                        recovered[i] = (recovered[i].toInt() xor part[i].toInt()).toByte()
                    }
                }
                frame.fragments[missingIndex] = recovered
                frame.receivedBytes += recovered.size
                frame.receivedCount++
                // Replace the parity buffer with the recovered data buffer; aggregate bytes stay constant.
                frame.parity.remove(groupStart)
            }
            else -> Unit
        }
    }

    private fun removeFrame(id: Int) {
        val removed = pending.remove(id) ?: return
        pendingBytes = (pendingBytes - removed.bufferedBytes).coerceAtLeast(0)
    }

    private fun removeOldest() {
        val first = pending.entries.iterator()
        if (first.hasNext()) {
            val entry = first.next()
            pendingBytes = (pendingBytes - entry.value.bufferedBytes).coerceAtLeast(0)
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
