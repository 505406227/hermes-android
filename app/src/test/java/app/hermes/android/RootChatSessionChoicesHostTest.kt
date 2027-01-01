package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RootChatSessionChoicesHostTest {
    @Test
    fun pendingChoiceDelayUses900msForWaitingAnd250msOtherwise() {
        assertEquals(900L, pendingChoiceRecheckDelayMs(ChoiceReview.Waiting))
        assertEquals(250L, pendingChoiceRecheckDelayMs(ChoiceReview.Unverified))
        assertEquals(250L, pendingChoiceRecheckDelayMs(ChoiceReview.Different))
    }

    @Test
    fun shouldRecheckPendingChoiceBlocksApplyingDifferentLiveAndUnauthorized() {
        val waiting = DeferredChoice("p", "m", review = ChoiceReview.Waiting)
        val unverified = DeferredChoice("p", "m", review = ChoiceReview.Unverified)
        val different = DeferredChoice("p", "m", review = ChoiceReview.Different)

        assertTrue(shouldRecheckPendingChoice(true, false, waiting, null))
        assertTrue(shouldRecheckPendingChoice(true, false, unverified, true))
        assertFalse(shouldRecheckPendingChoice(false, false, waiting, true))
        assertFalse(shouldRecheckPendingChoice(true, true, waiting, true))
        assertFalse(shouldRecheckPendingChoice(true, false, null, true))
        assertFalse(shouldRecheckPendingChoice(true, false, different, true))
        assertFalse(shouldRecheckPendingChoice(true, false, waiting, false))
    }

    @Test
    fun explicitControlAttachIsAlwaysConsumedEvenWhenReadsAreBlocked() {
        val session =
            SessionState("s1").apply {
                botProfile = "alpha"
                sessionId = "sid-1"
            }
        val state = RootChatChoicesState()
        state.requestExplicitControlAttach(session, "alpha", routeEpoch = 4L)
        assertEquals(ExplicitControlAttach("alpha", "sid-1", 4L), state.explicitAttach)

        assertFalse(
            consumeAndEvaluateExplicitAttach(
                choicesState = state,
                canReadSessionControls = false,
                profile = "alpha",
                sessionId = "sid-1",
                routeEpoch = 4L,
                queueEmpty = true,
            ),
        )
        assertNull(state.explicitAttach)

        // Regaining permission must not revive the drained marker.
        assertFalse(
            consumeAndEvaluateExplicitAttach(
                choicesState = state,
                canReadSessionControls = true,
                profile = "alpha",
                sessionId = "sid-1",
                routeEpoch = 4L,
                queueEmpty = true,
            ),
        )
    }

    @Test
    fun explicitControlAttachValidatesSessionProfileEpochAndEmptyQueue() {
        val session =
            SessionState("s1").apply {
                botProfile = "alpha"
                sessionId = "sid-1"
            }
        val state = RootChatChoicesState()

        state.requestExplicitControlAttach(session, "alpha", routeEpoch = 9L)
        assertTrue(
            consumeAndEvaluateExplicitAttach(
                choicesState = state,
                canReadSessionControls = true,
                profile = "alpha",
                sessionId = "sid-1",
                routeEpoch = 9L,
                queueEmpty = true,
            ),
        )
        assertNull(state.explicitAttach)

        state.requestExplicitControlAttach(session, "alpha", routeEpoch = 9L)
        assertFalse(
            consumeAndEvaluateExplicitAttach(
                choicesState = state,
                canReadSessionControls = true,
                profile = "beta",
                sessionId = "sid-1",
                routeEpoch = 9L,
                queueEmpty = true,
            ),
        )
        assertNull(state.explicitAttach)

        state.requestExplicitControlAttach(session, "alpha", routeEpoch = 9L)
        assertFalse(
            consumeAndEvaluateExplicitAttach(
                choicesState = state,
                canReadSessionControls = true,
                profile = "alpha",
                sessionId = "sid-2",
                routeEpoch = 9L,
                queueEmpty = true,
            ),
        )
        assertNull(state.explicitAttach)

        state.requestExplicitControlAttach(session, "alpha", routeEpoch = 9L)
        assertFalse(
            consumeAndEvaluateExplicitAttach(
                choicesState = state,
                canReadSessionControls = true,
                profile = "alpha",
                sessionId = "sid-1",
                routeEpoch = 10L,
                queueEmpty = true,
            ),
        )
        assertNull(state.explicitAttach)

        state.requestExplicitControlAttach(session, "alpha", routeEpoch = 9L)
        assertFalse(
            consumeAndEvaluateExplicitAttach(
                choicesState = state,
                canReadSessionControls = true,
                profile = "alpha",
                sessionId = "sid-1",
                routeEpoch = 9L,
                queueEmpty = false,
            ),
        )
        assertNull(state.explicitAttach)

        session.saveComposer(ComposerQueue(listOf(QueuedPrompt("q1", "queued"))))
        state.requestExplicitControlAttach(session, "alpha", routeEpoch = 9L)
        assertNull(state.explicitAttach)

        val draftSession = SessionState("draft").apply { botProfile = "alpha" }
        state.requestExplicitControlAttach(draftSession, "alpha", routeEpoch = 9L)
        assertNull(state.explicitAttach)
    }
}
