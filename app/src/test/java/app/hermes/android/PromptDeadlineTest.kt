package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptDeadlineTest {
    private val request = JSONObject()
        .put("prompt_id", "p")
        .put("command", "inspect")
        .put("choices", JSONArray(listOf("once", "session", "deny")))

    @Test
    fun snapshotUsesOwnerRemainingTimeRatherThanRestartingTimeout() {
        val data = JSONObject().put("timeout_s", 60)
        assertNull(data.promptDeadline(1_000))
        assertEquals(70_000L, data.put("deadline_at", 70.0).promptDeadline(1_000))
        assertEquals(2_500L, data.put("remaining_s", 1.5).promptDeadline(1_000))
        assertEquals(1_000L, data.put("remaining_s", -1).promptDeadline(1_000))
        assertEquals(70_000L, data.put("remaining_s", "300").promptDeadline(1_000))
    }

    @Test
    fun aReplayedApprovalCannotExtendConsentOrChangeItsScope() {
        val live = LiveTurn()
        val prompt = requireNotNull(nativeApproval(request))
        live.addApproval(prompt.copy(expiresAt = 5_000))
        live.addApproval(prompt.copy(expiresAt = 6_000))
        assertEquals(5_000L, live.parts.single().promptExpiry())
        live.addApproval(prompt.copy(expiresAt = 4_000))
        assertEquals(4_000L, live.parts.single().promptExpiry())
        live.addApproval(prompt.copy(command = "other"))
        assertEquals("invalid", (live.parts.single() as Part.Approval).resolved)
        assertFalse(live.parts.single().pendingQuestionOrApproval())
    }

    @Test
    fun expiredPromptsLeaveUnreadAndCannotBeApprovedEvenBeforeTheUiTicks() {
        val info = requireNotNull(nativeApproval(request.put("remaining_s", 0)))
        val approval = info.toPart()
        assertFalse(approval.canRespond("once", NativeChatContract.SessionAuthority))
        assertFalse(approval.canRespond("session", NativeChatContract.SessionAuthority))
        val question = requireNotNull(nativeSingleClarification(
            JSONObject().put("prompt_id", "q").put("question", "继续吗？")
                .put("restored", true).put("remaining_s", 0),
        ))
        assertTrue(question.restored)
        val live = LiveTurn()
        live.addApproval(info)
        live.showClarification(question)
        live.waitingApproval = true
        assertFalse(live.parts.any(Part::pendingQuestionOrApproval))
        live.expirePrompts()
        assertFalse(live.waitingApproval)
        assertEquals("expired", (live.parts.last() as Part.Clarify).resolved)
        assertEquals("invalid", (live.parts.first() as Part.Approval).resolved)
    }

    @Test
    fun onlyExplicitHoldFailureForThisSessionAndGenerationIsReported() {
        val reply = JSONObject().put("ref", JSONObject().put("session_id", "a")).put("execution_generation", 5)
        assertFalse(reply.temporaryQueueHold("a", 5))
        assertFalse(reply.put("hold_stored", "false").temporaryQueueHold("a", 5))
        assertTrue(reply.put("hold_stored", false).temporaryQueueHold("a", 5))
        assertFalse(reply.temporaryQueueHold("b", 5))
        assertFalse(reply.temporaryQueueHold("a", 4))
        assertFalse(reply.temporaryQueueHold("a", null))
    }
}
