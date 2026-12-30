package app.hermes.android

import kotlinx.coroutines.runBlocking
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

    @Test
    fun unknownReceiptIsActiveOnlyWhenOutcomeAndResultAreAbsentOrNull() =
        runBlocking {
            val validUnknowns =
                listOf(
                    receipt().put("status", "unknown"),
                    receipt()
                        .put("status", "unknown")
                        .put("outcome", JSONObject.NULL)
                        .put("result", JSONObject.NULL),
                )
            val invalidUnknowns =
                listOf(
                    receipt().put("status", "unknown").put("outcome", "completed"),
                    receipt().put("status", "unknown").put("outcome", ""),
                    receipt().put("status", "unknown").put("result", JSONObject().put("final_response", "x")),
                    receipt().put("status", "unknown").put("result", "text"),
                )
            for (valid in validUnknowns) {
                assertNull(session.applyObservedReceipt(turn, valid))
                assertEquals(DetachedPhase.Unknown.notice, stream.notice)
                assertEquals(NativeRecoveryAction.Reconnect, stream.recoveryAction)
                assertTrue(turn.parts.isEmpty())
                assertTrue(PromptTakeover.eligible(session, turn))
            }
            for (invalid in invalidUnknowns) {
                val failure = runCatching { session.applyObservedReceipt(turn, invalid) }.exceptionOrNull()
                assertTrue(failure is NativeTurnUnconfirmed)
            }
            val observedSession =
                SessionState("local").apply {
                    botProfile = "default"
                    sessionId = "session-a"
                    observedNative = checkpoint
                }
            val refreshes = mutableListOf<Pair<String, Boolean>>()
            val completions = mutableListOf<NativeCompletion>()
            for (valid in validUnknowns) {
                val coordinator =
                    SessionObservationCoordinator(
                        readStoredReceipt = { _, _, _, _ -> valid },
                        onClearedStaleObserved = { target, refresh -> refreshes.add(target.key to refresh) },
                        onTerminalObserved = { _, _, completion -> completions.add(completion) },
                        onUnauthorized = { error("Unexpected 401") },
                    )
                val outcome = coordinator.reconcileObservedCheckpoint(observedSession, "default", 1) { true }
                assertEquals(ObservationReconcileOutcome.StillActive(DetachedPhase.Unknown), outcome)
                assertEquals(checkpoint, observedSession.observedNative)
            }
            for (invalid in invalidUnknowns) {
                val coordinator =
                    SessionObservationCoordinator(
                        readStoredReceipt = { _, _, _, _ -> invalid },
                        onClearedStaleObserved = { target, refresh -> refreshes.add(target.key to refresh) },
                        onTerminalObserved = { _, _, completion -> completions.add(completion) },
                        onUnauthorized = { error("Unexpected 401") },
                    )
                val outcome = coordinator.reconcileObservedCheckpoint(observedSession, "default", 1) { true }
                assertEquals(ObservationReconcileOutcome.Unconfirmed, outcome)
                assertEquals(checkpoint, observedSession.observedNative)
            }
            assertTrue(refreshes.isEmpty())
            assertTrue(completions.isEmpty())
        }

    @Test
    fun pendingStopWithUnknownReceiptReportsUnconfirmedStopWithoutClaimingRunningOrStopped() {
        val stopNotice = "停止结果仍待确认，不会自动再次停止。请接管会话后再核对。"
        session.feedback.report(SessionIssue.Stop, STOP_UNKNOWN, "stop-op-1")
        assertTrue(session.feedback.pendingStop() != null)
        assertNull(session.applyObservedReceipt(turn, receipt().put("status", "unknown")))
        val notice = requireNotNull(stream.notice)
        assertEquals(stopNotice, notice)
        assertFalse(notice.contains("尚未停止"))
        assertFalse(notice.contains("仍在执行"))
        assertFalse(notice.contains("已停止"))
        assertEquals(NativeRecoveryAction.Reconnect, stream.recoveryAction)
        assertNull(stream.connection)
        assertFalse(turn.finished)
        assertTrue(session.feedback.pendingStop() != null)

        assertNull(session.applyObservedReceipt(turn, receipt().put("status", "running")))
        assertEquals("任务尚未停止。请接管会话，再核对停止请求。", stream.notice)
    }
}
