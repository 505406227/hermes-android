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
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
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
    private val stopRequested = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private val cancelledTurnCount = AtomicInteger(0)
    private val completedTurnCount = AtomicInteger(0)
    private val revokedTicketRejects = AtomicInteger(0)
    private val activeTurnCount = AtomicInteger(0)
    private val rowIdCounter = AtomicLong(0L)
    private val activeConnections = linkedSetOf<ClientConnection>()
    private val activeTurns = linkedSetOf<ActiveTurn>()
    private val sessions = linkedMapOf<String, SessionState>()
    private val admissions = linkedMapOf<String, AdmissionState>()
    private val connectionExecutor =
        Executors.newCachedThreadPool { task ->
            Thread(task, "standalone-gw-conn").apply { isDaemon = true }
        }
    private val turnExecutor =
        Executors.newCachedThreadPool { task ->
            Thread(task, "standalone-gw-turn").apply { isDaemon = true }
        }

    @Volatile private var serverSocket: ServerSocket? = null

    @Volatile private var acceptThread: Thread? = null

    val port: Int
        get() = serverSocket?.localPort ?: 0

    fun isRunning(): Boolean = running.get() && !stopRequested.get()

    fun start(): Int {
        synchronized(stateLock) {
            if (running.get() && !stopRequested.get()) {
                return port
            }
            val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            server.reuseAddress = true
            serverSocket = server
            stopRequested.set(false)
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
            socket.tcpNoDelay = true
            val conn = ClientConnection(socket)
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
        val request = readHttpRequest(input) ?: return
        val upgrade = request.headers["upgrade"]
        val path = request.path
        if (upgrade != null && upgrade.equals("websocket", ignoreCase = true) && path == "/api/ws") {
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
                val created = synchronized(stateLock) { createSessionLocked(title) }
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
        val wsKey = request.headers["sec-websocket-key"].orEmpty()
        val auth = if (hasGatewayProtocol) ticketValidator(ticketToken, true) else null
        if (auth == null || wsKey.isEmpty()) {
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

        while (!stopRequested.get() && !conn.closed) {
            val frame = readWsFrame(input) ?: break
            when (frame.opcode) {
                WS_OPCODE_CLOSE -> {
                    conn.sendWsControl(WS_OPCODE_CLOSE, ByteArray(0))
                    break
                }
                WS_OPCODE_PING -> {
                    if (!conn.sendWsControl(WS_OPCODE_PONG, frame.payload)) break
                }
                WS_OPCODE_TEXT -> {
                    val text = String(frame.payload, StandardCharsets.UTF_8)
                    handleJsonRpcFrame(conn, text)
                }
                else -> Unit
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
                val created = synchronized(stateLock) { createSessionLocked("Standalone Session") }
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
        val userRowId: Long
        val admission: AdmissionState
        val session: SessionState
        synchronized(stateLock) {
            if (stopRequested.get() || conn.closed) {
                return
            }
            session =
                sessions[sid] ?: run {
                    sendRpcError(conn, rpcId, 4004, "session_not_found")
                    return
                }
            userRowId = rowIdCounter.incrementAndGet()
            session.messages.add(
                StoredMessage(
                    id = userRowId,
                    sessionId = sid,
                    role = "user",
                    content = text,
                ),
            )
            session.lastActiveEpochSec = System.currentTimeMillis() / 1000.0
            val admissionId = "adm-${UUID.randomUUID().toString().replace("-", "").take(16)}"
            admission =
                AdmissionState(
                    admissionId = admissionId,
                    sessionId = sid,
                    replayEpoch = session.replayEpoch,
                    submissionId = submissionId,
                    executionGeneration = EXECUTION_GENERATION,
                    status = "admitted",
                )
            admissions[admissionId] = admission
        }

        // Reply with the admission receipt BEFORE dispatching turn events so the client binds first.
        if (!sendRpcResult(conn, rpcId, admission.toReceiptJson(includeResult = false))) {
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

    private fun readHttpRequest(input: InputStream): HttpRequestData? {
        val requestLine = readAsciiLine(input, MAX_HEADER_LINE_BYTES) ?: return null
        if (requestLine.isEmpty()) return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) return null
        val method = parts[0]
        val rawTarget = parts[1]
        val qIdx = rawTarget.indexOf('?')
        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val query = if (qIdx >= 0) parseQuery(rawTarget.substring(qIdx + 1)) else emptyMap()
        val headers = linkedMapOf<String, String>()
        var headerCount = 0
        while (true) {
            val line = readAsciiLine(input, MAX_HEADER_LINE_BYTES) ?: return null
            if (line.isEmpty()) break
            headerCount += 1
            if (headerCount > MAX_HEADER_COUNT) return null
            val colon = line.indexOf(':')
            if (colon <= 0) return null
            val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
            val value = line.substring(colon + 1).trim()
            headers[key] = value
        }
        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        if (contentLength < 0 || contentLength > MAX_HTTP_BODY_BYTES) return null
        val body =
            if (contentLength > 0) {
                readExactBytes(input, contentLength) ?: return null
            } else {
                ByteArray(0)
            }
        return HttpRequestData(method, path, query, headers, body)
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
            if (buffer.size() >= maxBytes) return null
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

    private fun readWsFrame(input: InputStream): WsFrame? {
        val header =
            try {
                readExactBytes(input, 2)
            } catch (_: IOException) {
                return null
            } ?: return null
        val b0 = header[0].toInt() and 0xFF
        val b1 = header[1].toInt() and 0xFF
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        if (!masked) return null
        var payloadLength = (b1 and 0x7F).toLong()
        if (payloadLength == 126L) {
            val ext = readExactBytes(input, 2) ?: return null
            payloadLength = (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
        } else if (payloadLength == 127L) {
            val ext = readExactBytes(input, 8) ?: return null
            payloadLength = 0L
            for (i in 0 until 8) {
                payloadLength = (payloadLength shl 8) or (ext[i].toLong() and 0xFFL)
            }
        }
        if (payloadLength < 0L || payloadLength > MAX_WS_PAYLOAD_BYTES) return null
        val mask = readExactBytes(input, 4) ?: return null
        val payload = readExactBytes(input, payloadLength.toInt()) ?: return null
        for (i in payload.indices) {
            payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
        }
        return WsFrame(opcode, payload)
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

    private data class HttpRequestData(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private data class WsFrame(
        val opcode: Int,
        val payload: ByteArray,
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
                receipt.put("result", JSONObject().put("text", finalText))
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
        const val WS_OPCODE_TEXT = 0x1
        const val WS_OPCODE_CLOSE = 0x8
        const val WS_OPCODE_PING = 0x9
        const val WS_OPCODE_PONG = 0xA
        const val EXECUTION_GENERATION = 1L
        const val SLOW_TURN_MARKER = "SLOW_TURN"
        const val SLOW_TURN_CHUNK_INTERVAL_MS = 200L
        const val SLOW_TURN_MAX_CHUNKS = 300
        const val STOP_AWAIT_TIMEOUT_MS = 2_500L
        const val MAX_HEADER_LINE_BYTES = 4096
        const val MAX_HEADER_COUNT = 64
        const val MAX_HTTP_BODY_BYTES = 64 * 1024
        const val MAX_WS_PAYLOAD_BYTES = 1024 * 1024
    }
}
