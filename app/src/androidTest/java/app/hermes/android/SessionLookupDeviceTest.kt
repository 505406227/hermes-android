package app.hermes.android

import android.database.sqlite.SQLiteDatabase
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SessionLookupDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun typingAndLocalRetryStayOnPhoneOnlyExplicitLookupCanReachTheChosenBots() {
        val query = mutableStateOf("初始词")
        val channels = mutableStateOf(false)
        val selected = mutableStateOf<String?>("alpha")
        val offline = mutableStateOf(false)
        var localFails = false
        val local =
            object : LocalSessionSearchSource {
                override val revision = MutableStateFlow(0L)

                override suspend fun search(
                    query: String,
                    forkChildKeys: Set<String>,
                ): List<LocalSessionSearchHit> {
                    check(!localFails)
                    return emptyList()
                }
            }
        val posted = mutableListOf<Triple<String, String?, Boolean>>()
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
                ): Result<RemoteSessionResults> {
                    check(manual)
                    posted += Triple(query, profile, external)
                    return Result.success(RemoteSessionResults(emptyList()))
                }
            }
        ui.setContent {
            HermesTheme {
                SidebarSearchResults(
                    LocalPalette.current,
                    query.value,
                    emptyList(),
                    local,
                    {},
                    Modifier.fillMaxSize(),
                    remoteSearch = lookup,
                    selectedBotProfile = selected.value,
                    includeExternalChannels = channels.value,
                    onClearBotFilter = { selected.value = null },
                    isOffline = offline.value,
                )
            }
        }
        ui.onNodeWithText("本机没有匹配的会话").assertIsDisplayed()
        ui.onNodeWithText("实例搜索范围 · alpha · 私聊，含已归档").assertIsDisplayed()
        ui.runOnIdle {
            query.value = "本机"
            localFails = true
        }
        ui.onNodeWithText("本机记录暂时无法读取。").assertIsDisplayed()
        ui.runOnIdle { localFails = false }
        ui.onNodeWithText("重新搜索本机").performScrollTo().performClick()
        ui.onNodeWithText("本机没有匹配的会话").assertIsDisplayed()
        ui.runOnIdle { assertEquals(0, posted.size) }
        ui.onNodeWithText("在当前实例中搜索").performClick()
        ui.onNodeWithText("没有匹配的会话").assertIsDisplayed()
        ui.runOnIdle { assertEquals(Triple("本机", "alpha", false), posted.single()) }
        ui.onNodeWithText("在全部 Bot 中搜索").performScrollTo().performClick()
        ui.runOnIdle { channels.value = true }
        ui.onNodeWithText("实例搜索范围 · 2 个 Bot · 私聊和外部渠道，含已归档").assertIsDisplayed()
        ui.runOnIdle { offline.value = true }
        ui.onNodeWithText("当前仅搜索本机记录").assertIsDisplayed()
        ui.runOnIdle { offline.value = false }
        ui.onNodeWithText("在当前实例中搜索").assertIsDisplayed()
        ui.runOnIdle { assertEquals(1, posted.size) }
        ui.onNodeWithText("在当前实例中搜索").performClick()
        ui.runOnIdle { assertEquals(Triple("本机", null, true), posted.last()) }
        ui.runOnIdle { query.value = "新词" }
        ui.onNodeWithText("本机没有匹配的会话").assertIsDisplayed()
        ui.runOnIdle { assertEquals(2, posted.size) }
    }

    @Test fun messageSearchShowsFourBodyHitsSeparatesSessionsSupportsLargeFontAndManualEarlierLookup() {
        val p1 =
            DirectorySession(
                sessionId = profileSessionKey("alpha", "s1"),
                aliases = setOf(profileSessionKey("alpha", "s1")),
                title = "项目计划",
                startedAt = 100L,
                running = false,
                lastActiveAt = 100L,
                storedSessionId = profileSessionKey("alpha", "p1"),
                lineageRootId = profileSessionKey("alpha", "root"),
                source = "cli",
            )
        val p2 =
            DirectorySession(
                sessionId = profileSessionKey("alpha", "s2"),
                aliases = setOf(profileSessionKey("alpha", "s2")),
                title = "项目计划",
                startedAt = 200L,
                running = false,
                lastActiveAt = 200L,
                storedSessionId = profileSessionKey("alpha", "p2"),
                lineageRootId = profileSessionKey("alpha", "root"),
                source = "cli",
            )
        val hits =
            listOf(
                LocalSessionSearchHit(p2, null, null),
                LocalSessionSearchHit(p2, "第一条正文 计划确认", 1L, SessionSearchSourceRow("acct", p2.storedSessionId, "server:1"), "user"),
                LocalSessionSearchHit(p2, "第二条正文 计划核对", 2L, SessionSearchSourceRow("acct", p2.storedSessionId, "server:2"), "assistant"),
                LocalSessionSearchHit(p1, "重复正文 计划归档", 3L, SessionSearchSourceRow("acct", p1.storedSessionId, "server:3"), "user"),
                LocalSessionSearchHit(p1, "重复正文 计划归档", 4L, SessionSearchSourceRow("acct", p1.storedSessionId, "server:4"), "assistant"),
            )
        val staleStarted = CompletableDeferred<Unit>()
        val staleGate = CompletableDeferred<List<LocalSessionSearchHit>>()
        val local =
            object : LocalSessionSearchSource {
                override val revision = MutableStateFlow(0L)

                override suspend fun search(
                    query: String,
                    forkChildKeys: Set<String>,
                ): List<LocalSessionSearchHit> =
                    if (query == "旧词") {
                        staleStarted.complete(Unit)
                        staleGate.await()
                    } else {
                        hits
                    }
            }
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
        val opened = mutableListOf<Pair<String, Long?>>()
        val earlierCalls = mutableListOf<String>()
        ui.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1.5f)) {
                HermesTheme {
                    MessageSearchContent(
                        roster = listOf("alpha", "beta"),
                        directoryVerified = true,
                        directoryDenied = false,
                        botLabels = mapOf("alpha" to "助手", "beta" to "助手"),
                        rows = emptyList(),
                        local = local,
                        artifacts = emptyList(),
                        jobs = emptyList(),
                        search = lookup,
                        canListSessions = { true },
                        denied = { _, _ -> false },
                        onConversation = {},
                        onBot = {},
                        onAttachment = {},
                        onScheduled = { _, _ -> },
                        onLocal = { opened += it.entry.storedSessionId to it.messageId },
                        onRemote = {},
                        onBack = {},
                        onSearchEarlier = { earlierCalls += it },
                    )
                }
            }
        }
        ui.onNodeWithText("搜索会话、消息或 Bot").performTextInput("旧词")
        ui.waitUntil(2_000) { staleStarted.isCompleted }
        ui.onNodeWithContentDescription("清空搜索").performClick()
        ui.onNodeWithText("搜索会话、消息或 Bot").performTextInput("计划")
        ui.waitUntil(2_000) { ui.onAllNodesWithText("消息 · 4").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("message-search-results").performScrollToNode(hasText("会话 · 1"))
        ui.onNodeWithText("会话 · 1").assertIsDisplayed()
        ui.onNodeWithTag("message-search-results").performScrollToNode(hasText("消息 · 4"))
        ui.onNodeWithText("消息 · 4").assertIsDisplayed()
        ui.runOnIdle {
            staleGate.complete(listOf(LocalSessionSearchHit(p1, "过时结果", 99L, SessionSearchSourceRow("acct", "alpha/p1", "server:99"))))
            assertEquals(0, earlierCalls.size)
        }
        ui.onNodeWithText("过时结果").assertDoesNotExist()
        ui.onNodeWithTag("message-search-results").performScrollToNode(hasText("查找更早消息"))
        ui.onNodeWithText("查找更早消息").performClick()
        ui.runOnIdle { assertEquals(listOf("计划"), earlierCalls) }
        ui.onNodeWithTag("message-search-results").performScrollToNode(hasText("更多"))
        ui.onNodeWithText("更多").performClick()
        ui.onNodeWithTag("message-search-results").performScrollToNode(hasText("第一条正文 计划确认"))
        ui.onNodeWithText("第一条正文 计划确认").performClick()
        ui.onNodeWithTag("message-search-results").performScrollToNode(hasText("第二条正文 计划核对"))
        ui.onNodeWithText("第二条正文 计划核对").performClick()
        ui.onNodeWithTag("message-search-results").performScrollToNode(hasText("重复正文 计划归档"))
        ui.onAllNodesWithText("重复正文 计划归档")[0].performClick()
        ui.onAllNodesWithText("重复正文 计划归档")[1].performClick()
        ui.runOnIdle {
            assertEquals(
                listOf(
                    p2.storedSessionId to 1L,
                    p2.storedSessionId to 2L,
                    p1.storedSessionId to 3L,
                    p1.storedSessionId to 4L,
                ),
                opened,
            )
        }
        ui.onNodeWithContentDescription("清空搜索").performClick()
        ui.onNodeWithText("输入关键词查找对话、群聊、消息、Bot、成果或定时任务。").assertIsDisplayed()
    }

    @Test fun anExactMessageAndItsChatShareTheArchiveBadgeAfterAnExplicitServerSearch() {
        val key = profileSessionKey("alpha", "same")
        val entry = DirectorySession(key, setOf(key), "旅行札记", 100L, false)
        val localHit = LocalSessionSearchHit(entry, "今天出发", 9L)
        val local =
            object : LocalSessionSearchSource {
                override val revision = MutableStateFlow(0L)

                override suspend fun search(
                    query: String,
                    forkChildKeys: Set<String>,
                ) = listOf(localHit)
            }
        var requests = 0
        val lookup =
            object : SessionLookup {
                override val participants = setOf("alpha")

                override fun canRead(hit: LocalSessionSearchHit) = true

                override fun canRead(hit: RemoteSessionSearchHit) = true

                override suspend fun search(
                    query: String,
                    profile: String?,
                    external: Boolean,
                    manual: Boolean,
                ): Result<RemoteSessionResults> {
                    check(manual)
                    requests++
                    val remote = RemoteSessionSearchHit("same", "same", "alpha", "旅行札记", "出发", "cli", archived = true)
                    return Result.success(RemoteSessionResults(listOf(remote)))
                }
            }
        val opened = mutableListOf<LocalSessionSearchHit>()
        ui.setContent {
            HermesTheme {
                SidebarSearchResults(
                    LocalPalette.current,
                    "出发",
                    emptyList(),
                    local,
                    { opened += it },
                    Modifier.fillMaxSize(),
                    remoteSearch = lookup,
                    onRemoteHit = { error("Use the exact local message") },
                )
            }
        }
        val results = ui.onNodeWithTag("sidebar-search-results")
        results.performScrollToNode(hasText("旅行札记"))
        ui.onNodeWithText("已归档").assertDoesNotExist()
        ui.runOnIdle { assertEquals(0, requests) }
        results.performScrollToNode(hasText("在当前实例中搜索"))
        ui.onNodeWithText("在当前实例中搜索").performClick()
        results.performScrollToNode(hasText("已归档"))
        ui.onNodeWithText("已归档").assertIsDisplayed().performClick()
        results.performScrollToNode(hasText("旅行札记 · 已归档", substring = true))
        ui.onNodeWithText("旅行札记 · 已归档", substring = true).assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals(1, requests)
            assertEquals(listOf(localHit, localHit), opened)
        }
    }

    @Test fun sidebarSearchRendersSeparateMessageHitsAcrossPhysicalHistories() {
        val p1 =
            DirectorySession(
                sessionId = "alpha/s1",
                aliases = setOf("alpha/s1"),
                title = "主对话",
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
                title = "主对话",
                startedAt = 200L,
                running = false,
                lastActiveAt = 200L,
                storedSessionId = "alpha/p2",
                lineageRootId = "alpha/root",
                source = "cli",
            )
        val hits =
            listOf(
                LocalSessionSearchHit(p2, null, null),
                LocalSessionSearchHit(
                    p2,
                    "分支二正文 长文本" + "内容".repeat(24),
                    2L,
                    SessionSearchSourceRow("acct", "alpha/p2", "server:2"),
                    "assistant",
                ),
                LocalSessionSearchHit(p1, "分支一正文 命中", 1L, SessionSearchSourceRow("acct", "alpha/p1", "server:1"), "user"),
            )
        val local =
            object : LocalSessionSearchSource {
                override val revision = MutableStateFlow(0L)

                override suspend fun search(
                    query: String,
                    forkChildKeys: Set<String>,
                ): List<LocalSessionSearchHit> = hits
            }
        val opened = mutableListOf<Pair<String, Long?>>()
        val earlierCalls = mutableListOf<String>()
        ui.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1.45f)) {
                HermesTheme {
                    SidebarSearchResults(
                        palette = LocalPalette.current,
                        query = "命中",
                        visible = emptyList(),
                        source = local,
                        onHit = { opened += it.entry.storedSessionId to it.messageId },
                        modifier = Modifier.fillMaxSize(),
                        botLabels = mapOf("alpha" to "助手"),
                        onSearchEarlier = { earlierCalls += it },
                    )
                }
            }
        }
        ui.onNodeWithTag("sidebar-search-results").performScrollToNode(hasText("消息 · 2"))
        ui.onNodeWithText("消息 · 2").assertIsDisplayed()
        ui.onNodeWithTag("sidebar-search-results").performScrollToNode(hasText("分支一正文 命中"))
        ui.onNodeWithText("分支一正文 命中").performClick()
        ui.runOnIdle { assertEquals(listOf("alpha/p1" to 1L), opened) }
        ui.onNodeWithTag("sidebar-search-results").performScrollToNode(hasText("查找更早消息"))
        ui.onNodeWithText("查找更早消息").performClick()
        ui.runOnIdle { assertEquals(listOf("命中"), earlierCalls) }
    }

    @Test fun realEarlierMessagePanelChoosesOneSessionPagesManuallyAndUpdatesLocalResultsWithoutSendingKeyword() {
        val p1 =
            DirectorySession(
                sessionId = profileSessionKey("alpha", "s1"),
                aliases = setOf(profileSessionKey("alpha", "s1")),
                title = "主对话",
                startedAt = 100L,
                running = false,
                lastActiveAt = 100L,
                storedSessionId = profileSessionKey("alpha", "p1"),
                lineageRootId = profileSessionKey("alpha", "root"),
                source = "cli",
            )
        val p2 =
            DirectorySession(
                sessionId = profileSessionKey("alpha", "s2"),
                aliases = setOf(profileSessionKey("alpha", "s2")),
                title = "归档对话",
                startedAt = 200L,
                running = false,
                lastActiveAt = 200L,
                storedSessionId = profileSessionKey("alpha", "p2"),
                lineageRootId = profileSessionKey("alpha", "p2"),
                archived = true,
                source = "cli",
            )
        val revision = MutableStateFlow(0L)
        val indexed =
            mutableListOf(
                LocalSessionSearchHit(p1, "初始命中 合同", 10L, SessionSearchSourceRow("acct", p1.storedSessionId, "server:10"), "user"),
            )
        val local =
            object : LocalSessionSearchSource {
                override val revision = revision

                override suspend fun search(
                    query: String,
                    forkChildKeys: Set<String>,
                ): List<LocalSessionSearchHit> = if (query.contains("合同")) indexed.toList() else emptyList()
            }
        val fetchedCalls = mutableListOf<Pair<String, Int>>()
        val onlineState = mutableStateOf(true)
        val controller = EarlierMessageSearchController()
        val fetcher =
            object : EarlierHistoryPageFetcher {
                override suspend fun resolveInitialOffset(target: EarlierMessageTarget): Int = 50

                override suspend fun loadPage(
                    target: EarlierMessageTarget,
                    offset: Int,
                    stillCurrent: () -> Boolean,
                ): SessionMessagesOutcome {
                    fetchedCalls += target.storedSessionId to offset
                    indexed +=
                        LocalSessionSearchHit(
                            p1,
                            "更早一页 合同补充",
                            2L,
                            SessionSearchSourceRow("acct", p1.storedSessionId, "server:2"),
                            "assistant",
                        )
                    revision.value++
                    return SessionMessagesOutcome.Success(emptyList(), hasMore = false)
                }
            }
        val opened = mutableListOf<Pair<String, Long?>>()
        val lookup =
            object : SessionLookup {
                override val participants = setOf("alpha")

                override fun canRead(hit: LocalSessionSearchHit) = true

                override fun canRead(hit: RemoteSessionSearchHit) = true

                override suspend fun search(
                    query: String,
                    profile: String?,
                    external: Boolean,
                    manual: Boolean,
                ) = Result.success(RemoteSessionResults(emptyList()))
            }
        ui.setContent {
            val density = LocalDensity.current
            val host =
                EarlierMessageSearchHost(
                    controller = controller,
                    scopeKey = "acct-device-1",
                    directoryEntries = listOf(p1, p2),
                    botLabels = mapOf("alpha" to "助手"),
                    online = onlineState.value,
                    restricted = false,
                    directoryDenied = false,
                    directoryVerified = true,
                    canListSessions = { true },
                    isDenied = { _, _ -> false },
                    fetcher = fetcher,
                )
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1.45f)) {
                HermesTheme {
                    MessageSearchContent(
                        roster = listOf("alpha"),
                        directoryVerified = true,
                        directoryDenied = false,
                        botLabels = mapOf("alpha" to "助手"),
                        rows = emptyList(),
                        local = local,
                        artifacts = emptyList(),
                        jobs = emptyList(),
                        search = lookup,
                        canListSessions = { true },
                        denied = { _, _ -> false },
                        onConversation = {},
                        onBot = {},
                        onAttachment = {},
                        onScheduled = { _, _ -> },
                        onLocal = { opened += it.entry.storedSessionId to it.messageId },
                        onRemote = {},
                        onBack = {},
                        earlierMessageSearch = host,
                    )
                }
            }
        }
        ui.onNodeWithText("搜索会话、消息或 Bot").performTextInput("合同")
        ui.waitUntil(2_000) { ui.onAllNodesWithText("消息 · 1").fetchSemanticsNodes().isNotEmpty() }
        ui.runOnIdle { assertEquals(0, fetchedCalls.size) }

        // Expand chooser: local hit and remote-only session are clearly separated; no request yet.
        ui.onNodeWithTag("message-search-results").performScrollToNode(hasText("查找更早消息"))
        ui.onNodeWithText("查找更早消息").performClick()
        ui.onNodeWithTag("message-search-results").performScrollToNode(hasText("本机已命中 · 可手动查更早"))
        ui.onNodeWithText("本机已命中 · 可手动查更早").assertIsDisplayed()
        ui.onNodeWithTag("message-search-results").performScrollToNode(hasText("其他可选会话 · 需联网读历史"))
        ui.onNodeWithText("其他可选会话 · 需联网读历史").assertIsDisplayed()
        ui.runOnIdle { assertEquals(0, fetchedCalls.size) }

        // Select the single local-matched session -> fetches offset 50 once, preserves query, refreshes local results.
        ui.onNodeWithTag("message-search-results").performScrollToNode(hasText("主对话"))
        ui.onNodeWithText("主对话").performClick()
        ui.waitUntil(2_000) { ui.onAllNodesWithText("消息 · 2").fetchSemanticsNodes().isNotEmpty() }
        ui.runOnIdle { assertEquals(listOf(p1.storedSessionId to 50), fetchedCalls) }
        ui.onNodeWithTag("message-search-results").performScrollToNode(hasText("更早一页 合同补充"))
        ui.onNodeWithText("更早一页 合同补充").performClick()
        ui.runOnIdle { assertEquals(listOf(p1.storedSessionId to 2L), opened) }

        // Offline shows guidance and does not trigger any request on reconnect.
        ui.runOnIdle { onlineState.value = false }
        ui.onNodeWithTag("message-search-results").performScrollToNode(hasText("当前离线，仅显示本机已加载命中。恢复网络后可手动重试。"))
        ui.onNodeWithText("当前离线，仅显示本机已加载命中。恢复网络后可手动重试。").assertIsDisplayed()
        ui.runOnIdle {
            onlineState.value = true
            assertEquals(1, fetchedCalls.size)
        }
        ui.onNodeWithContentDescription("清空搜索").performClick()
        ui.onNodeWithText("输入关键词查找对话、群聊、消息、Bot、成果或定时任务。").assertIsDisplayed()
    }

    @Test fun learningAboutAForkRegroupsLocalHitsWithoutRepeatingTheRemoteSearch() {
        val child = profileSessionKey("alpha", "tip")
        val known = mutableStateOf(emptySet<String>())
        val received = mutableListOf<Set<String>>()
        val local =
            object : LocalSessionSearchSource {
                override val revision = MutableStateFlow(0L)

                override suspend fun search(
                    query: String,
                    forkChildKeys: Set<String>,
                ): List<LocalSessionSearchHit> {
                    received += forkChildKeys
                    return emptyList()
                }
            }
        var requests = 0
        val lookup =
            object : SessionLookup {
                override val participants = setOf("alpha")

                override fun canRead(hit: LocalSessionSearchHit) = true

                override fun canRead(hit: RemoteSessionSearchHit) = true

                override suspend fun search(
                    query: String,
                    profile: String?,
                    external: Boolean,
                    manual: Boolean,
                ): Result<RemoteSessionResults> {
                    check(manual)
                    requests++
                    return Result.success(RemoteSessionResults(emptyList()))
                }
            }
        ui.setContent {
            HermesTheme {
                SidebarSearchResults(
                    LocalPalette.current,
                    "查找",
                    emptyList(),
                    local,
                    {},
                    Modifier.fillMaxSize(),
                    remoteSearch = lookup,
                    forkChildKeys = known.value,
                )
            }
        }
        ui.onNodeWithText("本机没有匹配的会话").assertIsDisplayed()
        ui.onNodeWithText("在当前实例中搜索").performScrollTo().performClick()
        ui.onNodeWithText("没有匹配的会话").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(1, requests)
            assertEquals(emptySet<String>(), received.last())
            known.value = setOf(child)
        }
        ui.runOnIdle {
            assertEquals(setOf(child), received.last())
            assertEquals(1, requests)
        }
    }

    @Test fun sqliteKeepsArchivedForkHitsOnTheirOwnPhysicalMessagesAndNeverCombinesTheirTerms() {
        val root = profileSessionKey("alpha", "root")
        val tip = profileSessionKey("alpha", "tip")
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE sessions ($SEARCH_SESSION_COLUMNS)")
            db.execSQL("CREATE TABLE bodies (stored_id,body_key,server_id,role,sent_at,body,folded)")
            val keys = JSONArray(listOf(root, tip)).toString()
            for ((i, id) in listOf(root, tip).withIndex()) {
                db.execSQL(
                    "INSERT INTO sessions VALUES (?,?,?,'同名记录',?,1,2,1,1,'cli',?,0,null)",
                    arrayOf<Any>(id, root, root, keys, i),
                )
                val body = if (id == root) "上午 记录" else "下午 记录"
                db.execSQL(
                    "INSERT INTO bodies VALUES (?,'server:42',42,'user',4,?,?)",
                    arrayOf(id, body, foldSessionSearchText(body)),
                )
            }
            val store = AndroidSessionSearchDb(db)

            fun search(
                input: String,
                branches: Set<String>,
            ) = store.findSessionHits("owner", sessionSearchTerms(input), branches) {}
            assertEquals(2, search("上午 下午", emptySet()).size)
            assertEquals(0, search("上午 下午", setOf(tip)).size)
            assertEquals(1, search("同名", emptySet()).size)
            assertEquals(2, search("同名", setOf(tip)).size)
            val matches = search("记录", setOf(tip)).filter(LocalSessionSearchHit::isMessageHit)
            assertEquals(2, matches.map(LocalSessionSearchHit::stableKey).distinct().size)
            val archived = matches.single { it.entry.archived }
            assertEquals(tip, archived.source?.storedId)
            assertEquals(42L, archived.messageId)
            assertEquals("下午 记录", archived.snippet)
            val current = matches.single { !it.entry.archived }
            assertEquals(root, current.source?.storedId)
            assertEquals(42L, current.messageId)
            assertEquals("上午 记录", current.snippet)
        }
    }
}
