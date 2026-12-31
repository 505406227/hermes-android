package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class MobileHandoffNoticeQueueTest {
    private val sent = mutableListOf<Pair<String, Long>>()
    private val released = mutableListOf<String>()
    private var hidden = 0
    private var allowed = true
    private val queue =
        MobileHandoffNoticeQueue<Any>(
            publish = { token, timeout ->
                sent.add(token to timeout)
                allowed
            },
            release = { released.add(it) },
            hide = { hidden++ },
        )
    private val original = MobileHandoffNotice(Any(), authentication = 9, epoch = 4, revision = 2, count = 1, expiresAt = 300)

    @Test fun aServiceWithoutAnActivityCanNotifyAndAVisibleAppDefersUntilBackground() {
        queue.refresh(original, false, 99)
        assertTrue(sent.isEmpty())
        queue.refresh(original, true, 100)
        queue.refresh(original.copy(), true, 101)
        queue.refresh(original, false, 102)
        queue.refresh(original, true, 103)
        val (token, timeout) = sent.single()
        assertEquals(200L, timeout)
        assertEquals(token, UUID.fromString(token).toString())
        assertSame(original, queue.take(token, original.copy(), 120))
        queue.refresh(original, true, 130)
        assertNull(queue.take(token, original, 140))
        assertEquals(1, sent.size)
        assertEquals(listOf(token), released)
        assertEquals(1, hidden)
    }

    @Test fun aLeaseReplacementWithIdenticalCountAndDeadlineRotatesTheHandleWithoutASecondSlot() {
        queue.refresh(original, true, 100)
        val first = sent.single().first
        val replacement = original.copy(revision = 3)
        queue.refresh(replacement, true, 101)
        val next = sent.last().first
        assertNotEquals(first, next)
        assertEquals(listOf(first), released)
        assertEquals(0, hidden)
        assertNull(queue.take(first, replacement, 110))
        assertSame(replacement, queue.take(next, replacement, 110))
    }

    @Test fun aTapMustMatchTheLiveOwnerAuthenticationEpochRevisionAndSummaryEvenBeforeRefresh() {
        val changes =
            listOf(
                original.copy(owner = Any()),
                original.copy(authentication = 10),
                original.copy(epoch = 5),
                original.copy(revision = 3),
                original.copy(count = 2),
                original.copy(expiresAt = 301),
                null,
            )
        for (current in changes) {
            queue.refresh(original, true, 100)
            val token = sent.last().first
            assertNull(queue.take(token, current, 101))
            assertNull(queue.take(token, original, 102))
        }
        assertEquals(changes.size, hidden)
    }

    @Test fun clearingOnLockOrWithdrawalInvalidatesATapWaitingForDirectoryEvenAfterReturn() {
        queue.refresh(original, true, 100)
        val selected = checkNotNull(queue.take(sent.single().first, original, 101))
        assertTrue(queue.stillSelected(selected, original, 102))
        assertFalse(queue.stillSelected(selected, original.copy(epoch = 5), 102))
        assertFalse(queue.stillSelected(selected, original, 300))
        queue.clear()
        queue.refresh(original, true, 120)
        assertFalse(queue.stillSelected(selected, original, 121))
        assertTrue(sent.first().first != sent.last().first)
    }

    @Test fun aNewProcessCannotRestoreARouteAndNoTapCanOutliveItsDeadline() {
        queue.refresh(original, true, 100)
        val token = sent.single().first
        val fresh = MobileHandoffNoticeQueue<Any>({ _, _ -> true }, {}, {})
        fresh.refresh(original, true, 101)
        assertNull(fresh.take(token, original, 102))
        assertNull(queue.take(token, original, 300))
        queue.refresh(original, true, 300)
        queue.refresh(original.copy(count = 0), true, 100)
        assertEquals(1, sent.size)
        assertEquals(1, hidden)
    }

    @Test fun anAlreadyResumedChatCanTakeTheRequestBeforeTheNotificationOpensIt() {
        queue.refresh(original, true, 100)
        val selected = checkNotNull(queue.take(sent.single().first, original, 110))
        queue.refresh(null, false, 111)
        assertFalse(queue.stillSelected(selected, null, 112))
        assertFalse(queue.stillSelected(selected, original, 113))
        queue.refresh(original.copy(revision = 3), false, 114)
        assertEquals(1, sent.size)
    }

    @Test fun removingTheLastItemOrFailingToReplaceItRevokesThePreviousNotification() {
        queue.refresh(original, true, 100)
        queue.refresh(null, true, 101)
        assertEquals(1, hidden)
        queue.refresh(original.copy(revision = 3), true, 102)
        allowed = false
        val next = original.copy(revision = 4, count = 2)
        queue.refresh(next, true, 103)
        assertEquals(2, hidden)
        assertEquals(sent.map { it.first }, released)
        assertNull(queue.take(sent.last().first, next, 104))
        allowed = true
        queue.refresh(next, true, 105)
        assertSame(next, queue.take(sent.last().first, next, 106))
    }
}
