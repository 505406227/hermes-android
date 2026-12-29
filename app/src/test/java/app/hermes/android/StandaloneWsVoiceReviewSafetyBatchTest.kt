package app.hermes.android

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Standalone WS, Voice & Review-Safety Batch unit tests.
 *
 * Note on deferred integration assertions (require Coordinator wiring in untouched files):
 * - Held `BotScreenGatewaySession` keeping `/api/ws` alive across `display.observe`/`acquire`/`release`
 *   depends on `NativeGateway.openParityToolConnection`.
 * - `NativeGateway.withVoiceSocket(..., VoiceStreamPurpose.Conversation)` pre-ticket `requireRead`
 *   depends on `NativeGateway.kt` update.
 * - `NativeGatewaySocket` completing `session.resume` with `maybeAccepted = false` on disconnect
 *   depends on `NativeGatewaySocket.kt` update.
 */
class StandaloneWsVoiceReviewSafetyBatchTest {
    private class InMemoryTerminalStore : TerminalSessionStore {
        var saved: List<TerminalPersistedSession> = emptyList()

        override fun load(): List<TerminalPersistedSession> = saved

        override fun save(sessions: List<TerminalPersistedSession>) {
            saved = sessions
        }
    }

    private fun testHttpsClient(serverKeys: HandshakeCertificates): Pair<OkHttpClient, InetAddress> {
        val loopback = InetAddress.getLoopbackAddress()
        val client =
            OkHttpClient
                .Builder()
                .sslSocketFactory(serverKeys.sslSocketFactory(), serverKeys.trustManager)
                .proxy(Proxy.NO_PROXY)
                .dns(
                    object : Dns {
                        override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
                    },
                ).build()
        return client to loopback
    }

    private fun newTlsPair(): Pair<HandshakeCertificates, HandshakeCertificates> {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        return serverKeys to clientTrust
    }

