package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayResultOrderTest {
    private val scope = relayScope("test", "rose", "a".repeat(64))
    private val one = RelayItem(relayNonce(), RelayEvent("1".repeat(64), "s1", "reply", 1, 1008, 2000), 2000)
    private val two = one.copy(event = one.event.copy(id = "2".repeat(64), sequence = 2))
    private val three = one.copy(event = one.event.copy(id = "3".repeat(64), sequence = 3))
    private val first = RelayRow(31, 1000.2, "private first")
    private val last = RelayRow(32, 1005.2, "private last")
    private val a = "a".repeat(64)
    private val b = "b".repeat(64)

    private fun stamp(id: Long) = relayStamp(scope, "s1", "row:$id")

    private fun answers(vararg replies: RelayRow) = two.event.answerHistory(replies.toList()).associateBy { stamp(it.id) }

    private fun RelayResultOrder.record(
        item: RelayItem,
        alias: String,
        id: Long? = null,
        state: RelayDisposition = RelayDisposition.Ready,
    ) {
        val association = RelayAssociation(alias, id?.let { resultSubject(item.event.session, stamp(it)) })
        add(RelayPage(1008, 0, mapOf(item.event to state), mapOf(item.event to association)))
    }

    @Test
    fun delayedQueueUsesBothDistinctPhysicalRowsEvenAcrossPagesAndDevices() {
        val rows = answers(first, last)
        val order = RelayResultOrder()
        order.record(one, a)
        order.record(two, b)
        assertTrue(order.candidates(one, rows).isEmpty())
        assertTrue(order.candidates(two, answers(first)).isEmpty())
        assertEquals(listOf(stamp(32)), order.candidates(two, rows))
        order.assigned(two.event, stamp(32))
        assertEquals(listOf(stamp(31)), order.candidates(one, rows))
        val other = RelayResultOrder()
        other.record(one, a)
        other.record(two, b, 32, RelayDisposition.Other)
        assertEquals(listOf(stamp(31)), other.candidates(one, rows))
        assertTrue(other.candidates(one, answers(last)).isEmpty())
        val contradicted = RelayResultOrder()
        contradicted.record(one, a)
        contradicted.record(two, b, 31, RelayDisposition.Other)
        assertTrue(contradicted.candidates(one, rows).isEmpty())
        assertFalse(rows.toString().contains("private"))
    }

    @Test
    fun sameTextAcrossTwoDistinctTurnsDoesNotMergeOrDependOnReceiptSecond() {
        for (at in listOf(1000.8, 1005.2)) {
            val identical = answers(first, RelayRow(32, at, "private first"))
            val order = RelayResultOrder()
            order.record(one, a)
            order.record(two, a)
            assertEquals(listOf(stamp(32)), order.candidates(two, identical))
            order.assigned(two.event, stamp(32))
            assertEquals(listOf(stamp(31)), order.candidates(one, identical))
        }
    }

    @Test
    fun aResealWithNoSecondEqualRowCannotStealAnUnrelatedEarlierOrLaterAnswer() {
        val rows = answers(first, last)
        val order = RelayResultOrder()
        order.record(one, a)
        order.record(two, a)
        assertTrue(order.candidates(two, rows).isEmpty())
        assertEquals(listOf(stamp(32)), order.candidates(one, rows))
        for (state in listOf(RelayDisposition.Read, RelayDisposition.Other)) {
            val after = RelayResultOrder()
            after.record(one, a, 32, state)
            after.record(two, a)
            assertTrue(after.candidates(two, rows).isEmpty())
            val later = RelayRow(33, 1007.0, "unrelated message")
            assertTrue(after.candidates(two, answers(first, last, later)).isEmpty())
            assertEquals(listOf(stamp(32)), after.candidates(one, answers(first, last, later)))
            val actual = RelayRow(33, 1007.0, "private last")
            assertEquals(listOf(stamp(33)), after.candidates(two, answers(first, last, actual)))
        }
    }

    @Test
    fun mixedRewrapAndFreshQueueKeepEachStableSubjectWithOneOwner() {
        val rows = answers(first, last)
        val order = RelayResultOrder()
        order.record(one, a)
        order.record(two, b)
        order.record(three, a)
        assertTrue(order.candidates(three, rows).isEmpty())
        assertEquals(listOf(stamp(32)), order.candidates(two, rows))
        order.assigned(two.event, stamp(32))
        assertEquals(listOf(stamp(31)), order.candidates(one, rows))
        order.assigned(one.event, stamp(31))
        assertTrue(order.candidates(three, rows).isEmpty())
    }

    @Test
    fun oldRelayRetainsNarrowCandidatesAndBindingsNeverMove() {
        val order = RelayResultOrder()
        val rows = answers(first, last)
        assertEquals(listOf(stamp(32)), order.candidates(one, rows))
        assertEquals(listOf(stamp(31)), order.candidates(one.copy(stamp = stamp(31)), rows))
        assertTrue(order.candidates(one.copy(stamp = stamp(31)), answers(last)).isEmpty())
        order.record(one, a, 31)
        order.record(two, b)
        assertEquals(listOf(stamp(32)), order.candidates(two, rows))
        assertTrue(order.candidates(one, answers(last)).isEmpty())
        assertTrue(runCatching { order.assigned(one.event, stamp(32)) }.isFailure)
    }
}
