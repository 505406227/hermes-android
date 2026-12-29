package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SecretInputMaskingDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private fun assertMasked(
        field: SemanticsNodeInteraction,
        plaintext: String,
    ) {
        field.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        val masked = field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertEquals("\u2022".repeat(plaintext.length), masked)
        assertFalse(masked.contains(plaintext))
        assertFalse(masked.contains("SYNPASS"))
        assertFalse(masked.contains("9876"))
        assertFalse(masked.contains('\r'))
        assertFalse(masked.contains('\n'))
    }

    @Test
    fun localKeyMasksClipboardPasteBlocksCopyCutAndResetsOnLeave() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val clipboard =
            requireNotNull(instrumentation.targetContext.getSystemService(ClipboardManager::class.java))
        val plaintext = "SYNPASS9876"
        val multilinePaste = "SYNPASS\r\n9876"
        val sentinel = "SENTINEL_CLIP"
        var showPreview by mutableStateOf(true)
        try {
            ui.setContent {
                HermesTheme {
                    if (showPreview) {
                        PhoneLocalSetupPreview()
                    }
                }
            }
            val field = ui.onNodeWithTag("local-key")
            field.performScrollTo().assertIsDisplayed().performClick()
            field.assertIsFocused()

            fun pressChord(key: Key) {
                field.performKeyInput {
                    keyDown(Key.CtrlLeft)
                    keyDown(key)
                    keyUp(key)
                    keyUp(Key.CtrlLeft)
                }
            }

            fun pressKey(key: Key) {
                field.performKeyInput {
                    keyDown(key)
                    keyUp(key)
                }
            }

            fun readClipboard(): String? {
                val clip = clipboard.primaryClip ?: return null
                return if (clip.itemCount > 0) clip.getItemAt(0).text?.toString() else null
            }

            ui.runOnIdle {
                clipboard.setPrimaryClip(ClipData.newPlainText("synthetic", multilinePaste))
            }
            pressChord(Key.V)
            ui.waitUntil(5_000L) {
                val node = ui.onAllNodesWithTag("local-key").fetchSemanticsNodes().singleOrNull()
                node != null &&
                    node.config.contains(SemanticsProperties.EditableText) &&
                    node.config[SemanticsProperties.EditableText].text.isNotEmpty()
            }
            assertMasked(field, plaintext)

            ui.runOnIdle {
                clipboard.setPrimaryClip(ClipData.newPlainText("sentinel", sentinel))
            }
            pressChord(Key.A)
            pressChord(Key.C)
            ui.waitForIdle()
            ui.runOnIdle { assertEquals(sentinel, readClipboard()) }
            assertMasked(field, plaintext)

            pressChord(Key.A)
            pressChord(Key.X)
            ui.waitForIdle()
            ui.runOnIdle { assertEquals(sentinel, readClipboard()) }
            assertMasked(field, plaintext)

            pressChord(Key.A)
            pressKey(Key.Copy)
            ui.waitForIdle()
            ui.runOnIdle { assertEquals(sentinel, readClipboard()) }
            assertMasked(field, plaintext)

            pressChord(Key.A)
            pressKey(Key.Cut)
            ui.waitForIdle()
            ui.runOnIdle { assertEquals(sentinel, readClipboard()) }
            assertMasked(field, plaintext)

            ui.runOnIdle { showPreview = false }
            ui.waitForIdle()
            ui.onAllNodesWithTag("local-key").assertCountEquals(0)

            ui.runOnIdle { showPreview = true }
            ui.waitForIdle()
            val reopened = ui.onNodeWithTag("local-key").performScrollTo().assertIsDisplayed()
            reopened.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
            assertEquals("", reopened.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        } finally {
            runCatching {
                instrumentation.runOnMainSync { clipboard.clearPrimaryClip() }
            }
        }
    }
}
