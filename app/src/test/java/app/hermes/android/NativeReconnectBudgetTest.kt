package app.hermes.android

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NativeReconnectBudgetTest {
    private var clock = 0L
    private val budget = NativeReconnectBudget { clock }

    @Test
    fun backoffGrowsThenStaysAtCap() {
        val delays =
            List(7) {
                budget.beginAttempt()
                assertFalse(budget.failed(retryable = true))
                budget.nextDelayMs()
            }
        assertEquals(listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 8_000L, 8_000L), delays)
    }

    @Test
    fun continuesQuietlyAtLowerFrequencyAfterProlongedOutage() {
        budget.beginAttempt()
        assertFalse(budget.failed(retryable = true))
        clock += NATIVE_RECONNECT_WINDOW_MS - 1
        budget.beginAttempt()
        assertFalse(budget.failed(retryable = true))
        clock += 1
        budget.beginAttempt()
        assertFalse(budget.failed(retryable = true))
        assertEquals(30_000L, budget.nextDelayMs())
    }

    @Test
    fun nonRetryableFailureGivesUpAtOnce() {
        budget.beginAttempt()
        assertTrue(budget.failed(retryable = false))
    }

    @Test
    fun aConnectionThatStayedUpStartsAFreshOutage() {
        repeat(3) {
            budget.beginAttempt()
            budget.failed(retryable = true)
            budget.nextDelayMs()
            clock += 1_000
        }
        clock += NATIVE_RECONNECT_WINDOW_MS
        budget.beginAttempt()
        budget.connected()
        clock += NATIVE_RECONNECT_STABLE_MS
        assertFalse(budget.failed(retryable = true))
        assertEquals(500L, budget.nextDelayMs())
    }

    @Test
    fun onlyUsableTimeCountsForEqualLengthAttempts() {
        fun delayAfterAttempt(usableMs: Long?): Long {
            clock = 0L
            val retries = NativeReconnectBudget { clock }
            retries.beginAttempt()
            retries.failed(true)
            clock = 120_000L
            retries.beginAttempt()
            if (usableMs != null) {
                clock += 20_000L - usableMs
                retries.connected()
            }
            clock = 140_000L
            assertFalse(retries.failed(true))
            return retries.nextDelayMs()
        }
        assertEquals(30_000L, delayAfterAttempt(null))
        assertEquals(30_000L, delayAfterAttempt(14_999L))
        assertEquals(500L, delayAfterAttempt(15_000L))
        assertEquals(500L, delayAfterAttempt(15_001L))
    }

    @Test
    fun failedAttachCannotInheritPreviousConnection() {
        budget.beginAttempt()
        budget.connected()
        clock = 14_999L
        assertFalse(budget.failed(true))
        assertEquals(500L, budget.nextDelayMs())
        budget.beginAttempt()
        clock += 20_000L
        assertFalse(budget.failed(true))
        assertEquals(1_000L, budget.nextDelayMs())
    }

    @Test
    fun foregroundWakesTheWaitEarly() =
        runTest {
            var resumedAt = -1L
            val wait =
                backgroundScope.launch {
                    NativeReconnectWake.pause(8_000)
                    resumedAt = testScheduler.currentTime
                }
            runCurrent()
            advanceTimeBy(1_000)
            NativeReconnectWake.fire()
            runCurrent()
            assertEquals(1_000L, resumedAt)
            assertTrue(wait.isCompleted)
        }

    @Test
    fun waitEndsAtTheDelayWhenNothingWakesIt() =
        runTest {
            var resumedAt = -1L
            backgroundScope.launch {
                NativeReconnectWake.pause(500)
                resumedAt = testScheduler.currentTime
            }
            runCurrent()
            advanceTimeBy(500)
            runCurrent()
            assertEquals(500L, resumedAt)
        }
}
