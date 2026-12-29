package app.hermes.android

import app.hermes.android.gateway.PublicLinks
import app.hermes.android.gateway.RelayEvidence
import app.hermes.android.gateway.relaySubject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkBackoffBatch3B2aTest {
    private val subject =
        MobileGrantSubject(
            serverOrigin = "https://hermes.example.com",
            accountIdentity = "acct-1",
            deviceId = "dev_phone_1",
            botProfile = "default",
        )

    private class TestPhoneLock(
        initialUnlocked: Boolean = true,
    ) : PhoneLock {
        @Volatile
        var isUnlocked: Boolean = initialUnlocked
        private val listeners = CopyOnWriteArrayList<() -> Unit>()

        override fun unlocked(): Boolean = isUnlocked

        override fun observe(onLock: () -> Unit): AutoCloseable {
            listeners.add(onLock)
            return AutoCloseable { listeners.remove(onLock) }
        }
    }

    private fun bgGrant(
        id: String,
        capability: MobileCapability,
    ): MobileCapabilityGrant =
        MobileCapabilityGrant(
            grantId = id,
            subject = subject,
            capability = capability,
            allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
            dataScope =
                MobileDataScope(
                    calendarIds = setOf("cal-primary"),
                    allReminders = true,
                    allCalendars = false,
                ),
            confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
            duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
            allowBackground = true,
            allowScreenLocked = false,
            createdAtWallMs = 1_000L,
        )

    @Test
    fun wsHandshakeRetryAfterSharesBidirectionallyWithoutBreakingOpenChatOrNonRetryAfter() {
        var nowMs = 1_000L
        val services = ServiceAvailability(local = false, elapsed = { nowMs })
        val probeTarget = services.socket("dev", probe = true)
        val chatTarget = services.socket("dev", probe = false)
        val otherProbe = services.socket("other", probe = true)
        val otherChat = services.socket("other", probe = false)
        assertNotEquals(probeTarget, chatTarget)
        services.begin(chatTarget).success()

        fun httpErrorResp(
            code: Int,
            retryAfter: String? = null,
        ): Response =
            Response
                .Builder()
                .request(Request.Builder().url("https://hermes.invalid/api/ws").build())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("err")
                .apply { if (retryAfter != null) header("Retry-After", retryAfter) }
                .build()

        // 1. Probe 429 Retry-After: 120 blocks BOTH probeTarget and new chatTarget dials,
        // while keeping the already-open chatTarget's observed state AVAILABLE.
        services.begin(probeTarget).httpFailure(httpErrorResp(429, "120"))
        assertTrue(services.isServerDelayed(probeTarget))
        assertEquals(120_000L, services.remainingRetryAfterMs(probeTarget))
        assertFalse(services.mayRead(probeTarget, manual = true))
        assertFalse(services.mayRead(chatTarget, manual = true))
        assertTrue(services.isServerDelayed(chatTarget))
        assertEquals(120_000L, services.remainingRetryAfterMs(chatTarget))
        assertTrue(runCatching { services.requireRead(probeTarget, manual = true) }.exceptionOrNull() is ServiceReadDeferred)
        assertTrue(runCatching { services.requireRead(chatTarget, manual = true) }.exceptionOrNull() is ServiceReadDeferred)
        assertEquals(ServiceStatus.AVAILABLE, services.state(chatTarget).status)
        // Cross-Bot isolation.
        assertTrue(services.mayRead(otherProbe, manual = true))
        assertTrue(services.mayRead(otherChat, manual = true))

        nowMs += 120_000L
        assertFalse(services.isServerDelayed(probeTarget))
        assertFalse(services.isServerDelayed(chatTarget))
        assertTrue(services.mayRead(probeTarget, manual = true))
        assertTrue(services.mayRead(chatTarget, manual = true))

        // 2. Reverse direction: chatTarget 503 Retry-After: 90 blocks probeTarget.
        services.begin(chatTarget).httpFailure(httpErrorResp(503, "90"))
        assertFalse(services.mayRead(probeTarget, manual = true))
        assertTrue(services.isServerDelayed(probeTarget))
        assertEquals(90_000L, services.remainingRetryAfterMs(probeTarget))
        assertTrue(services.mayRead(otherProbe, manual = true))
        nowMs += 90_000L
        assertTrue(services.mayRead(probeTarget, manual = true))

        // 3. Non-Retry-After probe failures stay completely isolated from chatTarget.
        val fresh = ServiceAvailability(local = false, elapsed = { nowMs })
        val freshProbe = fresh.socket("dev", probe = true)
        val freshChat = fresh.socket("dev", probe = false)
        fresh.begin(freshChat).success()
        for (nonRetry in listOf<ServiceObservation.() -> Unit>(
            { httpFailure(httpErrorResp(429)) },
            { httpFailure(httpErrorResp(503)) },
            { failure(ServiceIssue.TIMEOUT) },
            { failure(ServiceIssue.PERMISSION) },
        )) {
            fresh.begin(freshProbe).nonRetry()
            assertTrue(fresh.mayRead(freshChat, manual = true))
            assertFalse(fresh.isServerDelayed(freshChat))
            assertNull(fresh.remainingRetryAfterMs(freshChat))
        }
    }

    @Test
    fun probeOnly429WakesAwaitReadOnChatTargetAtExpiryWithZeroWrites() =
        runTest {
            val services = ServiceAvailability(local = false, elapsed = { testScheduler.currentTime })
            val probeTarget = services.socket("dev", probe = true)
            val chatTarget = services.socket("dev", probe = false)
            val fake429 =
                Response
                    .Builder()
                    .request(Request.Builder().url("https://hermes.invalid/api/ws").build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(429)
                    .message("Too Many Requests")
                    .header("Retry-After", "5")
                    .build()
            // Only probe gets 429; chatTarget stays UNKNOWN with no entry of its own.
            services.begin(probeTarget).httpFailure(fake429)
            assertEquals(ServiceStatus.UNKNOWN, services.state(chatTarget).status)
            assertFalse(services.mayRead(chatTarget))

            val groupReads = AtomicInteger(0)
            val writes = AtomicInteger(0)
            val reader =
                launch {
                    services.awaitRead(chatTarget)
                    groupReads.incrementAndGet()
                }
            runCurrent()
            assertEquals(0, groupReads.get())
            assertEquals(0, writes.get())

            advanceTimeBy(4_999L)
            runCurrent()
            assertEquals(0, groupReads.get())

            advanceTimeBy(1L)
            runCurrent()
            assertTrue(reader.isCompleted)
            assertEquals(1, groupReads.get())
            assertEquals(0, writes.get())
        }

    @Test(timeout = 15_000L)
    fun phoneMcpDeleteDetectsSameHostPathDriftAdd409IsNotSuccessAndToggleCancelRestoresHost() =
        runBlocking {
            MockWebServer().use { server ->
                val activeUrl = AtomicReference("https://example.com/mcp-a")
                val enabledFlag = AtomicBoolean(true)
                val deleteCount = AtomicInteger(0)
                val addStatus = AtomicInteger(200)
                val putEntered = CountDownLatch(1)
                val releasePut = CountDownLatch(1)
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when {
                                request.method == "GET" && request.path == "/api/mcp/servers" ->
                                    MockResponse()
                                        .addHeader("Content-Type", "application/json")
                                        .setBody(
                                            """{"servers":[{"name":"demo","source":"config",""" +
                                                """"transport":"http","url":"${activeUrl.get()}","enabled":${enabledFlag.get()}}]}""",
                                        )
                                request.method == "DELETE" -> {
                                    deleteCount.incrementAndGet()
                                    MockResponse()
                                        .addHeader("Content-Type", "application/json")
                                        .setBody("""{"ok":true}""")
                                }
                                request.method == "POST" && request.path == "/api/mcp/servers" ->
                                    MockResponse()
                                        .setResponseCode(addStatus.get())
                                        .addHeader("Content-Type", "application/json")
                                        .setBody("""{"name":"demo"}""")
                                request.method == "PUT" && request.path == "/api/mcp/servers/demo/enabled" -> {
                                    putEntered.countDown()
                                    releasePut.await(10, TimeUnit.SECONDS)
                                    MockResponse()
                                        .addHeader("Content-Type", "application/json")
                                        .setBody("""{"ok":true}""")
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
                        }.build()

                // 1. Same-host path change before DELETE -> 0 DELETE requests.
                val hostUpdates = CopyOnWriteArrayList<Pair<String, String?>>()
                val mcp =
                    PhoneMcp(
                        httpClient = client,
                        activeIdentity = { NativeAccountIdentity("phone-1", "device") },
                        updateHost = { name, host, beforeWrite ->
                            beforeWrite()
                            hostUpdates += name to host
                        },
                        refreshTools = {},
                        permitted = { true },
                    )
                val staleServer = mcp.list().single()
                activeUrl.set("https://example.com/mcp-b")
                val removeErr = runCatching { mcp.remove(staleServer) }.exceptionOrNull() as? ApiException
                assertNotNull(removeErr)
                assertFalse(removeErr!!.maybeAccepted)
                assertEquals(0, deleteCount.get())

                // 2. ADD returning HTTP 409 must NOT be treated as success even if another entry shares name.
                addStatus.set(409)
                activeUrl.set("https://example.com/mcp-a")
                val addErr = runCatching { mcp.add("other", "https://example.com/mcp-b", "") }.exceptionOrNull() as? ApiException
                assertEquals(409, addErr?.httpCode)

                // 3. Re-enabling a disabled server restores ToolHosts even when host matches, and cancel rolls back to null.
                hostUpdates.clear()
                enabledFlag.set(false)
                val targetServer =
                    PhoneServer(
                        name = "demo",
                        host = "example.com",
                        enabled = false,
                        endpointFingerprint = phoneServerEndpointFingerprint("https://example.com/mcp-a".toHttpUrl()),
                    )
                val toggleJob = launch(Dispatchers.IO) { mcp.toggle(targetServer, true) }
                assertTrue(putEntered.await(5, TimeUnit.SECONDS))
                toggleJob.cancel(CancellationException("user cancelled"))
                toggleJob.join()
                releasePut.countDown()
                assertEquals("demo" to "example.com", hostUpdates.first())
                assertEquals("demo" to null, hostUpdates.last())

                // 3b. Blank endpointFingerprint fails closed for remove() and toggle() with zero writes.
                val blankFp = PhoneServer(name = "demo", host = "example.com", enabled = false, endpointFingerprint = "")
                assertNotNull(runCatching { mcp.remove(blankFp) }.exceptionOrNull() as? ApiException)
                assertNotNull(runCatching { mcp.toggle(blankFp, true) }.exceptionOrNull() as? ApiException)
                assertEquals(0, deleteCount.get())

                // 3c. Transient pre-PUT GET 503 aborts toggle(enabled = true) with zero host edits and zero PUTs.
                val failGetPutCount = AtomicInteger(0)
                val failGetServer = MockWebServer()
                try {
                    failGetServer.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse =
                                if (request.method == "GET") {
                                    MockResponse().setResponseCode(503)
                                } else {
                                    failGetPutCount.incrementAndGet()
                                    MockResponse().setResponseCode(403)
                                }
                        }
                    failGetServer.start()
                    val failGetClient =
                        OkHttpClient
                            .Builder()
                            .addInterceptor { chain ->
                                val req = chain.request()
                                val redirected =
                                    failGetServer
                                        .url(req.url.encodedPath)
                                        .newBuilder()
                                        .query(req.url.encodedQuery)
                                        .build()
                                chain.proceed(req.newBuilder().url(redirected).build())
                            }.build()
                    val failGetHosts = CopyOnWriteArrayList<Pair<String, String?>>()
                    val failGetMcp =
                        PhoneMcp(
                            httpClient = failGetClient,
                            activeIdentity = { NativeAccountIdentity("phone-1", "device") },
                            updateHost = { name, host, beforeWrite ->
                                beforeWrite()
                                failGetHosts += name to host
                            },
                            refreshTools = {},
                            permitted = { true },
                        )
                    val toggleFailErr = runCatching { failGetMcp.toggle(targetServer, true) }.exceptionOrNull()
                    assertNotNull(toggleFailErr)
                    assertEquals(0, failGetHosts.size)
                    assertEquals(0, failGetPutCount.get())
                    failGetClient.dispatcher.executorService.shutdown()
                    failGetClient.connectionPool.evictAll()
                } finally {
                    failGetServer.shutdown()
                }

                // 4. Remote fingerprint strips query secrets and detects path/auth/env-key drift.
                val baseEntry =
                    McpServerEntry(
                        name = "srv",
                        transport = McpTransport.HTTP,
                        url = "https://example.com/mcp?token=secret1",
                        auth = McpAuthMode.NONE,
                    )
                val sameQueryChanged = baseEntry.copy(url = "https://example.com/mcp?token=secret2")
                val pathChanged = baseEntry.copy(url = "https://example.com/mcp-v2?token=secret1")
                assertEquals(mcpServerTargetFingerprint(baseEntry), mcpServerTargetFingerprint(sameQueryChanged))
                assertNotEquals(mcpServerTargetFingerprint(baseEntry), mcpServerTargetFingerprint(pathChanged))

                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }

    @Test(timeout = 15_000L)
    fun publicLinksDisconnectMid302AndMidBodyStopsNextHopAndLeavesSiblingHealthy() =
        runBlocking {
            MockWebServer().use { server ->
                val hop1Count = AtomicInteger(0)
                val hop2Count = AtomicInteger(0)
                val siblingCount = AtomicInteger(0)
                val hop1Entered = CountDownLatch(1)
                val releaseHop1 = CountDownLatch(1)
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when (request.path) {
                                "/hop1" -> {
                                    hop1Count.incrementAndGet()
                                    hop1Entered.countDown()
                                    releaseHop1.await(10, TimeUnit.SECONDS)
                                    MockResponse()
                                        .setResponseCode(302)
                                        .addHeader("Location", "https://feed.example.com/hop2")
                                }
                                "/hop2" -> {
                                    hop2Count.incrementAndGet()
                                    MockResponse().setBody("should-never-fetch")
                                }
                                "/sibling" -> {
                                    siblingCount.incrementAndGet()
                                    MockResponse().setBody("ok-sibling")
                                }
                                else -> MockResponse().setResponseCode(404)
                            }
                    }
                server.start()
                val baseClient =
                    OkHttpClient
                        .Builder()
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .addInterceptor { chain ->
                            val req = chain.request()
                            val redirected =
                                server
                                    .url(req.url.encodedPath)
                                    .newBuilder()
                                    .query(req.url.encodedQuery)
                                    .build()
                            chain.proceed(req.newBuilder().url(redirected).build())
                        }.build()
                val cancelled = AtomicBoolean(false)
                val activeCall = AtomicBoolean(false)
                val recordedCall = AtomicReference<Call?>(null)
                val job =
                    launch(Dispatchers.IO) {
                        val reading =
                            PublicLinks.read(
                                raw = "https://feed.example.com/hop1",
                                client = baseClient,
                                onCall = {
                                    recordedCall.set(it)
                                    activeCall.set(true)
                                },
                                onCallDone = { activeCall.set(false) },
                                isCancelled = cancelled::get,
                            )
                        assertEquals(499, reading.status)
                    }
                assertTrue(hop1Entered.await(5, TimeUnit.SECONDS))
                cancelled.set(true)
                recordedCall.get()?.cancel()
                releaseHop1.countDown()
                job.join()
                assertEquals(1, hop1Count.get())
                assertEquals(0, hop2Count.get())
                assertFalse(activeCall.get())

                val sibling = PublicLinks.read(raw = "https://feed.example.com/sibling", client = baseClient)
                assertEquals(200, sibling.status)
                assertEquals("ok-sibling", sibling.bytes.decodeToString())
                assertEquals(1, siblingCount.get())
                baseClient.dispatcher.executorService.shutdown()
                baseClient.connectionPool.evictAll()
            }
        }

    @Test
    fun relayEvidenceCancelSettlesEntryWithoutBusyOrOutcomeAndIsolatesSiblings() {
        val nowMs = 1_000L
        val providerId = "a".repeat(32)
        val evidence = RelayEvidence(primary = providerId, elapsed = { nowMs })
        val keyA = relaySubject(evidence.generation, "phone-$providerId", "m-a")!!
        val keyB = relaySubject(evidence.generation, "phone-$providerId", "m-b")!!
        val attemptA = evidence.begin(providerId, "m-a")!!
        val attemptB = evidence.begin(providerId, "m-b")!!
        attemptA.cancel()
        attemptB.success()

        val initialA = evidence.sample(keyA, null)
        assertFalse(initialA.optBoolean("busy", false))
        val afterA = evidence.sample(keyA, 0L)
        assertFalse(afterA.has("outcome"))

        val afterB = evidence.sample(keyB, 0L)
        assertEquals("success", afterB.optString("outcome"))
    }

    @Test(timeout = 15_000L)
    fun multiServerHealthCheckMidBodyCancelAbandonsInsteadOfRecordingFailure() =
        runBlocking {
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            val serverTls = HandshakeCertificates.Builder().heldCertificate(cert).build()
            MockWebServer().use { server ->
                server.useHttps(serverTls.sslSocketFactory(), false)
                val dispatched = CountDownLatch(1)
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            dispatched.countDown()
                            return MockResponse()
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"version":"1.1.2","ok":true,"padding":"${"x".repeat(64)}"}""")
                                .throttleBody(2, 400, TimeUnit.MILLISECONDS)
                        }
                    }
                server.start()
                val services = ServiceAvailability(local = false)
                val target = services.rest("/api/status")
                val entry = DashboardServer(server.url("/"))
                val client =
                    OkHttpClient
                        .Builder()
                        .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
                        .readTimeout(10, TimeUnit.SECONDS)
                        .build()
                val job =
                    launch(Dispatchers.IO) {
                        probeServerHealth(entry, client, services.begin(target))
                    }
                assertTrue(dispatched.await(5, TimeUnit.SECONDS))
                Thread.sleep(150L)
                job.cancel(CancellationException("cancel health check"))
                job.join()
                assertEquals(ServiceStatus.UNKNOWN, services.state(target).status)
                assertNull(services.state(target).issue)
                assertNull(services.remainingRetryAfterMs(target))
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }

    @Test
    fun connectorBackgroundFixesStaleWireSerializesSyncHonorsRetryAfterAndHandlesHttpZero() =
        runTest {
            val nowMs = AtomicLong(10_000L)
            val store = MobileGrantStore(InMemoryMobileGrantStorage(), nowMs::get)
            val coordinator = MobileExecutionCoordinator(store, nowMs::get)
            val lock = TestPhoneLock(initialUnlocked = true)
            store.upsert(bgGrant("g-cal", MobileCapability.CALENDAR))
            store.upsert(bgGrant("g-rem", MobileCapability.REMINDERS))

            val syncedWires = CopyOnWriteArrayList<ConnectorWireRegistration>()
            val claimCalls = AtomicInteger(0)
            val failNextSync429 = AtomicBoolean(false)
            val throwHttpZero = AtomicBoolean(false)
            val stopped = AtomicBoolean(false)

            val transport =
                object : ConnectorBackgroundTransport {
                    override suspend fun syncRegistration(registration: ConnectorWireRegistration) {
                        syncedWires += registration
                        if (failNextSync429.getAndSet(false)) {
                            throw MobileConnectorRequestException(429, "rate_limited", retryAfterMs = 45_000L)
                        }
                    }

                    override suspend fun claimPending(): List<MobileClaimedRequest> {
                        val n = claimCalls.incrementAndGet()
                        if (n == 1) {
                            // Revoke CALENDAR while claimPending is in flight before 403!
                            coordinator.revokeGrant(subject, "g-cal")
                            throw MobileDeviceTokenRejectedException("token rotated")
                        }
                        if (throwHttpZero.getAndSet(false)) {
                            throw ApiException("transient transport", httpCode = 0)
                        }
                        return emptyList()
                    }

                    override suspend fun executeAndSubmit(
                        request: MobileClaimedRequest,
                        screenUnlocked: Boolean,
                    ): ConnectorBackgroundExecResult = ConnectorBackgroundExecResult.Completed
                }

            val binding =
                ConnectorBackgroundBinding(
                    subject = subject,
                    deviceId = "dev_phone_1",
                    store = store,
                    coordinator = coordinator,
                    transport = transport,
                    phoneLock = lock,
                )
            val runtime =
                ConnectorBackgroundRuntime(
                    binding = binding,
                    scope = backgroundScope,
                    clockWallMs = nowMs::get,
                    basePollIntervalMs = 2_000L,
                    maxPollIntervalMs = 30_000L,
                    onShouldStopSelf = { stopped.set(true) },
                )

            // 1. 403 during claimPending after CALENDAR revoked must re-register ONLY REMINDERS (never stale CALENDAR).
            runtime.pollOnce()
            assertEquals(2, syncedWires.size)
            assertFalse("calendar.read" in syncedWires.last().grants)
            assertTrue("reminders.read" in syncedWires.last().grants)

            // 2. ApiException(httpCode = 0) must NOT stop the background runtime.
            throwHttpZero.set(true)
            runtime.pollOnce()
            assertFalse(stopped.get())

            // 3. 429 + Retry-After: 45s suppresses polling despite nudgePoll() until 45s passes.
            val beforeClaims = claimCalls.get()
            failNextSync429.set(true)
            store.upsert(bgGrant("g-cal-2", MobileCapability.CALENDAR))
            assertTrue(runtime.start())
            runCurrent()
            runtime.nudgePoll()
            advanceTimeBy(10_000L)
            runCurrent()
            assertEquals(beforeClaims, claimCalls.get())
            runtime.close()
        }

    @Test
    fun wakeReceiverTreats429AndHttpZeroAsRetryableAndPushRelaySharesHostBackoffAcrossRevisions() =
        runBlocking {
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { 2_000L }
            val coordinator = MobileExecutionCoordinator(store, { 2_000L })
            store.upsert(bgGrant("g-rem", MobileCapability.REMINDERS))
            var nextError: Exception = MobileConnectorRequestException(429, "slow down", retryAfterMs = 30_000L)
            val transport =
                object : ConnectorBackgroundTransport {
                    override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                    override suspend fun claimPending(): List<MobileClaimedRequest> = throw nextError

                    override suspend fun executeAndSubmit(
                        request: MobileClaimedRequest,
                        screenUnlocked: Boolean,
                    ): ConnectorBackgroundExecResult = ConnectorBackgroundExecResult.Completed
                }
            val binding =
                ConnectorBackgroundBinding(
                    subject = subject,
                    deviceId = "dev_phone_1",
                    store = store,
                    coordinator = coordinator,
                    transport = transport,
                    phoneLock = TestPhoneLock(true),
                )
            val r429 = MobileConnectorWakeHandler.executeWakePass(ConnectorWakePayload("dev_phone_1"), binding, { 2_000L })
            assertTrue(r429 is ConnectorWakeRunResult.RetryableFailure)
            assertEquals(30_000L, (r429 as ConnectorWakeRunResult.RetryableFailure).retryAfterMs)

            nextError = ApiException("socket reset", httpCode = 0)
            val rZero = MobileConnectorWakeHandler.executeWakePass(ConnectorWakePayload("dev_phone_1"), binding, { 2_000L })
            assertTrue(rZero is ConnectorWakeRunResult.RetryableFailure)

            // PushRelay shares host/profile Retry-After across revisions and sibling operations.
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            val serverTls = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val httpsClient = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
            MockWebServer().use { server ->
                server.useHttps(serverTls.sslSocketFactory(), false)
                val nowMs = 1_000L
                val services = ServiceAvailability(local = false, elapsed = { nowMs })
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            MockResponse()
                                .setResponseCode(429)
                                .addHeader("Retry-After", "90")
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"error":"rate_limited"}""")
                    }
                server.start()
                val secret = "a".repeat(43)
                val target = RelayTarget("1".repeat(64), server.url("/push"))
                val regV1 =
                    RelayRegistration(
                        device = "d".repeat(32),
                        profile = "dev",
                        scope = "b".repeat(64),
                        target = target,
                        flags = RelayFlags(results = true, requests = true),
                        stage = RelayStage.Active,
                        revision = 1L,
                    )
                val relayV1 = PushRelay(regV1, secret, {}, httpsClient, services)
                val err1 = runCatching { relayV1.sync() }.exceptionOrNull() as? RelayProblem
                assertEquals(429, err1?.status)
                assertEquals(90_000L, err1?.retryAfterMs)
                assertEquals(1, server.requestCount)

                // Revision bump + different op ("firebase") must stay gated locally with dispatched=false.
                val relayV2 = PushRelay(regV1.copy(revision = 2L), secret, {}, httpsClient, services)
                val err2 = runCatching { relayV2.firebase("app.hermes.android") }.exceptionOrNull() as? RelayProblem
                assertEquals(429, err2?.status)
                assertFalse(err2?.dispatched ?: true)
                assertEquals(1, server.requestCount)
            }

            // #971: Expired enrollment code 401 and single-event 410 must NOT poison unrelated retries.
            MockWebServer().use { server ->
                server.useHttps(serverTls.sslSocketFactory(), false)
                val services = ServiceAvailability(local = false)
                val enrollHits = AtomicInteger(0)
                val bindHits = AtomicInteger(0)
                val secret = "a".repeat(43)
                val target = RelayTarget("1".repeat(64), server.url("/push"))
                val baseReg =
                    RelayRegistration(
                        device = "d".repeat(32),
                        profile = "dev",
                        scope = "b".repeat(64),
                        target = target,
                        flags = RelayFlags(results = true, requests = true),
                        stage = RelayStage.Enrolling,
                        revision = 1L,
                    )
                val ev1 = RelayEvent("e".repeat(64), "s1", "approval", 1L, 10L, 1_000L)
                val ev2 = RelayEvent("f".repeat(64), "s1", "approval", 2L, 10L, 1_000L)
                val stamp = "c".repeat(64)
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when (request.path) {
                                "/push/v1/enroll" -> {
                                    val n = enrollHits.incrementAndGet()
                                    if (n == 1) {
                                        MockResponse()
                                            .setResponseCode(401)
                                            .addHeader("Content-Type", "application/json")
                                            .setBody("""{"error":"expired_code"}""")
                                    } else {
                                        MockResponse()
                                            .setResponseCode(200)
                                            .addHeader("Content-Type", "application/json")
                                            .setBody(
                                                """{"v":1,"op":"enroll","install":"${"1".repeat(64)}","scope":"${"b".repeat(64)}",""" +
                                                    """"device":"${"d".repeat(32)}","revision":1,"now":100,"status":"registered"}""",
                                            )
                                    }
                                }
                                "/push/v1/bind" -> {
                                    val n = bindHits.incrementAndGet()
                                    if (n == 1) {
                                        MockResponse()
                                            .setResponseCode(410)
                                            .addHeader("Content-Type", "application/json")
                                            .setBody("""{"error":"expired"}""")
                                    } else {
                                        MockResponse()
                                            .setResponseCode(200)
                                            .addHeader("Content-Type", "application/json")
                                            .setBody(
                                                """{"v":1,"op":"bind","install":"${"1".repeat(64)}","scope":"${"b".repeat(64)}",""" +
                                                    """"device":"${"d".repeat(32)}","revision":1,"now":100,""" +
                                                    """"event":"${ev2.id}","status":"bound","stamp":"$stamp"}""",
                                            )
                                    }
                                }
                                else -> MockResponse().setResponseCode(404)
                            }
                    }
                server.start()
                val enrollRelay = PushRelay(baseReg, secret, {}, httpsClient, services)
                val firstEnrollErr = runCatching { enrollRelay.enroll("x".repeat(43)) }.exceptionOrNull() as? RelayProblem
                assertEquals(401, firstEnrollErr?.status)
                assertTrue(firstEnrollErr?.dispatched == true)
                enrollRelay.enroll("y".repeat(43))
                assertEquals(2, enrollHits.get())

                val activeRelay = PushRelay(baseReg.copy(stage = RelayStage.Active), secret, {}, httpsClient, services)
                val ev1Err = runCatching { activeRelay.bind(ev1, listOf(stamp)) }.exceptionOrNull() as? RelayProblem
                assertEquals(410, ev1Err?.status)
                assertTrue(activeRelay.bind(ev2, listOf(stamp)) is RelayBinding.Bound)
                assertEquals(2, bindHits.get())
            }

            // #970 ③: Per-subject single-flight /pending guard isolates subjects.
            assertTrue(MobileConnectorBackgroundRegistry.tryBeginPendingClaim(subject))
            try {
                val blocked = MobileConnectorWakeHandler.executeWakePass(ConnectorWakePayload("dev_phone_1"), binding, { 2_000L })
                assertEquals(ConnectorWakeRunResult.SkippedIneligible, blocked)
                val otherSubject = subject.copy(botProfile = "other")
                assertTrue(MobileConnectorBackgroundRegistry.tryBeginPendingClaim(otherSubject))
                MobileConnectorBackgroundRegistry.endPendingClaim(otherSubject)
            } finally {
                MobileConnectorBackgroundRegistry.endPendingClaim(subject)
            }
            httpsClient.dispatcher.executorService.shutdown()
            httpsClient.connectionPool.evictAll()
        }

    @Test(timeout = 10_000L)
    fun wave2EnqueueClientsUnwrapDeferredReadAndRefreshBackoff() =
        runBlocking {
            val origin = "https://synthetic.invalid/".toHttpUrl()
            val deferred = ServiceReadDeferred(ServiceIssue.SERVER, 12_345L)
            val backoff = AuthRefreshBackoffException(429, 30_000L, "Hermes 暂时无法续期登录，请稍后重试")
            val cases =
                listOf(
                    "deferred" to DeferredServiceReadIOException(deferred),
                    "backoff" to AuthRefreshBackoffIOException(backoff),
                )
            for ((label, thrown) in cases) {
                val http =
                    OkHttpClient
                        .Builder()
                        .addInterceptor { throw thrown }
                        .build()
                val clients =
                    listOf<Pair<String, suspend () -> Any?>>(
                        "GatewayConnectionClient" to { GatewayConnectionClient(origin, http).listConnections() },
                        "GitClient" to { GitClient(origin, http).getDefaultWorkspace() },
                        "KanbanClient" to {
                            KanbanClient(origin, http, "acct-1", GatewayCapabilityCache()).loadBoard("eng")
                        },
                        "LocalModelsClient" to { LocalModelsClient(origin, http).fetchHardware() },
                        "ScheduledTaskClient" to { ScheduledTaskClient(origin, http, "default").list() },
                        "VaultAndConfigClient" to {
                            VaultAndConfigClient(
                                origin,
                                http,
                                rpc = { _, _, _ -> error("unused") },
                            ).listEnvVars()
                        },
                    )
                for ((name, invoke) in clients) {
                    val outcome = runCatching { invoke() }
                    val err =
                        outcome.exceptionOrNull()
                            ?: (outcome.getOrNull() as? CachedProbeResult.TransientFailure)?.error
                    if (label == "deferred") {
                        assertTrue("$name ($label) got $err", err === deferred)
                    } else {
                        assertTrue(
                            "$name ($label) expected AuthRefreshBackoffApiException, got $err",
                            err is AuthRefreshBackoffApiException,
                        )
                        val mapped = err as AuthRefreshBackoffApiException
                        assertTrue("$name ($label) backoff mismatch", mapped.backoff === backoff)
                        assertEquals("$name ($label) httpCode", 429, mapped.httpCode)
                        assertTrue("$name ($label) retryable", mapped.retryable)
                    }
                    assertFalse("$name must not map $label to maybeAccepted", (err as? ApiException)?.maybeAccepted == true)
                }
                http.dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
            }
        }

    @Test(timeout = 10_000L)
    fun scheduledTaskClientMapsRefreshBackoffInRequestStrictAndPreservesSavedIdOnFollowUp() =
        runBlocking {
            val origin = "https://synthetic.invalid/".toHttpUrl()
            val backoff = AuthRefreshBackoffException(503, 15_000L, "Hermes 暂时无法续期登录，请稍后重试")
            val strictHttp =
                OkHttpClient
                    .Builder()
                    .addInterceptor { throw AuthRefreshBackoffIOException(backoff) }
                    .build()
            val strictErr = runCatching { ScheduledTaskClient(origin, strictHttp, "default").blueprints() }.exceptionOrNull()
            assertTrue("expected AuthRefreshBackoffApiException, got $strictErr", strictErr is AuthRefreshBackoffApiException)
            assertEquals(503, (strictErr as AuthRefreshBackoffApiException).httpCode)
            assertFalse(strictErr.maybeAccepted)
            strictHttp.dispatcher.executorService.shutdown()
            strictHttp.connectionPool.evictAll()

            val savedId = "aabbccddeeff"
            val postCount = AtomicInteger(0)
            val putCount = AtomicInteger(0)
            val followUpHttp =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        if (req.method == "POST") {
                            postCount.incrementAndGet()
                            val created =
                                JSONObject()
                                    .put("id", savedId)
                                    .put("profile", "default")
                                    .put("name", "backup")
                                    .put("prompt", "run backup")
                                    .put("enabled", true)
                                    .put("state", "scheduled")
                                    .put("schedule", JSONObject().put("kind", "cron").put("expr", "*/15 9-17 * * 1-5"))
                                    .put("deliver", "local")
                                    .toString()
                            okhttp3.Response
                                .Builder()
                                .request(req)
                                .protocol(okhttp3.Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(created.toResponseBody("application/json".toMediaType()))
                                .build()
                        } else {
                            if (req.method == "PUT") putCount.incrementAndGet()
                            throw AuthRefreshBackoffIOException(backoff)
                        }
                    }.build()
            val createErr =
                runCatching {
                    ScheduledTaskClient(origin, followUpHttp, "default").create(
                        JSONObject()
                            .put("name", "backup")
                            .put("prompt", "run backup")
                            .put("schedule", "every 30m")
                            .put("deliver", "local")
                            .put("jitter_seconds", 15),
                    )
                }.exceptionOrNull()
            assertEquals(1, postCount.get())
            assertEquals(1, putCount.get())
            assertTrue("expected ScheduledCreateRetryForbidden, got $createErr", createErr is ScheduledCreateRetryForbidden)
            val forbidden = createErr as ScheduledCreateRetryForbidden
            assertEquals(savedId, forbidden.savedId)
            assertTrue(forbidden.followUpFailed)
            followUpHttp.dispatcher.executorService.shutdown()
            followUpHttp.connectionPool.evictAll()
        }

    @Test(timeout = 10_000L)
    fun migratedAwaitResponseClientsSeparatePreSendBackoffFromPostSendDisconnect() =
        runBlocking {
            val origin = "https://synthetic.invalid/".toHttpUrl()
            val deferred = ServiceReadDeferred(ServiceIssue.SERVER, 12_345L)
            val backoff = AuthRefreshBackoffException(503, 15_000L, "Hermes 暂时无法续期登录，请稍后重试")
            val guardCause = IllegalStateException("owner moved")

            // 1. Pre-send backoff / deferred return maybeAccepted=false (AuthRefreshBackoffApiException for 5 API-mapped clients;
            //    raw AuthRefreshBackoffException for SystemOpsClient and AgentDistributionClient).
            val apiMappedCases =
                listOf<Pair<String, suspend (OkHttpClient) -> Any?>>(
                    "GatewayConnectionClient" to { http -> GatewayConnectionClient(origin, http).deleteConnection("conn-1") },
                    "GitClient" to { http -> GitClient(origin, http).push("/repo") },
                    "LocalModelsClient" to { http -> LocalModelsClient(origin, http).pauseDownload("job-1") },
                    "ScheduledTaskClient" to { http ->
                        ScheduledTaskClient(origin, http, "default", allowItemWrites = true).create(
                            JSONObject()
                                .put("name", "backup")
                                .put("prompt", "run backup")
                                .put("schedule", "every 30m")
                                .put("deliver", "local"),
                        )
                    },
                    "VaultAndConfigClient" to { http ->
                        VaultAndConfigClient(
                            origin,
                            http,
                            rpc = { _, _, _ -> error("unused") },
                        ).deleteEnvVar("DEMO_KEY")
                    },
                )

            val backoffHttp =
                OkHttpClient
                    .Builder()
                    .addInterceptor { throw AuthRefreshBackoffIOException(backoff) }
                    .build()
            val deferredHttp =
                OkHttpClient
                    .Builder()
                    .addInterceptor { throw DeferredServiceReadIOException(deferred) }
                    .build()
            val disconnectHttp =
                OkHttpClient
                    .Builder()
                    .addInterceptor { throw IOException("socket reset") }
                    .build()

            try {
                for ((name, invoke) in apiMappedCases) {
                    val backoffErr = runCatching { invoke(backoffHttp) }.exceptionOrNull()
                    assertTrue(
                        "$name expected AuthRefreshBackoffApiException, got $backoffErr",
                        backoffErr is AuthRefreshBackoffApiException,
                    )
                    val mapped = backoffErr as AuthRefreshBackoffApiException
                    assertTrue("$name backoff identity", mapped.backoff === backoff)
                    assertEquals("$name httpCode", 503, mapped.httpCode)
                    assertFalse("$name pre-send backoff must have maybeAccepted=false", mapped.maybeAccepted)

                    val deferredErr = runCatching { invoke(deferredHttp) }.exceptionOrNull()
                    assertTrue("$name expected deferred identity, got $deferredErr", deferredErr === deferred)
                    assertFalse("$name pre-send deferred must have maybeAccepted=false", (deferredErr as ApiException).maybeAccepted)

                    val disconnectErr = runCatching { invoke(disconnectHttp) }.exceptionOrNull() as? ApiException
                    assertNotNull("$name disconnect must throw ApiException", disconnectErr)
                    assertFalse("$name disconnect must not masquerade as backoff", disconnectErr is AuthRefreshBackoffApiException)
                    if (name != "GatewayConnectionClient") {
                        assertTrue("$name post-send write disconnect must set maybeAccepted=true", disconnectErr!!.maybeAccepted)
                    }
                }

                // SystemOpsClient preserves raw AuthRefreshBackoffException on pre-send backoff,
                // while post-send disconnect sets maybeAccepted=true.
                val opsBackoffErr = runCatching { SystemOpsClient(origin, backoffHttp).restartGateway("default") }.exceptionOrNull()
                assertTrue("SystemOpsClient must preserve raw AuthRefreshBackoffException, got $opsBackoffErr", opsBackoffErr === backoff)
                val opsDisconnectErr =
                    runCatching { SystemOpsClient(origin, disconnectHttp).restartGateway("default") }.exceptionOrNull() as? ApiException
                assertNotNull(opsDisconnectErr)
                assertTrue(opsDisconnectErr!!.maybeAccepted)

                // AgentDistributionClient preserves BotIdentityOutcome.NotSent + raw AuthRefreshBackoffException /
                // ServiceReadDeferred / NativeWriteGuardAbortedException when reachedNetwork == false.
                val plan = planForServer("https://synthetic.invalid")
                val guardHttp =
                    OkHttpClient
                        .Builder()
                        .addInterceptor { throw NativeWriteGuardAbortedException(guardCause) }
                        .build()
                try {
                    val backoffSub = BotIdentitySubmission(plan)
                    val distBackoffErr =
                        runCatching { AgentDistributionClient(origin, backoffHttp).deleteProfile("bot-b", backoffSub) }.exceptionOrNull()
                    assertTrue(distBackoffErr === backoff)
                    assertFalse(backoffSub.reachedNetwork)
                    assertEquals(BotIdentityOutcome.NotSent, backoffSub.outcome)

                    val deferredSub = BotIdentitySubmission(plan)
                    val distDeferredErr =
                        runCatching {
                            AgentDistributionClient(origin, deferredHttp).deleteProfile("bot-b", deferredSub)
                        }.exceptionOrNull()
                    assertTrue(distDeferredErr === deferred)
                    assertFalse(deferredSub.reachedNetwork)
                    assertEquals(BotIdentityOutcome.NotSent, deferredSub.outcome)

                    val guardSub = BotIdentitySubmission(plan)
                    val distGuardErr =
                        runCatching { AgentDistributionClient(origin, guardHttp).deleteProfile("bot-b", guardSub) }.exceptionOrNull()
                    assertTrue(
                        "Expected guardCause or coroutine stack-recovery copy, got $distGuardErr",
                        distGuardErr === guardCause || (distGuardErr is IllegalStateException && distGuardErr.cause === guardCause),
                    )
                    assertFalse(guardSub.reachedNetwork)
                    assertEquals(BotIdentityOutcome.NotSent, guardSub.outcome)
                } finally {
                    guardHttp.dispatcher.executorService.shutdown()
                    guardHttp.connectionPool.evictAll()
                }
            } finally {
                for (client in listOf(backoffHttp, deferredHttp, disconnectHttp)) {
                    client.dispatcher.executorService.shutdown()
                    client.connectionPool.evictAll()
                }
            }

            // AgentDistributionClient post-send disconnect leaves reachedNetwork=true, outcome=Awaiting, maybeAccepted=true.
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
                val postSub = BotIdentitySubmission(planForServer(server.url("/").toString()))
                val plainHttp = OkHttpClient()
                try {
                    val err =
                        runCatching {
                            AgentDistributionClient(server.url("/"), plainHttp).deleteProfile("bot-b", postSub)
                        }.exceptionOrNull() as? ApiException
                    assertNotNull(err)
                    assertTrue(err!!.maybeAccepted)
                    assertTrue(postSub.reachedNetwork)
                    assertEquals(BotIdentityOutcome.Awaiting, postSub.outcome)
                } finally {
                    plainHttp.dispatcher.executorService.shutdown()
                    plainHttp.connectionPool.evictAll()
                }
            }
        }

    private fun planForServer(serverOrigin: String): ReviewedBotChange =
        ReviewedBotChange(
            owner = TaskOwner(serverOrigin.trimEnd('/'), "test", 1, 2L, "bot-b", 3L, 4L to 5L),
            original =
                AgentProfileEntry(
                    name = "bot-b",
                    isDefault = false,
                    model = null,
                    provider = null,
                    hasEnv = false,
                    skillCount = 0,
                    gatewayRunning = false,
                    description = "",
                    descriptionAuto = false,
                    displayName = "",
                    botTitle = "",
                    uiPreferences = BotProfileUiPreferences(),
                    distributionName = null,
                    distributionVersion = null,
                    distributionSource = null,
                    hasAlias = false,
                ),
            change = BotDirectoryChange.Delete,
            newName = "",
        )
}
