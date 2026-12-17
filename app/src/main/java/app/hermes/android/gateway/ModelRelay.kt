package app.hermes.android.gateway

import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import okio.BufferedSink
import okio.buffer
import okio.sink
import okio.source
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * One loopback endpoint per saved account. Hermes binds a session to this address and scoped grant.
 * Only Android holds the actual provider key. A stale or occupied address must never get the key.
 */
internal class ModelRelay(
    private val provider: Provider,
    transport: OkHttpClient = OkHttpClient(),
) : Closeable {
    private val listener =
        ServerSocket().apply {
            reuseAddress = true
            try {
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), provider.route?.port ?: 0), 8)
            } catch (error: IOException) {
                close()
                throw error
            }
        }
    val port: Int get() = listener.localPort
    val grant =
        provider.route?.grant ?: ByteArray(32)
            .also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
    val route = RelayRoute(port, grant)
    private val expected = "Bearer $grant".toByteArray()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val permits = Semaphore(6)
    private val pool = Executors.newCachedThreadPool()
    private val client =
        transport
            .newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .cookieJar(CookieJar.NO_COOKIES)
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .build()

    init {
        require(provider.url.isHttps)
        pool.execute {
            while (!listener.isClosed) {
                val peer =
                    try {
                        listener.accept()
                    } catch (_: SocketException) {
                        break
                    } catch (_: IOException) {
                        break
                    }
                if (!permits.tryAcquire()) {
                    peer.close()
                    continue
                }
                sockets.add(peer)
                try {
                    pool.execute {
                        try {
                            peer.use(::serve)
                        } catch (_: Exception) {
                            // A malformed request, cancellation or short read ends only this socket.
                        } finally {
                            sockets.remove(peer)
                            permits.release()
                        }
                    }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    peer.close()
                    sockets.remove(peer)
                    permits.release()
                }
            }
        }
    }

    private fun serve(peer: Socket) {
        peer.soTimeout = 15_000
        val source = peer.source().buffer()
        val sink = peer.sink().buffer()
        val method = source.readUtf8LineStrict(128)
        val chat = method == "POST /v1/chat/completions HTTP/1.1"
        val feed = method == "POST /phone/feed HTTP/1.1"
        if (provider.account != null && !feed) return sink.reject(404)
        if (!chat && !feed && method != "GET /v1/models HTTP/1.1") return sink.reject(404)
        val headers = mutableMapOf<String, String>()
        var length = 0
        while (true) {
            val line = source.readUtf8LineStrict(8192)
            if (line.isEmpty()) break
            length += line.length
            if (length > 32768 || headers.size >= 64 || ':' !in line) return sink.reject(400)
            val k = line.substringBefore(':').lowercase()
            if (headers.put(k, line.substringAfter(':').trim()) != null) return sink.reject(400)
        }
        if (headers["host"] != "127.0.0.1:$port" || "transfer-encoding" in headers) return sink.reject(400)
        if (!MessageDigest.isEqual(expected, headers["authorization"].orEmpty().toByteArray())) return sink.reject(401)
        if (feed) {
            val size = headers["content-length"]?.toLongOrNull() ?: return sink.reject(411)
            if (size !in 8..4096L) return sink.reject(413)
            val reading = PublicLinks.read(source.readUtf8(size))
            val status = if (reading.status == 200) "200 OK" else "${reading.status} Error"
            sink.writeUtf8(
                "HTTP/1.1 $status\r\nConnection: close\r\nContent-Type: ${reading.type}\r\nContent-Length: ${reading.bytes.size}\r\n\r\n",
            )
            sink.write(reading.bytes).flush()
            return
        }
        val request = if (chat) {
            val size = headers["content-length"]?.toLongOrNull() ?: return sink.reject(411)
            if (size !in 2L..32L * 1024 * 1024) return sink.reject(413)
            Request.Builder().url(provider.url.newBuilder().addPathSegments("chat/completions").build())
                .post(source.readByteArray(size).toRequestBody("application/json".toMediaType()))
                .apply { if (provider.key.isNotEmpty()) header("Authorization", "Bearer " + provider.key) }
                .build()
        } else {
            ProviderModels.request(provider)
        }
        val response =
            try {
                client.newCall(request).execute()
            } catch (_: IOException) {
                return sink.reject(502)
            }
        response.use {
            if (!it.isSuccessful) return sink.reject(if (it.code in 400..599) it.code else 502)
            val type =
                if (it.header("Content-Type").orEmpty().startsWith("text/event-stream", true)) {
                    "text/event-stream"
                } else {
                    "application/json"
                }
            sink.writeUtf8("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: $type\r\nTransfer-Encoding: chunked\r\n\r\n").flush()
            val from = it.body.source()
            val block = Buffer()
            while (true) {
                val bytes = from.read(block, 16384)
                if (bytes == -1L) break
                sink.writeHexadecimalUnsignedLong(bytes).writeUtf8("\r\n")
                sink.write(block, bytes)
                sink.writeUtf8("\r\n").flush()
            }
            sink.writeUtf8("0\r\n\r\n").flush()
        }
    }

    private fun BufferedSink.reject(status: Int) {
        val message =
            when (status) {
                401, 403 -> "模型服务拒绝了密钥，请在本机设置中核对。"
                404 -> "请换一个模型。"
                429 -> "模型正忙，请稍后再试。"
                413 -> "请求内容过大，请减少附件。"
                else -> "模型暂时不可用。"
            }
        val data = """{"error":{"message":"$message","type":"provider_error","code":$status}}""".toByteArray()
        writeUtf8(
            "HTTP/1.1 $status Error\r\nConnection: close\r\nContent-Type: application/json\r\nContent-Length: " + data.size + "\r\n\r\n",
        )
        write(data).flush()
    }

    override fun close() {
        listener.close()
        sockets.forEach { runCatching { it.close() } }
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        pool.shutdownNow()
        expected.fill(0)
    }
}
