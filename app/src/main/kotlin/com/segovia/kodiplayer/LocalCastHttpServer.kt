package com.segovia.kodiplayer

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.content.ContentResolver
import android.content.res.AssetFileDescriptor
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Publica una URI local/content:// por HTTP en la red Wi-Fi.
 *
 * IMPORTANTE: content:// se abre de nuevo para cada petición HTTP y se sirve
 * directamente desde el descriptor del proveedor. No se copia el video a cache.
 * Cada petición Range se resuelve leyendo/posicionando el descriptor desde su
 * inicio; así Chromecast puede pedir fragmentos y cambiar de posición.
 */
internal class LocalCastHttpServer(private val context: Context) {
    private var server: ServerSocket? = null
    private var worker: Thread? = null
    @Volatile private var source: Uri? = null
    @Volatile private var displayName: String = "video"
    @Volatile private var contentMime: String? = null
    private val running = AtomicBoolean(false)
    private val port = 0

    @Synchronized
    fun start(uri: Uri): String {
        if (uri.scheme !in listOf("content", "file")) {
            throw IllegalArgumentException("El servidor local Cast sólo admite URI content:// o file://")
        }
        // Comprobar que el proveedor puede abrir el contenido y obtener su tamaño,
        // sin leer ni copiar el archivo completo.
        val metadata = queryMetadata(uri)
        openAsset(uri).use { asset ->
            val length = assetLength(asset, uri, metadata.second)
            if (length <= 0L) {
                throw IllegalStateException("El proveedor no informó un tamaño válido para el video; no se puede ofrecer HTTP Range.")
            }
        }
        source = uri
        displayName = metadata.first ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "segovia-video"
        contentMime = runCatching { if (uri.scheme == "content") context.contentResolver.getType(uri) else null }.getOrNull()
        if (server == null || server?.isClosed != false) {
            val socket = ServerSocket(port, 8, java.net.InetAddress.getByName("0.0.0.0"))
            socket.soTimeout = 1000
            server = socket
            running.set(true)
            worker = Thread({ acceptLoop(socket) }, "Segovia-Cast-HTTP").apply {
                isDaemon = true
                start()
            }
        }
        val ip = findLanAddress() ?: throw IllegalStateException("No se encontró una dirección IPv4 de la red Wi-Fi")
        return "http://$ip:${server!!.localPort}/${URLEncoder.encode(displayName, StandardCharsets.UTF_8.name()).replace("+", "%20")}"
    }

    @Synchronized
    fun stop() {
        running.set(false)
        runCatching { server?.close() }
        server = null
        worker = null
        source = null
        contentMime = null
    }

    private fun acceptLoop(listener: ServerSocket) {
        while (running.get() && !listener.isClosed) {
            try {
                val client = listener.accept()
                Thread({ handle(client) }, "Segovia-Cast-Client").apply {
                    isDaemon = true
                    start()
                }
            } catch (_: SocketTimeoutException) {
                // Comprobar periódicamente la señal de parada.
            } catch (_: Throwable) {
                if (running.get()) running.set(false)
            }
        }
    }

    private fun handle(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 30000
            try {
                val input = BufferedInputStream(client.getInputStream())
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2 || (parts[0] != "GET" && parts[0] != "HEAD")) {
                    writeError(client.getOutputStream(), 405, "Method Not Allowed")
                    return
                }
                var rangeHeader: String? = null
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", true)) rangeHeader = line.substringAfter(":").trim()
                }

