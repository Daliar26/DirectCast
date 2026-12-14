package com.directcast.sender.stream

import android.media.MediaCodec
import android.view.Surface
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
        if (running.get()) {
            return configured?.inputSurface ?: error("Encoder not initialized")
        }
        val enc = try {
            H264EncoderFactory.createWithFallback(
                width = width,
                height = height,
                fps = fps,
                bitrateBps = abrController.currentBitrateBps
            )
        } catch (e: Exception) {
            running.set(false)
            throw e
        }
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
            running.set(false)
            throw e
        }
        running.set(true)

        encoderThread = Thread({ drainEncoder(enc.codec) }, "DirectCast-Encoder").apply { start() }
        senderThread = Thread({ sendLoop() }, "DirectCast-TcpSender").apply { start() }
        telemetryThread = Thread({ telemetryLoop() }, "DirectCast-Telemetry").apply { start() }

        return enc.inputSurface
    }

    fun requestSyncFrame() {
        abrController.requestSyncFrame(configured?.codec)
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
            if (frameQueue.consumeIdrRequest()) {
                abrController.requestSyncFrame(codec)
            }

            val outIndex = try {
                codec.dequeueOutputBuffer(bufferInfo, 10_000L)
            } catch (_: IllegalStateException) {
                break
            }

            if (outIndex >= 0) {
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
            sentFrames.incrementAndGet()
            sentBytes.addAndGet(wire.size.toLong())

            abrController.onFrameSent(
                codec = configured?.codec,
                writeDurationMs = writeMs,
                totalDroppedFrames = frameQueue.totalDropped(),
                queueDepth = frameQueue.size()
            )

            if (frameQueue.consumeIdrRequest()) {
                abrController.requestSyncFrame(configured?.codec)
            }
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
                writeMs = lastWriteMs.get(),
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
