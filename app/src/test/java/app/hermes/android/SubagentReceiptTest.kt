package app.hermes.android

import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubagentReceiptTest {
    private fun client(receipt: JSONObject) = SubagentControlClient { _, _, _ -> receipt }

    private fun process() = JSONObject().put("status", "killed").put("process_id", "p")

    private fun child() = JSONObject().put("found", true).put("subagent_id", "one")

    private fun command() = JSONObject().put("status", "queued").put("subagent_id", "one").put("text", "原指令")

    private suspend fun kill(receipt: JSONObject): ProcessKillStatus {
        val client =
            SubagentControlClient { _, method, _ ->
                when (method) {
                    "process.list" ->
                        JSONObject().put(
                            "processes",
                            JSONArray().put(
                                JSONObject()
                                    .put("session_id", "p")
                                    .put("command", "test")
                                    .put("status", "running")
                                    .put("started_epoch", 42.3),
                            ),
                        )
                    "process.kill" -> receipt
                    else -> error(method)
                }
            }
        val selected = client.listProcesses("bot", "a").single()
        return requireNotNull(client.killProcess("bot", "a", selected, { true })).status
    }

    @Test fun canonicalAndOptionalEchoesDoNotRequireNonexistentProtocolFields() =
        runTest {
            val canonical = JSONObject().put("status", "killed").put("session_id", "p")
            assertEquals(ProcessKillStatus.KILLED, kill(canonical))
            assertEquals(ProcessKillStatus.KILLED, kill(process()))
            assertEquals(ProcessKillStatus.ALREADY_EXITED, kill(JSONObject().put("status", "already_exited")))
            val ref = JSONObject().put("session_id", "a").put("profile", "bot").put("success", true)
            assertEquals(ProcessKillStatus.KILLED, kill(process().put("ref", ref.put("process_id", "p"))))
            assertTrue(client(child()).interruptSubagent("bot", "a", "one").found)
            assertFalse(client(child().put("found", false)).interruptSubagent("bot", "a", "one").found)
            assertEquals(SubagentSteerStatus.QUEUED, client(command()).steerSubagent("bot", "a", "one", "原指令").status)
            assertEquals(
                SubagentSteerStatus.REJECTED,
                client(command().put("status", "rejected")).steerSubagent("bot", "a", "one", "原指令").status,
            )
        }

    // A matching session_id and child do not override an explicit mismatch on either envelope.
    private fun parentEcho(
        reply: JSONObject,
        parent: Any,
        nested: Any,
    ) = reply
        .put("session_id", "a")
        .put("parent_session_id", parent)
        .put("ref", JSONObject().put("session_id", "a").put("parent_session_id", nested))

    private fun contradictoryParents(reply: () -> JSONObject) =
        listOf(
            parentEcho(reply(), "b", "a"),
            parentEcho(reply(), "a", "b"),
            parentEcho(reply(), "b", "b"),
            parentEcho(reply(), JSONObject.NULL, "a"),
            parentEcho(reply(), "a", ""),
        )

    @Test fun theProcessListItselfMustBelongToTheReviewedSession() =
        runTest {
            fun processes() =
                JSONObject().put(
                    "processes",
                    JSONArray().put(
                        JSONObject()
                            .put("session_id", "p")
                            .put("status", "running")
                            .put("command", "test")
                            .put("started_epoch", 42.3),
                    ),
                )
            val selected = client(processes()).listProcesses("bot", "a").single()
            for (reply in contradictoryParents(::processes)) {
                val calls = mutableListOf<String>()
                val scoped =
                    SubagentControlClient { _, method, _ ->
                        calls += method
                        reply
                    }
                val result = scoped.killSelectedProcesses("bot", "a", listOf(selected)) { true }
                assertEquals(ProcessStopOutcome(0, unconfirmed = 1), result)
                assertEquals(listOf("process.list"), calls)
            }
        }

    @Test fun steeringRequiresConsistentParentAcknowledgement() =
        runTest {
            suspend fun steer(reply: JSONObject) = client(reply).steerSubagent("bot", "a", "one", "原指令")
            assertEquals(SubagentSteerStatus.QUEUED, steer(parentEcho(command(), "a", "a")).status)
            for (reply in contradictoryParents(::command)) {
                assertTrue(runCatching { steer(reply) }.exceptionOrNull() is NativeTurnUnconfirmed)
            }
        }

    @Test fun interruptionRequiresConsistentParentEvenWhenFound() =
        runTest {
            suspend fun interrupt(reply: JSONObject) = client(reply).interruptSubagent("bot", "a", "one")
            assertTrue(interrupt(parentEcho(child(), "a", "a")).found)
            for (reply in contradictoryParents(::child)) {
                assertTrue(runCatching { interrupt(reply) }.exceptionOrNull() is NativeTurnUnconfirmed)
            }
        }

    @Test fun outputRequiresConsistentParentEvenWhenChildIdMatches() =
        runTest {
            fun output() = JSONObject().put("subagent_id", "one").put("available", true).put("text", "末段")

            suspend fun read(reply: JSONObject) = client(reply).tailSubagent("bot", "a", "one")
            assertEquals("末段", read(output()).text)
            assertEquals("末段", read(parentEcho(output(), "a", "a")).text)
            for (reply in contradictoryParents(::output)) {
                assertTrue(runCatching { read(reply) }.exceptionOrNull() is NativeTurnUnconfirmed)
            }
        }

    @Test fun outputRetainsTheNativeByteLimitAndRedactionOnTheSingleReadPath() =
        runTest {
            val atLimit = "中 ".repeat(4095) + "😀"
            assertEquals(MAX_SUBAGENT_TAIL_BYTES, atLimit.toByteArray().size)

            suspend fun read(reply: JSONObject) = client(reply).tailSubagent("bot", "a", "one")
            val canonical =
                JSONObject()
                    .put("subagent_id", "one")
                    .put("available", true)
                    .put("truncated", true)
                    .put("text", atLimit)
            assertEquals(SubagentTailSnapshot("one", true, atLimit, truncated = true), read(canonical))
            val tooLarge = canonical.put("text", atLimit + "!")
            assertTrue(runCatching { read(tooLarge) }.exceptionOrNull() is NativeTurnUnconfirmed)
            val alternate = JSONObject().put("output_tail", "原内容 /Users/alice/private.txt")
            assertFalse(read(alternate).text.contains("alice"))
            assertTrue(read(alternate).text.startsWith("原内容"))
            alternate.put("ref", JSONObject().put("parent_session_id", "b"))
            assertTrue(runCatching { read(alternate) }.exceptionOrNull() is NativeTurnUnconfirmed)
        }

    @Test fun conflictingParentKeepsPriorOutputAndDraftAndNeverMarksInterrupted() =
        runTest {
            val row =
                JSONObject()
                    .put("subagent_id", "one")
                    .put("status", "running")
                    .put("started_at", 123)
                    .put("parent_session_id", "a")
                    .put("parent_id", "other-worker")

            fun roster() = JSONObject().put("subagents", JSONArray().put(row))
            val writes = mutableListOf<String>()
            var conflict = false
            val transport =
                SubagentControlClient { _, method, _ ->
                    val reply =
                        when (method) {
                            "subagent.list" -> roster()
                            "subagent.tail" ->
                                JSONObject()
                                    .put("available", true)
                                    .put("subagent_id", "one")
                                    .put("text", if (conflict) "别的会话" else "原内容")
                            "subagent.steer" -> command().also { writes += method }
                            "subagent.interrupt" -> child().also { writes += method }
                            else -> error(method)
                        }
                    if (method == "subagent.list" || !conflict) reply else parentEcho(reply, "a", "b")
                }
            val pane = SubagentPaneControlController(transport, "bot", "a")
            val target = pane.refreshChildren().single()
            assertEquals("原内容", pane.refreshTail(target)?.text)
            conflict = true
            target.draft = "原指令"
            assertNull(pane.steer(target, target.draft))
            assertEquals("原指令", target.draft)
            assertFalse(target.feedback.isNullOrEmpty())
            assertNull(pane.interrupt(target))
            assertFalse(target.interruptRequested)
            assertNull(pane.refreshTail(target))
            assertEquals("原内容", target.tail?.text)
            assertFalse(target.tailIssue.isNullOrEmpty())
            assertEquals(listOf("subagent.steer", "subagent.interrupt"), writes)
            for (badRoster in contradictoryParents(::roster)) {
                assertTrue(runCatching { badRoster.ownedChildren("bot", "a") }.exceptionOrNull() is NativeTurnUnconfirmed)
            }
        }

    @Test fun contradictoryFlagsNeverConfirmAnyWrites() =
        runTest {
            for (flag in listOf("ok", "success", "accepted", "delivered", "error", "scope_stop_failed")) {
                for (nested in listOf(false, true)) {
                    fun JSONObject.contradict(): JSONObject {
                        val value = flag == "error" || flag == "scope_stop_failed"
                        return if (nested) put("ref", JSONObject().put(flag, value)) else put(flag, value)
                    }
                    assertEquals(ProcessKillStatus.ERROR, kill(process().contradict()))
                    assertTrue(
                        runCatching { client(child().contradict()).interruptSubagent("bot", "a", "one") }
                            .exceptionOrNull() is NativeTurnUnconfirmed,
                    )
                    assertTrue(
                        runCatching { client(command().contradict()).steerSubagent("bot", "a", "one", "原指令") }
                            .exceptionOrNull() is NativeTurnUnconfirmed,
                    )
                }
            }
        }

    @Test fun otherChildSessionProcessAndNestedResultsAreNotOurReceipts() =
        runTest {
            val badParent = listOf(JSONObject().put("profile", "elsewhere"), JSONObject().put("session_id", "b"))
            for (
            ref in badParent +
                listOf(
                    JSONObject().put("process_id", "other"),
                    JSONObject().put("parent_session_id", "b"),
                    JSONObject().put("killed", false),
                    JSONObject().put("running", true),
                    JSONObject().put("status", "not_found"),
                    JSONObject().put("pid", 91),
                    JSONObject().put("execution_generation", 91),
                    JSONObject().put("started_epoch", 42.31),
                    JSONObject().put("command", "other"),
                    JSONObject().put("owner_task_id", "other"),
                    JSONObject().put("ref", JSONObject().put("process_id", "other")),
                )
            ) {
                assertEquals(ProcessKillStatus.ERROR, kill(process().put("ref", ref)))
            }
            for (
            ref in badParent +
                listOf(
                    JSONObject().put("subagent_id", "other"),
                    JSONObject().put("ref", JSONObject().put("subagent_id", "other")),
                    JSONObject().put("found", false),
                    JSONObject().put("interrupted", false),
                    JSONObject().put("status", "error"),
                )
            ) {
                assertTrue(
                    runCatching { client(child().put("ref", ref)).interruptSubagent("bot", "a", "one") }
                        .exceptionOrNull() is NativeTurnUnconfirmed,
                )
            }
            for (
            ref in badParent +
                listOf(
                    JSONObject().put("text", "新指令"),
                    JSONObject().put("status", "rejected"),
                    JSONObject().put("subagent_id", "two"),
                )
            ) {
                assertTrue(
                    runCatching { client(command().put("ref", ref)).steerSubagent("bot", "a", "one", "原指令") }
                        .exceptionOrNull() is NativeTurnUnconfirmed,
                )
            }
        }
}
