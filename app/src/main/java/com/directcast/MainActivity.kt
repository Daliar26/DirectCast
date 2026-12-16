package com.directcast

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.net.wifi.WifiManager
import android.net.nsd.NsdManager
import android.content.pm.PackageManager
import android.view.Gravity
import android.view.WindowManager
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.view.TextureView
import android.view.Surface
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.ScrollView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.directcast.net.NetworkUtils
import com.directcast.net.NsdDiscovery
import com.directcast.receiver.TcpCastReceiver
import com.directcast.transfer.FileTransferReceiver
import com.directcast.transfer.FileTransferClient
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private lateinit var ipInput: EditText
    private var videoTexture: TextureView? = null
    private var videoOutputSurface: Surface? = null
    @Volatile private var incomingVideoWidth = 1280
    @Volatile private var incomingVideoHeight = 720
    private var videoDialog: Dialog? = null
    private lateinit var qualitySpinner: Spinner
    private val io = Executors.newCachedThreadPool()
    @Volatile private var receiver: TcpCastReceiver? = null
    private var fileReceiver: FileTransferReceiver? = null
    @Volatile private var discoverySocket: DatagramSocket? = null
    @Volatile private var nsdRegistration: NsdManager.RegistrationListener? = null
    @Volatile private var destroying = false
    @Volatile private var searchingReceiver = false
    private val projectionRequest = 4107
    private val audioPermissionRequest = 4108
    private val filePickerRequest = 4109
    private var pendingCaptureIp: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        startDiscoveryResponder()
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
            text = "Передача экрана между телефонами по локальной сети"
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 18)
        })
        ipInput = EditText(this).apply {
            hint = "IP телефона-приёмника (192.168.1.20)"
            setSingleLine(true)
        }
        root.addView(ipInput, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        qualitySpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("720p · 30 FPS", "1080p · 30 FPS", "1080p · 60 FPS"))
            setSelection(1)
        }
        root.addView(qualitySpinner, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(Button(this).apply {
            text = "Я передатчик"
            setOnClickListener { startAutomaticSenderSearch() }
        }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(Button(this).apply {
            text = "Транслировать экран"
            setOnClickListener {
                val ip = NetworkUtils.normalizeIpInput(ipInput.text.toString())
                if (NetworkUtils.isPrivateIpv4(ip)) requestScreenCapture(ip)
                else startAutomaticSenderSearch()
            }
        }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(Button(this).apply {
            text = "Передать файл или видео"
            setOnClickListener {
                val ip = NetworkUtils.normalizeIpInput(ipInput.text.toString())
                if (NetworkUtils.isPrivateIpv4(ip)) {
                    openFilePickerFor(ip)
                } else {
                    status.text = "Ищу приёмник перед выбором файла…"
                    Toast.makeText(this@MainActivity, "Поиск приёмника в локальной сети", Toast.LENGTH_SHORT).show()
                    io.execute {
                        var found: String? = null
                        while (!destroying && found == null) {
                            found = NetworkUtils.discoverReceiverIp(applicationContext, 1800)
                        }
                        val address = found
                        runOnUiThread {
                            if (address != null && !isFinishing && !isDestroyed) {
                                ipInput.setText(address)
                                openFilePickerFor(address)
                            }
                        }
                    }
                }
            }
        }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(Button(this).apply {
            text = "Я приёмник"
            setOnClickListener { startReceiver() }
        }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(Button(this).apply {
            text = "Остановить"
            setOnClickListener {
                searchingReceiver = false
                stopService(Intent(this@MainActivity, ScreenCastService::class.java))
                receiver?.stop()
                receiver = null
                dismissFullscreenVideo()
                fileReceiver?.stop()
                fileReceiver = null
                NsdDiscovery.stopAdvertising(applicationContext, nsdRegistration)
                nsdRegistration = null
                status.text = "Остановлено."
            }
        }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        status = TextView(this).apply {
            text = "Готово. Оба телефона должны быть в одной Wi-Fi сети."
            textSize = 14f
            setPadding(0, 14, 0, 12)
        }
        root.addView(status, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(root, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })
    }

    /**
     * Opens the incoming stream immediately in a dedicated full-screen viewer.
     * The preview is deliberately not embedded in the scrolling home page.
     */
    private fun showFullscreenVideo() {
        if (isFinishing || isDestroyed || videoDialog?.isShowing == true) return

        val dialog = Dialog(this)
        val frame = FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
        }
        val texture = TextureView(this)
        videoTexture = texture
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                videoOutputSurface?.release()
                videoOutputSurface = Surface(surfaceTexture)
                receiver?.setSurface(videoOutputSurface)
                applyCenterCropTransform()
            }
            override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                applyCenterCropTransform()
            }
            override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                receiver?.setSurface(null)
                videoOutputSurface?.release()
                videoOutputSurface = null
                return true
            }
            override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
        }
        frame.addView(texture, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        val close = Button(this).apply {
            text = "Свернуть"
            setTextColor(android.graphics.Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            setOnClickListener { dialog.dismiss() }
        }
        frame.addView(close, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply {
            val margin = (16 * resources.displayMetrics.density).toInt()
            setMargins(margin, margin, margin, margin)
        })

        dialog.setContentView(frame)
        dialog.setCancelable(true)
        dialog.setOnDismissListener {
            receiver?.setSurface(null)
            videoOutputSurface?.release()
            videoOutputSurface = null
            videoTexture = null
            if (videoDialog === dialog) videoDialog = null
        }
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.black)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            decorView.systemUiVisibility = (
                android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                    or android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
        videoDialog = dialog
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    private fun dismissFullscreenVideo() {
        val dialog = videoDialog
        videoDialog = null
        if (dialog?.isShowing == true) dialog.dismiss()
        videoSurfaceCleanup()
    }

    private fun videoSurfaceCleanup() {
        receiver?.setSurface(null)
        videoOutputSurface?.release()
        videoOutputSurface = null
        videoTexture = null
    }

    private fun applyCenterCropTransform() {
        val view = videoTexture ?: return
        val vw = view.width.toFloat()
        val vh = view.height.toFloat()
        val sw = incomingVideoWidth.toFloat()
        val sh = incomingVideoHeight.toFloat()
        if (vw <= 0f || vh <= 0f || sw <= 0f || sh <= 0f) return

        // Scale uniformly until the entire screen is covered, then crop the excess.
        val scale = maxOf(vw / sw, vh / sh)
        val scaledWidth = sw * scale
        val scaledHeight = sh * scale
        val dx = (vw - scaledWidth) / 2f
        val dy = (vh - scaledHeight) / 2f
        val source = RectF(0f, 0f, sw, sh)
        val destination = RectF(dx, dy, dx + scaledWidth, dy + scaledHeight)
        val matrix = Matrix().apply { setRectToRect(source, destination, Matrix.ScaleToFit.FILL) }
        view.setTransform(matrix)
    }

    private fun openFilePickerFor(ip: String) {
        pendingCaptureIp = ip
        status.text = "Приёмник найден: $ip. Выберите файл для отправки."
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            startActivityForResult(pick, filePickerRequest)
        } catch (e: Exception) {
            status.text = "Не удалось открыть выбор файла: " + e.message
            Toast.makeText(this, "Не удалось открыть выбор файла", Toast.LENGTH_LONG).show()
        }
    }

    private fun requestScreenCapture(ip: String) {
        pendingCaptureIp = ip
        status.text = "Подготовка трансляции на $ip…"
        Toast.makeText(this, "Подключение к приёмнику $ip", Toast.LENGTH_SHORT).show()
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), audioPermissionRequest)
        } else {
            launchProjectionConsent()
        }
    }

    private fun startReceiver() {
        if (receiver != null) {
            status.text = "Приёмник уже запущен."
            return
        }
        receiver = TcpCastReceiver(
            onStatus = { message ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        status.text = message
                        when {
                            message.startsWith("Подключён отправитель:") -> showFullscreenVideo()
                            message.startsWith("Соединение завершено") -> dismissFullscreenVideo()
                            message.startsWith("Ошибка приёмника:") -> dismissFullscreenVideo()
                        }
                    }
                }
            },
            onVideoSize = { width, height ->
                incomingVideoWidth = width
                incomingVideoHeight = height
                runOnUiThread { applyCenterCropTransform() }
            }
        ).also { it.start() }
        if (fileReceiver == null) {
            fileReceiver = FileTransferReceiver(this, onStatus = { message ->
                runOnUiThread { if (!isFinishing && !isDestroyed) status.text = message }
            }).also { it.start() }
        }
        nsdRegistration = NsdDiscovery.advertise(applicationContext, 5001)
        status.text = if (nsdRegistration != null) {
            "Приёмник запущен и объявлен в сети через mDNS. Ожидаю подключения…"
        } else {
            "Приёмник запущен. mDNS-регистрация не удалась; доступен резервный поиск."
        }
        Toast.makeText(this, "DirectCast: приёмник запущен", Toast.LENGTH_SHORT).show()
    }

    private fun startAutomaticSenderSearch() {
        if (searchingReceiver) return
        searchingReceiver = true
        status.text = "Поиск приёмника в Wi-Fi сети…"
        Toast.makeText(this, "Ищу приёмник в этой Wi-Fi сети", Toast.LENGTH_SHORT).show()
        io.execute {
            while (searchingReceiver && !destroying) {
                val found = NetworkUtils.discoverReceiverIp(applicationContext, 1500)
                if (found != null) {
                    searchingReceiver = false
                    runOnUiThread {
                        if (isFinishing || isDestroyed || destroying) return@runOnUiThread
                        pendingCaptureIp = found
                        ipInput.setText(found)
                        status.text = "Приёмник найден: $found. Подготовка подключения…"
                        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), audioPermissionRequest)
                        } else {
                            launchProjectionConsent()
                        }
                    }
                    break
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && searchingReceiver) {
                        status.text = "Ищу приёмник… Убедитесь, что на втором устройстве нажали «Я приёмник»."
                    }
                }
            }
        }
    }

    private fun startDiscoveryResponder() {
        io.execute {
            var multicastLock: WifiManager.MulticastLock? = null
            try {
                val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
                multicastLock = wifi.createMulticastLock("DirectCastDiscovery").apply {
                    setReferenceCounted(false)
                    acquire()
                }
                while (!destroying) {
                    var socket: DatagramSocket? = null
                    try {
                        socket = DatagramSocket(null).apply {
                            reuseAddress = true
                            broadcast = true
                        }
                        val connectivity = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
                        val wifiNetwork = connectivity.allNetworks.firstOrNull { network ->
                            connectivity.getNetworkCapabilities(network)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
                        }
                        if (wifiNetwork != null) try { wifiNetwork.bindSocket(socket) } catch (_: Exception) { /* retain default-route fallback */ }
                        socket.bind(java.net.InetSocketAddress("0.0.0.0", NetworkUtils.DISCOVERY_PORT))
                        discoverySocket = socket
                        val buffer = ByteArray(128)
                        while (!destroying && !socket.isClosed) {
                            val packet = DatagramPacket(buffer, buffer.size)
                            socket.receive(packet)
                            val request = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                            if (request == NetworkUtils.PROBE_PAYLOAD && receiver != null) {
                                val response = "DIRECTCAST_RECEIVER_V1".toByteArray(Charsets.UTF_8)
                                socket.send(DatagramPacket(response, response.size, packet.address, packet.port))
                            }
                        }
                    } catch (_: Exception) {
                        if (!destroying) {
                            try { Thread.sleep(700L) } catch (_: InterruptedException) { break }
                        }
                    } finally {
                        try { socket?.close() } catch (_: Exception) { }
                        if (discoverySocket === socket) discoverySocket = null
                    }
                }
            } finally {
                try { if (multicastLock?.isHeld == true) multicastLock?.release() } catch (_: Exception) { }
            }
        }
    }

    private fun launchProjectionConsent() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), projectionRequest)
        status.text = "Ожидание разрешения на захват экрана…"
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == audioPermissionRequest) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                launchProjectionConsent()
            } else {
                status.text = "Захват системного звука запрещён. Можно продолжить только с видео."
                launchProjectionConsent()
            }
        }
    }

    @Deprecated("Deprecated in Android API; retained for broad device compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == filePickerRequest) {
            if (resultCode == Activity.RESULT_OK && data?.data != null) {
                val uri = data.data!!
                val host = pendingCaptureIp ?: NetworkUtils.normalizeIpInput(ipInput.text.toString())
                if (!NetworkUtils.isPrivateIpv4(host)) {
                    status.text = "Передача отменена: разрешены только локальные IP."
                    return
                }
                status.text = "Подготовка передачи файла…"
                io.execute {
                    try {
                        FileTransferClient.send(this, uri, host) { sent, total ->
                            val percent = if (total > 0) (sent * 100 / total).toInt() else 100
                            runOnUiThread { if (!isFinishing && !isDestroyed) status.text = "Передача файла: $percent%" }
                        }
                        runOnUiThread { if (!isFinishing && !isDestroyed) status.text = "Передача файла завершена." }
                    } catch (e: Exception) {
                        runOnUiThread { if (!isFinishing && !isDestroyed) status.text = "Ошибка передачи: ${e.message}" }
                    }
                }
            }
        } else if (requestCode == projectionRequest) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                val ip = pendingCaptureIp ?: NetworkUtils.normalizeIpInput(ipInput.text.toString())
                if (!NetworkUtils.isPrivateIpv4(ip)) {
                    status.text = "Трансляция отменена: разрешены только локальные IP."
                    return
                }
                val intent = Intent(this, ScreenCastService::class.java).apply {
                    putExtra(ScreenCastService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(ScreenCastService.EXTRA_RESULT_DATA, data)
                    putExtra(ScreenCastService.EXTRA_HOST, ip)
                    putExtra(ScreenCastService.EXTRA_QUALITY_MODE, qualitySpinner.selectedItemPosition)
                }
                androidx.core.content.ContextCompat.startForegroundService(this, intent)
                status.text = "Запуск трансляции на $ip…"
            } else status.text = "Разрешение на захват экрана не предоставлено."
        }
    }

    override fun onDestroy() {
        destroying = true
        discoverySocket?.close()
        NsdDiscovery.stopAdvertising(applicationContext, nsdRegistration)
        nsdRegistration = null
        receiver?.stop()
        fileReceiver?.stop()
        io.shutdownNow()
        super.onDestroy()
    }
}
