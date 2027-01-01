package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.CipherSuite
import okhttp3.Dns
import okhttp3.Handshake
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.TlsVersion
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ServiceTransportTest {
    private val owner = ServiceAvailability()
    private val target = ServiceTarget.phone(ServiceId.MODEL_DISCOVERY, ServiceAction.DISCOVER)

    private fun transport() =
        OkHttpClient
            .Builder()
            .proxy(Proxy.NO_PROXY)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .callTimeout(3, TimeUnit.SECONDS)

    @Test
    fun githubQuotaUsesOnlyTheVersionEndpointsOwnHeadersAndServerClock() {
        var now = 1_000L
        val services = ServiceAvailability(elapsed = { now })
        val metadata = UpdateTargets.metadata
        val asset = UpdateTargets.asset("https://github.com/demo/release/v1/app.apk")
        MockWebServer().use { server ->
            val exhausted =
                MockResponse()
                    .setResponseCode(403)
                    .setHeader("Date", "Thu, 1 Jan 1970 00:01:00 GMT")
                    .setHeader("X-RateLimit-Remaining", "0")
                    .setHeader("X-RateLimit-Reset", "180")
            server.enqueue(exhausted)
            server.enqueue(exhausted)
            val request = Request.Builder().url(server.url("/latest")).build()
            val client = transport().build()
            client
                .observing(services, metadata)
                .newCall(request)
                .execute()
                .use { assertEquals(403, it.code) }
            assertEquals(ServiceIssue.RATE_LIMITED, services.state(metadata).issue)
            assertFalse(services.mayRead(metadata, manual = true))
            assertTrue(services.mayRead(UpdateTargets.pointer))
            assertTrue(services.mayRead(asset))
            client
                .observing(services, target)
                .newCall(request)
                .execute()
                .close()
            assertEquals(ServiceIssue.PERMISSION, services.state(target).issue)
            now += 119_999L
            assertFalse(services.mayRead(metadata, manual = true))
            now++
            assertTrue(services.mayRead(metadata))
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun individualDownloadTargetsAreDistinctFromNetworkRestrictions() {
        val first = UpdateTargets.asset("https://github.com/demo/release/v1/app.apk?nonce=1")
        val same = UpdateTargets.asset("https://github.com/demo/release/v1/app.apk?nonce=2")
        val other = UpdateTargets.asset("https://github.com/demo/release/v2/app.apk")
        assertEquals(first, same)
        assertFalse(first == other)
        val restricted = NetworkEnvironment(RouteKind.WIFI, blocked = true)
        val noNetwork = NetworkEnvironment(RouteKind.NONE)
        val unknown = ServiceState(ServiceStatus.UNKNOWN)
        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        assertTrue(updateAccessHint(restricted, unknown, "下载", zhRes)!!.contains("应用联网受限"))
        assertTrue(updateAccessHint(noNetwork, unknown, "下载", zhRes)!!.contains("手机离线"))
        assertNull(updateAccessHint(NetworkEnvironment(), unknown, "下载", zhRes))
    }

    @Test
    fun noBusinessReplayAfterTruncatedResponse() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("incomplete response").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
            val client = transport().build().observing(owner, target)
            val request =
                Request
                    .Builder()
                    .url(server.url("/send"))
                    .post("test".toRequestBody())
                    .build()
            val result = runCatching { client.newCall(request).execute().use { it.body.bytes() } }
            assertTrue(result.exceptionOrNull() is IOException)
            assertEquals(ServiceIssue.INTERRUPTED, owner.state(target).issue)
            assertEquals(1, server.requestCount)
            assertEquals("POST", server.takeRequest().method)
        }
    }

    @Test
    fun slowConnectionTimeoutDoesNotPoisonAnIndependentProvider() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeadersDelay(700, TimeUnit.MILLISECONDS))
            val client = transport().readTimeout(120, TimeUnit.MILLISECONDS).build().observing(owner, target)
            val request = Request.Builder().url(server.url("/")).build()
            assertTrue(runCatching { client.newCall(request).execute().close() }.isFailure)
            assertEquals(ServiceIssue.TIMEOUT, owner.state(target).issue)
            assertEquals(ServiceStatus.UNKNOWN, owner.state(target.copy(service = ServiceId.MODEL_CHAT)).status)
            server.enqueue(MockResponse().setBody("healthy"))
            val healthy = transport().build().observing(owner, target)
            assertEquals("healthy", healthy.newCall(request).execute().use { it.body.string() })
            assertEquals(ServiceStatus.AVAILABLE, owner.state(target).status)
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun simulatedDnsFailureIsDistinctFromHttpErrors() {
        val dns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = throw UnknownHostException("synthetic")
            }
        val client = transport().dns(dns).build().observing(owner, target)
        val request = Request.Builder().url("https://synthetic.invalid/").build()
        assertTrue(runCatching { client.newCall(request).execute().close() }.isFailure)
        assertEquals(ServiceIssue.DNS, owner.state(target).issue)
        assertEquals(ServiceIssue.AUTHENTICATION, httpIssue(401))
        assertEquals(ServiceIssue.PERMISSION, httpIssue(403))
        assertEquals(ServiceIssue.UNSUPPORTED, httpIssue(410))
        assertEquals(ServiceIssue.SERVER, httpIssue(503))
        assertEquals(ServiceIssue.TIMEOUT, httpIssue(504))
        assertNull(transportIssue(NativeWriteGuardAbortedException(IOException())))
    }

    @Test
    fun trustedThrottleUsesServerDateWithoutTrustingLocalClockOrUnboundedDurations() {
        assertEquals(7_000L, retryAfterMillis("7", null))
        assertEquals(
            30_000L,
            retryAfterMillis("Wed, 21 Oct 2015 07:28:30 GMT", "Wed, 21 Oct 2015 07:28:00 GMT", now = 0),
        )
        assertEquals(86_400_000L, retryAfterMillis("999999999999999", null))
        assertNull(retryAfterMillis("-1", null))
        assertNull(retryAfterMillis("broken", null))
    }

    @Test
    fun productionAuthTransportIsolatesScopeAndDoesNotLeakToLoginDiscovery() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val services = api.services
                server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "120"))
                api.getSessionMessagesOutcome("synthetic", "alpha")
                val messages = services.rest("/api/sessions/synthetic/messages", profile = "alpha")
                assertEquals(ServiceIssue.RATE_LIMITED, services.state(messages).issue)
                assertFalse(services.shouldCheck(messages, manual = true))
                assertTrue(server.takeRequest().getHeader("Authorization") != null)
                server.enqueue(MockResponse().setBody("""[{"name":"nous"}]"""))
                api.fetchAuthProviders()
                assertEquals(ServiceStatus.AVAILABLE, services.state(services.rest("/api/auth/providers")).status)
                assertNull(server.takeRequest().getHeader("Authorization"))
                val late = services.begin(messages)
                api.clearSession()
                late.success()
                assertNotSame(services, api.services)
                assertEquals(ServiceStatus.UNKNOWN, services.state(messages).status)
                assertEquals(ServiceStatus.UNKNOWN, api.services.state(messages).status)
            }
        }

    @Test
    fun fileErrorsAreScopedToAResourceNotTheEntireProfileOrAWritingAction() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val services = api.services
                val files = WorkspaceFileClient(api.origin, api.authenticatedHttpClient, services = services)
                val denied = services.rest("/api/fs/read-text", profile = "alpha", subject = ServiceScope.of("/work/a", null))
                val fresh = services.rest("/api/fs/read-text", profile = "alpha", subject = ServiceScope.of("/work/b", null))
                val write = services.rest("/api/fs/write-text", "POST", "alpha", ServiceScope.of("/work/b", null))
                server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "120"))
                server.enqueue(MockResponse().setBody("""{"path":"/work/b","text":"ok","binary":false,"byteSize":2,"truncated":false}"""))
                server.enqueue(MockResponse().setBody("""{"ok":true,"path":"/work/b","byteSize":5}"""))
                assertTrue(runCatching { files.readText("alpha", "/work/a") }.isFailure)
                assertTrue(runCatching { files.readText("alpha", "/work/a") }.exceptionOrNull() is ServiceReadDeferred)
                assertEquals(ServiceIssue.RATE_LIMITED, services.state(denied).issue)
                files.readText("alpha", "/work/b")
                assertEquals(ServiceStatus.AVAILABLE, services.state(fresh).status)
                assertEquals(ServiceStatus.UNKNOWN, services.state(write).status)
                files.writeText("alpha", "/work/b", "hello")
                assertEquals(ServiceStatus.AVAILABLE, services.state(write).status)
                assertEquals(ServiceIssue.RATE_LIMITED, services.state(denied).issue)
                assertFalse(denied.toString().contains("/work/a"))
                assertEquals(3, server.requestCount)
            }
        }

    @Test
    fun anonymousStatusUsesTheActualResponseAndNeverInheritsCredentials() =
        runBlocking {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setBody("""{"ok":true,"gateway_running":false}"""))
                val dashboard =
                    DashboardServer(
                        server
                            .url("/")
                            .newBuilder()
                            .host("fixture.synthetic.ts.net")
                            .build(),
                    )
                val local =
                    object : Dns {
                        override fun lookup(hostname: String): List<InetAddress> {
                            check(hostname == dashboard.origin.host)
                            return listOf(InetAddress.getLoopbackAddress())
                        }
                    }
                val client =
                    transport()
                        .dns(local)
                        .addInterceptor { chain ->
                            chain.proceed(
                                chain
                                    .request()
                                    .newBuilder()
                                    .header("Authorization", "synthetic")
                                    .build(),
                            )
                        }.build()
                val health = owner.checks.status(dashboard, client)
                assertEquals(ServerHealthState.GATEWAY_STOPPED, health.state)
                val request = server.takeRequest()
                assertEquals("/api/status", request.path)
                assertNull(request.getHeader("Authorization"))
                assertNull(request.getHeader("Cookie"))
                assertEquals(ServiceStatus.PARTIAL, owner.state(ServiceTarget.health(dashboard)).status)
                assertEquals(ServiceStatus.UNKNOWN, owner.state(owner.socket("default")).status)
            }
        }

    @Test(timeout = 15_000L)
    fun websocketRequiresReadyAndARealRpcReplyDoesNotProveDownstreamInference() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val services = api.services
                val peer =
                    object : WebSocketListener() {
                        override fun onOpen(
                            webSocket: WebSocket,
                            response: Response,
                        ) {
                            webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}""")
                        }

                        override fun onMessage(
                            webSocket: WebSocket,
                            text: String,
                        ) {
                            val request = JSONObject(text)
                            val reply = JSONObject().put("jsonrpc", "2.0").put("id", request.getLong("id")).put("result", JSONObject())
                            webSocket.send(reply.toString())
                        }

                        override fun onClosing(
                            webSocket: WebSocket,
                            code: Int,
                            reason: String,
                        ) {
                            webSocket.close(code, null)
                        }
                    }
                server.enqueue(MockResponse().setBody("""{"ticket":"local_fixture","ttl_seconds":30}"""))
                server.enqueue(MockResponse().setHeader(WS_PROTOCOL_HEADER, GATEWAY_PROTOCOL).withWebSocketUpgrade(peer))
                api.nativeGateway.callProfile("alpha", "model.options", JSONObject().put("include_unconfigured", false))
                assertEquals(ServiceStatus.AVAILABLE, services.state(services.socket("alpha")).status)
                assertEquals(ServiceStatus.AVAILABLE, services.state(services.rpc("model.options", "alpha")).status)
                assertEquals(ServiceStatus.UNKNOWN, services.state(services.socket("beta")).status)
                val provider = services.downstream(ServiceId.MODEL_CHAT, ServiceAction.SEND, ServiceScope.of("provider"), "alpha")
                assertEquals(ServiceStatus.UNKNOWN, services.state(provider).status)
                assertEquals(2, server.requestCount)
                assertEquals("/api/auth/ws-ticket", server.takeRequest().path)
                assertNull(server.takeRequest().getHeader("Authorization"))
            }
        }

    @Test(timeout = 15_000L)
    fun rejectedUpgradeIsNotAHealthySocket() =
        runBlocking {
            withDashboardTestApi { server, api ->
                server.enqueue(MockResponse().setBody("""{"ticket":"local_fixture","ttl_seconds":30}"""))
                server.enqueue(MockResponse().setResponseCode(403))
                val error = runCatching { api.nativeGateway.withProfile("alpha").open() }.exceptionOrNull()
                assertTrue(error is ApiException)
                assertEquals(ServiceIssue.PERMISSION, api.services.state(api.services.socket("alpha")).issue)
                assertEquals(2, server.requestCount)
            }
        }

    @Test
    fun officialListingUsesOneAnonymousHeadAndDoesNotTrustAnInterceptPage() {
        val request = OfficialHermesPlay.request()
        assertEquals("HEAD", request.method)
        assertEquals("https://play.google.com/store/apps/details?id=ai.nousresearch.hermes.mobile", request.url.toString())
        assertNull(request.header("Authorization"))
        assertNull(request.header("Cookie"))
        assertNull(request.header("Referer"))
        val blocked =
            Response
                .Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .message("OK")
                .code(200)
                .header("Content-Type", "text/html")
                .build()
        assertFalse(OfficialHermesPlay.confirmed(blocked))
        val tls = Handshake.get(TlsVersion.TLS_1_3, CipherSuite.TLS_AES_128_GCM_SHA256, emptyList(), emptyList())
        val page =
            blocked
                .newBuilder()
                .handshake(tls)
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "default-src self; report-uri /_/PlayStoreUi/cspreport")
                .build()
        assertTrue(OfficialHermesPlay.confirmed(page))
        assertFalse(OfficialHermesPlay.confirmed(page.newBuilder().header("Location", "https://other.invalid/").build()))
        assertFalse(OfficialHermesPlay.confirmed(page.newBuilder().code(302).build()))
        assertFalse(OfficialHermesPlay.allowed(NetworkEnvironment(), manual = false))
    }

    @Test
    fun rpcTransportIssueDistinguishesServiceFaultsFromBusinessRejectionsAndLocalGuards() {
        assertEquals(ServiceIssue.AUTHENTICATION, transportIssue(NativeGatewayRpcException(401, "unauthorized")))
        assertEquals(ServiceIssue.AUTHENTICATION, transportIssue(NativeGatewayRpcException(4401, "")))
        assertEquals(ServiceIssue.PERMISSION, transportIssue(NativeGatewayRpcException(4003, "permission_denied")))
        assertEquals(ServiceIssue.PERMISSION, transportIssue(NativeGatewayRpcException(4003, "")))
        assertEquals(ServiceIssue.RATE_LIMITED, transportIssue(NativeGatewayRpcException(429, "rate_limited")))
        assertEquals(ServiceIssue.RATE_LIMITED, transportIssue(NativeGatewayRpcException(4429, "")))
        assertEquals(ServiceIssue.UNSUPPORTED, transportIssue(NativeGatewayRpcException(-32601, "method_not_found")))
        assertEquals(ServiceIssue.UNSUPPORTED, transportIssue(NativeGatewayRpcException(4001, "unsupported_control")))
        assertEquals(ServiceIssue.TIMEOUT, transportIssue(NativeGatewayRpcException(504, "gateway_timeout")))
        assertEquals(ServiceIssue.SERVER, transportIssue(NativeGatewayRpcException(5001, "runtime_draining")))
        assertEquals(ServiceIssue.SERVER, transportIssue(NativeGatewayRpcException(-32603, "")))

        for (reason in listOf(
            "stale_generation",
            "revision_conflict",
            "session_busy",
            "session_idle",
            "not_found",
            "invalid_params",
            "compacted",
            "command_unavailable",
            "steer_unavailable",
            "execution_not_ready",
            "admission_conflict",
            "admission_started",
            "unknown_execution",
            "",
        )) {
            assertNull(
                "Business rejection $reason must not map to a service fault",
                transportIssue(NativeGatewayRpcException(4001, reason)),
            )
        }
        assertNull(transportIssue(NativeGatewayRpcException(-32602, "invalid_params")))
        assertNull(transportIssue(NativeGatewayRpcException(4004, "not_found")))
        assertNull(transportIssue(CancellationException("user cancelled")))
        assertNull(transportIssue(ServiceReadDeferred(ServiceIssue.RATE_LIMITED, 10_000L)))
        assertNull(transportIssue(RpcActionDeferred(ServiceIssue.RATE_LIMITED, 10_000L)))
        assertNull(transportIssue(RpcActionDeferred(ServiceIssue.AUTHENTICATION)))

        assertEquals(15_000L, rpcRetryAfterMillis(JSONObject().put("retry_after_ms", 15_000), ServiceIssue.RATE_LIMITED))
        assertEquals(12_000L, rpcRetryAfterMillis(JSONObject().put("retry_after_seconds", 12), ServiceIssue.SERVER))
        assertEquals(86_400_000L, rpcRetryAfterMillis(JSONObject().put("retry_after_ms", 999_999_999L), ServiceIssue.RATE_LIMITED))
        assertNull(rpcRetryAfterMillis(JSONObject().put("retry_after_ms", 5_000), ServiceIssue.PERMISSION))
        assertNull(rpcRetryAfterMillis(JSONObject().put("retry_after_ms", -5), ServiceIssue.RATE_LIMITED))
    }

    @Test
    fun rpcTargetIsolatesSubOperationsAndResourcesWithoutCapturingUserTextOrSecrets() {
        val tier =
            owner.rpcTarget(
                "config.set",
                "alpha",
                JSONObject().put("session_id", "s1").put("key", "service_tier").put("value", "fast"),
            )
        val show =
            owner.rpcTarget(
                "config.set",
                "alpha",
                JSONObject().put("session_id", "s1").put("key", "show_reasoning").put("value", true),
            )
        assertNotEquals(tier, show)

        val compress = owner.rpcTarget("session.mutate", "alpha", JSONObject().put("session_id", "s1").put("operation", "compress"))
        val reasoning = owner.rpcTarget("session.mutate", "alpha", JSONObject().put("session_id", "s1").put("operation", "reasoning"))
        assertNotEquals(compress, reasoning)

        val goalA =
            owner.rpcTarget(
                "command.dispatch",
                "alpha",
                JSONObject().put("session_id", "s1").put("name", "goal").put("arg", "secret-token-1"),
            )
        val goalB =
            owner.rpcTarget(
                "command.dispatch",
                "alpha",
                JSONObject().put("session_id", "s1").put("name", "goal").put("arg", "secret-token-2"),
            )
        val moa =
            owner.rpcTarget(
                "command.dispatch",
                "alpha",
                JSONObject().put("session_id", "s1").put("name", "moa").put("arg", "secret-token-1"),
            )
        assertEquals(goalA, goalB)
        assertNotEquals(goalA, moa)
        assertFalse(goalA.toString().contains("secret"))

        val previewA = owner.rpcTarget("session.foreign.preview", "alpha", JSONObject().put("id", "ext-a"))
        val previewB = owner.rpcTarget("session.foreign.preview", "alpha", JSONObject().put("id", "ext-b"))
        val importA = owner.rpcTarget("session.foreign.import", "alpha", JSONObject().put("id", "ext-a"))
        assertNotEquals(previewA, previewB)
        assertNotEquals(previewA, importA)

        val promptA = owner.rpcTarget("prompt.submit", "alpha", JSONObject().put("session_id", "s1").put("text", "Bearer secret-a"))
        val promptB = owner.rpcTarget("prompt.submit", "alpha", JSONObject().put("session_id", "s1").put("text", "Bearer secret-b"))
        assertEquals(promptA, promptB)
        assertFalse(promptA.toString().contains("secret"))

        val historyA = owner.rpcTarget("prompt.history.add", "alpha", JSONObject().put("text", "private draft A"))
        val historyB = owner.rpcTarget("prompt.history.add", "alpha", JSONObject().put("text", "private draft B"))
        assertEquals(historyA, historyB)
        assertEquals(owner.rpc("prompt.history.add", "alpha"), historyA)
        assertEquals(owner.rpc("model.options", "alpha"), owner.rpcTarget("model.options", "alpha"))
        assertEquals(
            owner.rpc("file.attach", "alpha", "s1", "note.txt"),
            owner.rpcTarget("file.attach", "alpha", JSONObject().put("session_id", "s1").put("name", "note.txt")),
        )
    }

    private class MemoryCredentialStore(
        @Volatile var value: NativeCredentials?,
    ) : NativeCredentialStore {
        override fun read(): NativeCredentials? = value

        override fun write(credentials: NativeCredentials?) {
            value = credentials
        }
    }

    private suspend fun withNativeAuthServer(
        elapsedMs: () -> Long,
        dispatcher: Dispatcher,
        block: suspend (okhttp3.HttpUrl, HermesNativeAuth, OkHttpClient) -> Unit,
    ) {
        val loopback = InetAddress.getLoopbackAddress()
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val baseHttp =
            OkHttpClient
                .Builder()
                .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                .proxy(Proxy.NO_PROXY)
                .dns(
                    object : Dns {
                        override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
                    },
                ).retryOnConnectionFailure(false)
                .followRedirects(false)
                .callTimeout(5, TimeUnit.SECONDS)
                .build()
        MockWebServer().use { server ->
            server.useHttps(serverKeys.sslSocketFactory(), false)
            server.dispatcher = dispatcher
            server.start(loopback, 0)
            val origin =
                server
                    .url("/")
                    .newBuilder()
                    .host("localhost")
                    .build()
            val futureExp = System.currentTimeMillis() / 1000L + 3600L
            val initial = NativeCredentials("tok-1", "ref-1", futureExp, "user-1", provider = "nous")
            val auth = HermesNativeAuth(origin, baseHttp, MemoryCredentialStore(initial), elapsedMs = elapsedMs)
            val authed = auth.authenticated(baseHttp)
            try {
                block(origin, auth, authed)
            } finally {
                baseHttp.dispatcher.executorService.shutdown()
                baseHttp.connectionPool.evictAll()
            }
        }
    }

    @Test(timeout = 15_000L)
    fun auth401RecordsFailureOnlyOnFinalOutcomeAndSharesRefreshRetryAfterBackoff() =
        runBlocking {
            val futureExp = System.currentTimeMillis() / 1000L + 3600L

            // 1. GET 401 -> refresh 200 -> GET 200: mayRead stays true DURING refresh and ends AVAILABLE.
            val now1 = AtomicLong(1_000L)
            val refreshEntered = CountDownLatch(1)
            val releaseRefresh = CountDownLatch(1)
            val count1 = AtomicInteger(0)
            withNativeAuthServer(
                elapsedMs = now1::get,
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            count1.incrementAndGet()
                            return when (request.path) {
                                "/auth/native/refresh" -> {
                                    refreshEntered.countDown()
                                    releaseRefresh.await(5, TimeUnit.SECONDS)
                                    MockResponse().setBody(
                                        """{"provider":"nous","token_type":"Bearer","access_token":"tok-2",""" +
                                            """"refresh_token":"ref-2","user_id":"user-1","expires_at":$futureExp}""",
                                    )
                                }
                                "/api/sessions" ->
                                    if (request.getHeader("Authorization") == "Bearer tok-1") {
                                        MockResponse().setResponseCode(401)
                                    } else {
                                        MockResponse().setBody("""{"ok":true}""")
                                    }
                                else -> MockResponse().setResponseCode(404)
                            }
                        }
                    },
            ) { origin, auth, authed ->
                val target = auth.services.rest("/api/sessions", "GET")
                val call =
                    async(Dispatchers.IO) {
                        authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).execute().use { it.code }
                    }
                assertTrue(refreshEntered.await(5, TimeUnit.SECONDS))
                assertTrue(auth.services.mayRead(target))
                assertNotEquals(ServiceIssue.AUTHENTICATION, auth.services.state(target).issue)
                releaseRefresh.countDown()
                assertEquals(200, withTimeout(5_000L) { call.await() })
                assertEquals(ServiceStatus.AVAILABLE, auth.services.state(target).status)
                assertEquals(3, count1.get())
            }

            // 2. GET 401 -> refresh 200 -> GET 401: throws RenewedAuthenticationRejectedException & records AUTHENTICATION.
            withNativeAuthServer(
                elapsedMs = { 1_000L },
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            if (request.path == "/auth/native/refresh") {
                                MockResponse().setBody(
                                    """{"provider":"nous","token_type":"Bearer","access_token":"tok-2",""" +
                                        """"refresh_token":"ref-2","user_id":"user-1","expires_at":$futureExp}""",
                                )
                            } else {
                                MockResponse().setResponseCode(401)
                            }
                    },
            ) { origin, auth, authed ->
                val target = auth.services.rest("/api/sessions", "GET")
                val err =
                    runCatching {
                        authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).execute().close()
                    }.exceptionOrNull()
                assertTrue(err is RenewedAuthenticationRejectedException)
                assertEquals("服务器未接受续期后的登录，请重新登录。", err?.message)
                assertEquals(ServiceIssue.AUTHENTICATION, auth.services.state(target).issue)
            }

            // 3 & #962. GET 401 -> refresh 429 Retry-After: 45 blocks subsequent & concurrent refresh calls,
            // without poisoning getTarget with AUTHENTICATION.
            val now3 = AtomicLong(2_000L)
            val refreshHits = AtomicInteger(0)
            withNativeAuthServer(
                elapsedMs = now3::get,
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when (request.path) {
                                "/auth/native/refresh" -> {
                                    val hit = refreshHits.incrementAndGet()
                                    if (hit == 1) {
                                        MockResponse().setResponseCode(429).setHeader("Retry-After", "45")
                                    } else {
                                        MockResponse().setBody(
                                            """{"provider":"nous","token_type":"Bearer","access_token":"tok-2",""" +
                                                """"refresh_token":"ref-2","user_id":"user-1","expires_at":$futureExp}""",
                                        )
                                    }
                                }
                                "/api/sessions" ->
                                    if (request.getHeader("Authorization") == "Bearer tok-1") {
                                        MockResponse().setResponseCode(401)
                                    } else {
                                        MockResponse().setBody("""{"ok":true}""")
                                    }
                                else -> MockResponse().setResponseCode(404)
                            }
                    },
            ) { origin, auth, authed ->
                val getTarget = auth.services.rest("/api/sessions", "GET")
                val refreshTarget = auth.services.rest("/api/auth/native/refresh", "POST")
                val err1 =
                    runCatching {
                        authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).executeUnwrappingDeferred().close()
                    }.exceptionOrNull()
                assertTrue(err1 is AuthRefreshBackoffException)
                assertEquals(ServiceIssue.RATE_LIMITED, auth.services.state(refreshTarget).issue)
                assertEquals(45_000L, auth.services.remainingRetryAfterMs(refreshTarget))
                assertNotEquals(ServiceIssue.AUTHENTICATION, auth.services.state(getTarget).issue)
                assertEquals(1, refreshHits.get())

                // Immediate retry & concurrent calls during 45s window must NOT send a 2nd /auth/native/refresh.
                val concurrent =
                    listOf(
                        async(Dispatchers.IO) {
                            runCatching {
                                authed
                                    .newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build())
                                    .executeUnwrappingDeferred()
                                    .close()
                            }.exceptionOrNull()
                        },
                        async(Dispatchers.IO) {
                            runCatching {
                                authed
                                    .newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build())
                                    .executeUnwrappingDeferred()
                                    .close()
                            }.exceptionOrNull()
                        },
                    )
                val errors = withTimeout(5_000L) { concurrent.map { it.await() } }
                assertTrue(errors.all { it is AuthRefreshBackoffException })
                assertEquals(1, refreshHits.get())

                // After 45s elapses, renewal proceeds cleanly.
                now3.addAndGet(45_000L)
                val code = authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).execute().use { it.code }
                assertEquals(200, code)
                assertEquals(2, refreshHits.get())
            }

            // 4. POST 401 -> refresh 200: zero write replay, exact message preserved, postTarget not marked AUTHENTICATION.
            val postHits = AtomicInteger(0)
            withNativeAuthServer(
                elapsedMs = { 1_000L },
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when (request.path) {
                                "/auth/native/refresh" ->
                                    MockResponse().setBody(
                                        """{"provider":"nous","token_type":"Bearer","access_token":"tok-2",""" +
                                            """"refresh_token":"ref-2","user_id":"user-1","expires_at":$futureExp}""",
                                    )
                                "/api/sessions" -> {
                                    postHits.incrementAndGet()
                                    MockResponse().setResponseCode(401)
                                }
                                else -> MockResponse().setResponseCode(404)
                            }
                    },
            ) { origin, auth, authed ->
                val postTarget = auth.services.rest("/api/sessions", "POST")
                val err =
                    runCatching {
                        authed
                            .newCall(
                                Request
                                    .Builder()
                                    .url(origin.resolve("/api/sessions")!!)
                                    .post("{}".toRequestBody())
                                    .build(),
                            ).execute()
                            .close()
                    }.exceptionOrNull()
                assertEquals("登录已续期，请重试刚才的操作", err?.message)
                assertEquals(1, postHits.get())
                assertNotEquals(ServiceIssue.AUTHENTICATION, auth.services.state(postTarget).issue)
            }

            // 5. GET 401 -> refresh 401 (revoked): services retired/replaced, credentials cleared.
            withNativeAuthServer(
                elapsedMs = { 1_000L },
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setResponseCode(401)
                    },
            ) { origin, auth, authed ->
                val oldServices = auth.services
                val code = authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).execute().use { it.code }
                assertEquals(401, code)
                assertNotSame(oldServices, auth.services)
                assertFalse(auth.hasSession())
            }
        }

    @Test(timeout = 10_000L)
    fun awaitResponseOnGuardAbortedMapsNonApiGuardCause() =
        runBlocking {
            val client =
                transport()
                    .addInterceptor { chain ->
                        verifyNativeWriteGuard(chain.request())
                        error("should not proceed")
                    }.build()
            val req =
                Request
                    .Builder()
                    .url("https://synthetic.invalid/write")
                    .tag(NativeWriteGuard::class.java, NativeWriteGuard { throw IllegalStateException("owner moved") })
                    .build()
            val err =
                runCatching {
                    client.newCall(req).awaitResponse(
                        onGuardAborted = { ApiException("account changed", 403) },
                    ) { it.code }
                }.exceptionOrNull() as? ApiException
            assertEquals(403, err?.httpCode)
            assertEquals("account changed", err?.message)
        }

    @Test(timeout = 15_000L)
    fun negativeMonotonicClockHonorsRefreshRetryAfterAndPreservesNon429ServiceIssue() =
        runBlocking {
            val futureExp = System.currentTimeMillis() / 1000L + 3600L
            // M1: negative System.nanoTime()-style clock must still gate 429 Retry-After until expiry.
            val negClock = AtomicLong(-100_000L)
            val hits = AtomicInteger(0)
            withNativeAuthServer(
                elapsedMs = negClock::get,
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when (request.path) {
                                "/auth/native/refresh" -> {
                                    if (hits.incrementAndGet() == 1) {
                                        MockResponse().setResponseCode(429).setHeader("Retry-After", "45")
                                    } else {
                                        MockResponse().setBody(
                                            """{"provider":"nous","token_type":"Bearer","access_token":"tok-2",""" +
                                                """"refresh_token":"ref-2","user_id":"user-1","expires_at":$futureExp}""",
                                        )
                                    }
                                }
                                "/api/sessions" ->
                                    if (request.getHeader("Authorization") == "Bearer tok-1") {
                                        MockResponse().setResponseCode(401)
                                    } else {
                                        MockResponse().setBody("""{"ok":true}""")
                                    }
                                else -> MockResponse().setResponseCode(404)
                            }
                    },
            ) { origin, auth, authed ->
                val err1 =
                    runCatching {
                        authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).executeUnwrappingDeferred().close()
                    }.exceptionOrNull()
                assertTrue(err1 is AuthRefreshBackoffException)
                assertEquals(1, hits.get())
                assertEquals(45_000L, auth.services.remainingRetryAfterMs(auth.services.rest("/api/auth/native/refresh", "POST")))

                negClock.set(-60_000L) // still 5s remaining before -55_000L
                val err2 =
                    runCatching {
                        authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).executeUnwrappingDeferred().close()
                    }.exceptionOrNull()
                assertTrue(err2 is AuthRefreshBackoffException)
                assertEquals(1, hits.get())

                negClock.set(-55_000L)
                val code = authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).execute().use { it.code }
                assertEquals(200, code)
                assertEquals(2, hits.get())
            }

            // M1: non-429/503 ServiceAvailability backoff (e.g. TIMEOUT) preserves ServiceReadDeferred issue instead of fake 429.
            val clock = AtomicLong(-20_000L)
            val refreshHits = AtomicInteger(0)
            withNativeAuthServer(
                elapsedMs = clock::get,
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            if (request.path == "/auth/native/refresh") {
                                refreshHits.incrementAndGet()
                                MockResponse().setResponseCode(500)
                            } else {
                                MockResponse().setResponseCode(401)
                            }
                    },
            ) { origin, auth, authed ->
                val refreshTarget = auth.services.rest("/api/auth/native/refresh", "POST")
                auth.services.begin(refreshTarget).failure(ServiceIssue.TIMEOUT)
                val err =
                    runCatching {
                        authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).execute().close()
                    }.exceptionOrNull()
                assertTrue(err is DeferredServiceReadIOException)
                assertEquals(ServiceIssue.TIMEOUT, (err as DeferredServiceReadIOException).deferred.issue)
                assertEquals(0, refreshHits.get())
            }
        }

    @Test(timeout = 15_000L)
    fun asyncCatalogReadDuringRefreshBackoffUnwrapsDeferredWithoutCrashingDispatcher() =
        runBlocking {
            val futureExp = System.currentTimeMillis() / 1000L + 3600L

            suspend fun runWithDispatcher(
                elapsedMs: () -> Long,
                readTimeoutMs: Long = 5_000L,
                maxThreads: Int = 1,
                dispatcher: Dispatcher,
                block: suspend (okhttp3.HttpUrl, HermesNativeAuth, OkHttpClient, List<Throwable>) -> Unit,
            ) {
                val loopback = InetAddress.getLoopbackAddress()
                val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
                val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
                val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
                val uncaught = CopyOnWriteArrayList<Throwable>()
                val executor =
                    Executors.newFixedThreadPool(maxThreads) { runnable ->
                        Thread(runnable, "hermes-test-okhttp").apply {
                            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> uncaught += error }
                        }
                    }
                val baseHttp =
                    OkHttpClient
                        .Builder()
                        .dispatcher(okhttp3.Dispatcher(executor))
                        .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                        .proxy(Proxy.NO_PROXY)
                        .dns(
                            object : Dns {
                                override fun lookup(hostname: String) = listOf(loopback)
                            },
                        ).retryOnConnectionFailure(false)
                        .followRedirects(false)
                        .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
                        .callTimeout(5, TimeUnit.SECONDS)
                        .build()
                MockWebServer().use { server ->
                    server.useHttps(serverKeys.sslSocketFactory(), false)
                    server.dispatcher = dispatcher
                    server.start(loopback, 0)
                    val origin =
                        server
                            .url("/")
                            .newBuilder()
                            .host("localhost")
                            .build()
                    val initial = NativeCredentials("tok-1", "ref-1", futureExp, "user-1", provider = "nous")
                    val auth = HermesNativeAuth(origin, baseHttp, MemoryCredentialStore(initial), elapsedMs = elapsedMs)
                    val authed = auth.authenticated(baseHttp)
                    try {
                        block(origin, auth, authed, uncaught)
                    } finally {
                        executor.shutdownNow()
                        executor.awaitTermination(2, TimeUnit.SECONDS)
                        baseHttp.connectionPool.evictAll()
                    }
                }
            }

            // A. Refresh returns 500 without Retry-After -> async catalog read during 3s backoff unwraps ServiceReadDeferred.
            val clock500 = AtomicLong(10_000L)
            val hits500 = AtomicInteger(0)
            runWithDispatcher(
                elapsedMs = clock500::get,
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when (request.path) {
                                "/auth/native/refresh" ->
                                    if (hits500.incrementAndGet() == 1) {
                                        MockResponse().setResponseCode(500)
                                    } else {
                                        MockResponse().setBody(
                                            """{"provider":"nous","token_type":"Bearer","access_token":"tok-2",""" +
                                                """"refresh_token":"ref-2","user_id":"user-1","expires_at":$futureExp}""",
                                        )
                                    }
                                "/api/sessions" ->
                                    if (request.getHeader("Authorization") == "Bearer tok-1") {
                                        MockResponse().setResponseCode(401)
                                    } else {
                                        MockResponse().setBody("""{"ok":true}""")
                                    }
                                else -> MockResponse().setResponseCode(404)
                            }
                    },
            ) { origin, auth, authed, uncaught ->
                val getTarget = auth.services.rest("/api/sessions", "GET")
                val refreshTarget = auth.services.rest("/api/auth/native/refresh", "POST")
                val firstErr =
                    runCatching {
                        authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).awaitResponse { it.code }
                    }.exceptionOrNull()
                assertTrue(firstErr is IOException)
                assertEquals(1, hits500.get())
                assertEquals(ServiceIssue.SERVER, auth.services.state(refreshTarget).issue)
                assertFalse(auth.services.isServerDelayed(refreshTarget))
                val stateAfterFirst = auth.services.state(getTarget)

                // Second async catalog read during 3s backoff must NOT crash dispatcher, send refresh, or record disconnect/429.
                val secondErr =
                    runCatching {
                        authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).awaitResponse { it.code }
                    }.exceptionOrNull()
                assertTrue("Expected ServiceReadDeferred, got $secondErr", secondErr is ServiceReadDeferred)
                assertEquals(ServiceIssue.SERVER, (secondErr as ServiceReadDeferred).issue)
                assertEquals(1, hits500.get())
                assertEquals(stateAfterFirst, auth.services.state(getTarget))
                assertNotEquals(ServiceIssue.RATE_LIMITED, auth.services.state(getTarget).issue)
                assertNotEquals(ServiceIssue.AUTHENTICATION, auth.services.state(getTarget).issue)
                assertTrue("Unexpected uncaught dispatcher errors: $uncaught", uncaught.isEmpty())

                // After 3s backoff expires, next async read succeeds cleanly.
                clock500.addAndGet(3_000L)
                val code = authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).awaitResponse { it.code }
                assertEquals(200, code)
                assertEquals(2, hits500.get())
                assertTrue(uncaught.isEmpty())
            }

            // B. Refresh times out -> async catalog read during backoff unwraps ServiceReadDeferred(TIMEOUT), zero crash.
            val clockTimeout = AtomicLong(20_000L)
            val hitsTimeout = AtomicInteger(0)
            runWithDispatcher(
                elapsedMs = clockTimeout::get,
                readTimeoutMs = 150L,
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when (request.path) {
                                "/auth/native/refresh" ->
                                    if (hitsTimeout.incrementAndGet() == 1) {
                                        MockResponse()
                                            .setHeadersDelay(600L, TimeUnit.MILLISECONDS)
                                            .setBody("{}")
                                    } else {
                                        MockResponse().setBody(
                                            """{"provider":"nous","token_type":"Bearer","access_token":"tok-2",""" +
                                                """"refresh_token":"ref-2","user_id":"user-1","expires_at":$futureExp}""",
                                        )
                                    }
                                "/api/sessions" ->
                                    if (request.getHeader("Authorization") == "Bearer tok-1") {
                                        MockResponse().setResponseCode(401)
                                    } else {
                                        MockResponse().setBody("""{"ok":true}""")
                                    }
                                else -> MockResponse().setResponseCode(404)
                            }
                    },
            ) { origin, auth, authed, uncaught ->
                val getTarget = auth.services.rest("/api/sessions", "GET")
                val refreshTarget = auth.services.rest("/api/auth/native/refresh", "POST")
                val firstErr =
                    runCatching {
                        authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).awaitResponse { it.code }
                    }.exceptionOrNull()
                assertTrue(firstErr is IOException)
                assertEquals(1, hitsTimeout.get())
                assertEquals(ServiceIssue.TIMEOUT, auth.services.state(refreshTarget).issue)
                val firstGetState = auth.services.state(getTarget)
                val firstRefreshRetry = auth.services.state(refreshTarget).retryAtMs

                val secondErr =
                    runCatching {
                        authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).awaitResponse { it.code }
                    }.exceptionOrNull()
                assertTrue("Expected ServiceReadDeferred, got $secondErr", secondErr is ServiceReadDeferred)
                assertEquals(ServiceIssue.TIMEOUT, (secondErr as ServiceReadDeferred).issue)
                assertEquals(1, hitsTimeout.get())
                assertEquals(firstGetState, auth.services.state(getTarget))
                assertEquals(firstRefreshRetry, auth.services.state(refreshTarget).retryAtMs)
                assertTrue("Unexpected uncaught dispatcher errors: $uncaught", uncaught.isEmpty())

                clockTimeout.addAndGet(3_000L)
                val code = authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).awaitResponse { it.code }
                assertEquals(200, code)
                assertEquals(2, hitsTimeout.get())
                assertTrue(uncaught.isEmpty())
            }

            // C. Refresh 429/503 Retry-After stops subsequent async reads with AuthRefreshBackoffException, zero crash.
            for ((httpCode, retrySec) in listOf(429 to 45L, 503 to 30L)) {
                val clockRetry = AtomicLong(50_000L)
                val hitsRetry = AtomicInteger(0)
                runWithDispatcher(
                    elapsedMs = clockRetry::get,
                    dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse =
                                when (request.path) {
                                    "/auth/native/refresh" ->
                                        if (hitsRetry.incrementAndGet() == 1) {
                                            MockResponse()
                                                .setResponseCode(httpCode)
                                                .setHeader("Retry-After", retrySec.toString())
                                        } else {
                                            MockResponse().setBody(
                                                """{"provider":"nous","token_type":"Bearer","access_token":"tok-2",""" +
                                                    """"refresh_token":"ref-2","user_id":"user-1","expires_at":$futureExp}""",
                                            )
                                        }
                                    "/api/sessions" ->
                                        if (request.getHeader("Authorization") == "Bearer tok-1") {
                                            MockResponse().setResponseCode(401)
                                        } else {
                                            MockResponse().setBody("""{"ok":true}""")
                                        }
                                    else -> MockResponse().setResponseCode(404)
                                }
                        },
                ) { origin, auth, authed, uncaught ->
                    val getTarget = auth.services.rest("/api/sessions", "GET")
                    val firstErr =
                        runCatching {
                            authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).awaitResponse { it.code }
                        }.exceptionOrNull()
                    assertTrue(firstErr is AuthRefreshBackoffException)
                    assertEquals(httpCode, (firstErr as AuthRefreshBackoffException).httpCode)
                    val secondErr =
                        runCatching {
                            authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).awaitResponse { it.code }
                        }.exceptionOrNull()
                    assertTrue(secondErr is AuthRefreshBackoffException)
                    assertEquals(1, hitsRetry.get())
                    assertNotEquals(ServiceIssue.AUTHENTICATION, auth.services.state(getTarget).issue)
                    assertNotEquals(ServiceIssue.RATE_LIMITED, auth.services.state(getTarget).issue)
                    assertTrue("Unexpected uncaught dispatcher errors: $uncaught", uncaught.isEmpty())

                    clockRetry.addAndGet(retrySec * 1_000L)
                    val code = authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).awaitResponse { it.code }
                    assertEquals(200, code)
                    assertEquals(2, hitsRetry.get())
                    assertTrue(uncaught.isEmpty())
                }
            }

            // D. Coalesced concurrent follower + SystemOpsClient write during backoff preserve exact exception without maybeAccepted=true.
            val coalClock = AtomicLong(80_000L)
            val coalHits = AtomicInteger(0)
            val coalRefreshEntered = CountDownLatch(1)
            val coalRefreshRelease = CountDownLatch(1)
            runWithDispatcher(
                elapsedMs = coalClock::get,
                maxThreads = 2,
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when {
                                request.path == "/auth/native/refresh" -> {
                                    coalHits.incrementAndGet()
                                    coalRefreshEntered.countDown()
                                    coalRefreshRelease.await(5, TimeUnit.SECONDS)
                                    MockResponse().setResponseCode(429).setHeader("Retry-After", "45")
                                }
                                request.path == "/api/sessions" ||
                                    request.path?.startsWith("/api/gateway/restart") == true ->
                                    MockResponse().setResponseCode(401)
                                else -> MockResponse().setResponseCode(404)
                            }
                    },
            ) { origin, _, authed, uncaught ->
                val leader =
                    async(Dispatchers.IO) {
                        runCatching {
                            authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).awaitResponse { it.code }
                        }.exceptionOrNull()
                    }
                assertTrue(coalRefreshEntered.await(5, TimeUnit.SECONDS))
                val follower =
                    async(Dispatchers.IO) {
                        runCatching {
                            authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).awaitResponse { it.code }
                        }.exceptionOrNull()
                    }
                // Give follower a brief beat to coalesce onto the single in-flight refresh CompletableFuture.
                Thread.sleep(60L)
                coalRefreshRelease.countDown()
                val leaderErr = withTimeout(5_000L) { leader.await() }
                val followerErr = withTimeout(5_000L) { follower.await() }
                assertTrue("Leader expected AuthRefreshBackoffException, got $leaderErr", leaderErr is AuthRefreshBackoffException)
                assertTrue("Follower expected AuthRefreshBackoffException, got $followerErr", followerErr is AuthRefreshBackoffException)
                assertEquals(45_000L, (followerErr as AuthRefreshBackoffException).retryAfterMs)
                assertEquals(1, coalHits.get())
                assertTrue("Unexpected uncaught dispatcher errors: $uncaught", uncaught.isEmpty())

                // SystemOpsClient write during 429 refresh backoff must unwrap AuthRefreshBackoffException (not maybeAccepted=true).
                val ops = SystemOpsClient(origin, authed)
                val opsErr = runCatching { ops.restartGateway("default") }.exceptionOrNull()
                assertTrue("Expected AuthRefreshBackoffException, got $opsErr", opsErr is AuthRefreshBackoffException)
                assertEquals(1, coalHits.get())
                assertTrue("Unexpected uncaught dispatcher errors: $uncaught", uncaught.isEmpty())
            }

            // E. transportIssue treats all 3 local interceptor wrappers as null (never network faults).
            assertNull(transportIssue(NativeWriteGuardAbortedException(IOException("guard"))))
            assertNull(transportIssue(DeferredServiceReadIOException(ServiceReadDeferred(ServiceIssue.TIMEOUT, 1_000L))))
            assertNull(transportIssue(AuthRefreshBackoffIOException(AuthRefreshBackoffException(429, 30_000L))))
        }

    @Test(timeout = 10_000L)
    fun awaitResponseRoutesUnwrappedAuthRefreshBackoffThroughOnFailureAndGuardThroughOnGuardAborted() =
        runBlocking {
            // #1126: AuthRefreshBackoffIOException must pass the unwrapped AuthRefreshBackoffException into onFailure
            // (so Api.kt's DashboardTransportFailure wrapper produces ApiException instead of crashing history UI coroutines).
            for ((code, retryMs) in listOf(429 to 45_000L, 503 to 30_000L)) {
                val client =
                    transport()
                        .addInterceptor {
                            throw AuthRefreshBackoffIOException(AuthRefreshBackoffException(code, retryMs))
                        }.build()
                var seenByOnFailure: IOException? = null
                var guardCalled = 0
                val err =
                    runCatching {
                        client.newCall(Request.Builder().url("https://synthetic.invalid/history").build()).awaitResponse(
                            onFailure = { io ->
                                seenByOnFailure = io
                                ApiException("mapped:$code", httpCode = code, retryable = true)
                            },
                            onGuardAborted = {
                                guardCalled++
                                ApiException("wrong-guard", 403)
                            },
                        ) { it.code }
                    }.exceptionOrNull() as? ApiException
                assertEquals(0, guardCalled)
                assertTrue(seenByOnFailure is AuthRefreshBackoffException)
                assertEquals(code, (seenByOnFailure as AuthRefreshBackoffException).httpCode)
                assertEquals(retryMs, (seenByOnFailure as AuthRefreshBackoffException).retryAfterMs)
                assertEquals(code, err?.httpCode)
                assertEquals("mapped:$code", err?.message)
            }

            // NativeWriteGuardAbortedException must STILL route exclusively through onGuardAborted, never onFailure.
            val guardClient =
                transport()
                    .addInterceptor {
                        throw NativeWriteGuardAbortedException(IllegalStateException("owner moved"))
                    }.build()
            var failureCalled = 0
            var guardCalled = 0
            val guardErr =
                runCatching {
                    guardClient.newCall(Request.Builder().url("https://synthetic.invalid/write").build()).awaitResponse(
                        onFailure = {
                            failureCalled++
                            ApiException("wrong-failure", 500)
                        },
                        onGuardAborted = {
                            guardCalled++
                            ApiException("guard-routed", 403)
                        },
                    ) { it.code }
                }.exceptionOrNull() as? ApiException
            assertEquals(0, failureCalled)
            assertEquals(1, guardCalled)
            assertEquals(403, guardErr?.httpCode)
            assertEquals("guard-routed", guardErr?.message)
        }

    @Test(timeout = 10_000L)
    fun dashboardHistoryAndSessionReadReturnRecoverableFailureOnRefresh429And503() =
        runBlocking {
            for ((refreshCode, retrySec) in listOf(429 to 45, 503 to 30)) {
                withDashboardTestApi { server, api ->
                    val refreshHits = AtomicInteger(0)
                    server.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse =
                                when {
                                    request.path == "/auth/native/refresh" -> {
                                        refreshHits.incrementAndGet()
                                        MockResponse()
                                            .setResponseCode(refreshCode)
                                            .setHeader("Retry-After", retrySec.toString())
                                    }
                                    request.path?.startsWith("/api/sessions/") == true ->
                                        MockResponse().setResponseCode(401)
                                    else -> MockResponse().setResponseCode(404)
                                }
                        }
                    val outcome = api.getSessionMessagesOutcome("sess-1", "default")
                    assertTrue(outcome is SessionMessagesOutcome.Failure)
                    val failure = outcome as SessionMessagesOutcome.Failure
                    assertTrue(failure.retryable)
                    assertEquals(refreshCode, failure.httpCode)
                    assertTrue(failure.message.contains("续期"))
                    assertFalse(failure.message.contains("中断"))

                    val info = api.getSession("sess-1", "default")
                    assertTrue(info.isFailure)
                    val err = info.exceptionOrNull()
                    assertTrue(err is AuthRefreshBackoffApiException)
                    val backoffErr = err as AuthRefreshBackoffApiException
                    assertEquals(refreshCode, backoffErr.httpCode)
                    assertTrue(backoffErr.retryable)
                    assertFalse(backoffErr.maybeAccepted)
                    assertTrue(backoffErr.retryAfterMs?.let { it in 1L..(retrySec * 1_000L) } == true)
                    assertTrue(backoffErr.message.orEmpty().contains("续期"))
                    // Backoff prevents firing a second refresh request on getSession.
                    assertEquals(1, refreshHits.get())
                }
            }
        }

    @Test(timeout = 10_000L)
    fun mobileCapabilitiesClientPreservesAuthRefreshBackoffWithHttpCodeAndRetryAfter() =
        runBlocking {
            for ((refreshCode, retrySec) in listOf(429 to 45, 503 to 30)) {
                val now = AtomicLong(1_000L)
                withNativeAuthServer(
                    elapsedMs = { now.get() },
                    dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse =
                                when (request.path) {
                                    "/auth/native/refresh" ->
                                        MockResponse()
                                            .setResponseCode(refreshCode)
                                            .setHeader("Retry-After", retrySec.toString())
                                    else -> MockResponse().setResponseCode(401)
                                }
                        },
                ) { origin, auth, authed ->
                    val capabilities = MobileCapabilitiesClient(origin, authed) { auth.account }
                    val error = runCatching { capabilities.accountInfo() }.exceptionOrNull()
                    assertTrue("Expected AuthRefreshBackoffApiException, got $error", error is AuthRefreshBackoffApiException)
                    val backoff = error as AuthRefreshBackoffApiException
                    assertEquals(refreshCode, backoff.httpCode)
                    assertEquals(retrySec * 1_000L, backoff.retryAfterMs)
                    assertTrue(backoff.retryable)
                    assertFalse(backoff.maybeAccepted)
                }
            }
        }

    @Test(timeout = 10_000L)
    fun hermesNativeAuthAdvancesGenerationOnExpiredTokenAndRefresh401() =
        runBlocking {
            val now = AtomicLong(1_000L)
            val pastExp = System.currentTimeMillis() / 1000L - 60L
            val futureExp = System.currentTimeMillis() / 1000L + 3600L

            // 1. Renewable token receiving 401 -> refresh 401 wipes credentials and invalidates registered gateways.
            withNativeAuthServer(
                elapsedMs = { now.get() },
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setResponseCode(401)
                    },
            ) { origin, auth, authed ->
                val gateway = NativeGateway(origin, authed) { auth.userId }
                auth.register(gateway)
                val initialGen = gateway.authenticationGeneration
                val code = authed.newCall(Request.Builder().url(origin.resolve("/api/test")!!).build()).execute().use { it.code }
                assertEquals(401, code)
                assertNull(auth.account)
                assertEquals(initialGen + 1L, gateway.authenticationGeneration)
            }

            // 2. Expired non-renewable token wipes credentials and advances gateway generation on access.
            val loopback = InetAddress.getLoopbackAddress()
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            val baseHttp =
                OkHttpClient
                    .Builder()
                    .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                    .proxy(Proxy.NO_PROXY)
                    .build()
            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setResponseCode(401)
                    }
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("localhost")
                        .build()
                try {
                    val expiredStore = MemoryCredentialStore(NativeCredentials("tok-exp", "", pastExp, "user-1", provider = "nous"))
                    val expiredAuth = HermesNativeAuth(origin, baseHttp, expiredStore, elapsedMs = { now.get() })
                    val expiredGateway = NativeGateway(origin, expiredAuth.authenticated(baseHttp)) { expiredAuth.userId }
                    expiredAuth.register(expiredGateway)
                    val genBefore = expiredGateway.authenticationGeneration
                    assertNull(expiredAuth.account)
                    assertNull(expiredStore.value)
                    assertEquals(genBefore + 1L, expiredGateway.authenticationGeneration)

                    // 3. Valid non-renewable token rejected with 401 also wipes credentials and advances gateway generation.
                    val validStore = MemoryCredentialStore(NativeCredentials("tok-nr", "", futureExp, "user-1", provider = "nous"))
                    val nrAuth = HermesNativeAuth(origin, baseHttp, validStore, elapsedMs = { now.get() })
                    val nrClient = nrAuth.authenticated(baseHttp)
                    val nrGateway = NativeGateway(origin, nrClient) { nrAuth.userId }
                    nrAuth.register(nrGateway)
                    val nrGenBefore = nrGateway.authenticationGeneration
                    val nrCode = nrClient.newCall(Request.Builder().url(origin.resolve("/api/test")!!).build()).execute().use { it.code }
                    assertEquals(401, nrCode)
                    assertNull(validStore.value)
                    assertEquals(nrGenBefore + 1L, nrGateway.authenticationGeneration)
                } finally {
                    baseHttp.dispatcher.executorService.shutdown()
                    baseHttp.connectionPool.evictAll()
                }
            }
        }

    @Test(timeout = 10_000L)
    fun hermesNativeAuthClearsStateAdvancesGenerationAndCancelsOutsideLockWhenStoreWriteThrows() =
        runBlocking<Unit> {
            val now = AtomicLong(1_000L)
            val pastExp = System.currentTimeMillis() / 1000L - 60L
            val futureExp = System.currentTimeMillis() / 1000L + 3600L
            val loopback = InetAddress.getLoopbackAddress()
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            val baseHttp =
                OkHttpClient
                    .Builder()
                    .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                    .proxy(Proxy.NO_PROXY)
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
                        },
                    ).retryOnConnectionFailure(false)
                    .followRedirects(false)
                    .callTimeout(5, TimeUnit.SECONDS)
                    .build()
            MockWebServer().use { server ->
                val slowEntered = CountDownLatch(1)
                val releaseSlow = CountDownLatch(1)
                server.useHttps(serverKeys.sslSocketFactory(), false)
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when (request.path) {
                                "/api/slow" -> {
                                    slowEntered.countDown()
                                    releaseSlow.await(5, TimeUnit.SECONDS)
                                    MockResponse().setResponseCode(200)
                                }
                                else -> MockResponse().setResponseCode(401)
                            }
                    }
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("localhost")
                        .build()
                val executor = Executors.newSingleThreadExecutor()
                try {
                    // 1. clearCredentials() during expired token access when store.write(null) throws.
                    val failingExpiredStore =
                        object : NativeCredentialStore {
                            override fun read(): NativeCredentials = NativeCredentials("tok-exp", "", pastExp, "user-1", provider = "nous")

                            override fun write(credentials: NativeCredentials?) {
                                if (credentials == null) throw IOException("keystore wipe failed")
                            }
                        }
                    val expiredAuth = HermesNativeAuth(origin, baseHttp, failingExpiredStore, elapsedMs = { now.get() })
                    val expiredGateway = NativeGateway(origin, expiredAuth.authenticated(baseHttp)) { expiredAuth.userId }
                    expiredAuth.register(expiredGateway)
                    val expiredGenBefore = expiredGateway.authenticationGeneration
                    val expiredErr = runCatching { expiredAuth.account }.exceptionOrNull()
                    assertTrue(expiredErr is IOException)
                    assertFalse(expiredAuth.hasActiveCredentialsSnapshot)
                    assertEquals(expiredGenBefore + 1L, expiredGateway.authenticationGeneration)

                    // 2. rotate() on refresh-401 when store.write(null) throws: state cleared, gen bumped,
                    //    and stale calls cancelled strictly AFTER releasing lock.
                    val slowCallRef = arrayOfNulls<okhttp3.Call>(1)
                    val canceledDuringWrite = arrayOfNulls<Boolean>(1)
                    val failingRotateStore =
                        object : NativeCredentialStore {
                            override fun read(): NativeCredentials =
                                NativeCredentials("tok-1", "ref-1", futureExp, "user-1", provider = "nous")

                            override fun write(credentials: NativeCredentials?) {
                                if (credentials == null) {
                                    canceledDuringWrite[0] = slowCallRef[0]?.isCanceled()
                                    throw IOException("keystore wipe failed")
                                }
                            }
                        }
                    val rotateAuth = HermesNativeAuth(origin, baseHttp, failingRotateStore, elapsedMs = { now.get() })
                    val rotateClient = rotateAuth.authenticated(baseHttp)
                    val rotateGateway = NativeGateway(origin, rotateClient) { rotateAuth.userId }
                    rotateAuth.register(rotateGateway)
                    val rotateGenBefore = rotateGateway.authenticationGeneration
                    val slowCall = rotateClient.newCall(Request.Builder().url(origin.resolve("/api/slow")!!).build())
                    slowCallRef[0] = slowCall
                    val slowFuture = executor.submit<Throwable?> { runCatching { slowCall.execute().close() }.exceptionOrNull() }
                    assertTrue(slowEntered.await(5, TimeUnit.SECONDS))
                    val rotateErr =
                        runCatching {
                            rotateClient.newCall(Request.Builder().url(origin.resolve("/api/trigger")!!).build()).execute().close()
                        }.exceptionOrNull()
                    assertTrue(rotateErr is IOException)
                    assertEquals(false, canceledDuringWrite[0])
                    assertTrue(slowCall.isCanceled())
                    assertFalse(rotateAuth.hasActiveCredentialsSnapshot)
                    assertEquals(rotateGenBefore + 1L, rotateGateway.authenticationGeneration)
                    releaseSlow.countDown()
                    slowFuture.get(5, TimeUnit.SECONDS)
                } finally {
                    releaseSlow.countDown()
                    executor.shutdownNow()
                    baseHttp.dispatcher.executorService.shutdown()
                    baseHttp.connectionPool.evictAll()
                }
            }
        }

    @Test(timeout = 15_000L)
    fun routeEpochChangeResetsLocal503FallbackButKeepsServerRetryAfterAnd429() =
        runBlocking<Unit> {
            val futureExp = System.currentTimeMillis() / 1000L + 3600L
            val clock = AtomicLong(10_000L)
            val routeFlow = MutableStateFlow(NetworkEnvironment(kind = RouteKind.MOBILE, epoch = 1L))
            val refreshHits = AtomicInteger(0)
            val refreshMode = AtomicInteger(0) // 0=503 no header, 1=200, 2=503 Retry-After:20, 3=429 no header
            val loopback = InetAddress.getLoopbackAddress()
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("fixture.synthetic.ts.net").build()
            val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            val baseHttp =
                OkHttpClient
                    .Builder()
                    .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                    .proxy(Proxy.NO_PROXY)
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
                        },
                    ).retryOnConnectionFailure(false)
                    .followRedirects(false)
                    .callTimeout(5, TimeUnit.SECONDS)
                    .build()
            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when (request.path) {
                                "/auth/native/refresh" -> {
                                    refreshHits.incrementAndGet()
                                    when (refreshMode.get()) {
                                        0 -> MockResponse().setResponseCode(503)
                                        2 -> MockResponse().setResponseCode(503).setHeader("Retry-After", "20")
                                        3 -> MockResponse().setResponseCode(429)
                                        else ->
                                            MockResponse().setBody(
                                                """{"provider":"nous","token_type":"Bearer","access_token":"tok-2",""" +
                                                    """"refresh_token":"ref-2","user_id":"user-1","expires_at":$futureExp}""",
                                            )
                                    }
                                }
                                "/api/sessions" ->
                                    if (request.getHeader("Authorization") == "Bearer tok-1") {
                                        MockResponse().setResponseCode(401)
                                    } else {
                                        MockResponse().setBody("""{"ok":true}""")
                                    }
                                else -> MockResponse().setResponseCode(404)
                            }
                    }
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("fixture.synthetic.ts.net")
                        .build()
                val initial = NativeCredentials("tok-1", "ref-1", futureExp, "user-1", provider = "nous")
                val auth =
                    HermesNativeAuth(
                        origin = origin,
                        transport = baseHttp,
                        store = MemoryCredentialStore(initial),
                        elapsedMs = clock::get,
                        routes = routeFlow,
                    )
                val authed = auth.authenticated(baseHttp)
                try {
                    // 1) Local 503 fallback blocks on same routeEpoch, then resets immediately on routeEpoch change.
                    val err1 =
                        runCatching {
                            authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).executeUnwrappingDeferred()
                        }.exceptionOrNull()
                    assertTrue(err1 is AuthRefreshBackoffException)
                    assertEquals(1, refreshHits.get())
                    val stillBlocked =
                        runCatching {
                            authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).executeUnwrappingDeferred()
                        }.exceptionOrNull()
                    assertTrue(stillBlocked is AuthRefreshBackoffException)
                    assertEquals(1, refreshHits.get())

                    routeFlow.value = NetworkEnvironment(kind = RouteKind.WIFI, epoch = 2L)
                    refreshMode.set(2)
                    val errServer =
                        runCatching {
                            authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).executeUnwrappingDeferred()
                        }.exceptionOrNull()
                    assertTrue(errServer is AuthRefreshBackoffException)
                    assertEquals(2, refreshHits.get())

                    // 2) Server 503 Retry-After stays enforced even across routeEpoch changes.
                    routeFlow.value = NetworkEnvironment(kind = RouteKind.MOBILE, epoch = 3L)
                    val keptServer =
                        runCatching {
                            authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).executeUnwrappingDeferred()
                        }.exceptionOrNull()
                    assertTrue(keptServer is AuthRefreshBackoffException)
                    assertEquals(503, (keptServer as AuthRefreshBackoffException).httpCode)
                    assertEquals(2, refreshHits.get())

                    // 3) Advance past 20s server wait; local 429 fallback survives routeEpoch change.
                    clock.addAndGet(20_000L)
                    refreshMode.set(3)
                    val err429 =
                        runCatching {
                            authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).executeUnwrappingDeferred()
                        }.exceptionOrNull()
                    assertTrue(err429 is AuthRefreshBackoffException)
                    assertEquals(429, (err429 as AuthRefreshBackoffException).httpCode)
                    assertEquals(3, refreshHits.get())

                    routeFlow.value = NetworkEnvironment(kind = RouteKind.WIFI, epoch = 4L)
                    val kept429 =
                        runCatching {
                            authed.newCall(Request.Builder().url(origin.resolve("/api/sessions")!!).build()).executeUnwrappingDeferred()
                        }.exceptionOrNull()
                    assertTrue(kept429 is AuthRefreshBackoffException)
                    assertEquals(429, (kept429 as AuthRefreshBackoffException).httpCode)
                    assertEquals(3, refreshHits.get())
                } finally {
                    baseHttp.dispatcher.executorService.shutdown()
                    baseHttp.connectionPool.evictAll()
                }
            }
        }

    @Test(timeout = 10_000L)
    fun localModelsHonorsDateAdjusted503RetryAfterAndGatewaySocketMapsCloseCodes() =
        runBlocking<Unit> {
            // 1) Shared dateAdjustedRetryAfterHeader lives in ServiceTransport.kt.
            assertEquals(
                "30",
                dateAdjustedRetryAfterHeader(
                    retryAfter = "Wed, 21 Oct 2015 07:28:30 GMT",
                    date = "Wed, 21 Oct 2015 07:28:00 GMT",
                    now = 0L,
                ),
            )

            // 2) LocalModelsClient preserves 503 and Date-adjusted Retry-After on POST writes.
            MockWebServer().use { server ->
                server.enqueue(
                    MockResponse()
                        .setResponseCode(503)
                        .setHeader("Date", "Wed, 21 Oct 2015 07:28:00 GMT")
                        .setHeader("Retry-After", "Wed, 21 Oct 2015 07:28:30 GMT")
                        .setBody("""{"detail":"overloaded"}"""),
                )
                val client = LocalModelsClient(server.url("/"), transport().build())
                val err = runCatching { client.pauseDownload("job-1") }.exceptionOrNull() as? ApiException
                assertEquals(503, err?.httpCode)
                assertEquals("30", err?.retryAfterHeader)
                assertTrue(err?.maybeAccepted == true)
                assertFalse(err?.retryable == true)
            }

            // 3) NativeGatewaySocket classifies WebSocket close codes and echoes only RFC-valid close codes.
            val cases =
                listOf(
                    Triple(4401, ServiceIssue.AUTHENTICATION, 401),
                    Triple(4403, ServiceIssue.PERMISSION, 403),
                    Triple(1008, ServiceIssue.PERMISSION, 403),
                    Triple(1013, ServiceIssue.RATE_LIMITED, 429),
                    Triple(1011, ServiceIssue.SERVER, 503),
                    Triple(1012, ServiceIssue.SERVER, 503),
                    Triple(1003, ServiceIssue.INVALID_RESPONSE, 502),
                    Triple(1000, null, 0),
                )
            for ((closeCode, expectedIssue, expectedHttp) in cases) {
                val services = ServiceAvailability(elapsed = { 1_000L })
                val socketTarget = services.socket("default")
                val gatewaySocket =
                    NativeGatewaySocket(
                        rpcTimeoutMillis = 1_000L,
                        profile = "default",
                        services = services,
                    )
                val echoedCodes = mutableListOf<Int>()
                val fakeWs =
                    object : WebSocket {
                        override fun request(): Request = Request.Builder().url("wss://synthetic.invalid/ws").build()

                        override fun queueSize(): Long = 0L

                        override fun send(text: String): Boolean = true

                        override fun send(bytes: okio.ByteString): Boolean = true

                        override fun close(
                            code: Int,
                            reason: String?,
                        ): Boolean {
                            echoedCodes += code
                            return true
                        }

                        override fun cancel() = Unit
                    }
                val upgrade =
                    Response
                        .Builder()
                        .request(fakeWs.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(101)
                        .message("Switching Protocols")
                        .header(WS_PROTOCOL_HEADER, GATEWAY_PROTOCOL)
                        .build()
                gatewaySocket.connecting()
                gatewaySocket.onOpen(fakeWs, upgrade)
                gatewaySocket.onClosing(fakeWs, closeCode, "")
                assertEquals(listOf(closeCode), echoedCodes)
                assertEquals("closeCode=$closeCode", expectedIssue, services.state(socketTarget).issue)
                val err = runCatching { gatewaySocket.awaitReady() }.exceptionOrNull() as? ApiException
                assertEquals("closeCode=$closeCode", expectedHttp, err?.httpCode)
            }
        }
}
