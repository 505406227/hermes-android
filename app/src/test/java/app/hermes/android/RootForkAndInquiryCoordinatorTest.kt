package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class RootForkAndInquiryCoordinatorTest {
    @Before
    fun setUpMainDispatcher() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDownMainDispatcher() {
        Dispatchers.resetMain()
    }

    private fun sampleInquiry(
        profile: String = "alpha",
        jobId: String = "job-1",
        session: String = "run-session-1",
        message: String = "Check scheduled run outcome.",
    ): ScheduledInquiry =
        ScheduledInquiry(
            profile = profile,
            jobId = jobId,
            session = session,
            execution = "exec-1",
            started = Instant.ofEpochSecond(1_700_000_000L),
            ended = Instant.ofEpochSecond(1_700_000_060L),
            message = message,
        )

    private fun sampleFork(
        label: String,
        current: () -> Boolean = { true },
        start: () -> Unit,
    ): QuestionFork =
        QuestionFork(
            message = ChatMsg(role = "user", parts = listOf(Part.Text(label))),
            draft = null,
            current = current,
            start = start,
        )

    @Test
    fun questionForkOpenCancelConfirmInvokesCreateOnce() {
        val forkState = QuestionForkState()
        var creates = 0
        val first = sampleFork("first") { creates++ }
        val second = sampleFork("second") { creates++ }

        // Open then cancel leaves create untouched.
        forkState.open(first)
        assertSame(first, forkState.pending)
        forkState.dismiss(first)
        assertNull(forkState.pending)
        assertEquals(0, creates)

        // Confirming a cancelled review does nothing.
        assertFalse(forkState.confirm(first))
        assertEquals(0, creates)

        // Re-open and confirm invokes create exactly once; duplicate confirm is ignored.
        forkState.open(second)
        assertSame(second, forkState.pending)
        assertTrue(forkState.confirm(second))
        assertEquals(1, creates)
        assertNull(forkState.pending)
        assertFalse(forkState.confirm(second))
        assertEquals(1, creates)
    }

    @Test
    fun insertConfirmedInquirySuccessPersistsOnceAndAppendsDraft() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val state = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
        val editor = state.composerFor("alpha")
        editor.saveComposer(ComposerQueue(), "existing draft", emptyList())
        state.openComposer()
        val inquiry = sampleInquiry()
        assertEquals(InquiryDestination.Offer, editor.prepareInquiry(inquiry, "acct-1", prefs))

        var persists = 0
        val inserted =
            insertConfirmedInquiryIfAllowed(
                state = state,
                session = editor,
                request = inquiry,
                uiAuth = 1,
                accountKey = "acct-1",
                prefs = prefs,
                canPrepareInquiry = { _, _ -> true },
                onPersist = { persists++ },
            )

        assertTrue(inserted)
        assertEquals(1, persists)
        assertNull(editor.pendingInquiry)
        assertTrue(editor.input.contains("existing draft"))
        assertTrue(editor.input.contains(inquiry.message))
        assertFalse(editor.feedback.hasIssue(SessionIssue.Sending))
    }

    @Test
    fun insertConfirmedInquiryRefusalReportsSendingIssueWithoutPersistingOrLosingDraft() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val state = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
        val editor = state.composerFor("alpha")
        editor.saveComposer(ComposerQueue(), "existing draft", emptyList())
        state.openComposer()
        val inquiry = sampleInquiry()
        assertEquals(InquiryDestination.Offer, editor.prepareInquiry(inquiry, "acct-1", prefs))

        var persists = 0
        val deniedByPolicy =
            insertConfirmedInquiryIfAllowed(
                state = state,
                session = editor,
                request = inquiry,
                uiAuth = 1,
                accountKey = "acct-1",
                prefs = prefs,
                canPrepareInquiry = { _, _ -> false },
                onPersist = { persists++ },
            )
        assertFalse(deniedByPolicy)
        assertEquals(0, persists)
        assertEquals("existing draft", editor.input)
        assertTrue(editor.feedback.hasIssue(SessionIssue.Sending))
        assertEquals("无法插入问询，原有草稿已保留", editor.feedback.current?.text)

        // Switching away from composer also refuses and leaves draft intact.
        val other = state.trackSession("sid-other", "alpha")
        state.currentKey = other.key
        val deniedNotComposer =
            insertConfirmedInquiryIfAllowed(
                state = state,
                session = other,
                request = inquiry,
                uiAuth = 1,
                accountKey = "acct-1",
                prefs = prefs,
                canPrepareInquiry = { _, _ -> true },
                onPersist = { persists++ },
            )
        assertFalse(deniedNotComposer)
        assertEquals(0, persists)
        assertEquals("existing draft", editor.input)
        assertTrue(other.feedback.hasIssue(SessionIssue.Sending))
        assertEquals("无法插入问询，原有草稿已保留", other.feedback.current?.text)
    }

    @Test
    fun resolveForkContextMatchesQualifiedChildParentOrAliasAndPrefersSessionId() {
        val session =
            SessionState("local-1").apply {
                botProfile = "alpha"
                sessionId = "sid-child"
                storedSessionId = "sid-stored"
            }
        val links =
            listOf(
                SessionForkLink(
                    parentSessionId = profileSessionKey("alpha", "sid-parent"),
                    childSessionId = profileSessionKey("alpha", "sid-other"),
                    parentTitle = "Parent",
                    childTitle = "Other",
                    parentAlias = profileSessionKey("alpha", "sid-stored"),
                ),
                SessionForkLink(
                    parentSessionId = profileSessionKey("alpha", "sid-root"),
                    childSessionId = profileSessionKey("alpha", "sid-child"),
                    parentTitle = "Root",
                    childTitle = "Child",
                ),
            )

        assertEquals("sid-child", resolveForkContext(session, links))

        // Unrelated profile never matches even with identical raw id.
        session.botProfile = "beta"
        assertNull(resolveForkContext(session, links))

        // Stored parent alias matches when sessionId is absent.
        session.botProfile = "alpha"
        session.sessionId = null
        assertEquals("sid-stored", resolveForkContext(session, links))
    }
}
