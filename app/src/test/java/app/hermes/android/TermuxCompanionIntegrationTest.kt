package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class TermuxCompanionIntegrationTest {
    private class InMemoryCredentialStore : NativeCredentialStore {
        private val slot = AtomicReference<NativeCredentials?>()

        override fun read(): NativeCredentials? = slot.get()

        override fun write(credentials: NativeCredentials?) {
            slot.set(credentials)
        }
    }

    private fun startLoopbackServer(handler: (RecordedRequest) -> MockResponse): MockWebServer =
        MockWebServer().apply {
            dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = handler(request)
                }
            start(InetAddress.getLoopbackAddress(), 0)
        }

    private fun unsafeCallerTransport(): OkHttpClient =
        OkHttpClient
            .Builder()
            .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 1)))
            .followRedirects(true)
            .followSslRedirects(true)
            .cookieJar(
                object : CookieJar {
                    override fun saveFromResponse(
                        url: HttpUrl,
                        cookies: List<Cookie>,
                    ) = Unit

                    override fun loadForRequest(url: HttpUrl): List<Cookie> =
                        listOf(
                            Cookie
                                .Builder()
                                .name("ambient")
                                .value("must-never-send")
                                .domain(url.host)
                                .build(),
                        )
                },
            ).build()

    @Test
    fun globalDashboardAndStandardConstructorsStillRejectCleartextLoopback() {
        startLoopbackServer { MockResponse().setResponseCode(200).setBody("{}") }.use { server ->
            val origin = "http://127.0.0.1:${server.port}/".toHttpUrl()
            val parsed = parseDashboardServer(origin.toString(), allowConfirmedPrivateHttp = true)
            assertTrue(parsed is DashboardServerInput.Invalid)
            assertFalse(isAllowedDashboardOrigin(origin))
            assertThrows(IllegalArgumentException::class.java) { DashboardServer(origin) }
            val store = InMemoryCredentialStore()
            val transport = OkHttpClient()
            assertThrows(IllegalArgumentException::class.java) {
                HermesNativeAuth(origin, transport, store)
            }
            assertThrows(IllegalArgumentException::class.java) {
                NativeGateway(origin, transport) { "u" }
            }
            assertThrows(IllegalArgumentException::class.java) {
                AccountStorageScope.forAccount(origin, NativeAccountIdentity("u", "local"))
            }
        }
    }

    @Test
    fun grantEnforcesDeviceIdAndOriginBindingAndRevocation() {
        val origin = "http://127.0.0.1:8642/".toHttpUrl()
        val otherOrigin = "http://127.0.0.1:8643/".toHttpUrl()
        val now = 2_000_000L
        val grant =
            TermuxRunCommandGrant(
                userId = "user-a",
                botScope = "bot-a",
                deviceId = "dev-a",
                targetOrigin = origin,
                allowedActions = setOf(TermuxGatewayAction.CHECK_STATUS),
                expiresAtEpochMs = now + 10_000L,
                userOptedIn = true,
            )

        assertTrue(grant.allows(TermuxGatewayAction.CHECK_STATUS, "user-a", "bot-a", "dev-a", origin, now))
        assertFalse(grant.allows(TermuxGatewayAction.CHECK_STATUS, "user-a", "bot-a", "dev-b", origin, now))
        assertFalse(grant.allows(TermuxGatewayAction.CHECK_STATUS, "user-a", "bot-a", "dev-a", otherOrigin, now))
        assertEquals(
            TermuxLaunchDecision.Denied(TermuxLaunchDenial.SCOPE_MISMATCH),
            TermuxGatewayLaunchPolicy.authorize(
                action = TermuxGatewayAction.CHECK_STATUS,
                grant = grant,
                userId = "user-a",
                botScope = "bot-a",
                deviceId = "dev-b",
                targetOrigin = origin,
                nowEpochMs = now,
            ),
        )
        assertEquals(
            TermuxLaunchDecision.Denied(TermuxLaunchDenial.SCOPE_MISMATCH),
            TermuxGatewayLaunchPolicy.authorize(
                action = TermuxGatewayAction.CHECK_STATUS,
                grant = grant,
                userId = "user-a",
                botScope = "bot-a",
                deviceId = "dev-a",
                targetOrigin = otherOrigin,
                nowEpochMs = now,
            ),
        )

        val revoked = grant.revoke()
        assertFalse(revoked.allows(TermuxGatewayAction.CHECK_STATUS, "user-a", "bot-a", "dev-a", origin, now))
        assertEquals(
            TermuxLaunchDecision.Denied(TermuxLaunchDenial.GRANT_REVOKED),
            TermuxGatewayLaunchPolicy.authorize(
                action = TermuxGatewayAction.CHECK_STATUS,
                grant = revoked,
                userId = "user-a",
                botScope = "bot-a",
                deviceId = "dev-a",
                targetOrigin = origin,
                nowEpochMs = now,
            ),
        )
    }

    @Test
    fun companionTermuxConnectsWithNativeAuthOverLoopbackAndNeverUsesRunCommand() =
        runBlocking {
            val paths = CopyOnWriteArrayList<String>()
            val cookieHeaders = CopyOnWriteArrayList<String>()
            val authHeaders = CopyOnWriteArrayList<String>()
            val lastState = AtomicReference<String>()
            val passwordLoginCookie = AtomicReference<String?>()
            val tokenCookie = AtomicReference<String?>()
            val meCookie = AtomicReference<String?>()
            val futureExpiry = (System.currentTimeMillis() / 1000L) + 3600L

            startLoopbackServer { request ->
                val rawPath = request.path.orEmpty()
                val path = rawPath.substringBefore('?')
                paths += "${request.method} $path"
                request.getHeader("Cookie")?.let { cookieHeaders += "$path:$it" }
                request.getHeader("Authorization")?.let { authHeaders += "$path:$it" }
                when (path) {
                    "/api/auth/providers" ->
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody(
                                """{"ok":true,"providers":[""" +
                                    """{"name":"local","display_name":"Local","supports_password":true}]}""",
                            )
                    "/auth/native/authorize" -> {
                        val state = request.requestUrl?.queryParameter("state").orEmpty()
                        lastState.set(state)
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Set-Cookie", "pkce=ephemeral_1; Path=/; HttpOnly")
                    }
                    "/auth/password-login" -> {
                        passwordLoginCookie.set(request.getHeader("Cookie"))
                        val nextUrl = "http://127.0.0.1:49152/cb?code=code_ok&state=${lastState.get()}"
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"ok":true,"next":"$nextUrl"}""")
                    }
                    "/auth/native/token" -> {
                        tokenCookie.set(request.getHeader("Cookie"))
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody(
                                """{"access_token":"termux_access","refresh_token":"termux_refresh",""" +
                                    """"token_type":"Bearer","provider":"local","user_id":"termux-user-1",""" +
                                    """"expires_at":$futureExpiry}""",
                            )
                    }
                    "/api/auth/me" -> {
                        meCookie.set(request.getHeader("Cookie"))
                        if (request.getHeader("Authorization") != "Bearer termux_access") {
                            MockResponse().setResponseCode(401)
                        } else {
                            MockResponse()
                                .setHeader("Content-Type", "application/json")
                                .setBody(
                                    """{"authenticated":true,"provider":"local",""" +
                                        """"user_id":"termux-user-1","username":"termux-dev"}""",
                                )
                        }
                    }
                    "/api/redirect-check" ->
                        MockResponse()
                            .setResponseCode(302)
                            .setHeader("Location", "http://127.0.0.1:1/should-not-follow")
                    else -> MockResponse().setResponseCode(404)
                }
            }.use { server ->
                val rawOrigin = "http://127.0.0.1:${server.port}/"
                val accepted =
                    validateTermuxLoopbackEndpoint(
                        rawUrl = rawOrigin,
                        hasExplicitEndpointAuth = true,
                        authConfiguredForOrigin = true,
                    ) as TermuxEndpointValidation.Accepted

                val otherAccepted =
                    validateTermuxLoopbackEndpoint(
                        rawUrl = "http://127.0.0.1:${server.port + 1}/",
                        hasExplicitEndpointAuth = true,
                        authConfiguredForOrigin = true,
                    ) as TermuxEndpointValidation.Accepted

                val credStore = InMemoryCredentialStore()
                val routes = MutableStateFlow(NetworkEnvironment(kind = RouteKind.WIFI, epoch = 1L))
                val unsafeClient = unsafeCallerTransport()
                val auth =
                    HermesNativeAuth.forCompanionTermux(
                        endpoint = accepted,
                        transport = unsafeClient,
                        store = credStore,
                        routes = routes,
                    )
                val standardHttpsAuth =
                    HermesNativeAuth(
                        origin = "https://127.0.0.1:${server.port}/".toHttpUrl(),
                        transport = OkHttpClient(),
                        store = InMemoryCredentialStore(),
                        routes = routes,
                    )
                assertThrows(IllegalArgumentException::class.java) {
                    Api.forCompanionTermux(otherAccepted, unsafeClient, auth)
                }
                assertThrows(IllegalArgumentException::class.java) {
                    Api.forCompanionTermux(accepted, unsafeClient, standardHttpsAuth)
                }

                val api = Api.forCompanionTermux(accepted, unsafeClient, auth)
                try {
                    assertEquals(Proxy.NO_PROXY, api.baseTransport.proxy)
                    assertEquals(Proxy.NO_PROXY, api.authenticatedHttpClient.proxy)
                    assertEquals(CookieJar.NO_COOKIES, api.authenticatedHttpClient.cookieJar)
                    assertFalse(api.authenticatedHttpClient.followRedirects)
                    assertFalse(api.authenticatedHttpClient.followSslRedirects)
                    assertEquals(ServicePath.LOOPBACK, api.services.instancePath)
                    assertNotNull(api.nativeGateway.withProfile("default"))

                    val providers = api.fetchAuthProviders()
                    assertEquals(listOf("local"), providers.map { it.name })

                    val loginFailure = api.signInWithPassword("local", "termux-dev", "synthetic-pass".toCharArray())
                    assertNull(loginFailure)
                    assertTrue(api.hasSession())
                    assertEquals("termux-user-1", api.userId)
                    assertEquals("local", api.authProvider)

                    val accountInfo = api.capabilities.accountInfo()
                    assertNotNull(accountInfo)
                    assertTrue(accountInfo!!.authenticated)
                    assertEquals("termux-user-1", accountInfo.subject)

                    val termuxScope = api.storageScopeFor(requireNotNull(api.identity))
                    val httpsScope =
                        AccountStorageScope.forAccount(
                            "https://127.0.0.1:${server.port}/".toHttpUrl(),
                            requireNotNull(api.identity),
                        )
                    assertNull(termuxScope.previousIdentity)
                    assertNotEquals(httpsScope.identity, termuxScope.identity)

                    // Redirects must never be followed.
                    val redirectReq = Request.Builder().url(accepted.origin.resolve("/api/redirect-check")!!).build()
                    api.authenticatedHttpClient.newCall(redirectReq).execute().use { response ->
                        assertEquals(302, response.code)
                    }

                    assertEquals("pkce=ephemeral_1", passwordLoginCookie.get())
                    assertNull(tokenCookie.get())
                    assertNull(meCookie.get())
                    assertTrue(authHeaders.any { it == "/api/auth/me:Bearer termux_access" })
                    assertTrue(cookieHeaders.none { it.contains("ambient") })
                    assertTrue(cookieHeaders.none { it.startsWith("/auth/native/token:") })
                    assertTrue(cookieHeaders.none { it.startsWith("/api/auth/me:") })
                    assertTrue(paths.none { it.contains("RUN_COMMAND", ignoreCase = true) })
                    assertTrue(paths.none { it.contains("stop", ignoreCase = true) })
                    assertTrue(paths.none { it.contains("shutdown", ignoreCase = true) })
                    assertTrue(paths.none { it.contains("logout", ignoreCase = true) })
                } finally {
                    api.deactivate()
                    standardHttpsAuth.deactivate()
                }
            }
        }

    @Test
    fun disconnectAndClearCancelInFlightCallsAndSendZeroStopRequests() =
        runBlocking {
            val requests = CopyOnWriteArrayList<String>()
            val requestArrived = CountDownLatch(1)
            val releaseServer = CountDownLatch(1)
            val futureExpiry = (System.currentTimeMillis() / 1000L) + 3600L

            startLoopbackServer { request ->
                val path = request.path.orEmpty().substringBefore('?')
                requests += "${request.method} $path"
                if (path == "/api/slow") {
                    requestArrived.countDown()
                    releaseServer.await(5, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                } else {
                    MockResponse().setResponseCode(404)
                }
            }.use { server ->
                val accepted =
                    validateTermuxLoopbackEndpoint(
                        rawUrl = "http://127.0.0.1:${server.port}/",
                        hasExplicitEndpointAuth = true,
                        authConfiguredForOrigin = true,
                    ) as TermuxEndpointValidation.Accepted

                val credStore = InMemoryCredentialStore()
                credStore.write(
                    NativeCredentials(
                        accessToken = "tok_live",
                        refreshToken = "ref_live",
                        expiresAtSeconds = futureExpiry,
                        userId = "termux-user-2",
                        provider = "local",
                    ),
                )
                val auth =
                    HermesNativeAuth.forCompanionTermux(
                        endpoint = accepted,
                        transport = OkHttpClient(),
                        store = credStore,
                        routes = MutableStateFlow(NetworkEnvironment(kind = RouteKind.WIFI, epoch = 1L)),
                    )
                val api = Api.forCompanionTermux(accepted, OkHttpClient(), auth)
                val authGenBefore = api.nativeGateway.authenticationGeneration
                val inFlightCall =
                    api.authenticatedHttpClient.newCall(
                        Request.Builder().url(accepted.origin.resolve("/api/slow")!!).build(),
                    )
                val callResult =
                    async(Dispatchers.IO) {
                        try {
                            inFlightCall.execute().close()
                            null
                        } catch (error: IOException) {
                            error
                        }
                    }

                assertTrue(requestArrived.await(5, TimeUnit.SECONDS))
                // Simulate disconnect without stopping user-managed Termux service.
                api.deactivate()
                val failure = callResult.await()
                releaseServer.countDown()

                assertNotNull(failure)
                assertTrue(inFlightCall.isCanceled())
                assertFalse(api.hasSession())
                assertNull(api.identity)
                assertTrue(api.nativeGateway.authenticationGeneration > authGenBefore)
                // Credential remains stored for plain disconnect.
                assertNotNull(credStore.read())

                // Simulate clear credentials on disable: strictly local, zero HTTP requests.
                val countAfterDeactivate = requests.size
                val credStore2 = InMemoryCredentialStore()
                credStore2.write(
                    NativeCredentials(
                        accessToken = "tok_live_2",
                        refreshToken = "ref_live_2",
                        expiresAtSeconds = futureExpiry,
                        userId = "termux-user-2",
                        provider = "local",
                    ),
                )
                val auth2 =
                    HermesNativeAuth.forCompanionTermux(
                        endpoint = accepted,
                        transport = OkHttpClient(),
                        store = credStore2,
                        routes = MutableStateFlow(NetworkEnvironment(kind = RouteKind.WIFI, epoch = 1L)),
                    )
                val api2 = Api.forCompanionTermux(accepted, OkHttpClient(), auth2)
                api2.clearSession()
                api2.deactivate()

                assertNull(credStore2.read())
                assertEquals(countAfterDeactivate, requests.size)
                assertTrue(requests.none { it.contains("stop", ignoreCase = true) })
                assertTrue(requests.none { it.contains("shutdown", ignoreCase = true) })
                assertTrue(requests.none { it.contains("logout", ignoreCase = true) })
                assertTrue(requests.none { it.contains("RUN_COMMAND", ignoreCase = true) })
            }
        }
}
