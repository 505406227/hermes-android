package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class TerminalClientTest {
    private class InMemoryTerminalStore : TerminalSessionStore {
        var saved: List<TerminalPersistedSession> = emptyList()

        override fun load(): List<TerminalPersistedSession> = saved

        override fun save(sessions: List<TerminalPersistedSession>) {
            saved = sessions
        }
    }

    @Test
    fun ansiBufferRendersColorsTruecolorSplitEscapesAndOsc7Cwd() {
        val buf = AnsiTerminalBuffer(maxScrollbackLines = 50)
        // Split truecolor escape sequence across two chunks
        buf.append("\u001b[1;38;2;255;128;")
        buf.append("0mOrangeBold\u001b[0m plain\r\n")
        // 256-color + OSC 7 CWD + OSC 2 title
        buf.append("\u001b]7;file://devhost/home/alice/my%20repo\u0007")
        buf.append("\u001b]2;zsh: my repo\u0007")
        buf.append("\u001b[38;5;46mGreen256\u001b[0m")

        assertEquals("/home/alice/my repo", buf.latestCwd)
        assertEquals("zsh: my repo", buf.latestTitle)

        val lines = buf.snapshotLines()
        assertEquals(2, lines.size)
        assertEquals("OrangeBold plain", lines[0].plainText)
        assertEquals(0xFFFF8000L, lines[0].spans[0].style.fgArgb)
        assertTrue(lines[0].spans[0].style.bold)
        assertEquals(" plain", lines[0].spans[1].text)
        assertFalse(lines[0].spans[1].style.bold)

        assertEquals("Green256", lines[1].plainText)
        assertEquals(ansi256ToArgb(46), lines[1].spans[0].style.fgArgb)

        // Selection range extraction
        assertEquals("OrangeBold plain\nGreen256", buf.plainTextRange(0, 1))
    }

    @Test
    fun keyEncodingResizeAndRpcPayloadsMatchUpstreamContracts() {
        assertEquals("\u0003", encodeTerminalKey("c", ctrlActive = true))
        assertEquals("\u0004", encodeTerminalKey("D", ctrlActive = true))
        assertEquals("\u001b[RESIZE:120;40]", encodeTerminalResizeEscape(120, 40))

        val resizeRpc = buildTerminalResizeRpc("sess-1", 100)
        assertEquals("terminal.resize", resizeRpc.getString("method"))
        assertEquals(100, resizeRpc.getJSONObject("params").getInt("cols"))

        val execRpc = buildShellExecRpc("git status", profile = "dev", sessionId = "sess-1")
        assertEquals("shell.exec", execRpc.getString("method"))
        assertEquals("git status", execRpc.getJSONObject("params").getString("command"))
        assertEquals("dev", execRpc.getJSONObject("params").getString("profile"))

        val execOut = parseShellExecResult(JSONObject("""{"stdout":"ok","stderr":"","code":0}"""))
        assertEquals("ok", execOut.stdout)
        assertEquals(0, execOut.code)

        val draft =
            formatTerminalSelectionForAgent(
                selectedText = "Error: ECONNREFUSED",
                cwd = "/srv/app",
                serverLabel = "prod-dev",
                mode = TerminalChannelMode.HOST_TERMINAL,
                lastCommand = "npm test",
            )
        assertTrue(draft.contains("/srv/app"))
        assertTrue(draft.contains("npm test"))
        assertTrue(draft.contains("Error: ECONNREFUSED"))
    }

    @Test
    fun hostTerminalWebsocketConnectsParsesMetadataResizesAndPersistsSession() =
        runBlocking {
            val loopback = InetAddress.getLoopbackAddress()
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            val http =
                OkHttpClient
                    .Builder()
                    .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                    .proxy(Proxy.NO_PROXY)
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
                        },
                    ).build()
            val store = InMemoryTerminalStore()
            val clientScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("localhost")
                        .build()

                val receivedResize = CompletableDeferred<String>()
                val receivedInput = CompletableDeferred<String>()
                val serverSocket = AtomicReference<WebSocket?>()
                val serverClosed = CompletableDeferred<Unit>()

                // 1. Host terminal capability probe
                server.enqueue(MockResponse().setBody("""{"host_terminal":true}"""))
                // 2. Host terminal socket-ticket mint response
                server.enqueue(MockResponse().setBody("""{"ticket":"tok_term_123","ttl_seconds":30}"""))
                // 3. WebSocket upgrade for /api/host-terminal
                server.enqueue(
                    MockResponse().withWebSocketUpgrade(
                        object : WebSocketListener() {
                            override fun onOpen(
                                webSocket: WebSocket,
                                response: Response,
                            ) {
                                serverSocket.set(webSocket)
                                webSocket.send(
                                    HOST_TERMINAL_META_PREFIX +
                                        """{"shell":"zsh","terminalId":"AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-12345","cwd":"/workspace/demo","reconnected":false,"retentionSeconds":900,"truncated":false}""",
                                )
                                webSocket.send("\u001b[32mhello\u001b[0m\r\n")
                            }

                            override fun onMessage(
                                webSocket: WebSocket,
                                text: String,
                            ) {
                                if (text.startsWith("\u001b[RESIZE:")) {
                                    receivedResize.complete(text)
                                } else {
                                    receivedInput.complete(text)
                                }
                            }

                            override fun onClosing(
                                webSocket: WebSocket,
                                code: Int,
                                reason: String,
                            ) {
                                webSocket.close(code, reason)
                            }

                            override fun onClosed(
                                webSocket: WebSocket,
                                code: Int,
                                reason: String,
                            ) {
                                serverClosed.complete(Unit)
                            }

                            override fun onFailure(
                                webSocket: WebSocket,
                                t: Throwable,
                                response: Response?,
                            ) {
                                serverClosed.complete(Unit)
                            }
                        },
                    ),
                )

                val client =
                    TerminalClient(
                        origin = origin,
                        httpClient = http,
                        serverLabel = "test-box",
                        useWsTicket = true,
                        store = store,
                        scope = clientScope,
                    )
                try {
                    val tabId = client.openTab(mode = TerminalChannelMode.HOST_TERMINAL, profile = "default", cols = 90, rows = 30)
                    val resizeFrame = withTimeout(5000L) { receivedResize.await() }
                    assertEquals("\u001b[RESIZE:90;30]", resizeFrame)

                    // Wait until metadata + greeting arrive
                    withTimeout(5000L) {
                        while (client.tabs.value
                                .firstOrNull()
                                ?.cwd != "/workspace/demo" ||
                            client.tabs.value
                                .firstOrNull()
                                ?.lines
                                ?.any { it.plainText.contains("hello") } != true
                        ) {
                            delay(20)
                        }
                    }

                    val snap = client.tabs.value.single()
                    assertEquals(TerminalConnectionState.CONNECTED, snap.connectionState)
                    assertEquals("zsh", snap.shell)
                    assertEquals("/workspace/demo", snap.cwd)
                    assertEquals("AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-12345", snap.terminalId)

                    // Verify session persisted with terminalId for reattach
                    assertEquals(1, store.saved.size)
                    assertEquals(snap.terminalId, store.saved.single().terminalId)

                    // Verify input sends and records command history
                    assertTrue(client.sendInput(tabId, "ls -la\r", recordCommand = true))
                    assertEquals("ls -la\r", withTimeout(5000L) { receivedInput.await() })
                    assertEquals(
                        listOf("ls -la"),
                        client.tabs.value
                            .single()
                            .commandHistory,
                    )

                    // Verify capability probe + host-terminal ticket request + upgrade protocol header
                    val statusReq = server.takeRequest()
                    assertEquals("GET", statusReq.method)
                    assertEquals("/api/status", statusReq.path)
                    val ticketReq = server.takeRequest()
                    assertEquals("POST", ticketReq.method)
                    assertEquals("/api/webapp/socket-ticket?socket=host-terminal", ticketReq.path)
                    val wsReq = server.takeRequest()
                    assertTrue(wsReq.path!!.startsWith("/api/host-terminal?"))
                    assertTrue(wsReq.getHeader(WS_PROTOCOL_HEADER)!!.contains("hermes-gateway-ticket.tok_term_123"))

                    // Verify persisted session restores cleanly in a new client instance
                    val coldClient = TerminalClient(origin = origin, httpClient = http, store = store, scope = clientScope)
                    val restored = coldClient.restorePersistedSessions()
                    assertEquals(1, restored.size)
                    assertEquals("/workspace/demo", restored.single().cwd)
                    val reattachUrl = coldClient.buildSocketUrl(restored.single().tabId)
                    assertEquals(snap.terminalId, reattachUrl.queryParameter("attach"))
                } finally {
                    client.closeAll()
                    serverSocket.get()?.close(1000, "done")
                    withTimeoutOrNull(2000L) { serverClosed.await() }
                    clientScope.cancel()
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun consoleEventParserHandlesConfirmRequiredAndError() {
        val confirm =
            parseConsoleServerEvent("""{"type":"complete","status":"confirm_required","command":"gateway restart","output":"Confirm?"}""")
        assertNotNull(confirm)
        assertEquals("confirm_required", confirm!!.status)
        assertEquals("gateway restart", confirm.command)

        val err = parseConsoleServerEvent("""{"type":"error","message":"already running"}""")
        assertEquals("error", err?.type)
        assertEquals("already running", err?.message)
    }

    @Test
    fun historyCyclingStepsUpAndDownCleanlyAnd4410ClearsPersistedTerminalId() =
        runBlocking {
            val history = listOf("git status", "npm test", "ls -la")
            val up1 = stepTerminalHistory(history, cursor = -1, currentInput = "", directionUp = true)
            assertEquals(2 to "ls -la", up1)
            val up2 = stepTerminalHistory(history, cursor = up1!!.first, currentInput = up1.second, directionUp = true)
            assertEquals(1 to "npm test", up2)
            val down1 = stepTerminalHistory(history, cursor = up2!!.first, currentInput = up2.second, directionUp = false)
            assertEquals(2 to "ls -la", down1)
            val down2 = stepTerminalHistory(history, cursor = down1!!.first, currentInput = down1.second, directionUp = false)
            assertEquals(-1 to "", down2)

            // Verify 4410 close clears terminalId in persisted store
            val loopback = InetAddress.getLoopbackAddress()
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            val http =
                OkHttpClient
                    .Builder()
                    .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                    .proxy(Proxy.NO_PROXY)
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
                        },
                    ).build()
            val store = InMemoryTerminalStore()
            val clientScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("localhost")
                        .build()
                val serverClosed = CompletableDeferred<Unit>()
                server.enqueue(MockResponse().setBody("""{"host_terminal":true}"""))
                server.enqueue(MockResponse().setBody("""{"ticket":"tok_expire_1","ttl_seconds":30}"""))
                server.enqueue(
                    MockResponse().withWebSocketUpgrade(
                        object : WebSocketListener() {
                            override fun onOpen(
                                webSocket: WebSocket,
                                response: Response,
                            ) {
                                webSocket.send(
                                    HOST_TERMINAL_META_PREFIX +
                                        """{"shell":"bash","terminalId":"ExPiReToKeN01234567890123456789012345678901","cwd":"/tmp","reconnected":false,"retentionSeconds":900,"truncated":false}""",
                                )
                                webSocket.close(4410, "expired")
                            }

                            override fun onClosed(
                                webSocket: WebSocket,
                                code: Int,
                                reason: String,
                            ) {
                                serverClosed.complete(Unit)
                            }

                            override fun onFailure(
                                webSocket: WebSocket,
                                t: Throwable,
                                response: Response?,
                            ) {
                                serverClosed.complete(Unit)
                            }
                        },
                    ),
                )
                val client = TerminalClient(origin = origin, httpClient = http, store = store, scope = clientScope)
                try {
                    client.openTab(mode = TerminalChannelMode.HOST_TERMINAL)
                    withTimeout(5000L) {
                        while (client.tabs.value
                                .firstOrNull()
                                ?.connectionState != TerminalConnectionState.EXPIRED
                        ) {
                            delay(20)
                        }
                    }
                    assertEquals(
                        null,
                        client.tabs.value
                            .single()
                            .terminalId,
                    )
                    assertEquals(null, store.saved.single().terminalId)
                } finally {
                    client.closeAll()
                    withTimeoutOrNull(2000L) { serverClosed.await() }
                    clientScope.cancel()
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun localAbortDuringProfilePtyHandshakeStopsAutoReconnectAndAllowsManualReconnect() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val ticketHits = AtomicInteger(0)
                val wsHits = AtomicInteger(0)
                val permitted = AtomicBoolean(true)
                val wsRef = AtomicReference<WebSocket?>()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val path = request.path.orEmpty()
                            return when {
                                path == "/api/auth/ws-ticket" -> {
                                    val count = ticketHits.incrementAndGet()
                                    if (count == 1) {
                                        // Lose permission right as ticket mints so WS handshake hits local abort.
                                        permitted.set(false)
                                    }
                                    MockResponse().setBody("""{"ticket":"pty_tok_$count"}""")
                                }
                                path.startsWith("/api/pty") -> {
                                    wsHits.incrementAndGet()
                                    MockResponse().withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onOpen(
                                                webSocket: WebSocket,
                                                response: Response,
                                            ) {
                                                wsRef.set(webSocket)
                                            }
                                        },
                                    )
                                }
                                else -> MockResponse().setResponseCode(404)
                            }
                        }
                    }

                val testServices =
                    ServiceAvailability(
                        routes = MutableStateFlow(NetworkEnvironment(kind = RouteKind.WIFI, internet = true, validated = true)),
                    )
                val ptyTarget =
                    ServiceTarget(
                        ServiceId.HERMES_WS_TERMINAL,
                        ServiceAction.CONNECT,
                        testServices.instancePath,
                        ServiceScope.of(TerminalChannelMode.PROFILE_PTY.name),
                        ServiceScope.of("rose"),
                    )
                val virtualScope = TestScope(StandardTestDispatcher())
                val client =
                    TerminalClient(
                        origin = api.origin,
                        httpClient = api.authenticatedHttpClient,
                        wsClient = api.standaloneWebSocketTransport(permitted = permitted::get),
                        serverLabel = "test-box",
                        store = InMemoryTerminalStore(),
                        scope = virtualScope,
                        services = testServices,
                    )
                try {
                    val tabId = client.openTab(mode = TerminalChannelMode.PROFILE_PTY, profile = "rose")
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .firstOrNull { it.tabId == tabId }
                                ?.connectionState !=
                            TerminalConnectionState.DENIED
                        ) {
                            virtualScope.runCurrent()
                            delay(10L)
                        }
                    }
                    assertEquals(
                        "登录或访问权限已变化",
                        client.tabs.value
                            .single()
                            .lastError,
                    )
                    assertEquals(ServiceStatus.UNKNOWN, testServices.state(ptyTarget).status)
                    assertNull(testServices.state(ptyTarget).issue)

                    // Advance past 1s + 2s + 4s reconnect backoff intervals: zero auto-reconnect or re-ticket attempts.
                    virtualScope.advanceTimeBy(1_000L)
                    virtualScope.runCurrent()
                    virtualScope.advanceTimeBy(2_000L)
                    virtualScope.runCurrent()
                    virtualScope.advanceTimeBy(4_000L)
                    virtualScope.runCurrent()
                    virtualScope.advanceTimeBy(3_000L)
                    virtualScope.runCurrent()
                    delay(80L)
                    assertEquals(1, ticketHits.get())
                    assertEquals(0, wsHits.get())
                    assertEquals(
                        TerminalConnectionState.DENIED,
                        client.tabs.value
                            .single()
                            .connectionState,
                    )

                    // Explicit user-initiated reconnect remains separate and works once permission is restored.
                    permitted.set(true)
                    client.connectTab(tabId)
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .single()
                                .connectionState != TerminalConnectionState.CONNECTED
                        ) {
                            virtualScope.runCurrent()
                            delay(10L)
                        }
                    }
                    assertEquals(2, ticketHits.get())
                    assertEquals(1, wsHits.get())
                } finally {
                    client.closeAll()
                    wsRef.get()?.close(1000, "done")
                    virtualScope.cancel()
                }
            }
        }

    @Test
    fun closingTabDuringStatusCheckSendsZeroWsTicketsAndConsoleBlocksDuplicateInFlightDraft() =
        runBlocking {
            val loopback = InetAddress.getLoopbackAddress()
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            val statusEntered = CompletableDeferred<Unit>()
            val releaseStatus = CompletableDeferred<Unit>()
            val consoleTicketHits = AtomicInteger(0)
            val hostTicketHits = AtomicInteger(0)
            val consoleFrames = java.util.concurrent.CopyOnWriteArrayList<String>()
            val wsRef = AtomicReference<WebSocket?>()
            val wsOpen = CompletableDeferred<Unit>()
            val http =
                OkHttpClient
                    .Builder()
                    .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                    .proxy(Proxy.NO_PROXY)
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
                        },
                    ).build()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when {
                                request.path?.startsWith("/api/status") == true -> {
                                    statusEntered.complete(Unit)
                                    runBlocking { withTimeoutOrNull(3_000L) { releaseStatus.await() } }
                                    MockResponse()
                                        .setHeader("Content-Type", "application/json")
                                        .setBody("""{"host_terminal_enabled":true}""")
                                }
                                request.path?.startsWith("/api/webapp/socket-ticket") == true -> {
                                    val count = hostTicketHits.incrementAndGet()
                                    MockResponse()
                                        .setHeader("Content-Type", "application/json")
                                        .setBody("""{"ticket":"host_tok_$count","ttl_seconds":60}""")
                                }
                                request.path?.startsWith("/api/auth/ws-ticket") == true -> {
                                    val count = consoleTicketHits.incrementAndGet()
                                    MockResponse()
                                        .setHeader("Content-Type", "application/json")
                                        .setBody("""{"ticket":"console_tok_$count"}""")
                                }
                                request.path?.startsWith("/api/console") == true ->
                                    MockResponse().withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onOpen(
                                                webSocket: WebSocket,
                                                response: Response,
                                            ) {
                                                wsRef.set(webSocket)
                                                wsOpen.complete(Unit)
                                            }

                                            override fun onMessage(
                                                webSocket: WebSocket,
                                                text: String,
                                            ) {
                                                consoleFrames += text
                                            }
                                        },
                                    )
                                else -> MockResponse().setResponseCode(404)
                            }
                    }
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("localhost")
                        .build()
                val client =
                    TerminalClient(
                        origin = origin,
                        httpClient = http,
                        serverLabel = "local",
                        store = null,
                        scope = scope,
                    )
                try {
                    val hostTabId =
                        client.openTab(
                            mode = TerminalChannelMode.HOST_TERMINAL,
                            profile = "default",
                            connectImmediately = true,
                        )
                    withTimeout(3_000L) { statusEntered.await() }
                    client.closeTab(hostTabId)
                    releaseStatus.complete(Unit)
                    delay(120L)
                    assertEquals(0, hostTicketHits.get())
                    assertEquals(0, consoleTicketHits.get())

                    val consoleTabId =
                        client.openTab(
                            mode = TerminalChannelMode.CONSOLE_EXEC,
                            profile = "default",
                            connectImmediately = true,
                        )
                    withTimeout(3_000L) { wsOpen.await() }
                    withTimeout(3_000L) {
                        while (client.tabs.value
                                .firstOrNull { it.tabId == consoleTabId }
                                ?.connectionState != TerminalConnectionState.CONNECTED
                        ) {
                            delay(10L)
                        }
                    }
                    assertEquals(0, hostTicketHits.get())
                    assertEquals(1, consoleTicketHits.get())
                    assertTrue(client.sendInput(consoleTabId, "echo hi", recordCommand = true))
                    assertEquals(
                        "echo hi",
                        client.tabs.value
                            .firstOrNull { it.tabId == consoleTabId }
                            ?.pendingDraft,
                    )
                    assertTrue(
                        client.tabs.value
                            .firstOrNull { it.tabId == consoleTabId }
                            ?.pendingDraftInFlight == true,
                    )
                    assertFalse(client.sendInput(consoleTabId, "echo hi", recordCommand = true))
                    assertTrue(client.sendInput(consoleTabId, "echo next", recordCommand = true))
                    withTimeout(3_000L) {
                        while (consoleFrames.size < 2) delay(10L)
                    }
                    assertEquals(2, consoleFrames.size)
                    assertTrue(consoleFrames[0].contains("echo hi"))
                    assertTrue(consoleFrames[1].contains("echo next"))

                    // Disconnect clears in-flight lock while retaining pendingDraft, allowing manual retry after reconnect.
                    val firstWs = wsRef.get()
                    firstWs?.close(1011, "drop")
                    withTimeout(3_000L) {
                        while (client.tabs.value
                                .firstOrNull { it.tabId == consoleTabId }
                                ?.pendingDraftInFlight != false
                        ) {
                            delay(10L)
                        }
                    }
                    assertEquals(
                        "echo next",
                        client.tabs.value
                            .firstOrNull { it.tabId == consoleTabId }
                            ?.pendingDraft,
                    )
                    client.connectTab(consoleTabId)
                    withTimeout(3_000L) {
                        while (wsRef.get() === firstWs ||
                            client.tabs.value
                                .firstOrNull { it.tabId == consoleTabId }
                                ?.connectionState != TerminalConnectionState.CONNECTED
                        ) {
                            delay(10L)
                        }
                    }
                    assertEquals(
                        "echo next",
                        client.tabs.value
                            .firstOrNull { it.tabId == consoleTabId }
                            ?.pendingDraft,
                    )
                    assertTrue(client.sendInput(consoleTabId, "echo next", recordCommand = true))
                    withTimeout(3_000L) {
                        while (consoleFrames.size < 3) delay(10L)
                    }
                    assertTrue(consoleFrames[2].contains("echo next"))

                    // Error frame clears in-flight lock while preserving pendingDraft for manual retry.
                    wsRef.get()?.send("""{"type":"error","message":"failed"}""")
                    withTimeout(3_000L) {
                        while (client.tabs.value
                                .firstOrNull { it.tabId == consoleTabId }
                                ?.pendingDraftInFlight != false
                        ) {
                            delay(10L)
                        }
                    }
                    assertEquals(
                        "echo next",
                        client.tabs.value
                            .firstOrNull { it.tabId == consoleTabId }
                            ?.pendingDraft,
                    )
                    assertTrue(client.sendInput(consoleTabId, "echo next", recordCommand = true))
                    withTimeout(3_000L) {
                        while (consoleFrames.size < 4) delay(10L)
                    }
                    assertTrue(consoleFrames[3].contains("echo next"))

                    // Timeout completion clears in-flight lock while keeping pendingDraft intact for manual retry.
                    wsRef.get()?.send("""{"type":"complete","id":"timeout-1","status":"timeout","command":"echo next"}""")
                    withTimeout(3_000L) {
                        while (client.tabs.value
                                .firstOrNull { it.tabId == consoleTabId }
                                ?.pendingDraftInFlight != false
                        ) {
                            delay(10L)
                        }
                    }
                    assertEquals(
                        "echo next",
                        client.tabs.value
                            .firstOrNull { it.tabId == consoleTabId }
                            ?.pendingDraft,
                    )

                    // Tab passthrough sends without altering pendingDraft.
                    assertTrue(client.sendInput(consoleTabId, "\t", recordCommand = false))
                    assertEquals(
                        "echo next",
                        client.tabs.value
                            .firstOrNull { it.tabId == consoleTabId }
                            ?.pendingDraft,
                    )
                    withTimeout(3_000L) {
                        while (consoleFrames.size < 5) delay(10L)
                    }

                    // confirm_required preserves pendingDraft (same command and a different queued draft).
                    wsRef.get()?.send(
                        """{"type":"confirm_required","id":"t1","command":"echo next","message":"确认执行"}""",
                    )
                    withTimeout(3_000L) {
                        while (client.tabs.value
                                .firstOrNull { it.tabId == consoleTabId }
                                ?.pendingConfirmId != "t1"
                        ) {
                            delay(10L)
                        }
                    }
                    assertEquals(
                        "echo next",
                        client.tabs.value
                            .firstOrNull { it.tabId == consoleTabId }
                            ?.pendingDraft,
                    )
                    wsRef.get()?.send(
                        """{"type":"confirm_required","id":"t2","command":"gateway restart","message":"确认重启"}""",
                    )
                    // Overlapping confirm_required must not overwrite active prompt t1 (D7-H6).
                    withTimeout(3_000L) {
                        while (client.tabs.value
                                .firstOrNull { it.tabId == consoleTabId }
                                ?.lines
                                .orEmpty()
                                .none { it.plainText.contains("已忽略重叠的待确认命令") }
                        ) {
                            delay(10L)
                        }
                    }
                    val afterOverlap =
                        client.tabs.value
                            .firstOrNull { it.tabId == consoleTabId }
                    assertEquals("t1", afterOverlap?.pendingConfirmId)
                    assertEquals("echo next", afterOverlap?.pendingDraft)
                    assertTrue(
                        afterOverlap
                            ?.lines
                            .orEmpty()
                            .any { it.plainText.contains("已忽略重叠的待确认命令") },
                    )
                } finally {
                    client.closeAll()
                    wsRef.get()?.close(1000, "done")
                    scope.cancel()
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun ansiBufferCapsColsCachesCleanSnapshotsAndTabDraftsRoundTrip() {
        val buf = AnsiTerminalBuffer(maxScrollbackLines = 20)
        buf.append("a".repeat(TERMINAL_MAX_LINE_COLS + 10))
        val first = buf.snapshotLines()
        val cached = buf.snapshotLines()
        assertTrue(first === cached)
        assertEquals(2, first.size)
        assertEquals(TERMINAL_MAX_LINE_COLS, first[0].plainText.length)
        assertEquals(10, first[1].plainText.length)

        // Clamped CSI column move cannot expand row beyond TERMINAL_MAX_LINE_COLS.
        buf.append("\u001b[999999G!")
        val after = buf.snapshotLines()
        assertFalse(first === after)
        assertTrue(after.all { it.plainText.length <= TERMINAL_MAX_LINE_COLS })

        val drafts =
            mapOf(
                "tab-a" to TerminalTabDraftState("ls -la", "ls -la", 2, 1, 4),
                "tab-b" to TerminalTabDraftState("pwd", null, -1, null, null),
            )
        val decoded = decodeTerminalTabDrafts(encodeTerminalTabDrafts(drafts))
        assertEquals(drafts, decoded)
    }

    @Test
    fun confirmConsoleVerifiesExpectedIdAndCommandAndPreservesActiveConfirmation() =
        runBlocking {
            val serverSockets = mutableListOf<WebSocket>()
            val sentFrames = mutableListOf<String>()
            val server =
                MockWebServer().apply {
                    dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse =
                                when (request.path) {
                                    "/api/auth/ws-ticket" -> MockResponse().setBody("""{"ticket":"tk-confirm"}""")
                                    else ->
                                        MockResponse().withWebSocketUpgrade(
                                            object : WebSocketListener() {
                                                override fun onOpen(
                                                    webSocket: WebSocket,
                                                    response: Response,
                                                ) {
                                                    synchronized(serverSockets) { serverSockets += webSocket }
                                                    webSocket.send("""{"type":"ready","profile":"dev"}""")
                                                }

                                                override fun onMessage(
                                                    webSocket: WebSocket,
                                                    text: String,
                                                ) {
                                                    synchronized(sentFrames) { sentFrames += text }
                                                }
                                            },
                                        )
                                }
                        }
                }
            val loopback = InetAddress.getLoopbackAddress()
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            server.useHttps(serverKeys.sslSocketFactory(), false)
            server.start(loopback, 0)
            val http =
                OkHttpClient
                    .Builder()
                    .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
                    .proxy(Proxy.NO_PROXY)
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
                        },
                    ).build()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val origin =
                server
                    .url("/")
                    .newBuilder()
                    .host("localhost")
                    .build()
            val client = TerminalClient(origin, http, scope = scope)
            try {
                val tabId = client.openTab(mode = TerminalChannelMode.CONSOLE_EXEC, profile = "dev")
                withTimeout(5_000L) {
                    while (client.tabs.value
                            .single { it.tabId == tabId }
                            .connectionState != TerminalConnectionState.CONNECTED
                    ) {
                        delay(15)
                    }
                }
                val ws = synchronized(serverSockets) { serverSockets.single() }
                ws.send("""{"type":"confirm_required","id":"c-1","command":"rm -rf /tmp/a","message":"first"}""")
                withTimeout(5_000L) {
                    while (client.tabs.value
                            .single { it.tabId == tabId }
                            .pendingConfirmId != "c-1"
                    ) {
                        delay(15)
                    }
                }
                // Distinct confirm_required must NOT overwrite active unconfirmed prompt.
                ws.send("""{"type":"confirm_required","id":"c-2","command":"reboot","message":"second"}""")
                delay(60)
                val snap = client.tabs.value.single { it.tabId == tabId }
                assertEquals("c-1", snap.pendingConfirmId)
                assertEquals("rm -rf /tmp/a", snap.pendingConfirmCommand)

                // Mismatched expectedConfirmId or expectedCommand is rejected without sending.
                assertFalse(client.confirmConsoleCommand(tabId, expectedConfirmId = "c-2", expectedCommand = "rm -rf /tmp/a"))
                assertFalse(client.confirmConsoleCommand(tabId, expectedConfirmId = "c-1", expectedCommand = "reboot"))
                assertTrue(synchronized(sentFrames) { sentFrames.isEmpty() })

                // Exact match sends once and exposes consoleConfirmSent.
                assertTrue(client.confirmConsoleCommand(tabId, expectedConfirmId = "c-1", expectedCommand = "rm -rf /tmp/a"))
                assertTrue(
                    client.tabs.value
                        .single { it.tabId == tabId }
                        .consoleConfirmSent,
                )
                withTimeout(3_000L) {
                    while (synchronized(sentFrames) { sentFrames.count { it.contains("\"type\":\"confirm\"") } } < 1) {
                        delay(15)
                    }
                }
                assertEquals(1, synchronized(sentFrames) { sentFrames.count { it.contains("\"type\":\"confirm\"") } })
            } finally {
                client.closeAll()
                synchronized(serverSockets) {
                    serverSockets.forEach { it.close(1000, "done") }
                }
                scope.cancel()
                http.dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
                server.shutdown()
            }
        }
}
