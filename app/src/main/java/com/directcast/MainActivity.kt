package com.directcast

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.net.wifi.WifiManager
import android.content.pm.PackageManager
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.directcast.net.NetworkUtils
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
    private lateinit var surfaceView: SurfaceView
    private lateinit var qualitySpinner: Spinner
    private val io = Executors.newCachedThreadPool()
    @Volatile private var receiver: TcpCastReceiver? = null
    private var fileReceiver: FileTransferReceiver? = null
    @Volatile private var discoverySocket: DatagramSocket? = null
    @Volatile private var destroying = false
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
            text = "Найти приёмник в сети"
            setOnClickListener {
                status.text = "Поиск устройства…"
                io.execute {
                    val found = NetworkUtils.discoverReceiverIp(1800)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (found != null) ipInput.setText(found)
                        status.text = if (found == null) "Не найдено. Запустите приём на втором телефоне или введите IP вручную." else "Найден приёмник: $found"
                    }
                }
            }
        }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(Button(this).apply {
            text = "Транслировать экран"
            setOnClickListener {
                val ip = NetworkUtils.normalizeIpInput(ipInput.text.toString())
                try {
                    require(NetworkUtils.isPrivateIpv4(ip)) { "Нужен локальный IPv4" }
                    pendingCaptureIp = ip
                    if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), audioPermissionRequest)
                    } else launchProjectionConsent()
                    status.text = "Ожидание разрешения на захват экрана…"
                } catch (_: Exception) {
                    status.text = "Введите локальный IP телефона-приёмника (10.x, 172.16–31.x или 192.168.x)."
                }
            }
        }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(Button(this).apply {
            text = "Передать файл или видео"
            setOnClickListener {
                val ip = NetworkUtils.normalizeIpInput(ipInput.text.toString())
                if (!NetworkUtils.isPrivateIpv4(ip)) {
                    status.text = "Введите локальный IP телефона-приёмника."
                    return@setOnClickListener
                }
                pendingCaptureIp = ip
                val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                startActivityForResult(pick, filePickerRequest)
            }
        }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(Button(this).apply {
            text = "Принимать трансляцию и файлы"
            setOnClickListener { startReceiver() }
        }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(Button(this).apply {
            text = "Остановить"
            setOnClickListener {
                stopService(Intent(this@MainActivity, ScreenCastService::class.java))
                receiver?.stop()
                receiver = null
                fileReceiver?.stop()
                fileReceiver = null
                status.text = "Остановлено."
            }
        }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        status = TextView(this).apply {
            text = "Готово. Оба телефона должны быть в одной Wi-Fi сети."
            textSize = 14f
            setPadding(0, 14, 0, 12)
        }
        root.addView(status, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) { receiver?.setSurface(holder.surface) }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { receiver?.setSurface(holder.surface) }
            override fun surfaceDestroyed(holder: SurfaceHolder) { receiver?.setSurface(null) }
        })
        root.addView(surfaceView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 320))
        setContentView(root)
    }

    private fun startReceiver() {
        if (receiver != null) return
        receiver = TcpCastReceiver { message -> runOnUiThread { if (!isFinishing && !isDestroyed) status.text = message } }.also {
            if (surfaceView.holder.surface?.isValid == true) it.setSurface(surfaceView.holder.surface)
            it.start()
        }
        if (fileReceiver == null) {
            fileReceiver = FileTransferReceiver(this, onStatus = { message ->
                runOnUiThread { if (!isFinishing && !isDestroyed) status.text = message }
            }).also { it.start() }
        }
        status.text = "Приёмник запущен: экран — TCP 5001 + UDP 5003, файлы — TCP 5002."
    }

    private fun startDiscoveryResponder() {
        io.execute {
            var multicastLock: WifiManager.MulticastLock? = null
            try {
                val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
                multicastLock = wifi.createMulticastLock("DirectCastDiscovery").apply { setReferenceCounted(false); acquire() }
                val socket = DatagramSocket(NetworkUtils.DISCOVERY_PORT, InetAddress.getByName("0.0.0.0"))
                socket.broadcast = true
                discoverySocket = socket
                if (destroying) {
                    socket.close()
                    return@execute
                }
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
            } catch (_: Exception) { }
            finally {
                try { discoverySocket?.close() } catch (_: Exception) { }
                discoverySocket = null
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
        receiver?.stop()
        fileReceiver?.stop()
        io.shutdownNow()
        super.onDestroy()
    }
}
