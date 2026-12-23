package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptActionReceiptTest {
    private val trace = PromptActionReceipt("a", "epoch", 13, "my-command", "prior")

    private val witness = NativeAttachment("a", "a", snapshot())

    private fun row(
        status: String = "queued",
        outcome: String? = null,
        id: String = "new",
    ) = JSONObject()
        .put(
            "ref",
            JSONObject().put("session_id", "a"),
        ).put("admission_id", id)
        .put("input_id", trace.submission)
        .put("status", status)
        .put("outcome", outcome)
        .put("text", "重复正文")

    private fun snapshot(vararg rows: JSONObject) =
        JSONObject()
            .put("replay_epoch", "epoch")
            .put("pending", JSONArray(rows.toList()))
            .put("last_sequence", 19)

    private fun page(
        item: JSONObject,
        session: String = "a",
        epoch: String = "epoch",
        seq: Int = 14,
    ) = JSONObject().put("replay_epoch", "epoch").put(
        "events",
        JSONArray().put(
            JSONObject()
                .put(
                    "profile",
                    "default",
                ).put("session_id", session)
                .put("replay_epoch", epoch)
                .put("seq", seq)
                .put("type", "session.info")
                .put("payload", snapshot(item)),
        ),
    )

    @Test fun coldQueueEditUsesOnlyItsOwnReplacementIdentity() {
        val before = ServerQueueEdit("prior", "重复正文", trace.submission, true, trace, "epoch")
        val restored = ServerQueueEdit.decode(before.encode())!!
        assertEquals(before, restored)
        assertFalse(restored.compatible("another", "epoch"))
        assertFalse(restored.compatible("a", "another"))
        assertFalse(restored.copy(receipt = null).compatible("a", "epoch"))
        assertTrue(restored.compatible("a", "epoch"))
        val record = restored.receipt!!
        assertEquals(record, record.snapshot("default", witness, snapshot(row().put("input_id", "other"))))
        assertEquals(record, record.snapshot("default", witness, snapshot(row(), row(id = "another"))))
        assertEquals(record, record.withReceipt("default", witness, row(id = "prior")))
        assertEquals(record, record.withReceipt("default", witness, row().put("submission_id", "other")))
        assertEquals(record, record.snapshot("default", witness, snapshot(row()).put("replay_epoch", "new")))
        assertEquals(
            record,
            record.withReceipt("default", witness, row().put("ref", JSONObject().put("session_id", "b"))),
        )
        val started = record.snapshot("default", witness, snapshot(row("started")))
        assertEquals(ActionStatus.Started, started.status)
        assertEquals(started, started.withReceipt("default", witness, row()))
        assertEquals(started, started.withReceipt("default", witness, row("terminal", "completed", "other")))
        assertEquals(
            ActionStatus.Completed,
            started.withReceipt("default", witness, row("terminal", "completed")).status,
        )
    }

    @Test fun sameEpochReplayAndExactReceiptRecoverAnEditAfterItLeftTheQueue() =
        runBlocking {
            val fixture =
                AuthoritySocketFixture { method, params ->
                    when (method) {
                        "session.events.since" -> {
                            assertEquals(trace.sequence, params.getLong("last_sequence"))
                            assertEquals(trace.epoch, params.getString("replay_epoch"))
                            page(row())
                        }
                        "prompt.receipt" -> {
                            assertEquals("new", params.getString("admission_id"))
                            row("terminal", "completed")
                        }
                        else -> JSONObject()
                    }
                }
            val handle = fixture.attach(receivePrompts = false, control = true)
            try {
                val after = trace.refresh(handle, NativeAttachment("a", "a", snapshot())) {}
                assertEquals(ActionStatus.Completed, after.status)
                assertEquals("new", after.admission)
                assertEquals(after, PromptActionReceipt.decode(after.json()))
                assertEquals(after, after.refresh(handle, NativeAttachment("a", "a", snapshot())) {})
                assertEquals(
                    listOf("session.resume", "session.events.since", "prompt.receipt"),
                    fixture.methods,
                )
            } finally {
                handle.close()
            }
        }

    @Test fun theNextExactReadCanConfirmSteeringOrReturnToQueue() =
        runBlocking {
            val running = trace.withReceipt("default", witness, row("started"))
            val steered = running.withReceipt("default", witness, row("terminal", "steered"))
            assertEquals(ActionStatus.Steered, steered.status)
            assertTrue(steered.status.terminal && steered.label.contains("插话"))
            assertEquals(steered, PromptActionReceipt.decode(steered.json()))
            assertEquals(running, running.withReceipt("default", witness, row()))
            assertEquals(running, running.snapshot("default", witness, snapshot(row())))
            val goal = running.copy(original = "")
            assertEquals(ActionStatus.Ended, goal.withReceipt("default", witness, row("terminal", "steered")).status)
            var fresh = row(id = "another")
            val fixture =
                AuthoritySocketFixture { method, params ->
                    if (method == "prompt.receipt") {
                        assertEquals("new", params.getString("admission_id"))
                        fresh
                    } else {
                        JSONObject()
                    }
                }
            val handle = fixture.attach(receivePrompts = false, control = true)
            try {
                val attached = NativeAttachment("a", "a", snapshot())
                assertEquals(running, running.refresh(handle, attached) {})
                fresh = row()
                assertEquals(ActionStatus.Queued, running.refresh(handle, attached) {}.status)
                assertEquals(goal, goal.refresh(handle, attached) {})
                assertEquals(steered, steered.refresh(handle, attached) {})
                assertEquals(3, fixture.methods.count { it == "prompt.receipt" })
            } finally {
                handle.close()
            }
        }

    @Test fun wrongOrIncompleteReplayDoesNotGuessOrRetry() {
        for (replay in listOf(
            page(row(), epoch = "other"),
            page(row(), session = "other"),
            page(row(), seq = 13),
            page(row()).put("truncated", true),
            page(row()).put("snapshot_required", true),
            page(row().put("input_id", "other")),
            page(row(id = "prior")),
        )) {
            assertEquals(trace, trace.replay("default", witness, replay))
        }
        assertNull(PromptActionReceipt.decode(trace.json().put("sequence", -1)))
        assertNull(PromptActionReceipt.decode(trace.json().put("status", "Completed")))
    }

    @Test fun resumeTicketRemainsLockedAfterAdmissionAndDistinguishesLaterCancellation() {
        val record = trace.copy(original = "").withReceipt("default", witness, row())
        val prompt =
            GoalContinuation(
                "epoch",
                "revision",
                "标题",
                "正文",
                "token",
                trace.submission,
                true,
                record,
            )
        val afterRestart = GoalContinuation.decode(prompt.encode())!!
        assertTrue(afterRestart.attempted)
        assertEquals(ActionStatus.Queued, afterRestart.receipt!!.status)
        val cancelled = afterRestart.receipt.withReceipt("default", witness, row("terminal", "cancelled"))
        assertEquals(ActionStatus.Cancelled, cancelled.status)
        assertTrue(cancelled.label.contains("取消"))
        assertEquals(cancelled, cancelled.withReceipt("default", witness, row("started")))
        assertEquals(ActionStatus.Refused, record.withReceipt("default", witness, row("terminal", "refused")).status)
        assertEquals(ActionStatus.Failed, record.withReceipt("default", witness, row("terminal", "failed")).status)
        val malformed =
            JSONObject(
                prompt.encode(),
            ).put("receipt", trace.json().put("submission", "not-mine")).put("attempted", false)
        val damaged = GoalContinuation.decode(malformed.toString())!!
        assertTrue(damaged.attempted)
        assertNull(damaged.receipt)
    }

    @Test fun receiptContradictionsAndOtherBotsCannotConfirmAReplacementOrGoal() {
        for (subject in listOf(trace, trace.copy(original = ""))) {
            for ((field, value) in listOf(
                "success" to false,
                "accepted" to false,
                "ok" to "true",
                "error" to "denied",
                "session_id" to "other",
                "profile" to "second",
                "bot_profile" to "second",
                "profile_name" to "second",
                "profile_id" to "second",
                "replay_epoch" to "next",
                "submission_id" to "another",
                "input_id" to "another",
            )) {
                val top = row().put(field, value)
                val nested = row().apply { getJSONObject("ref").put(field, value) }
                for (bad in listOf(top, nested)) {
                    assertEquals(subject, subject.withReceipt("default", witness, bad))
                    assertEquals(subject, subject.snapshot("default", witness, snapshot(bad)))
                    assertEquals(subject, subject.replay("default", witness, page(bad)))
                }
            }
            for ((field, value) in listOf(
                "status" to "started",
                "admission_id" to "prior",
                "ref" to JSONObject(),
                "outcome" to "completed",
            )) {
                val nested = row().apply { getJSONObject("ref").put(field, value) }
                assertEquals(subject, subject.withReceipt("default", witness, nested))
            }
            val prior = witness.copy(snapshot = snapshot().put("profile_id", "/opaque/first"))
            val mismatch = row().apply { getJSONObject("ref").put("profile_id", "/opaque/second") }
            assertEquals(subject, subject.withReceipt("default", prior, mismatch))
            val history = page(row()).apply { getJSONArray("events").getJSONObject(0).put("profile", "second") }
            assertEquals(subject, subject.replay("default", witness, history))
            val failure = row("terminal", "failed").put("result", JSONObject().put("success", false))
            assertEquals(ActionStatus.Failed, subject.withReceipt("default", witness, failure).status)
        }
    }

    @Test fun lookingUpAnEarlierContinuationNeedsOnlyBoundEventsThenTheOneKnownReceipt() =
        runBlocking {
            val scope = trace.copy(original = "", epoch = "a".repeat(32))
            val requests = mutableListOf<String>()
            val events =
                page(row(), epoch = scope.epoch).apply {
                    put("replay_epoch", scope.epoch)
                    getJSONArray("events").getJSONObject(0).getJSONObject("payload").put("replay_epoch", scope.epoch)
                }
            val accepted =
                scope.readDetached(
                    "default",
                    readEvents = {
                        requests += "events"
                        assertEquals(scope.sequence, it.getLong("last_sequence"))
                        events
                    },
                    readReceipt = {
                        requests += it
                        row("started")
                    },
                )
            assertEquals(ActionStatus.Started, accepted.status)
            assertEquals(listOf("events", "new"), requests)
            val finished = accepted.readDetached("default", { error("Already confirmed") }) { row("terminal", "completed") }
            assertEquals(ActionStatus.Completed, finished.status)
            val confused =
                accepted.readDetached("default", { error("Already confirmed") }) {
                    row("terminal", "completed").apply { getJSONObject("ref").put("profile", "other") }
                }
            assertEquals(accepted, confused)
        }
}
