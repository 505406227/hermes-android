package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.LocalHermesReducedMotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test

class GlassTrackDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun matteSegmentedControlSelectsTabsCleanlyWithZeroGlassChrome() {
        var active by mutableStateOf(0)
        val changes = mutableListOf<Int>()
        ui.setContent {
            HermesTheme {
                HermesSegmentedControl(
                    options = listOf("私聊", "群聊", "项目"),
                    selectedIndex = active,
                    onSelect = {
                        active = it
                        changes.add(it)
                    },
                    modifier = Modifier.fillMaxWidth().testTag("matte-segmented"),
                )
            }
        }
        ui.onNodeWithTag("matte-segmented").assertIsDisplayed()
        ui.onNodeWithText("私聊").assertIsSelected()
        ui.onNodeWithText("群聊").performClick()
        ui.onNodeWithText("群聊").assertIsSelected()
        ui.onNodeWithText("项目").performClick()
        ui.onNodeWithText("项目").assertIsSelected()
        assertEquals(listOf(1, 2), changes)
    }

    @Test
    fun upperStripSelectsUnderReducedMotion() {
        var active by mutableStateOf(0)
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(LocalHermesReducedMotion provides true) {
                    HermesSegmentedControl(
                        listOf("私聊", "群聊"),
                        active,
                        { active = it },
                        Modifier.fillMaxWidth().testTag("test-strip"),
                    )
                }
            }
        }
        ui.onNodeWithText("群聊").performClick()
        ui.onNodeWithText("群聊").assertIsSelected()
    }

    @Test
    fun theIconItselfMovesAndTheCornersStayClear() {
        var wave by mutableStateOf(false)
        ui.mainClock.autoAdvance = false
        ui.setContent {
            HermesTheme {
                Column {
                    CopyMessageButton("试验文本", modifier = Modifier.testTag("copy"))
                    HermesIconButton(
                        AppIconName.Speaker,
                        "声音",
                        { wave = !wave },
                        modifier = Modifier.testTag("voice"),
                        selected = wave,
                    )
                }
            }
        }
        try {
            ui.mainClock.advanceTimeBy(48)
            for (tag in listOf("copy", "voice")) {
                val node = ui.onNodeWithTag(tag)
                val before = node.captureToImage().asAndroidBitmap()
                node.performClick()
                ui.mainClock.advanceTimeBy(230)
                val active = node.captureToImage().asAndroidBitmap()
                assertFalse("$tag unchanged", before.sameAs(active))
                assertEquals(before.getPixel(before.width / 2, 5), active.getPixel(active.width / 2, 5))
                if (tag == "voice") {
                    ui.mainClock.advanceTimeBy(231)
                    assertFalse(active.sameAs(node.captureToImage().asAndroidBitmap()))
                }
            }
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }
}
