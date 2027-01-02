package app.hermes.android

import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceTaskPreviewTest {
    private val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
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
                        InboxTarget.Group(room, retry).groupPreviewDetails(history, false, emptySet(), null, null, zhRes)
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
        val items = groupInboxItems(room, history.actions, intent.delivery, zhRes)
        assertEquals(3, items.size)
        val targets = items.map { it.target as InboxTarget.Group }
        val details =
            targets.map { selected ->
                assertEquals(selected, items.findExactTarget(selected)?.target)
                requireNotNull(selected.groupPreviewDetails(history, false, emptySet(), intent, intent, zhRes))
            }
        assertTrue(details[0].explanation.contains("是否送达"))
        assertFalse(details[0].explanation.contains(intent.text))
        assertTrue(details[1].explanation.contains("小蓝"))
        assertTrue(details[1].explanation.contains("更新周报"))
        assertTrue(details[2].explanation.contains("小绿"))
        assertFalse(details[2].explanation.contains("更新周报"))
        assertNull(targets[0].groupPreviewDetails(history, false, emptySet(), intent, intent.copy(id = "new"), zhRes))
        assertNull(targets[0].groupPreviewDetails(history, false, emptySet(), intent, intent.copy(accepted = true), zhRes))
        for (replacement in listOf(
            approval.copy(memberId = "b"),
            approval.copy(generation = 3),
            approval.copy(approval = approval.approval?.copy(description = "另一个操作")),
        )) {
            val changed = history.copy(actions = listOf(replacement, retry))
            assertNull(targets[1].groupPreviewDetails(changed, false, emptySet(), null, null, zhRes))
        }
        assertNull(targets[1].groupPreviewDetails(history.copy(actions = listOf(approval, approval)), false, emptySet(), null, null, zhRes))
        assertNull(targets[2].groupPreviewDetails(history.copy(actions = listOf(approval)), false, emptySet(), null, null, zhRes))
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

        fun read(value: HostedGroupHistory) = target.groupPreviewDetails(value, true, working, null, null, zhRes)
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

    @Test
    fun activityPreviewAvailabilityRejectsEveryAuthOverlayAndTabFence() {
        fun available(
            taskAccessActive: Boolean = true,
            authGeneration: Int = 5,
            uiAuth: Int = 5,
            directoryVerified: Boolean = true,
            directoryDenied: Boolean = false,
            workspace: HermesWorkspace? = HermesWorkspace.Directory(HomeTab.Activity),
            overlay: NavigationOverlay? = null,
            reviewActive: Boolean = false,
            stopRequestActive: Boolean = false,
            openResultActive: Boolean = false,
            commandPaletteVisible: Boolean = false,
        ): Boolean =
            isActivityPreviewAvailable(
                taskAccessActive = taskAccessActive,
                authGeneration = authGeneration,
                uiAuth = uiAuth,
                directoryVerified = directoryVerified,
                directoryDenied = directoryDenied,
                workspace = workspace,
                overlay = overlay,
                reviewActive = reviewActive,
                stopRequestActive = stopRequestActive,
                openResultActive = openResultActive,
                commandPaletteVisible = commandPaletteVisible,
            )

        assertTrue(available())
        assertFalse(available(taskAccessActive = false))
        assertFalse(available(authGeneration = 4, uiAuth = 5))
        assertFalse(available(directoryVerified = false))
        assertFalse(available(directoryDenied = true))
        assertFalse(available(workspace = HermesWorkspace.Directory(HomeTab.Resources)))
        assertFalse(available(workspace = null))
        assertFalse(available(overlay = NavigationOverlay.Directory))
        assertFalse(available(reviewActive = true))
        assertFalse(available(stopRequestActive = true))
        assertFalse(available(openResultActive = true))
        assertFalse(available(commandPaletteVisible = true))
    }

    @Test
    fun activityPromptRequiresMatchingStartedAtAndReferenceIdenticalPendingPart() {
        val original = Part.Approval("req-1", "", "执行操作", listOf("once", "deny"))
        val copy = original.copy()
        val turn = LiveTurn().apply { parts = listOf(original) }
        val session =
            SessionState("s1").apply {
                botProfile = "rose"
                sessionId = "sid-1"
                live = turn
            }
        val target =
            InboxTarget.Prompt(
                session.key,
                startedAt = turn.startedAt,
                section = original.promptSection(),
                prompt = original,
            )

        assertTrue(shouldReviewActivityPrompt(target, session, { _, _ -> false }, { true }))
        assertFalse(
            shouldReviewActivityPrompt(
                target.copy(startedAt = turn.startedAt + 1L),
                session,
                { _, _ -> false },
                { true },
            ),
        )
        assertFalse(shouldReviewActivityPrompt(target.copy(prompt = copy), session, { _, _ -> false }, { true }))
        assertFalse(shouldReviewActivityPrompt(target, session, { _, _ -> true }, { true }))
        assertFalse(shouldReviewActivityPrompt(target, session, { _, _ -> false }, { false }))

        session.live?.parts = listOf(original.copy(resolved = "once"))
        assertFalse(
            shouldReviewActivityPrompt(
                target.copy(prompt = session.live?.parts?.first()),
                session,
                { _, _ -> false },
                { true },
            ),
        )
    }

    @Test
    fun dispatchActivityPreviewEnterCoversAllThreeSourceBranchesAndLeaveGuards() {
        val entry = DirectorySession(profileSessionKey("rose", "sid-1"), emptySet(), "周报", 0L, running = false)
        val events = mutableListOf<String>()

        fun enter(
            source: InboxTarget,
            run: MessageFeedRow? = null,
            current: Boolean = true,
            canLeave: Boolean = true,
            matchesCurrent: Boolean = true,
            currentRoomKey: String? = room.key,
        ) = dispatchActivityPreviewEnter(
            source = source,
            run = run,
            current = { current },
            canLeave = { canLeave },
            openDirect = { events += "direct:${it.sessionId}" },
            entryMatchesCurrent = { matchesCurrent },
            onRequestPrompt = { events += "prompt" },
            openRoom = { events += "room:${it.key}" },
            currentHostedRoomKey = { currentRoomKey },
            onRequestGroupAction = { events += "group:${it.room.key}" },
        )

        enter(InboxTarget.Directory(entry), current = false)
        enter(InboxTarget.Directory(entry), canLeave = false)
        assertTrue(events.isEmpty())

        enter(InboxTarget.Directory(entry), run = null, matchesCurrent = true)
        assertEquals(listOf("direct:${entry.sessionId}", "prompt"), events)

        events.clear()
        enter(InboxTarget.Directory(entry), run = null, matchesCurrent = false)
        assertEquals(listOf("direct:${entry.sessionId}"), events)

        events.clear()
        val dummyRun =
            MessageFeedRow(
                SessionSidebarItem("run", "周报", "运行中", false, 0L, {}, entry, profileName = "rose"),
                MessageSummary("进度", 0L, 0, MessageStatus.Working),
                null,
            )
        enter(InboxTarget.Directory(entry), run = dummyRun, matchesCurrent = true)
        assertEquals(listOf("direct:${entry.sessionId}"), events)

        events.clear()
        enter(InboxTarget.Group(room), run = null, currentRoomKey = room.key)
        assertEquals(listOf("room:${room.key}", "group:${room.key}"), events)

        events.clear()
        enter(InboxTarget.Group(room), run = null, currentRoomKey = "other")
        assertEquals(listOf("room:${room.key}"), events)

        events.clear()
        enter(InboxTarget.Group(room), run = dummyRun, currentRoomKey = room.key)
        assertEquals(listOf("room:${room.key}"), events)

        events.clear()
        enter(InboxTarget.Prompt("s1"))
        assertTrue(events.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun dispatchActivityRunPreviewReviewsMatchingTaskOrPreviewsTargetOrShowsChangedHint() =
        runBlocking {
            Dispatchers.setMain(UnconfinedTestDispatcher())
            try {
                withDashboardTestApi { _, api ->
                    val state =
                        ChatState(
                            ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs()),
                        ).apply { logged = true }
                    val profiles =
                        BotProfileStore(
                            BotProfileClient { _, _, _ -> error("No profile requests") },
                            loadDirectory = { NativeProfileDirectory("rose", listOf("rose")) },
                            dispatcher = Dispatchers.Unconfined,
                        )
                    profiles.refreshDirectory()
                    val sprint =
                        SprintWorkspaceController(
                            OfflineComposerFixture(),
                            api,
                            requireNotNull(api.taskAccountKey()),
                            state.appScope,
                            { state.authGeneration },
                            { state.logged },
                        )
                    val taskAccess = TaskAccess(api, state, profiles, sprint)
                    try {
                        val orphanRow =
                            MessageFeedRow(
                                SessionSidebarItem("orphan", "无来源", "运行中", false, 0L, {}, profileName = "rose"),
                                MessageSummary("进度", 0L, 0, MessageStatus.Working),
                                null,
                            )
                        val reviewed = mutableListOf<CommandCenterItem>()
                        val previewed = mutableListOf<Pair<InboxTarget, MessageFeedRow>>()
                        val hints = mutableListOf<String>()

                        assertFalse(
                            dispatchActivityRunPreview(
                                row = orphanRow,
                                hasPendingReview = false,
                                activityAvailable = true,
                                currentFeed = listOf(orphanRow),
                                snapshotItems = emptyList(),
                                taskAccess = taskAccess,
                                onReviewTask = { reviewed += it },
                                onPreviewTask = { target, row -> previewed += target to row },
                                onHint = { hints += it },
                            ),
                        )
                        assertEquals(listOf("任务状态已变化。请刷新动态。"), hints)
                        assertTrue(reviewed.isEmpty())
                        assertTrue(previewed.isEmpty())

                        // Group row without matching snapshot item falls back to previewTask.
                        val groupRow =
                            MessageFeedRow(
                                SessionSidebarItem("grp", "周报", "运行中", false, 0L, {}, profileName = "rose"),
                                MessageSummary("进度", 0L, 0, MessageStatus.Working),
                                null,
                                room = room,
                            )
                        assertTrue(
                            dispatchActivityRunPreview(
                                row = groupRow,
                                hasPendingReview = false,
                                activityAvailable = true,
                                currentFeed = listOf(groupRow),
                                snapshotItems = emptyList(),
                                taskAccess = taskAccess,
                                onReviewTask = { reviewed += it },
                                onPreviewTask = { target, row -> previewed += target to row },
                                onHint = { hints += it },
                            ),
                        )
                        assertEquals(1, previewed.size)
                        assertEquals(InboxTarget.Group(room), previewed.first().first)

                        // Matching active snapshot item with canStop routes to reviewTask.
                        val local =
                            SessionState("loc").apply {
                                botProfile = "rose"
                                sessionId = "sid-run"
                                live = LiveTurn()
                            }
                        val owner = requireNotNull(taskAccess.owner("rose"))
                        val location = TaskLocation.capture(owner, local, local.live!!.startedAt)
                        val runRow =
                            MessageFeedRow(
                                SessionSidebarItem("run-row", "任务", "运行中", false, 0L, {}, profileName = "rose"),
                                MessageSummary("进度", 0L, 0, MessageStatus.Working),
                                shelf = null,
                                local = local,
                            )
                        val item =
                            CommandCenterItem(
                                id = "cmd-1",
                                dedupKey = "k-1",
                                source =
                                    CommandCenterSource(
                                        serverId = owner.server,
                                        serverLabel = "本机",
                                        profile = "rose",
                                        agentLabel = "Rose",
                                        sessionId = "sid-run",
                                        sessionTitle = "任务",
                                        runId = "run-1",
                                        owner = owner,
                                        location = location,
                                    ),
                                category = CommandCenterCategory.ACTIVE_RUN,
                                stage = CommandCenterStage.RUNNING,
                                title = "任务",
                                canStop = true,
                            )
                        assertTrue(
                            dispatchActivityRunPreview(
                                row = runRow,
                                hasPendingReview = false,
                                activityAvailable = true,
                                currentFeed = listOf(runRow),
                                snapshotItems = listOf(item),
                                taskAccess = taskAccess,
                                onReviewTask = { reviewed += it },
                                onPreviewTask = { target, row -> previewed += target to row },
                                onHint = { hints += it },
                            ),
                        )
                        assertEquals(listOf(item), reviewed)

                        // Blocked by pending review or unavailable activity skips all callbacks.
                        assertFalse(
                            dispatchActivityRunPreview(
                                row = runRow,
                                hasPendingReview = true,
                                activityAvailable = true,
                                currentFeed = listOf(runRow),
                                snapshotItems = listOf(item),
                                taskAccess = taskAccess,
                                onReviewTask = { reviewed += it },
                                onPreviewTask = { target, row -> previewed += target to row },
                                onHint = { hints += it },
                            ),
                        )
                        assertEquals(1, reviewed.size)
                    } finally {
                        profiles.close()
                        state.appScope.cancel()
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun rootActivityTaskPreviewOwnerCapturesUiAuthAndRejectsAuthIncrement() =
        runBlocking {
            Dispatchers.setMain(UnconfinedTestDispatcher())
            try {
                withDashboardTestApi { _, api ->
                    val state =
                        ChatState(
                            ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs()),
                        ).apply {
                            logged = true
                            authGeneration = 7
                        }
                    val profiles =
                        BotProfileStore(
                            BotProfileClient { _, _, _ -> error("No profile requests") },
                            loadDirectory = { NativeProfileDirectory("rose", listOf("rose")) },
                            dispatcher = Dispatchers.Unconfined,
                        )
                    profiles.refreshDirectory()
                    val sprint =
                        SprintWorkspaceController(
                            OfflineComposerFixture(),
                            api,
                            requireNotNull(api.taskAccountKey()),
                            state.appScope,
                            { state.authGeneration },
                            { state.logged },
                        )
                    val taskAccess = TaskAccess(api, state, profiles, sprint)
                    val navigation =
                        MobileNavigation(HomePage.Chat).apply {
                            workspace = HermesWorkspace.Directory(HomeTab.Activity)
                        }
                    val inboxState =
                        RootResultAndInboxState(
                            ownerAuthGeneration = state.authGeneration,
                            currentAuthGeneration = { state.authGeneration },
                        )
                    val usageStore =
                        object : CommandPaletteUsageStore {
                            override fun load(scopeKey: String): Map<String, CommandPaletteUsageRecord> = emptyMap()

                            override fun save(
                                scopeKey: String,
                                records: Map<String, CommandPaletteUsageRecord>,
                            ) = Unit

                            override fun clear(scopeKey: String) = Unit
                        }
                    val palette =
                        CommandPaletteController(
                            usageTracker = CommandPaletteUsageTracker(usageStore),
                            onDispatchTarget = { _, _ -> },
                        )
                    val parity =
                        allocateStub(ParityRootState::class.java).apply {
                            setDeclaredField("review\$delegate", mutableStateOf<TemporaryTaskReview?>(null))
                            setDeclaredField("stopRequest\$delegate", mutableStateOf<TaskStopRequest?>(null))
                            setDeclaredField("commandPaletteController", palette)
                        }
                    try {
                        val owner =
                            RootActivityTaskPreviewOwner(
                                state = state,
                                profiles = profiles,
                                access = allocateStub(RootSessionAccessPolicy::class.java),
                                taskAccess = taskAccess,
                                groups = allocateStub(HostedGroups::class.java),
                                transcriptsProvider = { error("Unused in activityAvailable") },
                                controller = WorkspaceTaskPreviewController(),
                                navigation = navigation,
                                scheduleNavigation = allocateStub(ScheduleNavigation::class.java),
                                parity = parity,
                                inboxState = inboxState,
                                resultAccess = allocateStub(RootResultAndInboxAccess::class.java),
                                resultCoordinator = allocateStub(RootResultAndInboxCoordinator::class.java),
                                feedController = allocateStub(RootMessageFeedController::class.java),
                                handoffCoordinator = allocateStub(RootForegroundHandoffCoordinator::class.java),
                                currentInbox = { emptyList() },
                                currentFeed = { emptyList() },
                                hasPendingReview = { false },
                                entryMatchesCurrent = { false },
                                resourcesProvider = { zhRes },
                            )
                        val ctorParams =
                            RootActivityTaskPreviewOwner::class.java.declaredConstructors
                                .single()
                                .parameterTypes
                        assertTrue(ctorParams.none { it == Int::class.javaPrimitiveType })
                        val uiAuthField =
                            RootActivityTaskPreviewOwner::class.java.getDeclaredField("uiAuth").apply {
                                isAccessible = true
                            }
                        assertEquals(7, uiAuthField.getInt(owner))
                        assertTrue(owner.activityAvailable())

                        state.authGeneration++
                        assertEquals(7, uiAuthField.getInt(owner))
                        assertFalse(owner.activityAvailable())
                    } finally {
                        profiles.close()
                        state.appScope.cancel()
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    private fun <T> allocateStub(type: Class<T>): T {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        @Suppress("UNCHECKED_CAST")
        return allocate.invoke(theUnsafe, type) as T
    }

    private fun Any.setDeclaredField(
        name: String,
        value: Any?,
    ) {
        javaClass.getDeclaredField(name).apply {
            isAccessible = true
            set(this@setDeclaredField, value)
        }
    }
}
