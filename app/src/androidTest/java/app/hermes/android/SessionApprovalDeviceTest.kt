package app.hermes.android

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SessionApprovalDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun anOldDismissalCannotClearAnotherAttemptOrAnotherSession() {
        val first = SessionState("first")
        val second = SessionState("second")
        val message = "原文已保留"
        first.queueNotice = message
        val shown = requireNotNull(first.queueFeedback)
        first.queueNotice = message
        second.queueNotice = message
        first.dismissQueueNotice(shown)
        second.dismissQueueNotice(shown)
        assertEquals(message, first.queueNotice)
        assertEquals(message, second.queueNotice)
        first.dismissQueueNotice(requireNotNull(first.queueFeedback))
        assertEquals(null, first.queueNotice)
        assertEquals(message, second.queueNotice)
    }

    @Test fun aHiddenSessionStopsWaitingWhenApprovalExpires() {
        val state =
            ChatState().apply {
                logged = true
                currentKey = "visible"
            }
        val turn = LiveTurn()
        state.sessions["hidden"] = SessionState("hidden").also { it.live = turn }
        state.sessions["visible"] = SessionState("visible")
        ui.setContent { ObservePromptDeadlines(state) }
        ui.runOnIdle {
            turn.addApproval(
                ApprovalInfo(
                    "pending",
                    "inspect",
                    "",
                    listOf("once", "deny"),
                    expiresAt = System.currentTimeMillis() + 300,
                ),
            )
            turn.waitingApproval = true
        }
        ui.waitUntil(5_000) { (turn.parts.single() as Part.Approval).resolved == "invalid" }
        ui.runOnIdle {
            assertTrue(!turn.waitingApproval)
            assertEquals("visible", state.currentKey)
        }
    }

    @Test fun sessionNeedsConfirmationAndDisconnectCancelsIt() {
        val connected = mutableStateOf(true)
        val choices = mutableListOf<String>()
        val prompt = Part.Approval("tap", "computer_use: tap", "", listOf("deny", "once", "session", "always"))
        ui.setContent {
            HermesTheme {
                ApprovalCard(
                    LocalPalette.current,
                    prompt,
                    busy = false,
                    available = connected.value,
                    allowSession = true,
                ) { choices.add(it) }
            }
        }
        val more = "本会话允许同类操作…"
        ui.onNodeWithText(more).performClick()
        ui.onNodeWithText("其他设备", substring = true).assertExists()
        ui.onNodeWithText("取消").performClick()
        ui.onNodeWithText(more).performClick()
        ui.runOnIdle { connected.value = false }
        ui.onNodeWithText("本会话允许").assertDoesNotExist()
        ui.runOnIdle { connected.value = true }
        ui.onNodeWithText("本会话允许").assertDoesNotExist()
        ui.runOnIdle { assertTrue(choices.isEmpty()) }
        ui.onNodeWithText("允许一次").performClick()
        ui.onNodeWithText(more).performClick()
        ui.onNodeWithText("本会话允许").performClick()
        ui.runOnIdle { assertEquals(listOf("once", "session"), choices) }
    }
}
