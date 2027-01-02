package app.hermes.android

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
