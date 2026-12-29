package app.hermes.android

import android.annotation.SuppressLint
import android.content.pm.ServiceInfo
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class LongTaskResilienceTest {
    private val subject =
        MobileGrantSubject(
            serverOrigin = "https://hermes.example.com",
            accountIdentity = "acct-long-task",
            deviceId = "dev_phone_1",
            botProfile = "default",
        )

    private class FakePhoneLock(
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

    private class RecordingWorkScheduler : RelayWorkScheduler {
        val periodicCalls = mutableListOf<Triple<String, ExistingPeriodicWorkPolicy, PeriodicWorkRequest>>()
        val oneTimeCalls = mutableListOf<Triple<String, ExistingWorkPolicy, OneTimeWorkRequest>>()
        val cancelled = mutableListOf<String>()

        override fun enqueueUniquePeriodic(
            uniqueWorkName: String,
            policy: ExistingPeriodicWorkPolicy,
            request: PeriodicWorkRequest,
        ) {
            periodicCalls += Triple(uniqueWorkName, policy, request)
        }

        override fun enqueueUniqueOneTime(
            uniqueWorkName: String,
            policy: ExistingWorkPolicy,
            request: OneTimeWorkRequest,
        ) {
            oneTimeCalls += Triple(uniqueWorkName, policy, request)
        }

        override fun cancelUniqueWork(uniqueWorkName: String) {
            cancelled += uniqueWorkName
        }
    }

    private fun grant(
        id: String,
        capability: MobileCapability = MobileCapability.REMINDERS,
        allowBackground: Boolean = true,
        allowScreenLocked: Boolean = true,
    ): MobileCapabilityGrant =
        MobileCapabilityGrant(
            grantId = id,
            subject = subject,
            capability = capability,
            allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
            dataScope = MobileDataScope(calendarIds = setOf("cal-1"), allReminders = true, allCalendars = false),
            confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
            duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
            allowBackground = allowBackground,
            allowScreenLocked = allowScreenLocked,
            createdAtWallMs = 1_000L,
        )

    private fun request(
        id: String,
        operation: String = "reminders.list",
        leaseChar: Char = 'a',
        expiresAt: Double = 600.0,
    ): MobileClaimedRequest =
        MobileClaimedRequest(
            id = id,
            profile = "default",
            deviceId = "dev_phone_1",
            operation = operation,
            arguments = JSONObject(),
            status = "running",
            createdAt = 1.0,
            expiresAt = expiresAt,
            lease = leaseChar.toString().repeat(32),
        )

    private suspend fun openGatewayLink(
        frames: MutableList<JSONObject>,
        onReceiptPoll: (Int) -> JSONObject,
        onSocketReady: (NativeGatewaySocket, WebSocket) -> Unit = { _, _ -> },
    ): Pair<NativeGatewayConnection, WebSocket> {
        val transport = NativeGatewaySocket(30_000L, onUnused = NativeGatewaySocket::close, profile = "default")
        val handshake = Request.Builder().url("http://localhost/").build()
        var receiptPollCount = 0
        val socket =
            object : WebSocket {
                override fun request(): Request = handshake

                override fun queueSize(): Long = 0L

                override fun send(bytes: ByteString): Boolean = false

                override fun close(
                    code: Int,
                    reason: String?,
                ): Boolean = true

                override fun cancel() = Unit

                override fun send(text: String): Boolean {
                    val req = JSONObject(text)
                    val method = req.getString("method")
                    if (method != "session.detach") frames += req
                    val result =
                        when (method) {
                            "session.resume" ->
                                JSONObject()
                                    .put("session_id", "session-1")
                                    .put("replay_epoch", "epoch-1")
                                    .put("last_sequence", 0L)
                                    .put("subscription_id", "sub-session-1")
                            "session.detach" -> JSONObject().put("detached", true)
                            "config.set" -> JSONObject()
                            "prompt.submit" ->
                                JSONObject()
                                    .put("status", "running")
                                    .put("admission_id", "adm-long-1")
                                    .put("execution_generation", 9L)
                                    .put("ref", JSONObject().put("session_id", "session-1"))
                            "prompt.receipt" -> {
                                val includeResult = req.getJSONObject("params").optBoolean("include_result")
                                if (includeResult) {
                                    receiptPollCount++
                                    onReceiptPoll(receiptPollCount)
                                } else {
                                    JSONObject()
                                        .put("status", "running")
                                        .put("admission_id", "adm-long-1")
                                        .put("execution_generation", 9L)
                                        .put("ref", JSONObject().put("session_id", "session-1"))
                                }
                            }
                            "session.events.since" -> JSONObject().put("events", JSONArray()).put("replay_epoch", "epoch-1")
                            else -> JSONObject()
                        }
                    val ack =
                        JSONObject()
                            .put("jsonrpc", "2.0")
                            .put("id", req.get("id"))
                            .put("result", result)
                    transport.onMessage(this, ack.toString())
                    return true
                }
            }
        val response =
            Response
                .Builder()
                .request(handshake)
                .protocol(Protocol.HTTP_1_1)
                .code(101)
                .message("Switching Protocols")
                .header("Sec-WebSocket-Protocol", "hermes-gateway-v1")
                .build()
        transport.onOpen(socket, response)
        val ready =
            JSONObject()
                .put("type", "gateway.ready")
                .put("payload", JSONObject().put("session_authority", true))
        transport.onMessage(
            socket,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", "event")
                .put("params", ready)
                .toString(),
        )
        onSocketReady(transport, socket)
        return transport.acquire(receivePrompts = true) to socket
    }

    private fun runningReceipt(): JSONObject =
        JSONObject()
            .put("status", "running")
            .put("admission_id", "adm-long-1")
            .put("execution_generation", 9L)
            .put("ref", JSONObject().put("session_id", "session-1"))

    private fun terminalReceipt(finalText: String): JSONObject =
        JSONObject()
            .put("status", "terminal")
            .put("outcome", "completed")
            .put("admission_id", "adm-long-1")
            .put("execution_generation", 9L)
            .put("ref", JSONObject().put("session_id", "session-1"))
            .put("result", JSONObject().put("final_response", finalText))

    private fun unrelatedSessionFrame(seq: Long): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("method", "event")
            .put(
                "params",
                JSONObject()
                    .put("type", "message.delta")
                    .put("session_id", "other-session")
                    .put("seq", seq)
                    .put("replay_epoch", "epoch-other")
                    .put("admission_id", "adm-other")
                    .put("execution_generation", 1L)
                    .put("payload", JSONObject().put("text", "noise")),
            ).toString()

    private fun deltaFrame(
        seq: Long,
        text: String,
    ): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("method", "event")
            .put(
                "params",
                JSONObject()
                    .put("type", "message.delta")
                    .put("session_id", "session-1")
                    .put("seq", seq)
                    .put("replay_epoch", "epoch-1")
                    .put("admission_id", "adm-long-1")
                    .put("execution_generation", 9L)
                    .put("payload", JSONObject().put("text", text)),
            ).toString()

    @Test
    fun silentRunningOver300SecondsReconcilesReadOnlyDespiteUnrelatedNoiseAndResetsOnLiveEvent() =
        runTest {
            assertEquals(45_000L, nextSilentLivenessDelayMs(0))
            assertEquals(60_000L, nextSilentLivenessDelayMs(1))
            assertEquals(90_000L, nextSilentLivenessDelayMs(2))
            assertEquals(120_000L, nextSilentLivenessDelayMs(3))
            assertEquals(120_000L, nextSilentLivenessDelayMs(99))

            val frames = mutableListOf<JSONObject>()
            val pollTimes = mutableListOf<Long>()
            lateinit var transportRef: NativeGatewaySocket
            lateinit var socketRef: WebSocket
            val (link, _) =
                openGatewayLink(
                    frames = frames,
                    onReceiptPoll = { poll ->
                        pollTimes += testScheduler.currentTime
                        if (poll < 5) runningReceipt() else terminalReceipt("阶段进度。长任务 360 秒后完成")
                    },
                    onSocketReady = { t, s ->
                        transportRef = t
                        socketRef = s
                    },
                )
            val turn = LiveTurn()
            var saved = NativeCheckpoint("epoch-1", 0L)
            val stream = NativeTurnStream(saved).also { it.silentClockMs = { testScheduler.currentTime } }
            turn.native = stream
            try {
                val attached = attachNative(link, "session-1", "sub-long")
                val receiptReady = CompletableDeferred<Unit>()
                var completion: NativeCompletion? = null
                val readerJob =
                    launch {
                        completion =
                            stream.read(
                                link,
                                attached,
                                turn,
                                "执行长任务",
                                "sub-long",
                                false,
                                saved,
                                onReceipt = { receiptReady.complete(Unit) },
                            ) {
                                saved = it
                                true
                            }
                    }

                // submitPrompt hops through Dispatchers.IO; wait until the receipt enters the select loop.
                var waited = 0
                while (!receiptReady.isCompleted && waited < 500) {
                    runCurrent()
                    if (!receiptReady.isCompleted) Thread.sleep(10L)
                    waited++
                }
                assertTrue("prompt.submit receipt did not arrive in time", receiptReady.isCompleted)
                runCurrent()

                // Emit unrelated session frames every 10s; silent liveness must still fire at 45s.
                repeat(4) { i ->
                    advanceTimeBy(10_000L)
                    transportRef.onMessage(socketRef, unrelatedSessionFrame(seq = (i + 1).toLong()))
                    runCurrent()
                }
                assertTrue(pollTimes.isEmpty())
                advanceTimeBy(5_000L)
                runCurrent()
                assertEquals(listOf(45_000L), pollTimes)
                assertEquals("仍在执行，暂未收到新输出。", stream.receiptHint)

                // A genuine live event clears the silence hint and resets backoff back to 45s.
                advanceTimeBy(10_000L)
                transportRef.onMessage(socketRef, deltaFrame(seq = 1L, text = "阶段进度。"))
                runCurrent()
                assertNull(stream.receiptHint)
                assertEquals(1, pollTimes.size)

                // Remain completely silent past 300s from the last live event (45 + 60 + 90 + 120 = 315s).
                advanceTimeBy(315_000L)
                runCurrent()
                readerJob.join()

                assertEquals(listOf(45_000L, 100_000L, 160_000L, 250_000L, 370_000L), pollTimes)
                assertEquals("completed", completion?.status)
                assertNull(stream.receiptHint)
                assertEquals("阶段进度。长任务 360 秒后完成", turn.streamedText)
                assertEquals(1, frames.count { it.getString("method") == "prompt.submit" })
                assertEquals("adm-long-1", saved.admissionId)
                assertTrue(saved.maybeAccepted)
            } finally {
                link.close()
            }
        }

    @Test
    fun preAdmissionUncertainReasonsStayProtectedForLongTaskRetries() {
        val protected = listOf("admission_conflict", "runtime_draining", "overloaded", "storage_unavailable", "timeout")
        for (reason in protected) {
            assertFalse(reason, NativeGatewayRpcException(4001, reason).isDefinitePreAdmissionRejection())
        }
        assertEquals(35, MOBILE_CONNECTOR_LEASE_SECONDS)
        val req = request("lease-check", expiresAt = 100.0).withClaimedAtIfMissing(90.0)
        assertEquals(125.0, req.effectiveDeadlineSeconds(), 0.0001)
    }

    @Test
    fun concurrentDispatchPreventsHeadOfLineBlockingEnforcesBoundAndReChecksRevokedCapability() =
        runTest {
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { 2_000L }
            val coordinator = MobileExecutionCoordinator(store) { 2_000L }
            store.upsert(grant("bg-rem", MobileCapability.REMINDERS, allowBackground = true))
            val lock = FakePhoneLock(initialUnlocked = true)

            val slowStarted = CompletableDeferred<Unit>()
            val completedOrder = CopyOnWriteArrayList<String>()
            val claims = AtomicInteger(0)
            val batch =
                listOf(
                    request("slow-360s", operation = "reminders.list", leaseChar = 'a', expiresAt = 500.0),
                    request("fast-1", operation = "reminders.list", leaseChar = 'b', expiresAt = 500.0),
                    request("fast-2", operation = "reminders.list", leaseChar = 'c', expiresAt = 500.0),
                    request("bad-io", operation = "reminders.list", leaseChar = 'd', expiresAt = 500.0),
                )
            val activeCount = AtomicInteger(0)
            val maxObserved = AtomicInteger(0)
            val transport =
                object : ConnectorBackgroundTransport {
                    override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                    override suspend fun claimPending(): List<MobileClaimedRequest> =
                        if (claims.getAndIncrement() == 0) batch else emptyList()

                    override suspend fun executeAndSubmit(
                        request: MobileClaimedRequest,
                        screenUnlocked: Boolean,
                    ): ConnectorBackgroundExecResult {
                        val running = activeCount.incrementAndGet()
                        maxObserved.accumulateAndGet(running, ::maxOf)
                        try {
                            return when (request.id) {
                                "slow-360s" -> {
                                    slowStarted.complete(Unit)
                                    delay(360_000L)
                                    completedOrder += request.id
                                    ConnectorBackgroundExecResult.Completed
                                }
                                "bad-io" -> throw IOException("transient failure")
                                else -> {
                                    delay(10L)
                                    completedOrder += request.id
                                    ConnectorBackgroundExecResult.Completed
                                }
                            }
                        } finally {
                            activeCount.decrementAndGet()
                        }
                    }
                }

            val binding = ConnectorBackgroundBinding(subject, "dev_phone_1", store, coordinator, transport, lock)
            val runtime =
                ConnectorBackgroundRuntime(
                    binding = binding,
                    scope = backgroundScope,
                    clockWallMs = { 2_000L },
                    maxConcurrentRequests = 4,
                )
            var processed = -1
            val pollJob = launch { processed = runtime.pollOnce() }
            slowStarted.await()
            advanceTimeBy(100L)
            runCurrent()

            // Fast requests complete immediately while slow-360s is still running; bad-io is isolated.
            assertEquals(listOf("fast-1", "fast-2"), completedOrder.sorted())
            assertEquals(1, runtime.inFlightCount)

            advanceTimeBy(360_000L)
            pollJob.join()
            assertEquals(3, processed)
            assertEquals(0, runtime.inFlightCount)
            assertTrue(completedOrder.contains("slow-360s"))
            assertEquals(4, maxObserved.get())
            runtime.close()

            // Verify maxConcurrentRequests bound and TOCTOU revocation while queued on semaphore.
            val store2 = MobileGrantStore(InMemoryMobileGrantStorage()) { 2_000L }
            val coord2 = MobileExecutionCoordinator(store2) { 2_000L }
            store2.upsert(grant("bg-rem-2", MobileCapability.REMINDERS, allowBackground = true))
            store2.upsert(grant("bg-cal-2", MobileCapability.CALENDAR, allowBackground = true))
            val releaseHolders = CompletableDeferred<Unit>()
            val holderCount = AtomicInteger(0)
            val boundedMax = AtomicInteger(0)
            val boundedExecuted = CopyOnWriteArrayList<String>()
            val batch2 =
                listOf(
                    request("hold-1", operation = "reminders.list", leaseChar = 'e'),
                    request("hold-2", operation = "reminders.list", leaseChar = 'f'),
                    request("queued-cal", operation = "calendar.events", leaseChar = 'g'),
                    request("queued-rem", operation = "reminders.list", leaseChar = 'h'),
                )
            val boundedClaims = AtomicInteger(0)
            val boundedActive = AtomicInteger(0)
            val boundedTransport =
                object : ConnectorBackgroundTransport {
                    override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                    override suspend fun claimPending(): List<MobileClaimedRequest> =
                        if (boundedClaims.getAndIncrement() == 0) batch2 else emptyList()

                    override suspend fun executeAndSubmit(
                        request: MobileClaimedRequest,
                        screenUnlocked: Boolean,
                    ): ConnectorBackgroundExecResult {
                        val running = boundedActive.incrementAndGet()
                        boundedMax.accumulateAndGet(running, ::maxOf)
                        try {
                            if (request.id.startsWith("hold-")) {
                                holderCount.incrementAndGet()
                                releaseHolders.await()
                            }
                            boundedExecuted += request.id
                            return ConnectorBackgroundExecResult.Completed
                        } finally {
                            boundedActive.decrementAndGet()
                        }
                    }
                }
            val binding2 = ConnectorBackgroundBinding(subject, "dev_phone_1", store2, coord2, boundedTransport, lock)
            val runtime2 =
                ConnectorBackgroundRuntime(
                    binding = binding2,
                    scope = backgroundScope,
                    clockWallMs = { 2_000L },
                    maxConcurrentRequests = 2,
                )
            val pollJob2 = launch { runtime2.pollOnce() }
            runCurrent()
            assertEquals(2, holderCount.get())
            assertEquals(2, boundedMax.get())

            // Revoke CALENDAR while queued-cal waits on semaphore; REMINDERS must keep running.
            store2.upsert(
                grant("deny-cal", MobileCapability.CALENDAR, allowBackground = false).copy(
                    duration = MobileGrantDuration.DENY,
                ),
            )
            releaseHolders.complete(Unit)
            pollJob2.join()
            assertEquals(2, boundedMax.get())
            assertFalse("Revoked queued capability must never execute", "queued-cal" in boundedExecuted)
            assertTrue(coord2.isRequestRevoked(subject, "queued-cal", 2_000L))
            assertTrue("Unrelated authorized queued request must still execute", "queued-rem" in boundedExecuted)
            runtime2.close()
        }

    @Test(expected = IllegalArgumentException::class)
    fun runtimeRejectsNonPositiveConcurrencyLimit() {
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { 2_000L }
        val coordinator = MobileExecutionCoordinator(store) { 2_000L }
        val noop =
            object : ConnectorBackgroundTransport {
                override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                override suspend fun claimPending(): List<MobileClaimedRequest> = emptyList()

                override suspend fun executeAndSubmit(
                    request: MobileClaimedRequest,
                    screenUnlocked: Boolean,
                ): ConnectorBackgroundExecResult = ConnectorBackgroundExecResult.Completed
            }
        ConnectorBackgroundRuntime(
            binding = ConnectorBackgroundBinding(subject, "dev_phone_1", store, coordinator, noop, FakePhoneLock()),
            scope = CoroutineScope(Dispatchers.Unconfined),
            maxConcurrentRequests = 0,
        )
    }

    @SuppressLint("RestrictedApi")
    @Test
    fun onTimeoutPersists24hQuotaAutoClearsAfterExpiryAndFallsBackWithoutResendingInFlightWork() =
        runTest {
            val baseWall = 1_700_000_000_000L
            var nowWall = baseWall
            val storage = InMemoryConnectorFgsQuotaStorage()
            val quotaStore = ConnectorFgsQuotaStore(storage)

            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { nowWall }
            val coordinator = MobileExecutionCoordinator(store) { nowWall }
            store.upsert(grant("bg-rem", MobileCapability.REMINDERS, allowBackground = true))
            val lock = FakePhoneLock(initialUnlocked = true)
            val scheduler = RecordingWorkScheduler()
            val inFlightStarted = CompletableDeferred<Unit>()
            val inFlightNeverFinishes = CompletableDeferred<Unit>()
            val wakeExecuted = CopyOnWriteArrayList<String>()
            val claims = AtomicInteger(0)
            val transport =
                object : ConnectorBackgroundTransport {
                    override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                    override suspend fun claimPending(): List<MobileClaimedRequest> =
                        if (claims.getAndIncrement() == 0) {
                            listOf(request("in-flight-req", expiresAt = (baseWall / 1_000.0) + 300.0))
                        } else {
                            listOf(
                                request("in-flight-req", expiresAt = (baseWall / 1_000.0) + 300.0),
                                request("fresh-after-timeout", leaseChar = 'z', expiresAt = (baseWall / 1_000.0) + 300.0),
                            )
                        }

                    override suspend fun executeAndSubmit(
                        request: MobileClaimedRequest,
                        screenUnlocked: Boolean,
                    ): ConnectorBackgroundExecResult {
                        if (request.id == "in-flight-req" && claims.get() == 1) {
                            inFlightStarted.complete(Unit)
                            inFlightNeverFinishes.await()
                        }
                        wakeExecuted += request.id
                        return ConnectorBackgroundExecResult.Completed
                    }
                }
            val binding = ConnectorBackgroundBinding(subject, "dev_phone_1", store, coordinator, transport, lock)
            val runtime = ConnectorBackgroundRuntime(binding, backgroundScope, clockWallMs = { nowWall })
            val pollJob = launch { runtime.pollOnce() }
            inFlightStarted.await()

            val relayFallbacks = AtomicInteger(0)
            val detached = AtomicBoolean(false)
            val stoppedForeground = AtomicBoolean(false)
            val stoppedSelf = AtomicBoolean(false)
            val outcome =
                handleConnectorFgsTimeout(
                    fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                    runtime = runtime,
                    targetSubject = subject,
                    binding = binding,
                    quotaStore = quotaStore,
                    scheduler = scheduler,
                    clockWallMs = { nowWall },
                    relayFallback = { relayFallbacks.incrementAndGet() },
                    onDetachAndInvalidate = { _, _ -> detached.set(true) },
                    onStopForeground = { stoppedForeground.set(true) },
                    onStopSelf = { stoppedSelf.set(true) },
                )
            pollJob.join()

            assertNotNull(outcome.quotaState)
            assertEquals(setOf("in-flight-req"), outcome.fencedInFlightIds)
            assertEquals(connectorWakeWorkName("dev_phone_1"), outcome.fallbackWorkName)
            assertTrue(outcome.relayFallbackRequested)
            assertEquals(1, relayFallbacks.get())
            assertTrue(detached.get())
            assertTrue(stoppedForeground.get())
            assertTrue(stoppedSelf.get())
            assertEquals(1, scheduler.oneTimeCalls.size)
            assertEquals(0, runtime.inFlightCount)
            assertTrue(coordinator.isRequestRevoked(subject, "in-flight-req", nowWall))

            // Fallback wake worker must NOT re-execute the fenced in-flight request.
            val wakeResult =
                MobileConnectorWakeHandler.executeWakePass(
                    payload = ConnectorWakePayload("dev_phone_1", profile = "default"),
                    binding = binding,
                    clockWallMs = { nowWall },
                )
            assertEquals(ConnectorWakeRunResult.Processed(1), wakeResult)
            assertEquals(listOf("fresh-after-timeout"), wakeExecuted)

            // 24h rolling quota stays active through 23h59m59s and auto-clears at 24h.
            assertTrue(quotaStore.isExhausted(baseWall))
            assertTrue(quotaStore.isExhausted(baseWall + CONNECTOR_FGS_QUOTA_WINDOW_MS - 1_000L))
            assertFalse(quotaStore.isExhausted(baseWall + CONNECTOR_FGS_QUOTA_WINDOW_MS))
            assertNull("Expired quota entry must auto-clear from storage", storage.read())

            // Corrupt JSON, clock rollback, and oversized window auto-clear safely.
            storage.write("{bad-json")
            assertNull(quotaStore.activeState(baseWall))
            assertNull(storage.read())

            quotaStore.markExhausted(baseWall)
            assertNull(quotaStore.activeState(baseWall - 1L))
            assertNull(storage.read())

            storage.write(
                JSONObject()
                    .put("exhausted_at_ms", baseWall)
                    .put("expires_at_ms", baseWall + CONNECTOR_FGS_QUOTA_WINDOW_MS + 60_000L)
                    .put("fgs_type", ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                    .toString(),
            )
            assertNull(quotaStore.activeState(baseWall + 1_000L))
            assertNull(storage.read())

            // Non-dataSync timeout shuts down without poisoning dataSync quota.
            val otherTypeOutcome =
                handleConnectorFgsTimeout(
                    fgsType = 0,
                    runtime = null,
                    targetSubject = subject,
                    binding = binding,
                    quotaStore = quotaStore,
                    scheduler = RecordingWorkScheduler(),
                    clockWallMs = { nowWall },
                )
            assertNull(otherTypeOutcome.quotaState)
            assertFalse(quotaStore.isExhausted(nowWall))

            // Fail-closed: revoked binding still persists 24h quota & stops without scheduling fallback.
            coordinator.revokeSubject(subject)
            val revokedScheduler = RecordingWorkScheduler()
            val revokedRelay = AtomicInteger(0)
            val revokedOutcome =
                handleConnectorFgsTimeout(
                    fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                    runtime = null,
                    targetSubject = subject,
                    binding = binding,
                    quotaStore = quotaStore,
                    scheduler = revokedScheduler,
                    clockWallMs = { nowWall },
                    relayFallback = { revokedRelay.incrementAndGet() },
                )
            assertNotNull(revokedOutcome.quotaState)
            assertNull(revokedOutcome.fallbackWorkName)
            assertFalse(revokedOutcome.relayFallbackRequested)
            assertTrue(revokedScheduler.oneTimeCalls.isEmpty())
            assertEquals(0, revokedRelay.get())
            assertTrue(quotaStore.isExhausted(nowWall))
        }

    @Test
    fun quotaStoreHandlesWriteFailureCapsOversizedPayloadAndClearsExpiredAsync() {
        val baseWall = 1_700_000_000_000L
        var stored: String? = null
        var syncClears = 0
        var asyncClears = 0
        var writeResult = false
        var throwOnWrite = false
        val fakeStorage =
            object : ConnectorFgsQuotaStorage {
                override fun read(): String? = stored

                override fun write(serialized: String): Boolean {
                    if (throwOnWrite) throw IllegalStateException("disk error")
                    if (!writeResult) return false
                    stored = serialized
                    return true
                }

                override fun clear(): Boolean {
                    syncClears++
                    stored = null
                    return true
                }

                override fun clearAsync(): Boolean {
                    asyncClears++
                    stored = null
                    return true
                }
            }
        val store = ConnectorFgsQuotaStore(fakeStorage)

        // Write failure returns null and does not claim quota exhaustion was persisted.
        assertNull(store.markExhausted(baseWall))
        assertFalse(store.isExhausted(baseWall))

        // Write exception inside handleConnectorFgsTimeout still completes shutdown without throwing.
        throwOnWrite = true
        val stoppedForeground = AtomicBoolean(false)
        val stoppedSelf = AtomicBoolean(false)
        val failOutcome =
            handleConnectorFgsTimeout(
                fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                runtime = null,
                targetSubject = subject,
                binding = null,
                quotaStore = store,
                scheduler = RecordingWorkScheduler(),
                clockWallMs = { baseWall },
                onStopForeground = { stoppedForeground.set(true) },
                onStopSelf = { stoppedSelf.set(true) },
            )
        assertNull(failOutcome.quotaState)
        assertTrue(stoppedForeground.get())
        assertTrue(stoppedSelf.get())

        // Oversized raw payload is rejected and cleared asynchronously without JSON parsing or sync commit.
        throwOnWrite = false
        writeResult = true
        stored = "x".repeat(1_025)
        assertNull(store.activeState(baseWall))
        assertNull(stored)
        assertEquals(0, syncClears)
        assertEquals(1, asyncClears)

        // Expired valid state also clears asynchronously.
        assertNotNull(store.markExhausted(baseWall))
        assertNull(store.activeState(baseWall + CONNECTOR_FGS_QUOTA_WINDOW_MS))
        assertNull(stored)
        assertEquals(0, syncClears)
        assertEquals(2, asyncClears)
    }
}
