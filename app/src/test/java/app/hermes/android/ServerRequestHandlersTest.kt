package app.hermes.android

import kotlinx.coroutines.runBlocking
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

class ServerRequestHandlersTest {
    private class FakeWebSocket : WebSocket {
        val sent = mutableListOf<JSONObject>()
        var onSend: ((JSONObject) -> Unit)? = null
        var closed = false

        override fun request(): Request = Request.Builder().url("https://hermes.invalid/api/ws").build()

        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean {
            val frame = JSONObject(text)
            sent.add(frame)
            onSend?.invoke(frame)
            return true
        }

        override fun send(bytes: ByteString): Boolean = true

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
        profile: String = "rose",
        accountIdentity: String = "acct-1",
        router: ServerRequestRouter? = null,
    ): Pair<NativeGatewaySocket, FakeWebSocket> {
        val socket =
            NativeGatewaySocket(
                rpcTimeoutMillis = 5_000L,
                profile = profile,
                accountIdentity = accountIdentity,
                connectionGeneration = 7L,
                serverRequestRouter = router,
            )
        val ws = FakeWebSocket()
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
        socket.onMessage(ws, ready.toString())
        if (router != null) {
            socket.acquire(receivePrompts = true).subscription = NativeGatewaySubscription("s1", "ep-1")
        }
        return socket to ws
    }

    @Test
    fun unhandledAndDesktopOnlyServerRequestsImmediatelyReply4404EvenWithoutDeviceCapabilities() {
        val (socket, ws) = openReadySocket(router = null)
        val unsupported =
            listOf(
                "terminal.read" to "srq-term-1",
                "preview.read" to "srq-prev-1",
                "preview.act" to "srq-prev-2",
                "window.read" to 42,
                "theme.apply" to "custom-id-9",
                "unknown.future.prompt" to "srq-future-1",
            )
        for ((method, id) in unsupported) {
            val frame =
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", id)
                    .put("method", method)
                    .put("params", JSONObject().put("session_id", "s-1"))
            socket.onMessage(ws, frame.toString())
        }
        assertEquals(unsupported.size, ws.sent.size)
        unsupported.forEachIndexed { index, (method, id) ->
            val reply = ws.sent[index]
            assertEquals("2.0", reply.getString("jsonrpc"))
            assertEquals(id.toString(), reply.get("id").toString())
            val err = reply.getJSONObject("error")
            assertEquals(SERVER_REQUEST_NOT_SHOWN_CODE, err.getInt("code"))
            assertEquals("not_shown", err.getJSONObject("data").getString("reason"))
            assertEquals(method, err.getJSONObject("data").getString("method"))
        }
        socket.close()
    }

