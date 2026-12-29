package app.hermes.android

import android.content.Context
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Android 14+ (API 34+) isolated loopback tests for autonomous long-running turns and fail-closed
 * resilience without touching real services or `RealWorldLongTasksDeviceTest.kt`.
 *
 * Production turn streaming in Hermes Android uses WebSocket JSON-RPC (`/api/ws` via
 * [NativeGatewaySocket] + [NativeTurnStream]), so these tests run a real loopback HTTPS
 * [MockWebServer] with `Sec-WebSocket-Protocol: hermes-gateway-v1`.
 *
 * Pass `-e long_task_seconds 310` to `am instrument` to run the full real-wall >300s test
 * (defaults to `2` seconds so normal CI stays fast):
 * `adb shell am instrument -w -e class app.hermes.android.AutonomousLongTask300sDeviceTest`
 * `-e long_task_seconds 310 <test-pkg>/androidx.test.runner.AndroidJUnitRunner`
 */
@RunWith(AndroidJUnit4::class)
class AutonomousLongTask300sDeviceTest {
    private val tag = "AutonomousLongTask300s"
    private val sessionId = "session-long-1"
    private val epoch = "epoch-long-1"
    private val admissionId = "adm-long-1"
    private val executionGeneration = 9L

    private fun configuredDurationSeconds(): Long =
        InstrumentationRegistry
            .getArguments()
            .getString("long_task_seconds")
            ?.trim()
            ?.toLongOrNull()
            ?.coerceIn(2L, 900L)
            ?: 2L

    private fun configuredProgressIntervalMs(totalSeconds: Long): Long =
        InstrumentationRegistry
            .getArguments()
            .getString("progress_interval_ms")
            ?.trim()
            ?.toLongOrNull()
            ?.coerceIn(100L, 40_000L)
            ?: if (totalSeconds > 10L) 25_000L else 250L

    private fun runningReceipt(): JSONObject =
        JSONObject()
            .put("status", "running")
            .put("admission_id", admissionId)
            .put("execution_generation", executionGeneration)
            .put("ref", JSONObject().put("session_id", sessionId))

    private fun terminalReceipt(
        finalText: String,
        outcome: String = "completed",
        assistantRowId: Long = 42L,
    ): JSONObject =
        JSONObject()
            .put("status", "terminal")
            .put("outcome", outcome)
            .put("admission_id", admissionId)
            .put("execution_generation", executionGeneration)
            .put("ref", JSONObject().put("session_id", sessionId))
            .put(
                "result",
                JSONObject()
                    .put("final_response", finalText)
                    .put("persisted_turn", JSONObject().put("final_assistant_row_id", assistantRowId)),
            )

    private fun eventEnvelope(
        seq: Long,
        type: String,
        payload: JSONObject,
    ): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("method", "event")
            .put(
                "params",
                JSONObject()
                    .put("type", type)
                    .put("session_id", sessionId)
                    .put("seq", seq)
                    .put("replay_epoch", epoch)
                    .put("admission_id", admissionId)
                    .put("execution_generation", executionGeneration)
                    .put("payload", payload),
            ).toString()

