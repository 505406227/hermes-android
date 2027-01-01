package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        prefs: ChatReadingPositionStoreTest.InMemoryReadingPrefs =
            ChatReadingPositionStoreTest.InMemoryReadingPrefs(),
        allowed: () -> Boolean = { true },
    ): SessionActionOwner {
        val session =
            SessionState("s").apply {
                sessionId = "a"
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
                    before = paused.updated!!,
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
}