    @Test
    fun standaloneWebSocketTransportIsolatesFromHermesNativeAuthAndEnforcesOriginAndSession() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val upgraded = CompletableDeferred<Unit>()
                val receivedAuthHeader = AtomicReference<String?>("unset")
                val receivedCookieHeader = AtomicReference<String?>("unset")
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val path = request.path.orEmpty()
                            return when {
                                path.startsWith("/api/ws-probe") -> {
                                    receivedAuthHeader.set(request.getHeader("Authorization"))
                                    receivedCookieHeader.set(request.getHeader("Cookie"))
                                    MockResponse().withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onOpen(
                                                webSocket: WebSocket,
                                                response: Response,
                                            ) {
                                                upgraded.complete(Unit)
                                                webSocket.close(1000, "ok")
                                            }
                                        },
                                    )
                                }
                                else -> MockResponse().setResponseCode(200).setBody("{}")
                            }
                        }
                    }
                val wsUrl =
                    server
                        .url("/api/ws-probe")
                        .newBuilder()
                        .host("localhost")
                        .build()

                // HermesNativeAuth:250 MUST still reject Upgrade: websocket on authenticatedHttpClient.
                val authWsFailed = CompletableDeferred<Throwable>()
                val authWs =
                    api.authenticatedHttpClient.newWebSocket(
                        Request.Builder().url(wsUrl).build(),
                        object : WebSocketListener() {
                            override fun onFailure(
                                webSocket: WebSocket,
                                t: Throwable,
                                response: Response?,
                            ) {
                                authWsFailed.complete(t)
                            }
                        },
                    )
                withTimeout(5_000L) { authWsFailed.await() }
                authWs.cancel()

                // standaloneWebSocketTransport succeeds on same-origin HTTPS and strips Authorization/Cookie.
                val standalone = api.standaloneWebSocketTransport()
                val ws =
                    standalone.newWebSocket(
                        Request.Builder().url(wsUrl).build(),
                        object : WebSocketListener() {},
                    )
                withTimeout(5_000L) { upgraded.await() }
                ws.close(1000, "done")
                assertNull(receivedAuthHeader.get())
                assertNull(receivedCookieHeader.get())

                // Rejects plain HTTP (non-Upgrade) request.
                val plainFailure =
                    runCatching {
                        standalone
                            .newCall(
                                Request
                                    .Builder()
                                    .url(api.origin)
                                    .get()
                                    .build(),
                            ).execute()
                    }.exceptionOrNull()
                assertTrue(plainFailure is IOException)

                // Rejects cross-origin WebSocket upgrade.
                val crossOriginFailed = CompletableDeferred<Throwable>()
                standalone.newWebSocket(
                    Request
                        .Builder()
                        .url("https://evil.example.invalid/api/ws-probe")
                        .build(),
                    object : WebSocketListener() {
                        override fun onFailure(
                            webSocket: WebSocket,
                            t: Throwable,
                            response: Response?,
                        ) {
                            crossOriginFailed.complete(t)
                        }
                    },
                )
                assertTrue(withTimeout(5_000L) { crossOriginFailed.await() } is IOException)

                // #1118: Auth/permission abort must throw IOException subclass (NativeWriteGuardAbortedException)
                // wrapping ApiException, fire onFailure exactly once, leave zero uncaught dispatcher exceptions,
                // and never count as a service fault in ObservedSocket.
                val uncaught = CopyOnWriteArrayList<Throwable>()
                val dispatcherExec =
                    Executors.newCachedThreadPool { runnable ->
                        Thread(runnable, "ws-abort-test").apply {
                            isDaemon = true
                            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, err -> uncaught.add(err) }
                        }
                    }
                try {
                    val abortServices =
                        ServiceAvailability(
                            routes = MutableStateFlow(NetworkEnvironment(kind = RouteKind.WIFI, internet = true, validated = true)),
                        )
                    val abortTarget =
                        ServiceTarget(
                            ServiceId.HERMES_WS_TERMINAL,
                            ServiceAction.CONNECT,
                            abortServices.instancePath,
                            ServiceScope.of(TerminalChannelMode.HOST_TERMINAL.name),
                        )
                    val permittedFlag = AtomicBoolean(false)
                    val permClient =
                        api
                            .standaloneWebSocketTransport(permitted = permittedFlag::get)
                            .newBuilder()
                            .dispatcher(okhttp3.Dispatcher(dispatcherExec))
                            .build()
                    val permFailure = CompletableDeferred<Throwable>()
                    val permFailureCount = AtomicInteger(0)
                    permClient.openObservedSocket(
                        abortServices,
                        abortTarget,
                        Request.Builder().url(wsUrl).build(),
                        object : WebSocketListener() {
                            override fun onFailure(
                                webSocket: WebSocket,
                                t: Throwable,
                                response: Response?,
                            ) {
                                permFailureCount.incrementAndGet()
                                permFailure.complete(t)
                            }
                        },
                    )
                    val permErr = withTimeout(5_000L) { permFailure.await() }
                    delay(100L)
                    assertTrue(permErr is IOException)
                    assertTrue(permErr is NativeWriteGuardAbortedException)
                    assertTrue(permErr.cause is ApiException)
                    assertEquals(403, (permErr.cause as ApiException).httpCode)
                    assertEquals(1, permFailureCount.get())
                    assertEquals(ServiceStatus.UNKNOWN, abortServices.state(abortTarget).status)
                    assertNull(abortServices.state(abortTarget).issue)

                    // Also verify after session clear / auth generation bump.
                    api.clearSession()
                    val clearedClient =
                        standalone
                            .newBuilder()
                            .dispatcher(okhttp3.Dispatcher(dispatcherExec))
                            .build()
                    val clearedFailed = CompletableDeferred<Throwable>()
                    val clearedFailureCount = AtomicInteger(0)
                    clearedClient.newWebSocket(
                        Request.Builder().url(wsUrl).build(),
                        object : WebSocketListener() {
                            override fun onFailure(
                                webSocket: WebSocket,
                                t: Throwable,
                                response: Response?,
                            ) {
                                clearedFailureCount.incrementAndGet()
                                clearedFailed.complete(t)
                            }
                        },
                    )
                    val clearedErr = withTimeout(5_000L) { clearedFailed.await() }
                    delay(100L)
                    assertTrue(clearedErr is IOException)
                    assertTrue(clearedErr is NativeWriteGuardAbortedException)
                    assertTrue(clearedErr.cause is ApiException)
                    assertEquals(1, clearedFailureCount.get())
                } finally {
                    dispatcherExec.shutdown()
                    dispatcherExec.awaitTermination(2, TimeUnit.SECONDS)
                }
                assertTrue(uncaught.isEmpty())
            }
        }

    @Test
    fun apiTerminalAndBotScreenFactoriesUpgradeCleanlyOverHermesNativeAuth() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val terminalOpened = CompletableDeferred<String>()
                val displayOpened = CompletableDeferred<String>()
                val serverSockets = CopyOnWriteArrayList<WebSocket>()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val path = request.path.orEmpty()
                            return when {
                                path == "/api/status" ->
                                    MockResponse().setBody("""{"host_terminal":true}""")
                                path == "/api/webapp/socket-ticket?socket=host-terminal" ->
                                    MockResponse().setBody("""{"ticket":"host_tok_1"}""")
                                path.startsWith("/api/host-terminal") ->
                                    MockResponse().withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onOpen(
                                                webSocket: WebSocket,
                                                response: Response,
                                            ) {
                                                serverSockets.add(webSocket)
                                                terminalOpened.complete(path)
                                                webSocket.send(
                                                    HOST_TERMINAL_META_PREFIX +
                                                        """{"shell":"bash","terminalId":"tid-12345","cwd":"/srv","reconnected":false}""",
                                                )
                                            }
                                        },
                                    )
                                path.startsWith("/api/display/ws") ->
                                    MockResponse().withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onOpen(
                                                webSocket: WebSocket,
                                                response: Response,
                                            ) {
                                                serverSockets.add(webSocket)
                                                displayOpened.complete(path)
                                            }
                                        },
                                    )
                                else -> MockResponse().setResponseCode(404)
                            }
                        }
                    }
                val terminal = api.terminalClient("box", InMemoryTerminalStore())
                val botScreen = api.botScreenClient("rose")
                try {
                    terminal.openTab(mode = TerminalChannelMode.HOST_TERMINAL, profile = "rose")
                    assertTrue(withTimeout(5_000L) { terminalOpened.await() }.startsWith("/api/host-terminal"))
                    val grant =
                        BotScreenObserveGrant(
                            ticket = "disp_tok_1",
                            path = "/api/display/ws",
                            viewerId = "viewer-1",
                            status = BotDesktopStatus(profile = "rose", running = true),
                        )
                    val stream =
                        botScreen.openStream(
                            grant = grant,
                            canSendInput = { false },
                            callbacks = object : BotScreenStreamCallbacks {},
                        )
                    assertTrue(withTimeout(5_000L) { displayOpened.await() }.contains("display_ticket=disp_tok_1"))
                    stream.close()
                } finally {
                    terminal.closeAll()
                    botScreen.close()
                    serverSockets.forEach { it.close(1000, "done") }
                    delay(150L)
                }
            }
        }

    @Test
    fun terminalHostCapabilityGateTicketRoutingConsoleDataProfileAndCloseSeparation() =
        runBlocking {
            val (serverKeys, clientTrust) = newTlsPair()
            val (http, loopback) = testHttpsClient(clientTrust)
            val clientScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val requests = CopyOnWriteArrayList<String>()
            val closePaths = CopyOnWriteArrayList<String>()
            val hostEnabled = AtomicBoolean(false)
            val consoleSocket = AtomicReference<WebSocket?>()
            val serverSockets = CopyOnWriteArrayList<WebSocket>()
            val consoleReady = CompletableDeferred<Unit>()
            val ptyTicketSeen = CompletableDeferred<String>()

            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("localhost")
                        .build()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val path = request.path.orEmpty()
                            requests.add("${request.method} $path")
                            return when {
                                path == "/api/status" ->
                                    MockResponse().setBody("""{"host_terminal":${hostEnabled.get()}}""")
                                path == "/api/webapp/socket-ticket?socket=host-terminal" ->
                                    MockResponse().setBody("""{"ticket":"ht_tok_99"}""")
                                path == "/api/auth/ws-ticket" ->
                                    MockResponse().setBody("""{"ticket":"gw_tok_77"}""")
                                path.startsWith("/api/host-terminal") -> {
                                    if (path.contains("action=close")) closePaths.add(path)
                                    MockResponse().withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onOpen(
                                                webSocket: WebSocket,
                                                response: Response,
                                            ) {
                                                if (path.contains("action=close")) {
                                                    serverSockets.add(webSocket)
                                                    webSocket.send(
                                                        HOST_TERMINAL_META_PREFIX +
                                                            """{"shell":"zsh","terminalId":"ht-1","cwd":"/work","closed":true}""",
                                                    )
                                                    webSocket.close(1000, "closed")
                                                } else {
                                                    serverSockets.add(webSocket)
                                                    webSocket.send(
                                                        HOST_TERMINAL_META_PREFIX +
                                                            """{"shell":"zsh","terminalId":"ht-1","cwd":"/work","reconnected":false}""",
                                                    )
                                                }
                                            }
                                        },
                                    )
                                }
                                path.startsWith("/api/pty") -> {
                                    ptyTicketSeen.complete(request.getHeader(WS_PROTOCOL_HEADER).orEmpty())
                                    MockResponse().withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onOpen(
                                                webSocket: WebSocket,
                                                response: Response,
                                            ) {
                                                serverSockets.add(webSocket)
                                            }
                                        },
                                    )
                                }
                                path.startsWith("/api/console") ->
                                    MockResponse().withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onOpen(
                                                webSocket: WebSocket,
                                                response: Response,
                                            ) {
                                                consoleSocket.set(webSocket)
                                                webSocket.send("""{"type":"ready","profile":"ops-bot"}""")
                                                webSocket.send("""{"type":"output","data":"chunk-1"}""")
                                                webSocket.send(
                                                    """{"type":"complete","status":"confirm_required",""" +
                                                        """"command":"gateway restart","message":"将断开当前连接"}""",
                                                )
                                                consoleReady.complete(Unit)
                                            }
                                        },
                                    )
                                else -> MockResponse().setResponseCode(404)
                            }
                        }
                    }

                val store = InMemoryTerminalStore()
                val client = TerminalClient(origin = origin, httpClient = http, store = store, scope = clientScope)
                try {
                    // 1. Disabled host_terminal denies without requesting socket-ticket or WS upgrade.
                    val deniedTab = client.openTab(mode = TerminalChannelMode.HOST_TERMINAL, profile = "rose")
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .firstOrNull { it.tabId == deniedTab }
                                ?.connectionState !=
                            TerminalConnectionState.DENIED
                        ) {
                            delay(15)
                        }
                    }
                    assertFalse(requests.any { it.contains("socket-ticket") || it.contains("/api/host-terminal") })
                    assertFalse(client.sendInput(deniedTab, "ls\r", recordCommand = true))
                    assertTrue(
                        client.tabs.value
                            .single { it.tabId == deniedTab }
                            .commandHistory
                            .isEmpty(),
                    )

                    // 2. Enabled host_terminal uses /api/webapp/socket-ticket?socket=host-terminal; closeTab keeps remote alive.
                    hostEnabled.set(true)
                    val htTab = client.openTab(mode = TerminalChannelMode.HOST_TERMINAL, profile = "rose")
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .firstOrNull { it.tabId == htTab }
                                ?.terminalId != "ht-1"
                        ) {
                            delay(15)
                        }
                    }
                    assertTrue(requests.contains("POST /api/webapp/socket-ticket?socket=host-terminal"))
                    client.closeTab(htTab) // default terminateRemote = false
                    delay(120)
                    assertTrue(closePaths.isEmpty())

                    // 3. Explicit terminateRemoteTerminal retains local record on failure (e.g. 4401)
                    // and removes it only after remote closed=true ack.
                    val htTab2 = client.openTab(mode = TerminalChannelMode.HOST_TERMINAL, profile = "rose")
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .firstOrNull { it.tabId == htTab2 }
                                ?.terminalId != "ht-1"
                        ) {
                            delay(15)
                        }
                    }
                    client.terminateRemoteTerminal(htTab2)
                    withTimeout(5_000L) {
                        while (client.tabs.value.any { it.tabId == htTab2 }) delay(15)
                    }
                    assertTrue(closePaths.single().contains("attach=ht-1"))
                    assertTrue(closePaths.single().contains("action=close"))

                    // 4. PROFILE_PTY uses /api/auth/ws-ticket.
                    client.openTab(mode = TerminalChannelMode.PROFILE_PTY, profile = "rose")
                    assertTrue(withTimeout(5_000L) { ptyTicketSeen.await() }.contains("hermes-gateway-ticket.gw_tok_77"))

                    // 5. CONSOLE_EXEC parses ready profile, output.data, and confirm_required message.
                    val consoleTab = client.openTab(mode = TerminalChannelMode.CONSOLE_EXEC, profile = "initial")
                    withTimeout(5_000L) { consoleReady.await() }
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .firstOrNull { it.tabId == consoleTab }
                                ?.pendingConfirmMessage != "将断开当前连接"
                        ) {
                            delay(15)
                        }
                    }
                    val snap = client.tabs.value.single { it.tabId == consoleTab }
                    assertEquals("ops-bot", snap.profile)
                    assertEquals("gateway restart", snap.pendingConfirmCommand)
                    assertEquals("将断开当前连接", snap.pendingConfirmMessage)
                    val joined = snap.lines.joinToString("\n") { it.plainText }
                    assertTrue(joined.contains("chunk-1"))
                    assertTrue(joined.contains("将断开当前连接"))
                } finally {
                    client.closeAll()
                    consoleSocket.get()?.close(1000, "done")
                    serverSockets.forEach { it.close(1000, "done") }
                    delay(150L)
                    clientScope.cancel()
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun consoleTwoFrameConfirmTabCancelCtrlCAndReconnectPreserveDraftAndInvalidateStaleConfirm() =
        runBlocking {
            val (serverKeys, clientTrust) = newTlsPair()
            val (http, loopback) = testHttpsClient(clientTrust)
            val clientScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val sentFrames = CopyOnWriteArrayList<String>()
            val serverSockets = CopyOnWriteArrayList<WebSocket>()
            val ptyFrames = CopyOnWriteArrayList<String>()
            val connectCount = AtomicInteger(0)

            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("localhost")
                        .build()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val path = request.path.orEmpty()
                            return when {
                                path == "/api/auth/ws-ticket" ->
                                    MockResponse().setBody("""{"ticket":"tok_console_${connectCount.incrementAndGet()}"}""")
                                path.startsWith("/api/console") ->
                                    MockResponse().withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onOpen(
                                                webSocket: WebSocket,
                                                response: Response,
                                            ) {
                                                serverSockets.add(webSocket)
                                                webSocket.send("""{"type":"ready","profile":"ops-bot"}""")
                                            }

                                            override fun onMessage(
                                                webSocket: WebSocket,
                                                text: String,
                                            ) {
                                                sentFrames.add(text)
                                            }
                                        },
                                    )
                                path.startsWith("/api/pty") ->
                                    MockResponse().withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onOpen(
                                                webSocket: WebSocket,
                                                response: Response,
                                            ) {
                                                serverSockets.add(webSocket)
                                            }

                                            override fun onMessage(
                                                webSocket: WebSocket,
                                                text: String,
                                            ) {
                                                ptyFrames.add(text)
                                            }
                                        },
                                    )
                                else -> MockResponse().setResponseCode(404)
                            }
                        }
                    }

                val client = TerminalClient(origin = origin, httpClient = http, scope = clientScope)
                try {
                    val tabId = client.openTab(mode = TerminalChannelMode.CONSOLE_EXEC, profile = "ops-bot")
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .firstOrNull { it.tabId == tabId }
                                ?.connectionState !=
                            TerminalConnectionState.CONNECTED
                        ) {
                            delay(15)
                        }
                    }
                    val ws1 = serverSockets[0]

                    // 1. Two-frame confirm_required + complete(status="confirm_required", same id, no message)
                    // preserves message and logs banner once.
                    ws1.send(
                        """{"type":"confirm_required","id":"c1","command":"gateway restart","message":"将断开当前连接"}""",
                    )
                    ws1.send("""{"type":"complete","id":"c1","status":"confirm_required","command":"gateway restart"}""")
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .single { it.tabId == tabId }
                                .pendingConfirmCommand != "gateway restart"
                        ) {
                            delay(15)
                        }
                    }
                    delay(50)
                    val afterConfirm = client.tabs.value.single { it.tabId == tabId }
                    assertEquals("将断开当前连接", afterConfirm.pendingConfirmMessage)
                    assertEquals("c1", afterConfirm.pendingConfirmId)
                    val bannerCount = afterConfirm.lines.count { it.plainText.contains("[需要确认命令]: gateway restart") }
                    assertEquals(1, bannerCount)

                    // 2. Draft B queued while A awaits confirm is NOT dropped on error/Tab/cancel; Tab ID-less complete/ok
                    // does NOT clear confirmation card A.
                    assertTrue(client.sendInput(tabId, "echo B", recordCommand = true))
                    assertEquals(
                        "echo B",
                        client.tabs.value
                            .single { it.tabId == tabId }
                            .pendingDraft,
                    )
                    ws1.send("""{"type":"error","message":"awaiting confirmation"}""")
                    assertTrue(client.sendInput(tabId, "\t", recordCommand = false))
                    ws1.send("""{"type":"complete","status":"ok"}""")
                    delay(80)
                    val afterTab = client.tabs.value.single { it.tabId == tabId }
                    assertEquals("gateway restart", afterTab.pendingConfirmCommand)
                    assertEquals("将断开当前连接", afterTab.pendingConfirmMessage)
                    assertEquals("echo B", afterTab.pendingDraft)

                    // 3. Ctrl+C in structured mode sends a single cancel frame and waits for terminal complete;
                    // duplicate Ctrl+C while cancel is in flight sends zero extra cancel frames.
                    assertTrue(client.sendInput(tabId, "\u0003", recordCommand = false))
                    assertFalse(client.sendInput(tabId, "\u0003", recordCommand = false))
                    val cancelFrameToken = "\"type\":\"cancel\""
                    withTimeout(5_000L) {
                        while (sentFrames.count { it.contains(cancelFrameToken) } == 0) delay(15)
                    }
                    delay(60)
                    assertEquals(1, sentFrames.count { it.contains(cancelFrameToken) })
                    assertFalse(sentFrames.any { it.contains("\\u0003") || it.contains("\u0003") })
                    // Still awaiting terminal state before complete arrives.
                    assertTrue(
                        client.tabs.value
                            .single { it.tabId == tabId }
                            .consoleCancelInFlight,
                    )
                    assertEquals(
                        "gateway restart",
                        client.tabs.value
                            .single { it.tabId == tabId }
                            .pendingConfirmCommand,
                    )

                    ws1.send("""{"type":"complete","id":"c1","status":"cancelled"}""")
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .single { it.tabId == tabId }
                                .pendingConfirmCommand != null
                        ) {
                            delay(15)
                        }
                    }
                    assertFalse(
                        client.tabs.value
                            .single { it.tabId == tabId }
                            .consoleCancelInFlight,
                    )
                    // Draft B must survive cancelling A.
                    assertEquals(
                        "echo B",
                        client.tabs.value
                            .single { it.tabId == tabId }
                            .pendingDraft,
                    )

                    // 4. Stale confirmation is invalidated across reconnect while draft B stays intact.
                    ws1.send("""{"type":"confirm_required","id":"c2","command":"rm -rf tmp","message":"高危操作"}""")
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .single { it.tabId == tabId }
                                .pendingConfirmId != "c2"
                        ) {
                            delay(15)
                        }
                    }
                    ws1.close(1011, "drop")
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .single { it.tabId == tabId }
                                .pendingConfirmCommand != null
                        ) {
                            delay(15)
                        }
                    }
                    client.connectTab(tabId)
                    withTimeout(5_000L) {
                        while (serverSockets.size < 2 ||
                            client.tabs.value
                                .single { it.tabId == tabId }
                                .connectionState != TerminalConnectionState.CONNECTED
                        ) {
                            delay(15)
                        }
                    }
                    val afterReconnect = client.tabs.value.single { it.tabId == tabId }
                    assertNull(afterReconnect.pendingConfirmCommand)
                    assertNull(afterReconnect.pendingConfirmMessage)
                    assertEquals("echo B", afterReconnect.pendingDraft)

                    // 4b. #1107/#1108/#1109: confirm A (id=1), late frame-2 of same confirm does NOT clear confirmSent
                    // or cause duplicate sends; Tab ID-less complete/ok is ignored; post-confirm execution id=2 completes
                    // cleanly; late terminal/Tab frames after A ends do NOT clear draft B.
                    val ws2 = serverSockets[1]
                    sentFrames.clear()
                    ws2.send("""{"type":"confirm_required","id":1,"command":"gateway restart","message":"将重启服务"}""")
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .single { it.tabId == tabId }
                                .pendingConfirmId != "1"
                        ) {
                            delay(15)
                        }
                    }
                    assertTrue(client.confirmConsoleCommand(tabId))
                    // Duplicate confirm frame 2 must NOT reset consoleConfirmSent or allow a second confirm send.
                    ws2.send("""{"type":"complete","id":1,"status":"confirm_required","command":"gateway restart"}""")
                    delay(60)
                    assertFalse(client.confirmConsoleCommand(tabId))
                    assertEquals(1, sentFrames.count { it.contains("\"type\":\"confirm\"") })
                    // #1111(2): late ID-less/unrelated rejection for old command B must NOT clear active confirm A
                    // or its confirmSent flag, so A's subsequent complete(ok, id=2) still settles cleanly.
                    ws2.send("""{"type":"error","message":"old command B rejected"}""")
                    ws2.send("""{"type":"complete","status":"rejected","command":"old B"}""")
                    ws2.send("""{"type":"complete","status":"rejected"}""")
                    delay(60)
                    assertFalse(client.confirmConsoleCommand(tabId))
                    assertEquals(
                        "gateway restart",
                        client.tabs.value
                            .single { it.tabId == tabId }
                            .pendingConfirmCommand,
                    )
                    assertEquals(
                        "echo B",
                        client.tabs.value
                            .single { it.tabId == tabId }
                            .pendingDraft,
                    )
                    // Same for cancel after late frame 2.
                    ws2.send("""{"type":"complete","status":"ok"}""")
                    delay(60)
                    assertEquals(
                        "gateway restart",
                        client.tabs.value
                            .single { it.tabId == tabId }
                            .pendingConfirmCommand,
                    )
                    assertEquals(
                        "echo B",
                        client.tabs.value
                            .single { it.tabId == tabId }
                            .pendingDraft,
                    )
                    // Server assigns next id=2 when executing approved command A.
                    ws2.send("""{"type":"output","id":2,"data":"restarting\n"}""")
                    ws2.send("""{"type":"complete","id":2,"status":"ok","command":"gateway restart"}""")
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .single { it.tabId == tabId }
                                .pendingConfirmCommand != null
                        ) {
                            delay(15)
                        }
                    }
                    assertFalse(
                        client.tabs.value
                            .single { it.tabId == tabId }
                            .consoleExecuting,
                    )
                    // Late terminal frame for A (id=1 / id=2) and post-end ID-less Tab complete/ok must NOT drop draft B.
                    ws2.send("""{"type":"complete","id":1,"status":"ok"}""")
                    ws2.send("""{"type":"complete","id":2,"status":"ok","command":"gateway restart"}""")
                    ws2.send("""{"type":"complete","status":"ok"}""")
                    delay(80)
                    assertEquals(
                        "echo B",
                        client.tabs.value
                            .single { it.tabId == tabId }
                            .pendingDraft,
                    )
                    // Late frame 2 after cancel must also keep cancel latch active (zero duplicate cancel sends).
                    sentFrames.clear()
                    ws2.send("""{"type":"confirm_required","id":3,"command":"service reload"}""")
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .single { it.tabId == tabId }
                                .pendingConfirmId != "3"
                        ) {
                            delay(15)
                        }
                    }
                    assertTrue(client.cancelConsoleCommand(tabId))
                    ws2.send("""{"type":"complete","id":3,"status":"confirm_required","command":"service reload","message":"重载配置"}""")
                    delay(60)
                    assertFalse(client.cancelConsoleCommand(tabId))
                    assertEquals(1, sentFrames.count { it.contains("\"type\":\"cancel\"") })
                    assertEquals(
                        "重载配置",
                        client.tabs.value
                            .single { it.tabId == tabId }
                            .pendingConfirmMessage,
                    )
                    ws2.send("""{"type":"complete","id":3,"status":"cancelled"}""")
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .single { it.tabId == tabId }
                                .pendingConfirmCommand != null
                        ) {
                            delay(15)
                        }
                    }
                    assertEquals(
                        "echo B",
                        client.tabs.value
                            .single { it.tabId == tabId }
                            .pendingDraft,
                    )

                    // 5. PTY mode still sends raw Ctrl+C byte untouched.
                    val ptyTab = client.openTab(mode = TerminalChannelMode.PROFILE_PTY, profile = "ops-bot")
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .firstOrNull { it.tabId == ptyTab }
                                ?.connectionState !=
                            TerminalConnectionState.CONNECTED
                        ) {
                            delay(15)
                        }
                    }
                    assertTrue(client.sendInput(ptyTab, "\u0003", recordCommand = false))
                    withTimeout(5_000L) {
                        while (!ptyFrames.contains("\u0003")) delay(15)
                    }
                } finally {
                    client.closeAll()
                    serverSockets.forEach { it.close(1000, "done") }
                    delay(150L)
                    clientScope.cancel()
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun parseHostTerminalCapabilityFailsClosed() {
        assertTrue(parseHostTerminalCapability(JSONObject("""{"host_terminal":true}""")))
        assertTrue(parseHostTerminalCapability(JSONObject("""{"capabilities":{"host_terminal_enabled":true}}""")))
        assertFalse(parseHostTerminalCapability(JSONObject("""{"host_terminal":"true"}""")))
        assertFalse(parseHostTerminalCapability(JSONObject("""{}""")))
    }

    @Test
    fun botScreenNormalStopNeverForcesAbortsOnSuccessorAndForceStopReadsBack() =
        runBlocking {
            val (serverKeys, clientTrust) = newTlsPair()
            val (http, loopback) = testHttpsClient(clientTrust)
            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("localhost")
                        .build()
                val calls = mutableListOf<Pair<String, JSONObject>>()
                var releaseHolder = "agent"
                var releaseEpoch = 5L
                var runningAfterStop = false
                var statusEpoch = 6L
                val rpc =
                    BotScreenRpcCaller { method, params, _ ->
                        calls.add(method to JSONObject(params.toString()))
                        when (method) {
                            "display.lease.release" ->
                                JSONObject().put(
                                    "lease",
                                    JSONObject()
                                        .put("holder", releaseHolder)
                                        .put("viewer_hash", botScreenViewerHash("other-viewer"))
                                        .put("epoch", releaseEpoch),
                                )
                            "display.stop" ->
                                JSONObject().put("stopped", true).put("running", runningAfterStop)
                            "display.status" ->
                                JSONObject()
                                    .put("profile", "rose")
                                    .put("supported", true)
                                    .put("installed", true)
                                    .put("running", runningAfterStop)
                                    .put(
                                        "lease",
                                        JSONObject()
                                            .put("holder", releaseHolder)
                                            .put("epoch", statusEpoch),
                                    )
                            else -> error("unexpected $method")
                        }
                    }
                val client = BotScreenClient(origin = origin, authenticatedClient = http, rpc = rpc, profile = "rose")

                // 1. Normal stop while holding control releases own lease with force=false, stops with force=false, reads back.
                val okStop = performNormalDesktopStop(client, iHoldControl = true, activeViewerId = "viewer-me")
                assertTrue(okStop.stopped)
                assertFalse(okStop.requiresForceConfirm)
                assertEquals(listOf("display.lease.release", "display.stop", "display.status"), calls.map { it.first })
                assertFalse(calls[0].second.optBoolean("force", false))
                assertEquals("viewer-me", calls[0].second.getString("viewer_id"))
                assertFalse(calls[1].second.optBoolean("force", false))

                // 2. Successor took over before release -> abort without calling display.stop!
                calls.clear()
                releaseHolder = "human"
                releaseEpoch = 9L
                runningAfterStop = true
                statusEpoch = 9L
                val aborted = performNormalDesktopStop(client, iHoldControl = true, activeViewerId = "viewer-me")
                assertFalse(aborted.stopped)
                assertTrue(aborted.requiresForceConfirm)
                assertEquals(listOf("display.lease.release", "display.status"), calls.map { it.first })
                assertFalse(calls.any { it.first == "display.stop" })

                // 3. Explicit force stop sends force=true and reads back status.
                calls.clear()
                runningAfterStop = false
                releaseHolder = "agent"
                val forced = performForceDesktopStop(client)
                assertTrue(forced.stopped)
                assertEquals(listOf("display.stop", "display.status"), calls.map { it.first })
                assertTrue(calls[0].second.getBoolean("force"))

                // 4. Stream failure releases only own lease with force=false and reads back status.
                calls.clear()
                val verified = releaseOwnLeaseOnStreamFailure(client, "viewer-me")
                assertNotNull(verified)
                assertEquals(listOf("display.lease.release", "display.status"), calls.map { it.first })
                assertFalse(calls[0].second.optBoolean("force", false))
                assertEquals("viewer-me", calls[0].second.getString("viewer_id"))
            }
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }

    @Test
    fun retryAfter429IsolatesChannelsWithoutCollateralBlocking() =
        runBlocking {
            val nowMs = AtomicLong(1_000L)
            val routes = MutableStateFlow(NetworkEnvironment(kind = RouteKind.WIFI, internet = true, validated = true))
            val services = ServiceAvailability(routes = routes, elapsed = nowMs::get)
            val (serverKeys, clientTrust) = newTlsPair()
            val (http, loopback) = testHttpsClient(clientTrust)
            val transcribeHits = AtomicInteger(0)
            val speakHits = AtomicInteger(0)
            val liveStatusHits = AtomicInteger(0)

            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("localhost")
                        .build()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val path = request.path.orEmpty()
                            return when {
                                path.startsWith("/api/audio/transcribe") -> {
                                    if (transcribeHits.incrementAndGet() == 1) {
                                        MockResponse().setResponseCode(429).addHeader("Retry-After", "120")
                                    } else {
                                        MockResponse().setBody("""{"transcript":"recovered"}""")
                                    }
                                }
                                path.startsWith("/api/audio/speak") -> {
                                    speakHits.incrementAndGet()
                                    MockResponse().setBody("""{"data_url":"data:audio/wav;base64,AA=="}""")
                                }
                                path.startsWith("/api/audio/voice-live/status") -> {
                                    if (liveStatusHits.incrementAndGet() == 1) {
                                        MockResponse().setResponseCode(429).addHeader("Retry-After", "120")
                                    } else {
                                        MockResponse().setBody("""{"available":true,"mode":"chained"}""")
                                    }
                                }
                                else -> MockResponse().setResponseCode(404)
                            }
                        }
                    }

                val tempDir = Files.createTempDirectory("hermes-voice-429").toFile()
                val audioFile = File(tempDir, "stt-sample.m4a").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
                val voiceAudio = VoiceAudioClient(origin, http, services = { services })
                val liveVoice = LiveVoiceClient(origin, http, services = { services })
                try {
                    // Transcribe 429+120s blocks manual retry without blocking speak or liveVoice.
                    val first = voiceAudio.transcribeAudioFile("rose", audioFile, keepTempOnFailure = true)
                    assertTrue(first is VoiceTranscribeResult.Failed && first.keepTempForRetry)
                    val blocked = voiceAudio.transcribeAudioFile("rose", audioFile, keepTempOnFailure = true)
                    assertTrue(blocked is VoiceTranscribeResult.Failed)
                    assertEquals(1, transcribeHits.get())

                    val speakRes = voiceAudio.synthesizeSpeech("rose", "你好", tempDir)
                    assertTrue(speakRes is VoiceSpeakResult.AudioReady)
                    assertEquals(1, speakHits.get())

                    // After +120_000ms, transcribe unblocks.
                    nowMs.addAndGet(120_000L)
                    val recovered = voiceAudio.transcribeAudioFile("rose", audioFile, keepTempOnFailure = true)
                    assertTrue(recovered is VoiceTranscribeResult.Transcript && recovered.text == "recovered")
                    assertEquals(2, transcribeHits.get())

                    // Live Voice 429+120s blocks manual retry on liveVoice without blocking display/terminal/chat.
                    val lvErr = runCatching { liveVoice.getLiveStatus("rose") }.exceptionOrNull()
                    assertTrue(lvErr is ApiException && lvErr.httpCode == 429 && lvErr.retryAfterHeader == "120")
                    val lvDeferred = runCatching { liveVoice.getLiveStatus("rose") }.exceptionOrNull()
                    assertTrue(lvDeferred is ServiceReadDeferred)
                    assertEquals(1, liveStatusHits.get())

                    // Display WS 429+120s blocks openObservedSocket & requireStreamReady without blocking terminal.
                    val displayTarget =
                        ServiceTarget(
                            ServiceId.HERMES_WS_DISPLAY,
                            ServiceAction.STREAM,
                            services.instancePath,
                            profile = ServiceScope.of("rose"),
                        )
                    services.begin(displayTarget).failure(ServiceIssue.RATE_LIMITED, 120_000L)
                    val botScreen = BotScreenClient(origin, http, { _, _, _ -> JSONObject() }, profile = "rose", services = services)
                    assertTrue(runCatching { botScreen.requireStreamReady() }.exceptionOrNull() is ServiceReadDeferred)

                    // Terminal WS 429+120s on HOST_TERMINAL is shared across tabs without blocking PROFILE_PTY.
                    val hostTarget =
                        ServiceTarget(
                            ServiceId.HERMES_WS_TERMINAL,
                            ServiceAction.CONNECT,
                            services.instancePath,
                            ServiceScope.of(TerminalChannelMode.HOST_TERMINAL.name),
                            ServiceScope.of("rose"),
                        )
                    val ptyTarget =
                        ServiceTarget(
                            ServiceId.HERMES_WS_TERMINAL,
                            ServiceAction.CONNECT,
                            services.instancePath,
                            ServiceScope.of(TerminalChannelMode.PROFILE_PTY.name),
                            ServiceScope.of("rose"),
                        )
                    services.begin(hostTarget).failure(ServiceIssue.RATE_LIMITED, 120_000L)
                    assertTrue(runCatching { services.requireRead(hostTarget, manual = true) }.exceptionOrNull() is ServiceReadDeferred)
                    services.requireRead(ptyTarget, manual = true) // must not throw
                } finally {
                    tempDir.deleteRecursively()
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun gptLiveWebRtcMuteBeforeActivatePreventsCaptureStartAndProtocolPreservesMuted() =
        runBlocking {
            // 1. LiveVoiceSessionController preserves muted across session establishment and assistant completion.
            val controller = LiveVoiceSessionController()
            val grant =
                LiveVoiceSessionGrant(
                    liveSessionId = "live-1",
                    mode = LiveVoiceChatMode.GPT_LIVE,
                    resolvedEngine = LiveVoiceChatMode.GPT_LIVE,
                )
            controller.beginConnecting()
            controller.setMuted(true)
            controller.onSessionEstablished(grant)
            assertTrue(controller.muted)
            assertEquals(LiveVoiceCallPhase.MUTED, controller.phase)
            controller.onAssistantSpeechChunk("你好", isFinal = true)
            assertTrue(controller.muted)
            assertEquals(LiveVoiceCallPhase.MUTED, controller.phase)
            controller.beginConnecting()
            assertFalse(controller.muted)

            // 2. GptLiveWebRtcTransport honors mute requested before activateAudio(enableCapture = true).
            val backend = MinimalFakeRtcBackend()
            val dcOpen = CompletableDeferred<Unit>()
            val transport =
                GptLiveWebRtcTransport.createForTesting(
                    backend = backend,
                    permissionChecker = GptLivePermissionChecker { true },
                    listener =
                        object : GptLiveWebRtcListener {
                            override fun onDataChannelStateChanged(state: GptLiveDataChannelState) {
                                if (state == GptLiveDataChannelState.OPEN) dcOpen.complete(Unit)
                            }
                        },
                )
            try {
                transport.createOffer()
                transport.applyAnswer("v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n")
                val handles = requireNotNull(backend.handles.get())
                handles.dcState = GptLiveDataChannelState.OPEN
                handles.sink.onDataChannelStateChanged(GptLiveDataChannelState.OPEN)
                withTimeout(3_000L) { dcOpen.await() }

                transport.setMicrophoneMuted(true)
                transport.activateAudio(GptLiveAudioActivation(userInitiated = true, protocolReady = true, enableCapture = true))
                assertTrue(transport.isMicrophoneMuted)
                assertFalse(transport.isAudioCaptureActive)
                assertTrue(transport.isAudioPlaybackActive)
                assertEquals(0, handles.startRecordingCalls.get())

                transport.setMicrophoneMuted(false)
                assertFalse(transport.isMicrophoneMuted)
                assertTrue(transport.isAudioCaptureActive)
                assertEquals(1, handles.startRecordingCalls.get())
            } finally {
                transport.close()
                transport.awaitClosed()
            }
        }

    @Test
    fun coldStartExpiredLoginWithFailingCredentialStoreDeleteStaysLoggedOutTwiceWithZeroSends() =
        runBlocking {
            val origin = "https://synthetic.invalid/".toHttpUrl()
            val networkCalls = AtomicInteger(0)
            val http =
                OkHttpClient
                    .Builder()
                    .addInterceptor {
                        networkCalls.incrementAndGet()
                        error("Cold start must never send network requests on expired login cleanup failure")
                    }.build()
            val expired =
                NativeCredentials(
                    accessToken = "expired-tok",
                    refreshToken = "",
                    expiresAtSeconds = 1L,
                    userId = "u-1",
                    provider = "nous",
                )
            val deleteAttempts = AtomicInteger(0)
            val failingStore =
                object : NativeCredentialStore {
                    override fun read(): NativeCredentials = expired

                    override fun write(credentials: NativeCredentials?) {
                        if (credentials == null) {
                            deleteAttempts.incrementAndGet()
                            throw NativeSignInException("disk commit failed")
                        }
                    }
                }
            try {
                // Two consecutive cold starts both stay logged out with recovery message and zero sends.
                repeat(2) {
                    val auth = HermesNativeAuth(origin, http, failingStore)
                    val (identity, err) = readIdentityForColdStart { auth.account }
                    assertNull(identity)
                    assertEquals("旧登录已过期，本机暂时无法清除旧凭据，请重新登录或切换服务器。", err)
                }
                assertEquals(2, deleteAttempts.get())
                assertEquals(0, networkCalls.get())

                // CancellationException must propagate untouched (never swallowed as recovery error).
                val cancelErr =
                    runCatching {
                        readIdentityForColdStart { throw CancellationException("cancelled") }
                    }.exceptionOrNull()
                assertTrue(cancelErr is CancellationException)
            } finally {
                http.dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun dictationSaveFailurePreservesRecoverableTranscriptWithoutAutoSending() =
        runBlocking {
            Dispatchers.setMain(Dispatchers.Unconfined)
            try {
                val longRecorderText = "保留这段语音转写-" + "A".repeat(320)
                val longLiveText = "实时听写原文-" + "B".repeat(320)
                val states = CopyOnWriteArrayList<VoiceDictationState>()
                val recorder =
                    object : VoiceAudioRecorderBackend {
                        private val tmp = File.createTempFile("voice-fail-", ".m4a").apply { writeBytes(byteArrayOf(1, 2, 3)) }

                        override fun startRecording(): Result<File> = Result.success(tmp)

                        override fun stopRecording(): File? = tmp

                        override fun cancelAndDelete() {
                            tmp.delete()
                        }

                        override fun currentAmplitudeNormalized(): Float = 0.2f
                    }
                val controller =
                    VoiceDictationController(
                        backend = recorder,
                        onStateChanged = { states += it },
                        onDeliverTranscript = { _, _ -> false },
                    )
                assertTrue(controller.startRecording(VoiceOptions(sendFinal = true)))
                val saved = controller.stopAndTranscribe { VoiceTranscribeResult.Transcript(longRecorderText) }
                assertFalse(saved)
                val failed = controller.state as? VoiceDictationState.Failed
                assertNotNull(failed)
                assertEquals("草稿未能保存，请检查手机存储", failed!!.shortReason)
                assertEquals(longRecorderText, failed.recoverableTranscript)

                val allowCommit = AtomicBoolean(true)
                val sendCount = AtomicInteger(0)
                val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs(committed = { allowCommit.get() })
                val store = ComposerDraftStore(prefs)
                val slot = localSessionSlot("rose", "sid-voice", localArchive = false)
                val session =
                    SessionState("voice-s1").apply {
                        botProfile = "rose"
                        sessionId = "sid-voice"
                        bindDraft(store, slot)
                    }
                val chatState =
                    ChatState(store).apply {
                        logged = true
                        queueRestoreReady = true
                        sessions[session.key] = session
                        currentKey = session.key
                    }
                val liveOptions =
                    VoiceOptions(
                        input = VoiceInputMode.Hermes,
                        streamInput = true,
                        sendFinal = true,
                        stopOnSilence = false,
                    )
                val target =
                    VoiceDraftTarget(
                        state = chatState,
                        session = session,
                        profile = "rose",
                        options = liveOptions,
                        onSend = { sendCount.incrementAndGet() },
                        grant = { 1L },
                        available = { true },
                    )
                assertTrue(target.beginCapture())
                allowCommit.set(false)

                val liveStates = CopyOnWriteArrayList<VoiceDictationState>()
                val liveScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
                try {
                    val mic =
                        object : LiveMicrophone {
                            private var sentOnce = false

                            override fun read(): ByteString? {
                                if (sentOnce) return null
                                sentOnce = true
                                return ByteArray(320) { 10 }.toByteString()
                            }

                            override fun captureProblem(): String? = null

                            override fun close() = Unit
                        }
                    val live =
                        LiveVoiceDictation(
                            scope = liveScope,
                            open = { mic },
                            options = liveOptions,
                            current = { target.current() },
                            transferDetailed = { samples, _, _ ->
                                for (ignored in samples) {
                                    // Wait until capture closes the channel before returning final transcript.
                                }
                                VoiceLiveTranscript(longLiveText, truncated = false)
                            },
                            keepAsDraft = target::keepAsDraft,
                            onState = { liveStates += it },
                            onDeliverDetailed = { text, truncated -> target.deliver(text, truncated) },
                            onUnauthorized = {},
                            now = { 0L },
                        )
                    assertTrue(live.start())
                    live.finish()
                    withTimeout(3_000L) {
                        while (liveStates.none { it is VoiceDictationState.Failed }) delay(10L)
                    }
                    assertTrue(target.current())
                    assertEquals(0, sendCount.get())
                    val liveFailed = liveStates.filterIsInstance<VoiceDictationState.Failed>().last()
                    assertEquals("草稿未能保存，请检查手机存储", liveFailed.shortReason)
                    assertEquals(longLiveText, liveFailed.recoverableTranscript)
                } finally {
                    target.cancel()
                    liveScope.cancel()
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @Test
    fun nonGptLiveMuteBeforeStartPreservesMuteAndSendsZeroAudioFramesUntilUnmuted() =
        runBlocking {
            val (serverKeys, clientTrust) = newTlsPair()
            val (http, loopback) = testHttpsClient(clientTrust)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val serverOpened = CompletableDeferred<Unit>()
            val audioFramesReceived = AtomicInteger(0)
            val muteStates = CopyOnWriteArrayList<Boolean>()
            val drainCalls = AtomicInteger(0)
            val wsRef = AtomicReference<WebSocket?>()
            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("localhost")
                        .build()
                val wsUrl =
                    origin
                        .newBuilder()
                        .scheme("https")
                        .encodedPath("/v1/realtime")
                        .build()
                        .toString()
                        .replaceFirst("https://", "wss://")
                server.enqueue(
                    MockResponse().withWebSocketUpgrade(
                        object : WebSocketListener() {
                            override fun onOpen(
                                webSocket: WebSocket,
                                response: Response,
                            ) {
                                wsRef.set(webSocket)
                                serverOpened.complete(Unit)
                            }

                            override fun onMessage(
                                webSocket: WebSocket,
                                text: String,
                            ) {
                                if (text.contains("audio")) audioFramesReceived.incrementAndGet()
                            }

                            override fun onMessage(
                                webSocket: WebSocket,
                                bytes: ByteString,
                            ) {
                                audioFramesReceived.incrementAndGet()
                            }
                        },
                    ),
                )
                val session =
                    LiveVoiceMediaSession(
                        context = null,
                        origin = origin,
                        authenticatedClient = http,
                        captureFactory = { rate ->
                            object : LiveVoiceAudioCapture {
                                override val sampleRate: Int = rate

                                override fun read(): ByteArray = ByteArray(320) { 42 }

                                override fun captureProblem(): String? = null

                                override fun setCaptureMuted(muted: Boolean) {
                                    muteStates.add(muted)
                                }

                                override fun drainQueuedFrames() {
                                    drainCalls.incrementAndGet()
                                }

                                override fun close() = Unit
                            }
                        },
                        playbackFactory = { rate ->
                            object : LiveVoiceAudioPlayback {
                                override val sampleRate: Int = rate

                                override fun write(pcm16: ByteArray): Int = pcm16.size

                                override fun interruptAndFlush() = Unit

                                override fun close() = Unit
                            }
                        },
                        audioRouterFactory = {
                            object : LiveVoiceAudioRouter {
                                override fun acquire(speakerphone: Boolean) = Unit

                                override fun setSpeakerphone(enabled: Boolean) = Unit

                                override fun close() = Unit
                            }
                        },
                        directWebSocketClient = http,
                    )
                try {
                    // User taps mute while awaiting non-GPT-Live session auth response.
                    session.setMuted(true)
                    val grant =
                        LiveVoiceSessionGrant(
                            liveSessionId = "grok-1",
                            mode = LiveVoiceChatMode.GROK_LIVE,
                            resolvedEngine = LiveVoiceChatMode.GROK_LIVE,
                            transportUrl = wsUrl,
                            ephemeralToken = "ephemeral-token",
                        )
                    session.start(grant = grant, profile = "rose", scope = scope)
                    withTimeout(5_000L) { serverOpened.await() }
                    withTimeout(5_000L) {
                        while (!session.state.value.transportConnected) delay(10)
                    }
                    delay(250L)
                    assertTrue(session.state.value.muted)
                    assertEquals(LiveVoiceCallPhase.MUTED, session.state.value.phase)
                    assertTrue(muteStates.contains(true))
                    assertEquals(0, audioFramesReceived.get())

                    // Explicit unmute drains stale frames and resumes audio transmission.
                    session.setMuted(false)
                    withTimeout(5_000L) {
                        while (audioFramesReceived.get() == 0) delay(15)
                    }
                    assertFalse(session.state.value.muted)
                    assertTrue(drainCalls.get() >= 1)
                } finally {
                    session.close()
                    wsRef.get()?.close(1000, "done")
                    scope.cancel()
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun dictationPreservesFullTranscriptBeyond16kPropagatesTruncatedFailsOnErrorAndCancelsInPlace() =
        runBlocking {
            val fullText = "a".repeat(15_999) + "   先别执行"
            val (serverKeys, clientTrust) = newTlsPair()
            val (http, loopback) = testHttpsClient(clientTrust)
            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("localhost")
                        .build()
                val tempDir = Files.createTempDirectory("hermes-dictation-full").toFile()
                val audio = File(tempDir, "stt-1.m4a").apply { writeBytes(byteArrayOf(1, 2, 3)) }
                val client = VoiceAudioClient(origin, http)
                val serverSockets = CopyOnWriteArrayList<WebSocket>()
                try {
                    // 1. Upstream HTTP transcribe (no truncated field) preserves full >16k text and defaults truncated=false.
                    server.enqueue(MockResponse().setBody(JSONObject().put("transcript", fullText).toString()))
                    val okReal = client.transcribeAudioFile("rose", audio, keepTempOnFailure = true)
                    assertTrue(okReal is VoiceTranscribeResult.Transcript)
                    assertEquals(fullText, (okReal as VoiceTranscribeResult.Transcript).text)
                    assertFalse(okReal.truncated)
                    assertTrue(fullText.endsWith("先别执行"))

                    // 1b. Passive compatibility: synthetic truncated=true is parsed without altering text.
                    audio.writeBytes(byteArrayOf(1, 2, 3))
                    server.enqueue(
                        MockResponse().setBody(
                            JSONObject().put("transcript", fullText).put("truncated", true).toString(),
                        ),
                    )
                    val ok = client.transcribeAudioFile("rose", audio, keepTempOnFailure = true)
                    assertTrue(ok is VoiceTranscribeResult.Transcript)
                    assertEquals(fullText, (ok as VoiceTranscribeResult.Transcript).text)
                    assertTrue(ok.truncated)

                    // 2. Non-blank error field fails transcribe cleanly.
                    audio.writeBytes(byteArrayOf(1, 2, 3))
                    server.enqueue(MockResponse().setBody("""{"error":"upstream failed","transcript":"partial"}"""))
                    val err = client.transcribeAudioFile("rose", audio, keepTempOnFailure = true)
                    assertTrue(err is VoiceTranscribeResult.Failed)

                    // 3. appendVoiceTranscriptToDraft preserves original draft and full transcript without truncation.
                    assertEquals(fullText, appendVoiceTranscriptToDraft("", fullText))
                    assertEquals("原有草稿 $fullText", appendVoiceTranscriptToDraft("原有草稿", fullText))

                    // 4. Realtime driveTranscribeLiveDetailed preserves full >16k final transcript & truncated flag.
                    server.enqueue(
                        MockResponse()
                            .setHeader(WS_PROTOCOL_HEADER, GATEWAY_PROTOCOL)
                            .withWebSocketUpgrade(
                                object : WebSocketListener() {
                                    override fun onOpen(
                                        webSocket: WebSocket,
                                        response: Response,
                                    ) {
                                        serverSockets.add(webSocket)
                                    }

                                    override fun onMessage(
                                        webSocket: WebSocket,
                                        text: String,
                                    ) {
                                        if (text.contains("eos")) {
                                            webSocket.send(
                                                JSONObject()
                                                    .put("type", "final")
                                                    .put("transcript", fullText)
                                                    .put("truncated", true)
                                                    .toString(),
                                            )
                                        }
                                    }
                                },
                            ),
                    )
                    val voiceSocket = NativeVoiceSocket(VoiceStreamPath.Input, {})
                    val req =
                        Request
                            .Builder()
                            .url(buildVoiceStreamUrl(origin, VoiceStreamPath.Input, "rose", VoiceStreamPurpose.Conversation))
                            .header(WS_PROTOCOL_HEADER, GATEWAY_PROTOCOL)
                            .build()
                    voiceSocket.dial(http, req)
                    withTimeout(5_000L) { voiceSocket.awaitReady() }
                    val samples = Channel<ByteString>(2)
                    samples.trySend(ByteArray(4) { 1 }.toByteString())
                    samples.close()
                    val detailed = driveTranscribeLiveDetailed(voiceSocket, samples, LIVE_INPUT_RATE) {}
                    assertEquals(fullText, detailed.text)
                    assertTrue(detailed.truncated)
                    voiceSocket.close()

                    // 5. VoiceDictationController cancels in-place while transcribing a temp file, ignores late return,
                    // and fails visibly if draft persistence fails.
                    val deleted = mutableListOf<String>()
                    val recorder = FakeVoiceBackend(File(tempDir, "rec.m4a"))
                    val controller =
                        VoiceDictationController(
                            backend = recorder,
                            deleteFile = { f -> f?.let { deleted.add(it.name) } },
                            fileSizeBytes = { 128L },
                            onDeliverTranscript = { _, _ -> false },
                        )
                    assertTrue(controller.startRecording())
                    assertFalse(controller.stopAndTranscribe { VoiceTranscribeResult.Transcript(fullText) })
                    assertTrue(controller.state is VoiceDictationState.Failed)
                    val saveFailed = controller.state as VoiceDictationState.Failed
                    assertEquals("草稿未能保存，请检查手机存储", saveFailed.shortReason)
                    assertEquals(fullText, saveFailed.recoverableTranscript)

                    val deliveredAfterCancel = AtomicBoolean(false)
                    val lateController =
                        VoiceDictationController(
                            backend = recorder,
                            deleteFile = { f -> f?.let { deleted.add(it.name) } },
                            fileSizeBytes = { 128L },
                            onDeliverTranscript = { _, _ ->
                                deliveredAfterCancel.set(true)
                                true
                            },
                        )
                    val gate = CompletableDeferred<Unit>()
                    assertTrue(lateController.startRecording())
                    val job =
                        launch {
                            lateController.stopAndTranscribe {
                                gate.await()
                                VoiceTranscribeResult.Transcript("late-after-cancel")
                            }
                        }
                    withTimeout(2_000L) {
                        while (lateController.state !is VoiceDictationState.Transcribing) delay(10)
                    }
                    lateController.cancelRecording()
                    gate.complete(Unit)
                    job.join()
                    assertEquals(VoiceDictationState.Idle, lateController.state)
                    assertFalse(deliveredAfterCancel.get())
                    assertTrue(deleted.contains("rec.m4a"))

                    // 6. Upstream WS EOS final without truncated field defaults truncated=false and preserves full text.
                    server.enqueue(
                        MockResponse()
                            .setHeader(WS_PROTOCOL_HEADER, GATEWAY_PROTOCOL)
                            .withWebSocketUpgrade(
                                object : WebSocketListener() {
                                    override fun onOpen(
                                        webSocket: WebSocket,
                                        response: Response,
                                    ) {
                                        serverSockets.add(webSocket)
                                    }

                                    override fun onMessage(
                                        webSocket: WebSocket,
                                        text: String,
                                    ) {
                                        if (text.contains("eos")) {
                                            webSocket.send(
                                                JSONObject()
                                                    .put("type", "final")
                                                    .put("transcript", fullText)
                                                    .toString(),
                                            )
                                        }
                                    }
                                },
                            ),
                    )
                    val voiceSocket2 = NativeVoiceSocket(VoiceStreamPath.Input, {})
                    voiceSocket2.dial(http, req)
                    withTimeout(5_000L) { voiceSocket2.awaitReady() }
                    val samples2 = Channel<ByteString>(2)
                    samples2.trySend(ByteArray(4) { 1 }.toByteString())
                    samples2.close()
                    val detailedNoTrunc = driveTranscribeLiveDetailed(voiceSocket2, samples2, LIVE_INPUT_RATE) {}
                    assertEquals(fullText, detailedNoTrunc.text)
                    assertFalse(detailedNoTrunc.truncated)
                    voiceSocket2.close()
                } finally {
                    serverSockets.forEach { it.close(1000, "done") }
                    delay(150L)
                    tempDir.deleteRecursively()
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun liveVoiceDialGenerationGuardProtectsNewReleaseRefAndBargeInWorksInThinkingAndSpeaking() =
        runBlocking {
            // 1. Call A (real GPT-Live LiveVoiceReleaseHandle) stopped immediately before Call B starts:
            //    A's onEnded fires once and releases only rel-call-A; B's handle stays active and unreleased.
            val offerSdp = "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=dial-gen\r\n"
            val answerSdp = "v=0\r\no=- 2 2 IN IP4 127.0.0.1\r\ns=dial-gen-ans\r\n"
            val routerAcquiredA = CompletableDeferred<Unit>()
            val routerAcquiredB = CompletableDeferred<Unit>()
            val routerCount = AtomicInteger(0)
            val releasedIds = CopyOnWriteArrayList<String>()
            val sessionCounter = AtomicInteger(0)
            val listeners = CopyOnWriteArrayList<GptLiveWebRtcListener>()

            fun newFakeRtc(listener: GptLiveWebRtcListener): GptLiveWebRtcSession =
                object : GptLiveWebRtcSession {
                    override var state: GptLiveTransportState = GptLiveTransportState.IDLE
                    override var connectionState: GptLiveConnectionState = GptLiveConnectionState.NEW
                    override var dataChannelState: GptLiveDataChannelState = GptLiveDataChannelState.CONNECTING
                    override val dataChannelLabel: String = GPT_LIVE_DATA_CHANNEL_LABEL
                    override var isAudioCaptureActive: Boolean = false
                    override var isAudioPlaybackActive: Boolean = false
                    override val isMicrophoneMuted: Boolean = false
                    override var isPlaybackMuted: Boolean = false
                    override val audioDiagnostics: GptLiveAudioDiagnostics = GptLiveAudioDiagnostics()

                    override suspend fun createOffer(): String = offerSdp

                    override suspend fun applyAnswer(answerSdp: String) {
                        state = GptLiveTransportState.ANSWER_APPLIED
                    }

                    override suspend fun activateAudio(activation: GptLiveAudioActivation) = Unit

                    override suspend fun setMicrophoneMuted(muted: Boolean) = Unit

                    override suspend fun setPlaybackMuted(muted: Boolean) = Unit

                    override suspend fun stopAudio() = Unit

                    override fun stopAudioImmediately() = Unit

                    override fun sendText(text: String): Boolean = true

                    override fun sendBinary(bytes: ByteArray): Boolean = false

                    override fun close(reason: String) {
                        state = GptLiveTransportState.CLOSED
                        listener.onClosed(reason)
                    }

                    override suspend fun awaitClosed() = Unit
                }

            MockWebServer().use { server ->
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val path = request.path.orEmpty()
                            return when {
                                path.contains("/status") ->
                                    MockResponse().setBody(
                                        JSONObject()
                                            .put("ok", true)
                                            .put("selected", "gpt-live")
                                            .put("mode", "gpt-live")
                                            .put("available", true)
                                            .put(
                                                "engines",
                                                JSONObject().put(
                                                    "gpt-live",
                                                    JSONObject()
                                                        .put("available", true)
                                                        .put("auth", "nous")
                                                        .put("source", "nous_credits"),
                                                ),
                                            ).toString(),
                                    )
                                path.contains("/release") -> {
                                    val body = StrictJsonReader(request.body.readUtf8()).read() as? JSONObject
                                    releasedIds.add(body?.optString("release_id").orEmpty())
                                    MockResponse().setBody("""{"ok":true,"outcome":"confirmed"}""")
                                }
                                path.contains("/session") -> {
                                    val id = if (sessionCounter.incrementAndGet() == 1) "rel-call-A" else "rel-call-B"
                                    MockResponse().setBody(
                                        JSONObject()
                                            .put("ok", true)
                                            .put("engine", "gpt-live")
                                            .put("transport", JSONObject().put("type", "webrtc").put("sdp", answerSdp))
                                            .put("protocol", "frameless_bidi")
                                            .put("release_id", id)
                                            .toString(),
                                    )
                                }
                                else -> MockResponse().setResponseCode(404)
                            }
                        }
                    }
                server.start()
                val origin = server.url("/")
                val http = OkHttpClient.Builder().build()
                val handshake = LiveVoiceHandshake(LiveVoiceClient(origin, http))
                val owner = LiveVoiceOwnerScope(origin.toString(), "acct-dial", 1L, "rose")
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val session =
                    LiveVoiceMediaSession(
                        context = null,
                        origin = origin,
                        authenticatedClient = http,
                        audioRouterFactory = {
                            val idx = routerCount.incrementAndGet()
                            object : LiveVoiceAudioRouter {
                                override fun acquire(speakerphone: Boolean) {
                                    if (idx == 1) routerAcquiredA.complete(Unit) else routerAcquiredB.complete(Unit)
                                }

                                override fun setSpeakerphone(enabled: Boolean) = Unit

                                override fun close() = Unit
                            }
                        },
                        webRtcSessionFactory = { listener ->
                            listeners.add(listener)
                            newFakeRtc(listener)
                        },
                    )
                try {
                    val snap = handshake.inspectCapabilities(owner, { owner })
                    val plan =
                        handshake.resolveStartPlan(LiveVoiceChatMode.GPT_LIVE, snap, webRtcSupported = true) as LiveVoiceStartPlan.Ready
                    val activeReleaseRef = LiveVoiceActiveReleaseRef()
                    val dialGeneration = AtomicLong(0L)
                    val aEnded = AtomicInteger(0)
                    val bEnded = AtomicInteger(0)
                    val aEndedDeferred = CompletableDeferred<Unit>()
                    val bEndedDeferred = CompletableDeferred<Unit>()
                    val aHandleRef = AtomicReference<LiveVoiceReleaseHandle?>(null)
                    val bHandleRef = AtomicReference<LiveVoiceReleaseHandle?>(null)

                    val dialGenA = dialGeneration.incrementAndGet()
                    val outcomeA =
                        session.openAndStartGptLive(
                            owner = owner,
                            currentOwner = { owner },
                            handshake = handshake,
                            plan = plan,
                            userConfirmedStart = true,
                            scope = scope,
                            onReleaseHandleReady = { handle ->
                                aHandleRef.set(handle)
                                assertTrue(activeReleaseRef.install(dialGenA, handle) { dialGeneration.get() })
                            },
                            onEnded = {
                                aEnded.incrementAndGet()
                                val ownHandle = aHandleRef.getAndSet(null) ?: activeReleaseRef.takeForGeneration(dialGenA)
                                if (ownHandle != null) {
                                    activeReleaseRef.takeIfSame(ownHandle)
                                    runBlocking { ownHandle.releaseOnce(currentOwner = { owner }) }
                                }
                                aEndedDeferred.complete(Unit)
                            },
                        )
                    assertTrue(outcomeA.releaseHandle.applicable)
                    withTimeout(3_000L) { routerAcquiredA.await() }

                    // Hang up A and immediately dial B.
                    val mediaGenA = session.activeGeneration
                    val dialGenB = dialGeneration.incrementAndGet()
                    session.stop("hangup")
                    val outcomeB =
                        session.openAndStartGptLive(
                            owner = owner,
                            currentOwner = { owner },
                            handshake = handshake,
                            plan = plan,
                            userConfirmedStart = true,
                            scope = scope,
                            onReleaseHandleReady = { handle ->
                                bHandleRef.set(handle)
                                assertTrue(activeReleaseRef.install(dialGenB, handle) { dialGeneration.get() })
                            },
                            onEnded = {
                                bEnded.incrementAndGet()
                                val ownHandle = bHandleRef.getAndSet(null) ?: activeReleaseRef.takeForGeneration(dialGenB)
                                if (ownHandle != null) {
                                    activeReleaseRef.takeIfSame(ownHandle)
                                    runBlocking { ownHandle.releaseOnce(currentOwner = { owner }) }
                                }
                                bEndedDeferred.complete(Unit)
                            },
                        )
                    assertTrue(outcomeB.releaseHandle.applicable)
                    withTimeout(3_000L) { routerAcquiredB.await() }
                    withTimeout(3_000L) { aEndedDeferred.await() }
                    assertTrue(session.activeGeneration > mediaGenA)
                    assertEquals(1, aEnded.get())
                    assertEquals(0, bEnded.get())
                    assertSame(outcomeB.releaseHandle, activeReleaseRef.current()?.handle)
                    assertFalse(outcomeB.releaseHandle.alreadyAttempted)
                    assertEquals(listOf("rel-call-A"), releasedIds)

                    // Stopping B ends B once and releases rel-call-B cleanly.
                    session.stop("hangup-b")
                    withTimeout(3_000L) { bEndedDeferred.await() }
                    assertEquals(1, bEnded.get())
                    assertNull(activeReleaseRef.current())
                    assertEquals(listOf("rel-call-A", "rel-call-B"), releasedIds)
                } finally {
                    session.close()
                    scope.cancel()
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }

            // 2. Barge-in during THINKING and SPEAKING stops old reply and lets next utterance continue normally.
            val playbackStops = AtomicInteger(0)
            val cancelSignals = CopyOnWriteArrayList<String>()
            val ctrl =
                LiveVoiceSessionController(
                    onStopPlayback = { playbackStops.incrementAndGet() },
                    onSendBargeInSignal = { cancelSignals.add(it) },
                )
            val grant =
                LiveVoiceSessionGrant(
                    liveSessionId = "live-barge",
                    mode = LiveVoiceChatMode.GPT_LIVE,
                    resolvedEngine = LiveVoiceChatMode.GPT_LIVE,
                    bargeInEnabled = true,
                )
            ctrl.beginConnecting()
            ctrl.onSessionEstablished(grant)

            // THINKING interruption: old reply ignored, next utterance continues.
            ctrl.onUserSpeechFinal("第一个问题")
            assertEquals(LiveVoiceCallPhase.THINKING, ctrl.phase)
            assertTrue(ctrl.triggerBargeIn())
            assertEquals(1, playbackStops.get())
            assertEquals(listOf("live-barge"), cancelSignals)
            assertEquals(LiveVoiceCallPhase.INTERRUPTED_BARGE_IN, ctrl.phase)
            ctrl.onAssistantSpeechChunk("旧回复片段", isFinal = false, responseId = "r-old")
            assertEquals(LiveVoiceCallPhase.INTERRUPTED_BARGE_IN, ctrl.phase)
            ctrl.resumeListeningAfterBargeIn()
            assertEquals(LiveVoiceCallPhase.LISTENING, ctrl.phase)

            // SPEAKING interruption: marks partial interrupted, drops stale r-old chunks, accepts r-new after next turn.
            ctrl.onUserSpeechFinal("第二个问题")
            ctrl.onAssistantSpeechChunk("正在说的旧回复", isFinal = false, responseId = "r-speak-old")
            assertEquals(LiveVoiceCallPhase.SPEAKING, ctrl.phase)
            assertTrue(ctrl.triggerBargeIn())
            assertEquals(2, playbackStops.get())
            assertEquals(2, cancelSignals.size)
            assertTrue(ctrl.wasInterrupted("r-speak-old"))
            assertFalse(ctrl.markAssistantSpeaking("r-speak-old"))
            ctrl.onAssistantSpeechChunk("晚到的旧尾巴", isFinal = true, responseId = "r-speak-old")
            assertEquals(LiveVoiceCallPhase.INTERRUPTED_BARGE_IN, ctrl.phase)
            ctrl.resumeListeningAfterBargeIn()
            ctrl.onUserSpeechFinal("第三个问题")
            assertEquals(LiveVoiceCallPhase.THINKING, ctrl.phase)
            ctrl.onAssistantSpeechChunk("新回复开始", isFinal = false, responseId = "r-new")
            assertEquals(LiveVoiceCallPhase.SPEAKING, ctrl.phase)
            ctrl.onAssistantSpeechChunk("新回复完成", isFinal = true, responseId = "r-new")
            assertEquals(LiveVoiceCallPhase.LISTENING, ctrl.phase)
        }

    @Test
    fun terminalTerminateRemoteRetainsLocalRecordOnFailureAnd4401Or1008ExitImmediately() =
        runBlocking {
            val (serverKeys, clientTrust) = newTlsPair()
            val (http, loopback) = testHttpsClient(clientTrust)
            val clientScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val closeTicketHits = AtomicInteger(0)
            val ptyTicketHits = AtomicInteger(0)
            val failCloseCode = AtomicInteger(4401)
            val serverSockets = CopyOnWriteArrayList<WebSocket>()
            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("localhost")
                        .build()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val path = request.path.orEmpty()
                            return when {
                                path == "/api/status" -> MockResponse().setBody("""{"host_terminal":true}""")
                                path == "/api/webapp/socket-ticket?socket=host-terminal" ->
                                    MockResponse().setBody("""{"ticket":"ht_tok_${closeTicketHits.incrementAndGet()}"}""")
                                path == "/api/auth/ws-ticket" ->
                                    MockResponse().setBody("""{"ticket":"pty_tok_${ptyTicketHits.incrementAndGet()}"}""")
                                path.startsWith("/api/host-terminal") && path.contains("action=close") ->
                                    MockResponse().withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onOpen(
                                                webSocket: WebSocket,
                                                response: Response,
                                            ) {
                                                webSocket.close(failCloseCode.get(), "denied")
                                            }
                                        },
                                    )
                                path.startsWith("/api/host-terminal") ->
                                    MockResponse().withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onOpen(
                                                webSocket: WebSocket,
                                                response: Response,
                                            ) {
                                                serverSockets.add(webSocket)
                                                webSocket.send(
                                                    HOST_TERMINAL_META_PREFIX +
                                                        """{"shell":"zsh","terminalId":"ht-keep","cwd":"/work","reconnected":false}""",
                                                )
                                            }
                                        },
                                    )
                                path.startsWith("/api/pty") ->
                                    MockResponse().withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onOpen(
                                                webSocket: WebSocket,
                                                response: Response,
                                            ) {
                                                webSocket.close(1008, "policy revoked")
                                            }
                                        },
                                    )
                                else -> MockResponse().setResponseCode(404)
                            }
                        }
                    }

                val store = InMemoryTerminalStore()
                val client = TerminalClient(origin = origin, httpClient = http, store = store, scope = clientScope)
                try {
                    // 1. terminateRemoteTerminal hitting 4401 retains local tab & persisted terminalId without retrying.
                    val htTab = client.openTab(mode = TerminalChannelMode.HOST_TERMINAL, profile = "rose")
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .firstOrNull { it.tabId == htTab }
                                ?.terminalId != "ht-keep"
                        ) {
                            delay(15)
                        }
                    }
                    val ticketsBeforeClose = closeTicketHits.get()
                    client.terminateRemoteTerminal(htTab)
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .single { it.tabId == htTab }
                                .connectionState ==
                            TerminalConnectionState.CONNECTING
                        ) {
                            delay(15)
                        }
                    }
                    val kept = client.tabs.value.single { it.tabId == htTab }
                    assertEquals(TerminalConnectionState.DENIED, kept.connectionState)
                    assertEquals("ht-keep", kept.terminalId)
                    assertEquals("ht-keep", store.saved.single { it.tabId == htTab }.terminalId)
                    assertEquals(ticketsBeforeClose + 1, closeTicketHits.get())

                    // 2. Normal PROFILE_PTY closed with 1008 exits CONNECTING to DENIED with zero auto-re-ticket.
                    val ptyTab = client.openTab(mode = TerminalChannelMode.PROFILE_PTY, profile = "rose")
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .firstOrNull { it.tabId == ptyTab }
                                ?.connectionState !=
                            TerminalConnectionState.DENIED
                        ) {
                            delay(15)
                        }
                    }
                    delay(120L)
                    assertEquals(1, ptyTicketHits.get())
                } finally {
                    client.closeAll()
                    serverSockets.forEach { it.close(1000, "done") }
                    delay(150L)
                    clientScope.cancel()
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun terminalBare4410RetainsRecordMatchingClosedDeletesAnd4409PreservesTerminalId() =
        runBlocking {
            val (serverKeys, clientTrust) = newTlsPair()
            val (http, loopback) = testHttpsClient(clientTrust)
            val clientScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val closeAttempt = AtomicInteger(0)
            val ticketHits = AtomicInteger(0)
            val serverSockets = CopyOnWriteArrayList<WebSocket>()
            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("localhost")
                        .build()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val path = request.path.orEmpty()
                            return when {
                                path == "/api/status" -> MockResponse().setBody("""{"host_terminal":true}""")
                                path == "/api/webapp/socket-ticket?socket=host-terminal" ->
                                    MockResponse().setBody("""{"ticket":"ht_tok_${ticketHits.incrementAndGet()}"}""")
                                path.startsWith("/api/host-terminal") && path.contains("action=close") -> {
                                    val attempt = closeAttempt.incrementAndGet()
                                    MockResponse().withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onOpen(
                                                webSocket: WebSocket,
                                                response: Response,
                                            ) {
                                                if (attempt == 1) {
                                                    // Mismatched terminalId closed=true followed by bare 4410 must retain ht-keep.
                                                    webSocket.send(
                                                        HOST_TERMINAL_META_PREFIX +
                                                            """{"shell":"zsh","terminalId":"ht-other","cwd":"/work","closed":true}""",
                                                    )
                                                    webSocket.close(4410, "expired")
                                                } else {
                                                    webSocket.send(
                                                        HOST_TERMINAL_META_PREFIX +
                                                            """{"shell":"zsh","terminalId":"ht-keep","cwd":"/work","closed":true}""",
                                                    )
                                                    webSocket.close(1000, "closed")
                                                }
                                            }
                                        },
                                    )
                                }
                                path.startsWith("/api/host-terminal") ->
                                    MockResponse().withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onOpen(
                                                webSocket: WebSocket,
                                                response: Response,
                                            ) {
                                                serverSockets.add(webSocket)
                                                webSocket.send(
                                                    HOST_TERMINAL_META_PREFIX +
                                                        """{"shell":"zsh","terminalId":"ht-keep","cwd":"/work","reconnected":false}""",
                                                )
                                            }
                                        },
                                    )
                                else -> MockResponse().setResponseCode(404)
                            }
                        }
                    }

                val store = InMemoryTerminalStore()
                val client = TerminalClient(origin = origin, httpClient = http, store = store, scope = clientScope)
                try {
                    val htTab = client.openTab(mode = TerminalChannelMode.HOST_TERMINAL, profile = "rose")
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .firstOrNull { it.tabId == htTab }
                                ?.terminalId != "ht-keep"
                        ) {
                            delay(15)
                        }
                    }
                    // 1. Mismatched closed=true + bare 4410 retains local record & terminalId.
                    client.terminateRemoteTerminal(htTab)
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .single { it.tabId == htTab }
                                .connectionState ==
                            TerminalConnectionState.CONNECTING
                        ) {
                            delay(15)
                        }
                    }
                    val retained = client.tabs.value.single { it.tabId == htTab }
                    assertEquals(TerminalConnectionState.DISCONNECTED, retained.connectionState)
                    assertEquals("ht-keep", retained.terminalId)
                    assertEquals("ht-keep", store.saved.single { it.tabId == htTab }.terminalId)

                    // 2. Matching terminalId + closed=true deletes the local record cleanly.
                    client.terminateRemoteTerminal(htTab)
                    withTimeout(5_000L) {
                        while (client.tabs.value.any { it.tabId == htTab }) delay(15)
                    }
                    assertTrue(store.saved.none { it.tabId == htTab })

                    // 3. Close code 4409 (taken over by another client) preserves terminalId without marking EXITED or retrying.
                    val takeoverTab = client.openTab(mode = TerminalChannelMode.HOST_TERMINAL, profile = "rose")
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .firstOrNull { it.tabId == takeoverTab }
                                ?.terminalId != "ht-keep"
                        ) {
                            delay(15)
                        }
                    }
                    val ticketsBefore4409 = ticketHits.get()
                    serverSockets.last().close(4409, "taken over")
                    withTimeout(5_000L) {
                        while (client.tabs.value
                                .single { it.tabId == takeoverTab }
                                .connectionState ==
                            TerminalConnectionState.CONNECTED
                        ) {
                            delay(15)
                        }
                    }
                    delay(120L)
                    val takenOver = client.tabs.value.single { it.tabId == takeoverTab }
                    assertEquals(TerminalConnectionState.DISCONNECTED, takenOver.connectionState)
                    assertEquals("ht-keep", takenOver.terminalId)
                    assertEquals("ht-keep", store.saved.single { it.tabId == takeoverTab }.terminalId)
                    assertEquals(ticketsBefore4409, ticketHits.get())
                } finally {
                    client.closeAll()
                    serverSockets.forEach { it.close(1000, "done") }
                    delay(150L)
                    clientScope.cancel()
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun buildVoiceStreamUrlIncludesConversationPurposeOnlyForConversationInput() {
        val (serverKeys, _) = newTlsPair()
        MockWebServer().use { server ->
            server.useHttps(serverKeys.sslSocketFactory(), false)
            server.start()
            val origin =
                server
                    .url("/")
                    .newBuilder()
                    .host("localhost")
                    .build()
            val convUrl = buildVoiceStreamUrl(origin, VoiceStreamPath.Input, "rose", VoiceStreamPurpose.Conversation)
            assertEquals("conversation", convUrl.queryParameter("purpose"))
            val dictUrl = buildVoiceStreamUrl(origin, VoiceStreamPath.Input, "rose", VoiceStreamPurpose.Dictation)
            assertNull(dictUrl.queryParameter("purpose"))
        }
    }

    @Test
    fun quickReplyRejectsOverLimitEnforcesA81HoldChecksPreservesOnceAndIssuesReturnToken() =
        runBlocking {
            // 1. #998(1): > MAX_QUICK_REPLY_CHARS is rejected without truncation, nonce consumption, or send.
            val overLimit = "x".repeat(MAX_QUICK_REPLY_CHARS + 1)
            val parsedOver = parseQuickReplyInput(overLimit)
            assertTrue(parsedOver.second)
            val exactLimit = "y".repeat(MAX_QUICK_REPLY_CHARS)
            assertEquals(exactLimit to false, parseQuickReplyInput("$exactLimit   "))

            val nonceStore = QuickReplyNonceStore()
            val nonce = nonceStore.issue("hash-a", "https://example.test/", "rose", "sess-1")
            val target = QuickReplyTarget("hash-a", "https://example.test/", "rose", "sess-1", nonce, "tag", 1)
            val sendCount = AtomicInteger(0)
            val rejectedOver =
                processNotificationQuickReply(
                    target = target,
                    rawReplyText = overLimit,
                    nonceStore = nonceStore,
                    activeScopeProvider = { QuickReplyActiveScope("hash-a", "https://example.test/", true, setOf("rose")) },
                    sender = { _, _, _ -> sendCount.incrementAndGet() },
                )
            assertTrue(rejectedOver is QuickReplyOutcome.Rejected)
            assertEquals(0, sendCount.get())

            // 2. A81 hold checks before prompt.submit.
            assertNotNull(
                quickReplyResumeHoldReason(NativeAttachment("s1", "s1", JSONObject().put("queue_held", true))),
            )
            assertNotNull(
                quickReplyResumeHoldReason(NativeAttachment("s1", "s1", JSONObject().put("queue_held", "bad"))),
            )
            assertNotNull(
                quickReplyResumeHoldReason(NativeAttachment("s1", "s1", JSONObject().put("execution_state", "paused"))),
            )
            assertNotNull(
                quickReplyResumeHoldReason(
                    NativeAttachment("s1", "s1", JSONObject().put("running", true)),
                ),
            )
            assertNotNull(
                quickReplyResumeHoldReason(
                    NativeAttachment(
                        "s1",
                        "s1",
                        JSONObject().put("pending", JSONArray().put(JSONObject().put("status", "unknown"))),
                    ),
                ),
            )
            assertNotNull(
                quickReplyResumeHoldReason(
                    NativeAttachment(
                        "s1",
                        "s1",
                        JSONObject().put("pending", JSONArray().put(JSONObject().put("status", "queued"))),
                    ),
                ),
            )
            assertNotNull(
                quickReplyResumeHoldReason(
                    NativeAttachment(
                        "s1",
                        "s1",
                        JSONObject()
                            .put("execution_generation", 2L)
                            .put(
                                "pending",
                                JSONArray().put(JSONObject().put("status", "started").put("execution_generation", 1L)),
                            ),
                    ),
                ),
            )
            assertNull(
                quickReplyResumeHoldReason(
                    NativeAttachment("s1", "s1", JSONObject().put("queue_held", false).put("execution_generation", 2L)),
                ),
            )

            // 3. Deferred exception preserves draft once and sets routeBackToSession = true.
            val preservedCount = AtomicInteger(0)
            val deferredOutcome =
                processNotificationQuickReply(
                    target = target,
                    rawReplyText = "保留这段话",
                    nonceStore = nonceStore,
                    activeScopeProvider = { QuickReplyActiveScope("hash-a", "https://example.test/", true, setOf("rose")) },
                    sender = { _, _, _ -> throw QuickReplyDeferredToSessionException("原会话排队已暂停，原文已保留在原会话草稿") },
                    onPreserveUnsentText = {
                        preservedCount.incrementAndGet()
                        true
                    },
                )
            assertTrue(deferredOutcome is QuickReplyOutcome.Failed && deferredOutcome.routeBackToSession)
            assertEquals(1, preservedCount.get())

            // 4. 401/403 takes precedence over maybeAccepted.
            val nonce2 = nonceStore.issue("hash-a", "https://example.test/", "rose", "sess-1")
            val target2 = target.copy(nonce = nonce2)
            val authDenied =
                processNotificationQuickReply(
                    target = target2,
                    rawReplyText = "auth test",
                    nonceStore = nonceStore,
                    activeScopeProvider = { QuickReplyActiveScope("hash-a", "https://example.test/", true, setOf("rose")) },
                    sender = { _, _, _ -> throw ApiException("denied", httpCode = 403, maybeAccepted = true) },
                    wasSubmitDispatched = { true },
                )
            assertTrue(authDenied is QuickReplyOutcome.Rejected)

            // 5. QuickReplyReturnStore issues one-shot token and clears on clearAll().
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val returns = QuickReplyReturnStore(prefs)
            val retToken = returns.issue("hash-a", "https://example.test/", "rose", "sess-1")
            val consumed = QuickReplyReturnStore(prefs).consume(retToken)
            assertEquals(QuickReplyReturnRecord("hash-a", "https://example.test/", "rose", "sess-1"), consumed)
            assertNull(returns.consume(retToken))
            val retToken2 = returns.issue("hash-a", "https://example.test/", "rose", "sess-2")
            returns.clearAll()
            assertNull(QuickReplyReturnStore(prefs).consume(retToken2))
        }

    @Test
    fun approvalJobSelectionStorePreservesIsolatesAndFailsClosed() {
        val store = ApprovalJobSelectionStore()
        val jobs =
            listOf(
                ApprovalJobInfo(2, "A", "sA"),
                ApprovalJobInfo(4, "B", "sB"),
                ApprovalJobInfo(6, "C", "sC"),
                ApprovalJobInfo(8, "D", "sD"),
            )
        val part =
            Part.Approval(
                requestId = "apr-1",
                command = "cronjob_manage",
                description = "批量任务",
                choices = listOf("deny", "once"),
                jobs = jobs,
            )
        val ctx = ApprovalReviewContext(accountKey = "acct-1", botProfile = "rose", sessionId = "sess-1", turnId = "turn-1")
        val key = requireNotNull(ApprovalJobSelectionKey.of(ctx, part))

        // Pure read returns defaults without mutating originalSignatures; seedSelection records baseline.
        assertEquals(setOf(2, 4, 6, 8), store.resolveSelection(key, jobs))
        store.seedSelection(key, jobs)
        store.updateSelection(key, jobs, setOf(2, 6, 8))
        assertEquals(setOf(2, 6, 8), store.resolveSelection(key, jobs))

        // Explicit empty selection stays empty.
        store.updateSelection(key, jobs, emptySet())
        assertEquals(emptySet<Int>(), store.resolveSelection(key, jobs))

        // Missing identity fails closed.
        assertNull(ApprovalJobSelectionKey.of(ctx.copy(accountKey = null), part))
        assertNull(ApprovalJobSelectionKey.of(ctx.copy(turnId = ""), part))
        assertEquals(emptySet<Int>(), store.resolveSelection(null, jobs))

        // Different account/bot/session/turn isolated cleanly.
        val otherKey = requireNotNull(ApprovalJobSelectionKey.of(ctx.copy(accountKey = "acct-2"), part))
        assertEquals(setOf(2, 4, 6, 8), store.resolveSelection(otherKey, jobs))

        // Changed job list for same approval fails closed even after clearSelectionForApproval.
        store.clearSelectionForApproval("apr-1")
        val mutatedJobs = jobs + ApprovalJobInfo(10, "E", "sE")
        val mutatedKey = requireNotNull(ApprovalJobSelectionKey.of(ctx, part.copy(jobs = mutatedJobs)))
        assertEquals(emptySet<Int>(), store.resolveSelection(mutatedKey, mutatedJobs))
        store.seedSelection(mutatedKey, mutatedJobs)
        assertEquals(emptySet<Int>(), store.resolveSelection(mutatedKey, mutatedJobs))

        // unrecoverable fails closed.
        store.unrecoverable = true
        assertEquals(emptySet<Int>(), store.resolveSelection(key, jobs))
        store.clearAll()
        assertFalse(store.unrecoverable)
    }

    private class FakeVoiceBackend(
        private val file: File,
    ) : VoiceAudioRecorderBackend {
        override fun startRecording(): Result<File> = Result.success(file)

        override fun stopRecording(): File = file

        override fun cancelAndDelete() = Unit

        override fun currentAmplitudeNormalized(): Float = 0f
    }

    private class MinimalFakeRtcBackend : GptLiveRtcBackend {
        val handles = AtomicReference<MinimalFakeHandles?>()

        override fun createSession(
            config: GptLiveWebRtcConfig,
            eventSink: GptLiveRtcEventSink,
        ): GptLiveRtcSessionHandles = MinimalFakeHandles(config.dataChannelLabel, eventSink).also { handles.set(it) }
    }

    private class MinimalFakeHandles(
        label: String,
        val sink: GptLiveRtcEventSink,
    ) : GptLiveRtcSessionHandles {
        val startRecordingCalls = AtomicInteger(0)

        @Volatile var dcState: GptLiveDataChannelState = GptLiveDataChannelState.CONNECTING
        private var localSdp: String? = null
        override val dataChannel =
            object : GptLiveRtcDataChannelHandle {
                override val label: String = label

                override fun state(): GptLiveDataChannelState = dcState

                override fun bufferedAmount(): Long = 0L

                override fun send(
                    bytes: ByteArray,
                    binary: Boolean,
                ): Boolean = true

                override fun unregisterObserver() = Unit

                override fun close() = Unit

                override fun dispose() = Unit
            }

        override fun createOffer(callback: GptLiveSdpCallback) {
            callback.onCreateSuccess("v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n")
        }

        override fun setLocalDescription(
            sdp: String,
            callback: GptLiveSdpCallback,
        ) {
            localSdp = sdp
            callback.onSetSuccess()
        }

        override fun setRemoteDescription(
            sdp: String,
            callback: GptLiveSdpCallback,
        ) {
            callback.onSetSuccess()
        }

        override fun localDescriptionSdp(): String? = localSdp

        override fun iceGatheringComplete(): Boolean = true

        override fun setAudioRecording(enabled: Boolean) = Unit

        override fun setAudioPlayout(enabled: Boolean) = Unit

        override fun setLocalTrackEnabled(enabled: Boolean) = Unit

        override fun setAdmAudioRecordEnabled(enabled: Boolean) = Unit

        override fun setAdmMicrophoneMute(muted: Boolean) = Unit

        override fun setAdmSpeakerMute(muted: Boolean) = Unit

        override fun requestAdmStartRecording(): Boolean {
            startRecordingCalls.incrementAndGet()
            sink.onAudioRecordStarted()
            return true
        }

        override fun requestAdmStopRecording() = Unit

        override fun muteMicrophoneVolatileOnly() = Unit

        override fun muteSpeakerVolatileOnly() = Unit

        override fun closePeerConnection() = Unit

        override fun disposePeerConnection() = Unit

        override fun disposeLocalAudioTrack() = Unit

        override fun disposeAudioSource() = Unit

        override fun disposePeerConnectionFactory() = Unit

        override fun releaseAudioDeviceModule() = Unit
    }

    @Test
    fun approvalJobSelectionStoreSharesSelectionAcrossTaskSheetAndChatAndFailsClosed() {
        val store = ApprovalJobSelectionStore()
        val jobs =
            listOf(
                ApprovalJobInfo(index = 0, name = "job-a", summary = "run a"),
                ApprovalJobInfo(index = 1, name = "job-b", summary = "run b"),
            )
        val approval =
            Part.Approval(
                requestId = "req-1",
                command = "batch",
                description = "run jobs",
                choices = listOf("once", "deny"),
                jobs = jobs,
            )
        val taskSheetCtx =
            ApprovalReviewContext(
                botName = "Rose",
                botProfile = "rose",
                sessionLabel = "S1",
                sessionId = "sid-1",
                accountKey = "acct-1",
                turnId = "turn-7",
            )
        val chatCtx = taskSheetCtx.copy(botName = "rose")
        val taskKey = ApprovalJobSelectionKey.of(taskSheetCtx, approval)
        val chatKey = ApprovalJobSelectionKey.of(chatCtx, approval)
        assertNotNull(taskKey)
        assertEquals(taskKey, chatKey)
        store.seedSelection(taskKey, jobs)
        store.updateSelection(taskKey, jobs, setOf(1))
        assertEquals(setOf(1), store.resolveSelection(chatKey, jobs))

        // Recovered/claimed Root account keys (e.g. "-recovered") share selection across both surfaces without matching unsuffixed keys.
        val recoveredStore = ApprovalJobSelectionStore()
        val recoveredTaskKey = ApprovalJobSelectionKey.of(taskSheetCtx.copy(accountKey = "acct-1-recovered"), approval)
        val recoveredChatKey = ApprovalJobSelectionKey.of(chatCtx.copy(accountKey = "acct-1-recovered"), approval)
        val unsuffixedKey = ApprovalJobSelectionKey.of(chatCtx.copy(accountKey = "acct-1"), approval)
        assertNotNull(recoveredTaskKey)
        assertEquals(recoveredTaskKey, recoveredChatKey)
        recoveredStore.seedSelection(recoveredTaskKey, jobs)
        recoveredStore.updateSelection(recoveredTaskKey, jobs, setOf(1))
        assertEquals(setOf(1), recoveredStore.resolveSelection(recoveredChatKey, jobs))
        assertEquals(setOf(0, 1), recoveredStore.resolveSelection(unsuffixedKey, jobs))
        assertEquals(setOf(1), recoveredStore.resolveSelection(recoveredTaskKey, jobs))

        // Unrecoverable / missing identity fails closed to empty set (never select-all).
        val missingAccountKey = ApprovalJobSelectionKey.of(chatCtx.copy(accountKey = null), approval)
        assertNull(missingAccountKey)
        assertEquals(emptySet<Int>(), store.resolveSelection(missingAccountKey, jobs))
        assertNull(ApprovalJobSelectionKey.of(chatCtx.copy(turnId = null), approval))
        store.unrecoverable = true
        assertEquals(emptySet<Int>(), store.resolveSelection(chatKey, jobs))
    }

    @Test
    fun absorbPendingExternalDraftsMergesIntoLiveInMemorySessionWithoutOverwritingEdits() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val store = ComposerDraftStore(prefs)
        val slot = localSessionSlot("rose", "sid-qr", localArchive = false)
        val session =
            SessionState("qr-s1").apply {
                botProfile = "rose"
                sessionId = "sid-qr"
                bindDraft(store, slot)
            }
        // Unsaved in-memory edit is preserved when absorbing external quick reply.
        session.composerEditor.setTextAndPlaceCursorAtEnd("正在编辑的草稿")
        assertTrue(store.preserveExternalDraft(slot, "来自通知的回复"))
        assertTrue(session.absorbPendingExternalDrafts(store, slot))
        assertEquals("正在编辑的草稿", session.composerEditor.text.toString())
        assertTrue(session.queue.paused)
        assertEquals(1, session.queue.entries.size)
        assertEquals(
            "来自通知的回复",
            session.queue.entries
                .single()
                .text,
        )
        assertTrue(
            session.queue.entries
                .single()
                .draftOnly,
        )
        assertTrue(
            session.queue.entries
                .single()
                .separateDraft,
        )
        assertTrue(store.readExternalDrafts(slot).isEmpty())

        // Empty composer absorbs single external quick reply directly into input without auto-send.
        val emptySlot = localSessionSlot("rose", "sid-qr-empty", localArchive = false)
        val emptySession =
            SessionState("qr-s2").apply {
                botProfile = "rose"
                sessionId = "sid-qr-empty"
                bindDraft(store, emptySlot)
            }
        assertTrue(store.preserveExternalDraft(emptySlot, "空会话快捷回复"))
        assertTrue(emptySession.absorbPendingExternalDrafts(store, emptySlot))
        assertEquals("空会话快捷回复", emptySession.composerEditor.text.toString())
        assertTrue(emptySession.queue.entries.isEmpty())
        assertTrue(store.readExternalDrafts(emptySlot).isEmpty())

        // awaitingDraftCommit skips absorption and leaves external quick reply intact on disk.
        emptySession.showReturnedDraft(NewChatDraft(ComposerQueue(), "待提交", emptyList()))
        assertTrue(store.preserveExternalDraft(emptySlot, "不能覆盖的回复"))
        assertFalse(emptySession.absorbPendingExternalDrafts(store, emptySlot))
        assertEquals(1, store.readExternalDrafts(emptySlot).size)
        assertEquals("不能覆盖的回复", store.readExternalDrafts(emptySlot).single().text)
    }
}
