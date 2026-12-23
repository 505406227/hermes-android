package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SubagentSelectionTest {
    private fun row() =
        JSONObject()
            .put("subagent_id", "1")
            .put("session_id", "parent")
            .put("profile", "bot")
            .put("goal", "检查报告")
            .put("status", "running")
            .put("child_session_id", "transcript")
            .put("started_at", "1799999999.401012")
            .put("execution_generation", 4)
            .put("delegation_id", "task")
            .put("parent_id", "owner")
            .put("accepting_steer", true)

    private fun roster(vararg rows: JSONObject) = JSONObject().put("subagents", JSONArray(rows.toList()))

    @Test fun sameIdWithAnyChangedExecutionEvidenceRejectsTheOriginalActionAndKeepsItsText() =
        runTest {
            for ((field, changed) in listOf(
                "started_at" to "1799999999.401099",
                "execution_generation" to 5,
                "delegation_id" to "other",
                "parent_id" to "other",
                "child_session_id" to "other",
                "goal" to "other",
                "status" to "completed",
                "session_id" to "other",
                "profile" to "other",
                "accepting_steer" to false,
            )) {
                var fresh = row()
                val methods = mutableListOf<String>()
                val ctrl =
                    SubagentPaneControlController(
                        SubagentControlClient { _, method, _ ->
                            methods.add(method)
                            roster(fresh)
                        },
                        "bot",
                        "parent",
                    )
                val original = ctrl.refreshChildren().single()
                original.draft = "检查"
                fresh = row().put(field, changed)
                assertNull(field, ctrl.steer(original, original.draft))
                assertEquals(field, listOf("subagent.list", "subagent.list"), methods)
                assertEquals("检查", original.draft)
                assertFalse(original.busy)
                if (field == "started_at") {
                    val replacement = ctrl.children.single()
                    assertNotSame(original, replacement)
                    assertEquals("", replacement.draft)
                    assertEquals(listOf(original), ctrl.detachedDrafts)
                    assertNull(ctrl.interrupt(original))
                    assertNull(ctrl.refreshTail(original))
                    assertEquals(2, methods.size)
                }
            }
        }

    @Test fun nestedReplacementCannotSteerInterruptOrReadAnotherExecution() =
        runTest {
            for ((field, changed) in listOf(
                "started_at" to "1799999999.401099",
                "execution_generation" to 5,
                "delegation_id" to "other",
                "parent_id" to "else",
                "child_session_id" to "other",
                "goal" to "other",
                "status" to "completed",
                "subagent_id" to "2",
                "session_id" to "other",
                "profile" to "other",
                "accepting_steer" to false,
                "parent_session_id" to "other",
                "success" to false,
                "ref" to JSONObject().put("status", "completed"),
            )) {
                var current = row().put("ref", row())
                val calls = mutableListOf<String>()
                val pane =
                    SubagentPaneControlController(
                        SubagentControlClient { _, method, _ ->
                            calls += method
                            roster(current)
                        },
                        "bot",
                        "parent",
                    )
                val reviewed = pane.refreshChildren().single()
                reviewed.draft = "保留这句"
                current = row().put("ref", row().put(field, changed))
                assertNull(field, pane.steer(reviewed, reviewed.draft))
                assertNull(field, pane.interrupt(reviewed))
                assertNull(field, pane.refreshTail(reviewed))
                assertFalse(field, reviewed.interruptRequested)
                assertEquals("保留这句", reviewed.draft)
                assertEquals(field, List(4) { "subagent.list" }, calls)
                assertTrue(
                    field,
                    runCatching {
                        projectSubagentRoster(JSONObject().put("tasks", JSONArray().put(current)), setOf("parent"), "bot")
                    }.isFailure,
                )
            }
        }

    @Test fun pinnedListAllowsAnExactInterruptEvenWhenSteeringClosed() =
        runTest {
            val pinned =
                JSONObject()
                    .put("subagent_id", "1")
                    .put("started_at", 1799999999.401012)
                    .put("status", "running")
                    .put("accepting_steer", false)
                    .put("goal", "读文件")
                    .put("child_session_id", JSONObject.NULL)
                    .put("parent_id", JSONObject.NULL)
                    .put("delegation_id", JSONObject.NULL)
            val calls = mutableListOf<String>()
            val pane =
                SubagentPaneControlController(
                    SubagentControlClient { _, method, args ->
                        calls += method
                        when (method) {
                            "subagent.list" -> roster(pinned)
                            "subagent.interrupt" -> {
                                assertEquals("parent", args.getString("session_id"))
                                assertEquals("1", args.getString("subagent_id"))
                                JSONObject().put("found", true).put("subagent_id", "1")
                            }
                            else -> error(method)
                        }
                    },
                    "bot",
                    "parent",
                )
            val selected = pane.refreshChildren().single()
            selected.draft = "保留"
            assertNull(pane.steer(selected, selected.draft))
            assertEquals(true, pane.interrupt(selected)?.found)
            assertEquals("保留", selected.draft)
            assertEquals(listOf("subagent.list", "subagent.list", "subagent.interrupt"), calls)
        }

    @Test fun aNewParentTurnDoesNotInheritTheOldDraftAndRevocationClearsIt() {
        val session =
            SessionState("parent").apply {
                sessionId = "parent"
                botProfile = "bot"
                live = LiveTurn("one")
            }
        val owner = TaskOwner("https://one.example", "account", 1, 2, "bot", 3, 4L to 5L)
        val child = roster(row()).ownedChildren("bot", "parent").single()
        val editors = session.subagentEditors.bind(TaskLocation.capture(owner, session, 1))
        val original = editors.select(child) { true }
        original.draft = "保留原文"
        session.live = LiveTurn("two")
        val current = editors.bind(TaskLocation.capture(owner, session, 1)).select(child) { true }
        assertEquals("", current.draft)
        assertNotSame(original, current)
        assertSame(original, editors.inactive(listOf(current)).single())
        session.holdForAccessLoss()
        assertTrue(editors.inactive(emptyList()).isEmpty())
    }

    @Test fun noIdentityOrDuplicateIdentityIsNeverActionable() =
        runTest {
            val missing = row().also { it.remove("started_at") }
            for (response in listOf(
                roster(missing),
                roster(row(), row()),
                roster(row().put("ref", JSONObject().put("session_id", "other"))),
                roster(row()).put("has_more", true),
                roster(row()).put("success", false),
            )) {
                val ctrl = SubagentPaneControlController(SubagentControlClient { _, _, _ -> response }, "bot", "parent")
                assertTrue(ctrl.refreshChildren().isEmpty())
                assertTrue(ctrl.children.isEmpty())
                assertNotNull(ctrl.rosterFeedback)
            }
        }

    @Test fun profileSummaryRejectsAnotherOwnerAndPreservesSubMillisecondWitnesses() {
        val brief = JSONObject().put("tasks", JSONArray().put(row()))
        val expected = projectSubagentRoster(brief, setOf("parent"), "bot").single().copy(ownerProfile = "bot")
        assertTrue(roster(row()).ownedChildren("bot", "parent").single().matchesSummary(expected))
        val changed = roster(row().put("started_at", "1799999999.401015")).ownedChildren("bot", "parent").single()
        assertEquals(expected.startedAtEpochMs, changed.startedAtEpochMs)
        assertFalse(changed.matchesSummary(expected))
        assertTrue(runCatching { projectSubagentRoster(brief, setOf("parent"), "other") }.isFailure)
        val proc = BackgroundProcessEntry("parent", "id", "cmd", startedEpochMs = 12, startedStamp = "0.01211")
        assertFalse(proc.sameProcess(proc.copy(startedStamp = "0.01219")))
        val access = NativeWorkspaceAccess.ParityTools("bot")
        assertTrue(access.allows("subagent.list", JSONObject().put("session_id", "parent")))
        assertFalse(access.allows("subagent.list", JSONObject()))
        assertFalse(access.allows("subagent.list", JSONObject().put("session_id", "parent").put("profile", "other")))
        assertFalse(access.allows("subagent.list", JSONObject().put("session_id", "parent").put("action", "interrupt")))
    }

    @Test fun beforeWireRechecksOwnerRouteAndChildGrants() =
        runTest {
            for (replaced in listOf("owner", "grant", "route")) {
                var owner = true
                var grant = true
                var route = true
                val sent = mutableListOf<String>()
                val client =
                    SubagentControlClient { _, method, _, check ->
                        if (method == "subagent.interrupt") {
                            when (replaced) {
                                "owner" -> owner = false
                                "grant" -> grant = false
                                "route" -> route = false
                            }
                        }
                        check()
                        sent.add(method)
                        roster(row())
                    }
                val ctrl = SubagentPaneControlController(client, "bot", "parent", { owner }, { { grant } }, connected = { route })
                val original = ctrl.refreshChildren().single()
                assertNull(ctrl.interrupt(original))
                assertEquals(listOf("subagent.list", "subagent.list"), sent)
                assertFalse(original.interruptRequested)
            }
        }

    @Test fun offlineRefusesWithoutAutoSendingAndOnlyAnExactReceiptClearsTheTypedText() =
        runTest {
            var online = true
            var response = JSONObject().put("status", "queued").put("subagent_id", "1").put("text", "指令")
            var sent = 0
            val client =
                SubagentControlClient { _, method, _ ->
                    if (method == "subagent.list") {
                        roster(row())
                    } else {
                        sent++
                        response
                    }
                }
            val ctrl = SubagentPaneControlController(client, "bot", "parent", connected = { online })
            val original = ctrl.refreshChildren().single()
            original.draft = "指令"
            online = false
            assertNull(ctrl.steer(original, original.draft))
            assertNull(ctrl.interrupt(original))
            assertEquals(0, sent)
            online = true
            assertSame(original, ctrl.refreshChildren().single())
            assertEquals(0, sent)
            response.put("ref", JSONObject().put("execution_generation", 8))
            assertNull(ctrl.steer(original, original.draft))
            assertEquals("指令", original.draft)
            response.remove("ref")
            response.put("status", "rejected")
            assertEquals(SubagentSteerStatus.REJECTED, ctrl.steer(original, original.draft)?.status)
            assertEquals("指令", original.draft)
            response.put("status", "queued")
            assertEquals(SubagentSteerStatus.QUEUED, ctrl.steer(original, original.draft)?.status)
            assertEquals("", original.draft)
            response = JSONObject().put("found", true).put("subagent_id", "1")
            assertTrue(ctrl.interrupt(original)?.found == true)
            assertNull(ctrl.interrupt(original))
            assertEquals(4, sent)
        }

    @Test fun inFlightReplacementNeverConsumesTheDraftOrAcceptsADuplicate() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            var writes = 0
            var fresh = row()
            val client =
                SubagentControlClient { _, method, _ ->
                    if (method == "subagent.list") {
                        roster(fresh)
                    } else {
                        writes++
                        gate.await()
                        JSONObject().put("status", "queued").put("subagent_id", "1").put("text", "原稿")
                    }
                }
            val ctrl = SubagentPaneControlController(client, "bot", "parent")
            val original = ctrl.refreshChildren().single()
            original.draft = "原稿"
            val pending = async(start = CoroutineStart.UNDISPATCHED) { ctrl.steer(original, original.draft) }
            assertTrue(original.busy)
            assertNull(ctrl.interrupt(original))
            assertNull(ctrl.steer(original, original.draft))
            fresh = row().put("started_at", "1800000000")
            val replacement = ctrl.refreshChildren().single()
            replacement.draft = "新稿"
            gate.complete(Unit)
            assertNull(pending.await())
            assertEquals(1, writes)
            assertEquals("原稿", original.draft)
            assertEquals("新稿", replacement.draft)
        }

    @Test fun closingTheForegroundBeforeWriteDoesNotConsumeADesktopApproval() =
        runTest {
            var visible = true
            val turn = LiveTurn()
            val sent = mutableListOf<String>()

            suspend fun send(cover: Boolean) {
                turn.sendDesktopApprovalReceipt("id", "p", "s", { visible }) { method, _, check ->
                    if (cover) visible = false
                    check()
                    sent.add(method)
                    JSONObject().put("acknowledged", true).put("ref", JSONObject().put("success", false))
                }
            }
            send(true)
            assertTrue(sent.isEmpty())
            assertTrue(turn.shownDesktopApprovals.isEmpty())
            visible = true
            send(false)
            send(false)
            assertEquals(listOf("approval.received"), sent)
            assertNotNull(turn.promptFeedback["id"])
        }

    @Test fun routeHintsDistinguishTransientBackoffFromUnknownAndUnavailable() {
        assertFalse(ServiceState().blocksTaskAction())
        for (issue in listOf(ServiceIssue.SERVER, ServiceIssue.RATE_LIMITED)) {
            assertFalse(ServiceState(issue = issue).blocksTaskAction())
            assertTrue(ServiceState(issue = issue, retryAtMs = 10L).blocksTaskAction())
        }
        for (issue in listOf(ServiceIssue.APP_RESTRICTED, ServiceIssue.DNS, ServiceIssue.TIMEOUT, ServiceIssue.INTERRUPTED)) {
            assertTrue(ServiceState(issue = issue).blocksTaskAction())
        }
    }
}
