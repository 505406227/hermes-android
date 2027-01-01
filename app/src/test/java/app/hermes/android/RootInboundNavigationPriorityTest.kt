package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootInboundNavigationPriorityTest {
    @Test
    fun delayedHandoffOpeningInvalidatedWhenQuickReplyProgressOrDeepLinkSucceeds() {
        var dismissals = 0
        val openings = NoticeOpenings { dismissals++ }

        // Quick-reply return succeeds while delayed handoff A waits on directoryReady().
        val handoffA1 = openings.begin()
        assertEquals(1, dismissals)
        assertTrue(handoffA1())
        assertTrue(completeInboundNavigation(opened = true, noticeOpenings = openings))
        assertFalse(handoffA1())
        assertEquals(2, dismissals)
        assertTrue(openings.permitted())

        // Agent progress jump succeeds while delayed handoff A2 waits.
        val handoffA2 = openings.begin()
        assertEquals(3, dismissals)
        assertTrue(handoffA2())
        assertTrue(completeInboundNavigation(opened = true, noticeOpenings = openings))
        assertFalse(handoffA2())
        assertEquals(4, dismissals)
        assertTrue(openings.permitted())

        // Deep-link review succeeds while delayed handoff A3 waits.
        val handoffA3 = openings.begin()
        assertEquals(5, dismissals)
        assertTrue(handoffA3())
        assertTrue(completeInboundNavigation(opened = true, noticeOpenings = openings))
        assertFalse(handoffA3())
        assertEquals(6, dismissals)
        assertTrue(openings.permitted())
    }

    @Test
    fun refusedInboundNavigationPreservesPendingHandoffAndDoesNotDismiss() {
        var dismissals = 0
        var handoffGrantValid = true
        val openings = NoticeOpenings { dismissals++ }

        val pendingA = openings.begin { handoffGrantValid }
        val dismissalsAfterBegin = dismissals
        assertTrue(pendingA())
        assertTrue(openings.permitted())

        // Refused inbound B must not supersede pending A, reset A's grant, or call dismiss.
        assertFalse(completeInboundNavigation(opened = false, noticeOpenings = openings))
        assertEquals(dismissalsAfterBegin, dismissals)
        assertTrue(pendingA())
        assertTrue(openings.permitted())

        // A's original grant remains wired intact.
        handoffGrantValid = false
        assertFalse(pendingA())
        assertFalse(openings.permitted())
    }

    @Test
    fun sequentialSupersedesAndBeginAfterSupersedeInvalidateOnlyPredecessors() {
        var dismissals = 0
        val openings = NoticeOpenings { dismissals++ }

        val first = openings.begin()
        assertEquals(1, dismissals)
        openings.supersede()
        assertEquals(2, dismissals)
        assertFalse(first())

        openings.supersede()
        assertEquals(3, dismissals)
        assertFalse(first())
        assertTrue(openings.permitted())

        var groupPermitted = true
        val second = openings.begin { groupPermitted }
        assertEquals(4, dismissals)
        assertTrue(second())

        assertFalse(completeInboundNavigation(opened = false, noticeOpenings = openings))
        assertEquals(4, dismissals)
        assertTrue(second())

        openings.supersede()
        assertEquals(5, dismissals)
        assertFalse(second())
        groupPermitted = false
        assertTrue(openings.permitted())

        val third = openings.begin()
        assertEquals(6, dismissals)
        assertTrue(third())
        assertFalse(second())
    }

    @Test
    fun successfulInboundNavigationResetsRevokedPermissionAfterRefusalLeavesItRevoked() {
        var dismissals = 0
        val openings = NoticeOpenings { dismissals++ }

        val revoked = openings.begin { false }
        assertFalse(revoked())
        assertFalse(openings.permitted())

        // Failed navigation preserves the revoked state and does not dismiss.
        assertFalse(completeInboundNavigation(opened = false, noticeOpenings = openings))
        assertEquals(1, dismissals)
        assertFalse(revoked())
        assertFalse(openings.permitted())

        // Successful navigation supersedes and restores default permission.
        assertTrue(completeInboundNavigation(opened = true, noticeOpenings = openings))
        assertEquals(2, dismissals)
        assertFalse(revoked())
        assertTrue(openings.permitted())
    }
}
