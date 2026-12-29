package app.hermes.android

import android.Manifest
import android.app.Notification
import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.flow.MutableStateFlow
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
import kotlin.math.abs

/**
 * API 34 instrumentation tests for #1281 (first-launch notification opt-in allow branch)
 * and #1276 (English/Chinese localization consistency, button copy, and below-fold auto-scroll).
 */
@RunWith(AndroidJUnit4::class)
class FirstLaunchNotificationOptInDeviceTest {
    @get:Rule val ui = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefsName = "first_launch_notif_optin_test_${UUID.randomUUID()}"
    private val routes = MutableStateFlow(NetworkEnvironment(kind = RouteKind.WIFI, validated = true))
    private val services = ServiceAvailability(routes = routes)
    private val hanRegex = Regex("[\\u4e00-\\u9fff]")

    @After
    fun tearDown() {
        services.retire()
        context.deleteSharedPreferences(prefsName)
    }

    private fun testLinks(): ProjectLinks =
        ProjectLinks(
            services = services,
            handlers = ProjectLinkHandlers(playStore = true, browsers = emptyList(), defaultBrowser = null),
            launch = { _: Intent -> },
        )

    private fun grantPostNotificationsOnDevice() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        ParcelFileDescriptor
            .AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand(
                    "pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}",
                ),
            ).use { it.readBytes() }
        val deadlineMs = SystemClock.elapsedRealtime() + 5_000L
        while (!notificationAvailable(context, ResultReminders.CHANNEL) && SystemClock.elapsedRealtime() < deadlineMs) {
            Thread.sleep(50L)
        }
        assertTrue(
            "POST_NOTIFICATIONS must be available on API 34 test device",
            notificationAvailable(context, ResultReminders.CHANNEL),
        )
    }

    private fun syntheticAccount(): DashboardAccount {
        val origin = "https://optin.invalid/".toHttpUrl()
        val identity = NativeAccountIdentity(UUID.randomUUID().toString(), "test")
        val transport = OkHttpClient.Builder().addInterceptor { error("Synthetic test must not use network") }.build()
        val memory =
            object : NativeCredentialStore {
                private val creds =
                    NativeCredentials(
                        accessToken = UUID.randomUUID().toString(),
                        refreshToken = UUID.randomUUID().toString(),
                        expiresAtSeconds = System.currentTimeMillis() / 1000 + 3600L,
                        userId = identity.userId,
                        provider = identity.provider,
                    )

                override fun read() = creds

                override fun write(credentials: NativeCredentials?) = error("Synthetic test must not persist credentials")
            }
        val api = Api(origin, transport, HermesNativeAuth(origin, transport, memory))
        api.nativeGateway.activatePhoneAccess(true)
        return DashboardAccount(api, AccountStorageScope.forAccount(origin, identity), identity.userId)
    }

    private class Harness(
        private val responses: Map<String, Boolean>,
    ) : FirstLaunchPermissionHarness {
        private val granted = mutableMapOf<String, Boolean>()

        override fun readSnapshot(
            context: Context,
            capabilities: List<FirstLaunchSelectableCapability>,
        ): FirstLaunchPermissionSnapshot =
            FirstLaunchPermissionSnapshot(
                runtimeGranted = granted.toMap(),
                healthAvailability = HealthConnectAvailability.Unavailable,
                healthLoaded = true,
            )

        override fun launchRuntimeBatch(
            permissions: List<String>,
            onResult: (Map<String, Boolean>) -> Unit,
        ) {
            val result = permissions.associateWith { responses[it] == true }
            granted.putAll(result)
            onResult(result)
        }

        override fun launchHealthConnect(
            permissions: Set<String>,
            onResult: (Set<String>) -> Unit,
        ) = onResult(emptySet())

        override fun launchSpecialSetting(
            request: SystemPermissionRequest,
            onReturn: (SystemPermissionStatus) -> Unit,
        ) = onReturn(SystemPermissionStatus.DENIED)
    }

    @Test
    fun selectingAndAllowingNotificationsAppliesOnceToFirstAccountAndPreservesOptOut() {
        grantPostNotificationsOnDevice()
        val introPrefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val intro = ProjectIntroduction(introPrefs, upgraded = false)
        val harness = Harness(mapOf(Manifest.permission.POST_NOTIFICATIONS to true))

        ui.setContent {
            ProvideHermesLocaleLayoutDirection(effectiveLocale = HermesLocale.ZH_CN) {
                HermesTheme(darkTheme = false) {
                    ProjectWelcome(
                        sharedCount = 0,
                        onContinue = { intro.finish() },
                        links = testLinks(),
                        introduction = intro,
                        permissionHarness = harness,
                    )
                }
            }
        }

        ui.onNodeWithTag("first-launch-notif-opt-in-note").assertDoesNotExist()
        ui.onNodeWithTag("first-launch-cap-notifications").performScrollTo().performClick()
        ui.onNodeWithTag("first-launch-notif-opt-in-note").performScrollTo().assertIsDisplayed()
        ui
            .onNodeWithTag("first-launch-start-queue")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()

        ui.runOnIdle {
            assertTrue(intro.permissionsSetupDone)
            assertEquals(FirstLaunchNotificationOptInState.PENDING, intro.notificationOptInState)
            assertEquals("pending", introPrefs.getString(ProjectIntroduction.KEY_NOTIF_OPT_IN_STATE, null))
        }

        val account1 = syntheticAccount()
        val account2 = syntheticAccount()
        val owner1 = requireNotNull(account1.api.reminderOwner(account1.storage.key))
        val store1 = ResultInboxStore.get(context, account1.storage.key)
        val store2 = ResultInboxStore.get(context, account2.storage.key)
        val promptPrefs1 = context.accountPreferences("private_prompt_notices", account1.storage.key)
        val promptPrefs2 = context.accountPreferences("private_prompt_notices", account2.storage.key)
        try {
            store1.activate(account1)
            store2.activate(account2)
            assertFalse(store1.state.value.notificationsEnabled)
            assertFalse(promptPrefs1.getBoolean("enabled", false))

            val applied =
                applyFirstLaunchNotificationOptInIfPending(
                    introPrefs = introPrefs,
                    upgraded = false,
                    hasActiveSession = true,
                    resultChannelAvailable = notificationAvailable(context, ResultReminders.CHANNEL),
                    promptChannelAvailable = notificationAvailable(context, PROMPT_NOTICE_CHANNEL),
                    hasExistingResultSetting = store1.hasNotificationsSetting(),
                    hasExistingPromptSetting = promptPrefs1.contains("enabled"),
                    enableResultReminders = { store1.setNotificationsEnabled(owner1, true) },
                    enablePromptReminders = { promptPrefs1.commitOrRestore(mapOf("enabled" to true)) },
                )
            assertTrue(applied.attempted)
            assertTrue(applied.enabledResultReminders)
            assertTrue(applied.enabledPromptReminders)
            assertTrue(store1.state.value.notificationsEnabled)
            assertTrue(promptPrefs1.getBoolean("enabled", false))
            assertEquals("consumed", introPrefs.getString(ProjectIntroduction.KEY_NOTIF_OPT_IN_STATE, null))

            // Account 1 turns off reminders; re-checking must never turn them back on.
            assertTrue(store1.setNotificationsEnabled(owner1, false))
            assertTrue(promptPrefs1.commitOrRestore(mapOf("enabled" to false)))
            val afterOptOut =
                applyFirstLaunchNotificationOptInIfPending(
                    introPrefs = introPrefs,
                    upgraded = false,
                    hasActiveSession = true,
                    resultChannelAvailable = true,
                    promptChannelAvailable = true,
                    hasExistingResultSetting = store1.hasNotificationsSetting(),
                    hasExistingPromptSetting = promptPrefs1.contains("enabled"),
                    enableResultReminders = { store1.setNotificationsEnabled(owner1, true) },
                    enablePromptReminders = { promptPrefs1.commitOrRestore(mapOf("enabled" to true)) },
                )
            assertFalse(afterOptOut.attempted)
            assertFalse(store1.state.value.notificationsEnabled)
            assertFalse(promptPrefs1.getBoolean("enabled", false))

            // Second account stays default off.
            val second =
                applyFirstLaunchNotificationOptInIfPending(
                    introPrefs = introPrefs,
                    upgraded = false,
                    hasActiveSession = true,
                    resultChannelAvailable = true,
                    promptChannelAvailable = true,
                    hasExistingResultSetting = store2.hasNotificationsSetting(),
                    hasExistingPromptSetting = promptPrefs2.contains("enabled"),
                    enableResultReminders = { error("Second account must never be auto-enabled") },
                    enablePromptReminders = { error("Second account must never be auto-enabled") },
                )
            assertFalse(second.attempted)
            assertFalse(store2.state.value.notificationsEnabled)
            assertFalse(promptPrefs2.getBoolean("enabled", false))
        } finally {
            store1.clear()
            store1.deactivate()
            store2.clear()
            store2.deactivate()
            promptPrefs1.edit().clear().commit()
            promptPrefs2.edit().clear().commit()
            context.deleteSharedPreferences("mo.results." + UUID.nameUUIDFromBytes(account1.storage.key.toByteArray()))
            context.deleteSharedPreferences("mo.results." + UUID.nameUUIDFromBytes(account2.storage.key.toByteArray()))
        }
    }

    @Test
    fun deniedAndSkippedFlowsNeverArmOptIn() {
        val deniedPrefs = context.getSharedPreferences("${prefsName}_denied", Context.MODE_PRIVATE)
        val skippedPrefs = context.getSharedPreferences("${prefsName}_skipped", Context.MODE_PRIVATE)
        try {
            val deniedIntro = ProjectIntroduction(deniedPrefs, upgraded = false)
            val denyHarness = Harness(mapOf(Manifest.permission.POST_NOTIFICATIONS to false))
            ui.setContent {
                ProvideHermesLocaleLayoutDirection(effectiveLocale = HermesLocale.ZH_CN) {
                    HermesTheme(darkTheme = false) {
                        ProjectWelcome(
                            sharedCount = 0,
                            onContinue = { deniedIntro.finish() },
                            links = testLinks(),
                            introduction = deniedIntro,
                            permissionHarness = denyHarness,
                        )
                    }
                }
            }
            ui.onNodeWithTag("first-launch-cap-notifications").performScrollTo().performClick()
            ui.onNodeWithTag("first-launch-start-queue").performScrollTo().performClick()
            ui.runOnIdle {
                assertEquals(FirstLaunchNotificationOptInState.DECLINED, deniedIntro.notificationOptInState)
            }

            val skippedIntro = ProjectIntroduction(skippedPrefs, upgraded = false)
            skippedIntro.completePermissionsSetup(
                selectedIds = setOf(FirstLaunchSelectableCapability.NOTIFICATIONS.id),
                attemptedIds = emptySet(),
                skipped = true,
                notificationsGranted = true,
            )
            assertEquals(FirstLaunchNotificationOptInState.DECLINED, skippedIntro.notificationOptInState)
        } finally {
            context.deleteSharedPreferences("${prefsName}_denied")
            context.deleteSharedPreferences("${prefsName}_skipped")
        }
    }

    @Test
    fun notificationIntentOpensOriginalSessionAndRejectsWrongAccountOrReplay() {
        grantPostNotificationsOnDevice()
        val account1 = syntheticAccount()
        val account2 = syntheticAccount()
        val owner1 = requireNotNull(account1.api.reminderOwner(account1.storage.key))
        val store1 = ResultInboxStore.get(context, account1.storage.key)
        val store2 = ResultInboxStore.get(context, account2.storage.key)
        val roster = MobileReminderRoster(context, account1.storage.identity)
        val rosterPrefs = context.accountPreferences("mobile_reminder_roster", account1.storage.identity)
        val store1File = "mo.results." + UUID.nameUUIDFromBytes(account1.storage.key.toByteArray())
        val store1Prefs = context.getSharedPreferences(store1File, Context.MODE_PRIVATE)
        val source = ResultSource(ResultKind.Native, "alpha", "sess-orig", "adm-1", "Original session")
        val receipt = TaskResult(source, 100L, "任务已完成", "done")
        try {
            assertTrue(roster.record(listOf("alpha"), complete = true))
            store1.activate(account1)
            store2.activate(account2)
            assertTrue(store1.setNotificationsEnabled(owner1, true))
            store1.publish(receipt, completedTurn = false)

            val notice = requireNotNull(receipt.noticeFor(owner1))
            val links = ResultNoticeLinks(context, account1.storage.key, store1Prefs)
            val link = requireNotNull(links.issue(notice))

            val notification = ResultReminders.notification(context, link)
            assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
            assertNotNull(notification.contentIntent)

            val wrongIntent = ResultReminders.intent(context, link)
            assertNull(store2.takeNotification(wrongIntent))

            val validIntent = ResultReminders.intent(context, link)
            val tap = requireNotNull(store1.takeNotification(validIntent))
            assertEquals(receipt.key, tap.key)
            assertTrue(store1.validNotification(tap))
            val resolved =
                store1.state.value.entries
                    .single { it.key == tap.key }
            assertTrue(resolved.source.belongsToSession(profileSessionKey("alpha", "sess-orig")))

            // Single-use intent must not replay.
            assertNull(store1.takeNotification(validIntent))

            // Pending approval/question prompt notifications also use single-use secret handles.
            val promptSystem = PromptNotifications(context)
            val promptToken = UUID.randomUUID().toString()
            val promptIntent = promptSystem.intent(promptToken)
            assertNull(promptIntent.extras)
            val promptNotification = promptSystem.notification(promptToken)
            assertEquals(Notification.VISIBILITY_SECRET, promptNotification.visibility)
            assertEquals(promptToken, promptSystem.consume(promptIntent))
            assertNull(promptSystem.consume(promptIntent))
        } finally {
            store1.clear()
            store1.deactivate()
            store2.clear()
            store2.deactivate()
            rosterPrefs.edit().clear().commit()
            context.deleteSharedPreferences(store1File)
            context.deleteSharedPreferences("mo.results." + UUID.nameUUIDFromBytes(account2.storage.key.toByteArray()))
        }
    }

    @Test
    fun englishLocaleWelcomeShowsEnglishOnlyWithoutContinueCopy() {
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val intro = ProjectIntroduction(prefs, upgraded = false)
        ui.setContent {
            ProvideHermesLocaleLayoutDirection(effectiveLocale = HermesLocale.EN) {
                HermesTheme(darkTheme = false) {
                    ProjectWelcome(
                        sharedCount = 0,
                        onContinue = { intro.finish() },
                        links = testLinks(),
                        introduction = intro,
                    )
                }
            }
        }

        ui.onNodeWithText("Optional phone features & permissions").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Notifications").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Set up selected").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("View all system permissions").performScrollTo().performClick()

        val allTextNodes =
            ui
                .onAllNodes(
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.Text),
                    useUnmergedTree = true,
                ).fetchSemanticsNodes()
        assertTrue(allTextNodes.isNotEmpty())
        for (node in allTextNodes) {
            val texts = node.config.getOrNull(SemanticsProperties.Text).orEmpty()
            for (text in texts) {
                val raw = text.text
                assertFalse("Chinese leaked into EN welcome screen: $raw", hanRegex.containsMatchIn(raw))
                assertFalse("Misleading 'and continue' copy in EN welcome screen: $raw", raw.contains("and continue", ignoreCase = true))
                assertFalse("Misleading '并继续' copy in EN welcome screen: $raw", raw.contains("并继续"))
            }
        }
    }

    @Test
    fun chineseLocaleBelowFoldDisclosureAutoScrollsOnceAndDoesNotHijackAfterRestoreOrAbout() {
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val intro = ProjectIntroduction(prefs, upgraded = false)
        val restoration = StateRestorationTester(ui)
        var back = ""
        restoration.setContent {
            ProvideHermesLocaleLayoutDirection(effectiveLocale = HermesLocale.ZH_CN) {
                HermesTheme(darkTheme = false) {
                    back = stringResource(R.string.navigate_back)
                    ProjectWelcome(
                        sharedCount = 0,
                        onContinue = { intro.finish() },
                        links = testLinks(),
                        introduction = intro,
                    )
                }
            }
        }

        ui.onNodeWithText("可选手机功能与权限").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("设置所选权限").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("并继续", substring = true).assertDoesNotExist()
        ui.onNodeWithTag("first-launch-all-permissions-details").assertDoesNotExist()

        ui.onNodeWithTag("first-launch-all-permissions-disclosure").performScrollTo().performClick()
        // Must already be brought into view automatically without requiring a manual performScrollTo().
        ui.onNodeWithTag("first-launch-all-permissions-details").assertIsDisplayed()
        ui.onNodeWithTag("first-launch-all-permissions-disclosure").assertIsDisplayed()

        // Scroll back to top while expanded; Activity recreation must not re-fire bringIntoView().
        ui.onNodeWithTag("welcome-local").performScrollTo().assertIsDisplayed()
        val topBefore = ui.onNodeWithTag("welcome-local").fetchSemanticsNode().boundsInRoot
        restoration.emulateSavedInstanceStateRestore()
        val topAfter =
            ui
                .onNodeWithTag("welcome-local")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        assertTrue("Restore hijacked scroll: $topBefore -> $topAfter", abs(topAfter.top - topBefore.top) <= 2f)
        ui.onNodeWithTag("first-launch-all-permissions-details").assertExists()

        // Returning from AboutHermes while scrolled past details must not hijack scroll back up.
        ui.onNodeWithText("关于 Hermes").performScrollTo().performClick()
        ui.onNodeWithContentDescription(back).performClick()
        ui.onNodeWithText("关于 Hermes").assertIsDisplayed()
    }
}
