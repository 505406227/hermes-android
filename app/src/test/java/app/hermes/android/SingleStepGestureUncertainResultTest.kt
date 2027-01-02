package app.hermes.android

import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SingleStepGestureUncertainResultTest {
    @Test
    fun returnsNotDispatchedBeforeBeginInputWhenPausedOrClosed() =
        runBlocking {
            var beginInputCalls = 0
            var dispatchCalls = 0
            var finishCalls = 0
            var cancelCalls = 0
            val outcome =
                dispatchGestureWithOutcome(
                    timeoutMs = 500L,
                    isPausedOrClosed = { true },
                    beginInput = {
                        beginInputCalls++
                        true
                    },
                    finishAction = { finishCalls++ },
                    cancelAction = { cancelCalls++ },
                    registerPauseWaiter = {},
                    unregisterPauseWaiter = {},
                    dispatch = { _, _ ->
                        dispatchCalls++
                        true
                    },
                )
            assertEquals(GestureDispatchOutcome.NotDispatched, outcome)
            assertEquals(0, beginInputCalls)
            assertEquals(0, dispatchCalls)
            assertEquals(0, finishCalls)
            assertEquals(0, cancelCalls)
        }

    @Test
    fun returnsNotDispatchedWhenBeginInputRejectsWithoutCallingDispatch() =
        runBlocking {
            var dispatchCalls = 0
            var finishCalls = 0
            var cancelCalls = 0
            val outcome =
                dispatchGestureWithOutcome(
                    timeoutMs = 500L,
                    isPausedOrClosed = { false },
                    beginInput = { false },
                    finishAction = { finishCalls++ },
                    cancelAction = { cancelCalls++ },
                    registerPauseWaiter = {},
                    unregisterPauseWaiter = {},
                    dispatch = { _, _ ->
                        dispatchCalls++
                        true
                    },
                )
            assertEquals(GestureDispatchOutcome.NotDispatched, outcome)
            assertEquals(0, dispatchCalls)
            assertEquals(0, finishCalls)
            assertEquals(1, cancelCalls)
        }

    @Test
    fun returnsNotDispatchedWhenDispatchReturnsFalseWithoutRetrying() =
        runBlocking {
            var dispatchCalls = 0
            var finishCalls = 0
            var cancelCalls = 0
            val outcome =
                dispatchGestureWithOutcome(
                    timeoutMs = 500L,
                    isPausedOrClosed = { false },
                    beginInput = { true },
                    finishAction = { finishCalls++ },
                    cancelAction = { cancelCalls++ },
                    registerPauseWaiter = {},
                    unregisterPauseWaiter = {},
                    dispatch = { _, _ ->
                        dispatchCalls++
                        false
                    },
                )
            assertEquals(GestureDispatchOutcome.NotDispatched, outcome)
            assertEquals(1, dispatchCalls)
            assertEquals(0, finishCalls)
            assertEquals(1, cancelCalls)
        }

    @Test
    fun returnsCompletedOnActiveCallbackAndDispatchesOnce() =
        runBlocking {
            var dispatchCalls = 0
            var finishCalls = 0
            var cancelCalls = 0
            var cancelledForwarded = 0
            val outcome =
                dispatchGestureWithOutcome(
                    timeoutMs = 500L,
                    isPausedOrClosed = { false },
                    beginInput = { true },
                    finishAction = { finishCalls++ },
                    cancelAction = { cancelCalls++ },
                    registerPauseWaiter = {},
                    unregisterPauseWaiter = {},
                    dispatch = { onCompleted, _ ->
                        dispatchCalls++
                        onCompleted()
                        true
                    },
                    onGestureCancelled = { cancelledForwarded++ },
                )
            assertEquals(GestureDispatchOutcome.Completed, outcome)
            assertEquals(1, dispatchCalls)
            assertEquals(1, finishCalls)
            assertEquals(0, cancelCalls)
            assertEquals(0, cancelledForwarded)
        }

    @Test
    fun returnsDispatchedOutcomeUnknownOnPauseAfterDispatchAndIgnoresLateOnCompleted() =
        runBlocking {
            var paused = false
            var dispatchCalls = 0
            var finishCalls = 0
            var cancelCalls = 0
            val waiters = mutableListOf<() -> Unit>()
            var lateCompleted: (() -> Unit)? = null
            val outcome =
                dispatchGestureWithOutcome(
                    timeoutMs = 500L,
                    isPausedOrClosed = { paused },
                    beginInput = { true },
                    finishAction = { finishCalls++ },
                    cancelAction = { cancelCalls++ },
                    registerPauseWaiter = { waiters.add(it) },
                    unregisterPauseWaiter = { waiters.remove(it) },
                    dispatch = { onCompleted, _ ->
                        dispatchCalls++
                        lateCompleted = onCompleted
                        launch {
                            paused = true
                            waiters.toList().forEach { it() }
                        }
                        true
                    },
                )
            lateCompleted?.invoke()
            assertEquals(GestureDispatchOutcome.DispatchedOutcomeUnknown, outcome)
            assertEquals(1, dispatchCalls)
            assertEquals(0, finishCalls)
            assertEquals(1, cancelCalls)
            assertTrue(waiters.isEmpty())
        }

    @Test
    fun returnsDispatchedOutcomeUnknownOnLateOnCompletedAfterPauseWithoutWaiter() =
        runBlocking {
            var paused = false
            var dispatchCalls = 0
            var finishCalls = 0
            var cancelCalls = 0
            val outcome =
                dispatchGestureWithOutcome(
                    timeoutMs = 500L,
                    isPausedOrClosed = { paused },
                    beginInput = { true },
                    finishAction = { finishCalls++ },
                    cancelAction = { cancelCalls++ },
                    registerPauseWaiter = {},
                    unregisterPauseWaiter = {},
                    dispatch = { onCompleted, _ ->
                        dispatchCalls++
                        launch {
                            paused = true
                            onCompleted()
                        }
                        true
                    },
                )
            assertEquals(GestureDispatchOutcome.DispatchedOutcomeUnknown, outcome)
            assertEquals(1, dispatchCalls)
            assertEquals(0, finishCalls)
            assertEquals(1, cancelCalls)
        }

    @Test
    fun returnsDispatchedOutcomeUnknownOnCancelAndForwardsDidSettleOnce() =
        runBlocking {
            var dispatchCalls = 0
            var finishCalls = 0
            var cancelCalls = 0
            val cancelDidSettle = mutableListOf<Boolean>()
            val outcome =
                dispatchGestureWithOutcome(
                    timeoutMs = 500L,
                    isPausedOrClosed = { false },
                    beginInput = { true },
                    finishAction = { finishCalls++ },
                    cancelAction = { cancelCalls++ },
                    registerPauseWaiter = {},
                    unregisterPauseWaiter = {},
                    dispatch = { _, onCancelled ->
                        dispatchCalls++
                        launch { onCancelled() }
                        true
                    },
                    onGestureCancelled = { didSettle -> cancelDidSettle.add(didSettle) },
                )
            assertEquals(GestureDispatchOutcome.DispatchedOutcomeUnknown, outcome)
            assertEquals(1, dispatchCalls)
            assertEquals(0, finishCalls)
            assertEquals(1, cancelCalls)
            assertEquals(listOf(true), cancelDidSettle)
        }

    @Test
    fun returnsDispatchedOutcomeUnknownOnTimeoutAfterDispatchAndIgnoresLateOnCompleted() =
        runBlocking {
            var dispatchCalls = 0
            var finishCalls = 0
            var cancelCalls = 0
            var lateCompleted: (() -> Unit)? = null
            val waiters = mutableListOf<() -> Unit>()
            val outcome =
                dispatchGestureWithOutcome(
                    timeoutMs = 40L,
                    isPausedOrClosed = { false },
                    beginInput = { true },
                    finishAction = { finishCalls++ },
                    cancelAction = { cancelCalls++ },
                    registerPauseWaiter = { waiters.add(it) },
                    unregisterPauseWaiter = { waiters.remove(it) },
                    dispatch = { onCompleted, _ ->
                        dispatchCalls++
                        lateCompleted = onCompleted
                        true
                    },
                )
            lateCompleted?.invoke()
            assertEquals(GestureDispatchOutcome.DispatchedOutcomeUnknown, outcome)
            assertEquals(1, dispatchCalls)
            assertEquals(0, finishCalls)
            assertEquals(1, cancelCalls)
            assertTrue(waiters.isEmpty())
        }

    @Test
    fun resolveSingleStepGestureResultDistinguishesCompletedNotDispatchedAndUnknown() {
        fun accepted() = JSONObject().put("ok", true)

        fun pausedError() = pausedByUserFailure(GuidePauseReason.UserTouch)

        fun notDispatchedError() = computerFailure("gesture_not_dispatched", "Android did not accept the gesture.")

        fun unknownError() = computerFailure("timeout_outcome_unknown", "Gesture outcome is unknown.")

        val completed =
            resolveSingleStepGestureResult(
                outcome = GestureDispatchOutcome.Completed,
                paused = false,
                pausedError = ::pausedError,
                notDispatchedError = ::notDispatchedError,
                unknownError = ::unknownError,
                acceptedResult = ::accepted,
            )
        assertTrue(completed.getBoolean("ok"))

        val notDispatchedActive =
            resolveSingleStepGestureResult(
                outcome = GestureDispatchOutcome.NotDispatched,
                paused = false,
                pausedError = ::pausedError,
                notDispatchedError = ::notDispatchedError,
                unknownError = ::unknownError,
                acceptedResult = ::accepted,
            )
        assertFalse(notDispatchedActive.getBoolean("ok"))
        assertEquals("gesture_not_dispatched", notDispatchedActive.getString("code"))
        assertFalse(notDispatchedActive.getBoolean("input_submitted"))
        assertFalse(notDispatchedActive.has("effect"))
        assertFalse(notDispatchedActive.has("verified"))

        val notDispatchedPaused =
            resolveSingleStepGestureResult(
                outcome = GestureDispatchOutcome.NotDispatched,
                paused = true,
                pausedError = ::pausedError,
                notDispatchedError = ::notDispatchedError,
                unknownError = ::unknownError,
                acceptedResult = ::accepted,
            )
        assertFalse(notDispatchedPaused.getBoolean("ok"))
        assertEquals("paused_by_user", notDispatchedPaused.getString("code"))
        assertEquals("user_touch", notDispatchedPaused.getString("reason"))
        assertFalse(notDispatchedPaused.getBoolean("input_submitted"))
        assertFalse(notDispatchedPaused.has("effect"))
        assertFalse(notDispatchedPaused.has("verified"))
        assertFalse(notDispatchedPaused.has("input_code"))

        val unknownActive =
            resolveSingleStepGestureResult(
                outcome = GestureDispatchOutcome.DispatchedOutcomeUnknown,
                paused = false,
                pausedError = ::pausedError,
                notDispatchedError = ::notDispatchedError,
                unknownError = ::unknownError,
                acceptedResult = ::accepted,
            )
        assertFalse(unknownActive.getBoolean("ok"))
        assertEquals("timeout_outcome_unknown", unknownActive.getString("code"))
        assertTrue(unknownActive.getBoolean("input_submitted"))
        assertEquals("unverifiable", unknownActive.getString("effect"))
        assertFalse(unknownActive.getBoolean("verified"))

        val unknownPaused =
            resolveSingleStepGestureResult(
                outcome = GestureDispatchOutcome.DispatchedOutcomeUnknown,
                paused = true,
                pausedError = ::pausedError,
                notDispatchedError = ::notDispatchedError,
                unknownError = ::unknownError,
                acceptedResult = ::accepted,
            )
        assertFalse(unknownPaused.getBoolean("ok"))
        assertEquals("paused_by_user", unknownPaused.getString("code"))
        assertEquals("user_touch", unknownPaused.getString("reason"))
        assertEquals("timeout_outcome_unknown", unknownPaused.getString("input_code"))
        assertTrue(unknownPaused.getBoolean("input_submitted"))
        assertEquals("unverifiable", unknownPaused.getString("effect"))
        assertFalse(unknownPaused.getBoolean("verified"))
    }

    @Test
    fun returnsNotDispatchedWhenPauseFiresDuringBeginInputWithoutCallingDispatch() =
        runBlocking {
            var dispatchCalls = 0
            var cancelCalls = 0
            val waiters = mutableListOf<() -> Unit>()
            val outcome =
                dispatchGestureWithOutcome(
                    timeoutMs = 500L,
                    isPausedOrClosed = { false },
                    beginInput = {
                        waiters.toList().forEach { it() }
                        true
                    },
                    cancelAction = { cancelCalls++ },
                    registerPauseWaiter = { waiters.add(it) },
                    unregisterPauseWaiter = { waiters.remove(it) },
                    dispatch = { _, _ ->
                        dispatchCalls++
                        true
                    },
                )
            assertEquals(GestureDispatchOutcome.NotDispatched, outcome)
            assertEquals(0, dispatchCalls)
            assertEquals(1, cancelCalls)
            assertTrue(waiters.isEmpty())
        }

    @Test
    fun preservesCallbackOutcomeIfSyncCallbackFiresBeforeDispatchReturnsFalse() =
        runBlocking {
            var activeFinish = 0
            val completed =
                dispatchGestureWithOutcome(
                    timeoutMs = 500L,
                    isPausedOrClosed = { false },
                    beginInput = { true },
                    finishAction = { activeFinish++ },
                    registerPauseWaiter = {},
                    unregisterPauseWaiter = {},
                    dispatch = { onCompleted, _ ->
                        onCompleted()
                        false
                    },
                )
            assertEquals(GestureDispatchOutcome.Completed, completed)
            assertEquals(1, activeFinish)

            var paused = false
            var pausedCancel = 0
            val unknown =
                dispatchGestureWithOutcome(
                    timeoutMs = 500L,
                    isPausedOrClosed = { paused },
                    beginInput = { true },
                    cancelAction = { pausedCancel++ },
                    registerPauseWaiter = {},
                    unregisterPauseWaiter = {},
                    dispatch = { onCompleted, _ ->
                        paused = true
                        onCompleted()
                        false
                    },
                )
            assertEquals(GestureDispatchOutcome.DispatchedOutcomeUnknown, unknown)
            assertEquals(1, pausedCancel)
        }

    @Test
    fun partialFallbackSwipeRemapsNotDispatchedAndForcesInputSubmittedTrue() =
        runBlocking {
            val frame = PhoneFrame(window = 1, display = 0, rotation = 0, elements = emptyList(), packageName = "pkg.demo")

            fun accepted() = JSONObject().put("ok", true)

            fun pausedErr() = pausedByUserFailure(GuidePauseReason.UserTouch)

            fun restrictedErr() = computerFailure("not_allowed", "Restricted.")

            fun notDispatchedErr() =
                computerFailure("gesture_not_dispatched", "Android did not accept the gesture.")

            fun unknownErr() = computerFailure("timeout_outcome_unknown", "Outcome unknown.")

            // Non-paused: rep 0 succeeds, rep 1 returns NotDispatched -> remapped to timeout_outcome_unknown + input_submitted=true.
            var calls = 0
            var lastOutcome: GestureDispatchOutcome? = null
            val activePartial =
                executeFallbackSwipeScroll(
                    initialFrame = frame,
                    step = PhoneStep.Forward,
                    repetitions = 3,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { true },
                    checkSafety = { true },
                    readFrame = { frame },
                    dispatchSwipe = {
                        calls++
                        lastOutcome = if (calls == 1) GestureDispatchOutcome.Completed else GestureDispatchOutcome.NotDispatched
                        lastOutcome == GestureDispatchOutcome.Completed
                    },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    unknownError = {
                        resolveSingleStepGestureResult(
                            outcome = lastOutcome ?: GestureDispatchOutcome.NotDispatched,
                            paused = false,
                            pausedError = ::pausedErr,
                            notDispatchedError = ::notDispatchedErr,
                            unknownError = ::unknownErr,
                            acceptedResult = ::accepted,
                        )
                    },
                    acceptedResult = ::accepted,
                )
            val finalizedActive =
                finalizeFallbackSwipeResult(
                    result = activePartial,
                    lastOutcome = lastOutcome,
                    paused = false,
                    pausedError = ::pausedErr,
                    notDispatchedError = ::notDispatchedErr,
                    unknownError = ::unknownErr,
                    acceptedResult = ::accepted,
                )
            assertEquals(2, calls)
            assertEquals(1, finalizedActive.getInt("steps_executed"))
            assertTrue(finalizedActive.getBoolean("input_submitted"))
            assertEquals("timeout_outcome_unknown", finalizedActive.getString("code"))
            assertEquals("timeout_outcome_unknown", finalizedActive.getString("input_code"))
            assertEquals("unverifiable", finalizedActive.getString("effect"))
            assertFalse(finalizedActive.getBoolean("verified"))

            // Paused on rep 1: preserves paused_by_user while forcing input_submitted=true.
            var pausedCalls = 0
            var pausedFlag = false
            var pausedOutcome: GestureDispatchOutcome? = null
            val pausedPartial =
                executeFallbackSwipeScroll(
                    initialFrame = frame,
                    step = PhoneStep.Forward,
                    repetitions = 3,
                    isPaused = { pausedFlag },
                    isLive = { true },
                    isPermitted = { true },
                    checkSafety = { true },
                    readFrame = { frame },
                    dispatchSwipe = {
                        pausedCalls++
                        if (pausedCalls == 1) {
                            pausedOutcome = GestureDispatchOutcome.Completed
                            true
                        } else {
                            pausedFlag = true
                            pausedOutcome = GestureDispatchOutcome.NotDispatched
                            false
                        }
                    },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    unknownError = ::unknownErr,
                    acceptedResult = ::accepted,
                )
            val finalizedPaused =
                finalizeFallbackSwipeResult(
                    result = pausedPartial,
                    lastOutcome = pausedOutcome,
                    paused = pausedFlag,
                    pausedError = ::pausedErr,
                    notDispatchedError = ::notDispatchedErr,
                    unknownError = ::unknownErr,
                    acceptedResult = ::accepted,
                )
            assertEquals(2, pausedCalls)
            assertEquals(1, finalizedPaused.getInt("steps_executed"))
            assertTrue(finalizedPaused.getBoolean("input_submitted"))
            assertEquals("paused_by_user", finalizedPaused.getString("code"))
            assertEquals("user_touch", finalizedPaused.getString("reason"))
            assertEquals("unverifiable", finalizedPaused.getString("effect"))
            assertFalse(finalizedPaused.getBoolean("verified"))

            // Existing timeout_outcome_unknown keeps effect omitted while forcing input_submitted=true.
            val existingUnknown = annotatePartialScrollError(unknownErr(), stepsExecuted = 1)
            assertTrue(existingUnknown.getBoolean("input_submitted"))
            assertEquals(1, existingUnknown.getInt("steps_executed"))
            assertEquals("timeout_outcome_unknown", existingUnknown.getString("code"))
            assertFalse(existingUnknown.has("effect"))

            val stale = annotatePartialScrollError(computerFailure("stale_element", "Stale."), stepsExecuted = 1)
            assertTrue(stale.getBoolean("input_submitted"))
            assertEquals("scroll_outcome_unverifiable", stale.getString("code"))
            assertEquals("unverifiable", stale.getString("effect"))
        }

    @Test
    fun rep0PausedOnNotDispatchedSetsInputSubmittedFalse() =
        runBlocking {
            val frame = PhoneFrame(window = 1, display = 0, rotation = 0, elements = emptyList(), packageName = "pkg.demo")

            fun accepted() = JSONObject().put("ok", true)

            fun pausedErr() = pausedByUserFailure(GuidePauseReason.UserTouch)

            fun restrictedErr() = computerFailure("not_allowed", "Restricted.")

            fun notDispatchedErr() =
                computerFailure("gesture_not_dispatched", "Android did not accept the gesture.")

            fun unknownErr() = computerFailure("timeout_outcome_unknown", "Outcome unknown.")

            var paused = false
            var lastOutcome: GestureDispatchOutcome? = null
            val raw =
                executeFallbackSwipeScroll(
                    initialFrame = frame,
                    step = PhoneStep.Forward,
                    repetitions = 3,
                    isPaused = { paused },
                    isLive = { true },
                    isPermitted = { true },
                    checkSafety = { true },
                    readFrame = { frame },
                    dispatchSwipe = {
                        paused = true
                        lastOutcome = GestureDispatchOutcome.NotDispatched
                        false
                    },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    unknownError = ::unknownErr,
                    acceptedResult = ::accepted,
                )
            val finalized =
                finalizeFallbackSwipeResult(
                    result = raw,
                    lastOutcome = lastOutcome,
                    paused = paused,
                    pausedError = ::pausedErr,
                    notDispatchedError = ::notDispatchedErr,
                    unknownError = ::unknownErr,
                    acceptedResult = ::accepted,
                )
            assertEquals("paused_by_user", finalized.getString("code"))
            assertEquals("user_touch", finalized.getString("reason"))
            assertFalse(finalized.getBoolean("input_submitted"))
            assertFalse(finalized.has("steps_executed"))
            assertFalse(finalized.has("effect"))
            assertFalse(finalized.has("verified"))
            assertFalse(finalized.has("input_code"))
        }

    @Test
    fun postHoldDragReturnsDispatchedOutcomeUnknownWhenCoroutineCancelledOrStopped() {
        fun accepted() = JSONObject().put("ok", true)

        fun pausedErr() = pausedByUserFailure(GuidePauseReason.UserTouch)

        fun notDispatchedErr() = computerFailure("gesture_not_dispatched", "Android did not accept the gesture.")

        fun unknownErr() = computerFailure("timeout_outcome_unknown", "Outcome unknown.")

        assertNull(postHoldDragOutcome(paused = false, closed = false, live = true, coroutineActive = true))
        val cancelledJob = Job().apply { cancel() }
        val cancelledOutcome =
            postHoldDragOutcome(
                paused = false,
                closed = false,
                live = true,
                coroutineActive = cancelledJob.isActive,
            )
        assertEquals(GestureDispatchOutcome.DispatchedOutcomeUnknown, cancelledOutcome)
        val cancelledResult =
            resolveSingleStepGestureResult(
                outcome = requireNotNull(cancelledOutcome),
                paused = false,
                pausedError = ::pausedErr,
                notDispatchedError = ::notDispatchedErr,
                unknownError = ::unknownErr,
                acceptedResult = ::accepted,
            )
        assertEquals("timeout_outcome_unknown", cancelledResult.getString("code"))
        assertTrue(cancelledResult.getBoolean("input_submitted"))
        assertEquals("unverifiable", cancelledResult.getString("effect"))
        assertFalse(cancelledResult.getBoolean("verified"))

        val pausedOutcome = postHoldDragOutcome(paused = true, closed = false, live = true, coroutineActive = false)
        assertEquals(GestureDispatchOutcome.DispatchedOutcomeUnknown, pausedOutcome)
        val pausedResult =
            resolveSingleStepGestureResult(
                outcome = requireNotNull(pausedOutcome),
                paused = true,
                pausedError = ::pausedErr,
                notDispatchedError = ::notDispatchedErr,
                unknownError = ::unknownErr,
                acceptedResult = ::accepted,
            )
        assertEquals("paused_by_user", pausedResult.getString("code"))
        assertEquals("timeout_outcome_unknown", pausedResult.getString("input_code"))
        assertTrue(pausedResult.getBoolean("input_submitted"))
        assertEquals("unverifiable", pausedResult.getString("effect"))
        assertFalse(pausedResult.getBoolean("verified"))

        assertEquals(
            GestureDispatchOutcome.DispatchedOutcomeUnknown,
            postHoldDragOutcome(paused = false, closed = true, live = true, coroutineActive = true),
        )
        assertEquals(
            GestureDispatchOutcome.DispatchedOutcomeUnknown,
            postHoldDragOutcome(paused = false, closed = false, live = false, coroutineActive = true),
        )
    }
}
