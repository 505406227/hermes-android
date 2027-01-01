package app.hermes.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Binder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.gateway.GatewayService
import app.hermes.android.gateway.PhoneProtocol
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** No installed account, device registration, calendar, alarm or runtime permission is required. */
class MobileActionDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun weeklyReminderAndTakeoverReadTheCurrentAndroidLocale() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bridge = Android14SystemLocaleBridge(context)
        val selection = resolveHermesLocale(bridge.getApplicationLocaleTags()?.firstOrNull())
        assertEquals(resolveEffectiveLocale(selection, bridge.getSystemLocales()), resolveTakeoverLocale(context))
    }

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
        assertNull(controller.temporaryNewChatRequest(original))
        assertTrue(controller.temporaryNewChatRequest(draft) === request)
        assertFalse(request.isReceiverReady)
        ui.setContent {
            HermesTheme { controller.Banner(draft, true) }
        }
        ui.onNodeWithText("正在连接手机接收通道", substring = true).assertExists()
        ui.onNodeWithText("等待服务更新工具列表", substring = true).assertDoesNotExist()
        ui.onNodeWithText("未找到工具？").assertDoesNotExist()
        ui.onNodeWithText("为什么没有收到申请？").assertDoesNotExist()
        ui.runOnIdle {
            request.markReceiverReady()
        }
        ui.onNodeWithText("手机已登记，正在接收本次私聊的操作申请", substring = true).assertExists()
        ui.runOnIdle {
            assertTrue(controller.current === request)
            assertTrue(request.window.isActive(SystemClock.elapsedRealtime()))
            assertTrue(request.isReceiverReady)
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
        val entry = MobileReminder("a".repeat(64), id, "保密名称", true, System.currentTimeMillis() - 60_000L, boot, "rose")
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
            val expiredId = UUID.randomUUID().toString()
            val expired = MobileReminder(entry.owner, expiredId, "已过期", true, entry.due - MOBILE_REMINDER_RETENTION, boot, "rose")
            assertTrue(prefs.edit().putString(expiredId, expired.encode()).commit())
            repeat(2) {
                reminders.fire(expiredId) { error("An expired alarm must not be submitted") }
            }
            assertEquals(MobileReminderOutcome.Expired, reminders.review(expiredId)?.outcome)
            assertFalse(prefs.contains(expiredId))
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

    @Test fun unpairedTemporaryPrivateChatStaysAliveWhileHeldAndReleasesToCleanupPendingOnStop() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val identity = "account-" + UUID.randomUUID().toString().padEnd(43, 'u')
        val scope = AccountStorageScope.registered(identity)
        val origin = "https://actions-temp.invalid/".toHttpUrl()
        val api = Api(app, origin)
        val owner = DashboardAccount(api, scope, "acct-u")
        val chat = SessionState("editor-u").also { it.botProfile = "demo" }
        val grant = PhoneProfileAccess()
        val binding = MobileBinding("fixture-temp", "t".repeat(40))

        fun enrollment() = MobileRegistration(app, scope, "demo", false)
        val controller =
            MobileActionChat(owner, { true }) { profile, _ ->
                MobileChatPlan(owner, profile, grant, "当前私聊", { true }) {
                    MobileChatDestination(chat) { true }
                }
            }
        try {
            assertNull(enrollment().activeDeviceId)
            val selected = requireNotNull(controller.prepare(owner, "demo"))
            assertTrue(
                controller.start(
                    plan = selected,
                    scope = MobileActionScope(),
                    persistentRegistration = false,
                ),
            )
            val request = requireNotNull(controller.current)
            enrollment().prepare(binding.id, withdrawing = false)
            enrollment().temporary(binding.id, request.temporaryHolderToken)

            // Held temporary owner is NOT treated as pending withdrawal; simulated cold start IS blocked.
            assertFalse(enrollment().isWithdrawalPendingForHolder(request.temporaryHolderToken))
            assertTrue(enrollment().isWithdrawalPendingForHolder(null))
            assertFalse(enrollment().temporaryCleanupPending)

            ui.setContent {
                HermesTheme { controller.Banner(chat, visible = true) }
            }
            ui.onNodeWithText("demo · 手机能力接收中").assertExists()
            ui.onNodeWithContentDescription("停止 demo 的手机操作接收").performClick()
            ui.runOnIdle {
                assertNull(controller.current)
                assertTrue(enrollment().temporaryCleanupPending)
                assertTrue(enrollment().isWithdrawalPendingForHolder(request.temporaryHolderToken))
                enrollment().clearTemporary(binding.id)
                assertNull(enrollment().deviceId)
                assertFalse(enrollment().withdrawn)
                assertFalse(enrollment().withdrawalPending)
            }
        } finally {
            val key = UUID.nameUUIDFromBytes(identity.encodeToByteArray())
            for (feature in listOf("calendar_registration", "mobile_effects")) {
                app.deleteSharedPreferences(accountPreferenceName(feature, key))
            }
        }
    }

    private fun localHttpsTestServer(
        app: Context,
        dispatcher: Dispatcher,
    ): LocalHttpsFixture {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val client =
            OkHttpClient
                .Builder()
                .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                .protocols(listOf(Protocol.HTTP_1_1))
                .proxy(Proxy.NO_PROXY)
                .build()
        val server = MockWebServer()
        server.useHttps(serverKeys.sslSocketFactory(), false)
        server.dispatcher = dispatcher
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val origin = "https://127.0.0.1:${server.port}/".toHttpUrl()
        val identity = NativeAccountIdentity(UUID.randomUUID().toString(), "test")
        val creds =
            object : NativeCredentialStore {
                private var value: NativeCredentials? =
                    NativeCredentials(
                        accessToken = UUID.randomUUID().toString(),
                        refreshToken = UUID.randomUUID().toString(),
                        expiresAtSeconds = System.currentTimeMillis() / 1000 + 3600L,
                        userId = identity.userId,
                        provider = identity.provider,
                    )

                override fun read(): NativeCredentials? = value

                override fun write(credentials: NativeCredentials?) {
                    value = credentials
                }
            }
        val api = Api(origin, client, HermesNativeAuth(origin, client, creds))
        val scope = AccountStorageScope.forAccount(origin, identity)
        val account = DashboardAccount(api, scope, identity.userId)
        return LocalHttpsFixture(app, server, client, api, origin, scope, account)
    }

    private class LocalHttpsFixture(
        private val app: Context,
        val server: MockWebServer,
        val client: OkHttpClient,
        val api: Api,
        val origin: HttpUrl,
        val scope: AccountStorageScope,
        val account: DashboardAccount,
    ) : AutoCloseable {
        override fun close() {
            api.deactivate()
            runCatching { server.shutdown() }
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            val key = UUID.nameUUIDFromBytes(scope.identity.encodeToByteArray())
            for (feature in listOf("calendar_registration", "mobile_effects")) {
                app.deleteSharedPreferences(accountPreferenceName(feature, key))
            }
        }
    }

    @Test fun sharingPanelPauseImmediatelyClearsProcessingStateAndIgnoresStaleJobCleanup() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    return when {
                        path.endsWith("/setup") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"protocol_version":2,"plugin_version":"2.0.4","state":"ready","profiles":["demo"]}""")
                        path.endsWith("/api/profiles") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"profiles":[{"name":"demo"}]}""")
                        path.endsWith("/api/profiles/active") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"current":"demo","active":"demo"}""")
                        path.contains("/devices/") && request.method == "PUT" ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"status":"registered"}""")
                        path.endsWith("/pending") -> {
                            Thread.sleep(250L)
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"requests":[]}""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
        val grantStore = MobileGrantStore.forContext(app)
        var subject: MobileGrantSubject? = null
        localHttpsTestServer(app, dispatcher).use { fixture ->
            try {
                val binding = mobileBinding(fixture.scope, "demo")
                val reg = MobileRegistration(app, fixture.scope, "demo", false)
                reg.prepare(binding.id, withdrawing = false)
                reg.acknowledge(binding.id, withdrawn = false)
                val createdSubject =
                    MobileGrantSubject(
                        serverOrigin = fixture.origin.toString().removeSuffix("/"),
                        accountIdentity = fixture.scope.identity,
                        deviceId = binding.id,
                        botProfile = "demo",
                    )
                subject = createdSubject
                grantStore.upsert(
                    MobileCapabilityGrant(
                        grantId = "panel-1045",
                        subject = createdSubject,
                        capability = MobileCapability.REMINDERS,
                        allowedOperations = setOf(MobileOperationType.READ),
                        dataScope = MobileDataScope(allReminders = true),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        allowBackground = false,
                        createdAtWallMs = System.currentTimeMillis(),
                    ),
                )
                val emptySource =
                    object : MobileCalendarSource {
                        override fun permitted() = false

                        override fun calendars() = emptyList<DeviceCalendar>()

                        override suspend fun intervals(
                            selected: DeviceCalendar,
                            range: MobileRange,
                            checkAccess: () -> Unit,
                        ) = emptyList<CalendarInterval>()
                    }
                ui.setContent {
                    HermesTheme {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            MobileSharingControls(fixture.account, "demo", emptySource)
                        }
                    }
                }
                ui.waitUntil(timeoutMillis = 5_000L) {
                    runCatching { ui.onNodeWithText("按当前授权开始接收").assertExists() }.isSuccess
                }
                ui.onNodeWithText("按当前授权开始接收").performScrollTo().performClick()
                ui.waitUntil(timeoutMillis = 5_000L) {
                    runCatching { ui.onNodeWithText("暂停接收").assertExists() }.isSuccess
                }
                // Tap pause -> immediately leaves processing state, exposes resume & permanent revoke.
                ui.onNodeWithText("暂停接收").performScrollTo().performClick()
                ui.waitUntil(timeoutMillis = 5_000L) {
                    runCatching { ui.onNodeWithText("恢复接收").assertExists() }.isSuccess
                }
                ui.onNodeWithText("本页正在处理", substring = true).assertDoesNotExist()
                ui.onNodeWithText("永久撤销此 Bot 的手机授权").performScrollTo().assertExists()

                // Rapid resume must not be wiped out by the previously cancelled job's finally block.
                ui.onNodeWithText("恢复接收").performScrollTo().performClick()
                ui.waitUntil(timeoutMillis = 5_000L) {
                    runCatching { ui.onNodeWithText("暂停接收").assertExists() }.isSuccess
                }
                ui.onNodeWithText("暂停接收").assertExists()
                ui.onNodeWithText("暂停接收").performScrollTo().performClick()
                ui.waitUntil(timeoutMillis = 5_000L) {
                    runCatching { ui.onNodeWithText("恢复接收").assertExists() }.isSuccess
                }
            } finally {
                subject?.let { grantStore.revokeSubject(it, System.currentTimeMillis()) }
            }
        }
    }

    @Test fun sharingPanelRecoversFromDelayedTemporaryCleanupWithoutCrashOrStuckLoading() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    return when {
                        path.endsWith("/setup") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"protocol_version":2,"plugin_version":"2.0.4","state":"ready","profiles":["demo"]}""")
                        path.endsWith("/api/profiles") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"profiles":[{"name":"demo"}]}""")
                        path.endsWith("/api/profiles/active") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"current":"demo","active":"demo"}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
        localHttpsTestServer(app, dispatcher).use { fixture ->
            val binding = MobileBinding("temp-clean-1", "t".repeat(40))
            val reg = MobileRegistration(app, fixture.scope, "demo", false)
            reg.prepare(binding.id, withdrawing = false)
            reg.temporary(binding.id)
            assertTrue(reg.temporaryCleanupPending)

            val emptySource =
                object : MobileCalendarSource {
                    override fun permitted() = false

                    override fun calendars() = emptyList<DeviceCalendar>()

                    override suspend fun intervals(
                        selected: DeviceCalendar,
                        range: MobileRange,
                        checkAccess: () -> Unit,
                    ) = emptyList<CalendarInterval>()
                }
            ui.setContent {
                HermesTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        MobileSharingControls(fixture.account, "demo", emptySource)
                    }
                }
            }
            ui.onNodeWithText("重试确认临时登记撤销").performScrollTo().assertExists()

            // Complete delayed temporary cleanup on a background thread while staying on this page.
            val worker = Thread { reg.clearTemporary(binding.id) }
            worker.start()
            worker.join(3_000L)

            // No crash, no stuck shimmer, read-only probe runs automatically and enables pairing.
            ui.waitUntil(timeoutMillis = 5_000L) {
                runCatching { ui.onNodeWithText("配对本机").assertExists() }.isSuccess
            }
            ui.onNodeWithText("重试确认临时登记撤销").assertDoesNotExist()
            ui.onNodeWithText("配对本机").performScrollTo().assertIsEnabled()
        }
    }

    @Test fun sharingPanelKeepsReceiptVerificationVisibleAfterTemporaryCleanup() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val origin = "https://actions-rcpt.invalid/".toHttpUrl()
        val api = Api(app, origin)
        val identity = "account-" + UUID.randomUUID().toString().padEnd(43, 'r')
        val scope = AccountStorageScope.registered(identity)
        val account = DashboardAccount(api, scope, identity)
        val binding = MobileBinding("temp-rcpt-1", "r".repeat(40))
        val reg = MobileRegistration(app, scope, "demo", false)
        val receipts = MobileReceiptLog(app, scope, "demo")
        val task = MobileTask("req-rcpt-1", "l".repeat(32), "timers.start", JSONObject().put("duration_seconds", 30))
        try {
            reg.prepare(binding.id, withdrawing = false)
            reg.temporary(binding.id)
            receipts.prepare(binding, task, mobileResult("succeeded"))
            assertTrue(receipts.hasPending)
            val emptySource =
                object : MobileCalendarSource {
                    override fun permitted() = false

                    override fun calendars() = emptyList<DeviceCalendar>()

                    override suspend fun intervals(
                        selected: DeviceCalendar,
                        range: MobileRange,
                        checkAccess: () -> Unit,
                    ) = emptyList<CalendarInterval>()
                }
            ui.setContent {
                HermesTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        MobileSharingControls(account, "demo", emptySource)
                    }
                }
            }
            ui.onNodeWithText("重试确认临时登记撤销").performScrollTo().assertExists()
            val worker = Thread { reg.clearTemporary(binding.id) }
            worker.start()
            worker.join(3_000L)
            ui.waitUntil(timeoutMillis = 5_000L) {
                runCatching { ui.onNodeWithText("核对共享结果").assertExists() }.isSuccess
            }
            ui.onNodeWithText("重试确认临时登记撤销").assertDoesNotExist()
            assertEquals(binding.id, reg.deviceId)
            assertTrue(receipts.hasPending)
        } finally {
            api.deactivate()
            val key = UUID.nameUUIDFromBytes(identity.encodeToByteArray())
            for (feature in listOf("calendar_registration", "mobile_effects")) {
                app.deleteSharedPreferences(accountPreferenceName(feature, key))
            }
        }
    }

    @Test fun persistentBannerHasNoHelpDismissTrapAndTempHostPathsCloseOnlyMatchingSheet() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val origin = "https://host-1069.invalid/".toHttpUrl()
        val api = Api(app, origin)
        val owner =
            DashboardAccount(
                api,
                AccountStorageScope.forAccount(origin, NativeAccountIdentity("h1069", "test")),
                "h1069",
            )
        try {
            val navigation = MobileNavigation(HomePage.Chat)
            val grantsPage = NavigationOverlay.Page(ParityRoute.MobileGrants, profile = "rose")
            navigation.overlay = grantsPage
            val host = requireNotNull(MobileActionHost.capture(navigation, "rose"))
            assertTrue(host is MobileActionHost.GrantsPage)
            val draft =
                SessionState("editor").also {
                    it.botProfile = "rose"
                    it.input = "保留草稿"
                }
            val grant = PhoneProfileAccess()
            val controller =
                MobileActionChat(owner, { true }) { profile, fresh ->
                    if (!host.matches(navigation)) return@MobileActionChat null
                    MobileChatPlan(owner, profile, grant, "新私聊", { host.matches(navigation) }, fresh) {
                        if (!host.matches(navigation)) return@MobileChatPlan null
                        if (!navigation.closeMatchingOverlay(grantsPage)) return@MobileChatPlan null
                        navigation.workspace = null
                        navigation.page = HomePage.Chat
                        MobileChatDestination(draft) {
                            navigation.workspace == null && navigation.page == HomePage.Chat && navigation.overlay == null
                        }
                    }
                }
            val plan = requireNotNull(controller.prepare(owner, "rose", true))
            val policy = MobileWindowPolicy.persistent(allowBackground = false, allowScreenLocked = true)
            assertTrue(controller.start(plan, MobileActionScope(), windowPolicy = policy, persistentRegistration = true))
            val request = requireNotNull(controller.current)
            assertNull(navigation.overlay)
            assertEquals(HomePage.Chat, navigation.page)
            ui.setContent {
                HermesTheme {
                    controller.Banner(
                        session = draft,
                        visible = navigation.workspace == null && navigation.page == HomePage.Chat && navigation.overlay == null,
                    )
                }
            }
            ui.onNodeWithText("未找到工具？").assertDoesNotExist()
            ui.onNodeWithContentDescription("暂停 rose 的手机操作接收").assertExists()
            ui.runOnIdle {
                assertTrue(request.entered)
                assertEquals("保留草稿", draft.input)
                controller.stop(request)
            }
        } finally {
            api.deactivate()
        }
    }

    @Test fun pendingReceiptCheckRejectsLateRepliesAndSettlesOnlyMatchingProofDuringSetupDelay() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val profile = "demo"
        val first = MobileTask("req-first", "a".repeat(32), "timers.start", JSONObject().put("duration_seconds", 30))
        val second = MobileTask("req-second", "b".repeat(32), "timers.start", JSONObject().put("duration_seconds", 60))
        val answer = mobileResult("succeeded")
        val reads = java.util.concurrent.CopyOnWriteArrayList<String>()
        val round = AtomicInteger()
        lateinit var registration: MobileRegistration
        lateinit var device: String

        fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

        fun result(
            task: MobileTask,
            deviceId: String,
        ) = json(
            JSONObject()
                .put("id", task.id)
                .put("profile", profile)
                .put("device_id", deviceId)
                .put("operation", task.operation)
                .put("arguments", task.arguments)
                .put("status", "succeeded")
                .put("result", answer)
                .toString(),
        )

        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    if (request.method != "GET") return MockResponse().setResponseCode(405)
                    return when {
                        path.endsWith("/setup") -> MockResponse().setResponseCode(503).setHeader("Retry-After", "120")
                        path == "/api/profiles" -> json("""{"profiles":[{"name":"demo"},{"name":"other"}]}""")
                        path == "/api/profiles/active" -> json("""{"current":"demo","active":"demo"}""")
                        path.endsWith("/requests/${first.id}") -> {
                            reads += first.id
                            when (round.get()) {
                                0 -> {
                                    registration.setPaused(true)
                                    registration.setPaused(false)
                                    MockResponse().setResponseCode(404).setBody("{}")
                                }
                                1 -> result(first, "other-device")
                                else -> {
                                    registration.prepare(device, withdrawing = true)
                                    result(first, device)
                                }
                            }
                        }
                        path.endsWith("/requests/${second.id}") -> {
                            reads += second.id
                            result(second, device)
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
        localHttpsTestServer(app, dispatcher).use { fixture ->
            val binding = mobileBinding(fixture.scope, profile)
            device = binding.id
            registration = MobileRegistration(app, fixture.scope, profile, false)
            registration.prepare(device, withdrawing = false)
            registration.acknowledge(device, withdrawn = false)
            val receipts = MobileReceiptLog(app, fixture.scope, profile)
            val ledger = MobileEffectLedger(app, fixture.scope, profile)
            receipts.prepare(binding, first, answer)
            receipts.prepare(binding, second, answer, parallel = true)
            assertTrue(ledger.reserve(binding, second))

            suspend fun verify() = MobileSharingSession(app, fixture.account, profile, null, LocalCalendarSource(app)).verifyPending()

            runBlocking {
                assertEquals(SharingAvailability.ServerBusy, probeMobileSharingV2(fixture.api.mobileConnector("other")::setupV2))
                assertTrue(runCatching { verify() }.isFailure)
                assertEquals(listOf(first.id), reads)
                assertEquals(listOf(first.id, second.id), registration.pendingReceiptIds())
                assertNotNull(ledger.unconfirmed)

                round.set(1)
                val report = verify()
                assertEquals(setOf(first.id), report.retryableIds)
                assertEquals(listOf(second.id), report.settledIds)
                assertTrue(report.unverifiableIds.isEmpty())
                assertEquals(listOf(first.id), registration.pendingReceiptIds())
                assertNull(ledger.unconfirmed)

                round.set(2)
                assertTrue(runCatching { verify() }.isFailure)
                assertEquals(listOf(first.id, first.id, second.id, first.id), reads)
                assertTrue(registration.withdrawalPending)
                assertEquals(listOf(first.id), registration.pendingReceiptIds())
                assertTrue(fixture.api.services.isServerDelayed(fixture.api.services.mobileSetupTarget()))
            }
        }
    }

    @Test fun perItemReceiptDismissAfterTempCleanupPreservesNewerReceiptAndAvoidsPermanentRevoke() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val profile = "demo"
        val grantStore = MobileGrantStore.forContext(app)
        val taskOld = MobileTask("req-old-1072", "l".repeat(32), "timers.start", JSONObject().put("duration_seconds", 30))
        val taskNew = MobileTask("req-new-1072", "m".repeat(32), "timers.start", JSONObject().put("duration_seconds", 60))
        val seenOldReceiptGet = AtomicBoolean(false)
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    return when {
                        path.endsWith("/setup") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"protocol_version":2,"plugin_version":"2.0.4","state":"ready","profiles":["demo"]}""")
                        path.endsWith("/api/profiles") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"profiles":[{"name":"demo"}]}""")
                        path.endsWith("/api/profiles/active") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"current":"demo","active":"demo"}""")
                        path.endsWith("/requests/req-old-1072") -> {
                            seenOldReceiptGet.set(true)
                            MockResponse().setResponseCode(404).setBody("{}")
                        }
                        else -> MockResponse().setResponseCode(404).setBody("{}")
                    }
                }
            }
        localHttpsTestServer(app, dispatcher).use { fixture ->
            val binding = mobileBinding(fixture.scope, profile)
            val reg = MobileRegistration(app, fixture.scope, profile, false)
            val receipts = MobileReceiptLog(app, fixture.scope, profile)
            val subject =
                MobileGrantSubject(
                    serverOrigin = fixture.origin.toString().removeSuffix("/"),
                    accountIdentity = fixture.scope.identity,
                    deviceId = binding.id,
                    botProfile = profile,
                )
            reg.prepare(binding.id, withdrawing = false)
            reg.temporary(binding.id)
            receipts.prepare(binding, taskOld, mobileResult("succeeded"), parallel = true)
            reg.clearTemporary(binding.id)
            assertFalse(reg.withdrawn)
            assertTrue(receipts.hasPending)
            val emptySource =
                object : MobileCalendarSource {
                    override fun permitted() = false

                    override fun calendars() = emptyList<DeviceCalendar>()

                    override suspend fun intervals(
                        selected: DeviceCalendar,
                        range: MobileRange,
                        checkAccess: () -> Unit,
                    ) = emptyList<CalendarInterval>()
                }
            ui.setContent {
                HermesTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        MobileSharingControls(fixture.account, profile, emptySource)
                    }
                }
            }
            ui.onNodeWithText("核对共享结果").performScrollTo().assertExists()
            ui.onNodeWithText("已自行核对，关闭此条提示").assertDoesNotExist()
            ui.onNodeWithText("核对共享结果").performClick()
            ui.waitUntil(timeoutMillis = 5_000L) {
                runCatching { ui.onNodeWithText("已自行核对，关闭此条提示").assertExists() }.isSuccess
            }
            assertTrue("Expected GET /requests/req-old-1072", seenOldReceiptGet.get())
            ui.onNodeWithText("已自行核对，关闭此条提示").performScrollTo().performClick()
            ui.onNodeWithText("关闭此条未确认回执提示？").assertExists()
            // Simulate a newer receipt arriving while the confirmation dialog is open.
            receipts.prepare(binding, taskNew, mobileResult("succeeded"), parallel = true)
            ui.onNodeWithText("确认关闭").performClick()
            ui.waitUntil(timeoutMillis = 5_000L) {
                !grantStore.isRequestRevoked(subject, "req-new-1072") &&
                    grantStore.isRequestRevoked(subject, "req-old-1072")
            }
            assertEquals(listOf("req-new-1072"), reg.pendingReceiptIds())
            assertFalse(reg.withdrawn)
            assertNull(receipts.previous(binding, taskOld))
            assertNull(receipts.reserve(binding, taskOld))
        }
    }

    @Test fun offlineVerifyBlocksPerItemDismissAndPairedPausedKeepsRegistration() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val profile = "demo"
        val taskPaused = MobileTask("req-paused-1072", "n".repeat(32), "timers.start", JSONObject().put("duration_seconds", 45))
        val step = AtomicInteger(0)
        lateinit var boundDeviceId: String
        val seenPausedReceiptGet = AtomicBoolean(false)
        val setupCalls = AtomicInteger()
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    return when {
                        path.endsWith("/setup") -> {
                            setupCalls.incrementAndGet()
                            MockResponse().setResponseCode(429).setHeader("Retry-After", "120")
                        }
                        path.endsWith("/api/profiles") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"profiles":[{"name":"demo"}]}""")
                        path.endsWith("/api/profiles/active") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"current":"demo","active":"demo"}""")
                        path.endsWith("/requests/req-paused-1072") -> {
                            seenPausedReceiptGet.set(true)
                            when (step.get()) {
                                0 -> MockResponse().setResponseCode(404).setBody("{}")
                                1 -> MockResponse().setResponseCode(403).setBody("{}")
                                else ->
                                    MockResponse()
                                        .setResponseCode(200)
                                        .addHeader("Content-Type", "application/json")
                                        .setBody(
                                            JSONObject()
                                                .put("id", "req-paused-1072")
                                                .put("profile", profile)
                                                .put("device_id", boundDeviceId)
                                                .put("status", "expired")
                                                .put("result", JSONObject.NULL)
                                                .toString(),
                                        )
                            }
                        }
                        else -> MockResponse().setResponseCode(404).setBody("{}")
                    }
                }
            }
        localHttpsTestServer(app, dispatcher).use { fixture ->
            val binding = mobileBinding(fixture.scope, profile)
            boundDeviceId = binding.id
            val reg = MobileRegistration(app, fixture.scope, profile, false)
            val receipts = MobileReceiptLog(app, fixture.scope, profile)
            reg.prepare(binding.id, withdrawing = false)
            reg.acknowledge(binding.id, withdrawn = false)
            reg.setPaused(true)
            receipts.prepare(binding, taskPaused, mobileResult("succeeded"), parallel = true)
            // A different Bot just hit the instance-wide setup limit. The panel must still reach pending receipts.
            runBlocking {
                assertEquals(SharingAvailability.RateLimited, probeMobileSharingV2(fixture.api.mobileConnector("other")::setupV2))
            }
            val emptySource =
                object : MobileCalendarSource {
                    override fun permitted() = false

                    override fun calendars() = emptyList<DeviceCalendar>()

                    override suspend fun intervals(
                        selected: DeviceCalendar,
                        range: MobileRange,
                        checkAccess: () -> Unit,
                    ) = emptyList<CalendarInterval>()
                }
            ui.setContent {
                HermesTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        MobileSharingControls(fixture.account, profile, emptySource)
                    }
                }
            }
            // Round 1: 404 -> dismiss button appears.
            ui.onNodeWithText("核对共享结果").performScrollTo().performClick()
            ui.waitUntil(timeoutMillis = 5_000L) {
                runCatching { ui.onNodeWithText("已自行核对，关闭此条提示").assertExists() }.isSuccess
            }
            assertTrue("Expected GET /requests/req-paused-1072 (404)", seenPausedReceiptGet.get())
            // Round 2: 403 -> stale 404 unverifiable state MUST be cleared (#1104).
            seenPausedReceiptGet.set(false)
            step.set(1)
            ui.onNodeWithText("核对共享结果").performScrollTo().performClick()
            ui.waitUntil(timeoutMillis = 5_000L) {
                runCatching { ui.onNodeWithText("无权核对", substring = true).assertExists() }.isSuccess
            }
            assertTrue("Expected GET /requests/req-paused-1072 (403)", seenPausedReceiptGet.get())
            ui.onNodeWithText("已自行核对，关闭此条提示").assertDoesNotExist()
            // Round 3: confirmed expired with null result -> dismiss button reappears.
            seenPausedReceiptGet.set(false)
            step.set(2)
            ui.onNodeWithText("核对共享结果").performScrollTo().performClick()
            ui.waitUntil(timeoutMillis = 5_000L) {
                runCatching { ui.onNodeWithText("已自行核对，关闭此条提示").assertExists() }.isSuccess
            }
            assertTrue("Expected GET /requests/req-paused-1072 (200 expired)", seenPausedReceiptGet.get())
            assertEquals(1, setupCalls.get())
            assertTrue(fixture.api.services.isServerDelayed(fixture.api.services.mobileSetupTarget()))
            ui.onNodeWithText("已自行核对，关闭此条提示").performScrollTo().performClick()
            ui.onNodeWithText("确认关闭").performClick()
            ui.waitUntil(timeoutMillis = 5_000L) { !receipts.hasPending }
            assertTrue(reg.registered)
            assertTrue(reg.paused)
            assertFalse(reg.withdrawn)
        }
    }

    @Test fun actualWriteDropTempCleanup404SingleDismissAllowsBAndKeepsSingleA() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val profile = "demo"
        val taskA = MobileTask("req-a-1090", "a".repeat(32), "timers.start", JSONObject().put("duration_seconds", 60))
        val taskB = MobileTask("req-b-1090", "b".repeat(32), "timers.start", JSONObject().put("duration_seconds", 120))
        val seenReqAGet = AtomicBoolean(false)
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    return when {
                        path.endsWith("/setup") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"protocol_version":2,"plugin_version":"2.0.4","state":"ready","profiles":["demo"]}""")
                        path.endsWith("/api/profiles") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"profiles":[{"name":"demo"}]}""")
                        path.endsWith("/api/profiles/active") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"current":"demo","active":"demo"}""")
                        path.endsWith("/requests/req-a-1090") -> {
                            seenReqAGet.set(true)
                            MockResponse().setResponseCode(404).setBody("{}")
                        }
                        else -> MockResponse().setResponseCode(404).setBody("{}")
                    }
                }
            }
        val pkg = app.packageName
        ParcelFileDescriptor
            .AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand("pm grant $pkg android.permission.POST_NOTIFICATIONS"),
            ).use { it.readBytes() }
        ParcelFileDescriptor
            .AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand("appops set $pkg SCHEDULE_EXACT_ALARM allow"),
            ).use { it.readBytes() }
        val reminders = MobileReminders(app)
        reminders.prepareChannel()
        val deadlineMs = SystemClock.elapsedRealtime() + 5_000L
        while (!reminders.permitted() && SystemClock.elapsedRealtime() < deadlineMs) {
            Thread.sleep(50L)
        }
        assertTrue("Reminders must be permitted on API 34 emulator", reminders.permitted())
        localHttpsTestServer(app, dispatcher).use { fixture ->
            val binding = mobileBinding(fixture.scope, profile)
            val reg = MobileRegistration(app, fixture.scope, profile, false)
            val receipts = MobileReceiptLog(app, fixture.scope, profile)
            val ledger = MobileEffectLedger(app, fixture.scope, profile)
            val owner = mobileReminderOwner(fixture.account, profile)

            fun clearTimer(id: String) {
                // A failed assertion may outlive this timer. Only its own history belongs to this fixture.
                val rows = app.getSharedPreferences("mobile-reminders-v1", Context.MODE_PRIVATE)
                synchronized(rows) {
                    try {
                        reminders.cancelPending(id)
                    } finally {
                        val edit = rows.edit().remove(id).remove(MobileReminderRecord.key(id))
                        check(edit.commit())
                    }
                }
            }

            val login = requireNotNull(fixture.api.identity)
            val space = fixture.scope.identity
            check(AccountStorageScope.forAccount(fixture.origin, login).identity == space)
            val spaces = app.getSharedPreferences("mo_dashboard_local_spaces", Context.MODE_PRIVATE)
            // Register this loopback account through the same index as a signed-in server.
            synchronized(spaces) {
                check(!spaces.contains(space))
                LocalDataMigration(app).open(fixture.origin, login)
            }
            var reminderId: String? = null
            try {
                reg.prepare(binding.id, withdrawing = false)
                reg.temporary(binding.id)
                assertTrue(ledger.reserve(binding, taskA))
                val timer = reminders.schedule(owner, profile, MobileAction.Timer(seconds = 60L, label = "合成提醒A")) {}
                reminderId = timer.getString("id")
                assertEquals(reminderId, reminders.current(owner).single().id)
                receipts.prepare(binding, taskA, mobileResult("succeeded"), parallel = true)
                reg.clearTemporary(binding.id)
                assertNotNull(ledger.unconfirmed)
                assertTrue(receipts.hasPending)
                val emptySource =
                    object : MobileCalendarSource {
                        override fun permitted() = false

                        override fun calendars() = emptyList<DeviceCalendar>()

                        override suspend fun intervals(
                            selected: DeviceCalendar,
                            range: MobileRange,
                            checkAccess: () -> Unit,
                        ) = emptyList<CalendarInterval>()
                    }
                ui.setContent {
                    HermesTheme {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            MobileSharingControls(fixture.account, profile, emptySource)
                        }
                    }
                }
                // Duplicate unnumbered dismiss button must be suppressed when covered by pending receipt A.
                ui.onNodeWithText("已自行核对，关闭提示").assertDoesNotExist()
                ui.onNodeWithText("核对共享结果").performScrollTo().performClick()
                ui.waitUntil(timeoutMillis = 5_000L) {
                    runCatching { ui.onNodeWithText("已自行核对，关闭此条提示").assertExists() }.isSuccess
                }
                assertTrue("Expected GET /requests/req-a-1090", seenReqAGet.get())
                ui.onNodeWithText("已自行核对，关闭此条提示").performScrollTo().performClick()
                ui.onNodeWithText("确认关闭").performClick()
                ui.waitUntil(timeoutMillis = 5_000L) {
                    !receipts.hasPending && ledger.unconfirmed == null
                }
                assertNull(reg.deviceId)
                assertFalse(reg.withdrawn)
                assertFalse(ledger.canReserve(binding, taskA))
                assertNull(receipts.reserve(binding, taskA))
                assertTrue(ledger.canReserve(binding, taskB))
                assertEquals(reminderId, reminders.current(owner).single().id)
            } finally {
                try {
                    reminderId?.let(::clearTimer)
                } finally {
                    check(spaces.edit().remove(space).commit())
                }
            }
        }
    }

    @Test fun temporaryCalendarActionWithPersistentContactsWaitsOnceAndStopPreservesContacts() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val profile = "demo"
        val grantStore = MobileGrantStore.forContext(app)
        val cal1Scope = MobileActionScope(WritableCalendar(1L, "工作", "fp-1"))
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    return when {
                        path.endsWith("/setup") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"protocol_version":2,"plugin_version":"2.0.4","state":"ready","profiles":["demo"]}""")
                        path.endsWith("/api/profiles") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"profiles":[{"name":"demo"}]}""")
                        path.endsWith("/api/profiles/active") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"current":"demo","active":"demo"}""")
                        else -> MockResponse().setResponseCode(404).setBody("{}")
                    }
                }
            }
        localHttpsTestServer(app, dispatcher).use { fixture ->
            val binding = mobileBinding(fixture.scope, profile)
            val reg = MobileRegistration(app, fixture.scope, profile, false)
            reg.prepare(binding.id, withdrawing = false)
            reg.acknowledge(binding.id, withdrawn = false)
            val subject =
                MobileGrantSubject(
                    serverOrigin = fixture.origin.toString().removeSuffix("/"),
                    accountIdentity = fixture.scope.identity,
                    deviceId = binding.id,
                    botProfile = profile,
                )
            grantStore.upsert(
                MobileCapabilityGrant(
                    grantId = "contacts-bg-1097",
                    subject = subject,
                    capability = MobileCapability.CONTACTS,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(contactFields = setOf("name", "phone")),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    allowBackground = true,
                    allowScreenLocked = true,
                    createdAtWallMs = System.currentTimeMillis(),
                ),
            )
            val policy = resolveActionWindowPolicy(grantStore, subject, scope = cal1Scope)
            val persistent = hasPersistentGrant(grantStore, subject, scope = cal1Scope)
            assertFalse(policy.isIndefinite)
            assertFalse(persistent)
            val draft = SessionState("editor").also { it.botProfile = profile }
            val access = PhoneProfileAccess()
            val controller =
                MobileActionChat(fixture.account, { true }) { p, fresh ->
                    MobileChatPlan(fixture.account, p, access, "新私聊", { true }, fresh) {
                        MobileChatDestination(draft) { true }
                    }
                }
            val plan = requireNotNull(controller.prepare(fixture.account, profile, true))
            assertTrue(
                controller.start(
                    plan = plan,
                    scope = cal1Scope,
                    windowPolicy = policy,
                    persistentRegistration = persistent,
                ),
            )
            val request = requireNotNull(controller.current)
            assertTrue(controller.temporaryNewChatRequest(draft) === request)
            ui.setContent {
                HermesTheme {
                    controller.Banner(session = draft, visible = true)
                }
            }
            ui.onNodeWithText("停止 ·", substring = true).assertExists()
            ui.onNodeWithText("暂停 ·", substring = true).assertDoesNotExist()
            ui.onNodeWithContentDescription("停止 demo 的手机操作接收").performClick()
            ui.runOnIdle {
                assertNull(controller.current)
                assertTrue(reg.registered)
                assertFalse(reg.paused)
            }
            // Covered persistent grant uses pause-all semantics and sets paused=true.
            grantStore.upsert(
                MobileCapabilityGrant(
                    grantId = "cal-1-bg-1097",
                    subject = subject,
                    capability = MobileCapability.CALENDAR,
                    allowedOperations = setOf(MobileOperationType.CREATE),
                    dataScope = MobileDataScope(calendarIds = setOf("1")),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    allowBackground = true,
                    createdAtWallMs = System.currentTimeMillis(),
                ),
            )
            val coveredPolicy = resolveActionWindowPolicy(grantStore, subject, scope = cal1Scope)
            val coveredPersistent = hasPersistentGrant(grantStore, subject, scope = cal1Scope)
            assertTrue(coveredPolicy.isIndefinite)
            assertTrue(coveredPersistent)
            val coveredPlan = requireNotNull(controller.prepare(fixture.account, profile, true))
            assertTrue(
                controller.start(
                    plan = coveredPlan,
                    scope = cal1Scope,
                    windowPolicy = coveredPolicy,
                    persistentRegistration = coveredPersistent,
                ),
            )
            ui.onNodeWithText("暂停 ·", substring = true).assertExists()
            ui.onNodeWithContentDescription("暂停 demo 的手机操作接收").performClick()
            ui.runOnIdle {
                assertNull(controller.current)
                assertTrue(reg.registered)
                assertTrue(reg.paused)
            }
        }
    }

    private class FakeReminderPhoneLock(
        @Volatile var isUnlocked: Boolean = true,
    ) : PhoneLock {
        private val listeners = mutableListOf<() -> Unit>()

        override fun unlocked(): Boolean = isUnlocked

        override fun observe(onLock: () -> Unit): AutoCloseable {
            synchronized(listeners) { listeners += onLock }
            return AutoCloseable { synchronized(listeners) { listeners.remove(onLock) } }
        }

        fun lock() {
            isUnlocked = false
            val snapshot = synchronized(listeners) { listeners.toList() }
            snapshot.forEach { it() }
        }
    }

    private class LocalPhoneProfileFixture(
        val home: String,
        val server: MockWebServer,
        val binding: PhoneBinding,
        val access: PhoneAccess,
    ) : AutoCloseable {
        override fun close() {
            access.release()
            binding.close()
            runCatching { server.shutdown() }
        }
    }

    private fun startLocalPhoneProfileFixture(
        app: Context,
        home: String,
        profiles: List<String>,
    ): LocalPhoneProfileFixture {
        val server = MockWebServer()
        val first = profiles.first()
        val profilesJson = profiles.joinToString(",") { """{"name":"$it"}""" }
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    return when {
                        path.endsWith("/api/profiles") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"profiles":[$profilesJson]}""")
                        path.endsWith("/api/profiles/active") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"current":"$first","active":"$first"}""")
                        else -> MockResponse().setResponseCode(404).setBody("{}")
                    }
                }
            }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val binder =
            object : Binder() {
                override fun onTransact(
                    code: Int,
                    data: Parcel,
                    reply: Parcel?,
                    flags: Int,
                ): Boolean {
                    data.enforceInterface(PhoneProtocol.DESCRIPTOR)
                    data.readString()
                    if (code == PhoneProtocol.HTTP && reply != null) {
                        reply.writeNoException()
                        reply.writeString("ticket-local-reminder-test-01")
                        return true
                    }
                    return false
                }
            }
        val binding = PhoneBinding(app)
        binding.onServiceConnected(ComponentName(app, GatewayService::class.java), binder)
        val access = PhoneAccess(home, server.port, binding)
        return LocalPhoneProfileFixture(home, server, binding, access)
    }

    private fun isolatedReminderContext(
        app: Context,
        prefix: String,
    ): Context =
        object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(
                name: String,
                mode: Int,
            ) = app.getSharedPreferences(
                when (name) {
                    "phone_entry",
                    "dashboard_servers",
                    "mo_dashboard_local_spaces",
                    "mobile-reminders-v1",
                    -> "$prefix.$name"
                    else -> name
                },
                mode,
            )
        }

    private fun grantReminderPermissions(app: Context) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val pkg = app.packageName
        ParcelFileDescriptor
            .AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand(
                    "pm grant $pkg android.permission.POST_NOTIFICATIONS",
                ),
            ).use { it.readBytes() }
        ParcelFileDescriptor
            .AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand(
                    "appops set $pkg SCHEDULE_EXACT_ALARM allow",
                ),
            ).use { it.readBytes() }
    }

    private fun seedLocalReminderLogin(
        ctx: Context,
        home: String,
        identity: String,
        profiles: List<String>,
    ): PhoneReminderLogin {
        val login = PhoneReminderLogin(home, identity)
        login.issue(ctx)
        val phonePrefs = ctx.getSharedPreferences("phone_entry", Context.MODE_PRIVATE)
        assertTrue(
            phonePrefs
                .edit()
                .remove("setup_local")
                .putString("active", home)
                .putString(PHONE_REMINDER_LOGIN, login.epoch)
                .commit(),
        )
        assertTrue(MobileReminderRoster(ctx, identity).record(profiles, complete = true))
        return login
    }

    private fun cleanupIsolatedReminderState(
        app: Context,
        prefix: String,
        identity: String,
        ids: List<String>,
    ) {
        val manager = app.getSystemService(NotificationManager::class.java)
        val alarms = app.getSystemService(AlarmManager::class.java)
        for (id in ids) {
            manager.cancel("mobile:$id", 1)
            val pending =
                PendingIntent.getBroadcast(
                    app,
                    0,
                    Intent(app, MobileReminderReceiver::class.java)
                        .setAction("app.hermes.android.MOBILE_REMINDER")
                        .setData(Uri.fromParts("hermes-alarm", id, null)),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
                )
            if (pending != null) {
                runCatching { alarms.cancel(pending) }
                pending.cancel()
            }
        }
        val key = UUID.nameUUIDFromBytes(identity.encodeToByteArray())
        for (feature in listOf("mobile_reminder_roster", "bot_profile_cache")) {
            app.deleteSharedPreferences(accountPreferenceName(feature, key))
        }
        for (name in listOf("phone_entry", "dashboard_servers", "mo_dashboard_local_spaces", "mobile-reminders-v1")) {
            app.deleteSharedPreferences("$prefix.$name")
        }
        File(app.filesDir, "delivery-evidence/${phoneTextDigest(identity)}").deleteRecursively()
    }

    private data class ReminderDialogCase(
        val key: String,
        val id: String,
        val dashboard: DashboardSessions,
        val phone: PhoneLock,
        val reminders: MobileReminders,
        val context: Context,
        val onFinish: () -> Unit,
        val recover: suspend (PhoneReminderLogin, (PhoneStartupPhase) -> Unit) -> Boolean,
    )

    private fun setDashboardField(
        dashboard: DashboardSessions,
        name: String,
        value: Any?,
    ) {
        val field = DashboardSessions::class.java.getDeclaredField(name).apply { isAccessible = true }
        field.set(dashboard, value)
    }

    private fun findAccessibilityTextAcrossWindows(
        uiAutomation: android.app.UiAutomation,
        needle: String,
    ): Boolean =
        findAccessibilityText(uiAutomation.rootInActiveWindow, needle) ||
            uiAutomation.windows.any { findAccessibilityText(it.root, needle) }

    private fun findAccessibilityText(
        node: AccessibilityNodeInfo?,
        needle: String,
    ): Boolean {
        if (node == null) return false
        if (node.text?.toString()?.contains(needle) == true) return true
        if (node.contentDescription?.toString()?.contains(needle) == true) return true
        for (i in 0 until node.childCount) {
            if (findAccessibilityText(node.getChild(i), needle)) return true
        }
        return false
    }

    @Test fun coldLocalReminderNotificationIsOpaqueAndRecoversSameEpochToRevealAndKeepNextWeekAlarm() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        grantReminderPermissions(app)
        val prefix = "r44-cold-${UUID.randomUUID()}"
        val isolated = isolatedReminderContext(app, prefix)
        val home = UUID.randomUUID().toString().replace("-", "")
        val identity = requireNotNull(phoneReminderIdentity(home))
        val profile = "rose"
        val owner = mobileReminderOwner(identity, profile)
        val weeklyId = UUID.randomUUID().toString()
        val secretLabel = "保密周提醒"
        val reminders = MobileReminders(isolated)
        val notifications = app.getSystemService(NotificationManager::class.java)
        val alarmIntent =
            Intent(isolated, MobileReminderReceiver::class.java)
                .setAction("app.hermes.android.MOBILE_REMINDER")
                .setData(Uri.fromParts("hermes-alarm", weeklyId, null))
        var localFixture: LocalPhoneProfileFixture? = null
        var coldDashboard: DashboardSessions? = null
        try {
            reminders.prepareChannel()
            val permDeadline = SystemClock.elapsedRealtime() + 5_000L
            while (!reminders.permitted() && SystemClock.elapsedRealtime() < permDeadline) {
                Thread.sleep(50L)
            }
            assertTrue("Reminders must be permitted for cold tap-back test", reminders.permitted())

            // Simulate persisted state after normal process reclaim (NOT force-stop).
            val savedLogin = seedLocalReminderLogin(isolated, home, identity, listOf(profile))
            val boot = Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
            val dueInstant = Instant.now().minusSeconds(120).truncatedTo(ChronoUnit.MINUTES)
            val dueZdt = dueInstant.atZone(ZoneOffset.UTC)
            val dueMs = dueInstant.toEpochMilli()
            val weekly =
                MobileReminder(
                    owner = owner,
                    id = weeklyId,
                    label = secretLabel,
                    alarm = true,
                    due = dueMs,
                    boot = boot,
                    profile = profile,
                    weekdays = setOf(dueZdt.dayOfWeek.name.lowercase(Locale.ROOT)),
                    localTime = String.format(Locale.ROOT, "%02d:%02d", dueZdt.hour, dueZdt.minute),
                    zoneId = "UTC",
                    phoneLogin = savedLogin.epoch,
                )
            val reminderPrefs = isolated.getSharedPreferences("mobile-reminders-v1", Context.MODE_PRIVATE)
            assertTrue(reminderPrefs.edit().putString(weeklyId, weekly.encode()).commit())
            PendingIntent.getBroadcast(
                isolated,
                0,
                alarmIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

            // Fresh DashboardSessions models normal process reclaim: account == null, resumeHome == home.
            val dashboard = DashboardSessions(isolated).also { coldDashboard = it }
            assertNull(dashboard.account)
            assertTrue(dashboard.phoneSheet)
            assertEquals(home, dashboard.resumeHome)
            assertEquals(savedLogin.epoch, dashboard.coldReminderRecoveryLogin()?.epoch)

            reminders.fire(weeklyId, dashboard)
            val notifyDeadline = SystemClock.elapsedRealtime() + 5_000L
            var posted =
                notifications.activeNotifications.firstOrNull {
                    it.tag == "mobile:$weeklyId" && it.id == 1
                }
            while (posted == null && SystemClock.elapsedRealtime() < notifyDeadline) {
                Thread.sleep(50L)
                posted =
                    notifications.activeNotifications.firstOrNull {
                        it.tag == "mobile:$weeklyId" && it.id == 1
                    }
            }
            assertNotNull("Expected opaque reminder notification", posted)
            val notification = requireNotNull(posted).notification
            assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
            assertEquals(MOBILE_REMINDER_RETENTION, notification.timeoutAfter)
            assertTrue(notification.flags and Notification.FLAG_AUTO_CANCEL != 0)
            assertEquals("应用提醒已到时间", notification.extras.getString(Notification.EXTRA_TITLE))
            assertEquals("点按后在原账号中核对事项", notification.extras.getString(Notification.EXTRA_TEXT))
            assertFalse(
                notification.extras
                    .getString(Notification.EXTRA_TITLE)
                    .orEmpty()
                    .contains(secretLabel),
            )
            assertFalse(
                notification.extras
                    .getString(Notification.EXTRA_TEXT)
                    .orEmpty()
                    .contains(secretLabel),
            )
            assertTrue(requireNotNull(notification.contentIntent).isImmutable)
            assertTrue(requireNotNull(notification.contentIntent).isActivity)

            val expectedNextDue = dueMs + 604_800_000L
            val nextPendingBefore =
                PendingIntent.getBroadcast(
                    isolated,
                    0,
                    alarmIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
                )
            assertNotNull("Expected next-week alarm PendingIntent", nextPendingBefore)
            val activeRawBefore = requireNotNull(reminderPrefs.getString(weeklyId, null))
            assertFalse(activeRawBefore.contains("renewal_pending"))
            val activeBefore = requireNotNull(MobileReminder.decode(weeklyId, activeRawBefore))
            assertEquals(expectedNextDue, activeBefore.due)
            assertEquals(savedLogin.epoch, activeBefore.phoneLogin)

            val fixture = startLocalPhoneProfileFixture(app, home, listOf(profile)).also { localFixture = it }
            val recoverCalls = AtomicInteger(0)
            val finished = AtomicBoolean(false)
            val lock = FakeReminderPhoneLock(isUnlocked = true)
            ui.setContent {
                HermesTheme {
                    MobileReminderReviewDialog(
                        id = weeklyId,
                        dashboard = dashboard,
                        phone = lock,
                        reminders = reminders,
                        context = isolated,
                        onFinish = { finished.set(true) },
                        recover = { expectedLogin, onPhase ->
                            recoverCalls.incrementAndGet()
                            assertEquals(savedLogin.epoch, expectedLogin.epoch)
                            onPhase(PhoneStartupPhase.VERIFY)
                            dashboard.enterPhone(fixture.access, source = null)
                            true
                        },
                    )
                }
            }
            ui.waitUntil(timeoutMillis = 5_000L) {
                runCatching { ui.onNodeWithText(secretLabel, substring = true).assertExists() }.isSuccess
            }
            assertEquals(1, recoverCalls.get())
            assertFalse(finished.get())
            assertEquals(savedLogin.epoch, dashboard.livePhoneReminderLogin()?.epoch)
            ui.onNodeWithText("https://on-device.hermes.invalid/ · $profile", substring = true).assertExists()

            // Reviewing the fired occurrence leaves phone_entry and next-week alarm intact.
            val phonePrefs = isolated.getSharedPreferences("phone_entry", Context.MODE_PRIVATE)
            assertEquals(home, phonePrefs.getString("active", null))
            assertEquals(savedLogin.epoch, phonePrefs.getString(PHONE_REMINDER_LOGIN, null))
            assertFalse(phonePrefs.contains("setup_local"))
            val nextPendingAfter =
                PendingIntent.getBroadcast(
                    isolated,
                    0,
                    alarmIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
                )
            assertNotNull(nextPendingAfter)
            val activeRawAfter = requireNotNull(reminderPrefs.getString(weeklyId, null))
            assertFalse(activeRawAfter.contains("renewal_pending"))
            val activeAfter = requireNotNull(MobileReminder.decode(weeklyId, activeRawAfter))
            assertEquals(expectedNextDue, activeAfter.due)
            assertEquals(savedLogin.epoch, activeAfter.phoneLogin)
        } finally {
            ui.runOnIdle { coldDashboard?.chooseAnother() }
            localFixture?.close()
            cleanupIsolatedReminderState(app, prefix, identity, listOf(weeklyId))
        }
    }

    @Test fun coldLocalReminderHandlesChangedRaceSignOutReentryExpiryRosterAndLockWithoutLeak() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val prefix = "r44-edge-${UUID.randomUUID()}"
        val home = UUID.randomUUID().toString().replace("-", "")
        val identity = requireNotNull(phoneReminderIdentity(home))
        val profile = "rose"
        val owner = mobileReminderOwner(identity, profile)
        val now = System.currentTimeMillis()
        val boot = Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
        val secretLabel = "保密竞态提醒"
        val activeCase = mutableStateOf<ReminderDialogCase?>(null)
        ui.setContent {
            HermesTheme {
                activeCase.value?.let { current ->
                    key(current.key) {
                        MobileReminderReviewDialog(
                            id = current.id,
                            dashboard = current.dashboard,
                            phone = current.phone,
                            reminders = current.reminders,
                            context = current.context,
                            onFinish = current.onFinish,
                            recover = current.recover,
                        )
                    }
                }
            }
        }

        fun writeRecent(
            ctx: Context,
            id: String,
            epoch: String?,
            closedAt: Long = now - 1_000L,
        ) {
            val item =
                MobileReminder(
                    owner,
                    id,
                    secretLabel,
                    true,
                    closedAt - 5_000L,
                    boot,
                    profile,
                    phoneLogin = epoch,
                )
            val record = MobileReminderRecord(item, MobileReminderOutcome.Submitted, item.due, closedAt)
            val prefs = ctx.getSharedPreferences("mobile-reminders-v1", Context.MODE_PRIVATE)
            assertTrue(prefs.edit().putString(record.key, record.encode()).commit())
        }

        // Case 1: GatewayIssue("changed") race with matching epoch succeeds and reveals details.
        run {
            val subPrefix = "$prefix-race-ok"
            val isolated = isolatedReminderContext(app, subPrefix)
            val id = UUID.randomUUID().toString()
            val login = seedLocalReminderLogin(isolated, home, identity, listOf(profile))
            writeRecent(isolated, id, login.epoch)
            val dashboard = DashboardSessions(isolated)
            val fixture = startLocalPhoneProfileFixture(app, home, listOf(profile))
            val lock = FakeReminderPhoneLock(isUnlocked = true)
            try {
                ui.runOnIdle {
                    activeCase.value =
                        ReminderDialogCase(
                            key = "race-ok",
                            id = id,
                            dashboard = dashboard,
                            phone = lock,
                            reminders = MobileReminders(isolated),
                            context = isolated,
                            onFinish = {},
                            recover = { _, _ ->
                                dashboard.enterPhone(fixture.access, source = null)
                                throw GatewayIssue("changed")
                            },
                        )
                }
                ui.waitUntil(timeoutMillis = 5_000L) {
                    runCatching { ui.onNodeWithText(secretLabel, substring = true).assertExists() }.isSuccess
                }
                assertEquals(login.epoch, dashboard.livePhoneReminderLogin()?.epoch)
            } finally {
                ui.runOnIdle {
                    activeCase.value = null
                    dashboard.chooseAnother()
                }
                fixture.close()
                cleanupIsolatedReminderState(app, subPrefix, identity, listOf(id))
            }
        }

        // Case 2: GatewayIssue("changed") race with a DIFFERENT epoch rejects without leaking label.
        run {
            val subPrefix = "$prefix-race-bad"
            val isolated = isolatedReminderContext(app, subPrefix)
            val id = UUID.randomUUID().toString()
            val login1 = seedLocalReminderLogin(isolated, home, identity, listOf(profile))
            writeRecent(isolated, id, login1.epoch)
            val dashboard = DashboardSessions(isolated)
            val fixture = startLocalPhoneProfileFixture(app, home, listOf(profile))
            val lock = FakeReminderPhoneLock(isUnlocked = true)
            try {
                ui.runOnIdle {
                    activeCase.value =
                        ReminderDialogCase(
                            key = "race-bad",
                            id = id,
                            dashboard = dashboard,
                            phone = lock,
                            reminders = MobileReminders(isolated),
                            context = isolated,
                            onFinish = {},
                            recover = { _, _ ->
                                val login2 = seedLocalReminderLogin(isolated, home, identity, listOf(profile))
                                setDashboardField(dashboard, "phoneReminderLogin", login2)
                                dashboard.enterPhone(fixture.access, source = null)
                                throw GatewayIssue("changed")
                            },
                        )
                }
                ui.waitUntil(timeoutMillis = 5_000L) {
                    runCatching { ui.onNodeWithText("无法核对这条提醒", substring = true).assertExists() }.isSuccess
                }
                ui.onNodeWithText(secretLabel, substring = true).assertDoesNotExist()
            } finally {
                ui.runOnIdle {
                    activeCase.value = null
                    dashboard.chooseAnother()
                }
                fixture.close()
                cleanupIsolatedReminderState(app, subPrefix, identity, listOf(id))
            }
        }

        // Case 3: Sign-out, same-home re-login, expired record, revoked roster, and locked screen.
        run {
            val subPrefix = "$prefix-reject"
            val isolated = isolatedReminderContext(app, subPrefix)
            val oldId = UUID.randomUUID().toString()
            val expiredId = UUID.randomUUID().toString()
            val revokedId = UUID.randomUUID().toString()
            val login1 = seedLocalReminderLogin(isolated, home, identity, listOf(profile))
            login1.end(isolated, isolated.getSharedPreferences("phone_entry", Context.MODE_PRIVATE))
            val login2 = seedLocalReminderLogin(isolated, home, identity, listOf(profile))
            writeRecent(isolated, oldId, login1.epoch)
            writeRecent(isolated, expiredId, login2.epoch, closedAt = now - MOBILE_REMINDER_RETENTION)
            writeRecent(isolated, revokedId, login2.epoch)
            val roster = MobileReminderRoster(isolated, identity)
            val rosterPrefs =
                isolated.getSharedPreferences(
                    accountPreferenceName(
                        "mobile_reminder_roster",
                        UUID.nameUUIDFromBytes(identity.encodeToByteArray()),
                    ),
                    Context.MODE_PRIVATE,
                )
            assertTrue(rosterPrefs.edit().putStringSet("unconfirmed_cancellations", setOf(revokedId)).commit())
            assertEquals(false, roster.permits(owner, revokedId))
            val phonePrefs = isolated.getSharedPreferences("phone_entry", Context.MODE_PRIVATE)
            val dashboard = DashboardSessions(isolated)
            val recoverCalls = AtomicInteger(0)
            val phoneBefore = phonePrefs.all.toMap()
            try {
                for (blockedId in listOf(oldId, expiredId, revokedId)) {
                    val lock = FakeReminderPhoneLock(isUnlocked = true)
                    ui.runOnIdle {
                        activeCase.value =
                            ReminderDialogCase(
                                key = "blocked-$blockedId",
                                id = blockedId,
                                dashboard = dashboard,
                                phone = lock,
                                reminders = MobileReminders(isolated),
                                context = isolated,
                                onFinish = {},
                                recover = { _, _ ->
                                    recoverCalls.incrementAndGet()
                                    false
                                },
                            )
                    }
                    ui.waitUntil(timeoutMillis = 5_000L) {
                        runCatching {
                            ui.onNodeWithText("无法核对这条提醒", substring = true).assertExists()
                        }.isSuccess
                    }
                    ui.onNodeWithText(secretLabel, substring = true).assertDoesNotExist()
                    assertEquals(0, recoverCalls.get())
                    assertEquals(phoneBefore, phonePrefs.all.toMap())
                }

                // Locked screen refuses before read/recover and finishes immediately on lock.
                val lockedFinished = AtomicBoolean(false)
                val closedLock = FakeReminderPhoneLock(isUnlocked = false)
                ui.runOnIdle {
                    activeCase.value =
                        ReminderDialogCase(
                            key = "locked-initial",
                            id = oldId,
                            dashboard = dashboard,
                            phone = closedLock,
                            reminders = MobileReminders(isolated),
                            context = isolated,
                            onFinish = { lockedFinished.set(true) },
                            recover = { _, _ ->
                                recoverCalls.incrementAndGet()
                                false
                            },
                        )
                }
                ui.waitUntil(timeoutMillis = 5_000L) { lockedFinished.get() }
                assertEquals(0, recoverCalls.get())
                assertEquals(phoneBefore, phonePrefs.all.toMap())

                val liveLock = FakeReminderPhoneLock(isUnlocked = true)
                val liveFinished = AtomicBoolean(false)
                ui.runOnIdle {
                    activeCase.value =
                        ReminderDialogCase(
                            key = "locked-live",
                            id = oldId,
                            dashboard = dashboard,
                            phone = liveLock,
                            reminders = MobileReminders(isolated),
                            context = isolated,
                            onFinish = { liveFinished.set(true) },
                            recover = { _, _ -> false },
                        )
                }
                ui.runOnIdle { liveLock.lock() }
                assertTrue(liveFinished.get())

                // After sign-out/cancelPhoneResume, retry button is hidden and phone_entry stays cleared.
                ui.runOnIdle {
                    dashboard.cancelPhoneResume()
                    assertNull(dashboard.coldReminderRecoveryLogin())
                    activeCase.value =
                        ReminderDialogCase(
                            key = "signed-out",
                            id = oldId,
                            dashboard = dashboard,
                            phone = FakeReminderPhoneLock(isUnlocked = true),
                            reminders = MobileReminders(isolated),
                            context = isolated,
                            onFinish = {},
                            recover = { _, _ ->
                                recoverCalls.incrementAndGet()
                                false
                            },
                        )
                }
                ui.waitUntil(timeoutMillis = 5_000L) {
                    runCatching { ui.onNodeWithText("无法核对这条提醒", substring = true).assertExists() }.isSuccess
                }
                ui.onNodeWithText("重新核对").assertDoesNotExist()
                ui.onNodeWithText(secretLabel, substring = true).assertDoesNotExist()
                assertEquals(0, recoverCalls.get())
            } finally {
                ui.runOnIdle { activeCase.value = null }
                cleanupIsolatedReminderState(app, subPrefix, identity, listOf(oldId, expiredId, revokedId))
            }
        }

        // Case 4: Real MobileReminderActivity enforces FLAG_SECURE, rejects invalid URI, and leaves phone_entry intact.
        val realPhonePrefs = app.getSharedPreferences("phone_entry", Context.MODE_PRIVATE)
        val realPhoneBefore = realPhonePrefs.all.toMap()
        val badIntent =
            MobileReminderNotifications.intent(app, UUID.randomUUID().toString()).apply {
                data = Uri.parse(dataString + "#fragment")
            }
        ActivityScenario.launch<MobileReminderActivity>(badIntent).use { scenario ->
            assertEquals(Lifecycle.State.DESTROYED, scenario.state)
        }
        val missingId = UUID.randomUUID().toString()
        val missingIntent = MobileReminderNotifications.intent(app, missingId)
        ActivityScenario.launch<MobileReminderActivity>(missingIntent).use { scenario ->
            var activityRef: MobileReminderActivity? = null
            scenario.onActivity { activity ->
                activityRef = activity
                assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            }
            val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation
            val serviceInfo = uiAutomation.serviceInfo
            val previousFlags = serviceInfo?.flags
            if (serviceInfo != null &&
                (serviceInfo.flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) == 0
            ) {
                serviceInfo.flags = serviceInfo.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                uiAutomation.serviceInfo = serviceInfo
            }
            try {
                val deadline = SystemClock.elapsedRealtime() + 5_000L
                var sawNeutralError = false
                while (!sawNeutralError && SystemClock.elapsedRealtime() < deadline) {
                    runCatching { ui.mainClock.advanceTimeBy(50L) }
                    sawNeutralError = findAccessibilityTextAcrossWindows(uiAutomation, "无法核对这条提醒")
                    if (!sawNeutralError) Thread.sleep(50L)
                }
                assertTrue("Expected neutral error in MobileReminderActivity", sawNeutralError)
                assertFalse(findAccessibilityTextAcrossWindows(uiAutomation, secretLabel))
            } finally {
                if (serviceInfo != null && previousFlags != null && serviceInfo.flags != previousFlags) {
                    serviceInfo.flags = previousFlags
                    uiAutomation.serviceInfo = serviceInfo
                }
            }
            runCatching { scenario.moveToState(Lifecycle.State.CREATED) }
            val finishDeadline = SystemClock.elapsedRealtime() + 5_000L
            while (
                activityRef?.isFinishing != true &&
                activityRef?.isDestroyed != true &&
                SystemClock.elapsedRealtime() < finishDeadline
            ) {
                Thread.sleep(50L)
            }
            assertTrue(activityRef?.isFinishing == true || activityRef?.isDestroyed == true)
        }
        assertEquals(realPhoneBefore, realPhonePrefs.all.toMap())
    }

    @Test
    fun coldReminderEnterPhoneRefusesCancelAndReloginWhileSuspended() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val prefix = "rem-race-${UUID.randomUUID().toString().take(8)}"
        val prefixA = "$prefix-a"
        val prefixB = "$prefix-b"
        val isolatedA = isolatedReminderContext(app, prefixA)
        val isolatedB = isolatedReminderContext(app, prefixB)
        val home = "d".repeat(32)
        val identity = requireNotNull(phoneReminderIdentity(home))
        val phonePrefsA = isolatedA.getSharedPreferences("phone_entry", Context.MODE_PRIVATE)
        val phonePrefsB = isolatedB.getSharedPreferences("phone_entry", Context.MODE_PRIVATE)
        val originalLogin = PhoneReminderLogin(home, identity).also { it.issue(isolatedA) }
        check(
            phonePrefsA
                .edit()
                .putString("active", home)
                .putString(PHONE_REMINDER_LOGIN, originalLogin.epoch)
                .commit(),
        )
        check(MobileReminderRoster(isolatedA, identity).record(listOf("rose"), complete = true))
        check(MobileReminderRoster(isolatedB, identity).record(listOf("rose"), complete = true))
        val profileHits =
            java.util.concurrent.atomic
                .AtomicInteger(0)
        val reachedProfilesA = java.util.concurrent.CountDownLatch(1)
        val releaseProfilesA = java.util.concurrent.CountDownLatch(1)
        val reachedProfilesB = java.util.concurrent.CountDownLatch(1)
        val releaseProfilesB = java.util.concurrent.CountDownLatch(1)
        val server = MockWebServer()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    return when {
                        path.endsWith("/api/profiles") -> {
                            when (profileHits.incrementAndGet()) {
                                1 -> {
                                    reachedProfilesA.countDown()
                                    releaseProfilesA.await(5, java.util.concurrent.TimeUnit.SECONDS)
                                }
                                2 -> {
                                    reachedProfilesB.countDown()
                                    releaseProfilesB.await(5, java.util.concurrent.TimeUnit.SECONDS)
                                }
                            }
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"profiles":[{"name":"rose"}]}""")
                        }
                        path.endsWith("/api/profiles/active") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"current":"rose","active":"rose"}""")
                        else -> MockResponse().setResponseCode(404).setBody("{}")
                    }
                }
            }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val binder =
            object : Binder() {
                override fun onTransact(
                    code: Int,
                    data: Parcel,
                    reply: Parcel?,
                    flags: Int,
                ): Boolean {
                    data.enforceInterface(PhoneProtocol.DESCRIPTOR)
                    data.readString()
                    if (code == PhoneProtocol.HTTP && reply != null) {
                        reply.writeNoException()
                        reply.writeString("ticket-local-reminder-race-01")
                        return true
                    }
                    return false
                }
            }
        val bindingA = PhoneBinding(app)
        val bindingB1 = PhoneBinding(app)
        val bindingB2 = PhoneBinding(app)
        bindingA.onServiceConnected(ComponentName(app, GatewayService::class.java), binder)
        bindingB1.onServiceConnected(ComponentName(app, GatewayService::class.java), binder)
        bindingB2.onServiceConnected(ComponentName(app, GatewayService::class.java), binder)
        val accessA = PhoneAccess(home, server.port, bindingA)
        val accessB1 = PhoneAccess(home, server.port, bindingB1)
        val accessB2 = PhoneAccess(home, server.port, bindingB2)
        try {
            // Case A: another launcher cancels recovery (clearing login/resumeHome while phoneSheet stays true).
            val dashboardA = DashboardSessions(isolatedA)
            val expectedA = checkNotNull(dashboardA.coldReminderRecoveryLogin())
            val failedA =
                runBlocking {
                    val job =
                        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).async {
                            runCatching {
                                dashboardA.enterPhone(accessA, source = null, requiredReminderLogin = expectedA)
                            }.exceptionOrNull()
                        }
                    assertTrue(reachedProfilesA.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    dashboardA.cancelPhoneResume()
                    assertTrue(dashboardA.phoneSheet)
                    releaseProfilesA.countDown()
                    job.await()
                }
            assertTrue(failedA is GatewayIssue && failedA.reason == "changed")
            assertNull(dashboardA.account)
            assertNull(dashboardA.livePhoneReminderLogin())
            assertNull(phonePrefsA.getString(PHONE_REMINDER_LOGIN, null))

            // Case B: while cold recovery B1 is suspended on /api/profiles, a fresh same-home login B2 completes.
            val loginB1 = PhoneReminderLogin(home, identity).also { it.issue(isolatedB) }
            check(
                phonePrefsB
                    .edit()
                    .putString("active", home)
                    .putString(PHONE_REMINDER_LOGIN, loginB1.epoch)
                    .commit(),
            )
            val dashboardB = DashboardSessions(isolatedB)
            val expectedB1 = checkNotNull(dashboardB.coldReminderRecoveryLogin())
            val failedB1 =
                runBlocking {
                    val job =
                        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).async {
                            runCatching {
                                dashboardB.enterPhone(accessB1, source = null, requiredReminderLogin = expectedB1)
                            }.exceptionOrNull()
                        }
                    assertTrue(reachedProfilesB.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    dashboardB.cancelPhoneResume()
                    dashboardB.enterPhone(accessB2, source = null, requiredReminderLogin = null)
                    releaseProfilesB.countDown()
                    job.await()
                }
            assertTrue(failedB1 is GatewayIssue && failedB1.reason == "changed")
            val activeLoginB2 = checkNotNull(dashboardB.livePhoneReminderLogin())
            assertTrue(activeLoginB2 !== expectedB1)
            assertTrue(activeLoginB2.epoch != expectedB1.epoch)
            assertEquals(activeLoginB2.epoch, phonePrefsB.getString(PHONE_REMINDER_LOGIN, null))
            assertTrue(dashboardB.account != null)
        } finally {
            releaseProfilesA.countDown()
            releaseProfilesB.countDown()
            accessA.release()
            accessB1.release()
            accessB2.release()
            bindingA.close()
            bindingB1.close()
            bindingB2.close()
            runCatching { server.shutdown() }
            cleanupIsolatedReminderState(app, prefixA, identity, emptyList())
            cleanupIsolatedReminderState(app, prefixB, identity, emptyList())
        }
    }
}
