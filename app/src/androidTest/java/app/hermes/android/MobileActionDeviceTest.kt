package app.hermes.android

import android.app.Notification
import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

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
                                    SystemClock.elapsedRealtime() + 24_000,
                                ),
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

        fun account(id: String) =
            DashboardAccount(
                api,
                AccountStorageScope.forAccount(origin, NativeAccountIdentity(id, "test")),
                id,
            )
        val owner = account("a")
        val other = account("b")
        val chat = SessionState("editor-a").also { it.botProfile = "rose" }
        val second = SessionState("editor-b").also { it.botProfile = "lily" }
        val visible = mutableStateOf(true)
        val scope = MobileActionScope()
        val grant = PhoneProfileAccess()
        var opens = 0

        fun plan(target: SessionState = chat) =
            MobileChatPlan(owner, "rose", grant, "私聊", { true }) {
                opens++
                MobileChatDestination(target) { visible.value }
            }
        val controller = MobileActionChat(owner, { true }) { _, _ -> plan() }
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
        ui.onNodeWithText("rose · 手机能力接收中").assertExists()
        ui
            .onNodeWithContentDescription("停止 rose 的手机操作接收")
            .assertExists()
            .assertIsEnabled()
            .assert(hasClickAction())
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
                }.isFailure,
            )
            assertTrue(ledger().reserve(binding, task))
            val pending = requireNotNull(ledger().unconfirmed)
            assertFalse(ledger().reserve(binding, task))
            assertNull(MobileEffectLedger(app, scope, "other").unconfirmed)
            assertTrue(
                app.accountPreferences("mobile_effects", identity).all.none {
                    it.toString().contains("duration_seconds")
                },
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
                "mobile_effects",
            )) {
                app.deleteSharedPreferences(accountPreferenceName(feature, key))
            }
        }
    }

    @Test fun freshChatWaitPreservesBothDraftsAndNeverSendsOrPromisesToolDiscovery() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val origin = "https://actions.invalid/".toHttpUrl()
        val owner =
            DashboardAccount(
                Api(app, origin),
                AccountStorageScope.forAccount(origin, NativeAccountIdentity("a", "test")),
                "a",
            )
        val original =
            SessionState("session").also {
                it.botProfile = "rose"
                it.sessionId = "old"
                it.input = "原稿"
            }
        val draft =
            SessionState("editor").also {
                it.botProfile = "rose"
                it.input = "新私聊的草稿"
            }
        assertFalse(original.mobileDraftEligible())
        assertTrue(draft.mobileDraftEligible())
        val grant = PhoneProfileAccess()
        val controller =
            MobileActionChat(owner, { true }) { profile, fresh ->
                MobileChatPlan(owner, profile, grant, if (fresh) "新私聊" else "当前私聊", { true }, fresh) {
                    MobileChatDestination(if (fresh) draft else original) { true }
                }
            }
        assertEquals("当前私聊", controller.prepare(owner, "rose")?.label)
        val next = requireNotNull(controller.prepare(owner, "rose", true))
        assertEquals("新私聊", next.label)
        assertTrue(controller.start(next, MobileActionScope()))
        val request = requireNotNull(controller.current)
        assertTrue(request.chat.session === draft)
        assertNull(controller.holdFirstSend(original))
        assertTrue(requireNotNull(controller.holdFirstSend(draft)).contains("登记"))
        ui.setContent {
            HermesTheme { controller.Banner(draft, true) }
        }
        ui.runOnIdle { request.registeredAt = SystemClock.elapsedRealtime() }
        ui.onNodeWithText("等待服务更新工具列表", substring = true).assertExists()
        ui.onNodeWithText("未找到工具？").performClick()
        ui.onNodeWithText("为什么没有收到申请？").assertExists()
        ui.onNodeWithText("返回私聊").performClick()
        ui.runOnIdle {
            // #1028: Confirm the receiving window is STILL live before shifting registeredAt!
            assertTrue(controller.current === request)
            assertTrue(request.window.isActive(SystemClock.elapsedRealtime()))
            assertFalse(request.toolsVerified)
            request.registeredAt = SystemClock.elapsedRealtime() - MOBILE_TOOL_CHECK_WAIT
            assertNull(controller.holdFirstSend(draft))
            assertNull(draft.sessionId)
            assertTrue(draft.lastCreateKey.isBlank())
            assertEquals("原稿", original.input)
            assertEquals("新私聊的草稿", draft.input)
            controller.stop(request)
        }
    }

    @Test fun bannerSuppressionPreservesConfirmationDialogAndSessionLifecycle() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val origin = "https://actions.invalid/".toHttpUrl()
        val api = Api(app, origin)
        val owner =
            DashboardAccount(
                api,
                AccountStorageScope.forAccount(origin, NativeAccountIdentity("supp", "test")),
                "supp",
            )
        val chat = SessionState("editor-supp").also { it.botProfile = "rose" }
        val visible = mutableStateOf(true)
        val suppressBanner = mutableStateOf(false)
        val scope = MobileActionScope()
        val grant = PhoneProfileAccess()
        val controller =
            MobileActionChat(owner, { true }) { _, _ ->
                MobileChatPlan(owner, "rose", grant, "私聊", { true }) {
                    MobileChatDestination(chat) { visible.value }
                }
            }
        val selected = requireNotNull(controller.prepare(owner, "rose"))
        assertTrue(controller.start(selected, scope))
        val request = requireNotNull(controller.current)
        val consent =
            ChatForegroundActionConsent(
                MobileClaimedRequest(
                    id = "req-ui-1",
                    profile = "rose",
                    deviceId = "dev-1",
                    operation = "reminders.list",
                    arguments = JSONObject(),
                    status = "running",
                    createdAt = 1_000.0,
                    expiresAt = 1_035.0,
                    lease = "a".repeat(32),
                ),
                MobileGrantDecision.RequireConfirmation(
                    reason = ConfirmationReason.USER_ALWAYS_ASK,
                    grant = null,
                    detail = "确认查看应用提醒列表",
                ),
            )
        ui.setContent {
            HermesTheme {
                controller.Banner(
                    session = chat,
                    visible = visible.value,
                    suppressBanner = suppressBanner.value,
                )
            }
        }
        // Standard narrow mode: AWAITING_CONFIRMATION suppresses banner card, but keeps dialog & session alive!
        ui.onNodeWithText("rose · 手机能力接收中").assertExists()
        ui.runOnIdle {
            request.pendingAction = consent
            suppressBanner.value = true
        }
        ui.onNodeWithText("rose · 手机能力接收中").assertDoesNotExist()
        ui.onNodeWithText("仅允许本次").assertExists()
        assertNotNull(controller.current)
        assertTrue(request.window.isActive(SystemClock.elapsedRealtime()))
        ui.onNodeWithText("仅允许本次").performClick()
        ui.runOnIdle {
            assertTrue(consent.decision.isCompleted)
            assertEquals(true, consent.decision.getCompleted().approved)
            request.pendingAction = null
            // Slow RUNNING read stays active while banner remains suppressed
            assertNotNull(controller.current)
            suppressBanner.value = false
        }
        ui.onNodeWithText("rose · 手机能力接收中").assertExists()
        // Minimal mode control (suppressBanner = false) + leaving chat stops session cleanly!
        ui.runOnIdle { visible.value = false }
        ui.runOnIdle {
            assertNull(controller.current)
            assertEquals(0L, request.window.remaining(SystemClock.elapsedRealtime()))
        }
    }

    @Test fun ambiguousDuplicateNamedCalendarPickerDisablesConfirmUntilSelection() {
        val localCal =
            MobileCalendarTargetOption(
                id = "1",
                title = "工作",
                accountName = "",
                accountType = "LOCAL",
                primary = false,
                fingerprint = "fp-1",
                displayLabel = "工作（本机日历 · #1）",
                syncConsequence = "仅保存在本机日历，不会自动同步到云端账号。",
            )
        val syncedCal =
            MobileCalendarTargetOption(
                id = "2",
                title = "工作",
                accountName = "alice@example.com",
                accountType = "com.google",
                primary = false,
                fingerprint = "fp-2",
                displayLabel = "工作（alice@example.com · #2）",
                syncConsequence = "将写入「alice@example.com」同步日历，并按系统日历设置同步到该账号。",
            )
        val req =
            MobileClaimedRequest(
                id = "req-cal-pick",
                profile = "rose",
                deviceId = "dev-1",
                operation = "calendar.create",
                arguments = JSONObject().put("title", "评审会"),
                status = "running",
                createdAt = 1_000.0,
                expiresAt = 1_035.0,
                lease = "b".repeat(32),
            )
        val requireConfirm =
            MobileGrantDecision.RequireConfirmation(
                reason = ConfirmationReason.USER_ALWAYS_ASK,
                grant = null,
                detail = "需确认目标日历",
                review =
                    MobileActionReview(
                        title = "创建日程？",
                        details = "标题 · 评审会\n目标日历 · 请在下方选择要写入的日历（共 2 个可写日历）",
                        deadline = 1_035_000L,
                        reason = ConfirmationReason.USER_ALWAYS_ASK,
                        calendarTargets = listOf(localCal, syncedCal),
                        preselectedCalendarId = null,
                        baseDetailsWithoutTarget = "标题 · 评审会",
                    ),
            )
        var picked: MobileForegroundActionDecision? = null
        ui.setContent {
            HermesTheme {
                MobileForegroundActionConfirmDialog(
                    host = "https://example.test",
                    profile = "rose",
                    request = req,
                    requireConfirmation = requireConfirm,
                    properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                    onDecision = { picked = it },
                )
            }
        }
        ui.onNodeWithText("工作（本机日历 · #1）").assertExists()
        ui.onNodeWithText("工作（alice@example.com · #2）").assertExists()
        ui.onNodeWithText("仅允许本次").assertIsNotEnabled()
        // Select A -> top summary & sync consequence update together in one node (avoids multi-node match with candidate row)
        ui.onNodeWithText("工作（本机日历 · #1）").performClick()
        ui
            .onNodeWithText(
                "已选目标日历 · 工作（本机日历 · #1）\n同步说明 · 仅保存在本机日历，不会自动同步到云端账号。",
                substring = true,
            ).assertExists()
        // Switch A -> B -> top summary & sync consequence update together
        ui.onNodeWithText("工作（alice@example.com · #2）").performClick()
        ui
            .onNodeWithText(
                "已选目标日历 · 工作（alice@example.com · #2）\n同步说明 · 将写入「alice@example.com」同步日历，并按系统日历设置同步到该账号。",
                substring = true,
            ).assertExists()
        ui.onNodeWithText("仅允许本次").assertIsEnabled().performClick()
        ui.runOnIdle {
            assertEquals(MobileForegroundActionDecision(approved = true, selectedCalendarId = "2"), picked)
        }
    }

    @Test fun localReminderReviewUsesOnlyAnOpaqueHandleAndRepeatedBroadcastsDoNotPostTwice() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val id = UUID.randomUUID().toString()
        val isolated =
            object : ContextWrapper(app) {
                override fun getApplicationContext(): Context = this

                override fun getSharedPreferences(
                    name: String,
                    mode: Int,
                ) = app.getSharedPreferences(if (name == "mobile-reminders-v1") id else name, mode)
            }
        val prefs = app.getSharedPreferences(id, Context.MODE_PRIVATE)
        val boot = Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
        val entry = MobileReminder("a".repeat(64), id, "保密名称", true, 10L, boot, "rose")
        val reminders = MobileReminders(isolated)
        val notice = MobileReminderNotifications.notification(app, id)
        try {
            val intent = MobileReminderNotifications.intent(app, id)
            assertNull(intent.extras)
            assertEquals(id, MobileReminderNotifications.reviewId(intent))
            intent.data = android.net.Uri.parse(intent.dataString + "#other")
            assertNull(MobileReminderNotifications.reviewId(intent))
            assertEquals(Notification.VISIBILITY_SECRET, notice.visibility)
            assertEquals("应用提醒已到时间", notice.extras.getString(Notification.EXTRA_TITLE))
            assertEquals("点按后在原账号中核对事项", notice.extras.getString(Notification.EXTRA_TEXT))
            assertTrue(requireNotNull(notice.contentIntent).isImmutable)
            assertTrue(prefs.edit().putString(id, entry.encode()).commit())
            var submissions = 0
            repeat(2) {
                reminders.fire(id) {
                    submissions++
                    MobileReminderOutcome.Inactive
                }
            }
            assertEquals(1, submissions)
            assertTrue(reminders.current(entry.owner).isEmpty())
            assertTrue(reminders.snapshot("b".repeat(64)).recent.isEmpty())
            val recent = MobileReminders(isolated).snapshot(entry.owner).recent.single()
            assertEquals("保密名称", recent.item.label)
            assertEquals(MobileReminderOutcome.Inactive, recent.outcome)
            assertEquals(id, reminders.review(id)?.item?.id)
        } finally {
            requireNotNull(notice.contentIntent).cancel()
            app.deleteSharedPreferences(id)
        }
    }

    @Test fun withdrawalPreservesPendingReceiptsAndEffectsWhilePausePreservesActiveRegistration() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val identity = "account-" + UUID.randomUUID().toString().padEnd(43, 'w')
        val scope = AccountStorageScope.registered(identity)
        val binding = MobileBinding("fixture-w", "test".repeat(10))

        fun enrollment() = MobileRegistration(app, scope, "demo", false)

        fun ledger() = MobileEffectLedger(app, scope, "demo")

        fun receipts() = MobileReceiptLog(app, scope, "demo")

        val task = MobileTask("req-w1", "lease1", "timers.start", JSONObject().put("duration_seconds", 45))
        try {
            enrollment().prepare(binding.id, withdrawing = false)
            assertNull(enrollment().activeDeviceId)
            enrollment().acknowledge(binding.id, withdrawn = false)
            assertEquals(binding.id, enrollment().activeDeviceId)

            // Pause preserves registration and activeDeviceId without marking withdrawalPending.
            enrollment().setPaused(true)
            assertTrue(enrollment().paused)
            assertEquals(binding.id, enrollment().activeDeviceId)
            assertFalse(enrollment().withdrawalPending)
            enrollment().setPaused(false)
            assertFalse(enrollment().paused)

            // Reserve effect + prepare unconfirmed receipt, then withdraw permanently.
            assertTrue(ledger().reserve(binding, task))
            val pendingEffect = requireNotNull(ledger().unconfirmed)
            receipts().prepare(binding, task, mobileResult("succeeded"))
            assertTrue(receipts().hasPending)

            enrollment().prepare(binding.id, withdrawing = true)
            assertNull(enrollment().activeDeviceId)
            assertTrue(enrollment().withdrawalPending)
            enrollment().acknowledge(binding.id, withdrawn = true)
            assertTrue(enrollment().withdrawn)
            assertNull(enrollment().activeDeviceId)

            // Both effect ledger and unconfirmed receipt ledger survive permanent withdrawal.
            assertEquals(pendingEffect, ledger().unconfirmed)
            assertTrue(receipts().hasPending)
            assertEquals(1, receipts().outstanding(binding).size)

            // Normal listen without explicit reset is blocked after permanent withdrawal.
            assertTrue(runCatching { enrollment().prepare(binding.id, withdrawing = false) }.isFailure)
        } finally {
            val key = UUID.nameUUIDFromBytes(identity.encodeToByteArray())
            for (feature in listOf("calendar_registration", "mobile_effects")) {
                app.deleteSharedPreferences(accountPreferenceName(feature, key))
            }
        }
    }

    @Test fun persistentChatBannerClosesImmediatelyWhenAllCapabilityGrantsAreRevoked() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val origin = "https://actions-persist.invalid/".toHttpUrl()
        val api = Api(app, origin)
        val owner =
            DashboardAccount(
                api,
                AccountStorageScope.forAccount(origin, NativeAccountIdentity("acct-p", "test")),
                "acct-p",
            )
        val subject =
            MobileGrantSubject(
                serverOrigin = origin.toString().removeSuffix("/"),
                accountIdentity = owner.storage.identity,
                deviceId = "dev-persist-1",
                botProfile = "rose",
            )
        val store = MobileGrantStore(InMemoryMobileGrantStorage())
        val coordinator = MobileExecutionCoordinator(store)
        store.upsert(
            MobileCapabilityGrant(
                subject = subject,
                capability = MobileCapability.REMINDERS,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(allReminders = true),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                allowBackground = false,
                createdAtWallMs = System.currentTimeMillis(),
            ),
        )
        val chat = SessionState("editor-p").also { it.botProfile = "rose" }
        val grant = PhoneProfileAccess()
        val controller =
            MobileActionChat(owner, { true }) { profile, _ ->
                MobileChatPlan(owner, profile, grant, "当前私聊", { true }) {
                    MobileChatDestination(chat) { true }
                }
            }
        val selected = requireNotNull(controller.prepare(owner, "rose"))
        assertTrue(
            controller.start(
                plan = selected,
                scope = MobileActionScope(),
                windowPolicy = MobileWindowPolicy.persistent(allowBackground = false),
                revocationCheck = { hasAnyPermittingGrant(store, subject) },
                persistentRegistration = true,
            ),
        )
        val request = requireNotNull(controller.current)
        val tick = mutableStateOf(0)
        ui.setContent {
            val ignored = tick.value
            HermesTheme {
                if (ignored >= 0) controller.Banner(chat, visible = true)
            }
        }
        ui.onNodeWithText("暂停 · 持续生效").assertExists()

        // Revoking all capability grants trips revocationCheck and immediately closes the Banner.
        ui.runOnIdle {
            coordinator.revokeSubject(subject)
            assertFalse(hasAnyPermittingGrant(store, subject))
            assertEquals(0L, request.window.remaining(SystemClock.elapsedRealtime()))
            tick.value++
        }
        ui.onNodeWithText("暂停 · 持续生效").assertDoesNotExist()
        ui.runOnIdle { assertNull(controller.current) }
    }
}
