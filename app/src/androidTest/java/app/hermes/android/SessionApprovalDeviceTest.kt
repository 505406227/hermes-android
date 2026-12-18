package app.hermes.android

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SessionApprovalDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun sessionNeedsConfirmationAndDisconnectCancelsIt() {
        val connected = mutableStateOf(true)
        val choices = mutableListOf<String>()
        val prompt = Part.Approval("tap", "computer_use: tap", "", listOf("deny", "once", "session", "always"))
        ui.setContent {
            HermesTheme {
                ApprovalCard(
                    LocalPalette.current, prompt, busy = false, available = connected.value, allowSession = true,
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
