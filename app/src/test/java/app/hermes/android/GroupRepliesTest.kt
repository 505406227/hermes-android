package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GroupRepliesTest {
    @Test
    fun everyStageSendsOnlyItsProjectAndTopicUntilRolesAreSelected() =
        runBlocking {
            for (stage in WorkgroupStage.entries) {
                val plan = WorkgroupProposal("示例", stage, "核对日程", listOf("one", "two"))
                val intent = HostedGroupIntent.prepare("room", plan.openingForDraft("", null), emptyList())
                val payload = JSONObject(prepareGroupPayload(intent, { _, _ -> error("no upload") }, { error("no files") }))
                assertEquals(setOf("thread_id", "text"), payload.keys().asSequence().toSet())
                assertEquals("示例 · ${stage.label}\n\n核对日程", payload.getString("text"))
                assertEquals(intent.threadId, payload.getString("thread_id"))
                for (option in workgroupStageRoles(stage)) {
                    assertEquals("", option.description)
                    assertEquals("", option.soul)
                }
            }
        }

    @Test
    fun savedAssignmentsAndHandwrittenOpeningsSurviveStageChanges() {
        val role = WorkgroupRole("reviewer", "审阅", "按我的清单复核", "先询问我，再回读两次")
        val plan = WorkgroupProposal("项目", WorkgroupStage.DESIGN, "议题", listOf("one", "two"), listOf(role))
        val parsed = requireNotNull(parseWorkgroupProposal(JSONObject(plan.toJson().toString())))
        assertEquals(plan, parsed)
        val moved = parsed.copy(stage = WorkgroupStage.VALIDATION, handoff = "我的交接原文")
        assertEquals(moved, readWorkgroupDraft(JSONObject(moved.toJson().toString())))
        val expected = "项目 · 独立验收\n\n议题\n\n会议职责说明\n审阅\n按我的清单复核\n先询问我，再回读两次\n\n我的交接原文"
        assertEquals(expected, moved.openingForDraft(plan.openingText(), plan))
        assertEquals("我的草稿", moved.openingForDraft("我的草稿", plan))
        assertEquals("我的草稿", moved.openingForDraft("我的草稿", null))
    }

    @Test
    fun independentReviewKeepsTheSelectedTaskAndRawMaterial() {
        val review = newIndependentReview(ReviewDraft("请先问我\n我的材料", "one", "two"), listOf("one", "two"))
        assertEquals("请独立评审以下材料。\n\n请先问我\n我的材料", review.question)
        assertEquals(listOf("one", "two"), review.lanes.map { it.profile })
        assertEquals(review, readIndependentReviews(JSONArray().put(review.saved()).toString()).single())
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
