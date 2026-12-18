package com.directcast.sender.stream

import android.media.MediaCodec
import android.os.Bundle
import kotlin.math.max
import kotlin.math.min

class AdaptiveBitrateController(
    private val minBitrateBps: Int = 1_200_000,
    private val maxBitrateBps: Int = 3_500_000,
    initialBitrateBps: Int = 3_000_000,
    private val targetWriteLatencyMs: Long = 45L,
    private val severeCongestionLatencyMs: Long = 120L
) {
    @Volatile
    var currentBitrateBps: Int = initialBitrateBps.coerceIn(minBitrateBps, maxBitrateBps)
        private set

    private var lastAdjustTimeMs: Long = 0L
    private var lastMeasuredDrops: Long = 0L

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
        val next = when {
            writeDurationMs > severeCongestionLatencyMs || deltaDrops >= 3 || queueDepth >= 3 -> {
                max(minBitrateBps, (previous * 0.75).toInt())
            }
            writeDurationMs > targetWriteLatencyMs || deltaDrops > 0 -> {
                max(minBitrateBps, (previous * 0.88).toInt())
            }
            else -> previous
        }

        if (next != previous) {
            currentBitrateBps = next
            applyBitrateToCodec(codec, next)
        }
    }

    fun requestSyncFrame(codec: MediaCodec?) {
        val c = codec ?: return
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            c.setParameters(params)
        } catch (_: IllegalStateException) {
        }
    }

    private fun applyBitrateToCodec(codec: MediaCodec?, bitrateBps: Int) {
        val c = codec ?: return
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrateBps)
            }
            c.setParameters(params)
        } catch (_: IllegalStateException) {
        }
    }
}
