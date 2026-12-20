package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachmentOwnerTest {
    private val state = ChatState().apply { logged = true }
    private val a = state.trackSession("sid", "alpha")
    private val b = state.trackSession("sid", "beta")

    @Test fun navigatingAwayLeavesAnAuthorizedImportAtTheOriginalOwner() {
        state.currentKey = a.key
        val owner = AttachmentOwner(a, state.authGeneration)
        state.currentKey = b.key
        assertTrue(owner.valid(state))
        assertEquals(owner, AttachmentOwner(a, state.authGeneration))
        assertNotEquals(owner, AttachmentOwner(b, state.authGeneration))
    }

    @Test fun aHistoryDenialInvalidatesBothPendingReadsAndPickerResultsAcrossRegrant() {
        val before = AttachmentOwner(a, state.authGeneration)
        val other = AttachmentOwner(b, state.authGeneration)
        a.clearUnavailableHistory()
        assertFalse(before.valid(state))
        assertFalse(AttachmentOwner(a, state.authGeneration).valid(state))
        a.previewUnavailable = false
        val after = AttachmentOwner(a, state.authGeneration)
        assertFalse(before.valid(state))
        assertNotEquals(before, after)
        assertTrue(after.valid(state))
        assertTrue(other.valid(state))
    }

    @Test fun reassignedBotRoomAndNewLoginRejectTheOriginalImport() {
        val before = AttachmentOwner(a, state.authGeneration)
        a.botProfile = "beta"
        assertFalse(before.valid(state))
        a.botProfile = "alpha"
        a.hostedRoomKey = "group"
        assertFalse(before.valid(state))
        a.hostedRoomKey = null
        state.authGeneration++
        assertFalse(before.valid(state))
    }
}
