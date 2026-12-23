package app.hermes.android

import android.os.SystemClock
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class LocationDialDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun changeWindowAndRefresh() {
        val minutes = mutableIntStateOf(5)
        var count = 0
        val place =
            PhonePlace(
                PhoneLocationPrecision.APPROXIMATE,
                "",
                "上海市 · 14:30:00",
                SystemClock.elapsedRealtimeNanos() - 180_000_000_000L,
            )
        ui.setContent {
            HermesTheme {
                ProfileSettingsLayout("系统提示词", {}) {
                    SettingsControlSection("每轮上下文") {
                        LocationDial(minutes.intValue, place, false, "", { count++ }) { minutes.intValue = it }
                    }
                }
            }
        }
        ui.onNodeWithText("最多沿用 5 分钟").assertIsDisplayed()
        ui.onNodeWithContentDescription("位置有效期").performTouchInput { swipe(center, centerRight) }
        ui.onNodeWithText("最多沿用 9 分钟").assertIsDisplayed()
        // Material adds 10 dp to the semantic bounds on each side of this 18 dp thumb.
        // On a 360 dp display, 97% of that expanded width starts outside the draggable track.
        ui.onNodeWithContentDescription("位置有效期").performTouchInput {
            val inset = 10.dp.toPx() + 9.dp.toPx()
            swipe(center.copy(x = width - inset), center.copy(x = inset))
        }
        ui.runOnIdle { assertEquals(0, minutes.intValue) }
        ui.onNodeWithText("每次重新定位").assertIsDisplayed()
        ui.onNodeWithContentDescription("刷新位置").performClick()
        ui.runOnIdle { assertEquals(1, count) }
    }
}
