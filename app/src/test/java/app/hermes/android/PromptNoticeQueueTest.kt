package app.hermes.android

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptNoticeQueueTest {
    private fun notice(section: String) = PrivatePromptNotice(
        "lab",
        "demo-session",
        InboxTarget.Prompt("open-session", 123L, section)
    )

    private val approval = notice("approval:one")
    private val clarify = notice("clarify:two")
    private val published = mutableListOf<String>()
    private val removed = mutableListOf<String>()
    private val queue = PromptNoticeQueue({ published.add(it) }, { removed.add(it) })

    @Test fun noOldOrForegroundReplayAndAOneTimeHandlePerBackgroundRequest() {
        queue.refresh(setOf(approval), background = true)
        queue.refresh(setOf(approval, clarify), background = false)
        queue.refresh(setOf(approval, clarify), background = true)
        assertTrue(published.isEmpty())
        queue.refresh(emptySet(), background = false)
        queue.refresh(setOf(approval, clarify), background = true)
        queue.refresh(setOf(approval, clarify), background = true)
        assertEquals(2, published.size)
        assertEquals(2, published.toSet().size)
        for (token in published) assertEquals(UUID.fromString(token).toString(), token)
        assertNull(queue.take("open-session", setOf(approval)))
        val token = published.first()
        assertEquals(approval, queue.take(token, setOf(approval)))
        assertNull(queue.take(token, setOf(approval)))
        queue.refresh(emptySet(), background = false)
        assertEquals(published, removed)
        assertNull(queue.take(published.last(), setOf(clarify)))
    }

    @Test fun staleTokensDoNotCrossAccountsBotsSessionsOrChangedTurns() {
        for (wrong in listOf(
            approval.copy(profile = "different"),
            approval.copy(sessionId = "different"),
            approval.copy(target = approval.target.copy(startedAt = 124)),
            clarify
        )) {
            queue.refresh(emptySet(), background = false)
            queue.refresh(setOf(approval), background = true)
            val token = published.last()
            assertNull(queue.take(token, setOf(wrong)))
        }
        queue.refresh(emptySet(), background = false)
        queue.refresh(setOf(approval), background = true)
        queue.clear()
        assertNull(queue.take(published.last(), setOf(approval)))
        assertEquals(published, removed)
        assertFalse(approval.toString().contains("lab"))
        assertFalse(approval.toString().contains("session"))
    }

    @Test fun disabledChannelNeverCreatesAnOpenableToken() {
        val disabled = PromptNoticeQueue({
            published += it
            false
        }, { error("not posted") })
        disabled.refresh(emptySet(), background = true)
        disabled.refresh(setOf(approval), background = true)
        assertNull(disabled.take(published.single(), setOf(approval)))
    }
}
