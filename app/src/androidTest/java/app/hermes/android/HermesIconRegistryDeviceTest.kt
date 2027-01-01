package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.ensureMinimumContrast
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

class HermesIconRegistryDeviceTest {
    @get:Rule val ui = createComposeRule()
    private val app = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun everyRegisteredIconResolvesAndPaintsInCompose() {
        val icons = HermesIcon.entries
        assertEquals(80, icons.size)
        for (icon in icons) {
            val expected = if (icon == HermesIcon.HermesForeground) "hermes_foreground" else icon.drawableName
            assertEquals(icon.name, expected, app.resources.getResourceEntryName(icon.drawableRes))
        }
        ui.setContent {
            HermesTheme {
                Column {
                    for (group in icons.chunked(10)) {
                        Row {
                            for (icon in group) {
                                HermesIconGlyph(icon, contentDescription = icon.prototypeKey, size = 20.dp)
                            }
                        }
                    }
                }
            }
        }
        icons.forEach { ui.onNodeWithContentDescription(it.prototypeKey).assertIsDisplayed() }
    }

    @Test
    fun firstEmptyChatFrameShowsTheBrandInsideItsMargins() {
        val state = ChatState()
        val intake = AttachmentIntake(state, ComposerAttachmentStore(app)) { _, _ -> false }
        val actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        var ink = Color.Unspecified
        ui.setContent {
            HermesTheme {
                val colors = HermesDesign.colors
                SideEffect { ink = ensureMinimumContrast(colors.primary, colors.surfaceContainerLow) }
                ChatScreen(
                    p = LocalPalette.current,
                    session = state.composer,
                    access = ChatSessionAccess(),
                    history =
                        ChatHistoryPaging(
                            loadScope = rememberCoroutineScope(),
                            loadPage = { _, _ -> null },
                            onRetryHistory = {},
                        ),
                    turns =
                        ChatTurnActions(
                            onSend = { error("Empty state must not send") },
                            onStop = {},
                            onRetry = {},
                            onSettled = {},
                            onTogglePart = { _, _ -> },
                            onApproval = { _, _, _ -> },
                            onClarify = { _, _, _ -> },
                        ),
                    composer =
                        ChatComposerSlice(
                            queue = ComposerQueue(),
                            queueActions = actions,
                            attachmentIntake = intake,
                            onSendDroppedPhoto = { _, _ -> false },
                        ),
                )
            }
        }
        val pixels =
            ui
                .onNodeWithTag("hermes-empty-state-art")
                .assertIsDisplayed()
                .captureToImage()
                .toPixelMap()
        val margin = minOf(pixels.width, pixels.height) / 24
        var painted = 0
        for (y in 0 until pixels.height) {
            for (x in 0 until pixels.width) {
                val c = pixels[x, y]
                if (abs(c.red - ink.red) < .02f && abs(c.green - ink.green) < .02f && abs(c.blue - ink.blue) < .02f) {
                    painted++
                    assertTrue(x in margin until pixels.width - margin && y in margin until pixels.height - margin)
                }
            }
        }
        assertTrue("Brand foreground is missing", painted > pixels.width * pixels.height / 20)
    }
}
