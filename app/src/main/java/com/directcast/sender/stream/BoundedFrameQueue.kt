package com.directcast.sender.stream

import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class BoundedFrameQueue(
    private val maxFrames: Int = 4,
    private val maxFrameAgeMs: Long = 120L,
    private val idrDropThreshold: Int = 2
) {
    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val queue = ArrayDeque<EncodedPacket>(maxFrames.coerceAtLeast(1))
    private val droppedCount = AtomicLong(0L)
    private var consecutiveDrops = 0
    private var idrRequestedFlag = false
    private var latestConfig: EncodedPacket? = null
    private var configPending = false

    fun offer(packet: EncodedPacket): Boolean = lock.withLock {
        if (packet.isConfig) {
            latestConfig = packet
            configPending = true
            notEmpty.signal()
            return true
        }

        if (packet.isKeyFrame) {
            val removed = queue.size
            if (removed > 0) {
                queue.clear()
                droppedCount.addAndGet(removed.toLong())
            }
            consecutiveDrops = 0
        } else {
            val nowNs = System.nanoTime()
            val maxAgeNs = TimeUnit.MILLISECONDS.toNanos(maxFrameAgeMs)
            val iter = queue.iterator()
            while (iter.hasNext()) {
                val item = iter.next()
                if (nowNs - item.capturedAtNs > maxAgeNs) {
                    iter.remove()
                    droppedCount.incrementAndGet()
                    consecutiveDrops++
                }
            }
        }

        while (queue.size >= maxFrames.coerceAtLeast(1)) {
            queue.pollFirst()
            droppedCount.incrementAndGet()
            consecutiveDrops++
        }
        if (consecutiveDrops >= idrDropThreshold) {
            idrRequestedFlag = true
            consecutiveDrops = 0
        }
        queue.addLast(packet)
        notEmpty.signal()
        true
    }

    fun poll(timeoutMs: Long = 50L): EncodedPacket? = lock.withLock {
        if (configPending) {
            configPending = false
            return latestConfig
        }
        if (queue.isEmpty()) notEmpty.await(timeoutMs, TimeUnit.MILLISECONDS)
        if (configPending) {
            configPending = false
            return latestConfig
        }
        val packet = queue.pollFirst() ?: return null
        val ageMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - packet.capturedAtNs)
        if (!packet.isKeyFrame && ageMs > maxFrameAgeMs) {
            droppedCount.incrementAndGet()
            consecutiveDrops++
            if (consecutiveDrops >= idrDropThreshold) {
                idrRequestedFlag = true
                consecutiveDrops = 0
            }
            return null
        }
        packet
    }

    fun consumeIdrRequest(): Boolean = lock.withLock {
        val requested = idrRequestedFlag
        idrRequestedFlag = false
        requested
    }

    fun size(): Int = lock.withLock { queue.size + if (configPending) 1 else 0 }
    fun totalDropped(): Long = droppedCount.get()

    fun clear() = lock.withLock {
        queue.clear()
        latestConfig = null
        configPending = false
        consecutiveDrops = 0
        idrRequestedFlag = false
        notEmpty.signalAll()
    }
}
