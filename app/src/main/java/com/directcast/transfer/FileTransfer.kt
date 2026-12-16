package com.directcast.transfer

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

class FileTransferReceiver(
    context: Context,
    private val onStatus: (String) -> Unit,
    private val onFileReceived: (File) -> Unit
) {
    companion object {
        const val PORT = 5002
        private const val MAGIC = 0x44434631
        private const val MAX_FILE_BYTES = 8L * 1024L * 1024L * 1024L
    }

    private val appContext = context.applicationContext
    private val running = AtomicBoolean(false)
    @Volatile private var server: ServerSocket? = null
    @Volatile private var activeClient: Socket? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        Thread({
            try {
                server = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(PORT))
                }
                onStatus("Приём файлов включён. Порт $PORT.")
                while (running.get()) {
                    val client = server?.accept() ?: break
                    activeClient = client
                    try {
                        client.tcpNoDelay = true
                        receiveOne(client)
                    } catch (e: Exception) {
                        if (running.get()) onStatus("Ошибка приёма файла: ${e.message}")
                    } finally {
                        try { client.close() } catch (_: Exception) { }
                        activeClient = null
                    }
                }
            } catch (e: Exception) {
                if (running.get()) onStatus("Сервер файлов: ${e.message}")
            } finally {
                running.set(false)
                try { activeClient?.close() } catch (_: Exception) { }
                try { server?.close() } catch (_: Exception) { }
            }
        }, "DirectCast-FileReceiver").start()
    }

    private fun receiveOne(socket: Socket) {
        val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 64 * 1024))
        require(input.readInt() == MAGIC) { "Неизвестный формат передачи" }
        val rawName = input.readUTF()
        val name = sanitizeName(rawName)
        val expectedSize = input.readLong()
        require(expectedSize == -1L || expectedSize in 0..MAX_FILE_BYTES) { "Недопустимый размер файла" }

        val directory = File(
            appContext.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: File(appContext.filesDir, "Movies"),
            "DirectCast"
        )
        require(directory.exists() || directory.mkdirs()) { "Не удалось создать папку для видео" }
        val target = uniqueFile(directory, name)
        onStatus("Получение файла: $name")

        var received = 0L
        var lastReport = System.currentTimeMillis()
        try {
            BufferedOutputStream(FileOutputStream(target), 64 * 1024).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (expectedSize < 0L || received < expectedSize) {
                    val wanted = if (expectedSize < 0L) buffer.size else
                        minOf(buffer.size.toLong(), expectedSize - received).toInt()
                    val count = input.read(buffer, 0, wanted)
                    if (count < 0) {
                        if (expectedSize >= 0L) throw IllegalStateException("Передача оборвалась: $received из $expectedSize байт")
                        break
                    }
                    if (count == 0) continue
                    received += count
                    require(received <= MAX_FILE_BYTES) { "Файл превышает допустимый размер" }
                    output.write(buffer, 0, count)
                    val now = System.currentTimeMillis()
                    if (now - lastReport >= 1500L) {
                        onStatus("Получено ${formatBytes(received)}${if (expectedSize > 0) " из ${formatBytes(expectedSize)}" else ""}")
                        lastReport = now
                    }
                }
            }
            if (expectedSize >= 0L) require(received == expectedSize) { "Размер файла не совпал" }
            onStatus("Файл получен: ${target.name} (${formatBytes(received)})")
            onFileReceived(target)
        } catch (e: Exception) {
            target.delete()
            throw e
        }
    }

    fun stop() {
        running.set(false)
        try { activeClient?.close() } catch (_: Exception) { }
        try { server?.close() } catch (_: Exception) { }
    }

    private fun sanitizeName(value: String): String {
        val cleaned = value.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9А-Яа-яЁё._ -]"), "_")
            .trim()
            .trim('.')
            .take(180)
        return cleaned.ifBlank { "video.mp4" }
    }

    private fun uniqueFile(directory: File, name: String): File {
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val extension = if (dot > 0) name.substring(dot) else ""
        var candidate = File(directory, name)
        var index = 1
        while (candidate.exists()) {
            candidate = File(directory, "$base ($index)$extension")
            index++
        }
        return candidate
    }

    private fun formatBytes(value: Long): String {
        val mb = value / (1024.0 * 1024.0)
        return if (mb >= 1024.0) String.format("%.2f ГБ", mb / 1024.0)
        else String.format("%.1f МБ", mb)
    }
}

object FileTransferClient {
    private const val MAGIC = 0x44434631
    private const val MAX_FILE_BYTES = 8L * 1024L * 1024L * 1024L

    fun send(
        context: Context,
        uri: Uri,
        host: String,
        onProgress: (String) -> Unit = {}
    ) {
        val resolver = context.contentResolver
        val name = queryDisplayName(resolver, uri)
        val size = querySize(resolver, uri)
        require(size == -1L || size in 0..MAX_FILE_BYTES) { "Файл слишком большой" }
        val input = resolver.openInputStream(uri) ?: error("Не удалось открыть выбранный файл")

        input.use { source ->
            Socket().use { socket ->
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.connect(InetSocketAddress(host, FileTransferReceiver.PORT), 8000)
                val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 64 * 1024))
                output.writeInt(MAGIC)
                output.writeUTF(name.take(180))
                output.writeLong(size)

                val buffer = ByteArray(64 * 1024)
                var sent = 0L
                var lastReport = System.currentTimeMillis()
                if (size >= 0L) {
                    while (sent < size) {
                        val wanted = minOf(buffer.size.toLong(), size - sent).toInt()
                        val count = source.read(buffer, 0, wanted)
                        if (count < 0) throw IllegalStateException("Источник файла завершился раньше времени")
                        if (count == 0) continue
                        output.write(buffer, 0, count)
                        sent += count
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 1500L) {
                            onProgress("Отправлено ${formatBytes(sent)} из ${formatBytes(size)}")
                            lastReport = now
                        }
                    }
                } else {
                    while (true) {
                        val count = source.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        sent += count
                        require(sent <= MAX_FILE_BYTES) { "Файл слишком большой" }
                        output.write(buffer, 0, count)
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 1500L) {
                            onProgress("Отправлено ${formatBytes(sent)}")
                            lastReport = now
                        }
                    }
                }
                output.flush()
                onProgress("Передано ${formatBytes(sent)}")
            }
        }
    }

    private fun queryDisplayName(resolver: ContentResolver, uri: Uri): String {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) return cursor.getString(index) ?: "video.mp4"
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "video.mp4"
    }

    private fun querySize(resolver: ContentResolver, uri: Uri): Long {
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (index >= 0 && !cursor.isNull(index)) return cursor.getLong(index)
            }
        }
        return -1L
    }

    private fun formatBytes(value: Long): String {
        val mb = value / (1024.0 * 1024.0)
        return if (mb >= 1024.0) String.format("%.2f ГБ", mb / 1024.0)
        else String.format("%.1f МБ", mb)
    }
}
