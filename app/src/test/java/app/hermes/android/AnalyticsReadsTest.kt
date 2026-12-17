package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AnalyticsReadsTest {
    private val owner = AnalyticsOwner("one", 3, 1L)
    private var clock = 500_000L
    private val cache = WorkspaceReadCache(ChatReadingPositionStoreTest.InMemoryReadingPrefs()) { clock }
    private fun result(days: Int, extra: Long = 0L) =
        CachedProbeResult.Available(AnalyticsDashboardSnapshot(days, days * 100L + extra))

    @Test
    fun periodsHaveSeparateSlotsAndReopeningJoinsPendingReads() = runTest {
        val gates = ANALYTICS_PERIOD_DAYS.associateWith { CompletableDeferred<Unit>() }
        val requests = mutableListOf<Int>()
        val reads = AnalyticsReads(this, { cache }, { it == owner }, { _, day, _ ->
            requests += day
            gates.getValue(day).await()
            result(day)
        }, { clock })
        reads.prepare(owner)
        runCurrent()
        repeat(5) {
            for (days in listOf(7, 90, 30, 7)) {
                reads.select(owner, days)
                reads.prepare(owner)
            }
        }
        runCurrent()
        assertEquals(listOf(30, 7, 90), requests)
        gates.getValue(90).complete(Unit)
        gates.getValue(30).complete(Unit)
        runCurrent()
        assertEquals(7, reads.selectedDays(owner))
        assertFalse(reads.forOwner(owner).confirmed)
        gates.getValue(7).complete(Unit)
        runCurrent()
        assertEquals(700L, reads.forOwner(owner).totalTokens)
        reads.prepare(owner)
        runCurrent()
        assertEquals(3, requests.size)
        reads.prepare(owner, forceDays = 7)
        reads.prepare(owner, forceDays = 7)
        runCurrent()
        assertEquals(listOf(30, 7, 90, 7), requests)
        val cold = AnalyticsReads(this, { cache }, { true }, { _, _, _ -> error("offline") }, { clock })
        cold.prepare(owner, online = false)
        for (days in ANALYTICS_PERIOD_DAYS) {
            cold.select(owner, days)
            assertEquals(days * 100L, cold.forOwner(owner).totalTokens)
            assertFalse(cold.forOwner(owner).loading)
        }
    }

    @Test
    fun backgroundReadPublishesTotalsBeforeDetailsButNeverReplacesGoodDataWithAnError() = runTest {
        val slow = CompletableDeferred<Unit>()
        var failing = false
        val reads = AnalyticsReads(this, { cache }, { true }, { _, days, partial ->
            if (failing) throw ApiException("temporary", 503)
            partial(AnalyticsDashboardSnapshot(days, 70))
            slow.await()
            result(days)
        }, { clock })
        reads.prepare(owner)
        runCurrent()
        assertTrue(reads.forOwner(owner).confirmed)
        assertEquals(70L, reads.forOwner(owner).totalTokens)
        slow.complete(Unit)
        runCurrent()
        failing = true
        clock += 310_000L
        reads.prepare(owner)
        assertEquals(3000L, reads.forOwner(owner).totalTokens)
        runCurrent()
        assertEquals(3000L, reads.forOwner(owner).totalTokens)
        assertFalse(reads.forOwner(owner).loading)
        assertTrue(reads.forOwner(owner).confirmed)
    }

    @Test
    fun emptyReportIsAResultAndBlockedSiblingDoesNotResetVisibleRange() = runTest {
        var calls = 0
        val reads = AnalyticsReads(this, { cache }, { true }, { _, days, _ ->
            calls++
            CachedProbeResult.Available(AnalyticsDashboardSnapshot(days))
        }, { clock })
        reads.prepare(owner)
        reads.select(owner, 7)
        runCurrent()
        assertTrue(reads.forOwner(owner).confirmed)
        assertFalse(reads.forOwner(owner).hasUsage())
        val revision = reads.accessRevision(owner).value
        cache.block("scheduled")
        assertTrue(reads.accessRevision(owner).value > revision)
        reads.prepare(owner)
        runCurrent()
        assertEquals(7, reads.selectedDays(owner))
        assertTrue(reads.forOwner(owner).confirmed)
        assertEquals(3, calls)
        cache.clearOffline()
        reads.prepare(owner, online = false)
        assertFalse(reads.forOwner(owner).confirmed)
        assertEquals(7, reads.selectedDays(owner))
        reads.prepare(owner)
        runCurrent()
        assertEquals(6, calls)
    }

    @Test
    fun authAndProfileChangesDoNotInheritUsage() = runTest {
        var active = owner
        val reads = AnalyticsReads(this, { cache }, { it == active }, { _, days, _ -> result(days) }, { clock })
        reads.prepare(owner)
        runCurrent()
        assertEquals(3, cache.offlineCount())
        active = owner.copy(grant = 2L)
        reads.prepare(active, online = false)
        assertEquals(0, cache.offlineCount())
        assertFalse(reads.forOwner(active).confirmed)
        reads.prepare(active)
        runCurrent()
        assertFalse(reads.forOwner(owner).confirmed)
        assertTrue(reads.forOwner(active).confirmed)
        active = active.copy(auth = 4)
        reads.prepare(active, online = false)
        assertFalse(reads.forOwner(active).confirmed)
        reads.prepare(active)
        runCurrent()
        reads.retain(emptySet())
        assertFalse(reads.forOwner(active).confirmed)
        assertEquals(0, cache.offlineCount())
    }

    @Test
    fun refusalClearsAllRangesAndCancelsLateSibling() = runTest {
        for (code in listOf(401, 403, 404)) {
            val held = CompletableDeferred<Unit>()
            val unauthorized = mutableListOf<Int>()
            var refresh = false
            val reads = AnalyticsReads(this, { cache }, { true }, { _, days, _ ->
                if (refresh) {
                    if (days == 7) throw ApiException("denied", code)
                    held.await()
                }
                result(days)
            }, { clock })
            reads.prepare(owner)
            runCurrent()
            refresh = true
            clock += 360_000L
            reads.prepare(owner, onUnauthorized = { unauthorized += it })
            runCurrent()
            held.complete(Unit)
            runCurrent()
            assertEquals(if (code == 401) listOf(3) else emptyList<Int>(), unauthorized)
            assertEquals(code != 404, reads.available(owner))
            assertEquals(0, cache.offlineCount())
            for (days in ANALYTICS_PERIOD_DAYS) {
                reads.select(owner, days)
                assertFalse(reads.forOwner(owner).confirmed)
            }
        }
    }

    @Test
    fun serverTotalsAreAuthoritativeAndDiskKeepsOnlyRenderedFields() {
        val payload = JSONObject(
            """{"period_days":7,"private":"not for cache",
            "totals":{"total_input":254,"total_output":27,"total_estimated_cost":0.16,"total_sessions":3,"total_api_calls":0},
            "daily":[{"date":"2026-12-14","input_tokens":14,"output_tokens":2,"estimated_cost":0.06}],
            "by_model":[{"model":"sample","provider":"one","input_tokens":254,"output_tokens":27,"api_calls":3}],
            "tools":[{"tool":"read","count":5}],"skills":{"top_skills":[{"skill":"find","total_count":4}]}}""",
        )
        val value = projectAnalyticsDashboard(7, payload)
        assertEquals(281L, value.totalTokens)
        assertEquals(0.16, value.totalCostUsd, 0.001)
        assertEquals(3, value.totalSessions)
        assertEquals(0L, value.totalApiCalls)
        assertEquals(0.06, value.daily.single().estimatedCostUsd, 0.001)
        assertEquals("sample", value.models.single().model)
        assertEquals(listOf("read" to 5), value.topTools)
        assertEquals(listOf("find" to 4), value.topSkills)
        val json = value.savedUsage()
        assertFalse(json.contains("not for cache"))
        assertEquals(value, restoredUsage(7, json))
        assertNull(restoredUsage(30, json))
        assertNull(restoredUsage(7, "{}"))
        assertNull(restoredUsage(7, "{"))
    }
}
