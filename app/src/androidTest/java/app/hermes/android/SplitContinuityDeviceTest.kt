package app.hermes.android

import android.content.Context
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

/** Exercise the real split layout and chat menu. A saveable offset alone cannot prove a pane stayed mounted. */
class SplitContinuityDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private class Pane {
        var mounts = 0
        var disposals = 0
        var backs = 0
        var handlesBack = false
        lateinit var scroll: ScrollState
    }

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val file = "split-continuity-${UUID.randomUUID()}"
    private val prefs = context.getSharedPreferences(file, Context.MODE_PRIVATE)
    private val organization = SessionOrganization(prefs)
    private val mutations = SidebarMutationCallbacks()
    private val primary = Pane()
    private val kanban = Pane()
    private val library = Pane()
    private val cron = Pane()
    private val navigation = ScheduleNavigation()
    private val panes = setOf(SplitSecondaryPane.KANBAN, SplitSecondaryPane.LIBRARY, SplitSecondaryPane.CRON)
    private var state by mutableStateOf(SplitWorkspaceState(activePane = SplitSecondaryPane.KANBAN))
    private var width by mutableIntStateOf(420)
    private var height by mutableIntStateOf(600)
    private var account by mutableStateOf("alpha")
    private var editingSchedule by mutableStateOf(false)
    private lateinit var back: OnBackPressedDispatcher
    private lateinit var metrics: SplitLayoutMetrics

    @After
    fun cleanup() {
        context.deleteSharedPreferences(file)
    }

    @Composable
    private fun ReadingPane(
        pane: Pane,
        tag: String,
    ) {
        val scroll = rememberScrollState()
        val listens = pane !== primary && LocalPaneBackEnabled.current
        BackHandler(enabled = listens) { pane.backs++ }
        DisposableEffect(pane) {
            pane.mounts++
            onDispose { pane.disposals++ }
        }
        SideEffect {
            pane.handlesBack = listens
            pane.scroll = scroll
        }
        Box(Modifier.fillMaxSize().testTag(tag).verticalScroll(scroll)) {
            Spacer(Modifier.fillMaxWidth().height(3000.dp))
        }
    }

    private fun mount() {
        ui.setContent {
            val dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            SideEffect { back = dispatcher }
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val scale = minOf(constraints.maxWidth / 920f, constraints.maxHeight / 650f)
                CompositionLocalProvider(LocalInterfacePreferences provides prefs, LocalDensity provides Density(scale, 1f)) {
                    HermesTheme {
                        Box(Modifier.size(width.dp, height.dp)) {
                            SplitWorkspaceLayout(
                                activePane = state.activePane,
                                availablePanes = panes,
                                composerFocused = state.composerFocused,
                                scheduleNavigation = navigation,
                                onSelectPane = { state = state.selectPane(it, panes) },
                                onCloseSplit = { state = state.close() },
                                accountKey = account,
                                manualExpandedOverride = state.manualExpandedOverride,
                                onManualExpandedOverrideChange = { state = state.withManualExpandedOverride(it) },
                                secondaryContent = {
                                    when (it) {
                                        SplitSecondaryPane.KANBAN -> ReadingPane(kanban, "test-board")
                                        SplitSecondaryPane.LIBRARY -> ReadingPane(library, "test-files")
                                        SplitSecondaryPane.CRON -> {
                                            navigation.Bind(inPane = true, canLeave = { !editingSchedule }, back = { false })
                                            ReadingPane(cron, "test-schedule")
                                        }
                                        else -> error("Unexpected pane")
                                    }
                                },
                            ) { layout ->
                                SideEffect { metrics = layout }
                                Column(Modifier.fillMaxSize()) {
                                    ChatOverflowMenu(
                                        actions = emptyList(),
                                        target = { null },
                                        organization = organization,
                                        mutations = mutations,
                                        onNewChat = { error("Unexpected new chat") },
                                        onDirectory = { error("Unexpected directory") },
                                        onRecents = { error("Unexpected sidebar") },
                                        splitOpen = state.isOpen,
                                        onToggleSplit = { state = state.toggle(panes, SplitSecondaryPane.KANBAN) },
                                    ) { _, _ -> error("Unexpected tools") }
                                    ReadingPane(primary, "test-chat")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun read(
        pane: Pane,
        offset: Int,
    ): ScrollState =
        ui.runOnIdle {
            val scroll = pane.scroll
            assertTrue(scroll.maxValue > offset)
            scroll.dispatchRawDelta((offset - scroll.value).toFloat())
            assertEquals(offset, scroll.value)
            scroll
        }

    private fun retained(
        pane: Pane,
        expected: ScrollState,
        offset: Int,
    ) {
        ui.runOnIdle {
            assertSame(expected, pane.scroll)
            assertEquals(offset, pane.scroll.value)
            assertEquals(1, pane.mounts)
            assertEquals(0, pane.disposals)
        }
    }

    @Test
    fun simpleMenuOpensAndClosesSplitWithoutReplacingChat() {
        state = state.close()
        mount()
        val chat = read(primary, 87)
        ui.onNodeWithContentDescription("更多会话操作").performClick()
        ui.onNodeWithText("展开全部操作").performScrollTo().performClick()
        ui.onNodeWithText("分屏查看").performScrollTo().performClick()
        ui.onNodeWithTag("test-board").assertIsDisplayed()
        retained(primary, chat, 87)
        ui.onNodeWithContentDescription("更多会话操作").performClick()
        ui.onNodeWithText("展开全部操作").assertExists()
        ui.onNodeWithText("关闭分屏").performScrollTo().performClick()
        ui.onNodeWithTag("split-secondary").assertDoesNotExist()
        retained(primary, chat, 87)
        ui.runOnIdle {
            assertFalse(state.isOpen)
            assertEquals(1, kanban.disposals)
        }
    }

    @Test
    fun readingOffsetsAndEffectsSurviveWidthTiersFocusCollapseAndManualReopen() {
        mount()
        val chat = read(primary, 91)
        val board = read(kanban, 167)
        for ((next, tier) in listOf(760 to WindowWidthTier.MEDIUM, 880 to WindowWidthTier.EXPANDED, 420 to WindowWidthTier.COMPACT)) {
            ui.runOnIdle { width = next }
            ui.runOnIdle { assertEquals(tier, metrics.tier) }
            retained(primary, chat, 91)
            retained(kanban, board, 167)
        }
        ui.runOnIdle { state = state.withComposerFocus(true) }
        ui.onNodeWithTag("split-summary-bar").assertIsDisplayed()
        ui.onNodeWithTag("test-board").assertDoesNotExist()
        ui.runOnIdle {
            assertTrue(metrics.secondaryCollapsedToSummary)
            assertFalse(kanban.handlesBack)
        }
        retained(primary, chat, 91)
        retained(kanban, board, 167)
        ui.onNodeWithTag("split-summary-bar").performClick()
        ui.onNodeWithTag("test-board").assertIsDisplayed()
        ui.runOnIdle {
            assertTrue(state.manualExpandedOverride)
            assertTrue(kanban.handlesBack)
        }
        retained(kanban, board, 167)
        ui.runOnIdle { back.onBackPressed() }
        ui.runOnIdle {
            assertEquals(1, kanban.backs)
            assertTrue(state.isOpen)
            state = state.withComposerFocus(false)
        }
        ui.runOnIdle { state = state.withComposerFocus(true) }
        ui.onNodeWithTag("split-summary-bar").assertIsDisplayed()
        ui.runOnIdle { back.onBackPressed() }
        ui.runOnIdle {
            assertEquals(1, kanban.backs)
            assertFalse(state.isOpen)
        }
        retained(primary, chat, 91)
    }

    @Test
    fun saveableOffsetsBelongToOnePaneAndOneAccountEvenAfterTemporaryHiding() {
        mount()
        val chat = read(primary, 75)
        read(kanban, 123)
        ui.runOnIdle { state = state.selectPane(SplitSecondaryPane.LIBRARY, panes) }
        ui.onNodeWithTag("test-files").assertIsDisplayed()
        ui.runOnIdle { assertEquals(0, library.scroll.value) }
        read(library, 241)
        ui.runOnIdle { state = state.selectPane(SplitSecondaryPane.KANBAN, panes) }
        ui.onNodeWithTag("test-board").assertIsDisplayed()
        val (board, disposals) =
            ui.runOnIdle {
                assertEquals(123, kanban.scroll.value)
                width = 328
                kanban.scroll to kanban.disposals
            }
        ui.onNodeWithTag("split-secondary").assertDoesNotExist()
        ui.runOnIdle { assertEquals(disposals + 1, kanban.disposals) }
        retained(primary, chat, 75)
        ui.runOnIdle { width = 420 }
        ui.onNodeWithTag("test-board").assertIsDisplayed()
        ui.runOnIdle {
            assertNotSame(board, kanban.scroll)
            assertEquals(123, kanban.scroll.value)
            state = state.selectPane(SplitSecondaryPane.LIBRARY, panes)
        }
        ui.onNodeWithTag("test-files").assertIsDisplayed()
        val previous =
            ui.runOnIdle {
                assertEquals(241, library.scroll.value)
                account = "beta"
                library.scroll
            }
        ui.onNodeWithTag("test-files").assertIsDisplayed()
        ui.runOnIdle {
            assertNotSame(previous, library.scroll)
            assertEquals(0, library.scroll.value)
            state = state.selectPane(SplitSecondaryPane.KANBAN, panes)
        }
        ui.onNodeWithTag("test-board").assertIsDisplayed()
        ui.runOnIdle { assertEquals(0, kanban.scroll.value) }
    }

    @Test
    fun shortViewportCannotCollapseAScheduleUntilTheBoundEditorAllowsLeaving() {
        state = state.selectPane(SplitSecondaryPane.CRON, panes)
        mount()
        val schedule = read(cron, 137)
        ui.runOnIdle {
            editingSchedule = true
            height = 390
        }
        ui.onNodeWithTag("test-schedule").assertIsDisplayed()
        ui.onNodeWithTag("split-summary-bar").assertDoesNotExist()
        ui.runOnIdle { assertFalse(navigation.canLeavePane()) }
        retained(cron, schedule, 137)
        ui.runOnIdle { editingSchedule = false }
        ui.onNodeWithTag("split-summary-bar").assertIsDisplayed()
        retained(cron, schedule, 137)
        ui.runOnIdle { height = 600 }
        ui.onNodeWithTag("test-schedule").assertIsDisplayed()
        retained(cron, schedule, 137)
    }
}
