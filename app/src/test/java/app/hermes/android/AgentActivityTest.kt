package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentActivityTest {
    private fun subPart(
        id: String,
        status: String,
        goal: String = "调研任务 $id",
        childSessionId: String? = "child-$id",
    ): Part.Subagent =
        Part.Subagent(
            subagentId = id,
            childSessionId = childSessionId,
            goal = goal,
            taskIndex = 0,
            taskCount = 1,
            model = "research",
            status = status,
            summary = "",
            preview = "",
            durationSeconds = 12.0,
            filesRead = emptyList(),
            filesWritten = emptyList(),
            inputTokens = 100,
            outputTokens = 50,
            costUsd = 0.0,
            outputTail = "",
            toolCount = 3,
        )

    @Test
    fun rightPanelRetainsCompletedWorkAndRejectsUnrelatedOrDeniedActivity() {
        val previous = subPart("prior", "completed").copy(goal = "上轮核对", childSessionId = "child")
        val active = subPart("active", "running").copy(goal = "这轮整理")
        val history = listOf(
            SubagentTimelineMessage(ChatMsg("assistant", listOf(previous))),
            SubagentTimelineMessage(ChatMsg("user", listOf(Part.Text("下一轮")))),
        )
        val items = agentHistory(history, listOf(active), listOf(
            SubagentRosterItem("prior", "owner", "过时状态", "running"),
            SubagentRosterItem("other", "another", "其他会话", "running"),
        ), setOf("owner")) { false }
        assertEquals(listOf("这轮整理", "上轮核对"), items.map { it.title })
        assertEquals(SubState.DONE, items.last().status)
        assertEquals("child", items.last().child)
        assertTrue(agentHistory(history, emptyList(), emptyList(), setOf("owner")) { it == "child" }.isEmpty())
        assertTrue(collectLatestRoundSubagentParts(history, null).isEmpty())
    }

    @Test
    fun archivedTitleAndOutcomeComeFromTheTaskHeaderWhenRestOmitsDisplayMetadata() {
        val header = "[ASYNC DELEGATION BATCH COMPLETE — deleg_aed7a4ba]"
        val notice = Part.DelegationNotice(
            "$header\n--- ✗ TASK 2/4: 校对说明  (status=failed) ---\n结果原文",
            "deleg_aed7a4ba", taskCount = 1,
        )
        assertEquals(ReportCaption("校对说明", true), notice.caption())
        assertNull(notice.copy(taskCount = 2).caption().title)
        assertEquals(ReportCaption(null, false), notice.copy(rawText = "手动输入").caption())
    }
}
