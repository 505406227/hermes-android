package app.hermes.android

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl
import okio.buffer
import okio.source
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Only the external browser contacts this listener. It never receives a session or refresh token. */
internal class NativeLoginCallback : Closeable {
    private val server =
        ServerSocket(0, 4, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).apply {
            soTimeout = 350
        }
    val url: HttpUrl =
        HttpUrl
            .Builder()
            .scheme("http")
            .host("127.0.0.1")
            .port(server.localPort)
            .addPathSegment("cb")
            .build()

    suspend fun receive(state: String): String {
        while (true) {
            currentCoroutineContext().ensureActive()
            val peer =
                try {
                    server.accept()
                } catch (_: SocketTimeoutException) {
                    continue
                }
            val result =
                peer.use { socket ->
                    val code =
                        try {
                            readCode(socket, state)
                        } catch (_: IOException) {
                            null
                        }
                    // A browser closing the tab after submitting the callback must not lose a valid authorization.
                    try {
                        reply(socket, code != null)
                    } catch (_: IOException) {
                        // The browser has already disconnected.
                    }
                    code
                }
            if (result != null) return result
        }
    }

    private fun readCode(
        peer: Socket,
        state: String,
    ): String? {
        if (!peer.inetAddress.isLoopbackAddress) return null
        val input = peer.source().buffer()
        input.timeout().deadline(2, TimeUnit.SECONDS)
        val first = input.readUtf8LineStrict(4096).split(' ')
        if (first.size != 3 || first[0] != "GET" || !first[2].matches(Regex("HTTP/1\\.[01]"))) return null
        val target = first[1]
        if (!target.startsWith("/cb?") || '#' in target) return null
        var host: String? = null
        var remaining = 8192L
        while (remaining > 0) {
            val line = input.readUtf8LineStrict(remaining)
            remaining -= line.length + 2
            if (line.isEmpty()) break
            if (line.substringBefore(':').equals("Host", ignoreCase = true)) {
                if (host != null) return null
                host = line.substringAfter(':').trim()
            }
        }
        if (remaining <= 0 || host != "127.0.0.1:${url.port}") return null
        val callback = url.resolve(target) ?: return null
        val echo = callback.queryParameterValues("state").singleOrNull() ?: return null
        if (!MessageDigest.isEqual(state.encodeToByteArray(), echo.encodeToByteArray())) return null
        return callback.queryParameterValues("code").singleOrNull()?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,512}")) }
    }

    private fun reply(
        socket: Socket,
        accepted: Boolean,
    ) {
        val status = if (accepted) "200 OK" else "400 Bad Request"
        val text = if (accepted) "Hermes 已收到授权，请返回应用继续。" else "这个链接与当前登录不匹配。"
        val body =
            "<!doctype html><html lang='zh-CN'><meta charset='utf-8'>" +
                "<meta name='viewport' content='width=device-width'><title>Hermes</title><p>$text</p></html>"
        val bytes = body.encodeToByteArray()
        val headers =
            "HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\n" +
                "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nContent-Security-Policy: default-src 'none'\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().run {
            write(headers.encodeToByteArray())
            write(bytes)
            flush()
        }
    }

    override fun close() = server.close()
}
