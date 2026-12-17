package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneActionExecutorTest {
    private class Page : PhoneScreenPort {
        val owner = PhoneTaskBinding("user", "default", "test/page", 0)
        val before = PhoneFrame(1, 0, 0,
            listOf(PhoneElement("0.1", PhoneRole.Button, "蓝莓", "100 200 300 400", setOf(PhoneStep.Open))))
        val after = before.copy(elements = before.elements + PhoneElement("0.2", PhoneRole.Text, "已选蓝莓", "1 2 3 4"))
        var active: PhoneTaskBinding? = owner
        var current: PhoneFrame? = before
        var clicks = 0
        var checks = 0
        var refresh: (Int) -> PhoneFrame? = { after }
        val task = PhoneTaskState(owner, PhoneStep.entries.toSet(), { 0L })
        val executor = PhoneActionExecutor(task, this) { current = refresh(++checks) }
        init { check(task.arrive(owner) && task.consent()) }

        fun plan(): PhoneActionExecutor.Proposal {
            val frame = checkNotNull(executor.observe())
            return checkNotNull(executor.propose(frame, frame.nodes.single().ref, PhoneStep.Open))
        }

        override fun binding() = active
        override fun read() = current
        override fun apply(expected: PhoneFrame, element: PhoneElement, step: PhoneStep, text: String?): PhoneSubmission {
            check(expected == before && element == before.elements.single() && step == PhoneStep.Open)
            clicks++
            current = null
            return PhoneSubmission.Opened
        }
    }

    @Test fun transientRedrawReadsAgainWithoutReplayingTheClick() = runBlocking {
        val page = Page()
        page.refresh = { if (it <= 2) null else page.after }
        val proposal = page.plan()
        assertEquals(PhoneOutcome.Verified, page.executor.confirm(proposal))
        assertEquals(4, page.checks)
        assertEquals(PhoneOutcome.Stale, page.executor.confirm(proposal))
        assertEquals(1, page.clicks)
    }

    @Test fun noReadbackNeverAllowsAnotherClick() = runBlocking {
        val page = Page()
        page.refresh = { null }
        assertEquals(PhoneOutcome.Unknown, page.executor.confirm(page.plan()))
        assertNull(page.executor.observe())
        assertEquals(1, page.clicks)
    }

    @Test fun pageAndOwnerAreRecheckedAfterApproval() = runBlocking {
        val page = Page()
        val first = page.plan()
        page.current = page.after
        assertEquals(PhoneOutcome.Stale, page.executor.confirm(first))
        assertEquals(0, page.clicks)
        page.current = page.before
        val second = page.plan()
        page.active = page.owner.copy(account = "other")
        assertEquals(PhoneOutcome.Stale, page.executor.confirm(second))
        assertEquals(0, page.clicks)
    }

    @Test fun lostOwnershipDuringRedrawStopsFurtherReads() = runBlocking {
        val page = Page()
        page.refresh = { page.active = null; page.after }
        assertEquals(PhoneOutcome.Unknown, page.executor.confirm(page.plan()))
        assertEquals(1, page.checks)
        assertEquals(1, page.clicks)
        assertNull(page.executor.observe())
    }
}
