package com.directcast.sender.stream

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamPacketsTest {
    @Test
    fun videoPacketUsesBigEndianLengthAndTimestamp() {
        val payload = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65)
        val packet = wrapVideoPacket(
            EncodedPacket(
                ptsUs = 987654321L,
                isKeyFrame = true,
                isConfig = false,
                capturedAtNs = 1L,
                payload = payload
            )
        )
        val input = ByteBuffer.wrap(packet)
        assertEquals(1, input.get().toInt())
        assertEquals(9 + payload.size, input.int)
        assertEquals(987654321L, input.long)
        assertEquals(1, input.get().toInt())
        val actual = ByteArray(input.remaining())
        input.get(actual)
        assertArrayEquals(payload, actual)
    }

    @Test
    fun codecConfigurationFlagIsPreserved() {
        val packet = wrapVideoPacket(
            EncodedPacket(1L, false, true, 1L, byteArrayOf(7, 8))
        )
        assertEquals(2, packet[13].toInt())
    }

    @Test
    fun telemetryIdentifiesWriteDurationRatherThanRtt() {
        val json = TelemetryStats(
            fps = 30f,
            bitrateKbps = 2500,
            targetBitrateKbps = 3000,
            writeMs = 12L,
            droppedFrames = 2L,
            queueDepth = 1
        ).toWireBytes()
        val input = ByteBuffer.wrap(json)
        assertEquals(2, input.get().toInt())
        val length = input.int
        val body = ByteArray(length)
        input.get(body)
        val text = body.toString(Charsets.UTF_8)
        assertTrue(text.contains("\"writeMs\":12"))
        assertTrue(!text.contains("\"rtt\""))
    }
}
