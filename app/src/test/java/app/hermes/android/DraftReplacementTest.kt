package app.hermes.android

import org.junit.Assert.*
import org.junit.Test

class DraftReplacementTest {
    private val file = ComposerAttachment("sample", "note.txt", "text/plain", 10)
    private val source = ReferenceSelection(ReferenceTarget("bot", "project", "chat"), listOf(SessionReference("other", "引用")))

    @Test fun recoveryRequiresExplicitConsentAndReplacesAllThreeFieldsAtomically() {
        for (phase in RewindResendPhase.entries) {
            val context = OfflineComposerFixture()
            val drafts = ComposerDraftStore(context.getSharedPreferences("drafts", 0))
            val current = SessionState("chat").apply {
                botProfile = "bot"
                sessionId = "chat"
                bindDraft(drafts, "chat")
                saveComposer(ComposerQueue(draftReferences = source), "new", listOf(file))
            }
            val recovery = PendingRewindResend(
                "test", "bot", "chat", 5, "rewind", "submit", 2, 4, "old", emptyList(), phase,
            )
            assertTrue(SharedPreferencesRewindRecoveryStore(context).save(recovery))
            val controller = context.controller()
            val record = requireNotNull(controller.pendingRecoveryFor(current))
            assertFalse(controller.bringBackPendingRecoveryDraft(current))
            assertEquals("new", drafts.read("chat"))
            assertEquals(source, drafts.readQueue("chat").draftReferences)
            assertEquals(listOf(file), drafts.readAttachments("chat"))
            assertEquals(record, controller.pendingRecoveryFor(current))
            val approval = DraftReplacement(current, record.draftText, record)
            current.input = "newer"
            assertFalse(controller.bringBackPendingRecoveryDraft(current, approved = approval))
            assertEquals("newer", drafts.read("chat"))
            val refreshed = DraftReplacement(current, record.draftText, record)
            val accepted = controller.bringBackPendingRecoveryDraft(current, approved = refreshed)
            assertEquals(!record.canCheckProgressOnly, accepted)
            assertEquals(if (accepted) "old" else "newer", drafts.read("chat"))
            assertEquals(if (accepted) emptyList() else listOf(file), drafts.readAttachments("chat"))
            assertEquals(if (accepted) null else source, drafts.readQueue("chat").draftReferences)
            assertEquals(if (accepted) null else record, controller.pendingRecoveryFor(current))
        }
    }

    @Test fun attachmentOnlyOrReferenceOnlyDraftAlsoRequiresReviewAndOwnerMustMatch() {
        val s = SessionState("slot")
        val request = DraftReplacement(s, "text")
        assertFalse(request.needsConfirmation)
        s.saveComposer(ComposerQueue(), attachments = listOf(file))
        assertTrue(DraftReplacement(s, "text").needsConfirmation)
        assertFalse(s.replaceDraft(request))
        s.saveComposer(ComposerQueue(draftReferences = source), attachments = emptyList())
        val approved = DraftReplacement(s, "text")
        assertTrue(approved.needsConfirmation)
        assertFalse(SessionState("slot").replaceDraft(approved))
        assertTrue(s.replaceDraft(approved))
        assertEquals("text", s.input)
        assertNull(s.queue.draftReferences)
    }
}
