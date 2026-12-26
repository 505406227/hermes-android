package app.hermes.android

import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SplitWorkspaceStateTest {
    private val library = SplitSecondaryPane.LIBRARY
    private val kanban = SplitSecondaryPane.KANBAN
    private val twoPanes = linkedSetOf(library, kanban)

    @Test
    fun openingUsesAvailablePreferenceThenStableOrderAndCannotRestoreRevokedPane() {
        val closed = SplitWorkspaceState("alice")
        assertEquals(closed, closed.toggle(emptySet(), library))
        assertEquals(kanban, closed.toggle(twoPanes, SplitSecondaryPane.CRON).activePane)
        val open = closed.toggle(twoPanes, library)
        assertTrue(open.isOpen)
        assertEquals(library, open.activePane)
        assertEquals(kanban, open.stepPane(1, twoPanes).activePane)
        assertEquals(kanban, open.stepPane(-1, twoPanes).activePane)
        assertEquals(library, open.stepPane(-2, twoPanes).activePane)
        assertEquals(kanban, open.selectPane(library, setOf(kanban)).activePane)
        assertNull(open.selectPane(library, emptySet()).activePane)
        assertNull(open.stepPane(1, emptySet()).activePane)
        assertEquals(closed, open.expandFromSummary().toggle(twoPanes))
        assertEquals(closed, open.expandFromSummary().close().close())
        assertEquals(closed, closed.stepPane(1, twoPanes))
    }

    @Test
    fun accountSwitchClearsPaneFocusRatioAndOverrideWithoutChangingOldSnapshot() {
        val previous =
            SplitWorkspaceState("alice")
                .toggle(twoPanes, library)
                .withRatio(0.60f, WindowWidthTier.COMPACT, 700f)
                .withComposerFocus(true)
                .expandFromSummary()
        assertEquals(SplitWorkspaceState("bob"), previous.resetForAccountChange("bob"))
        assertTrue(previous.isOpen)
        assertTrue(previous.composerFocused)
        assertTrue(previous.manualExpandedOverride)
        assertEquals(0.60f, previous.secondaryRatio, 0.0001f)
        assertEquals(0.40f, previous.resetRatio().secondaryRatio, 0.0001f)
        assertFalse(previous.withComposerFocus(false).manualExpandedOverride)
    }

    @Test
    fun manualExpansionSurvivesStableImeAndDismissalButNextKeyboardOpenCollapsesAgain() {
        var previous = false
        var expanded = false

        fun edge(
            ime: Boolean,
            focus: Boolean,
        ): Boolean {
            expanded = nextManualExpandedOverrideForImeEdge(previous, ime, focus, expanded)
            previous = ime
            return shouldCollapseSecondaryPaneToSummary(WindowWidthTier.COMPACT, true, focus, ime, expanded)
        }

        assertFalse(edge(ime = false, focus = false))
        assertTrue(edge(ime = false, focus = true))
        assertTrue(edge(ime = true, focus = true))
        expanded = true
        assertFalse(edge(ime = true, focus = true))
        assertFalse(edge(ime = false, focus = true))
        assertFalse(edge(ime = false, focus = true))
        assertTrue(edge(ime = true, focus = true))
        assertTrue(edge(ime = true, focus = false))
        assertFalse(edge(ime = false, focus = false))
        assertFalse(expanded)
    }

    @Test
    fun keyboardNeverCollapsesWideOrClosedPanesAndShortHeightIsInclusive() {
        for (tier in WindowWidthTier.entries) {
            assertFalse(shouldCollapseSecondaryPaneToSummary(tier, false, true, true, false))
            assertFalse(shouldCollapseSecondaryPaneToSummary(tier, true, true, true, true))
            if (tier != WindowWidthTier.COMPACT) {
                assertFalse(shouldCollapseSecondaryPaneToSummary(tier, true, true, true, false))
            }
        }
        assertTrue(isShortLandscapeWindow(450f))
        assertFalse(isShortLandscapeWindow(451f))
        assertFalse(canShowSplitMode(359f))
        assertTrue(canShowSplitMode(360f))
    }

    @Test
    fun widthReservesTheFullDividerAndBothReadablePanesAtLargeFontScale() {
        assertEquals(WindowWidthTier.COMPACT, splitLayoutTier(607f, 1f))
        assertEquals(WindowWidthTier.MEDIUM, splitLayoutTier(608f, 1f))
        assertEquals(WindowWidthTier.COMPACT, splitLayoutTier(719f, 2f))
        assertEquals(WindowWidthTier.MEDIUM, splitLayoutTier(720f, 2f))
        assertEquals(WindowWidthTier.MEDIUM, splitLayoutTier(839f, 1f))
        assertEquals(WindowWidthTier.EXPANDED, splitLayoutTier(840f, 1f))
        for (width in listOf(720f, 840f, 1200f)) {
            val axis = width - 48f
            for (ratio in listOf(-1f, 0.4f, 2f, Float.NaN, Float.POSITIVE_INFINITY)) {
                val actual = clampSplitSecondaryRatio(ratio, splitLayoutTier(width, 2f), axis, minimumSplitPaneWidth(2f))
                assertTrue(actual in 0.30f..0.64f)
                assertTrue(axis * actual >= 336f - 0.001f)
                assertTrue(axis * (1f - actual) >= 336f - 0.001f)
            }
        }
        assertEquals(0.4f, clampSplitSecondaryRatio(Float.NaN, WindowWidthTier.COMPACT, 0f), 0.0001f)
    }

    @Test
    fun logicalEndMirrorsSwipesAndSideBySideResizingButNotStackedResizing() {
        for (direction in LayoutDirection.entries) {
            val towardStart = if (direction == LayoutDirection.Ltr) -50f else 50f
            assertEquals(1, splitSwipeStep(towardStart, direction))
            assertEquals(-1, splitSwipeStep(-towardStart, direction))
            assertEquals(50f, splitResizeDelta(towardStart, false, direction), 0f)
            assertEquals(-50f, splitResizeDelta(-50f, true, direction), 0f)
        }
        assertTrue(isWithinSplitEdgeGuard(16f, 360f, 16f))
        assertTrue(isWithinSplitEdgeGuard(344f, 360f, 16f))
        assertFalse(isWithinSplitEdgeGuard(180f, 360f, 16f))
    }
}
