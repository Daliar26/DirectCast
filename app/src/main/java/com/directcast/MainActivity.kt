package com.directcast

import android.app.Activity
import android.Manifest
import android.content.pm.PackageManager
import android.app.Dialog
import android.content.Intent
import android.graphics.Matrix
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.directcast.net.NetworkUtils
import com.directcast.receiver.TcpCastReceiver
import com.directcast.transfer.FileTransferClient
import com.directcast.transfer.FileTransferReceiver
import androidx.core.content.FileProvider
import android.content.ActivityNotFoundException
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private lateinit var ipInput: EditText
    private val io = Executors.newCachedThreadPool()
    @Volatile private var receiver: TcpCastReceiver? = null
    @Volatile private var fileReceiver: FileTransferReceiver? = null
    @Volatile private var discoverySocket: DatagramSocket? = null
    private var viewerDialog: Dialog? = null
    @Volatile private var lastPeerStatusAtMs = 0L
    private var textureView: TextureView? = null
    private var decoderSurface: android.view.Surface? = null
    @Volatile private var videoWidth = 1280
    @Volatile private var videoHeight = 720
    private val projectionRequest = 4107
    private val fileRequest = 4108
    private val audioPermissionRequest = 4109

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        startDiscoveryResponder()
        // Keep this device discoverable and ready to accept a peer immediately.
        // Previously discovery replies were sent only when the user manually
        // pressed "Принимать трансляцию и файлы", so two idle app instances
        // could not find one another.
        startReceiver()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22, 24, 22, 18)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        root.addView(TextView(this).apply {
            text = "DirectCast"
            textSize = 28f
            gravity = Gravity.CENTER
        }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(TextView(this).apply {
            text = "Передача экрана по локальной Wi-Fi сети"
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 18)
        })
        ipInput = EditText(this).apply {
            hint = "IP приёмника (необязательно — поиск автоматически)"
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
        }
        root.addView(ipInput, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(Button(this).apply {
            text = "Найти приёмник в сети"
            setOnClickListener {
                status.text = "Поиск устройства…"
                io.execute {
                    val found = NetworkUtils.discoverReceiverIp(3500)
                    runOnUiThread {
                        if (found != null) ipInput.setText(found)
                        status.text = if (found == null) {
                            "Приёмник не найден. Проверьте одну Wi-Fi сеть и запущенный режим приёма."
                        } else "Найден приёмник: $found"
                    }
                }
            }
        }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(Button(this).apply {
            text = "Транслировать экран"
            setOnClickListener { requestScreenCapture() }
        }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(Button(this).apply {
            text = "Принимать трансляцию и файлы"
            setOnClickListener { startReceiver() }
        }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(Button(this).apply {
            text = "Передать видеофайл"
            setOnClickListener {
                val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "video/*"
                }
                startActivityForResult(picker, fileRequest)
            }
        }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(Button(this).apply {
            text = "Остановить"
            setOnClickListener { stopAll() }
        }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        status = TextView(this).apply {
            text = "Готово. Для подключения оба устройства должны быть в одной локальной Wi-Fi сети."
            textSize = 14f
            setPadding(0, 14, 0, 12)
        }
        root.addView(status, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun requestScreenCapture() {
        val ip = NetworkUtils.normalizeIpInput(ipInput.text.toString())
        val valid = ip.isBlank() || (ip.matches(Regex("^(\\d{1,3}\\.){3}\\d{1,3}$")) &&
            ip.split(".").all { it.toIntOrNull() in 0..255 })
        if (!valid) {
            status.text = "Введите корректный IPv4 или оставьте поле пустым для автоматического поиска."
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status.text = "Разрешите доступ к аудио для передачи системного звука."
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), audioPermissionRequest)
        } else {
            beginScreenCapture()
        }
    }

    private fun beginScreenCapture() {
        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            startActivityForResult(manager.createScreenCaptureIntent(), projectionRequest)
            status.text = "Ожидание разрешения на захват экрана…"
        } catch (e: Exception) {
            status.text = "Не удалось запросить захват экрана: ${e.message}"
        }
    }

    @Deprecated("Deprecated in Android API; retained for broad device compatibility")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == audioPermissionRequest) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                status.text = "Доступ к системному звуку разрешён."
            } else {
                status.text = "Продолжу передачу изображения без системного звука."
            }
            beginScreenCapture()
        }
    }

    private fun startReceiver() {
        if (receiver != null) {
            status.text = "Приёмник уже запущен."
            return
        }
        val newReceiver = TcpCastReceiver { message ->
            runOnUiThread {
                status.text = message
                when {
                    message.startsWith("Подключён отправитель:") -> showFullscreenViewer()
                    message.startsWith("Поток ") -> {
                        Regex("(\\d+)×(\\d+)").find(message)?.let {
                            videoWidth = it.groupValues[1].toIntOrNull() ?: videoWidth
                            videoHeight = it.groupValues[2].toIntOrNull() ?: videoHeight
                            applyCenterCrop()
                        }
                    }
                    message.startsWith("Соединение завершено") -> hideFullscreenViewer()
                }
            }
        }
        receiver = newReceiver
        newReceiver.start()
        fileReceiver = FileTransferReceiver(
            this,
            { message -> runOnUiThread { if (!isFinishing) status.text = message } },
            { file -> runOnUiThread { if (!isFinishing) openReceivedVideo(file) } }
        ).also { it.start() }
        status.text = "Приёмник запущен. Ожидание трансляции и файлов…"
    }

    private fun showFullscreenViewer() {
        if (isFinishing || viewerDialog?.isShowing == true) return
        val texture = TextureView(this)
        textureView = texture
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surfaceTexture: android.graphics.SurfaceTexture, width: Int, height: Int) {
                decoderSurface?.release()
                decoderSurface = android.view.Surface(surfaceTexture)
                receiver?.setSurface(decoderSurface)
                applyCenterCrop()
            }
            override fun onSurfaceTextureSizeChanged(surface: android.graphics.SurfaceTexture, width: Int, height: Int) {
                applyCenterCrop()
            }
            override fun onSurfaceTextureDestroyed(surface: android.graphics.SurfaceTexture): Boolean {
                receiver?.setSurface(null)
                decoderSurface?.release()
                decoderSurface = null
                return true
            }
            override fun onSurfaceTextureUpdated(surface: android.graphics.SurfaceTexture) = Unit
        }
        val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.setContentView(texture)
        dialog.setOnDismissListener {
            receiver?.setSurface(null)
            decoderSurface?.release()
            decoderSurface = null
            textureView = null
            viewerDialog = null
        }
        viewerDialog = dialog
        dialog.show()
        dialog.window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersiveMode(dialog.window?.decorView)
    }

    private fun applyImmersiveMode(view: View?) {
        if (view == null) return
        view.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )
        view.setOnSystemUiVisibilityChangeListener { visibility ->
            if (visibility and View.SYSTEM_UI_FLAG_FULLSCREEN == 0) {
                view.postDelayed({ applyImmersiveMode(view) }, 250)
            }
        }
    }

    private fun applyCenterCrop() {
        val view = textureView ?: return
        val viewWidth = view.width.toFloat()
        val viewHeight = view.height.toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f || videoWidth <= 0 || videoHeight <= 0) return

        // TextureView initially maps the decoder buffer to the view bounds.
        // Compensate for that mapping, then crop uniformly without distorting the picture.
        val videoRatio = videoWidth.toFloat() / videoHeight.toFloat()
        val viewRatio = viewWidth / viewHeight
        val matrix = Matrix()
        val scaleX: Float
        val scaleY: Float
        if (viewRatio > videoRatio) {
            scaleX = 1f
            scaleY = viewRatio / videoRatio
        } else {
            scaleX = videoRatio / viewRatio
            scaleY = 1f
        }
        matrix.setScale(scaleX, scaleY, viewWidth / 2f, viewHeight / 2f)
        view.setTransform(matrix)
    }

    private fun hideFullscreenViewer() {
        if (viewerDialog?.isShowing == true) viewerDialog?.dismiss()
    }

    private fun stopAll() {
        stopService(Intent(this, ScreenCastService::class.java))
        receiver?.stop()
        receiver = null
        fileReceiver?.stop()
        fileReceiver = null
        hideFullscreenViewer()
        status.text = "Остановлено."
    }

    private fun openReceivedVideo(file: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val player = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(player, "Открыть полученное видео"))
            status.text = "Файл получен: ${file.name}"
        } catch (_: ActivityNotFoundException) {
            status.text = "Файл сохранён: ${file.absolutePath}. На приёмнике нет видеоплеера."
        } catch (e: Exception) {
            status.text = "Файл сохранён, но не удалось открыть: ${e.message}"
        }
    }

    private fun startDiscoveryResponder() {
        io.execute {
            try {
                val socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 500
                    bind(java.net.InetSocketAddress(InetAddress.getByName("0.0.0.0"), NetworkUtils.DISCOVERY_PORT))
                }
                discoverySocket = socket
                val buffer = ByteArray(128)
                var lastBeaconAt = 0L
                while (!socket.isClosed) {
                    val now = System.currentTimeMillis()
                    if (receiver != null && now - lastBeaconAt >= 1000L) {
                        val beacon = NetworkUtils.RECEIVER_BEACON.toByteArray(Charsets.UTF_8)
                        for (target in NetworkUtils.broadcastAddresses()) {
                            try { socket.send(DatagramPacket(beacon, beacon.size, target, NetworkUtils.DISCOVERY_PORT)) } catch (_: Exception) { }
                        }
                        lastBeaconAt = now
                    }
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                        val message = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                        when {
                            message == NetworkUtils.PROBE_PAYLOAD && receiver != null -> {
                                val response = "DIRECTCAST_RECEIVER_V1".toByteArray(Charsets.UTF_8)
                                socket.send(DatagramPacket(response, response.size, packet.address, packet.port))
                            }
                            message == NetworkUtils.SENDER_BEACON -> {
                                val peerIp = packet.address.hostAddress ?: "неизвестен"
                                val eventAt = System.currentTimeMillis()
                                if (eventAt - lastPeerStatusAtMs > 3000L) {
                                    lastPeerStatusAtMs = eventAt
                                    runOnUiThread { if (!isFinishing && receiver != null) status.text = "Найден передатчик: $peerIp" }
                                }
                            }
                        }
                    } catch (_: SocketTimeoutException) { }
                }
            } catch (_: Exception) {
                // Socket closure is expected when the activity is destroyed.
            }
        }
    }
    @Deprecated("Deprecated in Android API; retained for broad device compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == fileRequest) {
            val uri = data?.data
            if (resultCode == Activity.RESULT_OK && uri != null) {
                val ip = NetworkUtils.normalizeIpInput(ipInput.text.toString())
                if (ip.isBlank()) {
                    status.text = "Сначала укажите IP приёмника или найдите его в сети."
                    return
                }
                status.text = "Подготовка видеофайла…"
                io.execute {
                    try {
                        FileTransferClient.send(applicationContext, uri, ip) { message ->
                            runOnUiThread { if (!isFinishing) status.text = message }
                        }
                        runOnUiThread { if (!isFinishing) status.text = "Передача файла завершена." }
                    } catch (e: Exception) {
                        runOnUiThread { if (!isFinishing) status.text = "Ошибка передачи файла: ${e.message}" }
                    }
                }
            } else {
                status.text = "Выбор файла отменён."
            }
            return
        }

        if (requestCode == projectionRequest) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                val ip = NetworkUtils.normalizeIpInput(ipInput.text.toString())
                val intent = Intent(this, ScreenCastService::class.java).apply {
                    putExtra(ScreenCastService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(ScreenCastService.EXTRA_RESULT_DATA, data)
                    putExtra(ScreenCastService.EXTRA_HOST, ip)
                }
                try {
                    ContextCompat.startForegroundService(this, intent)
                    status.text = if (ip.isBlank()) "Поиск приёмника и подключение…" else "Подключение к $ip…"
                } catch (e: Exception) {
                    status.text = "Не удалось запустить трансляцию: ${e.message}"
                }
            } else {
                status.text = "Разрешение на захват экрана не предоставлено."
            }
        }
    }

    override fun onDestroy() {
        discoverySocket?.close()
        receiver?.stop()
        receiver = null
        fileReceiver?.stop()
        fileReceiver = null
        hideFullscreenViewer()
        io.shutdownNow()
        super.onDestroy()
    }
}
