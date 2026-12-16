package com.directcast.sender.stream

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

enum class PacketType(val code: Byte) {
    VIDEO_FRAME(0x01),
    TELEMETRY(0x02)
}

data class EncodedPacket(
    val ptsUs: Long,
    val isKeyFrame: Boolean,
    val isConfig: Boolean,
    val capturedAtNs: Long,
    val payload: ByteArray
)

data class TelemetryStats(
    val fps: Float,
    val bitrateKbps: Int,
    val targetBitrateKbps: Int,
    val writeMs: Long,
    val droppedFrames: Long,
    val queueDepth: Int
) {
    fun toWireBytes(): ByteArray {
        val json = """{"t":"stats","fps":${"%.1f".format(Locale.US, fps)},"br":$bitrateKbps,"tbr":$targetBitrateKbps,"writeMs":$writeMs,"drop":$droppedFrames,"q":$queueDepth}"""
        val body = json.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(1 + 4 + body.size)
            .order(ByteOrder.BIG_ENDIAN)
            .put(PacketType.TELEMETRY.code)
            .putInt(body.size)
            .put(body)
            .array()
    }
}

fun wrapVideoPacket(pkt: EncodedPacket): ByteArray {
    val flags: Byte = ((if (pkt.isKeyFrame) 1 else 0) or (if (pkt.isConfig) 2 else 0)).toByte()
    val headerSize = 8 + 1
    val totalPayloadSize = headerSize + pkt.payload.size
    return ByteBuffer.allocate(1 + 4 + totalPayloadSize)
        .order(ByteOrder.BIG_ENDIAN)
        .put(PacketType.VIDEO_FRAME.code)
        .putInt(totalPayloadSize)
        .putLong(pkt.ptsUs)
        .put(flags)
        .put(pkt.payload)
        .array()
}
