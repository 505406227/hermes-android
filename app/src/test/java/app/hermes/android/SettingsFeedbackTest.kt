package app.hermes.android

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsFeedbackTest {
    @Test
    fun connectionHealthIsTypedAndNeverDerivedFromAStatusSentence() {
        val url = "https://host.invalid"
        for (state in ServerHealthState.entries) {
            val current = resolveConsolidatedServerEntries(emptyList(), url, state, null).single()
            assertEquals(state, current.health?.state)
            assertEquals(url, current.health?.originKey)
            assertTrue(current.isCurrent)
        }
        val fallback = resolveConsolidatedServerEntries(emptyList(), url, null, null).single()
        assertNull(fallback.health)
        val saved = listOf(fallback.copy(name = "Home", health = ServerHealthSnapshot(url, ServerHealthState.HEALTHY)))
        assertEquals(saved, resolveConsolidatedServerEntries(saved, url, ServerHealthState.CHECKING, null))
        assertTrue(resolveConsolidatedServerEntries(emptyList(), "", ServerHealthState.CHECKING, null).isEmpty())
    }

    @Test
    fun projectSearchGetsEveryPageWithoutASecondTapOrDuplicateRow() = runTest {
        val snapshots = mutableListOf<Pair<Set<String>, Boolean>>()
        readProjectMembership(
            isCurrent = { true },
            next = { cursor ->
                when (cursor) {
                    null -> ProjectSessionPage(setOf("one"), "more")
                    "more" -> ProjectSessionPage(setOf("one", "two"), "last")
                    "last" -> ProjectSessionPage(setOf("three"), null)
                    else -> error("Unexpected cursor")
                }
            },
        ) { ids, complete -> snapshots += ids to complete }
        assertEquals(
            listOf(setOf("one") to false, setOf("one", "two") to false, setOf("one", "two", "three") to true),
            snapshots,
        )
    }

    @Test
    fun expiredGrantOrNewerRefreshDiscardsLateRows() = runTest {
        var current = true
        val published = mutableListOf<String>()
        readProjectMembership(
            isCurrent = { current },
            next = {
                current = false
                ProjectSessionPage(setOf("private"), "more")
            },
        ) { ids, _ -> published.addAll(ids) }
        assertTrue(published.isEmpty())
    }

    @Test
    fun projectCursorLoopDoesNotReplaceVisibleRowsOrRequestForever() = runTest {
        var reads = 0
        val snapshots = mutableListOf<Set<String>>()
        val failure = runCatching {
            readProjectMembership(
                isCurrent = { true },
                next = {
                    check(++reads <= 2)
                    ProjectSessionPage(setOf("page $reads"), "same")
                },
            ) { ids, _ -> snapshots += ids }
        }.exceptionOrNull()
        assertTrue(failure is ApiException)
        assertEquals(2, reads)
        assertEquals(listOf(setOf("page 1")), snapshots)
    }

    @Test
    fun taskCancellationRefreshesSilentlyAndKeepsUncertainOutcomesActionable() {
        for (outcome in listOf(CronCancelOutcome.Cancelled, CronCancelOutcome.NotRunning)) {
            val result = cronCancelFeedback(outcome)
            assertTrue(result.message.isBlank())
            assertTrue(result.shouldRefresh)
            assertFalse(result.markUncertain)
        }
        val uncertain = cronCancelFeedback(CronCancelOutcome.Uncertain("HTTP 504 /internal/token"))
        assertTrue(uncertain.markUncertain)
        assertTrue(uncertain.shouldRefresh)
        assertTrue(uncertain.message.contains("刷新"))
        assertFalse(uncertain.message.contains("504"))
        assertFalse(cronCancelFeedback(CronCancelOutcome.Rejected("internal")).message.contains("internal"))
        assertEquals("", taskResultStatus("UNRECOGNIZED_STATUS"))
        assertEquals("已取消", taskResultStatus("cancelled"))
        assertEquals("失败", taskResultStatus("error"))
    }

    @Test
    fun taskFailuresUseTheActionAndNeverShowServerTextOrSuggestRetryingAnUnconfirmedWrite() {
        val technical = "HTTP 503 服务器返回的任务辅助数据超过 1 MiB 上限"
        val refused = ApiException(technical, 503)
        val unconfirmed = ApiException(technical, 503, maybeAccepted = true)
        assertEquals("无法读取任务，请稍后刷新", scheduledFailure(refused))
        for (action in ScheduledOperation.entries) {
            assertTrue(scheduledFailure(refused, action).contains(action.action))
            val message = scheduledFailure(unconfirmed, action)
            assertEquals(action.review, message)
            assertFalse(message.contains("再试"))
            assertFalse(message.contains("503"))
        }
        assertEquals("任务正在运行", scheduledFailure(ApiException(technical, 409), ScheduledOperation.RUN))
        assertTrue(scheduledFailure(ScheduledCreateRetryForbidden(424, null)).contains("避免重复创建"))
        assertTrue(scheduledFailure(ScheduledCreateRetryForbidden(424, "saved")).contains("已保存"))
    }

    @Test
    fun usageRefreshKeepsOnlyTheSameOwnerAndPeriodAndRejectsLateReplies() {
        val reads = AnalyticsReads()
        val owner = AnalyticsOwner("alpha", 1, 0L to 0L)
        val records = CachedProbeResult.Available(AnalyticsDashboardSnapshot(totalTokens = 120L))
        val stale = reads.begin(owner, 7)
        assertTrue(reads.finish(reads.begin(owner, 7), records))
        assertFalse(reads.finish(stale, CachedProbeResult.Denied("older response")))
        assertTrue(reads.forOwner(owner).hasUsage())
        assertFalse(reads.forOwner(null).hasUsage())
        assertFalse(reads.forOwner(owner.copy(profile = "beta")).hasUsage())
        assertFalse(reads.forOwner(owner.copy(auth = 2)).hasUsage())
        assertFalse(reads.forOwner(owner.copy(grant = 0L to 1L)).hasUsage())
        val refresh = reads.begin(owner, 7)
        assertTrue(reads.snapshot.hasUsage())
        assertTrue(reads.finish(refresh, CachedProbeResult.TransientFailure(ApiException("down", 503))))
        assertTrue(reads.snapshot.hasUsage())
        val longer = reads.begin(owner, 90)
        assertFalse(reads.snapshot.hasUsage())
        assertEquals(90, reads.snapshot.periodDays)
        assertTrue(reads.finish(longer, records))
        reads.finish(reads.begin(owner, 90), CachedProbeResult.Denied("private"))
        assertFalse(reads.snapshot.hasUsage())
        val pending = reads.begin(owner, 7)
        reads.retain(setOf("beta"))
        assertFalse(reads.finish(pending, records))
        assertFalse(reads.snapshot.hasUsage())
    }

    @Test
    fun creatingABotStillShowsAccountCostAndTheChosenApprovalMode() {
        val review = BotCreation(
            source = "primary",
            id = "work",
            title = "写作",
            model = "demo",
            provider = "example",
            approval = BotApprovalMode.Off,
        ).confirmation()
        for (important in listOf("@work", "@primary", "共用账号额度", "跳过常规审批", "example / demo")) {
            assertTrue(review.contains(important))
        }
        assertFalse(review.contains("启动配置"))
    }
}
