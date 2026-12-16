package com.directcast.sender.stream

import org.junit.Assert.assertEquals
import org.junit.Test

class AdaptiveBitrateControllerTest {
    @Test
    fun receiverLossReducesBitrateAndHonorsAdjustmentInterval() {
        val controller = AdaptiveBitrateController(initialBitrateBps = 4_000_000)
        controller.onNetworkLoss(codec = null, nowMs = 1_000L)
        assertEquals(3_000_000, controller.currentBitrateBps)

        // Loss feedback inside the adjustment interval is rate-limited.
        controller.onNetworkLoss(codec = null, nowMs = 1_100L)
        assertEquals(3_000_000, controller.currentBitrateBps)

        controller.onNetworkLoss(codec = null, nowMs = 1_400L)
        assertEquals(2_250_000, controller.currentBitrateBps)
    }

    @Test
    fun receiverLossNeverReducesBitrateBelowConfiguredMinimum() {
        val controller = AdaptiveBitrateController(
            minBitrateBps = 1_200_000,
            maxBitrateBps = 8_000_000,
            initialBitrateBps = 1_300_000
        )
        controller.onNetworkLoss(codec = null, nowMs = 1_000L)
        assertEquals(1_200_000, controller.currentBitrateBps)
        controller.onNetworkLoss(codec = null, nowMs = 1_500L)
        assertEquals(1_200_000, controller.currentBitrateBps)
    }

    @Test
    fun cleanUdpSendIncreasesBitrateSlowlyAndNoMoreThanOncePerSecond() {
        val controller = AdaptiveBitrateController(initialBitrateBps = 4_000_000)
        controller.onFrameSent(null, writeDurationMs = 1L, totalDroppedFrames = 0L, queueDepth = 0, nowMs = 1_000L)
        assertEquals(4_100_000, controller.currentBitrateBps)

        controller.onFrameSent(null, writeDurationMs = 1L, totalDroppedFrames = 0L, queueDepth = 0, nowMs = 1_400L)
        assertEquals(4_100_000, controller.currentBitrateBps)

        controller.onFrameSent(null, writeDurationMs = 1L, totalDroppedFrames = 0L, queueDepth = 0, nowMs = 2_000L)
        assertEquals(4_200_000, controller.currentBitrateBps)
    }

    @Test
    fun lossFeedbackRestartsTheSlowIncreaseWindow() {
        val controller = AdaptiveBitrateController(initialBitrateBps = 4_000_000)
        controller.onNetworkLoss(codec = null, nowMs = 1_000L)
        assertEquals(3_000_000, controller.currentBitrateBps)

        controller.onFrameSent(null, writeDurationMs = 1L, totalDroppedFrames = 0L, queueDepth = 0, nowMs = 1_500L)
        assertEquals(3_000_000, controller.currentBitrateBps)

        controller.onFrameSent(null, writeDurationMs = 1L, totalDroppedFrames = 0L, queueDepth = 0, nowMs = 2_000L)
        assertEquals(3_100_000, controller.currentBitrateBps)
    }
}
