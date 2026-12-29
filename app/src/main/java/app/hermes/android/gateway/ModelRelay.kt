package app.hermes.android.gateway

import app.hermes.android.ServiceIssue
import app.hermes.android.httpIssue
import app.hermes.android.retryAfterMillis
import app.hermes.android.transportIssue
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.OkHttpClient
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * One loopback endpoint per saved account. Hermes binds a session to this address and scoped grant.
 * Only Android holds the actual provider key. A stale or occupied address must never get the key.
 */
internal class ModelRelay(
    private val provider: Provider,
    transport: OkHttpClient = OkHttpClient(),
) : Closeable {
    @Volatile internal var evidence: RelayEvidence? = null

    private val listener =
        ServerSocket().apply {
            reuseAddress = true
            try {
                val savedPort = provider.route?.port
                val loopback = InetAddress.getByName("127.0.0.1")
                if (savedPort == null) {
                    bind(InetSocketAddress(loopback, 0), 8)
                } else {
                    try {
                        bind(InetSocketAddress(loopback, savedPort), 8)
                    } catch (_: java.net.BindException) {
                        // If the saved port is genuinely occupied, keep the authorized grant on a free loopback port.
                        bind(InetSocketAddress(loopback, 0), 8)
                    }
                }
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
    private val expectedApiKey = grant.toByteArray()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()
    private val permits = Semaphore(6)
    private val pool = Executors.newCachedThreadPool()

    @Volatile
    private var acceptFuture: java.util.concurrent.Future<*>? = null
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
        acceptFuture =
            pool.submit {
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
        val messages = provider.apiMode == Provider.API_MODE_ANTHROPIC_MESSAGES
        val chat =
            method == "POST /v1/${ProviderModels.inferencePath(provider)} HTTP/1.1" ||
                (messages && method == "POST /v1/messages?beta=true HTTP/1.1")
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
        // Hermes' Messages client can present its loopback grant in x-api-key. A caller
        // must use a single matching credential, and no caller headers travel upstream.
        val authorized =
            when {
                headers.containsKey("authorization") && headers.containsKey("x-api-key") -> false
                messages && !feed && "x-api-key" in headers ->
                    MessageDigest.isEqual(
                        expectedApiKey,
                        headers.getValue("x-api-key").toByteArray(),
                    )
                else -> MessageDigest.isEqual(expected, headers["authorization"].orEmpty().toByteArray())
            }
        if (!authorized) return sink.reject(401)
        if (feed) {
            val size = headers["content-length"]?.toLongOrNull() ?: return sink.reject(411)
            if (size !in 8..4096L) return sink.reject(413)
            val feedUrl = source.readUtf8(size)
            val downstreamAborted = AtomicBoolean(false)
            val done = AtomicBoolean(false)
            val currentFeedCall = AtomicReference<Call?>(null)
            peer.soTimeout = 0
            val watcher =
                runCatching {
                    pool.submit {
                        try {
                            val input = peer.getInputStream()
                            while (!done.get()) {
                                if (input.read() == -1) {
                                    if (!done.get()) {
                                        downstreamAborted.set(true)
                                        currentFeedCall.get()?.cancel()
                                    }
                                    break
                                }
                            }
                        } catch (_: IOException) {
                            if (!done.get()) {
                                downstreamAborted.set(true)
                                currentFeedCall.get()?.cancel()
                            }
                        }
                    }
                }.getOrNull()
            try {
                val reading =
                    PublicLinks.read(
                        raw = feedUrl,
                        onCall = { call ->
                            currentFeedCall.set(call)
                            activeCalls.add(call)
                            if (downstreamAborted.get()) call.cancel()
                        },
                        onCallDone = { call ->
                            activeCalls.remove(call)
                            currentFeedCall.compareAndSet(call, null)
                        },
                        isCancelled = downstreamAborted::get,
                    )
                if (downstreamAborted.get()) return
                val status = if (reading.status == 200) "200 OK" else "${reading.status} Error"
                sink.writeUtf8(
                    "HTTP/1.1 $status\r\nConnection: close\r\nContent-Type: ${reading.type}\r\n" +
                        "Content-Length: ${reading.bytes.size}\r\n\r\n",
                )
                sink.write(reading.bytes).flush()
            } finally {
                done.set(true)
                currentFeedCall.getAndSet(null)?.let { activeCalls.remove(it) }
                runCatching { peer.close() }
                watcher?.cancel(false)
            }
            return
        }
        var attempt: RelayEvidence.Attempt? = null
        val request =
            if (chat) {
                val size = headers["content-length"]?.toLongOrNull() ?: return sink.reject(411)
                if (size !in 2L..32L * 1024 * 1024) return sink.reject(413)
                val body = source.readByteArray(size)
                // Sample the exact model carried by this request, never the saved
                // default (another turn can override it while sharing this relay).
                val ledger = evidence
                if (ledger != null) {
                    attempt = relayRequestModel(body)?.let { model -> ledger.begin(provider.id, model) }
                    if (attempt == null) ledger.unattributed()
                }
                ProviderModels.inference(provider, body)
            } else {
                ProviderModels.request(provider)
            }
        val upstreamCall = client.newCall(request)
        activeCalls.add(upstreamCall)
        val downstreamAborted = AtomicBoolean(false)
        val done = AtomicBoolean(false)
        peer.soTimeout = 0
        val watcher =
            runCatching {
                pool.submit {
                    try {
                        val input = peer.getInputStream()
                        while (!done.get()) {
                            if (input.read() == -1) {
                                if (!done.get()) {
                                    downstreamAborted.set(true)
                                    upstreamCall.cancel()
                                }
                                break
                            }
                        }
                    } catch (_: IOException) {
                        if (!done.get()) {
                            downstreamAborted.set(true)
                            upstreamCall.cancel()
                        }
                    }
                }
            }.getOrNull()
        try {
            val response =
                try {
                    upstreamCall.execute()
                } catch (failure: IOException) {
                    if (!downstreamAborted.get()) {
                        attempt?.failure(transportIssue(failure) ?: ServiceIssue.CONNECTION)
                        sink.reject(502)
                    }
                    return
                }
            response.use {
                if (!it.isSuccessful) {
                    val retry =
                        if (it.code == 429 || it.code == 503) {
                            retryAfterMillis(it.header("Retry-After"), it.header("Date"))
                        } else {
                            null
                        }
                    attempt?.failure(httpIssue(it.code), retry)
                    return sink.reject(if (it.code in 400..599) it.code else 502, retry)
                }
                val type =
                    if (it.header("Content-Type").orEmpty().startsWith("text/event-stream", true)) {
                        "text/event-stream"
                    } else {
                        "application/json"
                    }
                val observed = attempt?.let { RelayReply(provider.apiMode, type == "text/event-stream") }
                try {
                    try {
                        sink
                            .writeUtf8(
                                "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: $type\r\nTransfer-Encoding: chunked\r\n\r\n",
                            ).flush()
                    } catch (writeFailure: IOException) {
                        downstreamAborted.set(true)
                        upstreamCall.cancel()
                        throw writeFailure
                    }
                    val from = it.body.source()
                    val block = Buffer()
                    while (true) {
                        val bytes =
                            try {
                                from.read(block, 16384)
                            } catch (failure: IOException) {
                                if (!downstreamAborted.get()) {
                                    attempt?.failure(transportIssue(failure, opened = true) ?: ServiceIssue.INTERRUPTED)
                                }
                                throw failure
                            }
                        if (bytes == -1L) break
                        // A shallow immutable segment view lets us forward first.
                        val view = if (observed != null) block.clone() else null
                        try {
                            sink.writeHexadecimalUnsignedLong(bytes).writeUtf8("\r\n")
                            sink.write(block, bytes)
                            sink.writeUtf8("\r\n").flush()
                        } catch (writeFailure: IOException) {
                            downstreamAborted.set(true)
                            upstreamCall.cancel()
                            throw writeFailure
                        }
                        if (view != null) observed?.read(view)
                    }
                    if (observed?.confirmed() == true) attempt?.success()
                    try {
                        sink.writeUtf8("0\r\n\r\n").flush()
                    } catch (writeFailure: IOException) {
                        downstreamAborted.set(true)
                        upstreamCall.cancel()
                        throw writeFailure
                    }
                } finally {
                    // Downstream cancellation and unsupported wire formats are inconclusive.
                    // A completed or failed attempt cannot be overwritten here.
                    if (downstreamAborted.get()) {
                        attempt?.cancel()
                    } else {
                        attempt?.failure(ServiceIssue.INVALID_RESPONSE)
                    }
                }
            }
        } finally {
            done.set(true)
            if (downstreamAborted.get()) attempt?.cancel()
            activeCalls.remove(upstreamCall)
            runCatching { peer.close() }
            watcher?.cancel(false)
        }
    }

    private fun BufferedSink.reject(
        status: Int,
        retryAfterMs: Long? = null,
    ) {
        val message =
            when (status) {
                401, 403 -> "模型服务拒绝了密钥，请在本机设置中核对。"
                404 -> "请换一个模型。"
                429 -> "模型正忙，请稍后再试。"
                413 -> "请求内容过大，请减少附件。"
                else -> "模型暂时不可用。"
            }
        val data = """{"error":{"message":"$message","type":"provider_error","code":$status}}""".toByteArray()
        val retryHeader =
            if (status in setOf(429, 503) && retryAfterMs != null && retryAfterMs > 0L) {
                "Retry-After: ${(retryAfterMs + 999L) / 1_000L}\r\n"
            } else {
                ""
            }
        writeUtf8(
            "HTTP/1.1 $status Error\r\nConnection: close\r\n${retryHeader}Content-Type: application/json\r\n" +
                "Content-Length: ${data.size}\r\n\r\n",
        )
        write(data).flush()
    }

    override fun close() {
        runCatching { listener.close() }
        // On JDK 25 NioSocketImpl, an in-flight accept() may finish releasing the socket only when it exits.
        acceptFuture?.let { future ->
            try {
                future.get(1L, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: Exception) {
                // Timeout, cancellation, or execution failure should not block cleanup.
            }
        }
        sockets.forEach { runCatching { it.close() } }
        activeCalls.forEach { runCatching { it.cancel() } }
        activeCalls.clear()
        pool.shutdownNow()
        expected.fill(0)
    }
}
