package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShelfSourceTest {
    private val root = profileSessionKey("writer", "root")
    private val tip = profileSessionKey("writer", "tip")
    private val key = "session:$root"
    private val entry =
        DirectorySession(
            sessionId = root,
            aliases = setOf(root, tip),
            title = "保存的标题",
            startedAt = 14L,
            running = false,
            storedSessionId = tip,
            source = "gateway",
        )
    private val direct =
        SessionSidebarItem(
            key,
            entry.title,
            null,
            false,
            entry.lastActiveAt,
            {},
            sessionIds = setOf(root, tip),
            profileName = "writer",
            sourceChannel = entry.source,
            localHistoryKey = tip,
        )

    private fun legacy(): ShelvedSession {
        val stored = ShelvedSession(key, entry.title, SessionShelf.Pinned, entry.copy(storedSessionId = root))
        val encoded = JSONObject(stored.encode()).apply { remove("source") }
        return requireNotNull(ShelvedSession.decode(key, encoded.toString()))
    }

    @Test
    fun aSearchHitCannotChooseBetweenUnconfirmedAliases() {
        val ambiguous = direct.copy(localHistoryKey = null)
        for (id in listOf("root", "tip")) {
            var opened = ""
            val hit =
                mergeSidebarSearchResults(
                    visible = listOf(ambiguous),
                    localHits = emptyList(),
                    remoteHits = listOf(RemoteSessionSearchHit(id, "root", "writer", "旧记录", "命中", "gateway")),
                    terms = listOf("命中"),
                    onRemoteHit = { opened = it.sessionId },
                ).single().item
            assertNull(resolveSidebarPhysicalSessionId(hit))
            assertNull(hit.directoryEntry)
            assertFalse(resolveSidebarRowActionPolicy(hit, true, SidebarMutationCallbacks(), null).canOrganize)
            assertNull(ArchiveTarget.from(hit))
            hit.onSelect()
            assertEquals(id, opened)
        }
    }

    @Test
    fun aConflictingDirectoryCannotReplaceAnExistingShelf() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val shelf = SessionOrganization(prefs)
        assertTrue(shelf.change(direct, SessionShelf.Pinned))
        val before = prefs.all
        val conflict = direct.copy(directoryEntry = entry.copy(storedSessionId = root))
        assertFalse(shelf.change(conflict, SessionShelf.Archived))
        assertEquals(before, prefs.all)
        assertEquals(
            tip,
            shelf.entries
                .single()
                .entry
                ?.storedSessionId,
        )
        val restored = SessionOrganization(prefs).entries.single()
        assertEquals(SessionShelf.Pinned, restored.shelf)
        assertTrue(shelf.change(direct.copy(directoryEntry = entry), SessionShelf.Archived))
    }

    @Test
    fun clearingALocalShelfDoesNotNeedToGuessAPhysicalTarget() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val shelf = SessionOrganization(prefs)
        assertTrue(shelf.change(direct, SessionShelf.Pinned))
        val ambiguous = direct.copy(localHistoryKey = null)
        assertFalse(shelf.change(ambiguous, SessionShelf.Archived))
        assertTrue(shelf.change(ambiguous, null))
        assertTrue(shelf.entries.isEmpty())
        assertTrue(SessionOrganization(prefs).entries.isEmpty())
    }

    @Test
    fun olderRowsStillOpenReadOnlyUntilReplacedByTheDirectory() {
        var opened: DirectorySession? = null
        val saved = listOf(legacy())
        val missing = saved.missingRows(emptyList(), { true }) { opened = it }.single()
        missing.onSelect()
        assertEquals(entry.title, opened?.title)
        assertTrue(requireNotNull(opened).isUnknownSource)
        @OptIn(ExperimentalCoroutinesApi::class)
        Dispatchers.setMain(Dispatchers.Unconfined)
        val state =
            try {
                ChatState().apply { logged = true }
            } catch (error: Throwable) {
                @OptIn(ExperimentalCoroutinesApi::class)
                Dispatchers.resetMain()
                throw error
            }
        try {
            val router =
                DirectorySessionRouter(
                    state,
                    archivedEntries = { emptyList() },
                    forkLinks = { emptyList() },
                    routinesSnapshots = { emptyMap() },
                    isProfileActive = { true },
                    canListSessions = { true },
                    isSessionDenied = { false },
                    isPhysicalDenied = { _, _ -> false },
                )
            val plan = router.planDirectoryOpen(requireNotNull(opened), passive = true)
            assertEquals(SessionWritePolicy.PendingSourceVerification, plan.policy)
            assertFalse(plan.policy.canWrite)
        } finally {
            state.dispose()
            @OptIn(ExperimentalCoroutinesApi::class)
            Dispatchers.resetMain()
        }
        assertFalse(resolveSidebarRowActionPolicy(missing, true, SidebarMutationCallbacks(), null).canOrganize)
        assertNull(ArchiveTarget.from(missing))
        assertTrue(saved.missingRows(listOf(direct), { true }, {}).isEmpty())
        assertEquals("writer" to "tip", resolveSidebarPhysicalSessionId(direct))
    }

    @Test
    fun persistedRowsKeepTheirActualTargetAndChannelWithoutChangingGroupShelves() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val shelf = SessionOrganization(prefs)
        assertTrue(shelf.change(direct, SessionShelf.Pinned))
        val restored = SessionOrganization(prefs).entries.single()
        assertEquals(root, restored.entry?.lineageRootId)
        assertEquals(tip, restored.entry?.storedSessionId)
        assertEquals("gateway", restored.entry?.source)
        val row = listOf(restored).missingRows(emptyList(), { true }, {}).single()
        assertEquals(ArchiveTarget("writer", "tip", false), ArchiveTarget.from(row))
        val group = "group:6:writer:room"
        val record = ShelvedSession(group, "工作组", SessionShelf.Archived, null)
        assertEquals(record, ShelvedSession.decode(group, record.encode()))
        val channel = restored.copy(entry = entry.copy(source = "telegram"))
        val external = requireNotNull(ShelvedSession.decode(key, channel.encode()))
        val externalRow = listOf(external).missingRows(emptyList(), { true }, {}).single()
        assertTrue(externalRow.isExternalChannelItem())
        assertNull(resolveSidebarPhysicalSessionId(externalRow))
    }

    @Test
    fun searchDoesNotUpgradeLegacyRecordsOrMoveAnActionBetweenTips() {
        val old = listOf(legacy()).missingRows(emptyList(), { true }, {}).single()
        val current = direct.copy(directoryEntry = entry, localHistoryKey = null)
        val ambiguous = direct.copy(localHistoryKey = null)
        val previous = entry.copy(storedSessionId = root)

        fun search(
            row: SessionSidebarItem,
            match: DirectorySession,
            cloud: Boolean,
        ) = mergeSidebarSearchResults(
            visible = listOf(row),
            localHits = if (cloud) emptyList() else listOf(LocalSessionSearchHit(match, "命中", 7L)),
            remoteHits =
                if (cloud) {
                    listOf(RemoteSessionSearchHit(match.storedSessionId.rawSessionId(), "root", "writer", entry.title, "命中", "gateway"))
                } else {
                    emptyList()
                },
            terms = listOf("命中"),
        ).single().item
        for (cloud in listOf(true, false)) {
            assertNull(resolveSidebarPhysicalSessionId(search(ambiguous, entry, cloud)))
            assertNull(resolveSidebarPhysicalSessionId(search(ambiguous, previous, cloud)))
            assertNull(resolveSidebarPhysicalSessionId(search(old, previous, cloud)))
            assertNull(resolveSidebarPhysicalSessionId(search(old, entry, cloud)))
            assertNull(resolveSidebarPhysicalSessionId(search(current, previous, cloud)))
            assertEquals("writer" to "tip", resolveSidebarPhysicalSessionId(search(current, entry, cloud)))
        }
    }
}
