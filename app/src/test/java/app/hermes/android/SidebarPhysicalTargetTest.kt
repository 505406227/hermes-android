package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SidebarPhysicalTargetTest {
    private val root = profileSessionKey("writer", "root")
    private val tip = profileSessionKey("writer", "tip")
    private val other = profileSessionKey("other", "tip")

    @Before
    fun prepare() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After
    fun release() = Dispatchers.resetMain()

    private fun local(
        cached: Boolean = false,
        stored: String? = "tip",
        listed: DirectorySession? = null,
    ): SessionSidebarItem {
        val state = ChatState()
        try {
            val session =
                SessionState("open").apply {
                    sessionId = "root"
                    storedSessionId = stored
                    botProfile = "writer"
                    title = "压缩后的会话"
                    sourceChannel = "gateway"
                    localMessageActivityAt = 20L
                }
            state.sessions[session.key] = session
            state.currentKey = session.key
            if (listed != null) state.directory = SessionDirectory(stored = listOf(listed))
            if (cached) {
                state.directory = SessionDirectory(checkedThrough = 30L, failedProfiles = setOf("writer"), stored = emptyList())
                assertTrue(sessionSidebarItems(state, {}, {}).none { it.selected })
            }
            return sessionSidebarItems(state, {}, {}, includeCached = cached).single { it.selected }
        } finally {
            state.dispose()
        }
    }

    @Test
    fun activeAndCachedRowsKeepTheirAliasesButMutateOnlyTheStoredTip() {
        for (row in listOf(local(), local(cached = true))) {
            assertNull(row.directoryEntry)
            assertEquals(setOf(root, tip), row.deletionReviewKeys())
            assertEquals("writer" to "tip", resolveSidebarPhysicalSessionId(row))
            assertEquals(ArchiveTarget("writer", "tip", false), ArchiveTarget.from(row))
            assertEquals("writer" to "tip", ChatMenuTarget(row, null).physical)
            assertEquals("writer" to "tip", resolveSidebarPhysicalSessionId(row.copy(sessionIds = setOf(tip, root))))
        }
    }

    @Test
    fun absentAmbiguousOrForeignHistoryNeverFallsBackToTheRoot() {
        val row = local()
        assertNull(resolveSidebarPhysicalSessionId(row.copy(localHistoryKey = null)))
        assertNull(resolveSidebarPhysicalSessionId(row.copy(sessionIds = setOf(root))))
        assertNull(resolveSidebarPhysicalSessionId(row.copy(localHistoryKey = other, sessionIds = setOf(root, other))))
        assertNull(resolveSidebarPhysicalSessionId(row.copy(sessionIds = setOf(tip, other))))
        assertNull(resolveSidebarPhysicalSessionId(local(stored = "bad/path")))
        assertNull(resolveSidebarPhysicalSessionId(local(stored = "")))
    }

    @Test
    fun aCachedRemoteSearchHitCannotRedirectALocalWriteToTheRoot() {
        val active = local()
        var opened = ""

        fun search(id: String) =
            mergeSidebarSearchResults(
                visible = listOf(active),
                localHits = emptyList(),
                remoteHits = listOf(RemoteSessionSearchHit(id, "root", "writer", "标题", "命中", "gateway")),
                terms = listOf("命中"),
                onRemoteHit = { opened = it.sessionId },
            ).single().item
        val stale = search("root")
        assertNull(resolveSidebarPhysicalSessionId(stale))
        assertNull(ArchiveTarget.from(stale))
        assertNull(ChatMenuTarget(stale, null).physical)
        stale.onSelect()
        assertEquals("root", opened)
        assertEquals("writer" to "tip", resolveSidebarPhysicalSessionId(search("tip")))
    }

    @Test
    fun directoryAndArchiveRowsWaitForTheAttachedTipToAgree() {
        val old = DirectorySession(root, setOf(root), "压缩前", 1L, false, source = "gateway")
        val row = local(listed = old)
        assertEquals(tip, row.localHistoryKey)
        assertNull(resolveSidebarPhysicalSessionId(row))
        val archive = row.copy(directoryEntry = old.copy(archived = true), cloudArchived = true, localHistoryKey = null)
        val merged = mergeSidebarAllItems(listOf(row), emptyList(), listOf(archive)).single()
        assertTrue(merged.cloudArchived)
        assertNull(ArchiveTarget.from(merged))
        val fresh = local(listed = old.copy(storedSessionId = tip, aliases = setOf(root, tip)))
        assertEquals("writer" to "tip", resolveSidebarPhysicalSessionId(fresh))
    }

    @Test
    fun aSingleLocalSessionAndTheCurrentDirectoryTipStillResolve() {
        val row = local(stored = null)
        assertEquals("writer" to "root", resolveSidebarPhysicalSessionId(row))
        assertEquals("writer" to "root", resolveSidebarPhysicalSessionId(row.copy(localHistoryKey = null)))
        val entry = DirectorySession(root, setOf(root, tip), "远端", 0L, false, storedSessionId = tip)
        val fresh = row.copy(directoryEntry = entry, localHistoryKey = null)
        assertEquals("writer" to "tip", resolveSidebarPhysicalSessionId(fresh))
        assertNull(resolveSidebarPhysicalSessionId(fresh.copy(directoryEntry = entry.copy(storedSessionId = other))))
        assertNull(resolveSidebarPhysicalSessionId(fresh.copy(sourceChannel = "telegram")))
        assertNull(resolveSidebarPhysicalSessionId(row.copy(sourceChannel = null)))
    }
}
