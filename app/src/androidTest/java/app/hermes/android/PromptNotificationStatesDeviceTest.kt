package app.hermes.android

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import androidx.compose.runtime.MutableState
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * API 34 instrumentation coverage for the three prompt notification states:
 * 1. Granted + opted-in + background delivery (secret notification, single-use handle, cancel/clear).
 * 2. System-closed / permission revoked fallback (no throw, no post, settings UI shows jump action,
 *    in-app pending approval preserved).
 * 3. User-declined / opted-out (persisted opt-out, first-launch opt-in never re-enables, orphans cleared).
 *
 * Note on Android 14 (API 34) notification blocking: `pm revoke <pkg> POST_NOTIFICATIONS` on a
 * live self-instrumented process triggers `killUid` (`KILL_APP_REASON_PERMISSIONS_REVOKED`) and
 * terminates the runner. Branch 2 creates an isolated `NotificationChannel` with
 * `IMPORTANCE_NONE` and deletes it in `finally`, verifying real `NotificationManager` /
 * `notificationAvailable` fallback deterministically in any test order without `pm revoke`
 * `killUid` or process-global `appops` changes.
 */
@RunWith(AndroidJUnit4::class)
class PromptNotificationStatesDeviceTest {
    @get:Rule val ui = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val manager: NotificationManager = context.getSystemService(NotificationManager::class.java)
    private val promptSystem = PromptNotifications(context)
    private val createdPrefNames = mutableSetOf<String>()

    @After
    fun tearDown() {
        promptSystem.clearOrphans()
        awaitCondition { activePromptNotifications().isEmpty() }.let { Unit }
        createdPrefNames.forEach { context.deleteSharedPreferences(it) }
        createdPrefNames.clear()
    }

