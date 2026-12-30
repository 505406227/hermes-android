package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class AnalyticsColdStartDedupTest {
    @Test
    fun concurrentCallsForSameKeyCoalesceIntoSingleHttpRequest() =
        withHttpsServer { server, origin, http ->
            val usageRequests = AtomicInteger(0)
            val firstInFlight = CountDownLatch(1)
            val release = CountDownLatch(1)
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                        return when (url.encodedPath) {
                            "/api/analytics/usage" -> {
                                if (usageRequests.incrementAndGet() == 1) {
                                    firstInFlight.countDown()
                                    release.await(5, TimeUnit.SECONDS)
                                }
                                usageResponse(
                                    days = url.queryParameter("days")?.toInt() ?: 7,
                                    profile = url.queryParameter("profile").orEmpty(),
                                    inputTokens = 1200L,
                                    outputTokens = 300L,
                                    costUsd = 0.25,
                                    sessions = 3,
                                )
                            }
                            "/api/analytics/models" ->
                                MockResponse()
                                    .setResponseCode(200)
                                    .setHeader("Content-Type", "application/json")
                                    .setBody("""{"period_days":7,"profile":"alpha","models":[]}""")
                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                }
            val client = AnalyticsAndPreviewClient(origin, http, "acct-1", GatewayCapabilityCache())
            runBlocking {
                withTimeout(10_000L) {
                    val d1 = async(start = CoroutineStart.UNDISPATCHED) { client.fetchAnalytics("alpha", 7) {} }
                    val d2 = async(start = CoroutineStart.UNDISPATCHED) { client.fetchEnhancedAnalytics("alpha", 7) }
                    val d3 = async(start = CoroutineStart.UNDISPATCHED) { client.fetchAnalytics("alpha", 7) {} }
                    try {
                        assertTrue(firstInFlight.await(5, TimeUnit.SECONDS))
                    } finally {
                        release.countDown()
                    }
                    val r1 = d1.await()
                    val r2 = d2.await()
                    val r3 = d3.await()
                    assertEquals(1, usageRequests.get())
                    val s1 = (r1 as CachedProbeResult.Available).value
                    val s2 = (r2 as CachedProbeResult.Available).value
                    val s3 = (r3 as CachedProbeResult.Available).value
                    assertEquals(1500L, s1.totalTokens)
                    assertEquals(1500L, s2.totalTokens)
                    assertEquals(1500L, s3.totalTokens)
                    assertEquals(0.25, s1.totalCostUsd, 0.0001)
                    assertEquals(0.25, s2.estimatedCostUsd ?: -1.0, 0.0001)
                    assertEquals(0.25, s3.totalCostUsd, 0.0001)
                    assertEquals(3, s1.totalSessions)
                    assertEquals(3, s3.totalSessions)
                }
            }
        }

    @Test
    fun distinctProfilesDaysAndAuthGenerationsNeverCoalesce() =
        withHttpsServer { server, origin, http ->
            val usageRequests = AtomicInteger(0)
            var barrier = CountDownLatch(2)
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                        if (url.encodedPath != "/api/analytics/usage") {
                            return MockResponse().setResponseCode(404)
                        }
                        val seq = usageRequests.incrementAndGet()
                        val days = url.queryParameter("days")?.toInt() ?: 0
                        val profile = url.queryParameter("profile").orEmpty()
                        val gate = barrier
                        gate.countDown()
                        if (!gate.await(5, TimeUnit.SECONDS)) {
                            return MockResponse().setResponseCode(504)
                        }
                        val inputTokens =
                            when {
                                profile == "alpha" && days == 7 -> 1000L + seq
                                profile == "beta" && days == 7 -> 2000L
                                profile == "alpha" && days == 30 -> 3000L
                                else -> 0L
                            }
                        return usageResponse(
                            days = days,
                            profile = profile,
                            inputTokens = inputTokens,
                            outputTokens = 0L,
                            costUsd = 0.1,
                            sessions = 1,
                        )
                    }
                }
            val authGen = AtomicLong(1L)
            val client =
                AnalyticsAndPreviewClient(
                    origin = origin,
                    client = http,
                    accountKey = "acct-1",
                    capabilityCache = GatewayCapabilityCache(),
                    authGeneration = { authGen.get() },
                )
            runBlocking {
                withTimeout(10_000L) {
                    // Distinct profiles: alpha vs beta
                    val alpha = async(start = CoroutineStart.UNDISPATCHED) { client.fetchAnalytics("alpha", 7) {} }
                    val beta = async(start = CoroutineStart.UNDISPATCHED) { client.fetchAnalytics("beta", 7) {} }
                    val alphaSnap = (alpha.await() as CachedProbeResult.Available).value
                    val betaSnap = (beta.await() as CachedProbeResult.Available).value
                    assertEquals(2000L, betaSnap.totalTokens)
                    assertTrue(alphaSnap.totalTokens in 1001L..1002L)

                    // Distinct days query param: 7 vs 30
                    barrier = CountDownLatch(2)
                    val days7 = async(start = CoroutineStart.UNDISPATCHED) { client.fetchAnalytics("alpha", 7) {} }
                    val days30 = async(start = CoroutineStart.UNDISPATCHED) { client.fetchAnalytics("alpha", 30) {} }
                    assertTrue((days7.await() as CachedProbeResult.Available).value.totalTokens in 1003L..1004L)
                    assertEquals(3000L, (days30.await() as CachedProbeResult.Available).value.totalTokens)

                    // Distinct authGeneration: 1L vs 2L
                    barrier = CountDownLatch(2)
                    authGen.set(1L)
                    val gen1 = async(start = CoroutineStart.UNDISPATCHED) { client.fetchAnalytics("alpha", 7) {} }
                    authGen.set(2L)
                    val gen2 = async(start = CoroutineStart.UNDISPATCHED) { client.fetchAnalytics("alpha", 7) {} }
                    val g1Tokens = (gen1.await() as CachedProbeResult.Available).value.totalTokens
                    val g2Tokens = (gen2.await() as CachedProbeResult.Available).value.totalTokens
                    assertTrue(g1Tokens != g2Tokens)
                    assertEquals(6, usageRequests.get())
                }
            }
        }

    @Test
    fun subsequentCallAfterCompletionIssuesFreshHttpRequest() =
        withHttpsServer { server, origin, http ->
            val usageRequests = AtomicInteger(0)
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                        if (url.encodedPath != "/api/analytics/usage") {
                            return MockResponse().setResponseCode(404)
                        }
                        val attempt = usageRequests.incrementAndGet()
                        return usageResponse(
                            days = 7,
                            profile = "alpha",
                            inputTokens = attempt * 1000L,
                            outputTokens = 0L,
                            costUsd = attempt * 0.1,
                            sessions = attempt,
                        )
                    }
                }
            val client = AnalyticsAndPreviewClient(origin, http, "acct-1", GatewayCapabilityCache())
            runBlocking {
                withTimeout(10_000L) {
                    val first = (client.fetchAnalytics("alpha", 7) {} as CachedProbeResult.Available).value
                    val second = (client.fetchAnalytics("alpha", 7) {} as CachedProbeResult.Available).value
                    assertEquals(2, usageRequests.get())
                    assertEquals(1000L, first.totalTokens)
                    assertEquals(2000L, second.totalTokens)
                }
            }
        }

    @Test
    fun leaderFailureAndCancellationClearSlotForSubsequentRequests() =
        withHttpsServer { server, origin, http ->
            val usageRequests = AtomicInteger(0)
            val failureInFlight = CountDownLatch(1)
            val releaseFailure = CountDownLatch(1)
            val cancelInFlight = CountDownLatch(1)
            val releaseCancelled = CountDownLatch(1)
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                        if (url.encodedPath != "/api/analytics/usage") {
                            return MockResponse().setResponseCode(404)
                        }
                        return when (usageRequests.incrementAndGet()) {
                            1 -> {
                                failureInFlight.countDown()
                                releaseFailure.await(5, TimeUnit.SECONDS)
                                MockResponse().setResponseCode(503)
                            }
                            2 ->
                                usageResponse(
                                    days = 7,
                                    profile = "alpha",
                                    inputTokens = 4200L,
                                    outputTokens = 0L,
                                    costUsd = 0.4,
                                    sessions = 4,
                                )
                            3 -> {
                                cancelInFlight.countDown()
                                releaseCancelled.await(5, TimeUnit.SECONDS)
                                usageResponse(
                                    days = 7,
                                    profile = "alpha",
                                    inputTokens = 1L,
                                    outputTokens = 0L,
                                    costUsd = 0.0,
                                    sessions = 1,
                                )
                            }
                            4 ->
                                usageResponse(
                                    days = 7,
                                    profile = "alpha",
                                    inputTokens = 5500L,
                                    outputTokens = 0L,
                                    costUsd = 0.5,
                                    sessions = 5,
                                )
                            else ->
                                usageResponse(
                                    days = 7,
                                    profile = "alpha",
                                    inputTokens = 6600L,
                                    outputTokens = 0L,
                                    costUsd = 0.6,
                                    sessions = 6,
                                )
                        }
                    }
                }
            val client = AnalyticsAndPreviewClient(origin, http, "acct-1", GatewayCapabilityCache())
            runBlocking {
                withTimeout(10_000L) {
                    // 1) Leader failure clears slot and propagates to waiter; next call succeeds.
                    val failLeader = async(start = CoroutineStart.UNDISPATCHED) { client.fetchAnalytics("alpha", 7) {} }
                    val failWaiter = async(start = CoroutineStart.UNDISPATCHED) { client.fetchAnalytics("alpha", 7) {} }
                    try {
                        assertTrue(failureInFlight.await(5, TimeUnit.SECONDS))
                    } finally {
                        releaseFailure.countDown()
                    }
                    assertTrue(failLeader.await() is CachedProbeResult.TransientFailure)
                    assertTrue(failWaiter.await() is CachedProbeResult.TransientFailure)
                    val afterFailure = (client.fetchAnalytics("alpha", 7) {} as CachedProbeResult.Available).value
                    assertEquals(4200L, afterFailure.totalTokens)
                    assertEquals(2, usageRequests.get())

                    // 2) Leader cancellation clears slot; surviving waiter retries cleanly and succeeds.
                    val cancelLeader = async(start = CoroutineStart.UNDISPATCHED) { client.fetchAnalytics("alpha", 7) {} }
                    val survivingWaiter = async(start = CoroutineStart.UNDISPATCHED) { client.fetchAnalytics("alpha", 7) {} }
                    try {
                        assertTrue(cancelInFlight.await(5, TimeUnit.SECONDS))
                        cancelLeader.cancel()
                        cancelLeader.join()
                    } finally {
                        releaseCancelled.countDown()
                    }
                    assertTrue(cancelLeader.isCancelled)
                    val recovered = (survivingWaiter.await() as CachedProbeResult.Available).value
                    assertEquals(5500L, recovered.totalTokens)
                    assertEquals(4, usageRequests.get())

                    // 3) Slot remains clean for subsequent calls after leader cancellation.
                    val afterCancel = (client.fetchAnalytics("alpha", 7) {} as CachedProbeResult.Available).value
                    assertEquals(6600L, afterCancel.totalTokens)
                    assertEquals(5, usageRequests.get())
                }
            }
        }

    @Test
    fun sharedFlightCancellingOneCallerKeepsUpstreamAliveForSurvivingCaller() =
        withHttpsServer { server, origin, http ->
            val usageRequests = AtomicInteger(0)
            val firstInFlight = CountDownLatch(1)
            val release = CountDownLatch(1)
            val upstreamCanceled = AtomicBoolean(false)
            val observedHttp =
                http
                    .newBuilder()
                    .eventListener(
                        object : EventListener() {
                            override fun canceled(call: Call) {
                                upstreamCanceled.set(true)
                            }
                        },
                    ).build()
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                        if (url.encodedPath != "/api/analytics/usage") {
                            return MockResponse().setResponseCode(404)
                        }
                        if (usageRequests.incrementAndGet() == 1) {
                            firstInFlight.countDown()
                            release.await(5, TimeUnit.SECONDS)
                        }
                        return usageResponse(
                            days = 7,
                            profile = "alpha",
                            inputTokens = 3300L,
                            outputTokens = 0L,
                            costUsd = 0.3,
                            sessions = 3,
                        )
                    }
                }
            val flightScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val client =
                AnalyticsAndPreviewClient(
                    origin = origin,
                    client = observedHttp,
                    accountKey = "acct-1",
                    capabilityCache = GatewayCapabilityCache(),
                    flightScope = flightScope,
                )
            try {
                runBlocking {
                    withTimeout(10_000L) {
                        val caller1 = async(start = CoroutineStart.UNDISPATCHED) { client.fetchAnalytics("alpha", 7) {} }
                        val caller2 = async(start = CoroutineStart.UNDISPATCHED) { client.fetchAnalytics("alpha", 7) {} }
                        try {
                            assertTrue(firstInFlight.await(5, TimeUnit.SECONDS))
                            caller1.cancel()
                            caller1.join()
                            assertTrue(caller1.isCancelled)
                            assertFalse(upstreamCanceled.get())
                            assertEquals(1, usageRequests.get())
                        } finally {
                            release.countDown()
                        }
                        val surviving = (caller2.await() as CachedProbeResult.Available).value
                        assertEquals(3300L, surviving.totalTokens)
                        assertEquals(1, usageRequests.get())
                        assertFalse(upstreamCanceled.get())
                    }
                }
            } finally {
                flightScope.cancel()
            }
        }

    @Test
    fun sharedFlightCancellingAllCallersCancelsUpstreamAndCleansSlot() =
        withHttpsServer { server, origin, http ->
            val usageRequests = AtomicInteger(0)
            val firstInFlight = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val upstreamCanceled = CountDownLatch(1)
            val observedHttp =
                http
                    .newBuilder()
                    .eventListener(
                        object : EventListener() {
                            override fun canceled(call: Call) {
                                upstreamCanceled.countDown()
                            }
                        },
                    ).build()
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                        if (url.encodedPath != "/api/analytics/usage") {
                            return MockResponse().setResponseCode(404)
                        }
                        return when (usageRequests.incrementAndGet()) {
                            1 -> {
                                firstInFlight.countDown()
                                releaseFirst.await(5, TimeUnit.SECONDS)
                                usageResponse(
                                    days = 7,
                                    profile = "alpha",
                                    inputTokens = 1L,
                                    outputTokens = 0L,
                                    costUsd = 0.0,
                                    sessions = 1,
                                )
                            }
                            else ->
                                usageResponse(
                                    days = 7,
                                    profile = "alpha",
                                    inputTokens = 8800L,
                                    outputTokens = 0L,
                                    costUsd = 0.8,
                                    sessions = 8,
                                )
                        }
                    }
                }
            val flightScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val client =
                AnalyticsAndPreviewClient(
                    origin = origin,
                    client = observedHttp,
                    accountKey = "acct-1",
                    capabilityCache = GatewayCapabilityCache(),
                    flightScope = flightScope,
                )
            try {
                runBlocking {
                    withTimeout(10_000L) {
                        val caller1 = async(start = CoroutineStart.UNDISPATCHED) { client.fetchAnalytics("alpha", 7) {} }
                        val caller2 = async(start = CoroutineStart.UNDISPATCHED) { client.fetchAnalytics("alpha", 7) {} }
                        try {
                            assertTrue(firstInFlight.await(5, TimeUnit.SECONDS))
                            caller1.cancel()
                            caller1.join()
                            assertEquals(1L, upstreamCanceled.count)
                            caller2.cancel()
                            caller2.join()
                            assertTrue(upstreamCanceled.await(5, TimeUnit.SECONDS))
                            flightScope.coroutineContext[Job]?.children?.toList()?.forEach { it.join() }
                        } finally {
                            releaseFirst.countDown()
                        }
                        val fresh = (client.fetchAnalytics("alpha", 7) {} as CachedProbeResult.Available).value
                        assertEquals(8800L, fresh.totalTokens)
                        assertEquals(2, usageRequests.get())
                    }
                }
            } finally {
                flightScope.cancel()
            }
        }

    @Test
    fun leaderWaiterModeStopsStaleWaiterWhenAuthGenerationAdvancesAfterLeaderCancel() =
        withHttpsServer { server, origin, http ->
            val usageRequests = AtomicInteger(0)
            val firstInFlight = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val authGen = AtomicLong(1L)
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                        if (url.encodedPath != "/api/analytics/usage") {
                            return MockResponse().setResponseCode(404)
                        }
                        usageRequests.incrementAndGet()
                        firstInFlight.countDown()
                        releaseFirst.await(5, TimeUnit.SECONDS)
                        return usageResponse(
                            days = 7,
                            profile = "alpha",
                            inputTokens = 1000L,
                            outputTokens = 0L,
                            costUsd = 0.1,
                            sessions = 1,
                        )
                    }
                }
            val client =
                AnalyticsAndPreviewClient(
                    origin = origin,
                    client = http,
                    accountKey = "acct-1",
                    capabilityCache = GatewayCapabilityCache(),
                    authGeneration = { authGen.get() },
                    flightScope = null,
                )
            runBlocking {
                withTimeout(10_000L) {
                    val leader = async(start = CoroutineStart.UNDISPATCHED) { client.fetchAnalytics("alpha", 7) {} }
                    val waiter = async(start = CoroutineStart.UNDISPATCHED) { client.fetchAnalytics("alpha", 7) {} }
                    try {
                        assertTrue(firstInFlight.await(5, TimeUnit.SECONDS))
                        authGen.set(2L)
                        leader.cancel()
                        leader.join()
                    } finally {
                        releaseFirst.countDown()
                    }
                    try {
                        waiter.await()
                        fail("expected CancellationException after auth generation advanced")
                    } catch (_: CancellationException) {
                        assertEquals(1, usageRequests.get())
                    }
                }
            }
        }

    private fun usageResponse(
        days: Int,
        profile: String,
        inputTokens: Long,
        outputTokens: Long,
        costUsd: Double,
        sessions: Int,
    ): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(
                """{"period_days":$days,"profile":"$profile",""" +
                    """"totals":{"total_input":$inputTokens,"total_output":$outputTokens,""" +
                    """"total_estimated_cost":$costUsd,"total_sessions":$sessions},"models":[]}""",
            )

    private fun withHttpsServer(block: (server: MockWebServer, origin: HttpUrl, http: OkHttpClient) -> Unit) {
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
        MockWebServer().use { server ->
            server.useHttps(serverKeys.sslSocketFactory(), false)
            server.start(loopback, 0)
            val origin =
                server
                    .url("/")
                    .newBuilder()
                    .host("localhost")
                    .build()
            try {
                block(server, origin, http)
            } finally {
                http.dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
            }
        }
    }
}
