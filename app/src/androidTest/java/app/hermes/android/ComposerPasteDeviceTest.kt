package app.hermes.android

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class ComposerPasteDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun longPasteAppearsAsARealFileCanBeReopenedAndExpandedOnce() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "paste-" + UUID.randomUUID()
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val drafts = ComposerDraftStore(prefs)
        val state = ChatState(drafts).apply { logged = true }
        val session = state.composer
        val files = ComposerAttachmentStore(context)
        val intake = AttachmentIntake(state, files) { target, imported -> target.addDraftAttachments(imported) }
        val body = (1..25).joinToString("\n") { "片段 $it" }
        var created: ComposerAttachment? = null
        try {
            ui.setContent {
                HermesTheme {
                    Column {
                        AttachmentTray(LocalPalette.current, session, intake) { _, _ -> error("Unexpected image") }
                    }
                }
            }
            ui.runOnIdle {
                session.input = "核对"
                assertTrue(intake.paste(session) { SmartPastePolicy.classifyClipboardEntries(emptyList(), body) })
            }
            ui.waitUntil(8_000L) { session.draftAttachments.size == 1 && !intake.isImporting(session) }
            ui.runOnIdle {
                created = session.draftAttachments.single()
                val file = requireNotNull(created)
                assertTrue(file.isClipboardText)
                assertEquals("file.attach", attachmentUploadMethod(file))
                assertEquals(body, files.read(file).decodeToString())
                val restored = SessionState("other").apply { bindDraft(drafts, session.composerSlot) }
                assertEquals(listOf(file), restored.draftAttachments)
                assertEquals("核对", restored.input)
                assertTrue(session.live == null && session.queue.entries.isEmpty())
            }
            ui.onNodeWithText("粘贴的长文").performClick()
            ui.waitUntil(5_000L) {
                ui
                    .onAllNodes(
                        androidx.compose.ui.test
                            .hasText("查看全文"),
                    ).fetchSemanticsNodes()
                    .isNotEmpty()
            }
            ui.onNodeWithText("查看全文").performScrollTo().performClick()
            ui.onNodeWithText("收起").assertIsDisplayed().performClick()
            ui.onNodeWithText("展开为正文").performClick()
            ui.runOnIdle {
                assertTrue(session.draftAttachments.isEmpty())
                assertEquals("核对\n\n$body", session.input)
                assertEquals(session.input, drafts.read(session.composerSlot))
                assertTrue(drafts.readAttachments(session.composerSlot).isEmpty())
            }
        } finally {
            (created ?: session.draftAttachments.singleOrNull())?.let(files::discard)
            state.dispose()
            context.deleteSharedPreferences(name)
        }
    }
}
