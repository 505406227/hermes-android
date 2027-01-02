package app.hermes.android.runtime

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Authenticated ticket identity bound to a grant and generation inside `:runtime`. */
internal data class AuthenticatedTicket(
    val grantId: String,
    val generation: Long,
)

/** Snapshot of synthetic loopback gateway execution and rejection counters. */
internal data class GatewayRuntimeStats(
    val gatewayRunning: Boolean,
    val activeTurnCount: Int,
    val cancelledTurnCount: Int,
    val completedTurnCount: Int,
    val revokedTicketRejects: Int,
)

/**
 * Minimal standard-JDK loopback synthetic Native Hermes Gateway peer hosted inside `:runtime`.
 *
 * Strictly serves the native HTTP and WebSocket JSON-RPC endpoints exercised by `:app`'s
 * unmodified `Api` + `NativeGateway` + `PhoneAccess` client protocol so dual-UID integration,
 * targeted ticket revocation (HTTP 401 while keeping the gateway alive), and active turn
 * cancellation on `TX_STOP` can be verified without duplicating upstream Hermes engine code.
 */
internal class LoopbackNativeGatewayHost(
    val home: String,
    private val ticketValidator: (token: String, requireSocket: Boolean) -> AuthenticatedTicket?,
) {
    private val stateLock = Any()
    private val permanentlyStopped = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private val cancelledTurnCount = AtomicInteger(0)
    private val completedTurnCount = AtomicInteger(0)
    private val revokedTicketRejects = AtomicInteger(0)
    private val activeTurnCount = AtomicInteger(0)
    private val rowIdCounter = AtomicLong(0L)
    private val connThreadCounter = AtomicInteger(0)
    private val turnThreadCounter = AtomicInteger(0)
    private val activeConnections = linkedSetOf<ClientConnection>()
    private val activeTurns = linkedSetOf<ActiveTurn>()
    private val sessions = linkedMapOf<String, SessionState>()
    private val admissions = linkedMapOf<String, AdmissionState>()
    private val connectionExecutor =
        ThreadPoolExecutor(
            0,
            MAX_CONCURRENT_CONNECTIONS,
            30L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            { task ->
                Thread(task, "standalone-gw-conn-${connThreadCounter.incrementAndGet()}").apply {
                    isDaemon = true
                }
            },
            ThreadPoolExecutor.AbortPolicy(),
        )
    private val turnExecutor =
        ThreadPoolExecutor(
            0,
            MAX_CONCURRENT_TURNS,
            30L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            { task ->
                Thread(task, "standalone-gw-turn-${turnThreadCounter.incrementAndGet()}").apply {
                    isDaemon = true
                }
            },
            ThreadPoolExecutor.AbortPolicy(),
        )

    @Volatile private var serverSocket: ServerSocket? = null

    @Volatile private var acceptThread: Thread? = null

    val port: Int
        get() = serverSocket?.localPort ?: 0

    fun isRunning(): Boolean = running.get() && !stopRequested.get() && !permanentlyStopped.get()

    fun start(): Int {
        synchronized(stateLock) {
            if (permanentlyStopped.get() || stopRequested.get()) {
                throw IllegalStateException("gateway_stopped")
            }
            if (running.get()) {
                return port
            }
            val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            server.reuseAddress = true
            serverSocket = server
            running.set(true)
            val thread =
                Thread({ acceptLoop(server) }, "standalone-gw-accept").apply {
                    isDaemon = true
                }
            acceptThread = thread
            thread.start()
            return server.localPort
        }
    }

    fun stats(): GatewayRuntimeStats =
        GatewayRuntimeStats(
            gatewayRunning = isRunning(),
            activeTurnCount = activeTurnCount.get(),
            cancelledTurnCount = cancelledTurnCount.get(),
            completedTurnCount = completedTurnCount.get(),
            revokedTicketRejects = revokedTicketRejects.get(),
        )

    /**
     * Closes only WebSocket connections whose opening ticket matches the revoked grant or falls
     * below [minGeneration], leaving the listener and unrelated valid grants completely untouched.
     */
    fun revokeConnections(
        targetGrantId: String,
        minGeneration: Long,
        enforceMinGeneration: Boolean,
    ) {
        val victims =
            synchronized(stateLock) {
                activeConnections.filter { conn ->
                    val ticket = conn.ticket ?: return@filter false
                    val grantMatch = targetGrantId.isNotEmpty() && ticket.grantId == targetGrantId
                    val genMatch = enforceMinGeneration && ticket.generation < minGeneration
                    grantMatch || genMatch
                }
            }
        victims.forEach { it.forceCloseAndDrain() }
    }

    /**
     * Actively stops the listener, interrupts all in-flight turn workers, closes every open
     * client socket, drains active writes so zero further bytes can be emitted afterward, and
     * briefly awaits worker termination latches before returning final counters.
     */
    fun stopAndAwait(): GatewayRuntimeStats {
        val server: ServerSocket?
        val connections: List<ClientConnection>
        val turns: List<ActiveTurn>
        val acceptor: Thread?
        synchronized(stateLock) {
            permanentlyStopped.set(true)
            stopRequested.set(true)
            running.set(false)
            server = serverSocket
            serverSocket = null
            acceptor = acceptThread
            acceptThread = null
            connections = activeConnections.toList()
            turns = activeTurns.toList()
        }
        turns.forEach { turn ->
            turn.cancelled.set(true)
            turn.workerThread?.interrupt()
        }
        connections.forEach { it.forceCloseAndDrain() }
        runCatching { server?.close() }
        acceptor?.interrupt()
        acceptor?.join(500L)
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STOP_AWAIT_TIMEOUT_MS)
        for (turn in turns) {
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos > 0L) {
                runCatching { turn.doneLatch.await(remainingNanos, TimeUnit.NANOSECONDS) }
            }
        }
        connectionExecutor.shutdownNow()
        turnExecutor.shutdownNow()
        return stats()
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running.get() && !stopRequested.get()) {
            val socket =
                try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
            if (stopRequested.get()) {
                runCatching { socket.close() }
                break
            }
            val conn =
                try {
                    socket.tcpNoDelay = true
                    socket.soTimeout = HTTP_READ_TIMEOUT_MS
                    ClientConnection(socket)
                } catch (_: IOException) {
                    runCatching { socket.close() }
                    continue
                }
            synchronized(stateLock) {
                if (stopRequested.get()) {
                    runCatching { socket.close() }
                    return
                }
                activeConnections.add(conn)
            }
            try {
                connectionExecutor.execute {
                    try {
                        handleConnection(conn)
                    } catch (_: IOException) {
                        // Socket closed or aborted during stop/revocation.
                    } finally {
                        synchronized(stateLock) {
                            activeConnections.remove(conn)
                        }
                        conn.forceClose()
                    }
                }
            } catch (_: RejectedExecutionException) {
                if (!stopRequested.get()) {
                    writeHttpJson(
                        conn,
                        503,
                        "Service Unavailable",
                        JSONObject().put("error", "server_busy"),
                    )
                }
                synchronized(stateLock) {
                    activeConnections.remove(conn)
                }
                conn.forceClose()
            } catch (_: RuntimeException) {
                synchronized(stateLock) {
                    activeConnections.remove(conn)
                }
                conn.forceClose()
            }
        }
    }

    private fun handleConnection(conn: ClientConnection) {
        val input = BufferedInputStream(conn.socket.getInputStream())
        val request =
            when (val readResult = readHttpRequest(input)) {
                is HttpReadResult.Request -> readResult.data
                is HttpReadResult.Error -> {
                    writeHttpJson(
                        conn,
                        readResult.status,
                        readResult.reason,
                        JSONObject().put("error", readResult.error),
                    )
                    return
                }
                HttpReadResult.Eof -> return
            }
        val upgrade = request.headers["upgrade"]
        val path = request.path
        if (path == "/api/ws" && upgrade != null) {
            handleWebSocket(conn, input, request)
        } else {
            handleHttp(conn, request)
        }
    }

    private fun handleHttp(
        conn: ClientConnection,
        request: HttpRequestData,
    ) {
        val token = request.headers["x-hermes-gateway-ticket"].orEmpty()
        val auth = ticketValidator(token, false)
        if (auth == null) {
            revokedTicketRejects.incrementAndGet()
            writeHttpJson(conn, 401, "Unauthorized", JSONObject().put("error", "unauthorized"))
            return
        }
        conn.ticket = auth
        val path = request.path
        val method = request.method.uppercase(Locale.ROOT)
        when {
            method == "GET" && path == "/api/profiles" -> {
                val profiles =
                    JSONArray().put(
                        JSONObject()
                            .put("name", DEFAULT_PROFILE)
                            .put("display_name", "Default")
                            .put("bot_title", "Standalone Synthetic"),
                    )
                writeHttpJson(conn, 200, "OK", JSONObject().put("profiles", profiles))
            }
            method == "GET" && path == "/api/profiles/active" -> {
                writeHttpJson(
                    conn,
                    200,
                    "OK",
                    JSONObject()
                        .put("current", DEFAULT_PROFILE)
                        .put("active", DEFAULT_PROFILE),
                )
            }
            method == "GET" && path == "/api/sessions" -> {
                val rows =
                    synchronized(stateLock) {
                        JSONArray().apply {
                            sessions.values.forEach { put(it.toMetadataJson()) }
                        }
                    }
                writeHttpJson(
                    conn,
                    200,
                    "OK",
                    JSONObject()
                        .put("profile", DEFAULT_PROFILE)
                        .put("sessions", rows)
                        .put("total", rows.length()),
                )
            }
            method == "POST" && path == "/api/sessions" -> {
                val bodyJson =
                    if (request.body.isEmpty()) {
                        JSONObject()
                    } else {
                        runCatching { JSONObject(String(request.body, StandardCharsets.UTF_8)) }.getOrNull()
                            ?: JSONObject()
                    }
                val title = bodyJson.optString("title", "Standalone Session")
                if (stopRequested.get()) {
                    return
                }
                val created =
                    synchronized(stateLock) {
                        if (stopRequested.get() || conn.closed) return@synchronized null
                        createSessionLocked(title)
                    } ?: return
                writeHttpJson(
                    conn,
                    201,
                    "Created",
                    JSONObject()
                        .put("id", created.sessionId)
                        .put("session_id", created.sessionId)
                        .put("profile", DEFAULT_PROFILE)
                        .put("title", created.title),
                )
            }
            method == "GET" && path.startsWith("/api/sessions/") && path.endsWith("/messages") -> {
                val sessionId =
                    path.removePrefix("/api/sessions/").removeSuffix("/messages").trim('/')
                if (sessionId.isEmpty() || '/' in sessionId) {
                    writeHttpJson(conn, 404, "Not Found", JSONObject().put("error", "not_found"))
                    return
                }
                val profile = request.query["profile"] ?: DEFAULT_PROFILE
                val limit = (request.query["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 500)
                val offset = (request.query["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
                val order = request.query["order"] ?: "latest"
                val payload =
                    synchronized(stateLock) {
                        val session = sessions[sessionId] ?: return@synchronized null
                        val sliceSource =
                            if (order == "latest") {
                                session.messages.asReversed()
                            } else {
                                session.messages
                            }
                        val paged = sliceSource.drop(offset).take(limit)
                        val hasMore = offset + paged.size < sliceSource.size
                        val messageArray = JSONArray()
                        paged.forEach { messageArray.put(it.toJson()) }
                        JSONObject()
                            .put("profile", profile)
                            .put("session_id", sessionId)
                            .put("messages", messageArray)
                            .put(
                                "pagination",
                                JSONObject()
                                    .put("order", order)
                                    .put("limit", limit)
                                    .put("offset", offset)
                                    .put("returned", messageArray.length())
                                    .put("has_more", hasMore),
                            )
                    }
                if (payload == null) {
                    writeHttpJson(conn, 404, "Not Found", JSONObject().put("error", "session_not_found"))
                } else {
                    writeHttpJson(conn, 200, "OK", payload)
                }
            }
            method == "GET" && path.startsWith("/api/sessions/") -> {
                val sessionId = path.removePrefix("/api/sessions/").trim('/')
                val sessionJson =
                    synchronized(stateLock) {
                        sessions[sessionId]?.toMetadataJson()
                    }
                if (sessionJson == null) {
                    writeHttpJson(conn, 404, "Not Found", JSONObject().put("error", "session_not_found"))
                } else {
                    writeHttpJson(conn, 200, "OK", sessionJson)
                }
            }
            else -> writeHttpJson(conn, 404, "Not Found", JSONObject().put("error", "not_found"))
        }
    }

    private fun handleWebSocket(
        conn: ClientConnection,
        input: InputStream,
        request: HttpRequestData,
    ) {
        val upgrade = request.headers["upgrade"]
        val connectionTokens =
            request.headers["connection"]
                ?.split(',')
                ?.map { it.trim().lowercase(Locale.ROOT) }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
        val wsVersion = request.headers["sec-websocket-version"]
        val wsKey = request.headers["sec-websocket-key"].orEmpty()
        if (
            request.method != "GET" ||
            upgrade == null ||
            !upgrade.equals("websocket", ignoreCase = true) ||
            "upgrade" !in connectionTokens ||
            wsVersion != "13" ||
            !isValidWebSocketKey(wsKey)
        ) {
            writeHttpJson(conn, 400, "Bad Request", JSONObject().put("error", "invalid_ws_upgrade"))
            return
        }

        val protocols =
            request.headers["sec-websocket-protocol"]
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
        val hasGatewayProtocol = GATEWAY_PROTOCOL in protocols
        val ticketToken =
            protocols
                .firstOrNull { it.startsWith(TICKET_PROTOCOL_PREFIX) }
                ?.removePrefix(TICKET_PROTOCOL_PREFIX)
                .orEmpty()
        val auth = if (hasGatewayProtocol) ticketValidator(ticketToken, true) else null
        if (auth == null) {
            revokedTicketRejects.incrementAndGet()
            writeHttpJson(conn, 401, "Unauthorized", JSONObject().put("error", "unauthorized"))
            return
        }
        conn.ticket = auth
        if (ticketValidator(ticketToken, true) == null) {
            revokedTicketRejects.incrementAndGet()
            writeHttpJson(conn, 401, "Unauthorized", JSONObject().put("error", "unauthorized"))
            return
        }
        val accept = computeWebSocketAccept(wsKey)
        val handshake =
            buildString {
                append("HTTP/1.1 101 Switching Protocols\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Accept: ")
                append(accept)
                append("\r\n")
                append("Sec-WebSocket-Protocol: ")
                append(GATEWAY_PROTOCOL)
                append("\r\n")
                append("\r\n")
            }
        if (!conn.writeRaw(handshake.toByteArray(StandardCharsets.US_ASCII))) {
            return
        }
        try {
            conn.socket.soTimeout = WS_READ_TIMEOUT_MS
        } catch (_: IOException) {
            return
        }

        val readyFrame =
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", "event")
                .put(
                    "params",
                    JSONObject()
                        .put("type", "gateway.ready")
                        .put("payload", JSONObject().put("session_authority", true)),
                )
        if (!conn.sendWsText(readyFrame.toString())) {
            return
        }

        var fragmentedText: ByteArrayOutputStream? = null
        while (!stopRequested.get() && !conn.closed) {
            when (val readResult = readWsFrame(input)) {
                WsReadResult.Timeout -> continue
                WsReadResult.Eof -> break
                is WsReadResult.CloseError -> {
                    sendWsClose(conn, readResult.code)
                    break
                }
                is WsReadResult.Frame -> {
                    when (readResult.opcode) {
                        WS_OPCODE_CLOSE -> {
                            if (readResult.payload.size == 1) {
                                sendWsClose(conn, WS_CLOSE_PROTOCOL_ERROR)
                            } else {
                                conn.sendWsControl(WS_OPCODE_CLOSE, ByteArray(0))
                            }
                            break
                        }
                        WS_OPCODE_PING -> {
                            if (!conn.sendWsControl(WS_OPCODE_PONG, readResult.payload)) break
                        }
                        WS_OPCODE_PONG -> Unit
                        WS_OPCODE_TEXT -> {
                            if (fragmentedText != null) {
                                sendWsClose(conn, WS_CLOSE_PROTOCOL_ERROR)
                                break
                            }
                            if (readResult.fin) {
                                val text = decodeUtf8Strict(readResult.payload)
                                if (text == null) {
                                    sendWsClose(conn, WS_CLOSE_INVALID_UTF8)
                                    break
                                }
                                handleJsonRpcFrame(conn, text)
                            } else {
                                fragmentedText =
                                    ByteArrayOutputStream(readResult.payload.size).apply {
                                        write(readResult.payload)
                                    }
                            }
                        }
                        WS_OPCODE_CONTINUATION -> {
                            val buffer = fragmentedText
                            if (buffer == null) {
                                sendWsClose(conn, WS_CLOSE_PROTOCOL_ERROR)
                                break
                            }
                            if (buffer.size().toLong() + readResult.payload.size.toLong() > MAX_WS_PAYLOAD_BYTES) {
                                sendWsClose(conn, WS_CLOSE_MESSAGE_TOO_BIG)
                                break
                            }
                            buffer.write(readResult.payload)
                            if (readResult.fin) {
                                val combined = buffer.toByteArray()
                                fragmentedText = null
                                val text = decodeUtf8Strict(combined)
                                if (text == null) {
                                    sendWsClose(conn, WS_CLOSE_INVALID_UTF8)
                                    break
                                }
                                handleJsonRpcFrame(conn, text)
                            }
                        }
                        WS_OPCODE_BINARY -> {
                            sendWsClose(conn, WS_CLOSE_UNSUPPORTED_DATA)
                            break
                        }
                        else -> {
                            sendWsClose(conn, WS_CLOSE_PROTOCOL_ERROR)
                            break
                        }
                    }
                }
            }
        }
    }

    private fun handleJsonRpcFrame(
        conn: ClientConnection,
        rawText: String,
    ) {
        val frame = runCatching { JSONObject(rawText) }.getOrNull() ?: return
        if (frame.opt("jsonrpc") != "2.0") return
        val id = frame.opt("id") ?: return
        val method = frame.optString("method")
        val params = frame.optJSONObject("params") ?: JSONObject()
        when (method) {
            "ping" -> sendRpcResult(conn, id, JSONObject().put("ok", true).put("profile", DEFAULT_PROFILE))
            "config.set" -> sendRpcResult(conn, id, JSONObject().put("ok", true).put("profile", DEFAULT_PROFILE))
            "session.create" -> {
                val created =
                    synchronized(stateLock) {
                        if (stopRequested.get() || conn.closed) return@synchronized null
                        createSessionLocked("Standalone Session")
                    } ?: return
                sendRpcResult(conn, id, created.toAttachSnapshot())
            }
            "session.resume" -> {
                val sid = params.optString("session_id")
                val snapshot = synchronized(stateLock) { sessions[sid]?.toAttachSnapshot() }
                if (snapshot == null) {
                    sendRpcError(conn, id, 4004, "session_not_found")
                } else {
                    sendRpcResult(conn, id, snapshot)
                }
            }
            "session.events.since" -> {
                val sid = params.optString("session_id")
                val afterSeq = params.optLong("last_sequence", 0L)
                val reply =
                    synchronized(stateLock) {
                        val session = sessions[sid] ?: return@synchronized null
                        val events = JSONArray()
                        session.events
                            .filter { it.optLong("seq", -1L) > afterSeq }
                            .forEach { events.put(it) }
                        JSONObject()
                            .put("session_id", sid)
                            .put("profile", DEFAULT_PROFILE)
                            .put("replay_epoch", session.replayEpoch)
                            .put("latest_seq", session.lastSequence)
                            .put("truncated", false)
                            .put("snapshot_required", false)
                            .put("events", events)
                    }
                if (reply == null) {
                    sendRpcError(conn, id, 4004, "session_not_found")
                } else {
                    sendRpcResult(conn, id, reply)
                }
            }
            "prompt.receipt" -> {
                val admissionId = params.optString("admission_id")
                val includeResult = params.optBoolean("include_result", false)
                val receipt =
                    synchronized(stateLock) {
                        admissions[admissionId]?.toReceiptJson(includeResult)
                    }
                if (receipt == null) {
                    sendRpcError(conn, id, 4004, "not_found")
                } else {
                    sendRpcResult(conn, id, receipt)
                }
            }
            "prompt.submit" -> handlePromptSubmit(conn, id, params)
            else -> sendRpcError(conn, id, -32601, "method_not_found")
        }
    }

    private fun handlePromptSubmit(
        conn: ClientConnection,
        rpcId: Any,
        params: JSONObject,
    ) {
        val sid = params.optString("session_id")
        val text = params.optString("text")
        val submissionId = params.optString("submission_id").ifBlank { UUID.randomUUID().toString() }
        val prepared =
            synchronized(stateLock) {
                if (stopRequested.get() || conn.closed) {
                    return
                }
                val existing = sessions[sid] ?: return@synchronized null
                val rowId = rowIdCounter.incrementAndGet()
                existing.messages.add(
                    StoredMessage(
                        id = rowId,
                        sessionId = sid,
                        role = "user",
                        content = text,
                    ),
                )
                existing.lastActiveEpochSec = System.currentTimeMillis() / 1000.0
                val admissionId = "adm-${UUID.randomUUID().toString().replace("-", "").take(16)}"
                val createdAdmission =
                    AdmissionState(
                        admissionId = admissionId,
                        sessionId = sid,
                        replayEpoch = existing.replayEpoch,
                        submissionId = submissionId,
                        executionGeneration = EXECUTION_GENERATION,
                        status = "admitted",
                    )
                admissions[admissionId] = createdAdmission
                PreparedPrompt(
                    session = existing,
                    admission = createdAdmission,
                    userRowId = rowId,
                    receiptJson = createdAdmission.toReceiptJson(includeResult = false),
                )
            }
        if (prepared == null) {
            sendRpcError(conn, rpcId, 4004, "session_not_found")
            return
        }
        val (session, admission, userRowId, receiptJson) = prepared

        // Reply with the admission receipt BEFORE dispatching turn events so the client binds first.
        if (!sendRpcResult(conn, rpcId, receiptJson)) {
            return
        }

        val isSlow = text.contains(SLOW_TURN_MARKER)
        val activeTurn = ActiveTurn()
        synchronized(stateLock) {
            if (stopRequested.get() || conn.closed) {
                cancelledTurnCount.incrementAndGet()
                admission.status = "terminal"
                admission.outcome = "cancelled"
                return
            }
            activeTurns.add(activeTurn)
            activeTurnCount.incrementAndGet()
        }
        try {
            turnExecutor.execute {
                runTurnWorker(conn, session, admission, userRowId, text, isSlow, activeTurn)
            }
        } catch (_: RuntimeException) {
            synchronized(stateLock) {
                activeTurns.remove(activeTurn)
                activeTurnCount.decrementAndGet()
                admission.status = "terminal"
                admission.outcome = "cancelled"
            }
            if (activeTurn.cancelled.compareAndSet(false, true) || stopRequested.get()) {
                cancelledTurnCount.incrementAndGet()
            }
            activeTurn.doneLatch.countDown()
        }
    }

    private fun runTurnWorker(
        conn: ClientConnection,
        session: SessionState,
        admission: AdmissionState,
        userRowId: Long,
        userText: String,
        isSlow: Boolean,
        activeTurn: ActiveTurn,
    ) {
        activeTurn.workerThread = Thread.currentThread()
        var finishedNormally = false
        try {
            if (stopRequested.get() || conn.closed || activeTurn.cancelled.get()) {
                return
            }
            synchronized(stateLock) {
                admission.status = "started"
            }
            emitEvent(conn, session, admission, "message.start", JSONObject())
            if (isSlow) {
                if (!emitEvent(conn, session, admission, "message.delta", JSONObject().put("text", "slow-start:"))) {
                    return
                }
                for (chunkIndex in 1..SLOW_TURN_MAX_CHUNKS) {
                    if (stopRequested.get() || conn.closed || activeTurn.cancelled.get()) {
                        return
                    }
                    try {
                        Thread.sleep(SLOW_TURN_CHUNK_INTERVAL_MS)
                    } catch (_: InterruptedException) {
                        return
                    }
                    if (stopRequested.get() || conn.closed || activeTurn.cancelled.get()) {
                        return
                    }
                    val emitted =
                        emitEvent(
                            conn,
                            session,
                            admission,
                            "message.delta",
                            JSONObject().put("text", "slow-chunk-$chunkIndex:"),
                        )
                    if (!emitted) {
                        return
                    }
                }
            }

            if (stopRequested.get() || conn.closed || activeTurn.cancelled.get()) {
                return
            }
            val replyText =
                if (isSlow) {
                    "slow-turn-finished:$userText"
                } else {
                    "synthetic-reply:$userText"
                }
            if (!isSlow) {
                if (!emitEvent(conn, session, admission, "message.delta", JSONObject().put("text", replyText))) {
                    return
                }
            }
            val assistantRowId: Long
            synchronized(stateLock) {
                if (stopRequested.get() || conn.closed || activeTurn.cancelled.get()) {
                    return
                }
                assistantRowId = rowIdCounter.incrementAndGet()
                session.messages.add(
                    StoredMessage(
                        id = assistantRowId,
                        sessionId = session.sessionId,
                        role = "assistant",
                        content = replyText,
                    ),
                )
                session.lastActiveEpochSec = System.currentTimeMillis() / 1000.0
                admission.status = "terminal"
                admission.outcome = "completed"
                admission.finalText = replyText
                admission.userRowId = userRowId
                admission.assistantRowId = assistantRowId
            }
            val completePayload =
                JSONObject()
                    .put("status", "completed")
                    .put("outcome", "completed")
                    .put("text", replyText)
                    .put(
                        "persisted_turn",
                        JSONObject()
                            .put("user_row_id", userRowId)
                            .put("final_assistant_row_id", assistantRowId)
                            .put("row_ids", JSONArray().put(userRowId).put(assistantRowId)),
                    )
            if (emitEvent(conn, session, admission, "message.complete", completePayload)) {
                completedTurnCount.incrementAndGet()
                finishedNormally = true
            }
        } finally {
            synchronized(stateLock) {
                activeTurns.remove(activeTurn)
                activeTurnCount.decrementAndGet()
                if (!finishedNormally) {
                    admission.status = "terminal"
                    admission.outcome = "cancelled"
                }
            }
            if (!finishedNormally && (isSlow || activeTurn.cancelled.get() || stopRequested.get())) {
                cancelledTurnCount.incrementAndGet()
            }
            activeTurn.doneLatch.countDown()
        }
    }

    private fun emitEvent(
        conn: ClientConnection,
        session: SessionState,
        admission: AdmissionState,
        type: String,
        payload: JSONObject,
    ): Boolean {
        if (stopRequested.get() || conn.closed) return false
        val params =
            synchronized(stateLock) {
                if (stopRequested.get() || conn.closed) return false
                session.lastSequence += 1L
                val eventParams =
                    JSONObject()
                        .put("type", type)
                        .put("session_id", session.sessionId)
                        .put("profile", DEFAULT_PROFILE)
                        .put("replay_epoch", session.replayEpoch)
                        .put("seq", session.lastSequence)
                        .put("admission_id", admission.admissionId)
                        .put("execution_generation", admission.executionGeneration)
                        .put("payload", payload)
                session.events.add(eventParams)
                eventParams
            }
        val frame =
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", "event")
                .put("params", params)
        return conn.sendWsText(frame.toString())
    }

    private fun createSessionLocked(title: String): SessionState {
        val sid = "sess-${UUID.randomUUID().toString().replace("-", "").take(20)}"
        val session =
            SessionState(
                sessionId = sid,
                replayEpoch = "epoch-${UUID.randomUUID().toString().replace("-", "").take(12)}",
                title = title,
                lastActiveEpochSec = System.currentTimeMillis() / 1000.0,
            )
        sessions[sid] = session
        return session
    }

    private fun sendRpcResult(
        conn: ClientConnection,
        id: Any,
        result: JSONObject,
    ): Boolean {
        val frame =
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", id)
                .put("result", result)
        return conn.sendWsText(frame.toString())
    }

    private fun sendRpcError(
        conn: ClientConnection,
        id: Any,
        code: Int,
        message: String,
    ): Boolean {
        val frame =
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", id)
                .put("error", JSONObject().put("code", code).put("message", message))
        return conn.sendWsText(frame.toString())
    }

    private fun writeHttpJson(
        conn: ClientConnection,
        code: Int,
        reason: String,
        body: JSONObject,
    ) {
        val bytes = body.toString().toByteArray(StandardCharsets.UTF_8)
        val header =
            buildString {
                append("HTTP/1.1 ")
                append(code)
                append(' ')
                append(reason)
                append("\r\n")
                append("Content-Type: application/json; charset=utf-8\r\n")
                append("Content-Length: ")
                append(bytes.size)
                append("\r\n")
                append("Connection: close\r\n")
                append("\r\n")
            }.toByteArray(StandardCharsets.US_ASCII)
        val out = ByteArray(header.size + bytes.size)
        System.arraycopy(header, 0, out, 0, header.size)
        System.arraycopy(bytes, 0, out, header.size, bytes.size)
        conn.writeRaw(out)
    }

    private fun readHttpRequest(input: InputStream): HttpReadResult {
        val requestLine =
            try {
                readAsciiLine(input, MAX_HEADER_LINE_BYTES)
            } catch (_: HeaderTooLargeException) {
                return HttpReadResult.Error(400, "Bad Request", "header_line_too_large")
            } catch (_: IOException) {
                return HttpReadResult.Eof
            } ?: return HttpReadResult.Eof
        if (requestLine.isEmpty()) {
            return HttpReadResult.Error(400, "Bad Request", "invalid_request_line")
        }
        val parts = requestLine.split(' ')
        if (parts.size != 3 || parts[0].isEmpty() || parts[1].isEmpty()) {
            return HttpReadResult.Error(400, "Bad Request", "invalid_request_line")
        }
        val version = parts[2]
        if (version != "HTTP/1.1" && version != "HTTP/1.0") {
            return HttpReadResult.Error(400, "Bad Request", "invalid_http_version")
        }
        val method = parts[0]
        val rawTarget = parts[1]
        val qIdx = rawTarget.indexOf('?')
        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val query =
            if (qIdx >= 0) {
                try {
                    parseQuery(rawTarget.substring(qIdx + 1))
                } catch (_: IllegalArgumentException) {
                    return HttpReadResult.Error(400, "Bad Request", "invalid_query")
                }
            } else {
                emptyMap()
            }
        val headers = linkedMapOf<String, String>()
        var headerCount = 0
        while (true) {
            val line =
                try {
                    readAsciiLine(input, MAX_HEADER_LINE_BYTES)
                } catch (_: HeaderTooLargeException) {
                    return HttpReadResult.Error(400, "Bad Request", "header_line_too_large")
                } catch (_: IOException) {
                    return HttpReadResult.Eof
                } ?: return HttpReadResult.Eof
            if (line.isEmpty()) break
            headerCount += 1
            if (headerCount > MAX_HEADER_COUNT) {
                return HttpReadResult.Error(400, "Bad Request", "too_many_headers")
            }
            val colon = line.indexOf(':')
            if (colon <= 0) {
                return HttpReadResult.Error(400, "Bad Request", "invalid_header")
            }
            val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
            if (key.isEmpty() || key.any { it <= ' ' }) {
                return HttpReadResult.Error(400, "Bad Request", "invalid_header")
            }
            val value = line.substring(colon + 1).trim()
            val existing = headers[key]
            when {
                existing != null && key in JOINABLE_HEADERS -> headers[key] = "$existing, $value"
                existing != null && key in SINGLE_VALUE_HEADERS ->
                    return HttpReadResult.Error(400, "Bad Request", "duplicate_header")
                else -> headers[key] = value
            }
        }
        if (headers.containsKey("transfer-encoding")) {
            return HttpReadResult.Error(501, "Not Implemented", "unsupported_transfer_encoding")
        }
        val rawContentLength = headers["content-length"]
        val contentLength =
            if (rawContentLength == null) {
                0
            } else {
                if (rawContentLength.isEmpty() || !rawContentLength.all { it in '0'..'9' }) {
                    return HttpReadResult.Error(400, "Bad Request", "invalid_content_length")
                }
                val parsed =
                    rawContentLength.toLongOrNull()
                        ?: return HttpReadResult.Error(400, "Bad Request", "invalid_content_length")
                if (parsed > MAX_HTTP_BODY_BYTES) {
                    return HttpReadResult.Error(413, "Payload Too Large", "payload_too_large")
                }
                parsed.toInt()
            }
        val body =
            if (contentLength > 0) {
                readExactBytes(input, contentLength) ?: return HttpReadResult.Eof
            } else {
                ByteArray(0)
            }
        return HttpReadResult.Request(HttpRequestData(method, path, query, headers, body))
    }

    private fun readAsciiLine(
        input: InputStream,
        maxBytes: Int,
    ): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val ch = input.read()
            if (ch == -1) {
                return if (buffer.size() == 0) null else buffer.toString(StandardCharsets.US_ASCII.name())
            }
            if (ch == '\n'.code) {
                val bytes = buffer.toByteArray()
                val hasCr = bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()
                val end = if (hasCr) bytes.size - 1 else bytes.size
                return String(bytes, 0, end, StandardCharsets.US_ASCII)
            }
            if (buffer.size() >= maxBytes) throw HeaderTooLargeException()
            buffer.write(ch)
        }
    }

    private fun readExactBytes(
        input: InputStream,
        count: Int,
    ): ByteArray? {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read =
                try {
                    input.read(out, offset, count - offset)
                } catch (_: IOException) {
                    return null
                }
            if (read <= 0) return null
            offset += read
        }
        return out
    }

    private fun readWsFrame(input: InputStream): WsReadResult {
        val b0 =
            try {
                input.read()
            } catch (_: SocketTimeoutException) {
                return WsReadResult.Timeout
            } catch (_: IOException) {
                return WsReadResult.Eof
            }
        if (b0 == -1) return WsReadResult.Eof
        val b1 =
            try {
                input.read()
            } catch (_: IOException) {
                return WsReadResult.Eof
            }
        if (b1 == -1) return WsReadResult.Eof
        val fin = (b0 and 0x80) != 0
        val rsv = b0 and 0x70
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        if (rsv != 0 || !masked) {
            return WsReadResult.CloseError(WS_CLOSE_PROTOCOL_ERROR)
        }
        val initialLength = (b1 and 0x7F).toLong()
        if (opcode >= 0x8) {
            if (!fin || initialLength > 125L) {
                return WsReadResult.CloseError(WS_CLOSE_PROTOCOL_ERROR)
            }
            if (opcode != WS_OPCODE_CLOSE && opcode != WS_OPCODE_PING && opcode != WS_OPCODE_PONG) {
                return WsReadResult.CloseError(WS_CLOSE_PROTOCOL_ERROR)
            }
        }
        var payloadLength = initialLength
        if (payloadLength == 126L) {
            val ext = readExactBytes(input, 2) ?: return WsReadResult.Eof
            payloadLength = (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
            if (payloadLength < 126L) {
                return WsReadResult.CloseError(WS_CLOSE_PROTOCOL_ERROR)
            }
        } else if (payloadLength == 127L) {
            val ext = readExactBytes(input, 8) ?: return WsReadResult.Eof
            if ((ext[0].toInt() and 0x80) != 0) {
                return WsReadResult.CloseError(WS_CLOSE_PROTOCOL_ERROR)
            }
            payloadLength = 0L
            for (i in 0 until 8) {
                payloadLength = (payloadLength shl 8) or (ext[i].toLong() and 0xFFL)
            }
            if (payloadLength < 65536L) {
                return WsReadResult.CloseError(WS_CLOSE_PROTOCOL_ERROR)
            }
        }
        if (payloadLength < 0L || payloadLength > MAX_WS_PAYLOAD_BYTES) {
            return WsReadResult.CloseError(WS_CLOSE_MESSAGE_TOO_BIG)
        }
        val mask = readExactBytes(input, 4) ?: return WsReadResult.Eof
        val payload = readExactBytes(input, payloadLength.toInt()) ?: return WsReadResult.Eof
        for (i in payload.indices) {
            payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
        }
        return WsReadResult.Frame(fin = fin, opcode = opcode, payload = payload)
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String? =
        try {
            StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }

    private fun sendWsClose(
        conn: ClientConnection,
        code: Int,
    ) {
        val payload = byteArrayOf(((code ushr 8) and 0xFF).toByte(), (code and 0xFF).toByte())
        conn.sendWsControl(WS_OPCODE_CLOSE, payload)
    }

    private fun isValidWebSocketKey(wsKey: String): Boolean {
        if (wsKey.isEmpty() || wsKey.length > 64) return false
        val decoded =
            try {
                Base64.getDecoder().decode(wsKey)
            } catch (_: IllegalArgumentException) {
                return false
            }
        return decoded.size == 16 && Base64.getEncoder().encodeToString(decoded) == wsKey
    }

    private fun computeWebSocketAccept(key: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
        val input = (key + WS_MAGIC_GUID).toByteArray(StandardCharsets.US_ASCII)
        return Base64.getEncoder().encodeToString(digest.digest(input))
    }

    private fun parseQuery(rawQuery: String): Map<String, String> {
        if (rawQuery.isEmpty()) return emptyMap()
        val result = linkedMapOf<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key =
                if (eq >= 0) {
                    URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8.name())
                } else {
                    URLDecoder.decode(pair, StandardCharsets.UTF_8.name())
                }
            val value =
                if (eq >= 0) {
                    URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8.name())
                } else {
                    ""
                }
            result[key] = value
        }
        return result
    }

    private class HeaderTooLargeException : IOException()

    private sealed class HttpReadResult {
        data class Request(
            val data: HttpRequestData,
        ) : HttpReadResult()

        data class Error(
            val status: Int,
            val reason: String,
            val error: String,
        ) : HttpReadResult()

        object Eof : HttpReadResult()
    }

    private sealed class WsReadResult {
        data class Frame(
            val fin: Boolean,
            val opcode: Int,
            val payload: ByteArray,
        ) : WsReadResult()

        data class CloseError(
            val code: Int,
        ) : WsReadResult()

        object Timeout : WsReadResult()

        object Eof : WsReadResult()
    }

    private data class PreparedPrompt(
        val session: SessionState,
        val admission: AdmissionState,
        val userRowId: Long,
        val receiptJson: JSONObject,
    )

    private data class HttpRequestData(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private data class StoredMessage(
        val id: Long,
        val sessionId: String,
        val role: String,
        val content: String,
    ) {
        fun toJson(): JSONObject =
            JSONObject()
                .put("id", id)
                .put("session_id", sessionId)
                .put("role", role)
                .put("content", content)
    }

    private class SessionState(
        val sessionId: String,
        val replayEpoch: String,
        val title: String,
        var lastActiveEpochSec: Double,
        var lastSequence: Long = 0L,
    ) {
        val messages = mutableListOf<StoredMessage>()
        val events = mutableListOf<JSONObject>()

        fun toMetadataJson(): JSONObject =
            JSONObject()
                .put("id", sessionId)
                .put("profile", DEFAULT_PROFILE)
                .put("title", title)
                .put("message_count", messages.size)
                .put("last_active", lastActiveEpochSec)
                .put("pinned", false)
                .put("archived", false)
                .put("source", "cli")

        fun toAttachSnapshot(): JSONObject =
            JSONObject()
                .put("session_id", sessionId)
                .put("stored_session_id", sessionId)
                .put("profile", DEFAULT_PROFILE)
                .put("replay_epoch", replayEpoch)
                .put("last_sequence", lastSequence)
                .put("pending", JSONArray())
                .put("prompts", JSONArray())
    }

    private class AdmissionState(
        val admissionId: String,
        val sessionId: String,
        val replayEpoch: String,
        val submissionId: String,
        val executionGeneration: Long,
        var status: String,
        var outcome: String? = null,
        var finalText: String? = null,
        var userRowId: Long? = null,
        var assistantRowId: Long? = null,
    ) {
        fun toReceiptJson(includeResult: Boolean): JSONObject {
            val ref =
                JSONObject()
                    .put("session_id", sessionId)
                    .put("profile", DEFAULT_PROFILE)
                    .put("admission_id", admissionId)
                    .put("execution_generation", executionGeneration)
                    .put("replay_epoch", replayEpoch)
                    .put("status", status)
                    .put("input_id", submissionId)
                    .put("submission_id", submissionId)
            outcome?.let { ref.put("outcome", it) }
            val receipt =
                JSONObject()
                    .put("status", status)
                    .put("profile", DEFAULT_PROFILE)
                    .put("admission_id", admissionId)
                    .put("execution_generation", executionGeneration)
                    .put("replay_epoch", replayEpoch)
                    .put("input_id", submissionId)
                    .put("submission_id", submissionId)
                    .put("ref", ref)
            outcome?.let { receipt.put("outcome", it) }
            if (includeResult && finalText != null) {
                val result = JSONObject().put("final_response", finalText)
                val uId = userRowId
                val aId = assistantRowId
                if (uId != null && aId != null) {
                    result.put(
                        "persisted_turn",
                        JSONObject()
                            .put("user_row_id", uId)
                            .put("final_assistant_row_id", aId)
                            .put("row_ids", JSONArray().put(uId).put(aId)),
                    )
                }
                receipt.put("result", result)
            }
            return receipt
        }
    }

    private class ActiveTurn {
        val cancelled = AtomicBoolean(false)
        val doneLatch = CountDownLatch(1)

        @Volatile var workerThread: Thread? = null
    }

    private inner class ClientConnection(
        val socket: Socket,
    ) {
        private val writeLock = Any()

        @Volatile var closed: Boolean = false

        @Volatile var ticket: AuthenticatedTicket? = null

        private val output: OutputStream = socket.getOutputStream()

        fun writeRaw(bytes: ByteArray): Boolean =
            synchronized(writeLock) {
                if (stopRequested.get() || closed || socket.isClosed) return@synchronized false
                try {
                    output.write(bytes)
                    output.flush()
                    true
                } catch (_: IOException) {
                    false
                } catch (_: EOFException) {
                    false
                }
            }

        fun sendWsText(text: String): Boolean = sendWsFrame(WS_OPCODE_TEXT, text.toByteArray(StandardCharsets.UTF_8))

        fun sendWsControl(
            opcode: Int,
            payload: ByteArray,
        ): Boolean = sendWsFrame(opcode, payload)

        private fun sendWsFrame(
            opcode: Int,
            payload: ByteArray,
        ): Boolean {
            val length = payload.size
            val header =
                when {
                    length <= 125 -> byteArrayOf((0x80 or opcode).toByte(), length.toByte())
                    length <= 65535 ->
                        byteArrayOf(
                            (0x80 or opcode).toByte(),
                            126.toByte(),
                            ((length ushr 8) and 0xFF).toByte(),
                            (length and 0xFF).toByte(),
                        )
                    else ->
                        byteArrayOf(
                            (0x80 or opcode).toByte(),
                            127.toByte(),
                            ((length.toLong() ushr 56) and 0xFF).toByte(),
                            ((length.toLong() ushr 48) and 0xFF).toByte(),
                            ((length.toLong() ushr 40) and 0xFF).toByte(),
                            ((length.toLong() ushr 32) and 0xFF).toByte(),
                            ((length.toLong() ushr 24) and 0xFF).toByte(),
                            ((length.toLong() ushr 16) and 0xFF).toByte(),
                            ((length.toLong() ushr 8) and 0xFF).toByte(),
                            (length.toLong() and 0xFF).toByte(),
                        )
                }
            val frame = ByteArray(header.size + payload.size)
            System.arraycopy(header, 0, frame, 0, header.size)
            System.arraycopy(payload, 0, frame, header.size, payload.size)
            return writeRaw(frame)
        }

        fun forceClose() {
            closed = true
            runCatching { socket.close() }
        }

        fun forceCloseAndDrain() {
            closed = true
            runCatching { socket.shutdownOutput() }
            runCatching { socket.close() }
            // Barrier guarantees any in-flight write has exited before returning.
            synchronized(writeLock) { Unit }
        }
    }

    private companion object {
        const val DEFAULT_PROFILE = "default"
        const val GATEWAY_PROTOCOL = "hermes-gateway-v1"
        const val TICKET_PROTOCOL_PREFIX = "hermes-gateway-ticket."
        const val WS_MAGIC_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        const val WS_OPCODE_CONTINUATION = 0x0
        const val WS_OPCODE_TEXT = 0x1
        const val WS_OPCODE_BINARY = 0x2
        const val WS_OPCODE_CLOSE = 0x8
        const val WS_OPCODE_PING = 0x9
        const val WS_OPCODE_PONG = 0xA
        const val WS_CLOSE_PROTOCOL_ERROR = 1002
        const val WS_CLOSE_UNSUPPORTED_DATA = 1003
        const val WS_CLOSE_INVALID_UTF8 = 1007
        const val WS_CLOSE_MESSAGE_TOO_BIG = 1009
        const val EXECUTION_GENERATION = 1L
        const val SLOW_TURN_MARKER = "SLOW_TURN"
        const val SLOW_TURN_CHUNK_INTERVAL_MS = 200L
        const val SLOW_TURN_MAX_CHUNKS = 300
        const val STOP_AWAIT_TIMEOUT_MS = 2_500L
        const val HTTP_READ_TIMEOUT_MS = 10_000
        const val WS_READ_TIMEOUT_MS = 15_000
        const val MAX_CONCURRENT_CONNECTIONS = 32
        const val MAX_CONCURRENT_TURNS = 16
        const val MAX_HEADER_LINE_BYTES = 4096
        const val MAX_HEADER_COUNT = 64
        const val MAX_HTTP_BODY_BYTES = 64 * 1024
        const val MAX_WS_PAYLOAD_BYTES = 1024 * 1024
        val JOINABLE_HEADERS = setOf("connection", "sec-websocket-protocol")
        val SINGLE_VALUE_HEADERS =
            setOf(
                "content-length",
                "sec-websocket-key",
                "sec-websocket-version",
                "transfer-encoding",
                "upgrade",
                "x-hermes-gateway-ticket",
            )
    }
}
