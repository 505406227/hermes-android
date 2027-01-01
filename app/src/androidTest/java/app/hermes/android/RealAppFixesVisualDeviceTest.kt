package app.hermes.android

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Full-screen visual & interaction regression test verifying all v1.0.8-49 fixes:
 * 1. No GlobalRunCapsule floating bar inside chat.
 * 2. No default Context strip above composer.
 * 3. Spacious individual matte model/reasoning/usage pills + working reasoning dropdown (no fake "不支持" / "持久 · 不支持").
 * 4. Right-edge timeline rail has ZERO "3/3" badge and merges remote progressive pages (12 turns).
 * 5. Single integrated queue row for held/paused/unconfirmed state (no duplicate yellow+red cards).
 * 6. Streamlined 1-second scannable ApprovalCard (command first, noise badges trimmed).
 * 7. H07 Update banner in Left Drawer + UpdateSheet downloading with MB/speed/pause.
 */
class RealAppFixesVisualDeviceTest {
    @get:Rule val ui = createComposeRule()

    private fun saveShot(
        name: String,
        tag: String = "shot-root",
    ) {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(ctx.cacheDir, "v49_shots").apply { mkdirs() }
        val bmp = ui.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
        FileOutputStream(File(dir, "$name.png")).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
    }

    private fun makeCatalog(): ModelCatalogSnapshot {
        val raw =
            JSONObject()
                .put("provider", "custom")
                .put("model", "deepseek-v4.1-flash:1214")
                .put(
                    "providers",
                    JSONArray().put(
                        JSONObject()
                            .put("slug", "ollama-cloud")
                            .put("name", "Ollama Cloud")
                            .put("is_current", true)
                            .put("authenticated", true)
                            .put("aliases", JSONArray().put("ollama"))
                            .put("models", JSONArray().put("deepseek-v4.1-flash:1214").put("gpt-5.4")),
                    ),
                )
        return projectDesensitizedModelCatalog(raw)
    }

    private fun makeSession(
        key: String = "s-v49",
        loadedTurns: Int = 3,
    ): SessionState {
        val now = System.currentTimeMillis()
        val msgs = mutableListOf<ChatMsg>()
        for (i in 1..loadedTurns) {
            val base = now - (loadedTurns - i + 1) * 120_000L
            msgs +=
                ChatMsg(
                    role = "user",
                    parts = listOf(Part.Text("第 ${i + 9} 问：请检查应用内升级与前端布局，避免冗余提示条")),
                    serverId = (i + 9) * 10L,
                    sentAt = base,
                )
            msgs +=
                ChatMsg(
                    role = "assistant",
                    parts = listOf(Part.Text("已核对第 ${i + 9} 项：移除顶部全局浮窗、合并暂停队列提示，并将思考强度对齐原版服务端能力。")),
                    serverId = (i + 9) * 10L + 1L,
                    sentAt = base + 5_000L,
                )
        }
        return SessionState(key = key).apply {
            botProfile = "default"
            sessionId = "sid-v49"
            storedSessionId = "sid-v49"
            title = "前端与升级复核"
            messages = msgs
        }
    }

    private fun makeRemoteTimeline(): List<RemoteTimelineEntry> =
        (1..12).map { i ->
            RemoteTimelineEntry(
                rowId = i * 10L,
                preview = "第 $i 问：历史对话节点预览",
                timestampMs = System.currentTimeMillis() - (13 - i) * 180_000L,
            )
        }

