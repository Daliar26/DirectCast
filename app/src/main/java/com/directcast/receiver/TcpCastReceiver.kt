package com.directcast.receiver

import android.media.MediaCodec
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaFormat
import android.view.Surface
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

class TcpCastReceiver(private val onStatus: (String) -> Unit) {
    companion object {
        private const val PORT = 5001
        private const val MAX_PACKET = 16 * 1024 * 1024
        private const val VIDEO_PACKET = 1
        private const val TELEMETRY_PACKET = 2
        private const val STREAM_INFO_PACKET = 3
        private const val AUDIO_PACKET = 4
    }

    private val running = AtomicBoolean(false)
    @Volatile private var outputSurface: Surface? = null
    @Volatile private var server: ServerSocket? = null
    @Volatile private var client: Socket? = null
    @Volatile private var decoder: MediaCodec? = null
    @Volatile private var audioTrack: AudioTrack? = null
    private val audioLock = Any()
    @Volatile private var codecConfig: ByteArray? = null
    @Volatile private var videoWidth = 1280
    @Volatile private var videoHeight = 720

    fun setSurface(surface: Surface?) {
        outputSurface = surface
        if (surface == null) {
            // The fullscreen viewer can be dismissed/recreated while the TCP
            // stream remains connected. Release the old decoder but keep CSD
            // so a new Surface can immediately restart decoding.
            releaseDecoder(clearConfig = false)
        } else if (surface.isValid && codecConfig != null && decoder == null) {
            tryStartDecoder()
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        Thread({
            try {
                server = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(PORT))
                }
                onStatus("Приёмник готов. Порт $PORT открыт.")
                while (running.get()) {
                    val accepted = server?.accept() ?: break
                    client = accepted
                    accepted.tcpNoDelay = true
                    accepted.keepAlive = true
                    onStatus("Подключён отправитель: ${accepted.inetAddress.hostAddress}")
                    receiveLoop(accepted)
                    releaseDecoder()
                    releaseAudioTrack()
                    try { accepted.close() } catch (_: Exception) { }
                    client = null
                    if (running.get()) onStatus("Соединение завершено. Ожидание повторного подключения…")
                }
            } catch (e: Exception) {
                if (running.get()) onStatus("Ошибка приёмника: ${e.message}")
            } finally {
                running.set(false)
                releaseDecoder()
                releaseAudioTrack()
                try { client?.close() } catch (_: Exception) { }
                try { server?.close() } catch (_: Exception) { }
            }
        }, "DirectCast-TcpReceiver").start()
    }

    private fun receiveLoop(socket: Socket) {
        val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 256 * 1024))
        while (running.get() && !socket.isClosed) {
            val type = try { input.readUnsignedByte() } catch (_: Exception) { break }
            val length = try { input.readInt() } catch (_: Exception) { break }
            if (length <= 0 || length > MAX_PACKET) {
                throw IllegalStateException("Некорректный размер пакета: $length")
            }
            val payload = ByteArray(length)
            input.readFully(payload)
            when (type) {
                VIDEO_PACKET -> handleVideoPacket(payload)
                TELEMETRY_PACKET -> Unit
                AUDIO_PACKET -> handleAudioPacket(payload)
                STREAM_INFO_PACKET -> {
                    if (payload.size == 8) {
                        val buffer = java.nio.ByteBuffer.wrap(payload)
                        videoWidth = buffer.int.coerceIn(320, 3840)
                        videoHeight = buffer.int.coerceIn(240, 3840)
                        onStatus("Поток ${videoWidth}×${videoHeight}. Получение видео…")
                        if (codecConfig != null && outputSurface?.isValid == true && decoder == null) {
                            tryStartDecoder()
                        }
                    }
                }
                else -> throw IllegalStateException("Неизвестный тип пакета: $type")
            }
        }
    }

    private fun handleVideoPacket(payload: ByteArray) {
        if (payload.size < 9) return
        val ptsUs = readLong(payload, 0)
        val flags = payload[8].toInt()
        val isConfig = (flags and 2) != 0
        val isKeyFrame = (flags and 1) != 0
        val data = payload.copyOfRange(9, payload.size)
        if (data.isEmpty()) return

        if (isConfig) {
            codecConfig = data
            onStatus("Получены параметры кодека H.264.")
            tryStartDecoder()
            return
        }

        var codec = decoder
        if (codec == null && isKeyFrame) {
            tryStartDecoder()
            codec = decoder
        }
        codec ?: return

        try {
            val index = codec.dequeueInputBuffer(10_000)
            if (index >= 0) {
                val buffer = codec.getInputBuffer(index)
                if (buffer == null) {
                    codec.queueInputBuffer(index, 0, 0, ptsUs, 0)
                    return
                }
                buffer.clear()
                if (data.size > buffer.remaining()) {
                    codec.queueInputBuffer(index, 0, 0, ptsUs, 0)
                    onStatus("Кадр превышает буфер декодера и пропущен.")
                    return
                }
                buffer.put(data)
                codec.queueInputBuffer(
                    index, 0, data.size, ptsUs,
                    if (isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                )
            }

            val info = MediaCodec.BufferInfo()
            var out = codec.dequeueOutputBuffer(info, 0)
            while (out >= 0) {
                codec.releaseOutputBuffer(out, true)
                out = codec.dequeueOutputBuffer(info, 0)
            }
        } catch (e: Exception) {
            onStatus("Ошибка декодирования H.264: ${e.message}")
            releaseDecoder(clearConfig = false)
        }
    }

    private fun handleAudioPacket(payload: ByteArray) {
        if (payload.size <= 8) return
        val pcm = payload.copyOfRange(8, payload.size)
        val track = audioTrack ?: synchronized(audioLock) {
            audioTrack ?: try {
                val sampleRate = 48_000
                val channelMask = AudioFormat.CHANNEL_OUT_STEREO
                val encoding = AudioFormat.ENCODING_PCM_16BIT
                val minBuffer = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding)
                if (minBuffer <= 0) throw IllegalStateException("AudioTrack buffer unavailable: $minBuffer")
                val format = AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build()
                val attributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                AudioTrack.Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(maxOf(minBuffer * 4, pcm.size * 4))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                    .also {
                        it.play()
                        audioTrack = it
                        onStatus("Приём системного звука активен.")
                    }
            } catch (e: Exception) {
                onStatus("Не удалось запустить воспроизведение звука: ${e.message}")
                null
            }
        } ?: return

        try {
            val written = track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
            if (written < 0) onStatus("Ошибка вывода звука: $written")
        } catch (e: Exception) {
            onStatus("Ошибка аудиопотока: ${e.message}")
            releaseAudioTrack()
        }
    }

    private fun releaseAudioTrack() {
        synchronized(audioLock) {
            val old = audioTrack
            audioTrack = null
            try { old?.pause() } catch (_: Exception) { }
            try { old?.flush() } catch (_: Exception) { }
            try { old?.stop() } catch (_: Exception) { }
            try { old?.release() } catch (_: Exception) { }
        }
    }

    @Synchronized
    private fun tryStartDecoder() {
        if (decoder != null) return
        val config = codecConfig ?: return
        val surface = outputSurface ?: return
        if (!surface.isValid) return
        try {
            val nals = splitAnnexBNals(config)
            val sps = nals.firstOrNull { nalType(it) == 7 }
            val pps = nals.firstOrNull { nalType(it) == 8 }
            val format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC, videoWidth, videoHeight
            ).apply {
                setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(sps ?: config))
                if (pps != null) setByteBuffer("csd-1", java.nio.ByteBuffer.wrap(pps))
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_PACKET)
            }
            val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                codec.configure(format, surface, null, 0)
                codec.start()
                decoder = codec
                onStatus("Декодер H.264 запущен. Приём видео…")
            } catch (e: Exception) {
                try { codec.stop() } catch (_: Exception) { }
                try { codec.release() } catch (_: Exception) { }
                throw e
            }
        } catch (e: Exception) {
            onStatus("Не удалось запустить H.264 декодер: ${e.message}")
            releaseDecoder(clearConfig = false)
        }
    }

    private fun splitAnnexBNals(data: ByteArray): List<ByteArray> {
        fun startCode(index: Int): Int {
            if (index + 3 < data.size && data[index] == 0.toByte() &&
                data[index + 1] == 0.toByte() && data[index + 2] == 0.toByte() &&
                data[index + 3] == 1.toByte()) return 4
            if (index + 2 < data.size && data[index] == 0.toByte() &&
                data[index + 1] == 0.toByte() && data[index + 2] == 1.toByte()) return 3
            return 0
        }
        val starts = mutableListOf<Pair<Int, Int>>()
        var i = 0
        while (i < data.size - 2) {
            val size = startCode(i)
            if (size > 0) {
                starts.add(i to size)
                i += size
            } else i++
        }
        if (starts.isEmpty()) return listOf(data)
        return starts.mapIndexedNotNull { index, item ->
            val end = if (index + 1 < starts.size) starts[index + 1].first else data.size
            if (end > item.first) data.copyOfRange(item.first, end) else null
        }
    }

    private fun nalType(nal: ByteArray): Int {
        val headerIndex = when {
            nal.size >= 5 && nal[0] == 0.toByte() && nal[1] == 0.toByte() &&
                nal[2] == 0.toByte() && nal[3] == 1.toByte() -> 4
            nal.size >= 4 && nal[0] == 0.toByte() && nal[1] == 0.toByte() &&
                nal[2] == 1.toByte() -> 3
            else -> 0
        }
        return if (headerIndex < nal.size) nal[headerIndex].toInt() and 0x1f else -1
    }

    private fun readLong(bytes: ByteArray, offset: Int): Long {
        var result = 0L
        for (i in 0..7) result = (result shl 8) or (bytes[offset + i].toLong() and 0xff)
        return result
    }

    @Synchronized
    private fun releaseDecoder(clearConfig: Boolean = true) {
        val old = decoder
        decoder = null
        try { old?.stop() } catch (_: Exception) { }
        try { old?.release() } catch (_: Exception) { }
        if (clearConfig) codecConfig = null
    }

    fun stop() {
        running.set(false)
        try { client?.close() } catch (_: Exception) { }
        try { server?.close() } catch (_: Exception) { }
        releaseDecoder()
        releaseAudioTrack()
    }
}
