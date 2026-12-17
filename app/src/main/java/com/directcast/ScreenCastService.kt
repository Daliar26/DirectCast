package com.directcast

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.directcast.sender.stream.TcpCastSender
import com.directcast.net.NetworkUtils
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

class ScreenCastService : Service() {
    companion object {
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_RESULT_DATA = "projection_result_data"
        const val EXTRA_HOST = "receiver_host"
        private const val CHANNEL_ID = "directcast_stream"
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var sender: TcpCastSender? = null
    private var socket: Socket? = null
    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null
    private val audioRunning = AtomicBoolean(false)
    private val senderBeaconRunning = AtomicBoolean(false)
    private var senderBeaconThread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) { stopSelf(); return START_NOT_STICKY }
        createNotificationChannel()
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("DirectCast")
            .setContentText("Передача экрана активна")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else startForeground(1, notification)
        Thread({ startStreaming(intent) }, "DirectCast-Connect").start()
        return START_NOT_STICKY
    }

    private fun startStreaming(intent: Intent) {
        try {
            startSenderBeacon()
            val manualHost = intent.getStringExtra(EXTRA_HOST)?.trim().orEmpty()
            val host = if (manualHost.isNotBlank()) manualHost else
                NetworkUtils.discoverReceiverIp(8000) ?: error("Приёмник не найден. Убедитесь, что устройства в одной локальной сети.")
            socket = Socket().apply {
                tcpNoDelay = true
                keepAlive = true
                sendBufferSize = 1024 * 1024
                connect(InetSocketAddress(host, 5001), 8000)
            }
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
            val width = (metrics.widthPixels / 2 * 2).coerceAtLeast(640)
            val height = (metrics.heightPixels / 2 * 2).coerceAtLeast(360)
            val resultData: Intent = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            } ?: error("Нет данных разрешения MediaProjection")
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(intent.getIntExtra(EXTRA_RESULT_CODE, 0), resultData)
            val activeProjection = projection ?: error("Не удалось получить MediaProjection")
            activeProjection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopSelf() }
            }, android.os.Handler(mainLooper))
            val stream = TcpCastSender(socket!!.getOutputStream(), width, height, 30, 3_000_000)
            sender = stream
            val inputSurface = stream.start()
            display = activeProjection.createVirtualDisplay(
                "DirectCast-Capture", stream.outputWidth, stream.outputHeight, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, inputSurface, null, null
            )
            startAudioCapture(activeProjection, stream)
            postToast("DirectCast: трансляция запущена")
        } catch (e: Exception) {
            postToast("DirectCast: " + (e.message ?: "ошибка подключения"))
            stopSelf()
        }
    }

    private fun startSenderBeacon() {
        if (!senderBeaconRunning.compareAndSet(false, true)) return
        senderBeaconThread = Thread({
            while (senderBeaconRunning.get()) {
                NetworkUtils.announce(NetworkUtils.SENDER_BEACON)
                try { Thread.sleep(1000L) } catch (_: InterruptedException) { break }
            }
        }, "DirectCast-SenderDiscovery").apply { isDaemon = true; start() }
    }

    private fun stopSenderBeacon() {
        senderBeaconRunning.set(false)
        senderBeaconThread?.interrupt()
        try { senderBeaconThread?.join(500L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        senderBeaconThread = null
    }
    private fun startAudioCapture(activeProjection: MediaProjection, stream: TcpCastSender) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            postToast("DirectCast: системный звук выключен — нет разрешения на захват аудио.")
            return
        }
        try {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(activeProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .build()
            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(48_000)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuffer = AudioRecord.getMinBufferSize(
                48_000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
            )
            require(minBuffer > 0) { "AudioRecord buffer error: $minBuffer" }
            val record = AudioRecord.Builder()
                .setAudioFormat(audioFormat)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .setBufferSizeInBytes(maxOf(minBuffer * 2, 3840 * 4))
                .build()
            check(record.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord не инициализирован" }
            record.startRecording()
            audioRecord = record
            audioRunning.set(true)
            audioThread = Thread({
                val buffer = ByteArray(3840) // 20 ms, 48 kHz, stereo, PCM 16-bit
                while (audioRunning.get()) {
                    val count = try {
                        record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                    } catch (_: Exception) {
                        break
                    }
                    if (count > 0) {
                        stream.sendAudioFrame(buffer.copyOf(count), System.nanoTime() / 1000L)
                    } else if (count < 0) {
                        postToast("DirectCast: ошибка захвата системного звука ($count).")
                        break
                    }
                }
            }, "DirectCast-AudioCapture").apply { start() }
            postToast("DirectCast: передача системного звука включена.")
        } catch (e: Exception) {
            stopAudioCapture()
            postToast("DirectCast: системный звук недоступен — ${e.message}")
        }
    }

    private fun stopAudioCapture() {
        audioRunning.set(false)
        try { audioRecord?.stop() } catch (_: Exception) { }
        try { audioThread?.interrupt() } catch (_: Exception) { }
        try { audioThread?.join(500L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        try { audioRecord?.release() } catch (_: Exception) { }
        audioRecord = null
        audioThread = null
    }

    private fun postToast(message: String) {
        android.os.Handler(mainLooper).post {
            android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        stopSenderBeacon()
        stopAudioCapture()
        try { display?.release() } catch (_: Exception) { }
        display = null
        try { socket?.close() } catch (_: Exception) { }
        socket = null
        try { sender?.stop() } catch (_: Exception) { }
        sender = null
        try { projection?.stop() } catch (_: Exception) { }
        projection = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "DirectCast streaming", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }
}
