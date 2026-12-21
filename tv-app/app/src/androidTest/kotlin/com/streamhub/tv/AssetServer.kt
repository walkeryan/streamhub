package com.streamhub.tv

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Serves the test's assets over plain HTTP on the device itself, so a file is played the way the hub's
 * are: through the player's HTTP data source, with byte ranges.
 */
class AssetServer(private val context: Context) : AutoCloseable {
    private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val worker = thread(name = "asset-server", isDaemon = true) {
        while (!socket.isClosed) {
            val client = runCatching { socket.accept() }.getOrNull() ?: break
            thread(isDaemon = true) { runCatching { client.use(::answer) } }
        }
    }

    fun url(asset: String) = "http://127.0.0.1:${socket.localPort}/$asset"

    private fun answer(client: Socket) {
        val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.US_ASCII))
        val request = reader.readLine() ?: return
        var range: String? = null
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            if (line.startsWith("Range:", ignoreCase = true)) range = line.substringAfter(':').trim()
        }
        val name = request.split(' ').getOrNull(1)?.trimStart('/').orEmpty()
        val out = client.getOutputStream()
        val bytes = runCatching { context.assets.open(name).use { it.readBytes() } }.getOrNull()
        if (bytes == null) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        val from = range?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull()?.coerceIn(0, bytes.size) ?: 0
        val to = range?.substringAfter('-', "")?.toIntOrNull()?.coerceAtMost(bytes.size - 1) ?: (bytes.size - 1)
        val status = if (range != null) "206 Partial Content" else "200 OK"
        val head = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: video/mp4\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: ${to - from + 1}\r\n")
            if (range != null) append("Content-Range: bytes $from-$to/${bytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(bytes, from, to - from + 1)
        out.flush()
    }

    override fun close() {
        socket.close()
        worker.join(1_000)
    }
}
