package com.directcast.sender.stream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UdpVideoProtocolTest {
    @Test
    fun fragmentsAndReassemblesOutOfOrder() {
        val payload = ByteArray(5000) { (it % 251).toByte() }
        val packets = UdpVideoProtocol.fragment(42, 123456L, 1, payload)
        assertTrue(packets.all { it.size <= UdpVideoProtocol.MAX_DATAGRAM_BYTES })
        val streamed = mutableListOf<ByteArray>()
        val streamedBytes = UdpVideoProtocol.forEachFragment(42, 123456L, 1, payload) { streamed.add(it) }
        assertEquals(packets.sumOf { it.size }, streamedBytes)
        assertEquals(packets.size, streamed.size)
        packets.indices.forEach { assertArrayEquals(packets[it], streamed[it]) }

        val assembler = UdpVideoFrameAssembler()
        var assembled: AssembledVideoFrame? = null
        packets.reversed().forEach { packet ->
            val fragment = UdpVideoProtocol.parse(packet)
            assertNotNull(fragment)
            assembled = assembler.accept(fragment!!) ?: assembled
        }
        assertNotNull(assembled)
        assertEquals(42, assembled!!.frameId)
        assertEquals(123456L, assembled!!.ptsUs)
        assertEquals(1, assembled!!.flags)
        assertArrayEquals(payload, assembled!!.payload)
        assertEquals(0, assembler.pendingByteCount())
    }

    @Test
    fun xorFecRecoversOneLostDatagramInAFullGroup() {
        val payload = ByteArray(UdpVideoProtocol.MAX_FRAGMENT_BYTES * UdpVideoProtocol.FEC_GROUP_SIZE) { (it % 239).toByte() }
        val packets = UdpVideoProtocol.fragment(77, 500L, 1, payload)
        assertEquals(UdpVideoProtocol.FEC_GROUP_SIZE + 1, packets.size)
        val assembler = UdpVideoFrameAssembler()
        var assembled: AssembledVideoFrame? = null
        packets.forEachIndexed { index, packet ->
            if (index != 3) {
                val fragment = UdpVideoProtocol.parse(packet)
                assertNotNull(fragment)
                assembled = assembler.accept(fragment!!) ?: assembled
            }
        }
        assertNotNull(assembled)
        assertArrayEquals(payload, assembled!!.payload)
        assertEquals(1, assembled!!.flags)
        assertEquals(0, assembler.pendingByteCount())
    }

    @Test
    fun xorFecDoesNotPretendToRecoverTwoLostDatagrams() {
        val payload = ByteArray(UdpVideoProtocol.MAX_FRAGMENT_BYTES * UdpVideoProtocol.FEC_GROUP_SIZE) { 11 }
        val packets = UdpVideoProtocol.fragment(78, 600L, 0, payload)
        val assembler = UdpVideoFrameAssembler()
        var assembled: AssembledVideoFrame? = null
        packets.forEachIndexed { index, packet ->
            if (index != 1 && index != 6) {
                val fragment = UdpVideoProtocol.parse(packet)
                assertNotNull(fragment)
                assembled = assembler.accept(fragment!!) ?: assembled
            }
        }
        assertNull(assembled)
        assertEquals(1, assembler.pendingCount())
        assertTrue(assembler.pendingByteCount() > 0)
    }

    @Test
    fun malformedDatagramsAndUnknownFlagsAreRejected() {
        assertNull(UdpVideoProtocol.parse(byteArrayOf(1, 2, 3)))
        val valid = UdpVideoProtocol.fragment(1, 1L, 0, byteArrayOf(9))[0]
        valid[0] = 0
        assertNull(UdpVideoProtocol.parse(valid))
        val badFlags = UdpVideoProtocol.fragment(2, 2L, 0, byteArrayOf(9))[0]
        badFlags[16] = 8
        assertNull(UdpVideoProtocol.parse(badFlags))
    }

    @Test
    fun sequenceComparisonDropsLateFramesAndHandlesWrap() {
        assertTrue(UdpVideoProtocol.isNewerFrameId(101, 100))
        assertFalse(UdpVideoProtocol.isNewerFrameId(99, 100))
        assertFalse(UdpVideoProtocol.isNewerFrameId(100, 100))
        assertTrue(UdpVideoProtocol.isNewerFrameId(Int.MIN_VALUE, Int.MAX_VALUE))
    }

    @Test
    fun incompleteFramesExpireInsteadOfBlockingLaterFrames() {
        val packets = UdpVideoProtocol.fragment(7, 100L, 0, ByteArray(3000) { 4 })
        val first = UdpVideoProtocol.parse(packets.first())!!
        val assembler = UdpVideoFrameAssembler(maxFrameAgeMs = 10L)
        assertNull(assembler.accept(first, nowNs = 1_000_000L))
        assertEquals(1, assembler.pendingCount())
        assertEquals(1, assembler.expire(nowNs = 20_000_000L))
        assertEquals(0, assembler.pendingCount())
        assertEquals(0, assembler.pendingByteCount())
    }

    @Test
    fun rejectsInconsistentFragmentsForSameFrame() {
        val packets = UdpVideoProtocol.fragment(9, 200L, 0, ByteArray(3000) { 5 })
        val assembler = UdpVideoFrameAssembler()
        assertNull(assembler.accept(UdpVideoProtocol.parse(packets[0])!!))
        val wrong = UdpVideoProtocol.parse(packets[1])!!.copy(ptsUs = 999L)
        assertNull(assembler.accept(wrong))
        assertEquals(0, assembler.pendingCount())
        assertEquals(0, assembler.pendingByteCount())
    }

    @Test
    fun aggregatePendingMemoryIsBounded() {
        val packets = UdpVideoProtocol.fragment(11, 300L, 0, ByteArray(3000) { 7 })
        val assembler = UdpVideoFrameAssembler(maxPendingBytes = 1000)
        assertNull(assembler.accept(UdpVideoProtocol.parse(packets[0])!!))
        assertEquals(0, assembler.pendingCount())
        assertEquals(0, assembler.pendingByteCount())
    }
}
