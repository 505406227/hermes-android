package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RewindCandidatesTest {
    private val first = ChatMsg("user", listOf(Part.Text("first")), serverId = 1L)
    private val hidden =
        ChatMsg(
            "user",
            listOf(Part.Text("image interjection"), Part.Note(INTERJECT_LABEL)),
            serverId = 2L,
            hasHiddenOriginalAttachments = true,
        )
    private val answer = ChatMsg("assistant", listOf(Part.Text("response")), serverId = 3L)

    @Test
    fun incompleteSteerIsNotAnEditableRowAndNeverFallsBackToAnEarlierQuestion() {
        val rows = listOf(first, hidden, answer)
        val timeline = rows.mapIndexed { index, row -> SubagentTimelineMessage(row, index) }
        assertFalse(isRewindableUserRow(hidden))
        assertNull(findLastRewindableUserMessage(rows))
        assertNull(findPrecedingUserForRegenerate(rows, answer))
        val choices = rewindCandidatesById(rows, timeline, null)
        assertEquals(setOf(1L), choices.keys)
        assertEquals(1, choices.getValue(1L).subsequentTurns)
        assertEquals(1, choices.getValue(1L).turnNumber)
        val current = SessionState("chat").apply { messages = rows }
        assertFalse(
            current.replaceDraft(DraftReplacement(current, hidden.plainText, original = hidden)),
        )
        assertTrue(current.input.isEmpty())
    }

    @Test
    fun aStaleProjectionCannotDropTheAttachmentOrTheStructuredQuote() {
        val stale = hidden.copy(hasHiddenOriginalAttachments = false)
        val row = SubagentTimelineMessage(stale, 0)
        assertTrue(rewindCandidatesById(listOf(hidden), listOf(row), null).isEmpty())
        assertTrue(rewindCandidatesById(listOf(stale), listOf(row), stale).isEmpty())
        assertTrue(rewindCandidatesById(listOf(stale, stale), listOf(row), null).isEmpty())
        assertFalse(
            first.sameRewriteSource(first.copy(replyTo = MessageReply("user", "text", 1L, null))),
        )
        assertFalse(isRewindableUserRow(first.copy(attachmentNames = listOf("photo"))))
        assertFalse(isRewindableUserRow(first.copy(attachmentIds = listOf("file", "file"))))
        val cut =
            mapHistory(
                listOf(SessionMessage("user", "partial", serverId = 9L, truncated = true)),
            ).single()
        assertFalse(isRewindableUserRow(cut))
    }

    @Test
    fun noControllerPathStartsARewindForAnIncompleteInterjection() {
        val ctx = OfflineComposerFixture()
        val session =
            SessionState("chat").apply {
                botProfile = "bot"
                sessionId = "chat"
                messages = listOf(first, hidden, answer)
            }
        var rejected = false
        val notices = mutableListOf<String>()
        ctx.controller().editResend(
            session,
            "bot",
            hidden,
            "new",
            1,
            onReloadHistory = {
                error("no cut")
            },
            onSubmitRewound = { _, _, _, _ -> error("no submit") },
            onHint = { notices.add(it) },
            onUnauthorized = { error("no request") },
            attachmentsReady = true,
            finishEdit = { rejected = !it },
        )
        assertTrue(rejected)
        assertTrue(notices.single().contains("附件"))
        ctx.controller().regenerateLast(
            session,
            "bot",
            answer,
            1,
            onReloadHistory = {
                error("no cut")
            },
            onSubmitRewound = { _, _, _, _ -> error("no submit") },
            onHint = { notices.add(it) },
            onUnauthorized = { error("no request") },
            resolveAttachments = { error("do not use earlier turns") },
        )
        assertEquals(2, notices.size)
        assertEquals(listOf(first, hidden, answer), session.messages)
    }

    @Test
    fun longHistoryUsesStableIdsAndRetainsEveryLaterTurnInTheWarning() {
        val rows =
            List(5000) {
                first.copy(
                    serverId = it + 1L,
                    hasHiddenOriginalAttachments =
                        it % 10 == 9,
                )
            }
        val timeline = rows.mapIndexed { index, row -> SubagentTimelineMessage(row, index) }
        val choices = rewindCandidatesById(rows, timeline, null)
        assertEquals(4500, choices.size)
        assertEquals(4999, choices.getValue(1L).subsequentTurns)
        assertEquals(1, choices.getValue(4999L).subsequentTurns)
        val next = timeline.followingConversation()
        assertEquals(rows[1], next.first())
        assertNull(next.last())
    }
}
