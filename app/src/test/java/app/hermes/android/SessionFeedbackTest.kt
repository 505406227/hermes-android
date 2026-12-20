package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionFeedbackTest {
    private val context = OfflineComposerFixture()
    private val prefs = context.getSharedPreferences("account-one", 0)
    private fun session(profile: String = "alpha") = SessionState(profile).apply {
        botProfile = profile
        bindDraft(ComposerDraftStore(prefs), localSessionSlot(profile, "same", false))
    }

    @Test fun onlyTheMatchedReceiptOrExplicitAcknowledgementClearsAnIssue() {
        val a = session()
        a.feedback.report(SessionIssue.Receipt, "pending", "attempt-1")
        a.feedback.report(SessionIssue.Receipt, "pending", "attempt-2")
        val shown = requireNotNull(a.queueFeedback)
        a.feedback.report(SessionIssue.Receipt, "pending", "attempt-2")
        a.dismissQueueNotice(shown)
        assertEquals(2, a.feedback.count)
        a.feedback.resolve(SessionIssue.FirstTurn)
        a.queueNotice = null
        a.feedback.resolve(SessionIssue.Receipt, "attempt-1")
        assertEquals(1, a.feedback.count)
        assertEquals("attempt-2", a.queueFeedback?.operation)
        assertNull(session("beta").queueFeedback)
        val restored = session()
        assertEquals("attempt-2", restored.queueFeedback?.operation)
        restored.feedback.resolve(SessionIssue.Receipt, "attempt-2")
        assertNull(session().queueFeedback)
    }

    @Test fun draftMovesWithItsIssuesAndRemovesOnlyTheRecoveredEntryWhenSubmitted() {
        val store = ComposerDraftStore(prefs)
        val a = SessionState("one").apply { bindDraft(store, "pending:one") }
        a.feedback.report(SessionIssue.Sending, "draft", "one")
        a.feedback.report(SessionIssue.Sending, "card", "other")
        a.feedback.report(SessionIssue.Rewrite, "other operation")
        a.bindDraft(store, "session:one")
        assertEquals(3, a.feedback.count)
        assertTrue(store.readIssues("pending:one").isEmpty())
        a.feedback.draftSubmitted(listOf(QueuedPrompt("other", "text")))
        assertEquals(2, a.feedback.count)
        assertEquals(SessionIssue.Rewrite, a.queueFeedback?.issue)
        a.dismissQueueNotice(requireNotNull(a.queueFeedback))
        assertEquals("card", a.queueNotice)
        assertEquals("other", store.readIssues("session:one").single().operation)
    }

    @Test fun oldTimersAndUnrelatedSuccessCannotEraseAnActionableIssue() {
        val s = session()
        s.queueNotice = "success"
        val first = requireNotNull(s.queueFeedback)
        s.queueNotice = "success"
        s.dismissQueueNotice(first)
        assertEquals("success", s.queueNotice)
        val old = requireNotNull(s.queueFeedback)
        s.feedback.report(SessionIssue.DraftStore, "no space", "send")
        s.dismissQueueNotice(old)
        assertTrue(s.saveComposer(s.queue.copy(paused = true)))
        s.queueNotice = "done"
        assertEquals("no space", s.queueNotice)
        s.feedback.resolve(SessionIssue.DraftStore, "send")
        assertEquals("done", s.queueNotice)
        assertNull(session().queueNotice)
    }
}
