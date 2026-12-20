package app.hermes.android

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PromptSuggestionTest {
    private fun AuthoritySocketFixture.complete() {
        event("message.start", JSONObject().put("turn_id", "current"), 1)
        event("message.complete", JSONObject().put("status", "completed"), 2)
    }

    private fun suggestion(turn: String = "current", text: String = "再核对一次") =
        JSONObject().put("turn_id", turn).put("text", text)

    @Test fun lateSuggestionSurvivesTheOriginalViewerAndOnlyFillsAnEmptyDraft() = runBlocking {
        val fixture = AuthoritySocketFixture()
        val connection = fixture.attach()
        fixture.complete()
        val lease = connection.suggestionLease(fixture.target)!!
        connection.close()
        assertTrue(fixture.socket.hasConsumers())
        val session = SessionState("test")
        val candidate = PromptSuggestion(lease) { true }
        session.suggestion = candidate
        val reader = launch(start = CoroutineStart.UNDISPATCHED) { candidate.listen() }
        try {
            fixture.event("prompt.suggestion", suggestion("older"), 3, null)
            assertNull(candidate.text)
            fixture.event("prompt.suggestion", suggestion(), 4, null)
            assertEquals("再核对一次", lease.current())
            // A standalone JVM has no Android recomposer to send global snapshot notifications.
            val text = withTimeout(2_000) {
                while (candidate.text == null) delay(5)
                requireNotNull(candidate.text)
            }
            assertEquals("再核对一次", text)
            session.input = " "
            assertFalse(session.fillSuggestion(candidate, text))
            session.input = ""
            session.saveComposer(session.queue, "", listOf(ComposerAttachment("pic", "x.png", "image/png", 4)))
            assertFalse(session.fillSuggestion(candidate, text))
            session.saveComposer(session.queue, "", emptyList())
            assertTrue(session.fillSuggestion(candidate, text))
            assertEquals(text, session.input)
            assertFalse(session.fillSuggestion(candidate, text))
            assertEquals(listOf("session.resume"), fixture.methods)
        } finally {
            reader.cancelAndJoin()
            candidate.close()
        }
        assertFalse(fixture.socket.hasConsumers())
    }

    @Test fun earlySignalIsConsumedAtMostOnceAndTheNextTurnInvalidatesIt() = runBlocking {
        val fixture = AuthoritySocketFixture()
        val connection = fixture.attach()
        fixture.complete()
        fixture.event("prompt.suggestion", suggestion(), 3)
        val lease = connection.suggestionLease(fixture.target)!!
        try {
            assertEquals("再核对一次", lease.current())
            fixture.event("prompt.suggestion", suggestion(text = "第二条"), 4)
            assertEquals("再核对一次", lease.current())
            val next = fixture.target.copy(admission = NativeAdmission("next", 5))
            fixture.event("message.start", JSONObject().put("turn_id", "new"), 5, next)
            assertNull(lease.current())
            fixture.event("prompt.suggestion", suggestion(), 6)
            assertNull(lease.current())
            assertNull(connection.suggestionLease(fixture.target))
        } finally {
            lease.close()
            connection.close()
        }
    }

    @Test fun staleOrUnverifiedSignalsAndPendingApprovalAreNotSuggestions() = runBlocking {
        val fixture = AuthoritySocketFixture()
        val connection = fixture.attach()
        assertNull(connection.suggestionLease(fixture.target))
        fixture.complete()
        assertNull(connection.suggestionLease(fixture.target.copy(epoch = "new")))
        assertNull(connection.suggestionLease(fixture.target.copy(sessionId = "another")))
        val lease = connection.suggestionLease(fixture.target)!!
        try {
            fixture.event("prompt.suggestion", suggestion(), 3, fixture.target.copy(sessionId = "other"))
            fixture.event("prompt.suggestion", suggestion(), 4, fixture.target.copy(admission = NativeAdmission("other", 5)))
            fixture.event("prompt.suggestion", suggestion(text = "/bg run"), 5, null)
            assertNull(lease.current())
            fixture.event("approval.request", JSONObject(), 6)
            fixture.event("prompt.suggestion", suggestion(), 7)
            assertNull(lease.current())
            val session = SessionState("test")
            session.saveComposer(ComposerQueue(entries = listOf(QueuedPrompt("1", "pending"))))
            assertFalse(session.acceptsSuggestion())
            session.saveComposer(ComposerQueue())
            session.directoryViewOnly = true
            assertFalse(session.acceptsSuggestion())
        } finally {
            lease.close()
            connection.close()
        }
    }

    @Test fun failedAndUnanchoredCompletionsCannotRetainAViewer() = runBlocking {
        for (status in listOf("failed", "completed")) {
            val fixture = AuthoritySocketFixture()
            val connection = fixture.attach()
            val start = if (status == "failed") JSONObject().put("turn_id", "current") else JSONObject()
            fixture.event("message.start", start, 1)
            fixture.event("message.complete", JSONObject().put("status", status), 2)
            assertNull(connection.suggestionLease(fixture.target))
            connection.close()
        }
    }
}