    private class GatewayLoopbackFixture(
        private val server: MockWebServer,
        private val client: OkHttpClient,
        val socketClient: WebSocket,
        val transport: NativeGatewaySocket,
        val connection: NativeGatewayConnection,
        val submitCount: AtomicInteger,
        val interruptCount: AtomicInteger,
        val receiptPollCount: AtomicInteger,
        val replayCount: AtomicInteger,
        val frames: CopyOnWriteArrayList<JSONObject>,
    ) : AutoCloseable {
        override fun close() {
            runCatching { connection.close() }
            runCatching { transport.close() }
            runCatching { socketClient.cancel() }
            runCatching { server.shutdown() }
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private suspend fun openLoopbackGateway(
        submitHandler: (WebSocket, JSONObject) -> Unit,
        interruptHandler: (WebSocket, JSONObject) -> Unit = { ws, req ->
            ws.send(
                ackJson(
                    req,
                    JSONObject()
                        .put("ref", JSONObject().put("session_id", sessionId))
                        .put("execution_generation", executionGeneration)
                        .put("interrupted", true),
                ),
            )
        },
        receiptHandler: (Boolean) -> JSONObject = { runningReceipt() },
        replayHandler: () -> JSONObject = { JSONObject().put("events", JSONArray()).put("replay_epoch", epoch) },
        rpcTimeoutMs: Long = 10_000L,
    ): GatewayLoopbackFixture {
        val submitCount = AtomicInteger(0)
        val interruptCount = AtomicInteger(0)
        val receiptPollCount = AtomicInteger(0)
        val replayCount = AtomicInteger(0)
        val frames = CopyOnWriteArrayList<JSONObject>()
        val readySeen = CompletableDeferred<Unit>()
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val client =
            OkHttpClient
                .Builder()
                .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                .protocols(listOf(Protocol.HTTP_1_1))
                .proxy(Proxy.NO_PROXY)
                .build()
        val server = MockWebServer()
        server.useHttps(serverKeys.sslSocketFactory(), false)
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse()
                        .addHeader("Sec-WebSocket-Protocol", "hermes-gateway-v1")
                        .withWebSocketUpgrade(
                            object : WebSocketListener() {
                                override fun onOpen(
                                    webSocket: WebSocket,
                                    response: Response,
                                ) {
                                    val ready =
                                        JSONObject()
                                            .put("jsonrpc", "2.0")
                                            .put("method", "event")
                                            .put(
                                                "params",
                                                JSONObject()
                                                    .put("type", "gateway.ready")
                                                    .put("payload", JSONObject().put("session_authority", true)),
                                            )
                                    webSocket.send(ready.toString())
                                }

                                override fun onMessage(
                                    webSocket: WebSocket,
                                    text: String,
                                ) {
                                    val req = JSONObject(text)
                                    val method = req.getString("method")
                                    if (method != "session.detach") frames.add(req)
                                    when (method) {
                                        "session.resume" -> {
                                            val result =
                                                JSONObject()
                                                    .put("session_id", sessionId)
                                                    .put("replay_epoch", epoch)
                                                    .put("last_sequence", 0L)
                                                    .put("subscription_id", "sub-$sessionId")
                                            webSocket.send(ackJson(req, result))
                                        }
                                        "session.detach" ->
                                            webSocket.send(ackJson(req, JSONObject().put("detached", true)))
                                        "config.set" -> webSocket.send(ackJson(req, JSONObject()))
                                        "prompt.submit" -> {
                                            submitCount.incrementAndGet()
                                            submitHandler(webSocket, req)
                                        }
                                        "session.interrupt" -> {
                                            interruptCount.incrementAndGet()
                                            interruptHandler(webSocket, req)
                                        }
                                        "prompt.receipt" -> {
                                            val includeResult =
                                                req.getJSONObject("params").optBoolean("include_result")
                                            if (includeResult) receiptPollCount.incrementAndGet()
                                            webSocket.send(ackJson(req, receiptHandler(includeResult)))
                                        }
                                        "session.events.since" -> {
                                            replayCount.incrementAndGet()
                                            webSocket.send(ackJson(req, replayHandler()))
                                        }
                                        else -> webSocket.send(ackJson(req, JSONObject()))
                                    }
                                }
                            },
                        )
            }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val transport = NativeGatewaySocket(rpcTimeoutMs, onUnused = NativeGatewaySocket::close, profile = "default")
        val listener =
            object : WebSocketListener() {
                override fun onOpen(
                    webSocket: WebSocket,
                    response: Response,
                ) {
                    transport.onOpen(webSocket, response)
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String,
                ) {
                    transport.onMessage(webSocket, text)
                    if (text.contains("gateway.ready")) readySeen.complete(Unit)
                }

                override fun onClosing(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    transport.onClosing(webSocket, code, reason)
                }

                override fun onClosed(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    transport.onClosed(webSocket, code, reason)
                }

                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: Response?,
                ) {
                    transport.onFailure(webSocket, t, response)
                    if (!readySeen.isCompleted) readySeen.completeExceptionally(t)
                }
            }
        val wsUrl = "wss://127.0.0.1:${server.port}/api/ws"
        val request =
            Request
                .Builder()
                .url(wsUrl)
                .header("Sec-WebSocket-Protocol", "hermes-gateway-v1")
                .build()
        val socketClient = client.newWebSocket(request, listener)
        withTimeout(5_000L) { readySeen.await() }
        val connection = transport.acquire(receivePrompts = true)
        return GatewayLoopbackFixture(
            server = server,
            client = client,
            socketClient = socketClient,
            transport = transport,
            connection = connection,
            submitCount = submitCount,
            interruptCount = interruptCount,
            receiptPollCount = receiptPollCount,
            replayCount = replayCount,
            frames = frames,
        )
    }

