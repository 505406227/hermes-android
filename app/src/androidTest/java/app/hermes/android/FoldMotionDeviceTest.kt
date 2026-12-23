package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.LocalHermesReducedMotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class FoldMotionDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun sharedFoldAndLensTrackPartialDragsAndReducedMotionStopsAmbientChanges() {
        var drag by mutableFloatStateOf(0f)
        var reduce by mutableStateOf(false)
        var group by mutableStateOf(false)
        ui.mainClock.autoAdvance = false
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window)) {
                CompositionLocalProvider(LocalHermesReducedMotion provides reduce) {
                    Column(Modifier.fillMaxWidth().testTag("fold").foldedHeader({ drag })) {
                        Text("对话")
                        HermesSegmentedControl(
                            options = listOf("最近", "群聊"),
                            selectedIndex = if (group) 1 else 0,
                            onSelect = { group = it == 1 },
                            position = { drag },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
        ui.mainClock.advanceTimeBy(64)
        val fold = ui.onNodeWithTag("fold")
        val lens = ui.onNodeWithTag("hermes-segmented-indicator", useUnmergedTree = true)

        fun x() =
            lens
                .fetchSemanticsNode()
                .boundsInRoot.center.x
        ui.onNodeWithContentDescription("筛选私聊").assertDoesNotExist()
        try {
            ui.mainClock.advanceTimeBy(700)
            val start = x()
            val initial = fold.captureToImage().asAndroidBitmap()
            ui.mainClock.advanceTimeBy(1800)
            assertFalse("idle facets did not move", initial.sameAs(fold.captureToImage().asAndroidBitmap()))
            ui.runOnUiThread { drag = .5f }
            ui.mainClock.advanceTimeBy(32)
            val mid = x()
            ui.runOnUiThread { drag = .2f }
            ui.mainClock.advanceTimeBy(32)
            assertTrue("indicator not tracking $start $mid ${x()}", x() in (start + 1)..(mid - 1))
            ui.runOnUiThread {
                drag = 1f
                group = true
            }
            ui.mainClock.advanceTimeBy(350)
            val end = x()
            assertTrue(end > mid)
            assertEquals((start + end) / 2f, mid, 2f)
            ui.runOnUiThread { reduce = true }
            ui.mainClock.advanceTimeBy(400)
            val still = fold.captureToImage().asAndroidBitmap()
            ui.runOnUiThread { drag = .36f }
            ui.mainClock.advanceTimeBy(1400)
            assertEquals(end, x(), 1f)
            assertTrue(still.sameAs(fold.captureToImage().asAndroidBitmap()))
            ui.onNodeWithText("群聊").assertIsSelected()
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }
}
