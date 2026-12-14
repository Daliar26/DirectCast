package com.directcast.sender.stream

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Optional Android 10+ playback capture. Only apps that allow playback capture
 * are audible here; microphone recording is deliberately not used as a fallback.
 */
class AudioPlaybackSender(
    private val projection: MediaProjection,
    private val output: OutputStream,
    private val sampleRate: Int = 48_000
) {
    companion object {
        const val PACKET_TYPE = 4
        private const val CHANNEL_MASK = AudioFormat.CHANNEL_IN_STEREO
        private const val FRAME_BYTES = 1920 // 10 ms of 48 kHz, stereo, PCM16
    }

    private val running = AtomicBoolean(false)
    private var recorder: AudioRecord? = null
    private var worker: Thread? = null

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        try {
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(CHANNEL_MASK)
                .build()
            val capture = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val minBuffer = AudioRecord.getMinBufferSize(
                sampleRate, CHANNEL_MASK, AudioFormat.ENCODING_PCM_16BIT
            )
            require(minBuffer > 0) { "AudioRecord не поддерживает формат захвата" }
            val record = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuffer * 2, FRAME_BYTES * 4))
                .setAudioPlaybackCaptureConfig(capture)
                .build()
            check(record.state == AudioRecord.STATE_INITIALIZED) { "Не удалось инициализировать захват системного звука" }
            recorder = record
            record.startRecording()
            worker = Thread({ captureLoop(record) }, "DirectCast-AudioCapture").apply { start() }
            return true
        } catch (e: Exception) {
            running.set(false)
            stop()
            throw e
        }
    }

    private fun captureLoop(record: AudioRecord) {
        val buffer = ByteArray(FRAME_BYTES)
        while (running.get()) {
            val count = try { record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING) }
            catch (_: Exception) { break }
            if (count < 0) { running.set(false); break }
            val alignedCount = count - (count % 4)
            if (alignedCount <= 0) continue
            val ptsUs = System.nanoTime() / 1000L
            val packet = ByteBuffer.allocate(1 + 4 + 8 + alignedCount)
                .order(ByteOrder.BIG_ENDIAN)
                .put(PACKET_TYPE.toByte())
                .putInt(8 + alignedCount)
                .putLong(ptsUs)
                .put(buffer, 0, alignedCount)
                .array()
            try {
                synchronized(output) {
                    output.write(packet)
                    output.flush()
                }
            } catch (_: Exception) {
                running.set(false)
                break
            }
        }
    }

    fun stop() {
        running.set(false)
        try { recorder?.stop() } catch (_: Exception) { }
        try { worker?.interrupt() } catch (_: Exception) { }
        try { worker?.join(500) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        try { recorder?.release() } catch (_: Exception) { }
        recorder = null
        worker = null
    }
}