    private fun ackJson(
        req: JSONObject,
        result: JSONObject,
    ): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", req.get("id"))
            .put("result", result)
            .toString()

    private fun errorJson(
        req: JSONObject,
        code: Int,
        reason: String,
    ): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", req.get("id"))
            .put("error", JSONObject().put("code", code).put("data", JSONObject().put("reason", reason)))
            .toString()

    private fun newGrantFixture(app: Context): Triple<MobileGrantStore, MobileGrantSubject, MobileCapabilityGrant> {
        val store = MobileGrantStore.forContext(app)
        val subject =
            MobileGrantSubject(
                serverOrigin = "https://127.0.0.1/synth-${UUID.randomUUID()}",
                accountIdentity = "acct-long-${UUID.randomUUID()}",
                deviceId = "dev-long-${UUID.randomUUID()}",
                botProfile = "default",
            )
        val grant =
            requireNotNull(
                buildSanitizedEditorGrant(
                    grantId = "long-grant-${UUID.randomUUID()}",
                    subject = subject,
                    capability = MobileCapability.REMINDERS,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    selectedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(allReminders = true),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    allowBackground = true,
                    allowScreenLocked = true,
                    nowWallMs = System.currentTimeMillis(),
                ),
            )
        val saved = store.upsert(grant)
        return Triple(store, subject, saved)
    }

    private fun cleanupGrantFixture(
        app: Context,
        store: MobileGrantStore,
        subject: MobileGrantSubject,
        prefsName: String,
    ) {
        runCatching { store.revokeSubject(subject) }
        runCatching { SharedPreferencesMobileGrantStorage(app).remove(subject.storageKey()) }
        val grantKey = UUID.nameUUIDFromBytes(subject.storageKey().encodeToByteArray())
        app.deleteSharedPreferences(accountPreferenceName("mobile_grant_policy_v2", grantKey))
        app.deleteSharedPreferences(prefsName)
    }

