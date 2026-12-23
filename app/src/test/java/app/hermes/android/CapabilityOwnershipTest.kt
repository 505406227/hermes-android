package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class CapabilityOwnershipTest {
    private class PausableInterceptor : Interceptor {
        @Volatile
        private var armed = false

        @Volatile
        var entered = CountDownLatch(1)
            private set

        @Volatile
        var release = CountDownLatch(1)
            private set

        fun arm() {
            entered = CountDownLatch(1)
            release = CountDownLatch(1)
            armed = true
        }

        fun disarm() {
            armed = false
            release.countDown()
        }

        override fun intercept(chain: Interceptor.Chain): Response {
            if (armed) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            return chain.proceed(chain.request())
        }
    }

    @Test
    fun delayedRestWriteAbortedBeforeWireOnRevocationTargetSwitchRegrantAndAuthChange() =
        runTest {
            withDashboardTestApi { server, api ->
                loadProfileDirectory(server, api, current = "default", profiles = listOf("default", "alpha", "beta"))
                val owners =
                    ConcurrentHashMap<String, TaskOwner>().apply {
                        put("default", ownerFor(api, "default", grant = 0L))
                        put("alpha", ownerFor(api, "alpha", grant = 0L))
                        put("beta", ownerFor(api, "beta", grant = 0L))
                    }
                val activePage = AtomicReference<NavigationOverlay.Page?>(NavigationOverlay.Page(ParityRoute.Plugins, owners["alpha"]))
                val pause = PausableInterceptor()
                val delayedHttp =
                    api.authenticatedHttpClient
                        .newBuilder()
                        .addInterceptor(pause)
                        .build()
                val client =
                    CapabilityManagementClient(
                        origin = api.origin,
                        client = delayedHttp,
                        identity = { api.identity },
                        access =
                            parityCapabilityAccess(
                                api = api,
                                ownerForBot = { owners[it] },
                                activePage = { activePage.get() },
                            ),
                    )

                // 1. Delayed Bot revocation before wire send -> 403, 0 HTTP requests sent
                val requestsBeforeRevoke = server.requestCount
                pause.arm()
                try {
                    val pending = async(Dispatchers.IO) { runCatching { client.toggleSkill("alpha", "deploy", false) } }
                    assertTrue(pause.entered.await(5, TimeUnit.SECONDS))
                    owners.remove("alpha")
                    pause.release.countDown()
                    val err = pending.await().exceptionOrNull()
                    assertTrue("Expected 403 ApiException, got $err", err is ApiException && err.httpCode == 403 && !err.maybeAccepted)
                    assertEquals(requestsBeforeRevoke, server.requestCount)
                } finally {
                    pause.disarm()
                }

                // Restore alpha for next scenario
                val alphaOwner = ownerFor(api, "alpha", grant = 1L)
                owners["alpha"] = alphaOwner
                activePage.set(NavigationOverlay.Page(ParityRoute.Plugins, alphaOwner))

                // 2. Delayed target page switch (alpha -> beta) before wire send -> 409, 0 HTTP requests sent
                val requestsBeforeSwitch = server.requestCount
                pause.arm()
                try {
                    val pending =
                        async(Dispatchers.IO) {
                            runCatching {
                                client.addMcpServer(
                                    "alpha",
                                    McpServerCreateInput(name = "docs", url = "https://mcp.example.com/sse"),
                                )
                            }
                        }
                    assertTrue(pause.entered.await(5, TimeUnit.SECONDS))
                    activePage.set(NavigationOverlay.Page(ParityRoute.Plugins, owners["beta"]))
                    pause.release.countDown()
                    val err = pending.await().exceptionOrNull()
                    assertTrue("Expected 409 ApiException, got $err", err is ApiException && err.httpCode == 409 && !err.maybeAccepted)
                    assertEquals(requestsBeforeSwitch, server.requestCount)
                } finally {
                    pause.disarm()
                }

                // 3. Same-name Bot removed and re-created (grant 1L -> 2L) before wire send -> 403, 0 HTTP requests sent
                activePage.set(NavigationOverlay.Page(ParityRoute.Plugins, alphaOwner))
                val requestsBeforeRegrant = server.requestCount
                pause.arm()
                try {
                    val pending = async(Dispatchers.IO) { runCatching { client.toggleToolset("alpha", "web", true) } }
                    assertTrue(pause.entered.await(5, TimeUnit.SECONDS))
                    owners["alpha"] = ownerFor(api, "alpha", grant = 2L)
                    pause.release.countDown()
                    val err = pending.await().exceptionOrNull()
                    assertTrue("Expected 403 ApiException, got $err", err is ApiException && err.httpCode == 403 && !err.maybeAccepted)
                    assertEquals(requestsBeforeRegrant, server.requestCount)
                } finally {
                    pause.disarm()
                }

                // 4. Authentication generation invalidated (same user re-login / session invalidated) -> 401, 0 HTTP requests sent
                val refreshedAlpha = ownerFor(api, "alpha", grant = 2L)
                owners["alpha"] = refreshedAlpha
                activePage.set(NavigationOverlay.Page(ParityRoute.Plugins, refreshedAlpha))
                val requestsBeforeAuthChange = server.requestCount
                pause.arm()
                try {
                    val pending = async(Dispatchers.IO) { runCatching { client.setSkillsWriteApproval("alpha", true) } }
                    assertTrue(pause.entered.await(5, TimeUnit.SECONDS))
                    api.nativeGateway.invalidateAuthentication()
                    pause.release.countDown()
                    val err = pending.await().exceptionOrNull()
                    assertTrue("Expected 401 ApiException, got $err", err is ApiException && err.httpCode == 401 && !err.maybeAccepted)
                    assertEquals(requestsBeforeAuthChange, server.requestCount)
                } finally {
                    pause.disarm()
                }
            }
        }

    @Test
    fun postReadRevocationAndTargetSwitchRejectStaleRestResponses() =
        runTest {
            withDashboardTestApi { server, api ->
                loadProfileDirectory(server, api, current = "default", profiles = listOf("default", "alpha", "beta"))
                val owners =
                    ConcurrentHashMap<String, TaskOwner>().apply {
                        put("default", ownerFor(api, "default", grant = 0L))
                        put("alpha", ownerFor(api, "alpha", grant = 0L))
                        put("beta", ownerFor(api, "beta", grant = 0L))
                    }
                val activePage = AtomicReference<NavigationOverlay.Page?>(NavigationOverlay.Page(ParityRoute.Plugins, owners["alpha"]))
                val client =
                    CapabilityManagementClient(
                        origin = api.origin,
                        client = api.authenticatedHttpClient,
                        identity = { api.identity },
                        access =
                            parityCapabilityAccess(
                                api = api,
                                ownerForBot = { owners[it] },
                                activePage = { activePage.get() },
                            ),
                    )

                // 1. Revoked while server is responding to GET /api/skills -> stale payload must not be returned
                val skillsEntered = CountDownLatch(1)
                val skillsRelease = CountDownLatch(1)
                val mcpEntered = CountDownLatch(1)
                val mcpRelease = CountDownLatch(1)
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when {
                                request.path?.startsWith("/api/skills") == true -> {
                                    skillsEntered.countDown()
                                    skillsRelease.await(5, TimeUnit.SECONDS)
                                    jsonResponse(JSONArray().put(JSONObject().put("name", "revoked-secret-skill")).toString())
                                }
                                request.path?.startsWith("/api/mcp/servers") == true -> {
                                    mcpEntered.countDown()
                                    mcpRelease.await(5, TimeUnit.SECONDS)
                                    jsonResponse(
                                        JSONObject()
                                            .put("servers", JSONArray().put(JSONObject().put("name", "stale-mcp").put("transport", "http")))
                                            .toString(),
                                    )
                                }
                                else -> MockResponse().setResponseCode(404)
                            }
                    }

                try {
                    val pendingSkills = async(Dispatchers.IO) { runCatching { client.listSkills("alpha") } }
                    assertTrue(skillsEntered.await(5, TimeUnit.SECONDS))
                    owners.remove("alpha")
                    skillsRelease.countDown()
                    val err = pendingSkills.await().exceptionOrNull()
                    assertTrue("Expected 403 after post-read revocation, got $err", err is ApiException && err.httpCode == 403)
                } finally {
                    skillsRelease.countDown()
                }

                // 2. Target page switched while server is responding to GET /api/mcp/servers -> 409, stale payload discarded
                val alphaOwner = ownerFor(api, "alpha", grant = 1L)
                owners["alpha"] = alphaOwner
                activePage.set(NavigationOverlay.Page(ParityRoute.Plugins, alphaOwner))
                try {
                    val pendingMcp = async(Dispatchers.IO) { runCatching { client.listMcpServers("alpha") } }
                    assertTrue(mcpEntered.await(5, TimeUnit.SECONDS))
                    activePage.set(NavigationOverlay.Page(ParityRoute.Plugins, owners["beta"]))
                    mcpRelease.countDown()
                    val err = pendingMcp.await().exceptionOrNull()
                    assertTrue("Expected 409 after post-read target switch, got $err", err is ApiException && err.httpCode == 409)
                } finally {
                    mcpRelease.countDown()
                }
            }
        }

    @Test
    fun delayedRpcCallsEnforceBeforeSendAndAfterReadRevocationAndTargetSwitch() =
        runTest {
            withDashboardTestApi { server, api ->
                loadProfileDirectory(server, api, current = "default", profiles = listOf("default", "alpha", "beta"))
                val owners =
                    ConcurrentHashMap<String, TaskOwner>().apply {
                        put("default", ownerFor(api, "default", grant = 0L))
                        put("alpha", ownerFor(api, "alpha", grant = 0L))
                        put("beta", ownerFor(api, "beta", grant = 0L))
                    }
                val activePage = AtomicReference<NavigationOverlay.Page?>(NavigationOverlay.Page(ParityRoute.Plugins, owners["alpha"]))

                val wireSentCount = AtomicInteger(0)
                val dialEntered = AtomicReference(CompletableDeferred<Unit>())
                val dialRelease = AtomicReference(CompletableDeferred<Unit>())
                val replyEntered = AtomicReference(CompletableDeferred<Unit>())
                val replyRelease = AtomicReference(CompletableDeferred<Unit>())
                val nextReply = AtomicReference(JSONObject().put("ok", true).put("message", "reloaded"))

                val rpc =
                    guardedCapabilityRpcCaller { _, _, _, beforeSend ->
                        dialEntered.get().complete(Unit)
                        dialRelease.get().await()
                        beforeSend()
                        wireSentCount.incrementAndGet()
                        replyEntered.get().complete(Unit)
                        replyRelease.get().await()
                        nextReply.get()
                    }

                val client =
                    CapabilityManagementClient(
                        origin = api.origin,
                        client = api.authenticatedHttpClient,
                        identity = { api.identity },
                        rpcCaller = rpc,
                        access =
                            parityCapabilityAccess(
                                api = api,
                                ownerForBot = { owners[it] },
                                activePage = { activePage.get() },
                            ),
                    )

                // 1. Revoked during RPC dial delay before beforeSend() -> 403, 0 RPC frames sent
                val pendingReload = async(Dispatchers.Default) { runCatching { client.reloadSkills("alpha") } }
                dialEntered.get().await()
                owners.remove("alpha")
                dialRelease.get().complete(Unit)
                val reloadErr = pendingReload.await().exceptionOrNull()
                assertTrue("Expected 403 before RPC send, got $reloadErr", reloadErr is ApiException && reloadErr.httpCode == 403)
                assertEquals(0, wireSentCount.get())

                // 2. Target page switched during RPC dial delay before beforeSend() -> 409, 0 RPC frames sent
                val alphaOwner = ownerFor(api, "alpha", grant = 1L)
                owners["alpha"] = alphaOwner
                activePage.set(NavigationOverlay.Page(ParityRoute.Plugins, alphaOwner))
                dialEntered.set(CompletableDeferred())
                dialRelease.set(CompletableDeferred())
                replyEntered.set(CompletableDeferred())
                replyRelease.set(CompletableDeferred())
                val pendingConnect = async(Dispatchers.Default) { runCatching { client.connectConnector("alpha", "github") } }
                dialEntered.get().await()
                activePage.set(NavigationOverlay.Page(ParityRoute.Plugins, owners["beta"]))
                dialRelease.get().complete(Unit)
                val switchErr = pendingConnect.await().exceptionOrNull()
                assertTrue("Expected 409 before RPC send, got $switchErr", switchErr is ApiException && switchErr.httpCode == 409)
                assertEquals(0, wireSentCount.get())

                // 3. Revoked after RPC frame was sent and before reply returns -> post-read 403 rejects stale reply
                activePage.set(NavigationOverlay.Page(ParityRoute.Plugins, alphaOwner))
                dialEntered.set(CompletableDeferred())
                dialRelease.set(CompletableDeferred<Unit>().apply { complete(Unit) })
                replyEntered.set(CompletableDeferred())
                replyRelease.set(CompletableDeferred())
                nextReply.set(
                    JSONObject().put(
                        "connectors",
                        JSONArray().put(JSONObject().put("connector", "github").put("status", "active")),
                    ),
                )
                val pendingList = async(Dispatchers.Default) { runCatching { client.listConnectors("alpha") } }
                replyEntered.get().await()
                assertEquals(1, wireSentCount.get())
                owners.remove("alpha")
                replyRelease.get().complete(Unit)
                val postReadErr = pendingList.await().exceptionOrNull()
                assertTrue("Expected 403 after RPC reply, got $postReadErr", postReadErr is ApiException && postReadErr.httpCode == 403)

                // 4. Mismatched profile in RPC reply -> 502
                val alphaOwner2 = ownerFor(api, "alpha", grant = 2L)
                owners["alpha"] = alphaOwner2
                activePage.set(NavigationOverlay.Page(ParityRoute.Plugins, alphaOwner2))
                dialEntered.set(CompletableDeferred())
                dialRelease.set(CompletableDeferred<Unit>().apply { complete(Unit) })
                replyEntered.set(CompletableDeferred())
                replyRelease.set(CompletableDeferred<Unit>().apply { complete(Unit) })
                nextReply.set(JSONObject().put("ok", true).put("profile", "default"))
                val mismatchErr = runCatching { client.reloadSkills("alpha") }.exceptionOrNull()
                assertTrue("Expected 502 on profile mismatch, got $mismatchErr", mismatchErr is ApiException && mismatchErr.httpCode == 502)
            }
        }

    @Test
    fun serverLevelPluginWritesBlockedForNonPrimaryBotAndAllowedOnlyForServerPrimary() =
        runTest {
            withDashboardTestApi { server, api ->
                loadProfileDirectory(server, api, current = "work", profiles = listOf("work", "default", "alpha"))
                val owners =
                    ConcurrentHashMap<String, TaskOwner>().apply {
                        put("work", ownerFor(api, "work", grant = 0L))
                        put("default", ownerFor(api, "default", grant = 0L))
                        put("alpha", ownerFor(api, "alpha", grant = 0L))
                    }
                val activePage = AtomicReference<NavigationOverlay.Page?>(NavigationOverlay.Page(ParityRoute.Plugins, owners["alpha"]))
                val client =
                    CapabilityManagementClient(
                        origin = api.origin,
                        client = api.authenticatedHttpClient,
                        identity = { api.identity },
                        access =
                            parityCapabilityAccess(
                                api = api,
                                ownerForBot = { owners[it] },
                                activePage = { activePage.get() },
                            ),
                    )

                // Server primary is dynamically "work" (never hardcoded "default")
                assertEquals("work", client.serverPrimaryProfile())
                assertTrue(client.isServerPrimaryProfile("work"))
                assertFalse(client.isServerPrimaryProfile("default"))
                assertFalse(client.isServerPrimaryProfile("alpha"))

                val requestsBeforeBlocked = server.requestCount

                // Every server-level plugin mutation must refuse explicit non-primary profiles (both "alpha" and "default")
                val blockedExplicit =
                    listOf(
                        runCatching { client.setPluginAutoUpdate(true, profile = "alpha") }.exceptionOrNull(),
                        runCatching { client.installAgentPlugin(catalogName = "spotify", profile = "alpha") }.exceptionOrNull(),
                        runCatching { client.enableAgentPlugin("spotify", profile = "alpha") }.exceptionOrNull(),
                        runCatching { client.disableAgentPlugin("spotify", profile = "alpha") }.exceptionOrNull(),
                        runCatching { client.updateAgentPlugin("spotify", profile = "alpha") }.exceptionOrNull(),
                        runCatching { client.updateAllAgentPlugins(profile = "alpha") }.exceptionOrNull(),
                        runCatching { client.removeAgentPlugin("spotify", profile = "alpha") }.exceptionOrNull(),
                        runCatching { client.enableAgentPlugin("spotify", profile = "default") }.exceptionOrNull(),
                    )
                blockedExplicit.forEach { err ->
                    assertTrue("Expected 403 refusal for non-primary Bot, got $err", err is ApiException && err.httpCode == 403)
                }

                // Even legacy callers omitting `profile` are blocked while active overlay page is bound to non-primary "alpha"
                val blockedImplicitEnable = runCatching { client.enableAgentPlugin("spotify") }.exceptionOrNull()
                val blockedImplicitAuto = runCatching { client.setPluginAutoUpdate(true) }.exceptionOrNull()
                assertTrue(blockedImplicitEnable is ApiException && blockedImplicitEnable.httpCode == 403)
                assertTrue(blockedImplicitAuto is ApiException && blockedImplicitAuto.httpCode == 403)
                assertEquals(requestsBeforeBlocked, server.requestCount)

                // Per-profile plugin operations on non-primary "alpha" still work with explicit ?profile=alpha
                server.enqueue(jsonResponse(JSONObject().put("ok", true).put("hidden", true).toString()))
                assertTrue(client.setPluginVisibility("alpha", "spotify", true))
                assertEquals("/api/dashboard/plugins/spotify/visibility?profile=alpha", server.takeRequest().path)

                server.enqueue(jsonResponse(JSONObject().put("ok", true).toString()))
                assertTrue(client.savePluginProviders("alpha", memoryProvider = "honcho"))
                assertEquals("/api/dashboard/plugin-providers?profile=alpha", server.takeRequest().path)

                server.enqueue(jsonResponse(JSONObject().put("ok", true).put("count", 2).toString()))
                assertEquals(2, client.rescanDashboardPlugins("alpha"))
                assertEquals("/api/dashboard/plugins/rescan?profile=alpha", server.takeRequest().path)

                // Server-primary Bot "work" is allowed to execute server-level plugin writes (without ?profile= on wire)
                activePage.set(NavigationOverlay.Page(ParityRoute.Plugins, owners["work"]))
                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("ok", true)
                            .put("plugin_name", "spotify")
                            .put("enabled", true)
                            .toString(),
                    ),
                )
                assertTrue(client.enableAgentPlugin("spotify", profile = "work").ok)
                assertEquals("/api/dashboard/agent-plugins/spotify/enable", server.takeRequest().path)

                server.enqueue(jsonResponse(JSONObject().put("auto_apply", true).put("check_hours", 6).toString()))
                assertTrue(client.setPluginAutoUpdate(true).autoApply)
                assertEquals("/api/dashboard/plugins/auto-update", server.takeRequest().path)

                // Revoking server primary "work" blocks both server-level reads and writes immediately
                owners.remove("work")
                assertFalse(client.isServerPrimaryProfile("work"))
                val reqBeforePrimaryRevoked = server.requestCount
                val catalogErr = runCatching { client.getPluginsCatalog() }.exceptionOrNull()
                val writeErr = runCatching { client.disableAgentPlugin("spotify", profile = "work") }.exceptionOrNull()
                assertTrue(catalogErr is ApiException && catalogErr.httpCode == 403)
                assertTrue(writeErr is ApiException && writeErr.httpCode == 403)
                assertEquals(reqBeforePrimaryRevoked, server.requestCount)
            }
        }

    @Test
    fun offlineRouteChangeAndWildcardProfilesRefuseWritesWithoutReplay() =
        runTest {
            withDashboardTestApi { server, api ->
                val disconnected = AtomicBoolean(false)
                val routeEpoch = AtomicLong(1L)
                val pause = PausableInterceptor()
                val delayedHttp =
                    api.authenticatedHttpClient
                        .newBuilder()
                        .addInterceptor(pause)
                        .build()
                val client =
                    CapabilityManagementClient(
                        origin = api.origin,
                        client = delayedHttp,
                        identity = { api.identity },
                        access =
                            IdentityCapabilityAccess(
                                identity = { api.identity },
                                routeEpoch = { routeEpoch.get() },
                                isDisconnected = { disconnected.get() },
                            ),
                    )

                // Wildcard/alias profile selectors must never reach the server
                val allErr = runCatching { client.listSkills("all") }.exceptionOrNull()
                val currentErr = runCatching { client.listSkills("current") }.exceptionOrNull()
                assertTrue(allErr is ApiException && allErr.httpCode == 400)
                assertTrue(currentErr is ApiException && currentErr.httpCode == 400)
                assertEquals(0, server.requestCount)

                // Offline blocks write immediately with 0 requests
                disconnected.set(true)
                val offlineErr = runCatching { client.toggleSkill("alpha", "deploy", true) }.exceptionOrNull()
                assertTrue(offlineErr is ApiException && offlineErr.httpCode == 503 && !offlineErr.maybeAccepted)
                assertEquals(0, server.requestCount)

                // Network reconnect/route change while write is delayed aborts before wire without replay
                disconnected.set(false)
                pause.arm()
                try {
                    val pending = async(Dispatchers.IO) { runCatching { client.toggleSkill("alpha", "deploy", true) } }
                    assertTrue(pause.entered.await(5, TimeUnit.SECONDS))
                    routeEpoch.set(2L)
                    pause.release.countDown()
                    val routeErr = pending.await().exceptionOrNull()
                    assertTrue(routeErr is ApiException && routeErr.httpCode == 503 && !routeErr.maybeAccepted)
                    assertEquals(0, server.requestCount)
                } finally {
                    pause.disarm()
                }
            }
        }

    @Test
    fun parityCapabilityAccessEnforcesRateLimitRetryAfterAppRestrictionAndOfflinePreSend() =
        runTest {
            withDashboardTestApi { server, api ->
                loadProfileDirectory(server, api, current = "default", profiles = listOf("default", "alpha"))
                val owners = mapOf("default" to ownerFor(api, "default", 0L), "alpha" to ownerFor(api, "alpha", 0L))
                val client =
                    CapabilityManagementClient(
                        origin = api.origin,
                        client = api.authenticatedHttpClient,
                        identity = { api.identity },
                        access = parityCapabilityAccess(api = api, ownerForBot = { owners[it] }),
                    )

                // Record a server-specified 429 Retry-After on skills toggle & skills list targets.
                val toggleTarget = api.services.rest("/api/skills/toggle", "PUT", "alpha")
                api.services.begin(toggleTarget).failure(ServiceIssue.RATE_LIMITED, retryAfterMs = 60_000L)
                val listTarget = api.services.rest("/api/skills", "GET", "alpha")
                api.services.begin(listTarget).failure(ServiceIssue.RATE_LIMITED, retryAfterMs = 60_000L)

                val requestsBefore = server.requestCount
                val writeRateErr = runCatching { client.toggleSkill("alpha", "deploy", true) }.exceptionOrNull()
                assertTrue(
                    "Rate-limited write must fail pre-send with 429, got $writeRateErr",
                    writeRateErr is ApiException && writeRateErr.httpCode == 429 && !writeRateErr.maybeAccepted,
                )
                val readRateErr = runCatching { client.listSkills("alpha") }.exceptionOrNull()
                assertTrue(
                    "Rate-limited read must fail pre-send with 429, got $readRateErr",
                    readRateErr is ApiException && readRateErr.httpCode == 429,
                )
                assertEquals("Zero outbound requests while Retry-After backoff is active", requestsBefore, server.requestCount)

                // App-restricted network must block both reads and writes with 0 wire bytes.
                api.services.forget(toggleTarget)
                api.services.forget(listTarget)
                val pluginsTarget = api.services.rest("/api/dashboard/plugins/hub", "GET", "default")
                api.services.begin(pluginsTarget).failure(ServiceIssue.APP_RESTRICTED)
                val restrictedErr = runCatching { client.getPluginsHub("default") }.exceptionOrNull()
                assertTrue(
                    "APP_RESTRICTED must fail closed pre-send, got $restrictedErr",
                    restrictedErr is ApiException && restrictedErr.httpCode == 503 && !restrictedErr.retryable,
                )
                assertEquals(requestsBefore, server.requestCount)
            }
        }

    private suspend fun loadProfileDirectory(
        server: MockWebServer,
        api: Api,
        current: String,
        profiles: List<String>,
    ) {
        server.enqueue(
            jsonResponse(
                JSONObject()
                    .put("profiles", JSONArray().apply { profiles.forEach { put(JSONObject().put("name", it)) } })
                    .toString(),
            ),
        )
        server.enqueue(jsonResponse(JSONObject().put("current", current).put("active", current).toString()))
        // The loopback HTTPS call uses a real socket. Do not advance its timeout on the virtual test clock.
        withContext(Dispatchers.IO) { api.nativeGateway.profileDirectory() }
        server.takeRequest()
        server.takeRequest()
    }

    private fun ownerFor(
        api: Api,
        profile: String,
        grant: Long,
    ): TaskOwner =
        TaskOwner(
            server = api.origin.toString().trimEnd('/'),
            account = requireNotNull(api.taskAccountKey()),
            login = 1,
            authentication = api.nativeGateway.authenticationGeneration,
            profile = profile,
            grant = grant,
            profileEpoch = 0L to 0L,
        )

    private fun jsonResponse(body: String): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(body)
}
