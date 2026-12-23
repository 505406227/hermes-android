package app.hermes.android

import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskLocationTest {
    private val first = TaskOwner("https://one.example", "account-one", 4, 2, "bot", 5, 0L to 1L)

    private fun session(key: String): SessionState =
        SessionState(key).apply {
            botProfile = "bot"
            sessionId = "same"
            lastCreateKey = "submitted"
            live =
                LiveTurn().apply {
                    native =
                        NativeTurnStream(NativeCheckpoint("owner", 0, "admitted", maybeAccepted = true)).apply {
                            bind("admitted", 5)
                        }
                }
        }

    @Test fun reviewingAResultRejectsReplacementTextAndDifferentGroupEvidence() {
        val source = ResultSource(ResultKind.Native, "bot", "session", "id", "回复")
        val original = TaskResult(source, 10L, "结果", "完成", rowId = 9L)
        val target = ResultReadingTarget(original, 4L)
        assertEquals(original, target.display(original))
        assertEquals(original.copy(unread = false), target.display(original.copy(unread = false)))
        assertEquals(null, target.display(original.copy(body = "另一项")))
        assertEquals(null, target.display(original.copy(rowId = 10L)))
        assertEquals(null, target.display(original.copy(source = source.copy(started = 100L))))
        val stored = original.copy(source = source.copy(kind = ResultKind.Group), eventId = "id", body = "", groupSequence = 33L)
        val verified = stored.copy(source = stored.source.copy(title = "讨论 · 作者"), body = "实际结果")
        assertEquals(verified, ResultReadingTarget(stored, 4L, verified).display(stored))
        assertEquals(null, ResultReadingTarget(stored, 4L, verified.copy(eventId = "other")).display(stored))
        assertEquals(null, ResultReadingTarget(stored, 4L, verified.copy(groupSequence = 34L)).display(stored))
        assertEquals(null, ResultReadingTarget(stored, 4L, verified).display(stored.copy(body = "已变化")))
    }

    @Test fun exactSessionAndTurnRejectReplacementRestoreAndAccessChanges() {
        val original = session("a")
        val other = session("b")
        val target = TaskLocation.capture(first, original, 4)
        assertTrue(target.sameTurn(original))
        assertFalse(target.sameTurn(other))
        assertFalse(target.sameTurn(session("a")))
        val live = original.live
        original.live = other.live
        assertFalse(target.sameTurn(original))
        original.live = live
        original.storedSessionId = "new-physical-id"
        assertFalse(target.sameTurn(original))
        original.storedSessionId = null
        original.lastCreateKey = "different-admission"
        assertFalse(target.sameTurn(original))
        original.lastCreateKey = "submitted"
        original.holdForAccessLoss()
        original.live = live
        assertFalse(target.sameTurn(original))
    }

    @Test fun sameIdsAcrossParentsBotsServersAndAccountsRemainDistinct() {
        fun slice(owner: TaskOwner): CommandCenterServerSlice =
            CommandCenterServerSlice(
                owner.server,
                "同名站点",
                setOf(owner.profile),
                runs =
                    listOf("parent", "second").map { sid ->
                        CommandCenterRunInput("same", owner.profile, "同名", sid, stage = CommandCenterStage.RUNNING, title = sid)
                    },
                approvals =
                    listOf("parent", "second").map { sid ->
                        CommandCenterApprovalInput("same", owner.profile, "同名", sid, summary = sid)
                    },
                owners = mapOf(owner.profile to owner),
            )
        val a = slice(first)
        val b = slice(first.copy(server = "https://two.example"))
        val c = slice(first.copy(profile = "other"))
        val snapshot = CommandCenterAggregator.aggregate(listOf(a, b, c))
        assertEquals(
            12,
            snapshot.items
                .map { it.id }
                .toSet()
                .size,
        )
        assertEquals(2, CommandCenterAggregator.groupItems(snapshot.items, CommandCenterGroupBy.SERVER).size)
        assertEquals(3, CommandCenterAggregator.groupItems(snapshot.items, CommandCenterGroupBy.AGENT).size)
        val profile = taskProfileKey(first.server, first.profile)
        assertEquals(4, CommandCenterAggregator.filterItems(snapshot, profile = profile).size)
        val next = CommandCenterAggregator.aggregate(listOf(slice(first.copy(account = "new"))))
        assertTrue(next.items.none { item -> snapshot.items.any { it.id == item.id } })
    }

    @Test fun missingOrAmbiguousTargetNeverStopsTheForegroundTurn() {
        val source = CommandCenterSource(first.server, "同名", first.profile, "同名", "B")
        val item = CommandCenterItem("id", "key", source, CommandCenterCategory.ACTIVE_RUN, CommandCenterStage.RUNNING, "B")

        fun stop(target: CommandCenterItem) =
            resolveCommandCenterActionTarget(
                CommandCenterAction.StopTask(target),
                first.server,
                "foreground",
            )
        assertEquals(CommandCenterActionRoute.StopPrimaryTurn(item), stop(item))
        val invalid =
            listOf(
                item.copy(category = CommandCenterCategory.SUBAGENT),
                item.copy(category = CommandCenterCategory.BACKGROUND_PROCESS),
                item.copy(source = source.copy(serverId = "")),
                item.copy(source = source.copy(sessionId = null)),
                item.copy(source = source.copy(profile = "")),
                item.copy(source = source.copy(jobId = "cron")),
                item.copy(source = source.copy(subagentId = "child", processId = "proc")),
                item.copy(expired = true),
                item.copy(stage = CommandCenterStage.COMPLETED),
            )
        invalid.forEach { assertEquals(CommandCenterActionRoute.NoOp, stop(it)) }
    }

    @Test fun realRosterShapeAndProcessIdentifiersKeepTheirParentAndProfile() =
        runTest {
            val reads = mutableListOf<Pair<String, String>>()
            val loader =
                CommandCenterGatewayLoader(
                    rpc = { _, profile, method, params ->
                        when (method) {
                            "session.active_list" ->
                                JSONObject().put(
                                    "sessions",
                                    JSONArray().put(JSONObject().put("id", "parent").put("status", "waiting")),
                                )
                            "inbox.list" -> JSONObject().put("items", JSONArray())
                            "subagent.roster" ->
                                JSONObject().put(
                                    "sessions",
                                    JSONArray().put(
                                        JSONObject().put("session_id", "parent").put(
                                            "tasks",
                                            JSONArray().put(
                                                JSONObject().put("subagent_id", "child").put("status", "running").put("started_at", 42),
                                            ),
                                        ),
                                    ),
                                )
                            "approval.pending" -> {
                                reads += profile to params.getString("session_id")
                                JSONObject().put("approvals", JSONArray().put(JSONObject().put("request_id", "req")))
                            }
                            "process.list" -> {
                                reads += profile to params.getString("session_id")
                                JSONObject().put("processes", JSONArray().put(JSONObject().put("session_id", "proc")))
                            }
                            else -> error(method)
                        }
                    },
                )
            val slice = loader.loadServerSlice(first.server, "站点", linkedSetOf("one", "two"))
            val items = CommandCenterAggregator.aggregate(listOf(slice)).items
            assertEquals(4, reads.size)
            assertTrue(reads.all { it.second == "parent" })
            for (profile in listOf("one", "two")) {
                val rows = items.filter { it.source.profile == profile }
                assertTrue(rows.all { it.source.sessionId == "parent" })
                assertEquals(1, rows.count { it.source.subagentId == "child" && it.source.child?.startedAtEpochMs == 42_000L })
                assertEquals(1, rows.count { it.source.processId == "proc" })
                assertEquals(1, rows.count { it.source.requestId == "req" })
            }
        }

    @Test fun reviewedBatchDoesNotStopNewProcessesDelegationsOrOtherSessions() =
        runTest {
            var retained = true
            val killed = mutableListOf<String>()
            val client =
                SubagentControlClient { _, method, params ->
                    assertEquals("parent", params.getString("session_id"))
                    when (method) {
                        "process.list" ->
                            JSONObject().put(
                                "processes",
                                JSONArray(
                                    listOf("one", "two", "new").map {
                                        JSONObject()
                                            .put("session_id", it)
                                            .put("command", "test")
                                            .put("status", "running")
                                            .put("started_epoch", 42.3)
                                    },
                                ),
                            )
                        "process.kill" -> {
                            val id = params.getString("process_id")
                            killed += id
                            retained = false
                            JSONObject().put("status", "killed").put("session_id", id)
                        }
                        else -> error(method)
                    }
                }
            val rows = client.listProcesses("bot", "parent")
            val outcome = client.killSelectedProcesses("bot", "parent", rows.take(2)) { retained }
            assertEquals(listOf("one"), killed)
            assertEquals(1, outcome.unconfirmed)
            assertTrue(runCatching { client.killSelectedProcesses("bot", "wrong", rows) { true } }.isFailure)
            assertEquals(listOf("one"), killed)
        }

    @Test fun steeringRequiresTheExactSubmittedTextInTheChildReceipt() =
        runTest {
            val answer = JSONObject().put("status", "queued").put("subagent_id", "child")
            val client = SubagentControlClient { _, _, _ -> answer }

            suspend fun send() = client.steerSubagent("bot", "A", "child", " 检查 ")
            assertTrue(runCatching { send() }.isFailure)
            answer.put("text", "另一项指令")
            assertTrue(runCatching { send() }.isFailure)
            answer.put("text", "检查")
            assertEquals(SubagentSteerStatus.QUEUED, send().status)
        }

    @Test fun foreignOrContradictoryReceiptsAreNeverSuccess() =
        runTest {
            val client =
                SubagentControlClient { _, method, _ ->
                    when (method) {
                        "subagent.interrupt" -> JSONObject().put("found", true).put("subagent_id", "someone-else")
                        "subagent.steer" -> JSONObject().put("status", "queued").put("subagent_id", "child").put("session_id", "B")
                        "process.list" ->
                            JSONObject().put(
                                "processes",
                                JSONArray().put(
                                    JSONObject()
                                        .put("session_id", "proc")
                                        .put("command", "test")
                                        .put("status", "running")
                                        .put("started_epoch", 42.3),
                                ),
                            )
                        "process.kill" -> JSONObject().put("status", "killed").put("session_id", "another-process")
                        else -> error(method)
                    }
                }
            assertTrue(runCatching { client.interruptSubagent("bot", "A", "child") }.isFailure)
            assertTrue(runCatching { client.steerSubagent("bot", "A", "child", "继续") }.isFailure)
            val selected = client.listProcesses("bot", "A").single()
            assertEquals(ProcessKillStatus.ERROR, client.killProcess("bot", "A", selected, { true })?.status)
        }

    @Test fun activityFeedDeduplicatesWaitingAndRunningItemsAndSeparatesIssuesFromRecentCompleted() {
        val waitingSession = SessionState("s-wait").apply { botProfile = "rose" }
        val activeSession = SessionState("s-run").apply { botProfile = "rose" }

        fun feedRow(
            key: String,
            title: String,
            local: SessionState? = null,
            room: HostedGroupRoom? = null,
        ) = MessageFeedRow(
            item = SessionSidebarItem(key, title, "运行中", false, 0L, {}, profileName = "rose"),
            summary = MessageSummary("进行中", 0L, 0, MessageStatus.Idle),
            shelf = null,
            local = local,
            room = room,
        )

        val waitingRow = feedRow("s-wait", "待审批任务", local = waitingSession)
        val runningRow = feedRow("s-run", "持续分析", local = activeSession)
        val duplicateRunning = feedRow("s-run", "持续分析重复", local = activeSession)
        val room = HostedGroupRoom("rose", "room-1", "发布讨论", emptyList(), true, 0L)
        val roomRow = feedRow("room-1", "发布讨论", room = room)
        val duplicateRoom = feedRow("room-dup", "发布讨论重复", room = room)

        val filtered =
            filterRunningNotInWaiting(
                running = listOf(waitingRow, runningRow, duplicateRunning, roomRow, duplicateRoom),
                waitingTargets = listOf(InboxTarget.Prompt("s-wait")),
            )
        assertEquals(listOf("s-run", "room-1"), filtered.map { it.key })

        val issueSource = ResultSource(ResultKind.Native, "rose", "s1", "task-fail", "构建检查")
        val doneSource = ResultSource(ResultKind.Native, "rose", "s2", "task-ok", "发布说明")
        val failed = TaskResult(issueSource, occurred = 200L, label = "任务失败", body = "超时", failed = true)
        val duplicateNonFailed = TaskResult(issueSource, occurred = 150L, label = "任务已完成", body = "旧回执", failed = false)
        val unsaved =
            TaskResult(
                ResultSource(ResultKind.Native, "rose", "s3", "task-warn", "会议纪要"),
                occurred = 300L,
                label = "任务已完成",
                body = "正文",
                storageIssue = ReplyStorageIssue.Unsaved,
            )
        val completedOlder = TaskResult(doneSource, occurred = 100L, label = "任务已完成", body = "草稿", unread = false)
        val completedNewer =
            TaskResult(
                ResultSource(ResultKind.Native, "rose", "s4", "task-new", "需求拆解"),
                occurred = 400L,
                label = "任务已完成",
                body = "已拆解",
                unread = true,
            )

        val feed =
            buildActivityFeed(
                inbox = emptyList(),
                running = listOf(runningRow, duplicateRunning),
                results = listOf(duplicateNonFailed, failed, unsaved, completedOlder, completedNewer),
            )
        assertEquals(listOf("s-run"), feed.inProgress.map { it.key })
        assertEquals(listOf(unsaved.key, failed.key), feed.needsReview.map { it.key })
        assertEquals(listOf(completedNewer.key, completedOlder.key), feed.recentCompleted.map { it.key })
        assertTrue(feed.needsReview.none { issue -> feed.recentCompleted.any { it.key == issue.key } })
    }

    @Test fun artifactSourceFormattingResolvesBotLabelAndAvoidsDuplicatingTitle() {
        val labels = mapOf("rose" to "Rose")
        assertEquals("Rose · 版本规划", formatArtifactSource("rose", "版本规划", "架构方案", labels))
        assertEquals("Rose", formatArtifactSource("rose", "会议记录", "会议记录", labels))
        assertEquals("Rose", formatArtifactSource("rose", "Rose", "架构方案", labels))
        assertEquals("dawn · 日常同步", formatArtifactSource("dawn", "日常同步", "日报", labels))
        assertEquals(null, formatArtifactSource("", "", "无来源", labels))
    }

    @Test fun sameGroupRoomPreservesPendingSendApprovalAndRetryAndUpdatesCountByExactIdentity() {
        val memberA = HostedGroupMember("rose", id = "member-a", label = "成员 A")
        val memberB = HostedGroupMember("dawn", id = "member-b", label = "成员 B")
        val room =
            HostedGroupRoom(
                profile = "rose",
                id = "room-1",
                name = "发布群",
                members = listOf(memberA, memberB),
                created = true,
                updatedAt = 1_000L,
                needsAction = true,
            )
        val pendingSend = InboxItem(room.name, "消息待确认", "", InboxTarget.Group(room, pendingSend = true))
        val approvalA = HostedGroupAction("approval", memberA.id, "task-a", 1, "req-a", approval = null)
        val retryB = HostedGroupAction("retry", memberB.id, "task-b", 1, "", approval = null)
        val actionItems = groupInboxItems(room, listOf(approvalA, retryB), pendingDelivery = null)
        assertEquals(2, actionItems.size)
        val duplicateApprovalA =
            InboxItem(
                room.name,
                "群聊待审批",
                "成员 A",
                InboxTarget.Group(room.copy(updatedAt = 2_000L), approvalA),
            )
        val staleGeneric = InboxItem(room.name, "群聊待处理", "", InboxTarget.Group(room))
        val otherRoomSameName = room.copy(profile = "dawn", id = "room-2")
        val otherRoomApproval =
            InboxItem(
                otherRoomSameName.name,
                "群聊待审批",
                "成员 A",
                InboxTarget.Group(otherRoomSameName, approvalA),
            )

        val feed =
            buildActivityFeed(
                inbox = listOf(pendingSend) + actionItems + listOf(duplicateApprovalA, staleGeneric, otherRoomApproval),
                running = emptyList(),
                results = emptyList(),
            )
        assertEquals(4, feed.actionNeeded.size)
        assertEquals(
            4,
            feed.actionNeeded
                .map { it.actionIdentity().stableKey() }
                .toSet()
                .size,
        )
        assertEquals(pendingSend.actionIdentity(), feed.actionNeeded[0].actionIdentity())
        assertEquals(actionItems[0].actionIdentity(), feed.actionNeeded[1].actionIdentity())
        assertEquals(actionItems[1].actionIdentity(), feed.actionNeeded[2].actionIdentity())
        assertEquals(otherRoomApproval.actionIdentity(), feed.actionNeeded[3].actionIdentity())

        val sameRoomItems = feed.actionNeeded.take(3)
        assertEquals(sameRoomItems[0], sameRoomItems.findExactTarget(pendingSend.target))
        assertEquals(sameRoomItems[1], sameRoomItems.findExactTarget(actionItems[0].target))
        assertEquals(sameRoomItems[2], sameRoomItems.findExactTarget(actionItems[1].target))
        assertFalse(actionItems[0].target.matchesExactIdentity(actionItems[1].target))
        assertFalse(actionItems[0].target.matchesExactIdentity(pendingSend.target))
        assertFalse(actionItems[0].target.matchesExactIdentity(otherRoomApproval.target))
        assertTrue(actionItems[0].target.matchesExactIdentity(duplicateApprovalA.target))
        assertEquals(null, sameRoomItems.findExactTarget(staleGeneric.target))

        val afterApprovalResolved =
            buildActivityFeed(
                inbox = listOf(pendingSend, actionItems[1]),
                running = emptyList(),
                results = emptyList(),
            )
        assertEquals(2, afterApprovalResolved.actionNeeded.size)
        assertEquals(null, afterApprovalResolved.actionNeeded.findExactTarget(actionItems[0].target))
        assertEquals(actionItems[1], afterApprovalResolved.actionNeeded.findExactTarget(actionItems[1].target))
    }
}
