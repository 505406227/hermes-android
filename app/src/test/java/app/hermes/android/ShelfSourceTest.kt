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
        assertTrue(saved.missingRows(listOf(direct), { true }) {}.isEmpty())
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
        val row = listOf(restored).missingRows(emptyList(), { true }) {}.single()
        assertEquals(ArchiveTarget("writer", "tip", false), ArchiveTarget.from(row))
        val group = "group:6:writer:room"
        val record = ShelvedSession(group, "工作组", SessionShelf.Archived, null)
        assertEquals(record, ShelvedSession.decode(group, record.encode()))
        val channel = restored.copy(entry = entry.copy(source = "telegram"))
        val external = requireNotNull(ShelvedSession.decode(key, channel.encode()))
        val externalRow = listOf(external).missingRows(emptyList(), { true }) {}.single()
        assertTrue(externalRow.isExternalChannelItem())
        assertNull(resolveSidebarPhysicalSessionId(externalRow))
    }

    @Test
    fun searchDoesNotUpgradeLegacyRecordsOrMoveAnActionBetweenTips() {
        val old = listOf(legacy()).missingRows(emptyList(), { true }) {}.single()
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

    @Test
    fun parentArchiveAndPinnedForkSurviveIndependentChangesAndReopen() {
        for (serverBranch in listOf(false, true)) {
            val parentEntry = entry.copy(storedSessionId = root)
            val parent = direct.copy(directoryEntry = parentEntry, localHistoryKey = root)
            val child =
                direct.copy(
                    key = "session:$tip",
                    directoryEntry = entry.copy(sessionId = tip, branchedFrom = "root".takeIf { serverBranch }),
                    sessionIds = setOf(tip),
                    isFork = !serverBranch,
                )
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val shelf = SessionOrganization(prefs)
            assertTrue(shelf.change(parent, SessionShelf.Archived))
            assertFalse(shelf.entries.single().matches(child))
            // A server-side pin clears only the matching local state.
            assertTrue(shelf.change(child, null))
            assertEquals(SessionShelf.Archived, SessionOrganization(prefs).entries.single().shelf)
            assertTrue(shelf.change(child, SessionShelf.Pinned))
            val reopened = SessionOrganization(prefs)
            assertEquals(SessionShelf.Pinned, reopened.entries.single { it.matches(child) }.shelf)
            assertEquals(SessionShelf.Archived, reopened.entries.single { it.matches(parent) }.shelf)
            val missingChild = reopened.entries.missingRows(listOf(parent), { true }) {}.single()
            assertTrue(missingChild.isFork)
            assertEquals("writer" to "tip", resolveSidebarPhysicalSessionId(missingChild))
            assertTrue(reopened.change(missingChild, null))
            assertEquals(SessionShelf.Archived, SessionOrganization(prefs).entries.single().shelf)
        }
    }

    @Test
    fun localForkWithoutDirectoryUsesOnlyItsOwnHistoryKeyWhileCompressionKeepsAliases() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val shelf = SessionOrganization(prefs)
        val child = direct.copy(isFork = true)
        val parent = direct.copy(localHistoryKey = root)
        val other = profileSessionKey("reader", "tip")
        val foreign = child.copy(profileName = "reader", localHistoryKey = other, sessionIds = setOf(other))
        assertTrue(shelf.change(child, SessionShelf.Pinned))
        val restored = SessionOrganization(prefs).entries.single()
        assertEquals("session:$tip", restored.id)
        assertEquals(setOf(tip), restored.entry?.allKnownKeys())
        assertTrue(restored.matches(child))
        assertFalse(restored.matches(parent))
        assertFalse(restored.matches(foreign))
        assertFalse(restored.matches(child.copy(localHistoryKey = null)))
        assertTrue(shelf.change(child, null))
        assertTrue(shelf.change(direct, SessionShelf.Pinned))
        val compressed = SessionOrganization(prefs).entries.single()
        assertEquals(key, compressed.id)
        assertTrue(compressed.matches(parent))
        assertTrue(compressed.matches(direct))
    }

    @Test
    fun forgetIsolatesParentAndForkShelvesAndCommitsSynchronously() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val staleParent =
            ShelvedSession(
                id = "session:$root",
                title = "父会话",
                shelf = SessionShelf.Pinned,
                entry = DirectorySession(root, setOf(root, tip), "父会话", 10L, false, storedSessionId = root, source = "gateway"),
                isFork = false,
            )
        val staleFork =
            ShelvedSession(
                id = "session:$tip",
                title = "分支会话",
                shelf = SessionShelf.Archived,
                entry = DirectorySession(root, setOf(root, tip), "分支会话", 12L, false, storedSessionId = tip, source = "gateway"),
                isFork = true,
            )
        prefs
            .edit()
            .putString(staleParent.id, staleParent.encode())
            .putString(staleFork.id, staleFork.encode())
            .commit()
        val shelf = SessionOrganization(prefs)
        shelf.forget(tip, setOf(tip))
        assertEquals(listOf(staleParent.id), shelf.entries.map { it.id })
        assertEquals(listOf(staleParent.id), SessionOrganization(prefs).entries.map { it.id })

        prefs
            .edit()
            .putString(staleFork.id, staleFork.encode())
            .commit()
        val shelfAgain = SessionOrganization(prefs)
        shelfAgain.forget(root, setOf(tip))
        assertEquals(listOf(staleFork.id), shelfAgain.entries.map { it.id })
        assertEquals(listOf(staleFork.id), SessionOrganization(prefs).entries.map { it.id })
    }

    @Test
    fun quarantinedLocalRowNeverMatchesOrClobbersParentShelfAndForgetUsesSavedForks() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val staleParent =
            ShelvedSession(
                id = "session:$root",
                title = "父会话",
                shelf = SessionShelf.Pinned,
                entry = DirectorySession(root, setOf(root, tip), "父会话", 10L, false, storedSessionId = root, source = "gateway"),
                isFork = false,
            )
        val staleFork =
            ShelvedSession(
                id = "session:$tip",
                title = "分支会话",
                shelf = SessionShelf.Archived,
                entry = DirectorySession(root, setOf(root, tip), "分支会话", 12L, false, storedSessionId = tip, source = "gateway"),
                isFork = true,
            )
        prefs
            .edit()
            .putString(staleParent.id, staleParent.encode())
            .putString(staleFork.id, staleFork.encode())
            .commit()
        val shelf = SessionOrganization(prefs)
        val quarantinedRow =
            SessionSidebarItem(
                key = "local:s1",
                title = "混合本地草稿",
                status = null,
                selected = false,
                lastActiveAt = 15L,
                onSelect = {},
                sessionIds = setOf(root),
                isQuarantined = true,
            )
        assertFalse(staleParent.matches(quarantinedRow))
        assertEquals(listOf(staleParent.id), listOf(staleParent).missingRows(listOf(quarantinedRow), { true }) {}.map { it.key })
        assertFalse(shelf.change(quarantinedRow, SessionShelf.Archived))
        assertEquals(SessionShelf.Pinned, shelf.entries.single { it.id == staleParent.id }.shelf)

        shelf.forget(tip, emptySet())
        assertEquals(listOf(staleParent.id), shelf.entries.map { it.id })
        assertEquals(listOf(staleParent.id), SessionOrganization(prefs).entries.map { it.id })

        val unflaggedChildRow =
            SessionSidebarItem(
                key = "session:$tip",
                title = "未标记分支",
                status = null,
                selected = false,
                lastActiveAt = 16L,
                onSelect = {},
                sessionIds = setOf(tip),
                isFork = false,
            )
        assertFalse(staleParent.matches(unflaggedChildRow, setOf(tip)))
    }

    @Test
    fun changePreservesForkMetadataAndParentShelfForUnflaggedForkRow() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val tip2 = profileSessionKey("writer", "tip-2")
        val parentEntry = DirectorySession(root, setOf(root, tip), "父会话", 10L, false, storedSessionId = root, source = "gateway")
        val forkEntry =
            DirectorySession(tip, setOf(tip), "分支会话", 12L, false, storedSessionId = tip, lineageRootId = tip, source = "gateway")
        val parentShelf = ShelvedSession("session:$root", "父会话", SessionShelf.Pinned, parentEntry, isFork = false)
        val forkShelf = ShelvedSession("session:$tip", "分支会话", SessionShelf.Archived, forkEntry, isFork = true)
        prefs
            .edit()
            .putString(parentShelf.id, parentShelf.encode())
            .putString(forkShelf.id, forkShelf.encode())
            .commit()
        val shelf = SessionOrganization(prefs)
        val unflaggedForkEntry =
            DirectorySession(root, setOf(root, tip), "分支会话", 15L, false, storedSessionId = tip, lineageRootId = root, source = "gateway")
        val unflaggedForkRow =
            SessionSidebarItem(
                key = "session:$tip",
                title = "分支会话",
                status = null,
                selected = false,
                lastActiveAt = 15L,
                onSelect = {},
                directoryEntry = unflaggedForkEntry,
                sessionIds = setOf(root, tip),
                profileName = "writer",
                sourceChannel = "gateway",
                isFork = false,
            )
        assertTrue(shelf.change(unflaggedForkRow, SessionShelf.Archived))
        val savedParent = shelf.entries.single { it.id == "session:$root" }
        val savedFork = shelf.entries.single { it.id == "session:$tip" }
        assertEquals(SessionShelf.Pinned, savedParent.shelf)
        assertFalse(savedParent.isFork)
        assertEquals(SessionShelf.Archived, savedFork.shelf)
        assertTrue(savedFork.isFork)
        assertEquals(tip, savedFork.entry?.lineageRootId)
        assertEquals(setOf(tip), savedFork.entry?.aliases)

        val secondEntry =
            DirectorySession(
                root,
                setOf(root, tip2),
                "第二分支",
                16L,
                false,
                storedSessionId = tip2,
                lineageRootId = root,
                source = "gateway",
            )
        val secondRow =
            SessionSidebarItem(
                key = "session:$tip2",
                title = "第二分支",
                status = null,
                selected = false,
                lastActiveAt = 16L,
                onSelect = {},
                directoryEntry = secondEntry,
                sessionIds = setOf(root, tip2),
                profileName = "writer",
                sourceChannel = "gateway",
                isFork = false,
            )
        assertTrue(shelf.change(secondRow, SessionShelf.Pinned, forkChildKeys = setOf(tip2)))
        assertEquals(SessionShelf.Pinned, shelf.entries.single { it.id == "session:$root" }.shelf)
        assertTrue(shelf.entries.single { it.id == "session:$tip2" }.isFork)

        val archivedParentShelf = parentShelf.copy(shelf = SessionShelf.Archived)
        val active =
            filterSidebarItems(
                listOf(unflaggedForkRow),
                selectedBotProfile = null,
                includeExternalChannels = true,
                archivedView = false,
                localShelves = listOf(archivedParentShelf),
                forkChildKeys = setOf(tip),
            )
        assertEquals(listOf(unflaggedForkRow.key), active.map { it.key })

        val legacyForkEntry =
            DirectorySession(root, setOf(root, tip), "分支会话", 12L, false, storedSessionId = tip, lineageRootId = root, source = "gateway")
        val legacyForkShelf = ShelvedSession("session:$tip", "分支会话", SessionShelf.Archived, legacyForkEntry, isFork = true)
        val missingFork = listOf(legacyForkShelf).missingRows(emptyList(), { true }) {}.single()
        assertEquals(tip, missingFork.directoryEntry?.sessionId)
        assertEquals(setOf(tip), missingFork.sessionIds)
        assertTrue(missingFork.isFork)
        assertFalse(missingFork.matchesPendingApproval(setOf(root)))

        val bulkKeys = selectAllBulkDeleteKeys(listOf(unflaggedForkRow), listOf(parentShelf), forkChildKeys = setOf(tip))
        assertTrue(unflaggedForkRow.key in bulkKeys)

        val unflaggedNoDirForkRow =
            SessionSidebarItem(
                key = "session:$tip2",
                title = "无目录分支",
                status = null,
                selected = false,
                lastActiveAt = 17L,
                onSelect = {},
                directoryEntry = null,
                localHistoryKey = null,
                sessionIds = setOf(tip2),
                profileName = "writer",
                sourceChannel = "gateway",
                isFork = false,
            )
        assertTrue(shelf.change(unflaggedNoDirForkRow, SessionShelf.Pinned, forkChildKeys = setOf(tip2)))
        assertTrue(shelf.entries.single { it.id == "session:$tip2" }.isFork)

        val quarantinedRow = unflaggedNoDirForkRow.copy(key = "local:q", isQuarantined = true)
        val quarantinedGroupRow = unflaggedNoDirForkRow.copy(key = "group:q", isQuarantined = true)
        assertFalse(shelf.change(quarantinedRow, null))
        assertFalse(shelf.change(quarantinedGroupRow, SessionShelf.Archived))
    }

    @Test
    fun aReopenedParentOnTheShelfDoesNotAdvertiseItsForksApproval() {
        val parent = direct.copy(directoryEntry = entry.copy(storedSessionId = root), localHistoryKey = root)
        val child =
            direct.copy(
                key = "session:$tip",
                directoryEntry = entry.copy(sessionId = tip, branchedFrom = "root"),
                sessionIds = setOf(tip),
                isFork = true,
            )
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val shelf = SessionOrganization(prefs)
        assertTrue(shelf.change(parent, SessionShelf.Archived))
        assertTrue(shelf.change(child, SessionShelf.Pinned))
        val reopened = SessionOrganization(prefs)
        val onlyParent = reopened.entries.filter { it.id == key }
        val fromServer = child.copy(isFork = false)
        val fromLocal = child.copy(directoryEntry = null)
        val cases =
            listOf(
                reopened.entries to emptyList(),
                onlyParent to listOf(fromServer),
                onlyParent to listOf(fromLocal),
            )
        for ((saved, visible) in cases) {
            var opened: DirectorySession? = null
            val restored = saved.missingRows(visible, { true }) { opened = it }.single { it.key == key }
            restored.onSelect()
            assertEquals(setOf(root), requireNotNull(opened).allKnownKeys())
            assertTrue(restored.allowsSessionAccess("writer") { _, id -> id == "tip" })
            assertFalse(restored.allowsSessionAccess("writer") { _, id -> id == "root" })
            assertEquals("writer" to "root", resolveSidebarPhysicalSessionId(restored))
            assertEquals(setOf(root), restored.sessionIds)
            assertFalse(restored.matchesPendingApproval(setOf(tip)))
            assertTrue(restored.matchesPendingApproval(setOf(root)))
            assertTrue(tip in restored.deletionReviewKeys())
        }
    }

    @Test
    fun aReopenedCompressionWithoutEvidenceOfAForkKeepsBothIds() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        assertTrue(SessionOrganization(prefs).change(direct, SessionShelf.Pinned))
        val foreign = profileSessionKey("other", "tip")
        val unrelated =
            direct.copy(
                key = "session:$foreign",
                isFork = true,
                profileName = "other",
                sessionIds = setOf(foreign),
                localHistoryKey = foreign,
            )
        val restored = SessionOrganization(prefs).entries.missingRows(listOf(unrelated), { true }) {}.single()
        assertEquals(setOf(root, tip), restored.sessionIds)
        assertTrue(restored.matchesPendingApproval(setOf(tip)))
        assertTrue(restored.matchesPendingApproval(setOf(root)))
        assertEquals("writer" to "tip", resolveSidebarPhysicalSessionId(restored))
    }

    @Test
    fun anOldArchiveFollowsThePhysicalChildAsSoonAsForkEvidenceArrives() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val old = ShelvedSession(key, entry.title, SessionShelf.Archived, entry)
        assertTrue(prefs.edit().putString(key, old.encode()).commit())
        val children = androidx.compose.runtime.mutableStateOf(emptySet<String>())
        val shelf = SessionOrganization(prefs) { children.value }
        val parent =
            direct.copy(
                directoryEntry = entry.copy(storedSessionId = root, aliases = setOf(root)),
                localHistoryKey = root,
                sessionIds = setOf(root),
            )
        val child = direct.copy(key = "session:$tip", isFork = true, sessionIds = setOf(tip))
        assertTrue(shelf.entries.single().matches(parent))
        children.value = setOf(tip)
        assertFalse(shelf.entries.single().matches(parent))
        assertTrue(shelf.entries.single().matches(child))
        val rows = listOf(parent, child)
        assertEquals(listOf(parent), filterSidebarItems(rows, "writer", true, false, shelf.entries))
        assertEquals(listOf(child), filterSidebarItems(rows, "writer", true, true, shelf.entries))
        assertFalse(shelf.change(parent, SessionShelf.Pinned))
        assertTrue(shelf.change(parent, null))
        shelf.forget(root)
        assertEquals(old.encode(), prefs.getString(key, null))
        val reopened = SessionOrganization(prefs) { children.value }
        assertFalse(reopened.entries.single().matches(parent))
        assertTrue(reopened.change(child, null))
        assertTrue(SessionOrganization(prefs).entries.isEmpty())
    }

    @Test
    fun aMissingLegacyForkUsesItsPhysicalKeyEvenWhenItsSavedKeyBelongsToTheParent() {
        val old = ShelvedSession(key, entry.title, SessionShelf.Pinned, entry)
        val parent = direct.copy(localHistoryKey = root, sessionIds = setOf(root))
        var opened: DirectorySession? = null
        val row = listOf(old).missingRows(listOf(parent), { true }, setOf(tip)) { opened = it }.single()
        row.onSelect()
        assertEquals("session:$tip", row.key)
        assertEquals(setOf(tip), row.sessionIds)
        assertEquals(setOf(tip), requireNotNull(opened).allKnownKeys())
        assertTrue(row.isFork)
        assertTrue(root in row.deletionReviewKeys())
        assertTrue(row.allowsSessionAccess("writer") { _, id -> id == "root" })
        assertFalse(row.allowsSessionAccess("writer") { _, id -> id == "tip" })
        assertFalse(row.matchesPendingApproval(setOf(root)))
        assertTrue(row.matchesPendingApproval(setOf(tip)))
        assertEquals("writer" to "tip", resolveSidebarPhysicalSessionId(row))
    }

    @Test
    fun aShelfRoundTripRetainsPermissionAndDeletionChecksButNeverTurnsThemIntoTargets() {
        val alias = profileSessionKey("writer", "review")
        val old = profileSessionKey("writer", "old")
        val linked = profileSessionKey("writer", "branch")
        val forks = setOf(tip, linked)
        val branch =
            entry.copy(
                sessionId = linked,
                aliases = setOf(tip, linked),
                lineageRootId = tip,
                branchedFrom = "root",
            )
        val shown =
            direct.copy(
                key = "session:$tip",
                directoryEntry = branch,
                sessionIds = forks,
                isFork = true,
                reviewAliases = setOf(alias),
                deletionAliases = setOf(root, old),
            )
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val shelf = SessionOrganization(prefs) { forks }
        assertTrue(shelf.change(shown, SessionShelf.Pinned))
        var opened: DirectorySession? = null

        fun reopen(): SessionSidebarItem {
            val stored = SessionOrganization(prefs) { forks }
            return stored.entries.missingRows(emptyList(), { true }) { opened = it }.single()
        }
        val pinned = reopen()
        assertEquals(setOf(tip), pinned.sessionIds)
        assertEquals(setOf(tip, linked, alias), pinned.accessReviewKeys())
        assertEquals(setOf(tip, linked, alias, old, root), pinned.deletionReviewKeys())
        assertTrue(SessionOrganization(prefs) { forks }.change(pinned, SessionShelf.Archived))
        val archived = reopen()
        assertEquals(pinned.accessReviewKeys(), archived.accessReviewKeys())
        assertEquals(pinned.deletionReviewKeys(), archived.deletionReviewKeys())
        assertFalse(archived.allowsSessionAccess("writer") { _, id -> id == "branch" })
        assertFalse(archived.allowsSessionAccess("writer") { _, id -> id == "review" })
        assertTrue(archived.allowsSessionAccess("writer") { _, id -> id == "root" || id == "old" })
        assertFalse(archived.matchesPendingApproval(setOf(linked, alias, old, root)))
        archived.onSelect()
        assertEquals(setOf(tip), requireNotNull(opened).allKnownKeys())
    }

    @Test
    fun aKnownIndependentChildStopsBlockingItsParentAfterAnOfflineReload() {
        val extra = profileSessionKey("writer", "extra")
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val parent =
            direct.copy(
                localHistoryKey = root,
                sessionIds = setOf(root),
                reviewAliases = setOf(extra),
            )
        assertTrue(SessionOrganization(prefs).change(parent, SessionShelf.Pinned))

        fun row(children: Set<String>): SessionSidebarItem =
            SessionOrganization(prefs) { children }.entries.missingRows(emptyList(), { true }) {}.single()
        val unknown = row(emptySet())
        assertFalse(unknown.allowsSessionAccess("writer") { _, id -> id == "extra" })
        val confirmed = row(setOf(extra))
        assertTrue(confirmed.allowsSessionAccess("writer") { _, id -> id == "extra" })
        assertTrue(extra in confirmed.deletionReviewKeys())
        assertEquals(setOf(root), confirmed.sessionIds)
        assertFalse(confirmed.matchesPendingApproval(setOf(extra)))
    }

    @Test
    fun nestedLinkOnlyForkExcludesConfirmedParentAndKeepsUnresolvedNonSessionAlias() {
        val grand = profileSessionKey("writer", "grand")
        val unresolved = profileSessionKey("writer", "unresolved")
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val forks = setOf(root, tip)
        val parents = mapOf(root to setOf(grand), tip to setOf(root))
        val childEntry =
            DirectorySession(
                sessionId = tip,
                aliases = setOf(tip, root, unresolved),
                title = "Child",
                startedAt = 20L,
                running = false,
                storedSessionId = tip,
                lineageRootId = grand,
                source = "cli",
            )
        val shown =
            direct.copy(
                key = "session:$tip",
                directoryEntry = childEntry,
                sessionIds = setOf(tip, root, unresolved),
                isFork = true,
            )
        val shelf = SessionOrganization(prefs) { forks }
        assertTrue(shelf.change(shown, SessionShelf.Pinned, forks, parents))
        val reopened =
            SessionOrganization(prefs) { forks }
                .entries
                .missingRows(emptyList(), { true }, forks, parents) {}
                .single()
        assertTrue(reopened.allowsSessionAccess("writer") { _, id -> id == "root" })
        assertFalse(reopened.allowsSessionAccess("writer") { _, id -> id == "unresolved" })
        assertFalse(reopened.allowsSessionAccess("writer") { _, id -> id == "tip" })
    }

    @Test
    fun postDiscoveryEmptyParentsMapKeepsUnprovenAliasAndMalformedLinksAreIgnored() {
        val denied = profileSessionKey("writer", "denied")
        val legacyEntry =
            DirectorySession(
                sessionId = denied,
                aliases = setOf(denied, tip),
                title = "Legacy",
                startedAt = 10L,
                running = false,
                storedSessionId = tip,
                lineageRootId = denied,
            )
        val saved = ShelvedSession("session:$denied", "Legacy", SessionShelf.Pinned, legacyEntry)
        val postDiscovery =
            listOf(saved)
                .missingRows(emptyList(), { true }, setOf(tip), forkParentsByChild = emptyMap()) {}
                .single()
        assertFalse(postDiscovery.allowsSessionAccess("writer") { _, id -> id == "denied" })
        assertTrue(
            sessionForkChildKeys(
                emptySequence(),
                listOf(
                    SessionForkLink("", tip, "Blank", "Child"),
                    SessionForkLink(tip, tip, "Self", "Child"),
                ),
            ).isEmpty(),
        )
    }
}
