package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubagentStateReconciliationTest {
    private fun retainedTurn(
        status: String = "running",
        delegationId: String = "del-1",
        taskIndex: Int = 0,
    ): RetainedSubagentTurn =
        RetainedSubagentTurn(
            admissionId = "adm-1",
            executionGeneration = 1L,
            startedAt = 1_000L,
            cursor = NativeSubagentCursor(epoch = "ep-1", sequence = 1L),
            cards =
                listOf(
                    SubagentInfo(
                        subagentId = "sub-1",
                        childSessionId = null,
                        goal = "核对报表",
                        taskIndex = taskIndex,
                        taskCount = 1,
                        model = null,
                        status = status,
                        preview = "",
                        delegationId = delegationId,
                    ).toPart().copy(sourceSubagentId = "sub-1"),
                ),
            parentFinished = true,
            assistantRowId = 2L,
            userRowId = 1L,
        )

    @Test
    fun reconnectWithoutConfirmedTargetPreservesLastConfirmedStatusAndNeverSynthesizesUnconfirmed() {
        val turn = retainedTurn(status = "running")
        val timeline =
            subagentTimelineMessages(
                history = listOf(ChatMsg("assistant", listOf(Part.Text("已派发")), serverId = 2L)),
                turns = listOf(turn),
                liveAdmissionId = null,
                showUnanchored = true,
            )
        val rendered =
            timeline
                .single()
                .message.parts
                .filterIsInstance<Part.Subagent>()
                .single()
        assertEquals("running", rendered.status)
        assertFalse(rendered.isTerminalSubagent())
        val round =
            deriveSubagentBottomRoundState(
                timeline = timeline,
                live = null,
                roster = emptyList(),
                ownerSessionId = "parent-1",
            )
        assertTrue(round.visible)
        assertEquals(1, round.activeCount)
        assertEquals("running", round.entries.single().status)
        assertFalse(formatSubagentBottomRoundLabel(round).contains("状态待确认"))
    }

    @Test
    fun subagentListOutcomesAndDelegationsSettleRetainedCardByExactIdentity() {
        val turn = retainedTurn(status = "running", delegationId = "del-42", taskIndex = 1)
        val unrelated = JSONObject().put("delegation_id", "del-42").put("task_index", 0).put("status", "completed")
        val matchingOutcome = JSONObject().put("delegation_id", "del-42").put("task_index", 1).put("status", "completed")
        val stillRunning = listOf(turn).updateChildRoster(rows = emptyList(), outcomes = listOf(unrelated))
        assertEquals(
            "running",
            stillRunning
                .single()
                .cards
                .single()
                .status,
        )

        val settled = listOf(turn).updateChildRoster(rows = emptyList(), outcomes = listOf(unrelated, matchingOutcome))
        assertEquals(
            "completed",
            settled
                .single()
                .cards
                .single()
                .status,
        )

        val failedDelegation =
            JSONObject()
                .put("delegation_id", "del-42")
                .put("task_index", 1)
                .put("status", "failed")
                .put("error", "timeout waiting tool")
        val failed = listOf(turn).updateChildRoster(rows = emptyList(), delegations = listOf(failedDelegation))
        val failedCard = failed.single().cards.single()
        assertEquals("failed", failedCard.status)
        assertEquals("timeout waiting tool", failedCard.summary)
    }

    @Test
    fun subagentRosterMissingStatusNeverSynthesizesUnknownOrTier2Boost() {
        val missingStatusTask = JSONObject().put("subagent_id", "sub-9").put("goal", "整理日志")
        val payload =
            JSONObject().put(
                "sessions",
                JSONArray().put(
                    JSONObject()
                        .put("session_id", "s1")
                        .put("tasks", JSONArray().put(missingStatusTask)),
                ),
            )
        assertTrue(projectSubagentRoster(payload, visibleSessionIds = setOf("s1")).isEmpty())
        assertTrue(
            runCatching {
                projectSubagentRoster(payload, visibleSessionIds = setOf("s1"), expectedProfile = "bot")
            }.isFailure,
        )
        assertNull(subStateOf("unknown"))
        assertNull(subStateOf("unconfirmed"))
        assertNull(subStateOf(""))

        val snapshot =
            CommandCenterAggregator.aggregate(
                slices =
                    listOf(
                        CommandCenterServerSlice(
                            serverId = "https://example.invalid",
                            serverLabel = "Test",
                            allowedProfiles = setOf("bot"),
                            subagents = listOf(SubagentRosterItem("sub-9", "s1", "整理日志", "unknown", ownerProfile = "bot")),
                        ),
                    ),
            )
        assertTrue(snapshot.items.none { it.stage == CommandCenterStage.UNCONFIRMED })
    }

    @Test
    fun subagentSnapshotFiltersOutcomesAndDelegationsToTrackedIdentity() {
        val target = NativeSubagentTarget(subagentId = "sub-1", delegationId = "del-7", taskIndex = 2)
        var captured: NativeSubagentSnapshot? = null
        val feed =
            NativeSubagentFeed(
                sessionId = "parent",
                initialCursor = NativeSubagentCursor(),
                tracked = { setOf(target) },
                onEvent = {},
                onCursor = {},
                onSnapshot = { captured = it },
            )
        val matched =
            feed.snapshot(
                JSONObject()
                    .put("subagents", JSONArray())
                    .put(
                        "outcomes",
                        JSONArray()
                            .put(JSONObject().put("delegation_id", "del-7").put("task_index", 1).put("status", "completed"))
                            .put(JSONObject().put("delegation_id", "del-7").put("task_index", 2).put("status", "completed")),
                    ).put(
                        "delegations",
                        JSONArray()
                            .put(JSONObject().put("delegation_id", "other").put("task_index", 2).put("status", "failed")),
                    ),
            )
        assertTrue(matched)
        assertEquals(1, captured?.outcomes?.size)
        assertEquals(2, captured?.outcomes?.single()?.getInt("task_index"))
        assertTrue(captured?.delegations.orEmpty().isEmpty())
    }

    @Test
    fun incompleteStatusNeverClaimsAllCompletedInBottomRoundLabel() {
        val state =
            SubagentBottomRoundState(
                visible = true,
                activeCount = 0,
                totalCount = 2,
                entries =
                    listOf(
                        SubagentBottomRoundEntry("s1", null, "a", "completed"),
                        SubagentBottomRoundEntry("s2", null, "b", ""),
                    ),
            )
        val label = formatSubagentBottomRoundLabel(state)
        assertEquals("子代理 2", label)
        assertFalse(label.contains("已完成"))
        assertFalse(label.contains("状态待确认"))
    }
}
