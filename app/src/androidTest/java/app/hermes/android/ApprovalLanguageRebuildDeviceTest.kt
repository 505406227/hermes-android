package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.retain.LocalRetainedValuesStore
import androidx.compose.runtime.retain.ManagedRetainedValuesStore
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.hermes.android.designsystem.HermesTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifies #1776 with real ManagedRetainedValuesStore, recreated parent key(workspaceParent)
 * mirroring MainActivity:442 key(current), and real ApprovalCard onSubmitWithInclude:
 * 1) Same-process language rebuild keeps job B (id 23) unchecked and submits only [7].
 * 2) Process-death restore (fresh empty ManagedRetainedValuesStore) defaults unchecked,
 *    disables submit while empty, and allows manual re-checking.
 * 3) Sign-out retires the retained store so a new login starts clean without leaking state.
 */
@RunWith(AndroidJUnit4::class)
class ApprovalLanguageRebuildDeviceTest {
    @get:Rule val ui = createComposeRule()

    private var retainedStore = ManagedRetainedValuesStore()

    @After
    fun tearDown() {
        ui.runOnIdle { retainedStore.dispose() }
    }

    @Test
    fun approvalSubsetSurvivesLanguageRebuildDefaultsEmptyAfterProcessDeathAndClearsOnSignOut() {
        val restoration = StateRestorationTester(ui)
        val jobs =
            listOf(
                ApprovalJobInfo(index = 7, name = "job-a", summary = "run synthetic a"),
                ApprovalJobInfo(index = 23, name = "job-b", summary = "run synthetic b"),
            )
        val part =
            Part.Approval(
                requestId = "req-synth-1776",
                command = "batch",
                description = "run synthetic jobs",
                choices = listOf("once", "deny"),
                jobs = jobs,
            )
        val context =
            ApprovalReviewContext(
                botName = "Synth",
                botProfile = "synth-bot",
                sessionLabel = "S1",
                sessionId = "sid-synth-1",
                accountKey = "acct-synth-1",
                turnId = "turn-synth-1",
            )
        var locale by mutableStateOf(HermesLocale.ZH_CN)
        var signedIn by mutableStateOf(true)
        var workspaceParent by mutableStateOf(Any())
        var storeState by mutableStateOf(retainedStore)
        val scopeKey = "acct-synth-1|1|0"
        var submittedInclude: List<Int>? = null

        restoration.setContent {
            CompositionLocalProvider(LocalRetainedValuesStore provides storeState) {
                HermesTheme {
                    ProvideHermesLocaleLayoutDirection(effectiveLocale = locale) {
                        if (signedIn) {
                            val store = rememberRetainedApprovalJobSelectionStore(scopeKey)
                            CompositionLocalProvider(
                                LocalApprovalReviewContext provides context,
                                LocalApprovalJobSelectionStore provides store,
                            ) {
                                key(workspaceParent) {
                                    Column(Modifier.verticalScroll(rememberScrollState())) {
                                        ApprovalCard(
                                            p = LocalPalette.current,
                                            part = part,
                                            busy = false,
                                            available = true,
                                            onSubmitWithInclude = { _, _, include ->
                                                submittedInclude = include
                                            },
                                            onSubmit = {},
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Initially both jobs are checked; uncheck job B (protocol index 23).
        ui
            .onNodeWithTag("approval-job-7")
            .performScrollTo()
            .assertIsOn()
        ui
            .onNodeWithTag("approval-job-23")
            .performScrollTo()
            .assertIsOn()
            .performClick()
        ui
            .onNodeWithTag("approval-job-7")
            .performScrollTo()
            .assertIsOn()
        ui
            .onNodeWithTag("approval-job-23")
            .performScrollTo()
            .assertIsOff()

        // 1) Same-process language rebuild with brand-new workspace parent (mirrors key(current)).
        ui.runOnIdle {
            storeState.enableRetainingExitedValues()
            locale = HermesLocale.EN
            workspaceParent = Any()
        }
        restoration.emulateSavedInstanceStateRestore()
        ui.runOnIdle { storeState.disableRetainingExitedValues() }
        ui
            .onNodeWithTag("approval-job-7")
            .performScrollTo()
            .assertIsOn()
        ui
            .onNodeWithTag("approval-job-23")
            .performScrollTo()
            .assertIsOff()
        ui
            .onNodeWithText("Allow selected (1)")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        ui.runOnIdle { assertEquals(listOf(7), submittedInclude) }

        // 2) Simulated process death: fresh empty ManagedRetainedValuesStore with retaining disabled.
        submittedInclude = null
        val oldStore = storeState
        ui.runOnIdle {
            retainedStore = ManagedRetainedValuesStore().apply { disableRetainingExitedValues() }
            storeState = retainedStore
            workspaceParent = Any()
        }
        ui.waitForIdle()
        ui.runOnIdle { oldStore.dispose() }
        restoration.emulateSavedInstanceStateRestore()
        ui
            .onNodeWithTag("approval-job-7")
            .performScrollTo()
            .assertIsOff()
        ui
            .onNodeWithTag("approval-job-23")
            .performScrollTo()
            .assertIsOff()
        ui
            .onNodeWithText("Allow selected (0)")
            .performScrollTo()
            .assertIsNotEnabled()
        ui
            .onNodeWithTag("approval-job-7")
            .performScrollTo()
            .performClick()
            .assertIsOn()
        ui
            .onNodeWithTag("approval-job-23")
            .performScrollTo()
            .assertIsOff()
        ui
            .onNodeWithText("Allow selected (1)")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        ui.runOnIdle { assertEquals(listOf(7), submittedInclude) }

        // 3) Sign-out retires retained store and drops the restore marker; re-login with same scopeKey starts clean.
        ui.runOnIdle { signedIn = false }
        ui.waitForIdle()
        ui.runOnIdle {
            workspaceParent = Any()
            signedIn = true
        }
        ui
            .onNodeWithTag("approval-job-7")
            .performScrollTo()
            .assertIsOn()
        ui
            .onNodeWithTag("approval-job-23")
            .performScrollTo()
            .assertIsOn()
    }
}
