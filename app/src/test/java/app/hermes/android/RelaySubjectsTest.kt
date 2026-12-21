package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RelaySubjectsTest {
    private val event = RelayEvent("d".repeat(64), "s1", "reply", 1, 1000, 1600)

    private fun answer(
        id: Long,
        time: Double,
    ) = JSONObject()
        .put("id", id)
        .put("timestamp", time)
        .put("role", "assistant")
        .put("content", "private reply")

    private fun history() =
        JSONObject()
            .put("profile", "rose")
            .put("session_id", "s1")
            .put("pagination", JSONObject().put("order", "latest").put("limit", 32).put("offset", 0))
            .put(
                "messages",
                JSONArray()
                    .put(answer(10, 998.9))
                    .put(answer(12, 1000.1))
                    .put(answer(13, 1000.2).put("role", "user"))
                    .put(answer(15, 1000.6).put("tool_calls", JSONArray().put(JSONObject())))
                    .put(answer(17, 1000.9))
                    .put(answer(21, 1010.7)),
            )

    @Test
    fun onlyPhysicalAnswerRowsThatExistedAtTheOriginalHintCanBeBound() =
        runBlocking {
            withDashboardTestApi { server, api ->
                server.enqueue(MockResponse().setBody(history().toString()))
                var guards = 0
                val rows = api.relayRows(event, "rose") { guards++ }
                val request = requireNotNull(server.takeRequest().requestUrl)
                assertEquals("/api/sessions/s1/messages", request.encodedPath)
                assertEquals("false", request.queryParameter("inline_images"))
                assertEquals("rose", request.queryParameter("profile"))
                assertEquals("latest", request.queryParameter("order"))
                assertEquals(2, guards)
                assertEquals(listOf(17L, 12L), event.nearestAnswers(rows).map { it.id })
                assertEquals(listOf(10L), event.copy(created = 998).nearestAnswers(rows).map { it.id })
                assertEquals(listOf(21L), event.copy(created = 1011).nearestAnswers(rows).map { it.id })
                assertTrue(event.copy(created = 990).nearestAnswers(rows).isEmpty())
                assertFalse(rows.toString().contains("private reply"))
                val wrong = history().put("profile", "lily")
                server.enqueue(MockResponse().setBody(wrong.toString()))
                assertTrue(runCatching { api.relayRows(event, "rose") {} }.isFailure)
                server.enqueue(MockResponse().setBody(history().toString()))
                assertTrue(runCatching { api.relayRows(event, "rose") { check(++guards < 4) } }.isFailure)
            }
        }

    @Test
    fun onlyAPositiveExplicitServerWatermarkProvidesReadEvidence() =
        runBlocking {
            withDashboardTestApi { server, api ->
                for (value in listOf(null, 0, "1002", -1)) {
                    val row =
                        JSONObject()
                            .put("id", "s1")
                            .put("profile", "rose")
                            .put("unread", false)
                            .put("last_read_at", value)
                    server.enqueue(MockResponse().setBody(row.toString()))
                    assertNull(api.relaySession("rose", "s1").second)
                }
                server.enqueue(MockResponse().setBody(JSONObject().put("id", "s1").put("last_read_at", 1002.4).toString()))
                assertEquals(1002.4, api.relaySession("rose", "s1").second)
            }
        }

    @Test
    fun identicalRowsAndRequestIdsRemainScopedToTheActualAccountAndBot() {
        val rose = relayScope("owner", "rose", "a".repeat(64))
        val lily = relayScope("owner", "lily", "a".repeat(64))
        val other = relayScope("other", "rose", "a".repeat(64))
        val original = relayStamp(rose, "s1", "row:1")
        assertNotEquals(original, relayStamp(lily, "s1", "row:1"))
        assertNotEquals(original, relayStamp(other, "s1", "row:1"))
        assertNotEquals(original, relayStamp(rose, "s2", "row:1"))
        assertNotEquals(original, relayStamp(rose, "s1", "approval:1"))
        assertNotEquals(relayStamp(rose, "s1", "clarify:1"), relayStamp(rose, "s1", "approval:1"))
    }

    @Test
    fun approvalLookupCannotAttachAViewerOrAcknowledgeAnything() =
        runBlocking {
            val approval = JSONObject().put("request_id", "approval-2").put("command", "never retained")
            val data = JSONObject().put("approvals", JSONArray().put(approval))
            val wire = AuthoritySocketFixture { _, _ -> data }
            val parent = wire.attach()
            val access = NativeWorkspaceAccess.ApprovalLookup("default", "a")
            val reader = wire.socket.acquire(false, workspace = access)
            try {
                val params = JSONObject().put("session_id", "a")
                val actual = reader.call("approval.pending", params).verifiedApprovalIds("default", "a")
                assertEquals(listOf("approval-2"), actual)
                assertFalse(actual.toString().contains("never retained"))
                for (method in listOf("session.resume", "approval.received", "session.interrupt", "approval.respond", "inbox.read")) {
                    assertTrue(runCatching { reader.call(method, params) }.isFailure)
                }
                assertTrue(runCatching { reader.call("approval.pending", JSONObject().put("session_id", "b")) }.isFailure)
                assertTrue(runCatching { reader.call("approval.pending", params.put("profile", "lily")) }.isFailure)
                assertEquals(listOf("session.resume", "approval.pending"), wire.methods)
                assertEquals(
                    "default",
                    wire.frames
                        .last()
                        .getJSONObject("params")
                        .getString("profile"),
                )
                approval.put("session_id", "b")
                assertTrue(runCatching { data.verifiedApprovalIds("default", "a") }.isFailure)
                approval.remove("session_id")
                data.getJSONArray("approvals").put(approval)
                assertTrue(runCatching { data.verifiedApprovalIds("default", "a") }.isFailure)
            } finally {
                reader.close()
                parent.close()
            }
        }
}
