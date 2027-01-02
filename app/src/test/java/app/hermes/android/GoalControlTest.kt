package app.hermes.android

import android.content.SharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GoalControlTest {
    private val modern = HermesFeatures.parse("v1.0.8")
    private val older = HermesFeatures.parse("1.0.0")

    private fun read(
        status: String = "active",
        revision: String = "before",
        title: String = "原目标",
    ) = JSONObject()
        .put(
            "control",
            JSONObject()
                .put("revision", revision)
                .put("heartbeat", JSONObject.NULL)
                .put(
                    "loop",
                    JSONObject()
                        .put(
                            "status",
                            "active",
                        ).put("prompt", "检查结果")
                        .put("deferred_by_goal", true),
                ).put(
                    "goal",
                    JSONObject()
                        .put(
                            "status",
                            status,
                        ).put("title", title)
                        .put("turns_used", 2)
                        .put("max_turns", 9)
                        .put(
                            "wait_barrier",
                            JSONObject().put("type", "session").put("target", "other"),
                        ),
                ),
        )

    @Test fun snapshotsExposeWaitAndFenceEditsToTheOpenedGoal() {
        val opened = read().sessionGoal("epoch")!!
        assertTrue(opened.goal!!.next.contains("other"))
        assertTrue(opened.loop!!.contains("等待当前目标"))
        assertNull(opened.heartbeat)
        val change = GoalChange(opened, GoalAction.Edit, " 新目标 ")
        assertTrue(opened.accepts(change, modern))
        assertFalse(opened.accepts(change, older))
        assertFalse(opened.copy(epoch = "new").accepts(change, modern))
        assertFalse(opened.copy(revision = "stale").accepts(change, modern))
        assertFalse(read(title = "已改").sessionGoal("epoch")!!.accepts(change, modern))
        assertFalse(change.acknowledged(read(revision = "after").sessionGoal("epoch")))
        assertTrue(
            change.acknowledged(read(revision = "after", title = "新目标").sessionGoal("epoch")),
        )
        for (failed in listOf(
            read(revision = "after", title = "新目标").put("ok", false),
            read(revision = "after", title = "新目标").put("error", "rejected"),
            read(revision = "after", title = "新目标").apply {
                getJSONObject("control").put("ok", false)
            },
        )) {
            assertNull(failed.sessionGoal("epoch"))
            assertFalse(change.acknowledged(failed.sessionGoal("epoch")))
        }
        val draft = GoalDraft("原目标", "  我的草稿 ")
        assertEquals(draft, GoalDraft.decode(draft.encode()))
        assertNull(read().apply { getJSONObject("control").remove("loop") }.sessionGoal("epoch"))
    }

    @Test fun onlyNarrowActionsAreAllowedOnAControllingSession() =
        runBlocking {
            val fixture = AuthoritySocketFixture()
            val session = fixture.attach(receivePrompts = false, control = true)
            val current = read().sessionGoal("epoch")!!
            val pause = GoalChange(current, GoalAction.Pause)
            assertTrue(current.accepts(pause, older))
            assertFalse(current.accepts(GoalChange(current, GoalAction.Resume), modern))
            val change = GoalChange(current, GoalAction.Edit, "调整")
            val params = change.params("a")
            assertEquals("原目标", params.getJSONObject("args").getString("expected_title"))
            session.call("session.control.read", JSONObject().put("session_id", "a"))
            session.call("session.control", params)
            session.call("session.control", pause.params("a"))
            assertTrue(runCatching { session.call("session.control", change.params("b")) }.isFailure)
            assertTrue(
                runCatching {
                    session.call("session.control", pause.params("a").put("action", "goal.clear"))
                }.isFailure,
            )
            assertTrue(
                runCatching {
                    session.call(
                        "session.control",
                        params.apply {
                            getJSONObject("args").remove("expected_title")
                        },
                    )
                }.isFailure,
            )
            assertFalse(
                chatCallAllowed(NativeChatContract.PlainDesktop, "session.control", pause.params("a")),
            )
            assertEquals(
                listOf("session.resume", "session.control.read", "session.control", "session.control"),
                fixture.methods,
            )
        }

    @Test fun kickoffIsASeparateBoundActionAndWillNotResendAnUnconfirmedAttempt() =
        runBlocking {
            val fixture = AuthoritySocketFixture()
            val session = fixture.attach(receivePrompts = false, control = true)
            val text = "继续 🚀"
            val dispatch = JSONObject().put("type", "send").put("message", text)
            val response =
                read(revision = "after")
                    .put("dispatch", dispatch)
                    .put("goal_resume", "1.0:2.0:4:${phoneTextDigest(text)}")
            val current = response.sessionGoal("epoch")!!
            val kick = GoalContinuation.from(response, current)!!
            assertEquals(kick, GoalContinuation.decode(kick.encode()))
            assertFalse(kick.copy(message = "$text!").params("a").validGoalContinuation())
            assertFalse(kick.params("a").put("api_text", "other").validGoalContinuation())
            assertFalse(current.copy(revision = "updated").accepts(kick))
            assertTrue(runCatching { session.call("prompt.submit", kick.params("a")) }.isFailure)
            assertTrue(
                runCatching {
                    session.startGoalContinuation("a", current, kick.copy(attempted = true)) {}
                }.isFailure,
            )
            assertTrue(runCatching { session.startGoalContinuation("b", current, kick) {} }.isFailure)
            assertTrue(
                runCatching {
                    session.startGoalContinuation("a", current.copy(epoch = "other"), kick) {}
                }.isFailure,
            )
            session.startGoalContinuation("a", current, kick) {}
            assertEquals(listOf("session.resume", "runtime.describe", "prompt.submit"), fixture.methods)
            val params = fixture.frames.last().getJSONObject("params")
            assertEquals(text, params.getString("text"))
            assertFalse(params.has("attachments"))
            assertFalse(
                JSONObject(
                    params.toString(),
                ).put("attachments", org.json.JSONArray()).validGoalContinuation(),
            )
            assertEquals("hidden", params.getString("display_kind"))
            val unknown = AuthoritySocketFixture().apply { durable = false }
            val unverified = unknown.attach(receivePrompts = false, control = true)
            var attempted = false
            assertTrue(
                runCatching {
                    unverified.startGoalContinuation("a", current, kick, prepare = {
                        attempted = true
                    }) {}
                }.isFailure,
            )
            assertFalse(attempted)
            assertEquals(listOf("session.resume", "runtime.describe"), unknown.methods)
            unverified.close()
        }

    @Test fun readOnlyHandleDoesNotGainSubmissionOrMutationRights() =
        runBlocking {
            val fixture = AuthoritySocketFixture()
            val session = fixture.attach(receivePrompts = false)
            val current = read().sessionGoal("epoch")!!
            session.call("session.control.read", JSONObject().put("session_id", "a"))
            val pause = GoalChange(current, GoalAction.Pause)
            assertTrue(runCatching { session.call("session.control", pause.params("a")) }.isFailure)
            assertEquals(listOf("session.resume", "session.control.read"), fixture.methods)
        }

    @Test fun theReturnedGoalCannotOverrideOwnershipOrContradictTheCurrentRevision() {
        assertEquals(read().sessionGoal("epoch"), read().checkedGoal("default", "a", "epoch"))
        for (invalid in listOf(
            read().put("success", false),
            read().put("session_id", "b"),
            read().put("profile", "other"),
            read().put("ref", JSONObject().put("ok", "true")),
            read().apply { getJSONObject("control").put("profile_name", "other") },
            read().apply { getJSONObject("control").put("replay_epoch", "next") },
            read().put("dispatch", JSONObject().put("accepted", false)),
        )) {
            assertTrue(runCatching { invalid.checkedGoal("default", "a", "epoch") }.exceptionOrNull() is NativeTurnUnconfirmed)
        }
    }

    private fun inlineOwner(
        prefs: SharedPreferences = ChatReadingPositionStoreTest.InMemoryReadingPrefs(),
        sessionKey: String = "s",
        sessionId: String = "a",
        allowed: () -> Boolean = { true },
    ): SessionActionOwner {
        val session =
            SessionState(sessionKey).apply {
                this.sessionId = sessionId
                botProfile = "default"
            }
        return SessionActionOwner(
            controller = OfflineComposerFixture().controller(),
            session = session,
            profile = "default",
            auth = 1,
            prefs = prefs,
            onUnauthorized = {},
            current = allowed,
        )
    }

    private fun continuationReply(
        revision: String = "after",
        text: String = "继续执行 🚀",
    ): JSONObject =
        read(status = "active", revision = revision)
            .put("dispatch", JSONObject().put("type", "send").put("message", text))
            .put(
                "goal_resume",
                "1.0:2.0:${text.codePointCount(0, text.length)}:${phoneTextDigest(text)}",
            )

    @Test fun inlineGoalPauseAndResumeSendSessionControlOnly() =
        runBlocking {
            var currentOnServer = read(status = "active", revision = "before")
            val fixture =
                AuthoritySocketFixture(
                    reply = { method, params ->
                        when (method) {
                            "session.control.read" -> currentOnServer
                            "session.control" ->
                                when (params.getString("action")) {
                                    "goal.pause" ->
                                        read(status = "paused", revision = "paused-rev").also {
                                            currentOnServer = it
                                        }
                                    "goal.resume" ->
                                        read(status = "active", revision = "resumed-rev").also {
                                            currentOnServer = it
                                        }
                                    else -> error("Unexpected action ${params.opt("action")}")
                                }
                            else -> error("Unexpected method $method")
                        }
                    },
                )
            val connection = fixture.attach(receivePrompts = false, control = true)
            val attached = NativeAttachment("a", "a", JSONObject().put("replay_epoch", "epoch"))
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val owner = inlineOwner(prefs = prefs)
            val active = currentOnServer.sessionGoal("epoch")!!

            val paused =
                executeInlineGoalAction(
                    owner = owner,
                    before = active,
                    action = GoalAction.Pause,
                    features = modern,
                ) { _, block -> block(connection, attached) }
            assertTrue(paused is InlineGoalActionOutcome.Confirmed)
            assertEquals("目标已暂停", paused.notice)
            assertEquals("paused", paused.updated!!.goal!!.status)
            assertEquals(false, (paused as InlineGoalActionOutcome.Confirmed).continuationSaved)

            val resumed =
                executeInlineGoalAction(
                    owner = owner,
                    before = paused.updated,
                    action = GoalAction.Resume,
                    features = modern,
                ) { _, block -> block(connection, attached) }
            assertTrue(resumed is InlineGoalActionOutcome.Confirmed)
            assertEquals("目标已恢复，未另行提交消息", resumed.notice)
            assertEquals("active", resumed.updated!!.goal!!.status)
            assertFalse(prefs.contains(owner.key("goal-next")))
            assertEquals(
                listOf(
                    "session.resume",
                    "session.control.read",
                    "session.control",
                    "session.control.read",
                    "session.control",
                ),
                fixture.methods,
            )
            assertEquals("goal.pause", fixture.frames[2].getJSONObject("params").getString("action"))
            assertEquals("goal.resume", fixture.frames[4].getJSONObject("params").getString("action"))
        }

    @Test fun inlineGoalResumePersistsContinuationWithoutSendingTurn() =
        runBlocking {
            val text = "继续执行 🚀"
            val fixture =
                AuthoritySocketFixture(
                    reply = { method, _ ->
                        when (method) {
                            "session.control.read" -> read(status = "paused", revision = "before")
                            "session.control" -> continuationReply(revision = "after", text = text)
                            else -> error("Unexpected method $method")
                        }
                    },
                )
            val connection = fixture.attach(receivePrompts = false, control = true)
            val attached = NativeAttachment("a", "a", JSONObject().put("replay_epoch", "epoch"))
            val paused = read(status = "paused", revision = "before").sessionGoal("epoch")!!

            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val owner = inlineOwner(prefs = prefs)
            val saved =
                executeInlineGoalAction(
                    owner = owner,
                    before = paused,
                    action = GoalAction.Resume,
                    features = modern,
                ) { _, block -> block(connection, attached) }
            assertTrue(saved is InlineGoalActionOutcome.Confirmed)
            assertTrue((saved as InlineGoalActionOutcome.Confirmed).continuationSaved)
            assertEquals("目标已恢复。请核对下方继续提示，尚未发送", saved.notice)
            val stored = GoalContinuation.decode(prefs.getString(owner.key("goal-next"), null))!!
            assertEquals(text, stored.message)
            assertEquals("epoch", stored.epoch)
            assertEquals("after", stored.revision)
            assertFalse(stored.attempted)
            assertEquals(
                listOf("session.resume", "session.control.read", "session.control"),
                fixture.methods,
            )

            val failingPrefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs(committed = { false })
            val failingOwner = inlineOwner(prefs = failingPrefs)
            val failedSave =
                executeInlineGoalAction(
                    owner = failingOwner,
                    before = paused,
                    action = GoalAction.Resume,
                    features = modern,
                ) { _, block -> block(connection, attached) }
            assertTrue(failedSave is InlineGoalActionOutcome.Confirmed)
            assertFalse((failedSave as InlineGoalActionOutcome.Confirmed).continuationSaved)
            assertFalse(failingPrefs.contains(failingOwner.key("goal-next")))
            assertEquals(0, failingOwner.session.workflow.revision)
            assertEquals("目标已恢复，未能保存继续提示，尚未发送", failedSave.notice)
            assertEquals(
                listOf(
                    "session.resume",
                    "session.control.read",
                    "session.control",
                    "session.control.read",
                    "session.control",
                ),
                fixture.methods,
            )
        }

    @Test fun inlineGoalResumeRefusesWithoutNetworkWhenContinuationExists() =
        runBlocking {
            val fixture = AuthoritySocketFixture(reply = { _, _ -> continuationReply() })
            val connection = fixture.attach(receivePrompts = false, control = true)
            val attached = NativeAttachment("a", "a", JSONObject().put("replay_epoch", "epoch"))
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val owner = inlineOwner(prefs = prefs)
            val nextKey = owner.key("goal-next")
            prefs.edit().putString(nextKey, "existing").commit()
            val paused = read(status = "paused", revision = "before").sessionGoal("epoch")!!
            var attachCalled = false

            val outcome =
                executeInlineGoalAction(
                    owner = owner,
                    before = paused,
                    action = GoalAction.Resume,
                    features = modern,
                ) { _, block ->
                    attachCalled = true
                    block(connection, attached)
                }
            assertEquals(
                InlineGoalActionOutcome.Refused("请先核对并清除上次继续提示，未恢复目标"),
                outcome,
            )
            assertFalse(attachCalled)
            assertEquals("existing", prefs.getString(nextKey, null))
            assertEquals(listOf("session.resume"), fixture.methods)
        }

    @Test fun inlineGoalStaleTargetOrRevokedOwnerPerformsZeroWrites() =
        runBlocking {
            var allowed = true
            var flipDuringReply = false
            var replyBody = continuationReply()
            var serverReadBody = read(status = "paused", revision = "before")
            val fixture =
                AuthoritySocketFixture(
                    reply = { method, _ ->
                        if (method == "session.control.read") {
                            serverReadBody
                        } else {
                            if (flipDuringReply) allowed = false
                            replyBody
                        }
                    },
                )
            val connection = fixture.attach(receivePrompts = false, control = true)
            val attached = NativeAttachment("a", "a", JSONObject().put("replay_epoch", "epoch"))
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val owner = inlineOwner(prefs = prefs, allowed = { allowed })
            val paused = read(status = "paused", revision = "before").sessionGoal("epoch")!!
            val active = read(status = "active", revision = "before").sessionGoal("epoch")!!

            // Revoked before tap: never attaches, never writes.
            allowed = false
            var attachCalled = false
            assertEquals(
                InlineGoalActionOutcome.Ignored,
                executeInlineGoalAction(owner, paused, GoalAction.Resume, modern) { _, block ->
                    attachCalled = true
                    block(connection, attached)
                },
            )
            assertFalse(attachCalled)
            assertTrue(prefs.all.isEmpty())

            // Edit rejected before attach.
            allowed = true
            assertTrue(
                executeInlineGoalAction(owner, active, GoalAction.Edit, modern) { _, block ->
                    attachCalled = true
                    block(connection, attached)
                } is InlineGoalActionOutcome.Refused,
            )
            assertFalse(attachCalled)

            // Snapshot status does not accept Resume.
            assertTrue(
                executeInlineGoalAction(owner, active, GoalAction.Resume, modern) { _, block ->
                    attachCalled = true
                    block(connection, attached)
                } is InlineGoalActionOutcome.Refused,
            )
            assertFalse(attachCalled)

            // Mismatched attached replay_epoch refuses before sending RPC.
            val staleEpoch = NativeAttachment("a", "a", JSONObject().put("replay_epoch", "other"))
            assertTrue(
                executeInlineGoalAction(owner, paused, GoalAction.Resume, modern) { _, block ->
                    block(connection, staleEpoch)
                } is InlineGoalActionOutcome.Refused,
            )
            assertEquals(listOf("session.resume"), fixture.methods)
            assertTrue(prefs.all.isEmpty())

            // Revoked inside attach before send: zero RPC, zero prefs write.
            assertEquals(
                InlineGoalActionOutcome.Ignored,
                executeInlineGoalAction(owner, paused, GoalAction.Resume, modern) { _, block ->
                    allowed = false
                    block(connection, attached)
                },
            )
            assertEquals(listOf("session.resume"), fixture.methods)
            assertTrue(prefs.all.isEmpty())

            // Revoked while RPC is in flight: zero prefs write even when reply has continuation.
            allowed = true
            flipDuringReply = true
            assertEquals(
                InlineGoalActionOutcome.Ignored,
                executeInlineGoalAction(owner, paused, GoalAction.Resume, modern) { _, block ->
                    block(connection, attached)
                },
            )
            assertTrue(prefs.all.isEmpty())

            // Unacknowledged reply does not persist continuation.
            allowed = true
            flipDuringReply = false
            replyBody = continuationReply(revision = "before")
            val unconfirmed =
                executeInlineGoalAction(owner, paused, GoalAction.Resume, modern) { _, block ->
                    block(connection, attached)
                }
            assertTrue(unconfirmed is InlineGoalActionOutcome.Unconfirmed)
            assertTrue(prefs.all.isEmpty())
            assertEquals(
                listOf(
                    "session.resume",
                    "session.control.read",
                    "session.control",
                    "session.control.read",
                    "session.control",
                ),
                fixture.methods,
            )

            // Same replay_epoch with revision r1 -> r2 on server refuses with zero session.control write.
            val r1 = read(status = "paused", revision = "r1").sessionGoal("epoch")!!
            serverReadBody = read(status = "paused", revision = "r2")
            val staleRev =
                executeInlineGoalAction(owner, r1, GoalAction.Resume, modern) { _, block ->
                    block(connection, attached)
                }
            assertEquals(InlineGoalActionOutcome.Refused("目标状态已变化，请刷新后重试"), staleRev)
            assertTrue(prefs.all.isEmpty())
            assertEquals(
                listOf(
                    "session.resume",
                    "session.control.read",
                    "session.control",
                    "session.control.read",
                    "session.control",
                    "session.control.read",
                ),
                fixture.methods,
            )
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun inlineGoalCallbacksLockDisplayedSnapshotAndRoute() =
        runTest {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val owner = inlineOwner(prefs = prefs)
            var attachCalls = 0
            val holder =
                ChatInlineGoalQueueOwner(
                    owner = owner,
                    initialQueueReview = null,
                    initialHeld = false,
                    scope = this,
                    featuresProvider = { modern },
                    inspectDetachedProgressProvider = {},
                    attachAction = { _, _ ->
                        attachCalls++
                        error("Should not attach on stale click")
                    },
                )
            val snapA = read(status = "active", revision = "r1", title = "A").sessionGoal("epoch")!!
            val snapB = read(status = "active", revision = "r2", title = "B").sessionGoal("epoch")!!
            holder.updateGoalSnapshot(snapA)
            val stalePause = requireNotNull(holder.onPauseGoal)
            val staleDismiss = requireNotNull(holder.onDismissGoal)

            // Same replay_epoch update A(r1) -> B(r2): old callbacks must do zero write and zero dismiss.
            holder.updateGoalSnapshot(snapB)
            stalePause()
            staleDismiss()
            advanceUntilIdle()
            assertEquals(0, attachCalls)
            assertNull(holder.goalDismissedRev)
            assertEquals(snapB, holder.visibleGoal)

            // Changed control route rejects action and dismiss with zero write and zero dismiss.
            holder.runGoalAction(
                action = GoalAction.Pause,
                expectedOwner = owner,
                expectedSnapshot = snapB,
                expectedRoute = owner.controlRoute + 1L,
            )
            holder.dismissGoal(
                expectedOwner = owner,
                expectedSnapshot = snapB,
                expectedRoute = owner.controlRoute + 1L,
            )
            advanceUntilIdle()
            assertEquals(0, attachCalls)
            assertNull(holder.goalDismissedRev)
            assertEquals(snapB, holder.visibleGoal)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun inlineQueueContinueCallbackNeverUpgradesRecheckToResume() =
        runTest {
            Dispatchers.setMain(Dispatchers.Unconfined)
            var state: ChatState? = null
            var profiles: BotProfileStore? = null
            var api: Api? = null
            try {
                val origin = "https://example.invalid/".toHttpUrl()
                val client = OkHttpClient.Builder().addInterceptor { error("No network") }.build()
                val auth =
                    HermesNativeAuth(
                        origin,
                        client,
                        object : NativeCredentialStore {
                            override fun read() = NativeCredentials("test", "fixture", 4_000_000_000L, "reader")

                            override fun write(credentials: NativeCredentials?) = error("No writes")
                        },
                    )
                val localApi = Api(origin, client, auth).also { api = it }
                val localState =
                    ChatState(ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs()))
                        .apply { logged = true }
                        .also { state = it }
                val localProfiles =
                    BotProfileStore(
                        BotProfileClient { _, _, _ -> error("No profile requests") },
                        loadDirectory = { NativeProfileDirectory("default", listOf("default")) },
                        dispatcher = Dispatchers.Unconfined,
                    ).also { profiles = it }
                localProfiles.refreshDirectory()
                val sprint =
                    SprintWorkspaceController(
                        OfflineComposerFixture(),
                        localApi,
                        requireNotNull(localApi.taskAccountKey()),
                        localState.appScope,
                        { localState.authGeneration },
                        { localState.logged },
                    )
                val access = TaskAccess(localApi, localState, localProfiles, sprint)
                val session = localState.trackSession("q-sess", "default", fromNativeCreate = true)
                localState.currentKey = session.key
                val owner =
                    SessionActionOwner(
                        controller = sprint,
                        session = session,
                        profile = "default",
                        auth = localState.authGeneration,
                        prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs(),
                        onUnauthorized = {},
                        current = { true },
                    )
                val review = QueueReview(owner, sprint, access)
                val verifiedQueue =
                    ServerQueue(
                        sessionId = "q-sess",
                        epoch = "epoch",
                        running = null,
                        held = true,
                        rows = emptyList(),
                        authorityEpoch = 1L,
                        generation = 1L,
                    )
                // Same verified snapshot observed with checked=false (invalidated) -> writable=false.
                review.beginRead(writing = false)
                review.observe(verifiedQueue)
                review.endRead()
                review.invalidate()
                assertFalse(review.writable)

                val holder =
                    ChatInlineGoalQueueOwner(
                        owner = owner,
                        initialQueueReview = review,
                        initialHeld = true,
                        scope = this,
                        featuresProvider = { modern },
                        inspectDetachedProgressProvider = {},
                    )
                val recheckOnly = requireNotNull(holder.onResumeServerQueue)
                val initialTick = holder.refreshTick

                // Later observation makes the review writable; old callback must ONLY recheck, never resume.
                review.beginRead(writing = false)
                review.observe(verifiedQueue)
                review.endRead()
                assertTrue(review.writable)

                recheckOnly()
                advanceUntilIdle()
                assertEquals(initialTick + 1, holder.refreshTick)
                assertFalse(review.busy)
                assertTrue(sprint.serverQueueResuming[session.key] != true)
                assertNull(session.queueNotice)

                // If snapshot itself changed from unverified (null epoch/gen) to verified, old click is ignored.
                val unverified = verifiedQueue.copy(authorityEpoch = null, generation = null)
                review.beginRead(writing = false)
                review.observe(unverified)
                review.endRead()
                assertFalse(review.writable)
                val staleUnverified = requireNotNull(holder.onResumeServerQueue)
                review.beginRead(writing = false)
                review.observe(verifiedQueue)
                review.endRead()
                assertTrue(review.writable)
                staleUnverified()
                advanceUntilIdle()
                assertEquals(initialTick + 1, holder.refreshTick)
                assertTrue(sprint.serverQueueResuming[session.key] != true)
                assertNull(session.queueNotice)
            } finally {
                state?.appScope?.cancel()
                profiles?.close()
                api?.deactivate()
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun inlineGoalLostReceiptReconcilesReadOnlyWithoutResending() =
        runTest {
            val active = read(status = "active", revision = "r1").sessionGoal("epoch")!!
            val paused = read(status = "paused", revision = "r2").sessionGoal("epoch")!!

            suspend fun runCase(readBehavior: suspend (Boolean) -> SessionGoalSnapshot?): Pair<ChatInlineGoalQueueOwner, Int> {
                val owner = inlineOwner()
                var writes = 0
                val fixture =
                    AuthoritySocketFixture(
                        reply = { method, _ ->
                            when (method) {
                                "session.control.read" -> read(status = "active", revision = "r1")
                                "session.control" -> {
                                    writes++
                                    throw java.io.IOException("lost receipt")
                                }
                                else -> error("Unexpected $method")
                            }
                        },
                    )
                val conn = fixture.attach(receivePrompts = false, control = true)
                val att = NativeAttachment("a", "a", JSONObject().put("replay_epoch", "epoch"))
                val holder =
                    ChatInlineGoalQueueOwner(
                        owner = owner,
                        initialQueueReview = null,
                        initialHeld = false,
                        scope = this,
                        featuresProvider = { modern },
                        inspectDetachedProgressProvider = {},
                        attachAction = { _, block -> block(conn, att) },
                        readGoalAction = { _, manual -> readBehavior(manual) },
                    )
                holder.updateGoalSnapshot(active)
                holder.onPauseGoal?.invoke()
                advanceUntilIdle()
                return holder to writes
            }

            // Case 1: read-only reconcile fails -> clears old actionable card, zero resend.
            val (failedHolder, failedWrites) = runCase { throw java.io.IOException("offline") }
            assertEquals(1, failedWrites)
            assertNull(failedHolder.goalSnapshot)
            assertNull(failedHolder.visibleGoal)
            assertNotNull(failedHolder.owner?.session?.queueNotice)

            // Case 2: read-only reconcile returns unchanged r1 -> still unknown, clears old card, zero resend.
            val (unchangedHolder, unchangedWrites) = runCase { active }
            assertEquals(1, unchangedWrites)
            assertNull(unchangedHolder.goalSnapshot)
            assertNotNull(unchangedHolder.owner?.session?.queueNotice)

            // Case 3: read-only reconcile returns acknowledged paused r2 -> adopts r2, old pause gone, zero resend.
            val (ackedHolder, ackedWrites) = runCase { paused }
            assertEquals(1, ackedWrites)
            assertEquals(paused, ackedHolder.goalSnapshot)
            assertNull(ackedHolder.onPauseGoal)
            assertNotNull(ackedHolder.owner?.session?.queueNotice)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun inlineGoalResumeOpensAndIsolatesContinuationReentryPerSession() =
        runTest {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val ownerA = inlineOwner(prefs = prefs, sessionKey = "sA", sessionId = "a")
            val ownerB = inlineOwner(prefs = prefs, sessionKey = "sB", sessionId = "b")
            ownerA.session.input = "keep my draft"
            val paused = read(status = "paused", revision = "before").sessionGoal("epoch")!!
            val text = "继续执行 🚀"
            val fixture =
                AuthoritySocketFixture(
                    reply = { method, _ ->
                        when (method) {
                            "session.control.read" -> read(status = "paused", revision = "before")
                            "session.control" -> continuationReply(revision = "after", text = text)
                            else -> error("Unexpected method $method")
                        }
                    },
                )
            val connection = fixture.attach(receivePrompts = false, control = true)
            val attached = NativeAttachment("a", "a", JSONObject().put("replay_epoch", "epoch"))
            val holderA =
                ChatInlineGoalQueueOwner(
                    owner = ownerA,
                    initialQueueReview = null,
                    initialHeld = false,
                    scope = this,
                    featuresProvider = { modern },
                    inspectDetachedProgressProvider = {},
                    attachAction = { _, block -> block(connection, attached) },
                )
            holderA.updateGoalSnapshot(paused)
            val beforeRev = ownerA.session.workflow.revision

            holderA.onResumeGoal?.invoke()
            advanceUntilIdle()

            // Saved goal-next, bumped revision, opened GoalControlDialog, preserved draft, zero prompt.submit.
            assertEquals(beforeRev + 1, ownerA.session.workflow.revision)
            assertTrue(ownerA.session.workflow.openGoal)
            assertEquals("keep my draft", ownerA.session.input)
            assertEquals(listOf("session.resume", "session.control.read", "session.control"), fixture.methods)
            val saved = GoalContinuation.decode(ownerA.goalContinuationRaw())!!
            assertEquals(text, saved.message)
            assertFalse(saved.attempted)

            // Closing the dialog preserves re-entry on A and never leaks to B.
            ownerA.session.workflow.openGoal = false
            assertNotNull(ownerA.goalContinuationRaw())
            assertNull(ownerB.goalContinuationRaw())
            assertFalse(ownerB.session.workflow.openGoal)

            // Returning to A retains the exact continuation; second resume refuses with zero RPC.
            assertEquals(saved, GoalContinuation.decode(ownerA.goalContinuationRaw()))
            holderA.updateGoalSnapshot(paused)
            holderA.onResumeGoal?.invoke()
            advanceUntilIdle()
            assertEquals(listOf("session.resume", "session.control.read", "session.control"), fixture.methods)
            assertEquals("请先核对并清除上次继续提示，未恢复目标", ownerA.session.queueNotice)

            // Attempted continuation cannot be submitted a second time.
            assertTrue(
                runCatching {
                    connection.startGoalContinuation(
                        "a",
                        read(status = "active", revision = "after").sessionGoal("epoch")!!,
                        saved.copy(attempted = true),
                    ) {}
                }.isFailure,
            )

            // Clearing goal-next and bumping revision unblocks subsequent resume.
            prefs.edit().remove(ownerA.key("goal-next")).commit()
            ownerA.session.workflow.revision++
            assertNull(ownerA.goalContinuationRaw())
            holderA.onResumeGoal?.invoke()
            advanceUntilIdle()
            assertEquals(
                listOf(
                    "session.resume",
                    "session.control.read",
                    "session.control",
                    "session.control.read",
                    "session.control",
                ),
                fixture.methods,
            )
        }

    @Test
    fun corruptedGoalContinuationClearBindsOwnerAndRawValue() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val owner = inlineOwner(prefs = prefs, sessionKey = "sC", sessionId = "c")
        val nextKey = owner.key("goal-next")
        prefs.edit().putString(nextKey, "{}").commit()

        assertTrue(owner.hasGoalContinuationRecord())
        assertEquals("{}", owner.goalContinuationRaw())
        assertNull(GoalContinuation.decode(owner.goalContinuationRaw()))

        // Another corrupted or valid payload replaces "{}" before confirmation completes.
        val replacement = """{"bad":1}"""
        prefs.edit().putString(nextKey, replacement).commit()
        val revBefore = owner.session.workflow.revision
        assertFalse(
            owner.saveGoalContinuationIfCurrent(
                expectedRaw = "{}",
                expectedPresent = true,
                value = null,
            ),
        )
        assertEquals(replacement, prefs.getString(nextKey, null))
        assertEquals(revBefore, owner.session.workflow.revision)

        // Matching raw value clears the record and increments workflow revision.
        assertTrue(
            owner.saveGoalContinuationIfCurrent(
                expectedRaw = replacement,
                expectedPresent = true,
                value = null,
            ),
        )
        assertFalse(owner.hasGoalContinuationRecord())
        assertEquals(revBefore + 1, owner.session.workflow.revision)

        // Commit failure during clear rolls back prior corrupted payload without losing it.
        val backing = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val failOnClear =
            object : SharedPreferences by backing {
                var failNextCommit = false

                override fun edit(): SharedPreferences.Editor {
                    val inner = backing.edit()
                    return object : SharedPreferences.Editor by inner {
                        override fun commit(): Boolean {
                            val ok = inner.commit()
                            return if (failNextCommit) {
                                failNextCommit = false
                                false
                            } else {
                                ok
                            }
                        }
                    }
                }
            }
        val rollbackOwner = inlineOwner(prefs = failOnClear, sessionKey = "sR", sessionId = "r")
        val rollbackKey = rollbackOwner.key("goal-next")
        failOnClear.edit().putString(rollbackKey, "{}").commit()
        failOnClear.failNextCommit = true
        val rbRev = rollbackOwner.session.workflow.revision
        assertFalse(
            rollbackOwner.saveGoalContinuationIfCurrent(
                expectedRaw = "{}",
                expectedPresent = true,
                value = null,
            ),
        )
        assertTrue(rollbackOwner.hasGoalContinuationRecord())
        assertEquals("{}", rollbackOwner.goalContinuationRaw())
        assertEquals(rbRev, rollbackOwner.session.workflow.revision)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun latePassiveGoalReadNeverOverwritesNewerActionReceipt() =
        runTest {
            var allowed = true
            val r1 = read(status = "active", revision = "r1")
            val r2 = read(status = "paused", revision = "r2")
            val snap1 = r1.sessionGoal("epoch")!!
            val snap2 = r2.sessionGoal("epoch")!!
            val owner = inlineOwner(allowed = { allowed })
            val fixture =
                AuthoritySocketFixture(
                    reply = { method, _ ->
                        when (method) {
                            "session.control.read" -> r1
                            "session.control" -> r2
                            else -> error("Unexpected method $method")
                        }
                    },
                )
            val conn = fixture.attach(receivePrompts = false, control = true)
            val att = NativeAttachment("a", "a", JSONObject().put("replay_epoch", "epoch"))
            val holder =
                ChatInlineGoalQueueOwner(
                    owner = owner,
                    initialQueueReview = null,
                    initialHeld = false,
                    scope = this,
                    featuresProvider = { modern },
                    inspectDetachedProgressProvider = {},
                    attachAction = { _, block -> block(conn, att) },
                )
            holder.updateGoalSnapshot(snap1)
            val route = owner.controlRoute

            // Passive read starts before pause action; arriving late must not overwrite r2 with r1.
            val (staleSeq, staleOpGen) = holder.beginPassiveGoalRead()
            holder.onPauseGoal?.invoke()
            advanceUntilIdle()
            assertEquals(snap2, holder.goalSnapshot)

            holder.applyPassiveGoalRead(owner, route, staleSeq, staleOpGen, snap1)
            assertEquals(snap2, holder.goalSnapshot)

            // Earlier passive read returning after a newer passive read is ignored.
            val (seqA, opA) = holder.beginPassiveGoalRead()
            val (seqB, opB) = holder.beginPassiveGoalRead()
            holder.applyPassiveGoalRead(owner, route, seqB, opB, snap1)
            assertEquals(snap1, holder.goalSnapshot)
            holder.applyPassiveGoalRead(owner, route, seqA, opA, snap2)
            assertEquals(snap1, holder.goalSnapshot)

            // Route change or revocation discards passive read.
            val (seqC, opC) = holder.beginPassiveGoalRead()
            holder.applyPassiveGoalRead(owner, route + 1L, seqC, opC, snap2)
            assertEquals(snap1, holder.goalSnapshot)
            allowed = false
            holder.applyPassiveGoalRead(owner, route, seqC, opC, snap2)
            assertEquals(snap1, holder.goalSnapshot)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun passiveGoalReadStartedWhileBusyNeverOverwritesActionReceipt() =
        runTest {
            val r1 = read(status = "active", revision = "r1")
            val r2 = read(status = "paused", revision = "r2")
            val snap1 = r1.sessionGoal("epoch")!!
            val snap2 = r2.sessionGoal("epoch")!!
            val gate = CompletableDeferred<Unit>()
            val owner = inlineOwner()
            val fixture =
                AuthoritySocketFixture(
                    reply = { method, _ ->
                        when (method) {
                            "session.control.read" -> r1
                            "session.control" -> r2
                            else -> error("Unexpected method $method")
                        }
                    },
                )
            val conn = fixture.attach(receivePrompts = false, control = true)
            val att = NativeAttachment("a", "a", JSONObject().put("replay_epoch", "epoch"))
            val holder =
                ChatInlineGoalQueueOwner(
                    owner = owner,
                    initialQueueReview = null,
                    initialHeld = false,
                    scope = this,
                    featuresProvider = { modern },
                    inspectDetachedProgressProvider = {},
                    attachAction = { _, block ->
                        gate.await()
                        block(conn, att)
                    },
                )
            holder.updateGoalSnapshot(snap1)
            val route = owner.controlRoute

            // Start action (goalBusy=true), then start a passive read while the action is in flight.
            holder.onPauseGoal?.invoke()
            assertTrue(holder.goalBusy)
            val (busyReadSeq, busyReadOpGen) = holder.beginPassiveGoalRead()

            // Action completes with r2 and clears goalBusy; late passive read carrying r1 must be discarded.
            gate.complete(Unit)
            advanceUntilIdle()
            assertFalse(holder.goalBusy)
            assertEquals(snap2, holder.goalSnapshot)

            holder.applyPassiveGoalRead(owner, route, busyReadSeq, busyReadOpGen, snap1)
            assertEquals(snap2, holder.goalSnapshot)
        }

    @Test
    fun inlineGoalPostWriteReconcile401TriggersUnauthorizedAndKeepsUnconfirmed() =
        runBlocking {
            val active = read(status = "active", revision = "r1").sessionGoal("epoch")!!
            var unauthorizedAuth: Int? = null
            var writes = 0
            val session =
                SessionState("s401").apply {
                    sessionId = "a"
                    botProfile = "default"
                }
            val owner =
                SessionActionOwner(
                    controller = OfflineComposerFixture().controller(),
                    session = session,
                    profile = "default",
                    auth = 1,
                    prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs(),
                    onUnauthorized = { unauthorizedAuth = it },
                    current = { true },
                )
            val fixture =
                AuthoritySocketFixture(
                    reply = { method, _ ->
                        when (method) {
                            "session.control.read" -> read(status = "active", revision = "r1")
                            "session.control" -> {
                                writes++
                                throw java.io.IOException("lost receipt")
                            }
                            else -> error("Unexpected $method")
                        }
                    },
                )
            val conn = fixture.attach(receivePrompts = false, control = true)
            val att = NativeAttachment("a", "a", JSONObject().put("replay_epoch", "epoch"))
            val outcome =
                executeInlineGoalAction(
                    owner = owner,
                    before = active,
                    action = GoalAction.Pause,
                    features = modern,
                    readGoal = { throw ApiException("expired", 401) },
                    attach = { _, block -> block(conn, att) },
                )
            assertEquals(1, writes)
            assertEquals(1, unauthorizedAuth)
            assertTrue(outcome is InlineGoalActionOutcome.Unconfirmed)
            assertNull(outcome.updated)
            assertEquals("请重新登录", outcome.notice)
        }

    @Test
    fun nonStringGoalContinuationCorruptionDoesNotThrowAndClearsSafely() {
        val backing = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val strictPrefs =
            object : SharedPreferences by backing {
                override fun getString(
                    key: String?,
                    defValue: String?,
                ): String? {
                    val value = backing.all[key] ?: return defValue
                    if (value !is String) throw ClassCastException("Expected String for $key")
                    return value
                }
            }
        val owner = inlineOwner(prefs = strictPrefs, sessionKey = "sInt", sessionId = "i")
        val nextKey = owner.key("goal-next")
        strictPrefs.edit().putInt(nextKey, 42).commit()

        assertTrue(owner.hasGoalContinuationRecord())
        assertNull(owner.goalContinuationRaw())
        assertFalse(
            owner.saveGoalContinuationIfCurrent(
                expectedRaw = null,
                expectedPresent = false,
                value = "new-value",
            ),
        )
        assertTrue(owner.hasGoalContinuationRecord())
        assertEquals(42, strictPrefs.all[nextKey])

        val revBefore = owner.session.workflow.revision
        assertTrue(
            owner.saveGoalContinuationIfCurrent(
                expectedRaw = null,
                expectedPresent = true,
                value = null,
            ),
        )
        assertFalse(owner.hasGoalContinuationRecord())
        assertEquals(revBefore + 1, owner.session.workflow.revision)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun queueControlsSliceGatesServerQueueFlagsByAuthorityAndLocksDetachedCallbacks() =
        runTest {
            var allowed = true
            var inspectCalls = 0
            var followCalls = 0
            val owner = inlineOwner(allowed = { allowed })
            val holder =
                ChatInlineGoalQueueOwner(
                    owner = owner,
                    initialQueueReview = null,
                    initialHeld = true,
                    scope = this,
                    featuresProvider = { modern },
                    inspectDetachedProgressProvider = { inspectCalls++ },
                    onFollowGoalTurnProvider = { followCalls++ },
                    initialServerQueueUnconfirmed = true,
                    initialServerQueueResuming = true,
                    initialServerQueueError = "queue error",
                )

            val activeSlice = holder.queueControlsSlice()
            assertTrue(activeSlice.serverQueue.held)
            assertTrue(activeSlice.serverQueue.unconfirmed)
            assertTrue(activeSlice.serverQueue.resuming)
            assertEquals("queue error", activeSlice.serverQueue.error)

            holder.syncDetachedHold(active = true, nowMs = 1_000L)
            val recheck = requireNotNull(holder.onRecheckDetachedHold)
            val inspect = requireNotNull(holder.onInspectDetachedProgress)
            val keepPaused = requireNotNull(holder.onKeepDetachedPaused)
            val follow = holder.onFollowGoalTurn
            val initialTick = holder.refreshTick

            // Revoked owner blocks all four detached/goal callbacks.
            allowed = false
            recheck()
            inspect()
            keepPaused()
            follow()
            assertEquals(initialTick, holder.refreshTick)
            assertEquals(0, inspectCalls)
            assertNotNull(holder.detachedHold)
            assertEquals(0, followCalls)

            // Valid owner runs recheck/inspect/follow; stale keepPaused cannot dismiss a replaced hold.
            allowed = true
            recheck()
            inspect()
            follow()
            assertEquals(initialTick + 1, holder.refreshTick)
            assertEquals(1, inspectCalls)
            assertEquals(1, followCalls)

            holder.keepDetachedPaused()
            holder.syncDetachedHold(active = true, nowMs = 9_000L)
            val newerHold = requireNotNull(holder.detachedHold)
            keepPaused()
            assertEquals(newerHold, holder.detachedHold)
            requireNotNull(holder.onKeepDetachedPaused).invoke()
            assertNull(holder.detachedHold)

            // Non-private authority clears all four synced server-queue flags.
            holder.serverQueueHeld = false
            holder.serverQueueUnconfirmed = false
            holder.serverQueueResuming = false
            holder.serverQueueError = null
            val clearedSlice = holder.queueControlsSlice()
            assertFalse(clearedSlice.serverQueue.held)
            assertFalse(clearedSlice.serverQueue.unconfirmed)
            assertFalse(clearedSlice.serverQueue.resuming)
            assertNull(clearedSlice.serverQueue.error)
        }
}
