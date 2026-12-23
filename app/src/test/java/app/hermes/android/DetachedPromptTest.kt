package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
