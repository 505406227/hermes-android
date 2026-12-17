package app.hermes.android

import org.junit.Assert.*
import org.junit.Test

class GuideServiceTest {
    @Test
    fun delayedVirtualClicksBelongToJustOneMatchingReadback() {
        val echo = GuideTapEcho()
        for (kind in GuideTapKind.entries) {
            val event = GuideVirtualTap(kind, 2600L)
            assertFalse(echo.consume(event, true))
            echo.expect(kind, 900L)
            assertTrue(echo.consume(event, true))
            assertFalse(echo.consume(event, true))
            echo.expect(kind, 2400L)
            assertFalse(echo.consume(event, false))
            echo.expect(kind, 2400L)
            assertFalse(echo.consume(null, true))
            assertFalse(echo.consume(event, true))
            echo.expect(kind, 2700L)
            assertFalse(echo.consume(event, true))
            echo.expect(kind, 2500L)
            echo.reset()
            assertFalse(echo.consume(event, true))
        }
    }

    @Test
    fun anUnrelatedVirtualInputIsAlsoATakeover() {
        val echo = GuideTapEcho()
        echo.expect(GuideTapKind.Control, 200L)
        assertFalse(echo.consume(GuideVirtualTap(GuideTapKind.Gesture, 201L), true))
        assertFalse(echo.consume(GuideVirtualTap(GuideTapKind.Control, 202L), true))
    }

    private val all = GuideGrant(readAll = true, controls = setOf("notes"))
    private val allowed = setOf("notes", "weather")
    private val first = GuideWindow("notes", 7)

    @Test fun onlyAnExplicitGuideCanRunWithoutADeadline() {
        val policy = PhoneAssistPolicy(enabled = true, fill = false)
        assertEquals(PhoneTaskState.DURATION_MS, policy.taskDuration(null))
        assertNull(policy.taskDuration(all))
        assertTrue(policy.permitsTask(null, controlled = true))
        assertFalse(policy.permitsTask("editor", controlled = false))
        assertFalse(policy.copy(read = false).permitsTask(null, controlled = true))
    }

    @Test fun generalReadingDoesNotGrantGeneralActionsOrTyping() {
        assertTrue(all.canRead("weather"))
        for (step in PhoneStep.entries) assertFalse(all.allowsStep("weather", step))
        assertTrue(all.allowsStep("notes", PhoneStep.Open))
        assertTrue(all.allowsStep("notes", PhoneStep.Forward))
        assertTrue(all.allowsStep("notes", PhoneStep.Backward))
        assertFalse(all.allowsStep("notes", PhoneStep.Observe))
        for (step in listOf(PhoneStep.Focus, PhoneStep.Insert)) {
            assertFalse(all.allowsStep("notes", step))
            assertTrue(all.copy(fill = true).allowsStep("notes", step))
            assertFalse(all.copy(fill = true).allowsStep("weather", step))
            assertFalse(all.copy(readAll = false, apps = setOf("weather"), fill = true).allowsStep("notes", step))
        }
    }

    @Test fun onlyEligibleForegroundContentCanInvalidateAPage() {
        assertTrue(all.acceptsPageEvent(allowed, first, "notes", 7))
        assertFalse(all.acceptsPageEvent(allowed, first, "notes", 8))
        assertFalse(all.acceptsPageEvent(allowed, first, "weather", 7))
        assertFalse(all.acceptsPageEvent(allowed, first, null, 7))
        for (pkg in setOf("home", "assistant", "keyboard", "permission.dialog")) {
            assertFalse(all.acceptsPageEvent(allowed, null, pkg, 7))
        }
        val notesOnly = all.copy(readAll = false, apps = setOf("notes"))
        assertFalse(notesOnly.acceptsPageEvent(allowed, null, "weather", 7))
        assertTrue(notesOnly.acceptsPageEvent(allowed, null, "notes", 11))
    }

    @Test fun invalidationIsImmediateButCoalescesRepeatedChanges() {
        val pages = GuidePageEvents()
        assertTrue(pages.settle(first))
        assertFalse(pages.settle(first))
        assertTrue(pages.invalidate())
        repeat(50) { assertFalse(pages.invalidate()) }
        assertTrue(pages.invalidated)
        assertTrue(pages.settle(first))
        assertFalse(pages.invalidated)
        assertTrue(pages.settle(first.copy(id = 8)))
        assertTrue(pages.settle(GuideWindow("weather", 8)))
    }

    @Test fun noStalePageSurvivesSensitiveContentOrAQuickReturnToTheSameWindow() {
        val pages = GuidePageEvents()
        pages.settle(first)
        pages.invalidate()
        assertTrue(pages.clear())
        assertNull(pages.window)
        assertFalse(pages.clear())
        assertFalse(pages.invalidate())
        assertTrue(pages.settle(first))
        assertFalse(pages.invalidated)
        assertTrue(pages.invalidate())
    }

    @Test fun onlyADetachedTreeDuringReadbackCanWait() {
        assertTrue(GuideTreeRead.Detached.waitForRedraw(readingBack = true))
        assertFalse(GuideTreeRead.Detached.waitForRedraw(readingBack = false))
        for (checking in listOf(true, false)) {
            assertFalse(GuideTreeRead.Blocked.waitForRedraw(checking))
            assertFalse(GuideTreeRead.Ready("visible").waitForRedraw(checking))
        }
    }

    @Test fun idleTimeoutNeverCutsOffAReadbackOrKeepsAClearedWindowAlive() {
        val pages = GuidePageEvents()
        assertFalse(pages.waitForRoot(1500L, readingBack = true))
        pages.settle(first)
        assertTrue(pages.waitForRoot(500L, readingBack = false))
        assertFalse(pages.waitForRoot(900L, readingBack = false))
        assertTrue(pages.invalidate())
        assertTrue(pages.waitForRoot(1500L, readingBack = true))
        assertTrue(pages.invalidated)
        assertFalse(pages.waitForRoot(1500L, readingBack = false))
        assertTrue(pages.clear())
        assertFalse(pages.waitForRoot(1500L, readingBack = true))
    }

    @Test fun returningFromVoiceReattachesEvenWhenNoAppIsReadable() {
        val pages = GuidePageEvents()
        pages.settle(first)
        pages.clear()
        pages.reset()
        assertTrue(pages.clear())
        assertFalse(pages.clear())
        assertTrue(pages.settle(first))
        pages.reset()
        assertNull(pages.window)
        assertTrue(pages.settle(first))
    }
}
