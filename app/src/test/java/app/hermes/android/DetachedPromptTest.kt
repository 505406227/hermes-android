package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class DetachedPromptTest {
    private val epoch = "a".repeat(32)
    private val saved =
        DetachedPrompt(
            "default",
            "session-a",
            "sent",
            NativeCheckpoint(epoch = epoch, firstSequence = 7L, admissionId = "known", maybeAccepted = true),
        )
    private val uncertain = saved.copy(checkpoint = saved.checkpoint.copy(admissionId = ""))

    private fun row(state: String = "started") =
        JSONObject()
            .put("ref", JSONObject().put("session_id", saved.session))
            .put("admission_id", "known")
            .put("input_id", saved.submission)
            .put("status", state)

    private fun event(vararg rows: JSONObject) =
        JSONObject()
            .put("profile", saved.profile)
            .put("session_id", saved.session)
            .put("seq", 8)
            .put("replay_epoch", epoch)
            .put("type", "session.info")
            .put("payload", JSONObject().put("pending", JSONArray(rows.toList())))

    private fun page(vararg events: JSONObject) =
        JSONObject()
            .put("replay_epoch", epoch)
            .put("events", JSONArray(events.toList()))

    private fun terminal() =
        row("terminal")
            .put("execution_generation", 4)
            .put("outcome", "completed")
            .put(
                "result",
                JSONObject().put("final_response", "完整回答").put(
                    "persisted_turn",
                    JSONObject().put("user_row_id", 17).put("final_assistant_row_id", 18),
                ),
            )

    @Test fun priorAdmissionNeedsNoDiscoveryAndIsNotACompletion() =
        runBlocking {
            for ((label, phase) in listOf(
                "queued" to DetachedPhase.Queued,
                "accepted" to DetachedPhase.Accepted,
                "started" to DetachedPhase.Running,
            )) {
                var requests = 0
                val checked =
                    saved.inspect({ error("Unexpected replay") }) { admission ->
                        requests++
                        assertEquals("known", admission)
                        row(label)
                    }
                val stream = NativeTurnStream(saved.checkpoint)
                val turn = LiveTurn(saved.submission).apply { native = stream }
                assertEquals(phase, checked.phase)
                assertNull(checked.applyTo(turn, stream))
                assertEquals(1, requests)
                assertEquals(label == "queued", stream.inputQueued)
                assertEquals(phase.notice, stream.notice)
                assertEquals(NativeRecoveryAction.Reconnect, stream.recoveryAction)
                assertFalse(turn.finished)
            }
        }

    @Test fun detachedDiscoveryCanReadOnlyAnExactReplayAndReceiptOnTheSharedSocket() =
        runBlocking {
            val fixture =
                AuthoritySocketFixture { method, params ->
                    when (method) {
                        "session.events.since" -> {
                            assertEquals(epoch, params.getString("replay_epoch"))
                            assertEquals(7L, params.getLong("last_sequence"))
                            page(event(row("queued")))
                        }
                        "prompt.receipt" -> {
                            assertEquals("known", params.getString("admission_id"))
                            assertEquals(saved.session, params.getString("session_id"))
                            assertTrue(params.getBoolean("include_result"))
                            terminal()
                        }
                        else -> JSONObject()
                    }
                }
            val otherSession = fixture.attach()
            val before = fixture.frames.size
            val events = fixture.socket.acquire(false, workspace = NativeWorkspaceAccess.RequestLookup(saved.profile, saved.session))
            val receipts =
                fixture.socket.acquire(
                    false,
                    workspace = NativeWorkspaceAccess.StoredReceipt(saved.profile, saved.session, "known"),
                )
            try {
                val checked =
                    uncertain.inspect(
                        events = { params -> events.call("session.events.since", params) },
                        receipt = { admission ->
                            receipts.call(
                                "prompt.receipt",
                                JSONObject()
                                    .put("session_id", saved.session)
                                    .put("admission_id", admission)
                                    .put("include_result", true),
                            )
                        },
                    )
                assertEquals(listOf("session.events.since", "prompt.receipt"), fixture.methods.drop(before))
                assertNull(events.subscription)
                assertNull(receipts.subscription)
                assertEquals("a", otherSession.subscription?.sessionId)
                val stream = NativeTurnStream(uncertain.checkpoint)
                val turn = LiveTurn(saved.submission).apply { native = stream }
                val result = requireNotNull(checked.applyTo(turn, stream))
                assertEquals("completed", result.status)
                assertEquals(17L, result.userRowId)
                assertEquals(18L, result.assistantRowId)
                assertEquals(4L, stream.generation)
                assertEquals(
                    "完整回答",
                    turn.parts
                        .filterIsInstance<Part.Text>()
                        .single()
                        .text,
                )
            } finally {
                receipts.close()
                events.close()
                otherSession.close()
            }
        }

    @Test fun aMissingOrConflictingWitnessNeverOpensAConversationOrQueriesAnotherAdmission() =
        runBlocking {
            val replay = page(event(row()))
            val other = row().put("admission_id", "other")
            for (invalid in listOf(
                page(),
                page(event(row()).put("profile", "other")),
                page(event(row()).put("seq", "8")),
                page(event(row()).put("seq", 7)),
                page(event(row()).put("session_id", "session-b")),
                page(event(row()).put("replay_epoch", "b".repeat(32))),
                page(event(row(), row())),
                page(event(row()), event(other).put("seq", 9)),
                page(event(row().put("input_id", "other").put("text", "相同内容"))),
                page(event(row().put("submission_id", "other"))),
                page(event(row().put("accepted", false))),
                page(event(row().put("replay_epoch", "other"))),
                page(event(row().apply { getJSONObject("ref").put("replay_epoch", "other") })),
                page(event(row()).put("ref", JSONObject().put("replay_epoch", "other"))),
                page(event(row()).apply { getJSONObject("payload").put("ref", JSONObject().put("replay_epoch", "other")) }),
                page(event(row())).put("ref", JSONObject().put("replay_epoch", "other")),
                page(event(row())).put("snapshot_required", true),
                page(event(row())).put("truncated", true),
                page(event(row())).put("profile", "other"),
                page(event(row())).put("ok", "true"),
                page(event(row())).put("replay_epoch", "b".repeat(32)),
            )) {
                var requests = 0
                val result =
                    runCatching {
                        uncertain.inspect({ invalid }) {
                            requests++
                            row()
                        }
                    }
                assertTrue(result.exceptionOrNull() is NativeTurnUnconfirmed)
                assertEquals(0, requests)
            }
            assertEquals("known", uncertain.findAdmission(replay))
            val aligned = row().put("replay_epoch", epoch).apply { getJSONObject("ref").put("replay_epoch", epoch) }
            assertEquals("known", uncertain.findAdmission(page(event(aligned))))
            assertEquals("known", uncertain.findAdmission(page(event(row()), event(row()).put("seq", 9))))
        }

    @Test fun replayOwnerAliasesMustAgreeBeforeLookingUpAnAdmission() =
        runBlocking {
            for (field in listOf("profile_name", "bot_profile", "profile_id")) {
                for (layer in listOf("page", "event", "payload")) {
                    for (inRef in listOf(false, true)) {
                        val info = event(row())
                        val replay = page(info)
                        val envelope =
                            when (layer) {
                                "page" -> replay
                                "event" -> info
                                else -> info.getJSONObject("payload")
                            }
                        val owner = if (inRef) JSONObject().also { envelope.put("ref", it) } else envelope
                        owner.put(field, "another")
                        var requests = 0
                        val result =
                            runCatching {
                                uncertain.inspect({ replay }) {
                                    requests++
                                    terminal()
                                }
                            }
                        assertTrue("$field in $layer, ref=$inRef", result.exceptionOrNull() is NativeTurnUnconfirmed)
                        assertEquals(0, requests)
                        owner.put(field, saved.profile)
                        assertEquals("known", uncertain.findAdmission(replay))
                    }
                }
            }
        }

    @Test fun replayAndReceiptMustNameTheSameOpaqueOwnerWhenBothReportOne() =
        runBlocking {
            fun pending(owner: String) = row("started").apply { getJSONObject("ref").put("profile_id", owner) }

            fun completed(owner: String?) =
                terminal().apply {
                    remove("input_id") // Only the pending row carries input_id on the native gateway.
                    getJSONObject("ref").put("profile_id", owner)
                }

            val replay = page(event(pending("/fixture/a")).apply { remove("profile") })
            val changed = runCatching { uncertain.inspect({ replay }) { completed("/fixture/b") } }
            assertTrue(changed.exceptionOrNull() is NativeTurnUnconfirmed)
            val conflicting = page(event(pending("/fixture/a")), event(pending("/fixture/b")).put("seq", 9))
            assertNull(uncertain.findAdmission(conflicting))
            for (owner in listOf("/fixture/a", null)) {
                val checked = uncertain.inspect({ replay }) { completed(owner) }
                assertEquals(DetachedPhase.Terminal, checked.phase)
            }
            val named = page(event(pending("/fixture/a"))).put("profile_id", saved.profile)
            assertEquals(DetachedPhase.Terminal, uncertain.inspect({ named }) { completed("/fixture/a") }.phase)
            // A later read must not inherit an opaque id from any prior inspection.
            assertEquals(DetachedPhase.Terminal, uncertain.inspect({ page(event(row())) }) { completed("/fixture/b") }.phase)
        }

    @Test fun aChangedOwnerTurnOrGenerationCannotReceiveTheOldResult() =
        runBlocking {
            for (invalid in listOf(
                terminal().put("admission_id", "other"),
                terminal().put("input_id", "other"),
                terminal().put("profile", "other"),
                terminal().put("success", false),
                terminal().put("status", "unknown"),
                terminal().put("execution_generation", "4"),
                terminal().put("outcome", "starting"),
                terminal().put("result", "text"),
                terminal().apply { getJSONObject("ref").put("session_id", "session-b") },
                terminal().apply { getJSONObject("ref").put("accepted", false) },
                terminal().apply { getJSONObject("ref").put("status", "queued") },
                terminal().put("replay_epoch", "other"),
                terminal().apply { getJSONObject("ref").put("replay_epoch", "other") },
                terminal().put("replay_epoch", epoch).apply { getJSONObject("ref").put("replay_epoch", JSONObject.NULL) },
            )) {
                val result = runCatching { saved.inspect({ error("Unexpected replay") }) { invalid } }
                assertTrue(result.exceptionOrNull() is NativeTurnUnconfirmed)
            }
            val checked = saved.inspect({ error("Unexpected replay") }) { terminal() }
            val stream = NativeTurnStream(saved.checkpoint)
            val turn = LiveTurn(saved.submission).apply { native = stream }
            val other = LiveTurn("another").apply { native = stream }
            assertTrue(runCatching { checked.applyTo(other, stream) }.exceptionOrNull() is NativeTurnUnconfirmed)
            stream.bind("known", 5)
            assertTrue(runCatching { checked.applyTo(turn, stream) }.exceptionOrNull() is NativeTurnUnconfirmed)
            assertTrue(turn.parts.isEmpty() && other.parts.isEmpty())
            val failed =
                saved.inspect({ error("Unexpected replay") }) {
                    terminal().put("outcome", "failed").put("result", JSONObject().put("success", false).put("error", "stopped"))
                }
            val correct = NativeTurnStream(saved.checkpoint)
            val actual = LiveTurn(saved.submission).apply { native = correct }
            assertEquals("failed", failed.applyTo(actual, correct)?.status)
        }

    @Test fun reopeningIsASeparateDecisionForTheExactDetachedTurn() {
        val stream = NativeTurnStream(saved.checkpoint)
        val turn = LiveTurn(saved.submission).apply { native = stream }
        val session =
            SessionState("local").apply {
                sessionId = saved.session
                botProfile = saved.profile
                nativePending = saved.checkpoint
                lastCreateKey = saved.submission
                live = turn
            }
        assertFalse(PromptTakeover.eligible(session, turn))
        stream.recoveryAction = NativeRecoveryAction.Reconnect
        assertTrue(PromptTakeover.eligible(session, turn))
        session.nativePending = null
        assertFalse(PromptTakeover.eligible(session, turn))
        session.nativePending = saved.checkpoint.copy(plainDesktop = true)
        assertFalse(PromptTakeover.eligible(session, turn))
        session.nativePending = saved.checkpoint
        session.lastCreateKey = "newer"
        assertFalse(PromptTakeover.eligible(session, turn))
        session.lastCreateKey = saved.submission
        session.live = LiveTurn(saved.submission)
        assertFalse(PromptTakeover.eligible(session, turn))
    }

    @Test fun cleanUnknownReceiptRemainsActiveWithoutResolvingOrFinishing() =
        runBlocking {
            val cases =
                listOf(
                    row("unknown") to null,
                    row("unknown")
                        .put("outcome", JSONObject.NULL)
                        .put("result", JSONObject.NULL) to null,
                    row("unknown")
                        .put("execution_generation", 4)
                        .put("outcome", JSONObject.NULL)
                        .put("result", JSONObject.NULL) to 4L,
                )
            for ((receipt, expectedGeneration) in cases) {
                val checked = saved.inspect({ error("Unexpected replay") }) { receipt }
                val stream = NativeTurnStream(saved.checkpoint)
                val turn = LiveTurn(saved.submission).apply { native = stream }
                val session =
                    SessionState("local").apply {
                        sessionId = saved.session
                        botProfile = saved.profile
                        nativePending = saved.checkpoint
                        lastCreateKey = saved.submission
                        live = turn
                    }
                assertEquals(DetachedPhase.Unknown, checked.phase)
                assertNull(checked.applyTo(turn, stream))
                assertEquals(DetachedPhase.Unknown.notice, stream.notice)
                assertEquals(NativeRecoveryAction.Reconnect, stream.recoveryAction)
                assertFalse(stream.inputQueued)
                assertEquals("known", stream.admissionId)
                assertEquals(expectedGeneration, stream.generation)
                assertFalse(turn.finished)
                assertTrue(PromptTakeover.eligible(session, turn))
            }
        }

    @Test fun contradictoryUnknownReceiptsThrowUnconfirmed() =
        runBlocking {
            for (invalid in listOf(
                row("unknown").put("outcome", "completed"),
                row("unknown").put("outcome", ""),
                row("unknown").put("result", JSONObject().put("final_response", "x")),
                row("unknown").put("result", "text"),
                row("unknown").apply { getJSONObject("ref").put("status", "queued") },
                row("unknown").put("admission_id", "other"),
                row("unknown").put("profile", "other"),
                row("unknown").put("replay_epoch", "other"),
                row("unknown").apply { getJSONObject("ref").put("session_id", "session-b") },
            )) {
                val result = runCatching { saved.inspect({ error("Unexpected replay") }) { invalid } }
                assertTrue(result.exceptionOrNull() is NativeTurnUnconfirmed)
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test(timeout = 15_000L)
    fun reviewDetachedPromptPreservesUnknownNoticeAndFallsBackOnNetworkFailure() =
        runBlocking {
            Dispatchers.setMain(Dispatchers.Unconfined)
            try {
                runReviewCase(checkpoint = uncertain.checkpoint, failTicket = false) { session, stream, turn, methods ->
                    assertEquals(DetachedPhase.Unknown.notice, stream.notice)
                    assertEquals(NativeRecoveryAction.Reconnect, stream.recoveryAction)
                    assertEquals("known", session.nativePending?.admissionId)
                    assertEquals(true, session.nativePending?.maybeAccepted)
                    assertEquals(false, session.nativePending?.inputQueued)
                    assertFalse(stream.inputQueued)
                    assertTrue(session.queue.paused)
                    assertFalse(turn.finished)
                    assertTrue(PromptTakeover.eligible(session, turn))
                    assertFalse("prompt.resolve_unknown" in methods)
                    assertEquals(
                        listOf("session.events.since", "prompt.receipt"),
                        methods.filterNot { it in setOf("client.hello", "client.capabilities") },
                    )
                }
                runReviewCase(checkpoint = saved.checkpoint, failTicket = true) { session, stream, turn, methods ->
                    assertTrue(stream.notice.orEmpty().endsWith("请检查连接或查看原会话。"))
                    assertEquals("已受理，结果待核对。请检查连接或查看原会话。", stream.notice)
                    assertEquals(NativeRecoveryAction.Reconnect, stream.recoveryAction)
                    assertTrue(session.queue.paused)
                    assertFalse(turn.finished)
                    assertEquals(saved.checkpoint, session.nativePending)
                    assertFalse("prompt.resolve_unknown" in methods)
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test(timeout = 15_000L)
    fun conflictingReplayKeepsTheOriginalAttachmentAndDoesNotReadOrResend() =
        runBlocking {
            Dispatchers.setMain(Dispatchers.Unconfined)
            try {
                val attachment = ComposerAttachment("image-a", "a.png", "image/png", 12L)
                val uploaded = NativeUploadReceipt(attachment.id, "/fixture/a.png", attachment.mime, "a".repeat(64))
                val uploads = NativeUploadState(saved.session, listOf(uploaded), owner = NativeUploadOwner("fixture", saved.profile))
                val original = uncertain.checkpoint.copy(attachments = listOf(attachment), uploads = uploads)
                val reopened = NativeCheckpoint.decode(JSONObject(original.encode().toString()))
                reopened.verifyUploads(saved.session)
                val info = event(row("started")).apply { getJSONObject("payload").put("bot_profile", "another") }
                runReviewCase(reopened, failTicket = false, replay = page(info)) { session, stream, turn, methods ->
                    assertEquals(original, session.nativePending)
                    assertTrue(stream.admissionId.isBlank())
                    assertEquals(NativeRecoveryAction.Reconnect, stream.recoveryAction)
                    assertTrue(session.queue.paused)
                    assertFalse(turn.finished)
                    assertEquals(
                        listOf("session.events.since"),
                        methods.filterNot { it in setOf("client.hello", "client.capabilities") },
                    )
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    private suspend fun runReviewCase(
        checkpoint: NativeCheckpoint,
        failTicket: Boolean,
        replay: JSONObject = page(event(row("started"))),
        verify: (SessionState, NativeTurnStream, LiveTurn, List<String>) -> Unit,
    ) {
        withDashboardTestApi { server, api ->
            val methods = CopyOnWriteArrayList<String>()
            val peer =
                object : WebSocketListener() {
                    override fun onOpen(
                        webSocket: WebSocket,
                        response: Response,
                    ) {
                        val ready =
                            """{"jsonrpc":"2.0","method":"event",""" +
                                """"params":{"type":"gateway.ready","payload":{"session_authority":true}}}"""
                        webSocket.send(ready)
                    }

                    override fun onMessage(
                        webSocket: WebSocket,
                        text: String,
                    ) {
                        val request = JSONObject(text)
                        val method = request.optString("method")
                        methods.add(method)
                        if (!request.has("id") || request.isNull("id")) return
                        val result =
                            when (method) {
                                "session.events.since" -> replay
                                "prompt.receipt" -> row("unknown")
                                else -> JSONObject()
                            }
                        webSocket.send(
                            JSONObject()
                                .put("jsonrpc", "2.0")
                                .put("id", request.get("id"))
                                .put("result", result)
                                .toString(),
                        )
                    }

                    override fun onClosing(
                        webSocket: WebSocket,
                        code: Int,
                        reason: String,
                    ) {
                        webSocket.close(code, null)
                    }
                }
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        when {
                            request.getHeader("Upgrade").equals("websocket", ignoreCase = true) ->
                                MockResponse()
                                    .setHeader(WS_PROTOCOL_HEADER, GATEWAY_PROTOCOL)
                                    .withWebSocketUpgrade(peer)
                            failTicket -> MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                            else -> MockResponse().setBody("""{"ticket":"fixture","ttl_seconds":30}""")
                        }
                }
            val state =
                ChatState(
                    ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs()),
                ).apply { logged = true }
            val profiles =
                BotProfileStore(
                    BotProfileClient { _, _, _ -> error("No profile requests") },
                    loadDirectory = { NativeProfileDirectory(saved.profile, listOf(saved.profile)) },
                    dispatcher = Dispatchers.Unconfined,
                )
            try {
                profiles.refreshDirectory()
                val account = requireNotNull(api.taskAccountKey())
                val controller =
                    SprintWorkspaceController(
                        OfflineComposerFixture(),
                        api,
                        account,
                        state.appScope,
                        { state.authGeneration },
                        { state.logged },
                    )
                val access = TaskAccess(api, state, profiles, controller)
                val session = state.trackSession(saved.session, saved.profile)
                state.currentKey = session.key
                session.saveComposer(ComposerQueue(listOf(QueuedPrompt("q", "next")), paused = false))
                val stream = NativeTurnStream(checkpoint).apply { beginAt(epoch, 7L) }
                val turn = LiveTurn(saved.submission).apply { native = stream }
                session.nativePending = checkpoint
                session.lastCreateKey = saved.submission
                session.live = turn
                assertNotNull(access.locate(session))
                session.reviewDetachedPrompt(
                    turn = turn,
                    scope = state.appScope,
                    access = access,
                    controller = controller,
                    manual = true,
                    persist = { true },
                    finish = { error("Unexpected completion") },
                    unauthorized = { error("Unexpected 401") },
                )
                session.runJob?.let { job -> withTimeout(10_000L) { job.join() } }
                verify(session, stream, turn, methods)
            } finally {
                state.appScope.cancel()
                profiles.close()
            }
        }
    }
}
