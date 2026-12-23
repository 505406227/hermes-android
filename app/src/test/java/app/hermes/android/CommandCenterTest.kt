package app.hermes.android

import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class CommandCenterTest {
    @Test
    fun crossServerAggregationRespectsPermissionsDeduplicationExpirationAndOrdering() {
        val now = 1_700_000_100_000L
        val localSlice =
            CommandCenterServerSlice(
                serverId = "local",
                serverLabel = "本机",
                allowedProfiles = setOf("default", "coder"),
                runs =
                    listOf(
                        CommandCenterRunInput(
                            runId = "r1",
                            profile = "coder",
                            sessionId = "s1",
                            sessionTitle = "Refactor Auth",
                            stage = CommandCenterStage.TOOL_CALLING,
                            title = "运行单元测试",
                            progressFraction = 0.6f,
                            subagentCount = 2,
                            activeSubagentCount = 1,
                            backgroundProcessCount = 1,
                            artifactCount = 1,
                            updatedAtEpochMs = now - 5_000L,
                        ),
                        // Unauthorized profile MUST be filtered out!
                        CommandCenterRunInput(
                            runId = "r-revoked",
                            profile = "revoked-bot",
                            sessionId = "s-revoked",
                            stage = CommandCenterStage.THINKING,
                            title = "不应可见",
                            updatedAtEpochMs = now,
                        ),
                        CommandCenterRunInput(
                            runId = "r-failed",
                            profile = "default",
                            sessionId = "s2",
                            stage = CommandCenterStage.FAILED,
                            title = "构建失败",
                            detail = "timeout",
                            updatedAtEpochMs = now - 20_000L,
                        ),
                    ),
                approvals =
                    listOf(
                        // Duplicate approval with richer/newer detail -> deduped to 1
                        CommandCenterApprovalInput(
                            requestId = "ap-1",
                            profile = "coder",
                            sessionId = "s1",
                            summary = "执行 git push",
                            createdAtEpochMs = now - 3_000L,
                            expiresAtEpochMs = now + 60_000L,
                        ),
                        CommandCenterApprovalInput(
                            requestId = "ap-1",
                            profile = "coder",
                            sessionId = "s1",
                            summary = "执行 git push origin main",
                            detail = "extra detail",
                            createdAtEpochMs = now - 1_000L,
                            expiresAtEpochMs = now + 60_000L,
                        ),
                        // Expired approval -> not counted in pendingApprovals & cannot approve
                        CommandCenterApprovalInput(
                            requestId = "ap-expired",
                            profile = "default",
                            sessionId = "s2",
                            summary = "已过期审批",
                            createdAtEpochMs = now - 500_000L,
                            expiresAtEpochMs = now - 1_000L,
                        ),
                    ),
                clarifications =
                    listOf(
                        CommandCenterClarifyInput(
                            requestId = "cl-1",
                            profile = "default",
                            sessionId = "s3",
                            question = "选择目标分支？",
                            pendingQuestionCount = 2,
                            createdAtEpochMs = now - 2_000L,
                            expiresAtEpochMs = now + 120_000L,
                        ),
                    ),
                subagents =
                    listOf(
                        SubagentRosterItem(
                            "sub-1",
                            "s1",
                            "审查安全边界",
                            "running",
                            model = "claude-sonnet-4-6",
                            elapsedMs = 4_000L,
                            ownerProfile = "coder",
                        ),
                    ),
                processes =
                    listOf(
                        BackgroundProcessEntry(
                            sessionId = "s1",
                            processId = "p-1",
                            command = "gradle test",
                            status = "running",
                            uptimeSeconds = 12,
                            ownerProfile = "coder",
                        ),
                    ),
            )

        val remoteSlice =
            CommandCenterServerSlice(
                serverId = "remote-1",
                serverLabel = "工作站",
                allowedProfiles = setOf("ops"),
                scheduledResults =
                    listOf(
                        RoutinesInboxItem(
                            sessionId = "cron-done",
                            profile = "ops",
                            jobId = "j1",
                            jobName = "每日巡检",
                            deliveredAtEpochSec = (now - 10_000L) / 1000L,
                            preview = "一切正常",
                            unread = true,
                            running = false,
                        ),
                        RoutinesInboxItem(
                            sessionId = "cron-running",
                            profile = "ops",
                            jobId = "j2",
                            jobName = "增量同步",
                            deliveredAtEpochSec = (now - 1_000L) / 1000L,
                            preview = "执行中",
                            unread = false,
                            running = true,
                        ),
                    ),
                deliveryErrors =
                    listOf(
                        CommandCenterDeliveryErrorInput(
                            deliveryId = "del-1",
                            profile = "ops",
                            sessionId = "cron-done",
                            channelLabel = "Telegram",
                            errorSummary = "Bot token revoked",
                            occurredAtEpochMs = now - 4_000L,
                        ),
                    ),
                serverError = "部分同步延迟",
            )

        val snapshot = CommandCenterAggregator.aggregate(listOf(localSlice, remoteSlice), nowEpochMs = now)

        // Revoked bot completely absent
        assertTrue(snapshot.items.none { it.source.profile == "revoked-bot" })
        // Deduplication kept the newer/richer ap-1
        val ap1 = snapshot.items.single { it.source.requestId == "ap-1" }
        assertEquals("执行 git push origin main", ap1.title)
        assertTrue(ap1.canApproveOrRespond)

        // Expired approval marked expired and disabled
        val apExpired = snapshot.items.single { it.source.requestId == "ap-expired" }
        assertTrue(apExpired.expired)
        assertFalse(apExpired.canApproveOrRespond)

        // Running scheduled job forbids continuation; completed allows continuation
        val cronRunning = snapshot.items.single { it.source.sessionId == "cron-running" }
        assertFalse(cronRunning.canContinue)
        val cronDone = snapshot.items.single { it.category == CommandCenterCategory.SCHEDULED_RESULT && it.source.sessionId == "cron-done" }
        assertTrue(cronDone.canContinue)

        // Exact counts
        assertEquals(2, snapshot.counts.activeRuns) // r1 + cron-running
        assertEquals(1, snapshot.counts.activeSubagents)
        assertEquals(1, snapshot.counts.backgroundProcesses)
        assertEquals(4, snapshot.counts.totalActive)
        assertEquals(1, snapshot.counts.pendingApprovals) // expired excluded
        assertEquals(1, snapshot.counts.pendingClarifications)
        assertEquals(1, snapshot.counts.deliveryErrors)
        assertEquals(3, snapshot.counts.totalAttention)
        assertEquals(1, snapshot.counts.unreadScheduled)
        assertEquals(1, snapshot.counts.failedRuns)
        assertEquals("部分同步延迟", snapshot.errorsByServer["remote-1"])

        // Priority order: attention items come before active items, expired comes last
        assertTrue(snapshot.items.first().needsAttention)
        assertEquals(
            "ap-expired",
            snapshot.items
                .last()
                .source.requestId,
        )

        // Filters & grouping
        assertEquals(3, CommandCenterAggregator.filterItems(snapshot, filter = CommandCenterFilter.ATTENTION).size)
        assertEquals(4, CommandCenterAggregator.filterItems(snapshot, filter = CommandCenterFilter.ACTIVE).size)
        assertEquals(
            3,
            CommandCenterAggregator.filterItems(snapshot, serverId = "remote-1").size,
        )
        assertTrue(
            CommandCenterAggregator.filterItems(snapshot, query = "Telegram").single().category == CommandCenterCategory.DELIVERY_ERROR,
        )
        val byServer = CommandCenterAggregator.groupItems(snapshot.items, CommandCenterGroupBy.SERVER)
        assertEquals(2, byServer.size)
    }

    @Test
    fun globalRunCapsuleAndNotificationSummaryReflectActiveAndAttentionCounts() {
        val emptySnapshot = CommandCenterAggregator.aggregate(emptyList())
        val idleCapsule = deriveGlobalRunCapsuleState(emptySnapshot, alwaysShowWhenIdle = false)
        assertFalse(idleCapsule.visible)
        assertNull(buildOngoingRunNotificationSummary(emptySnapshot))

        val now = 1_700_000_000_000L
        val activeSnapshot =
            CommandCenterAggregator.aggregate(
                listOf(
                    CommandCenterServerSlice(
                        serverId = "local",
                        serverLabel = "本机",
                        allowedProfiles = setOf("default"),
                        runs =
                            listOf(
                                CommandCenterRunInput(
                                    runId = "r1",
                                    profile = "default",
                                    sessionId = "s1",
                                    stage = CommandCenterStage.STREAMING,
                                    title = "生成代码审查报告",
                                    progressFraction = 0.5f,
                                    updatedAtEpochMs = now,
                                ),
                            ),
                        approvals =
                            listOf(
                                CommandCenterApprovalInput(
                                    requestId = "a1",
                                    profile = "default",
                                    sessionId = "s1",
                                    summary = "确认部署",
                                    createdAtEpochMs = now,
                                ),
                            ),
                    ),
                ),
                nowEpochMs = now,
            )

        val capsule = deriveGlobalRunCapsuleState(activeSnapshot)
        assertTrue(capsule.visible)
        assertTrue(capsule.urgent)
        assertEquals(1, capsule.activeCount)
        assertEquals(1, capsule.attentionCount)
        assertEquals("1 待确认 · 1 运行中", capsule.primaryLabel)
        assertEquals(2, capsule.quickItems.size)

        val notif = buildOngoingRunNotificationSummary(activeSnapshot)
        assertNotNull(notif)
        assertEquals(50, notif?.progressPercent)
        assertTrue(notif!!.title.contains("1 待确认 · 1 运行中"))
    }

    @Test
    fun gatewayLoaderCollectsSlicesAndDropsStaleAuthGeneration() =
        runTest {
            var generation = 1L
            val loader =
                CommandCenterGatewayLoader(
                    rpc = { _, profile, method, _ ->
                        when (method) {
                            "inbox.list" ->
                                JSONObject().put(
                                    "items",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("session_id", "cron-1")
                                            .put("job_id", "j1")
                                            .put("job_name", "晨报")
                                            .put("delivered_at", 1_700_000_000L)
                                            .put("preview", "已完成")
                                            .put("unread", true)
                                            .put("running", false),
                                    ),
                                )
                            "subagent.roster" ->
                                JSONObject().put(
                                    "subagents",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("subagent_id", "sub-9")
                                            .put("session_id", "s1")
                                            .put("goal", "验证接口")
                                            .put("status", "running"),
                                    ),
                                )
                            "session.active_list" -> JSONObject().put("sessions", JSONArray())
                            "approval.pending" -> throw NativeGatewayRpcException(-32601, "unknown_method")
                            "process.list" ->
                                JSONObject().put(
                                    "processes",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("session_id", "s1")
                                            .put("process_id", "p-7")
                                            .put("command", "npm run build")
                                            .put("status", "running"),
                                    ),
                                )
                            else -> error("unexpected $profile $method")
                        }
                    },
                    authGeneration = { generation },
                )

            val slice =
                loader.loadServerSlice(
                    serverId = "s-main",
                    serverLabel = "主服务器",
                    allowedProfiles = setOf("default"),
                    activeSessionIdsByProfile = mapOf("default" to listOf("s1")),
                )
            assertTrue(slice.serverError.orEmpty().contains("待审批 · 服务器不支持")) // show partial results explicitly
            assertEquals(1, slice.scheduledResults.size)
            assertEquals(1, slice.subagents.size)
            assertEquals(1, slice.processes.size)

            // Simulate auth generation changing mid-flight: must drop stale results.
            val staleLoader =
                CommandCenterGatewayLoader(
                    rpc = { _, _, method, _ ->
                        if (method == "inbox.list") generation = 2L
                        JSONObject().put("items", JSONArray())
                    },
                    authGeneration = { generation },
                )
            val staleSlice = staleLoader.loadServerSlice("s-main", "主服务器", setOf("default"))
            assertTrue(staleSlice.allowedProfiles.isEmpty())
            assertEquals("登录状态已变化", staleSlice.serverError)
        }

    @Test
    fun unmappedSubagentsAndProcessesFailClosedAndTimestampsNormalizeSecMsAndIso() =
        runTest {
            val now = 1_700_000_100_000L
            val slice =
                CommandCenterServerSlice(
                    serverId = "s1",
                    serverLabel = "主服",
                    allowedProfiles = setOf("default", "coder"),
                    subagents =
                        listOf(
                            SubagentRosterItem("sub-mapped", "sess-1", "合法子代理", "running", ownerProfile = "coder"),
                            SubagentRosterItem("sub-orphan", "sess-2", "未归属子代理", "running"),
                        ),
                    processes =
                        listOf(
                            BackgroundProcessEntry(
                                sessionId = "sess-1",
                                processId = "p-mapped",
                                command = "pytest",
                                status = "running",
                                ownerProfile = "coder",
                            ),
                            BackgroundProcessEntry(sessionId = "sess-2", processId = "p-orphan", command = "sleep 99", status = "running"),
                        ),
                )
            val snap = CommandCenterAggregator.aggregate(listOf(slice), nowEpochMs = now)
            assertTrue(snap.items.any { it.source.subagentId == "sub-mapped" && it.source.profile == "coder" })
            assertTrue(snap.items.none { it.source.subagentId == "sub-orphan" })
            assertTrue(snap.items.any { it.source.processId == "p-mapped" && it.source.profile == "coder" })
            assertTrue(snap.items.none { it.source.processId == "p-orphan" })

            // Timestamp unit normalization: seconds, milliseconds, numeric string, ISO-8601
            assertEquals(1_700_000_000_000L, normalizeEpochMillis(1_700_000_000L))
            assertEquals(1_700_000_000_123L, normalizeEpochMillis(1_700_000_000_123L))
            assertEquals(1_700_000_000_000L, normalizeEpochMillis("1700000000"))
            assertEquals(1_766_404_800_000L, normalizeEpochMillis("2025-12-22T12:00:00Z"))
            assertNull(normalizeEpochMillis(null))
            assertNull(normalizeEpochMillis("not-a-date"))

            val loader =
                CommandCenterGatewayLoader(
                    rpc = { _, _, method, _ ->
                        when (method) {
                            "approval.pending" ->
                                JSONObject().put(
                                    "approvals",
                                    JSONArray()
                                        .put(
                                            JSONObject()
                                                .put("request_id", "ap-ms")
                                                .put("summary", "ms ts")
                                                .put("created_at", 1_700_000_000_500L)
                                                .put("expires_at", "2025-12-22T12:00:00Z"),
                                        ),
                                )
                            else -> JSONObject().put("items", JSONArray()).put("subagents", JSONArray())
                        }
                    },
                )
            val loaded = loader.loadServerSlice("s1", "主服", setOf("default"), mapOf("default" to listOf("sid")))
            assertEquals("sid", loaded.approvals.single().sessionId)
            val approval = loaded.approvals.single()
            assertEquals(1_700_000_000_500L, approval.createdAtEpochMs)
            assertEquals(1_766_404_800_000L, approval.expiresAtEpochMs)
        }

    @Test
    fun missingRunningFailsClosedTrimMatchesAndRunningScheduleCannotBeMarkedRead() =
        runTest {
            val loader =
                CommandCenterGatewayLoader(
                    rpc = { _, _, method, _ ->
                        when (method) {
                            "session.active_list" -> JSONObject().put("sessions", JSONArray())
                            "inbox.list" ->
                                JSONObject().put(
                                    "items",
                                    JSONArray()
                                        .put(
                                            JSONObject()
                                                .put("session_id", "cron-missing")
                                                .put("job_id", " j1 ")
                                                .put("job_name", " 晨报 ")
                                                .put("delivered_at", 1_700_000_100L)
                                                .put("preview", "  仍在生成中 \n ")
                                                .put("unread", true),
                                        ).put(
                                            JSONObject()
                                                .put("session_id", "cron-done")
                                                .put("job_id", "j2")
                                                .put("job_name", "晚报")
                                                .put("delivered_at", 1_700_000_200L)
                                                .put("preview", "  已完成正文 \n")
                                                .put("unread", true)
                                                .put("running", false),
                                        ),
                                )
                            "subagent.roster" -> JSONObject().put("sessions", JSONArray())
                            "approval.pending" -> JSONObject().put("approvals", JSONArray())
                            "process.list" -> JSONObject().put("processes", JSONArray())
                            else -> error(method)
                        }
                    },
                )
            val slice = loader.loadServerSlice("s1", "主服", setOf("ops"))
            val missing = slice.scheduledResults.single { it.sessionId == "cron-missing" }
            assertTrue(missing.running)
            assertFalse(missing.unread)
            assertEquals("j1", missing.jobId)
            assertEquals("晨报", missing.jobName)
            assertEquals("仍在生成中", missing.preview)

            val done = slice.scheduledResults.single { it.sessionId == "cron-done" }
            assertFalse(done.running)
            assertTrue(done.unread)
            assertEquals("已完成正文", done.preview)

            val snapshot = CommandCenterAggregator.aggregate(listOf(slice), nowEpochMs = 1_700_000_300_000L)
            val runningItem = snapshot.items.single { it.source.sessionId == "cron-missing" }
            assertEquals(CommandCenterCategory.ACTIVE_RUN, runningItem.category)
            assertEquals(CommandCenterStage.RUNNING, runningItem.stage)
            assertFalse(runningItem.canContinue)
            assertFalse(runningItem.canMarkRead)
            assertFalse(runningItem.unread)

            val doneItem = snapshot.items.single { it.source.sessionId == "cron-done" }
            assertEquals(CommandCenterCategory.SCHEDULED_RESULT, doneItem.category)
            assertEquals(CommandCenterStage.COMPLETED, doneItem.stage)
            assertTrue(doneItem.canContinue)
            assertTrue(doneItem.canMarkRead)
            assertEquals(1, snapshot.counts.activeRuns)
            assertEquals(1, snapshot.counts.unreadScheduled)

            // Whitespace-only preview differences match, while real temporal/content/source changes reject.
            val padded = done.copy(preview = "  已完成正文 \n\t ")
            assertTrue(padded.matchesVerifiedSchedule(done, requireSameUnread = true))
            assertTrue(done.copy(unread = false).matchesVerifiedSchedule(done, requireSameUnread = false))
            assertFalse(done.copy(unread = false).matchesVerifiedSchedule(done, requireSameUnread = true))
            assertFalse(
                done.copy(deliveredAtEpochSec = done.deliveredAtEpochSec + 1L).matchesVerifiedSchedule(done, requireSameUnread = false),
            )
            assertFalse(done.copy(preview = "另一份正文").matchesVerifiedSchedule(done, requireSameUnread = false))
            assertFalse(done.copy(jobId = "j-other").matchesVerifiedSchedule(done, requireSameUnread = false))
            assertFalse(done.copy(running = true).matchesVerifiedSchedule(done, requireSameUnread = false))
            assertTrue(doneItem.matchesSelection(doneItem.copy(source = doneItem.source.copy(schedule = padded))))
            assertFalse(
                doneItem.matchesSelection(
                    doneItem.copy(source = doneItem.source.copy(schedule = done.copy(deliveredAtEpochSec = done.deliveredAtEpochSec + 5L))),
                ),
            )
        }

    @Test
    fun pausedWaitingTurnIsNotDoubleCountedAndRemoteClarificationWaitingStaysInAttention() =
        runTest {
            val now = 1_700_000_500_000L
            // 1. Local LiveTurn stage check: pending approval/clarify -> WAITING_INPUT
            val approvalTurn =
                LiveTurn().apply {
                    parts = listOf(Part.Approval("req-1", "terminal", "执行检查", listOf("once", "deny")))
                }
            assertEquals(CommandCenterStage.WAITING_INPUT, approvalTurn.taskStage())
            val clarifyTurn =
                LiveTurn().apply {
                    parts = listOf(Part.Clarify("cl-1", listOf(ClarifyQuestion("q1", "选环境", listOf("生产", "预发"), false)), batch = false))
                }
            assertEquals(CommandCenterStage.WAITING_INPUT, clarifyTurn.taskStage())

            // 2. Single waiting turn with approval + WAITING_INPUT run MUST NOT be double-counted.
            val localPaused =
                CommandCenterServerSlice(
                    serverId = "local",
                    serverLabel = "本机",
                    allowedProfiles = setOf("bot"),
                    runs =
                        listOf(
                            CommandCenterRunInput(
                                runId = "turn-1",
                                profile = "bot",
                                sessionId = "s-wait",
                                stage = CommandCenterStage.WAITING_INPUT,
                                title = "等待审批的对话",
                                updatedAtEpochMs = now,
                            ),
                        ),
                    approvals =
                        listOf(
                            CommandCenterApprovalInput(
                                requestId = "req-1",
                                profile = "bot",
                                sessionId = "s-wait",
                                summary = "确认执行脚本",
                                createdAtEpochMs = now,
                            ),
                        ),
                )
            val pausedSnap = CommandCenterAggregator.aggregate(listOf(localPaused), nowEpochMs = now)
            assertEquals(1, pausedSnap.counts.pendingApprovals)
            assertEquals(1, pausedSnap.counts.totalAttention)
            assertEquals(0, pausedSnap.counts.activeRuns)
            assertEquals(0, pausedSnap.counts.totalActive)
            val capsule = deriveGlobalRunCapsuleState(pausedSnap)
            assertTrue(capsule.visible)
            assertEquals(1, capsule.attentionCount)
            assertEquals(0, capsule.activeCount)
            assertEquals("1 项待确认", capsule.primaryLabel)

            // 3. Remote Waiting session with empty approval.pending (remote clarification) -> ATTENTION, not ACTIVE_RUN.
            val loader =
                CommandCenterGatewayLoader(
                    rpc = { _, _, method, params ->
                        when (method) {
                            "session.active_list" ->
                                JSONObject().put(
                                    "sessions",
                                    JSONArray()
                                        .put(JSONObject().put("id", "s-clarify").put("status", "waiting").put("title", "远程追问"))
                                        .put(JSONObject().put("id", "s-approve").put("status", "waiting").put("title", "远程审批")),
                                )
                            "inbox.list" -> JSONObject().put("items", JSONArray())
                            "subagent.roster" -> JSONObject().put("sessions", JSONArray())
                            "approval.pending" ->
                                if (params.getString("session_id") == "s-approve") {
                                    JSONObject().put(
                                        "approvals",
                                        JSONArray().put(JSONObject().put("request_id", "ap-remote").put("summary", "允许写入")),
                                    )
                                } else {
                                    JSONObject().put("approvals", JSONArray())
                                }
                            "process.list" -> JSONObject().put("processes", JSONArray())
                            else -> error(method)
                        }
                    },
                )
            val remoteSlice = loader.loadServerSlice("remote", "工作站", setOf("ops"))
            val remoteSnap = CommandCenterAggregator.aggregate(listOf(remoteSlice), nowEpochMs = now)
            assertEquals(0, remoteSnap.counts.activeRuns)
            assertEquals(0, remoteSnap.counts.totalActive)
            assertEquals(1, remoteSnap.counts.pendingApprovals)
            assertEquals(1, remoteSnap.counts.pendingClarifications)
            assertEquals(2, remoteSnap.counts.totalAttention)

            val clarifyItem = remoteSnap.items.single { it.source.sessionId == "s-clarify" }
            assertEquals(CommandCenterCategory.CLARIFICATION, clarifyItem.category)
            assertEquals(CommandCenterStage.WAITING_INPUT, clarifyItem.stage)
            assertTrue(clarifyItem.needsAttention)
            assertFalse(clarifyItem.isActive)
            assertFalse(clarifyItem.canApproveOrRespond)
            assertTrue(clarifyItem.canJumpToSource)
            assertEquals(0, CommandCenterAggregator.filterItems(remoteSnap, CommandCenterFilter.ACTIVE).size)
            assertEquals(2, CommandCenterAggregator.filterItems(remoteSnap, CommandCenterFilter.ATTENTION).size)
        }

    @Test
    fun continuedCronKeepsActiveVisibilityWhileRunningCronDeduplicatesAcrossActiveListAndInbox() =
        runTest {
            val loader =
                CommandCenterGatewayLoader(
                    rpc = { _, _, method, _ ->
                        when (method) {
                            "session.active_list" ->
                                JSONObject().put(
                                    "sessions",
                                    JSONArray()
                                        // Continued cron chat is now actively running an interactive turn:
                                        .put(JSONObject().put("id", "cron-continued").put("status", "working").put("title", "续聊分析"))
                                        // Still-running cron job appears in both active_list and inbox.list:
                                        .put(JSONObject().put("id", "cron-live").put("status", "working").put("title", "定时抓取")),
                                )
                            "inbox.list" ->
                                JSONObject().put(
                                    "items",
                                    JSONArray()
                                        // Upstream returns running=False once cron_inbox_continued is stamped.
                                        .put(
                                            JSONObject()
                                                .put("session_id", "cron-continued")
                                                .put("job_id", "j-cont")
                                                .put("job_name", "日报")
                                                .put("delivered_at", 1_700_000_100L)
                                                .put("preview", "已完成")
                                                .put("unread", false)
                                                .put("running", false),
                                        ).put(
                                            JSONObject()
                                                .put("session_id", "cron-live")
                                                .put("job_id", "j-live")
                                                .put("job_name", "定时抓取")
                                                .put("delivered_at", 1_700_000_200L)
                                                .put("preview", "采集中")
                                                .put("unread", true)
                                                .put("running", true),
                                        ),
                                )
                            "subagent.roster" -> JSONObject().put("sessions", JSONArray())
                            "approval.pending" -> JSONObject().put("approvals", JSONArray())
                            "process.list" -> JSONObject().put("processes", JSONArray())
                            else -> error(method)
                        }
                    },
                )
            val slice = loader.loadServerSlice("s1", "主服", setOf("ops"))
            val snapshot = CommandCenterAggregator.aggregate(listOf(slice), nowEpochMs = 1_700_000_300_000L)

            val activeItems = CommandCenterAggregator.filterItems(snapshot, CommandCenterFilter.ACTIVE)
            assertEquals(2, activeItems.size)
            assertEquals(setOf("cron-continued", "cron-live"), activeItems.map { it.source.sessionId }.toSet())
            val liveCron = activeItems.single { it.source.sessionId == "cron-live" }
            assertFalse(liveCron.canContinue)
            assertFalse(liveCron.canMarkRead)
            assertEquals("定时抓取", liveCron.title)

            val continuedActive = activeItems.single { it.source.sessionId == "cron-continued" }
            assertTrue(continuedActive.canJumpToSource)
            assertEquals(CommandCenterStage.RUNNING, continuedActive.stage)
        }

    @Test
    fun authoritativeActiveListClearsFinishedRunsWhileTimeoutAndTruncationPreserveTasks() =
        runTest {
            val owner = TaskOwner("https://srv.example", "acct", 1, 1L, "ops", 1L, 0L to 0L)
            val owners = mapOf("ops" to owner)
            val localDirectoryRun =
                CommandCenterRunInput(
                    runId = "dir-old",
                    profile = "ops",
                    sessionId = "s-finished",
                    stage = CommandCenterStage.RUNNING,
                    title = "即将完结的任务",
                    updatedAtEpochMs = 1_000L,
                )
            val oldScheduleBeyond200 =
                RoutinesInboxItem(
                    sessionId = "cron-205",
                    profile = "ops",
                    jobId = "j-old",
                    jobName = "更早的周报",
                    deliveredAtEpochSec = 1_699_000_000L,
                    preview = "旧摘要",
                    unread = true,
                    running = false,
                )
            val local =
                CommandCenterServerSlice(
                    serverId = owner.server,
                    serverLabel = "主服",
                    allowedProfiles = setOf("ops"),
                    runs = listOf(localDirectoryRun),
                    scheduledResults = listOf(oldScheduleBeyond200),
                    owners = owners,
                )

            // 1. Authoritative active_list without s-finished clears stale directory run; truncated inbox (>=200) keeps older item.
            val truncatedInboxLoader =
                CommandCenterGatewayLoader(
                    rpc = { _, _, method, _ ->
                        when (method) {
                            "session.active_list" -> JSONObject().put("sessions", JSONArray())
                            "inbox.list" ->
                                JSONObject().put(
                                    "items",
                                    JSONArray().apply {
                                        repeat(200) { idx ->
                                            put(
                                                JSONObject()
                                                    .put("session_id", "cron-$idx")
                                                    .put("job_id", "j-$idx")
                                                    .put("job_name", "任务 $idx")
                                                    .put("delivered_at", 1_700_000_000L + idx)
                                                    .put("preview", "结果 $idx")
                                                    .put("unread", false)
                                                    .put("running", false),
                                            )
                                        }
                                    },
                                )
                            "subagent.roster" -> JSONObject().put("sessions", JSONArray())
                            else -> error(method)
                        }
                    },
                )
            val observedTruncated = truncatedInboxLoader.loadServerSlice(owner.server, "主服", setOf("ops")).copy(owners = owners)
            assertTrue("ops" in observedTruncated.authoritativeActiveProfiles)
            assertTrue("ops" in observedTruncated.truncatedScheduledProfiles)
            assertFalse("ops" in observedTruncated.authoritativeScheduledProfiles)
            val mergedAfterFinishAndTruncation = local.withObservations(observedTruncated) { _, _ -> true }
            assertTrue("Finished run removed once active_list is authoritative", mergedAfterFinishAndTruncation.runs.isEmpty())
            assertTrue(
                "Truncated 200-cap inbox must not clear older item",
                mergedAfterFinishAndTruncation.scheduledResults.any { it.sessionId == "cron-205" },
            )

            // 2. Network timeout / offline failure must NOT clear previously observed or local active/scheduled/subagent tasks.
            val timeoutLoader =
                CommandCenterGatewayLoader(
                    rpc = { _, _, method, _ ->
                        when (method) {
                            "session.active_list" -> throw SocketTimeoutException("read timed out")
                            "inbox.list" -> throw UnknownHostException("offline")
                            "subagent.roster" -> throw SocketTimeoutException("read timed out")
                            else -> error(method)
                        }
                    },
                )
            val failedSlice = timeoutLoader.loadServerSlice(owner.server, "主服", setOf("ops")).copy(owners = owners)
            assertTrue(failedSlice.authoritativeActiveProfiles.isEmpty())
            assertTrue(failedSlice.authoritativeScheduledProfiles.isEmpty())
            assertTrue(failedSlice.deniedProfiles.isEmpty())
            assertTrue(failedSlice.serverError.orEmpty().contains("连接超时"))

            val mergedOnFailure = local.withObservations(failedSlice) { _, _ -> true }
            assertEquals(listOf("s-finished"), mergedOnFailure.runs.map { it.sessionId })
            assertEquals(listOf("cron-205"), mergedOnFailure.scheduledResults.map { it.sessionId })

            val priorObserved =
                CommandCenterServerSlice(
                    serverId = owner.server,
                    serverLabel = "主服",
                    allowedProfiles = setOf("ops"),
                    runs = listOf(localDirectoryRun.copy(runId = "live:s-active", sessionId = "s-active")),
                    subagents = listOf(SubagentRosterItem("sub-1", "s-active", "子任务", "running", ownerProfile = "ops")),
                    processes = listOf(BackgroundProcessEntry("s-active", "proc-1", "pytest", "running", ownerProfile = "ops")),
                    scheduledResults = listOf(oldScheduleBeyond200),
                    owners = owners,
                )
            val retainedAcrossTimeout = mergeObservedSlices(priorObserved, failedSlice, owners) { _, _ -> true }
            assertEquals(listOf("s-active"), retainedAcrossTimeout.runs.map { it.sessionId })
            assertEquals(listOf("sub-1"), retainedAcrossTimeout.subagents.map { it.subagentId })
            assertEquals(listOf("proc-1"), retainedAcrossTimeout.processes.map { it.processId })
            assertEquals(listOf("cron-205"), retainedAcrossTimeout.scheduledResults.map { it.sessionId })

            // 3. Permission denial (4003 / permission_denied) MUST fail closed and purge revoked profile data.
            val deniedLoader =
                CommandCenterGatewayLoader(
                    rpc = { _, _, _, _ -> throw NativeGatewayRpcException(4003, "permission_denied") },
                )
            val deniedSlice = deniedLoader.loadServerSlice(owner.server, "主服", setOf("ops")).copy(owners = owners)
            assertTrue("ops" in deniedSlice.deniedProfiles)
            val purgedAfterDeny = mergeObservedSlices(priorObserved, deniedSlice, owners) { _, _ -> true }
            assertTrue(purgedAfterDeny.runs.isEmpty())
            assertTrue(purgedAfterDeny.subagents.isEmpty())
            assertTrue(purgedAfterDeny.processes.isEmpty())
            assertTrue(purgedAfterDeny.scheduledResults.isEmpty())
        }
}
