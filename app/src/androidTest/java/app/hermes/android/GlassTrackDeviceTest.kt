package app.hermes.android

import android.graphics.RuntimeShader
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.LocalHermesReducedMotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class GlassTrackDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun draggingBothWaysDoesNotNavigateUntilReleaseAndTapsCanInterrupt() {
        RuntimeShader(LensSource)
        var tab by mutableStateOf(HomeTab.Conversations)
        val changes = mutableListOf<HomeTab>()
        ui.mainClock.autoAdvance = false
        ui.setContent {
            HermesTheme {
                HomeNavigationBar(tab, {
                    tab = it
                    changes.add(it)
                }, motion = rememberSlidingMotion(tab.ordinal))
            }
        }
        try {
            ui.mainClock.advanceTimeBy(100)
            val rail = ui.onNodeWithTag("home-navigation")
            val thumb = ui.onNodeWithTag("home-indicator", useUnmergedTree = true)

            fun x() =
                thumb
                    .fetchSemanticsNode()
                    .boundsInRoot.center.x
            val first = x()
            rail.performTouchInput {
                down(Offset(width * .18f, centerY))
                moveTo(Offset(width * .60f, centerY), 200)
            }
            ui.mainClock.advanceTimeBy(32)
            val forward = x()
            rail.performTouchInput { moveTo(Offset(width * .38f, centerY), 170) }
            ui.mainClock.advanceTimeBy(32)
            assertTrue("drag must follow the finger in reverse", x() in first + 1f..forward - 1f)
            assertTrue(changes.isEmpty())
            rail.performTouchInput {
                moveTo(Offset(width * .83f, centerY), 150)
                up()
            }
            ui.mainClock.advanceTimeBy(570)
            assertEquals(listOf(HomeTab.Management), changes)
            val last = x()
            ui.onNodeWithTag("home-Conversations").performClick()
            ui.mainClock.advanceTimeBy(96)
            val midway = x()
            assertTrue("no jump: $first $midway $last", midway in first + 1f..last - 1f)
            ui.onNodeWithTag("home-Activity").performClick()
            ui.mainClock.advanceTimeBy(560)
            assertEquals(first + (last - first) / 3f, x(), 2f)
            ui.onNodeWithTag("home-Activity").assertIsSelected()
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    @Test
    fun upperStripDragsAndReducedMotionKeepsTheInteraction() {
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
        ui.onNodeWithTag("test-strip").performTouchInput {
            down(Offset(width * .25f, centerY))
            moveTo(Offset(width * .79f, centerY), 220)
            up()
        }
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
