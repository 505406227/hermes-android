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

    private fun agent(profile: String) = TaskOwner("https://local.invalid", "scope", 4, 7L, profile, 1L, 2L to 3L)

    @Test
    fun resolveBotManagementCallbacksRespectsPrecedenceAndPreservesAllQuickPanelHooks() {
        val log = mutableListOf<String>()
        var savedPayload: Triple<String, String, ByteArray>? = null

        val quickActions =
            AgentQuickPanelNavigationActions(
                onNewChat = {
                    log.add("quick:chat:${it.profile}")
                    null
                },
                onSwitchModel = {
                    log.add("quick:model:${it.profile}")
                    null
                },
                onOpenTasks = {
                    log.add("quick:tasks:${it.profile}")
                    null
                },
                onOpenMemory = {
                    log.add("quick:memory:${it.profile}")
                    null
                },
                onOpenCapabilities = {
                    log.add("quick:caps:${it.profile}")
                    null
                },
                onOpenStats = {
                    log.add("quick:stats:${it.profile}")
                    null
                },
            )
        val resolved =
            resolveBotManagementCallbacks(
                quickActions = quickActions,
                explicitOnOpenTasks = {
                    log.add("explicit:tasks:${it.profile}")
                    null
                },
                explicitOnOpenMemory = {
                    log.add("explicit:memory:${it.profile}")
                    null
                },
                explicitOnOpenStats = {
                    log.add("explicit:stats:${it.profile}")
                    null
                },
                explicitOnSaveExportedArchive = { name, mime, bytes ->
                    savedPayload = Triple(name, mime, bytes)
                },
                defaultOnNewChat = {
                    log.add("default:chat:${it.profile}")
                    null
                },
                defaultOnSwitchModel = {
                    log.add("default:model:${it.profile}")
                    null
                },
                defaultOnOpenMemory = {
                    log.add("default:memory:${it.profile}")
                    null
                },
                defaultOnOpenCapabilities = {
                    log.add("default:caps:${it.profile}")
                    null
                },
                defaultOnOpenStats = {
                    log.add("default:stats:${it.profile}")
                    null
                },
                defaultOnSaveExportedArchive = { _, _, _ -> log.add("default:save") },
            )

        resolved.actions.onNewChat!!.invoke(agent("coder"))
        resolved.actions.onSwitchModel!!.invoke(agent("coder"))
        resolved.actions.onOpenTasks!!.invoke(agent("coder"))
        resolved.actions.onOpenMemory!!.invoke(agent("coder"))
        resolved.actions.onOpenCapabilities!!.invoke(agent("coder"))
        resolved.actions.onOpenStats!!.invoke(agent("coder"))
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
                defaultOnNewChat = {
                    log.add("default:chat:${it.profile}")
                    null
                },
                defaultOnSwitchModel = {
                    log.add("default:model:${it.profile}")
                    null
                },
                defaultOnOpenMemory = {
                    log.add("default:memory:${it.profile}")
                    null
                },
                defaultOnOpenCapabilities = {
                    log.add("default:caps:${it.profile}")
                    null
                },
                defaultOnOpenStats = {
                    log.add("default:stats:${it.profile}")
                    null
                },
                defaultOnSaveExportedArchive = { name, _, _ -> log.add("default:save:$name") },
            )

        assertNull(resolved.actions.onOpenTasks)
        resolved.actions.onNewChat!!.invoke(agent("writer"))
        resolved.actions.onSwitchModel!!.invoke(agent("writer"))
        resolved.actions.onOpenMemory!!.invoke(agent("writer"))
        resolved.actions.onOpenCapabilities!!.invoke(agent("writer"))
        resolved.actions.onOpenStats!!.invoke(agent("writer"))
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
    fun botActionsKeepTheSelectedOwnerAcrossEveryRouteAndRefuseStaleMenus() {
        val selected = agent("b")
        val conversation = agent("a")
        var current: TaskOwner? = selected
        val opened = mutableListOf<Triple<TaskOwner, ParityRoute, RouteFocus?>>()
        val edits = mutableListOf<Pair<TaskOwner, BotProfileField?>>()
        val direct = mutableListOf<TaskOwner>()
        val actions =
            agentPanelActions(
                ownerForBot = { if (it == "a") conversation else current },
                modelFor = { agentPanelModel(it, null, null, emptyList(), false, "a") },
                avatarFor = { null },
                openPage = { page, owner, focus -> opened.add(Triple(owner, page, focus)) },
                openProfile = { owner, field ->
                    edits.add(owner to field)
                    null
                },
                openSchedule = {
                    direct.add(it)
                    null
                },
                openDraft = {
                    direct.add(it)
                    null
                },
                review = { _, _ -> error("Unexpected task") },
            )
        val menu = requireNotNull(actions.ownerForBot("b"))
        assertEquals("b", actions.model(menu)?.profileId)
        val choices =
            listOf(
                actions.onOpenMemory,
                actions.onOpenCapabilities,
                actions.onOpenStats,
                actions.onOpenTasks,
                actions.onModelPreferences,
                actions.onImport,
                actions.onExport,
                actions.onOpenSettings,
                actions.onSwitchModel,
                actions.onOpenPersona,
                actions.onOpenSchedule,
                actions.onNewChat,
            ).map { requireNotNull(it) }
        choices.forEach { assertNull(actions.open(menu, it)) }
        assertEquals(
            listOf(
                ParityRoute.MemoryEditor,
                ParityRoute.Plugins,
                ParityRoute.Analytics,
                ParityRoute.CommandCenter,
                ParityRoute.ModelAdvanced,
                ParityRoute.BotDistribution(importing = true),
                ParityRoute.BotDistribution(importing = false),
            ),
            opened.map { it.second },
        )
        assertTrue(opened.all { it.first === selected })
        assertEquals(RouteFocus.Skills, opened[1].third)
        assertEquals(RouteFocus.BotTasks(selected), opened[3].third)
        assertEquals(listOf(null, BotProfileField.Model, BotProfileField.Soul), edits.map { it.second })
        assertTrue(edits.all { it.first === selected })
        assertEquals(listOf(selected, selected), direct)
        val refused =
            listOf(
                null,
                selected.copy(server = "https://remote.invalid"),
                selected.copy(account = "other"),
                selected.copy(login = 5),
                selected.copy(authentication = 8L),
                selected.copy(profileEpoch = 2L to 4L),
                selected.copy(grant = 2L),
                selected.copy(peerRevision = 2),
            )
        for (other in refused) {
            current = other
            assertNull(actions.model(menu))
            choices.forEach { assertEquals(CHANGED_ROUTE_OWNER, actions.open(menu, it)) }
        }
        assertEquals(7, opened.size)
        assertEquals(3, edits.size)
        assertEquals(2, direct.size)
    }

    @Test
    fun matchingNamesCannotBringAnotherBotsStatusIntoThePanelOrItsTaskBoard() {
        val target = agent("b")

        fun item(
            id: String,
            actor: TaskOwner,
            category: CommandCenterCategory,
        ) = CommandCenterItem(
            id,
            id,
            CommandCenterSource(actor.server, "same", actor.profile, "same", owner = actor),
            category,
            CommandCenterStage.RUNNING,
            id,
        )
        val items =
            listOf(
                item("other", agent("a"), CommandCenterCategory.APPROVAL),
                item("old", target.copy(grant = 0L), CommandCenterCategory.APPROVAL),
                item("peer", target.copy(server = "https://other.invalid"), CommandCenterCategory.ACTIVE_RUN),
                item("child", target, CommandCenterCategory.SUBAGENT),
                item("question", target, CommandCenterCategory.CLARIFICATION),
            )
        val a = BotProfileSummary("a", "same", "", false, null, null)
        val b = a.copy(name = "b")
        val panel = agentPanelModel(target, b, BotProfileDetails(a, "sensitive", "sensitive", "sensitive", "sensitive"), items, false, "a")
        assertEquals("", panel.model)
        assertEquals("", panel.description)
        assertEquals("b", panel.profileId)
        assertEquals(1, panel.activeTaskCount)
        assertEquals(1, panel.activeSubagentCount)
        assertEquals(1, panel.pendingAttentionCount)
        assertEquals(listOf("question", "child"), panel.activeTasks.map { it.id })
        assertEquals(AgentQuickStatus.WAITING_ATTENTION, panel.status)
        val snapshot = CommandCenterSnapshot(items, CommandCenterAggregator.countsFor(items))
        val mine = snapshot.forAgent(target)
        assertEquals(listOf("child", "question"), mine.items.map { it.id })
        assertEquals(1, mine.counts.totalActive)
        assertEquals(1, mine.counts.totalAttention)
        assertEquals(3, snapshot.counts.totalAttention)
        assertEquals(5, snapshot.items.size)
    }

    @Test
    fun capabilityErrorsNeverExposePrivateConfigurationOrProviderText() {
        val sensitive = "/srv/sensitive/config.yaml"
        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        assertEquals("读取失败", capabilityActionNotice(zhRes, IllegalArgumentException(sensitive), "读取失败"))
        assertEquals(LOGIN_EXPIRED_MESSAGE, capabilityActionNotice(zhRes, ApiException(sensitive, 401), "读取失败"))
        assertFalse(capabilityActionNotice(zhRes, ApiException(sensitive, 403), "读取失败").contains(sensitive))
        assertTrue(capabilityActionNotice(zhRes, ApiException(sensitive, 503, maybeAccepted = true), "失败").contains("未确认"))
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

    private fun activeChild(id: String): JSONObject =
        JSONObject().put(
            "subagents",
            JSONArray().put(JSONObject().put("started_at", 42.3).put("status", "running").put("subagent_id", id)),
        )

    @Test
    fun controllerExecutesSubagentSteerInterruptTailAndProcessLifecycleRpcs() =
        runTest {
            val recorded = mutableListOf<Pair<String, JSONObject>>()
            var processRows =
                listOf(
                    JSONObject()
                        .put("session_id", "sess-1")
                        .put("process_id", "proc-1")
                        .put("started_epoch", 1234.25)
                        .put("command", "pytest -q")
                        .put("status", "running")
                        .put("uptime_seconds", 14),
                    JSONObject()
                        .put("session_id", "sess-1")
                        .put("process_id", "proc-2")
                        .put("started_epoch", 1235.5)
                        .put("command", "npm run build")
                        .put("status", "running")
                        .put("uptime_seconds", 30),
                )
            val client =
                SubagentControlClient { profile, method, params ->
                    assertEquals("coder", profile)
                    recorded.add(method to JSONObject(params.toString()))
                    when (method) {
                        "subagent.list" -> {
                            assertEquals("coder", params.getString("profile"))
                            assertEquals("sess-1", params.getString("session_id"))
                            activeChild("sub-9")
                        }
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

            val reviewed = ctrl.refreshChildren().single()
            val tail = ctrl.refreshTail(reviewed)
            assertNotNull(tail)
            assertEquals("running unit checks...", reviewed.tail?.text)

            reviewed.draft = "  优先修复单测  "
            val steer = ctrl.steer(reviewed, reviewed.draft)
            assertEquals("", reviewed.draft)
            assertEquals(SubagentSteerStatus.QUEUED, steer?.status)
            assertEquals(SubagentSteerStatus.QUEUED.label, reviewed.feedback)
            assertFalse(reviewed.busy)

            val interrupt = ctrl.interrupt(reviewed)
            assertEquals(true, interrupt?.found)
            assertEquals("已请求中断子代理", reviewed.feedback)
            assertFalse(reviewed.busy)

            val initialProcs = ctrl.refreshProcesses()
            assertEquals(listOf("proc-1", "proc-2"), initialProcs.map { it.processId })

            val killOutcome = ctrl.killProcess(initialProcs.first())
            assertEquals(ProcessKillStatus.KILLED, killOutcome?.status)
            assertEquals(listOf("proc-2"), ctrl.processes.map { it.processId })
            assertEquals(ProcessKillStatus.KILLED.label, ctrl.processFeedback)
            assertFalse(ctrl.processBusy)

            val stopOutcome = ctrl.stopAllProcesses(ctrl.processes.toList())
            assertEquals(1, stopOutcome?.killed)
            assertTrue(ctrl.processes.isEmpty())
            assertEquals("已停止 1 个后台进程", ctrl.processFeedback)
            assertFalse(ctrl.processBusy)

            val methods = recorded.map { it.first }
            assertEquals(
                listOf(
                    "subagent.list",
                    "subagent.list",
                    "subagent.tail",
                    "subagent.list",
                    "subagent.steer",
                    "subagent.list",
                    "subagent.interrupt",
                    "process.list",
                    "process.list",
                    "process.kill",
                    "process.list",
                    "process.list",
                    "process.kill",
                    "process.list",
                ),
                methods,
            )
            // Strict read-only teammate wait invariant: zero bot_relay.* write RPCs ever issued.
            assertTrue(methods.none { it.startsWith("bot_relay.") || it.contains("cancel") })
            val steerParams = recorded.single { it.first == "subagent.steer" }.second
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
                    if (method == "subagent.list") return@SubagentControlClient activeChild("sub-1")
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

            val reviewed = ctrl.refreshChildren().single()
            reviewed.draft = "hi"
            assertNull(ctrl.steer(reviewed, "hi"))
            assertEquals("hi", reviewed.draft)
            assertEquals("当前服务器暂不支持引导运行中的子代理", reviewed.feedback)
            assertFalse(reviewed.busy)

            assertNull(ctrl.interrupt(reviewed))
            assertEquals("当前服务器暂不支持中断子代理", reviewed.feedback)
            assertFalse(reviewed.busy)
        }

    @Test
    fun controllerDiscardsStaleResponsesWhenSessionScopeChangesMidFlight() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val stillCurrent = AtomicBoolean(true)
            val client =
                SubagentControlClient { _, method, params ->
                    if (method == "subagent.list") return@SubagentControlClient activeChild("sub-stale")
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

            val reviewed = ctrl.refreshChildren().single()
            reviewed.draft = "continue"
            val steerJob = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { ctrl.steer(reviewed, "continue") }
            val listJob = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { ctrl.refreshProcesses() }
            assertTrue(reviewed.busy)
            assertTrue(ctrl.processesLoading)

            // User switches session before RPC completes.
            stillCurrent.set(false)
            gate.complete(Unit)

            assertNull(steerJob.await())
            assertEquals("continue", reviewed.draft)
            assertTrue(listJob.await().isEmpty())
            assertNull(reviewed.feedback)
            assertFalse(reviewed.busy)
            assertTrue(ctrl.processes.isEmpty())
            assertFalse(ctrl.processesLoading)
        }
}
