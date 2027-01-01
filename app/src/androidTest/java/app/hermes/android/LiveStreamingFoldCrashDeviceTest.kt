package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.Job
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * API 34 Compose UI reproducer for #1394 (live streaming fold snapshot mismatch inside BoxWithConstraints).
 */
@RunWith(AndroidJUnit4::class)
class LiveStreamingFoldCrashDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private fun toolPart(
        index: Int,
        name: String = "terminal",
        status: String = "completed",
    ): Part.Tool =
        Part.Tool(
            callId = "call-$index",
            name = name,
            status = status,
            preview = "cmd-$index",
            result = if (status == "started") "" else "ok-$index",
            durationMs = if (status == "started") 0L else 10L,
            failed = false,
        )

    private fun createFixture(admissionId: String): Fixture {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = "fold-1394-" + UUID.randomUUID()
        val prefs = context.getSharedPreferences(owner, 0)
        val drafts = ComposerDraftStore(prefs)
        val state = ChatState(drafts).apply { logged = true }
        val chat = state.trackSession("synthetic-1394", "default")
        state.currentKey = chat.key
        val files = ComposerAttachmentStore(context)
        val intake = AttachmentIntake(state, files) { _, _ -> false }
        val api = Api(context, "https://fold1394.invalid/".toHttpUrl())
        val sprint = SprintWorkspaceController(context, api, owner, state.appScope, { 0 }, { true })
        val wave = Wave2WorkspaceController(context, api, sprint, owner, state.appScope, { 0 }, { true }, { true }, { 1L })
        val target = SessionActionOwner(sprint, chat, "default", 0, prefs, {}) { true }
        val actions =
            NativeComposerActions(
                target,
                TaskAccess(api, state, BotProfileStore(context, owner, api.nativeGateway, null, state::holdUnauthorizedQueues), sprint),
                state,
                NativeUploadOwner(owner, "default"),
                files,
                sprint,
                wave,
                {},
                { false },
                {},
                { HermesFeatures() },
            )
        val queue = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        val storedTool = toolPart(0, name = "terminal").copy(serverMessageId = 11L)
        val history =
            listOf(
                ChatMsg(role = "user", parts = listOf(Part.Text("开始排查")), serverId = 10L, nativeAdmissionId = admissionId),
                ChatMsg(role = "assistant", parts = listOf(storedTool), serverId = 11L),
            )
        // call-0 matches stored history so projection.parts starts at call-1 with exact length 168.
        val initialParts =
            listOf(toolPart(0, name = "terminal")) +
                listOf(toolPart(1, name = "web_search")) +
                (2..168).map { toolPart(it) }
        val turn =
            LiveTurn().apply {
                native = NativeTurnStream(NativeCheckpoint("epoch-1394", 1L, admissionId)).apply { bind(admissionId, 1L) }
                parts = initialParts
            }
        chat.noMore = true
        chat.messages = history
        chat.live = turn
        return Fixture(
            prefs = prefs,
            owner = owner,
            state = state,
            chat = chat,
            actions = actions,
            intake = intake,
            queue = queue,
            history = history,
            turn = turn,
        )
    }

    private data class Fixture(
        val prefs: SharedPreferences,
        val owner: String,
        val state: ChatState,
        val chat: SessionState,
        val actions: NativeComposerActions,
        val intake: AttachmentIntake,
        val queue: ComposerQueueActions,
        val history: List<ChatMsg>,
        val turn: LiveTurn,
    )

    @Test
    fun collapsedModeSurvives168To169GrowthShrinkSwapDisclosureToggleAndSourceIndex() {
        val fixture = createFixture("adm-1394-collapsed")
        val display = TranscriptDisplayChoice(TranscriptDisplayMode.Collapsed, revision = 1)
        val clock = ui.mainClock
        clock.autoAdvance = false
        try {
            ui.setContent {
                HermesTheme {
                    CompositionLocalProvider(LocalTranscriptDisplay provides display) {
                        BoxWithConstraints(Modifier.width(360.dp).height(640.dp)) {
                            ChatScreen(
                                p = LocalPalette.current,
                                session = fixture.chat,
                                access = ChatSessionAccess(allowHistory = true, availableHeight = maxHeight),
                                history =
                                    ChatHistoryPaging(
                                        loadScope = rememberCoroutineScope(),
                                        loadPage = { _, _ -> null },
                                        onRetryHistory = {},
                                        displayChoice = display,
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
                                        queue = fixture.chat.queue,
                                        queueActions = fixture.queue,
                                        attachmentIntake = fixture.intake,
                                        onSendDroppedPhoto = { _, _ -> false },
                                        nativeActions = fixture.actions,
                                    ),
                                modifier = Modifier.fillMaxSize(),
                                liveTasks =
                                    ChatInlineTasksSlice(
                                        toolFullOutputs =
                                            rememberToolFullOutputMap(fixture.chat.displayHistory, fixture.chat.live, emptyMap()),
                                    ),
                            )
                        }
                    }
                }
            }
            clock.advanceTimeBy(400)
            ui.waitForIdle()

            // Stored call-0 + 168 projected live tools = 169 steps in one cross-row disclosure.
            ui.onNodeWithText("执行过程 · 169 步", substring = true, useUnmergedTree = true).assertExists()

            // Grow projected live parts 168 -> 169 (tool), 169 -> 170 (text), 170 -> 171 (approval).
            ui.runOnIdle { fixture.turn.parts = fixture.turn.parts + toolPart(169) }
            clock.advanceTimeBy(64)
            ui.waitForIdle()
            ui.onNodeWithText("执行过程 · 170 步", substring = true, useUnmergedTree = true).assertExists()

            ui.runOnIdle {
                fixture.turn.appendText("LIVE_TEXT_169", newSegment = true)
                fixture.turn.snapToEnd()
            }
            clock.advanceTimeBy(128)
            ui.waitForIdle()
            ui.onNodeWithText("LIVE_TEXT_169", substring = true, useUnmergedTree = true).assertIsDisplayed()

            ui.runOnIdle {
                fixture.turn.parts =
                    fixture.turn.parts +
                    Part.Approval(
                        requestId = "appr-170",
                        command = "echo APPROVAL_PROMPT_170",
                        description = "APPROVAL_PROMPT_170",
                        choices = listOf("allow", "deny"),
                    )
            }
            clock.advanceTimeBy(400)
            ui.waitForIdle()
            ui.onNodeWithTag("approval-card", useUnmergedTree = true).assertExists()
            ui.onNodeWithText("echo APPROVAL_PROMPT_170", useUnmergedTree = true).assertExists()
            ui.onNodeWithText("APPROVAL_PROMPT_170", useUnmergedTree = true).assertExists()

            // Expand disclosure, toggle call-1 ("搜索网页", projection index 0 -> sourceIndex 1), then collapse back.
            val summary = ui.onNodeWithText("执行过程 · 170 步", substring = true)
            summary.performScrollTo()
            summary.performClick()
            clock.advanceTimeBy(128)
            ui.waitForIdle()
            assertEquals("已展开", summary.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))

            val liveSearchTool = ui.onNodeWithContentDescription("工具 搜索网页", substring = true)
            liveSearchTool.performScrollTo()
            liveSearchTool.performClick()
            clock.advanceTimeBy(64)
            ui.waitForIdle()
            assertFalse((fixture.turn.parts[0] as Part.Tool).open)
            assertTrue((fixture.turn.parts[1] as Part.Tool).open)

            summary.performScrollTo()
            summary.performClick()
            clock.advanceTimeBy(128)
            ui.waitForIdle()
            assertEquals("已折叠", summary.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))

            // Shrink projected live parts 171 -> 160 (keep call-0 matched + call-1..call-160).
            ui.runOnIdle { fixture.turn.parts = fixture.turn.parts.take(161) }
            clock.advanceTimeBy(400)
            ui.waitForIdle()
            ui.onNodeWithText("执行过程 · 161 步", substring = true, useUnmergedTree = true).assertExists()

            // Same-length swap: replace the last projected tool with a pending Part.Approval (length stays 161 / projected 160).
            ui.runOnIdle {
                fixture.turn.parts =
                    fixture.turn.parts.dropLast(1) +
                    Part.Approval(
                        requestId = "appr-swap-160",
                        command = "echo APPROVAL_SWAP_160",
                        description = "APPROVAL_SWAP_160",
                        choices = listOf("once", "deny"),
                    )
            }
            clock.advanceTimeBy(400)
            ui.waitForIdle()
            ui.onNodeWithTag("approval-card", useUnmergedTree = true).assertExists()
            ui.onNodeWithText("echo APPROVAL_SWAP_160", useUnmergedTree = true).assertExists()
            ui.onNodeWithText("APPROVAL_SWAP_160", useUnmergedTree = true).assertExists()
            ui.onNodeWithText("执行过程 · 160 步", substring = true, useUnmergedTree = true).assertExists()

            // Same-length swap: replace the 160 projected parts with 160 text parts.
            ui.runOnIdle {
                val swapped =
                    listOf(fixture.turn.parts.first()) +
                        (1..159).map { Part.Text("段$it") } +
                        listOf(Part.Text("SWAP_VISIBLE_TEXT"))
                fixture.turn.parts = swapped
                fixture.turn.snapToEnd()
            }
            clock.advanceTimeBy(128)
            ui.waitForIdle()
            ui.onNodeWithText("SWAP_VISIBLE_TEXT", substring = true, useUnmergedTree = true).assertExists()
        } finally {
            ui.runOnIdle {
                fixture.state.appScope.coroutineContext[Job]
                    ?.cancel()
            }
            InstrumentationRegistry.getInstrumentation().targetContext.deleteSharedPreferences(fixture.owner)
        }
    }

    @Test
    fun expandedModeSurvivesHistoryReplacingLiveAndDisposeRemount() {
        val fixture = createFixture("adm-1394-expanded")
        val display = TranscriptDisplayChoice(TranscriptDisplayMode.Expanded, revision = 1)
        val mounted = mutableStateOf(true)
        val clock = ui.mainClock
        clock.autoAdvance = false
        try {
            ui.setContent {
                if (mounted.value) {
                    HermesTheme {
                        CompositionLocalProvider(LocalTranscriptDisplay provides display) {
                            BoxWithConstraints(Modifier.width(360.dp).height(640.dp)) {
                                ChatScreen(
                                    p = LocalPalette.current,
                                    session = fixture.chat,
                                    access = ChatSessionAccess(allowHistory = true, availableHeight = maxHeight),
                                    history =
                                        ChatHistoryPaging(
                                            loadScope = rememberCoroutineScope(),
                                            loadPage = { _, _ -> null },
                                            onRetryHistory = {},
                                            displayChoice = display,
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
                                            queue = fixture.chat.queue,
                                            queueActions = fixture.queue,
                                            attachmentIntake = fixture.intake,
                                            onSendDroppedPhoto = { _, _ -> false },
                                            nativeActions = fixture.actions,
                                        ),
                                    modifier = Modifier.fillMaxSize(),
                                    liveTasks =
                                        ChatInlineTasksSlice(
                                            toolFullOutputs =
                                                rememberToolFullOutputMap(fixture.chat.displayHistory, fixture.chat.live, emptyMap()),
                                        ),
                                )
                            }
                        }
                    }
                }
            }
            clock.advanceTimeBy(400)
            ui.waitForIdle()

            // Grow live parts in Expanded mode with tool, text, and resolved inline approval ("once" -> "已允许一次").
            val resolvedApproval =
                Part.Approval(
                    requestId = "appr-inline",
                    command = "echo INLINE_APPROVAL_169",
                    description = "INLINE_APPROVAL_169",
                    choices = listOf("once", "deny"),
                    resolved = "once",
                )
            ui.runOnIdle {
                fixture.turn.parts = fixture.turn.parts + toolPart(169) + Part.Text("EXPANDED_TEXT_169") + resolvedApproval
                fixture.turn.snapToEnd()
            }
            clock.advanceTimeBy(128)
            ui.waitForIdle()
            ui.onNodeWithText("EXPANDED_TEXT_169", substring = true, useUnmergedTree = true).assertExists()
            ui.onNodeWithText("已允许一次", useUnmergedTree = true).assertExists()

            // Replace live turn with persisted history message.
            ui.runOnIdle {
                fixture.chat.messages =
                    fixture.history +
                    ChatMsg(
                        role = "assistant",
                        parts = listOf(Part.Text("EXPANDED_TEXT_169"), resolvedApproval),
                        serverId = 12L,
                    )
                fixture.chat.live = null
            }
            clock.advanceTimeBy(128)
            ui.waitForIdle()
            ui.onNodeWithText("EXPANDED_TEXT_169", substring = true, useUnmergedTree = true).assertExists()
            ui.onNodeWithText("已允许一次", useUnmergedTree = true).assertExists()

            // Simulate background/foreground dispose & remount.
            ui.runOnIdle { mounted.value = false }
            ui.waitForIdle()
            ui.runOnIdle { mounted.value = true }
            clock.advanceTimeBy(400)
            ui.waitForIdle()
            ui.onNodeWithText("EXPANDED_TEXT_169", substring = true, useUnmergedTree = true).assertExists()
            ui.onNodeWithText("已允许一次", useUnmergedTree = true).assertExists()
        } finally {
            ui.runOnIdle {
                fixture.state.appScope.coroutineContext[Job]
                    ?.cancel()
            }
            InstrumentationRegistry.getInstrumentation().targetContext.deleteSharedPreferences(fixture.owner)
        }
    }

    @Composable
    private fun LiveFoldSnapshotObserver(
        folds: ProcessFoldsState,
        onSnapshot: (LiveFoldedDisplaySnapshot) -> Unit,
    ) {
        val snapshot = folds.live.value
        SideEffect { onSnapshot(snapshot) }
        assertTrue(requireNotNull(snapshot.fold).matches(snapshot.projection.parts))
    }

    @Test
    fun rememberProcessFoldsTracks168To169AtomicallyAndReusesFoldOnTextDelta() {
        val turn =
            LiveTurn().apply {
                val id = "adm-1394-reactivity"
                native = NativeTurnStream(NativeCheckpoint("epoch-1394", 1L, id)).apply { bind(id, 1L) }
                parts = (0 until 168).map { toolPart(it) }
            }
        val display = TranscriptDisplayChoice(TranscriptDisplayMode.Collapsed, revision = 1)
        var parentRecompositions = 0
        var childRecompositions = 0
        lateinit var latestSnapshot: LiveFoldedDisplaySnapshot
        val clock = ui.mainClock
        clock.autoAdvance = false

        ui.setContent {
            SideEffect { parentRecompositions++ }
            val projection = remember(turn) { derivedStateOf { LivePartProjection(turn.parts, emptyMap()) } }
            val folds = rememberProcessFolds(display, emptyList(), turn, projection)
            LiveFoldSnapshotObserver(folds) { snapshot ->
                childRecompositions++
                latestSnapshot = snapshot
            }
        }
        clock.advanceTimeBy(64)
        ui.waitForIdle()
        assertEquals(168, latestSnapshot.projection.parts.size)
        assertEquals(168, requireNotNull(latestSnapshot.fold?.header(0)).steps)

        // Grow 168 -> 169: child observer scope observes matched projection + fold atomically.
        ui.runOnIdle { turn.parts = turn.parts + toolPart(168) }
        clock.advanceTimeBy(64)
        ui.waitForIdle()
        assertEquals(169, latestSnapshot.projection.parts.size)
        assertEquals(169, requireNotNull(latestSnapshot.fold?.header(0)).steps)

        // Start a text part, then append a delta inside the same Part.Text.
        ui.runOnIdle {
            turn.appendText("alpha", newSegment = true)
            turn.snapToEnd()
        }
        clock.advanceTimeBy(64)
        ui.waitForIdle()
        val parentBeforeDelta = parentRecompositions
        val childBeforeDelta = childRecompositions
        val foldBeforeDelta = requireNotNull(latestSnapshot.fold)

        ui.runOnIdle { turn.appendText(" beta") }
        clock.advanceTimeBy(64)
        ui.waitForIdle()
        assertEquals(parentBeforeDelta, parentRecompositions)
        assertTrue(childRecompositions > childBeforeDelta)
        assertSame(foldBeforeDelta, latestSnapshot.fold)
        assertEquals("alpha beta", (latestSnapshot.projection.parts.last() as Part.Text).text)
        assertTrue(requireNotNull(latestSnapshot.fold).matches(latestSnapshot.projection.parts))
    }
}
