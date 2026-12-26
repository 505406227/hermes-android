package app.hermes.android

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class InputReentryDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun oneUserBubbleAndOneProcessWhenRunningHistoryReloads() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val state = ChatState()
        val intake = AttachmentIntake(state, ComposerAttachmentStore(context)) { _, _ -> false }
        val queueActions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        val session = state.composer
        session.botProfile = "default"
        session.sessionId = "a"
        session.lastCreateKey = "submission"
        val text = "把刚才的结果整理一下"
        val checkpoint = NativeCheckpoint("epoch", 3, "active", maybeAccepted = true, inputAfterRow = 20L)
        val open = mutableStateOf(true)
        val allowed = mutableStateOf(true)

        fun restore() {
            val saved = NativeCheckpoint.decode(checkpoint.encode())
            session.nativePending = saved
            session.pendingText = text
            session.live =
                LiveTurn("new").also { turn ->
                    turn.native =
                        NativeTurnStream(saved).also {
                            it.userMessage = ChatMsg("user", listOf(Part.Text(text)), localSubmissionId = "new")
                        }
                    turn.toolStarted("call-45", "read_file", "正在整理")
                    turn.toolCompleted("call-45", "read_file", 0.8, false, "已完成")
                }
            session.reconcileLiveInput()
        }
        session.noMore = true
        restore()
        val original = requireNotNull(session.live)
        val stream = requireNotNull(original.native)
        stream.bind("active", 4)
        val stops = mutableListOf<LiveTurn>()
        val waiting = QueuedPrompt("waiting", "稍后再问")
        val other = SessionState("other")
        val otherQueue = ComposerQueue(entries = listOf(QueuedPrompt("second", "另一段对话")))
        assertTrue(other.saveComposer(otherQueue))

        fun pauseOffline(turn: LiveTurn) {
            assertSame(original, turn)
            assertNull(stream.connection)
            assertTrue(session.canRequestStop(turn))
            assertTrue(session.holdWaitingForStop(turn))
            assertFalse(session.stillBeforeSubmission(turn))
            val record = requireNotNull(StopRecord.capture(session, turn))
            session.feedback.report(SessionIssue.Stop, STOP_UNKNOWN, record.key())
            stops.add(turn)
        }
        val history =
            HistoryPage(
                listOf(SessionMessage("user", text, serverId = 21L)) +
                    (22L..45L).map { id ->
                        SessionMessage("tool", "已完成", serverId = id, toolName = "read_file", toolCallId = "call-$id")
                    },
                false,
            )
        ui.mainClock.autoAdvance = false
        try {
            ui.setContent {
                if (open.value) {
                    HermesTheme {
                        ChatScreen(
                            LocalPalette.current,
                            session,
                            hint = null,
                            allowHistory = allowed.value,
                            allowChat = false,
                            loadScope = rememberCoroutineScope(),
                            loadPage = { _, _ -> null },
                            onSend = { error("Unexpected submission") },
                            onStop = ::pauseOffline,
                            queue = session.queue,
                            queueActions = queueActions,
                            attachmentIntake = intake,
                            onSendDroppedPhoto = { _, _ -> false },
                            onBranch = {},
                            onApproval = { _, _, _ -> },
                            onClarify = { _, _, _ -> },
                            onRetry = {},
                            onRetryHistory = {},
                            onTogglePart = { _, _ -> },
                            onSettled = {},
                        )
                    }
                }
            }
            ui.mainClock.advanceTimeBy(500)
            ui.onAllNodesWithText(text).assertCountEquals(1)
            // An unfinished turn can be attached before even a single history row arrives.
            ui.runOnIdle {
                session.messages = emptyList()
                session.input = "下一条草稿"
                session.historyRetrying = true
            }
            ui.mainClock.advanceTimeBy(500)
            ui.onAllNodesWithText(text).assertCountEquals(1)
            ui.onNodeWithText(text).assertIsDisplayed()
            ui.onNodeWithContentDescription("复制消息").assertIsDisplayed()
            ui.onNodeWithTag("own-message-actions").assertIsDisplayed()
            val stop = ui.onNodeWithTag("stop-current-turn")
            stop.assertIsDisplayed().assertIsEnabled()
            ui.onNodeWithText("恢复的消息").assertDoesNotExist()
            ui.onNodeWithText("正在恢复连接").assertDoesNotExist()
            ui.onNodeWithText("正在加载历史…").assertDoesNotExist()
            ui.runOnIdle { stream.stopping = true }
            ui.mainClock.advanceTimeBy(300)
            stop.assertIsNotEnabled()
            ui.runOnIdle {
                stream.stopping = false
                session.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel)
            }
            ui.mainClock.advanceTimeBy(300)
            stop.assertDoesNotExist()
            ui.onNodeWithText("外部频道 · 只读会话").assertIsDisplayed()
            assertFalse(session.canRequestStop(original))
            ui.runOnIdle {
                session.writePolicy = SessionWritePolicy.Writable
                allowed.value = false
            }
            ui.mainClock.advanceTimeBy(300)
            stop.assertIsNotEnabled()
            ui.runOnIdle {
                allowed.value = true
                assertTrue(session.saveComposer(ComposerQueue(entries = listOf(waiting))))
            }
            ui.mainClock.advanceTimeBy(300)
            stop.assertIsEnabled().performClick()
            ui.mainClock.advanceTimeBy(300)
            stop.assertIsNotEnabled()
            ui.runOnIdle {
                assertSame(original, stops.single())
                assertTrue(session.queue.paused)
                assertEquals(listOf(waiting), session.queue.entries)
                assertEquals("下一条草稿", session.input)
                assertEquals(otherQueue, other.queue)
                assertEquals("核对", session.stopAction(original))
                val pending = requireNotNull(session.feedback.pendingStop())
                val record = requireNotNull(StopRecord.read(pending.operation))
                assertEquals("active", record.admission)
                assertEquals(4L, record.generation)
                assertFalse(pending.operation.contains("session.interrupt"))
                assertFalse(pending.operation.contains("下一条草稿"))
                session.endStop(original)
                assertTrue(session.saveComposer(ComposerQueue()))
            }
            ui.runOnIdle {
                session.historyRetrying = false
                session.historyError = "暂时无法读取历史消息"
            }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("暂时无法读取历史消息").assertDoesNotExist()
            ui.onNodeWithText("下一条草稿").assertIsDisplayed()
            ui.runOnIdle { allowed.value = false }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText(text).assertDoesNotExist()
            ui.onNodeWithTag("own-message-actions").assertDoesNotExist()
            ui.runOnIdle {
                allowed.value = true
                session.historyError = null
                session.input = ""
                session.applyLatestPage(history)
            }
            ui.mainClock.advanceTimeBy(300)
            ui.onAllNodesWithText(text).assertCountEquals(1)
            ui.onAllNodesWithTag("own-message-actions").assertCountEquals(1)
            repeat(3) { visit ->
                ui.runOnIdle { open.value = false }
                ui.mainClock.advanceTimeBy(300)
                ui.onNodeWithText(text).assertDoesNotExist()
                ui.runOnIdle {
                    session.live = null
                    if (visit == 0) session.applyLatestPage(history)
                    restore()
                    if (visit == 1) session.applyLatestPage(history)
                    open.value = true
                }
                ui.mainClock.advanceTimeBy(300)
                if (visit == 2) ui.runOnIdle { session.applyLatestPage(history) }
                ui.mainClock.advanceTimeBy(300)
                ui.onAllNodesWithText(text).assertCountEquals(1)
                ui.onNodeWithText(text).assertIsDisplayed()
                ui.onNodeWithText("恢复的消息").assertDoesNotExist()
                ui.onAllNodesWithText("执行过程 · 24 步").assertCountEquals(1)
                if (visit == 2) {
                    ui.runOnIdle { session.live!!.toolStarted("call-46", "terminal", "private-command-argument") }
                    ui.mainClock.advanceTimeBy(500)
                    ui.onAllNodesWithText(text).assertCountEquals(1)
                    ui.onNodeWithText("正在执行命令").assertIsDisplayed()
                    ui.onNodeWithText("private-command-argument", substring = true).assertDoesNotExist()
                    ui.onNodeWithText("执行过程 · 25 步").performClick()
                } else {
                    ui.onNodeWithText("执行过程 · 24 步").performClick()
                }
                ui.mainClock.advanceTimeBy(500)
                ui.onAllNodesWithText("读取文件").assertCountEquals(24)
                ui.onNodeWithText("read_file").assertDoesNotExist()
            }
            ui.runOnIdle { assertSame(original, stops.single()) }
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }
}
