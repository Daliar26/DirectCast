package com.directcast.receiver

import com.directcast.sender.stream.AssembledVideoFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UdpVideoFrameOrdererTest {
    private fun frame(id: Int) = AssembledVideoFrame(id, id.toLong() * 1000L, 0, byteArrayOf(id.toByte()))

    @Test
    fun reordersOneLateFrameWithoutDroppingIt() {
        val orderer = UdpVideoFrameOrderer(maxDelayMs = 12L)
        assertEquals(listOf(10), orderer.offer(frame(10), 1_000_000L).frames.map { it.frameId })
        assertTrue(orderer.offer(frame(12), 2_000_000L).frames.isEmpty())
        val ordered = orderer.offer(frame(11), 3_000_000L)
        assertEquals(listOf(11, 12), ordered.frames.map { it.frameId })
        assertFalse(ordered.skippedGap)
        assertEquals(0, orderer.pendingCount())
    }

    @Test
    fun skipsMissingFrameAfterShortDeadline() {
        val orderer = UdpVideoFrameOrderer(maxDelayMs = 12L)
        orderer.offer(frame(20), 1_000_000L)
        assertTrue(orderer.offer(frame(22), 2_000_000L).frames.isEmpty())
        val flushed = orderer.flush(20_000_000L)
        assertEquals(listOf(22), flushed.frames.map { it.frameId })
        assertTrue(flushed.skippedGap)
    }

    @Test
    fun rejectsLateFramesAndHandlesSequenceWrap() {
        val orderer = UdpVideoFrameOrderer()
        orderer.offer(frame(Int.MAX_VALUE), 1_000_000L)
        assertFalse(orderer.canAccept(Int.MAX_VALUE))
        assertTrue(orderer.canAccept(Int.MIN_VALUE))
        val next = orderer.offer(frame(Int.MIN_VALUE), 2_000_000L)
        assertEquals(listOf(Int.MIN_VALUE), next.frames.map { it.frameId })
    }

    @Test
    fun pendingBufferStaysBounded() {
        val orderer = UdpVideoFrameOrderer(maxPendingFrames = 2)
        orderer.offer(frame(1), 1_000_000L)
        orderer.offer(frame(3), 2_000_000L)
        val secondFuture = orderer.offer(frame(4), 3_000_000L)
        assertTrue(secondFuture.frames.isNotEmpty())
        assertTrue(orderer.pendingCount() <= 2)
        assertTrue(orderer.pendingByteCount() <= 16 * 1024 * 1024)
    }
}
