package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalQueueActionTest {
    private val account = TaskOwner("https://one.test", "user", 4, 3, "agent", 6, 1L to 5L)
    private val entries = listOf(QueuedPrompt("a", "甲"), QueuedPrompt("b", "乙"), QueuedPrompt("c", "丙"))

    private fun original(messages: List<QueuedPrompt> = entries) =
        SessionState("local").apply {
            botProfile = "agent"
            sessionId = "s"
            saveComposer(ComposerQueue(messages, paused = true), draft = "下一条草稿")
        }

    private fun second(s: SessionState) =
        LocalQueueAction(
            TaskLocation.capture(account, s, 9),
            s.queue,
            LocalQueueOperation.SendOne,
            s.queue.entries[1],
            5,
            null,
        )

    @Test fun sendingTheSecondMessagePreservesFirstThirdAndEditorEvenAfterSuccessOrFailure() {
        val s = original()
        val action = second(s)
        assertSame(entries[1], action.single(s))
        assertSame(entries[0], s.resumableQueueHead())
        val remaining = action.remainingAfterSingle()
        assertEquals(listOf(entries[0], entries[2]), remaining.entries)
        assertTrue(remaining.paused)
        assertTrue(s.saveComposer(remaining))
        assertEquals("下一条草稿", s.input)
        assertNull(action.single(s))
        for (status in listOf("completed", "failed", "interrupted", "unknown")) {
            assertTrue(remaining.afterTurn(status, "b").paused)
            assertEquals(listOf(entries[0], entries[2]), remaining.afterTurn(status, "b").entries)
        }
        assertTrue(action.admission(Result.success(Unit), true) is TaskReceipt.Acknowledged)
        assertTrue(action.admission(Result.success(Unit), false) is TaskReceipt.Unconfirmed)
        assertTrue(action.admission(Result.failure(NativeTurnUnconfirmed()), true) is TaskReceipt.Unconfirmed)
    }

    @Test fun sameIdOrOldClickDoesNotAuthorizeAChangedSessionOrQueue() {
        val s = original()
        val selected = second(s)
        assertNull(selected.single(original()))
        s.saveComposer(s.queue.move("c", "a"))
        assertNull(selected.single(s))
        s.saveComposer(s.queue.copy(entries = entries))
        assertNull(selected.single(s))
        assertNull(second(s).copy(entry = entries[1].copy(text = "changed")).single(s))
        val changed = second(s)
        s.holdForAccessLoss()
        assertNull(changed.single(s))
    }

    @Test fun routeLossOrSwitchPausesPendingInputAndAReconnectDoesNotUnparkIt() {
        val session = original()
        session.saveComposer(session.queue.copy(paused = false))
        val guard = QueueRouteGuard(4)
        guard.changed(4, listOf(session))
        assertFalse(session.queue.paused)
        guard.changed(5, listOf(session))
        assertTrue(session.queue.paused)
        guard.changed(6, listOf(session))
        assertTrue(session.queue.paused)
        assertNull(session.queueDispatch(true, NativeSessionActivity.Idle))
        assertEquals("下一条草稿", session.input)
        assertEquals(entries, session.queue.entries)
    }

    @Test fun paletteInterjectionDoesNotReplaceASeparateDraftOrReleaseWaitingMessages() {
        val item = QueuedPrompt("draft", "与原稿相同", separateDraft = true)
        val queue = ComposerQueue(entries, paused = true, steering = SteeringPrompt(item, null))
        for (delivery in SteerDelivery.entries) {
            val settlement = queue.settleSteer(delivery, item.text)
            assertEquals(item.text, settlement.draft)
            assertTrue(settlement.queue.paused)
            assertNull(settlement.queue.steering)
            assertEquals(entries, settlement.queue.entries.filterNot { it.id == item.id })
            val original = settlement.queue.entries.singleOrNull { it.id == item.id }
            if (delivery == SteerDelivery.Accepted) {
                assertNull(original)
            } else {
                assertEquals(item.text, original?.text)
                assertTrue(original?.separateDraft == true)
                assertEquals(delivery == SteerDelivery.Unknown, original?.uncertain)
            }
        }
    }

    @Test fun duplicateUncertainAndDraftOnlyRowsNeverGoToTheWire() {
        for (messages in listOf(
            entries + entries[1],
            listOf(entries[0].copy(uncertain = true), entries[1]),
            listOf(entries[0], entries[1].copy(draftOnly = true)),
            listOf(entries[0], entries[1].copy(id = "")),
        )) {
            val s = original(messages)
            assertNull(second(s).single(s))
        }
        val s = original()
        val choice = second(s)
        s.nativePending = NativeCheckpoint()
        assertNull(choice.single(s))
        s.nativePending = null
        s.live = LiveTurn()
        assertNull(choice.single(s))
        s.live = null
        s.desktopUnconfirmed = true
        assertNull(choice.single(s))
    }
}
