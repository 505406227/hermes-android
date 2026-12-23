package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SessionQueryScopeTest {
    @Test
    fun limitsByCodePointAndRejectsUnqualifiedSessionsOrWrongOwner() =
        runBlocking {
            assertTrue("😀".repeat(200).fitsRemoteSessionSearch())
            assertFalse("😀".repeat(201).fitsRemoteSessionSearch())
            withDashboardTestApi { server, api ->
                val client = api.sessionControl("local", GatewayCapabilityCache(), SessionWriteCoordinator())

                fun row(
                    profile: String?,
                    id: String,
                    source: String,
                ) = JSONObject()
                    .put("profile", profile)
                    .put("session_id", id)
                    .put("source", source)
                    .put("title", "Test")
                val rows =
                    JSONArray()
                        .put(row("beta", "same", "cli"))
                        .put(row("alpha", "same", "cli").put("archived", 1).put("lineage_root", "root"))
                        .put(row("alpha", "file/other", "cli"))
                        .put(row("alpha", "third", "telegram"))
                        .put(row("alpha", "s4", "cli").put("id", "another"))
                        .put(row(null, "missing", "cli"))

                fun enqueue() {
                    server.enqueue(
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody(JSONObject().put("results", rows).toString()),
                    )
                }
                enqueue()
                val hit = client.searchSessions("alpha", "Test").single()
                assertEquals("same", hit.sessionId)
                assertEquals("root", hit.lineageRootId)
                assertTrue(hit.archived)
                assertEquals("alpha", server.takeRequest().requestUrl?.queryParameter("profile"))
                enqueue()
                val all = client.searchSessions("alpha", "Test", includeExternalSources = true)
                assertEquals(listOf("same", "third"), all.map { it.sessionId })
                try {
                    client.searchSessions("alpha", "Test", guard = { throw CancellationException("changed") })
                    fail("sent query after switching")
                } catch (_: CancellationException) {
                    assertEquals(2, server.requestCount)
                }
            }
        }

    @Test
    fun drawerUsesExactLocalPositionAheadOfServerSnippetAndNeverMergesTwoBots() {
        val scoped = profileSessionKey("alpha", "same")
        val local =
            LocalSessionSearchHit(
                DirectorySession(scoped, setOf(scoped), "alpha", 100L, false),
                "line 9",
                9,
            )
        val hits = listOf("alpha", "beta").map { RemoteSessionSearchHit("same", "same", it, it, "title", "cli") }
        var opened = ""
        val result =
            mergeSidebarSearchResults(
                emptyList(),
                listOf(local),
                hits,
                listOf("title"),
                onLocalHit = { opened = "local ${it.messageId}" },
                onRemoteHit = { opened = it.profile },
            )
        assertEquals(2, result.size)
        result.single { !it.fromCloud }.item.onSelect()
        assertEquals("local 9", opened)
        result.single { it.fromCloud }.item.onSelect()
        assertEquals("beta", opened)
    }

    @Test
    fun titleMatchStillReturnsAllFourBodyHitsIncludingDuplicateTextsAndMultiPhysicalHistories() =
        runBlocking {
            val db = FakeSessionSearchDb()
            val p1 =
                DirectorySession(
                    sessionId = "alpha/s1",
                    aliases = setOf("alpha/s1"),
                    title = "项目计划 旧分支",
                    startedAt = 100L,
                    running = false,
                    lastActiveAt = 100L,
                    storedSessionId = "alpha/p1",
                    lineageRootId = "alpha/root",
                    source = "cli",
                )
            val p2 =
                DirectorySession(
                    sessionId = "alpha/s2",
                    aliases = setOf("alpha/s2"),
                    title = "项目计划 主分支",
                    startedAt = 200L,
                    running = false,
                    lastActiveAt = 200L,
                    storedSessionId = "alpha/p2",
                    lineageRootId = "alpha/root",
                    source = "cli",
                )
            db.addSession(p1)
            db.addSession(p2)
            db.addBody("alpha/p1", "server:1", 1L, "user", 110L, "重复正文 计划核对")
            db.addBody("alpha/p1", "server:2", 2L, "assistant", 120L, "重复正文 计划核对")
            db.addBody("alpha/p2", "server:3", 3L, "user", 210L, "第三条 计划确认")
            db.addBody("alpha/p2", "server:4", 4L, "assistant", 220L, "第四条 计划落地")

            val search = LocalSessionSearch.forTestingDatabase(db, owner = "acct-1")
            val hits = search.search("计划")
            val sessionHits = hits.filterNot(LocalSessionSearchHit::isMessageHit)
            val messageHits = hits.filter(LocalSessionSearchHit::isMessageHit)

            assertEquals(2, sessionHits.size)
            assertEquals(4, messageHits.size)
            assertEquals(listOf(4L, 3L, 2L, 1L), messageHits.map { it.messageId })
            assertEquals(listOf("alpha/p2", "alpha/p2", "alpha/p1", "alpha/p1"), messageHits.map { it.entry.storedSessionId })
            assertEquals(4, messageHits.map(LocalSessionSearchHit::stableKey).distinct().size)
            assertEquals("assistant", messageHits.first().role)
            assertEquals("user", messageHits[1].role)
            assertEquals(4L, search.cachedMessage(messageHits.first())?.serverId)
            assertEquals("重复正文 计划核对", search.cachedMessage(messageHits[2])?.plainText)
            assertEquals("重复正文 计划核对", search.cachedMessage(messageHits[3])?.plainText)

            // Older branch title-only match must remain discoverable even when the newest tip lacks the term.
            val oldTitleHits = search.search("旧分支")
            assertEquals(listOf("alpha/p1"), oldTitleHits.map { it.entry.storedSessionId })
            assertNull(oldTitleHits.single().snippet)
        }

    @Test
    fun isolatesBotsWithSameBareLineageAndLocalOnlyMessages() =
        runBlocking {
            val db = FakeSessionSearchDb()
            val alphaKey = profileSessionKey("alpha", "s1")
            val betaKey = profileSessionKey("beta", "s1")
            db.addSession(
                DirectorySession(
                    sessionId = alphaKey,
                    aliases = setOf(alphaKey),
                    title = "共同标题",
                    startedAt = 100L,
                    running = false,
                    lastActiveAt = 100L,
                    storedSessionId = alphaKey,
                    lineageRootId = "shared-root",
                    source = "cli",
                ),
            )
            db.addSession(
                DirectorySession(
                    sessionId = betaKey,
                    aliases = setOf(betaKey),
                    title = "共同标题",
                    startedAt = 120L,
                    running = false,
                    lastActiveAt = 120L,
                    storedSessionId = betaKey,
                    lineageRootId = "shared-root",
                    source = "cli",
                ),
            )
            db.addBody(alphaKey, "local:user:a", null, "user", 101L, "同文 核查")
            db.addBody(alphaKey, "local:user:b", null, "user", 102L, "同文 核查")
            db.addBody(betaKey, "server:1", 1L, "assistant", 121L, "同文 核查")

            val search = LocalSessionSearch.forTestingDatabase(db, owner = "acct-1")
            val hits = search.search("核查")
            val messages = hits.filter(LocalSessionSearchHit::isMessageHit)
            assertEquals(3, messages.size)
            assertEquals(3, messages.map(LocalSessionSearchHit::stableKey).distinct().size)

            val lookup =
                object : SessionLookup {
                    override val participants = setOf("alpha", "beta")

                    override fun canRead(hit: LocalSessionSearchHit) = true

                    override fun canRead(hit: RemoteSessionSearchHit) = true

                    override suspend fun search(
                        query: String,
                        profile: String?,
                        external: Boolean,
                        manual: Boolean,
                    ) = Result.success(RemoteSessionResults(emptyList()))
                }
            val sections =
                buildMessageSearchSections(
                    term = "核查",
                    roster = listOf("alpha", "beta"),
                    accessible = listOf("alpha", "beta"),
                    verified = listOf("alpha", "beta"),
                    botLabels = mapOf("alpha" to "助手", "beta" to "助手"),
                    rows = emptyList(),
                    cached = hits,
                    matches = emptyList(),
                    artifacts = emptyList(),
                    jobs = emptyList(),
                    search = lookup,
                    denied = { _, _ -> false },
                    onConversation = {},
                    onLocal = {},
                    onRemote = {},
                    onBot = {},
                    onAttachment = {},
                    onScheduled = { _, _ -> },
                )
            val messageRows = sections["消息"].orEmpty()
            assertEquals(3, messageRows.size)
            assertTrue(messageRows.any { "助手 (alpha)" in it.summary && "仅本机" in it.summary })
            assertTrue(messageRows.any { "助手 (beta)" in it.summary })

            // Verify sidebar merge keeps exact local message hit even when a title hit appears first.
            val scoped = alphaKey
            val titleHit =
                LocalSessionSearchHit(
                    DirectorySession(
                        scoped,
                        setOf(scoped),
                        "title",
                        100L,
                        false,
                        storedSessionId = scoped,
                        lineageRootId = "shared-root",
                        source = "cli",
                    ),
                    null,
                    null,
                )
            val bodyHit =
                LocalSessionSearchHit(
                    DirectorySession(
                        scoped,
                        setOf(scoped),
                        "title",
                        100L,
                        false,
                        storedSessionId = scoped,
                        lineageRootId = "shared-root",
                        source = "cli",
                    ),
                    "line 9",
                    9L,
                )
            var picked = ""
            val merged =
                mergeSidebarSearchResults(
                    emptyList(),
                    listOf(titleHit, bodyHit),
                    listOf(RemoteSessionSearchHit("s1", "shared-root", "beta", "title", snippet = "title", source = "cli")),
                    listOf("title"),
                    onLocalHit = { picked = "local ${it.messageId}" },
                    onRemoteHit = { picked = it.profile },
                )
            assertEquals(2, merged.size)
            merged.single { !it.fromCloud }.item.onSelect()
            assertEquals("local 9", picked)
            merged.single { it.fromCloud }.item.onSelect()
            assertEquals("beta", picked)
        }

    @Test
    fun handlesLongTextWindowNfkcExpansionSurrogatePairsAndStaleGuard() =
        runBlocking {
            val longPrefix = "ﬁ😀".repeat(800)
            val longText = "${longPrefix}核心关键词位于尾部结束。"
            val snippet = sessionSearchSnippet(longText, "核心关键词")
            assertTrue(snippet.startsWith("…"))
            assertTrue(snippet.contains("核心关键词"))

            val longTerm = "长".repeat(120)
            val longTermSnippet = sessionSearchSnippet("前".repeat(100) + longTerm + "后".repeat(100), longTerm)
            assertTrue(longTermSnippet.contains(longTerm))

            val ranges = findFoldedTermRanges("😀 ＡＢＣ ﬁle İstanbul", listOf("abc", "file", "i\u0307stanbul"))
            assertNotNull(ranges)
            assertEquals(3, ranges.size)
            for (range in ranges) {
                assertTrue(range.first >= 0 && range.last < "😀 ＡＢＣ ﬁle İstanbul".length)
            }

            val db = FakeSessionSearchDb()
            db.addSession(
                DirectorySession(
                    sessionId = "alpha/long",
                    aliases = setOf("alpha/long"),
                    title = "长文窗口",
                    startedAt = 10L,
                    running = false,
                    lastActiveAt = 10L,
                    storedSessionId = "alpha/long",
                    lineageRootId = "alpha/long",
                    source = "cli",
                ),
            )
            db.addBody("alpha/long", "server:7", 7L, "assistant", 20L, "ﬁ".repeat(600) + "尾部命中标记" + "尾".repeat(17_000))
            val search = LocalSessionSearch.forTestingDatabase(db, owner = "acct-long")
            val hit = search.search("尾部命中标记").single(LocalSessionSearchHit::isMessageHit)
            assertTrue(hit.snippet.orEmpty().contains("尾部命中标记"))
            assertEquals(7L, search.cachedMessage(hit)?.serverId)
            assertTrue(
                search
                    .cachedMessage(hit)
                    ?.plainText
                    .orEmpty()
                    .length > 17_000,
            )

            val guard = SidebarSearchRequestGuard()
            val oldToken = guard.begin("旧词", "0:0")
            val newToken = guard.begin("新词", "0:0")
            assertFalse(guard.isCurrent(oldToken, "旧词", "0:0"))
            assertTrue(guard.isCurrent(newToken, "新词", "0:0"))
            guard.invalidate()
            assertFalse(guard.isCurrent(newToken, "新词", "0:0"))
        }
}

