package com.directcast.sender.stream

import android.media.MediaCodec
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class TcpCastSender(
    private val outputStream: OutputStream,
    private val width: Int,
    private val height: Int,
    private val fps: Int = 30,
    initialBitrateBps: Int = 4_000_000
) {
    private val running = AtomicBoolean(false)
    private val frameQueue = BoundedFrameQueue(maxFrames = 4, maxFrameAgeMs = 120L, idrDropThreshold = 2)
    private val abrController = AdaptiveBitrateController(initialBitrateBps = initialBitrateBps)

    private val sentFrames = AtomicLong(0L)
    private val sentBytes = AtomicLong(0L)
    private val lastWriteMs = AtomicLong(0L)

    private var configured: ConfiguredEncoder? = null

    val outputWidth: Int get() = configured?.width ?: width
    val outputHeight: Int get() = configured?.height ?: height
    private var encoderThread: Thread? = null
    private var senderThread: Thread? = null
    private var telemetryThread: Thread? = null

    fun start(): Surface {
        if (running.get()) return configured?.inputSurface ?: error("Encoder not initialized")
        val enc = H264EncoderFactory.createWithFallback(
            width = width,
            height = height,
            fps = fps,
            bitrateBps = abrController.currentBitrateBps
        )
        configured = enc
        try {
            val info = java.nio.ByteBuffer.allocate(13)
                .put(3.toByte())
                .putInt(8)
                .putInt(enc.width)
                .putInt(enc.height)
                .array()
            synchronized(outputStream) {
                outputStream.write(info)
                outputStream.flush()
            }
        } catch (e: Exception) {
            configured = null
            try { enc.codec.stop() } catch (_: Exception) { }
            try { enc.codec.release() } catch (_: Exception) { }
            try { enc.inputSurface.release() } catch (_: Exception) { }
            throw e
        }
        running.set(true)
        encoderThread = Thread({ drainEncoder(enc.codec) }, "DirectCast-Encoder").apply { start() }
        senderThread = Thread({ sendLoop() }, "DirectCast-TcpSender").apply { start() }
        telemetryThread = Thread({ telemetryLoop() }, "DirectCast-Telemetry").apply { start() }
        return enc.inputSurface
    }

    fun stop() {
        running.set(false)
        frameQueue.clear()
        encoderThread?.interrupt()
        senderThread?.interrupt()
        telemetryThread?.interrupt()
        try { encoderThread?.join(1500L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        try { senderThread?.join(1500L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        try { telemetryThread?.join(1500L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }

        val old = configured
        configured = null
        try { old?.codec?.stop() } catch (_: Exception) { }
        try { old?.codec?.release() } catch (_: Exception) { }
        try { old?.inputSurface?.release() } catch (_: Exception) { }
        encoderThread = null
        senderThread = null
        telemetryThread = null
    }

    private fun drainEncoder(codec: MediaCodec) {
        val bufferInfo = MediaCodec.BufferInfo()
        while (running.get()) {
            if (frameQueue.consumeIdrRequest()) abrController.requestSyncFrame(codec)

            val outIndex = try {
                codec.dequeueOutputBuffer(bufferInfo, 10_000L)
            } catch (_: IllegalStateException) {
                break
            }

            when {
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    // Some Android encoders publish SPS/PPS only through outputFormat,
                    // not through a BUFFER_FLAG_CODEC_CONFIG output buffer. Without
                    // forwarding these CSD bytes the receiver cannot initialize AVC.
                    enqueueCodecConfig(codec.outputFormat)
                }
                outIndex >= 0 -> {
                    val outBuffer = codec.getOutputBuffer(outIndex)
                    if (outBuffer != null && bufferInfo.size > 0) {
                        outBuffer.position(bufferInfo.offset)
                        outBuffer.limit(bufferInfo.offset + bufferInfo.size)
                        val data = ByteArray(bufferInfo.size)
                        outBuffer.get(data)

                        val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        frameQueue.offer(
                            EncodedPacket(
                                ptsUs = bufferInfo.presentationTimeUs,
                                isKeyFrame = isKey,
                                isConfig = isConfig,
                                capturedAtNs = System.nanoTime(),
                                payload = data
                            )
                        )
                    }
                    try {
                        codec.releaseOutputBuffer(outIndex, false)
                    } catch (_: IllegalStateException) {
                        break
                    }
                }
            }
        }
    }

    private fun enqueueCodecConfig(format: android.media.MediaFormat) {
        try {
            val csd0 = format.getByteBuffer("csd-0")?.let(::copyRemaining)
            val csd1 = format.getByteBuffer("csd-1")?.let(::copyRemaining)
            if (csd0 == null && csd1 == null) return

            val output = ByteArrayOutputStream()
            if (csd0 != null && csd0.isNotEmpty()) output.write(ensureAnnexBStartCode(csd0))
            if (csd1 != null && csd1.isNotEmpty()) output.write(ensureAnnexBStartCode(csd1))
            val bytes = output.toByteArray()
            if (bytes.isNotEmpty()) {
                frameQueue.offer(
                    EncodedPacket(
                        ptsUs = 0L,
                        isKeyFrame = false,
                        isConfig = true,
                        capturedAtNs = System.nanoTime(),
                        payload = bytes
                    )
                )
            }
        } catch (_: Exception) {
            // A later codec-config buffer may still provide the parameter sets.
        }
    }

    private fun copyRemaining(source: java.nio.ByteBuffer): ByteArray {
        val duplicate = source.duplicate()
        val bytes = ByteArray(duplicate.remaining())
        duplicate.get(bytes)
        return bytes
    }

    private fun ensureAnnexBStartCode(data: ByteArray): ByteArray {
        val hasStartCode = data.size >= 3 &&
            data[0] == 0.toByte() && data[1] == 0.toByte() &&
            (data[2] == 1.toByte() ||
                (data.size >= 4 && data[2] == 0.toByte() && data[3] == 1.toByte()))
        if (hasStartCode) return data
        return byteArrayOf(0, 0, 0, 1) + data
    }

    fun sendAudioFrame(pcmData: ByteArray, presentationTimeUs: Long) {
        if (!running.get() || pcmData.isEmpty()) return
        val payload = java.nio.ByteBuffer.allocate(8 + pcmData.size)
            .putLong(presentationTimeUs)
            .put(pcmData)
            .array()
        val packet = java.nio.ByteBuffer.allocate(5 + payload.size)
            .put(4.toByte())
            .putInt(payload.size)
            .put(payload)
            .array()
        try {
            synchronized(outputStream) {
                outputStream.write(packet)
                outputStream.flush()
            }
            sentBytes.addAndGet(packet.size.toLong())
        } catch (_: Exception) {
            running.set(false)
        }
    }

    private fun sendLoop() {
        while (running.get()) {
            val pkt = frameQueue.poll(50L) ?: continue
            val wire = wrapVideoPacket(pkt)
            val t0 = System.nanoTime()
            try {
                synchronized(outputStream) {
                    outputStream.write(wire)
                    outputStream.flush()
                }
            } catch (_: Exception) {
                running.set(false)
                break
            }
            val writeMs = maxOf(1L, (System.nanoTime() - t0) / 1_000_000L)
            lastWriteMs.set(writeMs)
            if (!pkt.isConfig) sentFrames.incrementAndGet()
            sentBytes.addAndGet(wire.size.toLong())

            abrController.onFrameSent(
                codec = configured?.codec,
                writeDurationMs = writeMs,
                totalDroppedFrames = frameQueue.totalDropped(),
                queueDepth = frameQueue.size()
            )
            if (frameQueue.consumeIdrRequest()) abrController.requestSyncFrame(configured?.codec)
        }
    }

    private fun telemetryLoop() {
        var prevFrames = 0L
        var prevBytes = 0L
        var prevTimeMs = System.currentTimeMillis()
        while (running.get()) {
            try {
                Thread.sleep(1000L)
            } catch (_: InterruptedException) {
                break
            }
            if (!running.get()) break

            val nowMs = System.currentTimeMillis()
            val dtSec = maxOf(0.1f, (nowMs - prevTimeMs) / 1000f)
            val curFrames = sentFrames.get()
            val curBytes = sentBytes.get()
            val actualFps = (curFrames - prevFrames) / dtSec
            val actualBitrateKbps = (((curBytes - prevBytes) * 8f) / 1000f / dtSec).toInt()
            prevFrames = curFrames
            prevBytes = curBytes
            prevTimeMs = nowMs

            val stats = TelemetryStats(
                fps = actualFps,
                bitrateKbps = actualBitrateKbps,
                targetBitrateKbps = abrController.currentBitrateBps / 1000,
                rttMs = lastWriteMs.get(),
                droppedFrames = frameQueue.totalDropped(),
                queueDepth = frameQueue.size()
            )
            try {
                synchronized(outputStream) {
                    outputStream.write(stats.toWireBytes())
                    outputStream.flush()
                }
            } catch (_: Exception) {
                running.set(false)
                break
            }
        }
    }
}
