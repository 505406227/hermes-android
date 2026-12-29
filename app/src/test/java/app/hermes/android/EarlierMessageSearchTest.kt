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
        assertTrue(controller.state.phase is EarlierSearchPhase.Failed)

        // Reconnecting does NOT auto-fire a fetch.
        controller.syncScope("acct-2", online = true, restricted = false, directoryDenied = false, directoryVerified = true)
        testScope.advanceUntilIdle()
        assertEquals(3, callIndex)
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
}
