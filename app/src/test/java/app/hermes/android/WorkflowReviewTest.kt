package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowReviewTest {
    private val current =
        JSONObject()
            .put(
                "control",
                JSONObject()
                    .put("revision", "r1")
                    .put("loop", JSONObject.NULL)
                    .put("heartbeat", JSONObject.NULL)
                    .put("goal", JSONObject().put("title", "目标一").put("status", "active")),
            ).sessionGoal("epoch")!!
    private val prompt = "继续处理🌲"
    private val token = "12.0:17:${prompt.codePointCount(
        0,
        prompt.length,
    )}:${phoneTextDigest(prompt)}"
    private val response = SafeWorkflowDispatchResult.SendTurn(prompt, "/goal resume", token)

    @Test fun directGoalCommandsCannotBecomeOrdinarySubmissions() {
        for (arg in listOf("resume", "continue 3", "unpause +5", "RESUME 12", "Continue\n8")) {
            val row =
                WorkflowReview("goal", "  /GOAL  $arg  ", "epoch", "operation", attempted = true)
            assertTrue(row.resume)
            assertEquals(arg, row.argument)
            assertNull(row.unavailable())
            assertEquals(row, WorkflowReview.decode(row.encode()))
            val next = row.continuation(response, current)!!
            assertEquals(token, next.token)
            assertTrue(next.params("a").validGoalContinuation())
            assertTrue(current.accepts(next))
            assertFalse(current.copy(revision = "changed").accepts(next))
            assertFalse(current.copy(epoch = "new").accepts(next))
            assertNull(row.continuation(response, current.copy(goal = null)))
            assertNull(row.continuation(response, current.copy(epoch = "new")))
            val legacy = response.copy(goalResume = null)
            assertFalse(row.continuation(legacy, current)!!.params("a").validGoalContinuation())
            assertFalse(row.generated(legacy, current).acceptsGenerated("epoch", current))
            assertFalse(row.generated(response, null).acceptsGenerated("epoch", current))
            assertFalse(row.generated(response, current).acceptsGenerated("epoch", current))
        }
    }

    @Test fun deferredGoalOnlyUsesTokenNotTheNewEditor() =
        runBlocking {
            val request = WorkflowReview("goal", "/goal RESUME", "epoch", "operation")
            val session = SessionState("a").apply { input = request.input }
            assertTrue(request.sameEditor(session))
            session.saveComposer(
                session.queue,
                attachments = listOf(ComposerAttachment("new", "new.png", "image/png", 10)),
            )
            assertFalse(request.sameEditor(session))
            session.input = "另一条消息"
            assertFalse(request.sameEditor(session))
            val next = request.continuation(response, current)!!
            val gateway = AuthoritySocketFixture()
            val socket = gateway.attach(receivePrompts = false, control = true)
            assertFalse(gateway.methods.contains("prompt.submit"))
            try {
                socket.startGoalContinuation("a", current, next) {}
                val frames = gateway.frames.filter { it.opt("method") == "prompt.submit" }
                val params = frames.single().getJSONObject("params")
                assertEquals(token, params.getString("goal_resume"))
                assertEquals(prompt, params.getString("text"))
                assertEquals("operation", params.getString("submission_id"))
                assertFalse(params.has("attachments"))
                assertFalse(params.has("reply_to"))
                assertEquals("另一条消息", session.input)
                assertEquals("new", session.draftAttachments.single().id)
            } finally {
                socket.close()
            }
        }

    @Test fun generatedPromptsAreBoundToTheOriginalEpochAndStayLockedAfterAnUncertainWrite() {
        val request = WorkflowReview("plan", "/plan 检查", "epoch", "operation")
        val next = request.generated(response.copy(goalResume = null), null)
        assertTrue(next.acceptsGenerated("epoch", null))
        assertFalse(next.acceptsGenerated("other", null))
        assertFalse(
            WorkflowReview
                .decode(
                    next.copy(attempted = true).encode(),
                )!!
                .acceptsGenerated("epoch", null),
        )
        assertFalse(request.generated(response, null).acceptsGenerated("epoch", null))
        val kickoff =
            request
                .copy(
                    name = "goal",
                    input = "/goal -- 新任务",
                ).generated(response.copy(goalResume = null), current)
        assertTrue(kickoff.acceptsGenerated("epoch", current))
        assertFalse(kickoff.acceptsGenerated("epoch", current.copy(revision = "changed")))
        assertNotNull(request.copy(input = "/plan " + "🌲".repeat(2001)).unavailable())
        assertNull(request.copy(input = "/plan " + "🌲".repeat(2000)).unavailable())
    }

    @Test fun shortcutsUseIdenticalCaseAndWhitespaceRulesWithOrWithoutAttachments() {
        for (target in SideDestination.entries) {
            val typed = " \t${target.prefix.uppercase()} \n 说明  "
            assertEquals(target, SideDestination.parse(typed))
            assertEquals("说明", target.argument(typed))
            assertEquals("说明", SideAttachmentDraft(null, typed, emptyList(), target).prompt)
            assertNull(SideDestination.parse(target.prefix + "-not-the-command"))
        }
        assertTrue(SideDestination.Refine.effect.contains("记忆"))
        assertTrue(SideDestination.Refine.effect.contains("技能"))
    }
}
