package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class Batch962BackoffAndSpeedTest {
    @Test
    fun accountProbeBackoffSurvivesTempApiDeactivationUntilRetryAfterElapses() =
        runBlocking {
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
            val nowMs = AtomicLong(1_000L)
            val backoff = AccountProbeBackoff(elapsedMs = { nowMs.get() })
            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("localhost")
                        .build()
                val originKey = origin.toString()
                val credStore =
                    object : NativeCredentialStore {
                        private var saved: NativeCredentials? =
                            NativeCredentials(
                                accessToken = "access-tok",
                                refreshToken = "refresh-tok",
                                expiresAtSeconds = System.currentTimeMillis() / 1000L + 3600L,
                                userId = "user-1",
                                provider = "nous",
                            )

                        override fun read(): NativeCredentials? = saved

                        override fun write(credentials: NativeCredentials?) {
                            saved = credentials
                        }
                    }
                val tempApi429 = Api(origin, http, HermesNativeAuth(origin, http, credStore), photoContext = null, phone = null)
                val tempApi503 = Api(origin, http, HermesNativeAuth(origin, http, credStore), photoContext = null, phone = null)
                try {
                    server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "60"))
                    val failure429 = runCatching { tempApi429.capabilities.accountInfo() }.exceptionOrNull() as? ApiException
                    assertEquals(429, failure429?.httpCode)
                    assertEquals("60", failure429?.retryAfterHeader)
                    // Preserve backoff right before deactivate() retires tempApi429.services.
                    val identityA = tempApi429.identity
                    val identityB = NativeAccountIdentity(userId = "user-2", provider = "nous")
                    backoff.preserveFrom(originKey, tempApi429, failure429)
                    tempApi429.deactivate()

                    assertTrue(backoff.isBlocked(originKey, identityA))
                    assertFalse("Different account on same origin must stay unaffected", backoff.isBlocked(originKey, identityB))
                    nowMs.addAndGet(15_000L)
                    assertTrue("Returning to account A at 15s must still be blocked", backoff.isBlocked(originKey, identityA))
                    nowMs.addAndGet(15_000L)
                    assertTrue(backoff.isBlocked(originKey, identityA))
                    nowMs.addAndGet(31_000L)
                    assertFalse(backoff.isBlocked(originKey, identityA))

                    server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "45"))
                    val failure503 = runCatching { tempApi503.capabilities.accountInfo() }.exceptionOrNull() as? ApiException
                    assertEquals(503, failure503?.httpCode)
                    assertEquals("45", failure503?.retryAfterHeader)
                    backoff.preserveFrom(originKey, tempApi503, failure503)
                    tempApi503.deactivate()

                    assertTrue(backoff.isBlocked(originKey, identityA))
                    nowMs.addAndGet(30_000L)
                    assertTrue(backoff.isBlocked(originKey, identityA))
                    nowMs.addAndGet(16_000L)
                    assertFalse(backoff.isBlocked(originKey, identityA))
                } finally {
                    tempApi429.deactivate()
                    tempApi503.deactivate()
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun richMediaEmbedCacheDoesNotEvictOrCancelActiveReaderPast64Entries() =
        runBlocking {
            val wifi = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true)
            val routes = MutableStateFlow(wifi)
            val services = ServiceAvailability(routes = routes)
            val consent = RichEmbedConsentStore(initialMode = RichEmbedPrivacyMode.ALWAYS)
            val firstStarted = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val dispatcher =
                Dispatcher().apply {
                    maxRequests = 128
                    maxRequestsPerHost = 128
                }
            val transport =
                OkHttpClient
                    .Builder()
                    .dispatcher(dispatcher)
                    .addInterceptor { chain ->
                        val path = chain.request().url.encodedPath
                        if (path == "/embed/0") {
                            firstStarted.countDown()
                            assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                        }
                        Response
                            .Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("Content-Type", "application/json")
                            .body("""{"title":"title-$path"}""".toResponseBody("application/json".toMediaType()))
                            .build()
                    }.build()
            val client = RichEmbedMetadataClient(consent, transport, allowLoopbackForTest = true, services = services)
            try {
                fun descriptor(index: Int) =
                    RichUrlEmbedDescriptor(
                        provider = RichEmbedProvider.GENERIC_WEB,
                        canonicalUrl = "https://example.com/item/$index",
                        host = "example.com",
                        oEmbedEndpoint = "https://example.com/embed/$index",
                    )

                val firstJob = async(Dispatchers.IO) { client.fetchMetadata("acct", descriptor(0)) }
                assertTrue(firstStarted.await(5, TimeUnit.SECONDS))

                val others =
                    (1..80)
                        .map { index ->
                            async(Dispatchers.IO) {
                                client.fetchMetadata("acct", descriptor(index))
                            }
                        }.awaitAll()
                assertTrue(others.all { it is RichEmbedFetchResult.Loaded })

                releaseFirst.countDown()
                val firstResult = firstJob.await()
                assertTrue("Expected Loaded but got $firstResult", firstResult is RichEmbedFetchResult.Loaded)
                assertEquals("title-/embed/0", (firstResult as RichEmbedFetchResult.Loaded).metadata.title)
            } finally {
                transport.dispatcher.executorService.shutdown()
                transport.connectionPool.evictAll()
            }
        }

    @Test
    fun restoreSelectedModelSettingsRefreshesServiceTierEvenWithoutSavedPreferences() =
        runBlocking {
            val configGets = AtomicInteger(0)
            var currentModel = "model-b"
            var tierOptions = listOf("normal", "fast")
            val fixture =
                AuthoritySocketFixture { method, params ->
                    if (method == "config.get" && params.optString("key") == "service_tier") {
                        configGets.incrementAndGet()
                        JSONObject()
                            .put("profile", "default")
                            .put("session_id", "a")
                            .put("value", if ("normal" in tierOptions) "normal" else JSONObject.NULL)
                            .put("options", JSONArray(tierOptions))
                    } else {
                        JSONObject()
                    }
                }

            fun resumeFor(model: String) =
                JSONObject()
                    .put("session_id", "a")
                    .put("replay_epoch", "epoch")
                    .put("last_sequence", 0L)
                    .put("subscription_id", "sub")
                    .put("running", false)
                    .put("execution_generation", 4L)
                    .put("provider", "anthropic")
                    .put("model", model)
                    .put("pending", JSONArray())

            fixture.resumeSnapshot = resumeFor(currentModel)
            val handle = fixture.attach(receivePrompts = false, control = true)
            val base = "https://127.0.0.1/".toHttpUrl()
            val http = OkHttpClient()
            val gateway = NativeGateway(base, http, accountIdentity = { fixture.owner.accountKey })
            val control =
                SessionControlClient(
                    base,
                    http,
                    gateway,
                    fixture.owner.accountKey,
                    GatewayCapabilityCache(),
                    SessionWriteCoordinator(),
                )
            val noPrefs =
                RestoredModelSelection(
                    reasoningEffort = null,
                    fastMode = null,
                    restoredReasoning = false,
                    restoredFastMode = false,
                )
            try {
                val resB =
                    control.restoreSelectedModelSettings(
                        connection = handle,
                        connectionGeneration = 0L,
                        profile = "default",
                        sid = "a",
                        model = SessionModelApplied("model-b", "anthropic", revision = 1L),
                        wanted = noPrefs,
                        beforeSend = {},
                    )
                assertTrue(resB.complete)
                assertEquals(1, configGets.get())
                val stateB = (resB.tierResult as CachedProbeResult.Available).value
                assertEquals(listOf("normal", "fast"), stateB.options)
                assertTrue(stateB.canToggleFast)

                currentModel = "model-c"
                tierOptions = emptyList()
                fixture.resumeSnapshot = resumeFor(currentModel)
                val resC =
                    control.restoreSelectedModelSettings(
                        connection = handle,
                        connectionGeneration = 0L,
                        profile = "default",
                        sid = "a",
                        model = SessionModelApplied("model-c", "anthropic", revision = 2L),
                        wanted = noPrefs,
                        beforeSend = {},
                    )
                assertTrue(resC.complete)
                assertEquals(2, configGets.get())
                val stateC = (resC.tierResult as CachedProbeResult.Available).value
                assertTrue(stateC.options.isEmpty())
                assertFalse(stateC.canToggleFast)
            } finally {
                handle.close()
                http.dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
            }
        }

    @Test
    fun cloudMachineAndAgentProjectorsValidateAccountsMachinesAndRejectDotTraversalIds() {
        val validAccounts =
            JSONObject().put(
                "accounts",
                JSONArray().put(
                    JSONObject()
                        .put("state", "ready")
                        .put("account", JSONObject().put("id", "acct-1").put("label", "Primary").put("canConnect", true))
                        .put(
                            "machines",
                            JSONArray().put(
                                JSONObject()
                                    .put("id", "agent-01")
                                    .put("accountId", "acct-1")
                                    .put("name", "Cloud Box")
                                    .put("status", "running")
                                    .put("dashboardUrl", "https://box.agents.nousresearch.com"),
                            ),
                        ),
                ),
            )
        assertEquals("agent-01", projectCloudMachines(validAccounts).machines.single().id)
        assertEquals("agent-01", projectCloudAgents(validAccounts).agents.single().id)

        for (badId in listOf(".", "..", "../evil", "bad/id")) {
            val badPayload =
                JSONObject().put(
                    "accounts",
                    JSONArray().put(
                        JSONObject()
                            .put("state", "ready")
                            .put("account", JSONObject().put("id", "acct-1").put("label", "Primary").put("canConnect", true))
                            .put(
                                "machines",
                                JSONArray().put(
                                    JSONObject().put("id", badId).put("accountId", "acct-1").put("name", "Evil"),
                                ),
                            ),
                    ),
                )
            val machinesSnap = projectCloudMachines(badPayload)
            assertTrue("projectCloudMachines must drop invalid id=$badId", machinesSnap.machines.isEmpty())
            assertTrue(machinesSnap.error != null)
            assertTrue(
                "projectCloudAgents must reject invalid id=$badId",
                runCatching { projectCloudAgents(badPayload) }.exceptionOrNull() is ApiException,
            )
            assertTrue(
                "projectCloudAgents top-level must reject invalid id=$badId",
                runCatching {
                    projectCloudAgents(JSONObject().put("agents", JSONArray().put(JSONObject().put("id", badId))))
                }.exceptionOrNull() is ApiException,
            )
        }

        val mismatchedAccount =
            JSONObject().put(
                "accounts",
                JSONArray().put(
                    JSONObject()
                        .put("state", "ready")
                        .put("account", JSONObject().put("id", "acct-1").put("label", "Primary").put("canConnect", true))
                        .put(
                            "machines",
                            JSONArray().put(
                                JSONObject().put("id", "agent-02").put("accountId", "acct-other").put("name", "Wrong Owner"),
                            ),
                        ),
                ),
            )
        assertTrue(projectCloudMachines(mismatchedAccount).machines.isEmpty())
        assertTrue(runCatching { projectCloudAgents(mismatchedAccount) }.exceptionOrNull() is ApiException)
    }

    @Test
    fun cloudAgentConnectReadsSelectedAccountAndMachineAndNeverSilentlyReportsMissingAsConnected() {
        val accountsConnect =
            JSONObject().put(
                "accounts",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("account", JSONObject().put("id", "acct-1"))
                            .put(
                                "machines",
                                JSONArray().put(
                                    JSONObject()
                                        .put("id", "agent-01")
                                        .put("accountId", "acct-1")
                                        .put("connectionId", "conn-1")
                                        .put("dashboardUrl", "https://one.agents.nousresearch.com")
                                        .put("status", "connected"),
                                ),
                            ),
                    ).put(
                        JSONObject()
                            .put("account", JSONObject().put("id", "acct-2"))
                            .put(
                                "machines",
                                JSONArray().put(
                                    JSONObject()
                                        .put("id", "agent-02")
                                        .put("accountId", "acct-2")
                                        .put("connectionId", "conn-2")
                                        .put("dashboardUrl", "https://two.agents.nousresearch.com")
                                        .put("status", "connected"),
                                ),
                            ),
                    ),
            )
        val selected = projectCloudAgentConnect("agent-02", accountsConnect, accountId = "acct-2")
        assertTrue(selected.ok)
        assertEquals("conn-2", selected.connectionId)
        assertEquals("https://two.agents.nousresearch.com", selected.dashboardUrl)

        // Wrong account or missing machine MUST fail closed (never report connected).
        assertTrue(
            runCatching {
                projectCloudAgentConnect("agent-02", accountsConnect, accountId = "acct-1")
            }.exceptionOrNull() is ApiException,
        )
        assertTrue(
            runCatching {
                projectCloudAgentConnect("agent-missing", accountsConnect, accountId = "acct-1")
            }.exceptionOrNull() is ApiException,
        )

        val missingFlag =
            JSONObject().put(
                "accounts",
                JSONArray().put(
                    JSONObject()
                        .put("account", JSONObject().put("id", "acct-1"))
                        .put(
                            "machines",
                            JSONArray().put(
                                JSONObject().put("id", "agent-01").put("accountId", "acct-1").put("missing", true),
                            ),
                        ),
                ),
            )
        val notConnected = projectCloudAgentConnect("agent-01", missingFlag, accountId = "acct-1")
        assertFalse(notConnected.ok)
        assertEquals("missing", notConnected.status)
    }

    @Test
    fun switchSequenceGateInvalidatesLateClickAWhenBStartsDuringPreWorkAndNeverFallsBackToA() =
        runBlocking {
            suspend fun runClick(
                gate: SwitchSequenceGate,
                target: String,
                preWork: suspend () -> Unit,
                succeeds: Boolean,
                commit: (String) -> Unit,
            ): Pair<Long, String> {
                val ticket = gate.begin()
                preWork()
                if (!gate.isCurrent(ticket)) return ticket to "cancelled"
                if (!succeeds) return ticket to "failed"
                commit(target)
                gate.invalidate()
                return ticket to "switched:$target"
            }

            // Case 1: B starts and completes while A is awaiting pre-work, then late A releases -> B wins cleanly.
            val gate1 = SwitchSequenceGate()
            var active1 = "origin"
            val effects1 = java.util.Collections.synchronizedList(mutableListOf<String>())
            val aStarted1 = CountDownLatch(1)
            val aGate1 = CountDownLatch(1)
            val jobA1 =
                async(Dispatchers.IO) {
                    runClick(
                        gate = gate1,
                        target = "A",
                        preWork = {
                            aStarted1.countDown()
                            aGate1.await(5, TimeUnit.SECONDS)
                        },
                        succeeds = true,
                        commit = {
                            effects1 += "commit:$it"
                            active1 = it
                        },
                    )
                }
            assertTrue(aStarted1.await(5, TimeUnit.SECONDS))
            val resultB1 =
                runClick(
                    gate = gate1,
                    target = "B",
                    preWork = {},
                    succeeds = true,
                    commit = {
                        effects1 += "commit:$it"
                        active1 = it
                    },
                )
            aGate1.countDown()
            assertEquals("switched:B", resultB1.second)
            assertEquals("cancelled", jobA1.await().second)
            assertEquals("B", active1)
            assertEquals(listOf("commit:B"), effects1.toList())

            // Case 2: B fails while A is still awaiting -> stays on original account, never falls back to A.
            val gate2 = SwitchSequenceGate()
            var active2 = "origin"
            val effects2 = java.util.Collections.synchronizedList(mutableListOf<String>())
            val aStarted2 = CountDownLatch(1)
            val aGate2 = CountDownLatch(1)
            val jobA2 =
                async(Dispatchers.IO) {
                    runClick(
                        gate = gate2,
                        target = "A",
                        preWork = {
                            aStarted2.countDown()
                            aGate2.await(5, TimeUnit.SECONDS)
                        },
                        succeeds = true,
                        commit = {
                            effects2 += "commit:$it"
                            active2 = it
                        },
                    )
                }
            assertTrue(aStarted2.await(5, TimeUnit.SECONDS))
            val resultB2 =
                runClick(
                    gate = gate2,
                    target = "B",
                    preWork = {},
                    succeeds = false,
                    commit = {
                        effects2 += "commit:$it"
                        active2 = it
                    },
                )
            aGate2.countDown()
            assertEquals("failed", resultB2.second)
            assertEquals("cancelled", jobA2.await().second)
            assertEquals("origin", active2)
            assertTrue(effects2.isEmpty())
        }

    @Test
    fun switchSequenceGateOwnerTrackingAvoidsStuckLockAndProtectsNewerHolder() {
        val gate = SwitchSequenceGate()
        val seqA = gate.begin()
        assertTrue(gate.claimOwnerIfCurrent(seqA))
        // B advances sequence but fails before claiming ownership -> A's finally must release switching.
        val seqB = gate.begin()
        assertFalse(gate.isCurrent(seqA))
        assertTrue(gate.isCurrent(seqB))
        assertTrue(gate.releaseOwner(seqA))

        // C claims ownership before A finishes -> A's release must NOT clear C's lock.
        val seqC = gate.begin()
        assertFalse(gate.claimOwnerIfCurrent(seqB))
        assertTrue(gate.claimOwnerIfCurrent(seqC))
        assertFalse(gate.releaseOwner(seqB))
        assertTrue(gate.releaseOwner(seqC))
        assertFalse(gate.releaseOwner(seqC))
    }
}
