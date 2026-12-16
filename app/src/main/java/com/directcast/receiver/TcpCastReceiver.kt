package com.directcast.receiver

import android.media.MediaCodec
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaFormat
import android.view.Surface
import com.directcast.net.NetworkUtils
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class TcpCastReceiver(\n    private val onStatus: (String) -> Unit,\n    private val onVideoSize: (Int, Int) -> Unit = { _, _ -> }\n) {
    companion object {
        private const val PORT = 5001
        private const val MAX_PACKET = 16 * 1024 * 1024
        private const val VIDEO_PACKET = 1
        private const val TELEMETRY_PACKET = 2
        private const val STREAM_INFO_PACKET = 3
        private const val AUDIO_PACKET = 4
        private const val CONTROL_REQUEST_KEYFRAME = 5
        private const val CONTROL_NETWORK_LOSS = 6
    }

    private val running = AtomicBoolean(false)
    private val audioQueue = ArrayBlockingQueue<ByteArray>(24)
    @Volatile private var outputSurface: Surface? = null
    @Volatile private var server: ServerSocket? = null
    @Volatile private var client: Socket? = null
    @Volatile private var controlOutput: OutputStream? = null
    @Volatile private var decoder: MediaCodec? = null
    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var codecConfig: ByteArray? = null
    @Volatile private var videoWidth = 1280
    @Volatile private var videoHeight = 720
    @Volatile private var streamInfoReceived = false
    @Volatile private var audioThread: Thread? = null
    @Volatile private var udpReceiver: UdpVideoReceiver? = null

    @Synchronized
    fun setSurface(surface: Surface?) {
        outputSurface = surface
        if (surface == null) releaseDecoder() else if (surface.isValid && codecConfig != null && decoder == null) tryStartDecoder()
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        audioThread = Thread({ audioPlaybackLoop() }, "DirectCast-AudioPlayback").apply { start() }
        Thread({
            try {
                val listening = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(PORT)) }
                server = listening
                onStatus("Приёмник готов. Порты TCP $PORT / UDP 5003 открыты.")
                while (running.get()) {
                    val accepted = listening.accept()
                    val remoteHost = accepted.inetAddress.hostAddress.orEmpty()
                    if (!NetworkUtils.isPrivateIpv4(remoteHost)) {
                        try { accepted.close() } catch (_: Exception) { }
                        onStatus("Отклонено соединение не из локальной сети.")
                        continue
                    }
                    client = accepted
                    streamInfoReceived = false
                    videoWidth = 1280
                    videoHeight = 720
                    accepted.tcpNoDelay = true
                    controlOutput = accepted.getOutputStream()
                    onStatus("Подключён отправитель: $remoteHost")
                    udpReceiver = UdpVideoReceiver(
                        onFrame = { ptsUs, flags, data ->
                            val packet = java.nio.ByteBuffer.allocate(9 + data.size)
                                .putLong(ptsUs).put(flags.toByte()).put(data).array()
                            handleVideoPacket(packet)
                        },
                        onLoss = {
                            requestKeyFrame()
                            reportNetworkLoss()
                        }
                    ).also { it.start(accepted.inetAddress) }
                    receiveLoop(accepted)
                    try { udpReceiver?.close() } catch (_: Exception) { }
                    udpReceiver = null
                    releaseDecoder(clearConfig = true)
                    streamInfoReceived = false
                    audioQueue.clear()
                    releaseAudio()
                    try { accepted.close() } catch (_: Exception) { }
                    client = null
                    controlOutput = null
                    if (running.get()) onStatus("Соединение завершено. Ожидание повторного подключения…")
                }
            } catch (e: Exception) {
                if (running.get()) onStatus("Ошибка приёмника: ${e.message}")
            } finally {
                running.set(false)
                try { udpReceiver?.close() } catch (_: Exception) { }
                udpReceiver = null
                releaseDecoder(clearConfig = true)
                audioQueue.clear()
                releaseAudio()
                audioThread?.interrupt()
            }
        }, "DirectCast-TcpReceiver").apply { start() }
    }

    private fun receiveLoop(socket: Socket) {
        val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 256 * 1024))
        while (running.get() && !socket.isClosed) {
            val type = try { input.readUnsignedByte() } catch (_: Exception) { break }
            val length = try { input.readInt() } catch (_: Exception) { break }
            if (length <= 0 || length > MAX_PACKET) throw IllegalStateException("Некорректный размер пакета: $length")
            val payload = ByteArray(length)
            input.readFully(payload)
            when (type) {
                VIDEO_PACKET -> handleVideoPacket(payload)
                TELEMETRY_PACKET -> Unit
                AUDIO_PACKET -> enqueueAudioPacket(payload)
                STREAM_INFO_PACKET -> {
                    if (payload.size == 8) {
                        val buffer = java.nio.ByteBuffer.wrap(payload)
                        videoWidth = buffer.int.coerceIn(320, 3840)
                        videoHeight = buffer.int.coerceIn(240, 3840)
                        streamInfoReceived = true
                        onVideoSize(videoWidth, videoHeight)
                        onStatus("Поток ${videoWidth}×${videoHeight}. Получение видео…")
                        tryStartDecoder()
                    }
                }
                else -> throw IllegalStateException("Неизвестный тип пакета: $type")
            }
        }
    }

    private fun enqueueAudioPacket(payload: ByteArray) {
        if (payload.size <= 8 || (payload.size - 8) % 4 != 0) return
        if (!audioQueue.offer(payload)) {
            audioQueue.poll()
            audioQueue.offer(payload)
        }
    }

    private fun audioPlaybackLoop() {
        while (running.get() || audioQueue.isNotEmpty()) {
            val payload = try { audioQueue.poll(100, TimeUnit.MILLISECONDS) }
            catch (_: InterruptedException) { if (!running.get()) break else continue }
            if (payload != null) handleAudioPacket(payload)
        }
    }

    @Synchronized
    private fun handleAudioPacket(payload: ByteArray) {
        if (payload.size <= 8) return
        val pcmSize = payload.size - 8
        val track = audioTrack ?: run {
            try {
                val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(48_000).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
                val minBuffer = AudioTrack.getMinBufferSize(48_000, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
                if (minBuffer <= 0) return
                AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()).setAudioFormat(format).setBufferSizeInBytes(maxOf(minBuffer * 2, 48_000)).setTransferMode(AudioTrack.MODE_STREAM).build().also { it.play(); audioTrack = it }
            } catch (e: Exception) { onStatus("Ошибка вывода звука: ${e.message}"); return }
        }
        try { track.write(payload, 8, pcmSize, AudioTrack.WRITE_BLOCKING) }
        catch (e: Exception) { onStatus("Ошибка аудиопотока: ${e.message}"); try { track.pause(); track.flush() } catch (_: Exception) { } }
    }

    private fun sendControl(type: Int) {
        try {
            val packet = java.nio.ByteBuffer.allocate(5).put(type.toByte()).putInt(0).array()
            controlOutput?.let { output -> synchronized(output) { output.write(packet); output.flush() } }
        } catch (_: Exception) { }
    }

    private fun requestKeyFrame() = sendControl(CONTROL_REQUEST_KEYFRAME)
    private fun reportNetworkLoss() = sendControl(CONTROL_NETWORK_LOSS)

    @Synchronized
    private fun releaseAudio() {
        val old = audioTrack
        audioTrack = null
        try { old?.pause() } catch (_: Exception) { }
        try { old?.flush() } catch (_: Exception) { }
        try { old?.release() } catch (_: Exception) { }
    }

    @Synchronized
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
            tryStartDecoder()
            return
        }
        val codec = decoder ?: run {
            if (isKeyFrame) tryStartDecoder()
            decoder
        } ?: return
        try {
            val index = codec.dequeueInputBuffer(10_000)
            if (index >= 0) {
                val buffer = codec.getInputBuffer(index)
                if (buffer == null) {
                    codec.queueInputBuffer(index, 0, 0, ptsUs, 0)
                    requestKeyFrame()
                } else {
                    buffer.clear()
                    if (data.size > buffer.remaining()) {
                        codec.queueInputBuffer(index, 0, 0, ptsUs, 0)
                        requestKeyFrame()
                        return
                    }
                    buffer.put(data)
                    codec.queueInputBuffer(index, 0, data.size, ptsUs, if (isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                }
            } else if (isKeyFrame) requestKeyFrame()
            val info = MediaCodec.BufferInfo()
            var out = codec.dequeueOutputBuffer(info, 0)
            while (out >= 0) {
                codec.releaseOutputBuffer(out, true)
                out = codec.dequeueOutputBuffer(info, 0)
            }
        } catch (e: Exception) {
            onStatus("Ошибка декодирования: ${e.message}")
            releaseDecoder()
            requestKeyFrame()
        }
    }

    @Synchronized
    private fun tryStartDecoder() {
        if (decoder != null || !streamInfoReceived) return
        val config = codecConfig ?: return
        val surface = outputSurface?.takeIf { it.isValid } ?: return
        try {
            val nals = splitAnnexBNals(config)
            val sps = nals.firstOrNull { nalType(it) == 7 }
            val pps = nals.firstOrNull { nalType(it) == 8 }
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, videoWidth, videoHeight).apply {
                setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(sps ?: config))
                if (pps != null) setByteBuffer("csd-1", java.nio.ByteBuffer.wrap(pps))
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_PACKET)
            }
            val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, surface, null, 0)
            codec.start()
            decoder = codec
            onStatus("Декодер H.264 запущен. Приём видео…")
            requestKeyFrame()
        } catch (e: Exception) {
            onStatus("Не удалось запустить H.264 декодер: ${e.message}")
            releaseDecoder()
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
            if (size > 0) { starts.add(i to size); i += size } else i++
        }
        if (starts.isEmpty()) return listOf(data)
        return starts.mapIndexedNotNull { index, item ->
            val end = if (index + 1 < starts.size) starts[index + 1].first else data.size
            if (end > item.first) data.copyOfRange(item.first, end) else null
        }
    }

    private fun nalType(nal: ByteArray): Int {
        val headerIndex = when {
            nal.size >= 5 && nal[0] == 0.toByte() && nal[1] == 0.toByte() && nal[2] == 0.toByte() && nal[3] == 1.toByte() -> 4
            nal.size >= 4 && nal[0] == 0.toByte() && nal[1] == 0.toByte() && nal[2] == 1.toByte() -> 3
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
    private fun releaseDecoder(clearConfig: Boolean = false) {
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
        try { udpReceiver?.close() } catch (_: Exception) { }
        udpReceiver = null
        audioQueue.clear()
        releaseDecoder(clearConfig = true)
        releaseAudio()
        audioThread?.interrupt()
    }
}
