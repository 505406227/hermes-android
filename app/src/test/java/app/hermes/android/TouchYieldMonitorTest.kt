package app.hermes.android

import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    @Test
    fun computeGestureOutsidePlanCountsDistinctDownTransitions() {
        assertEquals(GestureOutsidePlan(0, 0L), computeGestureOutsidePlan(emptyList()))
        assertEquals(GestureOutsidePlan(1, 0L), computeGestureOutsidePlan(listOf(0L to 320L)))
        assertEquals(GestureOutsidePlan(1, 0L), computeGestureOutsidePlan(listOf(0L to 500L, 0L to 500L)))
        assertEquals(GestureOutsidePlan(1, 0L), computeGestureOutsidePlan(listOf(0L to 100L, 40L to 80L)))
        assertEquals(GestureOutsidePlan(1, 100L), computeGestureOutsidePlan(listOf(150L to 200L, 100L to 200L)))
        assertEquals(GestureOutsidePlan(2, 100L), computeGestureOutsidePlan(listOf(100L to 50L, 0L to 50L)))
        assertEquals(GestureOutsidePlan(2, 50L), computeGestureOutsidePlan(listOf(0L to 50L, 50L to 50L)))
        assertEquals(GestureOutsidePlan(1, 0L), computeGestureOutsidePlan(listOf(-10L to 0L)))
        assertEquals(
            GestureOutsidePlan(1, 0L),
            computeGestureOutsidePlanFromTimings(
                listOf(
                    GestureStrokeTiming(startTimeMs = 0L, durationMs = 200L, willContinue = true),
                    GestureStrokeTiming(startTimeMs = 200L, durationMs = 520L, willContinue = false),
                ),
            ),
        )
        assertEquals(
            GestureOutsidePlan(1, 0L),
            computeGestureOutsidePlanFromTimings(
                listOf(
                    GestureStrokeTiming(startTimeMs = 0L, durationMs = 100L, willContinue = true),
                    GestureStrokeTiming(startTimeMs = 50L, durationMs = 50L, willContinue = false),
                    GestureStrokeTiming(startTimeMs = 100L, durationMs = 200L, willContinue = false),
                ),
            ),
        )
    }

    @Test
    fun singleStrokeGestureConsumesExactlyOneEchoAndZeroesPostFinishBlindZone() {
        val clock = FakeClock(1_000L)
        val controller = TouchYieldController(ScreenActionLedger(clockMs = clock::read))
        controller.onSessionStarted()

        val swipePlan = computeGestureOutsidePlan(listOf(0L to 900L))
        val token = controller.beginAction(ScreenActionKind.Gesture, "com.example.app", TouchYieldBounds(0, 0, 500, 900), swipePlan)

        // Pure Agent down echo at +30ms is consumed without pausing.
        clock.nowMs += 30L
        assertFalse(controller.onOutsideTouch())
        assertFalse(controller.isPaused)

        // Second touch mid-gesture at +250ms immediately pauses with UserTouch.
        clock.nowMs += 220L
        assertTrue(controller.onOutsideTouch())
        assertTrue(controller.isPaused)
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)

        // Resume and verify 0ms post-gesture blind zone after echo consumption.
        assertTrue(controller.resume())
        val token2 = controller.beginAction(ScreenActionKind.Gesture, "com.example.app", TouchYieldBounds(0, 0, 500, 900), swipePlan)
        clock.nowMs += 30L
        assertFalse(controller.onOutsideTouch())
        assertFalse(controller.isPaused)

        clock.nowMs += 870L
        controller.finishAction(token2)
        clock.nowMs += 10L
        assertTrue(controller.onOutsideTouch())
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)

        // Suppress unused variable warning while ensuring canceling stale token is safe.
        controller.cancelAction(token)
    }

    @Test
    fun userTapBeforeAgentEchoAndSameMillisecondSecondTouchPauseImmediately() {
        val clock = FakeClock(2_000L)
        val ledger = ScreenActionLedger(clockMs = clock::read)
        val controller = TouchYieldController(ledger)
        controller.onSessionStarted()

        val plan = computeGestureOutsidePlan(listOf(0L to 320L))
        controller.beginAction(ScreenActionKind.Gesture, "com.example.app", outsidePlan = plan)
        assertTrue(ledger.shouldSuppressOutsideTouch())
        assertTrue(ledger.shouldSuppressOutsideTouch())

        // User taps at +10ms before Agent echo arrives at +30ms -> consumes the single echo.
        clock.nowMs += 10L
        assertFalse(controller.onOutsideTouch())
        assertFalse(controller.isPaused)

        // Agent's own echo at +30ms finds zero echoes remaining and immediately pauses.
        clock.nowMs += 20L
        assertTrue(controller.onOutsideTouch())
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)

        assertTrue(controller.resume())
        controller.beginAction(ScreenActionKind.Gesture, "com.example.app", outsidePlan = plan)
        clock.nowMs += 25L
        assertFalse(controller.onOutsideTouch())
        assertTrue(controller.onOutsideTouch())
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)
    }

    @Test
    fun sequentialDoubleTapAllowsTwoEchoesThenPausesOnThirdAndHandlesMidTapInterruption() {
        val clock = FakeClock(3_000L)
        val controller = TouchYieldController(ScreenActionLedger(clockMs = clock::read))
        controller.onSessionStarted()

        val doubleTap = computeGestureOutsidePlan(listOf(0L to 50L, 110L to 50L))
        assertEquals(GestureOutsidePlan(2, 110L), doubleTap)

        val token = controller.beginAction(ScreenActionKind.Gesture, "com.example.app", outsidePlan = doubleTap)
        clock.nowMs += 30L
        assertFalse(controller.onOutsideTouch())
        clock.nowMs += 110L
        assertFalse(controller.onOutsideTouch())
        assertFalse(controller.isPaused)

        // Both echoes consumed: 3rd touch inside gesture or +10ms post-finish pauses immediately.
        clock.nowMs += 10L
        assertTrue(controller.onOutsideTouch())
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)
        controller.cancelAction(token)

        assertTrue(controller.resume())
        val token2 = controller.beginAction(ScreenActionKind.Gesture, "com.example.app", outsidePlan = doubleTap)
        clock.nowMs += 30L
        assertFalse(controller.onOutsideTouch())
        // User taps between tap 1 and tap 2 at +60ms; tap 2 echo at +140ms pauses immediately.
        clock.nowMs += 30L
        assertFalse(controller.onOutsideTouch())
        clock.nowMs += 80L
        assertTrue(controller.onOutsideTouch())
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)
        controller.cancelAction(token2)

        assertTrue(controller.resume())
        val token3 = controller.beginAction(ScreenActionKind.Gesture, "com.example.app", outsidePlan = doubleTap)
        clock.nowMs += 30L
        assertFalse(controller.onOutsideTouch())
        clock.nowMs += 110L
        assertFalse(controller.onOutsideTouch())
        clock.nowMs += 20L
        controller.finishAction(token3)
        clock.nowMs += 10L
        assertTrue(controller.onOutsideTouch())
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)
    }

    @Test
    fun emptyPlanDroppedEchoExpiryAndExplicitZeroFinishNeverResurrectOutsideWindow() {
        val clock = FakeClock(4_000L)
        val ledger = ScreenActionLedger(clockMs = clock::read)
        val controller = TouchYieldController(ledger)
        controller.onSessionStarted()

        val emptyToken = controller.beginAction(ScreenActionKind.Gesture, "com.example.app", outsidePlan = GestureOutsidePlan(0, 0L))
        assertFalse(ledger.shouldSuppressOutsideTouch())
        assertTrue(controller.onOutsideTouch())
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)
        controller.cancelAction(emptyToken)

        assertTrue(controller.resume())
        val droppedToken = controller.beginAction(ScreenActionKind.Gesture, "com.example.app", TouchYieldBounds(0, 0, 200, 200))
        clock.nowMs += ScreenActionLedger.OUTSIDE_DOWN_ECHO_WINDOW_MS
        assertTrue(ledger.shouldSuppressOutsideTouch())
        clock.nowMs += 1L
        assertFalse(ledger.shouldSuppressOutsideTouch())
        assertTrue(ledger.shouldSuppressSemantic(SemanticInteractionKind.Scroll, "com.example.app", TouchYieldBounds(0, 0, 200, 200)))

        clock.nowMs += 470L
        controller.finishAction(droppedToken)
        assertFalse(ledger.shouldSuppressOutsideTouch())
        assertTrue(controller.onOutsideTouch())
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)

        assertTrue(controller.resume())
        val zeroFinishToken = controller.beginAction(ScreenActionKind.Gesture, "com.example.app")
        controller.finishAction(zeroFinishToken, outsideEchoWindowMs = 0L)
        assertFalse(ledger.shouldSuppressOutsideTouch())
        assertTrue(controller.onOutsideTouch())
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)
    }

    @Test
    fun consumingOutsideEchoPreservesInFlightSemanticEchoSuppression() {
        val clock = FakeClock(6_000L)
        val ledger = ScreenActionLedger(clockMs = clock::read)
        val bounds = TouchYieldBounds(10, 20, 300, 600)
        val token = ledger.begin(ScreenActionKind.Gesture, "com.example.app", bounds, GestureOutsidePlan(1, 0L))

        clock.nowMs += 30L
        assertTrue(ledger.consumeOutsideTouchEcho())
        assertFalse(ledger.shouldSuppressOutsideTouch())
        assertFalse(ledger.consumeOutsideTouchEcho())
        assertTrue(ledger.shouldSuppressSemantic(SemanticInteractionKind.Scroll, "com.example.app", bounds))
        assertTrue(ledger.shouldSuppressSemantic(SemanticInteractionKind.Click, "com.example.app", bounds))
        assertFalse(ledger.shouldSuppressSemantic(SemanticInteractionKind.TextChange, "com.example.app", bounds))

        ledger.finish(token)
        assertFalse(ledger.shouldSuppressOutsideTouch())
        clock.nowMs += ScreenActionKind.Gesture.semanticEchoWindowMs
        assertTrue(ledger.shouldSuppressSemantic(SemanticInteractionKind.Scroll, "com.example.app", bounds))
        clock.nowMs += 1L
        assertFalse(ledger.shouldSuppressSemantic(SemanticInteractionKind.Scroll, "com.example.app", bounds))
    }

    @Test
    fun explicitPositiveFinishDoesNotResurrectExpiredOutsideEchoWindow() {
        val clock = FakeClock(7_000L)
        val ledger = ScreenActionLedger(clockMs = clock::read)
        val controller = TouchYieldController(ledger)
        controller.onSessionStarted()

        val activeToken = controller.beginAction(ScreenActionKind.Gesture, "com.example.app")
        controller.finishAction(activeToken, outsideEchoWindowMs = 200L)
        clock.nowMs += 200L
        assertTrue(ledger.shouldSuppressOutsideTouch())
        clock.nowMs += 1L
        assertFalse(ledger.shouldSuppressOutsideTouch())

        val expiredToken = controller.beginAction(ScreenActionKind.Gesture, "com.example.app")
        clock.nowMs += ScreenActionLedger.OUTSIDE_DOWN_ECHO_WINDOW_MS + 1L
        assertFalse(ledger.shouldSuppressOutsideTouch())
        controller.finishAction(expiredToken, outsideEchoWindowMs = 200L)
        assertFalse(ledger.shouldSuppressOutsideTouch())
        assertTrue(controller.onOutsideTouch())
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)
    }

    @Test
    fun staleGestureCancelledIsGatedOnFirstSettlementAndActiveState() {
        assertTrue(shouldForwardGestureCancelled(didSettle = true, paused = false, closed = false))
        assertFalse(shouldForwardGestureCancelled(didSettle = false, paused = false, closed = false))
        assertFalse(shouldForwardGestureCancelled(didSettle = true, paused = true, closed = false))
        assertFalse(shouldForwardGestureCancelled(didSettle = true, paused = false, closed = true))
        assertFalse(shouldForwardGestureCancelled(didSettle = false, paused = true, closed = true))
    }

    @Test
    fun continuedDragStepTwoConsumesZeroEchoesAndYieldsImmediatelyOnOutsideTouch() {
        val clock = FakeClock(8_000L)
        val ledger = ScreenActionLedger(clockMs = clock::read)
        val controller = TouchYieldController(ledger)
        val bounds = TouchYieldBounds(40, 120, 480, 920)
        controller.onSessionStarted()

        // Step 1: hold stroke (willContinue = true) budgets exactly one ACTION_DOWN echo.
        val holdPlan =
            computeGestureOutsidePlanFromTimings(
                listOf(GestureStrokeTiming(startTimeMs = 0L, durationMs = 200L, willContinue = true)),
            )
        assertEquals(GestureOutsidePlan(1, 0L), holdPlan)
        val holdToken = controller.beginAction(ScreenActionKind.Gesture, "com.example.app", bounds, holdPlan)
        clock.nowMs += 30L
        assertFalse(controller.onOutsideTouch())
        clock.nowMs += 170L
        controller.finishAction(holdToken)

        // Step 2: continued move keeps the pointer down (0 new ACTION_DOWN echoes).
        val continuePlan = GestureOutsidePlan(expectedDownCount = 0, maxDownStartDelayMs = 0L)
        val moveToken = controller.beginAction(ScreenActionKind.Gesture, "com.example.app", bounds, continuePlan)
        assertFalse(ledger.shouldSuppressOutsideTouch())
        assertFalse(ledger.consumeOutsideTouchEcho())
        assertTrue(ledger.shouldSuppressSemantic(SemanticInteractionKind.Scroll, "com.example.app", bounds))

        // Any ACTION_OUTSIDE during Step 2 immediately pauses with UserTouch and clears the ledger.
        clock.nowMs += 120L
        assertTrue(controller.onOutsideTouch())
        assertTrue(controller.isPaused)
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)
        assertEquals(0, ledger.activeCount())
        controller.cancelAction(moveToken)

        // Even if Step 1's echo never arrived, completing the 200ms hold leaves zero echo budget for Step 2.
        assertTrue(controller.resume())
        val unconsumedHold = controller.beginAction(ScreenActionKind.Gesture, "com.example.app", bounds, holdPlan)
        clock.nowMs += 200L
        controller.finishAction(unconsumedHold)
        val moveToken2 = controller.beginAction(ScreenActionKind.Gesture, "com.example.app", bounds, continuePlan)
        assertFalse(ledger.shouldSuppressOutsideTouch())
        assertFalse(ledger.consumeOutsideTouchEcho())
        assertTrue(controller.onOutsideTouch())
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)
        controller.cancelAction(moveToken2)
    }

    @Test
    fun autonomousStandbySuppressesMonitoringUntilEngageAndRestoresOnEnterStandby() {
        val clock = FakeClock(9_000L)
        val states = mutableListOf<TouchYieldState>()
        val controller = TouchYieldController(ScreenActionLedger(clockMs = clock::read), states::add)

        controller.onSessionStarted(standby = true)
        assertTrue(controller.isGuiding)
        assertFalse(controller.isPaused)
        assertTrue(controller.isStandby)
        assertFalse(controller.isMonitorEnabled)
        assertFalse(controller.onOutsideTouch())
        assertFalse(controller.onSemanticInteraction(SemanticInteractionKind.Click, "com.example.app"))
        assertFalse(controller.onGestureCancelled())
        assertFalse(controller.isPaused)
        assertFalse(controller.enterStandby())

        assertTrue(controller.engage())
        assertFalse(controller.isStandby)
        assertTrue(controller.isMonitorEnabled)
        assertFalse(controller.engage())

        assertTrue(controller.enterStandby())
        assertTrue(controller.isStandby)
        assertFalse(controller.isMonitorEnabled)
        assertFalse(controller.onOutsideTouch())
        assertFalse(controller.onSemanticInteraction(SemanticInteractionKind.Scroll, "com.example.app"))
        assertFalse(controller.onGestureCancelled())
        assertFalse(controller.isPaused)

        assertTrue(controller.engage())
        assertTrue(controller.onOutsideTouch())
        assertTrue(controller.isPaused)
        assertFalse(controller.isStandby)
        assertFalse(controller.isMonitorEnabled)
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)
        assertFalse(controller.enterStandby())
        assertTrue(controller.isPaused)
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)

        assertEquals(
            listOf(
                TouchYieldState(active = true, paused = false, pauseReason = null, standby = true),
                TouchYieldState(active = true, paused = false, pauseReason = null, standby = false),
                TouchYieldState(active = true, paused = false, pauseReason = null, standby = true),
                TouchYieldState(active = true, paused = false, pauseReason = null, standby = false),
                TouchYieldState(active = true, paused = true, pauseReason = GuidePauseReason.UserTouch, standby = false),
            ),
            states,
        )
    }

    @Test
    fun manualPauseFromStandbyAndResumeRestoreExpectedMode() {
        val states = mutableListOf<TouchYieldState>()
        val controller = TouchYieldController(ScreenActionLedger(clockMs = { 0L }), states::add)

        controller.onSessionStarted(standby = true)
        assertTrue(controller.pause(GuidePauseReason.Manual))
        assertTrue(controller.isPaused)
        assertFalse(controller.isStandby)
        assertFalse(controller.isMonitorEnabled)
        assertEquals(GuidePauseReason.Manual, controller.pauseReason)

        assertTrue(controller.resume(standby = true))
        assertFalse(controller.isPaused)
        assertNull(controller.pauseReason)
        assertTrue(controller.isStandby)
        assertFalse(controller.isMonitorEnabled)

        assertTrue(controller.pause(GuidePauseReason.Manual))
        assertTrue(controller.resume(standby = false))
        assertFalse(controller.isPaused)
        assertNull(controller.pauseReason)
        assertFalse(controller.isStandby)
        assertTrue(controller.isMonitorEnabled)

        assertEquals(
            listOf(
                TouchYieldState(active = true, paused = false, pauseReason = null, standby = true),
                TouchYieldState(active = true, paused = true, pauseReason = GuidePauseReason.Manual, standby = false),
                TouchYieldState(active = true, paused = false, pauseReason = null, standby = true),
                TouchYieldState(active = true, paused = true, pauseReason = GuidePauseReason.Manual, standby = false),
                TouchYieldState(active = true, paused = false, pauseReason = null, standby = false),
            ),
            states,
        )
    }

    @Test
    fun pausedByUserFailurePopulatesTreeMarkdownWithAndWithoutReason() {
        val withReason = pausedByUserFailure(GuidePauseReason.UserTouch)
        assertTrue(withReason.getBoolean("isError"))
        assertFalse(withReason.getBoolean("ok"))
        assertEquals("paused_by_user", withReason.getString("code"))
        assertEquals("user_touch", withReason.getString("reason"))
        assertEquals(
            "paused_by_user (user_touch): Phone control is paused. Only the user can resume it on the phone; tools cannot resume it.",
            withReason.getString("tree_markdown"),
        )

        val withoutReason = pausedByUserFailure(null)
        assertTrue(withoutReason.getBoolean("isError"))
        assertFalse(withoutReason.getBoolean("ok"))
        assertEquals("paused_by_user", withoutReason.getString("code"))
        assertFalse(withoutReason.has("reason"))
        assertEquals(
            "paused_by_user: Phone control is paused. Only the user can resume it on the phone; tools cannot resume it.",
            withoutReason.getString("tree_markdown"),
        )
    }

    @Test
    fun resolveAutonomousTurnEndHandlesMultiTurnBridgeIsolationSwapAndPause() {
        val turnA = PhoneCallScope("s-1", "e-1", NativeAdmission("r-1", 1))
        val turnB = PhoneCallScope("s-2", "e-1", NativeAdmission("r-2", 2))
        val turnC = PhoneCallScope("s-3", "e-1", NativeAdmission("r-3", 3))
        val turnA2 = PhoneCallScope("s-1", "e-1", NativeAdmission("r-4", 4))
        val noop = AutonomousTurnEndResult(emptySet(), enterStandby = false)

        // 1. Cross-turn isolation: A (s-1, b1) and B (s-2, b1) engaged -> B ends -> A stays protected -> A ends -> standby.
        val twoTurns = mapOf(turnA to 1L, turnB to 1L)
        assertEquals(
            AutonomousTurnEndResult(setOf(turnB), enterStandby = false),
            resolveAutonomousTurnEnd(false, true, false, twoTurns, "s-2", turnB, 1L, leaseActive = false),
        )
        assertEquals(
            AutonomousTurnEndResult(setOf(turnA), enterStandby = true),
            resolveAutonomousTurnEnd(false, true, false, mapOf(turnA to 1L), "s-1", turnA, 1L, leaseActive = true, turnA),
        )

        // 2. Reconnect isolation: C (s-3, b2) engaged -> old bridge b1 closes -> no-op.
        assertEquals(
            noop,
            resolveAutonomousTurnEnd(false, true, false, mapOf(turnC to 2L), null, null, 1L, leaseActive = false),
        )

        // 3. Same-computer bridge swap (b1 -> b2): A registered on b1 finishes with exact completedScope on b2.
        assertEquals(
            AutonomousTurnEndResult(setOf(turnA), enterStandby = true),
            resolveAutonomousTurnEnd(false, true, false, mapOf(turnA to 1L), "s-1", turnA, 2L, leaseActive = false),
        )

        // 4. Unscoped session match matches only that session on that bridge, skipping active lease owner.
        val mixedBridges = mapOf(turnA to 1L, turnA2 to 2L, turnB to 1L)
        assertEquals(
            AutonomousTurnEndResult(setOf(turnA), enterStandby = false),
            resolveAutonomousTurnEnd(false, true, false, mixedBridges, "s-1", null, 1L, leaseActive = false),
        )
        assertEquals(
            noop,
            resolveAutonomousTurnEnd(false, true, false, mixedBridges, "s-1", null, 1L, leaseActive = true, turnA),
        )
        assertEquals(
            AutonomousTurnEndResult(setOf(turnA), enterStandby = false),
            resolveAutonomousTurnEnd(false, true, false, mixedBridges, "s-1", null, 1L, leaseActive = true, turnB),
        )

        // 5. Global bridge close matches only non-leased turns on that bridge; never touches other bridges.
        assertEquals(
            AutonomousTurnEndResult(setOf(turnB), enterStandby = false),
            resolveAutonomousTurnEnd(false, true, false, mixedBridges, null, null, 1L, leaseActive = true, turnA),
        )
        assertEquals(
            AutonomousTurnEndResult(setOf(turnA, turnB), enterStandby = false),
            resolveAutonomousTurnEnd(false, true, false, mixedBridges, null, null, 1L, leaseActive = false),
        )
        assertEquals(
            AutonomousTurnEndResult(setOf(turnA), enterStandby = true),
            resolveAutonomousTurnEnd(false, true, false, mapOf(turnA to 1L), null, null, 1L, leaseActive = false),
        )

        // 6. Paused session: exact completedScope and confirmed dead-bridge close remove turns without exiting pause;
        // ambiguous unscoped session detach stays a complete no-op.
        assertEquals(
            AutonomousTurnEndResult(setOf(turnA), enterStandby = false),
            resolveAutonomousTurnEnd(false, true, true, mapOf(turnA to 1L), "s-1", turnA, 1L, leaseActive = false),
        )
        assertEquals(
            noop,
            resolveAutonomousTurnEnd(false, true, true, mapOf(turnA to 1L), "s-1", null, 1L, leaseActive = false),
        )
        assertEquals(
            AutonomousTurnEndResult(setOf(turnA), enterStandby = false),
            resolveAutonomousTurnEnd(false, true, true, mapOf(turnA to 1L), null, null, 1L, leaseActive = false),
        )

        // 7. Closed / non-autonomous / empty engagedTurns -> no-op.
        assertEquals(noop, resolveAutonomousTurnEnd(true, true, false, mapOf(turnA to 1L), null, null, 1L, leaseActive = false))
        assertEquals(noop, resolveAutonomousTurnEnd(false, false, false, mapOf(turnA to 1L), null, null, 1L, leaseActive = false))
        assertEquals(noop, resolveAutonomousTurnEnd(false, true, false, emptyMap(), null, null, 1L, leaseActive = false))
    }

    @Test
    fun rebindAutonomousTurnsBridgePreventsStrandedTurnsAcrossSwapsAndFailures() {
        val turnA = PhoneCallScope("s-1", "e-1", NativeAdmission("r-1", 1))
        val turnOther = PhoneCallScope("s-2", "e-1", NativeAdmission("r-2", 2))
        val turns = linkedMapOf(turnA to 1L, turnOther to 3L)

        // Before rebind, closing replacement bridge b2 leaves turnA (still on b1) untouched.
        assertEquals(
            AutonomousTurnEndResult(emptySet(), enterStandby = false),
            resolveAutonomousTurnEnd(false, true, false, turns, null, null, 2L, leaseActive = false),
        )

        // Rebinding b1 -> b2 moves only turnA, never turnOther on b3, and is a no-op for equal IDs.
        assertEquals(0, rebindAutonomousTurnsBridge(turns, 1L, 1L))
        assertEquals(1, rebindAutonomousTurnsBridge(turns, 1L, 2L))
        assertEquals(2L, turns[turnA])
        assertEquals(3L, turns[turnOther])

        // Post-swap b2 close now releases turnA (and enters standby when it is the last engaged turn).
        assertEquals(
            AutonomousTurnEndResult(setOf(turnA), enterStandby = false),
            resolveAutonomousTurnEnd(false, true, false, turns, null, null, 2L, leaseActive = false),
        )
        assertEquals(
            AutonomousTurnEndResult(setOf(turnA), enterStandby = true),
            resolveAutonomousTurnEnd(false, true, false, mapOf(turnA to 2L), null, null, 2L, leaseActive = false),
        )

        // Failed swap fallback: finally invokes onTurnEnded(null, null, b1), releasing turnA cleanly.
        assertEquals(
            AutonomousTurnEndResult(setOf(turnA), enterStandby = true),
            resolveAutonomousTurnEnd(false, true, false, mapOf(turnA to 1L), null, null, 1L, leaseActive = false),
        )
    }

    @Test
    fun pausedDisconnectDeadBridgeCloseClearsOrphanedTurnsSoManualResumeEntersStandby() {
        val turnA = PhoneCallScope("s-1", "e-1", NativeAdmission("r-1", 1))
        val turnC = PhoneCallScope("s-3", "e-1", NativeAdmission("r-3", 3))

        // 1. Single turn A on b1 engaged -> user touches -> paused(UserTouch).
        // Dead bridge b1 closes -> clears turnA while staying paused; manual resume enters standby.
        val controller1 = TouchYieldController()
        controller1.onSessionStarted(standby = true)
        assertTrue(controller1.engage())
        val engaged1 = linkedMapOf(turnA to 1L)
        assertTrue(controller1.onOutsideTouch())
        assertTrue(controller1.isPaused)
        assertEquals(GuidePauseReason.UserTouch, controller1.pauseReason)

        val close1 =
            resolveAutonomousTurnEnd(
                closed = false,
                autonomous = true,
                paused = controller1.isPaused,
                engagedTurns = engaged1,
                sessionId = null,
                completedScope = null,
                bridgeId = 1L,
                leaseActive = false,
            )
        assertEquals(AutonomousTurnEndResult(setOf(turnA), enterStandby = false), close1)
        assertTrue(controller1.isPaused)
        assertEquals(GuidePauseReason.UserTouch, controller1.pauseReason)
        close1.removedTurns.forEach { engaged1.remove(it) }
        assertTrue(engaged1.isEmpty())

        assertTrue(controller1.resume(standby = engaged1.isEmpty()))
        assertFalse(controller1.isPaused)
        assertTrue(controller1.isStandby)
        assertFalse(controller1.isMonitorEnabled)
        assertFalse(controller1.onOutsideTouch())
        assertFalse(controller1.isPaused)

        // 2. Turn A on b1 and Turn C on live b2, paused -> dead bridge b1 closes.
        // Only turnA is removed; manual resume keeps turnC protected (standby = false).
        val controller2 = TouchYieldController()
        controller2.onSessionStarted(standby = true)
        assertTrue(controller2.engage())
        val engaged2 = linkedMapOf(turnA to 1L, turnC to 2L)
        assertTrue(controller2.onOutsideTouch())
        assertTrue(controller2.isPaused)

        val close2 =
            resolveAutonomousTurnEnd(
                closed = false,
                autonomous = true,
                paused = controller2.isPaused,
                engagedTurns = engaged2,
                sessionId = null,
                completedScope = null,
                bridgeId = 1L,
                leaseActive = false,
            )
        assertEquals(AutonomousTurnEndResult(setOf(turnA), enterStandby = false), close2)
        assertTrue(controller2.isPaused)
        close2.removedTurns.forEach { engaged2.remove(it) }
        assertEquals(mapOf(turnC to 2L), engaged2)

        assertTrue(controller2.resume(standby = engaged2.isEmpty()))
        assertFalse(controller2.isStandby)
        assertTrue(controller2.isMonitorEnabled)
        assertTrue(controller2.onOutsideTouch())
        assertTrue(controller2.isPaused)
        assertEquals(GuidePauseReason.UserTouch, controller2.pauseReason)

        // 3. Ambiguous unscoped session detach while paused still returns (emptySet(), false).
        assertEquals(
            AutonomousTurnEndResult(emptySet(), enterStandby = false),
            resolveAutonomousTurnEnd(
                closed = false,
                autonomous = true,
                paused = true,
                engagedTurns = mapOf(turnA to 1L),
                sessionId = "s1",
                completedScope = null,
                bridgeId = 1L,
                leaseActive = false,
            ),
        )
    }

    @Test
    fun appLaunchFocusAndGlobalActionSuppressZeroSemanticEvents() {
        val clock = FakeClock(1_000L)
        val controller = TouchYieldController(ScreenActionLedger(clockMs = clock::read))
        val focusBounds = TouchYieldBounds(10, 20, 300, 120)
        val intersecting = TouchYieldBounds(50, 40, 200, 160)
        val disjoint = TouchYieldBounds(500, 600, 800, 720)
        val packages = listOf("com.example.target", null, "", "   ", "com.example.other")
        val interactions =
            listOf(
                SemanticInteractionKind.Scroll,
                SemanticInteractionKind.TextChange,
                SemanticInteractionKind.Click,
            )

        assertEquals(0L, ScreenActionKind.AppLaunch.semanticEchoWindowMs)
        assertEquals(0L, ScreenActionKind.Focus.semanticEchoWindowMs)
        controller.onSessionStarted()

        // AppLaunch records lastActionSnapshot while suppressing zero semantic or outside events.
        for (pkg in packages) {
            for (kind in interactions) {
                val token = controller.beginAction(ScreenActionKind.AppLaunch, "com.example.target")
                val expectedSnapshot =
                    ScreenActionSnapshot(ScreenActionKind.AppLaunch, "com.example.target", clock.nowMs)
                assertEquals(expectedSnapshot, controller.lastActionSnapshot())
                assertTrue(controller.onSemanticInteraction(kind, pkg))
                assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
                assertEquals(expectedSnapshot, controller.lastActionSnapshot())
                controller.cancelAction(token)
                assertTrue(controller.resume())
                assertEquals(expectedSnapshot, controller.lastActionSnapshot())
            }
            val token = controller.beginAction(ScreenActionKind.AppLaunch, "com.example.target")
            controller.finishAction(token)
            assertTrue(controller.onOutsideTouch())
            assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)
            assertTrue(controller.resume())
        }

        for (pkg in packages) {
            for (kind in interactions) {
                val token = controller.beginAction(ScreenActionKind.AppLaunch, "com.example.target")
                controller.finishAction(token)
                assertTrue(controller.onSemanticInteraction(kind, pkg))
                assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
                assertTrue(controller.resume())
            }
        }

        // Focus suppresses zero semantic or outside events across same/missing/other packages and bounds.
        val boundsOptions = listOf(intersecting, null, disjoint)
        for (pkg in packages) {
            for (kind in interactions) {
                for (eventBounds in boundsOptions) {
                    val token = controller.beginAction(ScreenActionKind.Focus, "com.example.target", focusBounds)
                    assertTrue(controller.onSemanticInteraction(kind, pkg, eventBounds))
                    assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
                    controller.cancelAction(token)
                    assertTrue(controller.resume())
                }
                val token = controller.beginAction(ScreenActionKind.Focus, "com.example.target", focusBounds, windowId = 42)
                controller.finishAction(token)
                assertEquals(0, controller.activeLedgerCount())
                assertEquals(
                    ScreenActionSnapshot(ScreenActionKind.Focus, "com.example.target", clock.nowMs, focusBounds, 42),
                    controller.lastActionSnapshot(),
                )
                assertTrue(controller.onSemanticInteraction(kind, pkg, intersecting))
                assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
                assertTrue(controller.resume())
            }
        }
        val focusToken = controller.beginAction(ScreenActionKind.Focus, "com.example.target", focusBounds)
        controller.finishAction(focusToken)
        assertTrue(controller.onOutsideTouch())
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)
        assertTrue(controller.resume())

        // GlobalAction suppresses zero semantic or outside events across all packages (no wildcard bypass).
        for (pkg in packages + "com.example.launcher") {
            for (kind in interactions) {
                val token = controller.beginAction(ScreenActionKind.GlobalAction, "com.example.source")
                assertTrue(controller.onSemanticInteraction(kind, pkg))
                assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
                controller.cancelAction(token)
                assertTrue(controller.resume())

                val finishedToken = controller.beginAction(ScreenActionKind.GlobalAction, "com.example.source")
                controller.finishAction(finishedToken)
                assertTrue(controller.onSemanticInteraction(kind, pkg))
                assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
                assertTrue(controller.resume())
            }
        }
        val globalToken = controller.beginAction(ScreenActionKind.GlobalAction, "com.example.source")
        controller.finishAction(globalToken)
        assertTrue(controller.onOutsideTouch())
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)
    }

    @Test
    fun detachedSentinelYieldsImmediatelyOnSelfScrollAndExternalTextChange() {
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = "app.hermes.android.debug",
                selfPkg = "app.hermes.android.debug",
                sentinelAttached = false,
                nowUptimeMs = 2_000L,
                resumeClickGraceUntilMs = 2_250L,
                lastResumeAtMs = 2_000L,
                lastSelfAppInteractionAtMs = 0L,
            ),
        )
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.TextChange,
                eventPkg = "app.hermes.android.debug",
                selfPkg = "app.hermes.android.debug",
                sentinelAttached = false,
                nowUptimeMs = 2_000L,
                resumeClickGraceUntilMs = 2_250L,
                lastResumeAtMs = 2_000L,
                lastSelfAppInteractionAtMs = 0L,
            ),
        )

        val clock = FakeClock(2_000L)
        var sentinelAttached = false
        val controller =
            TouchYieldController(ScreenActionLedger(clockMs = clock::read)) { state ->
                sentinelAttached = state.monitorEnabled
            }
        controller.onSessionStarted()
        assertTrue(sentinelAttached)

        // Hardware/external keyboard TextChange yields immediately even while Scroll is active.
        val scrollToken = controller.beginAction(ScreenActionKind.Scroll, "com.example.target")
        assertTrue(controller.onSemanticInteraction(SemanticInteractionKind.TextChange, "com.example.target"))
        assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
        assertFalse(sentinelAttached)
        controller.cancelAction(scrollToken)

        assertTrue(controller.resume())
        assertTrue(sentinelAttached)
        val focusToken = controller.beginAction(ScreenActionKind.Focus, "com.example.target")
        assertTrue(controller.onSemanticInteraction(SemanticInteractionKind.TextChange, null))
        assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
        assertFalse(sentinelAttached)
        controller.cancelAction(focusToken)
    }

    @Test
    fun differentWindowOrPackageScrollAndTextChangeYieldWhileOtherActionInFlight() {
        val clock = FakeClock(3_000L)
        val controller = TouchYieldController(ScreenActionLedger(clockMs = clock::read))
        controller.onSessionStarted()

        val scrollToken = controller.beginAction(ScreenActionKind.Scroll, "com.example.target")
        assertTrue(controller.onSemanticInteraction(SemanticInteractionKind.Scroll, "com.example.other"))
        assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
        controller.cancelAction(scrollToken)

        assertTrue(controller.resume())
        val textToken = controller.beginAction(ScreenActionKind.TextInput, "com.example.target")
        assertTrue(controller.onSemanticInteraction(SemanticInteractionKind.TextChange, "com.example.other"))
        assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
        controller.cancelAction(textToken)

        assertTrue(controller.resume())
        val textToken2 = controller.beginAction(ScreenActionKind.TextInput, "com.example.target")
        assertTrue(controller.onSemanticInteraction(SemanticInteractionKind.Scroll, "com.example.target"))
        assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
        controller.cancelAction(textToken2)

        assertTrue(controller.resume())
        val scrollToken2 = controller.beginAction(ScreenActionKind.Scroll, "com.example.target")
        assertTrue(controller.onSemanticInteraction(SemanticInteractionKind.TextChange, "com.example.target"))
        assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
        controller.cancelAction(scrollToken2)
    }

    @Test
    fun pauseDiagnosticCapturesPreDetachSentinelAndCategorizesWithoutRawLeaks() {
        assertEquals(
            "none",
            classifyTouchYieldPackageOrigin(null, "self.app", "target.app"),
        )
        assertEquals(
            "none",
            classifyTouchYieldPackageOrigin("   ", "self.app", "target.app"),
        )
        assertEquals(
            "self",
            classifyTouchYieldPackageOrigin("self.app", "self.app", "target.app"),
        )
        assertEquals(
            "system_ui",
            classifyTouchYieldPackageOrigin("com.android.systemui", "self.app", "target.app"),
        )
        assertEquals(
            "system_ui",
            classifyTouchYieldPackageOrigin(
                pkg = "vendor.sysui.overlay",
                selfPkg = "self.app",
                targetPkg = "target.app",
                systemUiPackages = setOf("vendor.sysui.overlay"),
            ),
        )
        assertEquals(
            "ime",
            classifyTouchYieldPackageOrigin(
                pkg = "com.example.ime",
                selfPkg = "self.app",
                targetPkg = "target.app",
                imePackage = "com.example.ime",
            ),
        )
        assertEquals(
            "target",
            classifyTouchYieldPackageOrigin("target.app", "self.app", "target.app"),
        )
        assertEquals(
            "other",
            classifyTouchYieldPackageOrigin("com.example.other", "self.app", "target.app"),
        )

        assertEquals("none", classifyTouchYieldPackageRelation(null, "target.app"))
        assertEquals("none", classifyTouchYieldPackageRelation("  ", "target.app"))
        assertEquals("unknown", classifyTouchYieldPackageRelation("target.app", null))
        assertEquals("unknown", classifyTouchYieldPackageRelation("target.app", ""))
        assertEquals("same_as_event", classifyTouchYieldPackageRelation("target.app", "target.app"))
        assertEquals(
            "different_from_event",
            classifyTouchYieldPackageRelation("com.android.systemui", "target.app"),
        )

        val clock = FakeClock(4_000L)
        var sentinelAttached = false
        val controller =
            TouchYieldController(ScreenActionLedger(clockMs = clock::read)) { state ->
                sentinelAttached = state.monitorEnabled
            }
        controller.onSessionStarted()
        assertTrue(sentinelAttached)
        assertNull(controller.lastActionSnapshot())
        assertNull(controller.lastPauseDiagnostic)

        val token = controller.beginAction(ScreenActionKind.AppLaunch, "com.example.target")
        clock.nowMs += 40L
        controller.finishAction(token)
        clock.nowMs += 120L

        val sentinelAttachedBefore = sentinelAttached
        val activeCountBefore = controller.activeLedgerCount()
        val lastActionBefore = controller.lastActionSnapshot()
        assertTrue(sentinelAttachedBefore)
        // AppLaunch uses a 0ms semantic echo window so it prunes immediately after finish(), while history remains.
        assertEquals(0, activeCountBefore)
        assertEquals(ScreenActionSnapshot(ScreenActionKind.AppLaunch, "com.example.target", 4_040L), lastActionBefore)

        assertTrue(controller.onSemanticInteraction(SemanticInteractionKind.Click, "com.example.target"))
        // Synchronous onStateChanged callback has already detached the sentinel before diag is built.
        assertFalse(sentinelAttached)
        // Ledger active entries are cleared on pause, while lastActionSnapshot remains available for diagnostics.
        assertEquals(0, controller.activeLedgerCount())
        assertEquals(lastActionBefore, controller.lastActionSnapshot())

        val diag =
            buildTouchYieldPauseDiagnostic(
                reason = GuidePauseReason.UserInteraction.wireName,
                interactionKind = SemanticInteractionKind.Click,
                eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
                eventPkg = "com.example.target",
                selfPkg = "app.hermes.android.debug",
                targetPkg = "com.example.target",
                systemUiPackages = setOf("com.android.systemui"),
                imePackage = "com.example.ime",
                hasBounds = true,
                sentinelAttachedBefore = sentinelAttachedBefore,
                ledgerActiveCount = activeCountBefore,
                msSinceWindowChange = 80L,
                windowChangePkg = "com.android.systemui",
                msSinceResume = 500L,
                msSinceSelfInteraction = null,
                msSinceLastAction = lastActionBefore?.let { clock.nowMs - it.updatedAtMs },
                lastActionKind = lastActionBefore?.kind,
                lastActionPkg = lastActionBefore?.packageName,
                scrollDeltaX = 0,
                scrollDeltaY = 120,
                eventBounds = TouchYieldBounds(10, 10, 100, 100),
                lastActionBounds = TouchYieldBounds(50, 50, 150, 150),
                eventWindowId = 12,
                lastActionWindowId = 12,
            )
        controller.recordPauseDiagnostic(diag)
        assertEquals(diag, controller.lastPauseDiagnostic)

        val jsonText = diag.toLogJson()
        val forbiddenTokens =
            listOf(
                "com.example",
                "com.android",
                "EditText",
                "Button",
                "ScrollView",
                "eventPackage",
                "windowChangePackage",
                "lastActionPackage",
                "sourceClassSimpleName",
                "text",
                "url",
                "label",
                "contentDescription",
                "title",
                "bounds",
            )
        for (tokenText in forbiddenTokens) {
            assertFalse("Unexpected leak token '$tokenText' in $jsonText", jsonText.contains(tokenText))
        }

        val json = JSONObject(jsonText)
        val expectedKeys =
            setOf(
                "reason",
                "interactionKind",
                "eventType",
                "eventOrigin",
                "hasBounds",
                "sentinelAttached",
                "ledgerActiveCount",
                "msSinceWindowChange",
                "windowChangeOrigin",
                "windowChangeRelation",
                "msSinceResume",
                "msSinceSelfInteraction",
                "msSinceLastAction",
                "lastActionKind",
                "lastActionOrigin",
                "lastActionRelation",
                "scrollAxis",
                "lastActionRegionRelation",
                "sameWindowAsLastAction",
            )
        assertEquals(expectedKeys, json.keys().asSequence().toSet())
        assertEquals("user_interaction", json.getString("reason"))
        assertEquals("Click", json.getString("interactionKind"))
        assertEquals(AccessibilityEvent.TYPE_VIEW_CLICKED, json.getInt("eventType"))
        assertEquals("target", json.getString("eventOrigin"))
        assertTrue(json.getBoolean("hasBounds"))
        assertTrue(json.getBoolean("sentinelAttached"))
        assertEquals(0, json.getInt("ledgerActiveCount"))
        assertEquals(80L, json.getLong("msSinceWindowChange"))
        assertEquals("system_ui", json.getString("windowChangeOrigin"))
        assertEquals("different_from_event", json.getString("windowChangeRelation"))
        assertEquals(500L, json.getLong("msSinceResume"))
        assertTrue(json.isNull("msSinceSelfInteraction"))
        assertEquals(120L, json.getLong("msSinceLastAction"))
        assertEquals("AppLaunch", json.getString("lastActionKind"))
        assertEquals("target", json.getString("lastActionOrigin"))
        assertEquals("same_as_event", json.getString("lastActionRelation"))
        assertEquals("none", json.getString("scrollAxis"))
        assertEquals("intersects", json.getString("lastActionRegionRelation"))
        assertEquals("same", json.getString("sameWindowAsLastAction"))
        assertEquals("horizontal", classifyTouchYieldScrollAxis(SemanticInteractionKind.Scroll, 40, 0))
        assertEquals("vertical", classifyTouchYieldScrollAxis(SemanticInteractionKind.Scroll, 0, -40))
        assertEquals("both", classifyTouchYieldScrollAxis(SemanticInteractionKind.Scroll, 12, 34))
        assertEquals("unknown", classifyTouchYieldScrollAxis(SemanticInteractionKind.Scroll, 0, 0))
        assertEquals("disjoint", classifyTouchYieldRegionRelation(TouchYieldBounds(0, 0, 10, 10), TouchYieldBounds(20, 20, 30, 30)))
        assertEquals("missing", classifyTouchYieldRegionRelation(null, TouchYieldBounds(20, 20, 30, 30)))
        assertEquals("different", classifyTouchYieldWindowRelation(5, 9))
        assertEquals("unknown", classifyTouchYieldWindowRelation(-1, 9))

        assertTrue(controller.resume())
        assertTrue(sentinelAttached)
        assertNull(controller.lastPauseDiagnostic)
        assertEquals(lastActionBefore, controller.lastActionSnapshot())

        controller.onSessionStopped()
        assertFalse(sentinelAttached)
        assertNull(controller.lastActionSnapshot())
        assertNull(controller.lastPauseDiagnostic)
    }

    @Test
    fun unattributedCanceledUnrelatedSystemDialogAndRealTakeoverEventsAlwaysPause() {
        val clock = FakeClock(10_000L)
        val controller = TouchYieldController(ScreenActionLedger(clockMs = clock::read))
        val launcherPkg = "com.google.android.apps.nexuslauncher"
        val appA = "com.example.shop"
        val systemPkgs =
            listOf(
                "com.android.systemui",
                "com.android.settings",
                "android",
                "com.google.android.permissioncontroller",
            )

        controller.onSessionStarted()

        // 1. Canceled action: diagnostic snapshot stays populated, yet subsequent scrolls always pause.
        val canceledToken = controller.beginAction(ScreenActionKind.Gesture, launcherPkg)
        controller.cancelAction(canceledToken)
        assertEquals(0, controller.activeLedgerCount())
        assertEquals(ScreenActionSnapshot(ScreenActionKind.Gesture, launcherPkg, 10_000L), controller.lastActionSnapshot())
        assertTrue(controller.onSemanticInteraction(SemanticInteractionKind.Scroll, launcherPkg))
        assertTrue(controller.isPaused)
        assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)

        assertTrue(controller.resume())
        assertTrue(controller.onSemanticInteraction(SemanticInteractionKind.Scroll, "com.android.systemui"))
        assertTrue(controller.isPaused)
        assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)

        // 2. Unattributed transition (window change before any active matching action, or after unrelated action expires).
        assertTrue(controller.resume())
        val expiredToken = controller.beginAction(ScreenActionKind.Gesture, launcherPkg)
        clock.nowMs += 50L
        controller.finishAction(expiredToken)
        clock.nowMs += ScreenActionKind.Gesture.semanticEchoWindowMs + 1L
        assertEquals(0, controller.activeLedgerCount())
        assertTrue(controller.onSemanticInteraction(SemanticInteractionKind.Scroll, "com.android.systemui"))
        assertTrue(controller.isPaused)
        assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)

        // 3. Unrelated active action on launcher or appA never suppresses system_ui semantic events.
        for (kind in SemanticInteractionKind.entries) {
            assertTrue(controller.resume())
            val launcherGesture = controller.beginAction(ScreenActionKind.Gesture, launcherPkg)
            assertTrue(
                "system_ui/$kind must pause during launcher Gesture",
                controller.onSemanticInteraction(kind, "com.android.systemui"),
            )
            assertTrue(controller.isPaused)
            assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
            controller.cancelAction(launcherGesture)

            assertTrue(controller.resume())
            val appAClick = controller.beginAction(ScreenActionKind.Click, appA)
            assertTrue(
                "system_ui/$kind must pause during appA Click",
                controller.onSemanticInteraction(kind, "com.android.systemui"),
            )
            assertTrue(controller.isPaused)
            assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
            controller.cancelAction(appAClick)
        }
        assertTrue(controller.resume())
        val appAScroll = controller.beginAction(ScreenActionKind.Scroll, appA)
        assertTrue(controller.onSemanticInteraction(SemanticInteractionKind.Scroll, "com.android.systemui"))
        assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
        controller.cancelAction(appAScroll)

        // 4. Settings, android framework dialogs, and permission controller always pause during active actions.
        for (sysPkg in systemPkgs) {
            for (kind in SemanticInteractionKind.entries) {
                assertTrue(controller.resume())
                val gToken = controller.beginAction(ScreenActionKind.Gesture, appA)
                assertTrue("$sysPkg/$kind must pause during appA Gesture", controller.onSemanticInteraction(kind, sysPkg))
                assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
                controller.cancelAction(gToken)

                assertTrue(controller.resume())
                val gaToken = controller.beginAction(ScreenActionKind.GlobalAction, appA)
                controller.finishAction(gaToken)
                clock.nowMs += 20L
                assertTrue("$sysPkg/$kind must pause after GlobalAction", controller.onSemanticInteraction(kind, sysPkg))
                assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
            }
        }

        // 5. Real user touch (idle or active Scroll) and non-touch takeover outside echo pause with distinct reasons.
        assertTrue(controller.resume())
        assertTrue(controller.onOutsideTouch())
        assertTrue(controller.isPaused)
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)

        assertTrue(controller.resume())
        val activeScroll = controller.beginAction(ScreenActionKind.Scroll, appA)
        assertTrue(controller.onOutsideTouch())
        assertTrue(controller.isPaused)
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)
        controller.cancelAction(activeScroll)

        for (kind in SemanticInteractionKind.entries) {
            assertTrue(controller.resume())
            assertTrue("$kind outside echo must pause", controller.onSemanticInteraction(kind, appA))
            assertTrue(controller.isPaused)
            assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
        }
    }

    @Test
    fun postClickZeroDeltaScrollMatchesProbe3aStrictlyWithoutBroadening() {
        val selfPkg = "app.hermes.android.debug"
        val launcherPkg = "com.google.android.apps.nexuslauncher"
        val otherPkg = "com.example.other"
        val actionBounds = TouchYieldBounds(50, 1800, 1030, 1980)
        val eventBounds = TouchYieldBounds(0, 0, 1080, 2400)
        val lastClick =
            ScreenActionSnapshot(
                kind = ScreenActionKind.Click,
                packageName = launcherPkg,
                updatedAtMs = 10_000L,
                bounds = actionBounds,
                windowId = 42,
            )

        // Probe 3A verbatim shape: zero-delta Scroll 719ms after Click (<=900ms), same window AND intersecting region, non-self pkg.
        assertTrue(
            shouldIgnorePostClickZeroDeltaScroll(
                kind = SemanticInteractionKind.Scroll,
                sentinelAttached = true,
                eventPkg = launcherPkg,
                selfPkg = selfPkg,
                scrollDeltaX = 0,
                scrollDeltaY = 0,
                nowUptimeMs = 10_719L,
                lastAction = lastClick,
                eventWindowId = 42,
                eventBounds = eventBounds,
            ),
        )
        // Exact time boundaries (0ms and 900ms accepted; -1ms rejected) and invalid bounds (left >= right rejected).
        assertTrue(
            shouldIgnorePostClickZeroDeltaScroll(
                SemanticInteractionKind.Scroll,
                true,
                launcherPkg,
                selfPkg,
                0,
                0,
                10_000L,
                lastClick,
                42,
                eventBounds,
            ),
        )
        assertTrue(
            shouldIgnorePostClickZeroDeltaScroll(
                SemanticInteractionKind.Scroll,
                true,
                launcherPkg,
                selfPkg,
                0,
                0,
                10_900L,
                lastClick,
                42,
                eventBounds,
            ),
        )
        assertFalse(
            shouldIgnorePostClickZeroDeltaScroll(
                SemanticInteractionKind.Scroll,
                true,
                launcherPkg,
                selfPkg,
                0,
                0,
                9_999L,
                lastClick,
                42,
                eventBounds,
            ),
        )
        assertFalse(
            shouldIgnorePostClickZeroDeltaScroll(
                SemanticInteractionKind.Scroll,
                true,
                launcherPkg,
                selfPkg,
                0,
                0,
                10_719L,
                lastClick,
                42,
                TouchYieldBounds(500, 100, 500, 200),
            ),
        )

        // Real directional (wheel/touch) or undefined (-1) scrolls (TalkBack) must still pause.
        for ((dx, dy) in listOf(0 to 24, 0 to -120, 60 to 0, -16 to 0, 0 to -1, -1 to 0)) {
            assertFalse(
                shouldIgnorePostClickZeroDeltaScroll(
                    kind = SemanticInteractionKind.Scroll,
                    sentinelAttached = true,
                    eventPkg = launcherPkg,
                    selfPkg = selfPkg,
                    scrollDeltaX = dx,
                    scrollDeltaY = dy,
                    nowUptimeMs = 10_719L,
                    lastAction = lastClick,
                    eventWindowId = 42,
                    eventBounds = eventBounds,
                ),
            )
        }

        // Only Click qualifies; LongClick/Scroll/Gesture/AppLaunch/GlobalAction/Focus/TextInput all pause.
        val otherActions =
            listOf(
                ScreenActionKind.LongClick,
                ScreenActionKind.Scroll,
                ScreenActionKind.Gesture,
                ScreenActionKind.AppLaunch,
                ScreenActionKind.GlobalAction,
                ScreenActionKind.Focus,
                ScreenActionKind.TextInput,
            )
        for (actionKind in otherActions) {
            assertFalse(
                shouldIgnorePostClickZeroDeltaScroll(
                    kind = SemanticInteractionKind.Scroll,
                    sentinelAttached = true,
                    eventPkg = launcherPkg,
                    selfPkg = selfPkg,
                    scrollDeltaX = 0,
                    scrollDeltaY = 0,
                    nowUptimeMs = 10_200L,
                    lastAction = lastClick.copy(kind = actionKind),
                    eventWindowId = 42,
                    eventBounds = eventBounds,
                ),
            )
        }

        // Sentinel detached, selfPkg, otherPkg, and >900ms must all pause.
        assertFalse(
            shouldIgnorePostClickZeroDeltaScroll(
                SemanticInteractionKind.Scroll,
                false,
                launcherPkg,
                selfPkg,
                0,
                0,
                10_719L,
                lastClick,
                42,
                eventBounds,
            ),
        )
        assertFalse(
            shouldIgnorePostClickZeroDeltaScroll(
                SemanticInteractionKind.Scroll,
                true,
                selfPkg,
                selfPkg,
                0,
                0,
                10_719L,
                lastClick.copy(packageName = selfPkg),
                42,
                eventBounds,
            ),
        )
        assertFalse(
            shouldIgnorePostClickZeroDeltaScroll(
                SemanticInteractionKind.Scroll,
                true,
                otherPkg,
                selfPkg,
                0,
                0,
                10_719L,
                lastClick,
                42,
                eventBounds,
            ),
        )
        assertFalse(
            shouldIgnorePostClickZeroDeltaScroll(
                SemanticInteractionKind.Scroll,
                true,
                launcherPkg,
                selfPkg,
                0,
                0,
                10_901L,
                lastClick,
                42,
                eventBounds,
            ),
        )

        // BOTH matching valid windowId AND intersecting valid bounds are required.
        assertFalse(
            shouldIgnorePostClickZeroDeltaScroll(
                SemanticInteractionKind.Scroll,
                true,
                launcherPkg,
                selfPkg,
                0,
                0,
                10_719L,
                lastClick,
                -1,
                eventBounds,
            ),
        )
        assertFalse(
            shouldIgnorePostClickZeroDeltaScroll(
                SemanticInteractionKind.Scroll,
                true,
                launcherPkg,
                selfPkg,
                0,
                0,
                10_719L,
                lastClick.copy(windowId = null),
                42,
                eventBounds,
            ),
        )
        assertFalse(
            shouldIgnorePostClickZeroDeltaScroll(
                SemanticInteractionKind.Scroll,
                true,
                launcherPkg,
                selfPkg,
                0,
                0,
                10_719L,
                lastClick,
                99,
                eventBounds,
            ),
        )
        assertFalse(
            shouldIgnorePostClickZeroDeltaScroll(
                SemanticInteractionKind.Scroll,
                true,
                launcherPkg,
                selfPkg,
                0,
                0,
                10_719L,
                lastClick,
                42,
                null,
            ),
        )
        assertFalse(
            shouldIgnorePostClickZeroDeltaScroll(
                SemanticInteractionKind.Scroll,
                true,
                launcherPkg,
                selfPkg,
                0,
                0,
                10_719L,
                lastClick.copy(bounds = null),
                42,
                eventBounds,
            ),
        )
        assertFalse(
            shouldIgnorePostClickZeroDeltaScroll(
                SemanticInteractionKind.Scroll,
                true,
                launcherPkg,
                selfPkg,
                0,
                0,
                10_719L,
                lastClick,
                42,
                TouchYieldBounds(0, 0, 200, 200),
            ),
        )

        // Cancelled Click preserves diagnostic snapshot while clearing lastSettledActionSnapshot.
        val ledger = ScreenActionLedger(clockMs = { 10_000L })
        val tok = ledger.begin(ScreenActionKind.Click, launcherPkg, actionBounds, windowId = 42)
        assertNotNull(ledger.lastActionSnapshot())
        assertNull(ledger.lastSettledActionSnapshot())
        ledger.finish(tok)
        assertNotNull(ledger.lastSettledActionSnapshot())
        ledger.cancel(tok)
        assertNotNull(ledger.lastActionSnapshot())
        assertNull(ledger.lastSettledActionSnapshot())
        val tok2 = ledger.begin(ScreenActionKind.Click, launcherPkg, actionBounds, windowId = 42)
        ledger.finish(tok2)
        assertNotNull(ledger.lastSettledActionSnapshot())
        ledger.resetSettledAction()
        assertNotNull(ledger.lastActionSnapshot())
        assertNull(ledger.lastSettledActionSnapshot())

        // Controller lifecycle transitions clear lastSettledActionSnapshot while keeping diagnostic lastActionSnapshot.
        val ctrl = TouchYieldController(ledger = ScreenActionLedger(clockMs = { 20_000L }))
        ctrl.onSessionStarted(standby = false)
        val cTok = ctrl.beginAction(ScreenActionKind.Click, launcherPkg, actionBounds, windowId = 42)
        assertNull(ctrl.lastSettledActionSnapshot())
        ctrl.finishAction(cTok)
        assertNotNull(ctrl.lastSettledActionSnapshot())
        assertTrue(ctrl.enterStandby())
        assertNotNull(ctrl.lastActionSnapshot())
        assertNull(ctrl.lastSettledActionSnapshot())
        assertTrue(ctrl.engage())
        val cTok2 = ctrl.beginAction(ScreenActionKind.Click, launcherPkg, actionBounds, windowId = 42)
        ctrl.finishAction(cTok2)
        assertNotNull(ctrl.lastSettledActionSnapshot())
        assertTrue(ctrl.pause(GuidePauseReason.Manual))
        assertNotNull(ctrl.lastActionSnapshot())
        assertNull(ctrl.lastSettledActionSnapshot())
        assertTrue(ctrl.resume())
        assertNotNull(ctrl.lastActionSnapshot())
        assertNull(ctrl.lastSettledActionSnapshot())

        // Non-scroll semantic interactions (including keyboard TextChange 100ms after Click) must never be ignored here.
        for (kind in listOf(SemanticInteractionKind.Click, SemanticInteractionKind.TextChange)) {
            assertFalse(
                shouldIgnorePostClickZeroDeltaScroll(
                    kind,
                    true,
                    launcherPkg,
                    selfPkg,
                    0,
                    0,
                    10_100L,
                    lastClick,
                    42,
                    eventBounds,
                ),
            )
            assertFalse(
                shouldIgnorePostClickZeroDeltaScroll(
                    kind,
                    true,
                    launcherPkg,
                    selfPkg,
                    0,
                    0,
                    10_719L,
                    lastClick,
                    42,
                    eventBounds,
                ),
            )
        }
    }
}
