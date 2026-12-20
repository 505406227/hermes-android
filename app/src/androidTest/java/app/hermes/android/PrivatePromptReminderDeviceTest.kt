package app.hermes.android

import android.app.Notification
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PrivatePromptReminderDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun serverPairingDoesNotEnableThisPhoneOrClaimRemoteDelivery() {
        val enabled = mutableStateOf(false)
        val status = mutableStateOf<String?>(null)
        ui.setContent {
            HermesTheme {
                Column {
                    MobilePushStatus(enabled.value, false, status.value) {
                        status.value = ServerPushConfiguration.Plugin.description
                    }
                }
            }
        }
        ui.onNodeWithText("只读核对服务器推送设置").assertIsNotEnabled()
        ui.runOnIdle { enabled.value = true }
        ui.onNodeWithText("服务器 · 尚未核对").assertExists()
        ui.onNodeWithText("只读核对服务器推送设置").assertIsEnabled().performClick()
        ui.onNodeWithText("服务器 · 连接器已有服务器配对").assertExists()
        ui.onNodeWithText("这台手机 · 本应用尚未接入独立推送服务", substring = true).assertExists()
        ui.onNodeWithText("本地通知 · 应用仍在运行", substring = true).assertExists()
    }

    @Test fun privatePromptClicksContainOnlyAOneTimeHandleAndNotificationsHideContent() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val system = PromptNotifications(app)
        val id = UUID.randomUUID().toString()
        val intent = system.intent(id)
        assertNull(intent.extras)
        assertEquals("hermes-prompt://open/$id", intent.dataString)
        assertEquals(id, system.consume(intent))
        assertNull(system.consume(intent))
        val bad = system.intent(id)
        bad.data = bad.data!!.buildUpon().appendQueryParameter("other", "value").build()
        assertNull(system.consume(bad))
        try {
            val notification = system.notification(id)
            assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
            assertEquals("有新的私聊请求待处理", notification.extras.getString(Notification.EXTRA_TEXT))
            assertTrue(notification.actions.isNullOrEmpty())
        } finally {
            system.cancel(id)
        }
    }

    @Test fun onlyLiveAuthorizedPrivatePromptsSurviveFiltering() {
        val turn = LiveTurn().apply {
            parts = listOf(
                Part.Approval("approve", "private-command", "", listOf("once", "deny")),
                Part.Clarify("question", emptyList(), false),
                Part.Approval("answered", "", "", emptyList(), resolved = "deny"),
                Part.Approval("expired", "", "", emptyList(), expiresAt = 1L)
            )
        }
        val session = SessionState("session").apply {
            botProfile = "lab"
            sessionId = "primary"
            confirmedRealSid = "physical"
            live = turn
        }
        fun active(allowed: Boolean = true, denied: String? = null) = privatePromptNotices(
            listOf(session),
            {
                allowed && it == "lab"
            },
            { _, id -> denied != null && id == denied }
        )
        val sections = active().map { it.target.section }.toSet()
        assertEquals(setOf("approval:approve", "clarify:question"), sections)
        assertTrue(active(allowed = false).isEmpty())
        assertTrue(active(denied = "primary").isEmpty())
        assertTrue(active(denied = "physical").isEmpty())
        session.previewUnavailable = true
        assertTrue(active().isEmpty())
        session.previewUnavailable = false
        session.hostedRoomKey = "group"
        assertTrue(active().isEmpty())
        session.hostedRoomKey = null
        session.sourceChannel = "telegram"
        assertTrue(active().isEmpty())
        session.sourceChannel = null
        turn.finished = true
        assertTrue(active().isEmpty())
    }
}
