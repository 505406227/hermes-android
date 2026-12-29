package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingMemoryVerificationTest {
    private fun item(id: String): PendingMemoryItem =
        PendingMemoryItem(
            id = id,
            origin = "background_review",
            target = "memory",
            action = "add",
            createdAtSeconds = 1_735_000_000.0,
            summary = "summary-$id",
            stale = false,
            unpinned = false,
            operations =
                listOf(
                    PendingMemoryOperation(
                        action = "add",
                        target = "memory",
                        before = null,
                        after = "after-$id",
                        oldText = null,
                        newText = "new-$id",
                        pinned = true,
                        stale = false,
                    ),
                ),
        )

    @Test
    fun deliveryLossLocksOnlyOriginalItemAndAnyBatchContainingItAndNeverTreatsDisappearanceAsApproved() {
        val itemA = item("aaaaaaaa")
        val itemB = item("bbbbbbbb")
        val initial = PendingMemoryQueueSnapshot(items = listOf(itemA, itemB), resyncSeq = 2, mutationSeq = 1)

        // Delivery loss on approving itemA locks itemA and blocks any batch containing itemA.
        val unknown =
            recordPendingMemoryUnknownOutcome(
                state = initial,
                opSeq = 2,
                attempted = setOf("aaaaaaaa"),
                kind = PendingMemoryOpKind.APPROVE,
            )!!
        assertEquals(setOf("aaaaaaaa"), unknown.blockedIds(listOf("aaaaaaaa")))
        assertEquals(setOf("aaaaaaaa"), unknown.blockedIds(listOf("aaaaaaaa", "bbbbbbbb")))
        assertTrue(unknown.blockedIds(listOf("bbbbbbbb")).isEmpty())
        assertNull(unknown.actionNotice)
        assertTrue(
            unknown.actionError
                .orEmpty()
                .contains("未确认"),
        )
        assertTrue(
            unknown.itemErrors["aaaaaaaa"]
                .orEmpty()
                .contains("禁止重复提交"),
        )

        // Reconciling when itemA disappeared from the queue MUST NOT emit green approved notice,
        // and MUST request refreshing both memory body and pending count.
        val disappeared =
            reconcilePendingMemoryQueueFetch(
                state = unknown.copy(resyncSeq = 3),
                requestSeq = 3,
                fetchedItems = listOf(itemB),
            )!!
        assertTrue(disappeared.shouldRefreshMemoryBody)
        assertEquals(1, disappeared.pendingCount)
        assertNull(disappeared.state.actionNotice)
        assertTrue(
            disappeared.state.actionError
                .orEmpty()
                .contains("aaaaaaaa"),
        )
        assertTrue(
            disappeared.state.actionError
                .orEmpty()
                .contains("仅凭消失无法确认"),
        )
        assertFalse(
            disappeared.state.actionError
                .orEmpty()
                .contains("已批准"),
        )
        assertEquals(listOf("bbbbbbbb"), disappeared.state.items.map { it.id })
    }

    @Test
    fun discardDeliveryLossWithItemStillPresentAndLateResponsesBehaveSafely() {
        val itemA = item("aaaaaaaa")
        val itemB = item("bbbbbbbb")
        val initial = PendingMemoryQueueSnapshot(items = listOf(itemA, itemB), resyncSeq = 4, mutationSeq = 2)

        val unknownDiscard =
            recordPendingMemoryUnknownOutcome(
                state = initial,
                opSeq = 4,
                attempted = setOf("bbbbbbbb"),
                kind = PendingMemoryOpKind.DISCARD,
            )!!
        assertEquals(setOf("bbbbbbbb"), unknownDiscard.blockedIds(listOf("aaaaaaaa", "bbbbbbbb")))

        // Stale response with older sequence MUST be dropped completely.
        assertNull(
            recordPendingMemoryUnknownOutcome(unknownDiscard, opSeq = 3, attempted = setOf("aaaaaaaa"), PendingMemoryOpKind.APPROVE),
        )
        assertNull(
            reconcilePendingMemoryQueueFetch(unknownDiscard, requestSeq = 3, fetchedItems = emptyList()),
        )
        assertNull(
            applyPendingMemoryMutationOutcome(
                state = unknownDiscard,
                opSeq = 3,
                attempted = setOf("bbbbbbbb"),
                kind = PendingMemoryOpKind.DISCARD,
                ok = true,
                count = 1,
                failed = emptyList(),
                warnings = emptyList(),
                remaining = 0,
            ),
        )

        // Fresh queue fetch showing itemB still present reports it honestly and refreshes memory body + count.
        val stillPresent =
            reconcilePendingMemoryQueueFetch(
                state = unknownDiscard.copy(resyncSeq = 5),
                requestSeq = 5,
                fetchedItems = listOf(itemA, itemB),
            )!!
        assertTrue(stillPresent.shouldRefreshMemoryBody)
        assertEquals(2, stillPresent.pendingCount)
        assertNull(stillPresent.state.actionNotice)
        assertTrue(
            stillPresent.state.actionError
                .orEmpty()
                .contains("bbbbbbbb"),
        )
        assertTrue(
            stillPresent.state.actionError
                .orEmpty()
                .contains("仍在待审队列中"),
        )
        assertTrue(
            stillPresent.state.itemErrors["bbbbbbbb"]
                .orEmpty()
                .contains("仍在待审队列中"),
        )

        // Confirmed newer mutation result is never wiped by a subsequent stale fetch.
        val afterConfirm =
            applyPendingMemoryMutationOutcome(
                state = stillPresent.state.copy(resyncSeq = 6),
                opSeq = 6,
                attempted = setOf("aaaaaaaa"),
                kind = PendingMemoryOpKind.APPROVE,
                ok = true,
                count = 1,
                failed = emptyList(),
                warnings = listOf("warn-1"),
                remaining = 1,
            )
        assertNotNull(afterConfirm)
        assertEquals(listOf("bbbbbbbb"), afterConfirm!!.items.map { it.id })
        assertEquals(listOf("warn-1"), afterConfirm.warnings)
        assertNull(reconcilePendingMemoryQueueFetch(afterConfirm, requestSeq = 5, fetchedItems = listOf(itemA, itemB)))
    }

    @Test
    fun okTrueWithZeroCountPartialCountAndBodyRefreshFailureStayHonest() {
        val itemA = item("aaaaaaaa")
        val itemB = item("bbbbbbbb")
        val initial = PendingMemoryQueueSnapshot(items = listOf(itemA, itemB), resyncSeq = 1, mutationSeq = 1)

        // Upstream ok=true, applied=0 (already handled by another client): never drop items or show green success.
        val zeroApprove =
            applyPendingMemoryMutationOutcome(
                state = initial,
                opSeq = 1,
                attempted = setOf("aaaaaaaa"),
                kind = PendingMemoryOpKind.APPROVE,
                ok = true,
                count = 0,
                failed = emptyList(),
                warnings = emptyList(),
                remaining = 2,
            )!!
        assertNull(zeroApprove.actionNotice)
        assertEquals(listOf("aaaaaaaa", "bbbbbbbb"), zeroApprove.items.map { it.id })
        assertTrue(
            zeroApprove.actionError
                .orEmpty()
                .contains("返回 0 项"),
        )

        val zeroDiscard =
            applyPendingMemoryMutationOutcome(
                state = initial,
                opSeq = 1,
                attempted = setOf("bbbbbbbb"),
                kind = PendingMemoryOpKind.DISCARD,
                ok = true,
                count = 0,
                failed = emptyList(),
                warnings = emptyList(),
                remaining = 2,
            )!!
        assertNull(zeroDiscard.actionNotice)
        assertEquals(listOf("aaaaaaaa", "bbbbbbbb"), zeroDiscard.items.map { it.id })
        assertTrue(
            zeroDiscard.actionError
                .orEmpty()
                .contains("返回 0 项"),
        )

        // Partial count (1 < 2) without explicit failed list keeps both items pending refresh verification.
        val partialApprove =
            applyPendingMemoryMutationOutcome(
                state = initial,
                opSeq = 1,
                attempted = setOf("aaaaaaaa", "bbbbbbbb"),
                kind = PendingMemoryOpKind.APPROVE,
                ok = false,
                count = 1,
                failed = emptyList(),
                warnings = emptyList(),
                remaining = 1,
            )!!
        assertNull(partialApprove.actionNotice)
        assertEquals(listOf("aaaaaaaa", "bbbbbbbb"), partialApprove.items.map { it.id })
        assertTrue(
            partialApprove.actionError
                .orEmpty()
                .contains("1 / 2"),
        )

        // Memory body refresh failure appends an unsynced warning exactly once without dropping items.
        val warnedOnce = applyPendingMemoryBodyRefreshFailure(partialApprove)
        val warnedTwice = applyPendingMemoryBodyRefreshFailure(warnedOnce)
        assertEquals(1, warnedTwice.warnings.size)
        assertTrue(
            warnedTwice.warnings
                .single()
                .contains("同步刷新失败"),
        )
        assertEquals(listOf("aaaaaaaa", "bbbbbbbb"), warnedTwice.items.map { it.id })

        // ok=false with failed=[] and count==attempted.size must NEVER drop items or show green success.
        val unconfirmedOkFalse =
            applyPendingMemoryMutationOutcome(
                state = initial,
                opSeq = 1,
                attempted = setOf("aaaaaaaa"),
                kind = PendingMemoryOpKind.APPROVE,
                ok = false,
                count = 1,
                failed = emptyList(),
                warnings = emptyList(),
                remaining = 1,
            )!!
        assertNull(unconfirmedOkFalse.actionNotice)
        assertEquals(listOf("aaaaaaaa", "bbbbbbbb"), unconfirmedOkFalse.items.map { it.id })
        assertTrue(
            unconfirmedOkFalse.actionError
                .orEmpty()
                .contains("未确认批准成功"),
        )
    }
}
