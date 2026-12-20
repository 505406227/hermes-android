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
            JSONObject().put("replay_epoch", "epoch").put("last_sequence", 14L),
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
            .put("replay_epoch", "epoch")
            .put(
                "type",
                type,
            ).put(
                "payload",
                JSONObject().put("text", "回复 /home/private/tmp").put("task_id", taskId),
            )

    private fun page(vararg events: JSONObject) = JSONObject().put("replay_epoch", "epoch").put("events", JSONArray(events.toList()))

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
                    assertEquals("epoch", params.getString("replay_epoch"))
                    page(event())
                }
            val c = fixture.attach(receivePrompts = false, control = true)
            try {
                assertNull(received.refresh(c, snapshot.copy(sessionId = "other"), owner) {})
                val wrongConnection =
                    runCatching {
                        val other = owner.copy(accountKey = "different")
                        SideTaskReceipt
                            .accepted(
                                other,
                                snapshot,
                                token,
                                question,
                                ack,
                            )!!
                            .refresh(c, snapshot, other) {
                            }
                    }
                assertTrue(wrongConnection.isFailure)
                val result = received.refresh(c, snapshot, owner) {}!!
                assertEquals(15L, result.sequence)
                assertFalse(result.text.orEmpty().contains("/home"))
                assertEquals(listOf("session.resume", "session.events.since"), fixture.methods)
            } finally {
                c.close()
            }
        }

    @Test fun liveEventBeforeAckIsRecordedButTimeoutIsNeverCompletion() =
        runBlocking {
            val fixture = AuthoritySocketFixture()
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
