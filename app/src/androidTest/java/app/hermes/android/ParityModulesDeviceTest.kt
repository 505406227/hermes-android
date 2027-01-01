package app.hermes.android

import android.app.LocaleManager
import android.content.ClipData
import android.content.ClipDescription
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.Proxy
import java.time.LocalDate
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Android 14 (API 34+) instrumented Compose & platform verification across parity modules:
 * - Native `LocaleManager` & Arabic RTL layout mirroring (`AppLocaleManager`)
 * - Theme gallery and reading preferences (`HermesThemePackSpec`)
 * - Opt-in help and persistent cue choices (`OnboardingFlowScreen` + `OnboardingStore`)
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
        val presets = HermesThemePack.entries
        val accents =
            listOf(
                AccentSelection.Preset(AccentSwatch.CYAN),
                AccentSelection.Preset(AccentSwatch.MONO),
                AccentSelection.Custom("#2563EB"),
            )
        for (preset in presets) {
            for (isDark in listOf(false, true)) {
                val base = HermesThemePackSpec(themePack = preset).resolveTokens(isDark)
                for (accent in accents) {
                    val retinted = retintTheme(base, accent, isDark = isDark, tintBackground = true)
                    val untinted = retintTheme(base, accent, isDark = isDark, tintBackground = false)
                    assertEquals(base.bgPrimary, untinted.bgPrimary)
                    assertTrue(
                        "Accent contrast must stay WCAG-usable for ${preset.tokenKey} dark=$isDark accent=$accent",
                        contrastRatio(retinted.accentPrimary, retinted.bgPrimary) >= 3.4,
                    )
                    assertTrue(
                        "Primary text contrast must remain legible for ${preset.tokenKey} dark=$isDark accent=$accent",
                        contrastRatio(retinted.textPrimary, retinted.bgPrimary) >= 4.5,
                    )
                }
                val cyanRetint = retintTheme(base, AccentSelection.Preset(AccentSwatch.CYAN), isDark = isDark, tintBackground = true)
                assertNotEquals(base.bgPrimary, cyanRetint.bgPrimary)
            }
        }

        // Render ThemeGalleryScreen and switch mode, preset, and OKLCH accent interactively
        var activePack by mutableStateOf(HermesThemePackSpec(themeMode = HermesThemeMode.Light))
        ui.setContent {
            HermesTheme(activePack) {
                ThemeGalleryScreen(
                    activePack = activePack,
                    installedPacks = emptyList(),
                    onApplyPack = { activePack = it },
                    onInstallPacks = {},
                    onRemoveInstalled = {},
                    onBack = {},
                )
            }
        }

        ui.onNodeWithTag("theme-preview").assertIsDisplayed()
        ui.onNodeWithTag("theme-preset-row").performScrollTo().assertIsDisplayed()

        ui.onNodeWithText(HermesThemeMode.Dark.label).performScrollTo().performClick()
        ui.runOnIdle { assertEquals(HermesThemeMode.Dark, activePack.themeMode) }

        ui.onNodeWithTag("theme-preset-row").performScrollToKey(HermesThemePack.Forest.tokenKey)
        ui.onNodeWithText(HermesThemePack.Forest.label).performClick()
        ui.runOnIdle { assertEquals(HermesThemePack.Forest, activePack.themePack) }

        ui.onNodeWithText("强调色与润色").performScrollTo().performClick()
        ui.onNodeWithText("背景随强调色微调").performScrollTo()
        ui.onNodeWithText(AccentSwatch.CYAN.label).performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(AccentSelection.Preset(AccentSwatch.CYAN), activePack.accent)
            val resolvedDark = activePack.resolveTokens(isDark = true)
            assertNotEquals(HermesThemePackSpec(themePack = HermesThemePack.Forest).resolveTokens(true).bgPrimary, resolvedDark.bgPrimary)
        }

        ui.onNodeWithText(HermesThemeMode.Light.label).performScrollTo().performClick()
        ui.runOnIdle { assertEquals(HermesThemeMode.Light, activePack.themeMode) }
        ui.onNodeWithTag("theme-preview").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun helpStaysAvailableWithoutConnectivityAndReplayNeverResetsPersonalDecisions() {
        val prefs = isolatedPrefs("onboarding-device")
        val scope = "device-acct:default"
        val store = OnboardingStore(prefs, scopeKey = scope)
        store.dismiss(GuidanceCue.Activity)
        store.mastered(GuidanceCue.Unread)
        var reads = 0
        var switched = false
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themeMode = HermesThemeMode.Dark, reduceMotion = true)) {
                OnboardingFlowScreen(
                    store = store,
                    activeBot = null,
                    availableBots = emptyList(),
                    exampleIssue = null,
                    onUseExample = { error("No target") },
                    onSelectBot = { error("No grant") },
                    onManageBot = { error("No grant") },
                    onOpen = { error("No implicit navigation") },
                    onSwitchServer = { switched = true },
                    onRefreshBots = {
                        reads++
                        error("Offline")
                    },
                    onReadProgress = null,
                    onClose = {},
                )
            }
        }
        ui.onNodeWithTag("usage-help").assertIsDisplayed()
        ui.onNodeWithText("配置 AI 服务商与密钥").assertDoesNotExist()
        ui.onNodeWithText("查看桌面端引导状态").assertDoesNotExist()
        assertEquals(0, reads)
        assertFalse(switched)
        ui.onNodeWithText("刷新助手列表").performScrollTo().performClick()
        ui.onNodeWithText("无法读取助手列表。请检查服务器连接。").performScrollTo().assertIsDisplayed()
        assertEquals(1, reads)
        ui.onNodeWithText("切换运行方式或服务器").performScrollTo().performClick()
        ui.onNodeWithTag("guide-enabled").performScrollTo().performClick()
        ui.onNodeWithText("重看操作提示").performScrollTo().performClick()
        ui.onNodeWithText("标为已读").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("执行审批").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("收起操作提示").performScrollTo().performClick()
        ui.onNodeWithText("查看版本说明").performScrollTo().performClick()
        ui.runOnIdle {
            val reloaded = OnboardingStore(prefs, scopeKey = scope).state.value
            assertTrue(switched)
            assertEquals(1, reads)
            assertFalse(reloaded.hintsEnabled)
            assertTrue(GuidanceCue.Activity.id in reloaded.dismissedCueIds)
            assertTrue(GuidanceCue.Unread.id in reloaded.masteredCueIds)
            assertEquals(BuildConfig.VERSION_CODE, reloaded.lastSeenVersionCode)
        }
    }

    private fun tapPaletteResult(id: String) {
        val tag = "command-palette-hit:$id"
        // Ranking runs on Dispatchers.Default. A Compose idle frame alone can
        // be the waiting state. Require the exact row before injecting touch.
        ui.waitUntil(10_000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1 }
        ui.onNodeWithTag(tag).assertIsDisplayed().performClick()
    }

    @Test
    fun commandPaletteSheetSupportsBilingualSearchAndTouchSelection() {
        val prefs = isolatedPrefs("command-palette-device")
        val tracker = CommandPaletteUsageTracker(SharedPreferencesCommandPaletteUsageStore(prefs))
        val dispatched = mutableListOf<Pair<CommandPaletteTarget, CommandPaletteItem>>()
        val controller =
            CommandPaletteController(
                usageTracker = tracker,
                context =
                    androidx.test.platform.app.InstrumentationRegistry
                        .getInstrumentation()
                        .targetContext,
                onDispatchTarget = { target, item -> dispatched += target to item },
            )
        controller.updateSnapshot(
            CommandPaletteDataSourceSnapshot(
                scope = CommandPaletteScope("https://hermes.invalid", "acct-1", "default", "sess-42", SessionModelOwner()),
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
        val expected = CommandPaletteTarget.SelectModel("anthropic/claude-sonnet-4", "anthropic")
        assertEquals(expected, firstModelHit.item.target)
        assertEquals(CommandPaletteExecutionSafety.CONFIRM_REQUIRED, firstModelHit.item.safety)
        tapPaletteResult(firstModelHit.item.id)
        ui.runOnIdle {
            assertTrue(dispatched.isEmpty())
            assertEquals(expected, controller.pendingConfirmation?.target)
        }
        ui.onNodeWithText("确认切换").assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals(1, dispatched.size)
            assertEquals(firstModelHit.item.id, dispatched.last().second.id)
            assertEquals(expected, dispatched.single().first)
            assertEquals(
                "sess-42",
                dispatched
                    .single()
                    .second.scope.sessionId,
            )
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
        tapPaletteResult(firstExportHit.item.id)
        if (firstExportHit.item.safety == CommandPaletteExecutionSafety.CONFIRM_REQUIRED) {
            ui.onNodeWithText("打开").performClick()
        }
        ui.runOnIdle {
            assertEquals(2, dispatched.size)
            assertEquals(firstExportHit.item.id, dispatched.last().second.id)
            assertFalse(controller.visible)
        }
    }

    @Test
    fun paletteSearchFindsTheLastModelAndRechecksTheChosenProviderAndOwner() {
        val dispatches = mutableListOf<CommandPaletteItem>()
        val controller =
            CommandPaletteController(
                usageTracker = CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore()),
                context =
                    androidx.test.platform.app.InstrumentationRegistry
                        .getInstrumentation()
                        .targetContext,
                onDispatchTarget = { _, item -> dispatches.add(item) },
            )
        val scope = CommandPaletteScope("https://hermes.invalid", "demo", "work", "s1", SessionModelOwner())
        val model = "probe-last-519"
        val catalog =
            buildList {
                listOf("a", "b").forEach { provider ->
                    repeat(260) { position ->
                        val name = if (position == 259) model else "ordinary-$position"
                        add(CommandPaletteModelEntry(name, name, provider, "Same · $provider", isFavorite = provider == "b"))
                    }
                }
            }
        val snapshot =
            CommandPaletteDataSourceSnapshot(
                scope = scope,
                connected = true,
                activeSessionId = "s1",
                activeProfileId = "work",
                models = catalog,
            )
        controller.updateSnapshot(snapshot)
        controller.open()
        ui.setContent { HermesTheme { CommandPaletteSheet(controller) } }
        val input = ui.onNodeWithTag("command-palette-input")
        input.performTextReplacement("ordinary")
        input.performTextReplacement(model)
        tapPaletteResult("model:b:$model")
        val wanted = CommandPaletteTarget.SelectModel(model, "b")
        val next = scope.copy(sessionId = "s2", modelOwner = SessionModelOwner())
        ui.runOnIdle {
            assertEquals(wanted, controller.pendingConfirmation?.target)
            assertTrue(dispatches.isEmpty())
            controller.updateSnapshot(snapshot.copy(scope = next, activeSessionId = "s2"))
        }
        ui.runOnIdle {
            assertEquals(null, controller.pendingConfirmation)
            assertTrue(dispatches.isEmpty())
        }
        tapPaletteResult("model:b:$model")
        ui.onNodeWithText("确认切换").assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals(wanted, dispatches.single().target)
            assertEquals(next, dispatches.single().scope)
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
        ui.onNodeWithTag("timeline-questions").performScrollToIndex(0)
        ui
            .onAllNodesWithContentDescription("标记为重点提问")[0]
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        ui.runOnIdle { assertTrue(nodes.first().bookmarked) }

        ui.onNodeWithText("重点标记").performScrollTo().performClick()
        ui.onNodeWithText("第1轮问题：核对 Android 14 特性清单").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("第3轮问题：核对 Android 14 特性清单").assertDoesNotExist()

        // Clear bookmark filter and jump to node 3
        ui.onNodeWithText("重点标记").performScrollTo().performClick()
        ui.onNodeWithTag("timeline-questions").performScrollToIndex(2)
        ui
            .onNodeWithText("第3轮问题：核对 Android 14 特性清单")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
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
                                .put("label", secretMemoryProse)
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
                            .put("title", secretMemoryProse)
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

            val search = ui.onNodeWithTag("star-map-search")
            val timeline = ui.onNodeWithTag("star-map-timeline")
            ui.onNodeWithContentDescription("搜索技能或记忆节点").assertIsDisplayed()
            ui.onNodeWithContentDescription("星图回放时间").assertIsDisplayed()
            search.performClick()
            search.performTextReplacement("LINT")
            search.performImeAction()
            search.assertIsNotFocused()

            ui.onNodeWithText("1/3 · ", substring = true).assertIsDisplayed()
            timeline.performSemanticsAction(SemanticsActions.SetProgress) { it(0f) }
            ui.onNodeWithText("0/3 · ", substring = true).assertIsDisplayed()
            ui.onNodeWithContentDescription("清空搜索").performClick()
            ui.onNodeWithText("1/3 · ", substring = true).assertIsDisplayed()
            ui.mainClock.autoAdvance = false
            try {
                ui.onNodeWithContentDescription("播放生长回放").performClick()
                ui.mainClock.advanceTimeBy(150L)
                ui.onNodeWithContentDescription("暂停生长回放").assertIsDisplayed()
                timeline.performSemanticsAction(SemanticsActions.SetProgress) { it(0.5f) }
                ui.mainClock.advanceTimeBy(500L)
                ui.onNodeWithContentDescription("播放生长回放").assertIsDisplayed()
                val slider = timeline.fetchSemanticsNode().config
                assertEquals(0.5f, slider[SemanticsProperties.ProgressBarRangeInfo].current, 0.001f)
                assertEquals(
                    "${formatStarMapEpochDate(1_700_050_000L)}，显示 2 个节点，共 3 个",
                    slider[SemanticsProperties.StateDescription],
                )
            } finally {
                ui.mainClock.autoAdvance = true
            }
            val canvas = ui.onNodeWithTag("star-map-canvas")
            val point = computedLayout.positions.getValue("skill-deploy")
            canvas.performTouchInput { down(center + Offset(point.x, point.y)) }
            try {
                timeline.performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
                ui.onNodeWithText("3/3 · ", substring = true).assertIsDisplayed()
            } finally {
                canvas.performTouchInput { up() }
            }
            ui.onNodeWithText("deploy-helper").assertDoesNotExist()
            assertEquals(1, server.requestCount)
            timeline.performSemanticsAction(SemanticsActions.SetProgress) { it(0.5f) }
            search.performTextReplacement("no-such-node")
            ui.onNodeWithText("0/3 · ", substring = true).assertIsDisplayed()
            // Open HML v3 Layout-Only Share dialog and verify zero personal memory prose leakage
            ui.onNodeWithContentDescription("分享星图布局").performClick()
            ui.onNodeWithText("分享布局码").assertIsDisplayed()
            ui.onNodeWithText("不包含个人记忆正文", substring = true).assertIsDisplayed()

            ui.waitUntil(timeoutMillis = 10_000L) {
                ui.onAllNodes(hasText("HML", substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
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
            val payload = StarMapShareCodec.decodeRawPayloadBytes(hmlCode).toString(Charsets.UTF_8)
            assertFalse(payload.contains("999-88-7777"))
            assertFalse(payload.contains("abc123456789"))
            assertEquals("记忆 1", decoded.nodes.single { it.kind == StarMapNodeKind.MEMORY }.label)
            assertEquals("deploy-helper", decoded.nodes.first().label)
            assertEquals(3, decoded.nodes.size)
            assertEquals(2, decoded.edges.size)
            assertTrue("Decoded HML v3 layout must have zero personal memory cards", decoded.memory.isEmpty())

            // Round-trip import preview inside the dialog
            ui.onNodeWithText("导入预览").performClick()
            ui.onNodeWithTag("star-map-import").performTextReplacement(hmlCode)
            ui.onNodeWithText("解析预览").performClick()
            ui.waitUntil(timeoutMillis = 10_000L) {
                ui.onAllNodes(hasText("正在预览导入的布局（仅结构，不含记忆正文）")).fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("正在预览导入的布局（仅结构，不含记忆正文）").assertIsDisplayed()
            ui.onNodeWithText("3/3 · ", substring = true).assertIsDisplayed()
            ui.onNodeWithContentDescription("导出原始记忆数据").assertIsNotEnabled()
            ui.onNodeWithText("返回实时星图").performClick()
            ui.onNodeWithText("0/3 · ", substring = true).assertIsDisplayed()
            ui.onNodeWithContentDescription("清空搜索").performClick()
            ui.onNodeWithText("2/3 · ", substring = true).assertIsDisplayed()
            assertEquals(1, server.requestCount)
            assertTrue(SelfAppControlGuard.isProtected)
            val export = ui.onNodeWithContentDescription("导出原始记忆数据")
            export.assertIsEnabled()
            export.performClick()
            ui.onNodeWithText("不能用作完整备份", substring = true).performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("复制 JSON").assertIsNotEnabled()
            ui.onNodeWithText("我确认将这些私人数据复制到剪贴板").performScrollTo().performClick()
            ui.onNodeWithText("复制 JSON").assertIsEnabled()
            ui.onNodeWithText("取消").performClick()
            val clip = privateStarMapClip("synthetic")
            assertTrue(clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
            assertEquals("synthetic", clip.getItemAt(0).text.toString())
            assertEquals(1, server.requestCount)
            server.enqueue(MockResponse().setResponseCode(403).setBody("{}"))
            ui.onNodeWithContentDescription("刷新星图").performClick()
            ui.waitUntil(timeoutMillis = 10_000L) {
                ui.onAllNodes(hasText("重新加载星图")).fetchSemanticsNodes().isNotEmpty()
            }
            export.assertIsNotEnabled()
            ui.onNodeWithText("devops", substring = true).assertDoesNotExist()
            ui.onNodeWithContentDescription("分享星图布局").performClick()
            ui.onNodeWithText("分享布局码").assertDoesNotExist()
            ui.onNodeWithText("复制布局码").assertDoesNotExist()
            ui.onNodeWithText("系统分享").assertDoesNotExist()
            ui.onNodeWithTag("star-map-import").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("关闭").performClick()
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun lateLiveGraphPreservesImportAndLargeGraphRendersTheLastFilter() {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val keys = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val http =
            OkHttpClient
                .Builder()
                .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
                .protocols(listOf(Protocol.HTTP_1_1))
                .readTimeout(30L, TimeUnit.SECONDS)
                .proxy(Proxy.NO_PROXY)
                .build()
        val nodes = JSONArray()
        repeat(200) { index ->
            nodes.put(
                JSONObject()
                    .put("id", "skill-$index")
                    .put("kind", "skill")
                    .put("timestamp", 1_700_000_000L + index * 60L),
            )
        }
        val response = MockResponse().setBody(JSONObject().put("nodes", nodes).toString())
        MockWebServer().use { server ->
            server.useHttps(keys.sslSocketFactory(), false)
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val origin = "https://127.0.0.1:${server.port}/".toHttpUrl()
            val client = MemoryEditorClient(origin, http) { NativeAccountIdentity("device-user", "nous") }
            val input = ui.onNodeWithTag("star-map-import")
            val draft = "HML-draft"
            try {
                ui.setContent {
                    HermesTheme { StarMapScreen("alpha", "加载测试", client, onBack = {}) }
                }
                ui.onNodeWithContentDescription("分享星图布局").performClick()
                ui.onNodeWithText("分享布局码").assertDoesNotExist()
                ui.onNodeWithText("系统分享").assertDoesNotExist()
                input.performTextReplacement(draft)
            } finally {
                server.enqueue(response)
            }
            ui.waitUntil(timeoutMillis = 10_000L) {
                ui.onAllNodes(hasText("分享布局码")).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(draft, input.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            ui.onNodeWithText("关闭").performClick()

            val search = ui.onNodeWithTag("star-map-search")
            val timeline = ui.onNodeWithTag("star-map-timeline")
            search.performClick()
            search.performTextReplacement("no-match")
            search.performTextReplacement("skill-199")
            search.performImeAction()
            timeline.performSemanticsAction(SemanticsActions.SetProgress) { it(0f) }
            ui.waitUntil(timeoutMillis = 10_000L) {
                ui.onAllNodes(hasText("0/200 · ${formatStarMapEpochDate(1_700_000_000L)}")).fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("没有符合筛选条件的星图节点").assertIsDisplayed()
            timeline.performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
            ui.waitUntil(timeoutMillis = 10_000L) {
                ui.onAllNodes(hasText("1/200 · ${formatStarMapEpochDate(1_700_011_940L)}")).fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("没有符合筛选条件的星图节点").assertDoesNotExist()
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun starMapExportRequiresConfirmationAndWritesOnlyTheReviewedGraph() {
        val clips = mutableListOf<ClipData>()
        val graph = StarMapGraph(memory = listOf(StarMapMemoryCard(StarMapMemorySource.MEMORY, null, "note", "synthetic private text")))
        var open by mutableStateOf(true)
        var reject = true
        ui.setContent {
            HermesTheme {
                if (open) {
                    StarMapRawExportDialog(
                        label = "测试助手",
                        graph = graph,
                        onDismiss = { open = false },
                        writeClip = { clip ->
                            if (reject) error("synthetic clipboard unavailable")
                            clips.add(clip)
                        },
                    )
                }
            }
        }
        val check = ui.onNodeWithText("我确认将这些私人数据复制到剪贴板")
        val copy = ui.onNodeWithText("复制 JSON")
        copy.assertIsNotEnabled()
        check.performScrollTo().performClick()
        ui.onNodeWithText("取消").performClick()
        ui.runOnIdle {
            assertFalse(open)
            assertTrue(clips.isEmpty())
            open = true
        }
        copy.assertIsNotEnabled()
        check.performScrollTo().performClick()
        copy.performClick()
        ui.waitUntil(timeoutMillis = 10_000L) {
            ui.onAllNodes(hasText("未能复制星图数据", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        ui.runOnIdle {
            assertTrue(open)
            assertTrue(clips.isEmpty())
            reject = false
        }
        copy.performClick()
        ui.waitUntil(timeoutMillis = 10_000L) { !open }
        ui.runOnIdle {
            val clip = clips.single()
            assertTrue(clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
            assertEquals(formatRawStarMapExportJson(graph), clip.getItemAt(0).text.toString())
        }
    }

    @Test
    fun starMapNodeRequiresSuccessfulReadAndRetainsDraftOnRejectedMutation() {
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
            server.enqueue(MockResponse().setBody("""{"ok":false,"content":"不可编辑"}"""))
            server.enqueue(MockResponse().setBody("""{"ok":true,"id":"m1","kind":"memory","content":"原文"}"""))
            server.enqueue(MockResponse().setBody("""{"ok":false,"message":"保存被拒绝"}"""))
            server.enqueue(MockResponse().setBody("""{"ok":false,"message":"删除被拒绝"}"""))
            val origin = "https://127.0.0.1:${server.port}/".toHttpUrl()
            val client = MemoryEditorClient(origin, http) { NativeAccountIdentity("device-user", "nous") }

            val node = StarMapNode("m1", "测试记忆", StarMapNodeKind.MEMORY)
            var mutations = 0
            ui.setContent {
                HermesTheme {
                    StarMapNodeInspectorSheet(
                        profile = "alpha",
                        node = node,
                        graph = StarMapGraph(nodes = listOf(node)),
                        readOnlyPreview = false,
                        client = client,
                        onFocusNode = {},
                        onAccessDenied = { error(it) },
                        onOpenSession = null,
                        onMutated = { mutations++ },
                        onDismiss = {},
                    )
                }
            }

            fun awaitText(label: String) {
                ui.waitUntil(timeoutMillis = 10_000L) {
                    ui.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty()
                }
            }

            awaitText("重新读取节点")
            ui.onNodeWithText("编辑内容").assertDoesNotExist()
            ui.onNodeWithText("删除记忆").assertDoesNotExist()
            ui.onNodeWithText("重新读取节点").performScrollTo().performClick()
            awaitText("原文")
            ui.onNodeWithText("编辑内容").performScrollTo().performClick()
            ui.onNodeWithTag("star-map-node-draft").performTextReplacement("保留草稿")
            ui.onNodeWithText("保存更改").performScrollTo().performClick()
            awaitText("保存被拒绝")
            ui.onNodeWithText("保留草稿").assertExists()
            ui.onNodeWithText("取消").performScrollTo().performClick()
            ui.onNodeWithText("删除记忆").performScrollTo().performClick()
            ui.onNodeWithText("确认永久删除").performClick()
            awaitText("删除被拒绝")
            ui.onNodeWithText("原文").assertExists()
            ui.runOnIdle { assertEquals(0, mutations) }
            assertEquals(4, server.requestCount)
            assertEquals(listOf("GET", "GET", "PUT", "DELETE"), List(4) { server.takeRequest().method })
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
        val otherSubject = subject.copy(botProfile = "other")
        val store = MobileGrantStore(storage)
        val coordinator = MobileExecutionCoordinator(store)

        try {
            store.upsert(
                MobileCapabilityGrant(
                    subject = otherSubject,
                    capability = MobileCapability.REMINDERS,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(allReminders = true),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = System.currentTimeMillis(),
                ),
            )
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

            ui.onNodeWithTag("mobile-grants-available-section").assertIsDisplayed()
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

            // Two-stage in-place red revoke button revokes all grants for this Bot without touching other Bots
            ui.onNodeWithTag("mobile-grants-revoke-all").performScrollTo().performClick()
            ui.onNodeWithText("确定撤销全部？").assertIsDisplayed()
            ui.runOnIdle { assertEquals(1, store.activeGrantsFor(subject).size) }
            ui.onNodeWithTag("mobile-grants-revoke-all").performClick()
            ui.runOnIdle {
                assertTrue(store.activeGrantsFor(subject).isEmpty())
                assertTrue(store.subjectGenerationFor(subject) > 0L)
                assertEquals(1, store.activeGrantsFor(otherSubject).size)
            }
        } finally {
            storage.remove(subject.storageKey())
            storage.remove(otherSubject.storageKey())
        }
    }

    @Test
    fun mobileExecutionLedgerAndLiveBannerExposeTargetSpecificAccessibilitySemantics() {
        val subject =
            MobileGrantSubject(
                serverOrigin = "https://hermes.invalid",
                accountIdentity = "acct-a11y-${UUID.randomUUID()}",
                deviceId = "device-a11y",
                botProfile = "default",
            )
        val store = MobileGrantStore(InMemoryMobileGrantStorage())
        val coordinator = MobileExecutionCoordinator(store)
        val now = System.currentTimeMillis()
        val calGrant =
            store.upsert(
                MobileCapabilityGrant(
                    subject = subject,
                    capability = MobileCapability.CALENDAR,
                    allowedOperations = setOf(MobileOperationType.CREATE),
                    dataScope = MobileDataScope(allCalendars = true),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = now,
                ),
            )
        val handle =
            requireNotNull(
                coordinator.begin(
                    request =
                        MobileActionAccessRequest(
                            subject = subject,
                            capability = MobileCapability.CALENDAR,
                            operation = MobileOperationType.CREATE,
                            actionName = "calendar.create",
                            requestId = "req-a11y-1",
                            nowWallMs = now,
                        ),
                    grant = calGrant,
                    autonomous = true,
                    scopeSummary = "工作日程",
                    initialStatus = MobileExecutionStatus.RUNNING,
                ),
            )

        ui.setContent {
            HermesTheme {
                Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    MobileLiveExecutionBanner(
                        subject = subject,
                        coordinator = coordinator,
                    )
                    MobileExecutionLedgerSection(
                        entries = coordinator.entriesFor(subject),
                        onStopEntry = { coordinator.stopExecution(it) },
                        onRevokeEntryGrant = { entry ->
                            entry.grantId?.let { coordinator.revokeGrant(subject, it) }
                        },
                    )
                }
            }
        }

        ui.onNodeWithContentDescription("停止 default 的日历 新增日程").assertExists()
        ui.onNodeWithContentDescription("停止 日历 新增日程").assertExists()
        ui.onNodeWithContentDescription("撤权 日历 新增日程").assertExists()

        val liveRegionNodes =
            ui
                .onAllNodes(hasText("日历", substring = true))
                .fetchSemanticsNodes()
                .filter { it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite }
        assertTrue("Expected Polite liveRegion on active mobile execution banner", liveRegionNodes.isNotEmpty())

        ui.runOnIdle { coordinator.stopExecution(handle.entryId) }
    }

    @Test
    fun resolveEnrolledMobileGrantSubjectTracksActiveStateAndReactsToRegistrationChanges() {
        val origin = "https://grants-parity.invalid/".toHttpUrl()
        val api = Api(context, origin)
        val userId = "user-${UUID.randomUUID()}"
        val scope = AccountStorageScope.forAccount(origin, NativeAccountIdentity(userId, "test"))
        val account = DashboardAccount(api, scope, userId)
        val reg = MobileRegistration(context, scope, "alpha", previous = false)
        val deviceId = "android-parity-1"

        try {
            ui.setContent {
                val regRev by MobileRegistration.revision.collectAsState()
                val resolved =
                    remember(api.origin, account, regRev) {
                        resolveEnrolledMobileGrantSubject(context, api, account, "alpha")
                    }
                HermesTheme {
                    Text(if (resolved != null) "paired:${resolved.deviceId}" else "unpaired")
                }
            }

            ui.onNodeWithText("unpaired").assertIsDisplayed()

            // Incomplete pairing must NOT be treated as an active enrolled subject
            ui.runOnIdle {
                reg.prepare(deviceId, withdrawing = false)
                assertNull(resolveEnrolledMobileGrantSubject(context, api, account, "alpha"))
            }
            ui.onNodeWithText("unpaired").assertIsDisplayed()

            // Completed pairing immediately surfaces via MobileRegistration.revision
            ui.runOnIdle {
                reg.acknowledge(deviceId, withdrawn = false)
                assertEquals(deviceId, resolveEnrolledMobileGrantSubject(context, api, account, "alpha")?.deviceId)
            }
            ui.onNodeWithText("paired:$deviceId").assertIsDisplayed()

            // Manual pause keeps enrolled subject active (distinct from permanent withdrawal)
            ui.runOnIdle {
                reg.setPaused(true)
                assertEquals(deviceId, resolveEnrolledMobileGrantSubject(context, api, account, "alpha")?.deviceId)
            }
            ui.onNodeWithText("paired:$deviceId").assertIsDisplayed()

            // Offline withdrawal and confirmed withdrawal both immediately clear active subject
            ui.runOnIdle {
                reg.prepare(deviceId, withdrawing = true)
                assertNull(resolveEnrolledMobileGrantSubject(context, api, account, "alpha"))
            }
            ui.onNodeWithText("unpaired").assertIsDisplayed()

            ui.runOnIdle {
                reg.acknowledge(deviceId, withdrawn = true)
                assertNull(resolveEnrolledMobileGrantSubject(context, api, account, "alpha"))
            }
            ui.onNodeWithText("unpaired").assertIsDisplayed()
        } finally {
            val prefKey = UUID.nameUUIDFromBytes(scope.identity.encodeToByteArray())
            context.deleteSharedPreferences(accountPreferenceName("calendar_registration", prefKey))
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