                val uri = source ?: run {
                    writeError(client.getOutputStream(), 404, "Not Found")
                    return
                }
                val metadata = queryMetadata(uri)
                val asset = try { openAsset(uri) } catch (t: Throwable) {
                    writeError(client.getOutputStream(), 502, "Unable to Open Source")
                    return
                }
                asset.use { afd ->
                    val length = assetLength(afd, uri, metadata.second)
                    if (length <= 0L) {
                        writeError(client.getOutputStream(), 503, "Source Size Unavailable")
                        return
                    }
                    var start = 0L
                    var end = length - 1L
                    var partial = false
                    if (rangeHeader != null && rangeHeader!!.startsWith("bytes=", true)) {
                        val value = rangeHeader!!.substringAfter("bytes=", "").substringBefore(",")
                        val bounds = value.split("-", limit = 2)
                        val requestedStart = bounds.getOrNull(0)?.toLongOrNull()
                        val requestedEnd = bounds.getOrNull(1)?.toLongOrNull()
                        when {
                            requestedStart == null && requestedEnd != null -> {
                                if (requestedEnd <= 0L) {
                                    writeRangeError(client.getOutputStream(), length)
                                    return
                                }
                                start = (length - requestedEnd).coerceAtLeast(0L)
                            }
                            requestedStart != null -> {
                                start = requestedStart
                                if (requestedEnd != null) end = requestedEnd.coerceAtMost(length - 1L)
                            }
                            else -> {
                                writeRangeError(client.getOutputStream(), length)
                                return
                            }
                        }
                        if (start >= length || end < start) {
                            writeRangeError(client.getOutputStream(), length)
                            return
                        }
                        partial = true
                    }
                    val count = end - start + 1L
                    val mime = contentMime ?: mimeType(displayName)
                    val out = client.getOutputStream()
                    val headers = buildString {
                        append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                        append("Content-Type: ").append(mime).append("\r\n")
                        append("Content-Length: ").append(count).append("\r\n")
                        append("Accept-Ranges: bytes\r\n")
                        if (partial) append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(length).append("\r\n")
                        append("Access-Control-Allow-Origin: *\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(headers.toByteArray(StandardCharsets.US_ASCII))
                    if (parts[0] == "GET") {
                        val stream = FileInputStream(afd.fileDescriptor)
                        try {
                            val absoluteOffset = afd.startOffset + start
                            val positioned = runCatching {
                                stream.channel.position(absoluteOffset)
                                true
                            }.getOrDefault(false)
                            if (!positioned) {
                                // Algunos ContentProvider entregan un pipe no seekable.
                                // Reabrimos desde el inicio y descartamos bytes hasta el Range
                                // solicitado. No se almacena el contenido en el dispositivo.
                                skipFully(stream, absoluteOffset)
                            }
                            val buffer = ByteArray(128 * 1024)
                            var remaining = count
                            while (remaining > 0L) {
                                val read = stream.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                                if (read < 0) break
                                out.write(buffer, 0, read)
                                remaining -= read
                            }
                        } finally {
                            runCatching { stream.close() }
                        }
                    }
                    out.flush()
                }
            } catch (_: Throwable) {
                // Chromecast puede cerrar una conexión al buscar o cambiar de pista.
            }
        }
    }

    private fun openAsset(uri: Uri): AssetFileDescriptor {
        return when (uri.scheme) {
            "content" -> context.contentResolver.openAssetFileDescriptor(uri, "r")
                ?: throw IllegalStateException("El proveedor no pudo abrir el archivo")
            "file" -> {
                val path = uri.path ?: throw IllegalArgumentException("Ruta de archivo vacía")
                AssetFileDescriptor(
                    ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY),
                    0L,
                    AssetFileDescriptor.UNKNOWN_LENGTH
                )
            }
            else -> throw IllegalArgumentException("Esquema no admitido: ${uri.scheme}")
        }
    }

    private fun queryMetadata(uri: Uri): Pair<String?, Long> {
        if (uri.scheme != "content") return Pair(uri.lastPathSegment, -1L)
        var name: String? = null
        var size = -1L
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIndex >= 0) name = cursor.getString(nameIndex)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
                }
            }
        }
        return Pair(name, size)
    }

    private fun assetLength(asset: AssetFileDescriptor, uri: Uri, queriedSize: Long): Long {
        if (asset.length >= 0L) return asset.length
        val stat = asset.parcelFileDescriptor.statSize
        if (stat >= 0L) return (stat - asset.startOffset).coerceAtLeast(0L)
        return queriedSize
    }

    private fun skipFully(stream: FileInputStream, bytes: Long) {
        var remaining = bytes
        val buffer = ByteArray(64 * 1024)
        while (remaining > 0L) {
            val skipped = stream.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val read = stream.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (read < 0) throw java.io.EOFException("No se pudo alcanzar el fragmento solicitado")
                remaining -= read
            }
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val bytes = java.io.ByteArrayOutputStream()
        while (bytes.size() < 8192) {
            val value = input.read()
            if (value == -1) return if (bytes.size() == 0) null else bytes.toString("UTF-8")
            if (value == 10) break
            if (value != 13) bytes.write(value)
        }
        return bytes.toString("UTF-8")
    }

    private fun writeError(out: OutputStream, code: Int, reason: String) {
        val body = reason.toByteArray(StandardCharsets.UTF_8)
        out.write("HTTP/1.1 $code $reason\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        out.write(body)
        out.flush()
    }

    private fun writeRangeError(out: OutputStream, length: Long) {
        out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$length\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        out.flush()
    }

    private fun findLanAddress(): String? {
        val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
        for (network in interfaces) {
            if (!network.isUp || network.isLoopback) continue
            for (address in Collections.list(network.inetAddresses)) {
                if (address is Inet4Address && !address.isLoopbackAddress && !address.isLinkLocalAddress) return address.hostAddress
            }
        }
        return null
    }

    private fun mimeType(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "mkv" -> "video/x-matroska"
        "mp4", "m4v" -> "video/mp4"
        "m3u8" -> "application/x-mpegURL"
        "mpd" -> "application/dash+xml"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"
        "ts" -> "video/mp2t"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        else -> "application/octet-stream"
    }
}
