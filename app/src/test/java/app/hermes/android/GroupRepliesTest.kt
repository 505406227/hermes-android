package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GroupRepliesTest {
    @Test
    fun meetingDraftUsesTheCurrentBotAndAddsTheRosterOnlyOnce() {
        val draft = prepareMeetingDraft("核对日程", listOf("reviewer")) { "审阅" }
        assertEquals("请帮我筹备会议", draft.lineSequence().first())
        assertEquals("核对日程", draft.lineSequence().drop(1).first())
        assertEquals(1, draft.split("reviewer").size - 1)
        assertEquals(draft, prepareMeetingDraft(draft, listOf("other")) { "另一位" })
    }

    private val roster = listOf("a", "b", "c", "d")
    private val room =
        HostedGroupRoom(
            profile = "local",
            id = "R",
            name = "fixture",
            created = true,
            updatedAt = 0,
            members = roster.map { HostedGroupMember(it, label = "same") },
        )
    private val previous = HostedGroupHistory(activeTasks = setOf(GroupMemberTask("d", "historic")))

    private fun row(
        id: String,
        status: String = "running",
        tool: String? = null,
    ) = JSONObject().put("member_id", id).put("status", status).apply {
        if (tool != null) put("tool", tool)
    }

    private fun action(
        id: String,
        kind: String = "approval",
    ) = JSONObject()
        .put("kind", kind)
        .put("member_id", id)
        .put("execution_generation", 1)
        .put("task_id", "sample")
        .put("request_id", "prompt")

    private fun array(vararg values: Any) = JSONArray(values.toList())

    private suspend fun sample(
        rows: Any?,
        pending: Any = JSONArray(),
        working: Boolean = true,
        latest: Long = 0L,
        announced: Boolean = true,
    ): Map<String, GroupReplyStatus>? {
        val driver = JSONObject().put("working", working).put("pending_actions", pending)
        if (rows != null) driver.put("member_activity", rows)
        val state =
            JSONObject().put("driver_status", driver).put(
                "room",
                room.createParams().put("name", room.name).put("latest_seq", latest),
            )
        val before = state.toString()
        val calls = mutableListOf<String>()
        var members: Map<String, GroupReplyStatus>? = null
        val (fresh, history) =
            groupSnapshot(room, previous, Int.MAX_VALUE, onReplies = { members = it }) { method, params ->
                assertEquals(room.id, params.getString("room_id"))
                calls += method
                when (method) {
                    "groups.state" -> state
                    "groups.log" ->
                        JSONObject().put("events", JSONArray()).put("cursor", 0).apply {
                            if (announced) put("has_more", false)
                        }
                    else -> error("unexpected request")
                }
            }
        assertEquals(listOf("groups.state", "groups.log"), calls)
        assertEquals(before, state.toString())
        assertEquals(room.key, fresh.key)
        assertEquals(roster, fresh.members.map { it.id })
        assertEquals(0L, history.cursor)
        return members
    }

    @Test
    fun onlyRunningMembersWithoutPendingActionsAreNamed() =
        runBlocking {
            val live = array(row("a"), row("b", tool = "fixture-tool"), row("c", "stopping"), row("d", "queued"))
            assertEquals(mapOf("a" to GroupReplyStatus.Replying, "b" to GroupReplyStatus.UsingTool), sample(live))
            assertEquals(emptyMap<String, GroupReplyStatus>(), sample(live, working = false))
            for (kind in listOf("approval", "retry", "discard")) {
                assertEquals(setOf("b"), sample(live, array(action("a", kind)))?.keys)
            }
            assertNull(sample(live, latest = 5))
            assertNull(sample(live, announced = false))
            assertNull(sample(live, pending = array(JSONObject())))
            assertNull(sample(live, pending = array(action("gone"))))
            assertNull(sample(live, pending = true))
            for (bad in listOf(
                null,
                JSONArray(),
                "bad",
                array(true),
                array(row("gone")),
                array(row("a", "speaking")),
                array(row("a"), row("a", "stopping")),
                array(row("a").put("room_id", "elsewhere")),
                array(row("a"), row("b").put("member_id", 2)),
                array(JSONObject.NULL),
            )) {
                assertNull(sample(bad))
            }
            assertEquals(GroupReplyStatus.Replying, sample(array(row("a", tool = " ")))?.get("a"))
            for (rows in listOf(array(row("a"), row("a", tool = "x")), array(row("a", tool = "x"), row("a")))) {
                assertEquals(mapOf("a" to GroupReplyStatus.UsingTool), sample(rows))
            }
        }

    @Test
    fun mixedRoomStatesKeepTheirIndependentTextAndNeverInferAnOldSpeaker() =
        runBlocking {
            for (approve in listOf(false, true)) {
                for (code in 0 until 625) {
                    val rows = JSONArray()
                    val expected = linkedMapOf<String, GroupReplyStatus>()
                    var value = code
                    for (id in roster) {
                        when (value % 5) {
                            1 -> {
                                rows.put(row(id))
                                expected[id] = GroupReplyStatus.Replying
                            }
                            2 -> {
                                rows.put(row(id, tool = "x"))
                                expected[id] = GroupReplyStatus.UsingTool
                            }
                            3 -> rows.put(row(id, "queued"))
                            4 -> rows.put(row(id, "stopping"))
                        }
                        value /= 5
                    }
                    if (approve) expected.remove("a")
                    val result = sample(rows, if (approve) array(action("a")) else JSONArray())
                    assertEquals("wrong speakers $code / $approve", expected, result.orEmpty())
                }
            }
        }
}
