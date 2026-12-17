package app.hermes.android

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.buffer
import okio.sink
import okio.source
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Gecko's data: documents have no storage origin. Hand a single in-memory document to
 * the bundled engine over loopback. The port remains stable for storage, the path is
 * single use, and the listener closes as soon as the document is delivered.
 * No file mapping, proxy, app credentials, native bridge or general-purpose listener.
 */
internal object PreviewOrigin {
    private val delivery = Mutex()
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    private fun listener(port: Int): ServerSocket {
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.soTimeout = 300
            socket.bind(InetSocketAddress(loopback, port), 4)
            return socket
        } catch (failure: IOException) {
            socket.close()
            throw failure
        }
    }

    suspend fun deliver(
        context: Context,
        html: ByteArray,
        navigate: (String) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("document-origin", Context.MODE_PRIVATE)
        delivery.withLock {
            val previous = prefs.getInt("port", 0)
            val server = try {
                listener(previous)
            } catch (e: java.net.BindException) {
                // Another app may have claimed yesterday's port. Never navigate to that listener.
                listener(0)
            }
            server.use {
                val port = it.localPort
                if (port != previous) prefs.edit().putInt("port", port).apply()
                val path = "/${UUID.randomUUID()}/index.html"
                withContext(Dispatchers.Main.immediate) { navigate("http://127.0.0.1:$port$path") }
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
                while (System.nanoTime() < until) {
                    ensureActive()
                    val socket = try {
                        server.accept()
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    val served = try {
                        socket.use { peer -> serve(peer, path, html) }
                    } catch (_: IOException) {
                        false
                    }
                    if (served) return@withLock
                }
                throw IOException("No document request")
            }
        }
    }

    internal fun serve(socket: Socket, path: String, html: ByteArray): Boolean {
        if (!socket.inetAddress.isLoopbackAddress) return false
        socket.soTimeout = 1500
        val source = socket.source().buffer()
        if (source.readUtf8LineStrict(256) != "GET $path HTTP/1.1") return false
        var host = false
        var left = 16384L
        while (true) {
            val header = source.readUtf8LineStrict(left)
            if (header.isEmpty()) break
            left -= header.length + 2
            if (left < 2) return false
            when (header.substringBefore(':').lowercase()) {
                "host" -> {
                    if (host || header.substringAfter(':').trim() != "127.0.0.1:${socket.localPort}") return false
                    host = true
                }
                "transfer-encoding", "content-length" -> return false
            }
        }
        if (!host) return false
        val sink = socket.sink().buffer()
        sink.timeout().timeout(8, TimeUnit.SECONDS)
        sink.writeUtf8("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n")
        sink.writeUtf8("Content-Length: ${html.size}\r\nConnection: close\r\nCache-Control: no-store\r\n")
        sink.writeUtf8("Referrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\n")
        sink.writeUtf8("Content-Security-Policy: sandbox allow-scripts allow-same-origin; frame-ancestors 'none'; ")
        sink.writeUtf8("connect-src 'none'; form-action 'none'; object-src 'none'; base-uri 'none'; frame-src 'none'\r\n")
        sink.writeUtf8("Permissions-Policy: camera=(), microphone=(), geolocation=(), clipboard-read=()\r\n\r\n")
        sink.write(html)
        sink.flush()
        return true
    }
}
