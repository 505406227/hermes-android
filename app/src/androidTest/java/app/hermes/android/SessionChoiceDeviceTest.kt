package app.hermes.android

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class SessionChoiceDeviceTest {
    @get:Rule
    val ui = createComposeRule()
    private val selected = "reasoning-2026-very-long-choice-with/extra-label-020"
    private val catalog =
        ModelCatalogSnapshot(
            listOf(
                DesensitizedModelProvider("a", "服务甲", listOf("new", "shared") + (1..84).map { "other-$it" }),
                DesensitizedModelProvider("b", "服务乙", listOf("shared", selected), efforts = mapOf(selected to listOf("low", "max"))),
                DesensitizedModelProvider("c", "无效", listOf("denied"), authenticated = false),
            ),
        )
    private val calls = mutableListOf<String>()

    private fun show(
        summary: SessionContextSummary,
        running: Boolean = false,
        fontScale: Float = 1f,
        draft: ModelCatalogSnapshot? = null,
        restriction: ControlIssue? = null,
        style: ChoiceBarStyle = ChoiceBarStyle.InlineMatte,
        locale: HermesLocale = HermesLocale.ZH_CN,
    ) {
        ui.setContent {
            val density = LocalDensity.current.density
            ProvideHermesLocaleLayoutDirection(effectiveLocale = locale) {
                CompositionLocalProvider(LocalDensity provides Density(density, fontScale)) {
                    HermesTheme {
                        var menu by remember { mutableStateOf<SessionMenu?>(null) }
                        val state =
                            draft?.let {
                                firstTurnParameters("default", FirstTurnCapabilities(true, true), it, null)
                            } ?: SessionParameterState(
                                visible = true,
                                provider = "b",
                                model = selected,
                                canSwitchModel = true,
                                reasoningEffort = "low",
                                canSwitchReasoning = true,
                            ).forCatalog(catalog)
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                            SessionChoiceBar(
                                SessionChoiceControls(
                                    state = if (restriction == null) state else state.withRestrictions(restriction, null),
                                    menu = menu,
                                    catalog = catalog,
                                    summary = summary,
                                    busy = running,
                                    open = { menu = it },
                                    dismiss = { menu = null },
                                    selectModel = { p, m -> calls.add("$p/$m") },
                                    selectEffort = { calls.add(it) },
                                ),
                                Modifier.width(234.dp),
                                style = style,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun open(tag: String) {
        val anchor = ui.onNodeWithTag(tag).assertIsDisplayed()
        val top = anchor.fetchSemanticsNode().boundsInWindow.top
        anchor.performClick()
        ui.waitUntil(4_000) { ui.onAllNodes(hasTestTag("choice-popup")).fetchSemanticsNodes().isNotEmpty() }
        val popup = ui.onNodeWithTag("choice-popup").assertIsDisplayed()
        assertTrue(popup.fetchSemanticsNode().boundsInWindow.bottom <= top + 1f)
    }

    @Test
    fun unavailableChoicesStayVisibleAndExplainTheirState() {
        show(SessionContextSummary(0, 0, 0), restriction = ControlIssue.Unsupported)
        ui.onNodeWithTag("session-model").assertIsDisplayed().assertIsNotEnabled()
        ui.onNodeWithText("不支持", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithTag("session-reasoning").assertDoesNotExist()
        ui.onNodeWithTag("choice-popup").assertDoesNotExist()
        ui.runOnIdle { assertTrue(calls.isEmpty()) }
    }

    @Test
    fun theModelButtonKeepsBothEndsOfLongVersionedNamesAtLargeFontScale() {
        show(SessionContextSummary(75, 100, 75), fontScale = 1.5f)
        ui.onNodeWithContentDescription("选择模型，当前 $selected").assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        ui
            .onNodeWithText("extra-label-020", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val result = layouts.single()
        assertTrue(result.isLineEllipsized(0))
        assertEquals(TextOverflow.MiddleEllipsis, result.layoutInput.overflow)
        open("session-model")
        ui.onNodeWithText(selected).assertIsDisplayed()
    }

    @Test
    fun longModelOpensAtTheActiveChoiceAndSelectsTheRequestedProvider() {
        show(SessionContextSummary(75, 100, 75))
        open("session-model")
        ui.onNodeWithText(selected).assertIsDisplayed()
        ui.onNodeWithText("服务乙").assertIsDisplayed()
        ui.onNodeWithText("denied").assertDoesNotExist()
        ui.onNodeWithTag("model-b/shared").performClick()
        ui.runOnIdle { assertEquals(listOf("b/shared"), calls) }
    }

    @Test
    fun largeTextKeepsEffortContextInTheVisibleButton() {
        val draft =
            catalog.copy(
                currentProvider = "b",
                currentModel = selected,
                defaultReasoningEffort = "medium",
                providers =
                    catalog.providers.map {
                        if (it.slug == "b") it.copy(efforts = mapOf(selected to listOf("medium", "max"))) else it
                    },
            )
        show(SessionContextSummary(0, 0, 0), fontScale = 2f, draft = draft)
        ui.onNodeWithContentDescription("思考强度，中等").assertIsDisplayed()
        val layout = mutableListOf<TextLayoutResult>()
        val label = ui.onNodeWithText("思考 · 中等", useUnmergedTree = true).assertIsDisplayed()
        label.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
        assertTrue(!layout.single().isLineEllipsized(0))
        // A scroll container can clip an unellipsized line. Check its visible width as well.
        val visible = label.fetchSemanticsNode().boundsInWindow.width
        assertTrue(layout.single().size.width <= visible + 2f)
        val model = ui.onNodeWithTag("session-model").fetchSemanticsNode().boundsInWindow
        val effort = ui.onNodeWithTag("session-reasoning").fetchSemanticsNode().boundsInWindow
        assertTrue(model.right <= effort.left + 1f || effort.right <= model.left + 1f)
        open("session-reasoning")
        ui.onNodeWithTag("effort-max").performClick()
        ui.runOnIdle { assertEquals(listOf("max"), calls) }
    }

    @Test
    fun firstTurnShowsBothSelectorsBeforeThereIsASession() {
        val draft = catalog.copy(currentProvider = "b", currentModel = selected, defaultReasoningEffort = "max")
        show(SessionContextSummary(0, 0, 0), draft = draft)
        ui.onNodeWithContentDescription("选择模型，当前 $selected").assertIsDisplayed()
        ui.onNodeWithContentDescription("思考强度，最大").assertIsDisplayed()
        open("session-reasoning")
        ui.onNodeWithTag("effort-low").performClick()
        ui.runOnIdle { assertEquals(listOf("low"), calls) }
    }

    @Test
    fun missingEffortIsDefaultAndUnsupportedPersistentModeIsOmitted() {
        val draft = catalog.copy(currentProvider = "b", currentModel = selected)
        show(SessionContextSummary(0, 0, 0), draft = draft)
        ui.onNodeWithContentDescription("思考强度，默认").assertIsDisplayed()
        open("session-reasoning")
        ui.onNodeWithTag("effort-persistent").assertDoesNotExist()
        ui.onNodeWithText("持久 · 不支持").assertDoesNotExist()
        ui.runOnIdle { assertTrue(calls.isEmpty()) }
    }

    @Test
    fun advertisedPersistentModeCanBeSelectedOnItsOwnRoute() {
        val draft =
            catalog.copy(
                currentProvider = "b",
                currentModel = selected,
                providers =
                    catalog.providers.map {
                        if (it.slug == "b") it.copy(efforts = mapOf(selected to listOf("low", "persistent"))) else it
                    },
            )
        show(SessionContextSummary(0, 0, 0), draft = draft)
        open("session-reasoning")
        ui.onNodeWithText("持久").performClick()
        ui.runOnIdle { assertEquals(listOf("persistent"), calls) }
    }

    @Test
    fun reasoningOnlyOffersTheSelectedModelsSupportedLevels() {
        show(SessionContextSummary(0, 100, 0), fontScale = 1.5f)
        open("session-reasoning")
        ui.onNodeWithText("高").assertDoesNotExist()
        ui.onNodeWithText("关").assertDoesNotExist()
        ui.onNodeWithText("最大").performClick()
        ui.runOnIdle { assertEquals(listOf("max"), calls) }
    }

    @Test
    fun pinnedSearchCanRevealACollapsedProviderWithoutChangingItsNormalState() {
        show(SessionContextSummary(75, 100, 75))
        open("session-model")
        ui.onNodeWithTag("provider-b").performClick()
        ui.onNodeWithTag("model-b/shared").assertDoesNotExist()
        ui.onNodeWithTag("model-search").performTextInput("SHARED")
        ui.onNodeWithTag("model-a/shared").assertIsDisplayed()
        ui.onNodeWithTag("model-b/shared").assertIsDisplayed()
        ui.onNodeWithTag("model-search").performTextReplacement("服务乙")
        ui.onNodeWithTag("model-a/shared").assertDoesNotExist()
        ui.onNodeWithTag("model-b/shared").assertIsDisplayed()
        ui.onNodeWithText("denied").assertDoesNotExist()
        ui.onNodeWithContentDescription("清空搜索").performClick()
        ui.onNodeWithTag("model-b/shared").assertDoesNotExist()
        ui.onNodeWithTag("provider-b").performClick()
        ui.waitForIdle()
        ui.onNodeWithTag("model-b/shared").assertIsDisplayed()
        ui.onNodeWithTag("model-search").performTextReplacement("other-84")
        ui.onNodeWithTag("model-a/other-84").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(listOf("a/other-84"), calls) }
    }

    @Test
    fun shrinkingTheComposerForTheKeyboardKeepsOfflineSearchFocusedAndEditable() {
        val height = mutableStateOf(680.dp)
        ui.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, 2f)) {
                HermesTheme {
                    var menu by remember { mutableStateOf<SessionMenu?>(null) }
                    val model =
                        SessionParameterState(
                            visible = true,
                            provider = "b",
                            model = selected,
                            canSwitchModel = true,
                        ).forCatalog(catalog).withRestrictions(ControlIssue.Offline, null)
                    val viewport =
                        composerViewport(
                            height.value,
                            48.dp,
                            0.dp,
                            false,
                            false,
                            false,
                            modelPickerOpen = menu == SessionMenu.Models,
                        )
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        ComposerInputRows(
                            inline = viewport.inline,
                            editor = {},
                            leading = {},
                            trailing = {},
                            choices =
                                if (!viewport.inline) {
                                    {
                                        SessionChoiceBar(
                                            SessionChoiceControls(
                                                state = model,
                                                menu = menu,
                                                catalog = catalog,
                                                summary = null,
                                                busy = false,
                                                open = { menu = it },
                                                dismiss = { menu = null },
                                                selectModel = { _, _ -> error("offline") },
                                                selectEffort = { error("offline") },
                                            ),
                                            Modifier.width(274.dp),
                                        )
                                    }
                                } else {
                                    null
                                },
                        )
                    }
                }
            }
        }
        open("session-model")
        val search = ui.onNodeWithTag("model-search")
        search.performClick().assertIsFocused().performTextInput("sha")
        ui.runOnIdle { height.value = 310.dp }
        search.assertIsFocused().assertTextEquals("sha").performTextInput("red")
        search.assertTextEquals("shared")
        ui.onNodeWithTag("model-a/shared").assertIsNotEnabled()
    }

    @Test
    fun foldingTheLastProviderKeepsTheHeaderAndSearchOnTheSameScreenLines() {
        show(SessionContextSummary(30, 100, 30))
        open("session-model")

        fun y(tag: String): Float {
            val node = ui.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode()
            return ui.runOnUiThread {
                node.layoutInfo.coordinates
                    .localToScreen(androidx.compose.ui.geometry.Offset.Zero)
                    .y
            }
        }

        fun cycle() {
            ui.waitForIdle()
            val header = y("provider-b")
            val search = y("model-search")
            repeat(2) {
                ui.onNodeWithTag("provider-b").performClick()
                ui.waitForIdle()
                assertEquals("provider", header, y("provider-b"), 2f)
                assertEquals("search", search, y("model-search"), 2f)
            }
        }
        cycle()
        ui.onNodeWithTag("model-search").performTextInput("shared")
        cycle()
    }

    @Test
    fun contextShowsCountsAndBreakdownWithoutOpeningAnotherPage() {
        show(
            SessionContextSummary(
                90,
                100,
                90,
                categories = listOf(ContextCategorySlice("history", "会话历史", 73)),
                cacheReadTokens = 12,
                tokensPerSecond = 8.5,
            ),
            running = true,
        )
        open("session-context")
        ui.onNodeWithText("90 / 100").assertIsDisplayed()
        ui.onNodeWithText("会话历史").assertIsDisplayed()
        ui.onNodeWithText("73").assertIsDisplayed()
        ui.onNodeWithText("缓存读取").assertIsDisplayed()
        ui.onNodeWithText("8.5 tok/s").assertIsDisplayed()
        ui.onNodeWithText("90%").assertDoesNotExist()
        ui.onNodeWithText("压缩上下文").assertDoesNotExist()
        ui.onNodeWithText("用量明细").assertDoesNotExist()
        ui.runOnIdle { assertTrue(calls.isEmpty()) }
    }

    @Test
    fun unknownContextIsNotPresentedAsZero() {
        show(SessionContextSummary(0, 100, 0, usageKnown = false))
        ui.onNodeWithContentDescription("上下文用量未知").assertIsDisplayed()
        val ring = ui.onNodeWithTag("session-context").assertTextEquals("—")
        assertEquals("容量 100", ring.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        open("session-context")
        ui.onNodeWithText("0%").assertDoesNotExist()
        ui.onNodeWithText("— / 100").assertIsDisplayed()
        ui.onNodeWithText("用量明细").assertDoesNotExist()
    }

    @Test
    fun footerKeepsEstimatedTokensWhenCapacityIsUnknown() {
        show(
            SessionContextSummary(1234, 0, 100, estimated = true),
            style = ChoiceBarStyle.FooterTextOnly,
            locale = HermesLocale.EN,
        )
        ui
            .onNodeWithTag("session-context")
            .assertTextEquals("—")
            .assertContentDescriptionEquals("Context usage · About 1,234 tokens used")
        open("session-context")
        ui.onNodeWithText("About 1,234 / —").assertIsDisplayed()
        ui.onNodeWithText("100%").assertDoesNotExist()
        ui.onNodeWithText("0%").assertDoesNotExist()
    }

    @Test
    fun drawerStopsLoadingOnUnknownUsageAndDistinguishesItFromZeroAndEstimates() {
        val summary = mutableStateOf<SessionContextSummary?>(null)
        val loading = mutableStateOf(true)
        lateinit var panel: ChatPanelMotion
        ui.setContent {
            HermesTheme {
                ChatSidePanel(
                    owner = "context",
                    enabled = true,
                    panes = setOf(SplitSecondaryPane.SUBAGENT),
                    contextSummary = summary.value,
                    contextLoading = loading.value,
                    secondary = { _, _ -> },
                ) { motion, _ -> panel = checkNotNull(motion) }
            }
        }
        ui.runOnIdle { panel.settle(true) }
        ui.onNodeWithTag("side-panel-context-loading").assertIsDisplayed()
        ui.runOnIdle {
            summary.value = SessionContextSummary(0, 100, 0, usageKnown = false)
            loading.value = false
        }
        ui.onNodeWithTag("side-panel-context-loading").assertDoesNotExist()
        ui.onNodeWithText("— / 100").assertIsDisplayed().assertContentDescriptionEquals("上下文用量未知 · 容量 100")
        ui.onNodeWithText("0%").assertDoesNotExist()
        ui.runOnIdle {
            summary.value = SessionContextSummary(0, 100, 99)
            loading.value = true
        }
        ui.onNodeWithTag("side-panel-context-loading").assertDoesNotExist()
        ui.onNodeWithText("0 / 100").assertIsDisplayed()
        ui.onNodeWithText("0%").assertIsDisplayed()
        ui.runOnIdle {
            summary.value = SessionContextSummary(25, 100, 0, estimated = true)
            loading.value = false
        }
        ui.onNodeWithText("约 25 / 100").assertIsDisplayed()
        ui.onNodeWithText("≈25%").assertIsDisplayed()
    }

    @Test
    fun searchingNonFavoriteInsideFavoritesShowsActiveScopeAndClearsWithoutLosingNormalState() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val key = "test-choice-scope-${UUID.randomUUID()}"
        val storage = context.getSharedPreferences(key, Context.MODE_PRIVATE)
        val library = ModelLibrary(BotProfilePreferences(storage, "account-a"), "default") { true }
        library.toggle("a/new")
        try {
            ui.setContent {
                HermesTheme {
                    var menu by remember { mutableStateOf<SessionMenu?>(null) }
                    val state =
                        SessionParameterState(
                            visible = true,
                            provider = "b",
                            model = selected,
                            canSwitchModel = true,
                            reasoningEffort = "low",
                            canSwitchReasoning = true,
                        ).forCatalog(catalog)
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        SessionChoiceBar(
                            SessionChoiceControls(
                                state = state,
                                menu = menu,
                                catalog = catalog,
                                summary = null,
                                busy = false,
                                open = { menu = it },
                                dismiss = { menu = null },
                                selectModel = { p, m -> calls.add("$p/$m") },
                                selectEffort = { calls.add(it) },
                                localLibrary = library,
                            ),
                            Modifier.width(320.dp),
                        )
                    }
                }
            }
            open("session-model")
            ui.onNodeWithTag("provider-b").performClick()
            ui.onNodeWithTag("model-b/shared").assertDoesNotExist()
            ui.onNodeWithText("收藏", substring = true).performClick()
            ui.onNodeWithTag("model-a/new").assertIsDisplayed()
            ui.onNodeWithTag("model-b/shared").assertDoesNotExist()
            ui.onNodeWithTag("model-search").performTextInput("shared")
            ui.onNodeWithTag("model-active-filter").assertIsDisplayed()
            ui.onNodeWithText("仅看收藏").assertIsDisplayed()
            ui.onNodeWithTag("model-empty-state").assertIsDisplayed()
            ui.onNodeWithText("收藏中没有匹配的模型，全部模型中有 2 项").assertIsDisplayed()
            ui.onNodeWithTag("model-empty-search-all").assertIsDisplayed().performClick()
            ui.onNodeWithTag("model-search").assertTextEquals("shared")
            ui.onNodeWithTag("model-active-filter").assertDoesNotExist()
            ui.onNodeWithTag("model-a/shared").assertIsDisplayed()
            ui.onNodeWithTag("model-b/shared").assertIsDisplayed()
            ui.onNodeWithContentDescription("清空搜索").performClick()
            ui.onNodeWithTag("model-b/shared").assertDoesNotExist()
            ui.onNodeWithTag("provider-b").performClick()
            ui.waitForIdle()
            ui.onNodeWithTag("model-b/shared").assertIsDisplayed()
        } finally {
            context.deleteSharedPreferences(key)
        }
    }

    @Test
    fun duplicateModelIdDistinguishesProviderOnOuterButtonAndTalkBackAcrossSizesAndDoubleFont() {
        val barWidth = mutableStateOf(234.dp)
        val activeCatalog = mutableStateOf(catalog)
        val activeProvider = mutableStateOf("b")
        val menuState = mutableStateOf<SessionMenu?>(null)
        ui.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, 2f)) {
                HermesTheme {
                    val state =
                        SessionParameterState(
                            visible = true,
                            provider = activeProvider.value,
                            model = "shared",
                            canSwitchModel = true,
                            reasoningEffort = "medium",
                            canSwitchReasoning = true,
                            supportedReasoningEfforts = listOf("medium", "max"),
                        )
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        SessionChoiceBar(
                            SessionChoiceControls(
                                state = state,
                                menu = menuState.value,
                                catalog = activeCatalog.value,
                                summary = SessionContextSummary(20, 100, 20),
                                busy = false,
                                open = { menuState.value = it },
                                dismiss = { menuState.value = null },
                                selectModel = { p, m -> calls.add("$p/$m") },
                                selectEffort = { calls.add(it) },
                            ),
                            Modifier.width(barWidth.value),
                        )
                    }
                }
            }
        }
        ui.onNodeWithContentDescription("选择模型，当前 服务乙，shared").assertIsDisplayed()
        ui.onNodeWithText("服务乙", useUnmergedTree = true).assertIsDisplayed()
        val narrowModel = ui.onNodeWithTag("session-model").fetchSemanticsNode().boundsInWindow
        val narrowEffort = ui.onNodeWithTag("session-reasoning").fetchSemanticsNode().boundsInWindow
        assertTrue(narrowModel.right <= narrowEffort.left + 1f || narrowEffort.right <= narrowModel.left + 1f)

        ui.runOnIdle { barWidth.value = 360.dp }
        ui.onNodeWithContentDescription("选择模型，当前 服务乙，shared").assertIsDisplayed()
        ui.onNodeWithText("shared", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("服务乙", useUnmergedTree = true).assertIsDisplayed()
        val effortLayout = mutableListOf<TextLayoutResult>()
        ui
            .onNodeWithText("思考 · 中等", useUnmergedTree = true)
            .assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(effortLayout) }
        assertTrue(!effortLayout.single().isLineEllipsized(0))

        ui.runOnIdle {
            activeCatalog.value =
                ModelCatalogSnapshot(
                    listOf(
                        DesensitizedModelProvider("a", "同名", listOf("shared")),
                        DesensitizedModelProvider("b", "同名", listOf("shared")),
                    ),
                )
        }
        ui.onNodeWithContentDescription("选择模型，当前 同名 · b，shared").assertIsDisplayed()
        ui.onNodeWithText("同名 · b", useUnmergedTree = true).assertIsDisplayed()

        ui.runOnIdle {
            activeCatalog.value =
                ModelCatalogSnapshot(
                    listOf(
                        DesensitizedModelProvider("dup", "甲", listOf("shared")),
                        DesensitizedModelProvider("dup", "乙", listOf("shared")),
                    ),
                )
            activeProvider.value = "dup"
        }
        open("session-model")
        ui.onNodeWithText("服务商 ID 缺失或重复。请核对服务商配置。").assertIsDisplayed()
        ui.onNodeWithTag("model-dup/shared").assertDoesNotExist()
    }

    @Test
    fun effortButtonDistinguishesExecutionAndDeferredStatesFromIdle() {
        val running = mutableStateOf(false)
        val pending = mutableStateOf<DeferredChoice?>(null)
        val menuState = mutableStateOf<SessionMenu?>(null)
        var checks = 0
        ui.setContent {
            HermesTheme {
                val state =
                    SessionParameterState(
                        visible = true,
                        provider = "b",
                        model = selected,
                        canSwitchModel = true,
                        reasoningEffort = "medium",
                        canSwitchReasoning = true,
                        supportedReasoningEfforts = listOf("medium", "max"),
                    )
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    SessionChoiceBar(
                        SessionChoiceControls(
                            state = state,
                            menu = menuState.value,
                            catalog = catalog,
                            summary = null,
                            busy = running.value,
                            pending = pending.value,
                            checkChoice = { checks++ },
                            open = { menuState.value = it },
                            dismiss = { menuState.value = null },
                            selectModel = { p, m -> calls.add("$p/$m") },
                            selectEffort = { calls.add(it) },
                        ),
                        Modifier.width(300.dp),
                    )
                }
            }
        }
        ui.onNodeWithContentDescription("思考强度，中等").assertIsDisplayed()
        ui
            .onNode(hasText("执行中") and hasAnyAncestor(hasTestTag("session-reasoning")), useUnmergedTree = true)
            .assertDoesNotExist()

        ui.runOnIdle { running.value = true }
        ui.onNodeWithContentDescription("思考强度，中等").assertIsDisplayed()
        ui
            .onNode(hasText("执行中") and hasAnyAncestor(hasTestTag("session-reasoning")), useUnmergedTree = true)
            .assertDoesNotExist()
        open("session-reasoning")
        ui.onNodeWithTag("reasoning-status-notice").assertIsDisplayed()
        ui.onNodeWithTag("effort-max").assertIsNotEnabled()
        ui.runOnIdle {
            assertTrue(calls.isEmpty())
            menuState.value = null
            pending.value = DeferredChoice("b", selected, "max", ChoiceReview.Waiting)
        }

        ui.onNodeWithText("待切 · 最大", useUnmergedTree = true).assertIsDisplayed()
        open("session-reasoning")
        ui.onNodeWithText("最大 · 待切换").assertIsDisplayed()
        ui.runOnIdle {
            menuState.value = null
            running.value = false
            pending.value = DeferredChoice("b", selected, "max", ChoiceReview.Unverified)
        }

        ui
            .onNode(hasText("未确认") and hasAnyAncestor(hasTestTag("session-reasoning")), useUnmergedTree = true)
            .assertIsDisplayed()
        ui
            .onNodeWithTag("session-reasoning")
            .assertContentDescriptionEquals("思考强度，中等，思考等级「最大」 是否生效仍待确认，点此核对")
        open("session-reasoning")
        ui.onNodeWithTag("effort-medium").assertIsSelected().assertTextEquals("中等")
        ui.onNodeWithTag("effort-max").assertIsNotSelected().assertTextEquals("最大 · 未确认")
        ui.runOnIdle { assertEquals(0, checks) }
        ui.onNodeWithTag("reasoning-check-choice").assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals(1, checks)
            assertTrue(calls.isEmpty())
        }
    }

    @Test
    fun compactHeightScaledFontReopensCollapsedProviderAfterSearch() {
        val viewportHeight = mutableStateOf(640.dp)
        ui.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, 1.45f)) {
                HermesTheme {
                    var menu by remember { mutableStateOf<SessionMenu?>(null) }
                    val state =
                        SessionParameterState(
                            visible = true,
                            provider = "b",
                            model = selected,
                            canSwitchModel = true,
                            reasoningEffort = "low",
                            canSwitchReasoning = true,
                        ).forCatalog(catalog)
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        Box(
                            Modifier.width(360.dp).heightIn(max = viewportHeight.value).fillMaxHeight(),
                            contentAlignment = Alignment.BottomCenter,
                        ) {
                            SessionChoiceBar(
                                SessionChoiceControls(
                                    state = state,
                                    menu = menu,
                                    catalog = catalog,
                                    summary = SessionContextSummary(75, 100, 75),
                                    busy = false,
                                    open = { menu = it },
                                    dismiss = { menu = null },
                                    selectModel = { p, m -> calls.add("$p/$m") },
                                    selectEffort = { calls.add(it) },
                                ),
                                Modifier.width(234.dp),
                            )
                        }
                    }
                }
            }
        }
        open("session-model")
        ui.onNodeWithTag("provider-b").performClick()
        ui.onNodeWithTag("model-b/shared").assertDoesNotExist()
        ui.onNodeWithTag("model-search").performTextInput("SHARED")
        ui.runOnIdle { viewportHeight.value = 340.dp }
        ui.onNodeWithTag("model-a/shared").assertIsDisplayed()
        ui.onNodeWithTag("model-b/shared").assertIsDisplayed()
        ui.onNodeWithTag("model-search").performTextReplacement("服务乙")
        ui.onNodeWithTag("model-b/shared").assertIsDisplayed()
        ui.onNodeWithContentDescription("清空搜索").performClick()
        ui.onNodeWithTag("model-b/shared").assertDoesNotExist()
        ui.runOnIdle { viewportHeight.value = 310.dp }
        ui.onNodeWithTag("provider-b").performClick()
        ui.waitForIdle()
        ui.onNodeWithTag("model-b/shared").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(listOf("b/shared"), calls) }
    }
}
