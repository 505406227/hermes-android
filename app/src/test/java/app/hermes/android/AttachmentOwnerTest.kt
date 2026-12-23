package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentOwnerTest {
    private lateinit var state: ChatState
    private lateinit var a: SessionState
    private lateinit var b: SessionState

    @Before fun prepare() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        state = ChatState().apply { logged = true }
        a = state.trackSession("sid", "alpha")
        b = state.trackSession("sid", "beta")
    }

    @After fun release() {
        state.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        Dispatchers.resetMain()
    }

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

    @Test fun anOldPickerIsIneligibleAfterHistoryReplacementOrBotRegrant() {
        val grant = PhoneProfileAccess()
        val captured = AttachmentOwner(a, state.authGeneration, grant = grant)
        assertTrue(captured.valid(state))
        a.storedSessionId = "replaced"
        assertFalse(captured.valid(state))
        a.storedSessionId = null
        grant.revoke()
        assertFalse(captured.valid(state))
        val fresh = AttachmentOwner(a, state.authGeneration, grant = PhoneProfileAccess())
        assertNotEquals(captured, fresh)
        assertTrue(fresh.valid(state))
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
