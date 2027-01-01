package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceTaskPreviewTest {
    private val room =
        HostedGroupRoom(
            "rose",
            "same",
            "周报",
            listOf(HostedGroupMember("rose", "a", label = "小蓝"), HostedGroupMember("dawn", "b", label = "小绿")),
            created = true,
            updatedAt = 1L,
            needsAction = true,
        )
    private val approval =
        HostedGroupAction(
            "approval",
            "a",
            "job",
            2,
            "request",
            ApprovalInfo("request", "", "更新周报", listOf("once", "deny")),
        )
    private val retry = HostedGroupAction("retry", "b", "job", 2, "", null)
    private val history = HostedGroupHistory(actions = listOf(approval, retry))
    private val intent = HostedGroupIntent("delivery", room.id, "未发送的草稿", emptyList(), "", payload = "unconfirmed")

    @Test
    fun readingAndClosingDoNotEnterTheSourceOrChangeTheEditor() {
        val navigation = MobileNavigation(HomePage.Chat)
        val editor = SessionState("a").apply { input = "编辑中的草稿" }
        navigation.selectTab(HomeTab.Activity, "rose")
        val origin = navigation.captureOrigin(editor)
        var entries = 0

        fun preview() =
            WorkspaceTaskPreview(
                read = {
                    if (navigation.isCurrentOrigin(origin, editor)) {
                        InboxTarget.Group(room, retry).groupPreviewDetails(history, false, emptySet(), null, null)
                    } else {
                        null
                    }
                },
                openSource = { entries++ },
            )

        val first = preview()
        repeat(3) { assertTrue(requireNotNull(first.details()).explanation.contains("小绿")) }
        assertEquals(0, entries)
        assertEquals("编辑中的草稿", editor.input)
        assertTrue(navigation.isCurrentOrigin(origin, editor))
        first.close()
        assertFalse(first.enter())
        assertEquals(0, entries)
        val second = preview()
        assertTrue(second.enter())
        assertFalse(second.enter())
        assertEquals(1, entries)
        val third = preview()
        editor.input = "新草稿"
        assertNull(third.details())
        assertFalse(third.enter())
        assertEquals(1, entries)
    }

    @Test
    fun eachPendingGroupItemResolvesSeparatelyAndRejectsReplacements() {
        val items = groupInboxItems(room, history.actions, intent.delivery)
        assertEquals(3, items.size)
        val targets = items.map { it.target as InboxTarget.Group }
        val details =
            targets.map { selected ->
                assertEquals(selected, items.findExactTarget(selected)?.target)
                requireNotNull(selected.groupPreviewDetails(history, false, emptySet(), intent, intent))
            }
        assertTrue(details[0].explanation.contains("是否送达"))
        assertFalse(details[0].explanation.contains(intent.text))
        assertTrue(details[1].explanation.contains("小蓝"))
        assertTrue(details[1].explanation.contains("更新周报"))
        assertTrue(details[2].explanation.contains("小绿"))
        assertFalse(details[2].explanation.contains("更新周报"))
        assertNull(targets[0].groupPreviewDetails(history, false, emptySet(), intent, intent.copy(id = "new")))
        assertNull(targets[0].groupPreviewDetails(history, false, emptySet(), intent, intent.copy(accepted = true)))
        for (replacement in listOf(
            approval.copy(memberId = "b"),
            approval.copy(generation = 3),
            approval.copy(approval = approval.approval?.copy(description = "另一个操作")),
        )) {
            val changed = history.copy(actions = listOf(replacement, retry))
            assertNull(targets[1].groupPreviewDetails(changed, false, emptySet(), null, null))
        }
        assertNull(targets[1].groupPreviewDetails(history.copy(actions = listOf(approval, approval)), false, emptySet(), null, null))
        assertNull(targets[2].groupPreviewDetails(history.copy(actions = listOf(approval)), false, emptySet(), null, null))
    }

    @Test
    fun runningGroupStopsBeingActionableWhenItsTasksEndOrBecomeRequests() {
        val working = setOf(GroupMemberTask("b", "task-1"))
        val target = InboxTarget.Group(room.copy(needsAction = false))
        val current =
            HostedGroupHistory(
                working = true,
                activeTasks = working,
                events =
                    listOf(
                        HostedGroupEvent(1L, "e", "b", "小绿", "查到一条记录", false, "", emptyList()),
                        HostedGroupEvent(2L, "n", "a", "系统", "内部通知", false, "", emptyList(), notice = true),
                    ),
            )

        fun read(value: HostedGroupHistory) = target.groupPreviewDetails(value, true, working, null, null)
        val details = requireNotNull(read(current))
        assertTrue(details.explanation.contains("小绿"))
        assertTrue(details.recent.orEmpty().contains("查到一条记录"))
        assertFalse(details.recent.orEmpty().contains("内部通知"))
        assertNull(read(current.copy(working = false)))
        assertNull(read(current.copy(actions = listOf(approval))))
        assertNull(read(current.copy(activeTasks = setOf(GroupMemberTask("b", "task-2")))))
    }

    @Test
    fun allowedUnreadDeliveryAlonePreventsTheEmptyActivityState() {
        val empty = buildActivityFeed(emptyList(), emptyList(), emptyList())
        val message = RoutinesInboxItem("session", "rose", "job", "周报", 1L, "记录", unread = true, running = false)
        val snapshots =
            mapOf(
                "rose" to RoutinesInboxSnapshot(true, listOf(message, message.copy(sessionId = "read", unread = false))),
                "dawn" to RoutinesInboxSnapshot(true, listOf(message.copy(profile = "dawn"))),
            )
        val allowed = countRoutinesInboxUnread(snapshots, setOf("rose"))
        assertEquals(1, allowed)
        assertFalse(shouldShowActivityEmptyState(null, false, empty, allowed))
        val revoked = countRoutinesInboxUnread(snapshots, emptySet())
        assertEquals(0, revoked)
        assertTrue(shouldShowActivityEmptyState(null, false, empty, revoked))
        assertFalse(shouldShowActivityEmptyState("正在核对伙伴", false, empty, revoked))
    }

    @Test
    fun directorySeparatesAnEarlierMessageFromAnUnknownRequest() {
        val entry = DirectorySession(profileSessionKey("rose", "s"), emptySet(), "周报", 0L, running = false, messageCount = 6)
        val details = entry.previewDetails("rose", false, ChatMsg("user", listOf(Part.Text("整理本周的记录"))))
        assertTrue(details.source.contains("rose"))
        assertTrue(details.explanation.contains("6 条消息"))
        assertTrue(details.explanation.contains("核对具体请求"))
        assertTrue(details.recent.orEmpty().contains("整理本周的记录"))
        assertNull(entry.previewDetails("rose", false, null).recent)
    }

    @Test
    fun runningItemRequiresASingleActiveMatchInTheSameRoomAndProfile() {
        val selected =
            MessageFeedRow(
                SessionSidebarItem("run", "周报", "运行中", false, 0L, {}, profileName = "rose"),
                MessageSummary("最新进度", 0L, 0, MessageStatus.Working),
                null,
                room = room,
            )
        val latest = selected.copy(summary = selected.summary.copy(time = 1L))
        assertSame(latest, listOf(latest).currentActivityRun(selected))
        assertNull(listOf(selected, latest).currentActivityRun(selected))
        for (other in listOf(
            selected.copy(room = room.copy(id = "other")),
            selected.copy(item = selected.item.copy(profileName = "dawn")),
            selected.copy(summary = selected.summary.copy(status = MessageStatus.Waiting)),
            selected.copy(summary = selected.summary.copy(status = MessageStatus.Idle)),
            selected.copy(shelf = SessionShelf.Archived),
        )) {
            assertNull(listOf(other).currentActivityRun(selected))
        }
    }

    @Test
    fun clarificationOnlyAcceptsTheOrderedLocksOfTheSubmittedAnswers() {
        val first = ClarifyQuestion("q1", "由谁来做？", listOf("研发", "设计"), false)
        val second = ClarifyQuestion("q2", "下周继续吗？", listOf("继续", "暂停"), false)
        val original = Part.Clarify("request", listOf(first, second), batch = true)
        val submitted = mapOf("q1" to listOf("研发"), "q2" to null)
        val partial = original.copy(lockedAnswers = mapOf("q1" to listOf("研发")))
        assertTrue(original.matchesSubmittedLocks(partial, submitted))
        assertTrue(original.matchesSubmittedLocks(original.copy(lockedAnswers = submitted), submitted))
        for (invalid in listOf(
            null,
            original,
            original.copy(lockedAnswers = mapOf("q2" to null)),
            original.copy(lockedAnswers = mapOf("q1" to listOf("设计"))),
            partial.copy(requestId = "replacement"),
            partial.copy(questions = listOf(first.copy(question = "改为哪一项？"), second)),
            partial.copy(resolved = "已结束"),
        )) {
            assertFalse(original.matchesSubmittedLocks(invalid, submitted))
        }
    }

    @Test
    fun activityPromptIsAPreviewAndNeverAdoptsAReusedRequestId() {
        val card = Part.Approval("same", "", "整理周报", listOf("once", "deny"))
        val session =
            SessionState("b").apply {
                botProfile = "rose"
                sessionId = "session"
                live = LiveTurn().apply { parts = listOf(card) }
            }
        val owner = TaskOwner("https://example.test", "account", 1, 2, "rose", 3, 0L to 0L)
        val source =
            CommandCenterSource(
                owner.server,
                "本机",
                "rose",
                "小蓝",
                session.sessionId,
                "周报",
                requestId = card.requestId,
                owner = owner,
                location = TaskLocation.capture(owner, session, 0L),
                prompt = card,
            )
        val item =
            CommandCenterItem(
                "item",
                "key",
                source,
                CommandCenterCategory.APPROVAL,
                CommandCenterStage.WAITING_APPROVAL,
                "需要操作",
            )
        val navigation = MobileNavigation(HomePage.Chat)
        val other = SessionState("a")
        assertFalse(TemporaryTaskReview(navigation.captureOrigin(other), item).fromActivity)
        navigation.selectTab(HomeTab.Activity, "other")
        assertTrue(TemporaryTaskReview(navigation.captureOrigin(other), item).fromActivity)
        assertSame(card, source.pendingCard(session))
        session.live?.parts = listOf(card.copy(description = "改为另一个操作"))
        assertNull(source.pendingCard(session))
    }

    @Test
    fun previewControllerDismissesOnlyMatchingInstanceAndClosesOnClear() {
        val controller = WorkspaceTaskPreviewController()
        var entered = 0
        val first = WorkspaceTaskPreview(read = { null }, openSource = { entered++ })
        val second = WorkspaceTaskPreview(read = { null }, openSource = { entered++ })

        assertFalse(controller.isOpen)
        controller.show(first)
        assertTrue(controller.isOpen)
        assertSame(first, controller.active)

        controller.show(second)
        controller.dismiss(first)
        assertSame(second, controller.active)

        controller.dismiss(second)
        assertFalse(controller.isOpen)
        assertNull(controller.active)

        val live =
            WorkspaceTaskPreview(
                read = { WorkspaceTaskDetails("s", "t", "e", null, "进入") },
                openSource = { entered++ },
            )
        controller.show(live)
        controller.clear()
        assertFalse(controller.isOpen)
        assertFalse(live.enter())
        assertEquals(0, entered)
    }
}