private class FakeSessionSearchDb : SessionSearchDb {
    private data class BodyRow(
        val storedId: String,
        val bodyKey: String,
        val serverId: Long?,
        val role: String,
        val sentAt: Long,
        val body: String,
        val folded: String,
    )

    private val sessions = linkedMapOf<String, DirectorySession>()
    private val bodies = mutableListOf<BodyRow>()

    fun addSession(entry: DirectorySession) {
        sessions[entry.storedSessionId] = entry
    }

    fun addBody(
        storedId: String,
        bodyKey: String,
        serverId: Long?,
        role: String,
        sentAt: Long,
        body: String,
    ) {
        bodies += BodyRow(storedId, bodyKey, serverId, role, sentAt, body, foldSessionSearchText(body))
    }

    override fun rawQuery(
        sql: String,
        selectionArgs: Array<String>?,
    ): SearchRowCursor {
        val normalized = sql.replace(Regex("\\s+"), " ").trim()
        return when {
            normalized.startsWith("SELECT $SEARCH_SESSION_COLUMNS FROM sessions") -> {
                val rows =
                    sessions.values
                        .sortedWith(
                            compareByDescending<DirectorySession> { it.lastActiveAt }
                                .thenByDescending { it.startedAt }
                                .thenByDescending { it.storedSessionId },
                        ).map { entry ->
                            listOf<Any?>(
                                entry.storedSessionId,
                                entry.sessionId,
                                entry.lineageRootId,
                                entry.title,
                                JSONArray(entry.aliases.sorted()).toString(),
                                entry.startedAt,
                                entry.lastActiveAt,
                                entry.messageCount,
                                1,
                                entry.source,
                                if (entry.archived) 1 else 0,
                                if (entry.pinned) 1 else 0,
                                entry.projectId,
                            )
                        }
                ListSearchRowCursor(rows)
            }
            normalized.startsWith("SELECT stored_id,body_key,server_id,instr(folded,?)") -> {
                val term = selectionArgs?.getOrNull(0).orEmpty()
                val marker = selectionArgs?.getOrNull(1).orEmpty()
                val rows =
                    bodies
                        .filter { cpInstr(it.folded, term) > 0 }
                        .sortedWith(
                            compareBy<BodyRow> { it.serverId == null }
                                .thenByDescending { it.sentAt }
                                .thenByDescending { it.serverId ?: Long.MIN_VALUE }
                                .thenBy { it.storedId }
                                .thenBy { it.bodyKey },
                        ).map { row ->
                            val markerPos = if (row.role == "user" && row.serverId != null) cpInstr(row.body, marker) else 0
                            listOf<Any?>(
                                row.storedId,
                                row.bodyKey,
                                row.serverId,
                                cpInstr(row.folded, term),
                                markerPos,
                                row.role,
                                row.sentAt,
                            )
                        }
                ListSearchRowCursor(rows)
            }
            normalized.startsWith("SELECT substr(body,?,") && normalized.contains(",length(body) FROM bodies") -> {
                val start = selectionArgs?.getOrNull(0)?.toIntOrNull() ?: 1
                val len =
                    Regex("substr\\(body,\\?,(\\d+)\\)")
                        .find(normalized)
                        ?.groupValues
                        ?.get(1)
                        ?.toIntOrNull() ?: 192
                val storedId = selectionArgs?.getOrNull(1).orEmpty()
                val bodyKey = selectionArgs?.getOrNull(2).orEmpty()
                val row = bodies.firstOrNull { it.storedId == storedId && it.bodyKey == bodyKey }
                val rows =
                    if (row ==
                        null
                    ) {
                        emptyList()
                    } else {
                        listOf(listOf<Any?>(cpSubstr(row.body, start, len), row.body.codePointCount(0, row.body.length)))
                    }
                ListSearchRowCursor(rows)
            }
            normalized.startsWith("SELECT role,server_id,sent_at,length(body),substr(body,1,") -> {
                val len =
                    Regex("substr\\(body,1,(\\d+)\\)")
                        .find(normalized)
                        ?.groupValues
                        ?.get(1)
                        ?.toIntOrNull() ?: 16_384
                val storedId = selectionArgs?.getOrNull(0).orEmpty()
                val bodyKey = selectionArgs?.getOrNull(1).orEmpty()
                val row = bodies.firstOrNull { it.storedId == storedId && it.bodyKey == bodyKey }
                val rows =
                    if (row == null) {
                        emptyList()
                    } else {
                        listOf(
                            listOf<Any?>(
                                row.role,
                                row.serverId,
                                row.sentAt,
                                row.body.codePointCount(0, row.body.length),
                                cpSubstr(row.body, 1, len),
                            ),
                        )
                    }
                ListSearchRowCursor(rows)
            }
            normalized.startsWith("SELECT substr(body,?,") -> {
                val start = selectionArgs?.getOrNull(0)?.toIntOrNull() ?: 1
                val len =
                    Regex("substr\\(body,\\?,(\\d+)\\)")
                        .find(normalized)
                        ?.groupValues
                        ?.get(1)
                        ?.toIntOrNull() ?: 16_384
                val storedId = selectionArgs?.getOrNull(1).orEmpty()
                val bodyKey = selectionArgs?.getOrNull(2).orEmpty()
                val row = bodies.firstOrNull { it.storedId == storedId && it.bodyKey == bodyKey }
                val rows = if (row == null) emptyList() else listOf(listOf<Any?>(cpSubstr(row.body, start, len)))
                ListSearchRowCursor(rows)
            }
            else -> ListSearchRowCursor(emptyList())
        }
    }

