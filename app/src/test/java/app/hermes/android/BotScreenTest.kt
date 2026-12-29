package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

class BotScreenTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun displayRpcsHandleStatusObserveLeaseThumbnailAndEvents() =
        runBlocking {
            val mintedViewer = "viewer-secret-token-42"
            val mintedHash = botScreenViewerHash(mintedViewer)
            assertEquals(12, mintedHash.length)

            val calls = mutableListOf<Pair<String, JSONObject>>()
            val rpc =
                BotScreenRpcCaller { method, params, beforeSend ->
                    beforeSend()
                    calls += method to params
                    when (method) {
                        "display.status", "display.start" ->
                            JSONObject(
                                """
                                {
                                  "profile": "work",
                                  "profile_key": "/home/user/.hermes/profiles/work",
                                  "supported": true,
                                  "installed": true,
                                  "missing": [],
                                  "running": ${method == "display.start"},
                                  "pid": 4321,
                                  "display": ":20",
                                  "geometry": "1280x720",
                                  "placement": "gateway",
                                  "lease": {"holder": "agent", "viewer_hash": null, "epoch": 1}
                                }
                                """.trimIndent(),
                            )
                        "display.observe" ->
                            JSONObject(
                                """
                                {
                                  "ticket": "single-use-secret-ticket",
                                  "path": "/api/display/ws",
                                  "viewer_id": "$mintedViewer",
                                  "profile": "work",
                                  "supported": true,
                                  "installed": true,
                                  "running": true,
                                  "geometry": "1280x720",
                                  "lease": {"holder": "agent", "viewer_hash": null, "epoch": 1}
                                }
                                """.trimIndent(),
                            )
                        "display.lease.acquire" ->
                            JSONObject(
                                """
                                {
                                  "lease": {
                                    "holder": "human",
                                    "viewer_hash": "$mintedHash",
                                    "since": 1700000000.0,
                                    "reason": "mobile-takeover",
                                    "epoch": 2
                                  }
                                }
                                """.trimIndent(),
                            )
                        "display.thumbnail" ->
                            JSONObject(
                                """{"data_url": null, "suppressed": "human_has_control"}""",
                            )
                        "display.lease.release" ->
                            JSONObject(
                                """{"lease": {"holder": "agent", "viewer_hash": null, "epoch": 3}}""",
                            )
                        "display.stop" ->
                            JSONObject(
                                """
                                {
                                  "profile": "work",
                                  "supported": true,
                                  "installed": true,
                                  "running": false,
                                  "stopped": true,
                                  "lease": {"holder": "agent", "viewer_hash": null, "epoch": 4}
                                }
                                """.trimIndent(),
                            )
                        "display.install" ->
                            JSONObject(
                                """{"started": true, "command": "sudo apt-get install ...", "profile_key": "k1"}""",
                            )
                        else -> error("unexpected method $method")
                    }
                }

            val client = BotScreenClient(server.url("/"), OkHttpClient(), rpc, profile = "work")
            val initial = client.fetchStatus()
            assertTrue(initial.supported && initial.installed && !initial.running)
            assertEquals(1280 to 720, initial.dimensions)

            val started = client.startDesktop()
            assertTrue(started.running)

            val grant = client.observe()
            assertEquals("/api/display/ws", grant.path)
            assertFalse(grant.toString().contains("single-use-secret-ticket"))
            assertFalse(grant.toString().contains(mintedViewer))

            val acquired = client.acquireLease(grant.viewerId)
            assertTrue(acquired.humanHasControl)
            assertTrue(acquired.isHeldByViewer(grant.viewerId))
            assertFalse(acquired.isHeldByAnotherHuman(grant.viewerId))
            assertTrue(acquired.isHeldByAnotherHuman("other-viewer"))

            val thumb = client.fetchThumbnail()
            assertTrue(thumb.suppressedByHumanControl)
            assertNull(thumb.decodeImageBytes())

            val released = client.releaseLease(grant.viewerId)
            assertFalse(released.humanHasControl)

            val stopped = client.stopDesktop(force = true)
            assertTrue(stopped.stopped)
            assertFalse(stopped.status.running)

            val install = client.installDesktop()
            assertTrue(install.started)
            assertEquals("k1", install.profileKey)

            assertEquals(
                listOf(
                    "display.status",
                    "display.start",
                    "display.observe",
                    "display.lease.acquire",
                    "display.thumbnail",
                    "display.lease.release",
                    "display.stop",
                    "display.install",
                ),
                calls.map { it.first },
            )
            assertTrue(calls.all { it.second.optString("profile") == "work" })

            val leaseEvent =
                parseBotScreenLeaseEvent(
                    JSONObject("""{"profile_key":"k1","lease":{"holder":"human","viewer_hash":"$mintedHash","epoch":5}}"""),
                )
            assertEquals("k1", leaseEvent.profileKey)
            assertTrue(leaseEvent.lease.isHeldByViewer(mintedViewer))
            val logEvent = parseBotScreenInstallLogEvent(JSONObject("""{"profile_key":"k1","line":"installing"}"""))
            assertEquals("installing", logEvent.line)
            val doneEvent = parseBotScreenInstallDoneEvent(JSONObject("""{"profile_key":"k1","code":0}"""))
            assertEquals(0, doneEvent.exitCode)
        }

    @Test
    fun streamCompletesRfb38HandshakeDecodesRawAndCopyRectGatesInputByLeaseAndMapsEvictionCloseCode() =
        runBlocking {
            val pointerReceived = CompletableDeferred<ByteString>()
            val handshakeReady = CompletableDeferred<Triple<Int, Int, String>>()
            val frameDecoded = CompletableDeferred<RfbFramebufferSnapshot>()
            val clientClosed = CompletableDeferred<Pair<Int, BotScreenCloseReason>>()
            val connected = CompletableDeferred<Unit>()

            server.enqueue(
                MockResponse().withWebSocketUpgrade(
                    object : WebSocketListener() {
                        private var step = 0

                        override fun onOpen(
                            webSocket: WebSocket,
                            response: Response,
                        ) {
                            webSocket.send("RFB 003.008\n".encodeUtf8())
                        }

                        override fun onMessage(
                            webSocket: WebSocket,
                            bytes: ByteString,
                        ) {
                            when (step) {
                                0 -> {
                                    assertEquals("RFB 003.008\n", bytes.utf8())
                                    step = 1
                                    // SecurityTypes: count=1, type=1 (None)
                                    webSocket.send(ByteString.of(1, 1))
                                }
                                1 -> {
                                    assertEquals(ByteString.of(1), bytes)
                                    step = 2
                                    // SecurityResult: 0 (OK)
                                    webSocket.send(ByteString.of(0, 0, 0, 0))
                                }
                                2 -> {
                                    assertEquals(ByteString.of(1), bytes) // ClientInit shared=1
                                    step = 3
                                    // ServerInit: 4x2 framebuffer, 16-byte PF, name="Bot"
                                    val name = "Bot".encodeToByteArray()
                                    val init = ByteArray(24 + name.size)
                                    init[1] = 4 // width = 4
                                    init[3] = 2 // height = 2
                                    init[23] = name.size.toByte()
                                    System.arraycopy(name, 0, init, 24, name.size)
                                    webSocket.send(ByteString.of(*init))
                                }
                                else -> {
                                    val msgType = bytes[0].toInt() and 0xFF
                                    if (msgType == 3 && !frameDecoded.isCompleted) {
                                        // Send FramebufferUpdate with 2 rects: Raw 2x1 at (0,0) [red, blue] + CopyRect 2x1 from (0,0) to (2,1).
                                        val update =
                                            byteArrayOf(0, 0, 0, 2) + // FramebufferUpdate, numRects = 2
                                                // Rect 1: Raw x=0,y=0,w=2,h=1,enc=0
                                                byteArrayOf(0, 0, 0, 0, 0, 2, 0, 1, 0, 0, 0, 0) +
                                                // Pixel (0,0): BGRA red -> B=0, G=0, R=255, X=0
                                                byteArrayOf(0, 0, 255.toByte(), 0) +
                                                // Pixel (1,0): BGRA blue -> B=255, G=0, R=0, X=0
                                                byteArrayOf(255.toByte(), 0, 0, 0) +
                                                // Rect 2: CopyRect x=2,y=1,w=2,h=1,enc=1, srcX=0, srcY=0
                                                byteArrayOf(0, 2, 0, 1, 0, 2, 0, 1, 0, 0, 0, 1) +
                                                byteArrayOf(0, 0, 0, 0)
                                        webSocket.send(ByteString.of(*update))
                                    } else if (msgType == 5) {
                                        pointerReceived.complete(bytes)
                                        webSocket.close(BOT_SCREEN_CLOSE_CONTROL_TAKEN, "control-taken")
                                    }
                                }
                            }
                        }
                    },
                ),
            )

            val holdingLease = AtomicBoolean(false)
            val client = BotScreenClient(server.url("/"), OkHttpClient(), { _, _, _ -> JSONObject() })
            val grant =
                BotScreenObserveGrant(
                    ticket = "tkt-999",
                    path = "/api/display/ws",
                    viewerId = "v1",
                    status = BotDesktopStatus(running = true),
                )
            val stream =
                client.openStream(
                    grant = grant,
                    canSendInput = { holdingLease.get() },
                    callbacks =
                        object : BotScreenStreamCallbacks {
                            override fun onConnected() {
                                connected.complete(Unit)
                            }

                            override fun onHandshakeReady(
                                width: Int,
                                height: Int,
                                desktopName: String,
                            ) {
                                handshakeReady.complete(Triple(width, height, desktopName))
                            }

                            override fun onFramebuffer(snapshot: RfbFramebufferSnapshot) {
                                frameDecoded.complete(snapshot)
                            }

                            override fun onClosed(
                                code: Int,
                                reason: BotScreenCloseReason,
                                detail: String,
                            ) {
                                clientClosed.complete(code to reason)
                            }
                        },
                )

            withTimeout(5_000L) {
                connected.await()
                assertEquals(Triple(4, 2, "Bot"), handshakeReady.await())
                assertTrue(stream.isHandshakeComplete)

                val fb = frameDecoded.await()
                assertEquals(4, fb.width)
                assertEquals(2, fb.height)
                assertEquals(0xFFFF0000.toInt(), fb.argbPixels[0]) // (0,0) red
                assertEquals(0xFF0000FF.toInt(), fb.argbPixels[1]) // (1,0) blue
                assertEquals(0xFFFF0000.toInt(), fb.argbPixels[4 + 2]) // (2,1) copied red
                assertEquals(0xFF0000FF.toInt(), fb.argbPixels[4 + 3]) // (3,1) copied blue

                // Input is blocked while viewer does not hold the lease.
                assertFalse(stream.sendPointer(1, 100, 200))
                assertFalse(stream.sendKeyTap(RFB_KEYSYM_RETURN))

                holdingLease.set(true)
                assertTrue(stream.sendPointer(1, 320, 240))
                assertEquals(encodeRfbPointerEvent(1, 320, 240), pointerReceived.await())

                val (code, reason) = clientClosed.await()
                assertEquals(BOT_SCREEN_CLOSE_CONTROL_TAKEN, code)
                assertEquals(BotScreenCloseReason.CONTROL_TAKEN, reason)
                assertTrue(reason.shouldDropToWatch)
            }
            val upgradeRequest = server.takeRequest()
            assertEquals("/api/display/ws?display_ticket=tkt-999", upgradeRequest.path)
        }

    @Test
    fun rfbProtocolHandlesChunkedHandshakeDesktopSizeAndPreHandshakeInputGate() {
        val protocol = RfbClientProtocol()
        val sent = mutableListOf<ByteString>()
        // Feed version split across 2 chunks.
        assertTrue(protocol.feed("RFB 003.".encodeToByteArray()) { sent += it }.isEmpty())
        assertTrue(protocol.feed("008\n".encodeToByteArray()) { sent += it }.isEmpty())
        assertEquals("RFB 003.008\n", sent.single().utf8())
        assertFalse(protocol.handshakeComplete)

        // SecurityTypes None -> SecurityResult OK -> ServerInit 2x2
        protocol.feed(byteArrayOf(1, 1)) { sent += it }
        protocol.feed(byteArrayOf(0, 0, 0, 0)) { sent += it }
        val init = ByteArray(24)
        init[1] = 2
        init[3] = 2
        val ready = protocol.feed(init) { sent += it }
        assertTrue(protocol.handshakeComplete)
        assertTrue(ready.single() is RfbProtocolOutput.HandshakeReady)

        // DesktopSize pseudo-encoding (-223) resizes to 8x6 and requests a full non-incremental repaint.
        val sentBeforeResize = sent.size
        val resize =
            byteArrayOf(0, 0, 0, 1) +
                byteArrayOf(0, 0, 0, 0, 0, 8, 0, 6) +
                byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x21)
        val resized = protocol.feed(resize) { sent += it }
        val snap = (resized.single() as RfbProtocolOutput.FrameUpdated).snapshot
        assertEquals(8, snap.width)
        assertEquals(6, snap.height)
        val repaintReq = sent.drop(sentBeforeResize).single()
        assertEquals(3.toByte(), repaintReq[0])
        assertEquals(0.toByte(), repaintReq[1]) // incremental = false after resize
        assertEquals(8.toByte(), repaintReq[7])
        assertEquals(6.toByte(), repaintReq[9])

        // ServerCutText with 0x80000000 (Int.MIN_VALUE) must fail safely instead of overflowing abs().
        val cutTextMinInt =
            byteArrayOf(3, 0, 0, 0) +
                byteArrayOf(0x80.toByte(), 0, 0, 0)
        val cutError = protocol.feed(cutTextMinInt) { sent += it }
        assertTrue(cutError.single() is RfbProtocolOutput.ProtocolError)
    }

    @Test
    fun viewportCoordinatesRfbPacketsCloseCodesAndThumbnailDecodeAreAccurate() {
        val vp = BotScreenViewportState()
        // 1280x720 fitted inside 640x720 -> content rect is 640x360 centered vertically at y=[180..540].
        assertNull(vp.mapViewPointToRemote(100f, 50f, 640f, 720f, 1280, 720))
        val center = vp.mapViewPointToRemote(320f, 360f, 640f, 720f, 1280, 720)
        assertNotNull(center)
        assertEquals(640 to 360, center)

        val zoomed = vp.withTransform(zoomDelta = 2f, panX = 5000f, panY = -5000f, viewWidth = 640f, viewHeight = 360f)
        assertEquals(2f, zoomed.scale, 0.001f)
        assertEquals(320f, zoomed.offsetX, 0.001f)
        assertEquals(-180f, zoomed.offsetY, 0.001f)

        val keyDown = encodeRfbKeyEvent(down = true, keysym = RFB_KEYSYM_ESCAPE)
        assertEquals(8, keyDown.size)
        assertEquals(4.toByte(), keyDown[0])
        assertEquals(1.toByte(), keyDown[1])
        assertEquals(0xFF.toByte(), keyDown[6])
        assertEquals(0x1B.toByte(), keyDown[7])

        assertEquals(BotScreenCloseReason.DESKTOP_GONE, BotScreenCloseReason.fromCloseCode(BOT_SCREEN_CLOSE_DESKTOP_GONE))
        assertEquals(BotScreenCloseReason.TICKET_INVALID_OR_SIGNED_OUT, BotScreenCloseReason.fromCloseCode(BOT_SCREEN_CLOSE_BAD_TICKET))
        assertEquals(BotScreenCloseReason.ORIGIN_NOT_ALLOWED, BotScreenCloseReason.fromCloseCode(BOT_SCREEN_CLOSE_NOT_ALLOWED))
        assertEquals(BotScreenCloseReason.PROTOCOL_ERROR, BotScreenCloseReason.fromCloseCode(BOT_SCREEN_CLOSE_PROTOCOL))
        assertEquals(BotScreenCloseReason.VIEWER_CLOSED, BotScreenCloseReason.fromCloseCode(1000))
        assertEquals(BotScreenCloseReason.LINK_DROPPED, BotScreenCloseReason.fromCloseCode(1006))

        val payload = byteArrayOf(1, 2, 3, 4)
        val encoded = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(payload)
        assertTrue(BotScreenThumbnail(encoded).decodeImageBytes()!!.contentEquals(payload))
        assertNull(BotScreenThumbnail("data:text/html;base64,AAAA").decodeImageBytes())

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                BotScreenClient(server.url("/"), OkHttpClient(), { _, _, _ -> JSONObject() }).acquireLease("   ")
            }
        }
    }

    @Test
    fun rfbBufferFailsClosedAboveCapAndStreamFailureIsMutuallyExclusiveWithClose() {
        val protocol = RfbClientProtocol()
        val oversize = ByteArray(MAX_RFB_BUFFER_BYTES + 1)
        val events = protocol.feed(oversize) {}
        assertTrue(events.any { it is RfbProtocolOutput.ProtocolError })
        assertTrue(protocol.feed(byteArrayOf(1, 2, 3)) {}.isEmpty())

        val failureCount = AtomicBoolean(false)
        val closedCount = AtomicBoolean(false)
        val done = CompletableDeferred<Unit>()
        val client = BotScreenClient(server.url("/"), OkHttpClient(), { _, _, _ -> JSONObject() })
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        val grant =
            BotScreenObserveGrant(
                ticket = "tk-1",
                path = "/api/display/ws",
                viewerId = "vw-1",
                status = BotDesktopStatus(supported = true, installed = true, running = true),
            )
        val session =
            client.openStream(
                grant = grant,
                canSendInput = { false },
                callbacks =
                    object : BotScreenStreamCallbacks {
                        override fun onClosed(
                            code: Int,
                            reason: BotScreenCloseReason,
                            detail: String,
                        ) {
                            closedCount.set(true)
                            done.complete(Unit)
                        }

                        override fun onFailure(message: String) {
                            assertTrue(failureCount.compareAndSet(false, true))
                            done.complete(Unit)
                        }
                    },
            )
        runBlocking { withTimeout(5_000L) { done.await() } }
        session.close()
        assertTrue(failureCount.get())
        assertFalse(closedCount.get())
    }
}