    @Test
    fun interactivePromptWithoutAttachedUiFailsFastWith4404NeverHangingBackend() {
        val router = ServerRequestRouter()
        assertFalse(router.isUiAttached)
        val (socket, ws) = openReadySocket(router = router)
        val sudo =
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", "srq-sudo-no-ui")
                .put("method", "sudo")
                .put("params", JSONObject().put("session_id", "s1").put("command", "apt update"))
        socket.onMessage(ws, sudo.toString())

        assertTrue(router.pendingRequests.value.isEmpty())
        assertEquals(1, ws.sent.size)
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
    fun allTwelveInteractiveMethodsRouteToRouterAndDeliverWireExactReplies() {
        val router = ServerRequestRouter()
        router.setUiAttached(true)
        val (socket, ws) = openReadySocket(router = router)

        // v1.0.8 sends a private home registry key, and the app-level request is tied to
        // the socket that initiated this exact installation, even after its RPC lease closes.
        val key = "/synthetic/home/bot-rose"
        val installer = socket.acquire(receivePrompts = false, workspace = NativeWorkspaceAccess.ParityTools("rose"))
        ws.onSend = { message ->
            assertEquals("display.install", message.getString("method"))
            val result = JSONObject().put("started", true).put("profile_key", key)
            socket.onMessage(
                ws,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", message.get("id"))
                    .put("result", result)
                    .toString(),
            )
        }
        runBlocking { socket.call(installer, "display.install", JSONObject().put("profile", "rose")) }
        socket.release(installer)
        ws.onSend = null
        assertEquals(1, ws.sent.size)
        ws.sent.clear()

        val cases: List<Triple<String, JSONObject, ServerRequestReply>> =
            listOf(
                Triple("sudo", JSONObject().put("session_id", "s1").put("command", "ls /root"), ServerRequestReply.value("pw1")),
                Triple(
                    "display.install.sudo",
                    JSONObject().put("session_id", "").put("profile_key", key),
                    ServerRequestReply.value("pw2"),
                ),
                Triple(
                    "secret",
                    JSONObject().put("session_id", "s1").put("env_var", "MY_TOKEN").put("prompt", "Enter token"),
                    ServerRequestReply.value("tok-123"),
                ),
                Triple(
                    "vault.unlock_prompt",
                    JSONObject().put("session_id", "s1").put("backend", "local").put("display_name", "Main Vault"),
                    ServerRequestReply.value("master"),
                ),
                Triple(
                    "vault.save_login",
                    JSONObject().put("session_id", "s1").put("origin", "https://example.com").put("site", "example.com"),
                    ServerRequestReply.saveLogin("alice", "s3cr3t"),
                ),
                Triple(
                    "vault.code",
                    JSONObject().put("session_id", "s1").put("site", "example.com").put("hint", "6 digits"),
                    ServerRequestReply.value("654321"),
                ),
                Triple(
                    "connection.request",
                    JSONObject()
                        .put("session_id", "s1")
                        .put("connector_id", "github")
                        .put("name", "GitHub")
                        .put("scopes", JSONArray().put("repo")),
                    ServerRequestReply.connectionDecision(approved = true),
                ),
                Triple(
                    "setup_beat",
                    JSONObject()
                        .put("session_id", "s1")
                        .put("beat", "layout")
                        .put(
                            "card",
                            JSONObject().put("options", JSONArray().put(JSONObject().put("id", "compact").put("label", "Compact"))),
                        ),
                    requireNotNull(setupRequest("layout", optionsCard("compact")).answer(setOf("compact"))),
                ),
                Triple(
                    "theme.pick",
                    JSONObject().put("session_id", "s1").put("picker", "accent"),
                    ServerRequestReply.desktopPreference("紫色"),
                ),
                Triple(
                    "tour",
                    JSONObject()
                        .put("session_id", "s1")
                        .put("action", "show")
                        .put("title", "Welcome")
                        .put("text", "Step 1"),
                    ServerRequestReply.value("completed"),
                ),
                Triple(
                    "tip.show",
                    JSONObject()
                        .put("session_id", "s1")
                        .put("tip_id", "t1")
                        .put("title", "Tip")
                        .put("body", "Try /btw"),
                    ServerRequestReply.value("dismissed"),
                ),
                Triple(
                    "voice.live.grant",
                    JSONObject().put("session_id", "s1").put("engine", "gemini-live").put("reason", "Voice call"),
                    ServerRequestReply.voiceLiveGrant(granted = true),
                ),
            )

        cases.forEachIndexed { idx, (method, params, reply) ->
            val id = "srq-case-$idx"
            socket.onMessage(
                ws,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", id)
                    .put("method", method)
                    .put("params", params)
                    .toString(),
            )
            val queued = router.pendingRequests.value.singleOrNull()
            assertNotNull("Expected $method to be queued", queued)
            assertEquals(method, queued!!.method)
            if (method == "display.install.sudo") {
                assertEquals("rose", (queued as ServerRequestPrompt.Sudo).profileKey)
                assertNull(queued.sessionId)
            }
            assertTrue(router.respond(queued, reply))
            // Duplicate response must be a safe no-op
            assertFalse(router.respond(queued, reply))
            assertTrue(router.pendingRequests.value.isEmpty())
            val wire = ws.sent.last()
            assertEquals(id, wire.getString("id"))
            assertTrue("Expected result object for $method", wire.has("result"))
            assertFalse(wire.has("error"))
        }
        assertEquals(12, ws.sent.size)
        // Verify vault.save_login embeds JSON {identifier, password} inside ValueResult.value
        val saveLoginResult = JSONObject(ws.sent[4].getJSONObject("result").getString("value"))
        assertEquals("alice", saveLoginResult.getString("identifier"))
        assertEquals("s3cr3t", saveLoginResult.getString("password"))
        socket.close()
    }

    @Test
    fun requestCancelSocketCloseAndProfileMismatchAreSafelyFenced() {
        val router = ServerRequestRouter()
        router.setUiAttached(true)
        val (socket, ws) = openReadySocket(profile = "rose", router = router)

        // Mismatched profile must fail fast with 4404 and never enter UI queue
        socket.onMessage(
            ws,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", "srq-foreign")
                .put("method", "sudo")
                .put("params", JSONObject().put("session_id", "s1").put("profile", "lily").put("command", "id"))
                .toString(),
        )
        assertTrue(router.pendingRequests.value.isEmpty())
        assertEquals(
            SERVER_REQUEST_NOT_SHOWN_CODE,
            ws.sent
                .single()
                .getJSONObject("error")
                .getInt("code"),
        )

        // request.cancel dismisses pending interactive prompt cleanly
        socket.onMessage(
            ws,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", "srq-cancel-me")
                .put("method", "secret")
                .put("params", JSONObject().put("session_id", "s1").put("env_var", "KEY").put("prompt", "Key"))
                .toString(),
        )
        assertEquals(1, router.pendingRequests.value.size)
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
                        .put("payload", JSONObject().put("id", "srq-cancel-me").put("method", "secret")),
                ).toString(),
        )
        assertTrue(router.pendingRequests.value.isEmpty())

