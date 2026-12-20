package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class PromptNoticeQueueTest {
    private fun notice(section: String) =
        PrivatePromptNotice(
            "lab",
            "demo-session",
            InboxTarget.Prompt("open-session", 123L, section),
            "request-$section",
            0L,
        )

    private val approval = notice("approval:one")
    private val clarify = notice("clarify:two")
    private val published = mutableListOf<String>()
    private val removed = mutableListOf<String>()
    private val queue = PromptNoticeQueue({ token, _ -> published.add(token) }, { removed.add(it) })

    private fun awaiting(
        key: String,
        native: Boolean,
    ) = SessionState(key).apply {
        botProfile = "lab"
        sessionId = "session-$key"
        live =
            LiveTurn("submit-$key").also { turn ->
                if (native) turn.native = NativeTurnStream(NativeCheckpoint("epoch", 0, "turn"))
                turn.parts = listOf(Part.Approval("question", "private", "", listOf("once", "deny")))
            }
    }

    @Test fun openingAWithdrawsOnlyItsReadAlertWithoutResolvingItOrConsumingTheNextQuestion() {
        val markers = MessageReadState(ChatReadingPositionStoreTest.InMemoryReadingPrefs(), "owner")
        val a = awaiting("a", true)
        val b = awaiting("b", false)

        fun active() = privatePromptNotices(listOf(a, b), { true }, { _, _ -> false }, markers::hasRead)
        queue.refresh(emptySet(), background = false)
        queue.refresh(active(), background = true)
        val old = published.toList()
        assertEquals(2, old.size)
        val entry =
            ConversationReads.Entry(
                a,
                privateEntrySnapshot(a, null, emptyList(), markers::marked, markers::hasRead),
            )
        val turn = requireNotNull(a.live)
        turn.parts = turn.parts + Part.Clarify("later", emptyList(), false)
        markers.read(entry.snapshot.notices)
        queue.refresh(active(), background = true)
        assertEquals(listOf(old.first()), removed)
        assertEquals(3, published.size)
        assertEquals("b", queue.take(old.last(), active())?.target?.sessionKey)
        assertEquals("clarify:later", queue.take(published.last(), active())?.target?.section)
        assertTrue(turn.parts.all { it.pendingQuestionOrApproval() })
        assertTrue(b.messageRequests().single().key !in entry.snapshot.notices)
        markers.read(b.messageRequests().map { it.key })
        assertEquals("a", active().single().target.sessionKey)
    }

    @Test fun aPermissionRoundTripOrReplacementWithTheSameKeyInvalidatesTheTap() {
        val a = awaiting("a", false)
        val entry = ConversationReads.Entry(a, UnreadSnapshot())
        assertTrue(entry.matches(a))
        assertFalse(entry.matches(awaiting("a", false)))
        a.holdForAccessLoss()
        a.live = awaiting("a", false).live
        assertFalse(entry.matches(a))
    }

    @Test fun noOldOrForegroundReplayAndAOneTimeHandlePerBackgroundRequest() {
        queue.refresh(setOf(approval), background = true)
        queue.refresh(setOf(approval, clarify), background = false)
        queue.refresh(setOf(approval, clarify), background = true)
        assertTrue(published.isEmpty())
        queue.refresh(emptySet(), background = false)
        queue.refresh(setOf(approval, clarify), background = true)
        assertTrue(published.isEmpty())
        val next = approval.copy(requestKey = "next")
        val other = clarify.copy(requestKey = "other")
        queue.refresh(setOf(next, other), background = true)
        queue.refresh(setOf(next, other), background = true)
        assertEquals(2, published.size)
        assertEquals(2, published.toSet().size)
        for (token in published) assertEquals(UUID.fromString(token).toString(), token)
        assertNull(queue.take("open-session", setOf(approval)))
        val token = published.first()
        assertEquals(next, queue.take(token, setOf(next)))
        assertNull(queue.take(token, setOf(next)))
        queue.refresh(emptySet(), background = false)
        assertEquals(published, removed)
        assertNull(queue.take(published.last(), setOf(other)))
    }

    @Test fun replacingARequestOrLosingAndRegainingPermissionCancelsTheOriginalTap() {
        queue.refresh(emptySet(), background = false)
        queue.refresh(setOf(approval), background = true)
        val replacement = approval.copy(requestKey = "new-admission")
        queue.refresh(setOf(replacement), background = true)
        assertEquals(2, published.size)
        assertNull(queue.take(published.first(), setOf(approval)))
        val regained = replacement.copy(accessRevision = 1)
        queue.refresh(setOf(regained), background = true)
        assertEquals(published, removed)
        assertNull(queue.take(published.last(), setOf(regained)))
        assertEquals(2, published.size)
    }

    @Test fun staleTokensDoNotCrossAccountsBotsSessionsOrChangedTurns() {
        for (wrong in listOf(
            approval.copy(profile = "different"),
            approval.copy(sessionId = "different"),
            approval.copy(accessRevision = 1),
            approval.copy(requestKey = "different"),
            approval.copy(target = approval.target.copy(startedAt = 124)),
            clarify,
        )) {
            queue.clear()
            queue.refresh(emptySet(), background = false)
            queue.refresh(setOf(approval), background = true)
            val token = published.last()
            assertNull(queue.take(token, setOf(wrong)))
        }
        queue.clear()
        queue.refresh(emptySet(), background = false)
        queue.refresh(setOf(approval), background = true)
        queue.clear()
        assertNull(queue.take(published.last(), setOf(approval)))
        assertEquals(published, removed)
        assertFalse(approval.toString().contains("lab"))
        assertFalse(approval.toString().contains("session"))
    }

    @Test fun replacingTheLiveRouteBetweenSnapshotsCannotReopenAQuestion() {
        val session = awaiting("a", false)
        val routes = PhoneProfileGrants()

        fun visible() = privatePromptNotices(listOf(session), { true }, { _, _ -> false }, route = routes::capture)
        queue.refresh(emptySet(), background = false)
        queue.refresh(visible(), background = true)
        val old = published.single()
        routes.retain(emptyList())
        routes.retain(listOf("lab"))
        assertNull(queue.take(old, visible()))
        queue.refresh(visible(), background = true)
        assertEquals(listOf(old), published)
    }

    @Test fun disabledChannelNeverCreatesAnOpenableToken() {
        val disabled =
            PromptNoticeQueue({ token, _ ->
                published += token
                false
            }, { error("not posted") })
        disabled.refresh(emptySet(), background = true)
        disabled.refresh(setOf(approval), background = true)
        assertNull(disabled.take(published.single(), setOf(approval)))
    }
}
