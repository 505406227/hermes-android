package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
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
    fun hostTerminalWebsocketConnectsParsesMetadataResizesAndPersistsSession() = runBlocking {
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
            val origin = server.url("/").newBuilder().host("localhost").build()

            val receivedResize = CompletableDeferred<String>()
            val receivedInput = CompletableDeferred<String>()
            val serverSocket = AtomicReference<WebSocket?>()
            val serverClosed = CompletableDeferred<Unit>()

            // 1. Ticket mint response
            server.enqueue(MockResponse().setBody("""{"ticket":"tok_term_123","ttl_seconds":30}"""))
            // 2. WebSocket upgrade for /api/host-terminal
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
                    while (client.tabs.value.firstOrNull()?.cwd != "/workspace/demo" ||
                        client.tabs.value.firstOrNull()?.lines?.any { it.plainText.contains("hello") } != true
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
                assertEquals(listOf("ls -la"), client.tabs.value.single().commandHistory)

                // Verify ticket request + upgrade protocol header
                val ticketReq = server.takeRequest()
                assertEquals("/api/auth/ws-ticket", ticketReq.path)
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
    fun historyCyclingStepsUpAndDownCleanlyAnd4410ClearsPersistedTerminalId() = runBlocking {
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
            val origin = server.url("/").newBuilder().host("localhost").build()
            val serverClosed = CompletableDeferred<Unit>()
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
                    while (client.tabs.value.firstOrNull()?.connectionState != TerminalConnectionState.EXPIRED) {
                        delay(20)
                    }
                }
                assertEquals(null, client.tabs.value.single().terminalId)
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
}
