package app.hermes.android

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.LocalHermesReducedMotion
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class WorkspaceNavigationDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Composable
    private fun Compact(content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
            HermesTheme(HermesThemePackSpec()) {
                CompositionLocalProvider(LocalHermesReducedMotion provides true) {
                    Box(Modifier.width(320.dp)) { content() }
                }
            }
        }
    }

    @Test
    fun compactDetailHasVisibleSenderSearchAndOverflowEvenWithDoubleType() {
        val actions = mutableListOf<String>()
        var execution by mutableStateOf<SessionDisplayStatus?>(SessionDisplayStatus.NeedsConfirmation)
        ui.setContent {
            Compact {
                Column {
                    TopBar(
                        title = "对话标题很长但收件人一直可见",
                        instance = "家庭电脑",
                        onOpenSidebar = { actions.add("drawer") },
                        onSearch = { actions.add("search") },
                        onBackToMessages = null,
                        minimal = false,
                        splitOpen = false,
                        onToggleSplit = null,
                        compactHeight = false,
                        botLabel = "伙伴",
                        execution = execution,
                        botIdentity = null,
                    ) {
                        HermesIconButton(AppIconName.More, "更多会话操作", { actions.add("more") })
                    }
                    SidebarWorkbenchStrip(
                        destinations =
                            DrawerDestinations(
                                total = UnreadSnapshot(),
                                rows = emptyMap(),
                                prepareMark = { null },
                                select = { actions.add(it.name) },
                                onOpenSchedule = { actions.add("Schedule") },
                                onOpenKanban = { actions.add("Kanban") },
                            ),
                        onClose = {},
                    )
                }
            }
        }
        ui.onNodeWithTag("chat-bot-label", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithTag("chat-instance", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("待确认", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithContentDescription("最近对话和栏目").performClick()
        ui.onNodeWithText("对话标题很长但收件人一直可见", useUnmergedTree = true).performTouchInput { click() }
        // Dead-end details dialog was removed (#137): inert title stays non-interactive when onRenameTitle == null.
        ui.onNodeWithText("伙伴　伙伴").assertDoesNotExist()
        ui.onNodeWithTag("topbar-inline-rename").assertDoesNotExist()
        ui.onNodeWithTag("chat-search").assertIsDisplayed().performClick()
        ui.onNodeWithContentDescription("更多会话操作").assertIsDisplayed().performClick()
        for (tag in listOf("drawer-Activity", "drawer-Resources", "drawer-Schedule", "drawer-Kanban")) {
            ui.onNodeWithTag(tag).assertIsDisplayed().performClick()
        }
        ui.runOnIdle {
            assertEquals(listOf("drawer", "search", "more", "Activity", "Resources", "Schedule", "Kanban"), actions)
            execution = SessionDisplayStatus.ReadOnly
        }
        ui.onNodeWithTag("chat-execution-state", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun everyManagementObjectCanBeOpenedByTouchWithoutUsingSearch() {
        val pages = mutableSetOf<ParityRoute>()
        val locals = mutableSetOf<String>()
        ui.setContent {
            Compact {
                ManagementOverview(
                    server = "本机",
                    profile = "测试伙伴",
                    mode = UsageMode.Standard,
                    scroll = rememberScrollState(),
                    showCapabilities = true,
                    showStorage = true,
                    showUsage = true,
                    changeMode = true,
                    status = {},
                    onOpenLocal = { locals.add(it) },
                    onBack = {},
                    onOpenArchive = {},
                    onSearch = {},
                    onOpenModule = { pages.add(it) },
                )
            }
        }
        val placements = PARITY_ROUTE_CATALOG.map { it.route }.filter { it.placement().group != null }
        // Home screen protects the inline phone-control switch from self-control.
        ui.runOnIdle { assertTrue(SelfAppControlGuard.isProtected) }
        // Direct 1-tap items on Settings Home (Hero -> "servers", plus PhoneCapabilities/AppearanceAndReading/Usage)
        ui
            .onNodeWithTag("manage-ServersAndConnections")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        ui
            .onNodeWithTag("manage-PhoneCapabilities")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        ui
            .onNodeWithTag("manage-AppearanceAndReading")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        ui
            .onNodeWithTag("manage-Usage")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        ui.onNodeWithTag("inline-phone-control-switch").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("manage-search-bar").assertIsDisplayed()
        // Visit all groups regardless of the device's current menu layout.
        val behindAdvanced =
            ManagementGroup.entries.filter { group ->
                group.isSubgroupPage && ui.onAllNodes(hasTestTag("manage-${group.name}")).fetchSemanticsNodes().isEmpty()
            }
        for (group in ManagementGroup.entries.filter { it.isSubgroupPage }) {
            ui
                .onNodeWithTag(if (group in behindAdvanced) "advanced-settings" else "manage-${group.name}")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            ui.runOnIdle { assertTrue(!SelfAppControlGuard.isProtected) }
            for (route in placements.filter { it.placement().group == group }) {
                val title =
                    androidx.test.platform.app.InstrumentationRegistry
                        .getInstrumentation()
                        .targetContext
                        .forHermesLocale(HermesLocale.ZH_CN)
                        .getString(route.placement().titleRes)
                ui
                    .onNodeWithText(title)
                    .performScrollTo()
                    .assertIsDisplayed()
                    .performClick()
            }
            ui
                .onNodeWithContentDescription(
                    androidx.test.platform.app.InstrumentationRegistry
                        .getInstrumentation()
                        .targetContext
                        .forHermesLocale(HermesLocale.ZH_CN)
                        .getString(R.string.parity_top_back),
                ).performClick()
            ui.runOnIdle { assertTrue(SelfAppControlGuard.isProtected) }
        }
        val subgroupRoutes = placements.filter { it.placement().group?.isSubgroupPage == true }.toSet()
        val expectedDirect =
            setOf(
                ParityRoute.MobileGrants,
                ParityRoute.ThemeGallery,
                ParityRoute.Analytics,
            )
        ui.runOnIdle {
            assertEquals(subgroupRoutes + expectedDirect, pages)
            assertTrue("servers" in locals)
        }
    }

    @Test
    fun contextualToolsPreserveTheRecipientAndHideUnavailableEditingActions() {
        val selected = mutableListOf<ParityChatOverlay>()
        var editable by mutableStateOf(false)
        val session = SessionState("private")
        ui.setContent {
            Compact {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ConversationTools(
                        profile = "partner-a",
                        review = ChatReview(session, { true }, { true }, { editable }, { true }),
                        editable = editable,
                        canUseQueue = editable,
                        openOverlay = { selected.add(it) },
                        openPage = {},
                    )
                }
            }
        }
        ui.onNodeWithText("回看对话").performScrollTo().performClick()
        ui.onNodeWithText("输入历史").assertDoesNotExist()
        ui.onNodeWithText("本次对话的成果").assertExists()
        ui.onNodeWithText("时间线").performScrollTo().performClick()
        ui.onNodeWithText("输入与执行").performScrollTo().performClick()
        ui.onNodeWithText("发送队列").assertDoesNotExist()
        ui.onNodeWithText("粘贴与媒体").assertDoesNotExist()
        ui.runOnIdle { editable = true }
        ui.onNodeWithText("发送队列").performScrollTo().performClick()
        ui.onNodeWithText("整理对话").performScrollTo().performClick()
        ui.onNodeWithText("伙伴快捷操作").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(
                listOf(ParityChatOverlay.Timeline, ParityChatOverlay.QueueAndStop, ParityChatOverlay.AgentQuickPanel("partner-a")),
                selected,
            )
        }
    }

    @Test
    fun resizingARealTwoPaneLayoutRetainsTheSameDetailComposition() {
        var wide by mutableStateOf(true)
        var attached = 0
        ui.setContent {
            HermesTheme {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    // Change the measured pixel constraints at a fixed density, just like a multi-window resize.
                    val density = LocalDensity.current.density * maxWidth.value / 750f
                    CompositionLocalProvider(LocalDensity provides Density(density, 1f)) {
                        Box(Modifier.width(if (wide) 750.dp else 320.dp)) {
                            ConversationPanes(recentList = { Text("最近对话") }) {
                                val instance = remember { ++attached }
                                Text("正文 $instance", Modifier.testTag("same-editor"))
                            }
                        }
                    }
                }
            }
        }
        ui.onNodeWithTag("persistent-recents").assertIsDisplayed()
        ui.onNodeWithTag("same-editor").assertIsDisplayed()
        ui.runOnIdle { wide = false }
        ui.onNodeWithTag("persistent-recents").assertDoesNotExist()
        ui.onNodeWithText("正文 1").assertIsDisplayed()
        ui.runOnIdle { wide = true }
        ui.onNodeWithTag("persistent-recents").assertIsDisplayed()
        ui.runOnIdle { assertTrue(attached == 1) }
    }

    @Test
    fun doubleTypeWithAStopButtonDoesNotRouteModelSelectionToAttachment() {
        val actions = mutableListOf<String>()
        ui.setContent {
            Compact {
                Box(Modifier.width(280.dp)) {
                    ComposerInputRows(
                        inline = false,
                        editor = { Text("当前草稿") },
                        leading = { HermesIconButton(AppIconName.Attach, "附件", { actions.add("attach") }) },
                        trailing = {
                            Box(Modifier.size(48.dp))
                            Box(Modifier.size(48.dp))
                        },
                        choices = {
                            SessionChoiceBar(
                                controls =
                                    SessionChoiceControls(
                                        state =
                                            SessionParameterState(
                                                visible = true,
                                                provider = "bot",
                                                model = "sample",
                                                canSwitchModel = true,
                                                reasoningEffort = "medium",
                                                canSwitchReasoning = true,
                                                supportedReasoningEfforts = listOf("medium"),
                                            ),
                                        menu = null,
                                        catalog = null,
                                        summary = SessionContextSummary(5L, 10L, 50),
                                        busy = false,
                                        open = { actions.add(it.name) },
                                        dismiss = {},
                                        selectModel = { _, _ -> },
                                        selectEffort = {},
                                    ),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        },
                    )
                }
            }
        }
        ui
            .onNodeWithTag("session-model")
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .performTouchInput { click() }
        ui.runOnIdle { assertEquals(listOf(SessionMenu.Models.name), actions) }
        ui.onNodeWithContentDescription("附件").performTouchInput { click() }
        ui.runOnIdle { assertEquals(listOf(SessionMenu.Models.name, "attach"), actions) }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun hardwareSendRequiresCurrentDraftFocusAndIgnoresKeyRepeat() {
        val submitted = mutableListOf<String>()
        val current = SessionState("editor").apply { input = "当前草稿" }
        var allowed by mutableStateOf(false)
        ui.setContent {
            Compact {
                ChatComposer(
                    p = LocalPalette.current,
                    session = current,
                    queue = current.queue,
                    actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {}),
                    runningInput = RunningInput.Queue,
                    onSend = { submitted.add(it) },
                    onStop = { error("发送快捷键不能停止任务") },
                    keyboardSubmissionAllowed = { allowed },
                )
            }
        }
        val input = ui.onNodeWithTag("composer-text")
        input.performClick()
        input.performKeyInput {
            keyDown(Key.CtrlLeft)
            keyDown(Key.Enter)
            keyUp(Key.Enter)
            keyUp(Key.CtrlLeft)
        }
        ui.runOnIdle {
            assertTrue(submitted.isEmpty())
            assertEquals("当前草稿", current.input)
            allowed = true
        }
        input.performKeyInput {
            keyDown(Key.CtrlLeft)
            keyDown(Key.Enter)
            advanceEventTime(900)
            keyUp(Key.Enter)
            keyUp(Key.CtrlLeft)
        }
        ui.runOnIdle { assertEquals(listOf("当前草稿"), submitted) }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun splitDividerMirrorsTouchAndKeyboardAndKeepsEachPaneOutsideItsHitRegion() {
        var direction by mutableStateOf(LayoutDirection.Ltr)
        var ratio by mutableFloatStateOf(SPLIT_DEFAULT_RATIO)
        var selected by mutableStateOf(SplitSecondaryPane.KANBAN)
        val available = setOf(SplitSecondaryPane.KANBAN, SplitSecondaryPane.LIBRARY, SplitSecondaryPane.ANALYTICS)
        var dividerMin = 0f
        var doubleTapTimeout = 0L
        ui.setContent {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val density = Density(constraints.maxWidth / 1000f, 1.6f)
                dividerMin = 48f * density.density
                doubleTapTimeout = LocalViewConfiguration.current.doubleTapTimeoutMillis
                CompositionLocalProvider(LocalLayoutDirection provides direction, LocalDensity provides density) {
                    HermesTheme(HermesThemePackSpec()) {
                        SplitWorkspaceLayout(
                            activePane = selected,
                            availablePanes = available,
                            secondaryRatio = ratio,
                            onSelectPane = { selected = it },
                            onRatioChange = { ratio = it },
                            onCloseSplit = {},
                            primaryContent = { Box(Modifier.fillMaxSize().testTag("split-primary")) },
                            secondaryContent = { Box(Modifier.fillMaxSize()) },
                        )
                    }
                }
            }
        }
        val handle = ui.onNodeWithTag("split-divider")
        val pane = ui.onNodeWithTag("split-secondary")
        for (rtl in listOf(false, true)) {
            ui.runOnIdle {
                direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
                ratio = SPLIT_DEFAULT_RATIO
                selected = SplitSecondaryPane.KANBAN
            }
            val hit = handle.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val first = ui.onNodeWithTag("split-primary").fetchSemanticsNode().boundsInRoot
            val second = pane.fetchSemanticsNode().boundsInRoot
            assertTrue(hit.width >= dividerMin - 1f)
            assertTrue(
                if (rtl) second.right <= hit.left && first.left >= hit.right else first.right <= hit.left && second.left >= hit.right,
            )
            handle.performSemanticsAction(SemanticsActions.RequestFocus)
            val grow = if (rtl) Key.DirectionRight else Key.DirectionLeft
            handle.performKeyInput {
                keyDown(grow)
                keyUp(grow)
            }
            ui.runOnIdle { assertEquals(0.45f, ratio, 0.001f) }
            handle.performSemanticsAction(SemanticsActions.SetProgress) { it(0.5f) }
            ui.runOnIdle { assertEquals(0.5f, ratio, 0.001f) }
            handle.performSemanticsAction(SemanticsActions.OnClick)
            ui.waitForIdle()
            ui.onNodeWithText("缩小副窗").performScrollTo().performClick()
            ui.runOnIdle { assertEquals(0.45f, ratio, 0.001f) }
            ui.onNodeWithText("恢复默认比例").performScrollTo().performClick()
            ui.onNodeWithText("完成").performClick()
            ui.runOnIdle { assertEquals(SPLIT_DEFAULT_RATIO, ratio, 0f) }
            handle.performTouchInput {
                swipe(center, center + Offset(if (rtl) width * 1.6f else -width * 1.6f, 0f))
            }
            ui.runOnIdle { assertTrue(ratio > SPLIT_DEFAULT_RATIO) }
            pane.performTouchInput {
                val offset = Offset(if (rtl) width * 0.25f else -width * 0.25f, 0f)
                swipe(center - offset, center + offset)
            }
            ui.runOnIdle { assertEquals(SplitSecondaryPane.LIBRARY, selected) }
        }
    }

    private class DirectoryFixture : AutoCloseable {
        private val origin = "https://127.0.0.1/".toHttpUrl()
        private val transport = OkHttpClient.Builder().addInterceptor { error("Unexpected network call") }.build()
        private val credentials = NativeCredentials("synthetic", "fixture", 4_000_000_000L, UUID.randomUUID().toString())
        val api =
            Api(
                origin,
                transport,
                HermesNativeAuth(
                    origin,
                    transport,
                    object : NativeCredentialStore {
                        override fun read() = credentials

                        override fun write(credentials: NativeCredentials?) = error("Unexpected sign-in")
                    },
                ),
            )
        val profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("Unexpected profile request") },
                loadDirectory = { NativeProfileDirectory("rose", listOf("rose", "dawn")) },
            )
        val bots = listOf(SidebarBotFilterOption("rose", "Rose"), SidebarBotFilterOption("dawn", "Dawn"))

        init {
            runBlocking { profiles.refreshDirectory() }
        }

        fun artifact(
            index: Int,
            title: String,
            kept: Boolean,
            timestampMs: Long,
            sessionTitle: String,
            profile: String = "rose",
        ): SafeLibraryArtifact {
            val path = "/work/item-$index.txt"
            val receipt = """{"resolved_path":"$path","files_modified":["$path"],"bytes_written":6}"""
            val tool = Part.Tool("call-$index", "write_file", "completed", "", receipt, 1L, false, serverMessageId = index.toLong())
            return requireNotNull(ServerDelivery.from(tool)?.artifact(profile, "s-$index", sessionTitle, timestampMs))
                .copy(title = title, kept = kept)
        }

        override fun close() {
            profiles.close()
            api.deactivate()
            transport.dispatcher.executorService.shutdown()
            transport.connectionPool.evictAll()
        }
    }

    @Test
    fun narrowDoubleTypeShortActivityLongListOpensTaskDetailAndActionPanelWithBack() {
        DirectoryFixture().use { fixture ->
            val openedRuns = mutableListOf<String>()
            val openedResults = mutableListOf<String>()
            val openedModules = mutableListOf<ParityRoute>()
            val openedSchedules = mutableListOf<String>()
            var workspaceBacks = 0
            lateinit var dispatcher: OnBackPressedDispatcher
            val running =
                listOf(
                    MessageFeedRow(
                        item = SessionSidebarItem("run-1", "部署核查", "运行中", false, 0L, {}, profileName = "rose"),
                        summary = MessageSummary("正在校验发布清单", 0L, 0, MessageStatus.Idle),
                        shelf = null,
                        local =
                            SessionState("run-1").apply {
                                botProfile = "rose"
                                title = "部署核查"
                            },
                    ),
                )
            val results =
                listOf(
                    TaskResult(
                        source = ResultSource(ResultKind.Native, "rose", "s-fail", "task-fail", "构建任务"),
                        occurred = 1_700_000_200_000L,
                        label = "任务失败",
                        body = "编译超时，请核对日志",
                        failed = true,
                    ),
                ) +
                    (1..16).map { index ->
                        TaskResult(
                            source = ResultSource(ResultKind.Native, "rose", "s-done-$index", "task-$index", "完成任务 $index"),
                            occurred = 1_700_000_000_000L + (20 - index) * 1_000L,
                            label = "任务已完成",
                            body = "第 $index 项处理结果",
                            unread = index == 1,
                        )
                    }
            ui.setContent {
                dispatcher = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                    HermesTheme(HermesThemePackSpec(), darkTheme = true) {
                        CompositionLocalProvider(LocalHermesReducedMotion provides true) {
                            Box(Modifier.size(320.dp, 280.dp).consumeWindowInsets(WindowInsets.systemBars)) {
                                WorkspaceDirectory(
                                    tab = HomeTab.Activity,
                                    instance = "本机",
                                    services = fixture.api.services,
                                    profiles = fixture.profiles,
                                    directory = SessionDirectory(stored = emptyList()),
                                    inbox = emptyList(),
                                    running = running,
                                    results = results,
                                    deliveries = 3,
                                    artifacts = emptyList(),
                                    bots = fixture.bots,
                                    onSearch = {},
                                    onOpenModule = { openedModules.add(it) },
                                    onOpenResult = { openedResults.add(it.source.title) },
                                    onOpenPrompt = {},
                                    onOpenRun = { openedRuns.add(it.key) },
                                    onOpenSchedule = { openedSchedules.add(it) },
                                    onOpenLibrary = {},
                                    onOpenProjects = {},
                                    checkingProfiles = false,
                                    onRetryDirectory = {},
                                    onBack = { workspaceBacks++ },
                                )
                            }
                        }
                    }
                }
            }

            ui.onNodeWithTag("directory-tools").assertDoesNotExist()
            ui.onNodeWithTag("activity-idle").assertDoesNotExist()
            ui.onNodeWithText("查看进度").assertDoesNotExist()
            ui.onNodeWithTag("workspace-action-trigger").assertIsDisplayed()

            ui.onNodeWithTag("directory-Activity").performScrollToNode(hasText("部署核查"))
            ui.onNodeWithText("部署核查").assertIsDisplayed().performClick()
            ui.runOnIdle { assertEquals(listOf("run-1"), openedRuns) }

            ui.onNodeWithTag("directory-Activity").performScrollToNode(hasText("完成任务 16"))
            ui.onNodeWithText("完成任务 16").assertIsDisplayed().performClick()
            ui.runOnIdle { assertEquals(listOf("完成任务 16"), openedResults) }

            ui.onNodeWithTag("workspace-action-trigger").assertIsDisplayed().performClick()
            ui.onNodeWithTag("workspace-action-panel").assertIsDisplayed()
            ui.runOnIdle { dispatcher.onBackPressed() }
            ui.waitForIdle()
            ui.onNodeWithTag("workspace-action-panel").assertDoesNotExist()
            ui.runOnIdle { assertEquals(0, workspaceBacks) }

            ui.onNodeWithTag("workspace-action-trigger").performClick()
            ui.onNodeWithTag("workspace-action-close").assertIsDisplayed().performClick()
            ui.onNodeWithTag("workspace-action-panel").assertDoesNotExist()

            ui.onNodeWithTag("workspace-action-trigger").performClick()
            ui.onNodeWithTag("workspace-action-list").performScrollToNode(hasTestTag("activity-command-center"))
            ui.onNodeWithTag("activity-command-center").assertIsDisplayed().performClick()
            ui.onNodeWithTag("workspace-action-panel").assertDoesNotExist()
            ui.runOnIdle { assertEquals(listOf(ParityRoute.CommandCenter), openedModules) }

            ui.onNodeWithTag("workspace-action-trigger").performClick()
            ui.onNodeWithTag("workspace-action-list").performScrollToNode(hasTestTag("activity-schedule"))
            ui.onNodeWithTag("activity-schedule").assertIsDisplayed().performClick()
            ui.onNodeWithTag("workspace-action-list").performScrollToNode(hasTestTag("activity-schedule-bot-dawn"))
            ui.onNodeWithTag("activity-schedule-bot-dawn").assertIsDisplayed().performClick()
            ui.onNodeWithTag("workspace-action-panel").assertDoesNotExist()
            ui.runOnIdle { assertEquals(listOf("dawn"), openedSchedules) }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun narrowDoubleTypeResourcesSeparatesStarredRecentAndReachesAllTools() {
        DirectoryFixture().use { fixture ->
            val openedArtifacts = mutableListOf<String?>()
            val openedModules = mutableListOf<ParityRoute>()
            val oldStarred =
                (1..6).map { index ->
                    fixture.artifact(
                        index = index,
                        title = "旧收藏规范 $index",
                        kept = true,
                        timestampMs = 1_690_000_000_000L + index * 1_000L,
                        sessionTitle = "历史归档 $index",
                        profile = "rose",
                    )
                }
            val latestNew =
                listOf(
                    fixture.artifact(
                        index = 20,
                        title = "最新发版报告",
                        kept = false,
                        timestampMs = 1_700_000_900_000L,
                        sessionTitle = "新版本校验",
                        profile = "rose",
                    ),
                    fixture.artifact(
                        index = 21,
                        title = "接口日志分析",
                        kept = false,
                        timestampMs = 1_700_000_800_000L,
                        sessionTitle = "联调排查",
                        profile = "dawn",
                    ),
                ) +
                    (22..29).map { index ->
                        fixture.artifact(
                            index = index,
                            title = "整理文档 $index",
                            kept = false,
                            timestampMs = 1_700_000_700_000L - index * 1_000L,
                            sessionTitle = "日常协作 $index",
                            profile = "rose",
                        )
                    }
            val artifacts = oldStarred + latestNew + listOf(oldStarred.first().copy(kept = false))
            val feedCheck = buildResourcesFeed(artifacts)
            assertEquals(16, feedCheck.totalCount)
            assertEquals(6, feedCheck.starred.size)
            assertEquals(latestNew.first().id, feedCheck.latestId)
            assertEquals(
                feedCheck.allByRecency.size,
                feedCheck.allByRecency
                    .map { it.id }
                    .toSet()
                    .size,
            )
            val metaCheck = formatArtifactMeta(latestNew[1], mapOf("rose" to "Rose", "dawn" to "Dawn"))
            assertEquals(latestNew[1].kind.label, metaCheck.typeLabel)
            assertTrue(!metaCheck.timeLabel.isNullOrBlank())
            assertEquals("Dawn · 联调排查", metaCheck.sourceLabel)

            ui.setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                    HermesTheme(HermesThemePackSpec(), darkTheme = true) {
                        CompositionLocalProvider(LocalHermesReducedMotion provides true) {
                            Box(Modifier.size(320.dp, 460.dp).consumeWindowInsets(WindowInsets.systemBars)) {
                                WorkspaceDirectory(
                                    tab = HomeTab.Resources,
                                    instance = "本机",
                                    services = fixture.api.services,
                                    profiles = fixture.profiles,
                                    directory = SessionDirectory(stored = emptyList()),
                                    inbox = emptyList(),
                                    running = emptyList(),
                                    results = emptyList(),
                                    deliveries = 0,
                                    artifacts = artifacts,
                                    bots = fixture.bots,
                                    onSearch = {},
                                    onOpenModule = { openedModules.add(it) },
                                    onOpenResult = {},
                                    onOpenPrompt = {},
                                    onOpenRun = {},
                                    onOpenSchedule = {},
                                    onOpenLibrary = { openedArtifacts.add(it?.title) },
                                    onOpenProjects = {},
                                    checkingProfiles = false,
                                    onRetryDirectory = {},
                                    onBack = {},
                                )
                            }
                        }
                    }
                }
            }

            ui.onNodeWithTag("directory-tools").assertDoesNotExist()
            ui.onNodeWithTag("directory-Resources").performScrollToNode(hasTestTag("resources-library"))
            ui.onNodeWithTag("resources-library").assertIsDisplayed().performClick()
            ui.onNodeWithTag("directory-Resources").performScrollToNode(hasTestTag("resource-latest"))
            ui.onNodeWithTag("resource-latest").assertIsDisplayed().assertTextContains("最新发版报告", substring = true)
            ui.onNodeWithText("Rose · 新版本校验").assertIsDisplayed()
            assertEquals(1, ui.onAllNodesWithText("最新发版报告").fetchSemanticsNodes().size)

            ui.onNodeWithTag("directory-Resources").performScrollToNode(hasText("接口日志分析"))
            ui.onNodeWithText("接口日志分析").assertIsDisplayed()
            ui.onNodeWithText("Dawn · 联调排查").assertIsDisplayed()

            ui.onNodeWithTag("directory-Resources").performScrollToNode(hasTestTag("resources-starred-filter"))
            ui.onNodeWithTag("resources-starred-filter").assertIsDisplayed().performClick()
            ui.onNodeWithTag("resource-latest").assertDoesNotExist()
            ui.onNodeWithTag("directory-Resources").performScrollToNode(hasText("旧收藏规范 6"))
            ui.onNodeWithText("旧收藏规范 6").assertIsDisplayed()
            assertEquals(1, ui.onAllNodesWithText("旧收藏规范 6").fetchSemanticsNodes().size)
            ui.onNodeWithText("最新发版报告").assertDoesNotExist()

            ui.onNodeWithTag("directory-Resources").performScrollToNode(hasTestTag("resources-starred-filter"))
            ui.onNodeWithTag("resources-starred-filter").assertIsDisplayed().performClick()
            ui.onNodeWithTag("directory-Resources").performScrollToNode(hasTestTag("resource-latest"))
            ui.onNodeWithTag("resource-latest").assertIsDisplayed().assertTextContains("最新发版报告", substring = true)
            ui.onNodeWithTag("directory-Resources").performScrollToNode(hasText("整理文档 29"))
            ui.onNodeWithText("整理文档 29").assertIsDisplayed().performClick()
            ui.runOnIdle { assertEquals(listOf(null, "整理文档 29"), openedArtifacts) }

            ui.onNodeWithTag("workspace-action-trigger").assertIsDisplayed().performClick()
            ui.onNodeWithTag("workspace-action-panel").assertIsDisplayed()
            val closeButton = ui.onNodeWithTag("workspace-action-close")
            closeButton.performSemanticsAction(SemanticsActions.RequestFocus)
            closeButton.performKeyInput {
                keyDown(Key.Escape)
                keyUp(Key.Escape)
            }
            ui.onNodeWithTag("workspace-action-panel").assertDoesNotExist()

            ui.onNodeWithTag("workspace-action-trigger").performClick()
            ui.onNodeWithTag("workspace-action-list").performScrollToNode(hasTestTag("resources-files"))
            ui.onNodeWithTag("resources-files").assertIsDisplayed().performClick()
            ui.onNodeWithTag("workspace-action-trigger").performClick()
            ui.onNodeWithTag("workspace-action-list").performScrollToNode(hasTestTag("resources-bot-screen"))
            ui.onNodeWithTag("resources-bot-screen").assertIsDisplayed().performClick()
            ui.runOnIdle { assertEquals(listOf(ParityRoute.WorkspaceFiles(), ParityRoute.BotScreen), openedModules) }
        }
    }

    @Test
    fun sameGroupPendingSendApprovalAndRetryStayDistinctLocateExactlyAndUpdateCount() {
        DirectoryFixture().use { fixture ->
            val memberA = HostedGroupMember("rose", id = "member-a", label = "成员 A")
            val memberB = HostedGroupMember("dawn", id = "member-b", label = "成员 B")
            val room =
                HostedGroupRoom(
                    profile = "rose",
                    id = "room-release",
                    name = "发布群",
                    members = listOf(memberA, memberB),
                    created = true,
                    updatedAt = 1_700_000_000_000L,
                    needsAction = true,
                )
            val pendingSend = InboxItem(room.name, "消息待确认", "", InboxTarget.Group(room, pendingSend = true))
            val approvalA = HostedGroupAction("approval", memberA.id, "task-a", 1, "req-a", approval = null)
            val retryB = HostedGroupAction("retry", memberB.id, "task-b", 1, "", approval = null)
            val generated = groupInboxItems(room, listOf(approvalA, retryB), pendingDelivery = null)
            val approvalItem = generated[0].copy(detail = "成员 A · 运行发布脚本")
            val retryItem = generated[1]
            val duplicateApproval = approvalItem.copy(target = InboxTarget.Group(room.copy(updatedAt = 1_700_000_010_000L), approvalA))

            var inbox by mutableStateOf(listOf(pendingSend, approvalItem, retryItem, duplicateApproval))
            val previewed = mutableListOf<InboxItem>()
            var executedAuth = 0
            ui.setContent {
                Compact {
                    Box(Modifier.size(320.dp, 460.dp).consumeWindowInsets(WindowInsets.systemBars)) {
                        WorkspaceDirectory(
                            tab = HomeTab.Activity,
                            instance = "本机",
                            services = fixture.api.services,
                            profiles = fixture.profiles,
                            directory = SessionDirectory(stored = emptyList()),
                            inbox = inbox,
                            running = emptyList(),
                            results = emptyList(),
                            deliveries = 0,
                            artifacts = emptyList(),
                            bots = fixture.bots,
                            onSearch = {},
                            onOpenModule = { executedAuth++ },
                            onOpenResult = { executedAuth++ },
                            onOpenPrompt = { executedAuth++ },
                            onOpenRun = { executedAuth++ },
                            onOpenSchedule = { executedAuth++ },
                            onOpenLibrary = { executedAuth++ },
                            onOpenProjects = { executedAuth++ },
                            checkingProfiles = false,
                            onRetryDirectory = {},
                            onBack = {},
                            onPreviewPrompt = { previewed.add(it) },
                        )
                    }
                }
            }

            ui.onNodeWithTag("activity-idle").assertDoesNotExist()
            ui.onNodeWithTag("directory-Activity").performScrollToNode(hasText("需要操作"))
            ui.onNodeWithText("3", useUnmergedTree = true).assertIsDisplayed()
            ui.onNodeWithTag("directory-Activity").performScrollToNode(hasText("消息待确认"))
            ui.onNodeWithText("消息待确认").assertIsDisplayed().performClick()
            ui.onNodeWithTag("directory-Activity").performScrollToNode(hasText("群聊待审批"))
            ui.onNodeWithText("成员 A · 运行发布脚本").assertIsDisplayed()
            ui.onNodeWithText("群聊待审批").assertIsDisplayed().performClick()
            ui.onNodeWithTag("directory-Activity").performScrollToNode(hasText("成员任务待重试"))
            ui.onNodeWithText("成员 B").assertIsDisplayed()
            ui.onNodeWithText("成员任务待重试").assertIsDisplayed().performClick()

            ui.runOnIdle {
                assertEquals(0, executedAuth)
                assertEquals(
                    listOf(pendingSend.actionIdentity(), approvalItem.actionIdentity(), retryItem.actionIdentity()),
                    previewed.map { it.actionIdentity() },
                )
                assertEquals(3, buildActivityFeed(inbox, emptyList(), emptyList()).actionNeeded.size)
                inbox = listOf(pendingSend, retryItem)
            }
            ui.waitForIdle()
            ui.onNodeWithTag("directory-Activity").performScrollToNode(hasText("需要操作"))
            ui.onNodeWithText("2", useUnmergedTree = true).assertIsDisplayed()
            ui.onNodeWithText("3", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithText("群聊待审批").assertDoesNotExist()
            ui.onNodeWithTag("directory-Activity").performScrollToNode(hasText("成员任务待重试"))
            ui.onNodeWithText("成员任务待重试").assertIsDisplayed().performClick()
            ui.runOnIdle {
                assertEquals(retryItem.actionIdentity(), previewed.last().actionIdentity())
                assertEquals(2, buildActivityFeed(inbox, emptyList(), emptyList()).actionNeeded.size)
                inbox = emptyList()
            }
            ui.waitForIdle()
            ui.onNodeWithTag("directory-Activity").performScrollToNode(hasTestTag("activity-idle"))
            ui.onNodeWithTag("activity-idle").assertIsDisplayed()
            ui.runOnIdle { assertEquals(0, executedAuth) }
        }
    }

    @Test
    fun wideWorkspaceDedicatesAuxiliaryColumnForActivityAndResources() {
        DirectoryFixture().use { fixture ->
            var tab by mutableStateOf(HomeTab.Activity)
            val openedModules = mutableListOf<ParityRoute>()
            val artifacts = listOf(fixture.artifact(1, "季度复盘", kept = true, timestampMs = 1_700_000_000_000L, sessionTitle = "复盘"))
            ui.setContent {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = Density(constraints.maxWidth / 840f, 1.4f)
                    CompositionLocalProvider(LocalDensity provides density) {
                        HermesTheme(HermesThemePackSpec()) {
                            CompositionLocalProvider(LocalHermesReducedMotion provides true) {
                                Box(Modifier.width(840.dp).fillMaxHeight().consumeWindowInsets(WindowInsets.systemBars)) {
                                    WorkspaceDirectory(
                                        tab = tab,
                                        instance = "工作站",
                                        services = fixture.api.services,
                                        profiles = fixture.profiles,
                                        directory = SessionDirectory(stored = emptyList()),
                                        inbox = emptyList(),
                                        running = emptyList(),
                                        results = emptyList(),
                                        deliveries = 2,
                                        artifacts = artifacts,
                                        bots = fixture.bots,
                                        onSearch = {},
                                        onOpenModule = { openedModules.add(it) },
                                        onOpenResult = {},
                                        onOpenPrompt = {},
                                        onOpenRun = {},
                                        onOpenSchedule = {},
                                        onOpenLibrary = {},
                                        onOpenProjects = {},
                                        checkingProfiles = false,
                                        onRetryDirectory = {},
                                        onBack = {},
                                    )
                                }
                            }
                        }
                    }
                }
            }

            ui.onNodeWithTag("directory-Activity").assertIsDisplayed()
            ui.onNodeWithTag("directory-tools").assertIsDisplayed()
            ui.onNodeWithTag("workspace-action-trigger").assertDoesNotExist()
            ui.onNodeWithTag("directory-tools").performScrollToNode(hasTestTag("activity-kanban"))
            ui.onNodeWithTag("activity-kanban").assertIsDisplayed().performClick()

            ui.runOnIdle { tab = HomeTab.Resources }
            ui.onNodeWithTag("directory-Resources").assertIsDisplayed()
            ui.onNodeWithTag("directory-tools").assertIsDisplayed()
            ui.onNodeWithTag("workspace-action-trigger").assertDoesNotExist()
            ui.onNodeWithTag("directory-tools").performScrollToNode(hasTestTag("resources-files"))
            ui.onNodeWithTag("resources-files").assertIsDisplayed().performClick()
            ui.runOnIdle { assertEquals(listOf(ParityRoute.Kanban, ParityRoute.WorkspaceFiles()), openedModules) }
        }
    }

    @Test
    fun activityEmptyStateOnlyAppearsWhenAuthorizedAndTrulyEmpty() {
        DirectoryFixture().use { fixture ->
            var directory by mutableStateOf(SessionDirectory())
            var checking by mutableStateOf(false)
            var results by mutableStateOf<List<TaskResult>>(emptyList())
            val opened = mutableListOf<ForegroundHandoffItem>()
            var mobile by mutableStateOf<List<ForegroundHandoffItem>>(emptyList())
            val completed =
                TaskResult(
                    source = ResultSource(ResultKind.Native, "rose", "s1", "task-1", "日报汇总"),
                    occurred = 1_700_000_000_000L,
                    label = "任务已完成",
                    body = "已整理完毕",
                    unread = false,
                )
            ui.setContent {
                Compact {
                    Box(Modifier.size(320.dp, 460.dp).consumeWindowInsets(WindowInsets.systemBars)) {
                        WorkspaceDirectory(
                            tab = HomeTab.Activity,
                            instance = "本机",
                            services = fixture.api.services,
                            profiles = fixture.profiles,
                            directory = directory,
                            inbox = emptyList(),
                            mobileHandoffs = mobile,
                            onOpenMobileHandoff = { opened.add(it) },
                            running = emptyList(),
                            results = results,
                            deliveries = 0,
                            artifacts = emptyList(),
                            bots = fixture.bots,
                            onSearch = {},
                            onOpenModule = {},
                            onOpenResult = {},
                            onOpenPrompt = {},
                            onOpenRun = {},
                            onOpenSchedule = {},
                            onOpenLibrary = {},
                            onOpenProjects = {},
                            checkingProfiles = checking,
                            onRetryDirectory = {},
                            onBack = {},
                        )
                    }
                }
            }

            ui.onNodeWithTag("activity-idle").assertDoesNotExist()
            ui.runOnIdle {
                directory = SessionDirectory(stored = emptyList())
                checking = true
            }
            ui.onNodeWithTag("activity-idle").assertDoesNotExist()
            ui.runOnIdle {
                checking = false
                results = listOf(completed)
            }
            ui.onNodeWithTag("activity-idle").assertDoesNotExist()
            ui.onNodeWithTag("directory-Activity").performScrollToNode(hasText("日报汇总"))
            ui.onNodeWithText("日报汇总").assertIsDisplayed()

            ui.runOnIdle { results = emptyList() }
            ui.onNodeWithTag("directory-Activity").performScrollToNode(hasTestTag("activity-idle"))
            ui.onNodeWithTag("activity-idle").assertIsDisplayed()
            val owner = MobileGrantSubject("https://127.0.0.1/", "account", "device", "rose")
            val item = ForegroundHandoffItem(owner, 5L, 2, Long.MAX_VALUE, 1L)
            val hidden = item.copy(subject = owner.copy(botProfile = "outside-directory"))
            ui.runOnIdle { mobile = listOf(hidden, item) }
            ui.onNodeWithTag("directory-Activity").performScrollToNode(hasTestTag("activity-mobile-handoff"))
            ui.onNodeWithTag("activity-idle").assertDoesNotExist()
            ui.onNodeWithTag("activity-completed").assertDoesNotExist()
            ui.onNodeWithText("outside-directory").assertDoesNotExist()
            ui.onNodeWithText("2 项手机请求待处理").assertIsDisplayed()
            ui.onNodeWithText("Rose").assertIsDisplayed()
            ui.onNodeWithTag("activity-mobile-handoff").performClick()
            ui.runOnIdle {
                assertEquals(listOf(item), opened)
                assertEquals(listOf(hidden, item), mobile)
                mobile = listOf(hidden)
            }
            ui.onNodeWithTag("activity-mobile-handoff").assertDoesNotExist()
            ui.onNodeWithTag("directory-Activity").performScrollToNode(hasTestTag("activity-idle"))
            ui.onNodeWithTag("activity-idle").assertIsDisplayed()
        }
    }

    @Test
    fun compactHandoffBannerWaitsForManualRetryAndNeverReplaysAnUnverifiedResult() {
        val owner = MobileGrantSubject("https://127.0.0.1/", "account", "device", "rose")
        val item = ForegroundHandoffItem(owner, 5L, 1, Long.MAX_VALUE, 1L)
        var retries = 0
        var reviews = 0
        var failure by mutableStateOf(ForegroundHandoffRetry(ForegroundHandoffRetryReason.SERVER_BUSY, 12L, null))
        ui.setContent {
            Compact {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ForegroundHandoffBanner(item, "Rose", recovery = failure.recovery { reviews++ })
                }
            }
        }
        ui.onNodeWithText("Rose · 1 项手机请求待处理").assertIsDisplayed()
        ui.onNodeWithText("还需等待 12 秒", substring = true).assertIsDisplayed()
        ui.onNodeWithText("重试接收").performScrollTo().assertIsNotEnabled()
        ui.runOnIdle { failure = ForegroundHandoffRetry(ForegroundHandoffRetryReason.NETWORK, 0L) { retries++ } }
        ui.onNodeWithText("暂时无法连接，请检查网络").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { assertEquals(0, retries) }
        ui.onNodeWithText("重试接收").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(1, retries)
            failure = ForegroundHandoffRetry(ForegroundHandoffRetryReason.REVIEW_RECEIPT, 0L) { error("No replay") }
        }
        ui.onNodeWithText("重试接收").assertDoesNotExist()
        ui.onNodeWithText("核对上次结果").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(1, retries)
            assertEquals(1, reviews)
        }
    }

    @Test
    fun oldLocalDraftCannotHideTheOnlyWayToOpenAnEligiblePrivateChat() {
        val session =
            SessionState("legacy").apply {
                botProfile = "rose"
                sessionId = "draft"
                placeholderSid = true
            }
        val entry = SessionSidebarItem("local:legacy", "旧会话草稿", null, false, 1L, {}, profileName = "rose", hasLocalDraft = true)
        val row = MessageFeedRow(entry, MessageSummary("", 1L, 0, MessageStatus.Idle), null, local = session)
        val owner = MobileGrantSubject("https://127.0.0.1/", "account", "device", "rose")
        val item = ForegroundHandoffItem(owner, 5L, 1, Long.MAX_VALUE, 1L)
        val ordinaryHistory = listOf(row)
        assertTrue(item.privateRows(ordinaryHistory).isEmpty())
        assertTrue(ordinaryHistory.single().local === session)
        session.placeholderSid = false
        assertEquals(ordinaryHistory, item.privateRows(ordinaryHistory))
        session.writePolicy = SessionWritePolicy.PendingSourceVerification
        assertTrue(item.privateRows(ordinaryHistory).isEmpty())
    }

    @Test
    fun mobileHandoffOnlyUsesABoundPrivateChatOrItsExplicitlyOpenedComposer() {
        val session = SessionState("handoff")
        assertTrue(!session.canHostForegroundHandoff(currentComposer = true))
        session.botProfile = "rose"
        assertTrue(session.canHostForegroundHandoff(currentComposer = true))
        assertTrue(!session.canHostForegroundHandoff(currentComposer = false))
        session.sessionId = "first"
        assertTrue(session.canHostForegroundHandoff(currentComposer = false))
        session.sourceChannel = "telegram"
        assertTrue(!session.canHostForegroundHandoff(currentComposer = false))
        session.sourceChannel = null
        session.hostedRoomKey = "room"
        assertTrue(!session.canHostForegroundHandoff(currentComposer = false))
        session.hostedRoomKey = null
        session.archivedKnown = true
        assertTrue(!session.canHostForegroundHandoff(currentComposer = false))
        session.archivedKnown = false
        session.stale = true
        assertTrue(!session.canHostForegroundHandoff(currentComposer = false))
        session.stale = false
        session.writePolicy = SessionWritePolicy.PendingSourceVerification
        assertTrue(!session.canHostForegroundHandoff(currentComposer = false))
    }

    @Test
    fun theOnlyRemainingReaderIsDirectAndAnOldTapCannotOpenAReplacementSession() {
        val session =
            SessionState("review").apply {
                botProfile = "alpha"
                sessionId = "first"
            }
        val selected = mutableListOf<ParityChatOverlay>()
        var canRead by mutableStateOf(true)
        ui.setContent {
            Compact {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ConversationTools(
                        profile = null,
                        review = ChatReview(session, { canRead }, { true }, { false }, { false }),
                        editable = false,
                        canUseQueue = false,
                        openOverlay = { selected += it },
                        openPage = { error("Unexpected route") },
                    )
                }
            }
        }
        ui.onNodeWithText("回看对话").assertDoesNotExist()
        ui.onNodeWithText("输入历史").assertDoesNotExist()
        ui.onNodeWithText("本次对话的成果").assertDoesNotExist()
        val timeline = ui.onNodeWithText("时间线").performScrollTo()
        val stale = checkNotNull(timeline.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        ui.runOnIdle {
            session.sessionId = "second"
            canRead = false
            assertTrue(stale())
            assertTrue(selected.isEmpty())
        }
        timeline.assertDoesNotExist()
        ui.runOnIdle { canRead = true }
        timeline.performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf(ParityChatOverlay.Timeline), selected) }
    }

    @Test
    fun aGroupOpensOnlyItsOwnTaskResultsAndARegrantNeedsAnotherTap() {
        val room = HostedGroupRoom("alpha", "one", "Demo", listOf(HostedGroupMember("alpha")), true, 0L)
        val session = SessionState("group").apply { hostedRoomKey = room.key }
        val shown = TaskResult(ResultSource(ResultKind.Group, "alpha", room.key, "one", "Visible"), 1L, "Done", "One")
        val rows =
            listOf(
                shown.copy(source = shown.source.copy(owner = room.copy(id = "two").key, title = "Another room")),
                shown.copy(source = shown.source.copy(kind = ResultKind.Native, title = "Private")),
                shown,
            )
        var version by mutableStateOf(1)
        val visits = mutableListOf<TaskResult>()
        ui.setContent {
            HermesTheme {
                val captured = version
                val review = RoomResultReview(room) { version == captured && captured > 0 }
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoomResultTool(review, rows) {
                        visits += it
                        true
                    }
                    ConversationTools(
                        profile = null,
                        review = ChatReview(session, { true }, { true }, { true }, { true }),
                        editable = true,
                        canUseQueue = false,
                        openOverlay = { error("No private overlay") },
                        openPage = { error("Unexpected route") },
                    )
                }
            }
        }
        val action = ui.onNodeWithText("本群任务结果")
        ui.onNodeWithText("回看对话").assertDoesNotExist()
        action.performScrollTo().performClick()
        ui.onNodeWithText("Private").assertDoesNotExist()
        ui.onNodeWithText("Another room").assertDoesNotExist()
        val item = ui.onNodeWithText("Visible").assertIsDisplayed()
        val stale = checkNotNull(item.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        ui.runOnIdle {
            version = 2
            assertTrue(stale())
            assertTrue(visits.isEmpty())
        }
        item.assertDoesNotExist()
        action.performScrollTo().performClick()
        item.assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals(listOf(shown), visits)
            version = 0
        }
        action.assertDoesNotExist()
        item.assertDoesNotExist()
    }
}
