package app.hermes.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationBackTest {
    @Test
    fun backClosesAllExposedRowsOnOnePageAndThenYieldsToThePage() {
        val page = ConversationSwipes()
        val other = ConversationSwipes()
        page.reveal("first", true)
        page.reveal("second", true)
        other.reveal("first", true)
        assertTrue("first" in page)
        assertTrue("second" in page)
        assertTrue(page.dismissAll())
        assertFalse("first" in page)
        assertFalse("second" in page)
        assertFalse(page.dismissAll())
        assertTrue("first" in other)
    }

    @Test
    fun refreshingTheListCannotLeaveAnInvisibleActionInterceptingBack() {
        val page = ConversationSwipes()
        page.reveal("removed", true)
        page.reveal("retained", true)
        page.retain(setOf("retained", "new"))
        assertFalse(page.dismiss("removed"))
        assertTrue(page.dismiss("retained"))
        assertFalse(page.dismissAll())
    }

    @Test
    fun mentionOnlyTakesBackWhenThereAreVisibleCandidatesAtTheCursor() {
        val candidates = listOf(BotMentionCandidate("alice", isSeatedInGroup = true))
        val draft = "给 @a 后面的文字"
        assertTrue(shouldShowBotMentionOverlay(draft, 4, candidates, isGroupChat = true))
        assertFalse(shouldShowBotMentionOverlay(draft, 4, candidates, isGroupChat = false))
        assertFalse(shouldShowBotMentionOverlay(draft, draft.length, candidates, isGroupChat = true))
        assertFalse(shouldShowBotMentionOverlay("@z", 2, candidates, isGroupChat = true))
    }
}
