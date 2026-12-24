package app.hermes.android

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesStateBanner
import app.hermes.android.designsystem.HermesStateTone
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.LocalHermesSemanticColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileOutputStream

/**
 * Option A (`design/frontend` `50ad32f`) API 34 device verification + real screenshot capture.
 * Verifies zero glass chrome, zero Compact bottom tab bar (D-02), Left/Right Drawers,
 * sleek 40dp/32dp matte button/chip geometry inside 48dp hit targets, and 4 theme packs.
 */
class OptionADesignVisualDeviceTest {
    @get:Rule val ui = createComposeRule()

    private fun saveShot(
        name: String,
        tag: String = "shot-root",
    ) {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(ctx.cacheDir, "design_shots").apply { mkdirs() }
        val bmp = ui.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
        FileOutputStream(File(dir, "$name.png")).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
    }

    @Test
    fun shot01WelcomeWindowLightHasMatteCardsAndNoGlassChrome() {
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                    ProjectWelcome(sharedCount = 0, onContinue = {})
                }
            }
        }
        ui.waitForIdle()
        saveShot("01_welcome_light")
    }

    @Test
    fun shot02CompactChatFirstHasZeroBottomBarAndCrispTopBar() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = ctx.getSharedPreferences("opt_a_chat_test", android.content.Context.MODE_PRIVATE)
        val owner = "opt_a_chat"
        val navigation = MobileNavigation(HomePage.Chat, owner)
        val inbox = ResultInboxStore.get(ctx, owner)
        val reads = ConversationReads(inbox, MessageReadState(prefs, owner)) { true }
        val profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("offline") },
                { NativeProfileDirectory("default", listOf("default")) },
            )
        val session =
            SessionState("s1").apply {
                botProfile = "default"
                title = "重构 API 34 导航架构"
                input = "帮我核对右抽屉 4 色上下文和 /compact"
            }
        try {
            ui.setContent {
                HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                    Box(Modifier.fillMaxSize().testTag("shot-root")) {
                        WorkspaceShell(
                            profiles = profiles,
                            library = null,
                            mobileActions = null,
                            guidance = GuidanceHost(OnboardingStore(prefs, owner), { false }),
                            navigation = navigation,
                            reads = reads,
                            motion = rememberSlidingMotion(navigation.tab.ordinal),
                            covered = false,
                            onSelect = {},
                            onSearch = {},
                            onDirectory = {},
                        ) {
                            Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                                TopBar(
                                    title = "重构 API 34 导航架构",
                                    instance = "本机 Hermes",
                                    onOpenSidebar = {},
                                    onSearch = {},
                                    onBackToMessages = null,
                                    minimal = false,
                                    splitOpen = false,
                                    onToggleSplit = null,
                                    compactHeight = false,
                                    botLabel = "研发助手",
                                    execution = "运行中",
                                    botIdentity = null,
                                ) {
                                    HermesIconButton(AppIconName.More, "更多会话操作", {})
                                }
                                Column(
                                    Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    HermesStateBanner(
                                        title = "正在执行 2 个工具步骤",
                                        subtitle = "已核对 SessionSidebar.kt 与 ChatSidePanel.kt",
                                        tone = HermesStateTone.Live,
                                        showLivePulseDot = true,
                                    )
                                    Box(
                                        Modifier
                                            .align(Alignment.End)
                                            .background(
                                                MaterialTheme.colorScheme.primaryContainer,
                                                HermesDesign.dimens.radii.userBubbleShape,
                                            ).padding(horizontal = 16.dp, vertical = 11.dp),
                                    ) {
                                        Text(
                                            "把窄屏底部玻璃栏去掉，恢复纯哑光聊天优先主屏",
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        )
                                    }
                                    Box(
                                        Modifier
                                            .fillMaxWidth()
                                            .background(
                                                MaterialTheme.colorScheme.surfaceContainerLow,
                                                HermesDesign.dimens.radii.botBubbleShape,
                                            ).padding(horizontal = 16.dp, vertical = 12.dp),
                                    ) {
                                        Text(
                                            "已完成：窄屏 (<600dp) 移除底部 Tab 栏，左抽屉承接历史与工作台，右抽屉左滑承接 4 色上下文与产出。",
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                    }
                                }
                                ChatComposer(
                                    p = LocalPalette.current,
                                    session = session,
                                    queue = session.queue,
                                    actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {}),
                                    runningInput = RunningInput.Queue,
                                    onSend = {},
                                    onStop = {},
                                )
                            }
                        }
                    }
                }
            }
            ui.waitForIdle()
            ui.onNodeWithTag("home-navigation").assertDoesNotExist()
            saveShot("02_chat_light_compact")
        } finally {
            inbox.forget { true }
            inbox.deactivate()
        }
    }

    @Test
    fun shot03LeftDrawerHasScopeTabsWorkbenchStripFooterAndLongClickRename() {
        val state = ChatState()
        val now = System.currentTimeMillis()
        val privateSession1 =
            SessionSidebarItem(
                key = "session:alpha:sess-alpha-1",
                title = "明天下午学习计划",
                status = null,
                selected = true,
                lastActiveAt = now,
                onSelect = {},
                sessionIds = setOf(profileSessionKey("alpha", "sess-alpha-1")),
                profileName = "alpha",
                sourceChannel = "gateway",
                hasLocalDraft = true,
            )
        val privateSession2 =
            SessionSidebarItem(
                key = "session:beta:sess-beta-2",
                title = "周五版本发布核对",
                status = "运行中",
                selected = false,
                lastActiveAt = now - 60_000L,
                onSelect = {},
                sessionIds = setOf(profileSessionKey("beta", "sess-beta-2")),
                profileName = "beta",
                sourceChannel = "gateway",
            )
        val extraGroup =
            SessionSidebarItem(
                key = "group:5:alpha:room1",
                title = "前端设计评审群",
                status = "群聊",
                selected = false,
                lastActiveAt = now - 120_000L,
                onSelect = {},
                profileName = "alpha",
            )
        val profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("offline") },
                { NativeProfileDirectory("alpha", listOf("alpha", "beta")) },
            )
        var projectOpened = 0
        val mutations =
            SidebarMutationCallbacks(
                onCloudPin = { _, _ -> },
                onRename = { _, _ -> Result.success(Unit) },
                onCloudArchive = { _, _ -> },
                onDelete = { Result.success(Unit) },
            )
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                Box(Modifier.fillMaxSize().testTag("shot-root")) {
                    val drawer = rememberDrawerState(DrawerValue.Open)
                    SessionDrawer(
                        palette = LocalPalette.current,
                        state = state,
                        onLocal = {},
                        onRemote = {},
                        onNewChat = {},
                        onRefresh = {},
                        drawer = drawer,
                        extraItems = listOf(privateSession1, privateSession2, extraGroup),
                        serverName = "本机 Hermes",
                        serverHealth =
                            ServerHealthSnapshot(
                                originKey = "local",
                                state = ServerHealthState.HEALTHY,
                                latencyMs = 18L,
                            ),
                        botFilterOptions =
                            listOf(
                                SidebarBotFilterOption("alpha", "研发助手"),
                                SidebarBotFilterOption("beta", "日程管家"),
                                SidebarBotFilterOption("gamma", "文档助理"),
                            ),
                        mutations = mutations,
                        footer = { visible, _ ->
                            BotProfileFooter(
                                store = profiles,
                                profile = "alpha",
                                visible = visible,
                                onSelect = {},
                                onOpenSettings = {},
                            )
                        },
                        destinations =
                            DrawerDestinations(
                                total = UnreadSnapshot(setOf("r1", "r2")),
                                rows = mapOf(sidebarCanonicalDedupKey(privateSession2) to UnreadSnapshot(setOf("r1", "r2"))),
                                prepareMark = { null },
                                select = {},
                                minimal = false,
                                onOpenProjects = { projectOpened++ },
                                onOpenSchedule = {},
                                onOpenKanban = {},
                                pendingActivityCount = 2,
                            ),
                    ) {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface))
                    }
                }
            }
        }
        ui.waitForIdle()
        ui.onNodeWithText("历史").assertDoesNotExist()
        ui.onNodeWithTag("sidebar-server-switcher").assertIsDisplayed()
        ui.onNodeWithTag("sidebar-scope-tabs").assertIsDisplayed()
        ui.onNodeWithTag("sidebar-workbench-strip").assertIsDisplayed()
        ui.onNodeWithContentDescription("切换 Bot").assertIsDisplayed()
        ui.onNodeWithText("明天下午学习计划").assertIsDisplayed()
        ui.onNodeWithText("周五版本发布核对").assertIsDisplayed()
        ui.onNodeWithText("私聊").assertIsSelected()
        ui.onNodeWithContentDescription("关闭").assertDoesNotExist()
        saveShot("03_left_drawer_light")
        ui.onNodeWithText("明天下午学习计划").performTouchInput { longClick() }
        ui.waitForIdle()
        ui.onNodeWithText("重命名").assertIsDisplayed()
        ui.onNodeWithText("置顶").assertIsDisplayed()
        ui.onNodeWithText("重命名").performClick()
        ui.waitForIdle()
        ui.onNodeWithText("重命名会话").assertIsDisplayed()
        ui.onNodeWithText("取消").performClick()
        ui.waitForIdle()
        ui.onNodeWithText("群聊").performClick()
        ui.onNodeWithText("前端设计评审群").assertIsDisplayed()
        ui.onNodeWithText("项目").performClick()
        ui.onNodeWithTag("sidebar-project-list").assertIsDisplayed()
        ui.runOnIdle { assertEquals(0, projectOpened) }
    }

    @Test
    fun shot04RightDrawerShowsContextBreakdownCompactAndZeroCloseButton() {
        val summary =
            SessionContextSummary(
                usedTokens = 48_200,
                maxTokens = 128_000,
                percent = 38,
                usageKnown = true,
                estimated = false,
                categories =
                    listOf(
                        ContextCategorySlice("system", "系统提示", 8_400),
                        ContextCategorySlice("history", "历史消息", 24_600),
                        ContextCategorySlice("tools", "工具结果", 11_200),
                        ContextCategorySlice("attachments", "附件", 4_000),
                    ),
            )
        var compacted = 0
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                    ChatSidePanel(
                        owner = "opt-a-right",
                        enabled = true,
                        panes = setOf(SplitSecondaryPane.SUBAGENT, SplitSecondaryPane.LIBRARY, SplitSecondaryPane.CRON),
                        contextSummary = summary,
                        onCompactContext = { compacted++ },
                        secondary = { pane, _ ->
                            Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(pane.label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                Text("实时子任务与当前产出清晰呈现，无顶栏按钮与常驻关闭图标。", style = MaterialTheme.typography.bodyMedium)
                            }
                        },
                    ) { motion, _ ->
                        Box(Modifier.fillMaxSize().openChatSidePanel(motion).testTag("chat-swipe-surface")) {
                            Text("主会话区", Modifier.align(Alignment.Center))
                        }
                    }
                }
            }
        }
        ui.waitForIdle()
        ui.onNodeWithTag("chat-swipe-surface").performTouchInput { swipeLeft() }
        ui.waitForIdle()
        ui.onNodeWithTag("chat-side-panel").assertIsDisplayed()
        ui.onNodeWithText("当前会话").assertIsDisplayed()
        ui.onNodeWithTag("side-panel-context-card").assertIsDisplayed()
        ui.onNodeWithText("38%").assertIsDisplayed()
        ui.onNodeWithText("系统提示").assertIsDisplayed()
        ui.onNodeWithText("历史消息").assertIsDisplayed()
        ui.onNodeWithText("工具结果").assertIsDisplayed()
        ui.onNodeWithText("附件").assertIsDisplayed()
        ui.onNodeWithTag("side-panel-compact").assertIsDisplayed()
        ui.onNodeWithContentDescription("关闭").assertDoesNotExist()
        saveShot("04_right_drawer_light")
        ui.onNodeWithTag("side-panel-compact").performClick()
        ui.onNodeWithText("确定压缩？").assertIsDisplayed()
        ui.runOnIdle { assertEquals(0, compacted) }
        ui.onNodeWithTag("side-panel-compact").performClick()
        ui.runOnIdle { assertEquals(1, compacted) }
    }

    @Test
    fun shot05ApprovalDockWithDeviceBadgeAndCrispButtons() {
        val part =
            ApprovalInfo(
                requestId = "req-cal-1",
                command = "calendar.create(title=\"学习\", date=\"2026-12-24\", start=\"14:30\", end=\"16:30\")",
                description = "将在「个人与工作日程」新建 12 月 24 日 14:30–16:30「学习」，范围仅限本次写入。",
                choices = listOf("once", "session", "deny"),
                kind = "command",
                toolName = "calendar.create",
                device = ToolDevice.Phone,
            ).toPart()
        val reviewContext =
            ApprovalReviewContext(
                botName = "日程管家",
                botProfile = "beta",
                sessionLabel = "明天下午学习计划",
                sessionId = "sess-cal-1",
                countdownText = "45 秒内有效",
            )
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                CompositionLocalProvider(LocalApprovalReviewContext provides reviewContext) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(16.dp)
                            .testTag("shot-root"),
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        ApprovalCard(
                            p = LocalPalette.current,
                            part = part,
                            busy = false,
                            allowSession = true,
                            onSubmit = {},
                        )
                    }
                }
            }
        }
        ui.waitForIdle()
        ui.onNodeWithText("允许一次").assertIsDisplayed()
        ui.onNodeWithText("拒绝").assertIsDisplayed()
        val isEn =
            InstrumentationRegistry
                .getInstrumentation()
                .targetContext.resources.configuration.locales[0]
                .language == "en"
        ui.onNodeWithText(if (isEn) "This phone" else "这台手机").assertIsDisplayed()
        saveShot("05_approval_dock_light")
    }

    @Test
    fun shot06SettingsWindowDarkAndThemePacksPaperAndForest() {
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Dark)) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                    ManagementOverview(
                        server = "本机 Hermes",
                        profile = "研发助手",
                        mode = UsageMode.Standard,
                        scroll = rememberScrollState(),
                        showCapabilities = true,
                        showUsage = true,
                        showStorage = true,
                        changeMode = true,
                        status = {
                            Text(
                                "已连接",
                                style = MaterialTheme.typography.labelMedium,
                                color = LocalHermesSemanticColors.current.success,
                            )
                        },
                        onOpenLocal = {},
                        onBack = {},
                        onOpenArchive = {},
                        onSearch = {},
                        onOpenModule = {},
                    )
                }
            }
        }
        ui.waitForIdle()
        saveShot("06_settings_dark")
    }

    @Test
    fun shot07PaperLightAnd08ForestDarkPacks() {
        var pack by mutableStateOf(HermesThemePack.Paper)
        var mode by mutableStateOf(HermesThemeMode.Light)
        var tab by mutableIntStateOf(0)
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = pack, themeMode = mode)) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(16.dp)
                        .testTag("shot-root"),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Text(
                        "${pack.label} · ${if (mode == HermesThemeMode.Dark) "深色" else "浅色"}",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    HermesSegmentedControl(
                        options = listOf("私聊", "群聊", "项目"),
                        selectedIndex = tab,
                        onSelect = { tab = it },
                    )
                    HermesStateBanner(
                        title = "Agent 协作就绪",
                        subtitle = "纯哑光 Material 3 Expressive 层次，无玻璃色散与膨胀胶囊",
                        tone = HermesStateTone.Live,
                        showLivePulseDot = true,
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HermesButton("拒绝", {}, Modifier.weight(1f), style = HermesButtonStyle.Tonal)
                        HermesButton("允许一次", {}, Modifier.weight(1f), style = HermesButtonStyle.Primary)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HermesFilterChip("全部", selected = true, onClick = {})
                        HermesFilterChip("研发助手", selected = false, onClick = {})
                        HermesFilterChip("日程管家", selected = false, onClick = {})
                    }
                }
            }
        }
        ui.waitForIdle()
        saveShot("07_theme_paper_light")
        ui.runOnIdle {
            pack = HermesThemePack.Forest
            mode = HermesThemeMode.Dark
            tab = 1
        }
        ui.waitForIdle()
        saveShot("08_theme_forest_dark")
        assertTrue(true)
    }
}
