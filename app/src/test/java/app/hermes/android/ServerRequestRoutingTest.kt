package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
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

class ServerRequestRoutingTest {
    private class FakeWebSocket(
        var allowSend: Boolean = true,
        private val onSend: ((JSONObject) -> Unit)? = null,
    ) : WebSocket {
        val sent = mutableListOf<JSONObject>()
        var closed = false

        override fun request(): Request = Request.Builder().url("https://hermes.invalid/api/ws").build()

        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean {
            if (!allowSend) return false
            val frame = JSONObject(text)
            sent.add(frame)
            onSend?.invoke(frame)
            return true
        }

        override fun send(bytes: ByteString): Boolean = allowSend

        override fun close(
            code: Int,
            reason: String?,
        ): Boolean {
            closed = true
            return true
        }

        override fun cancel() {
            closed = true
        }
    }

    private fun openReadySocket(
        authority: Boolean = true,
        profile: String = "rose",
        accountIdentity: String = "acct-1",
        generation: Long = 11L,
        router: ServerRequestRouter? = null,
        ws: FakeWebSocket = FakeWebSocket(),
    ): Pair<NativeGatewaySocket, FakeWebSocket> {
        val socket =
            NativeGatewaySocket(
                rpcTimeoutMillis = 5_000L,
                profile = profile,
                accountIdentity = accountIdentity,
                connectionGeneration = generation,
                serverRequestRouter = router,
            )
        val handshake =
            Response
                .Builder()
                .request(ws.request())
                .protocol(Protocol.HTTP_1_1)
                .code(101)
                .message("Switching Protocols")
                .header(WS_PROTOCOL_HEADER, GATEWAY_PROTOCOL)
                .build()
        socket.onOpen(ws, handshake)
        socket.onMessage(
            ws,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", "event")
                .put(
                    "params",
                    JSONObject()
                        .put("type", "gateway.ready")
                        .put("payload", JSONObject().put("session_authority", authority)),
                ).toString(),
        )
        return socket to ws
    }

    @Test
    fun numericAndStringRequestIdsCoexistPreserveWireTypeAndCancelIndependently() {
        val router = ServerRequestRouter()
        router.setUiAttached(true)
        val (socket, ws) = openReadySocket(router = router)
        socket.acquire(receivePrompts = true).subscription = NativeGatewaySubscription("s1", "ep-1")

        socket.onMessage(
            ws,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", "42")
                .put("method", "secret")
                .put("params", JSONObject().put("session_id", "s1").put("env_var", "STR_KEY").put("prompt", "Str"))
                .toString(),
        )
        socket.onMessage(
            ws,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 42)
                .put("method", "secret")
                .put("params", JSONObject().put("session_id", "s1").put("env_var", "NUM_KEY").put("prompt", "Num"))
                .toString(),
        )
        assertEquals(2, router.pendingRequests.value.size)

        // Numeric request.cancel(id = 42) MUST cancel only the numeric id, leaving string "42" intact.
        socket.onMessage(
            ws,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", "event")
                .put(
                    "params",
                    JSONObject()
                        .put("type", "request.cancel")
                        .put("session_id", "s1")
                        .put("payload", JSONObject().put("id", 42).put("method", "secret").put("reason", "timeout")),
                ).toString(),
        )
        val remaining = router.pendingRequests.value.single()
        assertEquals("s:42", remaining.requestIdKey)
        assertTrue(router.respond(remaining, ServerRequestReply.value("str-val")))
        assertTrue(ws.sent.last().opt("id") is String)
        assertEquals("42", ws.sent.last().getString("id"))

