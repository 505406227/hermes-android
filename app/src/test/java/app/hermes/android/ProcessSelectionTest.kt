package app.hermes.android

import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessSelectionTest {
    // gateway/session_ancillary.py#process_snapshot has no pid and no parent id on a row.
    private fun authority(id: String = "proc_123456789abc") =
        JSONObject()
            .put("session_id", id)
            .put("command", "build --local")
            .put("status", "running")
            .put("started_epoch", 1799999999.401012)
            .put("exit_code", JSONObject.NULL)
            .put("exited_at", JSONObject.NULL)
            .put("completion_reason", JSONObject.NULL)
            .put("output_tail", "ok")

    // tui_gateway/methods_tools_processes.py uses registry.list_sessions, without an epoch.
    private fun desktop() =
        JSONObject()
            .put("session_id", "proc_123456789abc")
            .put("command", "build --local")
            .put("status", "running")
            .put("pid", 127)
            .put("started_at", "2026-12-05T15:13:37")
            .put("owner_task_id", "sa-1")
            .put("uptime_seconds", 17)
            .put("cwd", "/home/test")
            .put("output_preview", "ok")

    private class Registry(
        vararg initial: JSONObject,
    ) {
        val calls = mutableListOf<String>()
        val kills = mutableListOf<String>()
        var rows = initial.toList()
        var more = false
        val client =
            SubagentControlClient { profile, method, params ->
                calls += method
                assertEquals("bot", profile)
                assertEquals("parent", params.getString("session_id"))
                when (method) {
                    "process.list" ->
                        JSONObject().put("processes", JSONArray(rows)).apply {
                            if (more) put("ref", JSONObject().put("has_more", true))
                        }
                    "process.kill" -> {
                        assertEquals(setOf("profile", "session_id", "process_id"), params.keys().asSequence().toSet())
                        val killed = params.getString("process_id")
                        kills += killed
                        JSONObject().put("session_id", killed).put("status", "killed")
                    }
                    else -> error(method)
                }
            }
        val pane = SubagentPaneControlController(client, "bot", "parent")
    }

    @Test fun nativeAndDesktopRowsCanStopOnlyTheOneProcessEvenWithoutAPid() =
        runTest {
            for (row in listOf(authority(), desktop(), desktop().put("pid", JSONObject.NULL))) {
                val service = Registry(row)
                val entry = service.pane.refreshProcesses().single()
                assertTrue(entry.canStop)
                assertEquals("proc_123456789abc", entry.processId)
                row.put("uptime_seconds", 23).put("output_tail", "more")
                assertEquals(ProcessKillStatus.KILLED, service.pane.killProcess(entry)?.status)
                assertEquals(listOf(entry.processId), service.kills)
                assertEquals(listOf("process.list", "process.list", "process.kill", "process.list"), service.calls)
            }
        }

    @Test fun absentOrUnreliableStartupAndStatusRemainReadableButNeverAuthorizeAStop() =
        runTest {
            for (row in listOf(
                JSONObject().put("session_id", "p"),
                authority().also { it.remove("status") },
                authority().put("status", "unknown"),
                authority().also { it.remove("command") },
                authority().also { it.remove("started_epoch") },
                authority().put("started_epoch", 0),
                desktop().put("started_at", "missing"),
                desktop().also { it.remove("started_at") },
            )) {
                val service = Registry(row)
                val listed = service.pane.refreshProcesses().single()
                assertFalse(listed.canStop)
                assertFalse(listed.sameProcess(listed))
                assertFalse(listed.isExited)
                assertTrue(listed.stateLabel.isNotBlank())
                assertNull(service.pane.killProcess(listed))
                assertNull(service.pane.stopAllProcesses(listOf(listed)))
                val outcome = service.client.killSelectedProcesses("bot", "parent", listOf(listed)) { true }
                assertEquals(ProcessStopOutcome(0, unconfirmed = 1), outcome)
                assertEquals(listOf("process.list"), service.calls)
                assertTrue(service.kills.isEmpty())
            }
        }

    @Test fun onlyKnownStatesOfTheSameLaunchCanBeReconciled() =
        runTest {
            val service = Registry(authority())

            suspend fun read(row: JSONObject): BackgroundProcessEntry {
                service.rows = listOf(row)
                return service.client.listProcesses("bot", "parent").single()
            }
            val running = read(authority())

            suspend fun stop() = service.client.killSelectedProcesses("bot", "parent", listOf(running)) { true }
            for (row in listOf(authority().also { it.remove("status") }, authority().put("status", "unknown"))) {
                val uncertain = read(row)
                assertFalse(running.sameProcess(uncertain))
                assertFalse(uncertain.sameProcess(running))
                assertEquals(ProcessStopOutcome(0, unconfirmed = 1), stop())
            }
            val exited = read(authority().put("status", "exited").put("exit_code", 0))
            assertFalse(exited.canStop)
            assertTrue(running.sameProcess(exited))
            assertTrue(exited.sameProcess(running))
            assertEquals(ProcessStopOutcome(0, alreadyExited = 1), stop())
            val replacement = read(authority().put("status", "exited").put("started_epoch", 1799999999.401099))
            assertFalse(running.sameProcess(replacement))
            assertEquals(ProcessStopOutcome(0, unconfirmed = 1), stop())
            assertTrue(service.kills.isEmpty())
        }

    @Test fun replacedOrAmbiguousRowsAreRecheckedBeforeBothIndividualAndBatchWrites() =
        runTest {
            val original = authority().put("pid", 4).put("execution_generation", 9).put("owner_task_id", "sa")
            for ((field, value) in listOf(
                "started_epoch" to 1799999999.401099,
                "pid" to 5,
                "pid" to 4.5,
                "command" to "changed",
                "owner_task_id" to "other",
                "execution_generation" to 10,
                "running" to false,
                "success" to false,
                "status" to "unknown",
                "exit_code" to 0,
                "completion_reason" to "lost",
                "exited_at" to 1800000000,
                "profile" to "other",
                "parent_session_id" to "other",
                "process_id" to "other",
            )) {
                for (nested in listOf(false, true)) {
                    val service = Registry(original)
                    val selected = service.pane.refreshProcesses().single()
                    val changed = JSONObject(original.toString())
                    if (nested) changed.put("ref", JSONObject().put(field, value)) else changed.put(field, value)
                    service.rows = listOf(changed)
                    assertNull(field, service.pane.killProcess(selected))
                    val result = service.client.killSelectedProcesses("bot", "parent", listOf(selected)) { true }
                    assertEquals(field, ProcessStopOutcome(0, unconfirmed = 1), result)
                    assertTrue(field, service.kills.isEmpty())
                    assertEquals(field, List(3) { "process.list" }, service.calls)
                }
            }
        }

    @Test fun invalidatingTheOriginalScopeAtTheSocketPreventsTheWrite() =
        runTest {
            var current = true
            val calls = mutableListOf<String>()
            val client =
                SubagentControlClient { _, method, _, beforeSend ->
                    if (method == "process.kill") current = false
                    beforeSend()
                    calls += method
                    JSONObject().put("processes", JSONArray().put(authority()))
                }
            val reviewed = client.listProcesses("bot", "parent")
            val outcome = client.killSelectedProcesses("bot", "parent", reviewed) { current }
            assertEquals(ProcessStopOutcome(0, unconfirmed = 1), outcome)
            assertEquals(listOf("process.list", "process.list"), calls)
        }

    @Test fun dashboardDoesNotInventACompletedStateOrControlForRowsMissingEvidence() =
        runTest {
            val service =
                Registry(
                    authority("running"),
                    authority("done").put("status", "exited"),
                    JSONObject().put("session_id", "ambiguous"),
                    authority("unidentified").also { it.remove("started_epoch") },
                )
            val snapshot =
                CommandCenterAggregator.aggregate(
                    listOf(
                        CommandCenterServerSlice(
                            "site",
                            "站点",
                            setOf("bot"),
                            processes = service.pane.refreshProcesses(),
                            subagents = listOf(SubagentRosterItem("child", "parent", "task", "running", ownerProfile = "bot")),
                        ),
                    ),
                )
            val rows = snapshot.items.filter { it.source.processId != null }.associateBy { it.source.processId }
            assertEquals(4, rows.size)
            assertEquals(2, snapshot.counts.backgroundProcesses)
            assertEquals(CommandCenterStage.COMPLETED, rows.getValue("done").stage)
            assertEquals(CommandCenterStage.UNCONFIRMED, rows.getValue("ambiguous").stage)
            assertFalse(rows.getValue("ambiguous").isActive)
            assertTrue(rows.getValue("unidentified").isActive)
            assertEquals(
                "running",
                snapshot.items
                    .single { it.canStop }
                    .source.processId,
            )
            assertFalse(snapshot.items.single { it.source.subagentId == "child" }.canStop)
        }

    @Test fun onlyConfirmedExitsCountAndContradictoryListsDoNotWrite() =
        runTest {
            val service = Registry(authority())
            val selected = service.pane.refreshProcesses().single()

            suspend fun stop() = service.client.killSelectedProcesses("bot", "parent", listOf(selected)) { true }
            service.rows = listOf(authority(), authority())
            assertEquals(ProcessStopOutcome(0, unconfirmed = 1), stop())
            service.rows = listOf(authority())
            service.more = true
            assertEquals(ProcessStopOutcome(0, unconfirmed = 1), stop())
            service.more = false
            service.rows = listOf(authority().put("status", "exited").put("exit_code", 0))
            assertEquals(ProcessStopOutcome(0, alreadyExited = 1), stop())
            assertTrue(service.kills.isEmpty())
        }

    @Test fun redactedPathChangesAndLocalStartChangesAreNotLost() =
        runTest {
            val service = Registry(desktop().put("command", "read /Users/first/private/file"))
            val selected = service.pane.refreshProcesses().single()
            assertFalse(selected.toString().contains("/Users/first"))
            for (row in listOf(
                desktop().put("command", "read /Users/second/private/file"),
                desktop().put("command", "read /Users/first/private/file").put("started_at", "2026-12-05T15:13:38"),
            )) {
                service.rows = listOf(row)
                val result = service.client.killSelectedProcesses("bot", "parent", listOf(selected)) { true }
                assertEquals(ProcessStopOutcome(0, unconfirmed = 1), result)
            }
            assertTrue(service.kills.isEmpty())
        }
}
