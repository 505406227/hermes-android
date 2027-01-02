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
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class TermuxCompanionIntegrationTest {
    @get:Rule
    val temp = TemporaryFolder()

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

    @Test
    fun requireAllowedClientOriginAndAllWiredClientsAcceptOnlyValidatedTermuxEndpoints() {
        val httpOrigin = "http://127.0.0.1:8642/".toHttpUrl()
        val httpsOrigin = "https://127.0.0.1:8642/".toHttpUrl()
        val otherHttpOrigin = "http://127.0.0.1:8643/".toHttpUrl()
        val remoteHttpOrigin = "http://example.invalid:8642/".toHttpUrl()
        val httpAccepted =
            validateTermuxLoopbackEndpoint(httpOrigin.toString(), true, true) as TermuxEndpointValidation.Accepted
        val httpsAccepted =
            validateTermuxLoopbackEndpoint(httpsOrigin.toString(), true, true) as TermuxEndpointValidation.Accepted
        val otherAccepted =
            validateTermuxLoopbackEndpoint(otherHttpOrigin.toString(), true, true) as TermuxEndpointValidation.Accepted
        val client = OkHttpClient()
        val cache = GatewayCapabilityCache()
        val rpc = GatewayRpcCaller { _, _, _ -> JSONObject() }

        // Helper rejects unvalidated cleartext, remote HTTP, mismatches, userinfo, paths, queries, fragments.
        assertThrows(IllegalArgumentException::class.java) { requireAllowedClientOrigin(httpOrigin) }
        assertThrows(IllegalArgumentException::class.java) { requireAllowedClientOrigin(remoteHttpOrigin) }
        assertThrows(IllegalArgumentException::class.java) { requireAllowedClientOrigin(httpOrigin, otherAccepted) }
        assertThrows(IllegalArgumentException::class.java) {
            requireAllowedClientOrigin("https://127.0.0.1:8642/sub".toHttpUrl(), httpsAccepted)
        }
        assertThrows(IllegalArgumentException::class.java) {
            requireAllowedClientOrigin("https://user:pass@127.0.0.1:8642/".toHttpUrl())
        }
        assertThrows(IllegalArgumentException::class.java) {
            requireAllowedClientOrigin("https://127.0.0.1:8642/?a=1".toHttpUrl())
        }
        assertThrows(IllegalArgumentException::class.java) {
            requireAllowedClientOrigin("https://127.0.0.1:8642/#frag".toHttpUrl())
        }
        requireAllowedClientOrigin(httpsOrigin)
        requireAllowedClientOrigin(httpOrigin, httpAccepted)
        requireAllowedClientOrigin(httpsOrigin, httpsAccepted)

        // Default constructors remain strictly HTTPS-only.
        assertThrows(IllegalArgumentException::class.java) { VoiceAudioClient(httpOrigin, client) }
        assertThrows(IllegalArgumentException::class.java) { KanbanClient(httpOrigin, client, "acct", cache) }
        assertThrows(IllegalArgumentException::class.java) {
            AnalyticsAndPreviewClient(httpOrigin, client, "acct", cache)
        }
        assertThrows(IllegalArgumentException::class.java) { MultiServerAndCloudClient(httpOrigin, client) }
        assertThrows(IllegalArgumentException::class.java) { GatewayConnectionClient(httpOrigin, client) }
        assertThrows(IllegalArgumentException::class.java) { SystemOpsClient(httpOrigin, client) }
        assertThrows(IllegalArgumentException::class.java) { GitClient(httpOrigin, client) }
        assertThrows(IllegalArgumentException::class.java) { ProviderManagementClient(httpOrigin, client) }
        assertThrows(IllegalArgumentException::class.java) { ModelAdvancedClient(httpOrigin, client) }
        assertThrows(IllegalArgumentException::class.java) { AccountBillingClient(httpOrigin, client, rpc) }

        // All 10 wired clients accept validated http:// and https:// Termux loopback endpoints.
        for ((origin, accepted) in listOf(httpOrigin to httpAccepted, httpsOrigin to httpsAccepted)) {
            assertNotNull(VoiceAudioClient(origin, client, termuxEndpoint = accepted))
            assertNotNull(KanbanClient(origin, client, "acct", cache, termuxEndpoint = accepted))
            assertNotNull(AnalyticsAndPreviewClient(origin, client, "acct", cache, termuxEndpoint = accepted))
            val cloud = MultiServerAndCloudClient(origin, client, termuxEndpoint = accepted)
            assertNotNull(cloud.savedGateways(client))
            assertNotNull(GatewayConnectionClient(origin, client, termuxEndpoint = accepted))
            assertNotNull(SystemOpsClient(origin, client, termuxEndpoint = accepted))
            assertNotNull(GitClient(origin, client, termuxEndpoint = accepted))
            assertNotNull(ProviderManagementClient(origin, client, termuxEndpoint = accepted))
            assertNotNull(ModelAdvancedClient(origin, client, termuxEndpoint = accepted))
            assertNotNull(AccountBillingClient(origin, client, rpc, termuxEndpoint = accepted))
        }

        // Api factory helpers pass termuxEndpoint through cleanly for Wave2 clients.
        val routes = MutableStateFlow(NetworkEnvironment(kind = RouteKind.WIFI, epoch = 1L))
        val auth = HermesNativeAuth.forCompanionTermux(httpAccepted, client, InMemoryCredentialStore(), routes = routes)
        val api = Api.forCompanionTermux(httpAccepted, client, auth)
        try {
            assertNotNull(api.voiceAudio())
            assertNotNull(api.kanban("acct", cache))
            assertNotNull(api.analyticsAndPreview("acct", cache))
            assertNotNull(api.cloudDiscovery().savedGateways())
        } finally {
            api.deactivate()
        }
    }

    @Test
    fun storageScopeForTaskKeyAndReminderOwnerWorkOnHttpAndHttpsTermuxOrigins() {
        val futureExpiry = (System.currentTimeMillis() / 1000L) + 3600L
        val identity = NativeAccountIdentity("termux-user-scope", "local")
        val httpOrigin = "http://127.0.0.1:8642/".toHttpUrl()
        val httpsOrigin = "https://127.0.0.1:8642/".toHttpUrl()
        val httpAccepted =
            validateTermuxLoopbackEndpoint(httpOrigin.toString(), true, true) as TermuxEndpointValidation.Accepted
        val httpsAccepted =
            validateTermuxLoopbackEndpoint(httpsOrigin.toString(), true, true) as TermuxEndpointValidation.Accepted
        val routes = MutableStateFlow(NetworkEnvironment(kind = RouteKind.WIFI, epoch = 1L))
        val creds =
            NativeCredentials(
                accessToken = "tok_scope",
                refreshToken = "ref_scope",
                expiresAtSeconds = futureExpiry,
                userId = identity.userId,
                provider = identity.provider,
            )
        val httpStore = InMemoryCredentialStore().apply { write(creds) }
        val httpsStore = InMemoryCredentialStore().apply { write(creds) }
        val httpApi =
            Api.forCompanionTermux(
                httpAccepted,
                OkHttpClient(),
                HermesNativeAuth.forCompanionTermux(httpAccepted, OkHttpClient(), httpStore, routes = routes),
            )
        val httpsApi =
            Api.forCompanionTermux(
                httpsAccepted,
                OkHttpClient(),
                HermesNativeAuth.forCompanionTermux(httpsAccepted, OkHttpClient(), httpsStore, routes = routes),
            )
        try {
            assertThrows(IllegalArgumentException::class.java) {
                AccountStorageScope.forAccount(httpOrigin, identity)
            }
            val httpScope = httpApi.storageScopeFor(identity)
            val httpsTermuxScope = httpsApi.storageScopeFor(identity)
            val regularHttpsScope = AccountStorageScope.forAccount(httpsOrigin, identity)

            assertNotEquals(httpScope.identity, httpsTermuxScope.identity)
            assertNotEquals(httpsTermuxScope.identity, regularHttpsScope.identity)
            assertEquals(httpScope.key, httpApi.taskAccountKey())
            assertEquals(httpsTermuxScope.key, httpsApi.taskAccountKey())

            val httpOwner = httpApi.reminderOwner(httpScope.key)
            val httpsOwner = httpsApi.reminderOwner(httpsTermuxScope.key)
            assertNotNull(httpOwner)
            assertNotNull(httpsOwner)
            assertEquals(httpScope.key, httpOwner!!.storageKey)
            assertEquals(httpOrigin.toString(), httpOwner.origin)
            assertEquals(httpsTermuxScope.key, httpsOwner!!.storageKey)
            assertEquals(httpsOrigin.toString(), httpsOwner.origin)
            assertNull(httpsApi.reminderOwner(regularHttpsScope.key))
        } finally {
            httpApi.deactivate()
            httpsApi.deactivate()
        }
    }

    @Test
    fun discoveryProbeAndFailedReLoginDoNotKillActiveTermuxSession() =
        runBlocking {
            val futureExpiry = (System.currentTimeMillis() / 1000L) + 3600L
            startLoopbackServer { request ->
                val path = request.path.orEmpty().substringBefore('?')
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
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Set-Cookie", "pkce=ephemeral_fail; Path=/; HttpOnly")
                            .setBody(state)
                    }
                    "/auth/password-login" ->
                        MockResponse()
                            .setResponseCode(401)
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"ok":false,"error":"invalid credentials"}""")
                    "/api/auth/me" ->
                        if (request.getHeader("Authorization") == "Bearer live_tok") {
                            MockResponse()
                                .setHeader("Content-Type", "application/json")
                                .setBody("""{"authenticated":true,"provider":"local","user_id":"live-user"}""")
                        } else {
                            MockResponse().setResponseCode(401)
                        }
                    else -> MockResponse().setResponseCode(404)
                }
            }.use { server ->
                val rawOrigin = "http://127.0.0.1:${server.port}/"
                val accepted =
                    validateTermuxLoopbackEndpoint(rawOrigin, true, true) as TermuxEndpointValidation.Accepted
                val routes = MutableStateFlow(NetworkEnvironment(kind = RouteKind.WIFI, epoch = 1L))
                val liveStore =
                    InMemoryCredentialStore().apply {
                        write(
                            NativeCredentials(
                                accessToken = "live_tok",
                                refreshToken = "live_ref",
                                expiresAtSeconds = futureExpiry,
                                userId = "live-user",
                                provider = "local",
                            ),
                        )
                    }
                val liveAuth =
                    HermesNativeAuth.forCompanionTermux(accepted, OkHttpClient(), liveStore, routes = routes)
                val secondAuth =
                    HermesNativeAuth.forCompanionTermux(
                        accepted,
                        OkHttpClient(),
                        InMemoryCredentialStore(),
                        routes = routes,
                    )
                assertNotSame(liveAuth, secondAuth)
                secondAuth.deactivate()
                assertTrue(liveAuth.hasSession())

                val liveApi = Api.forCompanionTermux(accepted, OkHttpClient(), liveAuth)
                val candidateDeactivated = AtomicInteger(0)
                val device = DeliveryPersistenceTest.Device(temp.newFolder())
                val resources = TestXmlResources.resourcesFor(HermesLocale.EN)
                val dashboard =
                    DashboardSessions(
                        context = device,
                        discoveryTransport = OkHttpClient(),
                        deactivateApi = { api ->
                            if (api !== liveApi) candidateDeactivated.incrementAndGet()
                            api.deactivate()
                        },
                        createCompanionTermuxApi = { _, endpoint ->
                            val candidateAuth =
                                HermesNativeAuth.forCompanionTermux(
                                    endpoint = endpoint,
                                    transport = OkHttpClient(),
                                    store = InMemoryCredentialStore(),
                                    routes = routes,
                                )
                            Api.forCompanionTermux(endpoint, OkHttpClient(), candidateAuth)
                        },
                        resourcesProvider = { resources },
                    )
                try {
                    val authGenBefore = liveApi.nativeGateway.authenticationGeneration
                    val probeResult =
                        dashboard.fetchCompanionTermuxAuthProviders(rawOrigin, hasExplicitEndpointAuth = true)
                    assertTrue(probeResult.isSuccess)
                    assertEquals(listOf("local"), probeResult.getOrThrow().map { it.name })
                    assertTrue(liveApi.hasSession())
                    assertEquals("live-user", liveApi.userId)
                    assertEquals(authGenBefore, liveApi.nativeGateway.authenticationGeneration)

                    val failure =
                        dashboard.signInCompanionTermuxWithPassword(
                            rawUrl = rawOrigin,
                            provider = "local",
                            username = "dev",
                            password = "wrong".toCharArray(),
                            hasExplicitEndpointAuth = true,
                        )
                    assertNotNull(failure)
                    assertEquals(1, candidateDeactivated.get())
                    assertTrue(liveApi.hasSession())
                    assertEquals("live-user", liveApi.userId)
                    assertEquals(authGenBefore, liveApi.nativeGateway.authenticationGeneration)
                    assertNotNull(liveApi.capabilities.accountInfo())
                } finally {
                    liveApi.deactivate()
                }
            }
        }

    @Test
    fun signInWithNousFailsClosedOnCleartextLoopbackWithoutOpeningBrowser() =
        runBlocking {
            val requestCount = AtomicInteger(0)
            startLoopbackServer {
                requestCount.incrementAndGet()
                MockResponse().setResponseCode(500)
            }.use { server ->
                val rawOrigin = "http://127.0.0.1:${server.port}/"
                val browserOpened = AtomicBoolean(false)
                val browser =
                    LoginBrowser { _, _ ->
                        browserOpened.set(true)
                        throw AssertionError("Cleartext Termux endpoint must never open Nous OAuth browser")
                    }
                val device = DeliveryPersistenceTest.Device(temp.newFolder())
                val resources = TestXmlResources.resourcesFor(HermesLocale.EN)
                val dashboard =
                    DashboardSessions(
                        context = device,
                        discoveryTransport = OkHttpClient(),
                        resourcesProvider = { resources },
                    )

                val failure =
                    dashboard.signInCompanionTermuxWithNous(
                        rawUrl = rawOrigin,
                        browser = browser,
                        hasExplicitEndpointAuth = true,
                    )

                assertEquals(resources.getString(R.string.termux_companion_nous_https_required), failure)
                assertEquals(failure, dashboard.companionTermuxError)
                assertFalse(browserOpened.get())
                assertEquals(0, requestCount.get())
                assertFalse(dashboard.isCompanionTermuxConnected)
            }
        }

    @Test
    fun generationGuardRejectsStaleSignInAfterDisconnectAndBlocksStaleCredentialWrite() =
        runBlocking<Unit> {
            val lastState = AtomicReference<String>()
            val tokenEntered = CountDownLatch(1)
            val releaseToken = CountDownLatch(1)
            val futureExpiry = (System.currentTimeMillis() / 1000L) + 3600L
            startLoopbackServer { request ->
                val path = request.path.orEmpty().substringBefore('?')
                when (path) {
                    "/auth/native/authorize" -> {
                        lastState.set(request.requestUrl?.queryParameter("state").orEmpty())
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Set-Cookie", "pkce=ephemeral_race; Path=/; HttpOnly")
                    }
                    "/auth/password-login" -> {
                        val nextUrl = "http://127.0.0.1:49152/cb?code=code_race&state=${lastState.get()}"
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"ok":true,"next":"$nextUrl"}""")
                    }
                    "/auth/native/token" -> {
                        tokenEntered.countDown()
                        releaseToken.await(5, TimeUnit.SECONDS)
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody(
                                """{"access_token":"stale_access","refresh_token":"stale_refresh",""" +
                                    """"token_type":"Bearer","provider":"local","user_id":"stale-user",""" +
                                    """"expires_at":$futureExpiry}""",
                            )
                    }
                    "/api/auth/me" -> {
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody(
                                """{"authenticated":true,"provider":"local",""" +
                                    """"user_id":"stale-user","username":"dev"}""",
                            )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }.use { server ->
                val rawOrigin = "http://127.0.0.1:${server.port}/"
                val routes = MutableStateFlow(NetworkEnvironment(kind = RouteKind.WIFI, epoch = 1L))
                val device = DeliveryPersistenceTest.Device(temp.newFolder())
                val resources = TestXmlResources.resourcesFor(HermesLocale.EN)
                val deactivatedCount = AtomicInteger(0)
                val candidateStore = InMemoryCredentialStore()
                val dashboard =
                    DashboardSessions(
                        context = device,
                        discoveryTransport = OkHttpClient(),
                        deactivateApi = { api ->
                            deactivatedCount.incrementAndGet()
                            api.deactivate()
                        },
                        createCompanionTermuxApi = { _, endpoint ->
                            val candidateAuth =
                                HermesNativeAuth.forCompanionTermux(
                                    endpoint = endpoint,
                                    transport = OkHttpClient(),
                                    store = candidateStore,
                                    routes = routes,
                                )
                            Api.forCompanionTermux(endpoint, OkHttpClient(), candidateAuth)
                        },
                        resourcesProvider = { resources },
                    )

                val signInJob =
                    async(Dispatchers.IO) {
                        dashboard.signInCompanionTermuxWithPassword(
                            rawUrl = rawOrigin,
                            provider = "local",
                            username = "dev",
                            password = "synthetic-password".toCharArray(),
                            hasExplicitEndpointAuth = true,
                        )
                    }

                assertTrue(tokenEntered.await(5, TimeUnit.SECONDS))
                dashboard.disconnectCompanionTermux(clearCredentials = false)
                releaseToken.countDown()

                val failure = signInJob.await()
                assertEquals(resources.getString(R.string.termux_companion_error_cancelled), failure)
                assertFalse(dashboard.isCompanionTermuxConnected)
                assertNull(dashboard.account)
                assertNull(dashboard.companionTermuxError)
                assertEquals(1, deactivatedCount.get())

                // Direct factory persistence gate prevents stale auth from even writing credentials.
                val accepted =
                    validateTermuxLoopbackEndpoint(rawOrigin, true, true) as TermuxEndpointValidation.Accepted
                val gatedStore = InMemoryCredentialStore()
                val gatedAuth =
                    HermesNativeAuth.forCompanionTermux(
                        endpoint = accepted,
                        transport = OkHttpClient(),
                        store = gatedStore,
                        routes = routes,
                        canPersistCredentials = { false },
                    )
                assertThrows(StaleTermuxAuthException::class.java) {
                    runBlocking {
                        gatedAuth.signInWithPassword("local", "dev", "synthetic-password".toCharArray())
                    }
                }
                assertNull(gatedStore.read())
                assertFalse(gatedAuth.hasSession())
                gatedAuth.deactivate()
            }
        }
}
