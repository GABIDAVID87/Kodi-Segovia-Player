package com.segovia.kodiplayer

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.BufferedInputStream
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
 * Publica temporalmente un archivo local en la red Wi-Fi para que Chromecast
 * pueda leerlo. Admite HTTP Range (206), necesario para buscar dentro del video.
 */
internal class LocalCastHttpServer(private val context: Context) {
    private var server: ServerSocket? = null
    private var worker: Thread? = null
    private var source: Uri? = null
    private var displayName: String = "video"
    private var cachedContentFile: java.io.File? = null
    private val running = AtomicBoolean(false)
    private val port = 0

    @Synchronized
    fun start(uri: Uri): String {
        // Los proveedores de Drive suelen entregar content://. Se copia a caché
        // para garantizar un archivo seekable y con tamaño conocido para HTTP Range.
        val servingUri = if (uri.scheme == "content") {
            val extension = uri.lastPathSegment?.substringAfterLast('.', "")?.takeIf {
                it.matches(Regex("[A-Za-z0-9]{1,8}"))
            }?.let { ".$it" } ?: ".media"
            val temp = java.io.File.createTempFile("segovia-cast-", extension, context.cacheDir)
            try {
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Google Drive no permitió abrir el contenido compartido")
                input.use { sourceStream ->
                    temp.outputStream().buffered().use { target -> sourceStream.copyTo(target) }
                }
                if (temp.length() <= 0L) throw IllegalStateException("El archivo recibido de Drive está vacío")
                cachedContentFile?.delete()
                cachedContentFile = temp
                Uri.fromFile(temp)
            } catch (t: Throwable) {
                temp.delete()
                throw t
            }
        } else uri
        source = servingUri
        displayName = uri.lastPathSegment?.takeIf { it.isNotBlank() } ?: "segovia-video"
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
        val ip = findLanAddress()
            ?: throw IllegalStateException("No se encontró una dirección IPv4 de la red Wi-Fi")
        return "http://$ip:${server!!.localPort}/${URLEncoder.encode(displayName, StandardCharsets.UTF_8.name()).replace("+", "%20")}"
    }

    @Synchronized
    fun stop() {
        running.set(false)
        runCatching { server?.close() }
        server = null
        worker = null
        source = null
        cachedContentFile?.delete()
        cachedContentFile = null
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
                // Permite comprobar periódicamente la señal de parada.
            } catch (_: Throwable) {
                if (running.get()) running.set(false)
            }
        }
    }

    private fun handle(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 15000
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

                val current = source ?: run {
                    writeError(client.getOutputStream(), 404, "Not Found")
                    return
                }
                val descriptor = openDescriptor(current) ?: run {
                    writeError(client.getOutputStream(), 404, "File Not Found")
                    return
                }
                descriptor.use { pfd ->
                    val file = FileInputStream(pfd.fileDescriptor)
                    file.use { stream ->
                        val channel = stream.channel
                        val length = pfd.statSize.takeIf { it >= 0 } ?: channel.size()
                        if (length <= 0L) {
                            writeError(client.getOutputStream(), 416, "Range Not Satisfiable")
                            return
                        }
                        var start = 0L
                        var end = length - 1
                        var partial = false
                        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                            val value = rangeHeader!!.substringAfter("bytes=").substringBefore(",")
                            val bounds = value.split("-", limit = 2)
                            val requestedStart = bounds.getOrNull(0)?.toLongOrNull()
                            val requestedEnd = bounds.getOrNull(1)?.toLongOrNull()
                            if (requestedStart == null && requestedEnd != null) {
                                start = (length - requestedEnd).coerceAtLeast(0L)
                            } else if (requestedStart != null) {
                                start = requestedStart
                                if (requestedEnd != null) end = requestedEnd.coerceAtMost(length - 1)
                            }
                            if (start >= length || end < start) {
                                val out = client.getOutputStream()
                                out.write(("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$length\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").toByteArray(StandardCharsets.US_ASCII))
                                out.flush()
                                return
                            }
                            partial = true
                        }
                        val count = end - start + 1
                        val mime = mimeType(displayName)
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
                            channel.position(start)
                            val buffer = ByteArray(128 * 1024)
                            var remaining = count
                            while (remaining > 0L) {
                                val read = stream.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                                if (read < 0) break
                                out.write(buffer, 0, read)
                                remaining -= read
                            }
                        }
                        out.flush()
                    }
                }
            } catch (_: Throwable) {
                // El cliente puede cerrar la conexión al cambiar de pista o buscar.
            }
        }
    }

    private fun openDescriptor(uri: Uri): ParcelFileDescriptor? {
        return when (uri.scheme) {
            "content" -> context.contentResolver.openFileDescriptor(uri, "r")
            "file" -> uri.path?.let { ParcelFileDescriptor.open(java.io.File(it), ParcelFileDescriptor.MODE_READ_ONLY) }
            "http", "https" -> null
            else -> {
                val path = uri.path ?: uri.toString()
                ParcelFileDescriptor.open(java.io.File(path), ParcelFileDescriptor.MODE_READ_ONLY)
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

    private fun findLanAddress(): String? {
        val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
        for (network in interfaces) {
            if (!network.isUp || network.isLoopback) continue
            for (address in Collections.list(network.inetAddresses)) {
                if (address is Inet4Address && !address.isLoopbackAddress && !address.isLinkLocalAddress) {
                    return address.hostAddress
                }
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
