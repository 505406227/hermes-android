package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SideDraftSafetyTest {
    private val question = SideDestination.Question
    private val background = SideDestination.Background
    private val photo = ComposerAttachment("photo", "a.png", "image/png", 64L)
    private val draft = SideAttachmentDraft(null, "  /BTW   忙吗", listOf(photo), question)

    @Test fun onlyAnUnchangedEditorWithTheSameGrantCanBeCleared() {
        val direct = draft.copy(files = emptyList())
        assertEquals("忙吗", direct.prompt)
        assertTrue(direct.sameEditor(direct.input, emptyList(), false, 0))
        assertFalse(direct.sameEditor(direct.input.trim(), emptyList(), false, 0))
        assertFalse(direct.sameEditor(direct.input, listOf(photo), false, 0))
        assertFalse(direct.sameEditor(direct.input, emptyList(), true, 0))
        assertFalse(direct.sameEditor(direct.input, emptyList(), false, 1))
    }

    @Test fun unfinishedFormsCanBeEditedButConsentIsNeverSaved() {
        val changed = listOf("", "   ", "  独立说明 ", "超".repeat(4001))
        for (text in changed) {
            val note = SelectedSideFiles(question, text, emptyList())
            val raw = draft.remember(note)
            assertEquals(note, draft.restoreEditing(raw))
            assertNull(draft.restore(raw))
            assertFalse(raw.contains("consent"))
            assertFalse(raw.contains("routeAccepted"))
        }
        val withPhoto = SelectedSideFiles(question, "独立说明", listOf(photo))
        val raw = draft.remember(withPhoto)
        assertEquals(withPhoto, draft.restoreEditing(raw))
        assertNull(draft.copy(initial = background).restoreEditing(raw))
        assertNull(draft.copy(input = "另一个问题").restoreEditing(raw))
        assertNull(draft.copy(files = listOf(photo.copy(size = 1024L))).restoreEditing(raw))
        assertNull(draft.copy(accessRevision = 1L).restoreEditing(raw))
        assertNull(
            draft.restoreEditing(
                JSONObject(raw).put("ids", JSONArray(listOf("photo", "photo"))).toString(),
            ),
        )
    }

    @Test fun plainCommandsValidateUnicodeAndNeverAcquireAttachmentsOrContext() {
        val prompt = SelectedSideFiles(question, "😊".repeat(4000), emptyList())
        assertNull(prompt.plainIssue())
        assertNotNull(prompt.copy(text = prompt.text + "x").plainIssue())
        assertNotNull(prompt.copy(text = "请检查 @file:非本次选择").plainIssue())
        assertNotNull(prompt.copy(text = " ").plainIssue())
        assertNotNull(prompt.copy(destination = SideDestination.Refine).plainIssue())
        assertNotNull(prompt.copy(chosen = listOf(photo)).plainIssue())
    }

    @Test fun boundPlainSubmissionUsesTheLegacyWireAndPreservesWriteFailures() =
        runBlocking {
            for (target in listOf(question, background)) {
                val f = AuthoritySocketFixture { _, _ -> JSONObject().put("task_id", "btw_000002") }
                val c = f.attach(receivePrompts = false, control = true)
                val request = SelectedSideFiles(target, "A", emptyList())
                try {
                    var prepared = false
                    var writes = 0

                    suspend fun attempt(
                        value: SelectedSideFiles = request,
                        owner: NativeUploadOwner = f.owner,
                    ) = runCatching {
                        c.sendSideText(owner, "a", value, { prepared = true }, {
                            assertTrue(prepared)
                            writes++
                        })
                    }
                    assertTrue(attempt(request.copy(text = "B".repeat(4001))).isFailure)
                    assertTrue(attempt(owner = f.owner.copy(accountKey = "other")).isFailure)
                    assertFalse(prepared)
                    assertTrue(attempt().isSuccess)
                    assertEquals(1, writes)
                    assertEquals(listOf("session.resume", target.method), f.methods)
                    val params = f.frames.last().getJSONObject("params")
                    assertEquals("A", params.getString("text"))
                    assertFalse(params.has("attachments"))
                    assertFalse(params.has("reply_to"))
                    f.errorFor = { JSONObject().put("code", -32602) }
                    assertTrue(
                        (attempt().exceptionOrNull() as Exception).definitelyDeclined(NativeWrite.Side),
                    )
                    f.errorFor = { null }
                    f.dropReply = target.method
                    assertFalse(
                        (attempt().exceptionOrNull() as Exception).definitelyDeclined(NativeWrite.Side),
                    )
                    assertEquals(3, f.methods.count { it == target.method })
                } finally {
                    c.close()
                }
            }
        }
}
