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
                        SubagentRosterItem("sub-1", "s1", "审查安全边界", "running", model = "claude-sonnet-4-6", elapsedMs = 4_000L, ownerProfile = "coder"),
                    ),
                processes =
                    listOf(
                        BackgroundProcessEntry(sessionId = "s1", processId = "p-1", command = "gradle test", status = "running", uptimeSeconds = 12, ownerProfile = "coder"),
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
        assertEquals("ap-expired", snapshot.items.last().source.requestId)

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
    fun gatewayLoaderCollectsSlicesAndDropsStaleAuthGeneration() = runTest {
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
    fun unmappedSubagentsAndProcessesFailClosedAndTimestampsNormalizeSecMsAndIso() = runTest {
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
                        BackgroundProcessEntry(sessionId = "sess-1", processId = "p-mapped", command = "pytest", status = "running", ownerProfile = "coder"),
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
}
