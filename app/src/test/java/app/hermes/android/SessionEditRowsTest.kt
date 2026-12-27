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
        val missing = listOf(prior).missingRows(emptyList(), { true }) {}.single()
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

    @Test
    fun localForkLinkSeparatesCachedAliasesWithoutShrinkingDeleteReview() {
        val parent = DirectorySession(root, setOf(root, tip), "Parent", 5L, false, archived = true, source = "gateway")
        val child = previous.copy(sessionId = tip, lineageRootId = root, deletionLineage = setOf(root, tip))
        state.knownForkLinks = listOf(SessionForkLink(root, tip, "Parent", child.title))
        val activity = mapOf(root to NativeSessionActivity.Waiting)
        state.directory = SessionDirectory(stored = listOf(child), activities = activity)
        state.currentKey = state.trackSession("tip", "alpha").key
        archives["alpha"] = listOf(parent)
        val selected = sessionSidebarItems(state, {}, {}, forkLinks = state.knownForkLinks).single { it.selected }
        val rows = SessionEditRows(state, archives, emptyList()) { it == "alpha" }
        val checked = requireNotNull(rows.current(selected))
        assertEquals("alpha" to "tip", resolveSidebarPhysicalSessionId(checked))
        assertEquals(setOf(tip), checked.sessionIds)
        assertNull(checked.status)
        assertTrue(root in checked.deletionReviewKeys())
        assertFalse(assessSessionDelete(checked, null).canDelete)
        val localOnly = selected.copy(directoryEntry = null, sessionIds = setOf(root, tip), isFork = false)
        val resolved = requireNotNull(rows.current(localOnly))
        assertEquals(setOf(tip), resolved.sessionIds)
        assertTrue(resolved.isFork)
        state.knownForkLinks = emptyList()
        assertNull(rows.current(selected))
        state.directory = state.directory.copy(stored = listOf(child.copy(branchedFrom = "root")))
        assertEquals(setOf(tip), rows.current(selected)?.sessionIds)
        // When live == null (absent from active directory and archives), ambiguous localHistoryKey stays rejected,
        // while an explicit localHistoryKey resolves with stale parent aliases still excluded.
        state.directory = SessionDirectory()
        archives.clear()
        val offlineRows = SessionEditRows(state, archives, emptyList()) { it == "alpha" }
        val offlineAmbiguous = selected.copy(directoryEntry = null, sessionIds = setOf(root, tip), isFork = false, localHistoryKey = null)
        state.knownForkLinks = listOf(SessionForkLink(root, tip, "Parent", child.title))
        assertNull(offlineRows.current(offlineAmbiguous))
        val offlineExplicit = offlineAmbiguous.copy(localHistoryKey = tip)
        assertEquals(setOf(tip), offlineRows.current(offlineExplicit)?.sessionIds)
        // Offline shown.isFork == true keeps stale parent aliases excluded even without knownForkLinks.
        state.knownForkLinks = emptyList()
        val offlineFork = offlineExplicit.copy(isFork = true)
        assertEquals(setOf(tip), offlineRows.current(offlineFork)?.sessionIds)
        val mixed =
            SessionState("mixed-offline").apply {
                botProfile = "alpha"
                sessionId = "root"
                storedSessionId = "tip"
            }
        state.sessions[mixed.key] = mixed
        assertNull(offlineRows.current(offlineFork))

        // Live entry without branchedFrom or knownForkLinks still keeps shown.isFork isolation.
        state.sessions.remove(mixed.key)
        state.knownForkLinks = emptyList()
        val unrefreshedLive =
            DirectorySession(tip, setOf(root, tip), child.title, 12L, false, storedSessionId = tip, source = "gateway")
        state.directory = SessionDirectory(stored = listOf(unrefreshedLive))
        val liveRows = SessionEditRows(state, emptyMap(), emptyList()) { it == "alpha" }
        val liveFork = selected.copy(directoryEntry = null, sessionIds = setOf(root, tip), isFork = true, localHistoryKey = tip)
        assertEquals(setOf(tip), liveRows.current(liveFork)?.sessionIds)
        state.sessions[mixed.key] = mixed
        assertNull(liveRows.current(liveFork))

        // Unrefreshed live entry where sessionId still holds root and storedSessionId holds tip (no branchedFrom).
        val unrefreshedLiveRoot =
            DirectorySession(root, setOf(root, tip), child.title, 12L, false, storedSessionId = tip, source = "gateway")
        state.directory = SessionDirectory(stored = listOf(unrefreshedLiveRoot), activities = mapOf(root to NativeSessionActivity.Waiting))
        val liveRootRows = SessionEditRows(state, emptyMap(), emptyList()) { it == "alpha" }
        assertNull(liveRootRows.current(liveFork))
        // Unmasked check: remove tipEditor so only mixed remains (locals.size == 1) and crossesForkBoundary rejects it.
        val savedTipKey = state.currentKey
        val savedTipSession = state.sessions.remove(savedTipKey)
        try {
            assertNull(liveRootRows.current(liveFork))
        } finally {
            if (savedTipSession != null) state.sessions[savedTipKey] = savedTipSession
        }
        state.sessions.remove(mixed.key)
        val parentOnly =
            SessionState("parent-only").apply {
                botProfile = "alpha"
                sessionId = "root"
                storedSessionId = "root"
            }
        state.sessions[parentOnly.key] = parentOnly
        val resolvedWithParent = requireNotNull(liveRootRows.current(liveFork))
        assertEquals("alpha" to "tip", resolveSidebarPhysicalSessionId(resolvedWithParent))
        assertEquals(setOf(tip), resolvedWithParent.sessionIds)
        assertFalse(root in resolvedWithParent.sessionIds)
        assertNull(resolvedWithParent.status)
        assertFalse(resolvedWithParent.matchesPendingApproval(setOf(root)))
        state.sessions.remove(parentOnly.key)
        val resolvedRoot = requireNotNull(liveRootRows.current(liveFork))
        assertEquals("alpha" to "tip", resolveSidebarPhysicalSessionId(resolvedRoot))
        assertEquals(setOf(tip), resolvedRoot.sessionIds)
        assertEquals(setOf(tip), resolvedRoot.directoryEntry?.aliases)
        assertTrue(root in resolvedRoot.directoryEntry?.deletionLineage.orEmpty())
        assertFalse(root in resolvedRoot.sessionIds)
        assertNull(resolvedRoot.status)
        assertFalse(resolvedRoot.matchesPendingApproval(setOf(root)))

        // L8: cloudArchived does not exempt non-Archived read-only policies.
        val archivedShown = shown.copy(cloudArchived = true, directoryEntry = child.copy(archived = true))
        val archivedDir = SessionDirectory(stored = emptyList())
        val archivedRows = SessionEditRows(state, mapOf("alpha" to listOf(child.copy(archived = true))), emptyList()) { it == "alpha" }
        state.directory = archivedDir
        val nonArchivePolicies =
            listOf(
                SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable),
                SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly),
                SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing),
            )
        for (policy in nonArchivePolicies) {
            val ro =
                SessionState("ro-${policy.reason}").apply {
                    botProfile = "alpha"
                    sessionId = "tip"
                    storedSessionId = "tip"
                    writePolicy = policy
                }
            state.sessions[ro.key] = ro
            assertNull(archivedRows.current(archivedShown))
            state.sessions.remove(ro.key)
        }
    }

    @Test
    fun offlineForkMenuDoesNotBorrowItsSavedParentIdForActivityOrApproval() {
        state.directory = SessionDirectory(activities = mapOf(root to NativeSessionActivity.Waiting))
        val tipEditor = state.trackSession("tip", "alpha")
        state.currentKey = tipEditor.key
        val saved =
            shown.copy(
                key = "session:$tip",
                selected = true,
                directoryEntry = previous,
                sessionIds = setOf(tip),
                localHistoryKey = tip,
                isFork = true,
                status = null,
            )
        val offline = SessionEditRows(state, emptyMap(), emptyList()) { it == "alpha" }

        fun checkTarget() {
            val checked = requireNotNull(saved.withCurrentChatStatus(offline))
            assertEquals("alpha" to "tip", resolveSidebarPhysicalSessionId(checked))
            assertEquals(setOf(tip), checked.sessionIds)
            assertNull(checked.status)
            assertFalse(checked.matchesPendingApproval(setOf(root)))
            assertTrue(checked.matchesPendingApproval(setOf(tip)))
            assertTrue(root in checked.deletionReviewKeys())
            assertFalse(assessSessionDelete(checked, null).canDelete)
        }

        checkTarget()
        val parent = state.trackSession("root", "alpha")
        assertTrue(parent !== tipEditor)
        checkTarget()
        state.knownForkLinks = listOf(SessionForkLink(root, tip, "Parent", "Branch"))
        checkTarget()
        assertEquals(tipEditor.key, state.currentKey)
    }

    @Test
    fun aDeclaredParentCannotOwnTheChildRowOrItsSelectionBeforeOpeningAnEditor() {
        val link = SessionForkLink(root, tip, "Parent", "Child")
        for (links in listOf(listOf(link), emptyList())) {
            val entry = if (links.isEmpty()) previous.copy(branchedFrom = "root") else previous
            state.knownForkLinks = links
            state.directory = SessionDirectory(stored = listOf(entry), activities = mapOf(root to NativeSessionActivity.Waiting))
            var opened: DirectorySession? = null

            fun child(): SessionSidebarItem =
                sessionSidebarItems(
                    state,
                    onLocal = { error("no local editor") },
                    onRemote = { opened = it },
                    forkLinks = links,
                ).single { it.directoryEntry?.storedSessionId == tip }

            val row = child()
            assertTrue(row.isFork)
            assertEquals(setOf(tip), row.sessionIds)
            assertEquals(SessionDisplayStatus.Idle, row.displayStatus)
            assertFalse(row.matchesPendingApproval(setOf(root)))
            assertTrue(row.matchesPendingApproval(setOf(tip)))
            assertTrue(root in row.deletionReviewKeys())
            assertEquals("alpha" to "tip", resolveSidebarPhysicalSessionId(row))
            row.onSelect()
            assertEquals(tip, opened?.sessionId)
            assertEquals(tip, opened?.storedSessionId)
            assertTrue(state.sessions.isEmpty())

            state.directory = state.directory.copy(activities = mapOf(tip to NativeSessionActivity.Waiting))
            assertEquals(SessionDisplayStatus.NeedsConfirmation, child().displayStatus)
        }
    }

    @Test
    fun firstPhoneInputBlocksDeletionAndDetachedArchivedReceiptShellRejected() {
        val local =
            state.trackSession("tip", "alpha").apply {
                firstPhoneInput = FirstPhoneInput.created("acct", "alpha", "tip", "ck-1")
            }
        val rows = SessionEditRows(state, emptyMap(), emptyList()) { it == "alpha" }
        val checked = requireNotNull(rows.current(shown))
        assertEquals("请先核对尚未确认的回复", checked.deletionBlockedReason)

        local.firstPhoneInput = null
        local.receiptEditorKey = "owner-1"
        local.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
        val archivedEntry = previous.copy(archived = true)
        val archivedShown = shown.copy(cloudArchived = true, directoryEntry = archivedEntry)
        val archivedRows = SessionEditRows(state, mapOf("alpha" to listOf(archivedEntry)), emptyList()) { it == "alpha" }
        assertNull(archivedRows.current(archivedShown))
    }
}