    override fun delete(
        table: String,
        whereClause: String?,
        whereArgs: Array<String>?,
    ): Int = 0

    override fun replaceOrThrow(
        table: String,
        values: Map<String, Any?>,
    ) = Unit

    override fun execSQL(
        sql: String,
        bindArgs: Array<Any>,
    ) = Unit

    override fun beginTransaction() = Unit

    override fun setTransactionSuccessful() = Unit

    override fun endTransaction() = Unit

    private fun cpInstr(
        haystack: String,
        needle: String,
    ): Int {
        if (needle.isEmpty()) return 1
        val idx = haystack.indexOf(needle)
        return if (idx < 0) 0 else haystack.codePointCount(0, idx) + 1
    }

    private fun cpSubstr(
        text: String,
        start1Based: Int,
        length: Int,
    ): String {
        val total = text.codePointCount(0, text.length)
        val fromCp = (start1Based - 1).coerceIn(0, total)
        val toCp = (fromCp + length).coerceIn(fromCp, total)
        return text.substring(text.offsetByCodePoints(0, fromCp), text.offsetByCodePoints(0, toCp))
    }
}

private class ListSearchRowCursor(
    private val rows: List<List<Any?>>,
) : SearchRowCursor {
    override var position: Int = -1
        private set
    override val columnCount: Int
        get() = rows.firstOrNull()?.size ?: 0

    override fun moveToFirst(): Boolean {
        position = 0
        return rows.isNotEmpty()
    }

    override fun moveToNext(): Boolean {
        position++
        return position in rows.indices
    }

    override fun isNull(columnIndex: Int): Boolean = rows[position][columnIndex] == null

    override fun getString(columnIndex: Int): String = rows[position][columnIndex]?.toString().orEmpty()

    override fun getInt(columnIndex: Int): Int = (rows[position][columnIndex] as? Number)?.toInt() ?: 0

    override fun getLong(columnIndex: Int): Long = (rows[position][columnIndex] as? Number)?.toLong() ?: 0L

    override fun close() = Unit
}
