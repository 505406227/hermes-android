package app.hermes.android

import android.Manifest
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** API 34 instrumentation tests for the installation-wide first-launch entry (#1260). */
@RunWith(AndroidJUnit4::class)
class FirstLaunchInstallDeviceTest {
    @get:Rule val ui = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefsName = "first_launch_install_test_${UUID.randomUUID()}"
    private val routes = MutableStateFlow(NetworkEnvironment(kind = RouteKind.WIFI, validated = true))
    private val services = ServiceAvailability(routes = routes)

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

    private class FakePermissionHarness(
        private val runtimeResponses: Map<String, Boolean>,
        private val healthAvailability: HealthConnectAvailability = HealthConnectAvailability.Available,
        private val healthGrantCount: Int = 0,
        private val specialReturnStatuses: Map<SystemPermissionDestination, SystemPermissionStatus> = emptyMap(),
    ) : FirstLaunchPermissionHarness {
        val runtimeCalls = mutableListOf<List<String>>()
        val healthCalls = mutableListOf<Set<String>>()
        val specialCalls = mutableListOf<SystemPermissionDestination>()
        private val grantedRuntime = mutableMapOf<String, Boolean>()
        private val grantedHealth = mutableSetOf<String>()
        private val specialStatuses = mutableMapOf<SystemPermissionDestination, SystemPermissionStatus>()

        override fun readSnapshot(
            context: Context,
            capabilities: List<FirstLaunchSelectableCapability>,
        ): FirstLaunchPermissionSnapshot =
            FirstLaunchPermissionSnapshot(
                runtimeGranted = grantedRuntime.toMap(),
                specialStatuses = specialStatuses.toMap(),
                healthAvailability = healthAvailability,
                healthGranted = grantedHealth.toSet(),
                healthLoaded = true,
            )

        override fun launchRuntimeBatch(
            permissions: List<String>,
            onResult: (Map<String, Boolean>) -> Unit,
        ) {
            runtimeCalls += permissions
            val response = permissions.associateWith { runtimeResponses[it] == true }
            grantedRuntime.putAll(response)
            onResult(response)
        }

        override fun launchHealthConnect(
            permissions: Set<String>,
            onResult: (Set<String>) -> Unit,
        ) {
            healthCalls += permissions
            val granted = permissions.take(healthGrantCount).toSet()
            grantedHealth.addAll(granted)
            onResult(granted)
        }

        override fun launchSpecialSetting(
            request: SystemPermissionRequest,
            onReturn: (SystemPermissionStatus) -> Unit,
        ) {
            specialCalls += request.destination
            val status = specialReturnStatuses[request.destination] ?: SystemPermissionStatus.DENIED
            specialStatuses[request.destination] = status
            onReturn(status)
        }
    }

    @Test
    fun freshInstallRunsSequentialQueueWithPartialDeniesAndStillEntersApp() {
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val intro = ProjectIntroduction(prefs, upgraded = false)
        val harness =
            FakePermissionHarness(
                runtimeResponses =
                    mapOf(
                        Manifest.permission.POST_NOTIFICATIONS to true,
                        Manifest.permission.RECORD_AUDIO to false,
                        Manifest.permission.READ_MEDIA_IMAGES to false,
                        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED to true,
                    ),
                healthAvailability = HealthConnectAvailability.Available,
                healthGrantCount = 3,
                specialReturnStatuses =
                    mapOf(
                        SystemPermissionDestination.OVERLAY to SystemPermissionStatus.GRANTED,
                        SystemPermissionDestination.EXACT_ALARM to SystemPermissionStatus.DENIED,
                        SystemPermissionDestination.ALL_FILES_ACCESS to SystemPermissionStatus.DENIED,
                        SystemPermissionDestination.ACCESSIBILITY to SystemPermissionStatus.DENIED,
                    ),
            )
        val choices = mutableListOf<Boolean>()

        ui.setContent {
            HermesTheme(darkTheme = false) {
                ProjectWelcome(
                    sharedCount = 0,
                    onContinue = { local ->
                        intro.finish()
                        choices += local
                    },
                    links = testLinks(),
                    introduction = intro,
                    permissionHarness = harness,
                )
            }
        }

        // Default surface keeps full details (install-time perms / internal counters) collapsed.
        ui.onNodeWithTag("first-launch-all-permissions-disclosure").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("first-launch-all-permissions-details").assertDoesNotExist()
        ui.onNodeWithText("安装时自动授予（9）").assertDoesNotExist()

        // Expand disclosure and verify details appear on demand.
        ui.onNodeWithTag("first-launch-all-permissions-disclosure").performClick()
        ui.onNodeWithTag("first-launch-all-permissions-details").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("first-launch-all-permissions-disclosure").performClick()

        // Select all selectable capabilities and run the single sequential queue.
        ui.onNodeWithTag("first-launch-select-all").performScrollTo().performClick()
        ui
            .onNodeWithTag("first-launch-start-queue")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()

        ui.runOnIdle {
            assertEquals(1, harness.runtimeCalls.size)
            assertEquals(1, harness.healthCalls.size)
            assertTrue(SystemPermissionDestination.OVERLAY in harness.specialCalls)
            assertTrue(SystemPermissionDestination.ACCESSIBILITY in harness.specialCalls)
            assertTrue(intro.permissionsSetupDone)
            assertTrue(intro.pending)
        }

        ui.onNodeWithTag("first-launch-queue-summary").performScrollTo().assertIsDisplayed()

        // Partial denials must NOT block entering local or remote setup.
        ui.onNodeWithTag("welcome-local").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(listOf(true), choices)
            assertFalse(intro.pending)
        }

        // Recreating ProjectIntroduction (simulating restart or account switch) never re-pops.
        val afterRestart = ProjectIntroduction(prefs, upgraded = false)
        assertFalse(afterRestart.pending)
        assertTrue(afterRestart.permissionsSetupDone)
        assertTrue(FirstLaunchSelectableCapability.OVERLAY.id in afterRestart.attemptedPermissionIds)
        assertTrue(FirstLaunchSelectableCapability.MICROPHONE.id in afterRestart.attemptedPermissionIds)
    }

    @Test
    fun skipAndStateRestorationPersistWithoutReprompting() {
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val intro = ProjectIntroduction(prefs, upgraded = false)
        val restorationTester = StateRestorationTester(ui)
        val choices = mutableListOf<Boolean>()

        restorationTester.setContent {
            HermesTheme(darkTheme = false) {
                ProjectWelcome(
                    sharedCount = 0,
                    onContinue = { local ->
                        intro.finish()
                        choices += local
                    },
                    links = testLinks(),
                    introduction = intro,
                )
            }
        }

        ui.onNodeWithTag("first-launch-cap-notifications").performScrollTo().performClick()
        restorationTester.emulateSavedInstanceStateRestore()
        ui.onNodeWithTag("first-launch-skip-permissions").performScrollTo().performClick()

        ui.runOnIdle {
            assertTrue(intro.permissionsSetupDone)
            assertTrue(intro.permissionsSkipped)
        }

        // Choosing remote enters immediately and persists installation-wide.
        ui.onNodeWithTag("welcome-remote").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(listOf(false), choices)
            assertFalse(intro.pending)
        }

        val reopened = ProjectIntroduction(prefs, upgraded = false)
        assertFalse(reopened.pending)
        assertTrue(reopened.permissionsSetupDone)
        assertTrue(reopened.permissionsSkipped)
    }

    @Test
    fun upgradedInstallStaysExemptAndLeavesPreferencesClean() {
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val upgraded = ProjectIntroduction(prefs, upgraded = true)
        assertFalse(upgraded.pending)
        assertTrue(upgraded.permissionsSetupDone)
        assertTrue(prefs.all.isEmpty())
    }

    /**
     * Simulates mid-queue recreation while waiting inside an OS settings page using a fake harness
     * (distinct from real OS permission/settings dialogs).
     */
    @Test
    fun midQueueRecreationInSpecialSettingResumesRemainingAndNeverRepromptsDenied() {
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val firstIntro = ProjectIntroduction(prefs, upgraded = false)
        var recreatedIntro: ProjectIntroduction? = null
        var generation by mutableIntStateOf(0)

        val preKillHarness =
            object : FirstLaunchPermissionHarness {
                val runtimeCalls = mutableListOf<List<String>>()
                val specialCalls = mutableListOf<SystemPermissionDestination>()
                private val runtimeState = mutableMapOf<String, Boolean>()

                override fun readSnapshot(
                    context: Context,
                    capabilities: List<FirstLaunchSelectableCapability>,
                ): FirstLaunchPermissionSnapshot =
                    FirstLaunchPermissionSnapshot(
                        runtimeGranted = runtimeState.toMap(),
                        healthAvailability = HealthConnectAvailability.Unavailable,
                        healthLoaded = true,
                    )

                override fun launchRuntimeBatch(
                    permissions: List<String>,
                    onResult: (Map<String, Boolean>) -> Unit,
                ) {
                    runtimeCalls += permissions
                    val response =
                        permissions.associateWith { perm ->
                            perm == Manifest.permission.POST_NOTIFICATIONS
                        }
                    runtimeState.putAll(response)
                    onResult(response)
                }

                override fun launchHealthConnect(
                    permissions: Set<String>,
                    onResult: (Set<String>) -> Unit,
                ) = onResult(emptySet())

                override fun launchSpecialSetting(
                    request: SystemPermissionRequest,
                    onReturn: (SystemPermissionStatus) -> Unit,
                ) {
                    // Hold callback to simulate OS killing process while user is inside OVERLAY settings.
                    specialCalls += request.destination
                }
            }

        val postKillHarness =
            object : FirstLaunchPermissionHarness {
                val runtimeCalls = mutableListOf<List<String>>()
                val specialCalls = mutableListOf<SystemPermissionDestination>()
                private val specialStatuses = mutableMapOf<SystemPermissionDestination, SystemPermissionStatus>()

                override fun readSnapshot(
                    context: Context,
                    capabilities: List<FirstLaunchSelectableCapability>,
                ): FirstLaunchPermissionSnapshot =
                    FirstLaunchPermissionSnapshot(
                        runtimeGranted =
                            mapOf(
                                Manifest.permission.POST_NOTIFICATIONS to true,
                                Manifest.permission.RECORD_AUDIO to false,
                            ),
                        specialStatuses = specialStatuses.toMap(),
                        healthAvailability = HealthConnectAvailability.Unavailable,
                        healthLoaded = true,
                    )

                override fun launchRuntimeBatch(
                    permissions: List<String>,
                    onResult: (Map<String, Boolean>) -> Unit,
                ) {
                    runtimeCalls += permissions
                    onResult(emptyMap())
                }

                override fun launchHealthConnect(
                    permissions: Set<String>,
                    onResult: (Set<String>) -> Unit,
                ) = onResult(emptySet())

                override fun launchSpecialSetting(
                    request: SystemPermissionRequest,
                    onReturn: (SystemPermissionStatus) -> Unit,
                ) {
                    specialCalls += request.destination
                    val status =
                        if (request.destination == SystemPermissionDestination.EXACT_ALARM) {
                            SystemPermissionStatus.GRANTED
                        } else {
                            SystemPermissionStatus.DENIED
                        }
                    specialStatuses[request.destination] = status
                    onReturn(status)
                }
            }

        ui.setContent {
            HermesTheme(darkTheme = false) {
                val activeGeneration = generation
                key(activeGeneration) {
                    val activeIntro = if (activeGeneration == 0) firstIntro else requireNotNull(recreatedIntro)
                    val activeHarness = if (activeGeneration == 0) preKillHarness else postKillHarness
                    ProjectWelcome(
                        sharedCount = 0,
                        onContinue = { activeIntro.finish() },
                        links = testLinks(),
                        introduction = activeIntro,
                        permissionHarness = activeHarness,
                    )
                }
            }
        }

        ui.onNodeWithTag("first-launch-cap-notifications").performScrollTo().performClick()
        ui.onNodeWithTag("first-launch-cap-microphone").performScrollTo().performClick()
        ui.onNodeWithTag("first-launch-cap-special_overlay").performScrollTo().performClick()
        ui.onNodeWithTag("first-launch-cap-special_exact_alarm").performScrollTo().performClick()
        ui.onNodeWithTag("first-launch-cap-special_accessibility").performScrollTo().performClick()
        ui
            .onNodeWithTag("first-launch-start-queue")
            .performScrollTo()
            .performClick()

        ui.runOnIdle {
            assertEquals(1, preKillHarness.runtimeCalls.size)
            assertEquals(listOf(SystemPermissionDestination.OVERLAY), preKillHarness.specialCalls)
            assertTrue(firstIntro.queueActive)
            assertEquals(
                FirstLaunchSelectableCapability.OVERLAY.id,
                firstIntro.persistedQueueState.currentStepId,
            )
        }

        // Simulate full process/Activity recreation from persisted SharedPreferences.
        recreatedIntro = ProjectIntroduction(prefs, upgraded = false)
        ui.runOnIdle { generation = 1 }

        ui.runOnIdle {
            assertTrue(postKillHarness.runtimeCalls.isEmpty())
            assertFalse(SystemPermissionDestination.OVERLAY in postKillHarness.specialCalls)
            assertEquals(
                listOf(
                    SystemPermissionDestination.EXACT_ALARM,
                    SystemPermissionDestination.ACCESSIBILITY,
                ),
                postKillHarness.specialCalls,
            )
            val after = requireNotNull(recreatedIntro)
            assertFalse(after.queueActive)
            assertTrue(after.permissionsSetupDone)
            assertTrue(FirstLaunchSelectableCapability.MICROPHONE.id in after.attemptedPermissionIds)
            assertTrue(FirstLaunchSelectableCapability.OVERLAY.id in after.attemptedPermissionIds)
            assertTrue(FirstLaunchSelectableCapability.ACCESSIBILITY.id in after.attemptedPermissionIds)
        }
    }

    /** Harness-simulated mid-queue skip: verifies skipping stops remaining prompts even after recreation. */
    @Test
    fun skippingMidQueueStopsRemainingPromptsAcrossRecreation() {
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val firstIntro = ProjectIntroduction(prefs, upgraded = false)
        var afterSkipIntro: ProjectIntroduction? = null
        var generation by mutableIntStateOf(0)

        val holdingHarness =
            object : FirstLaunchPermissionHarness {
                val specialCalls = mutableListOf<SystemPermissionDestination>()

                override fun readSnapshot(
                    context: Context,
                    capabilities: List<FirstLaunchSelectableCapability>,
                ): FirstLaunchPermissionSnapshot =
                    FirstLaunchPermissionSnapshot(
                        healthAvailability = HealthConnectAvailability.Unavailable,
                        healthLoaded = true,
                    )

                override fun launchRuntimeBatch(
                    permissions: List<String>,
                    onResult: (Map<String, Boolean>) -> Unit,
                ) = onResult(emptyMap())

                override fun launchHealthConnect(
                    permissions: Set<String>,
                    onResult: (Set<String>) -> Unit,
                ) = onResult(emptySet())

                override fun launchSpecialSetting(
                    request: SystemPermissionRequest,
                    onReturn: (SystemPermissionStatus) -> Unit,
                ) {
                    // Hold inside OVERLAY so user can tap "稍后再说" mid-queue.
                    specialCalls += request.destination
                }
            }

        val postSkipHarness =
            object : FirstLaunchPermissionHarness {
                val specialCalls = mutableListOf<SystemPermissionDestination>()

                override fun readSnapshot(
                    context: Context,
                    capabilities: List<FirstLaunchSelectableCapability>,
                ): FirstLaunchPermissionSnapshot =
                    FirstLaunchPermissionSnapshot(
                        healthAvailability = HealthConnectAvailability.Unavailable,
                        healthLoaded = true,
                    )

                override fun launchRuntimeBatch(
                    permissions: List<String>,
                    onResult: (Map<String, Boolean>) -> Unit,
                ) = onResult(emptyMap())

                override fun launchHealthConnect(
                    permissions: Set<String>,
                    onResult: (Set<String>) -> Unit,
                ) = onResult(emptySet())

                override fun launchSpecialSetting(
                    request: SystemPermissionRequest,
                    onReturn: (SystemPermissionStatus) -> Unit,
                ) {
                    specialCalls += request.destination
                    onReturn(SystemPermissionStatus.DENIED)
                }
            }

        ui.setContent {
            HermesTheme(darkTheme = false) {
                val activeGeneration = generation
                key(activeGeneration) {
                    val activeIntro = if (activeGeneration == 0) firstIntro else requireNotNull(afterSkipIntro)
                    val activeHarness = if (activeGeneration == 0) holdingHarness else postSkipHarness
                    ProjectWelcome(
                        sharedCount = 0,
                        onContinue = { activeIntro.finish() },
                        links = testLinks(),
                        introduction = activeIntro,
                        permissionHarness = activeHarness,
                    )
                }
            }
        }

        ui.onNodeWithTag("first-launch-cap-special_overlay").performScrollTo().performClick()
        ui.onNodeWithTag("first-launch-cap-special_exact_alarm").performScrollTo().performClick()
        ui
            .onNodeWithTag("first-launch-start-queue")
            .performScrollTo()
            .performClick()

        ui.runOnIdle {
            assertEquals(listOf(SystemPermissionDestination.OVERLAY), holdingHarness.specialCalls)
            assertTrue(firstIntro.queueActive)
        }

        ui.onNodeWithTag("first-launch-queue-skip-all").performScrollTo().performClick()

        ui.runOnIdle {
            assertFalse(firstIntro.queueActive)
            assertTrue(firstIntro.permissionsSetupDone)
            assertTrue(firstIntro.permissionsSkipped)
        }

        afterSkipIntro = ProjectIntroduction(prefs, upgraded = false)
        ui.runOnIdle { generation = 1 }

        ui.runOnIdle {
            assertTrue(postSkipHarness.specialCalls.isEmpty())
            assertFalse(requireNotNull(afterSkipIntro).queueActive)
            assertTrue(requireNotNull(afterSkipIntro).permissionsSetupDone)
        }
    }
}
