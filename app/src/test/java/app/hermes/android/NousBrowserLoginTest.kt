package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class NousBrowserLoginTest {
    private val origin = "https://login.invalid/".toHttpUrl()
    private val paths = CopyOnWriteArrayList<String>()
    private var challenge = ""
    private var identity = "synthetic"
    private val client =
        OkHttpClient
            .Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val path = request.url.encodedPath
                paths.add(path)
                check(request.url.resolve("/") == origin && request.header("Cookie") == null)
                val reply =
                    when (path) {
                        "/api/status" -> """{"auth_required":true,"auth_flows":["native_pkce"],"auth_providers":["nous"]}"""
                        "/auth/native/token" -> {
                            val buffer = Buffer()
                            checkNotNull(request.body).writeTo(buffer)
                            val body = JSONObject(buffer.readUtf8())
                            check(body.getString("code") == "test-code")
                            val digest = MessageDigest.getInstance("SHA-256").digest(body.getString("code_verifier").encodeToByteArray())
                            check(Base64.getUrlEncoder().withoutPadding().encodeToString(digest) == challenge)
                            """{"provider":"nous","token_type":"Bearer","access_token":"test","user_id":"synthetic","expires_at":4102444800}"""
                        }
                        "/api/auth/me" -> {
                            check(request.header("Authorization") == "Bearer test")
                            """{"authenticated":true,"provider":"nous","user_id":"$identity"}"""
                        }
                        else -> error("Unexpected request")
                    }
                Response
                    .Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("")
                    .body(reply.toResponseBody())
                    .build()
            }.build()

    private fun send(
        url: HttpUrl,
        query: String,
        host: String = "127.0.0.1:${url.port}",
    ): String =
        Socket("127.0.0.1", url.port).use {
            it.soTimeout = 3000
            it.getOutputStream().write("GET /cb?$query HTTP/1.1\r\nHost: $host\r\n\r\n".encodeToByteArray())
            it.getInputStream().bufferedReader().readText()
        }

    private fun assertPendingReply(
        reply: String,
        state: String,
    ) {
        assertTrue(reply.startsWith("HTTP/1.1 200"))
        assertTrue("Cache-Control: no-store" in reply)
        assertTrue("Referrer-Policy: no-referrer" in reply)
        assertTrue("Content-Security-Policy: default-src 'none'" in reply)
        assertFalse(state in reply || "test-code" in reply)
        assertTrue("<p>Hermes 正在核对账号。页面未自动关闭时，请返回 Hermes 查看结果。</p>" in reply)
        assertFalse("登录成功" in reply || "授权成功" in reply || "Location:" in reply || "href=" in reply)
    }

    @Test
    fun validatesLoopbackAndExchangesOnceBeforeAcceptingTheIdentity() =
        runBlocking {
            withTimeout(10_000) {
                var closed = 0
                val credentials =
                    HermesLoginProtocol(origin, client).signIn { authorize, _ ->
                        assertEquals("/auth/native/authorize", authorize.encodedPath)
                        assertEquals("nous", authorize.queryParameter("provider"))
                        assertEquals("S256", authorize.queryParameter("code_challenge_method"))
                        challenge = requireNotNull(authorize.queryParameter("code_challenge"))
                        val callback = requireNotNull(authorize.queryParameter("redirect_uri")).toHttpUrl()
                        assertEquals("http", callback.scheme)
                        assertEquals("127.0.0.1", callback.host)
                        assertEquals("/cb", callback.encodedPath)
                        val state = requireNotNull(authorize.queryParameter("state"))
                        val query = "code=test-code&state=$state"
                        launch(Dispatchers.IO) {
                            assertTrue(send(callback, query, "bad.invalid").startsWith("HTTP/1.1 400"))
                            assertTrue(send(callback, "code=stale&state=previous").startsWith("HTTP/1.1 400"))
                            assertTrue(send(callback, "$query&state=previous").startsWith("HTTP/1.1 400"))
                            assertTrue(send(callback, "$query&code=stale").startsWith("HTTP/1.1 400"))
                            val reply = send(callback, query)
                            assertPendingReply(reply, state)
                        }
                        LoginWindow(true) { closed++ }
                    }
                assertEquals("synthetic", credentials.userId)
                assertEquals(1, closed)
                assertEquals(listOf("/api/status", "/auth/native/token", "/api/auth/me"), paths)
            }
        }

    @Test
    fun dismissalTimeoutAndLaunchFailurePermitRetryWithoutRedeemingAnything() =
        runBlocking {
            var closed = 0
            val protocol = HermesLoginProtocol(origin, client, loginTimeoutMillis = 70)
            val missing = runCatching { protocol.signIn { _, _ -> throw NativeSignInException("No browser") } }.exceptionOrNull()
            assertEquals("No browser", missing?.message)
            val cancelled =
                runCatching {
                    protocol.signIn { _, dismiss ->
                        dismiss()
                        LoginWindow(true) { closed++ }
                    }
                }.exceptionOrNull()
            assertTrue("取消" in cancelled?.message.orEmpty())
            val timeout = runCatching { protocol.signIn { _, _ -> LoginWindow(true) { closed++ } } }.exceptionOrNull()
            assertTrue("超时" in timeout?.message.orEmpty())
            assertEquals(2, closed)
            assertEquals(List(3) { "/api/status" }, paths)
        }

    @Test
    fun cancellationAndOldResultCannotDismissOrAuthorizeANewAttempt() =
        runBlocking {
            withTimeout(10_000) {
                val protocol = HermesLoginProtocol(origin, client)
                val started = CompletableDeferred<() -> Unit>()
                var closed = 0
                val previous =
                    async {
                        protocol.signIn { _, dismiss ->
                            started.complete(dismiss)
                            LoginWindow(true) { closed++ }
                        }
                    }
                val stale = started.await()
                previous.cancelAndJoin()
                assertEquals(1, closed)
                val failure =
                    runCatching {
                        protocol.signIn { url, _ ->
                            stale()
                            val callback = requireNotNull(url.queryParameter("redirect_uri")).toHttpUrl()
                            val state = requireNotNull(url.queryParameter("state"))
                            launch(Dispatchers.IO) {
                                val response = send(callback, "state=$state&error=access_denied&code=test-code")
                                assertFalse("test-code" in response)
                                assertTrue("未通过" in response)
                            }
                            LoginWindow(true) { closed++ }
                        }
                    }.exceptionOrNull()
                assertTrue("未通过" in failure?.message.orEmpty())
                assertEquals(2, closed)
                assertEquals(List(2) { "/api/status" }, paths)
            }
        }

    @Test
    fun standaloneBrowserFallbackDoesNotBypassIdentityVerification() =
        runBlocking {
            withTimeout(10_000) {
                identity = "different"
                val failure =
                    runCatching {
                        HermesLoginProtocol(origin, client).signIn { url, _ ->
                            val callback = requireNotNull(url.queryParameter("redirect_uri")).toHttpUrl()
                            val state = requireNotNull(url.queryParameter("state"))
                            challenge = requireNotNull(url.queryParameter("code_challenge"))
                            launch(Dispatchers.IO) {
                                val response = send(callback, "state=$state&code=test-code")
                                assertPendingReply(response, state)
                            }
                            LoginWindow(false) {}
                        }
                    }.exceptionOrNull()
                assertTrue("账号不匹配" in failure?.message.orEmpty())
                assertEquals(listOf("/api/status", "/auth/native/token", "/api/auth/me"), paths)
            }
        }

    private suspend fun withExchangeServer(
        exchangeResponse: MockResponse,
        warmShared: Boolean = false,
        verify: suspend (MockWebServer, OkHttpClient, suspend () -> NativeCredentials) -> Unit,
    ) {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val keys = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val transport =
            OkHttpClient
                .Builder()
                .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
                .protocols(listOf(Protocol.HTTP_1_1))
                .proxy(Proxy.NO_PROXY)
                .build()
        MockWebServer().use { server ->
            server.useHttps(keys.sslSocketFactory(), false)
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val site =
                server
                    .url("/")
                    .newBuilder()
                    .host("127.0.0.1")
                    .build()
            val protocol = HermesLoginProtocol(site, transport)
            if (warmShared) {
                server.enqueue(MockResponse().setBody("ok"))
                val probe = Request.Builder().url(requireNotNull(site.resolve("/shared-before"))).build()
                withContext(Dispatchers.IO) {
                    transport.newCall(probe).execute().use { assertEquals("ok", it.body.string()) }
                }
                val first = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
                assertEquals("/shared-before", first.path)
                assertEquals(0, first.sequenceNumber)
            }
            server.enqueue(MockResponse().setBody("""{"auth_required":true,"auth_flows":["native_pkce"],"auth_providers":["nous"]}"""))
            server.enqueue(exchangeResponse)
            val login: suspend () -> NativeCredentials = {
                coroutineScope {
                    protocol.signIn { authorize, _ ->
                        val callback = requireNotNull(authorize.queryParameter("redirect_uri")).toHttpUrl()
                        val state = requireNotNull(authorize.queryParameter("state"))
                        launch(Dispatchers.IO) {
                            val response = send(callback, "state=$state&code=test-code")
                            assertTrue(response.startsWith("HTTP/1.1 200"))
                        }
                        LoginWindow(true) {}
                    }
                }
            }
            try {
                verify(server, transport, login)
            } finally {
                transport.connectionPool.evictAll()
                transport.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test
    fun newTlsConnectionRedeemsOnceAndVerifiesTheAccount() =
        runBlocking {
            withTimeout(15_000) {
                val grant = """{"provider":"nous","token_type":"Bearer","access_token":"test","user_id":"lab","expires_at":4102444800}"""
                withExchangeServer(MockResponse().setBody(grant)) { server, _, login ->
                    server.enqueue(MockResponse().setBody("""{"provider":"nous","user_id":"lab","authenticated":true}"""))
                    assertEquals("lab", login().userId)
                    assertEquals(3, server.requestCount)
                    val preflight = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
                    val exchange = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
                    val identity = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
                    assertEquals("/api/status", preflight.path)
                    assertEquals("/auth/native/token", exchange.path)
                    assertEquals("/api/auth/me", identity.path)
                    assertTrue(listOf(preflight, exchange, identity).all { it.handshake != null })
                    assertEquals(0, preflight.sequenceNumber)
                    assertEquals(0, exchange.sequenceNumber)
                    assertEquals(1, identity.sequenceNumber)
                }
            }
        }

    @Test
    fun lostTokenResponseIsNeverReplayed() =
        runBlocking {
            withTimeout(15_000) {
                withExchangeServer(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)) { server, _, login ->
                    val failure = runCatching { login() }.exceptionOrNull()
                    assertTrue(failure is IOException)
                    assertEquals(2, server.requestCount)
                    assertEquals("/api/status", server.takeRequest(2, TimeUnit.SECONDS)?.path)
                    assertEquals("/auth/native/token", server.takeRequest(2, TimeUnit.SECONDS)?.path)
                }
            }
        }

    @Test
    fun cancellingTheExchangeLeavesTheSharedDashboardConnectionUsable() =
        runBlocking {
            withTimeout(15_000) {
                withExchangeServer(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE), warmShared = true) { server, shared, login ->
                    val attempt = async { login() }
                    withContext(Dispatchers.IO) {
                        val preflight = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                        assertEquals("/api/status", preflight.path)
                        assertEquals(0, preflight.sequenceNumber)
                        assertEquals("/auth/native/token", server.takeRequest(5, TimeUnit.SECONDS)?.path)
                    }
                    attempt.cancelAndJoin()
                    assertTrue(attempt.isCancelled)
                    server.enqueue(MockResponse().setBody("ok"))
                    val probe =
                        server
                            .url("/shared")
                            .newBuilder()
                            .host("127.0.0.1")
                            .build()
                    withContext(Dispatchers.IO) {
                        shared.newCall(Request.Builder().url(probe).build()).execute().use { assertEquals("ok", it.body.string()) }
                    }
                    val remaining = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
                    assertEquals("/shared", remaining.path)
                    assertEquals(1, remaining.sequenceNumber)
                    assertEquals(4, server.requestCount)
                }
            }
        }
}
