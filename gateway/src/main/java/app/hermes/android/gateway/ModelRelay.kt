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
 * One boot, one private relay. Python only sees the short-lived bearer. Android handles HTTPS,
 * certificate validation, private DNS and network changes. Neither headers nor URLs are proxied.
 */
internal class ModelRelay(
    private val provider: Provider,
    transport: OkHttpClient = OkHttpClient(),
) : Closeable {
    private val grantBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
    val grant = grantBytes.joinToString("") { "%02x".format(it) }
    private val expected = "Bearer $grant".toByteArray()
    private val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = listener.localPort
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
        if (!chat && method != "GET /v1/models HTTP/1.1") return sink.reject(404)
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
        val dest =
            provider.url
                .newBuilder()
                .addPathSegments(if (chat) "chat/completions" else "models")
                .build()
        val request = Request.Builder().url(dest)
        if (chat) {
            val size = headers["content-length"]?.toLongOrNull() ?: return sink.reject(411)
            if (size !in 2L..32L * 1024 * 1024) return sink.reject(413)
            request.post(source.readByteArray(size).toRequestBody("application/json".toMediaType()))
        }
        if (provider.key.isNotEmpty()) request.header("Authorization", "Bearer " + provider.key)
        val response =
            try {
                client.newCall(request.build()).execute()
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
                404 -> "请核对模型名称和兼容接口地址。"
                429 -> "模型服务暂时限流，请稍后重试。"
                413 -> "请求内容过大，请减少附件。"
                else -> "模型请求失败（HTTP $status），请检查地址、网络和模型设置。"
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
        grantBytes.fill(0)
        expected.fill(0)
    }
}
