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

    private fun requestWithArgs(
        id: String,
        operation: String,
        arguments: JSONObject,
        leaseChar: Char = 'a',
        expiresAt: Double = 600.0,
        profile: String = "default",
        deviceId: String = "dev_phone_1",
    ): MobileClaimedRequest =
        MobileClaimedRequest(
            id = id,
            profile = profile,
            deviceId = deviceId,
            operation = operation,
            arguments = arguments,
            status = "running",
            createdAt = 1.0,
            expiresAt = expiresAt,
            lease = leaseChar.toString().repeat(32),
        )

    private fun grantFor(
        targetSubject: MobileGrantSubject,
        id: String,
        capability: MobileCapability = MobileCapability.REMINDERS,
        operations: Set<MobileOperationType> =
            setOf(MobileOperationType.READ, MobileOperationType.CREATE, MobileOperationType.UPDATE, MobileOperationType.DELETE),
        allowBackground: Boolean = true,
        allowScreenLocked: Boolean = true,
    ): MobileCapabilityGrant =
        MobileCapabilityGrant(
            grantId = id,
            subject = targetSubject,
            capability = capability,
            allowedOperations = operations,
            dataScope = MobileDataScope(calendarIds = setOf("cal-1", "cal-2"), allReminders = true, allCalendars = false),
            confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
            duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
            allowBackground = allowBackground,
            allowScreenLocked = allowScreenLocked,
            createdAtWallMs = 1_000L,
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
            MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
            try {
                val baseWall = 1_700_000_000_000L
                val nowWall = baseWall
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
                        sdkIntProvider = { 35 },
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
                MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
                val otherTypeOutcome =
                    handleConnectorFgsTimeout(
                        fgsType = 0,
                        runtime = null,
                        targetSubject = subject,
                        binding = binding,
                        quotaStore = quotaStore,
                        scheduler = RecordingWorkScheduler(),
                        clockWallMs = { nowWall },
                        sdkIntProvider = { 35 },
                    )
                assertNull(otherTypeOutcome.quotaState)
                assertFalse(quotaStore.isExhausted(nowWall))

                // Fail-closed: revoked binding still records API 35+ quota & stops without scheduling fallback.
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
                        sdkIntProvider = { 35 },
                        relayFallback = { revokedRelay.incrementAndGet() },
                    )
                assertNotNull(revokedOutcome.quotaState)
                assertNull(revokedOutcome.fallbackWorkName)
                assertFalse(revokedOutcome.relayFallbackRequested)
                assertTrue(revokedScheduler.oneTimeCalls.isEmpty())
                assertEquals(0, revokedRelay.get())
                assertTrue(quotaStore.isExhausted(nowWall))
            } finally {
                MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
            }
        }

    @Test
    fun quotaStoreHandlesWriteFailureCapsOversizedPayloadAndClearsExpiredAsync() {
        MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
        try {
            val baseWall = 1_700_000_000_000L
            var stored: String? = null
            var syncClears = 0
            var asyncClears = 0
            var syncWrites = 0
            var asyncWrites = 0
            var writeResult = false
            var throwOnWrite = false
            val fakeStorage =
                object : ConnectorFgsQuotaStorage {
                    override fun read(): String? = stored

                    override fun write(serialized: String): Boolean {
                        syncWrites++
                        if (throwOnWrite) throw IllegalStateException("disk error")
                        if (!writeResult) return false
                        stored = serialized
                        return true
                    }

                    override fun writeAsync(serialized: String): Boolean {
                        asyncWrites++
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
            assertNull(store.markExhaustedAsync(baseWall))
            assertFalse(store.isExhausted(baseWall))
            assertEquals(0, syncWrites)
            assertEquals(1, asyncWrites)

            // Write exception inside handleConnectorFgsTimeout still completes shutdown without throwing.
            throwOnWrite = true
            val stoppedForeground = AtomicBoolean(false)
            val stoppedSelf = AtomicBoolean(false)
            val persistFailed = AtomicBoolean(false)
            val failOutcome =
                handleConnectorFgsTimeout(
                    fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                    runtime = null,
                    targetSubject = subject,
                    binding = null,
                    quotaStore = store,
                    scheduler = RecordingWorkScheduler(),
                    clockWallMs = { baseWall },
                    sdkIntProvider = { 35 },
                    onStopForeground = { stoppedForeground.set(true) },
                    onStopSelf = { stoppedSelf.set(true) },
                    onQuotaPersistFailed = { persistFailed.set(true) },
                )
            assertNull(failOutcome.quotaState)
            assertTrue(stoppedForeground.get())
            assertTrue(stoppedSelf.get())
            assertTrue(persistFailed.get())
            assertEquals(0, syncWrites)

            // Oversized raw payload is rejected and cleared asynchronously without JSON parsing or sync commit.
            throwOnWrite = false
            writeResult = true
            stored = "x".repeat(1_025)
            assertNull(store.activeState(baseWall))
            assertNull(stored)
            assertEquals(0, syncClears)
            assertEquals(1, asyncClears)

            // Expired valid state also clears asynchronously.
            assertNotNull(store.markExhaustedAsync(baseWall))
            assertNull(store.activeState(baseWall + CONNECTOR_FGS_QUOTA_WINDOW_MS))
            assertNull(stored)
            assertEquals(0, syncClears)
            assertEquals(2, asyncClears)
        } finally {
            MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
        }
    }

    @Test
    fun api34SingleArgOnTimeoutDoesNotExhaustDataSyncQuotaOrBlockFutureStarts() =
        runTest {
            MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
            try {
                val baseWall = 1_700_000_000_000L
                val storage = InMemoryConnectorFgsQuotaStorage()
                val quotaStore = ConnectorFgsQuotaStore(storage)
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWall }
                val coordinator = MobileExecutionCoordinator(store) { baseWall }
                store.upsert(grant("bg-rem", MobileCapability.REMINDERS, allowBackground = true))
                val started = CompletableDeferred<Unit>()
                val neverFinishes = CompletableDeferred<Unit>()
                val transport =
                    object : ConnectorBackgroundTransport {
                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                        override suspend fun claimPending(): List<MobileClaimedRequest> =
                            listOf(request("short-service-in-flight", expiresAt = (baseWall / 1_000.0) + 300.0))

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult {
                            started.complete(Unit)
                            neverFinishes.await()
                            return ConnectorBackgroundExecResult.Completed
                        }
                    }
                val binding = ConnectorBackgroundBinding(subject, "dev_phone_1", store, coordinator, transport, FakePhoneLock())
                val runtime = ConnectorBackgroundRuntime(binding, backgroundScope, clockWallMs = { baseWall })
                val pollJob = launch { runtime.pollOnce() }
                started.await()

                val events = mutableListOf<String>()
                handleLegacyShortServiceTimeout(
                    runtime = runtime,
                    targetSubject = subject,
                    onDetachAndInvalidate = { _, _ -> events += "detach" },
                    onStopForeground = { events += "stopForeground" },
                    onStopSelf = { events += "stopSelf" },
                )
                pollJob.join()

                assertEquals(listOf("stopForeground", "stopSelf", "detach"), events)
                assertFalse(quotaStore.isExhausted(baseWall))
                assertNull(storage.read())
                assertFalse(MobileConnectorBackgroundRegistry.isConnectorFgsUnavailable(quotaStore, baseWall, sdkIntProvider = { 34 }))
                assertFalse(MobileConnectorBackgroundRegistry.isConnectorFgsUnavailable(quotaStore, baseWall, sdkIntProvider = { 35 }))
                assertTrue(coordinator.isRequestRevoked(subject, "short-service-in-flight", baseWall))

                // Guarded 2-arg path on API 34 also skips API 35+ dataSync quota exhaustion.
                val api34Outcome =
                    handleConnectorFgsTimeout(
                        fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                        runtime = null,
                        targetSubject = subject,
                        binding = binding,
                        quotaStore = quotaStore,
                        scheduler = RecordingWorkScheduler(),
                        clockWallMs = { baseWall },
                        sdkIntProvider = { 34 },
                    )
                assertNull(api34Outcome.quotaState)
                assertFalse(quotaStore.isExhausted(baseWall))
                assertFalse(MobileConnectorBackgroundRegistry.isConnectorFgsUnavailable(quotaStore, baseWall, sdkIntProvider = { 34 }))
                assertFalse(MobileConnectorBackgroundRegistry.isConnectorFgsUnavailable(quotaStore, baseWall, sdkIntProvider = { 35 }))
            } finally {
                MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
            }
        }

    @Test
    fun api35DataSyncTimeoutBlocksRestartUntilForegroundReturnWithoutResendingOldRequests() =
        runTest {
            MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
            try {
                val baseWall = 1_700_000_000_000L
                val storage = InMemoryConnectorFgsQuotaStorage()
                val quotaStore = ConnectorFgsQuotaStore(storage)
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWall }
                val coordinator = MobileExecutionCoordinator(store) { baseWall }
                store.upsert(grant("bg-rem", MobileCapability.REMINDERS, allowBackground = true))
                val inFlightStarted = CompletableDeferred<Unit>()
                val neverFinishes = CompletableDeferred<Unit>()
                val executedIds = CopyOnWriteArrayList<String>()
                val claims = AtomicInteger(0)
                val transport =
                    object : ConnectorBackgroundTransport {
                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                        override suspend fun claimPending(): List<MobileClaimedRequest> =
                            when (claims.getAndIncrement()) {
                                0 -> listOf(request("in-flight-old", expiresAt = (baseWall / 1_000.0) + 300.0))
                                else ->
                                    listOf(
                                        request("in-flight-old", expiresAt = (baseWall / 1_000.0) + 300.0),
                                        request("fresh-after-fg", leaseChar = 'f', expiresAt = (baseWall / 1_000.0) + 300.0),
                                    )
                            }

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult {
                            if (request.id == "in-flight-old" && claims.get() == 1) {
                                inFlightStarted.complete(Unit)
                                neverFinishes.await()
                            }
                            executedIds += request.id
                            return ConnectorBackgroundExecResult.Completed
                        }
                    }
                val binding = ConnectorBackgroundBinding(subject, "dev_phone_1", store, coordinator, transport, FakePhoneLock())
                val runtime = ConnectorBackgroundRuntime(binding, backgroundScope, clockWallMs = { baseWall })
                val pollJob = launch { runtime.pollOnce() }
                inFlightStarted.await()

                val outcome =
                    handleConnectorFgsTimeout(
                        fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                        runtime = runtime,
                        targetSubject = subject,
                        binding = binding,
                        quotaStore = quotaStore,
                        scheduler = RecordingWorkScheduler(),
                        clockWallMs = { baseWall },
                        sdkIntProvider = { 35 },
                    )
                pollJob.join()

                assertNotNull(outcome.quotaState)
                assertTrue(MobileConnectorBackgroundRegistry.isConnectorFgsUnavailable(quotaStore, baseWall, sdkIntProvider = { 35 }))
                assertTrue(quotaStore.isExhausted(baseWall))
                assertTrue(coordinator.isRequestRevoked(subject, "in-flight-old", baseWall))

                // Real user foreground return resets the gate immediately (even before 24h elapses).
                MobileConnectorBackgroundRegistry.onUserEnteredForeground()
                assertFalse(MobileConnectorBackgroundRegistry.isConnectorFgsUnavailable(quotaStore, baseWall, sdkIntProvider = { 35 }))
                assertNull(storage.read())

                // After leaving to background again, new requests run while fenced old request is NOT resent.
                val freshRuntime = ConnectorBackgroundRuntime(binding, backgroundScope, clockWallMs = { baseWall + 5_000L })
                assertEquals(1, freshRuntime.pollOnce())
                assertEquals(listOf("fresh-after-fg"), executedIds)
                assertTrue(coordinator.isRequestRevoked(subject, "in-flight-old", baseWall + 5_000L))
                freshRuntime.close()

                // Cold-start simulation: persisted timeout cleared even when onUserEnteredForeground() runs before quotaStore attaches.
                assertNotNull(quotaStore.markExhaustedAsync(baseWall))
                MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
                assertTrue(MobileConnectorBackgroundRegistry.isConnectorFgsUnavailable(quotaStore, baseWall, sdkIntProvider = { 35 }))
                MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
                MobileConnectorBackgroundRegistry.onUserEnteredForeground()
                assertFalse(MobileConnectorBackgroundRegistry.isConnectorFgsUnavailable(quotaStore, baseWall, sdkIntProvider = { 35 }))
                assertNull(storage.read())

                // System refusal blocks current-session retries until foreground return.
                assertTrue(MobileConnectorBackgroundRegistry.markFgsUnavailable(ConnectorFgsUnavailableReason.SYSTEM_REFUSED))
                assertTrue(MobileConnectorBackgroundRegistry.isConnectorFgsUnavailable(quotaStore, baseWall, sdkIntProvider = { 34 }))
                MobileConnectorBackgroundRegistry.onUserEnteredForeground()
                assertFalse(MobileConnectorBackgroundRegistry.isConnectorFgsUnavailable(quotaStore, baseWall, sdkIntProvider = { 34 }))

                // Pre-foreground delayed timeout callback must NOT re-exhaust after user entered foreground.
                val preFgEpoch = MobileConnectorBackgroundRegistry.currentFgsResetEpoch()
                var deferredPostStop: (() -> Unit)? = null
                handleConnectorFgsTimeout(
                    fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                    runtime = null,
                    targetSubject = subject,
                    binding = binding,
                    quotaStore = quotaStore,
                    scheduler = RecordingWorkScheduler(),
                    clockWallMs = { baseWall },
                    sdkIntProvider = { 35 },
                    expectedResetEpoch = preFgEpoch,
                    postStopCheck = { MobileConnectorBackgroundRegistry.currentFgsResetEpoch() == preFgEpoch },
                    postStopExecutor = { task -> deferredPostStop = task },
                )
                MobileConnectorBackgroundRegistry.onUserEnteredForeground()
                deferredPostStop?.invoke()
                assertFalse(MobileConnectorBackgroundRegistry.isConnectorFgsUnavailable(quotaStore, baseWall, sdkIntProvider = { 35 }))
                assertNull(storage.read())
            } finally {
                MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
            }
        }

    @Test
    fun timeoutCallsStopForegroundAndStopSelfBeforeAnyDiskRestoreCalendarOrFallbackWork() {
        MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
        try {
            val baseWall = 1_700_000_000_000L
            val events = mutableListOf<String>()
            var stored: String? = null
            val storage =
                object : ConnectorFgsQuotaStorage {
                    override fun read(): String? = stored

                    override fun write(serialized: String): Boolean {
                        events += "syncDiskWrite"
                        stored = serialized
                        return true
                    }

                    override fun writeAsync(serialized: String): Boolean {
                        events += "asyncDiskWrite"
                        stored = serialized
                        return true
                    }

                    override fun clear(): Boolean {
                        stored = null
                        return true
                    }
                }
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWall }
            val coordinator = MobileExecutionCoordinator(store) { baseWall }
            store.upsert(grant("bg-rem", MobileCapability.REMINDERS, allowBackground = true))
            val noop =
                object : ConnectorBackgroundTransport {
                    override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                    override suspend fun claimPending(): List<MobileClaimedRequest> = emptyList()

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
                    transport = noop,
                    phoneLock = FakePhoneLock(),
                    availableCalendarIds = {
                        events += "calendarQuery"
                        emptySet()
                    },
                )
            val scheduler =
                object : RelayWorkScheduler {
                    override fun enqueueUniquePeriodic(
                        uniqueWorkName: String,
                        policy: ExistingPeriodicWorkPolicy,
                        request: PeriodicWorkRequest,
                    ) = Unit

                    override fun enqueueUniqueOneTime(
                        uniqueWorkName: String,
                        policy: ExistingWorkPolicy,
                        request: OneTimeWorkRequest,
                    ) {
                        events += "workManager"
                    }

                    override fun cancelUniqueWork(uniqueWorkName: String) = Unit
                }

            var deferred: (() -> Unit)? = null
            handleConnectorFgsTimeout(
                fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                runtime = null,
                targetSubject = subject,
                quotaStoreProvider = {
                    events += "quotaStoreProvider"
                    ConnectorFgsQuotaStore(storage)
                },
                schedulerProvider = {
                    events += "schedulerProvider"
                    scheduler
                },
                clockWallMs = { baseWall },
                sdkIntProvider = { 35 },
                bindingResolver = {
                    events += "restoreBinding"
                    binding
                },
                relayFallback = { events += "relayFallback" },
                onDetachAndInvalidate = { _, _ -> events += "detach" },
                onStopForeground = { events += "stopForeground" },
                onStopSelf = { events += "stopSelf" },
                postStopExecutor = { task -> deferred = task },
            )

            // Before async post-stop task runs, ONLY stopForeground and stopSelf have executed.
            assertEquals(listOf("stopForeground", "stopSelf"), events)
            assertNotNull(deferred)
            deferred?.invoke()

            assertFalse("sync SharedPreferences.commit() path must never run on timeout", "syncDiskWrite" in events)
            val stopSelfIdx = events.indexOf("stopSelf")
            assertEquals(0, events.indexOf("stopForeground"))
            assertEquals(1, stopSelfIdx)
            listOf(
                "detach",
                "quotaStoreProvider",
                "asyncDiskWrite",
                "restoreBinding",
                "calendarQuery",
                "schedulerProvider",
                "workManager",
                "relayFallback",
            ).forEach { step ->
                val idx = events.indexOf(step)
                assertTrue("Expected $step after stopSelf in $events", idx > stopSelfIdx)
            }
        } finally {
            MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
        }
    }

    @Test
    fun staleTimeoutCallbackDoesNotAffectNewRuntimeBotSwitchOrRevocation() =
        runTest {
            MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
            MobileConnectorBackgroundRegistry.clearBinding()
            try {
                val baseWall = 1_700_000_000_000L
                val storage = InMemoryConnectorFgsQuotaStorage()
                val quotaStore = ConnectorFgsQuotaStore(storage)
                val botA = subject
                val botB =
                    MobileGrantSubject(
                        serverOrigin = "https://hermes.example.com",
                        accountIdentity = "acct-long-task",
                        deviceId = "dev_phone_1",
                        botProfile = "work",
                    )
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWall }
                val coord = MobileExecutionCoordinator(store) { baseWall }
                store.upsert(grantFor(botA, "g-a"))
                store.upsert(grantFor(botB, "g-b"))

                val inFlightAStarted = CompletableDeferred<Unit>()
                val neverFinishes = CompletableDeferred<Unit>()
                val transportA =
                    object : ConnectorBackgroundTransport {
                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                        override suspend fun claimPending(): List<MobileClaimedRequest> =
                            listOf(requestWithArgs("old-a", "reminders.list", JSONObject(), expiresAt = (baseWall / 1_000.0) + 300.0))

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult {
                            inFlightAStarted.complete(Unit)
                            neverFinishes.await()
                            return ConnectorBackgroundExecResult.Completed
                        }
                    }
                val transportB =
                    object : ConnectorBackgroundTransport {
                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                        override suspend fun claimPending(): List<MobileClaimedRequest> = emptyList()

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult = ConnectorBackgroundExecResult.Completed
                    }

                val bindingA = ConnectorBackgroundBinding(botA, "dev_phone_1", store, coord, transportA, FakePhoneLock())
                val bindingB = ConnectorBackgroundBinding(botB, "dev_phone_1", store, coord, transportB, FakePhoneLock())
                val runtimeA = ConnectorBackgroundRuntime(bindingA, backgroundScope, clockWallMs = { baseWall })
                val pollA = launch { runtimeA.pollOnce() }
                inFlightAStarted.await()

                val seqA = MobileConnectorBackgroundRegistry.beginStartIntent(botA)
                val epochA = MobileConnectorBackgroundRegistry.currentFgsResetEpoch()
                val scheduler = RecordingWorkScheduler()
                val relayCalls = AtomicInteger(0)
                var deferredPostStop: (() -> Unit)? = null
                handleConnectorFgsTimeout(
                    fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                    runtime = runtimeA,
                    targetSubject = botA,
                    quotaStoreProvider = { quotaStore },
                    schedulerProvider = { scheduler },
                    clockWallMs = { baseWall },
                    sdkIntProvider = { 35 },
                    expectedResetEpoch = epochA,
                    expectedStartSequence = seqA,
                    postStopCheck = {
                        MobileConnectorBackgroundRegistry.currentFgsResetEpoch() == epochA &&
                            !MobileConnectorBackgroundRegistry.isServiceRuntimeActiveOtherThan(runtimeA)
                    },
                    bindingResolver = { MobileConnectorBackgroundRegistry.currentBinding() },
                    relayFallback = { relayCalls.incrementAndGet() },
                    postStopExecutor = { task -> deferredPostStop = task },
                )

                // Switch to Bot B and start runtime B before Bot A's post-stop timeout task executes.
                val runtimeB = ConnectorBackgroundRuntime(bindingB, backgroundScope, clockWallMs = { baseWall + 100L })
                MobileConnectorBackgroundRegistry.attachBinding(bindingB)
                val seqB = MobileConnectorBackgroundRegistry.beginStartIntent(botB)
                assertTrue(runtimeB.start())
                MobileConnectorBackgroundRegistry.attachRuntime(runtimeB)

                deferredPostStop?.invoke()
                pollA.join()

                // Old runtime A is fenced, while Bot B stays alive, unexhausted, and untouched.
                assertTrue(coord.isRequestRevoked(botA, "old-a", baseWall))
                assertTrue(runtimeB.isRunning)
                assertEquals(botB, MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)
                assertEquals(seqB, MobileConnectorBackgroundRegistry.latestStartState().first)
                assertFalse(MobileConnectorBackgroundRegistry.isConnectorFgsUnavailable(quotaStore, baseWall, sdkIntProvider = { 35 }))
                assertNull(storage.read())
                assertTrue(scheduler.oneTimeCalls.isEmpty())
                assertEquals(0, relayCalls.get())
                runtimeB.close()
                MobileConnectorBackgroundRegistry.clearBinding()

                // Mismatched generation/startId while newer runtime active: do not even call stopSelf.
                var stopFgCalls = 0
                var stopSelfCalls = 0
                var detachCalls = 0
                val mismatchOutcome =
                    handleConnectorFgsTimeout(
                        fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                        runtime = null,
                        targetSubject = botA,
                        quotaStore = quotaStore,
                        scheduler = scheduler,
                        clockWallMs = { baseWall },
                        sdkIntProvider = { 35 },
                        isStale = true,
                        alreadyStopped = false,
                        onDetachAndInvalidate = { _, _ -> detachCalls++ },
                        onStopForeground = { stopFgCalls++ },
                        onStopSelf = { stopSelfCalls++ },
                    )
                assertTrue(mismatchOutcome.ignoredStale)
                assertEquals(0, stopFgCalls)
                assertEquals(0, stopSelfCalls)
                assertEquals(0, detachCalls)
                assertNull(storage.read())

                // Already-stopped service: stop cleanly without marking exhaustion or scheduling fallback.
                val stoppedOutcome =
                    handleConnectorFgsTimeout(
                        fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                        runtime = null,
                        targetSubject = botA,
                        quotaStore = quotaStore,
                        scheduler = scheduler,
                        clockWallMs = { baseWall },
                        sdkIntProvider = { 35 },
                        isStale = true,
                        alreadyStopped = true,
                        onDetachAndInvalidate = { _, _ -> detachCalls++ },
                        onStopForeground = { stopFgCalls++ },
                        onStopSelf = { stopSelfCalls++ },
                    )
                assertTrue(stoppedOutcome.ignoredStale)
                assertEquals(1, stopFgCalls)
                assertEquals(1, stopSelfCalls)
                assertEquals(0, detachCalls)
                assertNull(storage.read())
                assertTrue(scheduler.oneTimeCalls.isEmpty())

                // Revocation before deferred post-stop runs: fences old runtime without enqueuing fallback.
                val revokedBot =
                    MobileGrantSubject(
                        serverOrigin = "https://hermes.example.com",
                        accountIdentity = "acct-long-task",
                        deviceId = "dev_phone_1",
                        botProfile = "revoked-bot",
                    )
                store.upsert(grantFor(revokedBot, "g-rev"))
                val revStarted = CompletableDeferred<Unit>()
                val revTransport =
                    object : ConnectorBackgroundTransport {
                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                        override suspend fun claimPending(): List<MobileClaimedRequest> =
                            listOf(
                                requestWithArgs(
                                    "rev-old-1",
                                    "reminders.list",
                                    JSONObject(),
                                    expiresAt = (baseWall / 1_000.0) + 300.0,
                                    profile = "revoked-bot",
                                ),
                            )

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult {
                            revStarted.complete(Unit)
                            neverFinishes.await()
                            return ConnectorBackgroundExecResult.Completed
                        }
                    }
                val revBinding = ConnectorBackgroundBinding(revokedBot, "dev_phone_1", store, coord, revTransport, FakePhoneLock())
                val revRuntime = ConnectorBackgroundRuntime(revBinding, backgroundScope, clockWallMs = { baseWall })
                val revPoll = launch { revRuntime.pollOnce() }
                revStarted.await()

                val revScheduler = RecordingWorkScheduler()
                val revRelayCalls = AtomicInteger(0)
                var revDeferred: (() -> Unit)? = null
                handleConnectorFgsTimeout(
                    fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                    runtime = revRuntime,
                    targetSubject = revokedBot,
                    binding = revBinding,
                    quotaStore = quotaStore,
                    scheduler = revScheduler,
                    clockWallMs = { baseWall },
                    sdkIntProvider = { 35 },
                    relayFallback = { revRelayCalls.incrementAndGet() },
                    postStopExecutor = { task -> revDeferred = task },
                )
                coord.revokeSubject(revokedBot)
                revDeferred?.invoke()
                revPoll.join()
                assertTrue(coord.isRequestRevoked(revokedBot, "rev-old-1", baseWall))
                assertTrue(revScheduler.oneTimeCalls.isEmpty())
                assertEquals(0, revRelayCalls.get())
            } finally {
                MobileConnectorBackgroundRegistry.clearBinding()
                MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
            }
        }

    @Test
    fun sameWriteTargetSerializesMutatingOpsAndCrossBatchPollDoesNotBlockIndependentWork() =
        runTest {
            assertEquals(1, DEFAULT_MAX_CONNECTOR_CONCURRENCY)

            // Verify writeTargetKey derivation across read-only and mutating operations.
            assertNull(connectorWriteTargetKey(request("ro-1", "calendar.events")))
            assertNull(connectorWriteTargetKey(request("ro-2", "reminders.list")))
            assertNull(connectorWriteTargetKey(request("ro-3", "alarms.list")))
            assertNull(connectorWriteTargetKey(request("ro-4", "location.current")))
            assertNull(connectorWriteTargetKey(request("ro-5", "contacts.search")))
            assertNull(connectorWriteTargetKey(request("ro-6", "health.summary")))

            val cal1a = connectorWriteTargetKey(requestWithArgs("c1a", "calendar.create", JSONObject().put("calendar_id", "cal-1")))
            val cal1b = connectorWriteTargetKey(requestWithArgs("c1b", "calendar.create", JSONObject().put("calendar_id", "cal-1")))
            val cal2 = connectorWriteTargetKey(requestWithArgs("c2", "calendar.create", JSONObject().put("calendar_id", "cal-2")))
            val calNull =
                connectorWriteTargetKey(requestWithArgs("cn", "calendar.create", JSONObject().put("calendar_id", JSONObject.NULL)))
            assertEquals("calendar:id:cal-1", cal1a)
            assertEquals(cal1a, cal1b)
            assertEquals("calendar:id:cal-2", cal2)
            assertEquals("calendar:op:calendar.create", calNull)

            val remUpd1 = connectorWriteTargetKey(requestWithArgs("ru1", "reminders.update", JSONObject().put("id", "r1")))
            val remCmp1 = connectorWriteTargetKey(requestWithArgs("rc1", "reminders.complete", JSONObject().put("id", "r1")))
            val remUpd2 = connectorWriteTargetKey(requestWithArgs("ru2", "reminders.update", JSONObject().put("id", "r2")))
            assertEquals("reminders:item:r1", remUpd1)
            assertEquals(remUpd1, remCmp1)
            assertEquals("reminders:item:r2", remUpd2)
            assertEquals("alarms:item:a1", connectorWriteTargetKey(requestWithArgs("ac1", "alarms.cancel", JSONObject().put("id", "a1"))))
            assertEquals("alarms:op:alarms.cancel", connectorWriteTargetKey(request("ac2", "alarms.cancel")))
            assertEquals("health:op:health.log", connectorWriteTargetKey(requestWithArgs("hl1", "health.log", JSONObject())))

            // Cross-batch pollOnce(awaitBatch = false) + same-write-target serialization.
            val nowWall = 2_000L
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { nowWall }
            val coordinator = MobileExecutionCoordinator(store) { nowWall }
            store.upsert(grantFor(subject, "g-rem", MobileCapability.REMINDERS))
            store.upsert(grantFor(subject, "g-cal", MobileCapability.CALENDAR))

            val r1SlowStarted = CompletableDeferred<Unit>()
            val releaseR1Slow = CompletableDeferred<Unit>()
            val r1Active = AtomicInteger(0)
            val r1MaxActive = AtomicInteger(0)
            val cal1Active = AtomicInteger(0)
            val cal1MaxActive = AtomicInteger(0)
            val completedOrder = CopyOnWriteArrayList<String>()
            val claims = AtomicInteger(0)
            val slowUpdateR1 =
                requestWithArgs("upd-r1-slow", "reminders.update", JSONObject().put("id", "r1"), leaseChar = 'a', expiresAt = 600.0)
            val completeR1 =
                requestWithArgs("cmp-r1-same", "reminders.complete", JSONObject().put("id", "r1"), leaseChar = 'b', expiresAt = 600.0)
            val updateR2 =
                requestWithArgs("upd-r2-indep", "reminders.update", JSONObject().put("id", "r2"), leaseChar = 'c', expiresAt = 600.0)
            val cal1First =
                requestWithArgs("cal-1-a", "calendar.create", JSONObject().put("calendar_id", "cal-1"), leaseChar = 'd', expiresAt = 600.0)
            val cal1Second =
                requestWithArgs("cal-1-b", "calendar.create", JSONObject().put("calendar_id", "cal-1"), leaseChar = 'e', expiresAt = 600.0)

            val transport =
                object : ConnectorBackgroundTransport {
                    override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                    override suspend fun claimPending(): List<MobileClaimedRequest> =
                        when (claims.getAndIncrement()) {
                            0 -> listOf(slowUpdateR1)
                            1 -> listOf(slowUpdateR1, completeR1, updateR2)
                            2 -> listOf(cal1First, cal1Second)
                            else -> emptyList()
                        }

                    override suspend fun executeAndSubmit(
                        request: MobileClaimedRequest,
                        screenUnlocked: Boolean,
                    ): ConnectorBackgroundExecResult =
                        when (request.id) {
                            "upd-r1-slow" -> {
                                val count = r1Active.incrementAndGet()
                                r1MaxActive.accumulateAndGet(count, ::maxOf)
                                try {
                                    r1SlowStarted.complete(Unit)
                                    releaseR1Slow.await()
                                    completedOrder += request.id
                                    ConnectorBackgroundExecResult.Completed
                                } finally {
                                    r1Active.decrementAndGet()
                                }
                            }
                            "cmp-r1-same" -> {
                                val count = r1Active.incrementAndGet()
                                r1MaxActive.accumulateAndGet(count, ::maxOf)
                                try {
                                    completedOrder += request.id
                                    ConnectorBackgroundExecResult.Completed
                                } finally {
                                    r1Active.decrementAndGet()
                                }
                            }
                            "cal-1-a", "cal-1-b" -> {
                                val count = cal1Active.incrementAndGet()
                                cal1MaxActive.accumulateAndGet(count, ::maxOf)
                                try {
                                    delay(20L)
                                    completedOrder += request.id
                                    ConnectorBackgroundExecResult.Completed
                                } finally {
                                    cal1Active.decrementAndGet()
                                }
                            }
                            else -> {
                                completedOrder += request.id
                                ConnectorBackgroundExecResult.Completed
                            }
                        }
                }

            val binding = ConnectorBackgroundBinding(subject, "dev_phone_1", store, coordinator, transport, FakePhoneLock())
            val runtime =
                ConnectorBackgroundRuntime(
                    binding = binding,
                    scope = backgroundScope,
                    clockWallMs = { nowWall },
                    maxConcurrentRequests = 2,
                )

            // Batch 1 returns immediately while upd-r1-slow is still running.
            assertEquals(0, runtime.pollOnce(awaitBatch = false))
            r1SlowStarted.await()
            assertEquals(1, runtime.inFlightCount)

            // Batch 2 claims and completes independent upd-r2-indep while cmp-r1-same waits on r1 mutex.
            runtime.pollOnce(awaitBatch = false)
            advanceTimeBy(10L)
            runCurrent()
            assertTrue("Independent target upd-r2-indep must complete while r1 is blocked", "upd-r2-indep" in completedOrder)
            assertFalse("Same write target cmp-r1-same must serialize behind upd-r1-slow", "cmp-r1-same" in completedOrder)
            assertEquals(1, r1MaxActive.get())

            // Same calendar_id creates also serialize across each other without blocking unrelated targets.
            runtime.pollOnce(awaitBatch = true)
            assertEquals(1, cal1MaxActive.get())
            assertTrue("cal-1-a" in completedOrder)
            assertTrue("cal-1-b" in completedOrder)

            // Release upd-r1-slow so cmp-r1-same runs next, never overlapping.
            releaseR1Slow.complete(Unit)
            advanceTimeBy(100L)
            runCurrent()
            assertEquals(1, r1MaxActive.get())
            assertTrue("upd-r1-slow" in completedOrder)
            assertTrue("cmp-r1-same" in completedOrder)
            assertTrue(completedOrder.indexOf("upd-r1-slow") < completedOrder.indexOf("cmp-r1-same"))
            assertEquals(0, runtime.inFlightCount)
            runtime.close()
        }

    @Test
    fun concurrentDataSyncTimeoutBetweenLockExitAndClearAsyncIsNotWiped() {
        MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
        try {
            val baseWall = 1_700_000_000_000L
            var stored: String? = null
            val clearAsyncCalls = AtomicInteger(0)
            val trackingStorage =
                object : ConnectorFgsQuotaStorage {
                    override fun read(): String? = stored

                    override fun write(serialized: String): Boolean {
                        stored = serialized
                        return true
                    }

                    override fun writeAsync(serialized: String): Boolean {
                        stored = serialized
                        return true
                    }

                    override fun clear(): Boolean {
                        stored = null
                        return true
                    }

                    override fun clearAsync(): Boolean {
                        clearAsyncCalls.incrementAndGet()
                        stored = null
                        return true
                    }
                }
            val quotaStore = ConnectorFgsQuotaStore(trackingStorage)

            fun awaitBlocked(worker: Thread) {
                val deadlineNs = System.nanoTime() + 2_000_000_000L
                while (worker.state != Thread.State.BLOCKED && worker.isAlive && System.nanoTime() < deadlineNs) {
                    Thread.yield()
                }
                assertEquals("Expected worker blocked on storage monitor before shouldClear", Thread.State.BLOCKED, worker.state)
            }

            // Case 1: Deferred persisted clear after foreground return must not wipe a concurrent fresh timeout.
            MobileConnectorBackgroundRegistry.onUserEnteredForeground()
            lateinit var deferredWorker: Thread
            synchronized(trackingStorage) {
                deferredWorker =
                    Thread {
                        MobileConnectorBackgroundRegistry.isConnectorFgsUnavailable(
                            quotaStore = quotaStore,
                            nowWallMs = baseWall,
                            sdkIntProvider = { 35 },
                        )
                    }.apply {
                        isDaemon = true
                        start()
                    }
                awaitBlocked(deferredWorker)
                assertTrue(
                    MobileConnectorBackgroundRegistry.markFgsUnavailable(
                        reason = ConnectorFgsUnavailableReason.DATA_SYNC_TIMEOUT,
                        quotaStore = quotaStore,
                        sdkInt = 35,
                        nowWallMs = baseWall,
                        persistAsync = true,
                    ),
                )
            }
            deferredWorker.join(2_000L)
            assertFalse(deferredWorker.isAlive)
            assertEquals(0, clearAsyncCalls.get())
            assertNotNull(stored)
            assertTrue(quotaStore.isExhausted(baseWall))
            assertTrue(MobileConnectorBackgroundRegistry.isConnectorFgsUnavailable(quotaStore, baseWall, sdkIntProvider = { 35 }))

            // Case 2: Expiry auto-clear must not wipe a concurrent fresh timeout landing before shouldClear.
            val expiredCheckWall = baseWall + CONNECTOR_FGS_QUOTA_WINDOW_MS
            lateinit var expiryWorker: Thread
            synchronized(trackingStorage) {
                expiryWorker =
                    Thread {
                        MobileConnectorBackgroundRegistry.isConnectorFgsUnavailable(
                            quotaStore = quotaStore,
                            nowWallMs = expiredCheckWall,
                            sdkIntProvider = { 35 },
                        )
                    }.apply {
                        isDaemon = true
                        start()
                    }
                awaitBlocked(expiryWorker)
                assertTrue(
                    MobileConnectorBackgroundRegistry.markFgsUnavailable(
                        reason = ConnectorFgsUnavailableReason.DATA_SYNC_TIMEOUT,
                        quotaStore = quotaStore,
                        sdkInt = 35,
                        nowWallMs = expiredCheckWall,
                        persistAsync = true,
                    ),
                )
            }
            expiryWorker.join(2_000L)
            assertFalse(expiryWorker.isAlive)
            assertEquals(0, clearAsyncCalls.get())
            assertNotNull(stored)
            assertTrue(quotaStore.isExhausted(expiredCheckWall))
            assertTrue(MobileConnectorBackgroundRegistry.isConnectorFgsUnavailable(quotaStore, expiredCheckWall, sdkIntProvider = { 35 }))
        } finally {
            MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
        }
    }
}
