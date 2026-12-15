package com.directcast.sender.stream

import android.media.MediaCodec
import android.os.Bundle
import kotlin.math.max
import kotlin.math.min

class AdaptiveBitrateController(
    private val minBitrateBps: Int = 1_200_000,
    private val maxBitrateBps: Int = 8_000_000,
    initialBitrateBps: Int = 4_000_000,
    private val targetWriteLatencyMs: Long = 35L,
    private val severeCongestionLatencyMs: Long = 90L
) {
    @Volatile
    var currentBitrateBps: Int = initialBitrateBps.coerceIn(minBitrateBps, maxBitrateBps)
        private set

    private var lastAdjustTimeMs: Long = 0L
    private var lastIncreaseTimeMs: Long = 0L
    private var lastMeasuredDrops: Long = 0L

    @Synchronized
    fun onFrameSent(
        codec: MediaCodec?,
        writeDurationMs: Long,
        totalDroppedFrames: Long,
        queueDepth: Int,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (nowMs - lastAdjustTimeMs < 350L) return
        lastAdjustTimeMs = nowMs

        val deltaDrops = max(0L, totalDroppedFrames - lastMeasuredDrops)
        lastMeasuredDrops = totalDroppedFrames

        val previous = currentBitrateBps
        val congested = writeDurationMs > targetWriteLatencyMs || deltaDrops > 0 || queueDepth >= 3
        val next = when {
            writeDurationMs > severeCongestionLatencyMs || deltaDrops >= 3 || queueDepth >= 3 ->
                max(minBitrateBps, (previous * 0.75).toInt())
            congested ->
                max(minBitrateBps, (previous * 0.88).toInt())
            writeDurationMs < (targetWriteLatencyMs / 2) &&
                nowMs - lastIncreaseTimeMs >= 1_000L ->
                min(maxBitrateBps, previous + 100_000)
            else -> previous
        }
        if (next != previous) {
            currentBitrateBps = next
            if (next < previous) lastIncreaseTimeMs = nowMs
            else lastIncreaseTimeMs = nowMs
            applyBitrateToCodec(codec, next)
        }
    }

    /** Receiver reports that one or more UDP frames could not be reassembled. */
    @Synchronized
    fun onNetworkLoss(codec: MediaCodec?, nowMs: Long = System.currentTimeMillis()) {
        if (nowMs - lastAdjustTimeMs < 350L) return
        lastAdjustTimeMs = nowMs
        lastIncreaseTimeMs = nowMs
        val next = max(minBitrateBps, (currentBitrateBps * 0.75).toInt())
        if (next != currentBitrateBps) {
            currentBitrateBps = next
            applyBitrateToCodec(codec, next)
        }
    }

    fun requestSyncFrame(codec: MediaCodec?) {
        val c = codec ?: return
        try {
            val params = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
            c.setParameters(params)
        } catch (_: IllegalStateException) { }
    }

    private fun applyBitrateToCodec(codec: MediaCodec?, bitrateBps: Int) {
        val c = codec ?: return
        try {
            val params = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrateBps) }
            c.setParameters(params)
        } catch (_: IllegalStateException) { }
    }
}
