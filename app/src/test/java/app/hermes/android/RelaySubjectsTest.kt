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
                assertEquals(listOf(17L, 12L, 10L), event.answerHistory(rows).map { it.id })
                assertEquals(listOf(10L), event.copy(created = 998).answerHistory(rows).map { it.id })
                assertEquals(listOf(21L, 17L, 12L, 10L), event.copy(created = 1011).answerHistory(rows).map { it.id })
                assertTrue(event.copy(created = 990).answerHistory(rows).isEmpty())
                assertFalse(rows.toString().contains("private reply"))
                val wrong = history().put("profile", "lily")
                server.enqueue(MockResponse().setBody(wrong.toString()))
                assertTrue(runCatching { api.relayRows(event, "rose") {} }.isFailure)
                server.enqueue(MockResponse().setBody(history().toString()))
                assertTrue(runCatching { api.relayRows(event, "rose") { check(++guards < 4) } }.isFailure)
            }
        }

    @Test
    fun compressionPageIgnoresAncestorsWithoutTrustingForeignOrUnidentifiedReplies() {
        val messages =
            JSONArray()
                .put(answer(1, 991.0).put("session_id", "parent").put("role", "user"))
                .put(answer(2, 992.0).put("session_id", "parent"))
                .put(answer(3, 993.0).put("session_id", "s1").put("role", "user"))
                .put(answer(4, 994.0).put("session_id", "s1").put("role", "user"))
                .put(answer(5, 995.0).put("session_id", "s1"))
                .put(answer(6, 996.0).put("session_id", "s1").put("profile", "lily"))
                .put(answer(7, 997.0).put("session_id", "foreign"))
                .put(answer(8, 998.0))
        val raw = history().put("messages", messages)
        val parsed = raw.verifiedRelayRows("rose", "s1", 32, 0)
        assertEquals(listOf(5L), parsed.answers.map { it.id })
        assertEquals(setOf(3L, 4L, 5L), parsed.physicalIds)
        assertEquals(993.0, parsed.oldest, 0.0)
        raw.put("session_id", "parent")
        assertTrue(runCatching { raw.verifiedRelayRows("rose", "s1", 32, 0) }.isFailure)
    }

    @Test
    fun silentAndHiddenRowsCannotDisplaceTheActualHookEvenWhenPersistedLater() {
        val markers =
            listOf(
                "NO_REPLY",
                "[SILENT]",
                "[ 静默 ]",
                "[审核]",
                "*NO_REPLY*",
                "\u200b[silent]",
                "「沉默」",
                "No \t reply",
                "SILENT.",
            )
        for (marker in markers) {
            val messages =
                JSONArray()
                    .put(answer(1, 991.2))
                    .put(answer(2, 996.2).put("content", marker))
                    .put(answer(3, 996.3).put("display_kind", "hidden"))
                    .put(answer(4, 996.4).put("display_metadata", JSONObject().put("model_only", true)))
                    .put(answer(5, 996.5).put("display_kind", "failed_turn"))
                    .put(answer(6, 996.6).put("display_kind", "internal_notification"))
            val page = history().put("messages", messages).verifiedRelayRows("rose", "s1", 32, 0)
            assertEquals(marker, listOf(1L), event.answerHistory(page.answers).map { it.id })
        }
        for (text in listOf("NO_REPLY is a control token.", "[SILENT", "Done.\n\nNO_REPLY", "!".repeat(65) + "SILENT")) {
            assertFalse(silentRelayReply(text))
        }
    }

    @Test
    fun laterPagesUseDashboardCursorAndRetainEarlierEligibleAnswers() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val first = history().put("messages", JSONArray().put(answer(32, 995.2)))
                first.getJSONObject("pagination").put("has_more", true).put("next_cursor", "opaque-aa")
                val last = history().put("messages", JSONArray().put(answer(31, 990.2)))
                last.getJSONObject("pagination").put("has_more", false)
                server.enqueue(MockResponse().setBody(first.toString()))
                server.enqueue(MockResponse().setBody(last.toString()))
                val completions = mutableListOf<Int>()
                val rows = api.relayRows(event, "rose", onComplete = { completions.add(it) }) {}
                assertEquals(listOf(2), completions)
                assertEquals(listOf(32L, 31L), rows.map { it.id })
                assertNull(server.takeRequest().requestUrl?.queryParameter("before_cursor"))
                val next = requireNotNull(server.takeRequest().requestUrl)
                assertEquals("opaque-aa", next.queryParameter("before_cursor"))
                assertEquals("0", next.queryParameter("offset"))
            }
        }

    @Test
    fun malformedHintDoesNotStarveAnotherConversationOrConvertUncertaintyToRead() =
        runBlocking {
            val a = RelayItem(relayNonce(), event, 1200)
            val b = a.copy(event = event.copy(id = "a".repeat(64), session = "s2", sequence = 2))
            val pending = mapOf(a to true, b to true)
            val delivered = mutableListOf<RelayItem>()
            val discarded = mutableListOf<RelayItem>()
            val complete =
                reviewRelayItems(pending, { discarded.add(it) }) { item, _ ->
                    if (item == b) require(false)
                    delivered.add(item)
                }
            assertFalse(complete)
            assertEquals(listOf(a), delivered)
            assertTrue(discarded.isEmpty())
            val error =
                runCatching {
                    reviewRelayItems(pending, { discarded.add(it) }) { _, _ -> throw ApiException("signed out", 401) }
                }.exceptionOrNull()
            assertEquals(401, (error as ApiException).httpCode)
            assertTrue(discarded.isEmpty())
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
