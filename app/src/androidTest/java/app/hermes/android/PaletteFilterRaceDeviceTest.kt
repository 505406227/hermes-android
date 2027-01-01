package app.hermes.android

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollToNode
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PaletteFilterRaceDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private val routed = mutableListOf<String>()
    private val controller =
        CommandPaletteController(
            usageTracker = CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore()),
            context = InstrumentationRegistry.getInstrumentation().targetContext,
            onDispatchTarget = { _, item -> routed += item.id },
        )
    private val snapshot =
        CommandPaletteDataSourceSnapshot(
            scope = CommandPaletteScope("https://hermes.invalid", "owner", "alpha", "chat"),
            activeSessionId = "chat",
            activeProfileId = "alpha",
        )
    private val first =
        ConversationTimelineNode(
            id = "question-one",
            turnNumber = 1,
            serverRowId = 14L,
            messageUid = null,
            localMessageIndex = 0,
            sentAtMs = 0L,
            dateKey = null,
            preview = "第一问",
            fullText = "第一问",
        )
    private var nodes by mutableStateOf(listOf(first))

    private fun mount(questions: Boolean) {
        controller.updateSnapshot(snapshot)
        if (questions) {
            controller.open(initialQuestionFilter = TopSearchQuestionFilter.QuestionsOnly)
        } else {
            controller.open("xjdh")
        }
        ui.setContent {
            HermesTheme {
                TopSearchDropdownPanel(
                    controller = controller,
                    timelineNodes = nodes,
                    onToggleQuestionsOnly = { routed += "read:$it" },
                    onSearchHistory = { query ->
                        routed += "history:$query"
                        true
                    },
                    onJumpToTimelineNode = { routed += "jump:${it.id}" },
                    onToggleTimelineBookmark = { node ->
                        routed += "mark:${node.id}"
                        nodes = nodes.map { if (it.id == node.id) it.copy(bookmarked = !it.bookmarked) else it }
                    },
                )
            }
        }
    }

    private fun clickFrom(row: SemanticsNodeInteraction) = checkNotNull(row.fetchSemanticsNode().config[SemanticsActions.OnClick].action)

    private fun currentCommand(): SemanticsNodeInteraction {
        val tag = "command-palette-hit:action:new_chat"
        ui.waitUntil(10_000L) { (controller.visibleResultCount ?: 0) > 0 }
        ui.onNodeWithTag("command-palette-results", useUnmergedTree = true).performScrollToNode(hasTestTag(tag))
        return ui.onNodeWithTag(tag).assertIsDisplayed()
    }

    @Test
    fun queuedCommandAndHistoryTapsCannotCrossAQuestionFilterChange() {
        mount(questions = false)
        val history = clickFrom(ui.onNodeWithText("查本机和当前实例中的对话"))
        val command = clickFrom(currentCommand())
        ui.runOnIdle {
            // Deliver both events in the same frame, before Compose can remove the old rows.
            controller.selectQuestionFilter(TopSearchQuestionFilter.QuestionsOnly)
            assertTrue(history())
            assertTrue(command())
            assertTrue(controller.visible)
            assertTrue(routed.isEmpty())
        }
        ui.onNodeWithText("在对话中仅看提问").assertExists()
        ui.runOnIdle { controller.selectQuestionFilter(TopSearchQuestionFilter.All) }
        currentCommand().performClick()
        ui.runOnIdle {
            assertEquals(listOf("action:new_chat"), routed)
            assertFalse(controller.visible)
        }
    }

    @Test
    fun filteredQuestionsCannotJumpBookmarkOrChangeReadingModeAfterSwitch() {
        mount(questions = true)
        val question = clickFrom(ui.onNodeWithTag("top-search-question:question-one"))
        val star = clickFrom(ui.onNodeWithContentDescription("标记为重点提问"))
        val read = clickFrom(ui.onNodeWithText("在对话中仅看提问"))
        ui.runOnIdle {
            controller.selectQuestionFilter(TopSearchQuestionFilter.Bookmarked)
            assertTrue(star())
            assertTrue(question())
            assertTrue(read())
            assertTrue(routed.isEmpty())
            assertTrue(controller.visible)
        }
        ui.onNodeWithText("还没有重点标记的提问").assertExists()
        ui.runOnIdle { controller.selectQuestionFilter(TopSearchQuestionFilter.QuestionsOnly) }
        ui.onNodeWithContentDescription("标记为重点提问").performClick()
        ui.onNodeWithTag("top-search-question:question-one").performClick()
        ui.runOnIdle { assertEquals(listOf("mark:question-one", "jump:question-one"), routed) }
    }

    @Test
    fun replacingTimelineRowsInvalidatesOldCallbacksWithoutACommandIndexChange() {
        mount(questions = true)
        val before = controller.revision
        val oldAccess = ui.runOnIdle { controller.retainTimelineAccess() }
        ui.runOnIdle { assertTrue(oldAccess()) }
        ui.runOnIdle { nodes = listOf(first.copy(id = "question-two", serverRowId = 27L, preview = "第二问", fullText = "第二问")) }
        ui.onNodeWithTag("top-search-question:question-two").assertExists()
        val currentAccess =
            ui.runOnIdle {
                assertEquals(before, controller.revision)
                assertFalse(oldAccess())
                assertTrue(routed.isEmpty())
                assertTrue(controller.visible)
                controller.retainTimelineAccess()
            }
        ui.runOnIdle { assertTrue(currentAccess()) }
        ui.onNodeWithTag("top-search-question:question-two").performClick()
        ui.runOnIdle {
            assertEquals(listOf("jump:question-two"), routed)
            assertFalse(controller.visible)
            assertFalse(currentAccess())
        }
    }

    @Test
    fun removingTheOnlyBookmarkInvalidatesItsOldJumpAndSecondStarBeforeRecomposition() {
        nodes = listOf(first.copy(bookmarked = true))
        mount(questions = true)
        ui.runOnIdle { controller.selectQuestionFilter(TopSearchQuestionFilter.Bookmarked) }
        val star = clickFrom(ui.onNodeWithContentDescription("取消重点标记"))
        val jump = clickFrom(ui.onNodeWithTag("top-search-question:question-one"))
        ui.runOnIdle {
            assertTrue(star())
            assertTrue(star())
            assertTrue(jump())
            assertTrue(controller.visible)
            assertEquals(listOf("mark:question-one"), routed)
            assertFalse(nodes.single().bookmarked)
        }
        ui.onNodeWithText("还没有重点标记的提问").assertExists()
        ui.runOnIdle { controller.selectQuestionFilter(TopSearchQuestionFilter.QuestionsOnly) }
        ui.onNodeWithContentDescription("标记为重点提问").performClick()
        ui.runOnIdle { assertTrue(nodes.single().bookmarked) }
    }

    private fun verifyIme(inTopBar: Boolean) {
        controller.updateSnapshot(snapshot)
        controller.open("xjdh", initialQuestionFilter = TopSearchQuestionFilter.QuestionsOnly)
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(LocalSoftwareKeyboardController provides null) {
                    if (inTopBar) {
                        TopBar(
                            title = "旧搜索事件",
                            instance = "本机",
                            onOpenSidebar = {},
                            onSearch = { controller.open() },
                            onBackToMessages = null,
                            minimal = false,
                            splitOpen = false,
                            onToggleSplit = null,
                            compactHeight = false,
                            botLabel = "助手",
                            execution = null,
                            botIdentity = null,
                            searchController = controller,
                            overflow = {},
                        )
                    } else {
                        CommandPaletteSheet(controller)
                    }
                }
            }
        }
        val field = ui.onNodeWithTag("command-palette-input").assertIsDisplayed()
        val queued = checkNotNull(field.fetchSemanticsNode().config[SemanticsActions.OnImeAction].action)
        ui.runOnIdle {
            controller.selectQuestionFilter(TopSearchQuestionFilter.All)
            assertTrue(queued())
            assertTrue(controller.visible)
            assertTrue(routed.isEmpty())
        }
        field.performImeAction()
        ui.runOnIdle {
            assertFalse(controller.visible)
            assertEquals(listOf("action:new_chat"), routed)
        }
    }

    @Test
    fun inlineImeSubmissionCannotCrossFilters() = verifyIme(inTopBar = true)

    @Test
    fun sheetImeSubmissionCannotCrossFilters() = verifyIme(inTopBar = false)

    @Test
    fun newSessionSnapshotInvalidatesQueuedBookmarkAndReadingModeEvents() {
        mount(questions = true)
        val star = clickFrom(ui.onNodeWithContentDescription("标记为重点提问"))
        val read = clickFrom(ui.onNodeWithText("在对话中仅看提问"))
        ui.runOnIdle {
            controller.updateSnapshot(snapshot.copy(scope = snapshot.scope.copy(sessionId = "other"), activeSessionId = "other"))
            assertTrue(star())
            assertTrue(read())
            assertTrue(controller.visible)
            assertTrue(routed.isEmpty())
        }
        ui.onNodeWithText("在对话中仅看提问").performClick()
        ui.runOnIdle {
            assertEquals(listOf("read:true"), routed)
            assertFalse(controller.visible)
        }
    }
}
