package com.directcast.transfer

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.OpenableColumns
import com.directcast.net.NetworkUtils
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest

object FileTransferClient {
    private const val PORT = 5002
    private const val MAX_FILE_BYTES = 8L * 1024L * 1024L * 1024L
    private const val ACK_OK = 1

    fun send(context: Context, uri: Uri, host: String, onProgress: (Long, Long) -> Unit) {
        require(NetworkUtils.isPrivateIpv4(host)) { "Передача разрешена только на локальные IPv4-адреса" }
        val metadata = queryMetadata(context, uri)
        require(metadata.second in 0..MAX_FILE_BYTES) { "Не удалось определить размер файла или файл слишком большой" }
        val nameBytes = metadata.first.toByteArray(Charsets.UTF_8)
        require(nameBytes.size in 1..1024) { "Некорректное имя файла" }
        val input = context.contentResolver.openInputStream(uri) ?: error("Не удалось открыть выбранный файл")
        input.use { source ->
            Socket().use { socket ->
                socket.tcpNoDelay = true
                socket.soTimeout = 120_000
                socket.connect(InetSocketAddress(host, PORT), 10_000)
                val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 256 * 1024))
                output.writeInt(nameBytes.size)
                output.write(nameBytes)
                output.writeLong(metadata.second)
                val buffer = ByteArray(256 * 1024)
                var sent = 0L
                val digest = MessageDigest.getInstance("SHA-256")
                while (sent < metadata.second) {
                    val count = source.read(buffer, 0, minOf(buffer.size.toLong(), metadata.second - sent).toInt())
                    if (count < 0) throw IllegalStateException("Источник завершился раньше заявленного размера")
                    if (count == 0) continue
                    output.write(buffer, 0, count)
                    digest.update(buffer, 0, count)
                    sent += count
                    onProgress(sent, metadata.second)
                }
                output.write(digest.digest())
                output.flush()
                socket.shutdownOutput()
                val ack = socket.getInputStream().read()
                check(ack == ACK_OK) { "Приёмник не подтвердил сохранение файла (код: $ack)" }
            }
        }
    }

    private fun queryMetadata(context: Context, uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "DirectCast_file"
        var size = -1L
        val cursor: Cursor? = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val nameIndex = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = it.getColumnIndex(OpenableColumns.SIZE)
                if (nameIndex >= 0) name = it.getString(nameIndex) ?: name
                if (sizeIndex >= 0 && !it.isNull(sizeIndex)) size = it.getLong(sizeIndex)
            }
        }
        return name to size
    }
}
