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
    private val queue = ArrayDeque<EncodedPacket>(maxFrames + 2)

    private val droppedCount = AtomicLong(0L)
    private var consecutiveDrops = 0
    private var idrRequestedFlag = false

    fun offer(packet: EncodedPacket): Boolean {
        lock.withLock {
            if (packet.isConfig) {
                queue.addFirst(packet)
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
                queue.addLast(packet)
                notEmpty.signal()
                return true
            }

            val nowNs = System.nanoTime()
            val maxAgeNs = TimeUnit.MILLISECONDS.toNanos(maxFrameAgeMs)
            val iter = queue.iterator()
            while (iter.hasNext()) {
                val item = iter.next()
                if (!item.isConfig && !item.isKeyFrame && (nowNs - item.capturedAtNs) > maxAgeNs) {
                    iter.remove()
                    droppedCount.incrementAndGet()
                    consecutiveDrops++
                }
            }

            while (queue.size >= maxFrames) {
                val oldest = queue.pollFirst() ?: break
                if (oldest.isConfig) {
                    queue.addFirst(oldest)
                    break
                }
                droppedCount.incrementAndGet()
                consecutiveDrops++
            }

            if (consecutiveDrops >= idrDropThreshold) {
                idrRequestedFlag = true
                consecutiveDrops = 0
            }

            queue.addLast(packet)
            notEmpty.signal()
            return true
        }
    }

    fun poll(timeoutMs: Long = 50L): EncodedPacket? {
        lock.withLock {
            if (queue.isEmpty()) {
                notEmpty.await(timeoutMs, TimeUnit.MILLISECONDS)
            }
            val pkt = queue.pollFirst() ?: return null
            val ageMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pkt.capturedAtNs)
            if (!pkt.isConfig && !pkt.isKeyFrame && ageMs > maxFrameAgeMs) {
                droppedCount.incrementAndGet()
                consecutiveDrops++
                if (consecutiveDrops >= idrDropThreshold) {
                    idrRequestedFlag = true
                    consecutiveDrops = 0
                }
                return null
            }
            return pkt
        }
    }

    fun consumeIdrRequest(): Boolean {
        lock.withLock {
            val req = idrRequestedFlag
            idrRequestedFlag = false
            return req
        }
    }

    fun size(): Int = lock.withLock { queue.size }

    fun totalDropped(): Long = droppedCount.get()

    fun clear() {
        lock.withLock {
            queue.clear()
            consecutiveDrops = 0
            idrRequestedFlag = false
            notEmpty.signalAll()
        }
    }
}
