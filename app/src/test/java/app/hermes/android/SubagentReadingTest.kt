package app.hermes.android

import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SubagentReadingTest {
    private val epoch = "a".repeat(32)

    private fun child(
        sid: String = "x",
        batch: String = "first",
    ) = JSONObject()
        .put("subagent_id", "worker")
        .put("child_session_id", sid)
        .put("task_index", 0)
        .put("delegation_id", batch)
        .put("goal", "审阅")
        .put("status", "running")
        .put("started_at", 1234.125)

    private fun frame(
        seq: Long,
        body: JSONObject,
    ) = JSONObject()
        .put("session_id", "parent")
        .put("replay_epoch", epoch)
        .put("seq", seq)
        .put("type", "subagent.progress")
        .put("payload", body)

    private fun reply(events: JSONArray) =
        JSONObject()
            .put("replay_epoch", epoch)
            .put("latest_seq", events.length())
            .put("events", events)

    @Test fun childLookupUsesOnlyAnIsolatedCursorAndOriginalAuthorizedRoster() =
        runTest {
            val requests = mutableListOf<String>()
            val delivered = mutableListOf<NativeEvent>()
            var snapshot: NativeSubagentSnapshot? = null
            val target = NativeSubagentTarget("worker", "first", 0, "x")
            val lookup = NativeWorkspaceAccess.RequestLookup("bot", "parent")
            val probe =
                NativeSubagentFeed(
                    "parent",
                    NativeSubagentCursor(epoch, 0L),
                    { setOf(target) },
                    { delivered += it },
                    {},
                    { snapshot = it },
                )
            val events = JSONArray().put(frame(1, child("y"))).put(frame(2, child(batch = "second"))).put(frame(3, child()))
            val matched =
                probe.pollChildren("bot", { method, params ->
                    assertTrue(lookup.allows(method, params))
                    assertEquals("parent", params.getString("session_id"))
                    assertEquals(0L, params.getLong("last_sequence"))
                    assertEquals(epoch, params.getString("replay_epoch"))
                    requests += method
                    reply(events)
                }) {
                    requests += "subagent.list"
                    JSONObject().put("subagents", JSONArray().put(child()))
                }
            assertTrue(matched)
            assertEquals(listOf("session.events.since", "subagent.list"), requests)
            assertFalse(lookup.allows("session.resume", JSONObject().put("session_id", "parent")))
            assertEquals(3L, delivered.single().seq)
            assertEquals(3L, probe.cursor.sequence)
            assertEquals("x", snapshot?.subagents?.single()?.getString("child_session_id"))
        }

    @Test fun lostEpochAndRevokedReaderDoNotAdoptAnotherTasksProgress() =
        runTest {
            var allowed = true
            val probe =
                NativeSubagentFeed(
                    "parent",
                    NativeSubagentCursor("b".repeat(32), 2L),
                    { if (allowed) setOf(NativeSubagentTarget("worker")) else emptySet() },
                    { fail("unrelated event") },
                    {},
                    { assertTrue(it.subagents.isEmpty()) },
                )
            val next = reply(JSONArray().put(frame(1, child())))
            assertFalse(probe.pollChildren("bot", { _, _ -> next }) { JSONObject().put("subagents", JSONArray()) })
            assertEquals(NativeSubagentCursor(epoch, 1L), probe.cursor)
            assertFalse(
                probe.pollChildren("bot", { _, _ ->
                    allowed = false
                    next
                }) { error("revoked read") },
            )
            assertTrue(
                runCatching {
                    next.put("ref", JSONObject().put("session_id", "elsewhere")).requireReplayIdentity("bot", "parent")
                }.isFailure,
            )
        }

    @Test fun replacingTheSecondProcessDuringTheFirstKillNeverKillsTheReplacement() =
        runTest {
            val requests = mutableListOf<String>()
            val killed = mutableListOf<String>()
            var allowed = true
            val client =
                SubagentControlClient { _, method, params ->
                    requests += method
                    when (method) {
                        "process.list" ->
                            JSONObject().put(
                                "processes",
                                JSONArray()
                                    .put(
                                        JSONObject()
                                            .put("session_id", "first")
                                            .put("pid", 1)
                                            .put("command", "first")
                                            .put("started_epoch", 42.45)
                                            .put("status", "running"),
                                    ).put(
                                        JSONObject()
                                            .put("session_id", "second")
                                            .put("pid", if (killed.isEmpty()) 2 else 3)
                                            .put("command", "second")
                                            .put("started_epoch", 42.46)
                                            .put("status", "running"),
                                    ),
                            )
                        "process.kill" -> {
                            val id = params.getString("process_id")
                            killed += id
                            JSONObject().put("process_id", id).put("status", "killed")
                        }
                        else -> error(method)
                    }
                }.withAvailability { allowed || it == "process.list" }
            val shown = client.listProcesses("bot", "parent")
            val result = client.killSelectedProcesses("bot", "parent", shown) { true }
            assertEquals(1, result.killed)
            assertEquals(1, result.unconfirmed)
            assertEquals(listOf("process.list", "process.list", "process.kill", "process.list"), requests)
            allowed = false
            val second = client.listProcesses("bot", "parent").last()
            assertTrue(runCatching { client.killProcess("bot", "parent", second, { true }) }.isFailure)
            assertEquals(listOf("first"), killed)
        }

    @Test fun repeatedShortIdsStaySeparateAndNoRosterIdBecomesATranscript() {
        val original = readSubagent(child()).toPart()
        val other = readSubagent(child("y")).toPart()
        val reports = listOf(original, other)
        val entries = agentHistory(emptyList(), reports, emptyList(), setOf("parent")) { false }
        assertEquals(2, entries.size)
        val request = SubagentReadingRequest(SubagentBottomRoundEntry("worker", "x", "审阅", "running", delegationId = "first"))
        val match = requireNotNull(request.find(entries))
        assertEquals("x", match.transcriptSource()?.childSessionId)
        assertFalse(match.focus().matches(entries.single { it.child == "y" }))
        val denied = agentHistory(emptyList(), reports, emptyList(), setOf("parent")) { it == "x" }
        assertNull(request.find(denied))
        val raw = JSONObject().put("subagents", JSONArray().put(child()))
        val roster = raw.ownedChildren("bot", "parent").single()
        val actual = agentHistory(emptyList(), emptyList(), listOf(roster), setOf("parent")) { false }.single()
        assertEquals("x", actual.transcriptSource()?.childSessionId)
        assertNull(actual.copy(roster = roster.copy(execution = null)).transcriptSource())
        assertFalse(actual.focus().matches(actual.copy(roster = roster.copy(execution = roster.execution?.copy(generation = 8)))))
        assertTrue(agentHistory(emptyList(), emptyList(), listOf(roster), setOf("parent")) { it == "x" }.isEmpty())
    }

    @Test fun onlyAnEmittedChildThinkingEventAddsVisibleReasoningAndCountersSurviveProgress() {
        val first =
            requireNotNull(
                updateSubagentPart(
                    "subagent.start",
                    child()
                        .put("input_tokens", 12)
                        .put("reasoning", "hidden")
                        .put("files_read", JSONArray().put("data.json"))
                        .put("api_calls", 2),
                    null,
                ),
            )
        assertEquals("", first.reasoning)
        val next = requireNotNull(updateSubagentPart("subagent.thinking", child().put("text", "公开片段"), first))
        val summary = AgentActivity("task", "审阅", SubState.RUNNING, next)
        assertEquals("公开片段", next.reasoning)
        assertEquals(listOf("data.json"), next.filesRead)
        assertTrue("输入 12 token" in summary.measurements())
        assertTrue("模型调用 2 次" in summary.measurements())
        assertFalse(summary.measurements().any { it.startsWith("费用") })
    }
}