    private fun runShell(command: String) {
        ParcelFileDescriptor
            .AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes() }
            .let { Unit }
    }

    private fun awaitCondition(
        timeoutMs: Long = 5_000L,
        predicate: () -> Boolean,
    ): Boolean {
        val deadlineMs = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadlineMs) {
            if (predicate()) return true
            Thread.sleep(50L)
        }
        return predicate()
    }

    private fun ensureNotificationsEnabled() {
        runShell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
        assertTrue(
            "POST_NOTIFICATIONS must become available on API 34 test device",
            awaitCondition { notificationAvailable(context, PROMPT_NOTICE_CHANNEL) },
        )
    }

    private fun activePromptNotifications(): List<StatusBarNotification> =
        manager.activeNotifications.filter { it.notification.channelId == PROMPT_NOTICE_CHANNEL }

    private fun syntheticAccount(): DashboardAccount {
        val origin = "https://prompt-states.invalid/".toHttpUrl()
        val identity = NativeAccountIdentity(UUID.randomUUID().toString(), "test")
        val transport =
            OkHttpClient
                .Builder()
                .addInterceptor { error("Synthetic prompt notification test must not use network") }
                .build()
        val memory =
            object : NativeCredentialStore {
                private val credentials =
                    NativeCredentials(
                        accessToken = UUID.randomUUID().toString(),
                        refreshToken = UUID.randomUUID().toString(),
                        expiresAtSeconds = System.currentTimeMillis() / 1000 + 3600L,
                        userId = identity.userId,
                        provider = identity.provider,
                    )

                override fun read() = credentials

                override fun write(credentials: NativeCredentials?) = error("Synthetic test must not persist credentials")
            }
        val api = Api(origin, transport, HermesNativeAuth(origin, transport, memory))
        api.nativeGateway.activatePhoneAccess(true)
        val scope = AccountStorageScope.forAccount(origin, identity)
        createdPrefNames +=
            accountPreferenceName("private_prompt_notices", UUID.nameUUIDFromBytes(scope.key.encodeToByteArray()))
        return DashboardAccount(api, scope, identity.userId)
    }

    private fun withBoundAccount(
        account: DashboardAccount,
        block: () -> Unit,
    ) {
        val sessions = DashboardSessions.get(context)
        val stateField =
            DashboardSessions::class.java
                .getDeclaredField("account\$delegate")
                .apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        val accountState = stateField.get(sessions) as MutableState<DashboardAccount?>
        var previous: DashboardAccount? = null
        instrumentation.runOnMainSync {
            previous = accountState.value
            accountState.value = account
        }
        try {
            block()
        } finally {
            instrumentation.runOnMainSync {
                accountState.value = previous
            }
        }
    }

    private fun pendingApprovalSession(
        profile: String,
        sessionId: String,
        secretBody: String,
    ): SessionState =
        SessionState("synth-${UUID.randomUUID()}").apply {
            botProfile = profile
            this.sessionId = sessionId
            live =
                LiveTurn().apply {
                    parts = listOf(Part.Approval("approve-1", secretBody, "", listOf("once", "deny")))
                }
        }

    @Test
    fun grantedOptedInBackgroundPostsSecretSingleUseNotificationAndClearsCleanly() {
        ensureNotificationsEnabled()
        val account = syntheticAccount()
        val profile = "lab"
        val sessionId = "sess-secret-1"
        val secretBody = "synthetic-approval-body-do-not-leak"
        val session = pendingApprovalSession(profile, sessionId, secretBody)
        val notices =
            privatePromptNotices(
                sessions = listOf(session),
                allowed = { it == profile },
                denied = { _, _ -> false },
            )
        assertEquals(1, notices.size)
        val notice = notices.single()
        assertEquals("PrivatePromptNotice(redacted)", notice.toString())

        val publishedTokens = mutableListOf<String>()
        val cancelledTokens = mutableListOf<String>()
        val queue =
            PromptNoticeQueue(
                publish = { token, _ ->
                    publishedTokens += token
                    promptSystem.publish(token)
                },
                cancel = { token ->
                    cancelledTokens += token
                    promptSystem.cancel(token)
                },
            )

        withBoundAccount(account) {
            try {
                assertTrue(account.api.hasSession())
                assertTrue(context.setPromptNoticesEnabled(account, true))
                assertTrue(context.hasPromptNoticesSetting(account))
                assertTrue(context.promptNoticesEnabled(account))
                assertTrue(
                    context
                        .accountPreferences("private_prompt_notices", account.storage.key)
                        .getBoolean("enabled", false),
                )

                queue.refresh(emptySet(), background = true)
                queue.refresh(notices, background = true)
                assertEquals(1, publishedTokens.size)
                val token = publishedTokens.single()

                assertTrue(
                    "Expected posted notification for $token",
                    awaitCondition { activePromptNotifications().any { it.tag == token } },
                )
                val posted =
                    activePromptNotifications().singleOrNull { it.tag == token }
                assertNotNull(posted)
                val notification = requireNotNull(posted).notification
                assertEquals(PROMPT_NOTICE_CHANNEL, notification.channelId)
                assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
                assertNotNull(notification.contentIntent)
                assertTrue(notification.actions.isNullOrEmpty())

                val title =
                    notification.extras
                        .getCharSequence(Notification.EXTRA_TITLE)
                        ?.toString()
                        .orEmpty()
                val text =
                    notification.extras
                        .getCharSequence(Notification.EXTRA_TEXT)
                        ?.toString()
                        .orEmpty()
                val rendered = "$title\n$text"
                assertFalse("Prompt body leaked into notification: $rendered", rendered.contains(secretBody))
                assertFalse("Profile leaked into notification: $rendered", rendered.contains(profile))
                assertFalse("Session ID leaked into notification: $rendered", rendered.contains(sessionId))
                assertFalse("Request ID leaked into notification: $rendered", rendered.contains("approve-1"))
                assertFalse("Handle token leaked into notification: $rendered", rendered.contains(token))

                val intent = promptSystem.intent(token)
                assertNull(intent.extras)
                assertEquals(token, promptSystem.consume(intent))
                assertNull(promptSystem.consume(intent))

                assertEquals(notice, queue.take(token, notices))
                assertTrue(token in cancelledTokens)
                assertTrue(
                    "Expected queue.take(token) to remove posted notification",
                    awaitCondition { activePromptNotifications().none { it.tag == token } },
                )
                assertNull(queue.take(token, notices))

                val orphanToken = UUID.randomUUID().toString()
                assertTrue(promptSystem.publish(orphanToken))
                assertTrue(awaitCondition { activePromptNotifications().any { it.tag == orphanToken } })
                promptSystem.clearOrphans()
                assertTrue(
                    "Expected clearOrphans() to remove posted prompt notifications",
                    awaitCondition { activePromptNotifications().isEmpty() },
                )
            } finally {
                queue.clear()
                promptSystem.clearOrphans()
            }
        }
    }

    @Test
    fun systemClosedNotificationsDisabledFallsBackAndPreservesInAppApproval() {
        ensureNotificationsEnabled()
        val account = syntheticAccount()
        val profile = "lab"
        val sessionId = "sess-fallback-1"
        val session = pendingApprovalSession(profile, sessionId, "pending-approval-body")

        val mutedChannel = "hermes_prompt_muted_test_${UUID.randomUUID()}"
        val mutedSystem = PromptNotifications(context, mutedChannel)

        withBoundAccount(account) {
            manager.createNotificationChannel(
                NotificationChannel(
                    mutedChannel,
                    "私聊审批测试静音",
                    NotificationManager.IMPORTANCE_NONE,
                ),
            )
            try {
                assertTrue(
                    "Muted test channel must report IMPORTANCE_NONE and be unavailable",
                    awaitCondition {
                        manager.getNotificationChannel(mutedChannel)?.importance == NotificationManager.IMPORTANCE_NONE &&
                            !notificationAvailable(context, mutedChannel)
                    },
                )

                assertTrue(context.setPromptNoticesEnabled(account, true))
                assertTrue(context.promptNoticesEnabled(account))

                assertFalse(mutedSystem.publish(UUID.randomUUID().toString()))
                assertTrue(manager.activeNotifications.none { it.notification.channelId == mutedChannel })
                assertFalse(context.setPromptNoticesEnabled(account, true, mutedChannel))
                assertTrue(context.promptNoticesEnabled(account))

                ui.setContent {
                    ProvideHermesLocaleLayoutDirection(effectiveLocale = HermesLocale.ZH_CN) {
                        HermesTheme(darkTheme = false) {
                            PromptReminderSettings(account, channel = mutedChannel)
                        }
                    }
                }
                ui.onNodeWithText("私聊审批与追问提醒").assertIsDisplayed()
                ui.onNodeWithText("系统已关闭通知").assertIsDisplayed()
                ui.onNodeWithText("去开启").assertIsDisplayed().assertIsEnabled()

                val surviving =
                    privatePromptNotices(
                        sessions = listOf(session),
                        allowed = { it == profile },
                        denied = { _, _ -> false },
                    )
                assertEquals(setOf("approval:approve-1"), surviving.map { it.target.section }.toSet())
            } finally {
                manager.deleteNotificationChannel(mutedChannel)
                promptSystem.clearOrphans()
            }
        }
    }

    @Test
    fun userDeclinedOptOutPreventsReEnableAndClearsOrphans() {
        ensureNotificationsEnabled()
        val account = syntheticAccount()
        val introPrefsName = "prompt_states_intro_test_${UUID.randomUUID()}"
        createdPrefNames += introPrefsName
        val introPrefs = context.getSharedPreferences(introPrefsName, Context.MODE_PRIVATE)

        withBoundAccount(account) {
            try {
                val orphanOne = UUID.randomUUID().toString()
                assertTrue(promptSystem.publish(orphanOne))
                assertTrue(awaitCondition { activePromptNotifications().any { it.tag == orphanOne } })

                assertTrue(context.setPromptNoticesEnabled(account, false))
                assertTrue(context.hasPromptNoticesSetting(account))
                assertFalse(context.promptNoticesEnabled(account))
                assertTrue(
                    "Disabling prompt notices must clear previously posted orphans",
                    awaitCondition { activePromptNotifications().none { it.tag == orphanOne } },
                )

                val orphanTwo = UUID.randomUUID().toString()
                assertTrue(promptSystem.publish(orphanTwo))
                assertTrue(awaitCondition { activePromptNotifications().any { it.tag == orphanTwo } })
                promptSystem.clearOrphans()
                assertTrue(awaitCondition { activePromptNotifications().isEmpty() })

                val intro = ProjectIntroduction(introPrefs, upgraded = false)
                intro.completePermissionsSetup(
                    selectedIds = setOf(FirstLaunchSelectableCapability.NOTIFICATIONS.id),
                    attemptedIds = setOf(Manifest.permission.POST_NOTIFICATIONS),
                    skipped = false,
                    notificationsGranted = false,
                )
                assertEquals(FirstLaunchNotificationOptInState.DECLINED, intro.notificationOptInState)
                assertEquals(
                    FirstLaunchNotificationOptInState.DECLINED.persistedValue,
                    introPrefs.getString(ProjectIntroduction.KEY_NOTIF_OPT_IN_STATE, null),
                )

                val applied =
                    applyFirstLaunchNotificationOptInIfPending(
                        introPrefs = introPrefs,
                        upgraded = false,
                        hasActiveSession = true,
                        resultChannelAvailable = true,
                        promptChannelAvailable = true,
                        hasExistingResultSetting = false,
                        hasExistingPromptSetting = true,
                        enableResultReminders = { error("Declined state must not enable result reminders") },
                        enablePromptReminders = { error("Declined state must not enable prompt reminders") },
                    )
                assertFalse(applied.attempted)
                assertFalse(applied.consumed)
                assertFalse(applied.enabledResultReminders)
                assertFalse(applied.enabledPromptReminders)
                assertFalse(context.promptNoticesEnabled(account))
            } finally {
                promptSystem.clearOrphans()
            }
        }
    }
}
