package app.hermes.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReviewedRewriteTest {
    private val file = ComposerAttachment("one", "note.txt", "text/plain", 12)
    private val reply = DraftReply("alpha", "physical", MessageReply("assistant", "source", 2L, null))
    private val prompt =
        ChatMsg(
            "user",
            listOf(Part.Text("   keep indent\n")),
            serverId = 3L,
            messageUid = "msg-3",
            replyTo = reply.message,
            attachmentNames = listOf("note.txt"),
            attachmentIds = listOf("one"),
        )
    private val answer = ChatMsg("assistant", listOf(Part.Text("result")), serverId = 4L)
    private val store = ComposerDraftStore(OfflineComposerFixture().getSharedPreferences("drafts", 0))
    private val version = TranscriptFingerprint(profileSessionKey("alpha", "physical"), 12, 4)

    private fun session() =
        SessionState("local").apply {
            botProfile = "alpha"
            sessionId = "physical"
            bindDraft(store, "physical")
            messages = listOf(prompt, answer)
            appliedHistory = version
        }

    @Test
    fun undoDraftSurvivesProcessRecreationIncludingWhitespaceFileAndStructuredReply() {
        val chat = session()
        assertTrue(chat.stageUndoDraft(prompt, listOf(file), reply, store, "alpha"))
        chat.detachDraft()
        val restored = session()
        assertEquals("   keep indent\n", restored.input)
        assertEquals(listOf(file), restored.draftAttachments)
        assertEquals(reply, restored.queue.draftReply)
        assertTrue(restored.queue.entries.isEmpty())
    }

    @Test
    fun missingOriginalWrongGrantAnotherDraftOrChangedReferenceNeverOverwrite() {
        val chat = session()
        assertFalse(chat.stageUndoDraft(prompt, emptyList(), reply, store, "alpha"))
        assertFalse(chat.stageUndoDraft(prompt, listOf(file.copy(id = "other")), reply, store, "alpha"))
        assertFalse(chat.stageUndoDraft(prompt, listOf(file), null, store, "alpha"))
        assertFalse(chat.stageUndoDraft(prompt, listOf(file), reply, store, "beta"))
        assertFalse(chat.stageUndoDraft(prompt.copy(hasHiddenOriginalAttachments = true), listOf(file), reply, store, "alpha"))
        assertFalse(prompt.recoverableForRewind(listOf(file), ready = false))
        assertFalse(chat.hasComposerDraft)
        chat.saveComposer(ComposerQueue(), "different draft")
        assertFalse(chat.stageUndoDraft(prompt, listOf(file), reply, store, "alpha"))
        assertEquals("different draft", store.read("physical"))
        chat.saveComposer(ComposerQueue(draftReply = reply), "")
        assertFalse(chat.stageUndoDraft(prompt, listOf(file), reply, store, "alpha"))
        assertEquals(reply, store.readQueue("physical").draftReply)
    }

    @Test
    fun changedTailDuplicateRowAndSameSizeReplacementEachRequireReview() {
        val chat = session()
        var permitted = true
        val check = ReviewedRewrite(chat, "alpha", version, prompt) { permitted }
        assertTrue(check.current())
        assertTrue(check.matchesLatest(chat.messages))
        assertFalse(check.matchesLatest(listOf(answer)))
        assertFalse(check.matchesLatest(listOf(prompt.copy(attachmentIds = listOf("wrong")), answer)))
        assertFalse(check.matchesLatest(chat.messages + prompt.copy(serverId = 5L)))
        assertFalse(check.matchesLatest(chat.messages + answer.copy(role = "user")))
        assertFalse(check.matchesLatest(listOf(prompt, prompt, answer)))
        assertFalse(check.matchesLatest(listOf(prompt.copy(messageUid = "other"), answer)))
        assertFalse(check.matchesLatest(listOf(prompt.copy(replyTo = null), answer)))
        val attached = NativeAttachment("physical", "physical", JSONObject())
        assertTrue(check.matches(attached))
        assertFalse(check.matches(attached.copy(storedSessionId = "other")))
        permitted = false
        assertFalse(check.current())
        permitted = true
        chat.messages = listOf(prompt.copy(parts = listOf(Part.Text("edited"))), answer)
        assertFalse(check.current())
    }

    @Test
    fun sameIdAcrossBotsAndRestoringAccessDoNotReviveReviewedWrite() {
        val chat = session()
        val check = ReviewedRewrite(chat, "alpha", version, prompt) { true }
        chat.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel)
        assertFalse(check.current())
        chat.writePolicy = SessionWritePolicy.Writable
        chat.botProfile = "beta"
        assertFalse(check.current())
        chat.botProfile = "alpha"
        chat.holdForAccessLoss()
        assertFalse(check.current())
    }
}