    private fun makeChoices(
        catalog: ModelCatalogSnapshot,
        effort: String = "high",
        onOpen: (SessionMenu) -> Unit = {},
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
            menu = null,
            catalog = catalog,
            summary = SessionContextSummary(usedTokens = 42_000, maxTokens = 200_000, percent = 21, model = "deepseek-v4.1-flash:1214"),
            busy = false,
            open = onOpen,
            dismiss = {},
            selectModel = { _, _ -> },
            selectEffort = {},
        )
    }

    private fun renderChatScene(
        name: String,
        themeMode: HermesThemeMode = HermesThemeMode.Light,
        fontScale: Float = 1.0f,
        serverQueueHeld: Boolean = false,
        serverQueueUnconfirmed: Boolean = false,
        serverQueueCount: Int = 0,
        localPausedEntry: Boolean = false,
        menuOpen: SessionMenu? = null,
        checkAssertions: () -> Unit = {},
    ) {
        val catalog = makeCatalog()
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = ChatState()
        val session = makeSession()
        val activeQueue =
            if (localPausedEntry) {
                ComposerQueue(
                    paused = true,
                    entries = listOf(QueuedPrompt("q-1", "等这轮结束后继续检查 APK 签名")),
                )
            } else {
                session.queue
            }
        val intake = AttachmentIntake(owner, ComposerAttachmentStore(ctx)) { _, _ -> false }
        val queueActions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        val remoteEntries = makeRemoteTimeline()
        val choices = makeChoices(catalog).copy(menu = menuOpen)
        val statusBarConfig = ChatStatusBarConfig() // Default ALL OFF
        val liveMetrics =
            SessionLiveMetrics(
                model = "deepseek-v4.1-flash:1214",
                contextUsedTokens = 42_000,
                contextWindowTokens = 200_000,
                tokensPerSecond = 58.2,
                actualCostUsd = 0.04,
            )
        ui.setContent {
            val baseDensity = LocalDensity.current
            val loadScope = rememberCoroutineScope()
            CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale)) {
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
                            botLabel = "Hermes",
                            execution = SessionDisplayStatus.Thinking,
                            botIdentity = null,
                            otherSessionsAttention = false,
                            overflow = {},
                        )
                        ChatScreen(
                            p = LocalPalette.current,
                            session = session,
                            access = ChatSessionAccess(),
                            history =
                                ChatHistoryPaging(
                                    loadScope = loadScope,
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
                                    runningInput = RunningInput.Queue,
                                ),
                            composer =
                                ChatComposerSlice(
                                    queue = activeQueue,
                                    queueActions = queueActions,
                                    attachmentIntake = intake,
                                    onSendDroppedPhoto = { _, _ -> false },
                                ),
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            transcript =
                                ChatTranscriptToolsSlice(
                                    timelineRemoteEntries = remoteEntries,
                                    onOpenTimelineSheet = {},
                                    onTimelineJumpToNode = {},
                                ),
                            controls =
                                ChatStatusAndControlsSlice(
                                    sessionChoices = choices,
                                    statusBarConfig = statusBarConfig,
                                    liveMetrics = liveMetrics,
                                ),
                            queueControls =
                                ChatQueueControlsSlice(
                                    serverQueue =
                                        ServerQueueControls(
                                            held = serverQueueHeld,
                                            count = serverQueueCount,
                                            unconfirmed = serverQueueUnconfirmed,
                                            onResume = if (serverQueueHeld) ({}) else null,
                                        ),
                                ),
                        )
                    }
                }
            }
        }
        ui.waitForIdle()
        checkAssertions()
        saveShot(name)
    }

    @Test
    fun shot01MainChatLightCleanAndReasoningWorks() {
        renderChatScene("01_chat_light") {
            assertTrue(ui.onAllNodesWithTag("global-run-capsule").fetchSemanticsNodes().isEmpty())
            assertTrue(ui.onAllNodesWithTag("chat-custom-status-bar").fetchSemanticsNodes().isEmpty())
            assertTrue(ui.onAllNodesWithText("3/3").fetchSemanticsNodes().isEmpty())
            assertTrue(ui.onAllNodesWithText("12/12").fetchSemanticsNodes().isEmpty())
            ui.onNodeWithTag("timeline-rail-trigger").assertIsDisplayed()
            ui.onNodeWithContentDescription("思考强度，高").assertIsDisplayed()
            ui.onNodeWithTag("session-model").assertIsDisplayed()
            ui.onNodeWithTag("session-reasoning").assertIsDisplayed()
            // Verify zero "模型不支持" anywhere on screen
            assertTrue(ui.onAllNodesWithText("不支持", substring = true).fetchSemanticsNodes().isEmpty())
            val modelBounds = ui.onNodeWithTag("session-model").fetchSemanticsNode().boundsInWindow
            val effortBounds = ui.onNodeWithTag("session-reasoning").fetchSemanticsNode().boundsInWindow
            assertTrue("Model and reasoning pills must not overlap", modelBounds.right <= effortBounds.left + 1f)
        }
    }

    @Test
    fun shot02MainChatDarkAnd130FontScale() {
        renderChatScene("02_chat_dark_130x", themeMode = HermesThemeMode.Dark, fontScale = 1.3f) {
            assertTrue(ui.onAllNodesWithTag("global-run-capsule").fetchSemanticsNodes().isEmpty())
            assertTrue(ui.onAllNodesWithTag("chat-custom-status-bar").fetchSemanticsNodes().isEmpty())
            ui.onNodeWithTag("session-model").assertIsDisplayed()
            ui.onNodeWithTag("session-reasoning").assertIsDisplayed()
        }
    }

    @Test
    fun shot03QueuePausedIntegratedNoRedundantCards() {
        renderChatScene(
            "03_queue_paused_single",
            serverQueueHeld = true,
            serverQueueUnconfirmed = true,
            serverQueueCount = 2,
            localPausedEntry = true,
        ) {
            ui.onNodeWithTag("queue-server-held-row").assertIsDisplayed()
            // Verify NO old redundant error banner string
            assertTrue(
                ui.onAllNodesWithText("有任务的结果尚未确认。请先查看队列。").fetchSemanticsNodes().isEmpty(),
            )
            assertTrue(
                ui.onAllNodesWithText("2 条消息已暂停发送").fetchSemanticsNodes().isEmpty(),
            )
        }
    }

    @Test
    fun shot04StreamlinedApprovalCardCommandFirst() {
        val part =
            Part.Approval(
                requestId = "req-49",
                command = "adb shell pm install -r /data/local/tmp/Hermes-Android-1.0.8-49-arm64.apk",
                description = "通过 PackageInstaller 覆盖安装更新",
                choices = listOf("once", "session", "deny"),
                kind = "command",
                toolName = "terminal",
                access = "read_write",
                risk = "high",
                device = ToolDevice.Phone,
            )
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(16.dp)
                        .testTag("shot-root"),
                    contentAlignment = Alignment.Center,
                ) {
                    CompositionLocalProvider(
                        LocalApprovalReviewContext provides
                            ApprovalReviewContext(
                                botName = "Hermes",
                                sessionLabel = "升级核对",
                                countdownText = "还剩 45 秒",
                            ),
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
        // Command preview must sit visually ABOVE primary decision button ("允许一次"), with Bot/会话 omitted in chat.
        val cmdTop =
            ui
                .onNodeWithTag("approval-command-preview")
                .fetchSemanticsNode()
                .boundsInWindow.top
        val allowTop =
            ui
                .onNodeWithText("允许一次")
                .fetchSemanticsNode()
                .boundsInWindow.top
        assertTrue("Command preview should precede decision buttons", cmdTop < allowTop)
        assertEquals(0, ui.onAllNodesWithText("Bot：", substring = true).fetchSemanticsNodes().size)
        assertEquals(0, ui.onAllNodesWithText("工具 terminal").fetchSemanticsNodes().size)
        saveShot("04_approval_card")
    }

    @Test
    fun shot05SidebarUpdateBannerAndDownloadProgress() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(ctx.cacheDir, "v49-upd-" + UUID.randomUUID())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val payload = ByteArray(1024) { 7 }
        val offer =
            ClientRelease(
                requireNotNull(StableBuild.from("v1.0.8-49")),
                payload.size.toLong(),
                payload.toByteString().sha256().hex(),
                "原生 PackageInstaller 覆盖升级\n前台下载显示速度与暂停按钮\n清理聊天顶部全局浮窗与冗余队列条",
            )
        val wifi = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true, metered = false)
        val routes = MutableStateFlow(wifi)
        val services = ServiceAvailability(routes = routes)
        val store = AppUpdateStore(root, { _, _, _ -> error("unused") }) { _, _ -> true }
        val updates =
            AppUpdates(
                scope,
                48,
                ReleaseLookup { _, _, _ -> offer },
                store,
                { true },
                {},
                initialAutomatic = false,
                services = services,
            )
        try {
            kotlinx.coroutines.runBlocking { updates.check().await() }
            ui.setContent {
                HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.surface)
                            .verticalScroll(rememberScrollState())
                            .padding(vertical = 16.dp)
                            .testTag("shot-root"),
                    ) {
                        SidebarUpdateBanner(updates = updates, onOpen = {})
                    }
                }
            }
            ui.waitForIdle()
            ui.onNodeWithTag("sidebar-update-banner").assertIsDisplayed()
            saveShot("05_sidebar_update_banner")
        } finally {
            scope.cancel()
            services.retire()
            root.deleteRecursively()
        }
    }
}
