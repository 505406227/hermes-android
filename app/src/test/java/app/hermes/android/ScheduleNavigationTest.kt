package app.hermes.android

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

class ScheduleNavigationTest {
    private val job = ScheduledTask(
        id = "123456abcdef",
        name = "提醒",
        prompt = "汇总",
        schedule = TaskSchedule("cron", "0 9 * * *", "每天"),
        enabled = true,
        state = "active",
        next = "",
        last = "",
        lastStatus = "",
        lastError = "",
        deliveryError = "",
        profile = "one",
    )
    private val draft = ScheduledDraft(
        target = "one",
        title = "调整后的提醒",
        prompt = "草稿",
        kind = CronScheduleKind.ONCE,
        date = LocalDate.of(2028, 5, 7),
        time = LocalTime.of(9, 30),
        reasoningEffort = "high",
    )

    @Test
    fun oldPanelCannotDetachItsReplacementOrChangeWorkspace() {
        val navigation = ScheduleNavigation()
        val detach = navigation.attach(true, ScheduleNavigation.Destination({ true }, { error("retired") }))
        var locked = true
        var depth = 2
        val close = navigation.attach(true, ScheduleNavigation.Destination({ !locked }, { depth-- > 0 }))
        navigation.attach(false, ScheduleNavigation.Destination({ false }, { error("covered") }))
        detach()
        assertTrue(navigation.backInPane())
        assertEquals(2, depth)
        assertFalse(navigation.canLeavePane())
        locked = false
        assertTrue(navigation.backInPane())
        assertTrue(navigation.backInPane())
        assertFalse(navigation.backInPane())
        close()
        assertTrue(navigation.canLeavePane())
        assertFalse(navigation.canLeaveWorkspace())
        navigation.sidePanelOpen = true
        assertFalse(navigation.canOpenDrawer())
        navigation.sidePanelOpen = false
        assertTrue(navigation.canOpenDrawer())
    }

    @Test
    fun drawerBackClosesOnlyTheTopLayer() {
        assertEquals(SidebarBackLayer.Server, sidebarBackLayer(true, false, true, false, true))
        assertEquals(SidebarBackLayer.Search, sidebarBackLayer(false, false, true, false, true))
        assertEquals(SidebarBackLayer.Selection, sidebarBackLayer(false, true, true, true, true))
        assertEquals(SidebarBackLayer.Row, sidebarBackLayer(false, true, false, false, true))
        assertEquals(SidebarBackLayer.Archive, sidebarBackLayer(false, false, false, false, true))
        assertNull(sidebarBackLayer(false, false, false, false, false))
    }

    @Test
    fun sidePanelRestoresCancelledDragAndRejectsCloseWhileWriting() = runTest {
        var locked = false
        val motion = ChatPanelMotion(this, 300f, true, { !locked }) {}
        motion.settle(true)
        motion.begin()
        motion.dragBy(300f)
        assertTrue(motion.covering)
        motion.finish(false, 900f, 400f)
        assertEquals(300f, motion.revealed, .01f)
        locked = true
        motion.begin()
        motion.dragBy(280f)
        motion.finish(true, 900f, 400f)
        motion.settle(false)
        assertEquals(300f, motion.revealed, .01f)
        locked = false
        motion.settle(false)
        assertFalse(motion.covering)
    }

    @Test
    fun creationKeepsReceiptUntilMatchingOwnerHasReviewedIt() {
        val store = ScheduledDraftStore()
        val start = store.open("one", false, null)
        assertTrue(start.edit(draft))
        assertTrue(start.reserve("one"))
        assertTrue(start.recordId(job.id, partial = false))
        val restored = store.open("one", false, null)
        assertEquals(job.id, restored.savedId)
        assertEquals(draft, restored.draft)
        assertTrue(restored.submitted)
        assertFalse(restored.partialSave)
        assertFalse(restored.reserve("one"))
        assertFalse(restored.discard())
        assertFalse(restored.closeReview("two"))
        val overview = store.open("one", true, null)
        assertTrue(overview.edit(draft))
        assertFalse(overview.reserve("one"))
        val another = store.open("two", false, null)
        assertTrue(another.edit(draft.copy(target = "two")))
        assertTrue(another.reserve("two"))
        assertTrue(restored.closeReview("one"))
        assertTrue(overview.reserve("one"))
        assertNull(store.open("one", false, null).draft)
        assertFalse(start.edit(draft))
    }

    @Test
    fun editAndVerificationAreBoundToBotAndTask() {
        val navigation = ScheduleNavigation()
        assertTrue(navigation.editSlot("one", job).edit(draft))
        navigation.markPending("one", job.id)
        assertNull(navigation.editSlot("two", job.copy(profile = "two")).draft)
        assertNull(navigation.editSlot("one", job.copy(id = "ffffffffffff")).draft)
        assertEquals(draft, navigation.editSlot("one", job.copy(last = "changed", liveRunning = true)).draft)
        assertFalse(navigation.needsVerification("two", job.id))
        assertTrue(navigation.needsVerification("one", job.id))
        navigation.verified("one", job.id)
        assertFalse(navigation.needsVerification("one", job.id))
        assertNull(navigation.editSlot("one", job.copy(prompt = "other device")).draft)
        assertTrue(navigation.editSlot("one", job).edit(draft))
        navigation.retainOwners(setOf("two"))
        assertNull(navigation.editSlot("one", job).draft)
    }
}
