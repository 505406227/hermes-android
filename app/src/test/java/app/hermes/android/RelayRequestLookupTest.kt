package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayRequestLookupTest {
    private val epoch = "1".repeat(32)
    private val event = RelayEvent("0".repeat(64), "s1", "clarify", 1, 10, 110)
    private val status = JSONObject("""{"sessions":[{"id":"s1","status":"waiting"}]}""")

    private fun reply(rows: JSONArray = JSONArray()) =
        JSONObject()
            .put("open_requests", rows)
            .put("latest_seq", 1)
            .put("epoch", epoch)
            .put("replay_epoch", epoch)
            .put("truncated", false)
            .put("snapshot_required", false)

    private fun frame(type: String = "clarify.request") =
        JSONObject()
            .put("type", type)
            .put("session_id", "s1")
            .put("authority_epoch", 7)
            .put("admission_id", "job")
            .put("execution_generation", 3)
            .put("replay_epoch", epoch)
            .put("seq", 1)
            .put("payload", JSONObject("""{"kind":"clarify","prompt_id":"p","execution_generation":3,"deadline_at":110}"""))

    @Test
    fun scopeCannotSubscribeReadOtherSessionOrAnswer() {
        val lookup = NativeWorkspaceAccess.RequestLookup("work", "s1")
        val params = JSONObject().put("session_id", "s1").put("last_sequence", 0)
        assertTrue(lookup.allows("session.events.since", params))
        assertFalse(lookup.allows("session.resume", params))
        assertFalse(lookup.allows("clarify.respond", params))
        assertFalse(lookup.allows("session.events.since", params.put("session_id", "s2")))
        assertFalse(lookup.allows("session.events.since", params.put("session_id", "s1").put("profile", "other")))
    }

    @Test
    fun vaultAndBatchUseOnlyCurrentServerRequestIds() =
        runBlocking {
            val rows =
                JSONArray(
                    """[{"id":"srq-111111111111","method":"vault.code","params":{"session_id":"s1","site":"private"}},
                    {"id":"srq-222222222222","method":"clarify","params":{"session_id":"s1"}},
                    {"id":"srq-333333333333","method":"secret","params":{"session_id":"s1"}}]""",
                )

            suspend fun lookup(kind: String) =
                lookupRequestSections("work", event.copy(kind = kind), null) { method, _ ->
                    if (method == "session.active_list") status else reply(rows)
                }

            assertEquals(listOf("input:srq-111111111111"), lookup("input"))
            assertEquals(listOf("clarify:srq-222222222222"), lookup("clarify"))
            rows.getJSONObject(1).put("profile", "other")
            assertTrue(runCatching { lookup("clarify") }.isFailure)
            rows
                .getJSONObject(1)
                .put("profile", "work")
                .getJSONObject("params")
                .put("session_id", "s2")
            assertTrue(runCatching { lookup("input") }.isFailure)
        }

    @Test
    fun replayRequiresOneUnsettledSameOwnerQuestionWithNoGap() {
        val first = frame()
        val frames = JSONArray().put(first)
        val response = reply().put("events", frames).put("count", 1)

        fun current() = response.replayedQuestion("work", event, epoch, 0, 100.0)
        assertEquals("clarify:p", current())
        assertNull(response.replayedQuestion("work", event, epoch, 0, 110.0))
        response.put("truncated", true)
        assertNull(current())
        response.put("truncated", false)
        first.put("profile", "other")
        assertNull(current())
        first.put("profile", "work").put("execution_generation", 4)
        assertNull(current())
        first.put("execution_generation", 3)
        frames.put(frame("clarify.settled").put("seq", 2))
        response.put("count", 2).put("latest_seq", 2)
        assertNull(current())
    }

    @Test
    fun unrelatedWaitingCannotCreateAnInputOrQuestion() =
        runBlocking {
            suspend fun lookup(kind: String) =
                lookupRequestSections("work", event.copy(kind = kind), null) { method, _ ->
                    when (method) {
                        "session.active_list" -> status
                        "approval.pending" -> JSONObject("""{"approvals":[{"request_id":"a"}]}""")
                        else -> reply()
                    }
                }

            assertNull(lookup("clarify"))
            assertEquals(emptyList<String>(), lookup("input"))
        }
}
