package com.directcast

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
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
import com.directcast.net.NetworkUtils
import com.directcast.sender.stream.TcpCastSender
import com.directcast.sender.stream.AudioPlaybackSender
import android.content.pm.PackageManager
import java.net.InetSocketAddress
import java.net.Socket
import java.io.DataInputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

class ScreenCastService : Service() {
    companion object {
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_RESULT_DATA = "projection_result_data"
        const val EXTRA_HOST = "receiver_host"
        const val EXTRA_QUALITY_MODE = "quality_mode"
        private const val CHANNEL_ID = "directcast_stream"
        private const val CONTROL_REQUEST_KEYFRAME = 5
        private const val CONTROL_NETWORK_LOSS = 6
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var sender: TcpCastSender? = null
    private var audioSender: AudioPlaybackSender? = null
    private var socket: Socket? = null
    private var controlThread: Thread? = null
    private val startRequested = AtomicBoolean(false)
    private val destroyed = AtomicBoolean(false)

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
        if (startRequested.compareAndSet(false, true)) {
            Thread({ startStreaming(intent) }, "DirectCast-Connect").start()
        }
        return START_NOT_STICKY
    }

    private fun startStreaming(intent: Intent) {
        try {
            val host = intent.getStringExtra(EXTRA_HOST)?.trim().orEmpty()
            require(NetworkUtils.isPrivateIpv4(host)) { "Разрешены только локальные IPv4-адреса" }
            val activeSocket = Socket().apply {
                tcpNoDelay = true
                keepAlive = true
                connect(InetSocketAddress(host, 5001), 6000)
            }
            socket = activeSocket
            if (destroyed.get()) {
                try { activeSocket.close() } catch (_: Exception) { }
                return
            }
            val streamOutput: OutputStream = activeSocket.getOutputStream()

            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
            val qualityMode = intent.getIntExtra(EXTRA_QUALITY_MODE, 1).coerceIn(0, 2)
            val maxLongEdge = if (qualityMode == 0) 1280 else 1920
            val fps = if (qualityMode == 2) 60 else 30
            val sourceWidth = metrics.widthPixels.coerceAtLeast(640)
            val sourceHeight = metrics.heightPixels.coerceAtLeast(360)
            val scale = minOf(1f, maxLongEdge.toFloat() / maxOf(sourceWidth, sourceHeight))
            val width = ((sourceWidth * scale).toInt() / 2 * 2).coerceAtLeast(640)
            val height = ((sourceHeight * scale).toInt() / 2 * 2).coerceAtLeast(360)
            val resultData: Intent = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            } ?: error("Нет данных разрешения MediaProjection")
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(intent.getIntExtra(EXTRA_RESULT_CODE, 0), resultData)
            val activeProjection = projection ?: error("Не удалось получить MediaProjection")
            check(!destroyed.get()) { "Служба остановлена" }
            activeProjection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopSelf() }
            }, android.os.Handler(mainLooper))

            val initialBitrate = when (qualityMode) { 0 -> 2_500_000; 2 -> 6_000_000; else -> 4_000_000 }
            val stream = TcpCastSender(
                outputStream = streamOutput,
                width = width,
                height = height,
                fps = fps,
                initialBitrateBps = initialBitrate,
                udpHost = host
            )
            sender = stream
            val inputSurface = stream.start()
            if (destroyed.get()) {
                stream.stop()
                try { activeSocket.close() } catch (_: Exception) { }
                return
            }

            controlThread = Thread({
                try {
                    val input = DataInputStream(activeSocket.getInputStream())
                    while (!Thread.currentThread().isInterrupted && !activeSocket.isClosed) {
                        val type = input.readUnsignedByte()
                        val length = input.readInt()
                        if (length < 0 || length > 1024) break
                        when {
                            type == CONTROL_REQUEST_KEYFRAME && length == 0 -> stream.requestSyncFrame()
                            type == CONTROL_NETWORK_LOSS && length == 0 -> stream.onNetworkLoss()
                            length > 0 -> input.readFully(ByteArray(length))
                        }
                    }
                } catch (_: Exception) { }
            }, "DirectCast-Control").apply { start() }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                try {
                    audioSender = AudioPlaybackSender(activeProjection, streamOutput).also { it.start() }
                } catch (audioError: Exception) {
                    android.os.Handler(mainLooper).post {
                        if (!destroyed.get()) android.widget.Toast.makeText(this, "Звук недоступен: ${audioError.message}", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }

            display = activeProjection.createVirtualDisplay(
                "DirectCast-Capture", stream.outputWidth, stream.outputHeight, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, inputSurface, null, null
            )
            if (destroyed.get()) {
                try { display?.release() } catch (_: Exception) { }
                display = null
                stream.stop()
                return
            }
            android.os.Handler(mainLooper).post {
                if (!destroyed.get()) android.widget.Toast.makeText(this, "DirectCast: трансляция запущена", android.widget.Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            try { display?.release() } catch (_: Exception) { }
            display = null
            try { controlThread?.interrupt() } catch (_: Exception) { }
            controlThread = null
            try { audioSender?.stop() } catch (_: Exception) { }
            audioSender = null
            try { sender?.stop() } catch (_: Exception) { }
            sender = null
            try { socket?.close() } catch (_: Exception) { }
            socket = null
            try { projection?.stop() } catch (_: Exception) { }
            projection = null
            if (!destroyed.get()) {
                android.os.Handler(mainLooper).post {
                    if (!destroyed.get()) android.widget.Toast.makeText(this, "DirectCast: " + (e.message ?: "ошибка подключения"), android.widget.Toast.LENGTH_LONG).show()
                }
                stopSelf()
            }
        }
    }

    override fun onDestroy() {
        destroyed.set(true)
        try { display?.release() } catch (_: Exception) { }
        display = null
        try { controlThread?.interrupt() } catch (_: Exception) { }
        controlThread = null
        try { audioSender?.stop() } catch (_: Exception) { }
        audioSender = null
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
