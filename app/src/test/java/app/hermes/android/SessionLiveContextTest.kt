package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionLiveContextTest {
    @Test
    fun onlyTheCurrentReadOwnsTheLoadingIndicator() {
        val reads = SessionControlReads()
        val initial = reads.startControls("session")
        assertTrue(reads.contextLoading("session"))
        val refresh = reads.startContext("session")
        reads.finishContext("session", initial)
        assertTrue(reads.contextLoading("session"))
        assertTrue(reads.currentControls("session", initial))
        reads.finishContext("session", refresh)
        assertFalse(reads.contextLoading("session"))
        val other = reads.startContext("other")
        reads.startControls("session", includesContext = false)
        assertFalse(reads.contextLoading("session"))
        assertTrue(reads.currentContext("other", other))
        reads.invalidate("other")
        assertFalse(reads.contextLoading("other"))
        reads.startContext("session")
        reads.clear()
        assertFalse(reads.contextLoading("session"))
    }

    @Test
    fun passiveReadsRetireOnlyTheirPredecessorsOwnUsageRead() {
        val reads = SessionControlReads()
        val attached = reads.startControls("session")
        val independent = reads.startContext("session")
        val passive = reads.startControls("session", includesContext = false)
        assertFalse(reads.currentControls("session", attached))
        assertTrue(reads.currentControls("session", passive))
        assertTrue(reads.currentContext("session", independent))
        reads.finishContext("session", passive)
        reads.finishContext("session", attached)
        assertTrue(reads.contextLoading("session"))
        reads.finishContext("session", independent)
        assertFalse(reads.contextLoading("session"))

        val previous = reads.startControls("session")
        reads.startControls("session", includesContext = false)
        assertFalse(reads.currentContext("session", previous))
        assertFalse(reads.contextLoading("session"))
        val older = reads.startContext("session")
        val newer = reads.startControls("session")
        reads.finishContext("session", older)
        assertTrue(reads.currentContext("session", newer))
        reads.invalidate("session")
        assertFalse(reads.currentContext("session", newer))
        assertFalse(reads.contextLoading("session"))
    }

    @Test
    fun firstModelReadDiscardsAConflictingDrawerSummaryEvenWithoutPreviousParameters() {
        val summary = SessionContextSummary(10, 100, 10, model = "a")
        assertFalse(summary.matchesControlRoute(null, "provider", "b"))
        assertTrue(summary.matchesControlRoute(null, "provider", "a"))
        val previous = SessionParameterState(provider = "provider", model = "b")
        assertTrue(summary.matchesControlRoute(previous, "provider", "a"))
        assertFalse(summary.matchesControlRoute(previous, "other", "a"))
        assertFalse(summary.copy(model = "").matchesControlRoute(previous, "provider", "a"))
        assertTrue(summary.copy(model = "").matchesControlRoute(previous, "provider", "b"))
        val unknownProvider = SessionParameterState(provider = "", model = "a")
        assertFalse(summary.matchesControlRoute(unknownProvider, "provider", "a"))
    }

    @Test
    fun partialSessionMetricsNeverCombineWithAnotherWindowsCounts() {
        val aggregate = EnhancedAnalyticsSnapshot(contextUsedTokens = 150, contextWindowTokens = 300)
        assertEquals("50.0%", formatContextOccupancy(deriveSessionLiveMetrics("profile", aggregate)))
        val missingUsage = SessionLiveMetrics(contextWindowTokens = 100)
        val missingCapacity = SessionLiveMetrics(contextUsedTokens = 10)
        for (partial in listOf(missingUsage, missingCapacity, SessionLiveMetrics())) {
            val live = deriveSessionLiveMetrics("profile", aggregate, partial)
            assertNull(live.contextOccupancyFraction)
            assertEquals("暂无", formatContextOccupancy(live))
        }
    }

    @Test
    fun liveUsageDistinguishesEstimatesFromZeroAndMissingReadings() {
        val live = SessionLiveMetrics(contextUsedTokens = 0, contextWindowTokens = 100)
        assertEquals("上下文 0.0%", formatChatStatusBarChip(ChatStatusBarMetric.CONTEXT_OCCUPANCY, live))
        assertNull(live.copy(contextUsedTokens = -1).contextOccupancyFraction)
        assertNull(live.copy(contextWindowTokens = 0).contextOccupancyFraction)
        val estimate = deriveSessionLiveMetrics("profile", null, live.copy(contextUsedTokens = 25, contextEstimated = true))
        assertEquals("≈25.0%", formatContextOccupancy(estimate))
        assertEquals("上下文 ≈25.0%", formatChatStatusBarChip(ChatStatusBarMetric.CONTEXT_OCCUPANCY, estimate))
    }
}
