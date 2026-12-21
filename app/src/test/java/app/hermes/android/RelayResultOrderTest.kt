package app.hermes.android

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        order.checkHistory("s1", 4, 4)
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
    fun aSyncBetweenTwoConnectorPostsReplacesTheWholePageSetBeforeAnyRead() =
        runTest {
            val later = two.copy(event = two.event.copy(created = 1009))
            val requests = mutableListOf<Long>()

            fun page(
                item: RelayItem,
                alias: String,
                cursor: Long,
                time: Long,
            ) = RelayPage(
                time,
                cursor,
                mapOf(item.event to RelayDisposition.Ready),
                mapOf(item.event to RelayAssociation(alias, null)),
            )
            val pages =
                settledRelayPages(page(one, a, 0, 1008)) {
                    requests.add(it)
                    if (it == 0L) page(one, a, 1L, 1010) else page(later, b, 0L, 1010)
                }
            assertEquals(listOf(0L, 1L), requests)
            val order = RelayResultOrder()
            pages.forEach(order::add)
            val latest =
                order.answers(later.event) { anchor ->
                    assertEquals(one.event, anchor)
                    listOf(first, last)
                }
            val earlier = order.answers(one.event) { error("Must reuse the same physical snapshot") }
            val now = latest.associateBy { stamp(it.id) }
            assertEquals(2L, order.through(one.event))
            assertEquals(2L, order.through(later.event))
            assertEquals(listOf(stamp(32)), order.candidates(later, now))
            order.assigned(later.event, stamp(32))
            assertNull(order.through(later.event))
            assertEquals(listOf(stamp(31)), order.candidates(one, earlier.associateBy { stamp(it.id) }))
            val backlog = page(one, a, 0, 2000)
            assertEquals(listOf(backlog), settledRelayPages(backlog) { error("Old backlog needs no wait") })
            val prompt = RelayPage(1008, 0, mapOf(one.event.copy(kind = "approval") to RelayDisposition.Ready))
            assertEquals(listOf(prompt), settledRelayPages(prompt) { error("Prompt-only sync needs no wait") })
        }

    @Test
    fun adjacentReceiptSecondsDoNotConsumeASingleOlderReadRowOnAPartialPage() {
        val later = two.copy(event = two.event.copy(created = 1009))
        val order = RelayResultOrder()
        order.record(one, a)
        order.record(later, b)
        val partial = answers(first)
        assertTrue(order.candidates(later, partial).isEmpty())
        assertTrue(order.candidates(one, partial).isEmpty())
        val restored = answers(first, last)
        assertEquals(listOf(stamp(32)), order.candidates(later, restored))
        order.assigned(later.event, stamp(32))
        assertEquals(listOf(stamp(31)), order.candidates(one, restored))
        val enroll = RelayResultOrder(1002.0)
        enroll.record(one, a)
        assertTrue(enroll.candidates(one, partial).isEmpty())
    }

    @Test
    fun anExtraPhysicalAnswerNeverBindsUntilAnIndependentSignalArrives() {
        val order = RelayResultOrder()
        order.record(one, a)
        val rows = answers(first, last)
        assertTrue(order.candidates(one, rows).isEmpty())
        assertTrue(order.incomplete)
        val late = two.copy(event = two.event.copy(created = 1012))
        val retry = RelayResultOrder()
        retry.record(one, a)
        retry.record(late, b)
        assertEquals(listOf(stamp(32)), retry.candidates(late, rows))
        retry.assigned(late.event, stamp(32))
        assertEquals(listOf(stamp(31)), retry.candidates(one, rows))
        assertFalse(retry.incomplete)
        val older = RelayResultOrder(1000.3)
        older.record(one, a)
        assertEquals(listOf(stamp(32)), older.candidates(one, rows))
    }

    @Test
    fun aRepeatOfAnUnboundOldHookCannotConsumeTheNewerVisibleAnswer() {
        val earlier = one.copy(event = one.event.copy(created = 1001))
        for (repeatFirst in listOf(true, false)) {
            val order = RelayResultOrder()
            order.checkHistory("s1", 4, 4)
            val lines = listOf(RelayRow(151, 1000.2, "A"), RelayRow(152, 1005.2, "B"))
            val old = earlier.event.answerHistory(lines).associateBy { stamp(it.id) }
            val full = answers(*lines.toTypedArray())
            order.record(earlier, a)
            order.record(two, if (repeatFirst) a else b)
            order.record(three, if (repeatFirst) b else a)
            val repeated = if (repeatFirst) two else three
            val fresh = if (repeatFirst) three else two
            if (!repeatFirst) assertTrue(order.candidates(repeated, full).isEmpty())
            assertEquals(listOf(stamp(152)), order.candidates(fresh, full))
            order.assigned(fresh.event, stamp(152))
            assertTrue(order.candidates(repeated, full).isEmpty())
            assertEquals(listOf(stamp(151)), order.candidates(earlier, old))
        }
    }

    @Test
    fun aRealThirdTurnWithTheFirstPreviewStillHasItsOwnPhysicalRow() {
        val order = RelayResultOrder()
        val rows = answers(first, last, RelayRow(33, 1006.7, "private first"))
        order.record(one, a)
        order.record(two, b)
        order.record(three, a)
        for ((hint, id) in listOf(three to 33L, two to 32L, one to 31L)) {
            assertEquals(listOf(stamp(id)), order.candidates(hint, rows))
            order.assigned(hint.event, stamp(id))
        }
    }

    @Test
    fun matchingConnectorPreviewsCannotMergeDistinctPhysicalTurnsAcrossReadOrOfflineSync() {
        val prefix = "This is the standard project status section. ".repeat(16)
        val earlier = one.copy(event = one.event.copy(created = 1001))
        val later = two.copy(event = two.event.copy(created = 1006))
        for ((x, y) in listOf(
            prefix + "Total = 17." to prefix + "Total = 18.",
            "[Report](https://example.invalid/a)" to "[Report](https://example.invalid/b)",
        )) {
            val lines = listOf(RelayRow.fromText(2, 1000.2, x), RelayRow.fromText(4, 1005.2, y))
            val delayed = RelayResultOrder()
            delayed.record(one, a)
            delayed.record(two, a)
            val both = answers(*lines.toTypedArray())
            assertEquals(listOf(stamp(4)), delayed.candidates(two, both))
            delayed.assigned(two.event, stamp(4))
            assertEquals(listOf(stamp(2)), delayed.candidates(one, both))
            val newer = later.event.answerHistory(lines).associateBy { stamp(it.id) }
            val older = earlier.event.answerHistory(lines).associateBy { stamp(it.id) }
            for (read in listOf(true, false)) {
                val order = RelayResultOrder()
                if (read) order.record(earlier, a, 2, RelayDisposition.Read) else order.record(earlier, a)
                order.record(later, a)
                assertEquals(listOf(stamp(4)), order.candidates(later, newer))
                order.assigned(later.event, stamp(4))
                assertEquals(listOf(stamp(2)), order.candidates(earlier, older))
            }
        }
    }

    @Test
    fun aRewrappedOldReadCannotBlockANewSignalInEitherOrder() {
        val snapshot = answers(first, last)
        for (repeatedFirst in listOf(true, false)) {
            val order = RelayResultOrder()
            order.record(one, a, 31, RelayDisposition.Read)
            order.record(two, if (repeatedFirst) a else b)
            order.record(three, if (repeatedFirst) b else a)
            val fresh = if (repeatedFirst) three else two
            val repeated = if (repeatedFirst) two else three
            if (!repeatedFirst) assertTrue(order.candidates(repeated, snapshot).isEmpty())
            assertEquals(listOf(stamp(32)), order.candidates(fresh, snapshot))
            order.assigned(fresh.event, stamp(32))
            assertTrue(order.candidates(repeated, snapshot).isEmpty())
        }
    }

    @Test
    fun connectorProsePreservesDistinctPhysicalTurnsAcrossFormattingAndTrailingSilence() {
        val done = "Build complete"
        val lines =
            listOf(
                "**Build complete**",
                "`Build complete`",
                "# Build complete",
                "> Build complete",
                "~~Build complete~~",
                "_Build complete_",
                "Build complete\n\nNO_REPLY",
                "Build complete\r\n[ 静默 ]",
                "Build complete\n---",
                "```txt\nBuild complete\n```",
                "[Build complete](https://example.invalid/demo)",
            )
        val old = one.copy(event = one.event.copy(created = 1001))
        val newer = two.copy(event = two.event.copy(created = 1006))
        val plain = RelayRow.fromText(2, 1000.2, done)
        for (variant in lines) {
            val next = RelayRow.fromText(4, 1005.2, variant)
            val order = RelayResultOrder()
            order.record(old, a, 2, RelayDisposition.Read)
            order.record(newer, a)
            assertEquals(variant, listOf(stamp(4)), order.candidates(newer, answers(plain, next)))
        }
        for (other in listOf("Build complete NO_REPLY", "Build incomplete", "Build complete\nNO_REPLY\nagain")) {
            val order = RelayResultOrder()
            order.record(old, a, 2, RelayDisposition.Read)
            order.record(newer, a)
            assertTrue(order.candidates(newer, answers(plain, RelayRow.fromText(4, 1005.2, other))).isEmpty())
        }
    }

    @Test
    fun lateEnrollmentUsesPriorPositionsWithoutAcknowledgingAnOlderDevicesAnswers() {
        val prefix = "x".repeat(731)
        for ((x, y) in listOf("hello" to "hello", prefix + "17" to prefix + "18")) {
            val rows = answers(RelayRow.fromText(2, 1000.2, x), RelayRow.fromText(4, 1005.2, y))
            val late = RelayResultOrder(1002.0)
            late.record(one, a)
            late.record(two, a)
            assertEquals(listOf(stamp(4)), late.candidates(two, rows))
            late.assigned(two.event, stamp(4))
            assertTrue(late.candidates(one, rows).isEmpty())
            assertTrue(late.candidates(one.copy(stamp = stamp(2)), rows).isEmpty())
            val early = RelayResultOrder()
            early.record(one, a)
            early.record(two, a, 4, RelayDisposition.Read)
            assertEquals(listOf(stamp(2)), early.candidates(one, rows))
            val reverse = RelayResultOrder(1002.0)
            reverse.record(one, a, 2, RelayDisposition.Other)
            reverse.record(two, a)
            assertTrue(reverse.candidates(one, rows).isEmpty())
            assertEquals(listOf(stamp(4)), reverse.candidates(two, rows))
            val single = RelayResultOrder(1002.0)
            single.record(two, a)
            assertEquals(listOf(stamp(4)), single.candidates(two, rows))
        }
    }

    @Test
    fun aMissingEarlierOrLaterCopyRequiresRecoveryBeforeBindingEitherHint() {
        val copy = RelayRow(32, 1005.2, "private first")
        for (only in listOf(first, copy)) {
            val order = RelayResultOrder()
            order.record(one, a)
            order.record(two, a)
            order.checkHistory("s1", 4, 3)
            assertTrue(order.candidates(two, answers(only)).isEmpty())
            assertTrue(order.candidates(one, answers(only)).isEmpty())
            assertTrue(order.incomplete)
            val restored = answers(first, copy)
            assertEquals(listOf(stamp(32)), order.candidates(two, restored))
            order.assigned(two.event, stamp(32))
            assertEquals(listOf(stamp(31)), order.candidates(one, restored))
        }
        val genuineRepeat = RelayResultOrder()
        genuineRepeat.record(one, a)
        genuineRepeat.record(two, a)
        genuineRepeat.checkHistory("s1", 2, 2)
        assertTrue(genuineRepeat.candidates(two, answers(copy)).isEmpty())
        assertEquals(listOf(stamp(32)), genuineRepeat.candidates(one, answers(copy)))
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
