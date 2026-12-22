package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class AgentAndSubagentWiringTest {
    private fun subPart(
        id: String,
        sourceId: String = "",
        childSessionId: String? = "child-$id",
        status: String = "running",
        goal: String = "子任务 $id",
    ): Part.Subagent =
        Part.Subagent(
            subagentId = id,
            sourceSubagentId = sourceId,
            childSessionId = childSessionId,
            goal = goal,
            taskIndex = 0,
            taskCount = 1,
            model = "claude-sonnet",
            status = status,
            summary = "",
            preview = "",
            durationSeconds = 5.0,
            filesRead = emptyList(),
            filesWritten = emptyList(),
            inputTokens = 10,
            outputTokens = 20,
            costUsd = 0.0,
            outputTail = "",
            toolCount = 1,
        )

    @Test
    fun sanitizeExportArchiveFileNameStripsTraversalControlCharsAndEnsuresExtension() {
        assertEquals("coder.tar.gz", sanitizeExportArchiveFileName("coder.tar.gz"))
        assertEquals("agent.tgz", sanitizeExportArchiveFileName("agent.tgz"))
        assertEquals("passwd.tar.gz", sanitizeExportArchiveFileName("../../etc/passwd"))
        assertEquals("secret.tar.gz", sanitizeExportArchiveFileName("C:\\Users\\alice\\secret"))
        assertEquals("my-bot-v1.tar.gz", sanitizeExportArchiveFileName(" my bot:v1\n\t "))
        assertEquals("agent-export.tar.gz", sanitizeExportArchiveFileName(""))
        assertEquals("agent-export.tar.gz", sanitizeExportArchiveFileName("..."))
        assertEquals(
            "distribution.yaml",
            sanitizeExportArchiveFileName("", mimeType = "application/x-yaml"),
        )
        assertEquals(
            "agent.yaml",
            sanitizeExportArchiveFileName("agent", mimeType = "text/yaml"),
        )
        val overlong = sanitizeExportArchiveFileName("a".repeat(140) + ".tar.gz")
        assertTrue(overlong.length <= 96)
        assertTrue(overlong.endsWith(".tar.gz"))
    }

    @Test
    fun resolveBotManagementCallbacksRespectsPrecedenceAndPreservesAllQuickPanelHooks() {
        val log = mutableListOf<String>()
        var savedPayload: Triple<String, String, ByteArray>? = null

        val quickActions =
            AgentQuickPanelNavigationActions(
                onNewChat = { log.add("quick:chat:$it") },
                onSwitchModel = { log.add("quick:model:$it") },
                onOpenTasks = { log.add("quick:tasks:$it") },
                onOpenMemory = { log.add("quick:memory:$it") },
                onOpenCapabilities = { log.add("quick:caps:$it") },
                onOpenStats = { log.add("quick:stats:$it") },
            )
        val resolved =
            resolveBotManagementCallbacks(
                quickActions = quickActions,
                explicitOnOpenTasks = { log.add("explicit:tasks:$it") },
                explicitOnOpenMemory = { log.add("explicit:memory:$it") },
                explicitOnOpenStats = { log.add("explicit:stats:$it") },
                explicitOnSaveExportedArchive = { name, mime, bytes ->
                    savedPayload = Triple(name, mime, bytes)
                },
                defaultOnNewChat = { log.add("default:chat:$it") },
                defaultOnSwitchModel = { log.add("default:model:$it") },
                defaultOnOpenMemory = { log.add("default:memory:$it") },
                defaultOnOpenCapabilities = { log.add("default:caps:$it") },
                defaultOnOpenStats = { log.add("default:stats:$it") },
                defaultOnSaveExportedArchive = { _, _, _ -> log.add("default:save") },
            )

        resolved.onNewChat!!.invoke("coder")
        resolved.onSwitchModel!!.invoke("coder")
        resolved.onOpenTasks!!.invoke("coder")
        resolved.onOpenMemory!!.invoke("coder")
        resolved.onOpenCapabilities!!.invoke("coder")
        resolved.onOpenStats!!.invoke("coder")
        val archiveBytes = byteArrayOf(0x1f, 0x8b.toByte(), 0x08)
        resolved.onSaveExportedArchive!!.invoke("coder.tar.gz", "application/gzip", archiveBytes)

        assertEquals(
            listOf(
                "quick:chat:coder",
                "quick:model:coder",
                "explicit:tasks:coder",
                "explicit:memory:coder",
                "quick:caps:coder",
                "explicit:stats:coder",
            ),
            log,
        )
        assertNotNull(savedPayload)
        assertEquals("coder.tar.gz", savedPayload!!.first)
        assertEquals("application/gzip", savedPayload!!.second)
        assertArrayEquals(archiveBytes, savedPayload!!.third)
    }

    @Test
    fun resolveBotManagementCallbacksFallsBackToDefaultsWhenQuickActionsMissing() {
        val log = mutableListOf<String>()
        val resolved =
            resolveBotManagementCallbacks(
                quickActions = null,
                defaultOnNewChat = { log.add("default:chat:$it") },
                defaultOnSwitchModel = { log.add("default:model:$it") },
                defaultOnOpenMemory = { log.add("default:memory:$it") },
                defaultOnOpenCapabilities = { log.add("default:caps:$it") },
                defaultOnOpenStats = { log.add("default:stats:$it") },
                defaultOnSaveExportedArchive = { name, _, _ -> log.add("default:save:$name") },
            )

        assertNull(resolved.onOpenTasks)
        resolved.onNewChat!!.invoke("writer")
        resolved.onSwitchModel!!.invoke("writer")
        resolved.onOpenMemory!!.invoke("writer")
        resolved.onOpenCapabilities!!.invoke("writer")
        resolved.onOpenStats!!.invoke("writer")
        resolved.onSaveExportedArchive!!.invoke("writer.tar.gz", "application/gzip", byteArrayOf(1))

        assertEquals(
            listOf(
                "default:chat:writer",
                "default:model:writer",
                "default:memory:writer",
                "default:caps:writer",
                "default:stats:writer",
                "default:save:writer.tar.gz",
            ),
            log,
        )
    }

    @Test
    fun resolveSubagentIdsPreferCanonicalIdsAndNeverUseChildSessionId() {
        assertEquals("sess-live", resolveSubagentControlSessionId(" sess-live ", "sess-stored"))
        assertEquals("sess-stored", resolveSubagentControlSessionId("   ", "sess-stored"))
        assertNull(resolveSubagentControlSessionId(null, "  "))

        val withSource =
            AgentActivity(
                id = "batch:d1:0",
                title = "检索代码",
                status = SubState.RUNNING,
                task = subPart(id = "local-1", sourceId = "sub_canonical_42", childSessionId = "child-transcript-9"),
                roster = SubagentRosterItem("sub_roster_7", "sess-live", "检索代码", "running"),
            )
        assertEquals("sub_canonical_42", resolveSubagentTargetId(withSource))

        val withTaskIdOnly =
            AgentActivity(
                id = "id:sub_task_2",
                title = "编译检查",
                status = SubState.RUNNING,
                task = subPart(id = "sub_task_2", sourceId = "", childSessionId = "child-transcript-2"),
            )
        assertEquals("sub_task_2", resolveSubagentTargetId(withTaskIdOnly))

        val rosterOnly =
            AgentActivity(
                id = "id:sub_roster_9",
                title = "后台分析",
                status = SubState.RUNNING,
                roster = SubagentRosterItem("sub_roster_9", "sess-live", "后台分析", "running"),
            )
        assertEquals("sub_roster_9", resolveSubagentTargetId(rosterOnly))

        val reportOnly =
            AgentActivity(
                id = "report:deleg-1",
                title = "汇总报告",
                status = SubState.DONE,
                report = "已完成",
            )
        assertNull(resolveSubagentTargetId(reportOnly))

        val childOnlyWithoutSubagentId =
            AgentActivity(
                id = "id:blank",
                title = "无有效子代理 ID",
                status = SubState.RUNNING,
                task = subPart(id = "   ", sourceId = "", childSessionId = "child-must-never-be-used"),
            )
        assertNull(resolveSubagentTargetId(childOnlyWithoutSubagentId))
    }

    @Test
    fun mergeSubagentSummaryWithTailAppendsDeduplicatesAndRespectsTruncation() {
        val tail =
            SubagentTailSnapshot(
                subagentId = "sub-1",
                available = true,
                text = "step 1 ok\nstep 2 running",
                truncated = true,
            )
        val merged = mergeSubagentSummaryWithTail("正在验证脚本", tail)
        assertTrue(merged.startsWith("正在验证脚本\n\n实时输出尾部（已截断）\n"))
        assertTrue(merged.contains("step 2 running"))

        // Already present in base summary -> no duplicate copy of tail text.
        val deduped = mergeSubagentSummaryWithTail("step 1 ok\nstep 2 running", tail)
        assertEquals("step 1 ok\nstep 2 running\n\n（实时输出已截断）", deduped)

        // Unavailable or blank tail leaves base untouched.
        assertEquals(
            "原有摘要",
            mergeSubagentSummaryWithTail(
                "原有摘要",
                SubagentTailSnapshot("sub-1", available = false, text = "ignored"),
            ),
        )
        assertEquals("原有摘要", mergeSubagentSummaryWithTail("原有摘要", null))
    }

    @Test
    fun isSubagentControlUnsupportedErrorDistinguishesUnsupportedFromTransientFailures() {
        assertTrue(isSubagentControlUnsupportedError(NativeGatewayRpcException(-32601, "method_not_found")))
        assertTrue(isSubagentControlUnsupportedError(NativeGatewayRpcException(4003, "permission_denied")))
        assertTrue(isSubagentControlUnsupportedError(NativeGatewayRpcException(500, "unknown_method")))
        assertTrue(isSubagentControlUnsupportedError(ApiException("Not Found", httpCode = 404)))
        assertTrue(isSubagentControlUnsupportedError(ApiException("Not Implemented", httpCode = 501)))
        assertFalse(isSubagentControlUnsupportedError(ApiException("临时超时", httpCode = 503, retryable = true)))
        assertFalse(isSubagentControlUnsupportedError(IllegalStateException("network reset")))
    }

    @Test
    fun controllerExecutesSubagentSteerInterruptTailAndProcessLifecycleRpcs() =
        runTest {
            val recorded = mutableListOf<Pair<String, JSONObject>>()
            var processRows =
                listOf(
                    JSONObject()
                        .put("session_id", "sess-1")
                        .put("process_id", "proc-1")
                        .put("command", "pytest -q")
                        .put("status", "running")
                        .put("uptime_seconds", 14),
                    JSONObject()
                        .put("session_id", "sess-1")
                        .put("process_id", "proc-2")
                        .put("command", "npm run build")
                        .put("status", "running")
                        .put("uptime_seconds", 30),
                )
            val client =
                SubagentControlClient { profile, method, params ->
                    assertEquals("coder", profile)
                    recorded.add(method to JSONObject(params.toString()))
                    when (method) {
                        "subagent.steer" ->
                            JSONObject()
                                .put("status", "queued")
                                .put("subagent_id", params.getString("subagent_id"))
                                .put("text", params.getString("text"))
                        "subagent.interrupt" ->
                            JSONObject()
                                .put("found", true)
                                .put("subagent_id", params.getString("subagent_id"))
                        "subagent.tail" ->
                            JSONObject()
                                .put("available", true)
                                .put("text", "running unit checks...")
                                .put("truncated", false)
                        "process.list" ->
                            JSONObject().put("processes", JSONArray(processRows))
                        "process.kill" -> {
                            val killedId = params.getString("process_id")
                            processRows = processRows.filterNot { it.getString("process_id") == killedId }
                            JSONObject()
                                .put("status", "killed")
                                .put("process_id", killedId)
                        }
                        "process.stop" -> {
                            val count = processRows.size
                            processRows = emptyList()
                            JSONObject()
                                .put("killed", count)
                                .put("delegations", 0)
                        }
                        else -> error("Unexpected RPC: $method")
                    }
                }

            val ctrl = SubagentPaneControlController(client, profile = "coder", sessionId = "sess-1")

            val tail = ctrl.refreshTail("sub-9")
            assertNotNull(tail)
            assertEquals("running unit checks...", ctrl.tails["sub-9"]?.text)

            val steer = ctrl.steer("sub-9", "  优先修复单测  ")
            assertEquals(SubagentSteerStatus.QUEUED, steer?.status)
            assertEquals(SubagentSteerStatus.QUEUED.label, ctrl.interventionFeedbackBySubagent["sub-9"])
            assertNull(ctrl.interventionBusyBySubagent["sub-9"])

            val interrupt = ctrl.interrupt("sub-9")
            assertEquals(true, interrupt?.found)
            assertEquals("已请求中断子代理", ctrl.interventionFeedbackBySubagent["sub-9"])
            assertNull(ctrl.interventionBusyBySubagent["sub-9"])

            val initialProcs = ctrl.refreshProcesses()
            assertEquals(listOf("proc-1", "proc-2"), initialProcs.map { it.processId })

            val killOutcome = ctrl.killProcess(initialProcs.first())
            assertEquals(ProcessKillStatus.KILLED, killOutcome?.status)
            assertEquals(listOf("proc-2"), ctrl.processes.map { it.processId })
            assertEquals(ProcessKillStatus.KILLED.label, ctrl.processFeedback)
            assertFalse(ctrl.processBusy)

            val stopOutcome = ctrl.stopAllProcesses()
            assertEquals(1, stopOutcome?.killed)
            assertTrue(ctrl.processes.isEmpty())
            assertEquals("已停止 1 个后台进程", ctrl.processFeedback)
            assertFalse(ctrl.processBusy)

            val methods = recorded.map { it.first }
            assertEquals(
                listOf(
                    "subagent.tail",
                    "subagent.steer",
                    "subagent.interrupt",
                    "process.list",
                    "process.kill",
                    "process.list",
                    "process.stop",
                    "process.list",
                ),
                methods,
            )
            // Strict read-only teammate wait invariant: zero bot_relay.* write RPCs ever issued.
            assertTrue(methods.none { it.startsWith("bot_relay.") || it.contains("cancel") })
            val steerParams = recorded[1].second
            assertEquals("sess-1", steerParams.getString("session_id"))
            assertEquals("sub-9", steerParams.getString("subagent_id"))
            assertEquals("优先修复单测", steerParams.getString("text"))
        }

    @Test
    fun controllerDegradesGracefullyWhenServerLacksProcessOrInterventionRpcs() =
        runTest {
            var processListCalls = 0
            val client =
                SubagentControlClient { _, method, _ ->
                    if (method == "process.list") processListCalls++
                    throw NativeGatewayRpcException(-32601, "method_not_found")
                }

            val ctrl = SubagentPaneControlController(client, profile = "default", sessionId = "sess-2")
            assertTrue(ctrl.refreshProcesses().isEmpty())
            assertTrue(ctrl.processesUnsupported)
            assertNull(ctrl.processFeedback)
            // Subsequent refresh short-circuits once unsupported is established.
            assertTrue(ctrl.refreshProcesses().isEmpty())
            assertEquals(1, processListCalls)

            assertNull(ctrl.steer("sub-1", "hi"))
            assertEquals("当前服务器暂不支持引导运行中的子代理", ctrl.interventionFeedbackBySubagent["sub-1"])
            assertNull(ctrl.interventionBusyBySubagent["sub-1"])

            assertNull(ctrl.interrupt("sub-1"))
            assertEquals("当前服务器暂不支持中断子代理", ctrl.interventionFeedbackBySubagent["sub-1"])
            assertNull(ctrl.interventionBusyBySubagent["sub-1"])
        }

    @Test
    fun controllerDiscardsStaleResponsesWhenSessionScopeChangesMidFlight() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val stillCurrent = AtomicBoolean(true)
            val client =
                SubagentControlClient { _, method, params ->
                    gate.await()
                    when (method) {
                        "subagent.steer" ->
                            JSONObject()
                                .put("status", "queued")
                                .put("subagent_id", params.getString("subagent_id"))
                                .put("text", params.getString("text"))
                        "process.list" ->
                            JSONObject().put(
                                "processes",
                                JSONArray().put(
                                    JSONObject()
                                        .put("session_id", "sess-old")
                                        .put("process_id", "stale-proc")
                                        .put("command", "sleep 60")
                                        .put("status", "running"),
                                ),
                            )
                        else -> JSONObject()
                    }
                }

            val ctrl =
                SubagentPaneControlController(
                    client = client,
                    profile = "default",
                    sessionId = "sess-old",
                    isCurrent = { stillCurrent.get() },
                )

            val steerJob = async { ctrl.steer("sub-stale", "continue") }
            val listJob = async { ctrl.refreshProcesses() }

            // User switches session before RPC completes.
            stillCurrent.set(false)
            gate.complete(Unit)

            assertNull(steerJob.await())
            assertTrue(listJob.await().isEmpty())
            assertNull(ctrl.interventionFeedbackBySubagent["sub-stale"])
            assertNull(ctrl.interventionBusyBySubagent["sub-stale"])
            assertTrue(ctrl.processes.isEmpty())
            assertFalse(ctrl.processesLoading)
        }
}
