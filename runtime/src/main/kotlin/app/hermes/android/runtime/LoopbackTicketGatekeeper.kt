package app.hermes.android.runtime

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hardened loopback HTTP/WebSocket authenticating reverse proxy in front of Hermes's private
 * `127.0.0.1:<upstreamPort>`.
 *
 * - Enforces exact `Host: 127.0.0.1:<proxyPort>`, bounded request/status lines and headers, strict
 *   origin-form request targets, HTTP/1.0-1.1 framing, single-request HTTP connections (`Connection:
 *   close`), and zero redirects.
 * - Atomically swaps each single-use `clientTicket` for its paired private `upstreamTicket` (never
 *   exposing `upstreamTicket` to `:app`).
 * - Tags every live client+upstream socket pair with [AuthenticatedTicket] and closes matching
 *   pairs immediately on targeted revocation without disrupting Hermes or unrelated valid grants.
 * - Returns honest counters: exact `revokedTicketRejects` from `401` rejections and `0` for
 *   unobserved active/completed/cancelled turn counts.
 */
internal class LoopbackTicketGatekeeper(
    private val upstreamPort: Int,
    private val ticketConsumer: (clientTicket: String, requireSocket: Boolean) -> ConsumedTicket?,
    private val authActiveCheck: (AuthenticatedTicket) -> Boolean,
) {
    private val stateLock = Any()
    private val running = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    private val revokedTicketRejects = AtomicInteger(0)
    private val connThreadCounter = AtomicInteger(0)
    private val pumpThreadCounter = AtomicInteger(0)
    private val activePairs = linkedSetOf<SocketPair>()

    private val connectionExecutor =
        ThreadPoolExecutor(
            0,
            MAX_CONCURRENT_CONNECTIONS,
            30L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            { task ->
                Thread(task, "rt-gk-conn-${connThreadCounter.incrementAndGet()}").apply { isDaemon = true }
            },
            ThreadPoolExecutor.AbortPolicy(),
        )
    private val pumpExecutor =
        ThreadPoolExecutor(
            0,
            MAX_CONCURRENT_CONNECTIONS,
            30L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            { task ->
                Thread(task, "rt-gk-pump-${pumpThreadCounter.incrementAndGet()}").apply { isDaemon = true }
            },
            ThreadPoolExecutor.AbortPolicy(),
        )

    @Volatile private var serverSocket: ServerSocket? = null

    @Volatile private var acceptThread: Thread? = null

    val port: Int
        get() = serverSocket?.localPort ?: 0

    init {
        require(upstreamPort in 1..65535) { "Upstream port out of range: $upstreamPort" }
    }

    fun isRunning(): Boolean = running.get() && !stopRequested.get()

    fun revokedRejectCount(): Int = revokedTicketRejects.get()

    fun start(): Int {
        synchronized(stateLock) {
            check(!stopRequested.get()) { "gatekeeper_stopped" }
            if (running.get()) return port
            val server = ServerSocket(0, 32, InetAddress.getByName(LOOPBACK_IP))
            server.reuseAddress = true
            serverSocket = server
            running.set(true)
            val acceptor =
                Thread({ acceptLoop(server) }, "rt-gk-accept").apply {
                    isDaemon = true
                }
            acceptThread = acceptor
            acceptor.start()
            return server.localPort
        }
    }

    fun revokeConnections(
        targetGrantId: String,
        minGeneration: Long,
        enforceMinGeneration: Boolean,
    ) {
        val victims =
            synchronized(stateLock) {
                activePairs.filter { pair ->
                    val ticket = pair.ticket ?: return@filter false
                    val grantMatch = targetGrantId.isNotEmpty() && ticket.grantId == targetGrantId
                    val genMatch = enforceMinGeneration && ticket.generation < minGeneration
                    grantMatch || genMatch
                }
            }
        victims.forEach { it.closeAndStop() }
    }

    fun stopAndAwait(): Int {
        val server: ServerSocket?
        val pairs: List<SocketPair>
        val acceptor: Thread?
        synchronized(stateLock) {
            stopRequested.set(true)
            running.set(false)
            server = serverSocket
            serverSocket = null
            acceptor = acceptThread
            acceptThread = null
            pairs = activePairs.toList()
        }
        pairs.forEach { it.closeAndStop() }
        runCatching { server?.close() }
        acceptor?.interrupt()
        runCatching { acceptor?.join(200L) }
        connectionExecutor.shutdownNow()
        pumpExecutor.shutdownNow()
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STOP_AWAIT_MS)
        val remainingConn = deadlineNanos - System.nanoTime()
        if (remainingConn > 0L) {
            runCatching { connectionExecutor.awaitTermination(remainingConn, TimeUnit.NANOSECONDS) }
        }
        val remainingPump = deadlineNanos - System.nanoTime()
        if (remainingPump > 0L) {
            runCatching { pumpExecutor.awaitTermination(remainingPump, TimeUnit.NANOSECONDS) }
        }
        return revokedTicketRejects.get()
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running.get() && !stopRequested.get()) {
            val client =
                try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
            if (stopRequested.get()) {
                runCatching { client.close() }
                break
            }
            val pair =
                try {
                    client.tcpNoDelay = true
                    client.soTimeout = HTTP_READ_TIMEOUT_MS
                    SocketPair(client)
                } catch (_: IOException) {
                    runCatching { client.close() }
                    continue
                }
            synchronized(stateLock) {
                if (stopRequested.get()) {
                    pair.closeAndStop()
                    return
                }
                activePairs.add(pair)
            }
            try {
                connectionExecutor.execute {
                    try {
                        handleConnection(pair)
                    } catch (_: IOException) {
                        // Closed or aborted during stop, revocation, or peer disconnect.
                    } finally {
                        synchronized(stateLock) {
                            activePairs.remove(pair)
                        }
                        pair.closeAndStop()
                    }
                }
            } catch (_: RejectedExecutionException) {
                if (!stopRequested.get()) {
                    writeJsonError(pair, 503, "Service Unavailable", "server_busy")
                }
                synchronized(stateLock) {
                    activePairs.remove(pair)
                }
                pair.closeAndStop()
            } catch (_: RuntimeException) {
                synchronized(stateLock) {
                    activePairs.remove(pair)
                }
                pair.closeAndStop()
            }
        }
    }

    private fun handleConnection(pair: SocketPair) {
        val clientIn = BufferedInputStream(pair.client.getInputStream())
        val request =
            when (val result = readHttpRequestHead(clientIn)) {
                is HeadReadResult.Request -> result.head
                is HeadReadResult.Error -> {
                    writeJsonError(pair, result.status, result.reason, result.error)
                    return
                }
                HeadReadResult.Eof -> return
            }
        if (stopRequested.get() || pair.closed.get()) return
        val expectedHost = "$LOOPBACK_IP:$port"
        if (request.singleHeader("host") != expectedHost) {
            writeJsonError(pair, 400, "Bad Request", "invalid_host")
            return
        }
        if (request.singleHeader("expect") != null) {
            writeJsonError(pair, 417, "Expectation Failed", "expect_unsupported")
            return
        }
        val path = request.target.substringBefore('?')
        val upgrade = request.singleHeader("upgrade")
        if (upgrade != null) {
            if (path == "/api/ws") {
                handleWebSocketUpgrade(pair, clientIn, request)
            } else {
                writeJsonError(pair, 400, "Bad Request", "invalid_upgrade_path")
            }
        } else {
            handleHttpRequest(pair, clientIn, request)
        }
    }

    private fun handleHttpRequest(
        pair: SocketPair,
        clientIn: BufferedInputStream,
        request: HttpRequestHead,
    ) {
        if (request.method !in ALLOWED_HTTP_METHODS) {
            writeJsonError(pair, 405, "Method Not Allowed", "method_not_allowed")
            return
        }
        if (request.singleHeader("sec-websocket-protocol") != null) {
            writeJsonError(pair, 400, "Bad Request", "invalid_header")
            return
        }
        val contentLengthRaw = request.singleHeader("content-length")
        val transferEncodingRaw = request.singleHeader("transfer-encoding")
        if (contentLengthRaw != null && transferEncodingRaw != null) {
            writeJsonError(pair, 400, "Bad Request", "ambiguous_framing")
            return
        }
        val contentLength =
            if (contentLengthRaw != null) {
                parseStrictContentLength(contentLengthRaw)
                    ?: run {
                        writeJsonError(pair, 400, "Bad Request", "invalid_content_length")
                        return
                    }
            } else {
                0L
            }
        val isChunked =
            if (transferEncodingRaw != null) {
                if (!transferEncodingRaw.equals("chunked", ignoreCase = true)) {
                    writeJsonError(pair, 400, "Bad Request", "unsupported_transfer_encoding")
                    return
                }
                true
            } else {
                false
            }
        val clientTicket = request.singleHeader(TICKET_HEADER).orEmpty()
        val consumed = ticketConsumer(clientTicket, false)
        if (consumed == null) {
            if (!stopRequested.get()) {
                revokedTicketRejects.incrementAndGet()
                writeJsonError(pair, 401, "Unauthorized", "unauthorized")
            }
            return
        }
        if (!attachAuthAndRecheck(pair, consumed.auth)) {
            if (!stopRequested.get()) {
                revokedTicketRejects.incrementAndGet()
                writeJsonError(pair, 401, "Unauthorized", "unauthorized")
            }
            return
        }
        val connectionTokens = connectionHeaderTokens(request)
        if ("content-length" in connectionTokens || "transfer-encoding" in connectionTokens) {
            writeJsonError(pair, 400, "Bad Request", "invalid_connection_header")
            return
        }
        val upstream = connectUpstream(pair, UPSTREAM_HTTP_READ_TIMEOUT_MS) ?: return
        if (stopRequested.get() || pair.closed.get()) return
        val upstreamOut = upstream.getOutputStream()
        val requestBytes =
            buildString {
                append(request.method)
                append(' ')
                append(request.target)
                append(" HTTP/1.1\r\n")
                append("Host: ")
                append(LOOPBACK_IP)
                append(':')
                append(upstreamPort)
                append("\r\n")
                append("X-Hermes-Gateway-Ticket: ")
                append(consumed.upstreamTicket)
                append("\r\n")
                for ((name, value) in request.headers) {
                    val lower = name.lowercase(Locale.ROOT)
                    if (
                        lower in STRIPPED_HTTP_REQUEST_HEADERS ||
                        lower in connectionTokens ||
                        lower.startsWith("proxy-")
                    ) {
                        continue
                    }
                    append(name)
                    append(": ")
                    append(value)
                    append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }.toByteArray(StandardCharsets.ISO_8859_1)
        upstreamOut.write(requestBytes)
        if (isChunked) {
            if (!forwardChunkedBody(clientIn, upstreamOut, pair)) return
        } else if (contentLength > 0L) {
            if (!forwardFixedBody(clientIn, upstreamOut, contentLength, pair)) return
        }
        upstreamOut.flush()

        val upstreamIn = BufferedInputStream(upstream.getInputStream())
        val responseHead = readHttpResponseHead(upstreamIn) ?: return
        if (stopRequested.get() || pair.closed.get()) return
        if (responseHead.statusCode == 401) {
            revokedTicketRejects.incrementAndGet()
        }
        if (containsSecretHeaderValue(responseHead.headers, consumed.upstreamTicket)) {
            writeJsonError(pair, 502, "Bad Gateway", "upstream_header_rejected")
            return
        }
        val responseHeaderBytes =
            buildString {
                append(responseHead.statusLine)
                append("\r\n")
                for ((name, value) in responseHead.headers) {
                    val lower = name.lowercase(Locale.ROOT)
                    if (lower in STRIPPED_HTTP_RESPONSE_HEADERS) continue
                    append(name)
                    append(": ")
                    append(value)
                    append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }.toByteArray(StandardCharsets.ISO_8859_1)
        if (!pair.writeClient(responseHeaderBytes)) return
        pumpUntilEof(upstreamIn, pair, isClientDirection = false)
    }

    private fun handleWebSocketUpgrade(
        pair: SocketPair,
        clientIn: BufferedInputStream,
        request: HttpRequestHead,
    ) {
        val upgrade = request.singleHeader("upgrade")
        val connectionTokens = connectionHeaderTokens(request)
        val wsVersion = request.singleHeader("sec-websocket-version")
        val wsKey = request.singleHeader("sec-websocket-key").orEmpty()
        if (
            request.method != "GET" ||
            upgrade == null ||
            !upgrade.equals("websocket", ignoreCase = true) ||
            "upgrade" !in connectionTokens ||
            wsVersion != "13" ||
            !isValidWebSocketKey(wsKey) ||
            request.singleHeader(TICKET_HEADER) != null ||
            request.singleHeader("content-length") != null ||
            request.singleHeader("transfer-encoding") != null
        ) {
            writeJsonError(pair, 400, "Bad Request", "invalid_ws_upgrade")
            return
        }
        val protocols =
            request
                .singleHeader("sec-websocket-protocol")
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
        val hasGatewayProtocol = GATEWAY_PROTOCOL in protocols
        val ticketEntries = protocols.filter { it.startsWith(TICKET_PROTOCOL_PREFIX) }
        if (!hasGatewayProtocol || ticketEntries.size != 1) {
            if (!stopRequested.get()) {
                revokedTicketRejects.incrementAndGet()
                writeJsonError(pair, 401, "Unauthorized", "unauthorized")
            }
            return
        }
        val clientTicket = ticketEntries.single().removePrefix(TICKET_PROTOCOL_PREFIX)
        val consumed = ticketConsumer(clientTicket, true)
        if (consumed == null) {
            if (!stopRequested.get()) {
                revokedTicketRejects.incrementAndGet()
                writeJsonError(pair, 401, "Unauthorized", "unauthorized")
            }
            return
        }
        if (!attachAuthAndRecheck(pair, consumed.auth)) {
            if (!stopRequested.get()) {
                revokedTicketRejects.incrementAndGet()
                writeJsonError(pair, 401, "Unauthorized", "unauthorized")
            }
            return
        }
        val rewrittenProtocols =
            protocols.joinToString(", ") { entry ->
                if (entry.startsWith(TICKET_PROTOCOL_PREFIX)) {
                    "$TICKET_PROTOCOL_PREFIX${consumed.upstreamTicket}"
                } else {
                    entry
                }
            }
        val upstream = connectUpstream(pair, UPSTREAM_HTTP_READ_TIMEOUT_MS) ?: return
        if (stopRequested.get() || pair.closed.get()) return
        val upstreamOut = upstream.getOutputStream()
        val upgradeBytes =
            buildString {
                append("GET ")
                append(request.target)
                append(" HTTP/1.1\r\n")
                append("Host: ")
                append(LOOPBACK_IP)
                append(':')
                append(upstreamPort)
                append("\r\n")
                append("Connection: Upgrade\r\n")
                append("Upgrade: websocket\r\n")
                append("Sec-WebSocket-Protocol: ")
                append(rewrittenProtocols)
                append("\r\n")
                for ((name, value) in request.headers) {
                    val lower = name.lowercase(Locale.ROOT)
                    if (lower in STRIPPED_WS_REQUEST_HEADERS || lower.startsWith("proxy-")) continue
                    append(name)
                    append(": ")
                    append(value)
                    append("\r\n")
                }
                append("\r\n")
            }.toByteArray(StandardCharsets.ISO_8859_1)
        upstreamOut.write(upgradeBytes)
        upstreamOut.flush()

        val upstreamIn = BufferedInputStream(upstream.getInputStream())
        val responseHead = readHttpResponseHead(upstreamIn) ?: return
        if (stopRequested.get() || pair.closed.get()) return
        if (containsSecretHeaderValue(responseHead.headers, consumed.upstreamTicket)) {
            writeJsonError(pair, 502, "Bad Gateway", "upstream_header_rejected")
            return
        }
        if (responseHead.statusCode != 101) {
            if (responseHead.statusCode == 401) {
                revokedTicketRejects.incrementAndGet()
            }
            val bytes =
                buildString {
                    append(responseHead.statusLine)
                    append("\r\n")
                    for ((name, value) in responseHead.headers) {
                        val lower = name.lowercase(Locale.ROOT)
                        if (lower in STRIPPED_HTTP_RESPONSE_HEADERS) continue
                        append(name)
                        append(": ")
                        append(value)
                        append("\r\n")
                    }
                    append("Connection: close\r\n\r\n")
                }.toByteArray(StandardCharsets.ISO_8859_1)
            if (!pair.writeClient(bytes)) return
            pumpUntilEof(upstreamIn, pair, isClientDirection = false)
            return
        }
        val responseUpgrade = responseHead.firstHeader("upgrade")
        val responseConnection =
            responseHead
                .firstHeader("connection")
                ?.split(',')
                ?.map { it.trim().lowercase(Locale.ROOT) }
                .orEmpty()
        if (!responseUpgrade.equals("websocket", ignoreCase = true) || "upgrade" !in responseConnection) {
            writeJsonError(pair, 502, "Bad Gateway", "invalid_ws_response")
            return
        }
        val handshakeBytes =
            buildString {
                append(responseHead.statusLine)
                append("\r\n")
                for ((name, value) in responseHead.headers) {
                    if (name.equals(TICKET_HEADER, ignoreCase = true)) continue
                    append(name)
                    append(": ")
                    append(value)
                    append("\r\n")
                }
                append("\r\n")
            }.toByteArray(StandardCharsets.ISO_8859_1)
        if (!pair.writeClient(handshakeBytes)) return
        try {
            pair.client.soTimeout = WS_READ_TIMEOUT_MS
            upstream.soTimeout = WS_READ_TIMEOUT_MS
        } catch (_: IOException) {
            return
        }
        try {
            pumpExecutor.execute {
                try {
                    pumpWsClientToUpstream(clientIn, upstreamOut, pair)
                } finally {
                    pair.closeAndStop()
                }
            }
        } catch (_: RejectedExecutionException) {
            return
        }
        try {
            pumpUntilEof(upstreamIn, pair, isClientDirection = true)
        } finally {
            pair.closeAndStop()
        }
    }

    /**
     * Race-free pair tagging: register [auth] under [stateLock] BEFORE checking [authActiveCheck]
     * (which acquires `StandaloneRuntimeService`'s lock without holding [stateLock]).
     */
    private fun attachAuthAndRecheck(
        pair: SocketPair,
        auth: AuthenticatedTicket,
    ): Boolean {
        synchronized(stateLock) {
            if (stopRequested.get() || pair.closed.get()) return false
            pair.ticket = auth
        }
        return authActiveCheck(auth) && !stopRequested.get() && !pair.closed.get()
    }

    private fun connectUpstream(
        pair: SocketPair,
        readTimeoutMs: Int,
    ): Socket? {
        val socket = Socket()
        return try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(LOOPBACK_IP, upstreamPort), UPSTREAM_CONNECT_TIMEOUT_MS)
            socket.soTimeout = readTimeoutMs
            val accepted =
                synchronized(stateLock) {
                    !stopRequested.get() && pair.attachUpstreamIfOpen(socket)
                }
            if (!accepted) {
                runCatching { socket.close() }
                null
            } else {
                socket
            }
        } catch (_: IOException) {
            runCatching { socket.close() }
            if (!stopRequested.get()) {
                writeJsonError(pair, 502, "Bad Gateway", "upstream_unavailable")
            }
            null
        }
    }

    private fun forwardFixedBody(
        input: BufferedInputStream,
        output: OutputStream,
        totalBytes: Long,
        pair: SocketPair,
    ): Boolean {
        var remaining = totalBytes
        val buf = ByteArray(IO_BUFFER_BYTES)
        while (remaining > 0L) {
            if (stopRequested.get() || pair.closed.get()) return false
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val read = input.read(buf, 0, toRead)
            if (read < 0) {
                writeJsonError(pair, 400, "Bad Request", "truncated_body")
                return false
            }
            output.write(buf, 0, read)
            remaining -= read
        }
        return true
    }

    private fun forwardChunkedBody(
        input: BufferedInputStream,
        output: OutputStream,
        pair: SocketPair,
    ): Boolean {
        var total = 0L
        val buf = ByteArray(IO_BUFFER_BYTES)
        while (true) {
            if (stopRequested.get() || pair.closed.get()) return false
            val sizeLine = readLineStrict(input, MAX_CHUNK_LINE_BYTES) ?: return false
            if (sizeLine.isEmpty() || ';' in sizeLine || sizeLine.any { !isHexDigit(it) }) {
                writeJsonError(pair, 400, "Bad Request", "invalid_chunk")
                return false
            }
            val chunkSize = sizeLine.toLongOrNull(16) ?: return false
            if (chunkSize < 0L || total > MAX_HTTP_BODY_BYTES - chunkSize) {
                writeJsonError(pair, 413, "Payload Too Large", "body_too_large")
                return false
            }
            output.write("$sizeLine\r\n".toByteArray(StandardCharsets.ISO_8859_1))
            var remaining = chunkSize
            while (remaining > 0L) {
                if (stopRequested.get() || pair.closed.get()) return false
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val read = input.read(buf, 0, toRead)
                if (read < 0) return false
                output.write(buf, 0, read)
                remaining -= read
            }
            val crlf = readLineStrict(input, 2) ?: return false
            if (crlf.isNotEmpty()) return false
            output.write("\r\n".toByteArray(StandardCharsets.ISO_8859_1))
            total += chunkSize
            if (chunkSize == 0L) {
                val trailerEnd = readLineStrict(input, MAX_CHUNK_LINE_BYTES) ?: return false
                if (trailerEnd.isNotEmpty()) {
                    writeJsonError(pair, 400, "Bad Request", "trailers_unsupported")
                    return false
                }
                output.write("\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                return true
            }
        }
    }

    private fun pumpWsClientToUpstream(
        input: BufferedInputStream,
        output: OutputStream,
        pair: SocketPair,
    ) {
        val buf = ByteArray(IO_BUFFER_BYTES)
        var sawEof = false
        while (!stopRequested.get() && !pair.closed.get()) {
            val read =
                try {
                    input.read(buf)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: IOException) {
                    break
                }
            if (read < 0) {
                sawEof = true
                break
            }
            if (stopRequested.get() || pair.closed.get()) break
            try {
                output.write(buf, 0, read)
                output.flush()
            } catch (_: IOException) {
                break
            }
        }
        if (sawEof && !stopRequested.get() && !pair.closed.get()) {
            pair.shutdownUpstreamOutput()
        }
    }

    private fun pumpUntilEof(
        input: BufferedInputStream,
        pair: SocketPair,
        isClientDirection: Boolean,
    ) {
        val buf = ByteArray(IO_BUFFER_BYTES)
        while (!stopRequested.get() && !pair.closed.get()) {
            val read =
                try {
                    input.read(buf)
                } catch (_: SocketTimeoutException) {
                    if (isClientDirection) continue else break
                } catch (_: IOException) {
                    break
                }
            if (read < 0) break
            if (!pair.writeClient(buf, read)) break
        }
    }

    private fun readHttpRequestHead(input: BufferedInputStream): HeadReadResult {
        val requestLine =
            try {
                readLineStrict(input, MAX_LINE_BYTES)
            } catch (_: LineTooLongException) {
                return HeadReadResult.Error(431, "Request Header Fields Too Large", "line_too_long")
            } ?: return HeadReadResult.Eof
        if (requestLine.isEmpty()) {
            return HeadReadResult.Error(400, "Bad Request", "empty_request_line")
        }
        val parts = requestLine.split(' ')
        if (parts.size != 3) {
            return HeadReadResult.Error(400, "Bad Request", "invalid_request_line")
        }
        val (method, target, version) = parts
        if (method.isEmpty() || method.length > 16 || method.any { it !in 'A'..'Z' }) {
            return HeadReadResult.Error(400, "Bad Request", "invalid_method")
        }
        if (!target.startsWith('/') || target.any { it.code < 0x21 || it.code == 0x7F }) {
            return HeadReadResult.Error(400, "Bad Request", "invalid_target")
        }
        if (version != "HTTP/1.1" && version != "HTTP/1.0") {
            return HeadReadResult.Error(505, "HTTP Version Not Supported", "invalid_version")
        }
        val headers = mutableListOf<Pair<String, String>>()
        val seenSingletons = mutableSetOf<String>()
        var totalBytes = requestLine.length
        while (true) {
            val line =
                try {
                    readLineStrict(input, MAX_LINE_BYTES)
                } catch (_: LineTooLongException) {
                    return HeadReadResult.Error(431, "Request Header Fields Too Large", "header_too_large")
                } ?: return HeadReadResult.Error(400, "Bad Request", "truncated_headers")
            if (line.isEmpty()) break
            totalBytes += line.length
            if (totalBytes > MAX_TOTAL_HEADER_BYTES || headers.size >= MAX_HEADER_COUNT) {
                return HeadReadResult.Error(431, "Request Header Fields Too Large", "headers_too_large")
            }
            val colon = line.indexOf(':')
            if (colon <= 0) {
                return HeadReadResult.Error(400, "Bad Request", "invalid_header")
            }
            val name = line.substring(0, colon)
            val value = line.substring(colon + 1).trim()
            if (!isValidHeaderName(name) || !isValidHeaderValue(value)) {
                return HeadReadResult.Error(400, "Bad Request", "invalid_header")
            }
            val lower = name.lowercase(Locale.ROOT)
            if (lower in SINGLETON_REQUEST_HEADERS && !seenSingletons.add(lower)) {
                return HeadReadResult.Error(400, "Bad Request", "duplicate_header")
            }
            headers.add(name to value)
        }
        return HeadReadResult.Request(HttpRequestHead(method, target, headers))
    }

    private fun readHttpResponseHead(input: BufferedInputStream): HttpResponseHead? {
        val statusLine =
            try {
                readLineStrict(input, MAX_LINE_BYTES)
            } catch (_: LineTooLongException) {
                return null
            } ?: return null
        if (!statusLine.startsWith("HTTP/1.1 ") && !statusLine.startsWith("HTTP/1.0 ")) return null
        if (statusLine.length < 12) return null
        if (statusLine.length != 12 && statusLine[12] != ' ') return null
        val codeToken = statusLine.substring(9, 12)
        val statusCode = codeToken.toIntOrNull()?.takeIf { it in 100..599 } ?: return null
        val headers = mutableListOf<Pair<String, String>>()
        var totalBytes = statusLine.length
        while (true) {
            val line =
                try {
                    readLineStrict(input, MAX_LINE_BYTES)
                } catch (_: LineTooLongException) {
                    return null
                } ?: return null
            if (line.isEmpty()) break
            totalBytes += line.length
            if (totalBytes > MAX_TOTAL_HEADER_BYTES || headers.size >= MAX_HEADER_COUNT) return null
            val colon = line.indexOf(':')
            if (colon <= 0) return null
            val name = line.substring(0, colon)
            val value = line.substring(colon + 1).trim()
            if (!isValidHeaderName(name) || !isValidHeaderValue(value)) return null
            headers.add(name to value)
        }
        return HttpResponseHead(statusLine, statusCode, headers)
    }

    private fun readLineStrict(
        input: InputStream,
        maxBytes: Int,
    ): String? {
        val out = ByteArrayOutputStream()
        var sawCr = false
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (out.size() == 0 && !sawCr) null else throw IOException("truncated line")
            }
            if (b == '\n'.code) {
                if (!sawCr) throw IOException("bare LF")
                return out.toString(StandardCharsets.ISO_8859_1.name())
            }
            if (sawCr) throw IOException("bare CR")
            if (b == '\r'.code) {
                sawCr = true
            } else {
                if (out.size() >= maxBytes) throw LineTooLongException()
                out.write(b)
            }
        }
    }

    private fun writeJsonError(
        pair: SocketPair,
        status: Int,
        reason: String,
        error: String,
    ) {
        if (stopRequested.get() || pair.closed.get()) return
        val body = """{"error":"$error"}""".toByteArray(StandardCharsets.UTF_8)
        val header =
            "HTTP/1.1 $status $reason\r\n" +
                "Content-Type: application/json\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n"
        val packet = header.toByteArray(StandardCharsets.ISO_8859_1) + body
        pair.writeClient(packet)
    }

    private fun connectionHeaderTokens(request: HttpRequestHead): Set<String> =
        request
            .singleHeader("connection")
            ?.split(',')
            ?.map { it.trim().lowercase(Locale.ROOT) }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()

    private fun containsSecretHeaderValue(
        headers: List<Pair<String, String>>,
        secret: String,
    ): Boolean = secret.isNotEmpty() && headers.any { (_, value) -> value.contains(secret) }

    private fun parseStrictContentLength(raw: String): Long? {
        if (raw.isEmpty() || raw.length > 12 || raw.any { it !in '0'..'9' }) return null
        val value = raw.toLongOrNull() ?: return null
        return value.takeIf { it in 0L..MAX_HTTP_BODY_BYTES }
    }

    private fun isValidWebSocketKey(key: String): Boolean = runCatching { Base64.getDecoder().decode(key).size == 16 }.getOrDefault(false)

    private fun isValidHeaderName(name: String): Boolean {
        return name.isNotEmpty() &&
            name.length <= 128 &&
            name.all { ch -> ch.code in 33..126 && ch != ':' }
    }

    private fun isValidHeaderValue(value: String): Boolean = value.none { ch -> (ch.code < 32 && ch != '\t') || ch.code == 127 }

    private fun isHexDigit(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

    private class LineTooLongException : IOException()

    private class HttpRequestHead(
        val method: String,
        val target: String,
        val headers: List<Pair<String, String>>,
    ) {
        fun singleHeader(lowerName: String): String? =
            headers.firstOrNull { (name, _) -> name.equals(lowerName, ignoreCase = true) }?.second
    }

    private class HttpResponseHead(
        val statusLine: String,
        val statusCode: Int,
        val headers: List<Pair<String, String>>,
    ) {
        fun firstHeader(lowerName: String): String? = headers.firstOrNull { (name, _) -> name.equals(lowerName, ignoreCase = true) }?.second
    }

    private sealed interface HeadReadResult {
        data class Request(
            val head: HttpRequestHead,
        ) : HeadReadResult

        data class Error(
            val status: Int,
            val reason: String,
            val error: String,
        ) : HeadReadResult

        data object Eof : HeadReadResult
    }

    private class SocketPair(
        val client: Socket,
    ) {
        private val writeLock = Any()
        private val pairLock = Any()
        val closed = AtomicBoolean(false)

        @Volatile var ticket: AuthenticatedTicket? = null

        @Volatile private var upstreamSocket: Socket? = null

        fun attachUpstreamIfOpen(socket: Socket): Boolean =
            synchronized(pairLock) {
                if (closed.get()) return false
                upstreamSocket = socket
                true
            }

        fun shutdownUpstreamOutput() {
            val socket = synchronized(pairLock) { upstreamSocket }
            if (socket != null) {
                runCatching { socket.shutdownOutput() }
            }
        }

        fun writeClient(
            bytes: ByteArray,
            length: Int = bytes.size,
        ): Boolean =
            synchronized(writeLock) {
                if (closed.get()) return false
                try {
                    val out = client.getOutputStream()
                    out.write(bytes, 0, length)
                    out.flush()
                    true
                } catch (_: IOException) {
                    false
                }
            }

        fun closeAndStop() {
            val upstreamToClose: Socket?
            synchronized(pairLock) {
                closed.set(true)
                upstreamToClose = upstreamSocket.also { upstreamSocket = null }
            }
            runCatching { client.close() }
            runCatching { upstreamToClose?.close() }
        }
    }

    private companion object {
        const val LOOPBACK_IP = "127.0.0.1"
        const val GATEWAY_PROTOCOL = "hermes-gateway-v1"
        const val TICKET_PROTOCOL_PREFIX = "hermes-gateway-ticket."
        const val TICKET_HEADER = "x-hermes-gateway-ticket"
        const val MAX_CONCURRENT_CONNECTIONS = 64
        const val MAX_LINE_BYTES = 8192
        const val MAX_CHUNK_LINE_BYTES = 128
        const val MAX_TOTAL_HEADER_BYTES = 32 * 1024
        const val MAX_HEADER_COUNT = 64
        const val MAX_HTTP_BODY_BYTES = 16L * 1024 * 1024
        const val IO_BUFFER_BYTES = 8192
        const val HTTP_READ_TIMEOUT_MS = 15_000
        const val UPSTREAM_CONNECT_TIMEOUT_MS = 5_000
        const val UPSTREAM_HTTP_READ_TIMEOUT_MS = 90_000
        const val WS_READ_TIMEOUT_MS = 10_000
        const val STOP_AWAIT_MS = 500L

        val ALLOWED_HTTP_METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")
        val SINGLETON_REQUEST_HEADERS =
            setOf(
                "connection",
                "content-length",
                "expect",
                "host",
                "sec-websocket-key",
                "sec-websocket-protocol",
                "sec-websocket-version",
                "transfer-encoding",
                "upgrade",
                TICKET_HEADER,
            )
        val STRIPPED_HTTP_REQUEST_HEADERS =
            setOf("connection", "host", "keep-alive", "te", "trailer", TICKET_HEADER)
        val STRIPPED_WS_REQUEST_HEADERS =
            setOf("connection", "host", "keep-alive", "sec-websocket-protocol", "upgrade", TICKET_HEADER)
        val STRIPPED_HTTP_RESPONSE_HEADERS = setOf("connection", "keep-alive", TICKET_HEADER)
    }
}
