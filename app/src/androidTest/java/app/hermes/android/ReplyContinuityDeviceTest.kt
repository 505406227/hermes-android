package app.hermes.android

import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class ReplyContinuityDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun alreadyVisibleReplyStaysOnScreenThroughCompletionAndHistoryHandoff() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val state = ChatState()
        val intake = AttachmentIntake(state, ComposerAttachmentStore(context)) { _, _ -> false }
        val queueActions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        val session = state.composer
        val stream = NativeTurnStream(NativeCheckpoint("epoch", 0L, "request")).also { it.bind("request", 1L) }
        val turn = LiveTurn().also { it.native = stream }
        session.live = turn
        session.noMore = true
        val body = "已核对完毕，结果在这里。"

        fun emit(
            seq: Long,
            type: String,
            payload: JSONObject,
        ) = stream.apply(turn, "chat", NativeEvent(type, "chat", seq, "epoch", "request", 1L, payload))

        emit(1, "message.delta", JSONObject().put("text", "\n\n$body"))
        ui.mainClock.autoAdvance = false
        try {
            ui.setContent {
                HermesTheme {
                    ChatScreen(
                        p = LocalPalette.current,
                        session = session,
                        access = ChatSessionAccess(),
                        history =
                            ChatHistoryPaging(
                                loadScope = rememberCoroutineScope(),
                                loadPage = { _, _ -> null },
                                onRetryHistory = {},
                            ),
                        turns =
                            ChatTurnActions(
                                onSend = {},
                                onStop = {},
                                onRetry = {},
                                onSettled = {
                                    session.messages =
                                        session.messages.commitAssistant(
                                            ChatMsg("assistant", it.historyParts(), serverId = 7L),
                                        )
                                    session.live = null
                                },
                                onTogglePart = { _, _ -> },
                                onApproval = { _, _, _ -> },
                                onClarify = { _, _, _ -> },
                            ),
                        composer =
                            ChatComposerSlice(
                                queue = ComposerQueue(),
                                queueActions = queueActions,
                                attachmentIntake = intake,
                                onSendDroppedPhoto = { _, _ -> false },
                            ),
                    )
                }
            }
            ui.mainClock.advanceTimeBy(900)
            ui.onNodeWithText(body, substring = true).assertIsDisplayed()
            ui.runOnIdle {
                val saved = JSONObject().put("final_assistant_row_id", 7L)
                val result =
                    emit(2, "message.complete", JSONObject().put("status", "complete").put("text", body).put("persisted_turn", saved))
                applyRunEnded(session, turn, checkNotNull(result).status, "", System.currentTimeMillis())
            }
            repeat(8) {
                ui.mainClock.advanceTimeByFrame()
                ui.onNodeWithText(body, substring = true).assertIsDisplayed()
            }
            ui.runOnIdle {
                assertNull(session.live)
                assertEquals(body, session.messages.single().replyBodyForActions())
            }
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }
}
