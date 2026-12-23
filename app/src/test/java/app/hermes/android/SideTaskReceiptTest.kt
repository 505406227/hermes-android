package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SideTaskReceiptTest {
    private val epoch = "a".repeat(32)
    private val owner = NativeUploadOwner("synthetic", "default")
    private val id = "btw_012abc"
    private val token = "5".repeat(32)
    private val question =
        SelectedSideFiles(
            SideDestination.Question,
            "不应写进回执",
            listOf(
                ComposerAttachment("private", "private.png", "image/png", 1000L),
            ),
        )
    private val snapshot =
        NativeAttachment(
            "a",
            "a",
            JSONObject().put("replay_epoch", epoch).put("last_sequence", 14L),
        )
    private val ack =
        JSONObject()
            .put(
                "task_id",
                id,
            ).put("path", "/host/tmp/private.png")
            .put("token", "hidden")
    private val received = SideTaskReceipt.accepted(owner, snapshot, token, question, ack)!!

    private fun event(
        taskId: String = id,
        type: String = "btw.complete",
        seq: Long = 15L,
    ): JSONObject =
        JSONObject()
            .put(
                "session_id",
                "a",
            ).put("profile", "default")
            .put("seq", seq)
            .put("replay_epoch", epoch)
            .put(
                "type",
                type,
            ).put(
                "payload",
                JSONObject().put("text", "回复 /home/private/tmp").put("task_id", taskId),
            )

    private fun page(vararg events: JSONObject) = JSONObject().put("replay_epoch", epoch).put("events", JSONArray(events.toList()))

    @Test fun coldStorageIsScopedAndRetainsNoSensitivePayloads() {
        val raw = SideTaskReceipt.encode(listOf(received))
        for (sensitive in listOf(
            "synthetic",
            "private",
            "不应写进回执",
            "hidden",
            "/host/",
        )) {
            assertFalse(raw.contains(sensitive))
        }
        val cold = SideTaskReceipt.decode(raw, owner, "a")!!.single()
        assertEquals(received, cold)
        assertNull(cold.completedAt)
        assertEquals(1, cold.count)
        assertNull(SideTaskReceipt.decode(raw, owner.copy(profile = "other"), "a"))
        assertNull(SideTaskReceipt.decode(raw, owner.copy(accountKey = "different"), "a"))
        assertNull(SideTaskReceipt.decode(raw, owner, "b"))
        assertNull(SideTaskReceipt.decode(SideTaskReceipt.encode(listOf(cold, cold)), owner, "a"))
        assertNull(SideTaskReceipt.decode("{}", owner, "a"))
        for (invalid in listOf(
            "",
            "bg_111bbb",
            "/tmp/private",
            "btw_012abc ",
            "btw_000000?token=x",
        )) {
            assertNull(
                SideTaskReceipt.accepted(
                    owner,
                    snapshot,
                    token,
                    question,
                    JSONObject().put("task_id", invalid),
                ),
            )
        }
        assertNull(
            SideTaskReceipt.accepted(
                owner,
                snapshot,
                token,
                question,
                JSONObject(ack.toString()).put("session_id", "bad"),
            ),
        )
    }

    @Test fun onlyTheSameTaskAndReplayCanResolveTheTicket() {
        for (wrong in listOf(
            page(event().put("session_id", "b")),
            page(event().put("accepted", false)),
            page(event()).put("success", false),
            page(event()).put("ref", JSONObject().put("profile", "changed")),
            page(event().put("profile", "bot")),
            page(
                event().put("replay_epoch", "changed"),
            ),
            page(event()).put("replay_epoch", "new"),
            page(event()).put("truncated", true),
            page(event()).put("snapshot_required", true),
            page(
                event(id, "background.complete"),
            ),
            page(event("btw_999999")),
            page(event(seq = 14)),
            page(event(), event()),
            page(event().put("seq", JSONObject.NULL)),
        )) {
            assertNull(received.replay(owner, "a", wrong))
        }
        assertEquals(received, received.withResult(SideTaskResult("wrong", null, "new", 21)))
        val answer = received.replay(owner, "a", page(event("btw_777777"), event()))!!
        assertFalse(answer.text.orEmpty().contains("/home"))
        val done = received.withResult(answer)
        assertEquals(15L, done.completedAt)
        assertNull(done.replay(owner, "a", page(event(seq = 16))))
        assertEquals(
            done,
            SideTaskReceipt.decode(SideTaskReceipt.encode(listOf(done)), owner, "a")!!.single(),
        )
    }

    @Test fun realSocketReplayPreservesSequenceAndOnlyMakesAnAuthorizedRead() =
        runBlocking {
            val fixture =
                AuthoritySocketFixture { method, params ->
                    assertEquals("session.events.since", method)
                    assertEquals(14L, params.getLong("last_sequence"))
                    assertEquals(epoch, params.getString("replay_epoch"))
                    page(event())
                }
            val initial = fixture.attach(receivePrompts = false, control = true)
            val before = fixture.frames.size
            val c = fixture.socket.acquire(false, workspace = NativeWorkspaceAccess.RequestLookup(owner.profile, "a"))
            try {
                suspend fun checkEntry(
                    entry: SideTaskReceipt,
                    identity: NativeUploadOwner,
                    sid: String,
                ): SideTaskResult? =
                    entry.refresh(identity, sid, {
                        c.verifyUploadOwner(identity)
                        true
                    }) { params ->
                        c.call("session.events.since", params) { c.verifyUploadOwner(identity) }
                    }

                assertNull(checkEntry(received, owner, "other"))
                val wrongConnection =
                    runCatching {
                        val other = owner.copy(accountKey = "different")
                        val record = requireNotNull(SideTaskReceipt.accepted(other, snapshot, token, question, ack))
                        checkEntry(record, other, "a")
                    }
                assertTrue(wrongConnection.isFailure)
                val result = requireNotNull(checkEntry(received, owner, "a"))
                assertEquals(15L, result.sequence)
                assertFalse(result.text.orEmpty().contains("/home"))
                assertEquals(listOf("session.events.since"), fixture.methods.drop(before))
                assertNull(c.subscription)
                var current = true
                assertTrue(
                    runCatching {
                        received.refresh(owner, "a", { current }) {
                            current = false
                            page(event())
                        }
                    }.exceptionOrNull() is NativeTurnUnconfirmed,
                )
            } finally {
                c.close()
                initial.close()
            }
        }

    @Test fun conflictingLiveOrReplayedTaskEventsNeverSurviveRedaction() =
        runBlocking {
            var current = event()
            val fixture =
                AuthoritySocketFixture(
                    target = RunningTarget(owner.profile, snapshot.sessionId, epoch, NativeAdmission("turn", 4)),
                ) { method, _ ->
                    assertEquals("session.events.since", method)
                    page(current)
                }
            var signals = 0
            fixture.onBtwSignal = { signals++ }
            fixture.onBackgroundSignal = { signals++ }
            val initial = fixture.attach(receivePrompts = false, control = true)
            val c = fixture.socket.acquire(false, workspace = NativeWorkspaceAccess.RequestLookup(owner.profile, "a"))

            suspend fun deliver(frame: JSONObject): JSONObject {
                current = frame
                fixture.socket.onMessage(
                    fixture,
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("method", "event")
                        .put("params", frame)
                        .toString(),
                )
                return c.call(
                    "session.events.since",
                    JSONObject().put("session_id", "a").put("replay_epoch", epoch).put("last_sequence", 14L),
                )
            }
            try {
                for ((type, task) in listOf("btw.complete" to id, "background.complete" to "bg_123456")) {
                    val baseline = signals

                    fun body(
                        key: String,
                        value: Any,
                    ) = event(task, type).apply { getJSONObject("payload").put(key, value) }
                    for (frame in listOf(
                        body("session_id", "b"),
                        body("profile", "other"),
                        body("replay_epoch", "old"),
                        body("error", true),
                        body("error", false),
                        body("error", JSONObject()),
                        body("error", 7),
                        body("ref", JSONObject().put("error", false)),
                        event(task, type).put("ref", JSONObject().put("error", false)),
                        event(task, type).put("error", false),
                        body("ref", JSONObject().put("session_id", "b")),
                        body("ref", JSONObject().put("accepted", false)),
                        body("ref", JSONObject().put("ref", JSONObject().put("accepted", false))),
                        event(task, type).put("ref", JSONObject().put("accepted", false)),
                        event(task, type).put("ref", JSONObject().put("task_id", "btw_112233")),
                        event(task, type).put("ref", JSONObject().put("replay_epoch", "other")),
                        event(task, type).put("status", "declined"),
                    )) {
                        assertNull(received.replay(owner, "a", page(frame)))
                        val blocked = deliver(frame)
                        assertTrue(blocked.optBoolean("snapshot_required"))
                        assertEquals(0, blocked.getJSONArray("events").length())
                        assertEquals(baseline, signals)
                    }
                    val ok = deliver(event(task, type))
                    assertEquals(baseline + 1, signals)
                    val result = ok.getJSONArray("events").getJSONObject(0).getJSONObject("payload")
                    assertEquals(task, result.getString("task_id"))
                    assertFalse(result.getString("text").contains("/home"))
                    val failed =
                        deliver(body("error", "private failure"))
                            .getJSONArray("events")
                            .getJSONObject(0)
                            .getJSONObject("payload")
                    assertTrue(failed.has("error") && !failed.has("text") && !failed.toString().contains("private"))
                    assertEquals(baseline + 2, signals)
                }
            } finally {
                c.close()
                initial.close()
            }
        }

    @Test fun liveEventBeforeAckIsRecordedButTimeoutIsNeverCompletion() =
        runBlocking {
            val fixture =
                AuthoritySocketFixture(
                    target = RunningTarget(owner.profile, snapshot.sessionId, epoch, NativeAdmission("turn", 4)),
                )
            assertNull(received.withResult(SideTaskResult("old epoch", null, "b".repeat(32), 16L)).completedAt)
            val btw = BtwCorrelator()
            val bg = BackgroundTaskCorrelator()
            val key = BtwCorrelationKey(1, "default", "a", 0, id)
            fixture.onBtwSignal = { btw.onNotification(1, it) }
            fixture.onBackgroundSignal = { bg.onNotification(1, it) }
            val c = fixture.attach(receivePrompts = false, control = true)
            try {
                var record = received
                fixture.event(
                    "btw.complete",
                    JSONObject().put("task_id", id).put("text", "正确"),
                    seq = 16,
                )
                assertEquals(
                    "正确",
                    btw
                        .awaitResult(key, "问题", 100) {
                            record = record.withResult(it)
                        }.answer,
                )
                assertEquals(16L, record.completedAt)
                val bgId = "bg_111eee"
                val task =
                    SideTaskReceipt.accepted(
                        owner,
                        snapshot,
                        token,
                        question.copy(destination = SideDestination.Background),
                        JSONObject().put("task_id", bgId),
                    )!!
                var saved = task
                bg.awaitResult(key.copy(taskId = bgId), "后台", 1) { fail("timeout") }
                assertNull(saved.completedAt)
                fixture.event(
                    "background.complete",
                    JSONObject().put("task_id", bgId).put("text", "已收到"),
                    seq = 19,
                )
                val item =
                    bg.awaitResult(key.copy(taskId = bgId), "后台", 100) {
                        saved =
                            saved.withResult(it)
                    }
                assertEquals("已收到", item.text)
                assertEquals(19L, saved.completedAt)
                assertEquals(listOf("session.resume"), fixture.methods)
            } finally {
                c.close()
            }
        }
}
