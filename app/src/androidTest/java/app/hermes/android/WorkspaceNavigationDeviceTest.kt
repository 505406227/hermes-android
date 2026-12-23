package app.hermes.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.LocalHermesReducedMotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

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
        var execution by mutableStateOf<String?>("等待审批")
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
                    DrawerNavigation { actions.add(it.name) }
                }
            }
        }
        ui.onNodeWithTag("chat-bot-label", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithTag("chat-instance", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("等你处理", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithContentDescription("最近对话和栏目").performClick()
        ui.onNodeWithText("对话标题很长但收件人一直可见", useUnmergedTree = true).performTouchInput { click() }
        ui.onNodeWithText("伙伴　伙伴").assertIsDisplayed()
        ui.onNodeWithText("实例　家庭电脑").assertIsDisplayed()
        ui.onNodeWithText("关闭").performClick()
        ui.onNodeWithTag("chat-search").assertIsDisplayed().performClick()
        ui.onNodeWithContentDescription("更多会话操作").assertIsDisplayed().performClick()
        for (tab in HomeTab.entries) {
            ui.onNodeWithTag("drawer-${tab.name}").assertIsDisplayed().performClick()
        }
        ui.runOnIdle {
            assertEquals(listOf("drawer", "search", "more") + HomeTab.entries.map { it.name }, actions)
            execution = "仅查看"
        }
        ui.onNodeWithTag("chat-execution-state", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun everyManagementObjectCanBeOpenedByTouchWithoutUsingSearch() {
        val pages = mutableSetOf<ParityRoute>()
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
                    onOpenLocal = {},
                    onBack = {},
                    onOpenArchive = {},
                    onSearch = {},
                    onOpenModule = { pages.add(it) },
                )
            }
        }
        val placements = PARITY_ROUTE_CATALOG.map { it.route }.filter { it.placement().group != null }
        for (group in ManagementGroup.entries) {
            ui
                .onNodeWithTag("manage-${group.name}")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            for (route in placements.filter { it.placement().group == group }) {
                ui
                    .onNodeWithText(route.placement().title)
                    .performScrollTo()
                    .assertIsDisplayed()
                    .performClick()
            }
        }
        ui.runOnIdle { assertEquals(placements.toSet(), pages) }
    }

    @Test
    fun contextualToolsPreserveTheRecipientAndHideUnavailableEditingActions() {
        val selected = mutableListOf<ParityChatOverlay>()
        var editable by mutableStateOf(false)
        ui.setContent {
            Compact {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ConversationTools(
                        profile = "partner-a",
                        showHistory = true,
                        editable = editable,
                        canUseQueue = editable,
                        openOverlay = { selected.add(it) },
                        openPage = {},
                    )
                }
            }
        }
        ui.onNodeWithText("回看对话").performScrollTo().performClick()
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
            handle.performClick()
            // A real tap opens the editor only after the double-tap reset window has closed.
            ui.mainClock.advanceTimeBy(doubleTapTimeout)
            ui.mainClock.advanceTimeByFrame()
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
}
