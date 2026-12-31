package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReturnedQueueConflictTest {
    private val photo = ComposerAttachment("image-a", "原图.png", "image/png", 42L)
    private val reply = DraftReply("alpha", "chat", MessageReply("assistant", "原文", 1L, null))
    private val refs = ReferenceSelection(ReferenceTarget("alpha", "work", "chat"), listOf(SessionReference("other", "资料")))
    private val original = QueuedPrompt("same", "原稿", listOf(photo), refs, reply = reply)
    private val checkpoint = NativeCheckpoint(fromQueue = true, attachments = original.attachments, references = refs, reply = reply)
    private val empty = NewChatDraft(ComposerQueue(), "", emptyList())

    private fun reopen(queue: ComposerQueue) = ComposerQueue.decode(queue.encode())

    @Test
    fun keptDraftIsNotProofThatAnIdenticalIncomingSteerWasDelivered() {
        val inFlight = SteeringPrompt(original, 0)
        val pending = empty.copy(queue = ComposerQueue(steering = inFlight))
        val active = inFlight.copy(keptDraft = true)
        val editor = empty.copy(queue = ComposerQueue(steering = active), text = "编辑中")
        val recovered = editor.recover(pending, original.id, null, false)
        assertEquals(active, recovered.queue.steering)
        val held = recovered.queue.entries.single()
        assertNotEquals(original.id, held.id)
        assertTrue(held.uncertain && held.separateDraft)
        assertEquals(original.text, held.text)
        assertEquals(original.attachments, held.attachments)
        assertEquals(original.reply, held.reply)
        val again = recovered.copy(queue = reopen(recovered.queue)).recover(pending, original.id, null, false)
        assertEquals(recovered, again)
        val settled = again.queue.settleSteer(SteerDelivery.Accepted, again.text)
        assertEquals(listOf(held), settled.queue.entries)
        assertEquals(pending, pending.recover(pending, original.id, null, false))
        assertEquals(editor, editor.recover(editor.copy(text = ""), original.id, null, false))
    }

    @Test
    fun aDamagedTransferIsHeldOnceEvenWhenNoSteerWasActive() {
        val damaged = original.copy(attachments = listOf(damagedComposerAttachment))
        val pending = empty.copy(queue = ComposerQueue(steering = SteeringPrompt(damaged, 0)))
        val first = empty.recover(pending, original.id, null, false)
        assertNull(first.queue.steering)
        val held = first.queue.entries.single()
        assertTrue(held.uncertain && held.draftOnly && held.separateDraft)
        assertEquals(damaged.attachments, held.attachments)
        val retry = first.copy(queue = reopen(first.queue)).recover(pending, original.id, null, false)
        assertEquals(first, retry)
        val conflict = pending.recover(pending, original.id, null, false)
        assertEquals(pending.queue.steering, conflict.queue.steering)
        assertEquals(listOf(held), conflict.queue.entries)
    }

    @Test
    fun blankIdsSurviveRepeatedReopensAndDoNotCollapseDifferentInputs() {
        val editor = empty.copy(text = "常驻")
        val row = original.copy(id = " ")
        val extra = row.copy(attachments = listOf(photo.copy(id = "image-b")))
        val pending = empty.copy(queue = ComposerQueue(listOf(row, extra)))
        val first = editor.recover(pending, "", null, false)
        val ids = first.queue.entries.map { it.id }
        assertEquals(2, ids.distinct().size)
        assertTrue(ids.all(String::isNotBlank))
        assertTrue(first.queue.entries.all { it.draftOnly && !it.fromBubble })
        assertEquals(first, editor.recover(pending, "", null, false))
        var current = first
        repeat(3) {
            current = current.copy(queue = reopen(current.queue)).recover(pending, "", null, false)
            assertEquals(first, current)
        }
        val active = empty.copy(queue = ComposerQueue(steering = SteeringPrompt(row, 0)))
        val transfer = editor.recover(active, "", null, false)
        assertEquals(transfer.queue, reopen(transfer.queue))
    }

    @Test
    fun modelSelectionSurvivesBothReceiptPathsWithoutAnIdCollision() {
        val choice = FirstTurnModel("alpha", "provider", "model", "high")
        val other = choice.copy(model = "editor")
        val pending = checkpoint.copy(firstTurn = choice)
        val destination = ComposerQueue(firstTurn = other)
        val held =
            listOf(
                recoverUnsubmittedNativeTurn(pending, original.id, original.text, destination, "", emptyList()),
                recoverDesktopDraft(pending, original.id, original.text, destination, "", emptyList()),
            )
        for (result in held) {
            assertEquals(other, result.queue.firstTurn)
            val entry = result.queue.entries.single()
            assertEquals(choice, entry.firstTurn)
            assertTrue(entry.draftOnly)
            assertEquals(result.queue, reopen(result.queue))
        }
        val direct = pending.copy(fromQueue = false)
        val edit = recoverUnsubmittedNativeTurn(direct, original.id, original.text, ComposerQueue(), "", emptyList())
        assertEquals(original.text, edit.draft)
        assertEquals(choice, reopen(edit.queue).firstTurn)
        val conflict = recoverUnsubmittedNativeTurn(direct, original.id, original.text, destination, "", emptyList())
        assertEquals(other, conflict.queue.firstTurn)
        assertEquals(choice, reopen(conflict.queue).entries.single().firstTurn)
    }

    @Test
    fun identicalBlankInputsRemainIndependentAcrossQueueEditorAndSubmission() {
        val blank = QueuedPrompt("", "重复")
        val pending = empty.copy(queue = ComposerQueue(listOf(blank, blank)), text = blank.text)
        val merged = empty.recover(pending, "", blank, false)
        val ids = merged.queue.entries.map { it.id }
        assertEquals(4, ids.toSet().size)
        assertTrue(merged.queue.entries.all { it.text == blank.text && it.draftOnly })
        val restored = merged.copy(queue = reopen(merged.queue))
        assertEquals(merged, restored.recover(pending, "", blank, false))
        val once = recoverUnsubmittedNativeTurn(NativeCheckpoint(), "", blank.text, ComposerQueue(), "", emptyList())
        val again = recoverUnsubmittedNativeTurn(NativeCheckpoint(), "", blank.text, reopen(once.queue), "", emptyList())
        assertEquals(once, again)
        assertEquals(1, again.queue.entries.size)
    }

    @Test
    fun brokenSourcesNeverReplaceAnExistingEntryWithTheSamePlaceholder() {
        val inputs =
            listOf(
                original.copy(attachments = listOf(damagedComposerAttachment)),
                original.copy(reply = invalidDraftReply),
                original.copy(references = ReferenceSelection(ReferenceTarget("", "", ""), emptyList())),
                original.copy(firstTurn = FirstTurnModel("", "", ""), draftOnly = true),
            )
        for (item in inputs) {
            val editor = empty.copy(queue = ComposerQueue(listOf(item)))
            val restored = editor.recover(empty, original.id, item, true)
            val held = restored.queue.entries.first()
            assertEquals(2, restored.queue.entries.size)
            assertEquals(item, restored.queue.entries.last())
            assertTrue(held.draftOnly && held.separateDraft && !held.fromBubble)
            val again = restored.copy(queue = reopen(restored.queue))
            assertEquals(restored, again.recover(empty, original.id, item, true))
        }
    }

    @Test
    fun damagedSelectionsDoNotProveAnInputMatchAndRetryDoesNotMultiplyTheReturn() {
        val damaged = original.copy(attachments = listOf(damagedComposerAttachment))
        val pending = checkpoint.copy(attachments = emptyList(), uploads = NativeUploadState(damaged = true))
        val queue = ComposerQueue(listOf(damaged))
        val kept = recoverUnsubmittedNativeTurn(pending, original.id, original.text, queue, "", emptyList())
        assertEquals(2, kept.queue.entries.size)
        assertEquals(damaged, kept.queue.entries.last())
        val held = kept.queue.entries.first()
        assertNotEquals(damaged.id, held.id)
        assertTrue(held.draftOnly)
        assertEquals(listOf(damagedComposerAttachment), held.attachments)
        var current = kept.queue
        repeat(3) {
            current = recoverDesktopDraft(pending, original.id, original.text, reopen(current), "", emptyList()).queue
            assertEquals(kept.queue, current)
        }
    }

    private fun recover(
        queue: ComposerQueue,
        desktop: Boolean = false,
    ): UnsubmittedNativeRecovery =
        if (desktop) {
            recoverDesktopDraft(checkpoint, original.id, original.text, queue, "编辑中", emptyList())
        } else {
            recoverUnsubmittedNativeTurn(checkpoint, original.id, original.text, queue, "编辑中", emptyList())
        }

    @Test
    fun bothReceiptPathsKeepEveryConflictingRevisionAcrossTwoReopens() {
        val edits =
            listOf(
                original.copy(text = "修订", uncertain = true),
                original.copy(attachments = listOf(photo.copy(name = "新版.png"))),
                original.copy(references = null),
                original.copy(reply = null),
                original.copy(firstTurn = FirstTurnModel("alpha", "provider", "model"), draftOnly = true),
            )
        for (desktop in listOf(false, true)) {
            for (edit in edits) {
                var queue = ComposerQueue(listOf(edit), resumedTurn = "old")
                val returned = recover(queue, desktop)
                val held = returned.queue.entries.first()
                assertEquals("编辑中", returned.draft)
                assertNotEquals(original.id, held.id)
                assertEquals(held.id, returned.returnedId)
                assertEquals(original.copy(id = held.id, draftOnly = true, separateDraft = true), held)
                assertEquals(listOf(held, edit), returned.queue.entries)
                assertNull(returned.queue.resumedTurn)
                assertTrue(returned.queue.paused && returned.queue.awaitingReview)
                queue = returned.queue
                repeat(2) {
                    queue = reopen(queue)
                    assertEquals(returned.queue, queue)
                    assertEquals(returned, recover(queue, desktop))
                }
            }
        }
    }

    @Test
    fun sameSubmissionKeepsItsReviewFlagsAndDoesNotDuplicate() {
        for (entry in listOf(original, original.copy(uncertain = true), original.copy(draftOnly = true, separateDraft = true))) {
            val queue = ComposerQueue(listOf(entry))
            for (desktop in listOf(false, true)) {
                val kept = recover(queue, desktop)
                assertNull(kept.returnedId)
                assertEquals(entry, reopen(kept.queue).entries.single())
                assertTrue(kept.queue.paused)
            }
            val again = empty.copy(queue = queue).recover(empty, original.id, original, fromQueue = true)
            assertEquals(listOf(entry), reopen(again.queue).entries)
            assertEquals("", again.text)
        }
    }

    @Test
    fun conflictsNeverOverwriteAnActiveSteerOrAnAlreadyEditedReturn() {
        val steering = SteeringPrompt(original.copy(text = "正在插话"), 0)
        val first = recover(ComposerQueue(steering = steering))
        val firstHeld = first.queue.entries.single()
        val edited = firstHeld.copy(text = "另一份改稿")
        val second = recover(first.queue.copy(entries = listOf(edited)))
        val held = second.queue.entries.first()
        assertTrue(held.draftOnly && held.separateDraft)
        assertNotEquals(held.id, edited.id)
        assertNotEquals(held.id, steering.prompt.id)
        val reopened = reopen(second.queue)
        assertEquals(second, recover(reopened))
        val settled = reopened.settleSteer(SteerDelivery.Unknown, "").queue
        assertEquals(listOf(steering.prompt.copy(uncertain = true), held, edited), settled.entries)
    }

    @Test
    fun newChatPreservesBothQueuesAndTheRejectedFirstTurnWithoutCreatingAnotherRetry() {
        val fresh = original.copy(text = "常驻队列", uncertain = true)
        val pending = original.copy(text = "建聊时排队")
        val first = FirstTurnModel("alpha", "provider", "model")
        val editor = NewChatDraft(ComposerQueue(listOf(fresh)), "新正文", listOf(photo))
        val old = empty.copy(queue = ComposerQueue(listOf(pending), firstTurn = first))
        val merged = editor.recover(old, original.id, original, fromQueue = true)
        assertEquals(editor.text, merged.text)
        assertEquals(editor.files, merged.files)
        val rows = merged.queue.entries
        assertEquals(listOf(original.text, fresh.text, pending.text), rows.map { it.text })
        assertEquals(3, rows.map { it.id }.distinct().size)
        assertEquals(fresh, rows[1])
        assertEquals(first, rows.first().firstTurn)
        assertTrue(rows.first().draftOnly && rows.first().separateDraft)
        assertTrue(rows.last().draftOnly && rows.last().separateDraft)
        var reopened = merged
        repeat(2) {
            reopened = reopened.copy(queue = reopen(reopened.queue)).recover(old, original.id, original, fromQueue = true)
            assertEquals(merged, reopened)
        }
    }

    @Test
    fun aMatchingQueuedCopyDoesNotAlsoAppearInAnEmptyEditor() {
        val entry = QueuedPrompt("key", "原稿", uncertain = true)
        val queue = ComposerQueue(listOf(entry))
        val kept = recoverUnsubmittedNativeTurn(NativeCheckpoint(), entry.id, entry.text, queue, "", emptyList())
        assertEquals("", kept.draft)
        assertEquals(listOf(entry), kept.queue.entries)
        val newChat = empty.copy(queue = queue).recover(empty, entry.id, entry.copy(uncertain = false), fromQueue = false)
        assertEquals("", newChat.text)
        val held = newChat.queue.entries.single()
        assertTrue(held.uncertain && held.draftOnly)
    }

    @Test
    fun retryingAReturnDoesNotAddAnotherCopyOfThePendingEditor() {
        val editor = empty.copy(text = "独立草稿")
        val pending = empty.copy(text = "下一条", files = listOf(photo))
        val merged = editor.recover(pending, original.id, original, fromQueue = false)
        assertEquals(listOf(original.text, pending.text), merged.queue.entries.map { it.text })
        assertTrue(merged.queue.entries.all { it.draftOnly })
        val reopened = merged.copy(queue = reopen(merged.queue))
        assertEquals(merged, reopened.recover(pending, original.id, original, fromQueue = false))
    }

    @Test
    fun unrelatedSubmissionsWithIdenticalInputAreStillIndependent() {
        val other = original.copy(id = "other")
        val kept = recover(ComposerQueue(listOf(other)))
        assertNull(kept.returnedId)
        assertEquals(listOf(original, other), reopen(kept.queue).entries)
        assertFalse(kept.queue.awaitingReview)
        assertTrue(kept.queue.paused)
        val same = empty.copy(queue = ComposerQueue(listOf(other))).recover(empty, original.id, original, fromQueue = true)
        assertEquals(kept.queue, same.queue)
    }
}