        // Answering a numeric id preserves JSON Number type on the wire.
        socket.onMessage(
            ws,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 99)
                .put("method", "vault.code")
                .put("params", JSONObject().put("session_id", "s1").put("site", "example.com"))
                .toString(),
        )
        val numericPrompt = router.pendingRequests.value.single()
        assertEquals("n:99", numericPrompt.requestIdKey)
        assertTrue(router.respond(numericPrompt, ServerRequestReply.value("123456")))
        val wireId = ws.sent.last().opt("id")
        assertTrue("Expected numeric wire id, got $wireId", wireId is Number)
        assertEquals(99L, (wireId as Number).toLong())
        socket.close()
    }

    @Test
    fun requestCancelIgnoresNullIdAndMismatchedMethodOrSession() {
        val router = ServerRequestRouter()
        router.setUiAttached(true)
        val (socket, ws) = openReadySocket(router = router)
        socket.acquire(receivePrompts = true).subscription = NativeGatewaySubscription("s1", "ep-1")

        socket.onMessage(
            ws,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", "srq-keep")
                .put("method", "sudo")
                .put("params", JSONObject().put("session_id", "s1").put("command", "id"))
                .toString(),
        )
        assertEquals(1, router.pendingRequests.value.size)

        // Null id, wrong method, and wrong session MUST NOT dismiss srq-keep.
        val ignoredCancels =
            listOf(
                JSONObject().put("type", "request.cancel").put("session_id", "s1").put("payload", JSONObject().put("id", JSONObject.NULL)),
                JSONObject()
                    .put("type", "request.cancel")
                    .put("session_id", "s1")
                    .put("payload", JSONObject().put("id", "srq-keep").put("method", "secret")),
                JSONObject()
                    .put("type", "request.cancel")
                    .put("session_id", "s2")
                    .put("payload", JSONObject().put("id", "srq-keep").put("method", "sudo")),
            )
        ignoredCancels.forEach { cancelParams ->
            socket.onMessage(
                ws,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("method", "event")
                    .put("params", cancelParams)
                    .toString(),
            )
        }
        assertEquals(1, router.pendingRequests.value.size)

        // Matching method & session cancels cleanly.
        socket.onMessage(
            ws,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", "event")
                .put(
                    "params",
                    JSONObject()
                        .put("type", "request.cancel")
                        .put("session_id", "s1")
                        .put("payload", JSONObject().put("id", "srq-keep").put("method", "sudo")),
                ).toString(),
        )
        assertTrue(router.pendingRequests.value.isEmpty())
        socket.close()
    }

    @Test
    fun pureReadOnlySocketDeclinesInteractiveRequestsWhileCoMountedReadOnlyAndInteractiveAccepts() {
        val router = ServerRequestRouter()
        router.setUiAttached(true)
        val (socket, ws) = openReadySocket(router = router)

        // Attach ONLY a read-only handle: interactive server request must fail fast with 4404.
        val readOnlyHandle = socket.acquire(receivePrompts = false)
        readOnlyHandle.subscription = NativeGatewaySubscription("s1", "ep-1")
        socket.onMessage(
            ws,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", "srq-ro-only")
                .put("method", "sudo")
                .put("params", JSONObject().put("session_id", "s1").put("command", "whoami"))
                .toString(),
        )
        assertTrue(router.pendingRequests.value.isEmpty())
        assertEquals("srq-ro-only", ws.sent.single().getString("id"))
        assertEquals(
            SERVER_REQUEST_NOT_SHOWN_CODE,
            ws.sent
                .single()
                .getJSONObject("error")
                .getInt("code"),
        )

        // Co-mount an interactive handle on the same session: now interactive request routes cleanly.
        val interactiveHandle = socket.acquire(receivePrompts = true)
        interactiveHandle.subscription = NativeGatewaySubscription("s1", "ep-1")
        socket.onMessage(
            ws,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", "srq-comounted")
                .put("method", "sudo")
                .put("params", JSONObject().put("session_id", "s1").put("command", "whoami"))
                .toString(),
        )
        val queued = router.pendingRequests.value.single()
        assertEquals("srq-comounted", queued.requestId)
        assertTrue(router.respond(queued, ServerRequestReply.cancelledValue()))

        // A request for a DIFFERENT session s2 with no interactive owner replies 4404.
        socket.onMessage(
            ws,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", "srq-other-session")
                .put("method", "sudo")
                .put("params", JSONObject().put("session_id", "s2").put("command", "whoami"))
                .toString(),
        )
        assertTrue(router.pendingRequests.value.isEmpty())
        assertEquals("srq-other-session", ws.sent.last().getString("id"))
        assertEquals(
            SERVER_REQUEST_NOT_SHOWN_CODE,
            ws.sent
                .last()
                .getJSONObject("error")
                .getInt("code"),
        )

        socket.release(readOnlyHandle)
        socket.release(interactiveHandle)
        socket.close()
    }

    @Test
    fun desktopApprovalMissingRequiredPathOrHostReplies4404Immediately() {
        val (socket, ws) = openReadySocket(authority = false)
        val interactive = socket.acquire(receivePrompts = true)
        interactive.subscription = NativeGatewaySubscription("s1", "")

        val invalidApprovals =
            listOf(
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", "apr-access-no-path")
                    .put("method", "approval")
                    .put(
                        "params",
                        JSONObject()
                            .put("session_id", "s1")
                            .put("request_id", "r1")
                            .put("kind", "access"),
                    ),
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", "apr-network-no-host")
                    .put("method", "approval")
                    .put(
                        "params",
                        JSONObject()
                            .put("session_id", "s1")
                            .put("request_id", "r2")
                            .put("kind", "network"),
                    ),
            )
        invalidApprovals.forEach { socket.onMessage(ws, it.toString()) }
        assertEquals(2, ws.sent.size)
        assertEquals("apr-access-no-path", ws.sent[0].getString("id"))
        assertEquals(SERVER_REQUEST_NOT_SHOWN_CODE, ws.sent[0].getJSONObject("error").getInt("code"))
        assertEquals("apr-network-no-host", ws.sent[1].getString("id"))
        assertEquals(SERVER_REQUEST_NOT_SHOWN_CODE, ws.sent[1].getJSONObject("error").getInt("code"))

        // Valid access approval with path is delivered to the interactive handle without sending 4404.
        socket.onMessage(
            ws,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", "apr-access-ok")
                .put("method", "approval")
                .put(
                    "params",
                    JSONObject()
                        .put("session_id", "s1")
                        .put("request_id", "r3")
                        .put("kind", "access")
                        .put("path", "/tmp/work"),
                ).toString(),
        )
        assertEquals(2, ws.sent.size)
        socket.release(interactive)
        socket.close()
    }

    @Test
    fun bufferedClarifyDuringMismatchedAttachDeclinesWith4404InsteadOfHanging() =
        runBlocking {
            val resumeRpcId = CompletableDeferred<Long>()
            val ws =
                FakeWebSocket(
                    onSend = { frame ->
                        if (frame.optString("method") == "session.resume") {
                            resumeRpcId.complete(frame.getLong("id"))
                        }
                    },
                )
            val (socket, _) = openReadySocket(authority = true, ws = ws)
            val handle = socket.acquire(receivePrompts = true)

            val attachDeferred =
                async {
                    socket.call(handle, "session.resume", JSONObject().put("session_id", "s2"))
                }
            val rpcId = withTimeout(3_000L) { resumeRpcId.await() }

            // Clarify for a DIFFERENT session s1 arrives while s2 is attaching: buffered, not yet 4404.
            socket.onMessage(
                ws,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", "srq-other-attach")
                    .put("method", "clarify")
                    .put("params", JSONObject().put("session_id", "s1").put("questions", JSONArray()))
                    .toString(),
            )
            assertFalse(ws.sent.any { it.opt("id") == "srq-other-attach" })

            // Complete session.resume for s2: undelivered s1 clarify MUST immediately reply 4404.
            socket.onMessage(
                ws,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", rpcId)
                    .put(
                        "result",
                        JSONObject()
                            .put("session_id", "s2")
                            .put("replay_epoch", "ep-2")
                            .put("last_sequence", 0L),
                    ).toString(),
            )
            withTimeout(3_000L) { attachDeferred.await() }

            val decline = ws.sent.firstOrNull { it.opt("id") == "srq-other-attach" }
            assertNotNull("Expected 4404 decline for undelivered buffered clarify", decline)
            assertEquals(SERVER_REQUEST_NOT_SHOWN_CODE, decline!!.getJSONObject("error").getInt("code"))

            socket.release(handle)
            socket.close()
        }

    @Test
    fun readOnlyAttachingHandleDoesNotSwallowClarifyWithout4404() =
        runBlocking {
            val resumeRpcId = CompletableDeferred<Long>()
            val ws =
                FakeWebSocket(
                    onSend = { frame ->
                        if (frame.optString("method") == "session.resume") {
                            resumeRpcId.complete(frame.getLong("id"))
                        }
                    },
                )
            val (socket, _) = openReadySocket(authority = true, ws = ws)
            val readOnly = socket.acquire(receivePrompts = false)

            val attachDeferred =
                async {
                    socket.call(readOnly, "session.resume", JSONObject().put("session_id", "s1"))
                }
            val rpcId = withTimeout(3_000L) { resumeRpcId.await() }

            // Clarify arrives while a read-only handle is attaching: MUST immediately reply 4404.
            socket.onMessage(
                ws,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", "srq-ro-attach")
                    .put("method", "clarify")
                    .put("params", JSONObject().put("session_id", "s1").put("questions", JSONArray()))
                    .toString(),
            )
            val decline = ws.sent.firstOrNull { it.opt("id") == "srq-ro-attach" }
            assertNotNull("Read-only attach must immediately decline clarify with 4404", decline)
            assertEquals(SERVER_REQUEST_NOT_SHOWN_CODE, decline!!.getJSONObject("error").getInt("code"))

            socket.onMessage(
                ws,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", rpcId)
                    .put(
                        "result",
                        JSONObject()
                            .put("session_id", "s1")
                            .put("replay_epoch", "ep-1")
                            .put("last_sequence", 0L),
                    ).toString(),
            )
            withTimeout(3_000L) { attachDeferred.await() }
            socket.release(readOnly)
            socket.close()
        }

    @Test
    fun respondFailureReportsSafeNoticeAndNeverRetriesAfterReconnect() {
        val router = ServerRequestRouter()
        router.setUiAttached(true)
        var sendAttempts = 0
        val dispatched =
            router.dispatch(
                method = "sudo",
                requestId = "srq-fail-send",
                params = JSONObject().put("session_id", "s1").put("command", "apt upgrade"),
                profile = "rose",
                accountIdentity = "acct-1",
                connectionGeneration = 1L,
                sendFrame = {
                    sendAttempts++
                    false
                },
            )
        assertTrue(dispatched)
        val prompt = router.pendingRequests.value.single()

        val outcome = router.respondDetailed(prompt, ServerRequestReply.value("super-secret-password"))
        assertEquals(ServerRequestRespondOutcome.SEND_FAILED, outcome)
        assertEquals(1, sendAttempts)
        assertTrue(router.pendingRequests.value.isEmpty())

        val notice = requireNotNull(router.deliveryNotice.value)
        assertEquals(ServerRequestRespondOutcome.SEND_FAILED, notice.outcome)
        assertFalse(notice.message.contains("super-secret-password"))
        assertFalse(notice.toString().contains("super-secret-password"))

        // Re-attaching UI or calling pruneExpired must NEVER retry sending the failed reply.
        router.setUiAttached(false)
        router.setUiAttached(true)
        router.pruneExpired()
        assertEquals(1, sendAttempts)
        assertTrue(router.pendingRequests.value.isEmpty())

        router.dismissDeliveryNotice(notice.id)
        assertNull(router.deliveryNotice.value)
    }

    @Test
    fun earliestDeadlineAcrossRemainingAndAbsoluteFieldsWins() {
        val nowMs = 1_000_000L
        val prompt =
            parseServerRequestPrompt(
                method = "secret",
                requestId = "srq-deadline-min",
                params =
                    JSONObject()
                        .put("session_id", "s1")
                        .put("env_var", "TOKEN")
                        .put("timeout_seconds", 120)
                        .put("remaining_s", 5.0)
                        .put("deadline_at", 1_060.0),
                profile = "rose",
                accountIdentity = "acct-1",
                connectionGeneration = 1L,
                nowMs = nowMs,
            ) as ServerRequestPrompt.Secret
        assertEquals(nowMs + 5_000L, prompt.expiresAtMs)
    }

    private fun prompt(
        id: Any,
        session: String = "s1",
        method: String = "sudo",
    ): JSONObject =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("method", method)
            .put("id", id)
            .put("params", JSONObject().put("session_id", session))

    private fun cancellation(
        id: Any,
        session: String = "s1",
        method: String = "sudo",
    ): JSONObject =
        JSONObject().put("jsonrpc", "2.0").put("method", "event").put(
            "params",
            JSONObject()
                .put("type", "request.cancel")
                .put("session_id", session)
                .put("payload", JSONObject().put("method", method).put("id", id)),
        )

    @Test
    fun aPromptMustOwnAnInteractiveLeaseAndEveryDeclaredScope() {
        val router = ServerRequestRouter().apply { setUiAttached(true) }
        val (socket, ws) = openReadySocket(router = router)

        fun rejected(frame: JSONObject) {
            val count = ws.sent.size
            socket.onMessage(ws, frame.toString())
            assertEquals(count + 1, ws.sent.size)
            assertEquals(
                SERVER_REQUEST_NOT_SHOWN_CODE,
                ws.sent
                    .last()
                    .getJSONObject("error")
                    .getInt("code"),
            )
            assertTrue(router.pendingRequests.value.isEmpty())
        }
        rejected(prompt("unmounted"))
        val handle = socket.acquire(receivePrompts = true)
        rejected(prompt("unbound"))
        handle.subscription = NativeGatewaySubscription("s1", "ep")
        rejected(prompt("foreign", "s2"))
        rejected(prompt("top").put("profile", "another"))
        rejected(prompt("malformed").put("ref", false))
        rejected(prompt("missing").also { it.getJSONObject("params").remove("session_id") })
        rejected(prompt("install", "", "display.install.sudo").also { it.getJSONObject("params").put("profile_key", "rose") })
        for ((field, value) in listOf(
            "session_id" to 3,
            "session_id" to JSONObject.NULL,
            "session_id" to "s1 ",
            "profile" to true,
            "profile" to JSONObject.NULL,
            "profile" to "rose ",
            "ref" to JSONObject().put("profile", "elsewhere"),
            "ref" to JSONObject().put("session_id", "s2"),
        )) {
            rejected(prompt("bad").also { it.getJSONObject("params").put(field, value) })
        }
        socket.onMessage(ws, prompt("valid").toString())
        val pending = router.pendingRequests.value.single()
        socket.release(handle)
        assertTrue(router.pendingRequests.value.isEmpty())
        assertFalse(router.respond(pending, ServerRequestReply.value("never")))
        assertFalse(ws.sent.any { it.has("result") })
        socket.close()
    }

    @Test
    fun typedCancellationsAndSameAddressConflictsNeverAnswerAnotherSession() {
        val router = ServerRequestRouter().apply { setUiAttached(true) }
        val (socket, ws) = openReadySocket(router = router)
        for (sid in listOf("s1", "s2")) {
            socket.acquire(receivePrompts = true).subscription = NativeGatewaySubscription(sid, "ep")
        }
        socket.onMessage(ws, prompt(7).toString())
        for (cancel in listOf(
            cancellation("7"),
            cancellation("007"),
            cancellation(7, "s2"),
            cancellation(7).put("profile", "elsewhere"),
            cancellation(7).also { it.getJSONObject("params").getJSONObject("payload").put("method", 42) },
            cancellation(7).also { it.getJSONObject("params").getJSONObject("payload").put("session_id", "s2") },
        )) {
            socket.onMessage(ws, cancel.toString())
            assertEquals(
                "n:7",
                router.pendingRequests.value
                    .single()
                    .requestIdKey,
            )
        }
        socket.onMessage(ws, cancellation(7).toString())
        assertTrue(router.pendingRequests.value.isEmpty())
        socket.onMessage(ws, prompt("srq-clash").toString())
        val first = router.pendingRequests.value.single()
        socket.onMessage(ws, prompt("srq-clash", "s2").toString())
        assertTrue(router.pendingRequests.value.isEmpty())
        assertFalse(router.respond(first, ServerRequestReply.value("old")))
        assertEquals(
            SERVER_REQUEST_NOT_SHOWN_CODE,
            ws.sent
                .single()
                .getJSONObject("error")
                .getInt("code"),
        )
        socket.close()
    }

    @Test
    fun matchingAttachDefersPresentationAndRechecksCancellationAndElapsedDeadline() =
        runBlocking {
            var now = 10_000L
            val router = ServerRequestRouter { now }.apply { setUiAttached(true) }
            val resume = CompletableDeferred<Long>()
            val ws =
                FakeWebSocket { frame ->
                    if (frame.opt("method") == "session.resume") resume.complete(frame.getLong("id"))
                }
            val (socket, _) = openReadySocket(ws = ws, router = router)
            val handle = socket.acquire(receivePrompts = true)
            val started = async { socket.call(handle, "session.resume", JSONObject().put("session_id", "s1")) }
            val rpc = withTimeout(3_000L) { resume.await() }
            socket.onMessage(ws, prompt("other", "s2").toString())
            socket.onMessage(ws, prompt("expired").also { it.getJSONObject("params").put("remaining_s", 1) }.toString())
            socket.onMessage(ws, prompt("cancelled").toString())
            socket.onMessage(ws, cancellation("cancelled").toString())
            socket.onMessage(ws, prompt("valid").toString())
            assertTrue(router.pendingRequests.value.isEmpty())
            now += 1_500
            val ack = JSONObject().put("session_id", "s1").put("replay_epoch", "ep").put("last_sequence", 0L)
            socket.onMessage(
                ws,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", rpc)
                    .put("result", ack)
                    .toString(),
            )
            withTimeout(3_000L) { started.await() }
            val pending = router.pendingRequests.value.single()
            assertEquals("valid", pending.requestId)
            assertEquals(listOf("other", "expired"), ws.sent.filter { it.has("error") }.map { it.getString("id") })
            assertTrue(router.respond(pending, ServerRequestReply.cancelledValue()))
            assertEquals("valid", ws.sent.last().getString("id"))
            socket.close()
        }

    @Test
    fun aDesktopInstallMayAskBeforeItsReplyButNeverWithoutTheOriginalOperation() =
        runBlocking {
            val router = ServerRequestRouter().apply { setUiAttached(true) }
            val install = CompletableDeferred<Long>()
            val ws =
                FakeWebSocket { frame ->
                    if (frame.opt("method") == "display.install") install.complete(frame.getLong("id"))
                }
            val (socket, _) = openReadySocket(ws = ws, router = router)
            val handle = socket.acquire(receivePrompts = false, workspace = NativeWorkspaceAccess.ParityTools("rose"))
            val start = async { socket.call(handle, "display.install", JSONObject().put("profile", "rose")) }
            val rpc = withTimeout(3_000L) { install.await() }
            val target = "/synthetic/rose"
            val question = prompt("srq-install", "", "display.install.sudo")
            question.getJSONObject("params").put("profile_key", target)
            socket.onMessage(ws, question.toString())
            assertTrue(router.pendingRequests.value.isEmpty())
            val ack = JSONObject().put("started", true).put("profile_key", target)
            socket.onMessage(
                ws,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", rpc)
                    .put("result", ack)
                    .toString(),
            )
            withTimeout(3_000L) { start.await() }
            val active = router.pendingRequests.value.single() as ServerRequestPrompt.Sudo
            assertEquals("rose", active.profileKey)
            assertFalse(active.toString().contains(target))
            val finish = JSONObject().put("type", "display.install.done").put("payload", JSONObject().put("profile_key", target))
            socket.onMessage(
                ws,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("method", "event")
                    .put("params", finish)
                    .toString(),
            )
            assertTrue(router.pendingRequests.value.isEmpty())
            assertFalse(router.respond(active, ServerRequestReply.value("old")))
            assertFalse(ws.sent.any { it.has("result") })
            socket.close()
        }

    @Test
    fun aNewGrantCannotAcceptASudoPromptFromAnEarlierInstall() =
        runBlocking {
            val router = ServerRequestRouter().apply { setUiAttached(true) }
            val install = CompletableDeferred<Long>()
            val ws =
                FakeWebSocket { frame ->
                    if (frame.opt("method") == "display.install") install.complete(frame.getLong("id"))
                }
            val (socket, _) = openReadySocket(ws = ws, router = router)
            val handle = socket.acquire(receivePrompts = false, workspace = NativeWorkspaceAccess.ParityTools("rose"))
            val start = async { socket.call(handle, "display.install", JSONObject().put("profile", "rose")) }
            val rpc = withTimeout(3_000L) { install.await() }
            val ack = JSONObject().put("started", true).put("profile_key", "/synthetic/rose")
            socket.onMessage(
                ws,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", rpc)
                    .put("result", ack)
                    .toString(),
            )
            withTimeout(3_000L) { start.await() }
            router.setUiAttached(false)
            router.setUiAttached(true)
            val question = prompt("late", "", "display.install.sudo")
            question.getJSONObject("params").put("profile_key", "/synthetic/rose")
            socket.onMessage(ws, question.toString())
            assertTrue(router.pendingRequests.value.isEmpty())
            assertTrue(ws.sent.any { it.opt("id") == "late" && it.has("error") })
            socket.close()
        }

    @Test
    fun aFullOrConflictingClarificationBatchNeverEvictsOrPartiallyBindsARequest() {
        val registry = NativeGatewayReverseRequests()
        val first = NativeGatewayReverseIdentity("s1", NativeAdmission("turn", 1))
        val other = NativeGatewayReverseIdentity("s2", NativeAdmission("turn", 1))
        assertTrue(registry.remember("srq-1", first))
        assertFalse(registry.rememberAll(listOf("srq-2", "srq-1"), other))
        assertFalse(registry.matches("srq-2", other))
        assertTrue(registry.rememberAll((2..256).map { "srq-$it" }, first))
        assertFalse(registry.remember("srq-257", other))
        assertFalse(registry.remember("srq-1", other))
        assertTrue(registry.matches("srq-1", first))
        registry.complete("srq-2", "s1")
        assertTrue(registry.remember("srq-257", other))
        assertTrue(registry.matches("srq-1", first))
    }

    @Test
    fun removingAccessImmediatelyDropsVisibleRepliesAndRejectsNewOnesUntilAnExplicitGrant() {
        val router =
            ServerRequestRouter().apply {
                replaceAuthorizedProfiles("acct-1", setOf("rose"))
                setUiAttached(true)
            }
        val (socket, ws) = openReadySocket(router = router)
        socket.acquire(receivePrompts = true).subscription = NativeGatewaySubscription("s1", "ep")
        val retained = requireNotNull(router.retainGrant("acct-1", "rose"))
        socket.onMessage(ws, prompt("first").toString())
        val first = router.pendingRequests.value.single()
        router.replaceAuthorizedProfiles("acct-1", setOf("lily"))
        assertFalse(retained())
        assertTrue(router.pendingRequests.value.isEmpty())
        socket.onMessage(ws, prompt("late").toString())
        assertTrue(router.pendingRequests.value.isEmpty())
        router.replaceAuthorizedProfiles("acct-1", setOf("rose"))
        assertFalse(retained())
        assertFalse(router.respond(first, ServerRequestReply.value("never")))
        assertEquals(listOf("first", "late"), ws.sent.map { it.getString("id") })
        assertTrue(ws.sent.all { it.has("error") })
        socket.onMessage(ws, prompt("new").toString())
        val current = router.pendingRequests.value.single()
        assertEquals("new", current.requestId)
        router.replaceAuthorizedProfiles("acct-2", setOf("rose"))
        assertTrue(router.pendingRequests.value.isEmpty())
        socket.onMessage(ws, prompt("foreign").toString())
        assertTrue(router.pendingRequests.value.isEmpty())
        assertFalse(router.respond(current, ServerRequestReply.value("never")))
        assertTrue(ws.sent.all { it.has("error") })
        socket.close()
    }

    @Test
    fun concurrentSameAddressCannotReplaceAnUnansweredActionEvenWhenTheClockDoesNotAdvance() {
        val router = ServerRequestRouter { 5_000L }.apply { setUiAttached(true) }
        val sent = mutableListOf<JSONObject>()

        fun ask(session: String) =
            router.dispatch(
                "sudo",
                "srq-same",
                JSONObject().put("session_id", session),
                "rose",
                "a",
                1L,
            ) { sent.add(it) }
        assertTrue(ask("first"))
        val old = router.pendingRequests.value.single()
        assertFalse(ask("second"))
        assertTrue(router.pendingRequests.value.isEmpty())
        assertFalse(router.respond(old, ServerRequestReply.value("never")))
        assertEquals(SERVER_REQUEST_NOT_SHOWN_CODE, sent.single().getJSONObject("error").getInt("code"))
        assertTrue(ask("first"))
        val fresh = router.pendingRequests.value.single()
        assertFalse(router.respond(old, ServerRequestReply.value("never")))
        assertTrue(router.respond(fresh, ServerRequestReply.cancelledValue()))
        assertEquals("", sent.last().getJSONObject("result").getString("value"))
    }

    @Test
    fun replayEpochsRetainPreviousEpochsWithoutDuplicatingCurrent() {
        val epochs = NativeGatewayReplayEpochs()
        assertEquals(emptyList<String>(), epochs.adopt("s1", "ep-1"))
        assertEquals(listOf("ep-1"), epochs.adopt("s1", "ep-2"))
        assertEquals(listOf("ep-1", "ep-2"), epochs.adopt("s1", "ep-3"))
        assertEquals(listOf("ep-1", "ep-3"), epochs.adopt("s1", "ep-2"))
    }
}
