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
}
