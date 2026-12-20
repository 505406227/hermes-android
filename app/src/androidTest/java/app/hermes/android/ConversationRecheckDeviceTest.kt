package app.hermes.android

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test

class ConversationRecheckDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun noCachedTitlesOrDraftsBeforeRecoveryAndRevokeHidesTheResult() {
        val session =
            SessionState("private").apply {
                botProfile = "alpha"
                sessionId = "secret-id"
                title = "private title"
                input = "private draft"
            }
        val request = HeldConversation(session, "alpha")
        val granted = mutableStateOf(false)
        var checks = 0
        val opened = mutableListOf<SessionState>()
        ui.setContent {
            MaterialTheme {
                ConversationRecheckAction(
                    requests = listOf(request),
                    check = {
                        checks++
                        if (granted.value) it else emptyList()
                    },
                    visible = { granted.value },
                    open = { opened += it },
                )
            }
        }
        ui.onNodeWithText("private", substring = true).assertDoesNotExist()
        ui.onNodeWithText("secret-id", substring = true).assertDoesNotExist()
        ui.onNodeWithText("重新核对会话权限").performClick()
        ui.onNodeWithText("暂时无法核实").assertIsDisplayed()
        ui.onNodeWithText("private", substring = true).assertDoesNotExist()
        ui.onNodeWithText("关闭").performClick()
        ui.runOnIdle { granted.value = true }
        ui.onNodeWithText("重新核对会话权限").performClick()
        ui.onNodeWithText("alpha · private title").assertIsDisplayed()
        ui.onNodeWithText("private draft", substring = true).assertDoesNotExist()
        ui.runOnIdle { granted.value = false }
        ui.onNodeWithText("private", substring = true).assertDoesNotExist()
        ui.onNodeWithText("关闭").performClick()
        ui.runOnIdle { granted.value = true }
        ui.onNodeWithText("重新核对会话权限").performClick()
        ui.onNodeWithText("alpha · private title").performClick()
        ui.runOnIdle {
            assertEquals(3, checks)
            assertSame(session, opened.single())
        }
    }
}
