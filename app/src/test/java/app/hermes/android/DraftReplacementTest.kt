package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DraftReplacementTest {
    private val file = ComposerAttachment("sample", "note.txt", "text/plain", 10)
    private val source =
        ReferenceSelection(
            ReferenceTarget("bot", "project", "chat"),
            listOf(SessionReference("other", "引用")),
        )

    @Test fun leavingTheEditorKeepsOnlyChangedTextAndNeverReplacesTheComposerOrSubmitsIt() {
        val context = OfflineComposerFixture()
        val drafts = ComposerDraftStore(context.getSharedPreferences("drafts", 0))
        val session =
            SessionState("chat").apply {
                botProfile = "bot"
                sessionId = "chat"
                bindDraft(drafts, "chat")
                saveComposer(ComposerQueue(draftReferences = source), "unrelated", listOf(file))
            }
        val original = ChatMsg("user", listOf(Part.Text("before")), serverId = 9)
        val edit = InlineRewrite("before", message = original, rewind = true)
        session.rewrite = edit
        assertTrue(session.leaveRewrite(edit))
        assertNull(session.rewriteText)
        session.rewrite = edit
        edit.editor.edit { replace(0, length, "changed") }
        edit.submitting = true
        assertFalse(session.leaveRewrite(edit))
        assertSame(edit, session.rewrite)
        edit.submitting = false
        assertTrue(session.leaveRewrite(edit))
        assertNull(session.rewrite)
        assertEquals("changed", drafts.readRewrite("chat"))
        assertEquals("changed", session.rewriteText)
        assertEquals("unrelated", session.composerEditor.text.toString())
        assertEquals(listOf(file), session.draftAttachments)
        assertEquals(source, session.queue.draftReferences)
        assertNull(session.nativePending)
    }

    @Test fun preflightFailureAndPageChangeKeepAnIndependentRewriteBuffer() {
        val context = OfflineComposerFixture()
        val drafts = ComposerDraftStore(context.getSharedPreferences("drafts", 0))
        val current =
            SessionState("chat").apply {
                botProfile = "bot"
                sessionId = "chat"
                bindDraft(drafts, "chat")
                saveComposer(ComposerQueue(draftReferences = source), "main", listOf(file))
            }
        val row = ChatMsg("user", listOf(Part.Text("original")), serverId = 9)
        val edit = InlineRewrite("edited", message = row, rewind = true)
        current.rewrite = edit
        assertTrue(current.saveRewrite(edit, sync = true))
        edit.submitting = true
        context.controller().editResend(
            current,
            "bot",
            row,
            "edited",
            1,
            onReloadHistory = { fail() },
            onSubmitRewound = { _, _, _, _ -> fail() },
            onHint = {
            },
            onUnauthorized = { fail() },
            finishEdit = { current.finishRewrite(edit, it) },
        )
        assertSame(edit, current.rewrite)
        assertTrue(edit.failed)
        assertFalse(edit.submitting)
        assertEquals("main", drafts.read("chat"))
        assertEquals(listOf(file), drafts.readAttachments("chat"))
        assertEquals(source, drafts.readQueue("chat").draftReferences)
        current.detachDraft()
        val restored = SessionState("chat").apply { bindDraft(drafts, "chat") }
        assertEquals("edited", restored.rewriteText)
        val approved = DraftReplacement(restored, "edited", fromEditor = true)
        assertTrue(approved.needsConfirmation)
        assertTrue(restored.replaceDraft(approved))
        assertEquals("edited", drafts.read("chat"))
        assertNull(drafts.readRewrite("chat"))
    }

    @Test fun recoveryRequiresExplicitConsentAndReplacesAllThreeFieldsAtomically() {
        for (phase in RewindResendPhase.entries) {
            val context = OfflineComposerFixture()
            val drafts = ComposerDraftStore(context.getSharedPreferences("drafts", 0))
            val current =
                SessionState("chat").apply {
                    botProfile = "bot"
                    sessionId = "chat"
                    bindDraft(drafts, "chat")
                    saveComposer(ComposerQueue(draftReferences = source), "new", listOf(file))
                }
            val recovery =
                PendingRewindResend(
                    "test",
                    "bot",
                    "chat",
                    5,
                    "rewind",
                    "submit",
                    2,
                    4,
                    "old",
                    emptyList(),
                    phase,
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
            assertEquals(phase != RewindResendPhase.SUBMIT_UNCONFIRMED, accepted)
            if (record.canCheckProgressOnly && accepted) {
                assertTrue(record.canCopyUnverifiedDraft && refreshed.needsConfirmation)
            }
            assertEquals(if (accepted) "old" else "newer", drafts.read("chat"))
            assertEquals(
                if (accepted) emptyList() else listOf(file),
                drafts.readAttachments("chat"),
            )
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
