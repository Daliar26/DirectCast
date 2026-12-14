package com.directcast.sender.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BoundedFrameQueueTest {
    private fun packet(key: Boolean, config: Boolean = false, ageNs: Long = System.nanoTime()) =
        EncodedPacket(ptsUs = 1L, isKeyFrame = key, isConfig = config, capturedAtNs = ageNs, payload = byteArrayOf(1, 2, 3))

    @Test
    fun keyFrameDiscardsQueuedDeltas() {
        val queue = BoundedFrameQueue(maxFrames = 4, maxFrameAgeMs = 1000)
        queue.offer(packet(false))
        queue.offer(packet(false))
        queue.offer(packet(true))
        assertEquals(1, queue.size())
        assertTrue(queue.poll()!!.isKeyFrame)
        assertEquals(2L, queue.totalDropped())
    }

    @Test
    fun codecConfigurationIsDeliveredBeforeFrames() {
        val queue = BoundedFrameQueue(maxFrames = 4, maxFrameAgeMs = 1000)
        queue.offer(packet(false))
        queue.offer(packet(false, config = true))
        assertTrue(queue.poll()!!.isConfig)
        assertEquals(1, queue.size())
    }

    @Test
    fun expiredDeltaFramesAreDropped() {
        val queue = BoundedFrameQueue(maxFrames = 4, maxFrameAgeMs = 1)
        queue.offer(packet(false, ageNs = System.nanoTime() - 10_000_000L))
        assertEquals(null, queue.poll())
        assertEquals(1L, queue.totalDropped())
    }
}
