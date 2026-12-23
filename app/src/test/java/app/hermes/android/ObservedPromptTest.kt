package app.hermes.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ObservedPromptTest {
    private val checkpoint = NativeCheckpoint("a".repeat(32), 0L, "known", maybeAccepted = true)
    private val stream = NativeTurnStream(checkpoint).apply { bind("known", 3L) }
    private val turn = LiveTurn().apply { native = stream }
    private val session =
        SessionState("local").apply {
            botProfile = "default"
            sessionId = "session-a"
            observedNative = checkpoint
            live = turn
        }

    private fun receipt() =
        JSONObject()
            .put("ref", JSONObject().put("session_id", "session-a"))
            .put("admission_id", "known")
            .put("execution_generation", 3)
            .put("status", "running")

    @Test
    fun readingProgressNeverTakesOverAndCompletionUsesOnlyTheExactResult() {
        assertFalse(PromptTakeover.eligible(session, turn))
        assertNull(session.applyObservedReceipt(turn, receipt()))
        assertEquals(NativeRecoveryAction.Reconnect, stream.recoveryAction)
        assertEquals(DetachedPhase.Running.notice, stream.notice)
        assertNull(stream.connection)
        assertTrue(PromptTakeover.eligible(session, turn))
        assertTrue(turn.parts.isEmpty())
        val finished =
            receipt()
                .put("status", "terminal")
                .put("outcome", "completed")
                .put(
                    "result",
                    JSONObject().put("final_response", "已完成").put(
                        "persisted_turn",
                        JSONObject().put("user_row_id", 8).put("final_assistant_row_id", 9),
                    ),
                )
        val result = requireNotNull(session.applyObservedReceipt(turn, finished))
        assertEquals(9L, result.assistantRowId)
        assertEquals("completed", result.status)
        assertEquals("已完成", turn.streamedText)
        assertNull(stream.connection)
    }

    @Test
    fun rejectsAnotherExecutionSessionOrProfileAndAChangedOrWithdrawnTarget() {
        stream.recoveryAction = NativeRecoveryAction.Reconnect
        for (bad in listOf(
            receipt().put("admission_id", "another"),
            receipt().put("profile", "other"),
            receipt().put("profile_name", "other"),
            receipt().put("ref", JSONObject().put("session_id", "other")),
            receipt().put("replay_epoch", "b".repeat(32)),
            receipt().put("execution_generation", 4),
            receipt().apply { remove("execution_generation") },
            receipt().put("status", "terminal"),
            receipt().put("success", false),
        )) {
            assertTrue(runCatching { session.applyObservedReceipt(turn, bad) }.exceptionOrNull() is NativeTurnUnconfirmed)
        }
        assertTrue(turn.parts.isEmpty())
        assertTrue(PromptTakeover.eligible(session, turn))
        session.observedNative = checkpoint.copy(admissionId = "another")
        assertFalse(PromptTakeover.eligible(session, turn))
        session.observedNative = checkpoint
        session.nativePending = checkpoint
        assertFalse(PromptTakeover.eligible(session, turn))
        session.nativePending = null
        session.holdForAccessLoss()
        assertFalse(PromptTakeover.eligible(session, turn))
        assertTrue(runCatching { session.applyObservedReceipt(turn, receipt()) }.isFailure)
    }
}
