package app.hermes.android

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class WorkgroupReplyRecoveryDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun authorizedPrivateReplyShowsOneReviewActionAndReadOnlyPreservesTheCode() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val state = ChatState()
        val session = state.composer
        val intake = AttachmentIntake(state, ComposerAttachmentStore(context)) { _, _ -> false }
        val queueActions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        val body = """~~~mo-workroom
{"project":"样例项目","stage":"requirements","brief":"确认交付范围"}
~~~"""
        val message = ChatMsg("assistant", listOf(Part.Text(body)), serverId = 9L)
        val reviewed = mutableListOf<Pair<ChatMsg, WorkgroupProposal>>()
        val allowed = mutableStateOf(true)
        session.noMore = true
        session.messages = listOf(message)
        ui.setContent {
            HermesTheme {
                ChatScreen(
                    p = LocalPalette.current,
                    session = session,
                    access = ChatSessionAccess(allowChat = allowed.value),
                    history =
                        ChatHistoryPaging(
                            loadScope = rememberCoroutineScope(),
                            loadPage = { _, _ -> null },
                            onRetryHistory = {},
                        ),
                    turns =
                        ChatTurnActions(
                            onSend = { throw AssertionError("review must not send") },
                            onStop = {},
                            onRetry = {},
                            onSettled = {},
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
                    group =
                        ChatGroupSlice(
                            onWorkgroupProposal = { source, draft -> reviewed += source to draft },
                        ),
                )
            }
        }
        ui.onAllNodesWithText("开需求对齐会").assertCountEquals(1)
        ui.onNodeWithText("mo-workroom").assertDoesNotExist()
        ui.runOnIdle { assertTrue(reviewed.isEmpty()) }
        ui.onNodeWithText("开需求对齐会").performClick()
        ui.runOnIdle {
            assertEquals(message, reviewed.single().first)
            assertEquals("样例项目", reviewed.single().second.project)
            allowed.value = false
        }
        ui.onNodeWithText("开需求对齐会").assertDoesNotExist()
        ui.onNodeWithText("mo-workroom").assertExists()
        ui.runOnIdle {
            allowed.value = true
            session.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel)
        }
        ui.onNodeWithText("开需求对齐会").assertDoesNotExist()
        ui.onNodeWithText("mo-workroom").assertExists()
        ui.runOnIdle {
            session.writePolicy = SessionWritePolicy.Writable
            session.messages = listOf(message.copy(parts = listOf(Part.Text("普通答复"))))
        }
        ui.onNodeWithText("开需求对齐会").assertDoesNotExist()
        ui.runOnIdle { assertEquals(1, reviewed.size) }
    }
}
