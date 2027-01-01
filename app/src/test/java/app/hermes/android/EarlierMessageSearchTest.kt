package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EarlierMessageSearchTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setMain() = Dispatchers.setMain(dispatcher)

    @After fun resetMain() = Dispatchers.resetMain()

    private fun session(
        profile: String,
        storedId: String,
        lineage: String = "root",
        title: String = "计划讨论",
        lastActiveAt: Long = 100L,
        archived: Boolean = false,
        source: String = "cli",
    ) = DirectorySession(
        sessionId = profileSessionKey(profile, storedId),
        aliases = setOf(profileSessionKey(profile, storedId)),
        title = title,
        startedAt = lastActiveAt,
        running = false,
        lastActiveAt = lastActiveAt,
        storedSessionId = profileSessionKey(profile, storedId),
        lineageRootId = profileSessionKey(profile, lineage),
        archived = archived,
        source = source,
    )

    @Test
    fun buildsAuthorizedTargetsDistinguishingLocalHitsMultiHistoryAndDuplicateBotLabels() {
        val p1 = session("alpha", "p1", title = "项目计划", lastActiveAt = 100L)
        val p2 = session("alpha", "p2", title = "项目计划", lastActiveAt = 200L)
        val betaDir = session("beta", "b1", title = "其他会话", lastActiveAt = 300L, archived = true)
        val deniedSession = session("alpha", "secret", title = "受限", lastActiveAt = 400L)
        val external = session("alpha", "tg", title = "群消息", lastActiveAt = 500L, source = "telegram")

        val localHit = LocalSessionSearchHit(p1, "命中摘要", 12L, SessionSearchSourceRow("acct", p1.storedSessionId, "server:12"), "user")
        val targets =
            buildEarlierMessageTargets(
                directoryEntries = listOf(p2, betaDir, deniedSession, external),
                localHits = listOf(localHit),
                botLabels = mapOf("alpha" to "助手", "beta" to "助手"),
                selectedBotProfile = null,
                includeExternalChannels = false,
                canListSessions = { it == "alpha" || it == "beta" },
                isDenied = { profile, rawId -> profile == "alpha" && rawId == "secret" },
                deniedTargets = emptySet(),
            )
        assertEquals(listOf("mo-bot/alpha/p1", "mo-bot/beta/b1", "mo-bot/alpha/p2"), targets.map { it.storedSessionId })
        assertTrue(targets[0].localMatched)
        assertTrue(targets[0].multiHistory)
        assertEquals("助手 (alpha)", targets[0].botLabel)
        assertFalse(targets[1].localMatched)
        assertTrue(targets[1].archived)
        assertEquals("助手 (beta)", targets[1].botLabel)
        assertTrue(targets[2].multiHistory)
    }

    @Test
    fun manualPagingNeverSendsKeywordCountsMatchesWithRealWireMessagesAndStopsAtStart() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val p1 = session("alpha", "p1", title = "历史会话", lastActiveAt = 200L)
                val target =
                    EarlierMessageTarget(
                        profile = "alpha",
                        storedSessionId = profileSessionKey("alpha", "p1"),
                        lineageRootId = profileSessionKey("alpha", "root"),
                        title = "历史会话",
                        lastActiveAt = 200L,
                        messageCount = 4,
                        archived = false,
                        source = "cli",
                    )

                fun enqueuePage(
                    offset: Int,
                    rows: List<Triple<Long, String, String>>,
                    hasMore: Boolean,
                ) {
                    val arr = JSONArray()
                    rows.forEach { (id, role, text) ->
                        arr.put(JSONObject().put("id", id).put("role", role).put("content", text))
                    }
                    val page =
                        JSONObject()
                            .put("profile", "alpha")
                            .put("session_id", "p1")
                            .put("messages", arr)
                            .put(
                                "pagination",
                                JSONObject()
                                    .put("order", "latest")
                                    .put("limit", PAGE_SIZE)
                                    .put("offset", offset)
                                    .put("returned", rows.size)
                                    .put("has_more", hasMore),
                            )
                    server.enqueue(
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody(page.toString()),
                    )
                }
                enqueuePage(2, listOf(Triple(3L, "user", "合同条款"), Triple(4L, "assistant", "无关回复")), hasMore = true)
                enqueuePage(4, listOf(Triple(1L, "user", "补充合同"), Triple(2L, "assistant", "已确认")), hasMore = false)

                val recordedOffsets = mutableListOf<Pair<String, Int>>()
                val fetcher =
                    object : EarlierHistoryPageFetcher {
                        override suspend fun resolveInitialOffset(target: EarlierMessageTarget): Int = 2

                        override suspend fun loadPage(
                            target: EarlierMessageTarget,
                            offset: Int,
                            stillCurrent: () -> Boolean,
                        ): SessionMessagesOutcome {
                            assertTrue(stillCurrent())
                            recordedOffsets += target.storedSessionId to offset
                            return api.getSessionMessagesOutcome(target.storedSessionId.rawSessionId(), target.profile, PAGE_SIZE, offset)
                        }
                    }
                val controller = EarlierMessageSearchController()

                suspend fun awaitIdle() {
                    withTimeout(5_000L) {
                        while (controller.state.phase is EarlierSearchPhase.Loading) delay(5L)
                    }
                }
                controller.syncScope("scope-1", online = true, restricted = false, directoryDenied = false, directoryVerified = true)
                controller.loadEarlier(this, target, "合同", fetcher) { true }
                awaitIdle()

                val firstReq = server.takeRequest().requestUrl!!
                assertEquals("/api/sessions/p1/messages", firstReq.encodedPath)
                assertEquals("alpha", firstReq.queryParameter("profile"))
                assertFalse(firstReq.query.orEmpty().contains("合同"))
                assertEquals("2", firstReq.queryParameter("offset"))
                assertNull(firstReq.queryParameter("q"))
                assertNull(firstReq.queryParameter("query"))
                assertFalse(firstReq.toString().contains("合同"))
                assertEquals(EarlierSearchPhase.Loaded(target.key, 2, 1, reachedStart = false), controller.state.phase)
                assertEquals(4, controller.state.progressByTarget[target.key]?.nextOffset)

                // Repeat manual load continues from offset 4 and stops cleanly when hasMore == false.
                controller.loadEarlier(this, target, "合同", fetcher) { true }
                awaitIdle()

                val secondReq = server.takeRequest().requestUrl!!
                assertEquals("/api/sessions/p1/messages", secondReq.encodedPath)
                assertEquals("alpha", secondReq.queryParameter("profile"))
                assertFalse(secondReq.query.orEmpty().contains("合同"))
                assertEquals("4", secondReq.queryParameter("offset"))
                assertNull(secondReq.queryParameter("q"))
                assertNull(secondReq.queryParameter("query"))
                assertFalse(secondReq.toString().contains("合同"))
                assertEquals(EarlierSearchPhase.Loaded(target.key, 2, 1, reachedStart = true), controller.state.phase)
                assertEquals(true, controller.state.progressByTarget[target.key]?.reachedStart)

                // Extra click after reaching start must not send another network request.
                controller.loadEarlier(this, target, "合同", fetcher) { true }
                awaitIdle()
                assertEquals(listOf("mo-bot/alpha/p1" to 2, "mo-bot/alpha/p1" to 4), recordedOffsets)
                assertEquals(2, server.requestCount)
                assertEquals(p1.storedSessionId, target.storedSessionId)
            }
        }

    @Test
    fun discardsOutOfOrderQueryChangeCancelScopeChangeOfflineAndForbiddenWithoutInheritingState() {
        val testScope = TestScope(dispatcher)
        val target =
            EarlierMessageTarget(
                profile = "alpha",
                storedSessionId = profileSessionKey("alpha", "p1"),
                lineageRootId = profileSessionKey("alpha", "root"),
                title = "会话甲",
                lastActiveAt = 100L,
                messageCount = 20,
                archived = false,
                source = "cli",
            )
        val firstGate = CompletableDeferred<SessionMessagesOutcome>()
        val secondGate = CompletableDeferred<SessionMessagesOutcome>()
        var callIndex = 0
        val fetcher =
            object : EarlierHistoryPageFetcher {
                override suspend fun loadPage(
                    target: EarlierMessageTarget,
                    offset: Int,
                    stillCurrent: () -> Boolean,
                ): SessionMessagesOutcome =
                    when (++callIndex) {
                        1 -> firstGate.await()
                        2 -> secondGate.await()
                        3 -> SessionMessagesOutcome.Failure("forbidden", retryable = false, httpCode = 403)
                        else -> SessionMessagesOutcome.Success(emptyList(), hasMore = false)
                    }
            }
        val controller = EarlierMessageSearchController()
        controller.syncScope("acct-1", online = true, restricted = false, directoryDenied = false, directoryVerified = true)

        // Quick query change cancels/discards stale first response.
        controller.loadEarlier(testScope, target, "旧词", fetcher) { true }
        testScope.runCurrent()
        assertEquals(1, callIndex)
        assertEquals(EarlierSearchPhase.Loading(target.key), controller.state.phase)
        controller.onQueryChanged("新词")
        firstGate.complete(SessionMessagesOutcome.Success(emptyList(), hasMore = false))
        testScope.advanceUntilIdle()
        assertEquals(EarlierSearchPhase.Idle, controller.state.phase)
        assertTrue(controller.state.progressByTarget.isEmpty())

        // Cancel stops loading cleanly without showing an error.
        controller.loadEarlier(testScope, target, "新词", fetcher) { true }
        testScope.runCurrent()
        assertEquals(2, callIndex)
        assertEquals(EarlierSearchPhase.Loading(target.key), controller.state.phase)
        controller.cancelActive()
        secondGate.complete(SessionMessagesOutcome.Success(emptyList(), hasMore = false))
        testScope.advanceUntilIdle()
        assertEquals(EarlierSearchPhase.Idle, controller.state.phase)

        // 403 marks the target denied and clears its selection & progress.
        controller.loadEarlier(testScope, target, "新词", fetcher) { true }
        testScope.advanceUntilIdle()
        assertTrue(target.key in controller.state.deniedTargets)
        assertNull(controller.state.selectedTargetKey)
        assertTrue(controller.state.phase is EarlierSearchPhase.Failed)

        // Offline blocks network fetch without losing the panel or throwing.
        controller.syncScope("acct-2", online = false, restricted = false, directoryDenied = false, directoryVerified = true)
        assertTrue(controller.state.deniedTargets.isEmpty())
        assertTrue(controller.state.progressByTarget.isEmpty())
        controller.loadEarlier(testScope, target, "新词", fetcher) { true }
        testScope.advanceUntilIdle()
        assertEquals(3, callIndex)
        val interrupted = controller.state.phase as EarlierSearchPhase.Failed
        assertNull(interrupted.issue.message(TestXmlResources.resourcesFor(HermesLocale.EN), HermesLocale.EN))
        assertTrue(interrupted.retryable)

        // Reconnecting does NOT auto-fire a fetch.
        controller.syncScope("acct-2", online = true, restricted = false, directoryDenied = false, directoryVerified = true)
        testScope.advanceUntilIdle()
        assertEquals(3, callIndex)
        assertEquals(interrupted, controller.state.phase)
        assertEquals(target.key, controller.state.selectedTargetKey)
        assertNull(interrupted.issue.message(TestXmlResources.resourcesFor(HermesLocale.AR), HermesLocale.AR))
    }

    @Test
    fun earlierFailuresFollowTheDisplayLanguageWithoutFetchingOrExposingTransportErrors() {
        val scope = TestScope(dispatcher)
        val target = EarlierMessageTarget("alpha", "alpha/chat", "alpha/root", "A", 1L, 20, false, "cli")
        val controller = EarlierMessageSearchController()
        controller.syncScope("account", online = true, restricted = false, directoryDenied = false, directoryVerified = true)
        val hint = "Try again at 12:30 · 7%"
        var calls = 0
        val fetcher =
            object : EarlierHistoryPageFetcher {
                override suspend fun loadPage(
                    target: EarlierMessageTarget,
                    offset: Int,
                    stillCurrent: () -> Boolean,
                ): SessionMessagesOutcome =
                    when (++calls) {
                        1 -> throw ServiceReadDeferred(ServiceIssue.RATE_LIMITED, 62_000L)
                        2 -> SessionMessagesOutcome.Failure(hint, retryable = true, httpCode = 429)
                        3 -> SessionMessagesOutcome.Failure("private", retryable = true, httpCode = 503)
                        4 -> SessionMessagesOutcome.Unauthorized
                        else -> SessionMessagesOutcome.Failure("private", retryable = false, httpCode = 404)
                    }
            }

        fun load(): EarlierSearchIssue {
            controller.loadEarlier(scope, target, "query", fetcher) { true }
            scope.advanceUntilIdle()
            return (controller.state.phase as EarlierSearchPhase.Failed).issue
        }

        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
        val arRes = TestXmlResources.resourcesFor(HermesLocale.AR)
        val pause = load()
        assertEquals("暂缓读取。2 分钟后重试。", pause.message(zhRes, HermesLocale.ZH_CN, 1_000L))
        assertEquals("Loading paused. Retry in 1 s.", pause.message(enRes, HermesLocale.EN, 61_001L))
        val retry = serverRetryHint(arRes, 62_000L, 41_000L)
        assertTrue(pause.message(arRes, HermesLocale.AR, 41_000L).orEmpty().contains(requireNotNull(retry)))
        assertEquals(
            TestXmlResources.getString(HermesLocale.EN, R.string.parity_guide_rate_limited),
            pause.message(enRes, HermesLocale.EN, 62_000L),
        )
        assertEquals(1, calls)
        val limited = load()
        assertTrue(limited.message(arRes, HermesLocale.AR).orEmpty().contains("\u2068$hint\u2069"))
        assertEquals("$hint，本机已加载结果和草稿不受影响。", limited.message(zhRes, HermesLocale.ZH_CN))
        val failed = load()
        assertEquals("暂时无法读取历史消息，本机已加载结果和草稿不受影响。", failed.message(zhRes, HermesLocale.ZH_CN))
        assertFalse(failed.message(enRes, HermesLocale.EN).orEmpty().contains("private"))
        assertTrue(load().message(enRes, HermesLocale.EN).orEmpty().startsWith("Sign in again"))
        assertTrue(load().message(arRes, HermesLocale.AR).orEmpty().startsWith("هذه المحادثة"))
        assertTrue(target.key in controller.state.deniedTargets)
        assertNull(controller.state.selectedTargetKey)
        assertEquals(5, calls)
    }

    @Test
    fun dashboardErrorsKeepRetryTimingWithoutFreezingTheSearchLanguage() {
        fun ApiException.issue() = historyFailure(now = 1_000L).earlierSearchIssue()

        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
        val arRes = TestXmlResources.resourcesFor(HermesLocale.AR)
        val busy = DashboardHttpFailure(429, null, null).issue()
        assertTrue(busy.message(enRes, HermesLocale.EN).orEmpty().startsWith("The server is busy. Try again later"))
        assertTrue(busy.message(arRes, HermesLocale.AR).orEmpty().startsWith("الخادم مشغول"))
        val response = DashboardHttpFailure(429, "Wed, 21 Oct 2015 07:29:01 GMT", "Wed, 21 Oct 2015 07:28:00 GMT", now = 1_000L)
        val timed = response.historyFailure(now = 1_500L).earlierSearchIssue()
        assertTrue(timed.message(zhRes, HermesLocale.ZH_CN, 1_500L).orEmpty().contains("2 分钟后重试"))
        assertTrue(timed.message(enRes, HermesLocale.EN, 61_001L).orEmpty().contains("Retry in 1 s"))
        assertEquals(busy.message(enRes, HermesLocale.EN), timed.message(enRes, HermesLocale.EN, 62_000L))

        val pause = ServiceReadDeferred(ServiceIssue.RATE_LIMITED, 62_000L)
        assertEquals(EarlierSearchIssue.Deferred(pause.issue, pause.retryAtMs), pause.issue())
        for (code in listOf(429, 503)) {
            val login = AuthRefreshBackoffApiException(AuthRefreshBackoffException(code, 61_000L, "private")).issue()
            assertTrue(login.message(enRes, HermesLocale.EN, 61_001L).orEmpty().startsWith("Couldn't refresh your sign-in. Retry in 1 s"))
            assertFalse(login.message(arRes, HermesLocale.AR, 1_000L).orEmpty().contains("private"))
            assertFalse(login.message(enRes, HermesLocale.EN, 62_000L).orEmpty().contains("Retry in"))
        }
    }

    @Test
    fun retriesSameOffsetAfterTransientFailureAndRespectsScopeReset() {
        val testScope = TestScope(dispatcher)
        val target =
            EarlierMessageTarget(
                profile = "alpha",
                storedSessionId = "alpha/p1",
                lineageRootId = "alpha/root",
                title = "会话乙",
                lastActiveAt = 100L,
                messageCount = 100,
                archived = false,
                source = "cli",
            )
        val seenOffsets = mutableListOf<Int>()
        var failOnce = true
        val fetcher =
            object : EarlierHistoryPageFetcher {
                override suspend fun resolveInitialOffset(target: EarlierMessageTarget): Int = 50

                override suspend fun loadPage(
                    target: EarlierMessageTarget,
                    offset: Int,
                    stillCurrent: () -> Boolean,
                ): SessionMessagesOutcome {
                    seenOffsets += offset
                    return if (failOnce) {
                        failOnce = false
                        SessionMessagesOutcome.Failure("暂时无法读取历史消息", retryable = true, httpCode = 503)
                    } else {
                        SessionMessagesOutcome.Success(emptyList(), hasMore = false)
                    }
                }
            }
        val controller = EarlierMessageSearchController()
        controller.syncScope("acct-1|auth-1", online = true, restricted = false, directoryDenied = false, directoryVerified = true)
        controller.loadEarlier(testScope, target, "关键词", fetcher) { true }
        testScope.advanceUntilIdle()
        assertTrue(controller.state.phase is EarlierSearchPhase.Failed)
        assertEquals(listOf(50), seenOffsets)

        controller.loadEarlier(testScope, target, "关键词", fetcher) { true }
        testScope.advanceUntilIdle()
        assertEquals(listOf(50, 50), seenOffsets)
        assertEquals(EarlierSearchPhase.Loaded(target.key, 0, 0, reachedStart = true), controller.state.phase)

        // Auth/owner scope change must wipe previous progress and never inherit reachedStart.
        controller.syncScope("acct-1|auth-2", online = true, restricted = false, directoryDenied = false, directoryVerified = true)
        assertTrue(controller.state.progressByTarget.isEmpty())
        assertNull(controller.state.selectedTargetKey)
        assertEquals(EarlierSearchPhase.Idle, controller.state.phase)
    }

    @Test
    fun countMatchesInHistoryPageHandlesMultiPartStructuredAndNonSearchableMessages() {
        val multiPart =
            SessionMessage(
                role = "assistant",
                content = "",
                orderedParts = listOf(Part.Text("alpha section"), Part.Reasoning(0, "beta hidden", 1L, true), Part.Text("gamma note")),
            )
        val structured = SessionMessage(role = "user", content = "private", structuredSearchText = "alpha gamma visible")
        val tool = SessionMessage(role = "tool", content = "alpha gamma")
        val notice =
            SessionMessage(
                role = "assistant",
                content = "alpha gamma",
                delegationNotice = Part.DelegationNotice("done", "d1", 1, 0, "done"),
            )
        assertTrue(multiPart.matchesSearchTerms(listOf("alpha", "gamma")))
        assertFalse(multiPart.matchesSearchTerms(listOf("alpha", "beta")))
        assertEquals(2, countMatchesInHistoryPage(listOf(multiPart, structured, tool, notice), listOf("alpha", "gamma")))
    }

    @Test
    fun panelMessageDeduplicatesMatchingDeferredOfflineAndRestrictedBannersOnly() {
        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
        val arRes = TestXmlResources.resourcesFor(HermesLocale.AR)
        val online = EarlierSearchUiState(online = true, restricted = false)
        val offline = EarlierSearchUiState(online = false, restricted = false)
        val restricted = EarlierSearchUiState(online = false, restricted = true)
        val restrictedOnline = EarlierSearchUiState(online = true, restricted = true)

        val deferredOffline = EarlierSearchIssue.Deferred(ServiceIssue.OFFLINE, retryAtMs = null)
        assertNull(deferredOffline.panelMessage(zhRes, HermesLocale.ZH_CN, offline, now = 1_000L))
        assertNull(deferredOffline.panelMessage(enRes, HermesLocale.EN, offline, now = 1_000L))
        assertNull(deferredOffline.panelMessage(arRes, HermesLocale.AR, offline, now = 1_000L))
        assertEquals(
            TestXmlResources.getString(HermesLocale.ZH_CN, R.string.parity_guide_offline),
            deferredOffline.panelMessage(zhRes, HermesLocale.ZH_CN, online, now = 1_000L),
        )
        assertEquals(
            TestXmlResources.getString(HermesLocale.EN, R.string.parity_guide_offline),
            deferredOffline.panelMessage(enRes, HermesLocale.EN, online, now = 1_000L),
        )
        assertEquals(
            TestXmlResources.getString(HermesLocale.AR, R.string.parity_guide_offline),
            deferredOffline.panelMessage(arRes, HermesLocale.AR, online, now = 1_000L),
        )
        assertEquals(
            TestXmlResources.getString(HermesLocale.EN, R.string.parity_guide_offline),
            deferredOffline.panelMessage(enRes, HermesLocale.EN, restricted, now = 1_000L),
        )

        val deferredRestricted = EarlierSearchIssue.Deferred(ServiceIssue.APP_RESTRICTED, retryAtMs = null)
        assertNull(deferredRestricted.panelMessage(zhRes, HermesLocale.ZH_CN, restricted, now = 1_000L))
        assertNull(deferredRestricted.panelMessage(enRes, HermesLocale.EN, restrictedOnline, now = 1_000L))
        assertNull(deferredRestricted.panelMessage(arRes, HermesLocale.AR, restricted, now = 1_000L))
        assertEquals(
            TestXmlResources.getString(HermesLocale.EN, R.string.parity_guide_app_restricted),
            deferredRestricted.panelMessage(enRes, HermesLocale.EN, offline, now = 1_000L),
        )
        assertEquals(
            TestXmlResources.getString(HermesLocale.ZH_CN, R.string.parity_guide_app_restricted),
            deferredRestricted.panelMessage(zhRes, HermesLocale.ZH_CN, online, now = 1_000L),
        )

        // Active wait durations must never be folded even if the banner matches; expired waits fold cleanly.
        val timedOffline = EarlierSearchIssue.Deferred(ServiceIssue.OFFLINE, retryAtMs = 62_000L)
        assertTrue(timedOffline.panelMessage(enRes, HermesLocale.EN, offline, now = 41_000L).orEmpty().contains("Retry in 21 s"))
        assertNull(timedOffline.panelMessage(enRes, HermesLocale.EN, offline, now = 62_000L))
        val timedRestricted = EarlierSearchIssue.Deferred(ServiceIssue.APP_RESTRICTED, retryAtMs = 62_000L)
        val expectedArRetry = requireNotNull(serverRetryHint(arRes, 62_000L, 41_000L))
        assertTrue(timedRestricted.panelMessage(arRes, HermesLocale.AR, restricted, now = 41_000L).orEmpty().contains(expectedArRetry))
        assertNull(timedRestricted.panelMessage(arRes, HermesLocale.AR, restricted, now = 62_000L))

        // Non-matching errors must never be swallowed while offline or restricted.
        val rateLimited = EarlierSearchIssue.Deferred(ServiceIssue.RATE_LIMITED, retryAtMs = null)
        assertEquals(
            TestXmlResources.getString(HermesLocale.EN, R.string.parity_guide_rate_limited),
            rateLimited.panelMessage(enRes, HermesLocale.EN, offline, now = 1_000L),
        )
        assertEquals(
            TestXmlResources.getString(HermesLocale.EN, R.string.parity_guide_rate_limited),
            rateLimited.panelMessage(enRes, HermesLocale.EN, restricted, now = 1_000L),
        )
        for (other in listOf(
            EarlierSearchIssue.Denied,
            EarlierSearchIssue.AccessChanged,
            EarlierSearchIssue.SignIn,
            EarlierSearchIssue.Unavailable,
            EarlierSearchIssue.History(httpCode = 429),
            EarlierSearchIssue.History(httpCode = 500),
            EarlierSearchIssue.History(httpCode = 503, retryAtMs = 62_000L),
            EarlierSearchIssue.History(httpCode = 503, renewingLogin = true),
        )) {
            assertEquals(other.message(zhRes, HermesLocale.ZH_CN, 1_000L), other.panelMessage(zhRes, HermesLocale.ZH_CN, offline, 1_000L))
            assertEquals(other.message(enRes, HermesLocale.EN, 1_000L), other.panelMessage(enRes, HermesLocale.EN, restricted, 1_000L))
            assertEquals(other.message(arRes, HermesLocale.AR, 1_000L), other.panelMessage(arRes, HermesLocale.AR, restricted, 1_000L))
        }
    }
}
