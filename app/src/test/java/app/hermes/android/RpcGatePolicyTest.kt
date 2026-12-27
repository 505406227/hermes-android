package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class RpcGatePolicyTest {
    private val wifi = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true)

    private class ScriptedSocket(
        val profile: String = "alpha",
        val services: ServiceAvailability,
        val onDevice: Boolean = false,
        val timeoutMs: Long = 5_000L,
        val onBtw: (BtwCompleteSignal) -> Unit = {},
        val onBackground: (BackgroundCompleteSignal) -> Unit = {},
    ) : WebSocket {
        val frames = mutableListOf<JSONObject>()
        val methods get() = frames.map { it.getString("method") }
        var errorFor: (String, JSONObject) -> JSONObject? = { _, _ -> null }
        var stallMethod: String? = null
        var onFrame: ((JSONObject) -> Unit)? = null
        private val handshakeRequest = Request.Builder().url("https://hermes.invalid/api/ws").build()

        val socket =
            NativeGatewaySocket(
                rpcTimeoutMillis = timeoutMs,
                onUnused = { if (!it.hasConsumers()) it.close() },
                profile = profile,
                accountIdentity = "acct-1",
                onBtwEvent = { _, signal -> onBtw(signal) },
                onBackgroundEvent = { _, signal -> onBackground(signal) },
                onDevice = onDevice,
                services = services,
            )

        override fun request(): Request = handshakeRequest

        override fun queueSize(): Long = 0L

        override fun send(bytes: ByteString): Boolean = false

        override fun close(
            code: Int,
            reason: String?,
        ): Boolean = true

        override fun cancel() = Unit

        fun openReady() {
            socket.connecting()
            socket.onOpen(
                this,
                Response
                    .Builder()
                    .request(handshakeRequest)
                    .protocol(Protocol.HTTP_1_1)
                    .code(101)
                    .message("Switching Protocols")
                    .header(WS_PROTOCOL_HEADER, GATEWAY_PROTOCOL)
                    .build(),
            )
            socket.onMessage(
                this,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("method", "event")
                    .put(
                        "params",
                        JSONObject()
                            .put("type", "gateway.ready")
                            .put("payload", JSONObject().put("session_authority", true)),
                    ).toString(),
            )
        }

        suspend fun openAttached(
            sessionId: String = "s1",
            receivePrompts: Boolean = true,
            control: Boolean = true,
            branch: Boolean = true,
        ): NativeGatewayConnection {
            openReady()
            return socket
                .acquire(
                    receivePrompts = receivePrompts,
                    allowBranch = branch,
                    allowSessionControl = control,
                ).also {
                    it.call("session.resume", JSONObject().put("session_id", sessionId))
                }
        }

        fun sendEvent(
            type: String,
            sessionId: String,
            payload: JSONObject,
            seq: Long = 1L,
        ) {
            socket.onMessage(
                this,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("method", "event")
                    .put(
                        "params",
                        JSONObject()
                            .put("type", type)
                            .put("session_id", sessionId)
                            .put("profile", profile)
                            .put("replay_epoch", "ep-1")
                            .put("seq", seq)
                            .put("payload", payload),
                    ).toString(),
            )
        }

        override fun send(text: String): Boolean {
            val frame = JSONObject(text)
            frames += frame
            onFrame?.invoke(frame)
            val method = frame.getString("method")
            val params = frame.getJSONObject("params")
            if (method == stallMethod) return true
            errorFor(method, params)?.let { err ->
                socket.onMessage(
                    this,
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", frame.get("id"))
                        .put("error", err)
                        .toString(),
                )
                return true
            }
            val result =
                when (method) {
                    "session.resume" ->
                        JSONObject()
                            .put("session_id", params.getString("session_id"))
                            .put("replay_epoch", "ep-1")
                            .put("last_sequence", 0L)
                            .put("subscription_id", "sub-1")
                            .put("running", true)
                            .put("execution_generation", 4L)
                            .put(
                                "pending",
                                JSONArray().put(
                                    JSONObject()
                                        .put("ref", JSONObject().put("session_id", params.getString("session_id")))
                                        .put("admission_id", "adm-1")
                                        .put("execution_generation", 4L)
                                        .put("status", "started"),
                                ),
                            )
                    "session.detach" -> JSONObject().put("detached", true)
                    "session.events.since" ->
                        JSONObject()
                            .put("replay_epoch", "ep-1")
                            .put("events", JSONArray())
                    "prompt.history.list" -> JSONObject().put("entries", JSONArray().put("ok"))
                    "prompt.history.add" -> JSONObject().put("remembered", true)
                    else -> JSONObject().put("ok", true)
                }
            socket.onMessage(
                this,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", frame.get("id"))
                    .put("result", result)
                    .toString(),
            )
            return true
        }
    }

    @Test
    fun successfulReplyResumesTheCallerWithoutHoldingTheSocketLock() = checkReplyLock(reject = false)

    @Test
    fun rejectedReplyResumesTheCallerWithoutHoldingTheSocketLock() = checkReplyLock(reject = true)

    private fun checkReplyLock(reject: Boolean) =
        runBlocking {
            val services = ServiceAvailability(routes = MutableStateFlow(wifi))
            val wire = ScriptedSocket(services = services)
            val other = Executors.newSingleThreadExecutor()
            wire.openReady()
            val reader = wire.socket.acquire(receivePrompts = false)
            try {
                wire.stallMethod = "session.info"
                // Deliver the reply only after the caller has suspended. An immediate fake reply
                // would run inside send() and leave no waiter to resume.
                val waiter =
                    async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                        try {
                            val result = reader.call("session.info", JSONObject().put("session_id", "s1"))
                            assertFalse(reject)
                            assertEquals("s1", result.getString("session_id"))
                        } catch (error: NativeGatewayRpcException) {
                            assertTrue(reject)
                            assertEquals(-32601, error.code)
                        }
                        // A second consumer must be able to take and release the same socket
                        // before this continuation returns. Bound the former deadlock.
                        val probe = other.submit { wire.socket.acquire(receivePrompts = false).close() }
                        probe.get(2, TimeUnit.SECONDS)
                        Unit
                    }
                assertFalse(waiter.isCompleted)
                val request = wire.frames.single()
                assertEquals("session.info", request.getString("method"))
                val reply = JSONObject().put("jsonrpc", "2.0").put("id", request.get("id"))
                if (reject) {
                    reply.put("error", JSONObject().put("code", -32601).put("message", "unsupported"))
                } else {
                    reply.put("result", JSONObject().put("session_id", "s1"))
                }
                wire.socket.onMessage(wire, reply.toString())
                waiter.await()
                assertEquals(listOf("session.info"), wire.methods)
            } finally {
                reader.close()
                other.shutdownNow()
                services.retire()
            }
        }

    @Test
    fun exemptRecoveryReceiptsSafeStopsApprovalsAndDeliveredResultsAreNeverBlockedByOfflineOrBackoff() =
        runBlocking {
            val routes = MutableStateFlow(wifi)
            val services = ServiceAvailability(routes = routes)
            val btwReceived = mutableListOf<BtwCompleteSignal>()
            val bgReceived = mutableListOf<BackgroundCompleteSignal>()
            val wire = ScriptedSocket(services = services, onBtw = btwReceived::add, onBackground = bgReceived::add)
            val chat = wire.openAttached("s1")
            val parity = wire.socket.acquire(receivePrompts = false, workspace = NativeWorkspaceAccess.ParityTools("alpha"))
            val groups = wire.socket.acquire(receivePrompts = false, workspace = NativeWorkspaceAccess.Groups)
            try {
                // Force phone offline AND poison unrelated targets with rate-limits.
                services.begin(services.rpc("prompt.submit", "alpha", "s1")).failure(ServiceIssue.RATE_LIMITED, 120_000L)
                routes.value = wifi.transition(NetworkEnvironment(RouteKind.NONE), true)

                val before = wire.frames.size
                chat.call("session.resume", JSONObject().put("session_id", "s1"))
                chat.call("session.events.since", JSONObject().put("session_id", "s1").put("last_sequence", 0).put("replay_epoch", "ep-1"))
                chat.call("prompt.receipt", JSONObject().put("session_id", "s1").put("admission_id", "adm-1").put("include_result", true))
                chat.call(
                    "prompt.recheck_detached_hold",
                    JSONObject().put("session_id", "s1").put("admission_id", "adm-1").put("execution_generation", 4),
                )
                chat.call(
                    "prompt.resolve_unknown",
                    JSONObject().put("session_id", "s1").put("admission_id", "adm-1").put("execution_generation", 4),
                )
                chat.call("session.interrupt", JSONObject().put("session_id", "s1").put("execution_generation", 4))
                chat.call("prompt.cancel", JSONObject().put("session_id", "s1").put("admission_id", "adm-1"))
                chat.call("subagent.interrupt", JSONObject().put("session_id", "s1").put("subagent_id", "sub-1"))
                chat.call(
                    "approval.respond",
                    JSONObject()
                        .put("session_id", "s1")
                        .put("prompt_id", "apr-1")
                        .put("execution_generation", 4)
                        .put("choice", "deny"),
                )
                chat.call(
                    "clarify.respond",
                    JSONObject()
                        .put("session_id", "s1")
                        .put("prompt_id", "cl-1")
                        .put("execution_generation", 4)
                        .put("answer", ""),
                )
                chat.call("handoff.fail", JSONObject().put("session_id", "s1").put("error", "stopped"))
                chat.call("session.control", JSONObject().put("session_id", "s1").put("action", "goal.pause"))
                parity.call("process.kill", JSONObject().put("session_id", "s1").put("process_id", "p-1"))
                groups.call("groups.stop", JSONObject().put("room_id", "r1").put("cancel_id", "c1"))
                groups.call(
                    "groups.approve",
                    JSONObject()
                        .put("room_id", "r1")
                        .put("member_id", "m1")
                        .put("task_id", "t1")
                        .put("execution_generation", 1)
                        .put("choice", "deny")
                        .put("request_id", "req-1"),
                )
                assertEquals(before + 15, wire.frames.size)

                // Previously accepted in-flight results still deliver over the open socket while offline.
                wire.sendEvent("btw.complete", "s1", JSONObject().put("task_id", "btw_112233").put("text", "answer"), seq = 2L)
                wire.sendEvent("background.complete", "s1", JSONObject().put("task_id", "bg_112233").put("text", "done"), seq = 3L)
                wire.sendEvent(
                    "message.complete",
                    "s1",
                    JSONObject().put("status", "completed").put("text", "previous result"),
                    seq = 4L,
                )
                assertEquals(1, btwReceived.size)
                assertEquals(1, bgReceived.size)
                val deliveredTypes =
                    buildList {
                        while (true) {
                            val next = chat.events.tryReceive().getOrNull() ?: break
                            add(next.optString("type"))
                        }
                    }
                assertTrue("message.complete" in deliveredTypes)
            } finally {
                groups.close()
                parity.close()
                chat.close()
                services.retire()
            }
        }

    @Test
    fun guardedReadsAndWritesFailBeforeSendAndBeforeWriteCheckpointsOnOfflineOrRestrictedZombieSocket() =
        runBlocking {
            val routes = MutableStateFlow(wifi)
            val services = ServiceAvailability(routes = routes)
            val wire = ScriptedSocket(services = services)
            val chat = wire.openAttached("s1")
            val parity = wire.socket.acquire(receivePrompts = false, workspace = NativeWorkspaceAccess.ParityTools("alpha"))
            try {
                for (nextRoute in listOf(NetworkEnvironment(RouteKind.NONE), wifi.copy(blocked = true))) {
                    val expectedIssue = if (nextRoute.kind == RouteKind.NONE) ServiceIssue.OFFLINE else ServiceIssue.APP_RESTRICTED
                    routes.value = routes.value.transition(nextRoute, true)
                    val initialFrames = wire.frames.size
                    var beforeSendCalls = 0

                    val readCases =
                        listOf(
                            "session.context_breakdown" to JSONObject().put("session_id", "s1"),
                            "session.stats" to JSONObject().put("session_id", "s1"),
                            "session.worktrees" to JSONObject().put("session_id", "s1"),
                            "session.foreign.list" to JSONObject().put("offset", 0).put("limit", 20),
                            "session.foreign.preview" to JSONObject().put("id", "ext-1"),
                            "config.get" to JSONObject().put("session_id", "s1").put("key", "reasoning"),
                        )
                    for ((method, params) in readCases) {
                        val err = runCatching { chat.call(method, params) { beforeSendCalls++ } }.exceptionOrNull()
                        assertTrue("Expected ServiceReadDeferred for $method, got $err", err is ServiceReadDeferred)
                        assertEquals(expectedIssue, (err as ServiceReadDeferred).issue)
                        assertFalse(err.maybeAccepted)
                    }
                    val historyReadErr =
                        runCatching {
                            parity.call(
                                "prompt.history.list",
                                JSONObject(),
                            ) { beforeSendCalls++ }
                        }.exceptionOrNull()
                    assertTrue(historyReadErr is ServiceReadDeferred)
                    assertEquals(expectedIssue, (historyReadErr as ServiceReadDeferred).issue)

                    val writeCases =
                        listOf(
                            "prompt.submit" to JSONObject().put("session_id", "s1").put("submission_id", "sub-1").put("text", "hi"),
                            "config.set" to JSONObject().put("session_id", "s1").put("key", "service_tier").put("value", "fast"),
                            "session.mutate" to
                                JSONObject()
                                    .put("session_id", "s1")
                                    .put("request_id", "req-1")
                                    .put("expected_revision", 1)
                                    .put("expected_generation", 4)
                                    .put("operation", "compress")
                                    .put("payload", JSONObject()),
                            "prompt.btw" to JSONObject().put("session_id", "s1").put("text", "quick"),
                            "prompt.background" to JSONObject().put("session_id", "s1").put("text", "bg"),
                            "command.dispatch" to JSONObject().put("session_id", "s1").put("name", "goal").put("arg", "check"),
                            "session.redirect" to JSONObject().put("session_id", "s1").put("execution_generation", 4).put("text", "pivot"),
                            "session.foreign.import" to JSONObject().put("id", "ext-1"),
                        )
                    for ((method, params) in writeCases) {
                        val err = runCatching { chat.call(method, params) { beforeSendCalls++ } }.exceptionOrNull()
                        assertTrue("Expected RpcActionDeferred for $method, got $err", err is RpcActionDeferred)
                        val deferred = err as RpcActionDeferred
                        assertEquals(expectedIssue, deferred.issue)
                        assertEquals(412, deferred.httpCode)
                        assertFalse(deferred.maybeAccepted)
                        assertFalse(deferred.retryable)
                    }
                    val uploadErr =
                        runCatching {
                            wire.socket.call(
                                chat,
                                "file.attach",
                                JSONObject()
                                    .put(
                                        "session_id",
                                        "s1",
                                    ).put("name", "note.txt")
                                    .put("data_url", "data:text/plain;base64,aGVsbG8="),
                            ) { beforeSendCalls++ }
                        }.exceptionOrNull()
                    assertTrue(uploadErr is RpcActionDeferred)
                    assertFalse((uploadErr as RpcActionDeferred).maybeAccepted)

                    val historyAddErr =
                        runCatching {
                            parity.call("prompt.history.add", JSONObject().put("text", "saved")) { beforeSendCalls++ }
                        }.exceptionOrNull()
                    assertTrue(historyAddErr is RpcActionDeferred)
                    assertFalse((historyAddErr as RpcActionDeferred).maybeAccepted)

                    assertEquals(0, beforeSendCalls)
                    assertEquals(initialFrames, wire.frames.size)
                }
            } finally {
                parity.close()
                chat.close()
                services.retire()
            }
        }

    @Test
    fun loopbackAndUnvalidatedLanRemainUsableWhenPublicInternetIsOfflineOrRestricted() =
        runBlocking {
            val offlineRoutes = MutableStateFlow(NetworkEnvironment(RouteKind.NONE))
            val localServices = ServiceAvailability(local = true, routes = offlineRoutes)
            val localWire = ScriptedSocket(services = localServices, onDevice = true)
            val localChat = localWire.openAttached("s1")
            try {
                localChat.call("session.context_breakdown", JSONObject().put("session_id", "s1"))
                localChat.call("config.set", JSONObject().put("session_id", "s1").put("key", "show_reasoning").put("value", true))
                localChat.call("prompt.submit", JSONObject().put("session_id", "s1").put("submission_id", "sub-1").put("text", "local"))
                offlineRoutes.value = offlineRoutes.value.transition(wifi.copy(blocked = true), true)
                localChat.call("session.worktrees", JSONObject().put("session_id", "s1"))
                assertTrue(
                    localWire.methods.containsAll(listOf("session.context_breakdown", "config.set", "prompt.submit", "session.worktrees")),
                )
            } finally {
                localChat.close()
                localServices.retire()
            }

            val lanRoutes = MutableStateFlow(NetworkEnvironment(RouteKind.WIFI, internet = false, validated = false, blocked = false))
            val lanServices = ServiceAvailability(local = false, routes = lanRoutes)
            val lanWire = ScriptedSocket(services = lanServices)
            val lanChat = lanWire.openAttached("s1")
            try {
                lanChat.call("session.stats", JSONObject().put("session_id", "s1"))
                lanChat.call("prompt.btw", JSONObject().put("session_id", "s1").put("text", "lan"))
                assertTrue(lanWire.methods.containsAll(listOf("session.stats", "prompt.btw")))
            } finally {
                lanChat.close()
                lanServices.retire()
            }
        }

    @Test
    fun failuresAreIsolatedAcrossSubOperationsSessionsUploadsAndProfilesWithAccurateHttpCodes() =
        runBlocking<Unit> {
            var now = 1_000L
            val routes = MutableStateFlow(wifi)
            val services = ServiceAvailability(routes = routes, elapsed = { now })
            val wire = ScriptedSocket(services = services)
            val chat = wire.openAttached("s1")
            try {
                wire.errorFor = { method, params ->
                    when {
                        method == "config.set" && params.opt("key") == "service_tier" ->
                            JSONObject().put("code", 4001).put("data", JSONObject().put("reason", "unsupported_control"))
                        method == "session.mutate" && params.opt("operation") == "compress" ->
                            JSONObject()
                                .put("code", 503)
                                .put("data", JSONObject().put("reason", "runtime_draining").put("retry_after_ms", 45_000))
                        method == "session.context_breakdown" ->
                            JSONObject()
                                .put("code", 429)
                                .put("data", JSONObject().put("reason", "rate_limited").put("retry_after_seconds", 30))
                        method == "pdf.attach" ->
                            JSONObject().put("code", -32601).put("data", JSONObject().put("reason", "method_not_found"))
                        else -> null
                    }
                }

                // 1. config.set(service_tier) unsupported blocks service_tier (501), never show_reasoning.
                assertTrue(
                    runCatching {
                        chat.call("config.set", JSONObject().put("session_id", "s1").put("key", "service_tier").put("value", "fast"))
                    }.exceptionOrNull() is NativeGatewayRpcException,
                )
                val blockedTier =
                    runCatching {
                        chat.call("config.set", JSONObject().put("session_id", "s1").put("key", "service_tier").put("value", "fast"))
                    }.exceptionOrNull() as RpcActionDeferred
                assertEquals(ServiceIssue.UNSUPPORTED, blockedTier.issue)
                assertEquals(501, blockedTier.httpCode)
                chat.call("config.set", JSONObject().put("session_id", "s1").put("key", "show_reasoning").put("value", true))

                // 2. session.mutate(compress) server wait blocks compress, never reasoning.
                val compressParams =
                    JSONObject()
                        .put("session_id", "s1")
                        .put("request_id", "r1")
                        .put("expected_revision", 1)
                        .put("expected_generation", 4)
                        .put("operation", "compress")
                        .put("payload", JSONObject())
                assertTrue(runCatching { chat.call("session.mutate", compressParams) }.exceptionOrNull() is NativeGatewayRpcException)
                val blockedCompress = runCatching { chat.call("session.mutate", compressParams) }.exceptionOrNull() as RpcActionDeferred
                assertEquals(ServiceIssue.SERVER, blockedCompress.issue)
                assertNotNull(blockedCompress.retryAtMs)
                chat.call(
                    "session.mutate",
                    JSONObject()
                        .put("session_id", "s1")
                        .put("request_id", "r2")
                        .put("expected_revision", 1)
                        .put("expected_generation", 4)
                        .put("operation", "reasoning")
                        .put("payload", JSONObject().put("effort", "high")),
                )

                // 3. session.context_breakdown 429 blocks breakdown on s1, never session.stats on s1.
                assertTrue(
                    runCatching {
                        chat.call("session.context_breakdown", JSONObject().put("session_id", "s1"))
                    }.exceptionOrNull() is NativeGatewayRpcException,
                )
                val throttledBreakdown =
                    runCatching {
                        chat.call("session.context_breakdown", JSONObject().put("session_id", "s1"))
                    }.exceptionOrNull() as ServiceReadDeferred
                assertEquals(ServiceIssue.RATE_LIMITED, throttledBreakdown.issue)
                chat.call("session.stats", JSONObject().put("session_id", "s1"))

                // 4. pdf.attach -32601 never blocks fallback file.attach on the same session/filename.
                assertTrue(
                    runCatching {
                        wire.socket.call(
                            chat,
                            "pdf.attach",
                            JSONObject().put("session_id", "s1").put("filename", "doc.pdf").put("content_base64", "JVBERi0x"),
                        )
                    }.exceptionOrNull() is NativeGatewayRpcException,
                )
                wire.socket.call(
                    chat,
                    "file.attach",
                    JSONObject().put("session_id", "s1").put("name", "doc.pdf").put("data_url", "data:application/pdf;base64,JVBERi0x"),
                )

                // 5. After TTL and retry windows expire, previously blocked actions proceed normally.
                wire.errorFor = { _, _ -> null }
                now += 61_000L
                chat.call("config.set", JSONObject().put("session_id", "s1").put("key", "service_tier").put("value", "fast"))
                chat.call("session.mutate", compressParams)
                chat.call("session.context_breakdown", JSONObject().put("session_id", "s1"))
            } finally {
                chat.close()
                services.retire()
            }
        }

    @Test
    fun businessRejectionsAndUserCancellationNeverPoisonBackoffOrBlockImmediateRetry() =
        runBlocking {
            val routes = MutableStateFlow(wifi)
            val services = ServiceAvailability(routes = routes)
            val wire = ScriptedSocket(services = services)
            val chat = wire.openAttached("s1")
            try {
                wire.errorFor = { method, _ ->
                    val reason =
                        when (method) {
                            "session.mutate" -> "revision_conflict"
                            "session.redirect" -> "stale_generation"
                            "command.dispatch" -> "command_unavailable"
                            "session.foreign.preview" -> "not_found"
                            "prompt.submit" -> "session_busy"
                            else -> null
                        }
                    reason?.let { JSONObject().put("code", 4001).put("data", JSONObject().put("reason", it)) }
                }

                val mutateParams =
                    JSONObject()
                        .put("session_id", "s1")
                        .put("request_id", "r1")
                        .put("expected_revision", 1)
                        .put("expected_generation", 4)
                        .put("operation", "compress")
                        .put("payload", JSONObject())
                val redirectParams = JSONObject().put("session_id", "s1").put("execution_generation", 4).put("text", "pivot")
                val dispatchParams = JSONObject().put("session_id", "s1").put("name", "goal").put("arg", "check")
                val previewParams = JSONObject().put("id", "ext-1")
                val submitParams = JSONObject().put("session_id", "s1").put("submission_id", "sub-1").put("text", "hello")

                for ((method, params) in listOf(
                    "session.mutate" to mutateParams,
                    "session.redirect" to redirectParams,
                    "command.dispatch" to dispatchParams,
                    "session.foreign.preview" to previewParams,
                    "prompt.submit" to submitParams,
                )) {
                    assertTrue(runCatching { chat.call(method, params) }.exceptionOrNull() is NativeGatewayRpcException)
                    val target = services.rpcTarget(method, "alpha", params)
                    assertEquals(ServiceStatus.UNKNOWN, services.state(target).status)
                    assertNull(services.state(target).retryAtMs)
                }

                // Immediate follow-up succeeds without backoff.
                wire.errorFor = { _, _ -> null }
                chat.call("session.mutate", mutateParams)
                chat.call("session.redirect", redirectParams)
                chat.call("command.dispatch", dispatchParams)
                chat.call("session.foreign.preview", previewParams)
                chat.call("prompt.submit", submitParams)

                // User cancellation during an in-flight RPC never records a service failure.
                val sent = CompletableDeferred<Unit>()
                wire.stallMethod = "session.worktrees"
                wire.onFrame = { if (it.optString("method") == "session.worktrees") sent.complete(Unit) }
                val job = async { chat.call("session.worktrees", JSONObject().put("session_id", "s1")) }
                withTimeout(2_000L) { sent.await() }
                job.cancel()
                assertTrue(runCatching { job.await() }.exceptionOrNull() is CancellationException)
                val worktreesTarget = services.rpcTarget("session.worktrees", "alpha", JSONObject().put("session_id", "s1"))
                assertEquals(ServiceStatus.UNKNOWN, services.state(worktreesTarget).status)
                assertNull(services.state(worktreesTarget).retryAtMs)
            } finally {
                chat.close()
                services.retire()
            }
        }

    @Test
    fun revocationLogoutEpochFenceManualModeAndSecondWriteLockCheckAreEnforcedInOrder() =
        runBlocking {
            var now = 1_000L
            val routes = MutableStateFlow(wifi)
            val services = ServiceAvailability(routes = routes, elapsed = { now })
            val wire = ScriptedSocket(services = services)
            val chat = wire.openAttached("s1")
            try {
                // 1. Second check inside write lock catches offline/rate-limit triggered inside beforeSend before wire write.
                val framesBefore = wire.frames.size
                val secondCheckErr =
                    runCatching {
                        chat.call("prompt.btw", JSONObject().put("session_id", "s1").put("text", "race")) {
                            routes.value = routes.value.transition(NetworkEnvironment(RouteKind.NONE), true)
                        }
                    }.exceptionOrNull()
                assertTrue(secondCheckErr is RpcActionDeferred)
                assertEquals(ServiceIssue.OFFLINE, (secondCheckErr as RpcActionDeferred).issue)
                assertEquals(framesBefore, wire.frames.size)

                // 2. Caller-captured expectedEpoch blocks write after route switch (Wi-Fi -> Mobile) with 0 frames.
                routes.value = routes.value.transition(wifi, true)
                val startEpoch = services.rpcEpoch("prompt.btw", "alpha", JSONObject().put("session_id", "s1"))
                routes.value = routes.value.transition(wifi.copy(kind = RouteKind.MOBILE), true)
                var beforeCount = 0
                val epochErr =
                    runCatching {
                        wire.socket.call(
                            chat,
                            "prompt.btw",
                            JSONObject().put("session_id", "s1").put("text", "switched"),
                            RpcGateOptions(manual = true, expectedEpoch = startEpoch),
                        ) { beforeCount++ }
                    }.exceptionOrNull()
                assertTrue(epochErr is RpcActionDeferred)
                assertTrue((epochErr as RpcActionDeferred).epochChanged)
                assertEquals(ServiceIssue.INTERRUPTED, epochErr.issue)
                assertEquals(412, epochErr.httpCode)
                assertEquals(0, beforeCount)
                assertEquals(framesBefore, wire.frames.size)

                // 3. Explicit manual = false respects local transient timeout backoff; manual = true allows retry.
                val statsTarget = services.rpcTarget("session.stats", "alpha", JSONObject().put("session_id", "s1"))
                services.begin(statsTarget).failure(ServiceIssue.TIMEOUT)
                val autoErr =
                    runCatching {
                        wire.socket.call(
                            chat,
                            "session.stats",
                            JSONObject().put("session_id", "s1"),
                            RpcGateOptions(manual = false),
                        )
                    }.exceptionOrNull()
                assertTrue(autoErr is ServiceReadDeferred)
                assertEquals(ServiceIssue.TIMEOUT, (autoErr as ServiceReadDeferred).issue)
                wire.socket.call(
                    chat,
                    "session.stats",
                    JSONObject().put("session_id", "s1"),
                    RpcGateOptions(manual = true),
                )
                assertEquals(ServiceStatus.AVAILABLE, services.state(statsTarget).status)

                // 4. Bot revocation stops both guarded and caller-handle exempt calls, never blocking internal detach.
                services.restrictProfiles(setOf("beta"))
                val revokedFrames = wire.frames.size
                assertTrue(
                    runCatching {
                        chat.call("prompt.btw", JSONObject().put("session_id", "s1").put("text", "revoked")) { beforeCount++ }
                    }.exceptionOrNull() is CancellationException,
                )
                assertTrue(
                    runCatching {
                        chat.call(
                            "prompt.receipt",
                            JSONObject().put("session_id", "s1").put("admission_id", "adm-1").put("include_result", true),
                        )
                    }.exceptionOrNull() is CancellationException,
                )
                assertEquals(0, beforeCount)
                assertEquals(revokedFrames, wire.frames.size)
                assertTrue(
                    services
                        .evaluateRpc(
                            "session.detach",
                            "alpha",
                            JSONObject().put("session_id", "s1"),
                            enforceRevocationOnExempt = false,
                        ).allowed,
                )

                // 5. Logout (retire) stops all caller calls on the retired owner while a fresh owner stays clean.
                services.retire()
                assertTrue(
                    services
                        .evaluateRpc(
                            "session.detach",
                            "alpha",
                            JSONObject().put("session_id", "s1"),
                            enforceRevocationOnExempt = false,
                        ).allowed,
                )
                assertTrue(
                    runCatching {
                        chat.call("session.stats", JSONObject().put("session_id", "s1"))
                    }.exceptionOrNull() is CancellationException,
                )
                val nextAccountServices = ServiceAvailability(routes = routes, elapsed = { now })
                assertTrue(nextAccountServices.mayAttemptRpc("session.stats", "alpha", JSONObject().put("session_id", "s1")))
                nextAccountServices.retire()
            } finally {
                chat.close()
                services.retire()
            }
        }
}
