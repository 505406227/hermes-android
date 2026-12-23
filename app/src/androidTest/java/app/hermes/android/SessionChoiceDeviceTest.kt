package app.hermes.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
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
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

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
    ) {
        ui.setContent {
            val density = LocalDensity.current.density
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
                        )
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
        ui.onNodeWithTag("session-reasoning").assertIsDisplayed().assertIsNotEnabled()
        ui.onNodeWithContentDescription("思考强度，当前服务不支持此功能").assertIsDisplayed()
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
        val draft = catalog.copy(
            currentProvider = "b",
            currentModel = selected,
            defaultReasoningEffort = "medium",
            providers = catalog.providers.map {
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
    fun missingEffortIsUnknownAndUnsupportedPersistentModeIsDisabled() {
        val draft = catalog.copy(currentProvider = "b", currentModel = selected)
        show(SessionContextSummary(0, 0, 0), draft = draft)
        ui.onNodeWithContentDescription("思考强度，未知").assertIsDisplayed()
        open("session-reasoning")
        ui.onNodeWithTag("effort-persistent").assertIsNotEnabled()
        ui.onNodeWithText("持久 · 不支持").assertIsDisplayed()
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
                    val model = SessionParameterState(
                        visible = true, provider = "b", model = selected, canSwitchModel = true,
                    ).forCatalog(catalog).withRestrictions(ControlIssue.Offline, null)
                    val viewport = composerViewport(
                        height.value, 48.dp, 0.dp, false, false, false, modelPickerOpen = menu == SessionMenu.Models,
                    )
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        ComposerInputRows(
                            inline = viewport.inline, editor = {}, leading = {}, trailing = {},
                            choices = if (!viewport.inline) {
                                {
                                    SessionChoiceBar(
                                        SessionChoiceControls(
                                            state = model, menu = menu, catalog = catalog, summary = null, busy = false,
                                            open = { menu = it }, dismiss = { menu = null },
                                            selectModel = { _, _ -> error("offline") }, selectEffort = { error("offline") },
                                        ),
                                        Modifier.width(274.dp),
                                    )
                                }
                            } else null,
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
        open("session-context")
        ui.onNodeWithText("0%").assertDoesNotExist()
        ui.onNodeWithText("— / 100").assertIsDisplayed()
        ui.onNodeWithText("用量明细").assertDoesNotExist()
    }
}
