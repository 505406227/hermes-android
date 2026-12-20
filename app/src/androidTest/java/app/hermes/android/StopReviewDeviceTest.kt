package app.hermes.android

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test

class StopReviewDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun pendingStopCanBeReviewedButNeverAcknowledgedAway() {
        val feedback = SessionFeedback {}
        feedback.report(SessionIssue.Sending, "另一条提示", "other")
        feedback.report(SessionIssue.Stop, "断网，停止待核对", "original")
        val pending = feedback.pendingStop()
        var checks = 0
        ui.setContent {
            MaterialTheme {
                feedback.current?.let { notice ->
                    val review = "核对".takeIf { notice.issue == SessionIssue.Stop }
                    SessionIssueRow(feedback, notice, review) { checks++ }
                }
            }
        }
        ui.onNodeWithText("下一条 · 2").performClick()
        ui.onNodeWithText("另一条提示").assertIsDisplayed()
        ui.onNodeWithText("下一条 · 2").performClick()
        ui.onNodeWithText("知道了").assertDoesNotExist()
        ui.onNodeWithText("断网，停止待核对").performClick()
        ui.onNodeWithText("返回").assertIsDisplayed()
        ui.onNodeWithText("知道了").assertDoesNotExist()
        ui.onNodeWithText("返回").performClick()
        ui.onNodeWithText("核对").performClick()
        ui.runOnIdle {
            assertSame(pending, feedback.pendingStop())
            assertEquals(1, checks)
        }
    }
}
