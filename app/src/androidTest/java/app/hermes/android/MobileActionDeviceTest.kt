package app.hermes.android

import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** No installed account, device registration, calendar, alarm or runtime permission is required. */
class MobileActionDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun legacyVersionKeepsActionsVisibleWithoutPromptingForSystemPermissions() {
        ui.setContent {
            HermesTheme {
                Column {
                    MobileActionControls(enabled = supportsMobileActions("2.0.2")) {
                        error("legacy")
                    }
                }
            }
        }
        ui.onNodeWithText("选择可写日历 · 仅新增日程").assertIsNotEnabled()
        ui.onNodeWithText("接收应用提醒与倒计时请求").assertIsNotEnabled()
        ui.onNodeWithText("允许本应用发送提醒通知").assertDoesNotExist()
        ui.onNodeWithText("检查系统的闹钟和提醒权限").assertDoesNotExist()
    }

    @Test fun rejectingAndStoppingTheScreenEachDiscardThePendingConfirmation() {
        val consent = MobileActionConsent()
        val decisions = mutableListOf<Boolean>()
        ui.setContent {
            HermesTheme {
                LaunchedEffect(Unit) {
                    for (i in 1..2) {
                        decisions +=
                            consent.confirm(
                                MobileActionReview(
                                    "确认申请 $i",
                                    "测试日历 · UTC",
                                    SystemClock.elapsedRealtime() + 24_000
                                )
                            )
                    }
                }
                consent.Dialog("test.invalid", "demo")
            }
        }
        ui.onNodeWithText("确认申请 1").assertExists()
        ui.onNodeWithText("test.invalid · demo", substring = true).assertExists()
        ui.onNodeWithText("拒绝").performClick()
        ui.onNodeWithText("确认申请 2").assertExists()
        ui.runOnIdle { consent.stop() }
        ui.onNodeWithText("确认申请 2").assertDoesNotExist()
        ui.runOnIdle { assertEquals(listOf(false, false), decisions) }
    }

    @Test fun chatConsentFollowsOneVisiblePrivateDestinationAndCannotBeReplayed() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val origin = "https://actions.invalid/".toHttpUrl()
        val api = Api(app, origin)
        fun account(id: String) = DashboardAccount(api, AccountStorageScope.forAccount(origin, NativeAccountIdentity(id, "test")), id)
        val owner = account("a")
        val other = account("b")
        val chat = SessionState("editor-a").also { it.botProfile = "rose" }
        val second = SessionState("editor-b").also { it.botProfile = "lily" }
        val visible = mutableStateOf(true)
        val scope = MobileActionScope()
        val grant = PhoneProfileAccess()
        var opens = 0
        fun plan(target: SessionState = chat) = MobileChatPlan(owner, "rose", grant, "私聊", { true }) {
            opens++
            MobileChatDestination(target) { visible.value }
        }
        val controller = MobileActionChat(owner, { true }) { plan() }
        assertNull(controller.prepare(other, "rose"))
        assertNull(controller.prepare(owner, "lily"))
        assertNull(plan().open(other))
        assertEquals(0, opens)
        assertFalse(controller.start(plan(second), scope))
        val selected = requireNotNull(controller.prepare(owner, "rose"))
        assertTrue(controller.start(selected, scope))
        assertFalse(controller.start(selected, scope))
        val request = requireNotNull(controller.current)
        ui.setContent {
            HermesTheme { controller.Banner(chat, visible.value) }
        }
        ui.onNodeWithText("rose · https://actions.invalid").assertExists()
        ui.onNodeWithText(scope.label).assertExists()
        ui.onNodeWithText("停止 · ", substring = true).assertExists()
        ui.runOnIdle {
            assertTrue(request.entered)
            visible.value = false
        }
        ui.runOnIdle {
            assertNull(controller.current)
            assertEquals(0L, request.window.remaining(SystemClock.elapsedRealtime()))
            visible.value = true
            assertFalse(controller.start(selected, scope))
            val pending = plan()
            grant.revoke()
            assertFalse(controller.start(pending, scope))
        }
    }

    @Test fun interruptedRegistrationAndUncertainEffectRemainBlockedAcrossReopenAndWithdrawal() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val identity = "account-" + UUID.randomUUID().toString().padEnd(43, 't')
        val scope = AccountStorageScope.registered(identity)
        val binding = MobileBinding("fixture", "test".repeat(10))
        fun enrollment() = MobileRegistration(app, scope, "demo", false)
        fun ledger() = MobileEffectLedger(app, scope, "demo")
        val task =
            MobileTask("one", "lease1", "timers.start", JSONObject().put("duration_seconds", 30))
        try {
            enrollment().prepare(binding.id, withdrawing = false)
            enrollment().temporary(binding.id)
            assertTrue(enrollment().withdrawalPending)
            assertTrue(
                runCatching {
                    enrollment().prepare(binding.id, withdrawing = false)
                }.isFailure
            )
            assertTrue(ledger().reserve(binding, task))
            val pending = requireNotNull(ledger().unconfirmed)
            assertFalse(ledger().reserve(binding, task))
            assertNull(MobileEffectLedger(app, scope, "other").unconfirmed)
            assertTrue(
                app.accountPreferences("mobile_effects", identity).all.none {
                    it.toString().contains("duration_seconds")
                }
            )
            enrollment().prepare(binding.id, withdrawing = true)
            enrollment().acknowledge(binding.id, withdrawn = true)
            assertTrue(enrollment().withdrawn)
            assertEquals(pending, ledger().unconfirmed)
            assertFalse(ledger().settle("different-action"))
            assertTrue(ledger().settle(pending))
            assertNull(ledger().unconfirmed)
            val rotated = MobileTask(task.id, "lease2", task.operation, task.arguments)
            assertFalse(ledger().reserve(binding, rotated))
        } finally {
            val key = UUID.nameUUIDFromBytes(identity.encodeToByteArray())
            for (feature in listOf(
                "calendar_registration",
                "mobile_effects"
            )) {
                app.deleteSharedPreferences(accountPreferenceName(feature, key))
            }
        }
    }
}
