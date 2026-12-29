package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class Phase3AConcurrencyTest {
    @Test
    fun quickReplyTimeoutBoundsHangingSenderWithoutReplay() =
        runTest {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val issuer = QuickReplyNonceStore(prefs = prefs)
            val nonce = issuer.issue("acct-A", "https://srv.example.com/", "rose", "sess-1")
            val target = QuickReplyTarget("acct-A", "https://srv.example.com/", "rose", "sess-1", nonce, "tag-1", 42)
            val scope = QuickReplyActiveScope("acct-A", "https://srv.example.com/", true, setOf("rose"))
            val calls = AtomicInteger(0)

            val outcome =
                processNotificationQuickReply(
                    target = target,
                    rawReplyText = "hello",
                    nonceStore = QuickReplyNonceStore(prefs = prefs),
                    activeScopeProvider = { scope },
                    sender = { _, _, _ ->
                        calls.incrementAndGet()
                        awaitCancellation()
                    },
                    timeoutMs = 150L,
                )

            assertTrue(outcome is QuickReplyOutcome.Failed)
            assertTrue((outcome as QuickReplyOutcome.Failed).reason.contains("超时"))
            assertEquals(1, calls.get())

            // Nonce was consumed before dispatch and must never replay after timeout.
            val replay =
                processNotificationQuickReply(
                    target = target,
                    rawReplyText = "hello again",
                    nonceStore = QuickReplyNonceStore(prefs = prefs),
                    activeScopeProvider = { scope },
                    sender = { _, _, _ -> calls.incrementAndGet() },
                    timeoutMs = 150L,
                )
            assertTrue(replay is QuickReplyOutcome.Rejected)
            assertEquals(1, calls.get())
        }

    @Test
    fun workspaceReadCacheCancellationDoesNotInvokeOnFailure() =
        runTest {
            val cache = WorkspaceReadCache(ChatReadingPositionStoreTest.InMemoryReadingPrefs()) { 1_000L }
            val failedCallbacks = AtomicInteger(0)
            val started = CompletableDeferred<Unit>()
            val job =
                launch {
                    cache.read(
                        key = "k1",
                        force = true,
                        onFailure = { failedCallbacks.incrementAndGet() },
                        fetch = {
                            started.complete(Unit)
                            awaitCancellation()
                        },
                    )
                }
            started.await()
            job.cancel(CancellationException("user left"))
            job.join()
            assertEquals(0, failedCallbacks.get())

            val startedInvalidated = CompletableDeferred<Unit>()
            val job2 =
                launch {
                    try {
                        cache.read(
                            key = "k2",
                            force = true,
                            onFailure = { failedCallbacks.incrementAndGet() },
                            fetch = {
                                startedInvalidated.complete(Unit)
                                awaitCancellation()
                            },
                        )
                    } catch (_: CancellationException) {
                        // Expected on cache invalidation.
                    }
                }
            startedInvalidated.await()
            runCurrent()
            assertTrue(cache.clearOffline())
            job2.join()
            assertEquals(0, failedCallbacks.get())
        }

    @Test
    fun localProjectOriginConcurrentMountAndUnmountKeepsLiveMountReachable() {
        val tempRoot = Files.createTempDirectory("hermes-preview-race-").toFile()
        val origin = LocalProjectOrigin()
        val executor = Executors.newFixedThreadPool(4)
        try {
            File(tempRoot, "index.html").writeText("<html><body>ok</body></html>")
            val survivor = origin.mount(tempRoot)
            val start = CountDownLatch(1)
            val errors = AtomicInteger(0)
            val futures =
                (1..40).map {
                    executor.submit {
                        try {
                            start.await()
                            val temp = origin.mount(tempRoot)
                            origin.unmount(temp.mountId)
                        } catch (_: Throwable) {
                            errors.incrementAndGet()
                        }
                    }
                }
            start.countDown()
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
            assertEquals(0, errors.get())
            assertTrue(origin.port > 0)

            val conn = (URL(survivor.entryUrl).openConnection() as HttpURLConnection)
            try {
                conn.connectTimeout = 3_000
                conn.readTimeout = 3_000
                assertEquals(200, conn.responseCode)
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                assertTrue(body.contains("ok"))
            } finally {
                conn.disconnect()
            }
            origin.unmount(survivor.mountId)
            assertFalse(origin.port > 0)
        } finally {
            origin.stop()
            executor.shutdownNow()
            tempRoot.deleteRecursively()
        }
    }

    private fun quickReplyFixture(
        api: Api,
        profile: String = "rose",
        sessionId: String = "sess-1",
    ): Triple<QuickReplyNonceStore, QuickReplyTarget, QuickReplyActiveScope> {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val store = QuickReplyNonceStore(prefs = prefs)
        val accountHash = externalHandoffAccountHash("acct-A")
        val origin = api.origin.toString()
        val nonce = store.issue(accountHash, origin, profile, sessionId)
        val target = QuickReplyTarget(accountHash, origin, profile, sessionId, nonce, "tag-1", 42)
        val scope = QuickReplyActiveScope(accountHash, origin, true, setOf(profile))
        return Triple(QuickReplyNonceStore(prefs = prefs), target, scope)
    }

    private fun authorityPeer(
        methods: CopyOnWriteArrayList<String>,
        submitted: CopyOnWriteArrayList<JSONObject>,
        onResume: (WebSocket, JSONObject) -> Unit = { ws, req ->
            ws.send(
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", req.get("id"))
                    .put(
                        "result",
                        JSONObject()
                            .put("session_id", "sess-1")
                            .put("stored_session_id", "sess-1")
                            .put("replay_epoch", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
                            .put("last_sequence", 1),
                    ).toString(),
            )
        },
        onSubmit: (WebSocket, JSONObject) -> Unit = { ws, req ->
            val params = req.getJSONObject("params")
            ws.send(
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", req.get("id"))
                    .put(
                        "result",
                        JSONObject()
                            .put("status", "admitted")
                            .put("admission_id", "adm-1")
                            .put("submission_id", params.getString("submission_id"))
                            .put("replay_epoch", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
                            .put("profile", params.getString("profile"))
                            .put("ref", JSONObject().put("session_id", params.getString("session_id"))),
                    ).toString(),
            )
        },
    ): WebSocketListener =
        object : WebSocketListener() {
            override fun onOpen(
                webSocket: WebSocket,
                response: Response,
            ) {
                webSocket.send(
                    """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""",
                )
            }

            override fun onMessage(
                webSocket: WebSocket,
                text: String,
            ) {
                val req = JSONObject(text)
                val method = req.optString("method")
                methods += method
                when (method) {
                    "client.hello", "client.capabilities" ->
                        webSocket.send(
                            JSONObject()
                                .put("jsonrpc", "2.0")
                                .put("id", req.get("id"))
                                .put("result", JSONObject())
                                .toString(),
                        )
                    "session.resume" -> onResume(webSocket, req)
                    "prompt.submit" -> {
                        submitted += req.getJSONObject("params")
                        onSubmit(webSocket, req)
                    }
                    else ->
                        webSocket.send(
                            JSONObject()
                                .put("jsonrpc", "2.0")
                                .put("id", req.get("id"))
                                .put("error", JSONObject().put("code", -32601).put("message", "unexpected:$method"))
                                .toString(),
                        )
                }
            }

            override fun onClosing(
                webSocket: WebSocket,
                code: Int,
                reason: String,
            ) {
                webSocket.close(code, null)
            }
        }

    @Test(timeout = 15_000L)
    fun productionQuickReplySubmitsOnceToBoundOriginalSessionWithoutCreatingNewSession() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val methods = CopyOnWriteArrayList<String>()
                val submitted = CopyOnWriteArrayList<JSONObject>()
                server.enqueue(MockResponse().setBody("""{"ticket":"fixture","ttl_seconds":30}"""))
                server.enqueue(
                    MockResponse()
                        .setHeader(WS_PROTOCOL_HEADER, GATEWAY_PROTOCOL)
                        .withWebSocketUpgrade(authorityPeer(methods, submitted)),
                )
                val (nonceStore, target, scope) = quickReplyFixture(api)
                val draftStore = ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
                val dispatched = AtomicBoolean(false)
                val outcome =
                    processNotificationQuickReply(
                        target = target,
                        rawReplyText = "收到，马上处理",
                        nonceStore = nonceStore,
                        activeScopeProvider = { scope },
                        sender = { profile, sessionId, text ->
                            submitNativeQuickReply(
                                gateway = api.nativeGateway,
                                expectedAuthentication = api.nativeGateway.authenticationGeneration,
                                profile = profile,
                                sessionId = sessionId,
                                text = text,
                                verifyAuthorized = {},
                                onSubmitDispatched = { dispatched.set(true) },
                            )
                        },
                        wasSubmitDispatched = dispatched::get,
                        onPreserveUnsentText = { preserveQuickReplyDraft(draftStore, target.profile, target.sessionId, it) },
                    )

                assertEquals(QuickReplyOutcome.Sent("rose", "sess-1"), outcome)
                assertTrue(dispatched.get())
                assertEquals(0, methods.count { it == "session.create" })
                assertEquals(1, methods.count { it == "session.resume" })
                assertEquals(1, submitted.size)
                assertEquals("rose", submitted.single().getString("profile"))
                assertEquals("sess-1", submitted.single().getString("session_id"))
                assertEquals("收到，马上处理", submitted.single().getString("text"))
                assertEquals("", draftStore.read(localSessionSlot("rose", "sess-1", false)))
            }
        }

    @Test(timeout = 15_000L)
    fun productionQuickReplySendsZeroFramesWhenAuthorizationRevokedBeforeSubmit() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val methods = CopyOnWriteArrayList<String>()
                val submitted = CopyOnWriteArrayList<JSONObject>()
                val authorized = AtomicBoolean(true)
                server.enqueue(MockResponse().setBody("""{"ticket":"fixture","ttl_seconds":30}"""))
                server.enqueue(
                    MockResponse()
                        .setHeader(WS_PROTOCOL_HEADER, GATEWAY_PROTOCOL)
                        .withWebSocketUpgrade(
                            authorityPeer(
                                methods,
                                submitted,
                                onResume = { ws, req ->
                                    authorized.set(false)
                                    ws.send(
                                        JSONObject()
                                            .put("jsonrpc", "2.0")
                                            .put("id", req.get("id"))
                                            .put(
                                                "result",
                                                JSONObject()
                                                    .put("session_id", "sess-1")
                                                    .put("stored_session_id", "sess-1")
                                                    .put("replay_epoch", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
                                                    .put("last_sequence", 1),
                                            ).toString(),
                                    )
                                },
                            ),
                        ),
                )
                val (nonceStore, target, scope) = quickReplyFixture(api)
                val draftStore = ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
                val dispatched = AtomicBoolean(false)
                val outcome =
                    processNotificationQuickReply(
                        target = target,
                        rawReplyText = "撤权后不应发送",
                        nonceStore = nonceStore,
                        activeScopeProvider = { scope },
                        sender = { profile, sessionId, text ->
                            submitNativeQuickReply(
                                gateway = api.nativeGateway,
                                expectedAuthentication = api.nativeGateway.authenticationGeneration,
                                profile = profile,
                                sessionId = sessionId,
                                text = text,
                                verifyAuthorized = {
                                    if (!authorized.get()) throw QuickReplyRejectedException("已撤权")
                                },
                                onSubmitDispatched = { dispatched.set(true) },
                            )
                        },
                        wasSubmitDispatched = dispatched::get,
                        onPreserveUnsentText = { preserveQuickReplyDraft(draftStore, target.profile, target.sessionId, it) },
                    )

                assertTrue(outcome is QuickReplyOutcome.Rejected)
                assertFalse(dispatched.get())
                assertEquals(0, submitted.size)
                assertEquals("", draftStore.read(localSessionSlot("rose", "sess-1", false)))
                assertFalse(
                    NativeWorkspaceAccess
                        .Profile("rose")
                        .allows("prompt.submit", JSONObject().put("session_id", "sess-1").put("text", "hi")),
                )
            }
        }

    @Test(timeout = 15_000L)
    fun productionQuickReplyPreSendTimeoutPreservesOriginalTextInBoundSessionDraft() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val methods = CopyOnWriteArrayList<String>()
                val submitted = CopyOnWriteArrayList<JSONObject>()
                server.enqueue(MockResponse().setBody("""{"ticket":"fixture","ttl_seconds":30}"""))
                server.enqueue(
                    MockResponse()
                        .setHeader(WS_PROTOCOL_HEADER, GATEWAY_PROTOCOL)
                        .withWebSocketUpgrade(
                            authorityPeer(
                                methods,
                                submitted,
                                onResume = { _, _ ->
                                    // Stall before submit
                                },
                            ),
                        ),
                )
                val (nonceStore, target, scope) = quickReplyFixture(api)
                val draftStore = ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
                val dispatched = AtomicBoolean(false)
                val outcome =
                    processNotificationQuickReply(
                        target = target,
                        rawReplyText = "超时保留的原文",
                        nonceStore = nonceStore,
                        activeScopeProvider = { scope },
                        sender = { profile, sessionId, text ->
                            submitNativeQuickReply(
                                gateway = api.nativeGateway,
                                expectedAuthentication = api.nativeGateway.authenticationGeneration,
                                profile = profile,
                                sessionId = sessionId,
                                text = text,
                                verifyAuthorized = {},
                                onSubmitDispatched = { dispatched.set(true) },
                            )
                        },
                        timeoutMs = 200L,
                        wasSubmitDispatched = dispatched::get,
                        onPreserveUnsentText = { preserveQuickReplyDraft(draftStore, target.profile, target.sessionId, it) },
                    )

                assertTrue(outcome is QuickReplyOutcome.Failed)
                assertTrue((outcome as QuickReplyOutcome.Failed).reason.contains("原文已保留"))
                assertFalse(dispatched.get())
                assertEquals(0, submitted.size)
                val slot = localSessionSlot("rose", "sess-1", false)
                assertTrue(draftStore.absorbExternalDrafts(slot))
                assertEquals("超时保留的原文", draftStore.read(slot))

                // When an existing draft is already in the slot, never overwrite it; hold unsent text paused for review.
                val existingPrefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
                val occupiedStore = ComposerDraftStore(existingPrefs)
                assertTrue(occupiedStore.save(slot, ComposerQueue(), "已有草稿", emptyList()))
                assertTrue(preserveQuickReplyDraft(occupiedStore, "rose", "sess-1", "另一条快回"))
                assertTrue(occupiedStore.absorbExternalDrafts(slot))
                assertEquals("已有草稿", occupiedStore.read(slot))
                val heldQueue = occupiedStore.readQueue(slot)
                assertTrue(heldQueue.paused)
                assertEquals(1, heldQueue.entries.size)
                assertEquals("另一条快回", heldQueue.entries.single().text)
                assertTrue(heldQueue.entries.single().draftOnly)
            }
        }

    @Test
    fun foregroundOpenSessionInputAndAttachmentNeverClobberPreservedQuickReplyOnReopen() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val foregroundStore = ComposerDraftStore(prefs)
        val backgroundStore = ComposerDraftStore(prefs)
        val slot = localSessionSlot("rose", "sess-1", false)
        val session =
            SessionState("fg-1").apply {
                sessionId = "sess-1"
                botProfile = "rose"
            }
        session.bindDraft(foregroundStore, slot)

        // Background quick reply times out and stores under the disjoint external key while foreground is open and empty.
        assertTrue(preserveQuickReplyDraft(backgroundStore, "rose", "sess-1", "快回原文"))

        // Foreground continues typing and attaching files from its stale empty in-memory state.
        session.input = "前台新输入"
        assertTrue(
            session.addDraftAttachments(
                listOf(ComposerAttachment("att-1", "pic.png", "image/png", 123L)),
            ),
        )

        val reopened =
            SessionState("reopen-1").apply {
                sessionId = "sess-1"
                botProfile = "rose"
            }
        reopened.bindDraft(ComposerDraftStore(prefs), slot)
        assertEquals("前台新输入", reopened.input)
        assertEquals(listOf("att-1"), reopened.draftAttachments.map { it.id })
        assertTrue(reopened.queue.paused)
        assertTrue(reopened.queue.entries.any { it.text == "快回原文" && it.draftOnly })

        // Verify an existing paused review queue item also survives alongside a newly preserved quick reply.
        val prefs2 = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val fg2 = ComposerDraftStore(prefs2)
        val existingReview = QueuedPrompt(id = "old-review-1", text = "旧待核对", draftOnly = true, separateDraft = true)
        assertTrue(fg2.save(slot, ComposerQueue().holdForReview(existingReview), "旧正文", emptyList()))
        val s2 =
            SessionState("fg-2").apply {
                sessionId = "sess-1"
                botProfile = "rose"
            }
        s2.bindDraft(fg2, slot)
        assertTrue(preserveQuickReplyDraft(ComposerDraftStore(prefs2), "rose", "sess-1", "第二条快回"))
        s2.input = "续写正文"

        val reopened2 =
            SessionState("reopen-2").apply {
                sessionId = "sess-1"
                botProfile = "rose"
            }
        reopened2.bindDraft(ComposerDraftStore(prefs2), slot)
        assertEquals("续写正文", reopened2.input)
        assertTrue(reopened2.queue.paused)
        assertTrue(reopened2.queue.entries.any { it.text == "旧待核对" && it.draftOnly })
        assertTrue(reopened2.queue.entries.any { it.text == "第二条快回" && it.draftOnly })
    }

    @Test(timeout = 15_000L)
    fun productionQuickReplyPostSubmitAmbiguousOutcomeNeverAutoResends() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val methods = CopyOnWriteArrayList<String>()
                val submitted = CopyOnWriteArrayList<JSONObject>()
                server.enqueue(MockResponse().setBody("""{"ticket":"fixture","ttl_seconds":30}"""))
                server.enqueue(
                    MockResponse()
                        .setHeader(WS_PROTOCOL_HEADER, GATEWAY_PROTOCOL)
                        .withWebSocketUpgrade(
                            authorityPeer(
                                methods,
                                submitted,
                                onSubmit = { _, _ ->
                                    // Ambiguous: stall after wire send
                                },
                            ),
                        ),
                )
                val (nonceStore, target, scope) = quickReplyFixture(api)
                val draftStore = ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
                val dispatched = AtomicBoolean(false)
                val outcome =
                    processNotificationQuickReply(
                        target = target,
                        rawReplyText = "提交后超时",
                        nonceStore = nonceStore,
                        activeScopeProvider = { scope },
                        sender = { profile, sessionId, text ->
                            submitNativeQuickReply(
                                gateway = api.nativeGateway,
                                expectedAuthentication = api.nativeGateway.authenticationGeneration,
                                profile = profile,
                                sessionId = sessionId,
                                text = text,
                                verifyAuthorized = {},
                                onSubmitDispatched = { dispatched.set(true) },
                            )
                        },
                        timeoutMs = 250L,
                        wasSubmitDispatched = dispatched::get,
                        onPreserveUnsentText = { preserveQuickReplyDraft(draftStore, target.profile, target.sessionId, it) },
                    )

                assertTrue(dispatched.get())
                assertTrue(outcome is QuickReplyOutcome.Failed)
                assertTrue((outcome as QuickReplyOutcome.Failed).reason.contains("不会自动重发"))
                assertEquals(1, submitted.size)
                assertEquals("", draftStore.read(localSessionSlot("rose", "sess-1", false)))

                val replay =
                    processNotificationQuickReply(
                        target = target,
                        rawReplyText = "提交后超时",
                        nonceStore = nonceStore,
                        activeScopeProvider = { scope },
                        sender = { _, _, _ -> error("must never replay") },
                        timeoutMs = 250L,
                    )
                assertTrue(replay is QuickReplyOutcome.Rejected)
                assertEquals(1, submitted.size)
            }

            withDashboardTestApi { server, api ->
                val methods = CopyOnWriteArrayList<String>()
                val submitted = CopyOnWriteArrayList<JSONObject>()
                server.enqueue(MockResponse().setBody("""{"ticket":"fixture","ttl_seconds":30}"""))
                server.enqueue(
                    MockResponse()
                        .setHeader(WS_PROTOCOL_HEADER, GATEWAY_PROTOCOL)
                        .withWebSocketUpgrade(
                            authorityPeer(
                                methods,
                                submitted,
                                onSubmit = { ws, req ->
                                    ws.send(
                                        JSONObject()
                                            .put("jsonrpc", "2.0")
                                            .put("id", req.get("id"))
                                            .put("result", JSONObject().put("status", "unknown"))
                                            .toString(),
                                    )
                                },
                            ),
                        ),
                )
                val (nonceStore, target, scope) = quickReplyFixture(api)
                val dispatched = AtomicBoolean(false)
                val outcome =
                    processNotificationQuickReply(
                        target = target,
                        rawReplyText = "回执不明",
                        nonceStore = nonceStore,
                        activeScopeProvider = { scope },
                        sender = { profile, sessionId, text ->
                            submitNativeQuickReply(
                                gateway = api.nativeGateway,
                                expectedAuthentication = api.nativeGateway.authenticationGeneration,
                                profile = profile,
                                sessionId = sessionId,
                                text = text,
                                verifyAuthorized = {},
                                onSubmitDispatched = { dispatched.set(true) },
                            )
                        },
                        wasSubmitDispatched = dispatched::get,
                    )

                assertTrue(dispatched.get())
                assertTrue(outcome is QuickReplyOutcome.Failed)
                assertTrue((outcome as QuickReplyOutcome.Failed).reason.contains("不会自动重发"))
                assertEquals(1, submitted.size)
            }
        }

    @Test
    fun quickReplyPreAuthTimeoutDoesNotPreserveDraft() =
        runTest {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val issuer = QuickReplyNonceStore(prefs = prefs)
            val nonce = issuer.issue("acct-A", "https://srv.example.com/", "rose", "sess-1")
            val target = QuickReplyTarget("acct-A", "https://srv.example.com/", "rose", "sess-1", nonce, "tag-1", 42)
            val preserveCalls = AtomicInteger(0)

            val outcome =
                processNotificationQuickReply(
                    target = target,
                    rawReplyText = "未完成鉴权的文本",
                    nonceStore = QuickReplyNonceStore(prefs = prefs),
                    activeScopeProvider = { awaitCancellation() },
                    sender = { _, _, _ -> error("must never dispatch") },
                    timeoutMs = 150L,
                    onPreserveUnsentText = {
                        preserveCalls.incrementAndGet()
                        true
                    },
                )

            assertTrue(outcome is QuickReplyOutcome.Failed)
            assertEquals(0, preserveCalls.get())
        }

    private fun testDashboardAccount(
        api: Api,
        userId: String = "u1",
    ): DashboardAccount {
        val scope = AccountStorageScope.forAccount(api.origin, NativeAccountIdentity(userId, "local"))
        return DashboardAccount(api, scope, userId)
    }

    private fun productionQuickReplyTarget(
        account: DashboardAccount,
        profile: String = "rose",
        sessionId: String = "sess-1",
    ): Pair<QuickReplyNonceStore, QuickReplyTarget> {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val store = QuickReplyNonceStore(prefs = prefs)
        val accountHash = externalHandoffAccountHash(account.storage.identity)
        val origin = account.api.origin.toString()
        val nonce = store.issue(accountHash, origin, profile, sessionId)
        val target = QuickReplyTarget(accountHash, origin, profile, sessionId, nonce, "tag-1", 42)
        return QuickReplyNonceStore(prefs = prefs) to target
    }

    private fun enqueueDirectoryResponses(
        server: okhttp3.mockwebserver.MockWebServer,
        profile: String = "rose",
    ) {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.startsWith("/api/profiles/active") ->
                            MockResponse().setBody("""{"current":"$profile","active":"$profile"}""")
                        path.startsWith("/api/profiles") ->
                            MockResponse().setBody("""{"profiles":[{"name":"$profile"}]}""")
                        else -> MockResponse().setResponseCode(404).setBody("""{"detail":"not found"}""")
                    }
                }
            }
    }

    private fun configureWsAndDirectoryDispatcher(
        server: okhttp3.mockwebserver.MockWebServer,
        profile: String,
        listener: WebSocketListener,
    ) {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.startsWith("/api/profiles/active") ->
                            MockResponse().setBody("""{"current":"$profile","active":"$profile"}""")
                        path.startsWith("/api/profiles") ->
                            MockResponse().setBody("""{"profiles":[{"name":"$profile"}]}""")
                        path.startsWith("/api/auth/ws-ticket") ->
                            MockResponse().setBody("""{"ticket":"fixture","ttl_seconds":30}""")
                        path.startsWith("/api/ws") ->
                            MockResponse()
                                .setHeader(WS_PROTOCOL_HEADER, GATEWAY_PROTOCOL)
                                .withWebSocketUpgrade(listener)
                        else -> MockResponse().setResponseCode(404).setBody("""{"detail":"not found"}""")
                    }
                }
            }
    }

    @Test(timeout = 15_000L)
    fun productionGuardPreservesDraftWhenWebSocketSendReturnsFalseAfterBeforeSend() =
        runBlocking {
            withDashboardTestApi { server, api ->
                enqueueDirectoryResponses(server, "rose")
                val account = testDashboardAccount(api)
                val (nonceStore, target) = productionQuickReplyTarget(account)
                val draftStore = ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
                val activeAccount = AtomicReference<DashboardAccount?>(account)
                val beforeSendObserved = AtomicBoolean(false)
                val sendFalseReturned = AtomicBoolean(false)
                val socket =
                    NativeGatewaySocket(
                        rpcTimeoutMillis = 5_000L,
                        profile = "rose",
                        accountIdentity = account.storage.identity,
                    )
                val fakeWebSocket =
                    object : WebSocket {
                        private val handshakeRequest = Request.Builder().url("https://localhost/api/ws").build()

                        override fun request(): Request = handshakeRequest

                        override fun queueSize(): Long = 0L

                        override fun send(bytes: ByteString): Boolean = false

                        override fun close(
                            code: Int,
                            reason: String?,
                        ): Boolean = true

                        override fun cancel() = Unit

                        override fun send(text: String): Boolean {
                            val req = JSONObject(text)
                            val method = req.optString("method")
                            if (method == "session.resume") {
                                socket.onMessage(
                                    this,
                                    JSONObject()
                                        .put("jsonrpc", "2.0")
                                        .put("id", req.get("id"))
                                        .put(
                                            "result",
                                            JSONObject()
                                                .put("session_id", "sess-1")
                                                .put("stored_session_id", "sess-1")
                                                .put("replay_epoch", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
                                                .put("last_sequence", 1),
                                        ).toString(),
                                )
                                return true
                            }
                            if (method == "prompt.submit") {
                                sendFalseReturned.set(true)
                                return false
                            }
                            return false
                        }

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
                                """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""",
                            )
                        }
                    }

                val outcome =
                    executeQuickReplyRequest(
                        target = target,
                        rawReplyText = "发送失败应保留",
                        nonceStore = nonceStore,
                        currentAccount = activeAccount::get,
                        draftStoreFactory = { draftStore },
                        connectionOpener = { _, _, _ ->
                            fakeWebSocket.openReady()
                            socket.acquire(receivePrompts = true)
                        },
                        onSubmitDispatchedProbe = { beforeSendObserved.set(true) },
                    )

                assertTrue(beforeSendObserved.get())
                assertTrue(sendFalseReturned.get())
                assertTrue(outcome is QuickReplyOutcome.Failed)
                assertTrue((outcome as QuickReplyOutcome.Failed).reason.contains("原文已保留"))
                val slot = localSessionSlot("rose", "sess-1", false)
                assertTrue(draftStore.absorbExternalDrafts(slot))
                assertEquals("发送失败应保留", draftStore.read(slot))

                val replay =
                    executeQuickReplyRequest(
                        target = target,
                        rawReplyText = "发送失败应保留",
                        nonceStore = nonceStore,
                        currentAccount = activeAccount::get,
                        draftStoreFactory = { draftStore },
                        connectionOpener = { _, _, _ -> error("must never replay") },
                    )
                assertTrue(replay is QuickReplyOutcome.Rejected)
            }
        }

    @Test(timeout = 15_000L)
    fun productionGuardPreservesDraftOnExplicitRpcRejectionAndBlocksOnAuthOrAmbiguousRpc() =
        runBlocking {
            // Case A: explicit non-auth non-ambiguous business rejection (session_busy) preserves recoverable draft.
            withDashboardTestApi { server, api ->
                val methods = CopyOnWriteArrayList<String>()
                val submitted = CopyOnWriteArrayList<JSONObject>()
                val beforeSendObserved = AtomicBoolean(false)
                configureWsAndDirectoryDispatcher(
                    server,
                    "rose",
                    authorityPeer(
                        methods,
                        submitted,
                        onSubmit = { ws, req ->
                            ws.send(
                                JSONObject()
                                    .put("jsonrpc", "2.0")
                                    .put("id", req.get("id"))
                                    .put(
                                        "error",
                                        JSONObject()
                                            .put("code", -32000)
                                            .put("message", "busy")
                                            .put("data", JSONObject().put("reason", "session_busy")),
                                    ).toString(),
                            )
                        },
                    ),
                )
                val account = testDashboardAccount(api)
                val (nonceStore, target) = productionQuickReplyTarget(account)
                val draftStore = ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
                val outcome =
                    executeQuickReplyRequest(
                        target = target,
                        rawReplyText = "业务拒绝原文",
                        nonceStore = nonceStore,
                        currentAccount = { account },
                        draftStoreFactory = { draftStore },
                        onSubmitDispatchedProbe = { beforeSendObserved.set(true) },
                    )
                assertTrue(beforeSendObserved.get())
                assertTrue(outcome is QuickReplyOutcome.Failed)
                assertTrue((outcome as QuickReplyOutcome.Failed).reason.contains("原文已保留"))
                val slot = localSessionSlot("rose", "sess-1", false)
                assertTrue(draftStore.absorbExternalDrafts(slot))
                assertEquals("业务拒绝原文", draftStore.read(slot))
            }

            // Case B: permission_denied (4003) rejects without preserving any draft.
            withDashboardTestApi { server, api ->
                val methods = CopyOnWriteArrayList<String>()
                val submitted = CopyOnWriteArrayList<JSONObject>()
                configureWsAndDirectoryDispatcher(
                    server,
                    "rose",
                    authorityPeer(
                        methods,
                        submitted,
                        onSubmit = { ws, req ->
                            ws.send(
                                JSONObject()
                                    .put("jsonrpc", "2.0")
                                    .put("id", req.get("id"))
                                    .put(
                                        "error",
                                        JSONObject()
                                            .put("code", 4003)
                                            .put("message", "denied")
                                            .put("data", JSONObject().put("reason", "permission_denied")),
                                    ).toString(),
                            )
                        },
                    ),
                )
                val account = testDashboardAccount(api)
                val (nonceStore, target) = productionQuickReplyTarget(account)
                val draftStore = ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
                val outcome =
                    executeQuickReplyRequest(
                        target = target,
                        rawReplyText = "越权不应保留",
                        nonceStore = nonceStore,
                        currentAccount = { account },
                        draftStoreFactory = { draftStore },
                    )
                assertTrue(outcome is QuickReplyOutcome.Rejected)
                val slot = localSessionSlot("rose", "sess-1", false)
                assertTrue(draftStore.absorbExternalDrafts(slot))
                assertEquals("", draftStore.read(slot))
                assertTrue(draftStore.readQueue(slot).entries.isEmpty())
            }

            // Case C: ambiguous server error (5001 / timeout) never preserves or auto-resends.
            withDashboardTestApi { server, api ->
                val methods = CopyOnWriteArrayList<String>()
                val submitted = CopyOnWriteArrayList<JSONObject>()
                configureWsAndDirectoryDispatcher(
                    server,
                    "rose",
                    authorityPeer(
                        methods,
                        submitted,
                        onSubmit = { ws, req ->
                            ws.send(
                                JSONObject()
                                    .put("jsonrpc", "2.0")
                                    .put("id", req.get("id"))
                                    .put(
                                        "error",
                                        JSONObject()
                                            .put("code", 5001)
                                            .put("message", "internal")
                                            .put("data", JSONObject().put("reason", "timeout")),
                                    ).toString(),
                            )
                        },
                    ),
                )
                val account = testDashboardAccount(api)
                val (nonceStore, target) = productionQuickReplyTarget(account)
                val draftStore = ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
                val outcome =
                    executeQuickReplyRequest(
                        target = target,
                        rawReplyText = "结果不明不应保留",
                        nonceStore = nonceStore,
                        currentAccount = { account },
                        draftStoreFactory = { draftStore },
                    )
                assertTrue(outcome is QuickReplyOutcome.Failed)
                assertTrue((outcome as QuickReplyOutcome.Failed).reason.contains("不会自动重发"))
                val slot = localSessionSlot("rose", "sess-1", false)
                assertTrue(draftStore.absorbExternalDrafts(slot))
                assertEquals("", draftStore.read(slot))
                assertTrue(draftStore.readQueue(slot).entries.isEmpty())
            }

            // Case D: HTTP 403 ApiException (e.g., ws-ticket denied) rejects without preserving any draft.
            withDashboardTestApi { server, api ->
                enqueueDirectoryResponses(server, "rose")
                val account = testDashboardAccount(api)
                val (nonceStore, target) = productionQuickReplyTarget(account)
                val draftStore = ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
                val outcome =
                    executeQuickReplyRequest(
                        target = target,
                        rawReplyText = "403 不应保留",
                        nonceStore = nonceStore,
                        currentAccount = { account },
                        draftStoreFactory = { draftStore },
                        connectionOpener = { _, _, _ ->
                            throw ApiException("forbidden", httpCode = 403, maybeAccepted = false)
                        },
                    )
                assertTrue(outcome is QuickReplyOutcome.Rejected)
                val slot = localSessionSlot("rose", "sess-1", false)
                assertTrue(draftStore.absorbExternalDrafts(slot))
                assertEquals("", draftStore.read(slot))
                assertTrue(draftStore.readQueue(slot).entries.isEmpty())
            }
        }

    @Test(timeout = 15_000L)
    fun productionGuardPreservesOnSecondDirectoryLookupTimeoutAndBlocksCrossAccountOrRevoked() =
        runBlocking {
            // Sub-case A: second directory lookup times out after nonce consumption while still authorized.
            withDashboardTestApi { server, api ->
                enqueueDirectoryResponses(server, "rose")
                val account = testDashboardAccount(api)
                val (nonceStore, target) = productionQuickReplyTarget(account)
                val draftStore = ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
                val lookupCount = AtomicInteger(0)
                val outcome =
                    executeQuickReplyRequest(
                        target = target,
                        rawReplyText = "二次查目录超时保留",
                        nonceStore = nonceStore,
                        currentAccount = { account },
                        draftStoreFactory = { draftStore },
                        timeoutMs = 200L,
                        scopeProviderOverride = {
                            if (lookupCount.incrementAndGet() == 1) {
                                val dir = account.api.nativeGateway.profileDirectory()
                                QuickReplyActiveScope(
                                    accountKeyHash = externalHandoffAccountHash(account.storage.identity),
                                    origin = account.api.origin.toString(),
                                    hasActiveSession = account.api.hasSession(),
                                    authorizedProfiles = dir.profiles.toSet(),
                                )
                            } else {
                                awaitCancellation()
                            }
                        },
                    )
                assertEquals(2, lookupCount.get())
                assertTrue(outcome is QuickReplyOutcome.Failed)
                assertTrue((outcome as QuickReplyOutcome.Failed).reason.contains("原文已保留"))
                val slot = localSessionSlot("rose", "sess-1", false)
                assertTrue(draftStore.absorbExternalDrafts(slot))
                assertEquals("二次查目录超时保留", draftStore.read(slot))

                val replay =
                    executeQuickReplyRequest(
                        target = target,
                        rawReplyText = "二次查目录超时保留",
                        nonceStore = nonceStore,
                        currentAccount = { account },
                        draftStoreFactory = { draftStore },
                        timeoutMs = 200L,
                        scopeProviderOverride = {
                            QuickReplyActiveScope(
                                accountKeyHash = externalHandoffAccountHash(account.storage.identity),
                                origin = account.api.origin.toString(),
                                hasActiveSession = account.api.hasSession(),
                                authorizedProfiles = setOf("rose"),
                            )
                        },
                        connectionOpener = { _, _, _ -> error("must never send after nonce consumed") },
                    )
                assertTrue(replay is QuickReplyOutcome.Rejected)
            }

            // Sub-case B: account switches while second directory lookup hangs -> zero draft in either account.
            withDashboardTestApi { server, api ->
                enqueueDirectoryResponses(server, "rose")
                val accountA = testDashboardAccount(api, "u1")
                val accountB = testDashboardAccount(api, "u2")
                val activeAccount = AtomicReference<DashboardAccount?>(accountA)
                val (nonceStore, target) = productionQuickReplyTarget(accountA)
                val draftStoreA = ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
                val draftStoreB = ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
                val lookupCount = AtomicInteger(0)
                val outcome =
                    executeQuickReplyRequest(
                        target = target,
                        rawReplyText = "切号不应保留",
                        nonceStore = nonceStore,
                        currentAccount = activeAccount::get,
                        draftStoreFactory = { acct -> if (acct === accountA) draftStoreA else draftStoreB },
                        timeoutMs = 200L,
                        scopeProviderOverride = {
                            if (lookupCount.incrementAndGet() == 1) {
                                val dir = accountA.api.nativeGateway.profileDirectory()
                                QuickReplyActiveScope(
                                    accountKeyHash = externalHandoffAccountHash(accountA.storage.identity),
                                    origin = accountA.api.origin.toString(),
                                    hasActiveSession = accountA.api.hasSession(),
                                    authorizedProfiles = dir.profiles.toSet(),
                                )
                            } else {
                                activeAccount.set(accountB)
                                awaitCancellation()
                            }
                        },
                    )
                assertTrue(outcome is QuickReplyOutcome.Failed)
                assertFalse((outcome as QuickReplyOutcome.Failed).reason.contains("原文已保留"))
                val slot = localSessionSlot("rose", "sess-1", false)
                assertTrue(draftStoreA.absorbExternalDrafts(slot))
                assertTrue(draftStoreB.absorbExternalDrafts(slot))
                assertEquals("", draftStoreA.read(slot))
                assertEquals("", draftStoreB.read(slot))
                assertTrue(draftStoreA.readQueue(slot).entries.isEmpty())
                assertTrue(draftStoreB.readQueue(slot).entries.isEmpty())
            }

            // Sub-case C: account switches right when server returns session_busy -> zero draft in either account.
            withDashboardTestApi { server, api ->
                val accountA = testDashboardAccount(api, "u1")
                val accountB = testDashboardAccount(api, "u2")
                val activeAccount = AtomicReference<DashboardAccount?>(accountA)
                val methods = CopyOnWriteArrayList<String>()
                val submitted = CopyOnWriteArrayList<JSONObject>()
                configureWsAndDirectoryDispatcher(
                    server,
                    "rose",
                    authorityPeer(
                        methods,
                        submitted,
                        onSubmit = { ws, req ->
                            activeAccount.set(accountB)
                            ws.send(
                                JSONObject()
                                    .put("jsonrpc", "2.0")
                                    .put("id", req.get("id"))
                                    .put(
                                        "error",
                                        JSONObject()
                                            .put("code", -32000)
                                            .put("message", "busy")
                                            .put("data", JSONObject().put("reason", "session_busy")),
                                    ).toString(),
                            )
                        },
                    ),
                )
                val (nonceStore, target) = productionQuickReplyTarget(accountA)
                val draftStoreA = ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
                val draftStoreB = ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
                val outcome =
                    executeQuickReplyRequest(
                        target = target,
                        rawReplyText = "拒绝时切号不应保留",
                        nonceStore = nonceStore,
                        currentAccount = activeAccount::get,
                        draftStoreFactory = { acct -> if (acct === accountA) draftStoreA else draftStoreB },
                    )
                assertTrue(outcome is QuickReplyOutcome.Failed)
                assertFalse((outcome as QuickReplyOutcome.Failed).reason.contains("原文已保留"))
                val slot = localSessionSlot("rose", "sess-1", false)
                assertTrue(draftStoreA.absorbExternalDrafts(slot))
                assertTrue(draftStoreB.absorbExternalDrafts(slot))
                assertEquals("", draftStoreA.read(slot))
                assertEquals("", draftStoreB.read(slot))
                assertTrue(draftStoreA.readQueue(slot).entries.isEmpty())
                assertTrue(draftStoreB.readQueue(slot).entries.isEmpty())
            }
        }

    @Test
    fun workspaceReadCacheSelfThrownCancellationWithActiveReadersDoesNotInvokeOnFailure() =
        runTest {
            val cache = WorkspaceReadCache(ChatReadingPositionStoreTest.InMemoryReadingPrefs()) { 1_000L }
            val failedCallbacks = AtomicInteger(0)
            val gate = CompletableDeferred<Unit>()
            val reader1 =
                launch {
                    try {
                        cache.read(
                            key = "shared-cancel",
                            force = true,
                            onFailure = { failedCallbacks.incrementAndGet() },
                            fetch = {
                                gate.await()
                                throw CancellationException("upstream cancelled")
                            },
                        )
                    } catch (_: CancellationException) {
                        // Expected propagation.
                    }
                }
            val reader2 =
                launch {
                    try {
                        cache.read(
                            key = "shared-cancel",
                            force = true,
                            onFailure = { failedCallbacks.incrementAndGet() },
                            fetch = { error("reader2 must share reader1 pending flight") },
                        )
                    } catch (_: CancellationException) {
                        // Expected propagation.
                    }
                }
            runCurrent()
            gate.complete(Unit)
            reader1.join()
            reader2.join()
            assertEquals(0, failedCallbacks.get())
        }

    @Test(timeout = 15_000L)
    fun quickReply4001PreservesOnlyExplicitUnacceptedReasonsAndBlocksUnknownOrAuth4001() =
        runBlocking {
            // Explicit unaccepted 4001 reasons (queue_full, session_busy) preserve draft under valid production guard (#1246).
            for (reason in listOf("queue_full", "session_busy")) {
                withDashboardTestApi { server, api ->
                    val methods = CopyOnWriteArrayList<String>()
                    val submitted = CopyOnWriteArrayList<JSONObject>()
                    configureWsAndDirectoryDispatcher(
                        server,
                        "rose",
                        authorityPeer(
                            methods,
                            submitted,
                            onSubmit = { ws, req ->
                                ws.send(
                                    JSONObject()
                                        .put("jsonrpc", "2.0")
                                        .put("id", req.get("id"))
                                        .put(
                                            "error",
                                            JSONObject()
                                                .put("code", 4001)
                                                .put("message", reason)
                                                .put("data", JSONObject().put("reason", reason)),
                                        ).toString(),
                                )
                            },
                        ),
                    )
                    val account = testDashboardAccount(api)
                    val (nonceStore, target) = productionQuickReplyTarget(account)
                    val draftStore = ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
                    val outcome =
                        executeQuickReplyRequest(
                            target = target,
                            rawReplyText = "保留-$reason",
                            nonceStore = nonceStore,
                            currentAccount = { account },
                            draftStoreFactory = { draftStore },
                        )
                    assertTrue("Expected Failed for $reason, got $outcome", outcome is QuickReplyOutcome.Failed)
                    assertTrue(
                        "Expected preserved notice for $reason: $outcome",
                        (outcome as QuickReplyOutcome.Failed).reason.contains("原文已保留"),
                    )
                    val slot = localSessionSlot("rose", "sess-1", false)
                    assertTrue(draftStore.absorbExternalDrafts(slot))
                    assertEquals("保留-$reason", draftStore.read(slot))
                }
            }

            // Unknown/blank 4001, uncertain (#1246), and auth-denied 4001 save zero editable draft.
            val unconfirmedReasons =
                listOf("", "custom_unknown_reason", "unauthorized", "runtime_draining", "overloaded", "admission_conflict")
            for (reason in unconfirmedReasons) {
                withDashboardTestApi { server, api ->
                    val methods = CopyOnWriteArrayList<String>()
                    val submitted = CopyOnWriteArrayList<JSONObject>()
                    configureWsAndDirectoryDispatcher(
                        server,
                        "rose",
                        authorityPeer(
                            methods,
                            submitted,
                            onSubmit = { ws, req ->
                                val errObj = JSONObject().put("code", 4001).put("message", reason.ifEmpty { "refused" })
                                if (reason.isNotEmpty()) errObj.put("data", JSONObject().put("reason", reason))
                                ws.send(
                                    JSONObject()
                                        .put("jsonrpc", "2.0")
                                        .put("id", req.get("id"))
                                        .put("error", errObj)
                                        .toString(),
                                )
                            },
                        ),
                    )
                    val account = testDashboardAccount(api)
                    val (nonceStore, target) = productionQuickReplyTarget(account)
                    val draftStore = ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
                    val outcome =
                        executeQuickReplyRequest(
                            target = target,
                            rawReplyText = "不应保留-$reason",
                            nonceStore = nonceStore,
                            currentAccount = { account },
                            draftStoreFactory = { draftStore },
                        )
                    if (reason == "unauthorized") {
                        assertTrue(outcome is QuickReplyOutcome.Rejected)
                    } else {
                        val failed = outcome as QuickReplyOutcome.Failed
                        assertFalse(failed.reason.contains("原文已保留"))
                        if (reason in setOf("runtime_draining", "overloaded", "admission_conflict")) {
                            assertTrue(failed.routeBackToSession)
                            assertTrue(failed.reason.contains("未确认"))
                        }
                    }
                    val slot = localSessionSlot("rose", "sess-1", false)
                    assertTrue(draftStore.absorbExternalDrafts(slot))
                    assertEquals("", draftStore.read(slot))
                    assertTrue(draftStore.readQueue(slot).entries.isEmpty())
                }
            }
        }
}
