package app.hermes.android

import android.app.LocaleManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.Proxy
import java.time.LocalDate
import java.util.Locale
import java.util.UUID

/**
 * Android 14 (API 34+) instrumented Compose & platform verification across parity modules:
 * - Native `LocaleManager` & Arabic RTL layout mirroring (`AppLocaleManager`)
 * - Theme Engine v2 (`ThemeGalleryScreen` + OKLCH `retintTheme`)
 * - Progressive onboarding navigation & skip/replay persistence (`OnboardingFlowScreen` + `OnboardingStore`)
 * - Bilingual Global Search & Command Palette (`CommandPaletteSheet`)
 * - Conversation Question Timeline jump & bookmarking (`ConversationTimelineSheet`)
 * - Star Map Compose canvas layout & layout-only HML v3 share (`StarMapScreen` + `StarMapShareCodec`)
 * - Scoped autonomous mobile grants save & revoke (`MobileGrantPolicyOverview` + `MobileGrantEditorDialog`)
 * - Direct Android 14 OS settings intents on real `PackageManager` (`SystemPermissionRouter`)
 */
@RunWith(AndroidJUnit4::class)
class ParityModulesDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val createdPrefNames = mutableListOf<String>()

    private fun isolatedPrefs(prefix: String): SharedPreferences {
        val name = "$prefix-${UUID.randomUUID()}"
        createdPrefNames += name
        return context.getSharedPreferences(name, Context.MODE_PRIVATE)
    }

    @After
    fun cleanUpPrefs() {
        for (name in createdPrefNames) {
            context.deleteSharedPreferences(name)
        }
        createdPrefNames.clear()
    }

    @Test
    fun appLocaleManagerAppliesApi34NativeLocaleAndMirrorsArabicRtlLayout() {
        // 1. Verify Compose RTL mirroring driven by AppLocaleManager + ProvideHermesLocaleLayoutDirection
        val fakeBridge =
            object : SystemLocaleBridge {
                private var appTags: List<String> = emptyList()

                override fun getApplicationLocaleTags(): List<String> = appTags

                override fun setApplicationLocaleTags(tags: List<String>): Boolean {
                    appTags = tags
                    return true
                }

                override fun getSystemLocales(): List<Locale> = listOf(Locale.US)
            }
        val composePrefs = isolatedPrefs("locale-compose")
        val composeManager = AppLocaleManager(fakeBridge, SharedPreferencesLocaleStore(composePrefs))
        var observedDirection = LayoutDirection.Ltr
        var observedLocale = HermesLocale.ZH_CN

        ui.setContent {
            val effective by composeManager.effectiveLocale.collectAsState()
            val direction by composeManager.layoutDirection.collectAsState()
            ProvideHermesLocaleLayoutDirection(effectiveLocale = effective, layoutDirection = direction) {
                observedDirection = LocalLayoutDirection.current
                observedLocale = LocalHermesLocale.current
                HermesTheme {
                    Row(modifier = Modifier.width(240.dp).testTag("rtl-mirror-row")) {
                        Text("FIRST", modifier = Modifier.width(80.dp).testTag("rtl-first"))
                        Text("SECOND", modifier = Modifier.width(80.dp).testTag("rtl-second"))
                    }
                }
            }
        }

        ui.runOnIdle {
            val res = composeManager.selectLocale(HermesLocale.AR)
            assertEquals(HermesLocale.AR, res.effective)
            assertEquals(LayoutDirection.Rtl, res.layoutDirection)
            assertTrue(composeManager.isRtl.value)
        }
        ui.waitForIdle()
        assertEquals(LayoutDirection.Rtl, observedDirection)
        assertEquals(HermesLocale.AR, observedLocale)
        val firstRtlBounds = ui.onNodeWithTag("rtl-first").fetchSemanticsNode().boundsInRoot
        val secondRtlBounds = ui.onNodeWithTag("rtl-second").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Expected RTL layout to place FIRST right of SECOND: first=$firstRtlBounds second=$secondRtlBounds",
            firstRtlBounds.left > secondRtlBounds.left,
        )

        ui.runOnIdle {
            val res = composeManager.selectLocale(HermesLocale.ZH_CN)
            assertEquals(HermesLocale.ZH_CN, res.effective)
            assertEquals(LayoutDirection.Ltr, res.layoutDirection)
            assertFalse(composeManager.isRtl.value)
        }
        ui.waitForIdle()
        assertEquals(LayoutDirection.Ltr, observedDirection)
        val firstLtrBounds = ui.onNodeWithTag("rtl-first").fetchSemanticsNode().boundsInRoot
        val secondLtrBounds = ui.onNodeWithTag("rtl-second").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Expected LTR layout to place FIRST left of SECOND: first=$firstLtrBounds second=$secondLtrBounds",
            firstLtrBounds.left < secondLtrBounds.left,
        )

        // 2. Verify real Android 14 (API 34+) LocaleManager round-trip and clean OS restore
        val systemLocaleManager = context.getSystemService(LocaleManager::class.java)
        assertNotNull("Android 14 LocaleManager system service must be present", systemLocaleManager)
        val realBridge = Android14SystemLocaleBridge(context)
        val initialOsTags = realBridge.getApplicationLocaleTags().orEmpty()
        assertTrue("Expected non-empty OS system locales", realBridge.getSystemLocales().isNotEmpty())
        val realPrefs = isolatedPrefs("locale-api34")
        val realManager = AppLocaleManager(realBridge, SharedPreferencesLocaleStore(realPrefs))
        try {
            val arApplied = realManager.selectLocale(HermesLocale.AR)
            assertTrue(arApplied.appliedToSystem)
            assertEquals(HermesLocale.AR, arApplied.effective)
            assertEquals(LayoutDirection.Rtl, arApplied.layoutDirection)
            val osTagsAfterAr = realBridge.getApplicationLocaleTags().orEmpty()
            assertTrue(
                "Expected Android 14 LocaleManager to reflect ar, got $osTagsAfterAr",
                osTagsAfterAr.firstOrNull()?.startsWith("ar", ignoreCase = true) == true,
            )

            val cleared = realManager.selectLocale(HermesLocale.SYSTEM)
            assertTrue(cleared.appliedToSystem)
            assertEquals(HermesLocale.SYSTEM, realManager.currentSelection.value)
            assertTrue(realBridge.getApplicationLocaleTags().orEmpty().isEmpty())
        } finally {
            realBridge.setApplicationLocaleTags(initialOsTags)
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        }
    }

    @Test
    fun themeGalleryScreenAndOklchRetintRenderAcrossLightAndDarkPresets() {
        // Verify OKLCH retinting contrast and tintBackground toggles across light and dark presets
        val presets =
            listOf(
                ThemePresetCatalog.windowLight,
                ThemePresetCatalog.forest,
                ThemePresetCatalog.midnight,
                ThemePresetCatalog.cyberpunk,
            )
        val accents =
            listOf(
                AccentSelection.Preset(AccentSwatch.CYAN),
                AccentSelection.Preset(AccentSwatch.MONO),
                AccentSelection.Custom("#2563EB"),
            )
        for (preset in presets) {
            for (isDark in listOf(false, true)) {
                val base = if (isDark) preset.dark else preset.light
                for (accent in accents) {
                    val retinted = retintTheme(base, accent, isDark = isDark, tintBackground = true)
                    val untinted = retintTheme(base, accent, isDark = isDark, tintBackground = false)
                    assertEquals(base.bgPrimary, untinted.bgPrimary)
                    assertTrue(
                        "Accent contrast must stay WCAG-usable for ${preset.id} dark=$isDark accent=$accent",
                        contrastRatio(retinted.accentPrimary, retinted.bgPrimary) >= 3.4,
                    )
                    assertTrue(
                        "Primary text contrast must remain legible for ${preset.id} dark=$isDark accent=$accent",
                        contrastRatio(retinted.textPrimary, retinted.bgPrimary) >= 4.5,
                    )
                }
                val cyanRetint = retintTheme(base, AccentSelection.Preset(AccentSwatch.CYAN), isDark = isDark, tintBackground = true)
                assertNotEquals(base.bgPrimary, cyanRetint.bgPrimary)
            }
        }

        // Render ThemeGalleryScreen and switch mode, preset, and OKLCH accent interactively
        var activePack by mutableStateOf(
            ThemePackV2(
                id = ThemePresetCatalog.windowLight.id,
                name = ThemePresetCatalog.windowLight.name,
                presetId = ThemePresetCatalog.windowLight.id,
                themeMode = HermesThemeMode.LIGHT,
            ),
        )
        ui.setContent {
            HermesTheme {
                ThemeGalleryScreen(
                    activePack = activePack,
                    installedPacks = emptyList(),
                    onApplyPack = { activePack = it },
                    onInstallPack = {},
                    onRemoveInstalled = {},
                    onBack = {},
                )
            }
        }

        ui.onNodeWithTag("theme-v2-preview").assertIsDisplayed()
        ui.onNodeWithTag("theme-v2-preset-row").assertIsDisplayed()

        ui.onNodeWithText(HermesThemeMode.DARK.label).performScrollTo().performClick()
        ui.runOnIdle { assertEquals(HermesThemeMode.DARK, activePack.themeMode) }

        ui.onNodeWithTag("theme-v2-preset-row").performScrollToKey(ThemePresetCatalog.forest.id)
        ui.onNodeWithText(ThemePresetCatalog.forest.name).performClick()
        ui.runOnIdle { assertEquals(ThemePresetCatalog.forest.id, activePack.presetId) }

        ui.onNodeWithText("OKLCH 背景与表面润色").performScrollTo()
        ui.onNodeWithText(AccentSwatch.CYAN.label).performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(AccentSelection.Preset(AccentSwatch.CYAN), activePack.accent)
            val resolvedDark = activePack.resolveTokens(isDark = true)
            assertNotEquals(ThemePresetCatalog.forest.dark.bgPrimary, resolvedDark.bgPrimary)
        }

        ui.onNodeWithText(HermesThemeMode.LIGHT.label).performScrollTo().performClick()
        ui.runOnIdle { assertEquals(HermesThemeMode.LIGHT, activePack.themeMode) }
        ui.onNodeWithTag("theme-v2-preview").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun onboardingFlowScreenNavigatesProgressivelyAndPersistsSkipAndReplay() {
        val prefs = isolatedPrefs("onboarding-device")
        val scope = "device-acct:default"
        val store = OnboardingStore(prefs, scopeKey = scope)
        val totalSteps = OnboardingStep.entries.size

        ui.setContent {
            val snap by store.state.collectAsState()
            HermesTheme {
                OnboardingFlowScreen(
                    snapshot = snap,
                    onSelectConnection = store::selectConnection,
                    onOpenProviderSetup = {},
                    onUpdateAgentName = store::updateAgentName,
                    onRequestPermission = {},
                    onSelectTheme = store::updateThemeChoice,
                    onSelectStarterIdea = {},
                    onAdvance = { store.advanceStep(currentVersionCode = 108) },
                    onPrevious = store::previousStep,
                    onSkip = { store.skipOnboarding(currentVersionCode = 108) },
                    onComplete = { store.completeOnboarding(currentVersionCode = 108) },
                )
            }
        }

        ui.onNodeWithTag("onboarding-flow-screen").assertIsDisplayed()
        ui.onNodeWithText("第 1 / $totalSteps 步").assertIsDisplayed()
        ui.onNodeWithText(OnboardingConnectionChoice.SELF_HOSTED.label).performScrollTo().performClick()
        ui.onNodeWithTag("onboarding-primary-next").performClick()

        ui.onNodeWithText("第 2 / $totalSteps 步").assertIsDisplayed()
        ui.onNodeWithText("上一步").performClick()
        ui.onNodeWithText("第 1 / $totalSteps 步").assertIsDisplayed()

        ui.onNodeWithTag("onboarding-primary-next").performClick()
        ui.onNodeWithTag("onboarding-primary-next").performClick()
        ui.onNodeWithText("第 3 / $totalSteps 步").assertIsDisplayed()

        ui.onNodeWithTag("onboarding-skip").performClick()
        ui.runOnIdle {
            val state = store.state.value
            assertTrue(state.skipped)
            assertFalse(state.shouldShowInitialFlow)
            assertEquals(OnboardingConnectionChoice.SELF_HOSTED, state.selectedConnection)
        }

        // Fresh store over the same SharedPreferences must retain skip state and support replay
        val reloaded = OnboardingStore(prefs, scopeKey = scope)
        assertTrue(reloaded.state.value.skipped)
        assertFalse(reloaded.state.value.shouldShowInitialFlow)
        assertEquals(OnboardingConnectionChoice.SELF_HOSTED, reloaded.state.value.selectedConnection)

        reloaded.replayOnboarding()
        assertTrue(reloaded.state.value.replaying)
        assertTrue(reloaded.state.value.shouldShowInitialFlow)
        assertEquals(OnboardingStep.WELCOME_CONNECTION, reloaded.state.value.currentStep)

        reloaded.dismissReplay()
        assertFalse(reloaded.state.value.replaying)
        assertFalse(reloaded.state.value.shouldShowInitialFlow)
    }

    @Test
    fun commandPaletteSheetSupportsBilingualSearchAndTouchSelection() {
        val prefs = isolatedPrefs("command-palette-device")
        val tracker = CommandPaletteUsageTracker(SharedPreferencesCommandPaletteUsageStore(prefs))
        val dispatched = mutableListOf<Pair<CommandPaletteTarget, CommandPaletteItem>>()
        val controller =
            CommandPaletteController(
                usageTracker = tracker,
                onDispatchTarget = { target, item -> dispatched += target to item },
            )
        controller.updateSnapshot(
            CommandPaletteDataSourceSnapshot(
                scope = CommandPaletteScope("https://hermes.invalid", "acct-1", "default"),
                connected = true,
                currentModelLabel = "claude-sonnet-4",
                defaultModelLabel = "claude-sonnet-4",
                activeSessionId = "sess-42",
                activeProfileId = "default",
                models =
                    listOf(
                        CommandPaletteModelEntry(
                            modelId = "anthropic/claude-sonnet-4",
                            displayName = "Claude Sonnet 4",
                            providerSlug = "anthropic",
                            providerName = "Anthropic",
                            isCurrent = true,
                            isDefault = true,
                        ),
                    ),
                sessions =
                    listOf(
                        CommandPaletteSessionEntry(
                            sessionId = "sess-42",
                            title = "架构评审记录",
                            preview = "导出与模型切换检查",
                        ),
                    ),
            ),
        )
        controller.open()

        ui.setContent {
            HermesTheme {
                CommandPaletteSheet(controller = controller)
            }
        }

        ui.onNodeWithTag("command-palette-sheet").assertIsDisplayed()
        ui.onNodeWithTag("command-palette-input").performTextReplacement("模型")
        ui.waitForIdle()

        val firstModelHit =
            groupCommandPaletteHits(controller.currentHits(), queryBlank = false)
                .first()
                .hits
                .first { it.item.isAvailable }
        ui.onNodeWithTag("command-palette-hit:${firstModelHit.item.id}").performClick()
        if (firstModelHit.item.safety == CommandPaletteExecutionSafety.CONFIRM_REQUIRED) {
            ui.onNodeWithText("确认执行").performClick()
        }
        ui.runOnIdle {
            assertEquals(1, dispatched.size)
            assertEquals(firstModelHit.item.id, dispatched.last().second.id)
            assertFalse(controller.visible)
        }

        // Re-open and test bilingual "导出" search & selection
        ui.runOnIdle { controller.open() }
        ui.waitForIdle()
        ui.onNodeWithTag("command-palette-input").performTextReplacement("导出")
        ui.waitForIdle()

        val exportGroups = groupCommandPaletteHits(controller.currentHits(), queryBlank = false)
        assertTrue("Expected search hits for 导出", exportGroups.isNotEmpty())
        val firstExportHit = exportGroups.first().hits.first { it.item.isAvailable }
        ui.onNodeWithTag("command-palette-hit:${firstExportHit.item.id}").performClick()
        if (firstExportHit.item.safety == CommandPaletteExecutionSafety.CONFIRM_REQUIRED) {
            ui.onNodeWithText("确认执行").performClick()
        }
        ui.runOnIdle {
            assertEquals(2, dispatched.size)
            assertEquals(firstExportHit.item.id, dispatched.last().second.id)
            assertFalse(controller.visible)
        }
    }

    @Test
    fun conversationTimelineSheetSupportsNodeJumpAndBookmarking() {
        val today = LocalDate.now()
        val baseMs = System.currentTimeMillis()
        var nodes by mutableStateOf(
            (1..5).map { idx ->
                ConversationTimelineNode(
                    id = "node-$idx",
                    turnNumber = idx,
                    serverRowId = idx.toLong() * 10L,
                    messageUid = "uid-$idx",
                    localMessageIndex = idx * 2 - 2,
                    sentAtMs = baseMs - (5 - idx) * 60_000L,
                    dateKey = today,
                    preview = "第${idx}轮问题：核对 Android 14 特性清单",
                    fullText = "第${idx}轮完整问题：核对 Android 14 特性清单与回归指标。",
                    hasReply = true,
                    bookmarked = false,
                )
            },
        )
        var jumpedNode: ConversationTimelineNode? = null
        var dismissed = false

        ui.setContent {
            HermesTheme {
                ConversationTimelineSheet(
                    nodes = nodes,
                    activeIndex = 4,
                    questionsOnlyReadingMode = false,
                    canReturnToPreviousPosition = true,
                    onJumpToNode = { jumpedNode = it },
                    onReturnToPreviousPosition = {},
                    onToggleQuestionsOnly = {},
                    onToggleBookmark = { toggled ->
                        nodes =
                            nodes.map { item ->
                                if (item.id == toggled.id) item.copy(bookmarked = !item.bookmarked) else item
                            }
                    },
                    onDismiss = { dismissed = true },
                )
            }
        }

        ui.onNodeWithText("提问时间轴").assertIsDisplayed()
        ui.onNodeWithText("5 问").assertIsDisplayed()

        // Bookmark node 1 and filter by bookmarked-only chip
        ui.onAllNodesWithContentDescription("标记为重点提问")[0].performClick()
        ui.runOnIdle { assertTrue(nodes.first().bookmarked) }

        ui.onNodeWithText("重点标记").performClick()
        ui.onNodeWithText("第1轮问题：核对 Android 14 特性清单").assertIsDisplayed()
        ui.onNodeWithText("第3轮问题：核对 Android 14 特性清单").assertDoesNotExist()

        // Clear bookmark filter and jump to node 3
        ui.onNodeWithText("重点标记").performClick()
        ui.onNodeWithText("第3轮问题：核对 Android 14 特性清单").performClick()
        ui.runOnIdle {
            assertEquals("node-3", jumpedNode?.id)
            assertTrue(dismissed)
        }
    }

    @Test
    fun starMapScreenRendersGraphLayoutAndSharesLayoutOnlyHmlV3() {
        val secretMemoryProse = "Top secret SSN 999-88-7777 private diary note"
        val graphJson =
            JSONObject()
                .put(
                    "nodes",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("id", "skill-deploy")
                                .put("label", "deploy-helper")
                                .put("kind", "skill")
                                .put("category", "devops")
                                .put("timestamp", 1_700_000_000L)
                                .put("useCount", 9)
                                .put("state", "active")
                                .put("createdBy", "agent")
                                .put("pinned", true),
                        ).put(
                            JSONObject()
                                .put("id", "skill-lint")
                                .put("label", "ktlint-check")
                                .put("kind", "skill")
                                .put("category", "android")
                                .put("timestamp", 1_700_050_000L)
                                .put("useCount", 4)
                                .put("state", "active")
                                .put("createdBy", "learn")
                                .put("pinned", false),
                        ).put(
                            JSONObject()
                                .put("id", "mem-pref-1")
                                .put("label", "Coding style")
                                .put("kind", "memory")
                                .put("category", "memory")
                                .put("timestamp", 1_700_100_000L)
                                .put("useCount", 1)
                                .put("state", "active")
                                .put("memorySource", "profile")
                                .put("createdBy", "user"),
                        ),
                ).put(
                    "edges",
                    JSONArray()
                        .put(JSONObject().put("source", "skill-deploy").put("target", "skill-lint"))
                        .put(JSONObject().put("source", "skill-lint").put("target", "mem-pref-1")),
                ).put(
                    "clusters",
                    JSONArray()
                        .put(JSONObject().put("category", "devops").put("count", 1))
                        .put(JSONObject().put("category", "android").put("count", 1))
                        .put(JSONObject().put("category", "memory").put("count", 1)),
                ).put(
                    "memory",
                    JSONArray().put(
                        JSONObject()
                            .put("source", "profile")
                            .put("timestamp", 1_700_100_000L)
                            .put("title", "Private Note")
                            .put("body", secretMemoryProse)
                            .put("fingerprint", "abc123456789"),
                    ),
                ).put(
                    "stats",
                    JSONObject()
                        .put("nodes", 3)
                        .put("related_edges", 2)
                        .put("learned_skills", 2),
                )

        // Verify deterministic Compose canvas layout geometry directly on the parsed graph
        val parsedGraph = parseStarMapGraph(graphJson)
        val computedLayout = computeStarMapLayout(parsedGraph)
        assertEquals(3, computedLayout.positions.size)
        computedLayout.positions.values.forEach { pt ->
            assertTrue(pt.x.isFinite() && pt.y.isFinite() && pt.radius > 0f)
        }

        // Serve /api/learning/graph over local TLS MockWebServer (Android 14 cleartext-safe)
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val keys = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val http =
            OkHttpClient
                .Builder()
                .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
                .protocols(listOf(Protocol.HTTP_1_1))
                .proxy(Proxy.NO_PROXY)
                .build()

        MockWebServer().use { server ->
            server.useHttps(keys.sslSocketFactory(), false)
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody(graphJson.toString()),
            )
            val origin = "https://127.0.0.1:${server.port}/".toHttpUrl()
            val client = MemoryEditorClient(origin, http) { NativeAccountIdentity("device-user", "nous") }

            ui.setContent {
                HermesTheme {
                    StarMapScreen(
                        profile = "alpha",
                        label = "测试星图",
                        client = client,
                        onBack = {},
                    )
                }
            }

            ui.onNodeWithText("记忆星图 · 测试星图").assertIsDisplayed()
            ui.waitUntil(timeoutMillis = 10_000L) {
                ui.onAllNodes(hasText("devops", substring = true)).fetchSemanticsNodes().isNotEmpty()
            }

            // Open HML v3 Layout-Only Share dialog and verify zero personal memory prose leakage
            ui.onNodeWithContentDescription("分享星图布局 (HML v3)").performClick()
            ui.onNodeWithText("分享布局码").assertIsDisplayed()
            ui.onNodeWithText("绝不包含个人记忆正文", substring = true).assertIsDisplayed()

            val hmlNode =
                ui
                    .onAllNodes(hasText("HML", substring = true))
                    .fetchSemanticsNodes()
                    .mapNotNull { node ->
                        node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
                    }.firstOrNull { text -> text.startsWith("HML") && !text.contains(' ') && text.length > 10 }
            assertNotNull("Expected rendered HML v3 code block in share dialog", hmlNode)
            val hmlCode = requireNotNull(hmlNode)
            assertFalse("HML v3 share code must never contain personal prose", hmlCode.contains("999-88-7777"))

            val decoded = StarMapShareCodec.decode(hmlCode)
            assertEquals(3, decoded.nodes.size)
            assertEquals(2, decoded.edges.size)
            assertTrue("Decoded HML v3 layout must have zero personal memory cards", decoded.memory.isEmpty())

            // Round-trip import preview inside the dialog
            ui.onNodeWithText("导入预览").performClick()
            ui.onNodeWithText("粘贴 HML v3 分享码").performTextReplacement(hmlCode)
            ui.onNodeWithText("解析预览").performClick()
            ui.onNodeWithText("当前正在预览导入的 HML v3 布局", substring = true).assertIsDisplayed()
        }
    }

    @Test
    fun mobileGrantPolicyOverviewAndEditorDialogSaveAutonomousGrantAndRevoke() {
        val storage = SharedPreferencesMobileGrantStorage(context)
        val subject =
            MobileGrantSubject(
                serverOrigin = "https://hermes.invalid",
                accountIdentity = "acct-${UUID.randomUUID()}",
                deviceId = "device-api34",
                botProfile = "default",
            )
        val store = MobileGrantStore(storage)
        val coordinator = MobileExecutionCoordinator(store)

        try {
            ui.setContent {
                HermesTheme {
                    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        MobileGrantPolicyOverview(
                            subject = subject,
                            store = store,
                            coordinator = coordinator,
                            availableCalendars = listOf(DeviceCalendar(1L, "工作日程")),
                        )
                    }
                }
            }

            ui.onNodeWithText("能力授权与自主执行 · default").assertIsDisplayed()
            ui.onNodeWithText(MobileCapability.CALENDAR.label).performScrollTo().performClick()

            // Configure autonomous in-scope calendar grant with CREATE + background execution
            ui.onNodeWithText("配置「${MobileCapability.CALENDAR.label}」授权").assertIsDisplayed()
            ui.onNodeWithText(MobileConfirmationMode.AUTO_IN_SCOPE.label).performScrollTo().performClick()
            ui.onNodeWithText(MobileOperationType.CREATE.label).performScrollTo().performClick()
            ui.onNodeWithText("允许在后台继续执行").performScrollTo().performClick()
            ui.onNodeWithText("保存授权").performClick()

            ui.runOnIdle {
                val active = store.activeGrantsFor(subject)
                assertEquals(1, active.size)
                val grant = active.single()
                assertEquals(MobileCapability.CALENDAR, grant.capability)
                assertEquals(MobileConfirmationMode.AUTO_IN_SCOPE, grant.confirmationMode)
                assertTrue(MobileOperationType.CREATE in grant.allowedOperations)
                assertTrue(grant.allowBackground)
            }

            // Revoke all grants immediately from overview
            ui.onNodeWithText("全部撤销并立即停止", substring = true).performScrollTo().performClick()
            ui.runOnIdle {
                assertTrue(store.activeGrantsFor(subject).isEmpty())
                assertTrue(store.subjectGenerationFor(subject) > 0L)
            }
        } finally {
            storage.remove(subject.storageKey())
        }
    }

    @Test
    fun systemPermissionRouterGeneratesDirectAndroid14IntentsOnRealPackageManager() {
        val pkg = context.packageName
        val pm = context.packageManager

        // TTS Settings must target exact com.android.settings.TTS_SETTINGS first, never App Details
        val ttsPlan =
            SystemPermissionRouter.planIntents(
                pkg,
                SystemPermissionRequest(SystemPermissionDestination.TTS_SETTINGS),
            )
        assertEquals(SystemPermissionRouter.ACTION_TTS_SETTINGS, ttsPlan.primary.action)
        assertFalse(ttsPlan.primary.isAppDetailsFallback)
        assertEquals(
            listOf(
                SystemPermissionRouter.ACTION_TTS_SETTINGS,
                Settings.ACTION_ACCESSIBILITY_SETTINGS,
                Settings.ACTION_SETTINGS,
            ),
            ttsPlan.candidates.map { it.action },
        )
        val ttsResolvable =
            ttsPlan.candidates.any { spec ->
                val intent = SystemPermissionRouter.toAndroidIntent(spec)
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0)).isNotEmpty()
            }
        assertTrue("Expected at least one TTS settings candidate resolvable on Android 14", ttsResolvable)

        // All Files Access targets app-specific Manage All Files first
        val filesPlan =
            SystemPermissionRouter.planIntents(
                pkg,
                SystemPermissionRequest(SystemPermissionDestination.ALL_FILES_ACCESS),
            )
        assertEquals(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, filesPlan.primary.action)
        assertEquals("package:$pkg", filesPlan.primary.dataUri)
        val filesIntent = SystemPermissionRouter.toAndroidIntent(filesPlan.primary)
        assertEquals(Uri.parse("package:$pkg"), filesIntent.data)
        assertTrue((filesIntent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)

        // Overlay targets app-specific Manage Overlay first
        val overlayPlan =
            SystemPermissionRouter.planIntents(
                pkg,
                SystemPermissionRequest(SystemPermissionDestination.OVERLAY),
            )
        assertEquals(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, overlayPlan.primary.action)
        assertEquals("package:$pkg", overlayPlan.primary.dataUri)

        // Accessibility targets ACTION_ACCESSIBILITY_SETTINGS with component highlight extra
        val component = "$pkg/${PhoneAssistService::class.java.name}"
        val accessibilityPlan =
            SystemPermissionRouter.planIntents(
                pkg,
                SystemPermissionRequest(
                    destination = SystemPermissionDestination.ACCESSIBILITY,
                    accessibilityComponent = component,
                ),
            )
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, accessibilityPlan.primary.action)
        val accessibilityIntent = SystemPermissionRouter.toAndroidIntent(accessibilityPlan.primary)
        assertEquals(
            component,
            accessibilityIntent.getStringExtra(SystemPermissionRouter.EXTRA_ACCESSIBILITY_FRAGMENT_ARG_KEY),
        )
        assertTrue(
            pm.queryIntentActivities(accessibilityIntent, PackageManager.ResolveInfoFlags.of(0)).isNotEmpty(),
        )

        // Live Android 14 probe must execute cleanly across all 10 destinations with zero crashes
        val probe = AndroidSystemPermissionProbe(context)
        for (destination in SystemPermissionDestination.entries) {
            val status = probe.check(SystemPermissionRequest(destination = destination, channelId = "hermes_updates"))
            assertNotNull("Expected non-null status for $destination", status)
        }
    }
}
