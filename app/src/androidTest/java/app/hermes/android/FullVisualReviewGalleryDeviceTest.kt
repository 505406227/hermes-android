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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesBannerAction
import app.hermes.android.designsystem.HermesBoundedCodeBlock
import app.hermes.android.designsystem.HermesEmptyState
import app.hermes.android.designsystem.HermesEmptyStateArt
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesStateBanner
import app.hermes.android.designsystem.HermesStateTone
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.LocalHermesSemanticColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate
import java.util.UUID

/**
 * Full API 34 real-pixel visual review gallery for the v1.0.8-49 polish & redesign pass.
 * Captures every onboarding/setup, chat/composer variant, queue/goal/morph/error, left/right drawer
 * micro-interaction, workbench tab, redesigned settings screen, update sheet, loading/empty state,
 * and banner matrix into `cacheDir/v49_preview_shots/`.
 */
class FullVisualReviewGalleryDeviceTest {
    @get:Rule val ui = createComposeRule()

    private fun saveShot(
        name: String,
        tag: String = "shot-root",
        useWindowScreenshot: Boolean = false,
    ) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val dir = File(ctx.cacheDir, "v49_preview_shots").apply { mkdirs() }
        ui.waitForIdle()
        Thread.sleep(240L)
        val bmp =
            if (useWindowScreenshot) {
                inst.uiAutomation.takeScreenshot() ?: ui.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
            } else {
                ui.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
            }
        FileOutputStream(File(dir, "$name.png")).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
    }

    private fun sectionLabel(title: String): String = title

    private fun makeCatalog(): ModelCatalogSnapshot {
        val raw =
            JSONObject()
                .put("provider", "custom")
                .put("model", "deepseek-v4.1-flash:1214")
                .put(
                    "providers",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("slug", "ollama-cloud")
                                .put("name", "Ollama Cloud")
                                .put("is_current", true)
                                .put("authenticated", true)
                                .put("aliases", JSONArray().put("ollama"))
                                .put(
                                    "models",
                                    JSONArray()
                                        .put("deepseek-v4.1-flash:1214")
                                        .put("qwen3-coder-480b")
                                        .put("glm-5-flash"),
                                ),
                        ).put(
                            JSONObject()
                                .put("slug", "anthropic")
                                .put("name", "Anthropic")
                                .put("is_current", false)
                                .put("authenticated", true)
                                .put("models", JSONArray().put("claude-sonnet-4-6")),
                        ),
                )
        return projectDesensitizedModelCatalog(raw)
    }

    private fun makeSession(
        turns: Int = 3,
        viewOnly: Boolean = false,
        channel: String? = null,
        draftText: String = "",
        liveTurn: LiveTurn? = null,
    ): SessionState {
        val now = System.currentTimeMillis()
        val list = mutableListOf<ChatMsg>()
        for (i in 1..turns) {
            val base = now - (turns - i + 1) * 90_000L
            list +=
                ChatMsg(
                    role = "user",
                    parts =
                        listOf(
                            Part.Text(
                                "第 $i 轮：请整理当前界面的视觉层级，去掉多余白底遮罩、重复状态卡和无关元信息。",
                            ),
                        ),
                    serverId = i * 10L,
                    sentAt = base,
                )
            list +=
                ChatMsg(
                    role = "assistant",
                    parts =
                        listOf(
                            Part.Text(
                                "已完成第 $i 轮梳理：\n" +
                                    "- 移除聊天顶部常驻全局任务浮窗与多余输入区空洞\n" +
                                    "- 右侧滚动条静止时完全隐藏，不再误触复制与分享\n" +
                                    "- 底部操作栏按常规与只读通道严格统一",
                            ),
                        ),
                    serverId = i * 10L + 1L,
                    sentAt = base + 4_000L,
                )
        }
        return SessionState("gallery-$turns-$viewOnly-${draftText.hashCode()}").apply {
            botProfile = "default"
            sessionId = "sid-gallery"
            storedSessionId = "sid-gallery"
            title = "前端视觉精修预览"
            writePolicy = if (viewOnly) SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel) else SessionWritePolicy.Writable
            sourceChannel = channel
            messages = list
            if (draftText.isNotEmpty()) input = draftText
            if (liveTurn != null) live = liveTurn
        }
    }

    private fun makeChoices(
        catalog: ModelCatalogSnapshot,
        effort: String? = "high",
        menu: SessionMenu? = null,
        percent: Int = 34,
    ): SessionChoiceControls {
        val param =
            SessionParameterState(
                visible = true,
                provider = "custom",
                model = "deepseek-v4.1-flash:1214",
                canSwitchModel = true,
                reasoningEffort = effort,
                canSwitchReasoning = true,
            ).forCatalog(catalog).withRestrictions(null, null)
        return SessionChoiceControls(
            state = param,
            menu = menu,
            catalog = catalog,
            summary =
                SessionContextSummary(
                    usedTokens = 43_520,
                    maxTokens = 128_000,
                    percent = percent,
                    model = "deepseek-v4.1-flash:1214",
                    usageKnown = true,
                ),
            busy = false,
            open = {},
            dismiss = {},
            selectModel = { _, _ -> },
            selectEffort = {},
        )
    }

    private fun makeSampleGoal(): SessionGoalSnapshot =
        SessionGoalSnapshot(
            epoch = "ep-49",
            revision = "rev-3",
            goal =
                SessionObjective(
                    title = "核对 16 KiB 对齐并整理发布预览板",
                    status = "active",
                    used = 3,
                    max = 8,
                    reason = "等待全部界面像素验收通过后汇总提交清单",
                    wait = "",
                    criteria = listOf("完成全部 40 张 API 34 实机截图", "校验 ktlint 与核心回归测试全绿"),
                    details = listOf("当前阶段：打包预览并核对所有交互微动效"),
                ),
            loop = "active",
            heartbeat = "12s",
            updated = "刚刚",
        )

    private fun renderChat(
        name: String,
        themeMode: HermesThemeMode = HermesThemeMode.Light,
        fontScale: Float = 1.0f,
        turns: Int = 3,
        viewOnly: Boolean = false,
        channel: String? = null,
        draftText: String = "",
        liveTurn: LiveTurn? = null,
        composerLayoutVariant: ComposerLayoutVariant = ComposerLayoutVariant.UnifiedTwoRow,
        queue: ComposerQueue = ComposerQueue(),
        serverQueueHeld: Boolean = false,
        serverQueueUnconfirmed: Boolean = false,
        serverQueueCount: Int = 0,
        serverQueueRows: List<ServerQueueRow> = emptyList(),
        detachedHold: InlineDetachedHold? = null,
        goalSnapshot: SessionGoalSnapshot? = null,
        pendingRewind: PendingRewindRecovery? = null,
        recoveryActions: (@Composable (() -> Unit) -> Unit)? = null,
        menu: SessionMenu? = null,
        effort: String? = "high",
        percent: Int = 34,
        afterRender: () -> Unit = {},
    ) {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = ChatState()
        val session =
            makeSession(
                turns = turns,
                viewOnly = viewOnly,
                channel = channel,
                draftText = draftText,
                liveTurn = liveTurn,
            )
        val catalog = makeCatalog()
        val choices = makeChoices(catalog, effort = effort, menu = menu, percent = percent)
        val intake = AttachmentIntake(owner, ComposerAttachmentStore(ctx)) { _, _ -> false }
        val queueActions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        val remote =
            (1..12).map { i ->
                RemoteTimelineEntry(
                    rowId = i * 10L,
                    preview = "第 $i 问：历史对话节点",
                    timestampMs = System.currentTimeMillis() - (13 - i) * 180_000L,
                )
            }
        ui.setContent {
            val baseDensity = LocalDensity.current
            val scope = rememberCoroutineScope()
            var openMenu by remember { mutableStateOf(menu) }
            val liveChoices = choices.copy(menu = openMenu, open = { openMenu = it }, dismiss = { openMenu = null })
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale),
                LocalApprovalReviewContext provides
                    ApprovalReviewContext(
                        botName = "Hermes",
                        sessionLabel = "升级核对",
                        countdownText = "还剩 45 秒",
                    ),
            ) {
                HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = themeMode)) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.surface)
                            .testTag("shot-root"),
                    ) {
                        TopBar(
                            title = session.displayTitle,
                            instance = "本机",
                            onOpenSidebar = {},
                            onSearch = {},
                            onBackToMessages = null,
                            minimal = false,
                            splitOpen = false,
                            onToggleSplit = null,
                            compactHeight = false,
                            botLabel = "研发助手",
                            execution = if (viewOnly) null else SessionDisplayStatus.Thinking,
                            botIdentity = null,
                            otherSessionsAttention = false,
                            overflow = {},
                        )
                        ChatScreen(
                            p = LocalPalette.current,
                            session = session,
                            access =
                                ChatSessionAccess(
                                    externalChannelLabel = channel,
                                    composerLayoutVariant = composerLayoutVariant,
                                ),
                            history =
                                ChatHistoryPaging(
                                    loadScope = scope,
                                    loadPage = { _, _ -> null },
                                    onRetryHistory = {},
                                ),
                            turns =
                                ChatTurnActions(
                                    onSend = {},
                                    onStop = {},
                                    onRetry = {},
                                    onSettled = {},
                                    onTogglePart = { _, _ -> },
                                    onApproval = { _, _, _ -> },
                                    onClarify = { _, _, _ -> },
                                    allowSessionApproval = true,
                                    recoveryActions = recoveryActions,
                                ),
                            composer =
                                ChatComposerSlice(
                                    queue = queue,
                                    queueActions = queueActions,
                                    attachmentIntake = intake,
                                    onSendDroppedPhoto = { _, _ -> false },
                                ),
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            voice = VoiceDictationSlice(onSpeakReply = { _, _ -> }),
                            rewind =
                                ChatRewindSlice(
                                    canEditResend = !viewOnly,
                                    onEditResend = if (!viewOnly) ({ _, _, done -> done(true) }) else null,
                                    canRegenerateLast = !viewOnly,
                                    onRegenerateLast = if (!viewOnly) ({}) else null,
                                    pendingRewindRecovery = pendingRewind,
                                    onRestorePendingRewind = if (pendingRewind != null) ({}) else null,
                                    onCheckPendingRewindProgress = if (pendingRewind != null) ({}) else null,
                                    onBringBackPendingRewindDraft = if (pendingRewind != null) ({ true }) else null,
                                    onDismissPendingRewind = if (pendingRewind != null) ({}) else null,
                                ),
                            transcript =
                                ChatTranscriptToolsSlice(
                                    timelineRemoteEntries = remote,
                                    onOpenTimelineSheet = {},
                                    onTimelineJumpToNode = {},
                                ),
                            controls =
                                ChatStatusAndControlsSlice(
                                    sessionChoices = if (viewOnly) null else liveChoices,
                                    statusBarConfig = ChatStatusBarConfig(),
                                ),
                            queueControls =
                                ChatQueueControlsSlice(
                                    serverQueue =
                                        ServerQueueControls(
                                            held = serverQueueHeld,
                                            count = serverQueueCount,
                                            unconfirmed = serverQueueUnconfirmed,
                                            onResume = if (serverQueueHeld) ({}) else null,
                                            rows = serverQueueRows,
                                            onDiscardLost = if (serverQueueRows.any { it.isLostUnknown }) ({}) else null,
                                        ),
                                    detachedHold =
                                        DetachedHoldControls(
                                            hold = detachedHold,
                                            onRecheck = if (detachedHold != null) ({}) else null,
                                            onInspect = if (detachedHold != null) ({}) else null,
                                            onKeepPaused = if (detachedHold != null) ({}) else null,
                                        ),
                                    goalStrip =
                                        GoalStripControls(
                                            snapshot = goalSnapshot,
                                            onPause = if (goalSnapshot != null) ({}) else null,
                                            onResume = if (goalSnapshot != null) ({}) else null,
                                            onDismiss = if (goalSnapshot != null) ({}) else null,
                                        ),
                                ),
                        )
                    }
                }
            }
        }
        ui.waitForIdle()
        afterRender()
        ui.waitForIdle()
        saveShot(name, useWindowScreenshot = (menu != null || name == "04_model_popup" || name == "04b_reasoning_popup"))
    }

    // =========================================================================
    // Onboarding, About & Setup (#00b, #19a, #19b; #00a captured via clean launch)
    // =========================================================================

    @Test
    fun shot00bAboutHermes() {
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                    AboutHermes(onBack = {}, signedIn = false)
                }
            }
        }
        ui.waitForIdle()
        saveShot("00b_about_hermes")
    }

    @Test
    fun shot19aSetupLocalPhone() {
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                    PhoneLocalSetupPreview()
                }
            }
        }
        ui.waitForIdle()
        saveShot("19a_setup_local_phone")
    }

    @Test
    fun shot19bSetupServerLogin() {
        val sampleServer =
            (enteredDashboardAddress("https://hermes.example.com") as? DashboardServerInput.Valid)?.server
        val sampleProviders =
            listOf(
                DashboardAuthProviderOption(name = "nous", displayName = "Nous Portal", supportsPassword = false),
                DashboardAuthProviderOption(name = "local", displayName = "账号密码登录", supportsPassword = true),
            )
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                    NousLoginScreen(
                        sharedCount = 0,
                        initialError = null,
                        activeServer = sampleServer,
                        servers = listOfNotNull(sampleServer),
                        onSelectServer = {},
                        onRemoveServer = {},
                        signIn = { null },
                        onCancel = {},
                        onSignedIn = {},
                        discoverProviders = { sampleProviders },
                        onDevice = {},
                        signInWithPassword = { _, _, _, _ -> null },
                    )
                }
            }
        }
        ui.waitUntil(5_000L) {
            ui.onAllNodesWithText("使用 Nous 登录", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        ui.waitForIdle()
        saveShot("19b_setup_server_login")
    }

    // =========================================================================
    // Chat & Composer 3-Way Comparison (#01a, #01b, #01c, #02-#06b, #13-#15)
    // =========================================================================

    @Test
    fun shot01aComposerVariant1TwoRow() {
        renderChat(
            "01a_composer_variant1_two_row",
            turns = 2,
            composerLayoutVariant = ComposerLayoutVariant.UnifiedTwoRow,
        )
    }

    @Test
    fun shot01bComposerVariant2CompactFooter() {
        renderChat(
            "01b_composer_variant2_compact_footer",
            turns = 2,
            composerLayoutVariant = ComposerLayoutVariant.CompactWithFooterStrip,
        )
    }

    @Test
    fun shot01cComposerVariant3MinimalSheet() {
        renderChat(
            "01c_composer_variant3_minimal_sheet",
            turns = 2,
            composerLayoutVariant = ComposerLayoutVariant.MinimalWithSheet,
        )
    }

    @Test
    fun shot02ChatHistoryJumpToLatestNoWhiteStrip() {
        renderChat("02_chat_history_jump_to_latest", turns = 12) {
            repeat(6) {
                ui.onNodeWithTag("shot-root").performTouchInput {
                    swipeDown(startY = height * 0.25f, endY = height * 0.85f)
                }
                ui.waitForIdle()
            }
            ui.onNodeWithContentDescription("回到底部").assertExists()
            // Advance Compose's virtual test clock past the 1.2s auto-hide delay so the right rail fully disappears.
            ui.mainClock.advanceTimeBy(1_800L)
            ui.waitForIdle()
            assertTrue(ui.onAllNodesWithTag("timeline-rail-trigger").fetchSemanticsNodes().isEmpty())
        }
    }

    @Test
    fun shot03ChatDark130x() {
        renderChat("03_chat_dark_130x", themeMode = HermesThemeMode.Dark, fontScale = 1.3f, turns = 2, percent = 82)
    }

    @Test
    fun shot04ModelAndReasoningPopups() {
        renderChat("04_model_popup", turns = 2) {
            ui.onNodeWithTag("session-model").performClick()
            ui.waitForIdle()
        }
    }

    @Test
    fun shot04bReasoningPopupMatteCard() {
        renderChat("04b_reasoning_popup", turns = 2, effort = "high") {
            ui.onNodeWithTag("session-reasoning").performClick()
            ui.waitForIdle()
        }
    }

    @Test
    fun shot05QueueDesktopParity() {
        val now = System.currentTimeMillis()
        val q =
            ComposerQueue(
                paused = true,
                entries =
                    listOf(
                        QueuedPrompt("q-1", "核对 APK V2/V3 签名与 16 KiB 对齐"),
                    ),
            )
        val serverRows =
            listOf(
                ServerQueueRow(
                    id = "adm-lost-1",
                    inputId = "in-lost-1",
                    text = "重启前提交的归档与日志校验任务",
                    status = "unknown",
                    transferring = false,
                    canEdit = false,
                    canSteer = false,
                    isLostUnknown = true,
                ),
            )
        val hold =
            InlineDetachedHold(
                checkDeadlineAtMs = now + 11_000L,
                firstDetectedAtMs = now - 4_000L,
            )
        renderChat(
            "05_queue_desktop_parity",
            turns = 2,
            queue = q,
            serverQueueHeld = true,
            serverQueueUnconfirmed = true,
            serverQueueCount = 2,
            serverQueueRows = serverRows,
            detachedHold = hold,
        )
    }

    @Test
    fun shot05bComposerGoalStrip() {
        renderChat(
            "05b_composer_goal_strip",
            turns = 2,
            goalSnapshot = makeSampleGoal(),
        ) {
            ui.onNodeWithTag("composer-goal-strip").performClick()
            ui.waitForIdle()
        }
    }

    @Test
    fun shot06ReadOnlyChannelUnified() {
        renderChat("06_readonly_channel_unified", turns = 2, viewOnly = true, channel = "Telegram")
    }

    @Test
    fun shot06bTopBarInlineSearch() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = ctx.getSharedPreferences("gallery-top-search-${UUID.randomUUID()}", 0)
        val usage = CommandPaletteUsageTracker(SharedPreferencesCommandPaletteUsageStore(prefs))
        val controller =
            CommandPaletteController(
                usageTracker = usage,
                context = ctx,
                onDispatchTarget = { _, _ -> },
            )
        val now = System.currentTimeMillis()
        val today = LocalDate.now()
        val nodes =
            listOf(
                ConversationTimelineNode(
                    id = "q-1",
                    turnNumber = 1,
                    serverRowId = 10L,
                    messageUid = "u1",
                    localMessageIndex = 0,
                    sentAtMs = now - 600_000L,
                    dateKey = today,
                    preview = "整理聊天输入框 3 套精简方案的视觉层级",
                    fullText = "整理聊天输入框 3 套精简方案的视觉层级",
                    loadedInTranscript = true,
                    bookmarked = true,
                ),
                ConversationTimelineNode(
                    id = "q-2",
                    turnNumber = 2,
                    serverRowId = 20L,
                    messageUid = "u2",
                    localMessageIndex = 2,
                    sentAtMs = now - 300_000L,
                    dateKey = today,
                    preview = "把右栏上下文卡片默认展开并加两段红色压缩确认",
                    fullText = "把右栏上下文卡片默认展开并加两段红色压缩确认",
                    loadedInTranscript = true,
                    bookmarked = false,
                ),
                ConversationTimelineNode(
                    id = "q-3",
                    turnNumber = 3,
                    serverRowId = 30L,
                    messageUid = "u3",
                    localMessageIndex = 4,
                    sentAtMs = now - 60_000L,
                    dateKey = today,
                    preview = "核对 APK 16 KiB 对齐与设置页分组结构",
                    fullText = "核对 APK 16 KiB 对齐与设置页分组结构",
                    loadedInTranscript = true,
                    bookmarked = true,
                ),
            )
        controller.updateSnapshot(
            CommandPaletteDataSourceSnapshot(
                connected = true,
                currentModelLabel = "deepseek-v4.1-flash:1214",
                sessions =
                    listOf(
                        CommandPaletteSessionEntry(
                            sessionId = "s-1",
                            title = "前端视觉精修预览",
                            profileId = "default",
                            profileLabel = "研发助手",
                        ),
                        CommandPaletteSessionEntry(
                            sessionId = "s-2",
                            title = "v49 发布与对齐清单",
                            profileId = "default",
                            profileLabel = "研发助手",
                        ),
                    ),
                agents =
                    listOf(
                        CommandPaletteAgentEntry("default", "研发助手", "Android 工程协作", "deepseek-v4.1-flash:1214", true),
                    ),
            ),
        )
        controller.open(initialQuestionFilter = TopSearchQuestionFilter.QuestionsOnly)
        try {
            ui.setContent {
                HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.surface)
                            .testTag("shot-root"),
                    ) {
                        TopBar(
                            title = "前端视觉精修预览",
                            instance = "本机",
                            onOpenSidebar = {},
                            onSearch = { controller.open() },
                            onBackToMessages = null,
                            minimal = false,
                            splitOpen = false,
                            onToggleSplit = null,
                            compactHeight = false,
                            botLabel = "研发助手",
                            execution = SessionDisplayStatus.Thinking,
                            botIdentity = null,
                            searchController = controller,
                            overflow = {},
                        )
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            Column(
                                Modifier.fillMaxSize().padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text("主对话内容保留在下方，搜索结果直接从顶栏向下展开。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TopSearchDropdownPanel(
                                controller = controller,
                                scopeLabel = "查本机已载入的对话、提问和功能",
                                timelineNodes = nodes,
                                questionsOnlyReadingMode = false,
                                onToggleQuestionsOnly = {},
                                onJumpToTimelineNode = {},
                                onToggleTimelineBookmark = {},
                            )
                        }
                    }
                }
            }
            ui.waitForIdle()
            saveShot("06b_topbar_inline_search")
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test
    fun shot13ComposerMorphApproval() {
        val approval =
            Part.Approval(
                requestId = "apr-49",
                command = "adb shell pm install -r /data/local/tmp/Hermes-Android-1.0.8-49-arm64.apk",
                description = "通过 PackageInstaller 覆盖安装更新",
                choices = listOf("once", "session", "deny"),
                kind = "command",
                toolName = "terminal",
                access = "read_write",
                risk = "high: modifies installed application package",
                device = ToolDevice.Phone,
            )
        val live =
            LiveTurn().apply {
                parts = listOf(approval)
                waitingApproval = true
            }
        renderChat(
            "13_composer_morph_approval",
            turns = 2,
            liveTurn = live,
        )
    }

    @Test
    fun shot14ComposerMorphClarification() {
        val clarify =
            Part.Clarify(
                requestId = "clr-49",
                questions =
                    listOf(
                        ClarifyQuestion(
                            qid = "q1",
                            question = "底部输入框默认希望优先采用哪一种排布方式？",
                            choices = listOf("方案 1 · 2 行单卡（推荐）", "方案 2 · 紧凑卡 + 盒外参数", "方案 3 · 极简 1 行 + 底弹参数"),
                            multiSelect = false,
                        ),
                    ),
                batch = false,
            )
        val live =
            LiveTurn().apply {
                parts = listOf(clarify)
                waitingApproval = true
            }
        renderChat(
            "14_composer_morph_clarify",
            turns = 2,
            liveTurn = live,
        )
    }

    @Test
    fun shot15ErrorsDeCardifiedAndDraftReturn() {
        val report =
            StructuredErrorReport(
                category = ErrorRecoveryCategory.RATE_LIMIT,
                title = "模型请求频率已达上限",
                cause = "服务商返回 429，建议稍后重试或切换模型。",
                attribution =
                    ErrorAttribution(
                        sourceKind = ErrorAttributionSource.MODEL_API,
                        providerSlug = "ollama-cloud",
                        modelId = "deepseek-v4.1-flash:1214",
                    ),
                partialState =
                    ErrorPartialExecutionState(
                        deliveryState = ErrorDeliveryState.CONFIRMED_FAILED_NO_SIDE_EFFECTS,
                        draftPreserved = true,
                    ),
                retryPolicy =
                    ErrorRetryPolicy(
                        disposition = RetryDisposition.MANUAL_RETRY_SAFE,
                        allowBlindManualRetry = true,
                        canArmAutoRetry = false,
                    ),
                actions =
                    listOf(
                        ErrorRecoveryAction(ErrorRecoveryActionKind.SWITCH_MODEL, primary = true),
                        ErrorRecoveryAction(ErrorRecoveryActionKind.RETRY_IN_PLACE),
                    ),
                httpStatus = 429,
            )
        val rewind =
            PendingRewindRecovery(
                sessionId = "sid-49",
                targetMessageId = 12L,
                draftText = "帮我重新检查 16 KiB 对齐脚本并保留原草稿",
                attachmentIds = emptyList(),
                rewoundConfirmed = true,
                reason = "发送失败，草稿已退回输入框",
                canCheckProgressOnly = false,
            )
        renderChat(
            "15_error_pill_and_draft_return",
            turns = 2,
            draftText = "帮我重新检查 16 KiB 对齐脚本并保留原草稿",
            recoveryActions = {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ErrorRecoveryCard(report = report, onAction = {})
                    PendingRewindRecoveryBanner(
                        recovery = rewind,
                        onRestoreDraft = {},
                        onDismiss = {},
                        onBringBackDraftOnly = {},
                        draftReturnedToComposer = true,
                    )
                }
            },
        )
    }

    // =========================================================================
    // Drawers & Micro-Interactions (#16a, #16b, #16c, #17a, #17b)
    // =========================================================================

    private fun renderLeftDrawer(
        name: String,
        initialScopeTab: Int = 0,
        previewDragDp: Pair<Float, Float>? = null,
        useWindowScreenshot: Boolean = false,
    ) {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(ctx.cacheDir, "gallery-upd-" + UUID.randomUUID())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val payload = ByteArray(1024) { 3 }
        val offer =
            ClientRelease(
                requireNotNull(StableBuild.from("v1.0.8-49")),
                payload.size.toLong(),
                payload.toByteString().sha256().hex(),
                "精修聊天输入、抽屉动效与设置页分级",
            )
        val routes = MutableStateFlow(NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true, metered = false))
        val services = ServiceAvailability(routes = routes)
        val updates =
            AppUpdates(
                scope,
                48,
                ReleaseLookup { _, _, _ -> offer },
                AppUpdateStore(root, { _, _, _ -> error("unused") }) { _, _ -> true },
                { true },
                {},
                services = services,
            )
        val state = ChatState()
        val now = System.currentTimeMillis()
        val s1 =
            SessionSidebarItem(
                key = "session:alpha:s1",
                title = "前端视觉精修预览",
                status = "运行中",
                selected = true,
                lastActiveAt = now,
                onSelect = {},
                sessionIds = setOf(profileSessionKey("alpha", "s1")),
                profileName = "alpha",
                sourceChannel = "gateway",
            )
        val s2 =
            SessionSidebarItem(
                key = "session:alpha:s2",
                title = "v49 覆盖安装与对齐核对",
                status = null,
                selected = false,
                lastActiveAt = now - 60_000L,
                onSelect = {},
                sessionIds = setOf(profileSessionKey("alpha", "s2")),
                profileName = "alpha",
                sourceChannel = "gateway",
                hasLocalDraft = true,
            )
        val s3 =
            SessionSidebarItem(
                key = "session:beta:s3",
                title = "每周日程整理",
                status = null,
                selected = false,
                lastActiveAt = now - 180_000L,
                onSelect = {},
                sessionIds = setOf(profileSessionKey("beta", "s3")),
                profileName = "beta",
                sourceChannel = "gateway",
            )
        val items = listOf(s1, s2, s3)
        val projects =
            listOf(
                SidebarProjectItem(
                    key = "alpha:proj-android",
                    id = "proj-android",
                    name = "Hermes Android 客户端",
                    profile = "alpha",
                    botLabel = "研发助手",
                    subtitle = "/workspace/hermes-android",
                    sessionCount = 2,
                    sessionIds = setOf(profileSessionKey("alpha", "s1"), profileSessionKey("alpha", "s2")),
                    sessions = listOf(s1, s2),
                    onOpenProject = {},
                ),
                SidebarProjectItem(
                    key = "beta:proj-schedule",
                    id = "proj-schedule",
                    name = "日常自动化与周报",
                    profile = "beta",
                    botLabel = "日程管家",
                    subtitle = "/workspace/routines",
                    sessionCount = 1,
                    sessionIds = setOf(profileSessionKey("beta", "s3")),
                    sessions = listOf(s3),
                    onOpenProject = {},
                ),
            )
        val profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("offline") },
                { NativeProfileDirectory("alpha", listOf("alpha", "beta")) },
            )
        try {
            runBlocking { updates.check().await() }
            ui.setContent {
                HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                    val density = LocalDensity.current
                    val previewOffset =
                        previewDragDp?.let { (dx, dy) ->
                            with(density) { Offset(dx.dp.toPx(), dy.dp.toPx()) }
                        }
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
                            extraItems = items,
                            serverName = "本机 Hermes",
                            serverHealth = ServerHealthSnapshot("local", ServerHealthState.HEALTHY, latencyMs = 14L),
                            botFilterOptions =
                                listOf(
                                    SidebarBotFilterOption("alpha", "研发助手"),
                                    SidebarBotFilterOption("beta", "日程管家"),
                                ),
                            mutations =
                                SidebarMutationCallbacks(
                                    onCloudPin = { _, _ -> },
                                    onRename = { _, _ -> Result.success(Unit) },
                                    onCloudArchive = { _, _ -> },
                                    onDelete = { Result.success(Unit) },
                                ),
                            projectItems = projects,
                            onCreateProject = {},
                            onManageProjects = {},
                            initialScopeTab = initialScopeTab,
                            previewUnreadDragOffset = previewOffset,
                            footer = { visible, _ ->
                                Column(Modifier.fillMaxWidth()) {
                                    SidebarUpdateBanner(onOpen = {}, updates = updates)
                                    BotProfileFooter(
                                        store = profiles,
                                        profile = "alpha",
                                        visible = visible,
                                        onSelect = {},
                                        onOpenSettings = {},
                                        showUpdateDot = false,
                                    )
                                }
                            },
                            destinations =
                                DrawerDestinations(
                                    total = UnreadSnapshot(setOf("r1", "r2", "r3")),
                                    rows =
                                        mapOf(
                                            sidebarCanonicalDedupKey(s2) to UnreadSnapshot(setOf("r1", "r2")),
                                            sidebarCanonicalDedupKey(s3) to UnreadSnapshot(setOf("r3")),
                                        ),
                                    prepareMark = { null },
                                    select = {},
                                    minimal = false,
                                    onOpenProjects = {},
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
            saveShot(name, useWindowScreenshot = useWindowScreenshot)
        } finally {
            scope.cancel()
            services.retire()
            root.deleteRecursively()
        }
    }

    @Test
    fun shot16aLeftDrawerRedesigned() {
        renderLeftDrawer("16a_left_drawer_redesigned", initialScopeTab = 0)
    }

    @Test
    fun shot16bLeftDrawerWaterdropDrag() {
        renderLeftDrawer(
            name = "16b_left_drawer_waterdrop_drag",
            initialScopeTab = 0,
            previewDragDp = 40f to 26f,
            useWindowScreenshot = true,
        )
    }

    @Test
    fun shot16cLeftDrawerProjectsTab() {
        renderLeftDrawer("16c_left_drawer_projects_tab", initialScopeTab = 2)
    }

    private fun renderRightDrawer(
        name: String,
        armedCompact: Boolean,
    ) {
        val summary =
            SessionContextSummary(
                usedTokens = 54_800,
                maxTokens = 128_000,
                percent = 43,
                usageKnown = true,
                estimated = false,
                categories =
                    listOf(
                        ContextCategorySlice("system", "系统提示", 8_400),
                        ContextCategorySlice("history", "历史消息", 28_400),
                        ContextCategorySlice("tools", "工具结果", 14_000),
                        ContextCategorySlice("attachments", "附件", 4_000),
                    ),
            )
        val btw =
            listOf(
                BtwExchange(
                    taskId = "btw-1",
                    question = "16 KiB 页对齐需要在模拟器上验证吗？",
                    answer = "需要。构建脚本与 APK 校验已检查全部原生库 16 KiB 段对齐。",
                ),
            )
        val bg =
            listOf(
                BackgroundTaskItem(
                    taskId = "bg-1",
                    prompt = "后台扫描全部 Kotlin 资源的 16 KiB 对齐状态",
                    text = "共检查 41 个原生库，全部通过 16 KiB 页对齐。",
                    pending = false,
                ),
            )
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                    ChatSidePanel(
                        owner = "gallery-right-$armedCompact",
                        enabled = true,
                        panes = setOf(SplitSecondaryPane.SUBAGENT, SplitSecondaryPane.LIBRARY, SplitSecondaryPane.CRON),
                        contextSummary = summary,
                        onCompactContext = {},
                        onOpenUsageAnalytics = {},
                        btwExchanges = btw,
                        onDismissBtw = {},
                        backgroundTasks = bg,
                        onDismissBackgroundTask = {},
                        initialCompactConfirmArmed = armedCompact,
                        secondary = { _, _ ->
                            Box(Modifier.fillMaxSize().padding(16.dp)) {
                                Text("下拉可刷新子代理与产物列表", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        },
                    ) { motion, _ ->
                        LaunchedEffect(motion) {
                            motion?.settle(true)
                        }
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface))
                    }
                }
            }
        }
        val expectedText = if (armedCompact) "确定压缩？" else "压缩上下文"
        ui.waitUntil(3_000) {
            ui.onAllNodes(hasText(expectedText, substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        saveShot(name)
    }

    @Test
    fun shot17aRightDrawerExpandedContext() {
        renderRightDrawer("17a_right_drawer_expanded_context", armedCompact = false)
    }

    @Test
    fun shot17bRightDrawerCompactConfirm() {
        renderRightDrawer("17b_right_drawer_compact_confirm", armedCompact = true)
    }

    // =========================================================================
    // Workbench Tabs (#20-#24)
    // =========================================================================

    @Test
    fun shot20WorkbenchActivity() {
        val now = System.currentTimeMillis()
        val routes = MutableStateFlow(NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true, metered = false))
        val services = ServiceAvailability(routes = routes)
        val profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("offline") },
                { NativeProfileDirectory("alpha", listOf("alpha", "beta")) },
            )
        runBlocking { profiles.refreshDirectory() }
        val directory = SessionDirectory(stored = emptyList())
        val inbox =
            listOf(
                InboxItem(
                    source = "研发助手",
                    label = "等待审批",
                    detail = "请求执行 APK 16 KiB 对齐检查脚本",
                    target = InboxTarget.Prompt("s-approve"),
                ),
            )
        val runningRow =
            MessageFeedRow(
                item =
                    SessionSidebarItem(
                        key = "session:alpha:s-run",
                        title = "API 34 视觉回归验证",
                        status = "运行中",
                        selected = false,
                        lastActiveAt = now,
                        onSelect = {},
                        profileName = "alpha",
                    ),
                summary =
                    MessageSummary(
                        preview = "正在生成全部界面截图与对比报告…",
                        time = now,
                        unread = 0,
                        status = MessageStatus.Working,
                    ),
                shelf = null,
                running = true,
            )
        val results =
            listOf(
                TaskResult(
                    source = ResultSource(ResultKind.Schedule, "beta", "job-daily", "run-1", "晨间摘要定时任务"),
                    occurred = now - 900_000L,
                    label = "已完成",
                    body = "整理了 3 项未读日程与 2 条代码评审更新。",
                    unread = true,
                ),
            )
        try {
            ui.setContent {
                HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                        WorkspaceDirectory(
                            tab = HomeTab.Activity,
                            instance = "本机 Hermes",
                            services = services,
                            profiles = profiles,
                            directory = directory,
                            inbox = inbox,
                            running = listOf(runningRow),
                            results = results,
                            deliveries = 1,
                            artifacts = emptyList(),
                            bots = listOf(SidebarBotFilterOption("alpha", "研发助手"), SidebarBotFilterOption("beta", "日程管家")),
                            onSearch = {},
                            onOpenModule = {},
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
            ui.waitForIdle()
            saveShot("20_workbench_activity")
        } finally {
            services.retire()
        }
    }

    @Test
    fun shot21WorkbenchLibrary() {
        val now = System.currentTimeMillis()
        val artifacts =
            listOf(
                SafeLibraryArtifact(
                    id = "art-1",
                    kind = LibraryArtifactKind.TABLE,
                    title = "v49 界面重构验收矩阵",
                    subtitle = "20 项评审结论与实拍状态汇总",
                    payloadText = "| 项目 | 状态 |\n|---|---|\n| 输入框 | 已完成 |",
                    sessionId = "s-1",
                    profile = "alpha",
                    sessionTitle = "前端视觉精修预览",
                    timestampMs = now - 300_000L,
                    kept = true,
                ),
                SafeLibraryArtifact(
                    id = "art-2",
                    kind = LibraryArtifactKind.TEXT,
                    title = "check_16k_alignment.py",
                    subtitle = "ELF 段页对齐校验脚本",
                    payloadText = "def check_elf(path): return True",
                    sessionId = "s-2",
                    profile = "alpha",
                    sessionTitle = "打包发布核对",
                    timestampMs = now - 3_600_000L,
                ),
                SafeLibraryArtifact(
                    id = "art-3",
                    kind = LibraryArtifactKind.DIAGRAM,
                    title = "Android 14 权限跳转清单",
                    subtitle = "通知、精确闹钟、悬浮窗与 Health Connect 入口核对",
                    payloadText = "# 权限清单",
                    sessionId = "s-3",
                    profile = "beta",
                    sessionTitle = "手机能力审计",
                    timestampMs = now - 7_200_000L,
                ),
            )
        val actions =
            LibraryActions(
                owner = "gallery",
                canRead = { true },
                jump = {},
                setKept = { _, _ -> true },
                dismiss = { true },
                undo = { true },
                downloadable = { false },
                download = { error("unused") },
            )
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                    LibraryArtifactsScreen(artifacts = artifacts, actions = actions, onBack = {})
                }
            }
        }
        ui.waitForIdle()
        saveShot("21_workbench_library")
    }

    @Test
    fun shot22WorkbenchScheduledTasks() {
        val jobsJson =
            """
            [
              {
                "id": "a1b2c3d4e501",
                "name": "每日研发进度早报",
                "prompt": "总结昨日提交、待处理审批与今日构建状态",
                "schedule": {"kind": "cron", "expr": "0 9 * * 1-5", "display": "工作日 09:00"},
                "enabled": true,
                "state": "scheduled",
                "next_run_at": "2026-12-25T09:00:00+08:00",
                "last_run_at": "2026-12-24T09:00:00+08:00",
                "last_status": "ok",
                "profile": "alpha",
                "deliver": "local"
              },
              {
                "id": "a1b2c3d4e502",
                "name": "周末磁盘与依赖体检",
                "prompt": "检查依赖更新与构建缓存占用",
                "schedule": {"kind": "cron", "expr": "0 10 * * 6", "display": "每周六 10:00"},
                "enabled": false,
                "state": "paused",
                "profile": "alpha",
                "deliver": "local"
              }
            ]
            """.trimIndent()
        val http =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val body = if (req.url.encodedPath.endsWith("/runs")) """{"runs":[],"limit":20}""" else jobsJson
                    Response
                        .Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(body.toResponseBody())
                        .build()
                }.build()
        val client = ScheduledTaskClient("https://gallery.invalid/".toHttpUrl(), http, "alpha")
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                    ScheduledTasksScreen(
                        client = client,
                        onBack = {},
                        onUnauthorized = {},
                        executionBot = "alpha",
                        authorizedBots = listOf("alpha" to "研发助手"),
                    )
                }
            }
        }
        ui.waitUntil(5_000L) {
            ui.onAllNodesWithText("每日研发进度早报", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        saveShot("22_workbench_scheduled_tasks")
    }

    @Test
    fun shot23WorkbenchKanban() {
        val snapshot =
            KanbanBoardSnapshot(
                available = true,
                boards =
                    listOf(
                        KanbanBoardSummary("v49-release", "v1.0.8-49 发布看板", taskCount = 4, isCurrent = true),
                    ),
                activeBoardSlug = "v49-release",
                columns = listOf("in_progress", "todo", "done"),
                tasksByColumn =
                    mapOf(
                        "in_progress" to
                            listOf(
                                KanbanTaskCard(
                                    id = "t-1",
                                    title = "统一聊天区气泡按钮与顶部原地搜索",
                                    status = "in_progress",
                                    priority = 1,
                                    assignee = "研发助手",
                                    summaryPreview = "常规聊天与只读外部频道按钮严格统一，顶栏原地展开搜索。",
                                    commentCount = 3,
                                    activeRunId = "run-1",
                                ),
                                KanbanTaskCard(
                                    id = "t-2",
                                    title = "左抽屉红球水滴动画与原地项目列表",
                                    status = "in_progress",
                                    priority = 2,
                                    assignee = "设计助手",
                                    summaryPreview = "未读红球直接替代「全部」，支持贝塞尔水滴拉扯与消散。",
                                    commentCount = 2,
                                ),
                            ),
                        "todo" to
                            listOf(
                                KanbanTaskCard(
                                    id = "t-3",
                                    title = "真机签名与 16 KiB 对齐终检",
                                    status = "todo",
                                    priority = 1,
                                    assignee = "发布管家",
                                    summaryPreview = "预览板拍板后构建正式签名 APK。",
                                ),
                            ),
                        "done" to
                            listOf(
                                KanbanTaskCard(
                                    id = "t-4",
                                    title = "升级原生 PackageInstaller 覆盖安装",
                                    status = "done",
                                    priority = 1,
                                    assignee = "研发助手",
                                    summaryPreview = "解决 MIUI / Android 14 解析错误。",
                                ),
                            ),
                    ),
            )
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                    KanbanBoardScreen(
                        snapshot = snapshot,
                        onBack = {},
                        authorizedBots = listOf("alpha" to "研发助手", "beta" to "日程管家"),
                    )
                }
            }
        }
        ui.waitForIdle()
        saveShot("23_workbench_kanban")
    }

    @Test
    fun shot24WorkbenchAnalytics() {
        val snapshot =
            AnalyticsDashboardSnapshot(
                periodDays = 7,
                totalTokens = 1_482_300L,
                totalCostUsd = 3.42,
                totalSessions = 28,
                daily =
                    listOf(
                        DailyUsagePoint("12-18", 120_000L, 48_000L, 0.38),
                        DailyUsagePoint("12-19", 185_000L, 62_000L, 0.56),
                        DailyUsagePoint("12-20", 96_000L, 34_000L, 0.29),
                        DailyUsagePoint("12-21", 210_000L, 74_000L, 0.64),
                        DailyUsagePoint("12-22", 164_000L, 58_000L, 0.49),
                        DailyUsagePoint("12-23", 198_000L, 67_000L, 0.58),
                        DailyUsagePoint("12-24", 128_300L, 38_000L, 0.48),
                    ),
                models =
                    listOf(
                        ModelUsageBreakdown("deepseek-v4.1-flash:1214", "ollama-cloud", 680_000L, 210_000L, 180_000L, 94, 42, 1.42),
                        ModelUsageBreakdown("claude-sonnet-4-6", "anthropic", 310_000L, 122_300L, 95_000L, 31, 18, 1.68),
                        ModelUsageBreakdown("qwen3-coder-480b", "ollama-cloud", 111_000L, 49_000L, 24_000L, 19, 9, 0.32),
                    ),
                topTools = listOf("terminal" to 46, "read_file" to 38, "search_files" to 21),
                topSkills = listOf("android-verify" to 12, "release-check" to 7),
                confirmed = true,
            )
        val liveMetrics =
            SessionLiveMetrics(
                model = "deepseek-v4.1-flash:1214",
                activeProfile = "alpha",
                reasoningEffort = "high",
                cacheReadTokens = 18_400L,
                cacheHitRate = 0.64,
                contextUsedTokens = 54_800,
                contextWindowTokens = 128_000,
                tokensPerSecond = 48.6,
            )
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                    AnalyticsScreen(
                        snapshot = snapshot,
                        liveMetrics = liveMetrics,
                        onBack = {},
                    )
                }
            }
        }
        ui.waitForIdle()
        saveShot("24_workbench_analytics")
    }

    // =========================================================================
    // Redesigned Settings Screens (#25-#31, #18)
    // =========================================================================

    @Test
    fun shot25SettingsHome() {
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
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
                        modelSummary = "deepseek-v4.1-flash:1214",
                        appearanceSummary = "窗光 · 浅色",
                        appVersion = "1.0.8-49",
                    )
                }
            }
        }
        ui.waitForIdle()
        saveShot("25_settings_home")
    }

    @Test
    fun shot26SettingsAppearanceTheme() {
        val active = HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)
        ui.setContent {
            HermesTheme(active) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                    ThemeGalleryScreen(
                        activePack = active,
                        installedPacks =
                            listOf(
                                HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light),
                                HermesThemePackSpec(themePack = HermesThemePack.Paper, themeMode = HermesThemeMode.Light),
                                HermesThemePackSpec(themePack = HermesThemePack.Forest, themeMode = HermesThemeMode.Dark),
                            ),
                        onApplyPack = {},
                        onInstallPacks = {},
                        onRemoveInstalled = {},
                        onBack = {},
                    )
                }
            }
        }
        ui.waitForIdle()
        saveShot("26_settings_appearance_theme")
    }

    @Test
    fun shot27SettingsMobileGrants() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val storage = SharedPreferencesMobileGrantStorage(ctx)
        val subject = MobileGrantSubject("https://hermes.local", "acct-${UUID.randomUUID()}", "dev-api34", "default")
        val store = MobileGrantStore(storage)
        val coordinator = MobileExecutionCoordinator(store)
        try {
            store.upsert(
                MobileCapabilityGrant(
                    subject = subject,
                    capability = MobileCapability.CALENDAR,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                    dataScope = MobileDataScope(calendarIds = setOf("1")),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    allowBackground = true,
                    createdAtWallMs = System.currentTimeMillis(),
                ),
            )
            store.upsert(
                MobileCapabilityGrant(
                    subject = subject,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                    dataScope =
                        MobileDataScope(
                            fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS,
                            fileRoots = setOf("content://tree/work-notes"),
                        ),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = System.currentTimeMillis(),
                ),
            )
            ui.setContent {
                HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.surface)
                            .verticalScroll(rememberScrollState())
                            .testTag("shot-root"),
                    ) {
                        HermesPageTopBar(title = "手机能力与权限", onBack = {})
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                            MobileGrantPolicyOverview(
                                subject = subject,
                                store = store,
                                coordinator = coordinator,
                                availableCalendars = listOf(DeviceCalendar(1L, "工作日程")),
                                availableFolderRoots = listOf("content://tree/work-notes"),
                                osPermissionSnapshotOverride =
                                    MobileGrantOsPermissionSnapshot(
                                        calendarReadGranted = true,
                                        calendarWriteGranted = true,
                                    ),
                                botDisplayName = "日常助手",
                            )
                        }
                    }
                }
            }
            ui.waitForIdle()
            saveShot("27_settings_mobile_grants")
        } finally {
            storage.remove(subject.storageKey())
        }
    }

    @Test
    fun shot28SettingsModelsProviders() {
        val http =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val reply =
                        when (req.url.encodedPath) {
                            "/api/providers/custom-endpoints" ->
                                """{"ok":true,"endpoints":[{"name":"ollama-local","base_url":"http://127.0.0.1:11434/v1","model":"deepseek-v4.1-flash:1214","active":true}]}"""
                            else -> "{}"
                        }
                    Response
                        .Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(reply.toResponseBody())
                        .build()
                }.build()
        val client = ProviderManagementClient("https://gallery.invalid/".toHttpUrl(), http) { "default" }
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                    ProviderManagementScreen(client = client, profile = "default", onBack = {})
                }
            }
        }
        ui.waitForIdle()
        saveShot("28_settings_models_providers")
    }

    @Test
    fun shot29SettingsMemoryStarMap() {
        val http =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val reply =
                        when (req.url.encodedPath) {
                            "/api/memory" ->
                                """
                                {
                                  "active": "builtin",
                                  "builtin_files": {"memory": 842, "user": 416},
                                  "providers": [
                                    {"name": "builtin", "description": "内置 Markdown 记忆文件", "available": true, "configured": true, "status": "active"}
                                  ]
                                }
                                """.trimIndent()
                            "/api/config" ->
                                """{"memory":{"memory_enabled":true,"user_profile_enabled":true,"memory_char_limit":2200,"user_char_limit":1375,"provider":"builtin"}}"""
                            "/api/learning/graph" ->
                                """
                                {
                                  "nodes": [
                                    {"id": "memory:memory:0:fp1", "kind": "memory", "memory_source": "memory", "label": "视觉设计准则"},
                                    {"id": "memory:memory:1:fp2", "kind": "memory", "memory_source": "memory", "label": "Android 构建规范"},
                                    {"id": "memory:profile:0:fp3", "kind": "memory", "memory_source": "profile", "label": "日常协作习惯"}
                                  ],
                                  "memory": [
                                    {"source": "memory", "title": "视觉设计准则", "body": "优先纯哑光色阶与直接操作，拒绝玻璃遮罩与多余确认弹窗。", "fingerprint": "fp1"},
                                    {"source": "memory", "title": "Android 构建规范", "body": "最低 API 34，发布前验证 16 KiB 对齐与 V2/V3 签名。", "fingerprint": "fp2"},
                                    {"source": "profile", "title": "日常协作习惯", "body": "偏好精炼直给的结果汇报，所有截图先放本地预览板验收。", "fingerprint": "fp3"}
                                  ],
                                  "edges": []
                                }
                                """.trimIndent()
                            else -> "{}"
                        }
                    Response
                        .Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(reply.toResponseBody())
                        .build()
                }.build()
        val client = MemoryEditorClient("https://gallery.invalid/".toHttpUrl(), http) { NativeAccountIdentity("gallery", "nous") }
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                    MemoryEditorScreen(
                        profile = "default",
                        client = client,
                        onOpenStarMap = {},
                        onBack = {},
                    )
                }
            }
        }
        ui.waitUntil(5_000L) {
            ui.onAllNodesWithText("视觉设计准则", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        saveShot("29_settings_memory_starmap")
    }

    @Test
    fun shot30SettingsSkillsPlugins() {
        val http =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val reply =
                        when (req.url.encodedPath) {
                            "/api/tools/toolsets" ->
                                """
                                {
                                  "toolsets": [
                                    {"name": "terminal", "label": "终端与构建", "description": "执行命令、脚本与测试验证", "platform": "local", "platform_label": "本机", "enabled": true, "available": true, "configured": true, "tools": ["terminal", "process"]},
                                    {"name": "files", "label": "工作区文件", "description": "读取、搜索与编辑代码仓库", "platform": "local", "platform_label": "本机", "enabled": true, "available": true, "configured": true, "tools": ["read_file", "write_file", "search_files"]},
                                    {"name": "calendar", "label": "手机日历与提醒", "description": "在授权范围内读取和创建日程", "platform": "android", "platform_label": "手机能力", "enabled": true, "available": true, "configured": true, "tools": ["calendar_list_events", "calendar_create_event"]}
                                  ]
                                }
                                """.trimIndent()
                            "/api/tools/terminal/backends" ->
                                """{"current": "local", "backends": [{"name": "local", "label": "本机 Shell", "available": true}]}"""
                            else -> "{}"
                        }
                    Response
                        .Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(reply.toResponseBody())
                        .build()
                }.build()
        val client =
            CapabilityManagementClient(
                origin = "https://gallery.invalid/".toHttpUrl(),
                client = http,
                identity = { NativeAccountIdentity("gallery", "nous") },
            )
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                    PluginCenterScreen(profile = "default", client = client, onBack = {})
                }
            }
        }
        ui.waitUntil(5_000L) {
            ui.onAllNodesWithText("终端与构建", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        saveShot("30_settings_skills_plugins")
    }

    @Test
    fun shot31SettingsServersDiagnostics() {
        val state =
            SystemDiagnosticsUiState(
                serverLabel = "本机 Hermes",
                profileLabel = "研发助手",
                status =
                    SystemStatusSnapshot(
                        version = "1.0.8",
                        releaseDate = "2026-12-20",
                        overall = "ok",
                        gatewayRunning = true,
                        gatewayState = "running",
                        gatewayBusy = false,
                        gatewayDrainable = true,
                        gatewayMode = "local",
                        gatewayExitReason = null,
                        gatewayHeartbeatStaleSeconds = 0,
                        gatewaySharedWith = emptyList(),
                        activeAgents = 2,
                        activeSessions = 4,
                        configFileTooling = true,
                        canUpdateHermes = false,
                        authRequired = false,
                        nousSessionValid = true,
                        profiles = listOf("alpha", "beta"),
                        parkedProfiles = emptyList(),
                        components =
                            listOf(
                                SystemComponentHealth("Gateway", "ok", "127.0.0.1:8765 · 14ms"),
                                SystemComponentHealth("模型路由", "ok", "Ollama Cloud 已就绪"),
                            ),
                        gatewayPlatforms = mapOf("android" to "connected"),
                    ),
                health = SystemHealthSnapshot(true, "1.0.8", "v1.0.8", "085d21b", false),
                stats =
                    SystemHostStats(
                        system = "Android",
                        release = "14",
                        arch = "arm64-v8a",
                        hostname = "pixel-local",
                        pythonVersion = "3.12.8",
                        hermesVersion = "1.0.8",
                        cpuCount = 8,
                        cpuPercent = 18.4,
                        loadAvg = listOf(0.42, 0.38, 0.31),
                        uptimeSeconds = 86_400L,
                        memory = SystemMemoryStats(8_000_000_000L, 3_200_000_000L, 4_800_000_000L, 40.0),
                        disk = SystemDiskStats(128_000_000_000L, 54_000_000_000L, 74_000_000_000L, 42.2),
                        process = SystemProcessStats(4120, 180_000_000L, 1_700_000_000L, 12),
                        psutilAvailable = true,
                    ),
                doctorFindings =
                    listOf(
                        DiagnosticFinding(
                            severity = DiagnosticSeverity.PASS,
                            title = "网关通信与本地存储正常",
                            detail = "未发现配置冲突或权限失效项。",
                        ),
                    ),
            )
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                    SystemDiagnosticsScreen(state = state, onBack = {})
                }
            }
        }
        ui.waitForIdle()
        saveShot("31_settings_servers_diagnostics")
    }

    @Test
    fun shot18AppUpdateSheet() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(ctx.cacheDir, "gallery-sheet-" + UUID.randomUUID())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val payload = ByteArray(2048) { 9 }
        val offer =
            ClientRelease(
                requireNotNull(StableBuild.from("v1.0.8-49")),
                payload.size.toLong(),
                payload.toByteString().sha256().hex(),
                "- 统一聊天输入与气泡操作栏，右侧时间轴静止自动隐藏\n- 顶栏原地展开搜索，左抽屉红球水滴消除与项目分段\n- 重排本地设置与系统设置页分组",
            )
        val routes = MutableStateFlow(NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true, metered = false))
        val services = ServiceAvailability(routes = routes)
        val updates =
            AppUpdates(
                scope,
                48,
                ReleaseLookup { _, _, _ -> offer },
                AppUpdateStore(root, { _, _, _ -> error("unused") }) { _, _ -> true },
                { true },
                {},
                initialAutomatic = false,
                services = services,
            )
        try {
            runBlocking { updates.check().await() }
            ui.setContent {
                HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                        AppUpdateSheet(updates = updates, dismiss = {})
                    }
                }
            }
            ui.waitForIdle()
            saveShot("18_app_update_sheet", useWindowScreenshot = true)
        } finally {
            scope.cancel()
            services.retire()
            root.deleteRecursively()
        }
    }

    // =========================================================================
    // Loading, Empty States, Process Blocks & Banners (#07, #08, #09, #11, #12)
    // =========================================================================

    @Test
    fun shot07LoadingChatAndWaiting() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val dir = File(inst.targetContext.cacheDir, "v49_preview_shots").apply { mkdirs() }
        ui.mainClock.autoAdvance = false
        try {
            ui.setContent {
                HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                    val p = LocalPalette.current
                    Column(
                        Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.surface)
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp)
                            .testTag("shot-root"),
                        verticalArrangement = Arrangement.spacedBy(18.dp),
                    ) {
                        Text(sectionLabel("L01 · 对话等待三点（ResponseWaitingDots）"), fontWeight = FontWeight.SemiBold)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surfaceContainerLow, RoundedCornerShape(16.dp))
                                .padding(14.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ResponseWaitingDots(p, description = "正在等待回复")
                            Text("正在等待回复（无文字时仅展示三点）", style = MaterialTheme.typography.bodySmall)
                        }
                        Text(sectionLabel("L03 · 通用设置加载圆环（SettingsProgress）"), fontWeight = FontWeight.SemiBold)
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surfaceContainerLow, RoundedCornerShape(16.dp))
                                .padding(12.dp),
                        ) {
                            SettingsProgress()
                        }
                        Text(sectionLabel("L15 · 新会话空态品牌圆底（纯哑光）"), fontWeight = FontWeight.SemiBold)
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            HermesEmptyStateArt(size = 96.dp, contentDescription = "暂无消息")
                        }
                        Text(sectionLabel("L09 · 产物封面占位（surfaceContainerLow）"), fontWeight = FontWeight.SemiBold)
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surfaceContainerLow, RoundedCornerShape(15.dp))
                                .padding(vertical = 42.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            ResponseWaitingDots(p, description = "正在生成预览")
                        }
                    }
                }
            }
            ui.mainClock.advanceTimeByFrame()
            ui.mainClock.advanceTimeBy(360L)
            val bmp = ui.onNodeWithTag("shot-root").captureToImage().asAndroidBitmap()
            FileOutputStream(File(dir, "07_loading_chat_and_waiting.png")).use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    @Test
    fun shot08EmptyStatesAndCodeBlockNoFog() {
        val sampleCode =
            (1..20).joinToString("\n") { i ->
                "val line$i = checkAlignment(pageSize = 16384, step = $i)"
            }
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface)
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp)
                        .testTag("shot-root"),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(sectionLabel("L16 · 统一空态卡片（HermesEmptyState）"), fontWeight = FontWeight.SemiBold)
                    HermesEmptyState(
                        icon = HermesIcon.Folder,
                        title = "这台手机还没有保存对话成果",
                        description = "长按对话里的消息或导出文件后，会按收藏与最近整理在这里。",
                        primaryAction = HermesBannerAction("查看全部", onClick = {}),
                    )
                    Text(sectionLabel("L17 · 工作台插画空态（WorkbenchEmpty）"), fontWeight = FontWeight.SemiBold)
                    WorkbenchEmpty(label = "还没有定时任务", schedule = true)
                    Text(sectionLabel("代码块折叠（已去底部渐变遮罩）"), fontWeight = FontWeight.SemiBold)
                    HermesBoundedCodeBlock(
                        code = sampleCode,
                        language = "kotlin",
                        onCopy = {},
                        foldLineThreshold = 8,
                    )
                }
            }
        }
        ui.waitForIdle()
        saveShot("08_loading_cards_and_empty_states")
    }

    @Test
    fun shot09ToolReasoningMoaBlocks() {
        val tool =
            Part.Tool(
                callId = "t-1",
                name = "terminal",
                status = "done",
                preview = "zipalign -c -P 16 4 app-release.apk",
                result = (1..10).joinToString("\n") { "OK  lib/arm64-v8a/libmod_$it.so (65536 aligned)" },
                durationMs = 420L,
                failed = false,
                open = true,
                truncated = true,
                device = ToolDevice.Phone,
            )
        val reasoning =
            listOf(
                Part.Reasoning(
                    segmentId = 1,
                    text = "先核对工具日志是否仍有底部渐变遮罩，再把 MoA 参考草稿收敛为正文上方的默认折叠过程块。",
                    startedAtMs = System.currentTimeMillis() - 3_000L,
                    done = true,
                    durationMs = 1_240L,
                    userExpanded = true,
                ),
            )
        val moaRefs =
            listOf(
                MoaReferenceOutput(0, "deepseek-v4.1-flash", "建议将输入框收拢为 2 行单卡，避免 3 行底部空洞。"),
                MoaReferenceOutput(1, "claude-sonnet-4-6", "审批与澄清由底部输入容器原地变形承载，保持单焦点。"),
            )
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                val p = LocalPalette.current
                Column(
                    Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface)
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp)
                        .testTag("shot-root"),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(sectionLabel("思考过程 + 工具输出 + MoA 参考草稿折叠块"), fontWeight = FontWeight.SemiBold)
                    ReasoningBlock(p = p, segments = reasoning, defaultOpen = true)
                    ToolBlock(p = p, part = tool, truncated = true, truncatedSizeHint = "截断预览", onToggle = {})
                    MoaReferencesBlock(
                        p = p,
                        references = moaRefs,
                        aggregator = "deepseek-v4.1-flash",
                        defaultOpen = true,
                    )
                }
            }
        }
        ui.waitForIdle()
        saveShot("09_tool_reasoning_moa_blocks")
    }

    @Test
    fun shot11MobileLiveBannerSlim() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val store = MobileGrantStore(SharedPreferencesMobileGrantStorage(ctx))
        val coordinator = MobileExecutionCoordinator(store)
        val runId = UUID.randomUUID().toString()
        val subject = MobileGrantSubject("https://demo.local", "acct-$runId", "dev-demo", "default")
        val request =
            MobileActionAccessRequest(
                subject = subject,
                capability = MobileCapability.CALENDAR,
                operation = MobileOperationType.READ,
                actionName = "calendar_list_events",
                requestId = "req-live-$runId",
                nowWallMs = System.currentTimeMillis(),
                taskId = "task-1",
            )
        val handle =
            coordinator.begin(
                request = request,
                grant = null,
                autonomous = true,
                scopeSummary = "今天至明天",
                initialStatus = MobileExecutionStatus.RUNNING,
                onCancel = {},
            )
        try {
            assertTrue(handle != null)
            ui.setContent {
                HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(16.dp)
                            .testTag("shot-root"),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Text(sectionLabel("H28 · 手机能力实时执行单行条（结束后自动消失）"), fontWeight = FontWeight.SemiBold)
                        MobileLiveExecutionBanner(subject = subject, coordinator = coordinator)
                    }
                }
            }
            ui.waitForIdle()
            saveShot("11_mobile_live_banner_slim")
        } finally {
            coordinator.revokeSubject(subject)
        }
    }

    @Test
    fun shot12StateBannersAndNoticeMatrix() {
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface)
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp)
                        .testTag("shot-root"),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(sectionLabel("H31 · HermesStateBanner（5 色阶哑光）"), fontWeight = FontWeight.SemiBold)
                    HermesStateBanner("中性提示", HermesStateTone.Neutral, subtitle = "仅本地缓存可查看", badgeText = "离线")
                    HermesStateBanner("需要注意", HermesStateTone.Warn, subtitle = "部分结果待核对", badgeText = "2 项")
                    HermesStateBanner(
                        "操作未完成",
                        HermesStateTone.Error,
                        subtitle = "可仅重试失败项",
                        actions = listOf(HermesBannerAction("重试失败项", onClick = {}, destructive = true)),
                    )
                    HermesStateBanner("已完成", HermesStateTone.Ok, subtitle = "已保存到本机")
                    HermesStateBanner("任务运行中", HermesStateTone.Live, badgeText = "00:18", showLivePulseDot = true)
                    Text(sectionLabel("H37 · SettingsNoticeCard（语义图标）"), fontWeight = FontWeight.SemiBold)
                    SettingsNoticeCard("中性说明：默认关闭自动下载", tone = HermesBadgeTone.Neutral)
                    SettingsNoticeCard("操作成功：配置已保存", tone = HermesBadgeTone.Success)
                    SettingsNoticeCard("警告提示：当前处于计费网络", tone = HermesBadgeTone.Warning)
                    SettingsNoticeCard("错误提示：签名校验未通过", tone = HermesBadgeTone.Danger)
                }
            }
        }
        ui.waitForIdle()
        saveShot("12_state_banners_matrix")
    }
}
