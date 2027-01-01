package app.hermes.android

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesShimmerChatBubbles
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.HermesShimmerPill
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.LocalHermesSemanticColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID

/**
 * API 34 real-pixel capture suite for v50 (#137, #138, #139, #140).
 * Each test uses a single `ui.setContent {}` switching screens via `page` state.
 */
class V50AllSubPagesCaptureDeviceTest {
    @get:Rule val ui = createComposeRule()

    private fun saveShot(
        name: String,
        useWindowScreenshot: Boolean = false,
        delayMs: Long = 220L,
    ) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val dir = File(ctx.cacheDir, "v50_captures").apply { mkdirs() }
        ui.waitForIdle()
        Thread.sleep(delayMs)
        val bmp =
            if (useWindowScreenshot) {
                inst.uiAutomation.takeScreenshot() ?: ui.onNodeWithTag("shot-root").captureToImage().asAndroidBitmap()
            } else {
                ui.onNodeWithTag("shot-root").captureToImage().asAndroidBitmap()
            }
        FileOutputStream(File(dir, "$name.png")).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
    }

    private fun mockHttp(handler: (String) -> String): OkHttpClient =
        OkHttpClient
            .Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val body = handler(req.url.encodedPath)
                Response
                    .Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody())
                    .build()
            }.build()

    private fun sampleCatalog(): ModelCatalogSnapshot {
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

    private fun sampleSession(title: String = "前端体验与授权统一"): SessionState {
        val now = System.currentTimeMillis()
        return SessionState("v50-${title.hashCode()}").apply {
            botProfile = "default"
            sessionId = "sid-v50-cap"
            storedSessionId = "sid-v50-cap"
            this.title = title
            messages =
                listOf(
                    ChatMsg("user", listOf(Part.Text("检查一下模型选择条和空输入建议")), serverId = 10L, sentAt = now - 60_000L),
                    ChatMsg(
                        "assistant",
                        listOf(
                            Part.Text("已按纯哑光风格完成整理：\n- 冷启动显示同尺寸骨架闪烁\n- 暖启动首帧直接显示上次模型\n- 空输入建议零额外占位行"),
                        ),
                        serverId = 11L,
                        sentAt = now - 54_000L,
                    ),
                )
        }
    }

    private fun sampleQueueActions() = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})

    @Test
    fun capture01CoreChatStatesRenameDarkAndLargeFont() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = ctx.getSharedPreferences("v50-cap-core-${UUID.randomUUID()}", 0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val socket = NativeGatewaySocket(1_000L, profile = "default")
        val conn = NativeGatewayConnection(socket, NativeChatContract.SessionAuthority, receivePrompts = false)
        try {
            val api = Api(ctx, "https://v50-cap.invalid/".toHttpUrl())
            val state = ChatState()
            val session = sampleSession()
            state.logged = true
            state.sessions[session.key] = session
            state.order += session.key
            state.currentKey = session.key
            val sprint =
                SprintWorkspaceController(
                    context = ctx,
                    api = api,
                    accountKey = "v50-cap",
                    scope = scope,
                    currentAuthGeneration = { state.authGeneration },
                    isLogged = { state.logged },
                )
            val wave2 =
                Wave2WorkspaceController(
                    context = ctx,
                    api = api,
                    sprint = sprint,
                    accountKey = "v50-cap",
                    scope = scope,
                    currentAuthGeneration = { state.authGeneration },
                    isLogged = { state.logged },
                    isProfileAllowed = { true },
                    directoryGrant = { 1L },
                )
            val profiles =
                BotProfileStore(
                    BotProfileClient { _, _, _ -> error("offline") },
                    { NativeProfileDirectory("default", listOf("default")) },
                )
            val access = TaskAccess(api, state, profiles, sprint)
            val owner = SessionActionOwner(sprint, session, "default", state.authGeneration, prefs, {}, { true })
            val nativeActions =
                NativeComposerActions(
                    owner = owner,
                    access = access,
                    state = state,
                    uploadOwner = NativeUploadOwner("v50-cap", "default"),
                    store = ComposerAttachmentStore(ctx),
                    controller = sprint,
                    wave = wave2,
                    onUnauthorized = {},
                    reviewAvailable = { true },
                    followReplacement = {},
                    features = { HermesFeatures() },
                )
            val suggestionText = "把刚才的讨论整理成一份发布清单"
            val turn = SuggestionTrack.Turn("t1", NativeAdmission("a1", 1), completed = true, text = suggestionText)
            val candidate = PromptSuggestion(SuggestionLease(conn) { turn }, permitted = { true })
            session.suggestion = candidate
            val snap = LastKnownModelSnapshot("ollama-cloud", "deepseek-v4.1-flash:1214", "high", listOf("low", "medium", "high"))
            val warmChoices =
                SessionChoiceControls(
                    state = snap.toOptimisticParameters(canSwitchModel = true, canSwitchReasoning = true),
                    menu = null,
                    catalog = sampleCatalog(),
                    summary = null,
                    busy = false,
                    open = {},
                    dismiss = {},
                    selectModel = { _, _ -> },
                    selectEffort = {},
                )
            val intake = AttachmentIntake(state, ComposerAttachmentStore(ctx)) { _, _ -> false }

            var page by mutableIntStateOf(0)
            var showDark by mutableStateOf(false)
            var fontScale by mutableStateOf(1.0f)
            var showError429 by mutableStateOf(false)
            var showRename by mutableStateOf(false)

            ui.setContent {
                val baseDensity = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale)) {
                    HermesTheme(
                        HermesThemePackSpec(
                            themePack = HermesThemePack.Window,
                            themeMode = if (showDark) HermesThemeMode.Dark else HermesThemeMode.Light,
                        ),
                    ) {
                        when (page) {
                            0 ->
                                Column(
                                    Modifier
                                        .fillMaxSize()
                                        .background(MaterialTheme.colorScheme.surface)
                                        .testTag("shot-root"),
                                ) {
                                    TopBar(
                                        title = "新对话",
                                        instance = "本机",
                                        onOpenSidebar = {},
                                        onSearch = {},
                                        onBackToMessages = null,
                                        minimal = false,
                                        splitOpen = false,
                                        onToggleSplit = null,
                                        compactHeight = false,
                                        botLabel = "研发助手",
                                        execution = null,
                                        botIdentity = null,
                                        overflow = {},
                                    )
                                    Box(Modifier.weight(1f).fillMaxWidth().padding(16.dp)) {
                                        HermesShimmerChatBubbles()
                                    }
                                    Row(
                                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        HermesShimmerPill(width = 132.dp, height = 32.dp)
                                        HermesShimmerPill(width = 84.dp, height = 32.dp)
                                    }
                                    ChatComposer(
                                        p = LocalPalette.current,
                                        session = SessionState("cold-empty").apply { botProfile = "default" },
                                        queue = ComposerQueue(),
                                        actions = sampleQueueActions(),
                                        attachmentIntake = intake,
                                        runningInput = RunningInput.Queue,
                                        onSend = {},
                                        onStop = {},
                                        allowSend = true,
                                    )
                                }
                            1 ->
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
                                        execution = null,
                                        botIdentity = null,
                                        onRenameTitle = if (showRename) ({ Result.success(Unit) }) else null,
                                        overflow = {},
                                    )
                                    ChatScreen(
                                        p = LocalPalette.current,
                                        session = session,
                                        access = ChatSessionAccess(allowHistory = true, allowChat = true),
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
                                            ),
                                        composer =
                                            ChatComposerSlice(
                                                queue = session.queue,
                                                queueActions = sampleQueueActions(),
                                                attachmentIntake = intake,
                                                onSendDroppedPhoto = { _, _ -> false },
                                                nativeActions = nativeActions,
                                            ),
                                        modifier = Modifier.weight(1f).fillMaxWidth(),
                                        voice =
                                            VoiceDictationSlice(
                                                voiceAction = VoiceCaptureAction(sendFinal = false, start = {}),
                                            ),
                                        controls = ChatStatusAndControlsSlice(sessionChoices = warmChoices),
                                    )
                                    if (showError429) {
                                        ChatErrorToastPill(
                                            text = "请求过于频繁（429），请在 12 秒后重试",
                                            subtitle = "原稿已退回输入框，不会自动重发",
                                            tone = HermesBadgeTone.Warning,
                                            actionLabel = "恢复后重试",
                                            onAction = {},
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                        )
                                    }
                                }
                            else ->
                                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                                    ChatSidePanel(
                                        owner = "v50-right-shimmer",
                                        enabled = true,
                                        panes = setOf(SplitSecondaryPane.SUBAGENT, SplitSecondaryPane.CRON, SplitSecondaryPane.LIBRARY),
                                        contextSummary = null,
                                        contextLoading = true,
                                        secondary = { pane, _ ->
                                            Column(
                                                Modifier.fillMaxSize().padding(16.dp),
                                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                            ) {
                                                Text(pane.label, style = MaterialTheme.typography.titleMedium)
                                                HermesShimmerList(count = 3, lines = 2)
                                            }
                                        },
                                    ) { motion, _ ->
                                        Box(Modifier.fillMaxSize().openChatSidePanel(motion).testTag("right-swipe")) {
                                            Text("主会话区", Modifier.align(Alignment.Center))
                                        }
                                    }
                                }
                        }
                    }
                }
            }

            // Cold zero-cache shimmer
            saveShot("v50_chat_cold_shimmer")

            // Warm cached optimistic (before suggestion arrives) vs Suggestion State 1 (unfocused)
            ui.runOnIdle {
                page = 1
                conn.inbox.trySend(JSONObject().put("type", "gateway.ready"))
            }
            saveShot("v50_chat_warm_optimistic")
            ui.runOnIdle {
                scope.launch { candidate.listen() }
            }
            ui.waitUntil(3_000L) { candidate.text == suggestionText }
            saveShot("v50_chat_suggestion_state1_unfocused")

            // Suggestion State 2 (focused empty -> tight "填入" pill + Mic restored)
            ui.onNodeWithTag("composer-text").performClick()
            saveShot("v50_chat_suggestion_state2_focused")

            // TopBar inline title rename morph
            ui.runOnIdle { showRename = true }
            ui.waitForIdle()
            ui.onNodeWithText(session.displayTitle).performClick()
            saveShot("v50_chat_topbar_rename_morph")

            // 429 Retry-After error pill + draft returned
            ui.runOnIdle {
                showRename = false
                session.input = "请继续总结上一份架构文档的核心结论"
                showError429 = true
            }
            saveShot("v50_chat_429_retry_after")

            // Dark mode chat
            ui.runOnIdle {
                showError429 = false
                showDark = true
            }
            saveShot("v50_dark_mode_chat")

            // 1.5x Large Font chat
            ui.runOnIdle {
                showDark = false
                fontScale = 1.5f
            }
            saveShot("v50_large_font_150_chat")

            // Right drawer shimmer context card
            ui.runOnIdle {
                fontScale = 1.0f
                page = 2
            }
            ui.waitForIdle()
            ui.onNodeWithTag("right-swipe").performTouchInput { swipeLeft(startX = width * 0.85f) }
            saveShot("v50_right_drawer_shimmer")
        } finally {
            conn.close()
            scope.cancel()
            prefs.edit().clear().commit()
        }
    }

    @Test
    fun capture02SettingsHomeServersAndGroups123() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val storage = SharedPreferencesMobileGrantStorage(ctx)
        val subject = MobileGrantSubject("https://v50.invalid", "acct-${UUID.randomUUID()}", "dev-api34", "default")
        val grantStore = MobileGrantStore(storage)
        val coordinator = MobileExecutionCoordinator(grantStore)
        val prefs = ctx.getSharedPreferences("v50-cap-s-${UUID.randomUUID()}", 0)
        val http =
            mockHttp { path ->
                when (path) {
                    "/api/models/local/status" -> """{"status":"ready","backend":"llama.cpp","available":true,"models":[]}"""
                    "/api/agents/export/preview" -> """{"ok":true,"files":["SOUL.md","config.yaml"]}"""
                    "/api/gateway-connections" ->
                        """{"connections":[{"id":"gw-1","label":"家庭 NAS 网关","kind":"url","url":"https://nas.example.com","is_primary":true}]}"""
                    else -> """{"ok":true}"""
                }
            }
        val origin = "https://v50.invalid/".toHttpUrl()
        val botPrefs = BotProfilePreferences(prefs, accountKey = "v50-cap")
        val botStore =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("offline") },
                { NativeProfileDirectory("default", listOf("default", "research")) },
            )
        val entries =
            listOf(
                SettingsServerEntry("local", "本机 Hermes", "本机", isLocal = true, isCurrent = true, signedIn = true),
                SettingsServerEntry(
                    "https://nas.example.com",
                    "家庭 NAS",
                    "https://nas.example.com",
                    health = ServerHealthSnapshot("https://nas.example.com", ServerHealthState.HEALTHY, latencyMs = 28L),
                    signedIn = true,
                ),
            )
        val gwState =
            GatewayConnectionsUiState(
                registry =
                    GatewayConnectionsRegistry(
                        connections =
                            listOf(
                                SavedGatewayConnection(
                                    id = "gw-1",
                                    label = "家庭 NAS 网关",
                                    kind = GatewayConnectionKind.URL,
                                    url = "https://nas.example.com",
                                    isPrimary = true,
                                ),
                            ),
                    ),
                activeConnectionId = "gw-1",
                loading = false,
            )
        val gwActions =
            object : GatewayConnectionActions {
                override suspend fun refreshAll() = Result.success(Unit)

                override suspend fun saveConnection(draft: GatewayConnectionDraft) =
                    Result.success(GatewaySaveResult(connection = null, registry = gwState.registry))

                override suspend fun deleteConnection(connectionId: String) = Result.success(gwState.registry)

                override suspend fun setPrimary(connectionId: String) = Result.success(gwState.registry)

                override suspend fun setLaunchMode(mode: GatewayLaunchMode) = Result.success(gwState.registry)

                override suspend fun testConnection(connectionId: String) =
                    Result.success(
                        GatewayProbeResult(
                            connectionId = connectionId,
                            ok = true,
                            reachable = true,
                            latencyMs = 18L,
                        ),
                    )

                override suspend fun switchConnection(
                    connection: SavedGatewayConnection,
                    expectedSwitchSeq: Long?,
                ) = Result.success(Unit)

                override suspend fun startOAuth(connectionId: String) =
                    Result.success(GatewayOAuthStartResult(connectionId, "https://auth.example.com".toHttpUrl(), "nous"))

                override suspend fun revokeOAuth(connectionId: String) = Result.success(GatewayOAuthState(false))

                override suspend fun saveSshConfig(
                    connectionId: String,
                    config: GatewaySshConfig,
                ) = Result.success(config)

                override suspend fun deleteSshConfig(connectionId: String) = Result.success(true)

                override suspend fun refreshCloud(force: Boolean) = Result.success(Unit)

                override suspend fun wakeCloudAgent(
                    agentId: String,
                    accountId: String?,
                ) = Result.success(CloudAgentActionResult(agentId, true, "running"))

                override suspend fun connectCloudAgent(
                    agentId: String,
                    accountId: String?,
                    expectedSwitchSeq: Long?,
                ) = Result.success(CloudAgentConnectResult(agentId, true, "https://cloud.example.com"))
            }
        val planState =
            AccountPlanUiState(
                initialized = true,
                accountDisplayName = "demo@nous.example",
                overview =
                    AccountPlanOverview(
                        portal = PortalAccountStatus(supported = true, loggedIn = true),
                        usage = BillingUsageModel(),
                        hostedCloudMachineCount = 1,
                        hostedCloudRunningCount = 1,
                        providerQuotas =
                            mapOf(
                                "openrouter" to
                                    ProviderQuota(
                                        readAt = System.currentTimeMillis(),
                                        onDemand = false,
                                        unavailable = false,
                                        windows = listOf(QuotaWindow("5h", 0.42, System.currentTimeMillis() + 3_600_000L, false)),
                                        accounts = emptyList(),
                                        last = null,
                                    ),
                            ),
                    ),
            )
        val planActions =
            object : AccountPlanActions {
                override suspend fun refresh() = Result.success(Unit)

                override suspend fun openPortalInBrowser(url: HttpUrl) = Result.success(Unit)

                override suspend fun signInNous() = Result.success(Unit)

                override suspend fun signOutCurrentServer() = Result.success(Unit)

                override suspend fun reconnectNous() = Result.success(Unit)

                override suspend fun previewTierChange(tierId: String) =
                    Result.success(SubscriptionPreviewResult(ok = true, targetTierId = tierId))

                override suspend fun confirmTierUpgrade(
                    tierId: String,
                    idempotencyKey: String,
                ) = Result.success(SubscriptionUpgradeResult(ok = true))

                override suspend fun scheduleTierChange(
                    tierId: String?,
                    cancel: Boolean,
                ) = Result.success(BillingMutationResult(ok = true))

                override suspend fun resumeSubscription() = Result.success(BillingMutationResult(ok = true))

                override suspend fun startTopUp(
                    amountUsd: Double,
                    idempotencyKey: String,
                ) = Result.success(BillingChargeResult(ok = true))

                override suspend fun pollCharge(chargeId: String) =
                    Result.success(BillingChargeStatusResult(ok = true, chargeId = chargeId, status = "paid"))

                override suspend fun updateAutoReload(
                    enabled: Boolean,
                    thresholdUsd: Double?,
                    topUpAmountUsd: Double?,
                ) = Result.success(BillingMutationResult(ok = true))

                override suspend fun updateKeepGoingOnCredits(enabled: Boolean) = Result.success(BillingMutationResult(ok = true))

                override suspend fun requestStepUp(onVerification: (BillingStepUpVerification) -> Unit) =
                    Result.success(BillingStepUpResult(ok = true))

                override suspend fun provisionOrClaimFreeTier() =
                    Result.success(
                        FreeTierStatusSnapshot(
                            supported = true,
                            active = true,
                        ),
                    )
            }
        val modelAdvClient = ModelAdvancedClient(origin, http) { "default" }
        val localModelsClient = LocalModelsClient(origin, http, "default")
        val distClient = AgentDistributionClient(origin, http)

        var page by mutableIntStateOf(0)
        var mockA11yEnabled by mutableStateOf(false)
        try {
            ui.setContent {
                HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                        when (page) {
                            0 ->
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
                                            "已连接 · 12ms",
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
                                    appVersion = "1.0.8-50",
                                    phoneControlSlot = { index, count ->
                                        InlinePhoneControlSwitchRow(
                                            profile = "default",
                                            profileLabel = "研发助手",
                                            store = grantStore,
                                            coordinator = coordinator,
                                            primarySubjectOverride = subject,
                                            allSubjectsOverride = listOf(subject),
                                            index = index,
                                            count = count,
                                            wrappedInCard = true,
                                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                            leadingIcon = app.hermes.android.designsystem.HermesIcon.Pointer,
                                            accessibilityEnabledOverride = mockA11yEnabled,
                                        )
                                    },
                                )
                            1 ->
                                ProfileSettingsLayout("服务器与账号", onBack = {}) {
                                    SettingsSectionHeader("服务器列表")
                                    SettingsSegmentedGroup {
                                        entries.forEachIndexed { idx, entry ->
                                            SettingsServerExpandableCard(
                                                entry = entry,
                                                expanded = idx == 1,
                                                index = idx,
                                                totalCount = entries.size,
                                                canRemove = !entry.isLocal,
                                                onToggleExpand = {},
                                                onSwitchToServer = {},
                                                onCheck = {},
                                                useHttps = {},
                                                onStartNousLogin = null,
                                                onRetryDiscovery = null,
                                                onPasswordLogin = null,
                                                onSignOutCurrent = {},
                                                onRename = {},
                                                useAfterLogin = false,
                                                onRequestRemove = {},
                                            )
                                        }
                                    }
                                    SettingsSectionHeader("更多连接与账号")
                                    SettingsSegmentedGroup {
                                        ProfileSettingsRow(
                                            title = "Nous 账号与套餐（可选）",
                                            iconRes = R.drawable.ic_account,
                                            index = 0,
                                            count = 2,
                                            onClick = {},
                                        )
                                        ProfileSettingsRow(
                                            title = "远程连接与 SSH",
                                            iconRes = R.drawable.ic_cloud,
                                            index = 1,
                                            count = 2,
                                            onClick = {},
                                        )
                                    }
                                }
                            2 ->
                                AddHttpsServerDialog(
                                    onAdd = { Result.success(Unit) },
                                    onDismiss = {},
                                    onUse = {},
                                    initialAddress = "http://10.0.0.8",
                                )
                            3 -> GatewayConnectionScreen(state = gwState, actions = gwActions, onBack = {})
                            4 -> AccountPlanScreen(state = planState, actions = planActions, onBack = {})
                            5 ->
                                ProfileSettingsBot(
                                    store = botStore,
                                    profile = "default",
                                    onBack = {},
                                    onChanged = {},
                                    onSelectProfile = {},
                                    modelCatalog = sampleCatalog(),
                                )
                            6 ->
                                BotManagementScreen(
                                    store = botStore,
                                    preferences = botPrefs,
                                    creator = null,
                                    onBack = {},
                                    onSelect = {},
                                    actions = AgentQuickPanelNavigationActions(ownerForBot = { null }),
                                )
                            7 ->
                                BotProfileCapabilities(
                                    profile = "default",
                                    label = "研发助手",
                                    snapshot = ProfileCapabilitySnapshot(),
                                    onRefresh = {},
                                    store = botStore,
                                    onBack = {},
                                )
                            8 ->
                                ModelAdvancedSettingsScreen(
                                    client = modelAdvClient,
                                    preferencesStore = ModelPreferencesStore(ctx, "v50-cap", "default"),
                                    profile = "default",
                                    modelCatalog = sampleCatalog(),
                                    onBack = {},
                                )
                            9 -> LocalModelsScreen(client = localModelsClient, onBack = {})
                            else ->
                                AgentDistributionScreen(
                                    client = distClient,
                                    existingProfiles = setOf("default"),
                                    initialExportProfile = "default",
                                    onBack = {},
                                    onImported = {},
                                    authorized = { true },
                                )
                        }
                    }
                }
            }

            saveShot("v50_settings_home_hero_card")
            saveShot("v50_settings_phone_control_off")

            ui.runOnIdle {
                mockA11yEnabled = true
                enableUnifiedPhoneControl(grantStore, coordinator, subject, listOf(subject))
            }
            saveShot("v50_settings_phone_control_on")

            val names =
                listOf(
                    1 to ("v50_settings_servers_unified" to false),
                    2 to ("v50_settings_add_server_dialog" to true),
                    3 to ("v50_settings_gateway_connections" to false),
                    4 to ("v50_settings_account_plan" to false),
                    5 to ("v50_g1_bot_profile" to false),
                    6 to ("v50_g1_bot_management" to false),
                    7 to ("v50_g1_bot_capabilities" to false),
                    8 to ("v50_g1_model_advanced" to false),
                    9 to ("v50_g1_local_models" to false),
                    10 to ("v50_g1_bot_distribution" to false),
                )
            for ((idx, spec) in names) {
                ui.runOnIdle { page = idx }
                saveShot(spec.first, useWindowScreenshot = spec.second)
            }
        } finally {
            storage.remove(subject.storageKey())
            prefs.edit().clear().commit()
        }
    }

    @Test
    fun capture03SettingsGroups23567AndWorkbench() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = ctx.getSharedPreferences("v50-cap-g2-${UUID.randomUUID()}", 0)
        val origin = "https://v50.invalid/".toHttpUrl()
        val http =
            mockHttp { path ->
                when (path) {
                    "/api/messaging/platforms" -> """{"platforms":[{"id":"telegram","name":"Telegram","configured":false}]}"""
                    "/api/learning/graph" -> """{"nodes":[],"memory":[],"edges":[]}"""
                    else -> """{"ok":true}"""
                }
            }
        val botPrefs = BotProfilePreferences(prefs, accountKey = "v50-cap")
        val msgClient = MessagingChannelsClient(origin, http)
        val memClient = MemoryEditorClient(origin, http) { NativeAccountIdentity("v50", "nous") }
        val capClient = CapabilityManagementClient(origin, http, identity = { NativeAccountIdentity("v50", "nous") })
        val hcClient = HostedConnectorsClient(HostedConnectorRpcCaller { _, _, _ -> JSONObject().put("available", true) }, "default")
        val onboardingStore = OnboardingStore(prefs, "v50-onb")
        var page by mutableIntStateOf(0)

        try {
            ui.setContent {
                HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                        when (page) {
                            0 ->
                                LanguageSettingsSheet(
                                    selectedLocale = HermesLocale.ZH_CN,
                                    effectiveLocale = HermesLocale.ZH_CN,
                                    systemLocales = listOf(Locale.SIMPLIFIED_CHINESE, Locale.US),
                                    onSelectLocale = {},
                                    onDismiss = {},
                                    onOpenSystemAppLanguageSettings = {},
                                )
                            1 ->
                                AutoArchiveSettingsSheet(
                                    uiState = AutoArchiveUiState(policy = AutoArchivePolicy(enabled = true, inactiveDays = 14)),
                                    targetLabel = "研发助手",
                                    onUpdate = { _, _ -> },
                                    onDismiss = {},
                                )
                            2 -> ReadingPresetEditor(value = PhonePrompts(), save = {}, onBack = {})
                            3 -> ProfileSettingsPrompts(preferences = botPrefs, profile = "default", onBack = {})
                            4 -> VoiceEngineDialog(profile = "default", serverTtsSupported = true, close = {}, choose = {})
                            5 -> ProfileSettingsAssistance(profile = "default", onBack = {})
                            6 -> MessagingChannelsScreen(client = msgClient, profile = "default", onBack = {})
                            7 -> TelegramQuickSetupSheet(client = msgClient, profile = "default", onDismiss = {}, onCompleted = {})
                            8 ->
                                AnalyticsScreen(
                                    snapshot = AnalyticsDashboardSnapshot(periodDays = 7, loading = true, confirmed = false),
                                    onSelectPeriodDays = {},
                                    onRefresh = {},
                                    onBack = {},
                                    enhancedLoading = true,
                                )
                            9 -> StarMapScreen(profile = "default", label = "研发助手", client = memClient, onBack = {})
                            10 ->
                                SkillCuratorSheet(
                                    profile = "default",
                                    skills = emptyList(),
                                    client = capClient,
                                    memoryClient = memClient,
                                    onSkillsChanged = {},
                                    onDismiss = {},
                                )
                            11 -> HostedConnectorsScreen(client = hcClient, onBack = {})
                            12 ->
                                OnboardingFlowScreen(
                                    store = onboardingStore,
                                    activeBot = "default",
                                    availableBots = listOf("default" to "研发助手"),
                                    exampleIssue = null,
                                    onUseExample = { null },
                                    onSelectBot = { true },
                                    onManageBot = { null },
                                    onOpen = {},
                                    onSwitchServer = {},
                                    onRefreshBots = {},
                                    onReadProgress = null,
                                    onClose = {},
                                )
                            13 ->
                                LogsViewerScreen(
                                    state =
                                        LogsViewerUiState(
                                            entries =
                                                listOf(
                                                    ParsedLogEntry(
                                                        index = 0,
                                                        timestamp = "2026-12-25 12:00:00",
                                                        level = LogLevelFilter.INFO,
                                                        component = "gateway",
                                                        relatedTaskRef = null,
                                                        message = "Connected to session authority",
                                                        rawLine = "INFO gateway Connected to session authority",
                                                    ),
                                                    ParsedLogEntry(
                                                        index = 1,
                                                        timestamp = "2026-12-25 12:00:03",
                                                        level = LogLevelFilter.WARNING,
                                                        component = "model",
                                                        relatedTaskRef = null,
                                                        message = "Rate limit retry in 4s",
                                                        rawLine = "WARN model Rate limit retry in 4s",
                                                    ),
                                                ),
                                            availableComponents = listOf("gateway", "model"),
                                        ),
                                    onBack = {},
                                )
                            14 ->
                                VaultAndConfigScreen(
                                    state = VaultAndConfigUiState(serverLabel = "本机", profile = "default"),
                                    onBack = {},
                                )
                            15 ->
                                CommandCenterScreen(
                                    snapshot = CommandCenterSnapshot(),
                                    onBack = {},
                                    onAction = {},
                                )
                            else -> ProjectWelcome(sharedCount = 0, onContinue = {})
                        }
                    }
                }
            }

            val shots =
                listOf(
                    0 to ("v50_g2_language_settings" to false),
                    1 to ("v50_g2_auto_archive" to false),
                    2 to ("v50_g2_reading_preset_editor" to false),
                    3 to ("v50_g2_prompt_settings" to false),
                    4 to ("v50_g2_voice_engine_dialog" to true),
                    5 to ("v50_g3_assistance" to false),
                    6 to ("v50_g5_messaging_channels" to false),
                    7 to ("v50_g5_telegram_quick_setup" to true),
                    8 to ("v50_g5_analytics_shimmer" to false),
                    9 to ("v50_g6_star_map" to false),
                    10 to ("v50_g6_skill_curator" to true),
                    11 to ("v50_g6_hosted_connectors" to false),
                    12 to ("v50_g7_onboarding_help" to false),
                    13 to ("v50_g7_logs_viewer" to false),
                    14 to ("v50_g7_vault_config" to false),
                    15 to ("v50_wb_command_center" to false),
                    16 to ("v50_launch_welcome" to false),
                )
            for ((idx, spec) in shots) {
                ui.runOnIdle { page = idx }
                saveShot(spec.first, useWindowScreenshot = spec.second)
            }
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test
    fun capture04SettingsSubgroupsAndLayoutChecks() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = ctx.getSharedPreferences("v50-cap-sg-${UUID.randomUUID()}", 0)
        prefs.edit().putString("standard_menu_preset", InterfaceMode.Full.name).apply()
        val storage = InMemoryMobileGrantStorage()
        val grantStore = MobileGrantStore(storage)
        val coordinator = MobileExecutionCoordinator(grantStore)
        val subject =
            MobileGrantSubject(
                serverOrigin = "https://v50.invalid",
                accountIdentity = "v50-acct",
                deviceId = "v50-device",
                botProfile = "default",
            )
        var mode by mutableIntStateOf(0)
        val homeScroll = androidx.compose.foundation.ScrollState(0)
        try {
            ui.setContent {
                HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                    BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag("shot-root")) {
                        val density = LocalDensity.current
                        val contentDensity =
                            when (mode) {
                                1 -> Density(density.density, 1.3f)
                                2 -> Density(density.density * maxWidth.value / 840f, 1f)
                                else -> density
                            }
                        CompositionLocalProvider(LocalDensity provides contentDensity, LocalInterfacePreferences provides prefs) {
                            when (mode) {
                                3 ->
                                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                                        Box(Modifier.width(390.dp).fillMaxSize()) {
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
                                                        "● 本机运行中",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = LocalHermesSemanticColors.current.success,
                                                    )
                                                },
                                                onOpenLocal = {},
                                                onBack = {},
                                                onOpenArchive = {},
                                                onSearch = {},
                                                onOpenModule = {},
                                                modelSummary = "deepseek-v4.1-flash",
                                                appearanceSummary = "窗光 · 浅色 · 字号",
                                                appVersion = "1.0.8-50",
                                                phoneControlSlot = { index, count ->
                                                    InlinePhoneControlSwitchRow(
                                                        profile = "default",
                                                        profileLabel = "研发助手",
                                                        store = grantStore,
                                                        coordinator = coordinator,
                                                        primarySubjectOverride = subject,
                                                        allSubjectsOverride = listOf(subject),
                                                        index = index,
                                                        count = count,
                                                        wrappedInCard = true,
                                                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                                        leadingIcon = app.hermes.android.designsystem.HermesIcon.Pointer,
                                                    )
                                                },
                                            )
                                        }
                                    }
                                4 ->
                                    ScheduledTaskEditor(
                                        original = null,
                                        enabled = true,
                                        executionBot = "default",
                                        onSave = {},
                                    )
                                else ->
                                    androidx.compose.runtime.key(mode) {
                                        Box(
                                            modifier =
                                                if (mode == 2) {
                                                    Modifier.fillMaxWidth().height(600.dp)
                                                } else {
                                                    Modifier.fillMaxSize()
                                                },
                                        ) {
                                            ManagementOverview(
                                                server = "本机 Hermes",
                                                profile = "研发助手",
                                                mode = UsageMode.Standard,
                                                scroll = homeScroll,
                                                showCapabilities = true,
                                                showUsage = true,
                                                showStorage = true,
                                                changeMode = true,
                                                status = {
                                                    Text(
                                                        "● 本机运行中",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = LocalHermesSemanticColors.current.success,
                                                    )
                                                },
                                                onOpenLocal = {},
                                                onBack = {},
                                                onOpenArchive = {},
                                                onSearch = {},
                                                onOpenModule = {},
                                                modelSummary = "deepseek-v4.1-flash",
                                                appearanceSummary = "窗光 · 浅色 · 字号",
                                                appVersion = "1.0.8-50",
                                                phoneControlSlot = { index, count ->
                                                    InlinePhoneControlSwitchRow(
                                                        profile = "default",
                                                        profileLabel = "研发助手",
                                                        store = grantStore,
                                                        coordinator = coordinator,
                                                        primarySubjectOverride = subject,
                                                        allSubjectsOverride = listOf(subject),
                                                        index = index,
                                                        count = count,
                                                        wrappedInCard = true,
                                                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                                        leadingIcon = app.hermes.android.designsystem.HermesIcon.Pointer,
                                                    )
                                                },
                                            )
                                        }
                                    }
                            }
                        }
                    }
                }
            }

            // Bottom of Settings Home (412x915 portrait) showing 费用、系统与关于 + pinned bottom search bar
            ui.onNodeWithTag("management-list").performTouchInput { swipeUp() }
            saveShot("v50_settings_home_bottom")

            // All flat SettingsSubgroupPage screens
            val subgroups =
                listOf(
                    ManagementGroup.ConversationArchive to "settings_subgroup_archive",
                    ManagementGroup.VoiceAndLanguage to "v50_subgroup_voice_language",
                    ManagementGroup.Assistants to "v50_subgroup_assistants",
                    ManagementGroup.Models to "v50_subgroup_models",
                    ManagementGroup.MemoryAndSkills to "v50_subgroup_memory_skills",
                    ManagementGroup.Channels to "v50_subgroup_channels",
                    ManagementGroup.SystemAndData to "v50_subgroup_system_data",
                )
            for ((group, shotName) in subgroups) {
                ui.onNodeWithTag("manage-${group.name}").performScrollTo().performClick()
                saveShot(shotName)
                val backLabel = ctx.forHermesLocale(HermesLocale.ZH_CN).getString(R.string.parity_top_back)
                ui.onNodeWithContentDescription(backLabel).performClick()
            }

            // 1.3x font scale Settings Home
            ui.runOnIdle { mode = 1 }
            saveShot("v50_settings_home_font_130")

            // Wide split (840dp) Settings Home
            ui.runOnIdle { mode = 2 }
            saveShot("v50_settings_home_wide_split")

            // 390dp compact phone width Settings Home
            ui.runOnIdle { mode = 3 }
            saveShot("v50_settings_home_390")

            // ScheduledTaskEditor
            ui.runOnIdle { mode = 4 }
            saveShot("v50_wb_scheduled_editor")
        } finally {
            storage.remove(subject.storageKey())
            prefs.edit().clear().commit()
        }
    }
}
