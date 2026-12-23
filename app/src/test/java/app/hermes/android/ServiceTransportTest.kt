package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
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
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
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
import java.util.concurrent.TimeUnit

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
        assertTrue(updateAccessHint(restricted, unknown, "下载")!!.contains("应用联网受限"))
        assertTrue(updateAccessHint(noNetwork, unknown, "下载")!!.contains("手机离线"))
        assertNull(updateAccessHint(NetworkEnvironment(), unknown, "下载"))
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
}