        // Detaching UI fails fast any remaining queued requests with 4404
        socket.onMessage(
            ws,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", "srq-detach")
                .put("method", "tip.show")
                .put("params", JSONObject().put("session_id", "s1").put("title", "T").put("body", "B"))
                .toString(),
        )
        assertEquals(1, router.pendingRequests.value.size)
        router.setUiAttached(false)
        assertTrue(router.pendingRequests.value.isEmpty())
        assertEquals("srq-detach", ws.sent.last().getString("id"))
        assertEquals(
            SERVER_REQUEST_NOT_SHOWN_CODE,
            ws.sent
                .last()
                .getJSONObject("error")
                .getInt("code"),
        )
        socket.close()
    }

    @Test
    fun serverRequestBridgeFailsClosedOnNullBlankOrMismatchedAccount() {
        val router = ServerRequestRouter()
        try {
            ServerRequestBridge.bind(null, router)
            assertEquals(null, ServerRequestBridge.routerFor(null))
            assertEquals(null, ServerRequestBridge.routerFor("acct-1"))

            ServerRequestBridge.bind("   ", router)
            assertEquals(null, ServerRequestBridge.routerFor("   "))
            assertEquals(null, ServerRequestBridge.routerFor("acct-1"))

            ServerRequestBridge.bind("acct-1", router)
            assertEquals(router, ServerRequestBridge.routerFor("acct-1"))
            assertEquals(null, ServerRequestBridge.routerFor(null))
            assertEquals(null, ServerRequestBridge.routerFor(""))
            assertEquals(null, ServerRequestBridge.routerFor("acct-2"))
        } finally {
            ServerRequestBridge.unbind(router)
        }
    }

    @Test
    fun expiredServerRequestsArePrunedAndRefuseLateSecretSubmission() {
        var nowMs = 1_000_000L
        val router = ServerRequestRouter(clock = { nowMs })
        router.setUiAttached(true)
        val (socket, ws) = openReadySocket(router = router)

        // Dispatch sudo prompt with 10s deadline
        socket.onMessage(
            ws,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", "srq-exp-1")
                .put("method", "sudo")
                .put("params", JSONObject().put("session_id", "s1").put("command", "id").put("timeout_seconds", 10))
                .toString(),
        )
        val prompt = router.pendingRequests.value.single()
        assertEquals(1_010_000L, prompt.expiresAtMs)

        // Advance past deadline: late response MUST be refused and 4404 sent (never the secret!)
        nowMs = 1_015_000L
        assertFalse(router.respond(prompt, ServerRequestReply.value("top-secret-password")))
        assertTrue(router.pendingRequests.value.isEmpty())
        assertEquals(1, ws.sent.size)
        val errReply = ws.sent.single()
        assertEquals("srq-exp-1", errReply.getString("id"))
        assertEquals(SERVER_REQUEST_NOT_SHOWN_CODE, errReply.getJSONObject("error").getInt("code"))
        assertFalse(errReply.toString().contains("top-secret-password"))

        // Incoming request already expired fails fast with 4404 without entering UI queue
        socket.onMessage(
            ws,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", "srq-already-exp")
                .put("method", "secret")
                .put("params", JSONObject().put("session_id", "s1").put("env_var", "API_KEY").put("expires_at", 900.0))
                .toString(),
        )
        assertTrue(router.pendingRequests.value.isEmpty())
        assertEquals("srq-already-exp", ws.sent.last().getString("id"))
        assertEquals(
            SERVER_REQUEST_NOT_SHOWN_CODE,
            ws.sent
                .last()
                .getJSONObject("error")
                .getInt("code"),
        )
        socket.close()
    }

    private fun request(
        method: String,
        params: JSONObject,
    ): ServerRequestPrompt? = parseServerRequestPrompt(method, "request", params, "rose", "test", 1, 100L)

    private fun optionsCard(id: String) = JSONObject().put("options", JSONArray().put(JSONObject().put("id", id).put("label", "Option")))

    private fun setupRequest(
        beat: String,
        card: JSONObject,
    ): ServerRequestPrompt.SetupBeat =
        request("setup_beat", JSONObject().put("beat", beat).put("card", card)) as ServerRequestPrompt.SetupBeat

    @Test
    fun setupBeatCardsAnswerOnlyWithTheRequestedKeysAndExplicitChoices() {
        val prompt = setupRequest("name", JSONObject().put("suggested", "Private name"))
        assertNull(prompt.answer())
        assertNull(prompt.answer(name = "  "))
        assertFalse(prompt.toString().contains("Private name"))
        val name = requireNotNull(prompt.answer(name = "  小李  ")).payload
        assertEquals("小李", name.getJSONObject("answer").getString("name"))
        assertFalse(name.has("wrote_instead"))
        assertFalse(name.has("said"))
        assertFalse(name.toString().contains("Private name"))
        assertEquals(0, ServerRequestReply.closeSetupCard().payload.length())

        for (beat in listOf("layout", "tour", "build")) {
            val choices = setupRequest(beat, optionsCard("a"))
            assertNull(choices.answer())
            assertNull(choices.answer(selected = setOf("missing")))
            val answer = requireNotNull(choices.answer(setOf("a"), name = "ignored")).payload.getJSONObject("answer")
            assertEquals(1, answer.length())
            assertEquals("a", answer.getString(beat))
        }

        val theme = setupRequest("theme", JSONObject().put("picker", "accent"))
        assertNull(theme.answer())
        assertNull(theme.answer(setOf("not-an-accent")))
        assertNull(theme.answer(mode = "unknown"))
        val preference = requireNotNull(theme.answer(setOf("violet"), mode = "dark")).payload.getJSONObject("answer")
        assertEquals("dark", preference.getString("mode"))
        assertEquals("violet", preference.getString("accent"))
        assertFalse(preference.has("theme"))

        for ((beat, field) in listOf("connectors" to "connected", "plugins" to "installed")) {
            val card = JSONObject().put(if (beat == "connectors") "suggested" else "plugins", JSONArray().put("foo").put("bar"))
            val setup = setupRequest(beat, card)
            assertNull(setup.answer())
            assertNull(setup.answer(setOf("other")))
            assertNull(setup.answer(setOf("foo"), none = true))
            val explicitNone = requireNotNull(setup.answer(none = true)).payload.getJSONObject("answer")
            assertEquals(0, explicitNone.getJSONArray(field).length())
            val chosen = requireNotNull(setup.answer(setOf("bar"))).payload.getJSONObject("answer")
            assertEquals(1, chosen.length())
            assertEquals("bar", chosen.getJSONArray(field).getString(0))
        }
        assertNull(request("setup_beat", JSONObject().put("beat", "other").put("card", JSONObject())))
        assertNull(request("setup_beat", JSONObject().put("beat", "name")))
    }

    @Test
    fun desktopPreferencesAreUserWordsOrACancelNeverAFabricatedApplication() {
        for (picker in listOf("accent", "layout")) {
            val prompt = request("theme.pick", JSONObject().put("picker", picker)) as ServerRequestPrompt.ThemePick
            assertEquals(picker, prompt.picker)
        }
        assertNull(request("theme.pick", JSONObject().put("picker", "invalid")))
        assertNull(request("theme.pick", JSONObject().put("picker", JSONObject.NULL)))
        assertNull(request("theme.apply", JSONObject().put("mode", "dark")))
        val response = ServerRequestReply.desktopPreference("  紫色  ").payload
        assertEquals("紫色", response.getString("said"))
        assertFalse(response.has("picked"))
        assertFalse(response.has("cancelled"))
        for (value in listOf(null, "  ")) {
            val cancel = ServerRequestReply.desktopPreference(value).payload
            assertTrue(cancel.getBoolean("cancelled"))
            assertFalse(cancel.has("picked"))
            assertFalse(cancel.has("said"))
        }
    }

    @Test
    fun tourDisplaysOnlyNarrationAndNeverClaimsToFindOrOperateADesktopTarget() {
        val params =
            JSONObject()
                .put("action", "start")
                .put("steps", JSONArray().put(JSONObject().put("selector", "#desktop").put("title", "Step 1").put("text", "Details")))
        val tour = request("tour", params) as ServerRequestPrompt.Tour
        assertEquals(1, tour.steps.size)
        assertEquals("Details", tour.steps.single().text)
        val receipt = JSONObject(tour.readingResult(true).payload.getString("value"))
        assertTrue(receipt.getBoolean("read"))
        assertFalse(receipt.getBoolean("highlighted"))
        assertTrue(receipt.has("error"))
        val skipped = JSONObject(tour.readingResult(false).payload.getString("value"))
        assertFalse(skipped.getBoolean("read"))
        assertTrue(skipped.has("error"))
        assertNull(request("tour", JSONObject().put("action", "targets")))
        assertNull(request("tour", JSONObject().put("action", "start").put("preset", "quick")))
        assertNull(request("tour", JSONObject().put("action", "show").put("selector", "#desktop")))
        val text = request("tour", JSONObject().put("action", "show").put("text", "Read")) as ServerRequestPrompt.Tour
        assertFalse(JSONObject(text.readingResult(true).payload.getString("value")).has("error"))
    }

    @Test
    fun urgentRequestsWinOverGuideCardsAndAnOldClickCannotAnswerAReusedId() {
        val router = ServerRequestRouter()
        router.setUiAttached(true)
        val replies = mutableListOf<JSONObject>()

        fun dispatch(
            id: String,
            method: String,
            params: JSONObject,
        ) = router.dispatch(method, id, params, "rose", "test", 2L) { replies.add(it) }
        assertTrue(dispatch("same", "theme.pick", JSONObject().put("picker", "accent")))
        val old = router.pendingRequests.value.single()
        assertTrue(router.cancelRequest("rose", 2L, "same", method = "theme.pick"))
        assertTrue(dispatch("same", "theme.pick", JSONObject().put("picker", "layout")))
        val current = router.pendingRequests.value.single()
        assertFalse(router.respond(old, ServerRequestReply.desktopPreference("purple")))
        assertTrue(replies.isEmpty())
        assertTrue(dispatch("urgent", "connection.request", JSONObject().put("connector_id", "example")))
        assertEquals(
            "connection.request",
            router.pendingRequests.value
                .priorityPrompt()
                ?.method,
        )
        assertTrue(router.respond(current, ServerRequestReply.desktopPreference(null)))
        assertTrue(replies.single().getJSONObject("result").getBoolean("cancelled"))
        assertFalse(router.respond(current, ServerRequestReply.desktopPreference("late")))
    }

    @Test
    fun rejectedClarifyAndDesktopApprovalFramesReply4404InsteadOfSilentDrop() {
        val (authoritySocket, authWs) = openReadySocket(profile = "rose")
        val authorityRejects =
            listOf(
                // Foreign profile on clarify
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", "srq-clarify-foreign")
                    .put("method", "clarify")
                    .put("params", JSONObject().put("session_id", "s1").put("profile", "lily")),
                // Invalid non-srq id on clarify
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", "bad-id-1")
                    .put("method", "clarify")
                    .put("params", JSONObject().put("session_id", "s1")),
                // Missing session_id on clarify
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", "srq-no-session")
                    .put("method", "clarify")
                    .put("params", JSONObject()),
                // Desktop approval frame received on SessionAuthority socket
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", "apr-on-auth")
                    .put("method", "approval")
                    .put("params", JSONObject().put("session_id", "s1").put("request_id", "r1")),
            )
        authorityRejects.forEach { authoritySocket.onMessage(authWs, it.toString()) }
        assertEquals(authorityRejects.size, authWs.sent.size)
        authorityRejects.forEachIndexed { idx, frame ->
            assertEquals(frame.getString("id"), authWs.sent[idx].getString("id"))
            assertEquals(SERVER_REQUEST_NOT_SHOWN_CODE, authWs.sent[idx].getJSONObject("error").getInt("code"))
        }
        authoritySocket.close()

        // PlainDesktop socket: clarify & invalid/unattached approvals must all reply 4404
        val desktopSocket =
            NativeGatewaySocket(
                rpcTimeoutMillis = 5_000L,
                profile = "rose",
                accountIdentity = "acct-1",
                connectionGeneration = 8L,
            )
        val desktopWs = FakeWebSocket()
        desktopSocket.onOpen(
            desktopWs,
            Response
                .Builder()
                .request(desktopWs.request())
                .protocol(Protocol.HTTP_1_1)
                .code(101)
                .message("Switching Protocols")
                .header(WS_PROTOCOL_HEADER, GATEWAY_PROTOCOL)
                .build(),
        )
        desktopSocket.onMessage(
            desktopWs,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", "event")
                .put("params", JSONObject().put("type", "gateway.ready").put("payload", JSONObject().put("session_authority", false)))
                .toString(),
        )
        val desktopRejects =
            listOf(
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", "srq-clarify-desktop")
                    .put("method", "clarify")
                    .put("params", JSONObject().put("session_id", "s1")),
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", "apr-missing-req-id")
                    .put("method", "approval")
                    .put("params", JSONObject().put("session_id", "s1")),
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", "apr-unattached")
                    .put("method", "approval")
                    .put("params", JSONObject().put("session_id", "s1").put("request_id", "r1")),
            )
        desktopRejects.forEach { desktopSocket.onMessage(desktopWs, it.toString()) }
        assertEquals(desktopRejects.size, desktopWs.sent.size)
        desktopRejects.forEachIndexed { idx, frame ->
            assertEquals(frame.getString("id"), desktopWs.sent[idx].getString("id"))
            assertEquals(SERVER_REQUEST_NOT_SHOWN_CODE, desktopWs.sent[idx].getJSONObject("error").getInt("code"))
        }
        desktopSocket.close()
    }

    @Test
    fun unknownTargetsMalformedScopesAndDisplayInstallProfileMismatchFailClosedWith4404() {
        val router = ServerRequestRouter()
        router.setUiAttached(true)
        val (socket, ws) = openReadySocket(profile = "rose", router = router)

        val invalidFrames =
            listOf(
                // secret missing env_var (never guess "SECRET")
                "secret" to JSONObject().put("session_id", "s1").put("prompt", "Enter secret"),
                // vault.unlock_prompt missing backend or display_name
                "vault.unlock_prompt" to JSONObject().put("session_id", "s1").put("display_name", "Vault"),
                "vault.unlock_prompt" to JSONObject().put("session_id", "s1").put("backend", "local"),
                // vault.save_login missing origin or site
                "vault.save_login" to JSONObject().put("session_id", "s1").put("site", "example.com"),
                "vault.save_login" to JSONObject().put("session_id", "s1").put("origin", "https://example.com"),
                // connection.request missing connector target
                "connection.request" to JSONObject().put("session_id", "s1").put("scopes", JSONArray().put("repo")),
                // connection.request with non-array or malformed scopes
                "connection.request" to JSONObject().put("session_id", "s1").put("connector_id", "gh").put("scopes", "repo"),
                "connection.request" to
                    JSONObject()
                        .put("session_id", "s1")
                        .put("connector_id", "gh")
                        .put("scopes", JSONArray().put("repo").put(123)),
                // voice.live.grant with malformed scopes
                "voice.live.grant" to JSONObject().put("session_id", "s1").put("scopes", JSONArray().put("")),
                // display.install.sudo with mismatched profile_key
                "display.install.sudo" to JSONObject().put("session_id", "").put("profile_key", "lily"),
                // tip.show with neither title nor body
                "tip.show" to JSONObject().put("session_id", "s1"),
                // plugin.request (desktop-only)
                "plugin.request" to
                    JSONObject()
                        .put("session_id", "s1")
                        .put("plugin", "demo")
                        .put("name", "ping"),
            )

        invalidFrames.forEachIndexed { idx, (method, params) ->
            socket.onMessage(
                ws,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", "srq-invalid-$idx")
                    .put("method", method)
                    .put("params", params)
                    .toString(),
            )
        }

        assertTrue(router.pendingRequests.value.isEmpty())
        assertEquals(invalidFrames.size, ws.sent.size)
        ws.sent.forEachIndexed { idx, reply ->
            assertEquals("srq-invalid-$idx", reply.getString("id"))
            assertEquals(SERVER_REQUEST_NOT_SHOWN_CODE, reply.getJSONObject("error").getInt("code"))
        }
        socket.close()
    }

    @Test
    fun voiceLiveGrantPreservesAllVoiceScopesAndConnectionRequestPreservesLongScopeList() {
        val longScopes = (1..48).map { "scope.permission.$it" }
        val voiceScopes = (1..36).map { "voice.scope.$it" }

        val conn =
            parseServerRequestPrompt(
                method = "connection.request",
                requestId = "srq-conn-long",
                params =
                    JSONObject()
                        .put("session_id", "s1")
                        .put("connector_id", "github")
                        .put("name", "GitHub")
                        .put("origin", "https://user:secret@api.github.com/oauth?token=leak#frag")
                        .put("scopes", JSONArray(longScopes)),
                profile = "rose",
                accountIdentity = "acct-1",
                connectionGeneration = 1L,
                nowMs = 1_000L,
            ) as ServerRequestPrompt.ConnectionRequest
        assertEquals(longScopes, conn.scopes)
        assertEquals("https://api.github.com", conn.targetUrl)
        assertFalse(conn.toString().contains("secret"))
        assertFalse(conn.toString().contains("leak"))

        val voice =
            parseServerRequestPrompt(
                method = "voice.live.grant",
                requestId = "srq-voice-scopes",
                params =
                    JSONObject()
                        .put("session_id", "s1")
                        .put("scopes", JSONArray(voiceScopes))
                        .put("capabilities", JSONArray(listOf("audio.in", "audio.out")))
                        .put("provider", "gemini")
                        .put("ttl_seconds", 600),
                profile = "rose",
                accountIdentity = "acct-1",
                connectionGeneration = 1L,
                nowMs = 1_000L,
            ) as ServerRequestPrompt.VoiceLiveGrant
        assertEquals("", voice.engine)
        assertEquals(voiceScopes, voice.scopes)
        assertEquals(listOf("audio.in", "audio.out"), voice.capabilities)
        assertTrue(voice.details.any { it.label == "提供方" && it.value == "gemini" })
        assertTrue(voice.details.any { it.label == "有效时长" && it.value == "600 秒" })
    }

    @Test
    fun everyDeclaredVoicePermissionIsValidatedAndAllDistinctEntriesAreShown() {
        val params =
            JSONObject()
                .put("session_id", "s1")
                .put("scopes", JSONArray().put("one"))
                .put("voice_scopes", JSONArray().put("two").put("one"))
                .put("permissions", JSONArray().put("three"))
                .put("capabilities", JSONArray().put("audio"))
        val prompt = request("voice.live.grant", params) as ServerRequestPrompt.VoiceLiveGrant
        assertEquals(listOf("one", "two", "three"), prompt.scopes)
        assertEquals(listOf("audio"), prompt.capabilities)
        for (bad in listOf("four", JSONArray().put(7), JSONArray().put(""), JSONArray().put("wrong\nname"))) {
            assertNull(request("voice.live.grant", params.put("permissions", bad)))
        }
        assertNull(request("connection.request", params.put("connector_id", "example")))
    }

    @Test
    fun completeChoicesAndLongCommandsAreNotProjectedToAnUnmarkedPrefix() {
        val options = JSONArray()
        repeat(90) { options.put(JSONObject().put("id", "id-$it").put("label", "choice-$it")) }
        val card = JSONObject().put("options", options)
        val prompt = setupRequest("layout", card)
        assertEquals(90, prompt.options.size)
        assertEquals(
            "id-89",
            prompt
                .answer(setOf("id-89"))
                ?.payload
                ?.getJSONObject("answer")
                ?.getString("layout"),
        )
        options.put(JSONObject().put("id", "id-89").put("label", "other"))
        assertNull(request("setup_beat", JSONObject().put("beat", "layout").put("card", card)))
        val command = "check ".repeat(340) + "终点😀"
        assertEquals(command, (request("sudo", JSONObject().put("command", command)) as ServerRequestPrompt.Sudo).command)
    }

    @Test
    fun unparseableOriginsNeverFallBackToCredentialBearingInput() {
        assertEquals("example.com", sanitizeDisplayOrigin("name:password@example.com/private?secret=hidden#code"))
        assertEquals("https://example.com:8800", sanitizeDisplayOrigin("https://name:pass@example.com:8800/path?q=a"))
        for (origin in listOf("https://me:pw@bad host/?token=abc", "https://me:pw@", "file:///tmp/key")) {
            assertTrue(sanitizeDisplayOrigin(origin).isEmpty())
            assertNull(request("vault.save_login", JSONObject().put("origin", origin).put("site", "example.com")))
        }
    }

    @Test
    fun secretsAndOriginCredentialsNeverLeakIntoToStringMetadataOrDeliveryNotices() {
        val secretPrompt =
            parseServerRequestPrompt(
                method = "secret",
                requestId = "srq-sec-meta",
                params =
                    JSONObject()
                        .put("session_id", "s1")
                        .put("env_var", "OPENAI_API_KEY")
                        .put("prompt", "Enter key")
                        .put(
                            "metadata",
                            JSONObject()
                                .put("service", "OpenAI")
                                .put("value", "sk-should-never-show")
                                .put("token", "tok-hidden"),
                        ),
                profile = "rose",
                accountIdentity = "acct-1",
                connectionGeneration = 1L,
                nowMs = 1_000L,
            ) as ServerRequestPrompt.Secret
        assertEquals(listOf(ServerRequestReviewFact("服务", "OpenAI")), secretPrompt.details)
        assertFalse(secretPrompt.toString().contains("sk-should-never-show"))
        assertFalse(secretPrompt.toString().contains("tok-hidden"))

        val saveLogin =
            parseServerRequestPrompt(
                method = "vault.save_login",
                requestId = "srq-save-clean",
                params =
                    JSONObject()
                        .put("session_id", "s1")
                        .put("origin", "https://alice:topsecret@auth.example.com:8443/login?code=999")
                        .put("site", "auth.example.com"),
                profile = "rose",
                accountIdentity = "acct-1",
                connectionGeneration = 1L,
                nowMs = 1_000L,
            ) as ServerRequestPrompt.VaultSaveLogin
        assertEquals("https://auth.example.com:8443", saveLogin.origin)
        assertFalse(saveLogin.origin.contains("topsecret"))
        assertFalse(saveLogin.origin.contains("999"))
        assertFalse(ServerRequestReply.saveLogin("alice", "pw-secret").toString().contains("pw-secret"))
    }
}
