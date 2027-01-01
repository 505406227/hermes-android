package app.hermes.android

import app.hermes.android.gateway.ModelRelay
import app.hermes.android.gateway.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.ByteString
import okio.buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.reflect.KClass

class NetworkUnificationBatch3B1Test {
    @Test(timeout = 15_000L)
    fun serviceTransportAwaitResponseCancelsHeaderWaitMidBodyClosesLateAndUnwrapsGuard() =
        runBlocking {
            MockWebServer().use { server ->
                val headerEntered = CountDownLatch(1)
                val releaseHeader = CountDownLatch(1)
                val bodyReadEntered = CountDownLatch(1)
                val bodyClosed = AtomicBoolean(false)
                val latePublished = AtomicBoolean(false)
                val lateBodyClosed = AtomicBoolean(false)
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when (request.path) {
                                "/hang" -> {
                                    headerEntered.countDown()
                                    releaseHeader.await(10, TimeUnit.SECONDS)
                                    MockResponse().setBody("late-body")
                                }
                                "/slow-body" -> MockResponse().setBody("partial-body")
                                else -> MockResponse().setBody("ok")
                            }
                    }
                server.start()
                val client = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
                try {
                    // 1. Cancel while waiting for headers: underlying Call becomes canceled.
                    val headerCall = client.newCall(Request.Builder().url(server.url("/hang")).build())
                    val job =
                        launch(Dispatchers.IO) {
                            headerCall.awaitResponse { resp ->
                                latePublished.set(true)
                                resp.body.string()
                            }
                        }
                    assertTrue(headerEntered.await(5, TimeUnit.SECONDS))
                    job.cancel(CancellationException("leave page"))
                    job.join()
                    assertTrue(headerCall.isCanceled())
                    assertFalse(latePublished.get())
                    releaseHeader.countDown()

                    // 2. Cancel while blocked reading body after 200 OK headers: Call canceled and ResponseBody closed.
                    val releaseBodyRead = CountDownLatch(1)
                    val slowBodyClient =
                        client
                            .newBuilder()
                            .addNetworkInterceptor { chain ->
                                val res = chain.proceed(chain.request())
                                val delegate = res.body
                                val blockingSource =
                                    object : okio.ForwardingSource(delegate.source()) {
                                        override fun read(
                                            sink: okio.Buffer,
                                            byteCount: Long,
                                        ): Long {
                                            bodyReadEntered.countDown()
                                            releaseBodyRead.await(5, TimeUnit.SECONDS)
                                            return -1L
                                        }

                                        override fun close() {
                                            bodyClosed.set(true)
                                            super.close()
                                        }
                                    }
                                res
                                    .newBuilder()
                                    .body(
                                        object : okhttp3.ResponseBody() {
                                            override fun contentType() = delegate.contentType()

                                            override fun contentLength() = delegate.contentLength()

                                            override fun source() = blockingSource.buffer()

                                            override fun close() {
                                                bodyClosed.set(true)
                                                delegate.close()
                                            }
                                        },
                                    ).build()
                            }.build()
                    val bodyCall = slowBodyClient.newCall(Request.Builder().url(server.url("/slow-body")).build())
                    val bodyJob =
                        launch(Dispatchers.IO) {
                            bodyCall.awaitResponse { resp -> resp.body.string() }
                        }
                    assertTrue(bodyReadEntered.await(5, TimeUnit.SECONDS))
                    bodyJob.cancel(CancellationException("abort mid-body"))
                    bodyJob.join()
                    assertTrue(bodyCall.isCanceled())
                    releaseBodyRead.countDown()
                    val bodyCloseDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (!bodyClosed.get() && System.nanoTime() < bodyCloseDeadline) Thread.sleep(10L)
                    assertTrue(bodyClosed.get())

                    // 3. Late response delivered after cancellation closes its ResponseBody without publishing.
                    val enqueued = CountDownLatch(1)
                    val releaseLate = CountDownLatch(1)
                    val lateCall =
                        object : okhttp3.Call {
                            private val canceled = AtomicBoolean(false)

                            override fun request(): Request = Request.Builder().url(server.url("/ok")).build()

                            override fun execute(): Response = error("unused")

                            override fun enqueue(responseCallback: okhttp3.Callback) {
                                enqueued.countDown()
                                val fakeRes =
                                    Response
                                        .Builder()
                                        .request(request())
                                        .protocol(Protocol.HTTP_1_1)
                                        .code(200)
                                        .message("OK")
                                        .body(
                                            object : okhttp3.ResponseBody() {
                                                override fun contentType() = "text/plain".toMediaType()

                                                override fun contentLength() = 2L

                                                override fun source() = okio.Buffer().writeUtf8("ok")

                                                override fun close() {
                                                    lateBodyClosed.set(true)
                                                }
                                            },
                                        ).build()
                                Thread {
                                    releaseLate.await(5, TimeUnit.SECONDS)
                                    responseCallback.onResponse(this, fakeRes)
                                }.start()
                            }

                            override fun cancel() {
                                canceled.set(true)
                            }

                            override fun isExecuted(): Boolean = true

                            override fun isCanceled(): Boolean = canceled.get()

                            override fun timeout(): okio.Timeout = okio.Timeout.NONE

                            override fun clone(): okhttp3.Call = this

                            override fun addEventListener(eventListener: EventListener) = Unit

                            override fun <T : Any> tag(type: KClass<T>): T? = null

                            override fun <T> tag(type: Class<out T>): T? = null

                            override fun <T : Any> tag(
                                type: KClass<T>,
                                computeIfAbsent: () -> T,
                            ): T = computeIfAbsent()

                            override fun <T : Any> tag(
                                type: Class<T>,
                                computeIfAbsent: () -> T,
                            ): T = computeIfAbsent()
                        }
                    val lateJob =
                        launch(Dispatchers.IO) {
                            lateCall.awaitResponse { resp ->
                                latePublished.set(true)
                                resp.body.string()
                            }
                        }
                    assertTrue(enqueued.await(5, TimeUnit.SECONDS))
                    lateJob.cancel(CancellationException("cancel before late onResponse"))
                    lateJob.join()
                    releaseLate.countDown()
                    val closeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (!lateBodyClosed.get() && System.nanoTime() < closeDeadline) Thread.sleep(10L)
                    assertTrue(lateBodyClosed.get())
                    assertFalse(latePublished.get())

                    // 4. NativeWriteGuardAbortedException is unwrapped verbatim (never masked as IOException).
                    val guardClient =
                        OkHttpClient
                            .Builder()
                            .addInterceptor { chain ->
                                verifyNativeWriteGuard(chain.request())
                                chain.proceed(chain.request())
                            }.build()
                    val sentinel = ApiException("revoked-before-wire", httpCode = 403, maybeAccepted = false)
                    val guardedReq =
                        Request
                            .Builder()
                            .url(server.url("/ok"))
                            .tag(NativeWriteGuard::class.java, NativeWriteGuard { throw sentinel })
                            .build()
                    var caught: Throwable? = null
                    try {
                        guardClient.newCall(guardedReq).awaitResponse { it.body.string() }
                    } catch (err: Throwable) {
                        caught = err
                    }
                    assertTrue(caught === sentinel)
                    assertEquals(2, server.requestCount)
                } finally {
                    releaseHeader.countDown()
                    client.dispatcher.executorService.shutdown()
                    client.connectionPool.evictAll()
                }
            }
        }

    @Test(timeout = 15_000L)
    fun nativeGatewaySocketPostBeforeSendCancelZeroFramesBackpressureAndProbeIsolation() =
        runBlocking {
            val services = ServiceAvailability(local = false)
            val sentMethods = CopyOnWriteArrayList<String>()
            val queueSizeBytes = AtomicLong(0L)
            lateinit var socket: NativeGatewaySocket
            val handshakeRequest = Request.Builder().url("https://hermes.invalid/api/ws").build()
            val fakeWs =
                object : WebSocket {
                    override fun request(): Request = handshakeRequest

                    override fun queueSize(): Long = queueSizeBytes.get()

                    override fun send(bytes: ByteString): Boolean = false

                    override fun close(
                        code: Int,
                        reason: String?,
                    ): Boolean = true

                    override fun cancel() = Unit

                    override fun send(text: String): Boolean {
                        val req = JSONObject(text)
                        val method = req.getString("method")
                        sentMethods += method
                        val id = req.get("id")
                        when (method) {
                            "session.resume" ->
                                socket.onMessage(
                                    this,
                                    JSONObject()
                                        .put("jsonrpc", "2.0")
                                        .put("id", id)
                                        .put(
                                            "result",
                                            JSONObject()
                                                .put("session_id", "s1")
                                                .put("stored_session_id", "s1")
                                                .put("replay_epoch", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
                                                .put("last_sequence", 1),
                                        ).toString(),
                                )
                            "ping" ->
                                socket.onMessage(
                                    this,
                                    JSONObject()
                                        .put("jsonrpc", "2.0")
                                        .put("id", id)
                                        .put("result", JSONObject().put("ok", true))
                                        .toString(),
                                )
                        }
                        return true
                    }
                }
            socket =
                NativeGatewaySocket(
                    rpcTimeoutMillis = 5_000L,
                    profile = "dev",
                    accountIdentity = "acct-1",
                    services = services,
                )
            socket.connecting()
            socket.onOpen(
                fakeWs,
                Response
                    .Builder()
                    .request(handshakeRequest)
                    .protocol(Protocol.HTTP_1_1)
                    .code(101)
                    .message("Switching Protocols")
                    .header(WS_PROTOCOL_HEADER, GATEWAY_PROTOCOL)
                    .build(),
            )
            socket.onMessage(
                fakeWs,
                """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""",
            )
            socket.awaitReady()

            val handleA = socket.acquire(receivePrompts = false)
            val handleB = socket.acquire(receivePrompts = false)

            // 1. Probe failure on the same profile must NOT poison the pooled socket target.
            val probeSocket =
                NativeGatewaySocket(
                    rpcTimeoutMillis = 2_000L,
                    profile = "dev",
                    accountIdentity = "acct-1",
                    services = services,
                    isProbe = true,
                )
            probeSocket.connecting()
            probeSocket.openTimedOut()
            assertEquals(ServiceStatus.AVAILABLE, services.state(services.socket("dev")).status)

            // 2. Cancelling caller inside beforeSend() sends zero frames (normal RPC).
            var cancelJobA: kotlinx.coroutines.Job? = null
            cancelJobA =
                launch {
                    handleA.call("session.info", JSONObject().put("session_id", "s1")) {
                        cancelJobA?.cancel(CancellationException("cancelled in beforeSend"))
                    }
                }
            cancelJobA.join()
            assertEquals(0, sentMethods.count { it == "session.info" })

            // 3. Cancelling outer caller inside beforeSend() on session.resume sends zero frames.
            var cancelResumeJob: kotlinx.coroutines.Job? = null
            cancelResumeJob =
                launch {
                    handleA.call("session.resume", JSONObject().put("session_id", "s1")) {
                        cancelResumeJob?.cancel(CancellationException("cancelled resume"))
                    }
                }
            cancelResumeJob.join()
            assertEquals(0, sentMethods.count { it == "session.resume" })

            // 4. Backpressure guard runs BEFORE beforeSend() and fails only the overflowing RPC without killing sibling handleB.
            queueSizeBytes.set(16L * 1024L * 1024L)
            val beforeSendRan = AtomicBoolean(false)
            val backpressureErr =
                runCatching {
                    handleB.call("ping", JSONObject()) { beforeSendRan.set(true) }
                }.exceptionOrNull() as? ApiException
            assertNotNull(backpressureErr)
            assertFalse(backpressureErr!!.maybeAccepted)
            assertFalse(beforeSendRan.get())
            assertEquals(0, sentMethods.count { it == "ping" })

            queueSizeBytes.set(0L)
            val pingResult = handleB.call("ping", JSONObject())
            assertTrue(pingResult.optBoolean("ok"))
            assertEquals(1, sentMethods.count { it == "ping" })

            // 5. gatewayHttpError retains Retry-After for both 429 and 503.
            assertEquals("30", gatewayHttpError(429, retryAfterHeader = "30").retryAfterHeader)
            assertEquals("15", gatewayHttpError(503, retryAfterHeader = "15").retryAfterHeader)
            assertNull(gatewayHttpError(500, retryAfterHeader = "15").retryAfterHeader)

            handleB.close()
            socket.close()
        }

    @Test(timeout = 20_000L)
    fun modelRelay503RetryAfterZeroSendsSinglePostForwardsRetryAfterAndIsolatesPeerAbort() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val sharedTransport = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
        val local = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
        val executor = Executors.newCachedThreadPool()
        val postCount = AtomicInteger(0)
        val stallEntered = CountDownLatch(1)
        val releaseStall = CountDownLatch(1)

        MockWebServer().use { host ->
            host.useHttps(serverTls.sslSocketFactory(), false)
            host.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        when {
                            request.path?.contains("retry-zero") == true -> {
                                postCount.incrementAndGet()
                                MockResponse()
                                    .setResponseCode(503)
                                    .addHeader("Retry-After", "0")
                                    .setBody("""{"error":"overloaded"}""")
                            }
                            request.path?.contains("rate-limit") == true -> {
                                MockResponse()
                                    .setResponseCode(429)
                                    .addHeader("Retry-After", "42")
                                    .setBody("""{"error":"rate_limited"}""")
                            }
                            request.path?.contains("stall") == true -> {
                                stallEntered.countDown()
                                releaseStall.await(10, TimeUnit.SECONDS)
                                MockResponse().setBody("""{"ok":true}""")
                            }
                            else -> MockResponse().setBody("""{"ok":"sibling"}""")
                        }
                }
            host.start()

            // 1. 503 + Retry-After: 0 must send EXACTLY ONE POST via OneShotRequestBody.
            val retryZeroProvider = Provider(host.url("/retry-zero/v1"), "m1", "k1")
            ModelRelay(retryZeroProvider, sharedTransport).use { relay ->
                val req =
                    Request
                        .Builder()
                        .url("http://127.0.0.1:${relay.port}/v1/chat/completions")
                        .addHeader("Authorization", "Bearer ${relay.grant}")
                        .post("""{"model":"m1"}""".toRequestBody("application/json".toMediaType()))
                        .build()
                local.newCall(req).execute().use { resp ->
                    assertEquals(503, resp.code)
                }
            }
            assertEquals(1, postCount.get())

            // 2. 429 + Retry-After: 42 forwards Retry-After header to local Hermes.
            val rateLimitProvider = Provider(host.url("/rate-limit/v1"), "m1", "k1")
            ModelRelay(rateLimitProvider, sharedTransport).use { relay ->
                val req =
                    Request
                        .Builder()
                        .url("http://127.0.0.1:${relay.port}/v1/chat/completions")
                        .addHeader("Authorization", "Bearer ${relay.grant}")
                        .post("""{"model":"m1"}""".toRequestBody("application/json".toMediaType()))
                        .build()
                local.newCall(req).execute().use { resp ->
                    assertEquals(429, resp.code)
                    assertEquals("42", resp.header("Retry-After"))
                }
            }

            // 3. Closing one relay must NOT cancel an unrelated in-flight request sharing sharedTransport.
            val unrelatedFuture =
                executor.submit<Int> {
                    sharedTransport.newCall(Request.Builder().url(host.url("/stall")).build()).execute().use { it.code }
                }
            assertTrue(stallEntered.await(5, TimeUnit.SECONDS))
            val tempRelay = ModelRelay(Provider(host.url("/ok/v1"), "m1", "k1"), sharedTransport)
            tempRelay.close()
            releaseStall.countDown()
            assertEquals(200, unrelatedFuture.get(5, TimeUnit.SECONDS))

            // 4. Aborting downstream peer A leaves concurrent sibling peer B healthy (200 OK).
            val siblingServer = MockWebServer()
            val peerAEntered = CountDownLatch(1)
            val peerARelease = CountDownLatch(1)
            try {
                siblingServer.useHttps(serverTls.sslSocketFactory(), false)
                siblingServer.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val body = request.body.readUtf8()
                            return if (body.contains("slow-a")) {
                                peerAEntered.countDown()
                                peerARelease.await(10, TimeUnit.SECONDS)
                                MockResponse().setBody("""{"id":"a"}""")
                            } else {
                                MockResponse().setBody("""{"id":"b"}""")
                            }
                        }
                    }
                siblingServer.start()
                ModelRelay(Provider(siblingServer.url("/v1"), "m1", "k1"), sharedTransport).use { relay ->
                    val payloadA = """{"model":"m1","tag":"slow-a"}""".toByteArray()
                    val socketA = Socket("127.0.0.1", relay.port)
                    val outA = socketA.getOutputStream()
                    outA.write(
                        (
                            "POST /v1/chat/completions HTTP/1.1\r\n" +
                                "Host: 127.0.0.1:${relay.port}\r\n" +
                                "Authorization: Bearer ${relay.grant}\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${payloadA.size}\r\n\r\n"
                        ).toByteArray(),
                    )
                    outA.write(payloadA)
                    outA.flush()
                    assertTrue(peerAEntered.await(5, TimeUnit.SECONDS))
                    socketA.close()

                    val reqB =
                        Request
                            .Builder()
                            .url("http://127.0.0.1:${relay.port}/v1/chat/completions")
                            .addHeader("Authorization", "Bearer ${relay.grant}")
                            .post("""{"model":"m1","tag":"fast-b"}""".toRequestBody("application/json".toMediaType()))
                            .build()
                    local.newCall(reqB).execute().use { resp ->
                        assertEquals(200, resp.code)
                        assertEquals("""{"id":"b"}""", resp.body.string())
                    }
                }
            } finally {
                peerARelease.countDown()
                siblingServer.shutdown()
            }
        }
        executor.shutdownNow()
        sharedTransport.dispatcher.executorService.shutdown()
        sharedTransport.connectionPool.evictAll()
    }

    @Test(timeout = 15_000L)
    fun phoneMcpCancelOrRevokeDuringPrecheckGetZeroHostsEditsZeroPostsAndNoPostResend() =
        runBlocking {
            MockWebServer().use { server ->
                val getEntered = CountDownLatch(1)
                val releaseGet = CountDownLatch(1)
                val postCount = AtomicInteger(0)
                val dropNextPost = AtomicBoolean(false)
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when {
                                request.method == "GET" && request.path == "/api/mcp/servers" -> {
                                    getEntered.countDown()
                                    releaseGet.await(10, TimeUnit.SECONDS)
                                    MockResponse().setBody("""{"servers":[]}""")
                                }
                                request.method == "POST" && request.path == "/api/mcp/servers" -> {
                                    postCount.incrementAndGet()
                                    if (dropNextPost.get()) {
                                        MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                                    } else {
                                        MockResponse().setBody("""{"name":"demo"}""")
                                    }
                                }
                                else -> MockResponse().setResponseCode(404)
                            }
                    }
                server.start()
                val client =
                    OkHttpClient
                        .Builder()
                        .addInterceptor { chain ->
                            val req = chain.request()
                            val redirected =
                                server
                                    .url(req.url.encodedPath)
                                    .newBuilder()
                                    .query(req.url.encodedQuery)
                                    .build()
                            chain.proceed(req.newBuilder().url(redirected).build())
                        }.addNetworkInterceptor { chain ->
                            verifyNativeWriteGuard(chain.request())
                            chain.proceed(chain.request())
                        }.build()

                // Sub-case A: revoke during blocked pre-check GET -> 0 hosts edits, 0 POSTs.
                val permitted = AtomicBoolean(true)
                val hostWrites = AtomicInteger(0)
                val mcp =
                    PhoneMcp(
                        httpClient = client,
                        activeIdentity = { NativeAccountIdentity("phone-1", "device") },
                        updateHost = { _, _, beforeWrite ->
                            beforeWrite()
                            hostWrites.incrementAndGet()
                        },
                        refreshTools = {},
                        permitted = permitted::get,
                    )
                val deferred =
                    async(Dispatchers.IO) {
                        runCatching { mcp.add("demo", "https://example.com/mcp", "") }
                    }
                assertTrue(getEntered.await(5, TimeUnit.SECONDS))
                permitted.set(false)
                mcp.cancelAll()
                val resultA = deferred.await()
                releaseGet.countDown()
                assertTrue(resultA.isFailure)
                assertEquals(0, hostWrites.get())
                assertEquals(0, postCount.get())

                // Sub-case B: post-POST disconnect never auto-resends (exact 1 POST).
                dropNextPost.set(true)
                val mcp2 =
                    PhoneMcp(
                        httpClient = client,
                        activeIdentity = { NativeAccountIdentity("phone-1", "device") },
                        updateHost = { _, _, beforeWrite ->
                            beforeWrite()
                            hostWrites.incrementAndGet()
                        },
                        refreshTools = {},
                        permitted = { true },
                    )
                val resultB = runCatching { mcp2.add("demo", "https://example.com/mcp", "") }
                assertTrue(resultB.isFailure)
                assertEquals(1, postCount.get())
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }

    @Test
    fun mcpOAuthCancelAndPoll404HelpersFollowUpstreamContract() {
        val active = McpOAuthFlowState(flowId = "flow-1", serverName = "srv", status = "authorization_required")
        assertEquals("approved", applyMcpOAuthCancelResult(active, "flow-1", "approved")?.status)
        assertEquals("expired", applyMcpOAuthCancelResult(active, "flow-1", "expired")?.status)
        assertEquals("cancelled", applyMcpOAuthCancelResult(active, "flow-1", "cancelled")?.status)
        // Upstream flows.py returns status="error" when cancelled by user.
        val cancelledFromError = applyMcpOAuthCancelResult(active.copy(error = "old"), "flow-1", "error")
        assertEquals("cancelled", cancelledFromError?.status)
        assertNull(cancelledFromError?.error)
        // Stale flowId callback must never overwrite a newer flow.
        assertEquals("authorization_required", applyMcpOAuthCancelResult(active, "flow-old", "cancelled")?.status)

        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        val (expiredState, stop404) = applyMcpOAuthPollError(zhRes, active, "flow-1", ApiException("not found", httpCode = 404))
        assertTrue(stop404)
        assertEquals("expired", expiredState?.status)

        for (code in listOf(401, 403, 409)) {
            val (errState, stopped) = applyMcpOAuthPollError(zhRes, active, "flow-1", ApiException("denied", httpCode = code))
            assertTrue("Expected poll stop on HTTP $code", stopped)
            assertEquals("error", errState?.status)
        }

        val (sameState, stop500) = applyMcpOAuthPollError(zhRes, active, "flow-1", ApiException("transient", httpCode = 500), 1)
        assertFalse(stop500)
        assertEquals("authorization_required", sameState?.status)

        val (cappedState, stopCap) = applyMcpOAuthPollError(zhRes, active, "flow-1", ApiException("transient", httpCode = 500), 5)
        assertTrue(stopCap)
        assertEquals("error", cappedState?.status)
    }

    @Test(timeout = 15_000L)
    fun nativeGatewaySocketPreservesConnectorRefusalAndRuntimeRetiredReasons() =
        runBlocking {
            val sentReasons = CopyOnWriteArrayList<String>()
            lateinit var socket: NativeGatewaySocket
            val handshakeRequest = Request.Builder().url("https://hermes.invalid/api/ws").build()
            val reasonQueue = ArrayDeque(listOf("NEEDS_NOUS_AUTH", "POLICY_CONFLICT", "runtime_retired"))
            val fakeWs =
                object : WebSocket {
                    override fun request(): Request = handshakeRequest

                    override fun queueSize(): Long = 0L

                    override fun send(bytes: ByteString): Boolean = false

                    override fun close(
                        code: Int,
                        reason: String?,
                    ): Boolean = true

                    override fun cancel() = Unit

                    override fun send(text: String): Boolean {
                        val req = JSONObject(text)
                        val id = req.get("id")
                        val reason = reasonQueue.removeFirst()
                        sentReasons += reason
                        socket.onMessage(
                            this,
                            JSONObject()
                                .put("jsonrpc", "2.0")
                                .put("id", id)
                                .put(
                                    "error",
                                    JSONObject()
                                        .put("code", 4001)
                                        .put("message", reason)
                                        .put("data", JSONObject().put("reason", reason)),
                                ).toString(),
                        )
                        return true
                    }
                }
            socket = NativeGatewaySocket(rpcTimeoutMillis = 5_000L, profile = "dev", accountIdentity = "acct-1")
            socket.connecting()
            socket.onOpen(
                fakeWs,
                Response
                    .Builder()
                    .request(handshakeRequest)
                    .protocol(Protocol.HTTP_1_1)
                    .code(101)
                    .message("Switching Protocols")
                    .header(WS_PROTOCOL_HEADER, GATEWAY_PROTOCOL)
                    .build(),
            )
            socket.onMessage(
                fakeWs,
                """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""",
            )
            socket.awaitReady()
            val handle = socket.acquire(receivePrompts = false)

            val err1 = runCatching { handle.call("ping", JSONObject()) }.exceptionOrNull() as? NativeGatewayRpcException
            assertEquals("NEEDS_NOUS_AUTH", err1?.reason)
            assertEquals(HostedConnectorErrorReason.NEEDS_NOUS_AUTH.userHint, resolveHostedConnectorErrorMessage(err1!!, "fallback"))

            val err2 = runCatching { handle.call("ping", JSONObject()) }.exceptionOrNull() as? NativeGatewayRpcException
            assertEquals("POLICY_CONFLICT", err2?.reason)
            assertEquals(HostedConnectorErrorReason.POLICY_CONFLICT.userHint, resolveHostedConnectorErrorMessage(err2!!, "fallback"))

            val err3 = runCatching { handle.call("ping", JSONObject()) }.exceptionOrNull() as? NativeGatewayRpcException
            assertEquals("runtime_retired", err3?.reason)
            assertEquals(3, sentReasons.size)
            handle.close()
            socket.close()
        }

    @Test
    fun sessionWriteCoordinatorTreatsMinus32603AsUnknownOutcomeWhileKeepingConflictAndUnavailableDistinct() =
        runBlocking {
            val key = SessionWriteKey("acct-1", "dev", "s-rewind-32603")
            val store = InMemoryRewindRecoveryStore()
            val coordinator = SessionWriteCoordinator(store)
            val unknown =
                coordinator.executeRewindAndResend(
                    key = key,
                    targetMessageId = 8L,
                    targetIsVisibleUserRow = true,
                    expectedRevision = 3L,
                    expectedGeneration = 5L,
                    userVisibleDraft = "keep-me",
                    attachmentIds = emptyList(),
                    attachmentsReady = true,
                    sendRewind = { _, _, _, _ -> throw NativeGatewayRpcException(-32603, "internal_error") },
                    checkExternalActivity = { _, _, _ -> false },
                    sendSubmit = { _, _, _, _ -> error("must never resend on -32603") },
                )
            assertTrue(unknown is SessionMutationOutcome.UnknownOutcome)
            assertNotNull(coordinator.pendingRecovery(key))
            assertEquals("keep-me", coordinator.pendingRecovery(key)?.draftText)

            val store2 = InMemoryRewindRecoveryStore()
            val coordinator2 = SessionWriteCoordinator(store2)
            val unavailable =
                coordinator2.executeRewindAndResend(
                    key = key,
                    targetMessageId = 8L,
                    targetIsVisibleUserRow = true,
                    expectedRevision = 3L,
                    expectedGeneration = 5L,
                    userVisibleDraft = "draft",
                    attachmentIds = emptyList(),
                    attachmentsReady = true,
                    sendRewind = { _, _, _, _ -> throw NativeGatewayRpcException(-32601, "method_not_found") },
                    checkExternalActivity = { _, _, _ -> false },
                    sendSubmit = { _, _, _, _ -> },
                )
            assertTrue(unavailable is SessionMutationOutcome.Unavailable)
            assertNull(coordinator2.pendingRecovery(key))

            val store3 = InMemoryRewindRecoveryStore()
            val coordinator3 = SessionWriteCoordinator(store3)
            val conflict =
                coordinator3.executeRewindAndResend(
                    key = key,
                    targetMessageId = 8L,
                    targetIsVisibleUserRow = true,
                    expectedRevision = 3L,
                    expectedGeneration = 5L,
                    userVisibleDraft = "draft",
                    attachmentIds = emptyList(),
                    attachmentsReady = true,
                    sendRewind = { _, _, _, _ -> throw NativeGatewayRpcException(4009, "revision_conflict") },
                    checkExternalActivity = { _, _, _ -> false },
                    sendSubmit = { _, _, _, _ -> },
                )
            assertTrue(conflict is SessionMutationOutcome.Conflict)
            assertNull(coordinator3.pendingRecovery(key))
        }

    @Test(timeout = 15_000L)
    fun botCreationAndConversationTimelineUnwrapNativeWriteGuardAbortedException() =
        runBlocking {
            withDashboardTestApi { server, api ->
                // ConversationTimelineClient unwraps sentinel instead of converting guard abort to HTTP 503.
                val sentinel = ApiException("timeline-guard-revoked", httpCode = 403, maybeAccepted = false)
                val timelineClient =
                    ConversationTimelineClient(
                        base = server.url("/"),
                        client = api.authenticatedHttpClient,
                        identity = { api.identity },
                    )
                val timelineErr =
                    runCatching {
                        timelineClient.fetchIndex(
                            sessionId = "s1",
                            profile = "rose",
                            guard = { throw sentinel },
                        )
                    }.exceptionOrNull()
                assertTrue("Expected sentinel, got $timelineErr", timelineErr === sentinel)
                assertEquals(0, server.requestCount)

                // DashboardBotCreator unwraps NativeWriteGuardAbortedException instead of converting to maybeAccepted=true.
                val creator = DashboardBotCreator(api)
                val owner = requireNotNull(api.identity)
                server.enqueue(
                    MockResponse()
                        .addHeader("Content-Type", "application/json")
                        .setBody(
                            JSONObject()
                                .put("authenticated", true)
                                .put("user_id", owner.userId)
                                .put("provider", owner.provider)
                                .toString(),
                        ),
                )
                assertTrue(creator.verify())
                val guardFired = AtomicBoolean(false)
                val guardHttp =
                    api.authenticatedHttpClient
                        .newBuilder()
                        .addInterceptor { chain ->
                            if (!guardFired.getAndSet(true)) {
                                throw NativeWriteGuardAbortedException(
                                    ApiException("bot-guard-revoked", httpCode = 403, maybeAccepted = false),
                                )
                            }
                            chain.proceed(chain.request())
                        }.build()
                val abortedErr =
                    runCatching {
                        guardHttp
                            .newCall(Request.Builder().url(server.url("/api/profiles")).build())
                            .awaitResponse { it.body.string() }
                    }.exceptionOrNull() as? ApiException
                assertNotNull(abortedErr)
                assertEquals(403, abortedErr!!.httpCode)
                assertFalse(abortedErr.maybeAccepted)
            }
        }
}
