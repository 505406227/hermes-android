package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionEditRowsTest {
    private val root = profileSessionKey("alpha", "root")
    private val tip = profileSessionKey("alpha", "tip")
    private val foreign = profileSessionKey("other", "tip")
    private val previous = DirectorySession(root, setOf(root, tip), "会话", 1L, false, storedSessionId = tip, source = "gateway")
    private val archives = mutableMapOf<String, List<DirectorySession>>()
    private lateinit var state: ChatState
    private lateinit var shown: SessionSidebarItem
    private lateinit var review: SessionEditRows
    private var permitted = true

    @Before
    fun prepare() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        state = ChatState()
        state.directory = SessionDirectory(stored = listOf(previous))
        shown = sessionSidebarItems(state, {}, {}).single { it.directoryEntry != null }
        review = SessionEditRows(state, archives, emptyList()) { permitted && it == "alpha" }
    }

    @After
    fun close() {
        state.dispose()
        Dispatchers.resetMain()
    }

    private fun current() = requireNotNull(review.current(shown))

    @Test
    fun aCachedSnippetDoesNotReplaceAFresherLiveTitleWithoutAnExactReceipt() {
        val live = previous.copy(title = "最新标题")
        val row = shown.copy(title = live.title, directoryEntry = live)
        val old = LocalSessionSearchHit(previous.copy(title = "旧标题"), "命中", 7L)
        for (changes in listOf(emptyMap(), mapOf(root to "压缩前", foreign to "同名会话"))) {
            val result =
                mergeSidebarSearchResults(
                    visible = listOf(row),
                    localHits = listOf(old),
                    remoteHits = emptyList(),
                    terms = listOf("命中"),
                    confirmedTitles = changes,
                ).single()
            assertEquals("命中", result.snippet)
            assertEquals(live.title, result.item.title)
            assertEquals(live.title, result.item.directoryEntry?.title)
            assertEquals("alpha" to "tip", resolveSidebarPhysicalSessionId(result.item))
        }
    }

    @Test
    fun aLocalShelfFallbackCannotUndoARenameReceiptWhenReopeningEitherSearchHit() {
        state.directory = SessionDirectory(stored = emptyList())
        val editor = SessionEditRows(state, archives, emptyList()) { true }
        val prior = ShelvedSession("session:$root", previous.title, SessionShelf.Pinned, previous)
        val missing = listOf(prior).missingRows(emptyList(), { true }, {}).single()
        val cloud = RemoteSessionSearchHit("tip", "root", "alpha", previous.title, "命中", "gateway")
        val cached = LocalSessionSearchHit(previous, "命中", 1L)
        val updates = SearchTitleUpdates()
        val titles = SearchResultTitles()
        val stop = updates.observe(titles)
        for (name in listOf("新标题", previous.title)) {
            updates.confirmed("alpha", "tip", name)
            for (remote in listOf(true, false)) {
                val row =
                    mergeSidebarSearchResults(
                        visible = listOf(missing),
                        localHits = if (remote) emptyList() else listOf(titles.current(cached)),
                        remoteHits = if (remote) listOf(titles.current(cloud)) else emptyList(),
                        terms = listOf("命中"),
                        confirmedTitles = titles.confirmed.toMap(),
                    ).single().item
                assertEquals(name, row.title)
                assertEquals(name, row.directoryEntry?.title)
                assertEquals(name, editor.current(row)?.title)
                assertEquals("alpha" to "tip", resolveSidebarPhysicalSessionId(row))
            }
        }
        stop()
    }

    @Test
    fun localRowsWithoutADirectoryEntryStillObserveBusySessionsAndPausedDeliveries() {
        state.directory = SessionDirectory(stored = emptyList())
        val editor = SessionEditRows(state, archives, emptyList()) { true }
        val row = shown.copy(directoryEntry = null, sourceChannel = "gateway", localHistoryKey = tip)
        val local =
            SessionState("tip").apply {
                botProfile = "alpha"
                sessionId = "tip"
            }
        state.sessions[local.key] = local

        fun allowed() = assessSessionDelete(requireNotNull(editor.current(row)), null).canDelete
        assertTrue(allowed())
        for (phase in listOf(NativeSessionActivity.Working, NativeSessionActivity.Waiting, NativeSessionActivity.Starting)) {
            state.directory = SessionDirectory(activities = mapOf(tip to phase))
            assertFalse(allowed())
        }
        state.directory = SessionDirectory(activities = mapOf(tip to NativeSessionActivity.Idle))
        assertTrue(allowed())
        local.pendingText = "尚未确认的原文"
        assertFalse(allowed())
        local.pendingText = ""
        assertTrue(allowed())
        local.nativePending = NativeCheckpoint()
        assertFalse(allowed())
        local.nativePending = null
        assertTrue(allowed())
        local.observedNative = NativeCheckpoint()
        assertFalse(allowed())
        local.observedNative = null
        assertTrue(allowed())
        local.desktopUnconfirmed = true
        assertFalse(allowed())
        local.desktopUnconfirmed = false
        assertTrue(allowed())
    }

    @Test
    fun deletionOnlyOverlapBlocksRemovalWithoutRebindingTheEditor() {
        val hidden = profileSessionKey("alpha", "segment")
        val target = previous.copy(deletionLineage = setOf(root, hidden, tip))
        state.directory = SessionDirectory(stored = listOf(target))
        shown = shown.copy(directoryEntry = target)
        assertTrue(assessSessionDelete(current(), null).canDelete)
        state.composer.botProfile = "alpha"
        state.composer.sessionId = "segment"
        state.composer.input = "另一份草稿"
        assertFalse(assessSessionDelete(current(), null).canDelete)
        assertEquals("alpha" to "tip", resolveSidebarPhysicalSessionId(current()))
        state.composer.sessionId = null
        val other = profileSessionKey("alpha", "sibling")
        val neighbor =
            DirectorySession(other, setOf(other), "相邻记录", 2L, false, deletionLineage = setOf(other, hidden))
        archives["alpha"] = listOf(neighbor)
        assertFalse(assessSessionDelete(current(), null).canDelete)
        assertEquals(previous.title, current().title)
        assertEquals("alpha" to "tip", resolveSidebarPhysicalSessionId(current()))
        archives.clear()
        state.directory = SessionDirectory(stored = listOf(target), activities = mapOf(hidden to NativeSessionActivity.Waiting))
        assertFalse(assessSessionDelete(current(), null).canDelete)
        state.directory = SessionDirectory(stored = listOf(target), activities = mapOf(foreign to NativeSessionActivity.Working))
        assertTrue(assessSessionDelete(current(), null).canDelete)
    }

    @Test
    fun onlyTheSamePhysicalRowRemainsAvailableAcrossRefresh() {
        val second = previous.copy(title = "更新", lastActiveAt = 7L)
        val other = DirectorySession(foreign, setOf(foreign), "其他助手", 2L, false, source = "gateway")
        state.directory = SessionDirectory(stored = listOf(other, second))
        assertEquals("更新", current().title)
        assertFalse(current().selected)
        permitted = false
        assertNull(review.current(shown))
        permitted = true
        for (changed in listOf(second.copy(storedSessionId = root), second.copy(source = ""), second.copy(source = "telegram"))) {
            state.directory = SessionDirectory(stored = listOf(changed))
            assertNull(review.current(shown))
        }
        state.directory = SessionDirectory(stored = listOf(other))
        assertNull(review.current(shown))
    }

    @Test
    fun previewAndAmbiguousAliasesCannotRedirectAnOldReview() {
        val archived = previous.copy(archived = true)
        archives["alpha"] = listOf(archived)
        assertNull(review.current(shown))
        state.directory = SessionDirectory(stored = emptyList())
        assertNull(review.current(shown))
        val restored = shown.copy(directoryEntry = archived, cloudArchived = true)
        val editor = SessionEditRows(state, archives, listOf(restored)) { true }
        assertTrue(requireNotNull(editor.current(restored)).cloudArchived)
        archives.clear()
        assertNull(editor.current(restored))
        state.directory = SessionDirectory(stored = listOf(previous, previous.copy(storedSessionId = root)))
        assertNull(review.current(shown))
    }

    @Test
    fun consecutiveRenamesUseTheLastReceiptForTheSameSearchResultOnly() {
        state.directory = SessionDirectory(stored = emptyList())
        val editor = SessionEditRows(state, archives, emptyList()) { true }
        val updates = SearchTitleUpdates()
        val titles = SearchResultTitles()
        val stop = updates.observe(titles)
        val cloud = RemoteSessionSearchHit("tip", "root", "alpha", "原名", "正文", "gateway")
        val cached = LocalSessionSearchHit(previous.copy(title = "原名"), "正文", 1L)

        fun open(cloudOnly: Boolean): String? {
            val row =
                mergeSidebarSearchResults(
                    emptyList(),
                    if (cloudOnly) emptyList() else listOf(titles.current(cached)),
                    if (cloudOnly) listOf(titles.current(cloud)) else emptyList(),
                    listOf("正文"),
                ).single().item
            assertEquals("alpha" to "tip", resolveSidebarPhysicalSessionId(row))
            assertEquals(row.title, editor.current(row)?.title)
            return row.title
        }
        assertEquals("原名", open(true))
        assertEquals("原名", open(false))
        for (name in listOf("临时标题", "原名")) {
            updates.confirmed("alpha", "tip", name)
            updates.confirmed("alpha", "root", "别名")
            updates.confirmed("other", "tip", "其他助手")
            assertEquals(name, open(true))
            assertEquals(name, open(false))
            assertEquals(1L, titles.current(cached).messageId)
        }
        stop()
        val next = SearchResultTitles()
        val closeNext = updates.observe(next)
        updates.confirmed("alpha", "tip", "新查询")
        assertEquals("原名", open(true))
        assertEquals("新查询", next.current(cloud).title)
        closeNext()
        assertEquals("原名", SearchResultTitles().current(cloud).title)
    }

    @Test
    fun searchOnlyEntriesDoNotRequireAPageMatchButANewAliasConflictRevokesTheAction() {
        state.directory = SessionDirectory(stored = emptyList())
        val search = SessionEditRows(state, archives, emptyList()) { true }
        assertEquals(previous, search.current(shown)?.directoryEntry)
        state.directory = SessionDirectory(stored = listOf(previous.copy(storedSessionId = root)))
        assertNull(search.current(shown))
    }

    @Test
    fun deleteReadsPinActivityLocalDraftAndRunningStateAtConfirmation() {
        assertTrue(assessSessionDelete(current(), null).canDelete)
        state.directory = SessionDirectory(stored = listOf(previous.copy(pinned = true)))
        assertFalse(assessSessionDelete(current(), null).canDelete)
        state.directory = SessionDirectory(stored = listOf(previous), activities = mapOf(tip to NativeSessionActivity.Waiting))
        assertFalse(assessSessionDelete(current(), null).canDelete)
        state.directory = SessionDirectory(stored = listOf(previous))
        val local =
            SessionState("open").apply {
                sessionId = "root"
                storedSessionId = "tip"
                botProfile = "alpha"
                input = "还未发送"
            }
        state.sessions[local.key] = local
        assertFalse(assessSessionDelete(current(), null).canDelete)
        local.input = ""
        val job = Job()
        try {
            local.runJob = job
            assertFalse(assessSessionDelete(current(), null).canDelete)
        } finally {
            job.cancel()
        }
        assertTrue(assessSessionDelete(current(), null).canDelete)
        local.storedSessionId = "tip-2"
        assertNull(review.current(shown))
    }
}
