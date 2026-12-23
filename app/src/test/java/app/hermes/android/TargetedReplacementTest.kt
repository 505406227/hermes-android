package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TargetedReplacementTest {
    private val target = RunningTarget("default", "a", "epoch", NativeAdmission("turn", 4))
    private val request = ReplacementRequest(target, "  换一项任务  ", "new-input")

    private fun receipt(
        id: String,
        status: String,
        generation: Int = 4,
    ) = JSONObject()
        .put("ref", JSONObject().put("session_id", "a"))
        .put("admission_id", id)
        .put("status", status)
        .put("execution_generation", generation)

    private fun snapshot() =
        JSONObject()
            .put("last_sequence", 12L)
            .put("replay_epoch", "epoch")
            .put("running", true)
            .put("execution_generation", 4)
            .put("queue_held", false)
            .put("pending", JSONArray().put(receipt("turn", "started")))

    private fun record() = request.confirmedAgainst(NativeAttachment("a", "a", snapshot()))!!

    @Test fun submitsExactlyOneBoundReplacementWithoutSeparateStopOrImplicitFiles() =
        runBlocking {
            val f = AuthoritySocketFixture { _, _ -> receipt("successor", "queued", 5) }
            val connection = f.attach()
            try {
                val reply = connection.submitReplacement(request) {}
                val sent = f.frames.last().getJSONObject("params")
                assertEquals("turn", sent.getString("interrupt_admission_id"))
                assertEquals("new-input", sent.getString("submission_id"))
                assertEquals("换一项任务", sent.getString("text"))
                assertFalse(sent.has("queued"))
                assertFalse(sent.has("attachments"))
                assertEquals(listOf("session.resume", "runtime.describe", "prompt.submit"), f.methods)
                val accepted = record().withReceipt(reply)
                assertEquals(ReplacementStatus.Queued, accepted.next)
                assertEquals(ReplacementStatus.Unknown, accepted.old)
                val verified =
                    accepted.withReceipt(
                        receipt("turn", "terminal").put("outcome", "interrupted"),
                        original = true,
                    )
                assertEquals(ReplacementStatus.Stopped, verified.old)
                assertEquals(ReplacementStatus.Queued, verified.next)
                assertFalse(verified.unresolved)
                assertEquals(verified, ReplacementRecord.decode(verified.encode()))
                assertFalse(verified.encode().contains("换一项任务"))
            } finally {
                connection.close()
            }
        }

    @Test fun wrongGenerationRawRpcOrLateCompletionNeverStopsASuccessor() =
        runBlocking {
            val f = AuthoritySocketFixture()
            val connection = f.attach()
            try {
                val wrong = request.copy(target = target.copy(admission = NativeAdmission("turn", 5)))
                assertTrue(runCatching { connection.submitReplacement(wrong) {} }.isFailure)
                assertTrue(runCatching { connection.call("prompt.submit", request.params()) }.isFailure)
                assertTrue(
                    runCatching {
                        connection.submitReplacement(request) { throw ApiException("revoked", 403) }
                    }.isFailure,
                )
                f.event("message.complete", JSONObject().put("status", "completed"))
                assertTrue(runCatching { connection.submitReplacement(request) {} }.isFailure)
                assertEquals(listOf("session.resume", "runtime.describe"), f.methods)
            } finally {
                connection.close()
            }
        }

    @Test fun requiresExplicitSelectionAndRechecksTheExecutionBeforeDispatch() =
        runBlocking {
            for (unverified in listOf(true, false)) {
                val fixture = AuthoritySocketFixture()
                val connection = fixture.attach()
                try {
                    fixture.durable = !unverified
                    if (!unverified) {
                        fixture.beforeDescribe = {
                            fixture.event("message.complete", JSONObject().put("status", "completed"))
                        }
                    }
                    var dispatched = false
                    assertTrue(
                        runCatching {
                            connection.submitReplacement(request) { dispatched = true }
                        }.isFailure,
                    )
                    assertFalse(dispatched)
                    assertEquals(listOf("session.resume", "runtime.describe"), fixture.methods)
                } finally {
                    connection.close()
                }
            }
        }

    @Test fun freshSnapshotRequiresTheObservedRunningAdmissionAndNoQueueHold() {
        for (invalid in listOf(
            snapshot().put("replay_epoch", "other"),
            snapshot().put("running", false),
            snapshot().put("queue_held", true),
            snapshot().put("execution_generation", 5),
            snapshot().put("pending", JSONArray().put(receipt("another", "started"))),
        )) {
            assertNull(request.confirmedAgainst(NativeAttachment("a", "a", invalid)))
        }
        assertNull(request.confirmedAgainst(NativeAttachment("b", "b", snapshot())))
        assertFalse(request.params().put("queued", true).validReplacementSubmit())
        assertFalse(request.params().put("api_text", "other").validReplacementSubmit())
        assertFalse(request.params().put("text", "/review now").validReplacementSubmit())
        assertFalse(
            request.params().put("attachments", JSONArray().put("stale")).validReplacementSubmit(),
        )
        assertFalse(request.params().put("attachments", JSONArray()).validReplacementSubmit())
        assertFalse(
            chatCallAllowed(NativeChatContract.PlainDesktop, "prompt.submit", request.params()),
        )
    }

    @Test fun receiptRecoveryMatchesIdsNotTextAndDoesNotInferWhetherTheOriginalStopped() {
        val initial = record()
        val stale = receipt("turn", "terminal", 8).put("outcome", "cancelled")
        assertEquals(initial, initial.withReceipt(stale, original = true))
        assertEquals(
            initial,
            initial.withReceipt(
                receipt("another", "terminal").put("outcome", "cancelled"),
                original = true,
            ),
        )
        assertEquals(
            initial,
            initial.withReceipt(receipt("new", "started").put("input_id", "other")),
        )
        val row = receipt("new", "started", 5).put("text", request.input).put("input_id", "other")
        val bound = initial.copy(target = target.copy(epoch = "a".repeat(32)))
        val resume = bound.page(row)
        assertEquals(bound, bound.replay(resume))
        row.put("input_id", "new-input")
        val replayed = bound.replay(resume)
        assertEquals(ReplacementStatus.Unknown, replayed.next)
        val live = replayed.withReceipt(row)
        assertEquals("new", live.newId)
        assertEquals(ReplacementStatus.Started, live.next)
        assertEquals(ReplacementStatus.Unknown, live.old)
        assertEquals(live, live.withReceipt(receipt("other", "queued")))
        val done =
            live.withReceipt(
                receipt("turn", "terminal").put("outcome", "completed"),
                original = true,
            )
        assertEquals(ReplacementStatus.Completed, done.old)
        assertEquals(done, done.withReceipt(receipt("turn", "started"), original = true))
        assertFalse(done.belongsTo("default", "other"))
        assertFalse(done.belongsTo("other", "a"))
    }

    private fun ReplacementRecord.page(entry: JSONObject): JSONObject {
        val event =
            JSONObject()
                .put("type", "session.info")
                .put("session_id", this.target.sessionId)
                .put("replay_epoch", this.target.epoch)
                .put("seq", firstSequence + 1)
                .put("payload", JSONObject().put("pending", JSONArray().put(entry)))
        return JSONObject().put("events", JSONArray().put(event)).put("replay_epoch", this.target.epoch)
    }

    @Test fun delayedReplacementCheckReadsOnlyTheOldAndNewAdmissionsAndCannotResume() =
        runBlocking {
            val record = record().copy(target = target.copy(epoch = "a".repeat(32)))
            val calls = mutableListOf<String>()
            val row = receipt("next", "queued", 5).put("input_id", request.submissionId)
            val after =
                record.inspect(
                    current = { true },
                    events = { args ->
                        assertEquals(record.target.epoch, args.getString("replay_epoch"))
                        assertEquals(record.firstSequence, args.getLong("last_sequence"))
                        calls += "events"
                        record.page(row)
                    },
                    receipt = { admission ->
                        calls += admission
                        if (admission == "turn") receipt("turn", "terminal").put("outcome", "cancelled") else row
                    },
                )
            assertEquals(listOf("turn", "events", "next"), calls)
            assertEquals(ReplacementStatus.Stopped, after.old)
            assertEquals(ReplacementStatus.Queued, after.next)
            calls.clear()
            val done =
                after.inspect({ true }, { error("Already identified") }) { admission ->
                    calls += admission
                    receipt(admission, "terminal", 5).put("outcome", "completed")
                }
            assertEquals(listOf("next"), calls)
            assertEquals(ReplacementStatus.Completed, done.next)
            assertEquals(done, done.inspect({ true }, { error("No replay") }) { error("No receipt") })
            var running = true
            val stale =
                runCatching {
                    record.inspect({ running }, { error("Revoked") }) {
                        running = false
                        receipt("turn", "terminal").put("outcome", "cancelled")
                    }
                }
            assertTrue(stale.exceptionOrNull() is NativeTurnUnconfirmed)
        }

    @Test fun anotherBotOrConflictingEchoCannotSettleEitherHalf() {
        val record = record()
        for (original in listOf(true, false)) {
            val id = if (original) "turn" else "next"
            for ((field, echo) in listOf(
                "accepted" to false,
                "success" to false,
                "ok" to "true",
                "session_id" to "other",
                "profile" to "other",
                "profile_id" to "other",
                "interrupt_admission_id" to "changed",
                "replay_epoch" to "changed",
            )) {
                val top = receipt(id, "started").put(field, echo)
                val ref = receipt(id, "started").apply { getJSONObject("ref").put(field, echo) }
                assertEquals(record, record.withReceipt(top, original))
                assertEquals(record, record.withReceipt(ref, original))
            }
        }
        val crossed = receipt("next", "started").apply { getJSONObject("ref").put("submission_id", "old") }
        assertEquals(record, record.withReceipt(crossed))
    }
}
