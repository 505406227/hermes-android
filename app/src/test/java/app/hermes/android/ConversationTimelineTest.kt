package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class ConversationTimelineTest {
    private val utc = ZoneOffset.UTC

    private fun userMsg(
        text: String,
        serverId: Long? = null,
        sentAt: Long = 0L,
        attachments: List<String> = emptyList(),
        parts: List<Part> = if (text.isNotEmpty()) listOf(Part.Text(text)) else emptyList(),
    ): ChatMsg =
        ChatMsg(
            role = "user",
            parts = parts,
            serverId = serverId,
            sentAt = sentAt,
            attachmentNames = attachments,
        )

    private fun assistantMsg(
        text: String,
        serverId: Long? = null,
    ): ChatMsg =
        ChatMsg(
            role = "assistant",
            parts = listOf(Part.Text(text)),
            serverId = serverId,
        )

    @Test
    fun derivesOnlyRealUserQuestionsStripsPhoneContextAndComputesReplyState() {
        val day1 = Instant.parse("2026-12-20T09:15:00Z").toEpochMilli()
        val day2 = Instant.parse("2026-12-21T14:30:00Z").toEpochMilli()
        val contextWrapped = "<phone-context lines=\"2\">\n<mobile/>\n<time/>\n</phone-context>\n\n帮我整理下周日程"
        val messages =
            listOf(
                userMsg(contextWrapped, serverId = 10L, sentAt = day1),
                assistantMsg("好的，这是下周安排。", serverId = 11L),
                userMsg("", serverId = 12L, parts = listOf(Part.DelegationNotice("[background complete]"))),
                userMsg("[background task finished]", serverId = 13L),
                userMsg("", serverId = 14L, sentAt = day2, attachments = listOf("budget.xlsx")),
            )

        val nodes = deriveLoadedTimelineNodes(messages, bookmarks = setOf("row:10"), zone = utc)
        assertEquals(2, nodes.size)

        assertEquals("row:10", nodes[0].id)
        assertEquals(1, nodes[0].turnNumber)
        assertEquals("帮我整理下周日程", nodes[0].preview)
        assertEquals("帮我整理下周日程", nodes[0].fullText)
        assertTrue(nodes[0].hasReply)
        assertTrue(nodes[0].bookmarked)
        assertEquals(LocalDate.of(2026, 12, 20), nodes[0].dateKey)

        assertEquals("row:14", nodes[1].id)
        assertEquals(2, nodes[1].turnNumber)
        assertEquals("（附件 · budget.xlsx）", nodes[1].preview)
        assertEquals(1, nodes[1].attachmentCount)
        assertFalse(nodes[1].hasReply)
        assertFalse(nodes[1].bookmarked)
    }

    @Test
    fun mergesRemoteTimelineIndexPreservingCompactedOrderAndUnloadedNodes() {
        val t1 = Instant.parse("2026-12-18T08:00:00Z").toEpochMilli()
        val t2 = Instant.parse("2026-12-19T08:00:00Z").toEpochMilli()
        val t3 = Instant.parse("2026-12-20T08:00:00Z").toEpochMilli()
        val t4 = Instant.parse("2026-12-21T08:00:00Z").toEpochMilli()

        // Row 500 was copied ahead during compaction before row 200; server timeline order wins.
        val remote =
            listOf(
                RemoteTimelineEntry(rowId = 500L, preview = "项目背景与目标", timestampMs = t1),
                RemoteTimelineEntry(rowId = 200L, preview = "第二阶段里程碑", timestampMs = t2),
                RemoteTimelineEntry(rowId = 310L, preview = "详细测试用例清单", timestampMs = t3),
            )
        val loaded =
            deriveLoadedTimelineNodes(
                listOf(
                    userMsg("详细测试用例清单（完整正文）", serverId = 310L, sentAt = t3),
                    assistantMsg("收到", serverId = 311L),
                    userMsg("本地刚发的新问题", serverId = null, sentAt = t4),
                ),
                zone = utc,
            )

        val merged = mergeTimelineWithServerIndex(loaded, remote, bookmarks = setOf("row:500"), zone = utc)
        assertEquals(4, merged.size)
        assertEquals(listOf(1, 2, 3, 4), merged.map { it.turnNumber })
        assertEquals(500L, merged[0].serverRowId)
        assertFalse(merged[0].loadedInTranscript)
        assertTrue(merged[0].bookmarked)
        assertEquals(200L, merged[1].serverRowId)
        assertFalse(merged[1].loadedInTranscript)
        assertEquals(310L, merged[2].serverRowId)
        assertTrue(merged[2].loadedInTranscript)
        assertEquals("详细测试用例清单（完整正文）", merged[2].fullText)
        assertNull(merged[3].serverRowId)
        assertTrue(merged[3].loadedInTranscript)

        // Compaction-safe previousPromptRowId respects index order, not numeric row_id comparison.
        assertEquals(500L, previousTimelinePromptRowId(remote, 200L))
        assertEquals(200L, previousTimelinePromptRowId(remote, 310L))
        assertNull(previousTimelinePromptRowId(remote, 500L))
    }

    @Test
    fun filtersByQueryBookmarkAndDateAndBuildsDateGroups() {
        val today = LocalDate.of(2026, 12, 22)
        val nodes =
            listOf(
                ConversationTimelineNode(
                    id = "row:1",
                    turnNumber = 1,
                    serverRowId = 1L,
                    messageUid = null,
                    localMessageIndex = 0,
                    sentAtMs = Instant.parse("2026-12-20T10:00:00Z").toEpochMilli(),
                    dateKey = LocalDate.of(2026, 12, 20),
                    preview = "整理 Android 14 迁移清单",
                    fullText = "整理 Android 14 迁移清单",
                    bookmarked = true,
                ),
                ConversationTimelineNode(
                    id = "row:2",
                    turnNumber = 2,
                    serverRowId = 2L,
                    messageUid = null,
                    localMessageIndex = 2,
                    sentAtMs = Instant.parse("2026-12-21T11:00:00Z").toEpochMilli(),
                    dateKey = LocalDate.of(2026, 12, 21),
                    preview = "排查流式渲染卡顿",
                    fullText = "排查流式渲染卡顿",
                    bookmarked = false,
                ),
                ConversationTimelineNode(
                    id = "row:3",
                    turnNumber = 3,
                    serverRowId = 3L,
                    messageUid = null,
                    localMessageIndex = 4,
                    sentAtMs = Instant.parse("2026-12-22T09:00:00Z").toEpochMilli(),
                    dateKey = LocalDate.of(2026, 12, 22),
                    preview = "核对 Android 权限回归",
                    fullText = "核对 Android 权限回归",
                    bookmarked = true,
                ),
            )

        val groups = timelineDateGroups(nodes, today = today)
        assertEquals(listOf("12月20日", "昨天", "今天"), groups.map { it.label })
        assertEquals(listOf(0, 1, 2), groups.map { it.firstNodeIndex })

        assertEquals(listOf("row:1", "row:3"), filterTimelineNodes(nodes, TimelineFilter(query = "android")).map { it.id })
        assertEquals(listOf("row:1", "row:3"), filterTimelineNodes(nodes, TimelineFilter(bookmarkedOnly = true)).map { it.id })
        assertEquals(listOf("row:2"), filterTimelineNodes(nodes, TimelineFilter(dateFilter = LocalDate.of(2026, 12, 21))).map { it.id })
        assertEquals(listOf("row:2"), filterTimelineNodes(nodes, TimelineFilter(query = "第2轮")).map { it.id })
    }

    @Test
    fun navigatorPreservesReturnAnchorAndTriggersUpwardPaginationNearHeadOrUnloaded() {
        val navigator = ConversationTimelineNavigator()
        val anchor =
            ChatReadingPosition(
                candidates = listOf(ReadingMark(ReadingRow("assistant", 99L, null, 1000L), null, top = 400, height = 120)),
                scroll = 420,
            )
        val remote =
            listOf(
                RemoteTimelineEntry(rowId = 10L, preview = "更早一问"),
                RemoteTimelineEntry(rowId = 20L, preview = "已加载顶问"),
                RemoteTimelineEntry(rowId = 80L, preview = "已加载中段问"),
            )
        val headLoadedNode =
            ConversationTimelineNode(
                id = "row:20",
                turnNumber = 2,
                serverRowId = 20L,
                messageUid = null,
                localMessageIndex = 1,
                sentAtMs = 0L,
                dateKey = null,
                preview = "已加载顶问",
                fullText = "已加载顶问",
                loadedInTranscript = true,
            )
        val unloadedNode =
            ConversationTimelineNode(
                id = "row:10",
                turnNumber = 1,
                serverRowId = 10L,
                messageUid = null,
                localMessageIndex = null,
                sentAtMs = 0L,
                dateKey = null,
                preview = "更早一问",
                fullText = "更早一问",
                loadedInTranscript = false,
            )

        val headPlan =
            navigator.planJump(
                sessionKey = "bot:s1",
                node = headLoadedNode,
                remoteEntries = remote,
                hasMoreEarlierHistory = true,
                currentReadingPosition = anchor,
            )
        assertTrue(headPlan is TimelineJumpPlan.RevealLoaded)
        headPlan as TimelineJumpPlan.RevealLoaded
        assertTrue(headPlan.shouldLoadEarlierHistory)
        assertEquals(10L, headPlan.earlierAnchorRowId)
        assertEquals(20L, headPlan.location.rowId)
        assertTrue(navigator.canReturnToPreviousPosition)

        // Second chained jump must keep the original pre-jump reading anchor intact.
        val remotePlan =
            navigator.planJump(
                sessionKey = "bot:s1",
                node = unloadedNode,
                remoteEntries = remote,
                hasMoreEarlierHistory = true,
                currentReadingPosition = null,
            )
        assertTrue(remotePlan is TimelineJumpPlan.LoadAndRevealRemote)
        remotePlan as TimelineJumpPlan.LoadAndRevealRemote
        assertEquals(10L, remotePlan.aroundRowId)
        assertNull(remotePlan.previousPromptRowId)

        assertEquals(anchor, navigator.consumeReturnPosition())
        assertFalse(navigator.canReturnToPreviousPosition)
    }

    @Test
    fun exactLocalMessageAndReadingAnchorDoNotCrossRefreshOrSessionBoundaries() {
        val first = userMsg("重复问题", sentAt = 12)
        val second = first.copy()
        val answer = assistantMsg("说明", 8)
        val session =
            SessionState("chat").apply {
                botProfile = "alpha"
                sessionId = "s1"
                messages = listOf(first, answer, second)
            }
        assertNull(session.locateHistoryMessage(first.copy()))
        val location = requireNotNull(session.locateHistoryMessage(second))
        assertTrue(location.original === second)
        assertTrue(location.canReveal(session))
        assertNull(location.rowId)
        assertFalse(
            location.belongsTo(
                SessionState("chat").apply {
                    botProfile = "alpha"
                    sessionId = "s1"
                },
            ),
        )
        val rows = deriveLoadedTimelineNodes(session.messages)
        val old = ChatReadingPosition(listOf(ReadingMark(ReadingRow("assistant", 8, null, 0), "body:read", 44, 78)), 57)
        session.readingPosition = old
        assertEquals(0, session.activeQuestion(rows))
        val navigator = ConversationTimelineNavigator()
        assertNotNull(navigator.destination(session, rows.last()))
        val restored = requireNotNull(navigator.returnDestination(session))
        assertEquals(old, restored.returnTo)
        assertNull(navigator.returnDestination(session))
        session.readingPosition = null
        assertNotNull(navigator.destination(session, rows.first()))
        session.readingPosition = old
        assertNotNull(navigator.destination(session, rows.last()))
        assertTrue(requireNotNull(navigator.returnDestination(session)).followLatest)
        session.botProfile = "beta"
        assertFalse(location.belongsTo(session))
        session.botProfile = "alpha"
        session.messages = listOf(first.copy(), answer, first.copy(), userMsg("新问题"))
        assertFalse(location.canReveal(session))
        session.historyEpoch++
        assertFalse(restored.belongsTo(session))
    }

    @Test
    fun unknownIndexEntryOrNonQuestionCannotRevealAnotherMessage() {
        val remote = listOf(RemoteTimelineEntry(18, "问题"))
        val node = mergeTimelineWithServerIndex(emptyList(), remote).single()
        val session =
            SessionState("chat").apply {
                botProfile = "alpha"
                sessionId = "s1"
                messages = listOf(assistantMsg("同号回答", 18))
            }
        val navigator = ConversationTimelineNavigator()
        assertNull(navigator.destination(session, node, emptyList()))
        val request = requireNotNull(navigator.destination(session, node, remote))
        assertFalse(request.hasCandidate(session))
        session.messages = listOf(userMsg("问题", 18))
        assertTrue(request.hasCandidate(session))
        session.holdForAccessLoss()
        assertFalse(request.belongsTo(session))
    }

    @Test
    fun timelineRefusesMissingOwnerOrRepeatedCursorBeforeAcceptingIndex() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = ConversationTimelineClient(api.origin, api.authenticatedHttpClient, { api.identity })
                val page =
                    JSONObject()
                        .put("session_id", "s1")
                        .put("entries", JSONArray().put(JSONObject().put("row_id", 11).put("preview", "提问")))
                        .put("pagination", JSONObject().put("has_more", true).put("next_cursor", 3))
                for (body in listOf(JSONObject(page.toString()), page.put("profile", "alpha"))) {
                    server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(body.toString()))
                    try {
                        client.fetchIndex("s1", "alpha", afterRowId = 3)
                        fail("Unverified index")
                    } catch (e: ApiException) {
                        assertEquals(502, e.httpCode)
                    }
                    assertNull(client.cached("alpha", "s1"))
                }
                try {
                    client.fetchIndex("s1", "alpha") { throw ApiException("已撤权", 403) }
                    fail("Unexpected request")
                } catch (e: ApiException) {
                    assertEquals(403, e.httpCode)
                }
                assertEquals(2, server.requestCount)
            }
        }

    @Test
    fun bookmarkStoreIsolatesPerBotAndSessionAndPrunesRemovedBots() {
        val storage = InMemoryTimelineStorage()
        val store = ConversationTimelineBookmarkStore(storage)
        val scopeA = TimelineBookmarkScope("acct-1", "alpha", "alpha:s1")
        val scopeB = TimelineBookmarkScope("acct-1", "beta", "beta:s1")

        store.toggle(scopeA, "row:10")
        store.toggle(scopeA, "row:20")
        store.toggle(scopeB, "row:10")

        assertEquals(setOf("row:10", "row:20"), store.bookmarksFor(scopeA))
        assertEquals(setOf("row:10"), store.bookmarksFor(scopeB))

        store.toggle(scopeA, "row:10")
        assertEquals(setOf("row:20"), store.bookmarksFor(scopeA))
        assertTrue(store.isBookmarked(scopeB, "row:10"))

        store.retainProfiles(setOf("alpha"))
        assertEquals(setOf("row:20"), store.bookmarksFor(scopeA))
        assertEquals(emptySet<String>(), store.bookmarksFor(scopeB))
    }

    @Test
    fun remoteTimelineParserValidatesSessionAndProfileAndParsesPagination() {
        val payload =
            JSONObject()
                .put("session_id", "sess-42")
                .put("profile", "alpha")
                .put(
                    "entries",
                    JSONArray()
                        .put(JSONObject().put("row_id", 11).put("preview", "第一问").put("timestamp", 1734700000.0))
                        .put(JSONObject().put("row_id", 25).put("preview", "第二问").put("timestamp", 1734703600)),
                ).put(
                    "pagination",
                    JSONObject()
                        .put("limit", 500)
                        .put("after_row_id", 0)
                        .put("returned", 2)
                        .put("total", 5)
                        .put("has_more", true)
                        .put("next_cursor", 25),
                )

        val page = parseRemoteTimelinePage(payload, expectedSessionId = "sess-42", expectedProfile = "alpha")
        assertEquals(2, page.entries.size)
        assertEquals(11L, page.entries[0].rowId)
        assertEquals(1734700000_000L, page.entries[0].timestampMs)
        assertTrue(page.hasMore)
        assertEquals(25L, page.nextCursor)
        assertEquals(5, page.total)

        try {
            parseRemoteTimelinePage(payload, expectedSessionId = "sess-42", expectedProfile = "beta")
            fail("Expected profile mismatch error")
        } catch (expected: ApiException) {
            assertEquals(502, expected.httpCode)
        }

        val focused = timelineNodeFocusWeight(index = 3, activeIndex = 3, scrubIndex = null)
        val distant = timelineNodeFocusWeight(index = 10, activeIndex = 3, scrubIndex = null)
        assertNotNull(focused)
        assertTrue(focused > distant)
        assertEquals(1.0f, focused, 0.001f)
        assertEquals(0.5f, distant, 0.001f)
    }

    @Test
    fun timelineClientFetchesPaginatedIndexCachesAndInvalidates() =
        runBlocking {
            MockWebServer().use { server ->
                val page1 =
                    JSONObject()
                        .put("session_id", "sess-9")
                        .put("profile", "alpha")
                        .put(
                            "entries",
                            JSONArray()
                                .put(JSONObject().put("row_id", 10).put("preview", "第一问").put("timestamp", 1734700000)),
                        ).put("pagination", JSONObject().put("has_more", true).put("next_cursor", 10).put("total", 2))
                val page2 =
                    JSONObject()
                        .put("session_id", "sess-9")
                        .put("profile", "alpha")
                        .put(
                            "entries",
                            JSONArray()
                                .put(JSONObject().put("row_id", 22).put("preview", "第二问").put("timestamp", 1734703600)),
                        ).put("pagination", JSONObject().put("has_more", false).put("next_cursor", JSONObject.NULL).put("total", 2))
                server.enqueue(MockResponse().setResponseCode(200).addHeader("Content-Type", "application/json").setBody(page1.toString()))
                server.enqueue(MockResponse().setResponseCode(200).addHeader("Content-Type", "application/json").setBody(page2.toString()))
                server.start()

                var nowMs = 1_000_000L
                val client =
                    ConversationTimelineClient(
                        base = server.url("/"),
                        client = OkHttpClient(),
                        identity = { NativeAccountIdentity(userId = "u1", provider = "local") },
                        clockMs = { nowMs },
                    )

                val first = client.fetchIndex(sessionId = "sess-9", profile = "alpha", limit = 200)
                assertEquals(listOf(10L), first.entries.map { it.rowId })
                assertFalse(first.complete)
                assertEquals(10L, first.cursor)
                val req1 = server.takeRequest()
                assertEquals("/api/sessions/sess-9/timeline?limit=200&profile=alpha", req1.path)

                val second = client.fetchIndex(sessionId = "sess-9", profile = "alpha", limit = 200)
                assertEquals(listOf(10L, 22L), second.entries.map { it.rowId })
                assertTrue(second.complete)
                val req2 = server.takeRequest()
                assertEquals("/api/sessions/sess-9/timeline?limit=200&profile=alpha&after_row_id=10", req2.path)

                // Subsequent call within TTL returns cached complete index without issuing a third HTTP request.
                val cached = client.fetchIndex(sessionId = "sess-9", profile = "alpha")
                assertEquals(2, cached.entries.size)
                assertEquals(2, server.requestCount)

                // Invalidate removes only targeted profile/session.
                client.invalidate(profile = "beta")
                assertNotNull(client.cached(profile = "alpha", sessionId = "sess-9"))
                client.invalidate(profile = "alpha", sessionId = "sess-9")
                assertNull(client.cached(profile = "alpha", sessionId = "sess-9"))

                // TTL expiration drops cached entries cleanly.
                server.enqueue(
                    MockResponse().setResponseCode(403).addHeader("Content-Type", "application/json").setBody("""{"detail":"forbidden"}"""),
                )
                nowMs += 120_000L
                try {
                    client.fetchIndex(sessionId = "sess-9", profile = "alpha")
                    fail("Expected 403 ApiException")
                } catch (expected: ApiException) {
                    assertEquals(403, expected.httpCode)
                }
            }
        }

    @Test
    fun partialTailFetchOnColdOrExpiredCacheDoesNotTruncateFullIndex() =
        runBlocking {
            MockWebServer().use { server ->
                val tailOnly =
                    JSONObject()
                        .put("session_id", "sess-tail")
                        .put("profile", "alpha")
                        .put(
                            "entries",
                            JSONArray()
                                .put(JSONObject().put("row_id", 30).put("preview", "尾部提问").put("timestamp", 1734707200)),
                        ).put("pagination", JSONObject().put("has_more", false).put("next_cursor", JSONObject.NULL).put("total", 3))
                val fullHistory =
                    JSONObject()
                        .put("session_id", "sess-tail")
                        .put("profile", "alpha")
                        .put(
                            "entries",
                            JSONArray()
                                .put(JSONObject().put("row_id", 10).put("preview", "第一问").put("timestamp", 1734700000))
                                .put(JSONObject().put("row_id", 20).put("preview", "第二问").put("timestamp", 1734703600))
                                .put(JSONObject().put("row_id", 30).put("preview", "尾部提问").put("timestamp", 1734707200)),
                        ).put("pagination", JSONObject().put("has_more", false).put("next_cursor", JSONObject.NULL).put("total", 3))
                server.enqueue(
                    MockResponse().setResponseCode(200).addHeader("Content-Type", "application/json").setBody(tailOnly.toString()),
                )
                server.enqueue(
                    MockResponse().setResponseCode(200).addHeader("Content-Type", "application/json").setBody(fullHistory.toString()),
                )
                server.start()

                val client =
                    ConversationTimelineClient(
                        base = server.url("/"),
                        client = OkHttpClient(),
                        identity = { NativeAccountIdentity(userId = "u1", provider = "local") },
                    )

                // Fetching a partial tail page with afterRowId > 0 on a cold cache must NOT poison the full cache.
                val partial = client.fetchIndex(sessionId = "sess-tail", profile = "alpha", afterRowId = 20L)
                assertEquals(listOf(30L), partial.entries.map { it.rowId })
                assertFalse(partial.complete)
                assertNull(client.cached(profile = "alpha", sessionId = "sess-tail"))

                // Subsequent full fetch still loads all 3 entries from the beginning and caches them cleanly.
                val full = client.fetchIndex(sessionId = "sess-tail", profile = "alpha")
                assertEquals(listOf(10L, 20L, 30L), full.entries.map { it.rowId })
                assertTrue(full.complete)
                assertEquals(2, server.requestCount)
                assertEquals("/api/sessions/sess-tail/timeline?limit=500&profile=alpha&after_row_id=20", server.takeRequest().path)
                assertEquals("/api/sessions/sess-tail/timeline?limit=500&profile=alpha", server.takeRequest().path)
            }
        }

    @Test
    fun revealTimelineQuestionChecksOwnershipAndPreservesChangedMessageNotice() {
        val owner =
            SessionState("s1").apply {
                botProfile = "alpha"
                sessionId = "sid-1"
            }
        val other =
            SessionState("s2").apply {
                botProfile = "beta"
                sessionId = "sid-2"
            }
        val location = TimelineLocation(owner.key, rowId = 7L).boundTo(owner)
        val requested = mutableListOf<TimelineLocation>()

        assertTrue(revealTimelineQuestion(location, true, owner, owner) { requested.add(it) })
        assertEquals(listOf(location), requested)
        assertNull(owner.queueNotice)

        assertFalse(revealTimelineQuestion(null, true, owner, owner) { requested.add(it) })
        assertEquals("消息已变化。请重新选择。", owner.queueNotice)

        owner.queueNotice = null
        assertFalse(revealTimelineQuestion(location, false, owner, owner) { requested.add(it) })
        assertEquals("消息已变化。请重新选择。", owner.queueNotice)

        owner.queueNotice = null
        assertFalse(revealTimelineQuestion(location, true, other, owner) { requested.add(it) })
        assertNull(owner.queueNotice)
    }
}
