package app.hermes.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.IntState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemePackSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ComposerViewportDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun onlyStackableLocalCardsObserveDraftEditsAndCollapseOnTyping() {
        val session = SessionState("queue")
        val actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        val entries = List(4) { QueuedPrompt("item-$it", "消息 $it") }
        var queue by mutableStateOf(ComposerQueue())
        var serverCount by mutableIntStateOf(0)
        val edits = mutableIntStateOf(0)
        var reads = 0
        val signal =
            object : IntState {
                override val intValue: Int
                    get() = edits.intValue.also { reads++ }
            }
        ui.setContent {
            HermesTheme {
                QueueCards(
                    p = LocalPalette.current,
                    queue = queue,
                    resumeId = null,
                    actions = actions,
                    live = null,
                    composerBounds = Rect.Zero,
                    drag = rememberQueueCardDrag(session, actions) {},
                    collapseSignal = signal,
                    serverQueueCount = serverCount,
                )
            }
        }
        ui.runOnIdle {
            assertEquals(0, reads)
            serverCount = 4
        }
        ui.onNodeWithTag("unified-queue-panel").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(0, reads)
            queue = ComposerQueue(entries.take(3))
        }
        val first = ui.onNodeWithTag("queue-card-item-0")
        val second = ui.onNodeWithTag("queue-card-item-1")
        second.assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(0, reads)
            edits.intValue++
            queue = ComposerQueue(entries)
        }
        second.assertDoesNotExist()
        first.performClick()
        second.assertIsDisplayed()
        ui.runOnIdle { edits.intValue++ }
        second.assertDoesNotExist()
        ui.runOnIdle { queue = ComposerQueue(entries.take(3)) }
        second.assertIsDisplayed()
        val previousReads = ui.runOnIdle { reads.also { edits.intValue++ } }
        ui.runOnIdle { assertEquals(previousReads, reads) }
    }

    @Test
    fun jumpHasItsOwnSpaceAndResumeIsVisibleOnlyWhenPermitted() {
        var canResume by mutableStateOf(true)
        var jumped by mutableStateOf(false)
        var resumed = 0
        ui.setContent {
            val density = LocalDensity.current.density
            HermesTheme {
                CompositionLocalProvider(LocalDensity provides Density(density, 1.45f)) {
                    Column(Modifier.width(320.dp).height(280.dp)) {
                        ChatWithPrompts(
                            modifier = Modifier.weight(1f),
                            p = LocalPalette.current,
                            live = null,
                            readState = null,
                            allowSessionApproval = false,
                            notices = emptyList(),
                            busy = null,
                            selected = null,
                            onSelect = {},
                            onApproval = { _, _, _ -> },
                            onClarify = { _, _, _ -> },
                            onJumpToBottom = if (jumped) null else ({ jumped = true }),
                        ) {
                            Text("长文持续生成".repeat(60), Modifier.fillMaxSize().testTag("transcript"))
                        }
                        QueueCardFace(
                            p = LocalPalette.current,
                            entry = QueuedPrompt("waiting", "原草稿"),
                            number = 1,
                            height = 52.dp,
                            paused = true,
                            onClick = {},
                            onResume = if (canResume) ({ resumed++ }) else null,
                        )
                    }
                }
            }
        }
        val message = ui.onNodeWithTag("transcript")
        val action = ui.onNodeWithContentDescription("回到底部")
        val card = ui.onNodeWithTag("queue-card-waiting")
        val area = message.fetchSemanticsNode().boundsInRoot
        val button = action.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(button.bottom <= area.bottom + 1f)
        assertTrue(button.bottom <= card.fetchSemanticsNode().boundsInRoot.top + 1f)
        ui.onNodeWithText("已暂停", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("继续", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithContentDescription("1，继续队列").performClick()
        ui.runOnIdle {
            assertEquals(1, resumed)
            canResume = false
        }
        ui.onNodeWithText("继续", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithText("已暂停", useUnmergedTree = true).assertIsDisplayed()
        action.performClick()
        action.assertDoesNotExist()
        assertEquals(area.bottom, message.fetchSemanticsNode().boundsInRoot.bottom, 1f)
    }

    @Test
    fun theLastControlStaysReachableAlongsideTheDraftAndPendingApprovalInAShortWindow() {
        val session =
            SessionState("editor").apply {
                input = "保留我的输入"
                live =
                    LiveTurn().apply {
                        parts = listOf(Part.Approval("request", "查看单个附件", "", listOf("once", "deny")))
                    }
            }
        var height by mutableStateOf(320.dp)
        var lastClicked = false
        ui.setContent {
            val density = LocalDensity.current.density
            HermesTheme {
                CompositionLocalProvider(LocalDensity provides Density(density, 2f)) {
                    Column(Modifier.width(320.dp).height(height)) {
                        ChatWithPrompts(
                            modifier = Modifier.weight(1f),
                            p = LocalPalette.current,
                            live = session.live,
                            readState = null,
                            allowSessionApproval = false,
                            notices = emptyList(),
                            busy = null,
                            selected = null,
                            onSelect = {},
                            onApproval = { _, _, _ -> error("Unexpected approval") },
                            onClarify = { _, _, _ -> error("Unexpected answer") },
                            onJumpToBottom = null,
                        ) { Box(Modifier.fillMaxSize()) }
                        ChatComposer(
                            p = LocalPalette.current,
                            session = session,
                            queue = session.queue,
                            actions =
                                ComposerQueueActions({
                                }, { _, _ ->
                                }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {}),
                            runningInput = RunningInput.Queue,
                            onSend = { error("Unexpected send") },
                            onStop = { error("Unexpected stop") },
                            availableHeight = height,
                            status = {
                                repeat(7) { index ->
                                    TextButton(
                                        onClick = { lastClicked = index == 6 },
                                        modifier = Modifier.testTag("extra-$index"),
                                    ) { Text("第${index + 1}项") }
                                }
                            },
                        )
                    }
                }
            }
        }
        ui.onNodeWithTag("composer-action").assertIsDisplayed()
        ui.runOnIdle { height = 220.dp }
        ui
            .onNodeWithTag("extra-6")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        ui.onNodeWithTag("chat-prompt-controls").assertIsDisplayed()
        ui.onNodeWithTag("composer-action").assertIsDisplayed()
        ui.onNodeWithTag("extra-0").performScrollTo().assertIsDisplayed()
        ui.runOnIdle {
            assertTrue(lastClicked)
            assertEquals("保留我的输入", session.input)
        }
    }

    @Test
    fun firstInteractiveFrameAndIntermediateClockFramesKeepDraftVisibleAndStableOn390dpLight() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = ChatState()
        val intake = AttachmentIntake(owner, ComposerAttachmentStore(context)) { _, _ -> false }
        val session = SessionState("cold-draft")
        val sent = mutableListOf<String>()
        var allowSend by mutableStateOf(false)
        var choices by mutableStateOf<SessionChoiceControls?>(null)
        val checkingChoices =
            SessionChoiceControls(
                state = SessionParameterState().withRestrictions(ControlIssue.Checking, ControlIssue.Checking),
                menu = null,
                catalog = null,
                summary = null,
                busy = false,
                open = {},
                dismiss = {},
                selectModel = { _, _ -> },
                selectEffort = {},
                resetFirstTurn = {},
                firstTurn = true,
            )
        val settledChoices =
            SessionChoiceControls(
                state =
                    SessionParameterState(
                        visible = true,
                        model = "deepseek-v4.1-flash",
                        canSwitchModel = true,
                        reasoningEffort = "medium",
                        supportedReasoningEfforts = listOf("low", "medium", "high"),
                        canSwitchReasoning = true,
                    ),
                menu = null,
                catalog = null,
                summary = null,
                busy = false,
                open = {},
                dismiss = {},
                selectModel = { _, _ -> },
                selectEffort = {},
            )
        ui.setContent {
            val density = LocalDensity.current.density
            HermesTheme(darkTheme = false) {
                CompositionLocalProvider(LocalDensity provides Density(density, 1f)) {
                    Box(Modifier.width(390.dp).height(640.dp).padding(horizontal = 20.dp)) {
                        ChatComposer(
                            p = LocalPalette.current,
                            session = session,
                            queue = session.queue,
                            actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {}),
                            runningInput = RunningInput.Queue,
                            attachmentIntake = intake,
                            allowSend = allowSend,
                            allowDraft = true,
                            sessionChoices = choices,
                            availableHeight = 640.dp,
                            onSend = { sent += it },
                            onStop = { error("Unexpected stop") },
                        )
                    }
                }
            }
        }
        ui.onNodeWithText("保存草稿").assertIsDisplayed()
        ui.onNodeWithTag("composer-action").assertIsDisplayed().assertIsNotEnabled()
        ui.runOnIdle { assertTrue(sent.isEmpty()) }

        val draftText = "首屏原草稿第一行\n首屏原草稿第二行"
        try {
            ui.mainClock.autoAdvance = false
            ui.runOnUiThread {
                session.input = draftText
                allowSend = true
                choices = checkingChoices
            }
            for (stepMs in listOf(0L, 16L, 64L, 140L, 260L, 400L)) {
                if (stepMs == 0L) ui.mainClock.advanceTimeByFrame() else ui.mainClock.advanceTimeBy(stepMs)
                ui.onNodeWithTag("composer-action").assertIsDisplayed().assertIsEnabled()
                ui.onNodeWithText(draftText).assertIsDisplayed()
                val surface = ui.onNodeWithTag("composer-surface").fetchSemanticsNode().boundsInRoot
                val editor = ui.onNodeWithTag("composer-text").fetchSemanticsNode().boundsInRoot
                ui.onNodeWithTag("session-model").assertDoesNotExist()
                val model =
                    ui
                        .onNodeWithTag("session-model-shimmer")
                        .assertIsDisplayed()
                        .fetchSemanticsNode()
                        .boundsInRoot
                ui.onNodeWithTag("session-reasoning").assertDoesNotExist()
                assertTrue("Draft clipped above composer at ${stepMs}ms: $editor vs $surface", editor.top >= surface.top - 1f)
                assertTrue("Draft covered by model choice at ${stepMs}ms: $editor vs $model", editor.bottom <= model.top + 1f)
            }

            ui.runOnUiThread { choices = null }
            ui.mainClock.advanceTimeByFrame()
            val surfaceWithoutChoices = ui.onNodeWithTag("composer-surface").fetchSemanticsNode().boundsInRoot
            val editorWithoutChoices = ui.onNodeWithTag("composer-text").fetchSemanticsNode().boundsInRoot

            for (next in listOf(checkingChoices, settledChoices)) {
                ui.runOnUiThread { choices = next }
                for (stepMs in listOf(0L, 48L, 240L)) {
                    if (stepMs == 0L) ui.mainClock.advanceTimeByFrame() else ui.mainClock.advanceTimeBy(stepMs)
                    val surface = ui.onNodeWithTag("composer-surface").fetchSemanticsNode().boundsInRoot
                    val editor = ui.onNodeWithTag("composer-text").fetchSemanticsNode().boundsInRoot
                    val modelTag =
                        if (next === checkingChoices) {
                            ui.onNodeWithTag("session-model").assertDoesNotExist()
                            "session-model-shimmer"
                        } else {
                            ui.onNodeWithTag("session-model-shimmer").assertDoesNotExist()
                            "session-model"
                        }
                    val model =
                        ui
                            .onNodeWithTag(modelTag)
                            .assertIsDisplayed()
                            .fetchSemanticsNode()
                            .boundsInRoot
                    assertTrue(
                        "Parameter load jumped composer height: ${surfaceWithoutChoices.height} -> ${surface.height}",
                        kotlin.math.abs(surface.height - surfaceWithoutChoices.height) <= 1f,
                    )
                    assertTrue(
                        "Parameter load shifted draft editor: $editorWithoutChoices -> $editor",
                        kotlin.math.abs(editor.top - editorWithoutChoices.top) <= 1f &&
                            kotlin.math.abs(editor.bottom - editorWithoutChoices.bottom) <= 1f,
                    )
                    assertTrue(editor.bottom <= model.top + 1f)
                    if (next === settledChoices) {
                        val reasoning =
                            ui
                                .onNodeWithTag("session-reasoning")
                                .assertIsDisplayed()
                                .fetchSemanticsNode()
                                .boundsInRoot
                        assertTrue(editor.bottom <= reasoning.top + 1f)
                    }
                }
            }
        } finally {
            ui.mainClock.autoAdvance = true
        }
        ui.waitForIdle()
        ui.onNodeWithTag("composer-action").performClick()
        ui.runOnIdle { assertEquals(listOf(draftText), sent) }
    }

    @Test
    fun narrowDoubleTypeSizeAndReducedMotionKeepMultiLineDraftUnclippedAcrossParameterLoad() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = ChatState()
        val intake = AttachmentIntake(owner, ComposerAttachmentStore(context)) { _, _ -> false }
        val draftText = "大字草稿一\n大字草稿二\n大字草稿三"
        val session = SessionState("narrow-large").apply { input = draftText }
        var availableHeight by mutableStateOf(560.dp)
        var reduceMotion by mutableStateOf(false)
        var openMenu by mutableStateOf<SessionMenu?>(null)
        var choicesShown by mutableStateOf(false)
        var checking by mutableStateOf(true)
        ui.setContent {
            val density = LocalDensity.current.density
            HermesTheme(
                spec = HermesThemePackSpec(reduceMotion = reduceMotion),
                darkTheme = false,
            ) {
                CompositionLocalProvider(LocalDensity provides Density(density, 2f)) {
                    Box(Modifier.width(320.dp).height(availableHeight)) {
                        ChatComposer(
                            p = LocalPalette.current,
                            session = session,
                            queue = session.queue,
                            actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {}),
                            runningInput = RunningInput.Queue,
                            attachmentIntake = intake,
                            sessionChoices =
                                if (!choicesShown) {
                                    null
                                } else {
                                    SessionChoiceControls(
                                        state =
                                            if (checking) {
                                                SessionParameterState().withRestrictions(ControlIssue.Checking, ControlIssue.Checking)
                                            } else {
                                                SessionParameterState()
                                            },
                                        menu = openMenu,
                                        catalog = null,
                                        summary = null,
                                        busy = false,
                                        open = { openMenu = it },
                                        dismiss = {},
                                        selectModel = { _, _ -> },
                                        selectEffort = {},
                                    )
                                },
                            availableHeight = availableHeight,
                            onSend = { error("Unexpected send") },
                            onStop = { error("Unexpected stop") },
                        )
                    }
                }
            }
        }
        val initialEditorHeight =
            ui
                .onNodeWithTag("composer-text")
                .fetchSemanticsNode()
                .boundsInRoot.height
        try {
            ui.mainClock.autoAdvance = false
            ui.runOnUiThread { choicesShown = true }
            for (stepMs in listOf(0L, 64L, 240L)) {
                if (stepMs == 0L) ui.mainClock.advanceTimeByFrame() else ui.mainClock.advanceTimeBy(stepMs)
                val surface = ui.onNodeWithTag("composer-surface").fetchSemanticsNode().boundsInRoot
                val editor = ui.onNodeWithTag("composer-text").fetchSemanticsNode().boundsInRoot
                ui.onNodeWithTag("session-model").assertDoesNotExist()
                val placeholder =
                    ui
                        .onNodeWithTag("session-model-shimmer")
                        .assertIsDisplayed()
                        .fetchSemanticsNode()
                        .boundsInRoot
                val action =
                    ui
                        .onNodeWithTag("composer-action")
                        .assertIsDisplayed()
                        .fetchSemanticsNode()
                        .boundsInRoot
                assertTrue(editor.top >= surface.top - 1f)
                assertTrue(editor.height >= initialEditorHeight - 1f)
                assertTrue(editor.bottom <= placeholder.top + 1f)
                assertTrue(placeholder.bottom <= action.top + 1f)
            }
            ui.runOnUiThread {
                checking = false
                reduceMotion = true
            }
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithTag("session-model-shimmer").assertDoesNotExist()
            val settledEditor = ui.onNodeWithTag("composer-text").fetchSemanticsNode().boundsInRoot
            assertTrue(settledEditor.height >= initialEditorHeight - 1f)
        } finally {
            ui.mainClock.autoAdvance = true
        }
        ui.runOnIdle {
            openMenu = SessionMenu.Models
            availableHeight = 220.dp
        }
        val shortEditor =
            ui
                .onNodeWithTag("composer-text")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        ui.onNodeWithTag("session-model-shimmer").assertDoesNotExist()
        val shortModel =
            ui
                .onNodeWithTag("session-model")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        ui.onNodeWithTag("composer-action").assertIsDisplayed()
        assertTrue(shortEditor.bottom <= shortModel.top + 1f)
        assertEquals(draftText, session.input)
    }

    @Test
    fun unknownTerminalFailureShowsRetryControlWithoutShimmerOrAutoResend() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = ChatState()
        val intake = AttachmentIntake(owner, ComposerAttachmentStore(context)) { _, _ -> false }
        val draftText = "暂未连上时保留的草稿"
        val session = SessionState("unknown-terminal").apply { input = draftText }
        val sent = mutableListOf<String>()
        var rechecks = 0
        var opens = 0
        ui.setContent {
            val density = LocalDensity.current.density
            HermesTheme(darkTheme = false) {
                CompositionLocalProvider(LocalDensity provides Density(density, 1f)) {
                    Box(Modifier.width(390.dp).height(640.dp).padding(horizontal = 20.dp)) {
                        ChatComposer(
                            p = LocalPalette.current,
                            session = session,
                            queue = session.queue,
                            actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {}),
                            runningInput = RunningInput.Queue,
                            attachmentIntake = intake,
                            allowSend = true,
                            allowDraft = true,
                            sessionChoices =
                                SessionChoiceControls(
                                    state = SessionParameterState().withRestrictions(null, ControlIssue.Unknown),
                                    menu = null,
                                    catalog = null,
                                    summary = null,
                                    busy = false,
                                    hydrating = false,
                                    recheck = { rechecks++ },
                                    open = { opens++ },
                                    dismiss = {},
                                    selectModel = { _, _ -> },
                                    selectEffort = {},
                                ),
                            availableHeight = 640.dp,
                            onSend = { sent += it },
                            onStop = { error("Unexpected stop") },
                        )
                    }
                }
            }
        }
        val surface = ui.onNodeWithTag("composer-surface").fetchSemanticsNode().boundsInRoot
        val editor =
            ui
                .onNodeWithTag("composer-text")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        val model =
            ui
                .onNodeWithTag("session-model")
                .assertIsDisplayed()
                .assertIsNotEnabled()
                .fetchSemanticsNode()
                .boundsInRoot
        val action =
            ui
                .onNodeWithTag("composer-action")
                .assertIsDisplayed()
                .assertIsEnabled()
                .fetchSemanticsNode()
                .boundsInRoot
        val refresh =
            ui
                .onNodeWithContentDescription("刷新")
                .assertIsDisplayed()
                .assertIsEnabled()
                .fetchSemanticsNode()
                .boundsInRoot
        ui.onNodeWithTag("session-model-shimmer").assertDoesNotExist()
        ui.onNodeWithText(ControlIssue.Unknown.label, useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText(draftText).assertIsDisplayed()
        assertTrue(editor.top >= surface.top - 1f)
        assertTrue(editor.bottom <= model.top + 1f)
        assertTrue(editor.bottom <= refresh.top + 1f)
        assertTrue(model.right <= action.left + 1f || model.bottom <= action.top + 1f)
        ui.onNodeWithContentDescription("刷新").performClick()
        ui.runOnIdle {
            assertEquals(1, rechecks)
            assertEquals(0, opens)
            assertTrue(sent.isEmpty())
            assertEquals(draftText, session.input)
        }
        ui.onNodeWithTag("composer-text").performTextInput("补充")
        ui.runOnIdle {
            assertTrue(session.input.contains(draftText) && session.input.contains("补充"))
            assertTrue(sent.isEmpty())
        }
    }
}
