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
import com.directcast.sender.stream.TcpCastSender
import java.net.InetSocketAddress
import java.net.Socket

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
            val host = intent.getStringExtra(EXTRA_HOST)?.trim().orEmpty()
            require(host.isNotBlank()) { "Не указан IP приёмника" }
            socket = Socket().apply {
                tcpNoDelay = true
                keepAlive = true
                connect(InetSocketAddress(host, 5001), 6000)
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
            val output = java.io.DataOutputStream(socket!!.getOutputStream())
            output.writeByte(3)
            output.writeInt(8)
            output.writeInt(width)
            output.writeInt(height)
            output.flush()
            val stream = TcpCastSender(socket!!.getOutputStream(), width, height, 30, 3_000_000)
            sender = stream
            val inputSurface = stream.start()
            display = activeProjection.createVirtualDisplay(
                "DirectCast-Capture", width, height, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, inputSurface, null, null
            )
            android.os.Handler(mainLooper).post {
                android.widget.Toast.makeText(this, "DirectCast: трансляция запущена", android.widget.Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            android.os.Handler(mainLooper).post {
                android.widget.Toast.makeText(this, "DirectCast: " + (e.message ?: "ошибка подключения"), android.widget.Toast.LENGTH_LONG).show()
            }
            stopSelf()
        }
    }

    override fun onDestroy() {
        try { display?.release() } catch (_: Exception) { }
        display = null
        try { sender?.stop() } catch (_: Exception) { }
        sender = null
        try { projection?.stop() } catch (_: Exception) { }
        projection = null
        try { socket?.close() } catch (_: Exception) { }
        socket = null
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
