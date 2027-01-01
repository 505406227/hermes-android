package app.hermes.android

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class UsageSettingsDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun rapidPeriodSwitchAndTheTwoBackButtonsDoNotLeaveSettings() {
        lateinit var dispatcher: OnBackPressedDispatcher
        var exits = 0
        var shown by mutableStateOf(true)
        var days by mutableIntStateOf(30)
        var ready by mutableStateOf(false)
        ui.setContent {
            HermesTheme {
                dispatcher = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
                BackHandler { exits++ }
                if (!shown) {
                    Text("设置首页")
                } else {
                    AnalyticsScreen(
                        AnalyticsDashboardSnapshot(days, days * 10L, confirmed = ready, loading = !ready),
                        onSelectPeriodDays = { days = it },
                        onBack = { shown = false },
                    )
                }
            }
        }
        ui.onNodeWithText("300").assertDoesNotExist()
        ui.onNodeWithText("这段时间还没有用量记录").assertDoesNotExist()
        ui.onNodeWithText("近 7 天").performClick()
        ui.runOnIdle { ready = true }
        ui.onNodeWithText("70").assertIsDisplayed()
        ui.onNodeWithText("近 90 天").performClick()
        ui.onNodeWithText("900").assertIsDisplayed()
        ui.onNodeWithText("近 30 天").performClick()
        ui.onNodeWithText("300").assertIsDisplayed()
        ui.runOnIdle { dispatcher.onBackPressed() }
        ui.onNodeWithText("设置首页").assertIsDisplayed()
        ui.runOnIdle { shown = true }
        val backLabel =
            InstrumentationRegistry
                .getInstrumentation()
                .targetContext
                .forHermesLocale(HermesLocale.ZH_CN)
                .getString(R.string.parity_top_back)
        ui.onNodeWithContentDescription(backLabel).performClick()
        ui.onNodeWithText("设置首页").assertIsDisplayed()
        assertEquals(0, exits)
    }
}
