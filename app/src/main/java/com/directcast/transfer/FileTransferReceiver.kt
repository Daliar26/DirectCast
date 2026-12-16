package com.directcast.transfer

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import com.directcast.net.NetworkUtils
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

class FileTransferReceiver(
    private val context: Context,
    private val onStatus: (String) -> Unit,
    private val port: Int = 5002
) {
    companion object {
        private const val MAX_NAME_BYTES = 1024
        private const val MAX_FILE_BYTES = 8L * 1024L * 1024L * 1024L
        private const val ACK_OK = 1
    }

    private val running = AtomicBoolean(false)
    @Volatile private var server: ServerSocket? = null
    @Volatile private var client: java.net.Socket? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        Thread({
            try {
                val listening = ServerSocket().apply { reuseAddress = true; bind(java.net.InetSocketAddress(port)) }
                server = listening
                onStatus("Приём файлов готов. Порт $port.")
                while (running.get()) {
                    val socket = listening.accept()
                    val remoteHost = socket.inetAddress.hostAddress.orEmpty()
                    if (!NetworkUtils.isPrivateIpv4(remoteHost)) {
                        try { socket.close() } catch (_: Exception) { }
                        onStatus("Отклонено файловое соединение не из локальной сети.")
                        continue
                    }
                    client = socket
                    socket.soTimeout = 120_000
                    try { receiveOne(socket) }
                    catch (e: Exception) { onStatus("Ошибка передачи файла: ${e.message}") }
                    finally { try { socket.close() } catch (_: Exception) { }; client = null }
                }
            } catch (e: Exception) {
                if (running.get()) onStatus("Сервер файлов: ${e.message}")
            } finally { running.set(false) }
        }, "DirectCast-FileReceiver").start()
    }

    private fun receiveOne(socket: java.net.Socket) {
        val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 256 * 1024))
        val nameLength = input.readInt()
        require(nameLength in 1..MAX_NAME_BYTES) { "Некорректное имя файла" }
        val nameBytes = ByteArray(nameLength)
        input.readFully(nameBytes)
        val rawName = String(nameBytes, Charsets.UTF_8)
        val name = File(rawName).name.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(180).ifBlank { "DirectCast_file" }
        val size = input.readLong()
        require(size in 0..MAX_FILE_BYTES) { "Недопустимый размер файла: $size" }

        val extension = name.substringAfterLast('.', "").lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/DirectCast")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri: Uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("Не удалось создать файл в загрузках")
        try {
            val output = context.contentResolver.openOutputStream(uri, "w") ?: error("Не удалось открыть файл")
            val digest = MessageDigest.getInstance("SHA-256")
            output.use { out ->
                val buffer = ByteArray(256 * 1024)
                var remaining = size
                var received = 0L
                while (remaining > 0) {
                    val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (count < 0) throw IllegalStateException("Соединение оборвалось: $received из $size байт")
                    if (count == 0) continue
                    out.write(buffer, 0, count)
                    digest.update(buffer, 0, count)
                    remaining -= count
                    received += count
                }
            }
            val expectedDigest = ByteArray(32)
            input.readFully(expectedDigest)
            require(MessageDigest.isEqual(expectedDigest, digest.digest())) { "Контрольная сумма файла не совпала" }
            val published = context.contentResolver.update(
                uri,
                ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                null,
                null
            )
            check(published > 0) { "Не удалось опубликовать принятый файл" }
            socket.getOutputStream().write(ACK_OK)
            socket.getOutputStream().flush()
            onStatus("Файл сохранён: $name (${size / 1024} КБ), папка Download/DirectCast")
        } catch (e: Exception) {
            context.contentResolver.delete(uri, null, null)
            throw e
        }
    }

    fun stop() {
        running.set(false)
        try { client?.close() } catch (_: Exception) { }
        try { server?.close() } catch (_: Exception) { }
    }
}
