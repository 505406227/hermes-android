package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneCompanionTest {
    private class Page(
        limit: Int = 2,
        companion: Boolean = true,
    ) : PhoneScreenPort {
        val owner = PhoneTaskBinding("account", "bot", "original/app", 0)
        var now = 0L
        val state = PhoneTaskState(owner, PhoneStep.entries.toSet(), { now }, limit, companion)
        private val item = PhoneElement("0.1", PhoneRole.Button, "蓝莓", "0 0 20 20", setOf(PhoneStep.Open))
        val before = PhoneFrame(1, 0, 0, listOf(item), packageName = "example.original")
        val after = before.copy(window = 2)
        var current = before
        var readHook: () -> Unit = {}
        var waitHook: () -> Unit = {}
        var submissions = 0
        val executor = PhoneActionExecutor(state, this) { waitHook() }

        init {
            check(state.arrive(owner) && state.consent())
        }

        fun observe() = checkNotNull(executor.observe())

        fun propose(snapshot: PhoneScreenSnapshot = observe()) = executor.propose(snapshot, "n1", PhoneStep.Open)

        override fun binding() = owner

        var missing = false

        override fun read(): PhoneFrame? {
            readHook()
            return current.takeUnless { missing }
        }

        override fun apply(
            expected: PhoneFrame,
            element: PhoneElement,
            step: PhoneStep,
            text: String?,
        ): PhoneSubmission {
            assertEquals(current, expected)
            assertEquals(item, element)
            assertEquals(PhoneStep.Open, step)
            submissions++
            current = after
            return PhoneSubmission.Opened
        }
    }

    @Test
    fun observationSurvivesManyPagesAndLongIdleTimeWithoutSpendingActions() {
        val page = Page()
        repeat(50) { index ->
            page.now += PhoneTaskState.DURATION_MS
            page.current = page.before.copy(window = index)
            val seen = page.observe()
            assertEquals(page.current.packageName, seen.packageName)
            assertEquals(page.current, page.executor.current(seen))
            assertEquals(0, page.state.stepsUsed)
        }
        assertEquals(Long.MAX_VALUE, page.state.remainingTime)
        assertEquals(PhoneTaskPhase.Active, page.state.phase)
        assertEquals(2, page.state.remainingSteps)
    }

    @Test
    fun oneShotTasksStillExpireAndChargeReads() {
        val timed = Page(companion = false)
        timed.now = PhoneTaskState.DURATION_MS
        assertNull(timed.executor.observe())
        assertEquals(PhoneTaskPhase.Expired, timed.state.phase)
        assertFalse(timed.executor.beginCompanionTask())
        val limited = Page(limit = 1, companion = false)
        limited.observe()
        assertEquals(1, limited.state.stepsUsed)
        assertEquals(PhoneTaskPhase.Finished, limited.state.phase)
        assertNull(limited.executor.observe())
    }

    @Test
    fun exhaustedTaskCanObserveAndPauseButOnlyANewInstructionRenewsActions() =
        runBlocking {
            val page = Page(limit = 1)
            assertEquals(PhoneOutcome.Verified, page.executor.confirm(checkNotNull(page.propose())))
            assertEquals(PhoneTaskPhase.Active, page.state.phase)
            assertEquals(0, page.state.remainingSteps)
            page.current = page.before
            page.executor.invalidatePage()
            page.executor.pause()
            page.executor.invalidatePage()
            assertEquals(PhoneTaskPhase.Paused, page.state.phase)
            assertTrue(page.executor.resume())
            val active = page.observe()
            assertNull(page.propose(active))
            assertEquals(0, page.state.remainingSteps)
            page.executor.pause()
            assertTrue(page.executor.beginCompanionTask())
            assertEquals(PhoneTaskPhase.Paused, page.state.phase)
            assertNull(page.executor.observe())
            assertTrue(page.executor.resume())
            assertEquals(1, page.state.remainingSteps)
            assertNotNull(page.propose())
            assertEquals(1, page.submissions)
        }

    @Test
    fun packageIsPartOfTheEvidenceAndALateAnswerCannotConsumeAFreshSnapshot() {
        val page = Page()
        val old = page.observe()
        page.current = page.before.copy(packageName = "example.other")
        assertNull(page.executor.current(old))
        page.current = page.before
        assertNull(page.executor.current(old))
        val fresh = page.observe()
        assertNull(page.propose(old))
        assertNotNull(page.propose(fresh))
        val unknown = Page()
        unknown.current = unknown.before.copy(packageName = "")
        assertNull(unknown.propose())
    }

    @Test
    fun anInterruptedReadReleasesItsTicketWithoutChargingOrReusingTheOldPage() {
        val page = Page()
        val old = page.observe()
        page.readHook = { throw CancellationException() }
        assertTrue(runCatching { page.executor.observe() }.exceptionOrNull() is CancellationException)
        page.readHook = {}
        assertNull(page.executor.current(old))
        assertNotNull(page.observe())
        assertEquals(0, page.state.stepsUsed)
    }

    @Test
    fun aPageChangeOrNewInstructionRevokesPendingActionsEvenIfTheOldPageReappears() =
        runBlocking {
            val page = Page()
            val first = checkNotNull(page.propose())
            assertEquals(PhoneTaskPhase.WaitingForUser, page.state.phase)
            page.executor.invalidatePage()
            assertEquals(PhoneTaskPhase.Active, page.state.phase)
            val second = checkNotNull(page.propose())
            assertTrue(page.executor.beginCompanionTask())
            val latest = checkNotNull(page.propose())
            assertEquals(PhoneOutcome.Stale, page.executor.confirm(first))
            page.executor.deny(second)
            assertEquals(PhoneOutcome.Stale, page.executor.confirm(second))
            assertEquals(0, page.submissions)
            assertEquals(PhoneOutcome.Verified, page.executor.confirm(latest))
            assertEquals(1, page.submissions)
        }

    @Test
    fun changingPackagesDuringApprovalNeverDispatchesEvenWithIdenticalNodesAndWindow() =
        runBlocking {
            val page = Page()
            val old = checkNotNull(page.propose())
            page.current = page.before.copy(packageName = "example.other")
            assertEquals(PhoneOutcome.Stale, page.executor.confirm(old))
            page.current = page.before
            assertEquals(PhoneOutcome.Stale, page.executor.confirm(old))
            val revokedDuringFinalRead = checkNotNull(page.propose())
            page.readHook = page.executor::invalidatePage
            assertEquals(PhoneOutcome.Stale, page.executor.confirm(revokedDuringFinalRead))
            assertEquals(0, page.submissions)
            assertEquals(0, page.state.stepsUsed)
            assertEquals(PhoneTaskPhase.Active, page.state.phase)
        }

    @Test
    fun aSlowSameAppTransitionCanSettleButNeverRepeatsTheClick() =
        runBlocking {
            val page = Page()
            var waits = 0
            val proposal = checkNotNull(page.propose())
            page.readHook = { page.missing = page.submissions > 0 && waits < 28 }
            page.waitHook = { waits++ }
            assertEquals(PhoneOutcome.Verified, page.executor.confirm(proposal))
            assertEquals(29, waits)
            assertEquals(PhoneOutcome.Stale, page.executor.confirm(proposal))
            assertEquals(1, page.submissions)
        }

    @Test
    fun aWindowThatNeverReturnsEndsInUnknownWithNoReplay() =
        runBlocking {
            val page = Page()
            var waits = 0
            val proposal = checkNotNull(page.propose())
            page.readHook = { page.missing = page.submissions > 0 }
            page.waitHook = { waits++ }
            assertEquals(PhoneOutcome.Unknown, page.executor.confirm(proposal))
            assertTrue(waits in 1..50)
            assertEquals(PhoneOutcome.Stale, page.executor.confirm(proposal))
            assertEquals(1, page.submissions)
        }

    @Test
    fun oneCrossPackageReadbackDefeatsLaterMatchingEvidenceAndCannotReplay() =
        runBlocking {
            val page = Page()
            val proposal = checkNotNull(page.propose())
            var checks = 0
            page.waitHook = {
                page.current = if (++checks == 1) page.after.copy(packageName = "example.other") else page.after
            }
            assertEquals(PhoneOutcome.Unknown, page.executor.confirm(proposal))
            assertEquals(1, checks)
            assertEquals(PhoneTaskPhase.Unknown, page.state.phase)
            page.current = page.before
            assertFalse(page.executor.beginCompanionTask())
            assertNull(page.executor.observe())
            assertEquals(PhoneOutcome.Stale, page.executor.confirm(proposal))
            assertEquals(1, page.submissions)
        }

    @Test
    fun aWindowChangeWhileWaitingDoesNotAbortSamePackageReadbackOrRenewTheBudget() =
        runBlocking {
            val page = Page(limit = 1)
            page.waitHook = {
                page.executor.invalidatePage()
                assertFalse(page.executor.beginCompanionTask())
                assertNull(page.executor.observe())
            }
            assertEquals(PhoneOutcome.Verified, page.executor.confirm(checkNotNull(page.propose())))
            assertEquals(0, page.state.remainingSteps)
            assertEquals(1, page.submissions)
        }

    @Test
    fun cancellationAfterDispatchKeepsTheResultUnknownAndConsumesTheTicket() =
        runBlocking {
            val page = Page()
            val proposal = checkNotNull(page.propose())
            page.waitHook = { throw CancellationException() }
            val result = runCatching { page.executor.confirm(proposal) }
            assertTrue(result.exceptionOrNull() is CancellationException)
            assertEquals(PhoneTaskPhase.Unknown, page.state.phase)
            assertFalse(page.executor.resume())
            assertEquals(PhoneOutcome.Stale, page.executor.confirm(proposal))
            assertEquals(1, page.submissions)
        }
}
