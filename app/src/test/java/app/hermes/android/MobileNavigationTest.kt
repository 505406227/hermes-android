package app.hermes.android

import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.LayoutDirection
import app.hermes.android.designsystem.WindowLightColorScheme
import app.hermes.android.designsystem.ensureMinimumContrast
import app.hermes.android.designsystem.resolveHermesWindowAppearance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileNavigationTest {
    @Test
    fun directoryDistinguishesMenuLayoutFromTutorialAndPrivateChatMode() {
        val ctx = TestXmlResources.multiLocaleContext()
        for (query in listOf("完整功能设置", "进阶模式", "新手模式", "会话右上角菜单", "快捷设置", "右上角菜单", "kjsz")) {
            assertEquals(query, "preset", filterLocalSettingsEntries(query, ctx).first().localPage)
            assertFalse(query, filterParityRouteCatalog(query, ctx).any { it.route == ParityRoute.OnboardingReplay })
        }
        for (query in listOf("新手教程", "首次使用", "入门指南", "使用指南")) {
            assertEquals(query, ParityRoute.OnboardingReplay, filterParityRouteCatalog(query, ctx).first().route)
            assertFalse(query, filterLocalSettingsEntries(query, ctx).any { it.localPage == "mode" || it.localPage == "preset" })
        }
        for (query in listOf("标准界面", "极简私聊")) {
            assertEquals(query, "mode", filterLocalSettingsEntries(query, ctx).first().localPage)
        }
    }

    @Test
    fun directorySearchOpensTheChosenLocalPageAfterTabSelectionAndRecreation() {
        val navigation = MobileNavigation(HomePage.Chat, "user", 9)
        val saver = MobileNavigation.saver("user", 9)
        assertTrue(filterLocalSettingsEntries("快捷设置", TestXmlResources.multiLocaleContext()).any { it.localPage == "preset" })
        for (entry in LOCAL_SETTINGS_SEARCH_ENTRIES) {
            navigation.overlay = NavigationOverlay.Directory
            navigation.openDirectorySetting(entry.localPage, "user", 9) { tab ->
                assertEquals(HomeTab.Management, tab)
                navigation.selectTab(tab, "alpha")
            }
            assertNull(navigation.overlay)
            assertEquals(HermesWorkspace.Settings("alpha"), navigation.workspace)
            assertEquals(entry.localPage, navigation.managementPage.value)
            val restored = requireNotNull(saver.restore(save(saver, navigation)))
            assertEquals(entry.localPage, restored.managementPage.value)
        }
    }

    @Test
    fun blockedOrStaleDirectorySelectionsCannotReplaceAnExistingManagementPage() {
        val navigation = MobileNavigation(HomePage.Chat, "user", 9)
        navigation.selectTab(HomeTab.Management, "alpha")
        navigation.managementPage.value = "servers"
        navigation.overlay = NavigationOverlay.Directory
        navigation.openDirectorySetting("preset", "user", 9) { assertEquals(HomeTab.Management, it) }
        assertEquals(NavigationOverlay.Directory, navigation.overlay)
        assertEquals("servers", navigation.managementPage.value)
        navigation.openDirectorySetting("preset", "other", 9) { error("Wrong account") }
        navigation.openDirectorySetting("preset", "user", 10) { error("Wrong generation") }
        navigation.openDirectorySetting("unknown", "user", 9) { error("Unregistered destination") }
        navigation.overlay = null
        navigation.openDirectorySetting("preset", "user", 9) { error("Expired callback") }
        assertEquals("servers", navigation.managementPage.value)
    }

    @Test
    fun linkedTaskChatReturnsToActivityRegardlessOfTheUnderlyingPageAndRecreation() {
        for (start in listOf(HomePage.Chat, HomePage.Messages)) {
            val saver = MobileNavigation.saver("user", 9)
            val root = MobileNavigation(start, "user", 9)
            root.selectTab(HomeTab.Activity, "a")
            root.leaveDetailForChat()
            assertTrue(root.canReturnFromChat(false))
            assertFalse(root.canReturnFromChat(true))
            val parcel = save(saver, root)
            assertNull(MobileNavigation.saver("user", 10).restore(parcel))
            for (instance in listOf(root, requireNotNull(saver.restore(parcel)))) {
                assertEquals(HomePage.Chat, instance.page)
                assertNull(instance.workspace)
                assertTrue(instance.canReturnFromChat(false))
                instance.backFromChat()
                assertEquals(HermesWorkspace.Directory(HomeTab.Activity), instance.workspace)
                assertEquals(start, instance.page)
                instance.closeWorkspace()
                assertNull(instance.workspace)
                assertFalse(instance.canReturnFromChat(false))
            }
        }
    }

    @Test
    fun boardQuotesKeepTheVisibleChatAndExplainOnlyTheCurrentProblem() {
        val nav = MobileNavigation(HomePage.Chat)
        val target = SessionState("original")
        val notices = mutableListOf<Int>()
        val held = SteeringPrompt(QueuedPrompt("one", "question"), null, keptDraft = true)
        target.setSavedComposer(ComposerQueue(steering = held), "mine")

        fun quote(
            origin: NavigationOverlay.Page? = null,
            current: SessionState = target,
            editable: Boolean = true,
        ) = nav.appendKanbanQuote(origin, target, current, "quote", true, { editable }, {
            error("An open chat does not leave the schedule pane")
        }, { error("Already in chat") }, notices::add)

        assertFalse(quote())
        assertEquals(held, target.queue.steering)
        target.setSavedComposer(ComposerQueue())
        target.sideImageDispatch = "image"
        assertFalse(quote())
        target.sideImageDispatch = null
        assertFalse(quote(current = SessionState("other")))
        assertFalse(quote(editable = false))
        assertEquals("mine", target.input)
        assertTrue(quote())
        val board = NavigationOverlay.Page(ParityRoute.Kanban)
        nav.overlay = board
        assertFalse(quote())
        assertFalse(quote(NavigationOverlay.Page(ParityRoute.Kanban)))
        assertTrue(quote(board))
        assertTrue(nav.overlay === board)
        assertEquals("mine\n\nquote\n\nquote", target.input)
        assertEquals(ComposerQueue(), target.queue)
        assertEquals(
            listOf(
                R.string.parity_guide_dest_busy,
                R.string.parity_guide_dest_busy,
                R.string.parity_draft_chat_changed,
                R.string.parity_guide_dest_read_only,
            ),
            notices,
        )
    }

    @Test
    fun boardSaveFailureKeepsTheOriginalQueueWarningAndTheActivityReturnPath() {
        val nav = MobileNavigation(HomePage.Messages)
        nav.selectTab(HomeTab.Activity, "alpha")
        val board = NavigationOverlay.Page(ParityRoute.Kanban)
        nav.overlay = board
        var refuse = false
        val prefs =
            ChatReadingPositionStoreTest.InMemoryReadingPrefs {
                val accepted = !refuse
                refuse = false
                accepted
            }
        val store = ComposerDraftStore(prefs)
        val slot = localSessionSlot("alpha", "sid", false)
        val target =
            SessionState("original").apply {
                botProfile = "alpha"
                bindDraft(store, slot)
            }
        assertTrue(target.appendToDraft("mine"))
        target.feedback.report(SessionIssue.Stop, "other", "stop")
        target.feedback.report(SessionIssue.DraftStore, "paused", "queue")
        val warning = target.queueFeedback
        val notices = mutableListOf<Int>()

        fun quote(leave: Boolean) =
            nav.appendKanbanQuote(board, target, target, "quote", true, { true }, { leave }, nav::showLinkedConversation, notices::add)

        refuse = true
        assertFalse(quote(false))
        assertTrue(refuse)
        assertFalse(quote(true))
        assertFalse(refuse)
        assertEquals(listOf(R.string.parity_setup_schedule_busy, R.string.parity_draft_save_failed), notices)
        assertTrue(target.queueFeedback === warning)
        assertEquals(listOf("paused", "other"), store.readIssues(slot).map { it.text })
        assertEquals("mine", store.read(slot))
        assertEquals("mine", target.input)
        assertEquals(HermesWorkspace.Directory(HomeTab.Activity), nav.workspace)
        assertTrue(nav.overlay === board)
        assertTrue(quote(true))
        assertTrue(target.queueFeedback === warning)
        assertEquals("mine\n\nquote", store.read(slot))
        assertNull(nav.workspace)
        assertEquals(HomePage.Chat, nav.page)
        assertTrue(nav.closeMatchingOverlay(board))
        nav.backFromChat()
        assertEquals(HermesWorkspace.Directory(HomeTab.Activity), nav.workspace)
    }

    @Test
    fun aNewDestinationDoesNotReuseAnOldDirectoryReturnOrConfirmation() {
        val root = MobileNavigation(HomePage.Chat)
        val session = SessionState("open")
        val original = root.captureOrigin(session)
        root.selectTab(HomeTab.Resources, "a")
        root.leaveDetailForChat()
        assertFalse(root.isCurrentOrigin(original, session))
        root.selectTab(HomeTab.Conversations, "a")
        root.chat()
        root.backFromChat()
        assertNull(root.workspace)
        assertEquals(HomePage.Messages, root.page)
    }

    @Test
    fun chatFirstAppliesToEveryNewWindowAndDoesNotReplaceExplicitDestinations() {
        assertEquals(HomePage.Chat, initialHomePage(null))
        assertEquals(HomePage.Archived, initialHomePage(HomePage.Archived))
        assertEquals(HomePage.Messages, initialHomePage(HomePage.Messages))
        assertEquals(false, shouldShowTopBarSplitButton(true, true, 599f))
        assertEquals(true, shouldShowTopBarSplitButton(true, true, 600f))
        assertEquals(false, shouldShowTopBarSplitButton(true, false, 840f))
        assertEquals(false, shouldShowTopBarSplitButton(false, true, 840f))
    }

    private val scope =
        object : SaverScope {
            override fun canBeSaved(value: Any) = true
        }

    private fun <T : Any> save(
        saver: Saver<T, Any>,
        input: T,
    ): Any = with(saver) { requireNotNull(scope.save(input)) }

    @Test fun archiveChatAndBackTwiceRestoreSettingsAndOriginalChatSource() {
        val navigation = MobileNavigation(HomePage.Search)
        navigation.chat()
        navigation.fromSettings("bot", selecting = false)
        navigation.chat()
        assertEquals(HomePage.Archived, navigation.backTo)
        val saved = save(MobileNavigation.saver("a"), navigation)
        assertNull(MobileNavigation.saver("b").restore(saved))
        val restored = requireNotNull(MobileNavigation.saver("a").restore(saved))
        restored.backFromChat()
        assertEquals(HomePage.Archived, restored.page)
        assertEquals(HermesWorkspace.Settings("bot"), restored.returnToSettings())
        assertEquals(HomePage.Chat, restored.page)
        assertEquals(HomePage.Search, restored.backTo)
        assertNull(restored.returnToSettings())
    }

    @Test fun selectionCancelRestoresTheConversationSettingsWithoutOpeningAChat() {
        val navigation = MobileNavigation(HomePage.Messages)
        navigation.fromSettings("bot", selecting = true)
        assertEquals(HomePage.Chat, navigation.page)
        assertNull(navigation.backTo)
        val where = navigation.returnToSettings()
        assertEquals(ConsolidatedSettingsSection.SESSION_MAINTENANCE, where?.initialSection)
        assertEquals(HomePage.Messages, navigation.page)
        assertNull(navigation.settingsOrigin)
    }

    @Test fun sourceChatKeepsTheLibraryButAnUnrelatedChatDoesNot() {
        val navigation = MobileNavigation(HomePage.Messages)
        navigation.chat()
        val library = HermesWorkspace.Library("bot", "example")
        navigation.libraryReturn = library
        val restored = MobileNavigation.saver("a").restore(save(MobileNavigation.saver("a"), navigation))!!
        assertEquals(library, restored.libraryReturn)
        restored.backFromChat()
        assertEquals(HomePage.Messages, restored.page)
        assertNull(restored.libraryReturn)
    }

    @Test
    fun recreationRestoresOnlyTheCurrentOwnersDestination() {
        val saver = MobileNavigation.saver("a", 3)
        val navigation = MobileNavigation(HomePage.Chat, "a", 3)
        for (screen in listOf(
            HermesWorkspace.Settings("bot"),
            HermesWorkspace.Schedule(sourceProfile = "bot"),
            HermesWorkspace.Library(),
        )) {
            navigation.workspace = screen
            val data = save(saver, navigation)
            assertEquals(screen, saver.restore(data)?.workspace)
            assertNull(MobileNavigation.saver("b", 3).restore(data))
            assertNull(MobileNavigation.saver("a", 4).restore(data))
        }
        navigation.workspace = HermesWorkspace.Schedule(prompt = "do not persist")
        val snapshot = save(saver, navigation)
        assertFalse(snapshot.toString().contains("do not persist"))
        assertNull(saver.restore(snapshot)?.workspace)
    }

    @Test
    fun detailReturnsToItsActualDirectoryBeforeTheOriginalConversation() {
        val saver = MobileNavigation.saver("account")
        val navigation = MobileNavigation(HomePage.Chat, "account")
        for (tab in listOf(HomeTab.Activity, HomeTab.Resources)) {
            navigation.selectTab(tab, "bot")
            assertTrue(navigation.atRoot)
            navigation.showDetail(
                if (tab ==
                    HomeTab.Activity
                ) {
                    HermesWorkspace.Schedule(sourceProfile = "bot")
                } else {
                    HermesWorkspace.Library("bot")
                },
            )
            assertFalse(navigation.atRoot)
            val restored = requireNotNull(saver.restore(save(saver, navigation)))
            restored.closeWorkspace()
            assertEquals(tab, restored.tab)
            assertTrue(restored.atRoot)
            restored.closeWorkspace()
            assertEquals(HomePage.Chat, restored.page)
            assertNull(restored.workspace)
        }
        navigation.selectTab(HomeTab.Conversations, null)
        navigation.filter = ConversationFilter.Drafts
        assertEquals(ConversationFilter.Drafts, saver.restore(save(saver, navigation))?.filter)
    }

    @Test
    fun aProjectOpenedFromActivityKeepsTheParentPageAcrossChatAndRecreation() {
        val saver = MobileNavigation.saver("account", generation = 2)
        val original = MobileNavigation(HomePage.Chat, "account", 2)
        original.backTo = HomePage.Search
        original.selectTab(HomeTab.Activity, "bot")
        original.openProjects()
        original.leaveDetailForChat()
        val restored = requireNotNull(saver.restore(save(saver, original)))
        restored.backFromChat()
        assertEquals(HomePage.Projects, restored.page)
        restored.closeProjects()
        assertEquals(HomeTab.Activity, restored.tab)
        restored.closeWorkspace()
        assertEquals(HomePage.Chat, restored.page)
        restored.backFromChat()
        assertEquals(HomePage.Search, restored.page)
    }

    @Test
    fun enteringAChatFromAnArtifactDoesNotLoseTheResourcesDirectory() {
        val saver = MobileNavigation.saver("account")
        val navigation = MobileNavigation(HomePage.Chat, "account")
        navigation.selectTab(HomeTab.Resources, "bot")
        val artifact = HermesWorkspace.Library("bot", "asset")
        navigation.showDetail(artifact)
        navigation.leaveDetailForChat()
        navigation.libraryReturn = artifact
        val restored = requireNotNull(saver.restore(save(saver, navigation)))
        val prior = requireNotNull(restored.libraryReturn)
        restored.backFromChat()
        restored.resumeDetail(prior)
        assertEquals(artifact, restored.workspace)
        restored.closeWorkspace()
        assertEquals(HermesWorkspace.Directory(HomeTab.Resources), restored.workspace)
    }

    @Test
    fun aPreviewMayReturnFocusOnlyToItsUntouchedSource() {
        val navigation = MobileNavigation(HomePage.Chat, "account", generation = 7)
        val a = SessionState("a").also { it.input = "draft to a" }
        val origin = navigation.captureOrigin(a, "composer", TextRange(1, 3))
        assertEquals(TextRange(1, 3), origin.selection)
        assertTrue(navigation.isCurrentOrigin(origin, a))
        assertFalse(navigation.isCurrentOrigin(origin, SessionState("a")))
        assertFalse(MobileNavigation(HomePage.Chat, "other").isCurrentOrigin(origin, a))
        navigation.overlay = NavigationOverlay.Directory
        assertFalse(navigation.isCurrentOrigin(origin, a))
        navigation.overlay = null
        assertTrue(navigation.isCurrentOrigin(origin, a))
        a.readingPosition = ChatReadingPosition(emptyList(), 23)
        assertFalse(navigation.isCurrentOrigin(origin, a))
        val scrolled = navigation.captureOrigin(a)
        a.input = "edited"
        assertFalse(navigation.isCurrentOrigin(scrolled, a))
        val edited = navigation.captureOrigin(a)
        a.holdForAccessLoss()
        assertFalse(navigation.isCurrentOrigin(edited, a))
        assertEquals("edited", a.input)
    }

    @Test
    fun unreadDragIsSingleUseAndRequiresAllOriginalResultNoticeAndMarkerKeys() {
        var writes = 0
        val initial = UnreadSnapshot(setOf("a", "b"), setOf("pending"), setOf("manual"))
        for (remaining in listOf(
            initial.copy(results = setOf("b")),
            initial.copy(notices = emptySet()),
            initial.copy(marks = emptySet()),
        )) {
            val attempt =
                PendingRead(initial) {
                    writes++
                    true
                }
            assertFalse(attempt.finish(remaining))
            assertFalse(attempt.finish(initial))
        }
        assertEquals(0, writes)
        val current =
            PendingRead(initial) {
                writes++
                true
            }
        assertTrue(current.finish(initial.copy(results = setOf("a", "b", "new"))))
        assertFalse(current.finish(initial))
        assertEquals(1, writes)
    }

    @Test
    fun selectedConversationFiltersUseDraftPinAndRoomStateWithoutResurrectingArchivedRows() {
        fun row(key: String) =
            MessageFeedRow(
                item = SessionSidebarItem(key, key, null, false, 0, {}),
                summary = MessageSummary("", 0L, 0, MessageStatus.Idle),
                shelf = null,
            )

        val normal = row("active")
        val pinned = row("pinned").copy(shelf = SessionShelf.Pinned)
        val draft = row("draft").copy(local = SessionState("draft").also { it.input = "still local" })
        val group =
            row("group").copy(
                room = HostedGroupRoom("bot", "room", "name", emptyList(), true, 0L),
                item = row("group").item.copy(cloudPinned = true, hasLocalDraft = true),
            )
        val archived = group.copy(shelf = SessionShelf.Archived)
        val all = listOf(normal, pinned, draft, group, archived)
        assertEquals(all.dropLast(1), all.filter(ConversationFilter.Recent::includes))
        assertEquals(listOf(pinned, group), all.filter(ConversationFilter.Pinned::includes))
        assertEquals(listOf(draft, group), all.filter(ConversationFilter.Drafts::includes))
        assertEquals(listOf(group), all.filter(ConversationFilter.Groups::includes))
        assertEquals("still local", draft.local?.input)
    }

    @Test
    fun compactUsesChatFirstZeroBottomBarAndWideScreensShowMatteNavigationRail() {
        fun chrome(
            width: Float,
            height: Float,
            ime: Boolean = false,
            detail: Boolean = false,
            covered: Boolean = false,
        ) = workspaceChrome(width, height, ime, !detail, detail, covered)
        // Option A / D-02: Compact (< 600dp) is strictly Chat-First with NO bottom tab bar.
        assertEquals(WorkspaceChrome.Hidden, chrome(320f, 680f))
        assertEquals(WorkspaceChrome.Hidden, chrome(320f, 680f, detail = true))
        assertEquals(WorkspaceChrome.Hidden, chrome(390f, 460f, ime = true))
        assertEquals(WorkspaceChrome.Hidden, chrome(501f, 280f))
        // Medium/Expanded (>= 600dp) renders the pure matte navigation rail unless covered.
        assertEquals(WorkspaceChrome.Rail, chrome(600f, 480f, detail = true))
        assertEquals(WorkspaceChrome.Rail, chrome(840f, 580f))
        assertEquals(WorkspaceChrome.Hidden, chrome(840f, 580f, covered = true))
        assertFalse(supportsPersistentRecents(839, minimal = false, covered = false))
        assertTrue(supportsPersistentRecents(840, minimal = false, covered = false))
        assertFalse(supportsPersistentRecents(1024, minimal = true, covered = false))
        assertFalse(supportsPersistentRecents(1024, minimal = false, covered = true))
        assertFalse(canSplitDirectory(390f, 1f))
        assertTrue(canSplitDirectory(508f, 1.6f))
        assertFalse(canSplitDirectory(508f, 2f))
        assertTrue(canSplitDirectory(748f, 2f))
    }

    @Test
    fun activityRequiresAnAuthorizedCompleteReadBeforeAnEmptyStateIsTruthful() {
        val complete = SessionDirectory(stored = emptyList())

        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)

        fun problem(
            denied: Boolean = false,
            verified: Boolean = true,
            configured: Boolean = true,
            failed: Boolean = false,
            directory: SessionDirectory = complete,
        ) = activityReadProblem(denied, verified, configured, failed, directory, null, zhRes)

        assertNull(problem())
        assertTrue(problem(denied = true, failed = true)!!.contains("无权"))
        assertTrue(problem(verified = false)!!.contains("正在加载"))
        assertTrue(problem(configured = false)!!.contains("没有可用"))
        assertTrue(problem(failed = true)!!.contains("暂时无法"))
        assertTrue(problem(directory = SessionDirectory())!!.contains("正在加载"))
        assertTrue(problem(directory = complete.copy(error = "failure"))!!.contains("仍可查看"))
        assertTrue(problem(directory = complete.copy(failedProfiles = setOf("b")))!!.contains("部分"))
    }

    @Test
    fun directoryViewportPolicyHandlesNarrowDoubleTypeShortWindowsAndWideColumns() {
        val narrowPhone = resolveDirectoryViewportPolicy(320f, 680f, 1f)
        assertFalse(narrowPhone.splitColumns)
        assertFalse(narrowPhone.inlineHeader)
        assertTrue(narrowPhone.compactChrome)

        val narrowDouble = resolveDirectoryViewportPolicy(320f, 680f, 2f)
        assertFalse(narrowDouble.splitColumns)
        assertTrue(narrowDouble.inlineHeader)
        assertTrue(narrowDouble.compactChrome)

        val ultraShort = resolveDirectoryViewportPolicy(320f, 280f, 1f)
        assertFalse(ultraShort.splitColumns)
        assertTrue(ultraShort.inlineHeader)
        assertTrue(ultraShort.compactChrome)

        val mediumStandard = resolveDirectoryViewportPolicy(522f, 700f, 1f)
        assertTrue(mediumStandard.splitColumns)
        assertFalse(mediumStandard.inlineHeader)
        assertFalse(mediumStandard.compactChrome)

        val mediumDouble = resolveDirectoryViewportPolicy(508f, 480f, 2f)
        assertFalse(mediumDouble.splitColumns)
        assertTrue(mediumDouble.inlineHeader)
        assertTrue(mediumDouble.compactChrome)

        val expandedDouble = resolveDirectoryViewportPolicy(748f, 600f, 2f)
        assertTrue(expandedDouble.splitColumns)
        assertTrue(expandedDouble.inlineHeader)
        assertTrue(expandedDouble.compactChrome)

        assertEquals("计划与协作", workspaceActionPanelTitle(HomeTab.Activity))
        assertEquals("文件与工具", workspaceActionPanelTitle(HomeTab.Resources))
    }

    @Test
    fun activityEmptyStateWaitsForFullReadinessAndNeverOverridesRecentResults() {
        val emptyFeed = ActivityFeedSections(emptyList(), emptyList(), emptyList(), emptyList())
        assertTrue(shouldShowActivityEmptyState(readProblem = null, checkingProfiles = false, feed = emptyFeed))
        assertFalse(shouldShowActivityEmptyState(readProblem = "正在读取动态…", checkingProfiles = false, feed = emptyFeed))
        assertFalse(shouldShowActivityEmptyState(readProblem = null, checkingProfiles = true, feed = emptyFeed))

        val completed =
            TaskResult(
                source = ResultSource(ResultKind.Native, "rose", "s1", "t1", "周报"),
                occurred = 100L,
                label = "任务已完成",
                body = "已完成整理",
                unread = false,
            )
        val feedWithCompleted = buildActivityFeed(emptyList(), emptyList(), listOf(completed))
        assertFalse(shouldShowActivityEmptyState(readProblem = null, checkingProfiles = false, feed = feedWithCompleted))

        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        assertNull(resourcesReadProblem(denied = false, verified = true, configured = true, profileError = false, issue = null, zhRes))
        assertTrue(
            resourcesReadProblem(
                denied = true,
                verified = true,
                configured = true,
                profileError = false,
                issue = null,
                zhRes,
            )!!.contains("无权"),
        )
        assertTrue(
            resourcesReadProblem(
                denied = false,
                verified = false,
                configured = true,
                profileError = false,
                issue = null,
                resources = zhRes,
            )!!.contains("正在加载"),
        )
        assertTrue(
            resourcesReadProblem(
                denied = false,
                verified = true,
                configured = false,
                profileError = false,
                issue = null,
                resources = zhRes,
            )!!.contains("没有可用"),
        )
        assertTrue(
            resourcesReadProblem(
                denied = false,
                verified = true,
                configured = true,
                profileError = true,
                issue = null,
                resources = zhRes,
            )!!.contains("暂时无法"),
        )
    }

    @Test
    fun groupInboxWithPendingSendAndFallbackGenericRetainsBothWhenActionsAreNotLoadedYet() {
        val room = HostedGroupRoom("rose", "room-pending", "协作群", emptyList(), created = true, updatedAt = 10L, needsAction = true)
        val pendingSend = InboxItem(room.name, "消息待确认", "", InboxTarget.Group(room, pendingSend = true))
        val fallback = groupInboxItems(room, emptyList(), pendingDelivery = null).single()
        val feed = buildActivityFeed(listOf(pendingSend, fallback), emptyList(), emptyList())
        assertEquals(2, feed.actionNeeded.size)
        assertEquals(pendingSend, feed.actionNeeded.findExactTarget(pendingSend.target))
        assertEquals(fallback, feed.actionNeeded.findExactTarget(fallback.target))
        assertFalse(shouldShowActivityEmptyState(readProblem = null, checkingProfiles = false, feed = feed))
    }

    @Test
    fun catalogRoutesHaveAVisiblePlacementOutsideSearchAndEverySectionHasContent() {
        val outsideManagement =
            setOf(
                ParityRoute.CommandCenter,
                ParityRoute.Kanban,
                ParityRoute.RoutinesInbox,
                ParityRoute.LiveVoice,
                ParityRoute.WorkspaceFiles(),
                ParityRoute.GitReview,
                ParityRoute.Terminal,
                ParityRoute.BotScreen,
                ParityRoute.ForeignSessionImport,
                ParityRoute.TaskTemplates,
                ParityRoute.OnboardingReplay,
            )
        val routes = PARITY_ROUTE_CATALOG.map { it.route }
        assertEquals(routes.size, routes.toSet().size)
        assertEquals(outsideManagement, routes.filter { it.placement().group == null }.toSet())
        assertTrue(
            routes
                .map { TestXmlResources.getString(HermesLocale.ZH_CN, it.placement().titleRes) }
                .all { it.isNotBlank() },
        )
        assertEquals(ManagementGroup.entries.toSet(), routes.mapNotNull { it.placement().group }.toSet())
        assertEquals(
            setOf(
                ManagementGroup.ConversationArchive,
                ManagementGroup.VoiceAndLanguage,
                ManagementGroup.Assistants,
                ManagementGroup.Models,
                ManagementGroup.MemoryAndSkills,
                ManagementGroup.Channels,
                ManagementGroup.SystemAndData,
            ),
            ManagementGroup.entries.filter { it.isSubgroupPage }.toSet(),
        )
        assertEquals(
            setOf(
                ManagementGroup.ServersAndConnections,
                ManagementGroup.PhoneCapabilities,
                ManagementGroup.AppearanceAndReading,
                ManagementGroup.Usage,
            ),
            ManagementGroup.entries.filterNot { it.isSubgroupPage }.toSet(),
        )
        assertEquals(
            "使用指南",
            TestXmlResources.getString(HermesLocale.ZH_CN, ParityRoute.OnboardingReplay.placement().titleRes),
        )
        assertEquals(null, ParityRoute.OnboardingReplay.placement().group)
    }

    @Test
    fun onlyTheUnchangedManagementObjectOrFilterCanResumeFocus() {
        val navigation = MobileNavigation(HomePage.Messages, "server+account", generation = 7)
        val current = SessionState("a")
        val feed = navigation.captureOrigin(current)
        navigation.filter = ConversationFilter.Drafts
        assertFalse(navigation.isCurrentOrigin(feed, current))
        val drafts = navigation.captureOrigin(current)
        navigation.projectFilter = "project"
        assertFalse(navigation.isCurrentOrigin(drafts, current))
        navigation.selectTab(HomeTab.Management, "partner")
        val home = navigation.captureOrigin(current)
        navigation.managementPage.value = "bot"
        assertFalse(navigation.isCurrentOrigin(home, current))
        val saver = MobileNavigation.saver(navigation.owner, navigation.generation)
        val restored = requireNotNull(saver.restore(save(saver, navigation)))
        assertEquals("bot", restored.managementPage.value)
        assertFalse(restored.atRoot)
        assertEquals(HomeTab.Management, restored.tab)
        assertFalse(restored.isCurrentOrigin(home, current))
    }

    @Test
    fun graySurfacesChooseReadableIconsAndBodyInkEvenWithTheOppositeMode() {
        for (gray in 0..255) {
            val argb = 0xFF000000.toInt() or (gray * 0x010101)
            val surface = Color(argb)
            val appearance = resolveHermesWindowAppearance(WindowLightColorScheme.copy(surface = surface), isDark = gray >= 128)
            val icons = if (appearance.lightStatusBars) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            assertEquals(appearance.lightNavigationBars, appearance.lightStatusBars)
            assertTrue(contrastRatio(icons, argb) >= 4.5)
            assertTrue(contrastRatio(bestOnColor(argb), argb) >= 4.5)
            assertTrue(contrastRatio(ensureContrast(argb, argb), argb) >= 4.5)
            val corrected = ensureMinimumContrast(surface, surface)
            assertTrue(
                app.hermes.android.designsystem
                    .contrastRatio(corrected, surface) >= 4.5,
            )
        }
    }

    @Test
    fun hardwareNavigationNeverGuessesAnUnknownRecipientOrAdvancesPastAnEdge() {
        val source = SessionState("a")

        fun row(target: SessionState) =
            MessageFeedRow(
                item = SessionSidebarItem(target.key, "同名", null, false, 0, {}),
                summary = MessageSummary("", 0L, 0, MessageStatus.Idle),
                shelf = null,
                local = target,
            )
        val first = row(source)
        val second = row(SessionState("b"))
        val feed = listOf(first, row(SessionState("hidden")).copy(shelf = SessionShelf.Archived), second)
        assertEquals(second, feed.adjacentConversation(source, 1))
        assertEquals(first, feed.adjacentConversation(requireNotNull(second.local), -1))
        assertNull(feed.adjacentConversation(source, -1))
        assertNull(feed.adjacentConversation(SessionState("a"), 1))
        assertNull((feed + first).adjacentConversation(source, 1))
    }

    @Test
    fun composingNeverTurnsASendChordIntoStopDeleteOrRecord() {
        assertFalse(ComposerAction.Stop.isDraftSubmission)
        assertFalse(ComposerAction.Clear.isDraftSubmission)
        assertFalse(ComposerAction.Mic.isDraftSubmission)
        assertTrue(ComposerAction.Send.isDraftSubmission)
        assertTrue(ExternalShortcutAction.OpenWorkspaceFiles.requiresStandardMode)
        assertTrue(ExternalShortcutAction.OpenLiveVoice.requiresStandardMode)
        assertTrue(ExternalShortcutAction.PreviousConversation.requiresStandardMode)
        assertTrue(ExternalShortcutAction.SwitchBotIndex(1).requiresStandardMode)
        assertFalse(ExternalShortcutAction.NewChat.requiresStandardMode)
    }

    @Test
    fun metricsNeverRepeatTheModelPickerAndNeverInventValuesForMissingData() {
        val defaults = ChatStatusBarConfig()
        assertTrue(defaults.visibleItems().isEmpty())
        val config =
            defaults
                .toggleVisibility(ChatStatusBarMetric.MODEL)
                .toggleVisibility(ChatStatusBarMetric.CONTEXT_OCCUPANCY)
                .toggleVisibility(ChatStatusBarMetric.SESSION_COST)
        val initial = SessionLiveMetrics(model = "phone")
        assertTrue(config.liveItems(initial, modelPicker = true).isEmpty())
        assertEquals(listOf(ChatStatusBarMetric.MODEL), config.liveItems(initial, modelPicker = false))
        val measured = initial.copy(actualCostUsd = 0.0, contextUsedTokens = 30, contextWindowTokens = 100)
        val shown = config.liveItems(measured, modelPicker = true)
        assertTrue(ChatStatusBarMetric.SESSION_COST in shown)
        assertTrue(ChatStatusBarMetric.CONTEXT_OCCUPANCY in shown)
        assertFalse(ChatStatusBarMetric.GENERATION_SPEED in shown)
    }

    @Test
    fun splitDirectionsTrackTheFingerInBothReadingDirections() {
        assertEquals(-8f, splitResizeDelta(8f, horizontal = false, direction = LayoutDirection.Ltr), 0f)
        assertEquals(8f, splitResizeDelta(8f, horizontal = false, direction = LayoutDirection.Rtl), 0f)
        for (direction in LayoutDirection.entries) {
            assertEquals(8f, splitResizeDelta(8f, horizontal = true, direction = direction), 0f)
            val forward = if (direction == LayoutDirection.Ltr) -64f else 64f
            assertEquals(1, splitSwipeStep(forward, direction))
            assertEquals(-1, splitSwipeStep(-forward, direction))
        }
    }

    @Test
    fun splitDividerOccupiesRealSpaceAndCannotStealTheMinimumPaneWidth() {
        assertTrue(SPLIT_DIVIDER_DP >= 48f)
        assertTrue(SPLIT_SUMMARY_BAR_HEIGHT_DP >= 48f)
        assertEquals(WindowWidthTier.COMPACT, splitLayoutTier(600f, 1f))
        assertEquals(WindowWidthTier.MEDIUM, splitLayoutTier(608f, 1f))
        assertEquals(WindowWidthTier.COMPACT, splitLayoutTier(640f, 2f))
        assertEquals(WindowWidthTier.MEDIUM, splitLayoutTier(720f, 2f))
        assertEquals(WindowWidthTier.EXPANDED, splitLayoutTier(840f, 2f))
        for (scale in listOf(1f, 1.6f, 2f)) {
            val minimum = minimumSplitPaneWidth(scale)
            for (width in listOf(608f, 640f, 720f, 840f, 1024f)) {
                val tier = splitLayoutTier(width, scale)
                if (tier == WindowWidthTier.COMPACT) continue
                val available = width - SPLIT_DIVIDER_DP
                for (request in listOf(-1f, 0.4f, 1f)) {
                    val applied = clampSplitSecondaryRatio(request, tier, available, minimum)
                    assertTrue(applied * available >= minimum - 0.01f)
                    assertTrue((1f - applied) * available >= minimum - 0.01f)
                }
            }
        }
    }

    @Test
    fun aConfirmedShortcutValidatesBeforeTheModeSwitchRewritesTheReturnPath() {
        val navigation = MobileNavigation(HomePage.Chat, "user", 9)
        val session = SessionState("private")
        navigation.viaHistory = true
        val origin = navigation.captureOrigin(session)
        val events = mutableListOf<String>()
        val destination =
            StandardModeDestination(ExternalShortcutAction.SearchInConversation::shortcutTitle, session, origin) {
                assertEquals(HomePage.Messages, navigation.backTo)
                events.add("open")
            }
        assertTrue(navigation.isCurrentOrigin(origin, session))
        destination.continueOnce(navigation, session) {
            events.add("standard")
            navigation.viaHistory = false
            navigation.backTo = HomePage.Messages
        }
        assertFalse(navigation.isCurrentOrigin(origin, session))
        navigation.viaHistory = true
        navigation.backTo = null
        assertTrue(navigation.isCurrentOrigin(origin, session))
        destination.continueOnce(navigation, session) { error("Second confirmation") }
        assertEquals(listOf("standard", "open"), events)
    }

    @Test
    fun staleShortcutsCannotChangeModeOrReopenEvenIfTheOriginalScreenReturns() {
        val navigation = MobileNavigation(HomePage.Chat, "user", 9)
        val session = SessionState("private")
        val origin = navigation.captureOrigin(session)

        val searchLabel: (android.content.res.Resources) -> String = { res ->
            ExternalShortcutAction.SearchInConversation.shortcutTitle(res)
        }

        fun request() = StandardModeDestination(searchLabel, session, origin) { error("Stale operation") }

        val target = request()
        navigation.backTo = HomePage.Messages
        target.continueOnce(navigation, session) { error("Changed destination") }
        navigation.backTo = null
        target.continueOnce(navigation, session) { error("Replayed confirmation") }
        request().continueOnce(navigation, SessionState("private")) { error("Different instance") }
        request().continueOnce(MobileNavigation(HomePage.Chat, "user", 10), session) { error("Different grant") }
        session.holdForAccessLoss()
        request().continueOnce(navigation, session) { error("Access changed") }
    }

    @Test
    fun aNumberedShortcutNeverChangesModeForAMissingReorderedOrReplacedAssistant() {
        val navigation = MobileNavigation(HomePage.Chat, "user", 9)
        val session = SessionState("private")
        val origin = navigation.captureOrigin(session)
        val bot = TaskOwner("example", "user", 9, 1L, "writer", 3L, 4L to 0L)
        val action = ExternalShortcutAction.SwitchBotIndex(1)
        val order = listOf("reader", "writer")
        var roster = order
        var owner: TaskOwner? = bot

        fun available() = action.shortcutIssue(bot, roster, { owner }) { error("No transcript lookup") } == null

        fun pending() = StandardModeDestination(action::shortcutTitle, session, origin, ::available) { error("Unexpected switch") }

        assertTrue(available())
        val missing = ExternalShortcutAction.SwitchBotIndex(8)
        assertEquals(
            R.string.parity_start_unavailable,
            missing.shortcutIssue(null, roster, { error("No selected assistant") }) { error("No transcript lookup") },
        )
        val reordered = pending()
        roster = order.reversed()
        assertFalse(available())
        reordered.continueOnce(navigation, session) { error("Changed order") }
        roster = order
        reordered.continueOnce(navigation, session) { error("Old confirmation") }
        val replaced = pending()
        owner = bot.copy(grant = 4L)
        assertFalse(available())
        replaced.continueOnce(navigation, session) { error("Replaced owner") }
        owner = null
        assertFalse(available())
        owner = bot
        val events = mutableListOf<String>()
        val valid = StandardModeDestination(action::shortcutTitle, session, origin, ::available) { events += "open" }
        valid.continueOnce(navigation, session) { events += "switch" }
        assertEquals(listOf("switch", "open"), events)
    }

    @Test
    fun losingTheTranscriptBeforeShortcutConfirmationLeavesThePrivateLayoutInPlace() {
        val session = SessionState("reader")
        val navigation = MobileNavigation(HomePage.Chat, "user", 9)
        val origin = navigation.captureOrigin(session)
        val action = ExternalShortcutAction.SearchInConversation
        var readable = true
        val target = ConversationTranscriptTarget(session, null) { readable }

        fun issue() = action.shortcutIssue(null, emptyList(), { error("Not a numbered shortcut") }) { target.canOpen(session, null) }

        assertNull(issue())
        val request =
            StandardModeDestination(action::shortcutTitle, session, origin, { issue() == null }) { error("Unexpected reader") }
        readable = false
        assertEquals(R.string.parity_tools_unavailable, issue())
        request.continueOnce(navigation, session) { error("Mode changed after losing the transcript") }
        readable = true
        request.continueOnce(navigation, session) { error("Expired request was reused") }
        assertFalse(target.canOpen(session, TranscriptRequest(TranscriptTool.Share)))
        assertFalse(target.canOpen(SessionState(session.key), null))
        assertTrue(target.canOpen(session, null))
        assertNull(
            ExternalShortcutAction.OpenCommandPalette.shortcutIssue(null, emptyList(), { error("No bot needed") }) {
                error("No transcript needed")
            },
        )
    }

    @Test
    fun directoryTabSelectionWaitsForTheEditorAndIgnoresCallbacksFromAnExpiredDestination() {
        val navigation = MobileNavigation(HomePage.Chat, "user", 9)
        val schedule = ScheduleNavigation()
        var saving = true
        val detach = schedule.attach(true, ScheduleNavigation.Destination({ !saving }, { false }))
        navigation.selectTab(HomeTab.Management, "alpha")
        navigation.managementPage.value = "servers"
        navigation.overlay = NavigationOverlay.Directory

        fun choose(tab: HomeTab) {
            assertEquals(NavigationOverlay.Directory, navigation.overlay)
            if (schedule.canLeaveWorkspace() && schedule.canLeavePane()) navigation.selectTab(tab, "alpha")
        }
        for (tab in HomeTab.entries) {
            assertFalse(navigation.openDirectoryTab(tab, "user", 9, ::choose))
            assertEquals(NavigationOverlay.Directory, navigation.overlay)
            assertEquals("servers", navigation.managementPage.value)
            assertFalse(navigation.openDirectoryTab(tab, "other", 9) { error("Wrong account") })
            assertFalse(navigation.openDirectoryTab(tab, "user", 10) { error("Wrong generation") })
        }
        saving = false
        for (tab in HomeTab.entries) {
            navigation.overlay = NavigationOverlay.Directory
            assertTrue(navigation.openDirectoryTab(tab, "user", 9, ::choose))
            assertNull(navigation.overlay)
            assertEquals(tab, navigation.tab)
            assertFalse(navigation.openDirectoryTab(tab, "user", 9) { error("Already delivered") })
        }
        navigation.overlay = NavigationOverlay.Shortcuts
        assertFalse(navigation.openDirectoryTab(HomeTab.Activity, "user", 9) { error("Help is read-only") })
        assertEquals(NavigationOverlay.Shortcuts, navigation.overlay)
        detach()
    }

    @Test
    fun pendingStandardConfirmsOnceCancelsClearsRefusesSessionChangeAndIsNotSaved() {
        val navigation = MobileNavigation(HomePage.Chat, "user", 9)
        val saver = MobileNavigation.saver("user", 9)
        val session = SessionState("private")
        val other = SessionState("other")
        var switches = 0
        var opens = 0

        navigation.requestStandardMode(
            label = { "search" },
            source = session,
            open = { opens++ },
        )
        val first = requireNotNull(navigation.pendingStandard)
        assertNull(saver.restore(save(saver, navigation))?.pendingStandard)

        navigation.requestStandardMode(
            label = { "other" },
            source = session,
            open = { error("Replaced request must not open") },
        )
        assertFalse(navigation.cancelPendingStandard(first))
        assertNull(navigation.takePendingStandard(first))
        val second = requireNotNull(navigation.pendingStandard)
        assertTrue(navigation.cancelPendingStandard(second))
        assertNull(navigation.pendingStandard)
        assertFalse(navigation.cancelPendingStandard(second))

        navigation.requestStandardMode(
            label = { "confirm" },
            source = session,
            open = { opens++ },
        )
        val confirmable = requireNotNull(navigation.pendingStandard)
        val taken = requireNotNull(navigation.takePendingStandard(confirmable))
        assertNull(navigation.pendingStandard)
        assertNull(navigation.takePendingStandard(confirmable))
        taken.continueOnce(navigation, session) { switches++ }
        taken.continueOnce(navigation, session) { error("Must not confirm twice") }
        assertEquals(1, switches)
        assertEquals(1, opens)

        navigation.requestStandardMode(
            label = { "wrong-session" },
            source = session,
            open = { error("Must not open for another session") },
        )
        val mismatched = requireNotNull(navigation.takePendingStandard(requireNotNull(navigation.pendingStandard)))
        mismatched.continueOnce(navigation, other) { error("Must not switch for another session") }

        navigation.requestStandardMode(
            label = { "cleared" },
            source = session,
            open = { error("Must not open after clear") },
        )
        navigation.clearPendingStandard()
        assertNull(navigation.pendingStandard)
    }

    @Test
    fun requestedProjectConsumesOnlyMatchingInstanceAndIsNotSaved() {
        val navigation = MobileNavigation(HomePage.Messages, "user", 9)
        val saver = MobileNavigation.saver("user", 9)
        val owner = TaskOwner("https://host.example", "acct", 9, 1L, "alpha", 10L, 1L to 2L)
        val listingA = ProjectListing(MobileProject("alpha", "p1", "A", false, "", emptyList()))
        val listingB = ProjectListing(MobileProject("alpha", "p2", "B", false, "", emptyList()))
        val reqA = DirectedProject(owner, listingA)
        val reqB = DirectedProject(owner, listingB)

        navigation.requestProject(reqA)
        assertSame(reqA, navigation.requestedProject)
        assertNull(saver.restore(save(saver, navigation))?.requestedProject)
        assertFalse(navigation.consumeRequestedProject(reqB))
        assertSame(reqA, navigation.requestedProject)
        assertTrue(navigation.consumeRequestedProject(reqA))
        assertNull(navigation.requestedProject)
        assertFalse(navigation.consumeRequestedProject(reqA))
    }

    @Test
    fun adjacentRequestConsumesOnceClearsOnNavigationAndIsNotSaved() {
        val navigation = MobileNavigation(HomePage.Chat, "user", 9)
        val saver = MobileNavigation.saver("user", 9)
        val session = SessionState("s1")

        navigation.requestAdjacent(session, 1)
        assertNull(saver.restore(save(saver, navigation))?.adjacentRequest)
        val taken = requireNotNull(navigation.consumeAdjacent())
        assertEquals(1, taken.second)
        assertTrue(navigation.isCurrentOrigin(taken.first, session))
        assertNull(navigation.consumeAdjacent())

        navigation.requestAdjacent(session, -1)
        navigation.selectTab(HomeTab.Activity, "alpha")
        assertNull(navigation.adjacentRequest)

        navigation.requestAdjacent(session, 1)
        navigation.openProjects()
        assertNull(navigation.adjacentRequest)

        navigation.requestAdjacent(session, 1)
        navigation.backFromChat()
        assertNull(navigation.adjacentRequest)

        navigation.requestAdjacent(session, -1)
        navigation.clearAdjacent()
        assertNull(navigation.adjacentRequest)
    }

    @Test
    fun openProjectsClearsSearchOriginOnlyWhenLeavingSearchAndHonorsDetachIdentity() {
        val navigation = MobileNavigation(HomePage.Messages, "user", 9)
        var clears = 0
        var newerClears = 0
        val detachOld = navigation.bindSearchOriginClearer { clears++ }

        navigation.openProjects()
        assertEquals(0, clears)

        navigation.page = HomePage.Search
        navigation.openProjects()
        assertEquals(1, clears)

        val detachNew = navigation.bindSearchOriginClearer { newerClears++ }
        detachOld()
        navigation.page = HomePage.Search
        navigation.openProjects()
        assertEquals(1, clears)
        assertEquals(1, newerClears)

        detachNew()
        navigation.page = HomePage.Search
        navigation.openProjects()
        assertEquals(1, newerClears)
    }
}
