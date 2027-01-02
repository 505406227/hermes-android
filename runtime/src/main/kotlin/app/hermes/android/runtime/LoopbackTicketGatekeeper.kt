package app.hermes.android.runtime

import org.json.JSONObject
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
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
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
 * - Tags every live client+upstream socket pair with [AuthenticatedTicket]. On targeted
 *   revocation, immediately closes every matching client socket first, then sends native Hermes
 *   `prompt.cancel` / `session.interrupt` (with `session.resume` generation-refresh fallback) on
 *   the victim's uncompressed upstream WebSocket before closing upstream — leaving Hermes and
 *   unrelated valid grants untouched.
 * - Lock order (strictly acyclic): `stateLock` -> `pair.pairLock` (leaf); `pair.sessionLock`
 *   (leaf), `pair.upstreamWriteLock` (upstream writes only), and `pair.writeLock` (client writes
 *   only) are never nested under `stateLock` or each other.
 * - Returns honest counters: exact `revokedTicketRejects` from `401` rejections and `0` for
 *   unobserved active/completed/cancelled turn counts.
 */
internal class LoopbackTicketGatekeeper(
    private val upstreamPort: Int,
    private val ticketConsumer: (clientTicket: String, requireSocket: Boolean) -> ConsumedTicket?,
    private val authActiveCheck: (AuthenticatedTicket) -> Boolean,
) {
    private val stateLock = Any()
    private val wsRandom = SecureRandom()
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
        // Cut off all revoked clients immediately before issuing any upstream cancel RPCs.
        victims.forEach { it.closeClientOnly() }
        val revokeDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WS_CANCEL_DEADLINE_MS)
        victims.forEach { cancelAndCloseVictim(it, revokeDeadlineNanos) }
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
                    SocketPair(client, nextInternalRpcPrefix())
                } catch (_: IOException) {
                    runCatching { client.close() }
                    continue
                }
            val shouldCloseImmediately =
                synchronized(stateLock) {
                    if (stopRequested.get()) {
                        true
                    } else {
                        activePairs.add(pair)
                        false
                    }
                }
            if (shouldCloseImmediately) {
                pair.closeAndStop()
                return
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
        val connectionTokens = connectionHeaderTokens(request)
        if ("content-length" in connectionTokens || "transfer-encoding" in connectionTokens) {
            writeJsonError(pair, 400, "Bad Request", "invalid_connection_header")
            return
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
                    if (
                        lower in STRIPPED_WS_REQUEST_HEADERS ||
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
                    val lower = name.lowercase(Locale.ROOT)
                    if (lower == TICKET_HEADER || lower == "sec-websocket-extensions") continue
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
        pair.isWebSocket.set(true)
        try {
            pumpExecutor.execute {
                try {
                    pumpWsClientToUpstream(clientIn, upstreamOut, pair)
                } finally {
                    if (!pair.clientRevoked.get()) {
                        pair.closeAndStop()
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            return
        }
        try {
            pumpWsUpstreamToClient(upstreamIn, pair)
        } finally {
            pair.failPendingInternalRpcs()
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
        val assembler = WsTextAssembler(MAX_WS_INSPECT_BYTES)
        val streamBuf = ByteArray(IO_BUFFER_BYTES)
        var sawEof = false
        while (!stopRequested.get() && !pair.closed.get() && !pair.clientRevoked.get()) {
            val header =
                when (val result = readWsFrameHeader(input) { stopRequested.get() || pair.closed.get() || pair.clientRevoked.get() }) {
                    is WsHeaderResult.Header -> result
                    WsHeaderResult.Eof -> {
                        sawEof = true
                        break
                    }
                    WsHeaderResult.Invalid -> {
                        pair.upstreamFramingCorrupted.set(true)
                        break
                    }
                    WsHeaderResult.Aborted -> break
                }
            if (header.payloadLength <= MAX_WS_INSPECT_BYTES.toLong()) {
                val payloadLen = header.payloadLength.toInt()
                val rawPayload = ByteArray(payloadLen)
                val readOk =
                    readExactBytes(input, rawPayload, 0, payloadLen) {
                        stopRequested.get() || pair.closed.get() || pair.clientRevoked.get()
                    }
                if (!readOk) {
                    break
                }
                if (header.opcode == 1 || header.opcode == 0) {
                    val unmasked = unmaskCopy(rawPayload, header.masked, header.maskKey)
                    assembler.onFrame(header.fin, header.opcode, unmasked)?.let { text ->
                        recordClientWsJson(pair, text)
                    }
                } else {
                    assembler.onFrame(header.fin, header.opcode, EMPTY_BYTES)
                }
                val rawFrame = concatBytes(header.rawHeader, rawPayload)
                if (!pair.writeUpstreamRaw(output, rawFrame, checkNotRevoked = true, stopRequested)) {
                    break
                }
            } else {
                assembler.onOversizedFrame(header.fin, header.opcode)
                val streamed =
                    pair.streamUpstreamFrame(
                        input = input,
                        output = output,
                        header = header,
                        buffer = streamBuf,
                        stopFlag = stopRequested,
                    )
                if (!streamed) break
            }
        }
        if (sawEof && !stopRequested.get() && !pair.closed.get() && !pair.clientRevoked.get()) {
            pair.shutdownUpstreamOutput()
        }
    }

    private fun pumpWsUpstreamToClient(
        input: BufferedInputStream,
        pair: SocketPair,
    ) {
        val assembler = WsTextAssembler(MAX_WS_INSPECT_BYTES)
        val streamBuf = ByteArray(IO_BUFFER_BYTES)
        while (!stopRequested.get() && !pair.closed.get()) {
            val header =
                when (val result = readWsFrameHeader(input) { stopRequested.get() || pair.closed.get() }) {
                    is WsHeaderResult.Header -> result
                    WsHeaderResult.Eof, WsHeaderResult.Aborted -> break
                    WsHeaderResult.Invalid -> {
                        pair.upstreamFramingCorrupted.set(true)
                        break
                    }
                }
            if (header.payloadLength <= MAX_WS_INSPECT_BYTES.toLong()) {
                val payloadLen = header.payloadLength.toInt()
                val rawPayload = ByteArray(payloadLen)
                if (!readExactBytes(input, rawPayload, 0, payloadLen) { stopRequested.get() || pair.closed.get() }) {
                    pair.upstreamFramingCorrupted.set(true)
                    break
                }
                if (!pair.clientRevoked.get()) {
                    val rawFrame = concatBytes(header.rawHeader, rawPayload)
                    if (!pair.writeClient(rawFrame) && !pair.clientRevoked.get()) break
                }
                if (header.opcode == 1 || header.opcode == 0) {
                    val unmasked = unmaskCopy(rawPayload, header.masked, header.maskKey)
                    assembler.onFrame(header.fin, header.opcode, unmasked)?.let { text ->
                        recordUpstreamWsJson(pair, text)
                    }
                } else {
                    assembler.onFrame(header.fin, header.opcode, EMPTY_BYTES)
                    if (header.opcode == WS_OPCODE_CLOSE && pair.clientRevoked.get()) {
                        pair.failPendingInternalRpcs()
                        break
                    }
                }
            } else {
                assembler.onOversizedFrame(header.fin, header.opcode)
                if (!pair.clientRevoked.get()) {
                    if (!pair.writeClient(header.rawHeader) && !pair.clientRevoked.get()) break
                }
                var remaining = header.payloadLength
                var streamFailed = false
                while (remaining > 0L) {
                    if (stopRequested.get() || pair.closed.get()) {
                        streamFailed = true
                        break
                    }
                    val toRead = minOf(streamBuf.size.toLong(), remaining).toInt()
                    val read =
                        try {
                            input.read(streamBuf, 0, toRead)
                        } catch (_: SocketTimeoutException) {
                            continue
                        } catch (_: IOException) {
                            streamFailed = true
                            break
                        }
                    if (read < 0) {
                        streamFailed = true
                        break
                    }
                    if (!pair.clientRevoked.get()) {
                        if (!pair.writeClient(streamBuf, read) && !pair.clientRevoked.get()) {
                            streamFailed = true
                            break
                        }
                    }
                    remaining -= read
                }
                if (streamFailed) {
                    if (remaining > 0L) pair.upstreamFramingCorrupted.set(true)
                    break
                }
            }
        }
    }

    private fun cancelAndCloseVictim(
        pair: SocketPair,
        deadlineNanos: Long,
    ) {
        if (!pair.cancelStarted.compareAndSet(false, true)) return
        try {
            if (!pair.isWebSocket.get() || stopRequested.get() || pair.upstreamFramingCorrupted.get() || pair.closed.get()) {
                return
            }
            val upstreamOut = pair.upstreamOutputStream() ?: return
            val snapshot = pair.snapshotWsSessions()
            if (snapshot.sessions.isEmpty()) {
                sendWsCloseFrame(pair, upstreamOut)
                return
            }
            for (session in snapshot.sessions) {
                if (stopRequested.get() || pair.closed.get() || pair.upstreamFramingCorrupted.get()) break
                if (remainingMs(deadlineNanos) <= 0L) break
                val sentAdmissions = mutableSetOf<String>()
                if (snapshot.authorityMode != false) {
                    for (admissionId in session.admissionIds) {
                        if (stopRequested.get() || pair.closed.get() || pair.upstreamFramingCorrupted.get()) break
                        val budgetMs = remainingMs(deadlineNanos)
                        if (budgetMs <= 0L) break
                        sentAdmissions.add(admissionId)
                        sendInternalCancelRpc(
                            pair = pair,
                            upstreamOut = upstreamOut,
                            method = "prompt.cancel",
                            params = JSONObject().put("session_id", session.sessionId).put("admission_id", admissionId),
                            timeoutMs = budgetMs,
                        )
                    }
                    var interruptSucceeded = false
                    val knownGen = session.executionGeneration
                    if (
                        knownGen != null &&
                        remainingMs(deadlineNanos) > 0L &&
                        !stopRequested.get() &&
                        !pair.upstreamFramingCorrupted.get()
                    ) {
                        val reply =
                            sendInternalCancelRpc(
                                pair = pair,
                                upstreamOut = upstreamOut,
                                method = "session.interrupt",
                                params = JSONObject().put("session_id", session.sessionId).put("execution_generation", knownGen),
                                timeoutMs = remainingMs(deadlineNanos),
                            )
                        interruptSucceeded = reply != null && !reply.has("error")
                    }
                    if (
                        !interruptSucceeded &&
                        remainingMs(deadlineNanos) > 0L &&
                        !stopRequested.get() &&
                        !pair.closed.get() &&
                        !pair.upstreamFramingCorrupted.get()
                    ) {
                        val resumeReply =
                            sendInternalCancelRpc(
                                pair = pair,
                                upstreamOut = upstreamOut,
                                method = "session.resume",
                                params = JSONObject().put("session_id", session.sessionId).put("omit_messages", true),
                                timeoutMs = remainingMs(deadlineNanos),
                            )
                        val resumeResult = resumeReply?.takeUnless { it.has("error") }?.optJSONObject("result")
                        if (resumeResult != null) {
                            for (admissionId in extractAdmissionIds(resumeResult)) {
                                if (!sentAdmissions.add(admissionId)) continue
                                val budgetMs = remainingMs(deadlineNanos)
                                if (budgetMs <= 0L || stopRequested.get() || pair.upstreamFramingCorrupted.get()) break
                                sendInternalCancelRpc(
                                    pair = pair,
                                    upstreamOut = upstreamOut,
                                    method = "prompt.cancel",
                                    params = JSONObject().put("session_id", session.sessionId).put("admission_id", admissionId),
                                    timeoutMs = budgetMs,
                                )
                            }
                            val freshGen = extractExecutionGeneration(resumeResult)
                            val budgetMs = remainingMs(deadlineNanos)
                            if (freshGen != null && budgetMs > 0L && !stopRequested.get() && !pair.upstreamFramingCorrupted.get()) {
                                sendInternalCancelRpc(
                                    pair = pair,
                                    upstreamOut = upstreamOut,
                                    method = "session.interrupt",
                                    params = JSONObject().put("session_id", session.sessionId).put("execution_generation", freshGen),
                                    timeoutMs = budgetMs,
                                )
                            }
                        }
                    }
                } else {
                    val budgetMs = remainingMs(deadlineNanos)
                    if (budgetMs > 0L) {
                        sendInternalCancelRpc(
                            pair = pair,
                            upstreamOut = upstreamOut,
                            method = "session.interrupt",
                            params = JSONObject().put("session_id", session.sessionId),
                            timeoutMs = budgetMs,
                        )
                    }
                }
            }
            if (!stopRequested.get() && !pair.closed.get() && !pair.upstreamFramingCorrupted.get()) {
                sendWsCloseFrame(pair, upstreamOut)
            }
        } finally {
            pair.closeAndStop()
        }
    }

    private fun sendInternalCancelRpc(
        pair: SocketPair,
        upstreamOut: OutputStream,
        method: String,
        params: JSONObject,
        timeoutMs: Long,
    ): JSONObject? {
        if (timeoutMs <= 0L || stopRequested.get() || pair.closed.get() || pair.upstreamFramingCorrupted.get()) {
            return null
        }
        val rpcId = "${pair.internalRpcPrefix}${pair.nextRpcId()}"
        val payload =
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", rpcId)
                .put("method", method)
                .put("params", params)
                .toString()
                .toByteArray(StandardCharsets.UTF_8)
        val future = CompletableFuture<JSONObject>()
        pair.pendingInternalRpcs[rpcId] = future
        return try {
            val frame = encodeWsMaskedFrame(WS_OPCODE_TEXT, payload)
            if (!pair.writeUpstreamRaw(upstreamOut, frame, checkNotRevoked = false, stopRequested)) {
                return null
            }
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: TimeoutException) {
            null
        } catch (_: ExecutionException) {
            null
        } catch (_: CancellationException) {
            null
        } finally {
            pair.pendingInternalRpcs.remove(rpcId)
        }
    }

    private fun sendWsCloseFrame(
        pair: SocketPair,
        upstreamOut: OutputStream,
    ) {
        val frame = encodeWsMaskedFrame(WS_OPCODE_CLOSE, WS_CLOSE_NORMAL_PAYLOAD)
        pair.writeUpstreamRaw(upstreamOut, frame, checkNotRevoked = false, stopRequested)
    }

    private fun encodeWsMaskedFrame(
        opcode: Int,
        payload: ByteArray,
    ): ByteArray {
        val len = payload.size
        val headerSize =
            when {
                len <= 125 -> 2
                len <= 65_535 -> 4
                else -> 10
            }
        val mask = ByteArray(4)
        wsRandom.nextBytes(mask)
        val out = ByteArray(headerSize + 4 + len)
        out[0] = (0x80 or (opcode and 0x0F)).toByte()
        var pos = 1
        when {
            len <= 125 -> out[pos++] = (0x80 or len).toByte()
            len <= 65_535 -> {
                out[pos++] = (0x80 or 126).toByte()
                out[pos++] = ((len ushr 8) and 0xFF).toByte()
                out[pos++] = (len and 0xFF).toByte()
            }
            else -> {
                val longLen = len.toLong()
                out[pos++] = (0x80 or 127).toByte()
                for (shift in 56 downTo 0 step 8) {
                    out[pos++] = ((longLen ushr shift) and 0xFFL).toByte()
                }
            }
        }
        System.arraycopy(mask, 0, out, pos, 4)
        pos += 4
        for (i in 0 until len) {
            out[pos + i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
        }
        return out
    }

    private fun readWsFrameHeader(
        input: InputStream,
        abortCheck: () -> Boolean,
    ): WsHeaderResult {
        val firstByte =
            when (val b = readFirstWsByte(input, abortCheck)) {
                -1 -> return WsHeaderResult.Eof
                -2 -> return WsHeaderResult.Aborted
                else -> b
            }
        val secondByte =
            when (val b = readFirstWsByte(input, abortCheck)) {
                -1 -> return if (abortCheck()) WsHeaderResult.Aborted else WsHeaderResult.Invalid
                -2 -> return WsHeaderResult.Aborted
                else -> b
            }
        val fin = (firstByte and 0x80) != 0
        val rsv = firstByte and 0x70
        val opcode = firstByte and 0x0F
        val masked = (secondByte and 0x80) != 0
        val len7 = secondByte and 0x7F
        if (rsv != 0) return WsHeaderResult.Invalid
        if (opcode >= 8 && (!fin || len7 > 125)) return WsHeaderResult.Invalid
        val headerOut = ByteArrayOutputStream(14)
        headerOut.write(firstByte)
        headerOut.write(secondByte)
        val payloadLength =
            when {
                len7 <= 125 -> len7.toLong()
                len7 == 126 -> {
                    val ext = ByteArray(2)
                    if (!readExactBytes(input, ext, 0, 2, abortCheck)) {
                        return if (abortCheck()) WsHeaderResult.Aborted else WsHeaderResult.Invalid
                    }
                    headerOut.write(ext)
                    (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
                }
                else -> {
                    val ext = ByteArray(8)
                    if (!readExactBytes(input, ext, 0, 8, abortCheck)) {
                        return if (abortCheck()) WsHeaderResult.Aborted else WsHeaderResult.Invalid
                    }
                    headerOut.write(ext)
                    var value = 0L
                    for (b in ext) {
                        value = (value shl 8) or (b.toLong() and 0xFFL)
                    }
                    if (value < 0L) return WsHeaderResult.Invalid
                    value
                }
            }
        val maskKey =
            if (masked) {
                ByteArray(4).also { key ->
                    if (!readExactBytes(input, key, 0, 4, abortCheck)) {
                        return if (abortCheck()) WsHeaderResult.Aborted else WsHeaderResult.Invalid
                    }
                    headerOut.write(key)
                }
            } else {
                null
            }
        return WsHeaderResult.Header(headerOut.toByteArray(), fin, opcode, masked, maskKey, payloadLength)
    }

    private fun readFirstWsByte(
        input: InputStream,
        abortCheck: () -> Boolean,
    ): Int {
        while (!abortCheck()) {
            val b =
                try {
                    input.read()
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: IOException) {
                    return -1
                }
            return if (b < 0) -1 else b
        }
        return -2
    }

    private fun nextInternalRpcPrefix(): String {
        val nonce = ByteArray(12)
        wsRandom.nextBytes(nonce)
        val hex = nonce.joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xFF) }
        return "__rt_cancel_${hex}_"
    }

    private fun readExactBytes(
        input: InputStream,
        dest: ByteArray,
        offset: Int,
        length: Int,
        abortCheck: () -> Boolean,
    ): Boolean {
        var pos = 0
        while (pos < length) {
            if (abortCheck()) return false
            val read =
                try {
                    input.read(dest, offset + pos, length - pos)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: IOException) {
                    return false
                }
            if (read < 0) return false
            pos += read
        }
        return true
    }

    private fun unmaskCopy(
        raw: ByteArray,
        masked: Boolean,
        maskKey: ByteArray?,
    ): ByteArray {
        if (!masked || maskKey == null) return raw
        val out = ByteArray(raw.size)
        for (i in raw.indices) {
            out[i] = (raw[i].toInt() xor maskKey[i and 3].toInt()).toByte()
        }
        return out
    }

    private fun concatBytes(
        first: ByteArray,
        second: ByteArray,
    ): ByteArray {
        if (second.isEmpty()) return first
        val out = ByteArray(first.size + second.size)
        System.arraycopy(first, 0, out, 0, first.size)
        System.arraycopy(second, 0, out, first.size, second.size)
        return out
    }

    private fun remainingMs(deadlineNanos: Long): Long = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())

    private fun recordClientWsJson(
        pair: SocketPair,
        text: String,
    ) {
        val frame = parseJsonObject(text) ?: return
        if (frame.has("jsonrpc") && frame.opt("jsonrpc") != "2.0") return
        if (!frame.has("method")) return
        val params = frame.optJSONObject("params") ?: return
        val sessionId = extractSessionId(params) ?: return
        val generation = extractExecutionGeneration(params)
        val admissions = extractAdmissionIds(params)
        val reqId = rpcIdKey(frame)
        pair.recordSessionObservation(sessionId, generation, admissions, requestId = reqId)
    }

    private fun recordUpstreamWsJson(
        pair: SocketPair,
        text: String,
    ) {
        val frame = parseJsonObject(text) ?: return
        val rawId = frame.opt("id")
        if (rawId is String && rawId.startsWith(pair.internalRpcPrefix)) {
            pair.pendingInternalRpcs.remove(rawId)?.complete(frame)
            return
        }
        if (frame.has("method")) {
            if (frame.opt("method") != "event") return
            val params = frame.optJSONObject("params") ?: return
            if (nonBlankString(params, "type") == "gateway.ready") {
                val authority = params.optJSONObject("payload")?.opt("session_authority")
                if (authority is Boolean) {
                    pair.setAuthorityMode(authority)
                }
            }
            val sessionId = extractSessionId(params) ?: return
            pair.recordSessionObservation(
                sessionId = sessionId,
                generation = extractExecutionGeneration(params),
                admissionIds = extractAdmissionIds(params),
                requestId = null,
            )
            return
        }
        val reqId = rpcIdKey(frame)
        if (frame.has("error") && !frame.has("result")) {
            if (reqId != null) pair.removeRpcSession(reqId)
            return
        }
        val result = frame.optJSONObject("result") ?: return
        val mappedSessionId = reqId?.let { pair.removeRpcSession(it) }
        val sessionId = extractSessionId(result) ?: mappedSessionId ?: return
        pair.recordSessionObservation(
            sessionId = sessionId,
            generation = extractExecutionGeneration(result),
            admissionIds = extractAdmissionIds(result),
            requestId = null,
        )
    }

    private fun parseJsonObject(text: String): JSONObject? {
        val trimmed = text.trimStart()
        if (!trimmed.startsWith('{')) return null
        return try {
            JSONObject(trimmed)
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun nonBlankString(
        obj: JSONObject?,
        key: String,
    ): String? = (obj?.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }

    private fun strictNonNegativeLong(
        obj: JSONObject?,
        key: String,
    ): Long? {
        val raw = obj?.opt(key) ?: return null
        val value =
            when (raw) {
                is Int -> raw.toLong()
                is Long -> raw
                is Short -> raw.toLong()
                is Byte -> raw.toLong()
                else -> return null
            }
        return value.takeIf { it >= 0L }
    }

    private fun rpcIdKey(frame: JSONObject): String? {
        val raw = frame.opt("id") ?: return null
        return when (raw) {
            is String -> raw.takeIf { it.isNotEmpty() }
            is Int, is Long, is Short, is Byte -> raw.toString()
            else -> null
        }
    }

    private fun extractSessionId(obj: JSONObject): String? =
        nonBlankString(obj, "session_id")
            ?: nonBlankString(obj.optJSONObject("ref"), "session_id")
            ?: nonBlankString(obj.optJSONObject("payload"), "session_id")
            ?: nonBlankString(obj.optJSONObject("handle")?.optJSONObject("ref"), "session_id")
            ?: nonBlankString(obj.optJSONObject("snapshot")?.optJSONObject("handle")?.optJSONObject("ref"), "session_id")

    private fun extractExecutionGeneration(obj: JSONObject): Long? =
        strictNonNegativeLong(obj, "execution_generation")
            ?: strictNonNegativeLong(obj.optJSONObject("payload"), "execution_generation")
            ?: strictNonNegativeLong(obj.optJSONObject("handle"), "execution_generation")
            ?: strictNonNegativeLong(obj.optJSONObject("snapshot")?.optJSONObject("handle"), "execution_generation")

    private fun extractAdmissionIds(obj: JSONObject): List<String> {
        val collected = linkedSetOf<String>()
        nonBlankString(obj, "admission_id")?.let { collected.add(it) }
        nonBlankString(obj.optJSONObject("payload"), "admission_id")?.let { collected.add(it) }
        val snapshot = obj.optJSONObject("snapshot")
        val arrays =
            listOfNotNull(
                obj.optJSONArray("pending"),
                obj.optJSONArray("prompts"),
                snapshot?.optJSONArray("pending"),
                snapshot?.optJSONArray("prompts"),
            )
        for (admissionArray in arrays) {
            for (index in 0 until admissionArray.length()) {
                nonBlankString(admissionArray.optJSONObject(index), "admission_id")?.let { collected.add(it) }
            }
        }
        return collected.toList()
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
        if (name.isEmpty() || name.length > 128) return false
        return name.all { ch -> ch.code in 33..126 && ch != ':' }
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

    private sealed interface WsHeaderResult {
        data class Header(
            val rawHeader: ByteArray,
            val fin: Boolean,
            val opcode: Int,
            val masked: Boolean,
            val maskKey: ByteArray?,
            val payloadLength: Long,
        ) : WsHeaderResult

        data object Eof : WsHeaderResult

        data object Invalid : WsHeaderResult

        data object Aborted : WsHeaderResult
    }

    private class WsTextAssembler(
        private val maxBytes: Int,
    ) {
        private var active = false
        private var overflowed = false
        private val buffer = ByteArrayOutputStream()

        fun onFrame(
            fin: Boolean,
            opcode: Int,
            unmaskedPayload: ByteArray,
        ): String? {
            if (opcode >= 8) return null
            if (opcode == 1) {
                buffer.reset()
                overflowed = false
                if (unmaskedPayload.size > maxBytes) {
                    active = !fin
                    overflowed = !fin
                    return null
                }
                buffer.write(unmaskedPayload)
                if (fin) {
                    active = false
                    val text = buffer.toString(StandardCharsets.UTF_8.name())
                    buffer.reset()
                    return text
                }
                active = true
                return null
            }
            if (opcode == 0) {
                if (!active) return null
                if (overflowed || buffer.size() > maxBytes - unmaskedPayload.size) {
                    overflowed = true
                    if (fin) {
                        active = false
                        overflowed = false
                        buffer.reset()
                    }
                    return null
                }
                buffer.write(unmaskedPayload)
                if (fin) {
                    active = false
                    val text = buffer.toString(StandardCharsets.UTF_8.name())
                    buffer.reset()
                    return text
                }
                return null
            }
            active = false
            overflowed = false
            buffer.reset()
            return null
        }

        fun onOversizedFrame(
            fin: Boolean,
            opcode: Int,
        ) {
            if (opcode >= 8) return
            if (opcode == 1 || opcode == 0) {
                buffer.reset()
                if (fin) {
                    active = false
                    overflowed = false
                } else {
                    active = true
                    overflowed = true
                }
            } else {
                active = false
                overflowed = false
                buffer.reset()
            }
        }
    }

    private class TrackedWsSession(
        var executionGeneration: Long? = null,
        val admissionIds: LinkedHashSet<String> = linkedSetOf(),
    )

    private data class WsSessionSnapshot(
        val sessionId: String,
        val executionGeneration: Long?,
        val admissionIds: List<String>,
    )

    private data class WsConnectionSnapshot(
        val authorityMode: Boolean?,
        val sessions: List<WsSessionSnapshot>,
    )

    private class SocketPair(
        val client: Socket,
        val internalRpcPrefix: String,
    ) {
        private val writeLock = Any()
        private val pairLock = Any()
        private val upstreamWriteLock = Any()
        private val sessionLock = Any()
        private var authorityMode: Boolean? = null
        private val trackedSessions = LinkedHashMap<String, TrackedWsSession>()
        private val rpcRequestSessions = LinkedHashMap<String, String>()
        private val rpcIdCounter = AtomicInteger(0)
        val pendingInternalRpcs = ConcurrentHashMap<String, CompletableFuture<JSONObject>>()
        val closed = AtomicBoolean(false)
        val isWebSocket = AtomicBoolean(false)
        val clientRevoked = AtomicBoolean(false)
        val upstreamFramingCorrupted = AtomicBoolean(false)
        val cancelStarted = AtomicBoolean(false)

        @Volatile var ticket: AuthenticatedTicket? = null

        @Volatile private var upstreamSocket: Socket? = null

        fun nextRpcId(): Int = rpcIdCounter.incrementAndGet()

        fun attachUpstreamIfOpen(socket: Socket): Boolean =
            synchronized(pairLock) {
                if (closed.get()) return false
                upstreamSocket = socket
                true
            }

        fun upstreamOutputStream(): OutputStream? {
            val socket = upstreamSocket ?: return null
            return try {
                socket.getOutputStream()
            } catch (_: IOException) {
                null
            }
        }

        fun shutdownUpstreamOutput() {
            val socket = synchronized(pairLock) { upstreamSocket }
            if (socket != null) {
                runCatching { socket.shutdownOutput() }
            }
        }

        fun setAuthorityMode(enabled: Boolean) {
            synchronized(sessionLock) {
                authorityMode = enabled
            }
        }

        fun recordSessionObservation(
            sessionId: String,
            generation: Long?,
            admissionIds: List<String>,
            requestId: String?,
        ) {
            synchronized(sessionLock) {
                val existing = trackedSessions.remove(sessionId) ?: TrackedWsSession()
                if (generation != null) {
                    existing.executionGeneration = generation
                }
                for (admissionId in admissionIds) {
                    existing.admissionIds.remove(admissionId)
                    while (existing.admissionIds.size >= MAX_ADMISSIONS_PER_SESSION) {
                        val oldest = existing.admissionIds.iterator()
                        oldest.next()
                        oldest.remove()
                    }
                    existing.admissionIds.add(admissionId)
                }
                while (trackedSessions.size >= MAX_TRACKED_SESSIONS) {
                    val oldest = trackedSessions.entries.iterator()
                    oldest.next()
                    oldest.remove()
                }
                trackedSessions[sessionId] = existing
                if (requestId != null) {
                    rpcRequestSessions.remove(requestId)
                    while (rpcRequestSessions.size >= MAX_PENDING_RPC_CORRELATIONS) {
                        val oldest = rpcRequestSessions.entries.iterator()
                        oldest.next()
                        oldest.remove()
                    }
                    rpcRequestSessions[requestId] = sessionId
                }
            }
        }

        fun removeRpcSession(requestId: String): String? = synchronized(sessionLock) { rpcRequestSessions.remove(requestId) }

        fun snapshotWsSessions(): WsConnectionSnapshot =
            synchronized(sessionLock) {
                WsConnectionSnapshot(
                    authorityMode = authorityMode,
                    sessions =
                        trackedSessions.entries.map { (sid, state) ->
                            WsSessionSnapshot(
                                sessionId = sid,
                                executionGeneration = state.executionGeneration,
                                admissionIds = state.admissionIds.toList(),
                            )
                        },
                )
            }

        fun writeUpstreamRaw(
            output: OutputStream,
            bytes: ByteArray,
            checkNotRevoked: Boolean,
            stopFlag: AtomicBoolean,
        ): Boolean =
            synchronized(upstreamWriteLock) {
                if (closed.get() || stopFlag.get() || (checkNotRevoked && clientRevoked.get())) {
                    return false
                }
                try {
                    output.write(bytes)
                    output.flush()
                    true
                } catch (_: IOException) {
                    upstreamFramingCorrupted.set(true)
                    false
                }
            }

        fun streamUpstreamFrame(
            input: InputStream,
            output: OutputStream,
            header: WsHeaderResult.Header,
            buffer: ByteArray,
            stopFlag: AtomicBoolean,
        ): Boolean =
            synchronized(upstreamWriteLock) {
                if (closed.get() || stopFlag.get() || clientRevoked.get()) {
                    return false
                }
                var remaining = header.payloadLength
                try {
                    output.write(header.rawHeader)
                    while (remaining > 0L) {
                        if (closed.get() || stopFlag.get() || clientRevoked.get()) {
                            upstreamFramingCorrupted.set(true)
                            return false
                        }
                        val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                        val read =
                            try {
                                input.read(buffer, 0, toRead)
                            } catch (_: SocketTimeoutException) {
                                continue
                            }
                        if (read < 0) {
                            upstreamFramingCorrupted.set(true)
                            return false
                        }
                        output.write(buffer, 0, read)
                        remaining -= read
                    }
                    output.flush()
                    true
                } catch (_: IOException) {
                    upstreamFramingCorrupted.set(true)
                    false
                }
            }

        fun writeClient(
            bytes: ByteArray,
            length: Int = bytes.size,
        ): Boolean =
            synchronized(writeLock) {
                if (closed.get() || clientRevoked.get()) return false
                try {
                    val out = client.getOutputStream()
                    out.write(bytes, 0, length)
                    out.flush()
                    true
                } catch (_: IOException) {
                    false
                }
            }

        fun closeClientOnly() {
            clientRevoked.set(true)
            runCatching { client.close() }
        }

        fun failPendingInternalRpcs() {
            val error = IOException("closed")
            for (key in pendingInternalRpcs.keys.toList()) {
                pendingInternalRpcs.remove(key)?.completeExceptionally(error)
            }
        }

        fun closeAndStop() {
            val upstreamToClose: Socket?
            synchronized(pairLock) {
                closed.set(true)
                clientRevoked.set(true)
                upstreamToClose = upstreamSocket.also { upstreamSocket = null }
            }
            failPendingInternalRpcs()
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
        const val MAX_WS_INSPECT_BYTES = 256 * 1024
        const val MAX_TRACKED_SESSIONS = 64
        const val MAX_ADMISSIONS_PER_SESSION = 32
        const val MAX_PENDING_RPC_CORRELATIONS = 128
        const val WS_CANCEL_DEADLINE_MS = 3_000L
        const val WS_OPCODE_TEXT = 1
        const val WS_OPCODE_CLOSE = 8
        const val HTTP_READ_TIMEOUT_MS = 15_000
        const val UPSTREAM_CONNECT_TIMEOUT_MS = 5_000
        const val UPSTREAM_HTTP_READ_TIMEOUT_MS = 90_000
        const val WS_READ_TIMEOUT_MS = 10_000
        const val STOP_AWAIT_MS = 500L
        val EMPTY_BYTES = ByteArray(0)
        val WS_CLOSE_NORMAL_PAYLOAD = byteArrayOf(0x03.toByte(), 0xE8.toByte())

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
            setOf(
                "connection",
                "host",
                "keep-alive",
                "sec-websocket-extensions",
                "sec-websocket-protocol",
                "te",
                "trailer",
                "upgrade",
                TICKET_HEADER,
            )
        val STRIPPED_HTTP_RESPONSE_HEADERS = setOf("connection", "keep-alive", TICKET_HEADER)
    }
}
