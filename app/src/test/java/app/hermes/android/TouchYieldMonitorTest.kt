package app.hermes.android

import android.view.accessibility.AccessibilityEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchYieldMonitorTest {
    private class FakeClock(
        var nowMs: Long = 1_000L,
    ) {
        fun read(): Long = nowMs
    }

    @Test
    fun ledgerSuppressesMatchingSelfEchoWithinBoundedWindowAndExpires() {
        val clock = FakeClock(1_000L)
        val ledger = ScreenActionLedger(clockMs = clock::read)
        val box = TouchYieldBounds(100, 200, 300, 280)

        val token = ledger.begin(ScreenActionKind.Click, "com.example.app", box)
        assertTrue(ledger.shouldSuppressSemantic(SemanticInteractionKind.Click, "com.example.app", box))
        assertFalse(ledger.shouldSuppressSemantic(SemanticInteractionKind.TextChange, "com.example.app", box))
        assertFalse(ledger.shouldSuppressOutsideTouch())

        ledger.finish(token)
        clock.nowMs += ScreenActionKind.Click.semanticEchoWindowMs
        assertTrue(ledger.shouldSuppressSemantic(SemanticInteractionKind.Click, "com.example.app", box))

        clock.nowMs += 1L
        assertFalse(ledger.shouldSuppressSemantic(SemanticInteractionKind.Click, "com.example.app", box))
        assertEquals(0, ledger.activeCount())
    }

    @Test
    fun ledgerDoesNotSuppressConcurrentUserActionInDifferentBoundsOrPackage() {
        val clock = FakeClock(2_000L)
        val ledger = ScreenActionLedger(clockMs = clock::read)
        val agentButton = TouchYieldBounds(10, 20, 120, 90)
        val userButton = TouchYieldBounds(400, 900, 620, 980)

        val token = ledger.begin(ScreenActionKind.Click, "com.example.app", agentButton)
        assertFalse(ledger.shouldSuppressSemantic(SemanticInteractionKind.Click, "com.example.app", userButton))
        assertFalse(ledger.shouldSuppressSemantic(SemanticInteractionKind.Click, "com.other.app", agentButton))
        assertTrue(
            ledger.shouldSuppressSemantic(
                SemanticInteractionKind.Click,
                "com.example.app",
                TouchYieldBounds(60, 40, 200, 120),
            ),
        )
        ledger.cancel(token)
        assertFalse(ledger.shouldSuppressSemantic(SemanticInteractionKind.Click, "com.example.app", agentButton))
    }

    @Test
    fun gestureSuppressesOutsideTouchOnlyWhileActiveOrInShortGraceWindow() {
        val clock = FakeClock(5_000L)
        val ledger = ScreenActionLedger(clockMs = clock::read)

        val token = ledger.begin(ScreenActionKind.Gesture, "com.example.app", TouchYieldBounds(0, 0, 100, 100))
        assertTrue(ledger.shouldSuppressOutsideTouch())
        assertTrue(ledger.shouldSuppressSemantic(SemanticInteractionKind.Scroll, "com.example.app"))
        assertFalse(ledger.shouldSuppressSemantic(SemanticInteractionKind.TextChange, "com.example.app"))

        ledger.finish(token)
        clock.nowMs += ScreenActionKind.Gesture.outsideTouchEchoWindowMs
        assertTrue(ledger.shouldSuppressOutsideTouch())

        clock.nowMs += 1L
        assertFalse(ledger.shouldSuppressOutsideTouch())
        assertTrue(ledger.shouldSuppressSemantic(SemanticInteractionKind.Scroll, "com.example.app"))

        clock.nowMs += ScreenActionKind.Gesture.semanticEchoWindowMs
        assertFalse(ledger.shouldSuppressSemantic(SemanticInteractionKind.Scroll, "com.example.app"))
    }

    @Test
    fun ledgerCapsEntriesAndInFlightLifetime() {
        val clock = FakeClock(10_000L)
        val ledger = ScreenActionLedger(clockMs = clock::read, maxEntries = 3)
        val tokens = (1..5).map { idx -> ledger.begin(ScreenActionKind.TextInput, "pkg.$idx") }
        assertEquals(3, ledger.activeCount())
        assertFalse(ledger.shouldSuppressSemantic(SemanticInteractionKind.TextChange, "pkg.1"))
        assertFalse(ledger.shouldSuppressSemantic(SemanticInteractionKind.TextChange, "pkg.2"))
        assertTrue(ledger.shouldSuppressSemantic(SemanticInteractionKind.TextChange, "pkg.5"))
        assertEquals(5L, tokens.last())

        clock.nowMs += ScreenActionLedger.DEFAULT_IN_FLIGHT_MAX_MS + 1L
        assertEquals(0, ledger.activeCount())
        assertFalse(ledger.shouldSuppressSemantic(SemanticInteractionKind.TextChange, "pkg.5"))
    }

    @Test
    fun outsideTouchPausesWithUserTouchAndPreservesTaskProgress() {
        val clock = FakeClock(1_000L)
        val states = mutableListOf<TouchYieldState>()
        val controller = TouchYieldController(ScreenActionLedger(clockMs = clock::read), states::add)
        var taskStep = 3
        val unrelatedRemoteTaskRunning = true

        controller.onSessionStarted()
        assertTrue(controller.isMonitorEnabled)
        assertTrue(controller.onOutsideTouch())
        assertTrue(controller.isGuiding)
        assertTrue(controller.isPaused)
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)
        assertFalse(controller.isMonitorEnabled)
        assertEquals(3, taskStep)
        assertTrue(unrelatedRemoteTaskRunning)

        val err = controller.pausedError()
        assertTrue(err.getBoolean("isError"))
        assertFalse(err.getBoolean("ok"))
        assertEquals("paused_by_user", err.getString("code"))
        assertEquals("user_touch", err.getString("reason"))

        // Second touch while paused is a no-op and never overwrites the pause reason.
        assertFalse(controller.onOutsideTouch())
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)

        // Advance time far beyond echo/idle limits: never auto-resumes.
        clock.nowMs += 600_000L
        assertTrue(controller.isPaused)
        assertFalse(controller.isMonitorEnabled)

        assertTrue(controller.resume())
        assertFalse(controller.isPaused)
        assertNull(controller.pauseReason)
        assertTrue(controller.isMonitorEnabled)
        taskStep++
        assertEquals(4, taskStep)
        assertEquals(
            listOf(
                TouchYieldState(active = true, paused = false, pauseReason = null),
                TouchYieldState(active = true, paused = true, pauseReason = GuidePauseReason.UserTouch),
                TouchYieldState(active = true, paused = false, pauseReason = null),
            ),
            states,
        )
    }

    @Test
    fun nonEchoSemanticInteractionAndGestureCancelledPauseImmediately() {
        val clock = FakeClock(1_000L)
        val controller = TouchYieldController(ScreenActionLedger(clockMs = clock::read))
        controller.onSessionStarted()

        val clickToken = controller.beginAction(ScreenActionKind.Click, "com.example.app", TouchYieldBounds(0, 0, 50, 50))
        controller.finishAction(clickToken)
        assertFalse(
            controller.onSemanticInteraction(
                SemanticInteractionKind.Click,
                "com.example.app",
                TouchYieldBounds(0, 0, 50, 50),
            ),
        )
        assertFalse(controller.isPaused)

        assertTrue(
            controller.onSemanticInteraction(
                SemanticInteractionKind.Scroll,
                "com.example.app",
                TouchYieldBounds(0, 300, 1000, 1400),
            ),
        )
        assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
        assertEquals("user_interaction", controller.pausedError().getString("reason"))

        assertTrue(controller.resume())
        assertTrue(controller.onGestureCancelled())
        assertEquals(GuidePauseReason.GestureCancelled, controller.pauseReason)
        assertEquals("gesture_cancelled", controller.pausedError().getString("reason"))
        assertFalse(controller.onGestureCancelled())
    }

    @Test
    fun monitorAndResumeStayInactiveWhenStoppedOrNotPaused() {
        val controller = TouchYieldController(ScreenActionLedger(clockMs = { 0L }))
        assertFalse(controller.isMonitorEnabled)
        assertFalse(controller.resume())
        assertFalse(controller.pause())
        assertFalse(controller.onOutsideTouch())
        assertFalse(controller.onSemanticInteraction(SemanticInteractionKind.Click, "com.example.app"))
        assertFalse(controller.onGestureCancelled())

        controller.onSessionStarted()
        assertTrue(controller.isMonitorEnabled)
        assertFalse(controller.resume())

        controller.onSessionStopped()
        assertFalse(controller.isGuiding)
        assertFalse(controller.isPaused)
        assertNull(controller.pauseReason)
        assertFalse(controller.isMonitorEnabled)
        assertFalse(controller.resume())
    }

    @Test
    fun semanticEventTypesAreEnabledOnlyWhileGuidingAndUnpaused() {
        val base = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOWS_CHANGED
        val enabled = computeTouchYieldEventTypes(base, base, enabled = true)
        assertEquals(base or SEMANTIC_INTERACTION_EVENT_MASK, enabled)
        assertEquals(base, computeTouchYieldEventTypes(enabled, base, enabled = false))
        assertEquals(SemanticInteractionKind.Click, semanticInteractionKindForEvent(AccessibilityEvent.TYPE_VIEW_CLICKED))
        assertEquals(SemanticInteractionKind.Scroll, semanticInteractionKindForEvent(AccessibilityEvent.TYPE_VIEW_SCROLLED))
        assertEquals(SemanticInteractionKind.TextChange, semanticInteractionKindForEvent(AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED))
        assertNull(semanticInteractionKindForEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED))
    }
}
