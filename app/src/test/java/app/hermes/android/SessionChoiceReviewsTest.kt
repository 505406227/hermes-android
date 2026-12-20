package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionChoiceReviewsTest {
    private val context = OfflineComposerFixture()
    private val ledger get() = SessionChoiceReviews(context, "account-a")
    private val high = DeferredChoice("one", "alpha", "high")
    private val medium = high.copy(effort = "medium")
    private val reported =
        SessionParameterState(
            visible = true,
            provider = "ONE",
            model = "alpha",
            reasoningEffort = "medium",
            canSwitchModel = true,
        )

    @Test fun restartAfterChoosingHighThenMediumOnlyComparesTheMostRecentAcceptedTarget() {
        val older = ledger.start("work", "chat", high)
        assertTrue(older.record())
        val newer = ledger.start("work", "chat", medium)
        assertTrue(newer.record())
        assertTrue(newer.finish(SessionMutationOutcome.Applied(true)))
        assertFalse(older.finish(SessionMutationOutcome.Rejected("迟到的失败")))
        val selected = requireNotNull(ledger.current("work", "chat"))
        assertEquals(ChoiceReview.Waiting, selected.review)
        assertEquals("medium", selected.effort)
        assertEquals(selected, ledger.compare("work", "chat", selected, reported, running = true))
        val stillLow =
            ledger.compare(
                "work",
                "chat",
                selected,
                reported.copy(reasoningEffort = "low"),
                running = false,
            )
        assertEquals(ChoiceReview.Different, stillLow?.review)
        assertNull(ledger.compare("work", "chat", requireNotNull(stillLow), reported, false))
        assertNull(ledger.current("work", "chat"))
    }

    @Test fun anOldReadCannotRemoveTheLatestChoiceEvenWhenItsTextIsIdentical() {
        val first = ledger.start("work", "chat", medium)
        assertTrue(first.record())
        val latest = ledger.start("work", "chat", medium)
        assertTrue(latest.record())
        assertNotEquals(first.target.selectionId, latest.target.selectionId)
        assertEquals(latest.target, ledger.compare("work", "chat", first.target, reported, false))
        assertEquals(latest.target, ledger.current("work", "chat"))
        assertFalse(first.record())
    }

    @Test fun anExplicitRefusalRestoresThePreviousWaitWhileAnUncertainReplyStaysForReview() {
        val first = ledger.start("work", "chat", high)
        assertTrue(first.record())
        assertTrue(first.finish(SessionMutationOutcome.Applied(true)))
        val before = ledger.current("work", "chat")
        val denied = ledger.start("work", "chat", medium)
        assertTrue(denied.record())
        assertTrue(denied.finish(SessionMutationOutcome.Rejected("拒绝")))
        assertEquals(before, ledger.current("work", "chat"))
        val unknown = ledger.start("work", "chat", medium)
        assertTrue(unknown.record())
        assertTrue(unknown.finish(SessionMutationOutcome.UnknownOutcome("断线")))
        assertEquals(ChoiceReview.Unverified, ledger.current("work", "chat")?.review)
        assertEquals(unknown.target, ledger.current("work", "chat"))
    }

    @Test fun confirmationDoesNotAuthorizeAChangeAndOnlyTheRightVerifiedModelClearsTheReview() {
        val model = DeferredChoice("one", "alpha")
        val request = ledger.start("work", "chat", model)
        assertTrue(request.record())
        assertTrue(
            request.finish(
                SessionMutationOutcome.ConfirmationRequired(
                    "alpha",
                    "one",
                    "确认",
                    emptyList(),
                    "local",
                ),
            ),
        )
        assertNull(ledger.current("work", "chat"))
        val confirmed = ledger.start("work", "chat", model)
        assertTrue(confirmed.record())
        assertTrue(
            confirmed.finish(
                SessionMutationOutcome.Applied(SessionModelApplied("alpha", "one", 3L)),
            ),
        )
        val unknown = reported.awaitingModelReadback()
        assertTrue(unknown.canSwitchModel)
        assertTrue(unknown.model.isBlank())
        assertNull(unknown.reasoningEffort)
        assertEquals(
            confirmed.target,
            ledger.compare("work", "chat", confirmed.target, unknown, false),
        )
        assertNull(ledger.compare("work", "chat", confirmed.target, reported, false))
    }

    @Test fun noCrossAccountOrCrossBotRecoveryAndExplicitDeletionRetiresTheOldReceipt() {
        val saved = ledger.start("work", "chat", high)
        val other = ledger.start("other", "chat", medium)
        assertTrue(saved.record())
        assertTrue(other.record())
        assertNull(SessionChoiceReviews(context, "account-b").current("work", "chat"))
        assertNull(ledger.current("work", "other"))
        assertEquals(other.target, ledger.current("other", "chat"))
        ledger.remove("work", setOf("chat"))
        assertFalse(saved.finish(SessionMutationOutcome.Applied(true)))
        assertNull(ledger.current("work", "chat"))
        assertEquals(other.target, ledger.current("other", "chat"))
    }
}