    @Test
    fun autonomousForwardProgressTurnCompletesWithZeroInteractionsAndPersistedReceipt(): Unit =
        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val prefsName = "long-task-checkpoint-${UUID.randomUUID()}"
            val prefs = app.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            val (grantStore, subject, grant) = newGrantFixture(app)
            val totalSeconds = configuredDurationSeconds()
            val totalDurationMs = totalSeconds * 1_000L
            val intervalMs = configuredProgressIntervalMs(totalSeconds)
            val progressEmitted = AtomicInteger(0)
            // Transport/stream-level loopback test: there is no interactive UI surface to count taps.
            val streamScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val terminalText = "长任务在 ${totalSeconds}s 持续进展后自主完成"
            val terminalPayload = terminalReceipt(terminalText, outcome = "completed", assistantRowId = 42L)
            val isTerminal = AtomicLong(0L)
            val fixture =
                openLoopbackGateway(
                    submitHandler = { ws, req ->
                        ws.send(ackJson(req, runningReceipt()))
                        streamScope.launch {
                            val startMonoMs = System.nanoTime() / 1_000_000L
                            var seq = 1L
                            val accumulated = StringBuilder()
                            while (true) {
                                val elapsed = System.nanoTime() / 1_000_000L - startMonoMs
                                if (elapsed >= totalDurationMs) break
                                val step = progressEmitted.incrementAndGet()
                                val chunk = "进度$step "
                                accumulated.append(chunk)
                                ws.send(
                                    eventEnvelope(
                                        seq = seq++,
                                        type = "message.delta",
                                        payload = JSONObject().put("text", chunk),
                                    ),
                                )
                                val remaining = totalDurationMs - (System.nanoTime() / 1_000_000L - startMonoMs)
                                if (remaining <= 0L) break
                                delay(minOf(intervalMs, remaining))
                            }
                            isTerminal.set(1L)
                            val fullText = accumulated.toString() + terminalText
                            ws.send(
                                eventEnvelope(
                                    seq = seq,
                                    type = "message.complete",
                                    payload =
                                        JSONObject()
                                            .put("status", "completed")
                                            .put("text", fullText)
                                            .put("persisted_turn", JSONObject().put("final_assistant_row_id", 42L)),
                                ),
                            )
                        }
                    },
                    receiptHandler = {
                        if (isTerminal.get() == 1L) terminalPayload else runningReceipt()
                    },
                )
            try {
                val attached = attachNative(fixture.connection, sessionId, "sub-auto-long")
                val turn = LiveTurn()
                val initial = NativeCheckpoint(epoch = epoch, firstSequence = 0L)
                val stream = NativeTurnStream(initial).also { turn.native = it }
                val startedMonoMs = System.nanoTime() / 1_000_000L
                val completion =
                    withTimeout(totalDurationMs + 30_000L) {
                        stream.read(
                            connection = fixture.connection,
                            attached = attached,
                            turn = turn,
                            text = "执行长时自主任务",
                            submissionId = "sub-auto-long",
                            recovery = false,
                            checkpoint = initial,
                            allowSubmit = { grantStore.isGrantStillActive(subject, grant.grantId) },
                            save = { cp ->
                                prefs.edit().putString("checkpoint", cp.encode().toString()).commit()
                            },
                        )
                    }
                val elapsedMs = System.nanoTime() / 1_000_000L - startedMonoMs
                assertEquals("completed", completion.status)
                assertEquals(42L, completion.assistantRowId)
                assertEquals(1, fixture.submitCount.get())
                assertTrue("Expected >= 2 forward-progress events", progressEmitted.get() >= 2)
                assertTrue("Expected elapsed >= ${totalDurationMs}ms, got ${elapsedMs}ms", elapsedMs >= totalDurationMs)
                assertTrue(turn.streamedText.contains(terminalText))

                val persistedRaw = requireNotNull(prefs.getString("checkpoint", null))
                val restored = NativeCheckpoint.decode(JSONObject(persistedRaw))
                assertEquals(epoch, restored.epoch)
                assertEquals(admissionId, restored.admissionId)
                assertTrue(restored.maybeAccepted)

                // Re-query prompt.receipt directly to confirm persisted terminal receipt without resubmitting.
                val receipt =
                    fixture.connection.call(
                        "prompt.receipt",
                        JSONObject()
                            .put("session_id", sessionId)
                            .put("admission_id", admissionId)
                            .put("include_result", true),
                    )
                assertEquals("terminal", receipt.getString("status"))
                assertEquals("completed", receipt.getString("outcome"))
                val replayCompletion = NativeTurnStream(restored).completeFromReceipt(LiveTurn(), sessionId, receipt, epoch)
                assertEquals("completed", replayCompletion.status)
                assertEquals(42L, replayCompletion.assistantRowId)
                assertEquals(1, fixture.submitCount.get())
                Log.i(
                    tag,
                    "durationSec=$totalSeconds elapsedMs=$elapsedMs progressEvents=${progressEmitted.get()} " +
                        "submitCount=${fixture.submitCount.get()} receiptStatus=${receipt.getString("status")}",
                )
            } finally {
                streamScope.cancel()
                fixture.close()
                cleanupGrantFixture(app, grantStore, subject, prefsName)
            }
        }

    @Test
    fun stallTriggersReadOnlyReceiptCheckWithoutAutoResend(): Unit =
        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val prefsName = "long-task-stall-${UUID.randomUUID()}"
            val prefs = app.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            val (grantStore, subject, grant) = newGrantFixture(app)
            val isTerminal = AtomicLong(0L)
            val receiptArrived = CompletableDeferred<Unit>()
            val fixture =
                openLoopbackGateway(
                    submitHandler = { ws, req -> ws.send(ackJson(req, runningReceipt())) },
                    receiptHandler = {
                        if (isTerminal.get() == 1L) terminalReceipt("静默后经只读核对完成") else runningReceipt()
                    },
                )
            var job: Job? = null
            try {
                val attached = attachNative(fixture.connection, sessionId, "sub-stall")
                val turn = LiveTurn()
                val initial = NativeCheckpoint(epoch = epoch, firstSequence = 0L)
                val stream = NativeTurnStream(initial).also { turn.native = it }
                job =
                    launch {
                        stream.read(
                            connection = fixture.connection,
                            attached = attached,
                            turn = turn,
                            text = "可能静默的任务",
                            submissionId = "sub-stall",
                            recovery = false,
                            checkpoint = initial,
                            allowSubmit = { grantStore.isGrantStillActive(subject, grant.grantId) },
                            onReceipt = { receiptArrived.complete(Unit) },
                            save = { cp ->
                                prefs.edit().putString("checkpoint", cp.encode().toString()).commit()
                            },
                        )
                    }
                withTimeout(5_000L) { receiptArrived.await() }
                // Wait briefly for NativeTurnStream to enter select loop.
                delay(150L)
                val baseAt = maxOf(turn.lastEventAt, turn.startedAt)
                stream.checkAfterSilence(turn, baseAt + SILENT_RUNNING_LIVENESS_INITIAL_MS - 1L)
                delay(150L)
                assertEquals(0, fixture.receiptPollCount.get())

                stream.checkAfterSilence(turn, baseAt + SILENT_RUNNING_LIVENESS_INITIAL_MS)
                withTimeout(5_000L) {
                    while (fixture.receiptPollCount.get() < 1) delay(25L)
                }
                delay(150L)
                // checkAfterSilence emits silent=false (only onTimeout emits silent=true to show the hint).
                assertNull(stream.receiptHint)
                assertEquals(1, fixture.submitCount.get())

                isTerminal.set(1L)
                stream.checkStopReceipt()
                withTimeout(5_000L) { requireNotNull(job).join() }
                assertEquals(1, fixture.submitCount.get())
                assertTrue(turn.streamedText.contains("静默后经只读核对完成"))
                val restored = NativeCheckpoint.decode(JSONObject(requireNotNull(prefs.getString("checkpoint", null))))
                assertEquals(admissionId, restored.admissionId)
                assertTrue(restored.maybeAccepted)
            } finally {
                job?.cancel()
                fixture.close()
                cleanupGrantFixture(app, grantStore, subject, prefsName)
            }
        }

    @Test
    fun explicitStopSendsInterruptCancelsCleanlyAndRetainsPartialTextAndCheckpoint(): Unit =
        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val prefsName = "long-task-stop-${UUID.randomUUID()}"
            val prefs = app.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            val (grantStore, subject, grant) = newGrantFixture(app)
            val streamScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val completionRef = AtomicReference<NativeCompletion?>(null)
            val fixture =
                openLoopbackGateway(
                    submitHandler = { ws, req ->
                        ws.send(ackJson(req, runningReceipt()))
                        streamScope.launch {
                            ws.send(
                                eventEnvelope(
                                    seq = 1L,
                                    type = "message.delta",
                                    payload = JSONObject().put("text", "阶段1已输出"),
                                ),
                            )
                        }
                    },
                    interruptHandler = { ws, req ->
                        val params = req.getJSONObject("params")
                        assertEquals(sessionId, params.getString("session_id"))
                        assertEquals(executionGeneration, params.getLong("execution_generation"))
                        ws.send(
                            ackJson(
                                req,
                                JSONObject()
                                    .put("ref", JSONObject().put("session_id", sessionId))
                                    .put("execution_generation", executionGeneration)
                                    .put("interrupted", true),
                            ),
                        )
                        ws.send(
                            eventEnvelope(
                                seq = 2L,
                                type = "message.complete",
                                payload =
                                    JSONObject()
                                        .put("outcome", "cancelled")
                                        .put("text", "阶段1已输出"),
                            ),
                        )
                    },
                )
            var job: Job? = null
            try {
                val attached = attachNative(fixture.connection, sessionId, "sub-stop")
                val turn = LiveTurn()
                val initial = NativeCheckpoint(epoch = epoch, firstSequence = 0L)
                val stream = NativeTurnStream(initial).also { turn.native = it }
                job =
                    launch {
                        completionRef.set(
                            stream.read(
                                connection = fixture.connection,
                                attached = attached,
                                turn = turn,
                                text = "可停止任务",
                                submissionId = "sub-stop",
                                recovery = false,
                                checkpoint = initial,
                                allowSubmit = { grantStore.isGrantStillActive(subject, grant.grantId) },
                                save = { cp ->
                                    prefs.edit().putString("checkpoint", cp.encode().toString()).commit()
                                },
                            ),
                        )
                    }
                withTimeout(5_000L) {
                    while (!turn.streamedText.contains("阶段1已输出") || stream.generation != executionGeneration) {
                        delay(10L)
                    }
                }
                fixture.connection.interruptTurn(sessionId, stream.generation)
                withTimeout(5_000L) { requireNotNull(job).join() }
                val completion = requireNotNull(completionRef.get())
                assertEquals("cancelled", completion.status)
                assertEquals(1, fixture.interruptCount.get())
                assertEquals("阶段1已输出", turn.streamedText)
                assertEquals(1, fixture.submitCount.get())
                val restored = NativeCheckpoint.decode(JSONObject(requireNotNull(prefs.getString("checkpoint", null))))
                assertEquals(admissionId, restored.admissionId)
                assertTrue(restored.maybeAccepted)
            } finally {
                job?.cancel()
                streamScope.cancel()
                fixture.close()
                cleanupGrantFixture(app, grantStore, subject, prefsName)
            }
        }

    @Test
    fun revocationBlocksPreSubmitAndHostCancelRetainsStateWithoutAutoResend(): Unit =
        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val prefsName = "long-task-revoke-${UUID.randomUUID()}"
            val prefs = app.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            val (grantStore, subject, grant) = newGrantFixture(app)
            val partialReady = CompletableDeferred<Unit>()
            val streamScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val fixture =
                openLoopbackGateway(
                    submitHandler = { ws, req ->
                        ws.send(ackJson(req, runningReceipt()))
                        streamScope.launch {
                            ws.send(
                                eventEnvelope(
                                    seq = 1L,
                                    type = "message.delta",
                                    payload = JSONObject().put("text", "revoked-partial"),
                                ),
                            )
                            partialReady.complete(Unit)
                        }
                    },
                )
            var job: Job? = null
            try {
                val attached = attachNative(fixture.connection, sessionId, "sub-revoke")
                val turn = LiveTurn()
                val initial = NativeCheckpoint(epoch = epoch, firstSequence = 0L)
                val stream = NativeTurnStream(initial).also { turn.native = it }
                job =
                    launch {
                        stream.read(
                            connection = fixture.connection,
                            attached = attached,
                            turn = turn,
                            text = "授权撤回测试",
                            submissionId = "sub-revoke",
                            recovery = false,
                            checkpoint = initial,
                            allowSubmit = { grantStore.isGrantStillActive(subject, grant.grantId) },
                            save = { cp ->
                                prefs.edit().putString("checkpoint", cp.encode().toString()).commit()
                            },
                        )
                    }
                withTimeout(5_000L) { partialReady.await() }
                withTimeout(5_000L) {
                    while (!turn.streamedText.contains("revoked-partial")) delay(10L)
                }
                // NativeTurnStream.read does not auto-poll MobileGrantStore mid-turn: the host cancels
                // the active stream on revocation, and allowSubmit() blocks any subsequent submission.
                grantStore.revokeGrant(subject, grant.grantId)
                assertFalse(grantStore.isGrantStillActive(subject, grant.grantId))
                job.cancel()
                job.join()
                assertEquals(1, fixture.submitCount.get())
                assertTrue(turn.streamedText.contains("revoked-partial"))
                val retained = NativeCheckpoint.decode(JSONObject(requireNotNull(prefs.getString("checkpoint", null))))
                assertEquals(admissionId, retained.admissionId)
                assertTrue(retained.maybeAccepted)

                // A fresh submit after revocation must fail closed before sending prompt.submit.
                val preRevokedError =
                    runCatching {
                        NativeTurnStream(NativeCheckpoint(epoch = epoch, firstSequence = 0L)).read(
                            connection = fixture.connection,
                            attached = attached,
                            turn = LiveTurn(),
                            text = "撤权后不应发送",
                            submissionId = "sub-after-revoke",
                            recovery = false,
                            checkpoint = NativeCheckpoint(epoch = epoch, firstSequence = 0L),
                            allowSubmit = { grantStore.isGrantStillActive(subject, grant.grantId) },
                            save = { true },
                        )
                    }.exceptionOrNull()
                assertTrue(preRevokedError is ApiException)
                assertEquals(403, (preRevokedError as ApiException).httpCode)
                assertFalse(preRevokedError.maybeAccepted)
                assertEquals(1, fixture.submitCount.get())
            } finally {
                job?.cancel()
                streamScope.cancel()
                fixture.close()
                cleanupGrantFixture(app, grantStore, subject, prefsName)
            }
        }

    @Test
    fun disconnectRetainsCheckpointAndReconnectsReadOnlyWithoutAutoResend(): Unit =
        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val prefsName = "long-task-disconnect-${UUID.randomUUID()}"
            val prefs = app.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            val (grantStore, subject, grant) = newGrantFixture(app)
            val streamScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val beforeDropObserved = CompletableDeferred<Unit>()
            var firstFixture: GatewayLoopbackFixture? = null
            var secondFixture: GatewayLoopbackFixture? = null
            var observer: Job? = null
            try {
                firstFixture =
                    openLoopbackGateway(
                        submitHandler = { ws, req ->
                            ws.send(ackJson(req, runningReceipt()))
                            streamScope.launch {
                                ws.send(
                                    eventEnvelope(
                                        seq = 1L,
                                        type = "message.delta",
                                        payload = JSONObject().put("text", "before-drop"),
                                    ),
                                )
                                withTimeout(5_000L) { beforeDropObserved.await() }
                                firstFixture?.socketClient?.cancel()
                            }
                        },
                    )
                secondFixture =
                    openLoopbackGateway(
                        submitHandler = { _, _ -> error("Reconnect must never resend prompt.submit") },
                        receiptHandler = { terminalReceipt("恢复后读取终态") },
                        replayHandler = { JSONObject().put("events", JSONArray()).put("replay_epoch", epoch) },
                    )
                val first = requireNotNull(firstFixture)
                val second = requireNotNull(secondFixture)
                val attached1 = attachNative(first.connection, sessionId, "sub-drop")
                val turn1 = LiveTurn()
                val initial = NativeCheckpoint(epoch = epoch, firstSequence = 0L)
                observer =
                    launch {
                        withTimeout(5_000L) {
                            while (!turn1.streamedText.contains("before-drop")) delay(10L)
                        }
                        beforeDropObserved.complete(Unit)
                    }
                val dropError =
                    withTimeout(5_000L) {
                        runCatching {
                            NativeTurnStream(initial).read(
                                connection = first.connection,
                                attached = attached1,
                                turn = turn1,
                                text = "断连测试",
                                submissionId = "sub-drop",
                                recovery = false,
                                checkpoint = initial,
                                allowSubmit = { grantStore.isGrantStillActive(subject, grant.grantId) },
                                save = { cp ->
                                    prefs.edit().putString("checkpoint", cp.encode().toString()).commit()
                                },
                            )
                        }.exceptionOrNull()
                    }
                observer.cancel()
                assertNotNull(dropError)
                assertTrue(dropError is Exception && retryableNativeFailure(dropError))
                assertEquals(1, first.submitCount.get())
                assertTrue(turn1.streamedText.contains("before-drop"))

                val saved = NativeCheckpoint.decode(JSONObject(requireNotNull(prefs.getString("checkpoint", null))))
                assertEquals(admissionId, saved.admissionId)
                assertTrue(saved.maybeAccepted)

                val attached2 = attachNative(second.connection, sessionId, "sub-drop")
                val recovered =
                    withTimeout(5_000L) {
                        NativeTurnStream(saved).read(
                            connection = second.connection,
                            attached = attached2,
                            turn = LiveTurn(),
                            text = "",
                            submissionId = "sub-drop",
                            recovery = true,
                            checkpoint = saved,
                            save = { cp ->
                                prefs.edit().putString("checkpoint", cp.encode().toString()).commit()
                            },
                        )
                    }
                assertEquals("completed", recovered.status)
                assertEquals(0, second.submitCount.get())
                assertTrue(second.receiptPollCount.get() >= 1)
                assertNull(recovered.providerInterruption)
            } finally {
                observer?.cancel()
                streamScope.cancel()
                firstFixture?.close()
                secondFixture?.close()
                cleanupGrantFixture(app, grantStore, subject, prefsName)
            }
        }

    @Test
    fun unknownWriteErrorKeepsUncertainCheckpointAndBlocksAutomaticResend(): Unit =
        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val prefsName = "long-task-unknown-${UUID.randomUUID()}"
            val prefs = app.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            val (grantStore, subject, grant) = newGrantFixture(app)
            val fixture =
                openLoopbackGateway(
                    submitHandler = { ws, req ->
                        ws.send(errorJson(req, 5001, "storage_unavailable"))
                    },
                )
            try {
                val attached = attachNative(fixture.connection, sessionId, "sub-unknown")
                val initial = NativeCheckpoint(epoch = epoch, firstSequence = 0L)
                val firstError =
                    withTimeout(5_000L) {
                        runCatching {
                            NativeTurnStream(initial).read(
                                connection = fixture.connection,
                                attached = attached,
                                turn = LiveTurn(),
                                text = "结果不明写入",
                                submissionId = "sub-unknown",
                                recovery = false,
                                checkpoint = initial,
                                allowSubmit = { grantStore.isGrantStillActive(subject, grant.grantId) },
                                save = { cp ->
                                    prefs.edit().putString("checkpoint", cp.encode().toString()).commit()
                                },
                            )
                        }.exceptionOrNull()
                    }
                assertTrue(firstError is NativeGatewayRpcException)
                assertFalse((firstError as NativeGatewayRpcException).isDefinitePreAdmissionRejection())
                assertEquals(1, fixture.submitCount.get())

                val saved = NativeCheckpoint.decode(JSONObject(requireNotNull(prefs.getString("checkpoint", null))))
                assertTrue(saved.maybeAccepted)
                assertEquals("", saved.admissionId)

                val retryError =
                    runCatching {
                        NativeTurnStream(saved).read(
                            connection = fixture.connection,
                            attached = attached,
                            turn = LiveTurn(),
                            text = "结果不明写入",
                            submissionId = "sub-unknown",
                            recovery = true,
                            checkpoint = saved,
                            retry = null,
                            save = { cp ->
                                prefs.edit().putString("checkpoint", cp.encode().toString()).commit()
                            },
                        )
                    }.exceptionOrNull()
                assertTrue(retryError is NativeSubmissionUnconfirmed)
                assertEquals(1, fixture.submitCount.get())
            } finally {
                fixture.close()
                cleanupGrantFixture(app, grantStore, subject, prefsName)
            }
        }
}
