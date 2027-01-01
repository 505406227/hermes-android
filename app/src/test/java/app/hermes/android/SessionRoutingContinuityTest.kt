package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class SessionRoutingContinuityTest {
    @get:Rule val files = TemporaryFolder()
    private var commit = true
    private val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs { commit }
    private val drafts = ComposerDraftStore(prefs)
    private val photo = ComposerAttachment("old", "draft.jpg", "image/jpeg", 101)
    private val newer = photo.copy(id = "new", name = "latest.jpg")
    private val held = ComposerQueue(listOf(QueuedPrompt("follow", "follow-up")), paused = true)
    private val root = profileSessionKey("alpha", "root")
    private val tip = profileSessionKey("alpha", "tip")
    private val entry = DirectorySession(tip, setOf(root, tip), "Two drafts", 1L, false, lineageRootId = root, source = "desktop")
    private lateinit var state: ChatState
    private lateinit var old: SessionState
    private lateinit var current: SessionState

    @Before
    fun open() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        state = ChatState(drafts).apply { logged = true }
        old = state.trackSession("root", "alpha")
        current = state.trackSession("tip", "alpha")
        state.currentKey = old.key
        state.directory = SessionDirectory(stored = listOf(entry))
        assertTrue(old.saveComposer(held, "earlier", listOf(photo)))
        assertTrue(current.saveComposer(ComposerQueue(), "latest", listOf(newer)))
    }

    @After
    fun close() {
        state.appScope.cancel()
        Dispatchers.resetMain()
    }

    private fun assertSeparate() {
        assertSame(old, state.current)
        assertSame(current, state.sessions[current.key])
        assertTrue(old.key in state.order && current.key in state.order)
        assertEquals("earlier", old.input)
        assertEquals("latest", current.input)
        assertEquals(held, old.queue)
        assertEquals(ComposerQueue(), current.queue)
        assertEquals(listOf(photo), old.draftAttachments)
        assertEquals(listOf(newer), current.draftAttachments)
        assertEquals("earlier", drafts.read(old.composerSlot))
        assertEquals("latest", drafts.read(current.composerSlot))
        assertEquals(held, drafts.readQueue(old.composerSlot))
        assertEquals(ComposerQueue(), drafts.readQueue(current.composerSlot))
        assertEquals(listOf(photo), drafts.readAttachments(old.composerSlot))
        assertEquals(listOf(newer), drafts.readAttachments(current.composerSlot))
    }

    @Test
    fun theDrawerAndFeedRetainTheSamePendingEditorUntilItsOwnerOrIdentityChanges() {
        val opened = mutableListOf<String>()
        val composer = state.newChatFor("alpha")
        assertTrue(composer.saveComposer(ComposerQueue(), "pending", emptyList()))
        val archived = state.trackSession("draft", "alpha", localArchive = true)
        assertTrue(archived.saveComposer(ComposerQueue(), "older", emptyList()))
        val detached = SessionState("draft-editor").apply { botProfile = "alpha" }
        state.sessions[detached.key] = detached
        assertTrue(detached.saveComposer(ComposerQueue(), "offline", emptyList()))
        state.currentKey = old.key
        var allowed = true
        val rows =
            sessionSidebarItems(
                state,
                onLocal = { opened += it },
                onRemote = { error("No history navigation") },
                canDisplayProfile = { allowed && it == "alpha" },
                includeCached = true,
            )
        val summary = MessageSummary("Draft", 1L, 0, MessageStatus.Unsent)
        val items = listOf(composer, archived, detached)
        val displayed =
            items.map { editor ->
                val row = rows.single { it.nonHistoryTarget?.editor === editor }
                assertTrue(row.inPrivateFeed())
                assertTrue(row.accessReviewKeys().isEmpty())
                assertFalse(row.allowsSessionAccess("alpha") { _, _ -> false })
                val guarded = requireNotNull(row.guardedForDrawer(state) { _, _ -> false })
                val message = MessageFeedRow(row, summary, null, local = editor)
                assertTrue(message.canOpenConversation { _, _ -> false })
                assertFalse(message.copy(local = old).canOpenConversation { _, _ -> false })
                assertNull(row.copy(nonHistoryTarget = null).guardedForDrawer(state) { _, _ -> false })
                assertNull(row.copy(sessionIds = setOf(tip)).guardedForDrawer(state) { _, _ -> false })
                guarded.onSelect()
                guarded
            }
        assertEquals(items.map { it.key }, opened)
        assertNull(displayed[1].guardedForDrawer(state) { _, id -> id == "draft" })
        composer.previewUnavailable = true
        assertNull(displayed[0].guardedForDrawer(state) { _, _ -> false })
        composer.previewUnavailable = false
        detached.stale = true
        assertNull(displayed[2].guardedForDrawer(state) { _, _ -> false })
        detached.stale = false
        val gen = state.authGeneration
        state.authGeneration++
        assertNull(displayed[2].guardedForDrawer(state) { _, _ -> false })
        state.authGeneration = gen
        detached.storedSessionId = "hist-1"
        assertNull(displayed[2].guardedForDrawer(state) { _, _ -> false })
        detached.storedSessionId = null
        detached.hostedRoomKey = "room-1"
        assertNull(displayed[2].guardedForDrawer(state) { _, _ -> false })
        detached.hostedRoomKey = null
        val spoofBase = rows.single { it.nonHistoryTarget?.editor === detached }
        val spoofFeed = MessageFeedRow(spoofBase.copy(nonHistoryTarget = null), summary, null, local = detached)
        assertFalse(spoofFeed.canOpenConversation { _, _ -> false })
        val spoofGroup = spoofFeed.copy(item = spoofBase.copy(nonHistoryTarget = null, key = "group:main"))
        assertFalse(spoofGroup.canOpenConversation { _, _ -> false })
        assertFalse(spoofFeed.copy(item = spoofBase.copy(cloudArchived = true)).canOpenConversation { _, _ -> false })
        assertFalse(spoofFeed.copy(item = spoofBase.copy(isFork = true)).canOpenConversation { _, _ -> false })
        assertFalse(spoofFeed.copy(item = spoofBase.copy(isQuarantined = true)).canOpenConversation { _, _ -> false })
        assertFalse(spoofFeed.copy(item = spoofBase.copy(reviewAliases = setOf(tip))).canOpenConversation { _, _ -> false })
        detached.holdForAccessLoss()
        assertNull(displayed[2].guardedForDrawer(state) { _, _ -> false })
        opened.clear()
        allowed = false
        displayed.forEach { it.onSelect() }
        assertTrue(opened.isEmpty())
        allowed = true
        composer.botProfile = "other"
        archived.placeholderSid = false
        state.sessions[detached.key] = SessionState(detached.key).apply { botProfile = "alpha" }
        displayed.forEach { it.onSelect() }
        assertTrue(opened.isEmpty())
        assertEquals("pending", composer.input)
        assertEquals("older", archived.input)
        assertEquals("offline", detached.input)
    }

    @Test
    fun groupNavigationUsesTheRoomItselfAndRechecksItsReadGrantWithoutInventingSessionIds() {
        val room = HostedGroupRoom("alpha", "r", "Team", listOf(HostedGroupMember("alpha")), true, 5L)
        var allowed = true
        var opened = 0
        val group =
            SessionSidebarItem(
                key = room.key,
                title = room.name,
                status = null,
                selected = false,
                lastActiveAt = room.updatedAt,
                onSelect = { opened++ },
                profileName = room.profile,
                nonHistoryTarget = SidebarNonHistoryTarget.group(room) { allowed },
            )
        val denied: (String?, String?) -> Boolean = { _, _ -> error("Group is not a private session") }
        val row = mergeSidebarAllItems(listOf(group), emptyList(), emptyList(), emptySet()).single()
        val message = MessageFeedRow(row, MessageSummary("message", 2L, 0, MessageStatus.Idle), null, room = room)
        assertFalse(row.allowsSessionAccess("alpha", denied))
        val rendered = requireNotNull(row.guardedForDrawer(state, denied))
        assertTrue(message.canOpenConversation(denied))
        assertFalse(message.copy(room = null).canOpenConversation(denied))
        assertFalse(message.copy(room = room.copy(id = "other")).canOpenConversation(denied))
        assertNull(row.copy(nonHistoryTarget = null).guardedForDrawer(state, denied))
        assertNull(row.copy(profileName = "other").guardedForDrawer(state, denied))
        assertNull(row.copy(key = "group:main").guardedForDrawer(state, denied))
        assertNull(row.copy(reviewAliases = setOf(tip)).guardedForDrawer(state, denied))
        rendered.onSelect()
        assertEquals(1, opened)
        allowed = false
        assertNull(row.guardedForDrawer(state, denied))
        assertFalse(message.canOpenConversation(denied))
        rendered.onSelect()
        allowed = true
        state.authGeneration++
        rendered.onSelect()
        assertEquals(1, opened)
    }

    @Test
    fun onlyTheDisplayedBranchCanOpenAndItsOriginalPermissionsAreCheckedAgainAtTheTap() {
        val parent = DirectorySession(root, setOf(root, tip), "Parent", 4L, false, source = "desktop")
        val link = SessionForkLink(root, tip, parent.title, entry.title)
        state.directory = SessionDirectory(stored = listOf(entry, parent))
        val opened = mutableListOf<String>()
        val branch =
            sessionSidebarItems(state, {}, { opened += it.storedSessionId }, forkLinks = listOf(link))
                .single { it.directoryEntry?.storedSessionId == tip }
        val blocked = mutableSetOf<String>()
        val denied: (String?, String?) -> Boolean = { bot, id -> bot == "alpha" && id != null && id in blocked }
        val rendered = requireNotNull(branch.guardedForDrawer(state, denied))
        assertEquals(setOf(tip), rendered.sessionIds)
        assertEquals(setOf(root), rendered.deletionAliases)
        assertEquals(setOf(tip), rendered.accessReviewKeys())
        assertFalse(rendered.matchesPendingApproval(setOf(root)))

        blocked += "root"
        rendered.onSelect()
        assertEquals(listOf(tip), opened)
        opened.clear()
        blocked += "tip"
        rendered.onSelect()
        assertTrue(opened.isEmpty())
        assertNull(branch.guardedForDrawer(state, denied))
        blocked.clear()
        state.authGeneration++
        rendered.onSelect()
        assertTrue(opened.isEmpty())
        val currentRow = requireNotNull(branch.guardedForDrawer(state, denied))
        currentRow.onSelect()
        assertEquals(listOf(tip), opened)
        state.logged = false
        currentRow.onSelect()
        state.logged = true
        state.dispose()
        currentRow.onSelect()
        assertEquals(listOf(tip), opened)
        assertSeparate()
    }

    @Test
    fun mergingArchivedAndMissingCopiesKeepsEveryReviewAliasOutOfTheNavigationKeys() {
        val parent = DirectorySession(root, setOf(root, tip), "Parent", 4L, false, source = "desktop")
        state.directory = SessionDirectory(stored = listOf(entry, parent))
        val link = SessionForkLink(root, tip, parent.title, entry.title)
        val recent = sessionSidebarItems(state, {}, {}, listOf(link)).single { it.directoryEntry?.storedSessionId == tip }
        val earlier = profileSessionKey("alpha", "earlier")
        val archivedAlias = profileSessionKey("alpha", "archived")
        val missing = recent.copy(reviewAliases = setOf(earlier))
        val archived =
            recent.copy(
                directoryEntry = requireNotNull(recent.directoryEntry).copy(archived = true),
                cloudArchived = true,
                reviewAliases = emptySet(),
                selected = false,
            )
        val alternate = archived.copy(reviewAliases = setOf(archivedAlias))
        for (copies in listOf(listOf(archived, alternate), listOf(alternate, archived))) {
            val merged = mergeSidebarAllItems(listOf(recent), listOf(missing), copies, setOf(tip)).single()
            assertTrue(merged.cloudArchived)
            assertEquals(setOf(tip), merged.sessionIds)
            assertEquals(setOf(tip, earlier, archivedAlias), merged.accessReviewKeys())
            assertEquals(setOf(root, tip, earlier, archivedAlias), merged.deletionReviewKeys())
            assertTrue(merged.allowsSessionAccess("alpha") { _, id -> id == "root" })
            assertFalse(merged.matchesPendingApproval(setOf(root)))
            for (alias in listOf(earlier, archivedAlias)) {
                assertFalse(merged.matchesPendingApproval(setOf(alias)))
                assertFalse(merged.allowsSessionAccess("alpha") { _, id -> id == alias.rawSessionId() })
            }
            assertTrue(merged.matchesPendingApproval(setOf(tip)))
        }
        assertSeparate()
    }

    @Test
    fun archivedForkReviewUsesBothRawSourcesButNotAnUnrelatedParentOrDeletionOnlySegment() {
        val activeAlias = profileSessionKey("alpha", "active")
        val archivedAlias = profileSessionKey("alpha", "archived")
        val other = profileSessionKey("alpha", "other")
        val segment = profileSessionKey("alpha", "deletion")
        val parent = DirectorySession(root, setOf(root, other), "Parent", 4L, false, source = "desktop")
        val active = entry.copy(aliases = entry.aliases + activeAlias, branchedFrom = "root")
        val saved = entry.copy(aliases = entry.aliases + archivedAlias, archived = true, deletionLineage = setOf(segment))
        val directory = SessionDirectory(stored = listOf(parent, active))
        val index = SessionIdentityIndex.from(directory, listOf(saved))
        val merged = index.mergedArchivedEntries(listOf(saved)).single()
        val review = index.archiveReviewKeys(directory, listOf(saved))
        assertEquals(setOf(tip), index.normalizedForRouting(merged).routingKeys(index.forkChildKeys))
        val target = review.getValue(index.canonicalKey(merged))
        assertEquals(setOf(tip, activeAlias, archivedAlias), target.access)
        assertEquals(setOf(root, tip, activeAlias, archivedAlias, segment), target.deletion)
        assertTrue(segment in merged.deletionLineage)
        assertTrue(index.archiveReviewKeys(directory, emptyList()).isEmpty())
        assertSeparate()
    }

    @Test
    fun unsentEditorsRemainReachableFromBothRecentAndAllUntilTheyAreMerged() {
        val opened = mutableListOf<String>()
        val rows =
            sessionSidebarItems(
                state,
                onLocal = { opened += requireNotNull(state.sessions[it]?.sessionId) },
                onRemote = { opened += it.storedSessionId.rawSessionId() },
                includeCached = true,
            )
        for (visible in listOf(rows, mergeSidebarAllItems(rows, emptyList(), emptyList()))) {
            opened.clear()
            val withDraft = visible.filter { it.hasLocalDraft }
            assertEquals(2, withDraft.map { it.key }.distinct().size)
            withDraft.forEach { it.onSelect() }
            assertEquals(listOf("root", "tip"), opened.sorted())
        }
        assertSeparate()
    }

    @Test
    fun failedTransferMustNotClearSourceOrPublishUnconfirmedDestinationToTheNextEditor() {
        assertSeparate()
        commit = false
        assertFalse(old.transferQueuedComposerTo(current))
        commit = true
        assertSeparate()
        old.reloadDraftFromStore()
        current.reloadDraftFromStore()
        assertSeparate()
        assertTrue(old.transferQueuedComposerTo(current))
        assertMerged()
        current.reloadDraftFromStore()
        assertMerged()
    }

    @Test
    fun unavailableNestedForkCannotInvalidateItsParent() {
        val router = routerWithStaleForkAlias()
        val parent = DirectorySession(root, setOf(root), "Parent", 8L, false, branchedFrom = "grandparent")
        state.directory = state.directory.copy(stored = listOf(parent, state.directory.sessions().single()))
        val index = router.identityIndex()
        assertTrue(index.isFork(parent))
        assertTrue(index.forkChildKeys.containsAll(listOf(root, tip)))
        val keys = collectUnavailableSessionKeys(state.sessions.values, state.directory, tip, index.forkChildKeys)
        assertEquals(setOf(tip), keys)
        assertSeparate()
    }

    @Test
    fun aNestedForkDoesNotAdvertiseItsLiveStreamToItsParent() {
        val router = routerWithStaleForkAlias()
        val parent = DirectorySession(root, setOf(root), "Parent", 8L, false, branchedFrom = "grandparent")
        state.directory = state.directory.copy(stored = listOf(parent, state.directory.sessions().single()))
        assertEquals(SessionOpenAction.ReadOnlyHistoryOnly, router.planLocalOpen(old, false))
        assertSeparate()
    }

    @Test
    fun aChildMustNotAttachToItsParentsLiveReplyThroughTheOldStoredId() {
        val router = routerWithStaleForkAlias()
        old.storedSessionId = null
        current.storedSessionId = "root"
        current.sourceChannel = "desktop"
        state.directory = state.directory.copy(activities = mapOf(root to NativeSessionActivity.Waiting))
        assertEquals(SessionOpenAction.ReadOnlyHistoryOnly, router.planLocalOpen(current, false))
        assertSeparate()
    }

    @Test
    fun openingAChildInAWorkspaceDoesNotInheritItsParentsWaitingState() {
        val router = routerWithStaleForkAlias()
        old.storedSessionId = null
        current.storedSessionId = "root"
        current.sourceChannel = "desktop"
        state.directory = state.directory.copy(activities = mapOf(root to NativeSessionActivity.Waiting))
        val open = router.planWorkspaceOpen("tip", "alpha")
        assertFalse(open?.action == SessionOpenAction.AttachLiveStream)
        assertSeparate()
    }

    @Test
    fun forkEvidencePresentOnlyInArchivesMustSurviveAllocatingANewEditor() {
        val child = entry.copy(branchedFrom = "root", archived = true)
        old.storedSessionId = "tip"
        state.sessions.remove(current.key)
        state.order.remove(current.key)
        state.directory = SessionDirectory()
        val router =
            DirectorySessionRouter(
                state,
                archivedEntries = { listOf(child) },
                forkLinks = { emptyList() },
                routinesSnapshots = { emptyMap() },
                isProfileActive = { true },
                canListSessions = { true },
                isSessionDenied = { false },
                isPhysicalDenied = { _, _ -> false },
            )
        val target = router.resolveOrTrack(child)
        assertFalse(target === old)
        assertEquals("tip", target.sessionId)
        assertEquals("earlier", old.input)
        assertEquals(held, old.queue)
        assertEquals("latest", drafts.read(current.composerSlot))
    }

    @Test
    fun aParentsActivityCannotOpenTheForkOnAPlainDesktopConnection() {
        val router = routerWithStaleForkAlias()
        state.directory = state.directory.copy(activities = mapOf(root to NativeSessionActivity.Waiting))
        val plan = requireNotNull(router.planWorkspaceOpen("root", "alpha"))
        val other = plan.session.resumeSessionId(NativeChatContract.PlainDesktop) == "tip"
        assertFalse(other && plan.action == SessionOpenAction.AttachLiveStream)
        assertFalse(other && plan.policy.canWrite)
        assertSeparate()
    }

    @Test
    fun aMixedEditorCannotAttachThroughItsOwnActivityUntilItsTranscriptIsDisambiguated() {
        val router = routerWithStaleForkAlias()
        state.directory = state.directory.copy(activities = mapOf(root to NativeSessionActivity.Working))
        assertEquals(SessionOpenAction.ReadOnlyHistoryOnly, router.planLocalOpen(old, false))
        old.useDirectoryTranscript("root")
        val parent = DirectorySession(root, setOf(root), "Parent", 7L, false, source = "desktop")
        state.directory = state.directory.copy(stored = state.directory.sessions() + parent)
        router.syncDirectoryWritePolicies(state.directory.sessions())
        assertEquals("root", old.resumeSessionId(NativeChatContract.PlainDesktop))
        assertTrue(old.writePolicy.canWrite)
        assertEquals(SessionOpenAction.AttachLiveStream, router.planLocalOpen(old, false))
        assertSeparate()
    }

    @Test
    fun discoveringAForkSuspendsOnlyTheMixedEditorWithoutConsumingDraftsOrQueue() {
        val router = routerWithStaleForkAlias()
        router.syncDirectoryWritePolicies(state.directory.sessions())
        assertFalse(old.writePolicy.canWrite)
        assertFalse(router.resolveWritePolicy(old).canWrite)
        assertTrue(current.writePolicy.canWrite)
        assertSeparate()
    }

    @Test
    fun anExplicitPairOnOnePhysicalForkIsNotAMixedEditor() {
        val router = routerWithStaleForkAlias()
        val paired = entry.copy(sessionId = root, storedSessionId = tip, branchedFrom = "original")
        state.directory = SessionDirectory(stored = listOf(paired))
        assertFalse(router.identityIndex().crossesForkBoundary(old))
        assertTrue(router.resolveWritePolicy(old).canWrite)
        assertSeparate()
    }

    private fun routerWithStaleForkAlias(): DirectorySessionRouter {
        val child = entry.copy(branchedFrom = "root")
        state.directory =
            SessionDirectory(stored = listOf(child), activities = mapOf(tip to NativeSessionActivity.Waiting))
        old.storedSessionId = "tip"
        old.sourceChannel = "desktop"
        return DirectorySessionRouter(
            state,
            archivedEntries = { emptyList() },
            forkLinks = { emptyList() },
            routinesSnapshots = { emptyMap() },
            isProfileActive = { true },
            canListSessions = { true },
            isSessionDenied = { false },
            isPhysicalDenied = { _, _ -> false },
        )
    }

    @Test
    fun aLocalParentMustNotAttachToItsForksLiveReply() {
        val router = routerWithStaleForkAlias()
        assertEquals(SessionOpenAction.ReadOnlyHistoryOnly, router.planLocalOpen(old, false))
        assertSeparate()
    }

    @Test
    fun aMixedEditorIsAffectedByBothDenialsButCannotPropagateEitherAcrossAFork() {
        val children = routerWithStaleForkAlias().identityIndex().forkChildKeys
        for (id in listOf(root, tip)) {
            assertTrue(old.matchesSessionKey(id))
            assertEquals(setOf(id), collectUnavailableSessionKeys(state.sessions.values, state.directory, id, children))
        }
        assertSeparate()
    }

    @Test
    fun aForkOpensItsOwnDraftEvenWhenTheParentStillListsTheChildAsItsStoredId() {
        val router = routerWithStaleForkAlias()
        val child = state.directory.sessions().single()
        assertSame(current, router.resolveOrTrack(child))
        assertSeparate()
    }

    @Test
    fun aWorkspaceForkWithoutAnExactEditorNeverBorrowsItsParentsDraft() {
        val router = routerWithStaleForkAlias()
        state.sessions.remove(current.key)
        state.order.remove(current.key)
        val plan = router.planWorkspaceOpen("tip", "alpha")
        assertFalse(plan?.session === old)
        assertEquals("earlier", old.input)
        assertEquals(held, old.queue)
        assertEquals("latest", drafts.read(current.composerSlot))
    }

    @Test
    fun aSavedForkRowStillTargetsTheChildWhenDirectoryAndLinksAreOffline() {
        state.directory = SessionDirectory()
        val shown =
            SessionSidebarItem(
                key = "session:$tip",
                title = "Child",
                status = null,
                selected = false,
                lastActiveAt = 20L,
                onSelect = {},
                directoryEntry = entry,
                sessionIds = setOf(tip),
                isFork = true,
                profileName = "alpha",
                sourceChannel = "desktop",
                localHistoryKey = tip,
            )
        val edit = SessionEditRows(state, emptyMap(), emptyList()) { true }
        val checked = requireNotNull(edit.current(shown))
        assertEquals(setOf(tip), checked.sessionIds)
        assertEquals("alpha" to "tip", resolveSidebarPhysicalSessionId(checked))
        assertTrue(root in checked.deletionReviewKeys())
        assertFalse(assessSessionDelete(checked, null).canDelete)
        assertSeparate()
    }

    @Test
    fun askingWhetherARoutineCanContinueDoesNotConsumeItsUnlockOrChangeItsDraft() {
        state.directory = SessionDirectory()
        current.sourceChannel = "cron"
        current.routineContinuationUnlocked = true
        val item = RoutinesInboxItem("tip", "alpha", "job", "task", 1L, "preview", false, false)
        val finished = RoutinesInboxSnapshot(supported = true, items = listOf(item))
        val running = finished.copy(items = listOf(item.copy(running = true)))
        assertFalse(current.hasVerifiedWritableSource(state.directory))
        assertTrue(current.routineContinuationUnlocked)
        assertFalse(current.hasVerifiedWritableSource(state.directory, mapOf("alpha" to running)))
        assertTrue(current.routineContinuationUnlocked)
        assertTrue(current.hasVerifiedWritableSource(state.directory, mapOf("alpha" to finished)))
        assertTrue(current.routineContinuationUnlocked)
        assertSeparate()
    }

    private fun assertMerged() {
        assertEquals("latest", current.input)
        assertEquals(listOf(newer), current.draftAttachments)
        assertTrue(current.queue.paused && current.queue.awaitingReview)
        assertEquals(2, current.queue.entries.size)
        val review = current.queue.entries.single { it.draftOnly }
        assertEquals("earlier", review.text)
        assertEquals(listOf(photo), review.attachments)
        assertEquals(held.entries.single(), current.queue.entries.single { !it.draftOnly })
        assertNull(current.queueDispatch(true, NativeSessionActivity.Idle))
    }

    @Test
    fun theFirstQuestionKeepsTheExactForkAndInvalidatesWhenItsIdentityChanges() {
        val parent = DirectorySession(root, setOf(root, tip), "Parent", 4L, false, source = "desktop")
        state.directory = SessionDirectory(stored = listOf(parent, entry))
        state.knownForkLinks = listOf(SessionForkLink(root, tip, "Parent", entry.title))
        val initial = ShareDirectorySnapshot(state)
        val childId = initial.index.canonicalKey(entry)
        val rootId = initial.index.canonicalKey(parent)
        assertTrue(initial.matches(parent, rootId, old))
        assertTrue(initial.matches(entry, childId, current))
        assertFalse(initial.matches(entry, childId, old))
        assertFalse(initial.matches(entry, rootId, current))
        state.knownForkLinks = emptyList()
        val changed = ShareDirectorySnapshot(state)
        assertFalse(changed.matches(entry, childId, current))
        assertFalse(changed.matches(entry, childId, null))
        state.directory = SessionDirectory(stored = listOf(parent, entry.copy(forkAfterRowId = 1L)))
        assertFalse(ShareDirectorySnapshot(state).matches(entry, childId, current))
        assertSeparate()
    }

    @Test
    fun anArchiveDuringDraftSelectionBlocksOnlyTheAffectedBranch() {
        val parent = DirectorySession(root, setOf(root, tip), "Parent", 4L, false, source = "desktop")
        val child = entry.copy(branchedFrom = "root")
        state.directory = SessionDirectory(stored = listOf(parent, child))
        val initial = ShareDirectorySnapshot(state)
        val parentKey = initial.index.canonicalKey(parent)
        val childKey = initial.index.canonicalKey(child)
        assertTrue(initial.matches(child, childKey, current))
        assertTrue(initial.matches(parent, parentKey, old))
        val lost = ShareDirectorySnapshot(state, listOf(entry.copy(archived = true)))
        assertFalse(lost.isOpen(current))
        assertFalse(lost.matches(child, childKey, current))
        assertTrue(lost.isOpen(old))
        assertTrue(lost.matches(parent, parentKey, old))
        val archivedParent = ShareDirectorySnapshot(state, listOf(parent.copy(archived = true)))
        assertFalse(archivedParent.matches(parent, parentKey, old))
        assertTrue(archivedParent.matches(child, childKey, current))
        current.archivedKnown = true
        current.writePolicy = SessionWritePolicy.PendingSourceVerification
        assertFalse(archivedParent.isOpen(current))
        assertFalse(archivedParent.matches(child, childKey, current))
        assertTrue(lost.isOpen(old))
        assertSeparate()
    }

    @Test
    fun aShareRetainsTheOriginalReviewAndRechecksTheProjectedForkEvenWhenItsCanonicalKeyDidNotChange() {
        val raw = entry.copy(sessionId = root, storedSessionId = tip)
        val link = SessionForkLink(root, tip, "Parent", "Branch")
        state.directory = SessionDirectory(stored = listOf(raw))
        state.knownForkLinks = listOf(link)
        val snapshot = ShareDirectorySnapshot(state)
        val display = snapshot.index.normalizedForRouting(raw)
        val canonical = snapshot.index.canonicalKey(raw)
        assertEquals(tip, display.sessionId)
        assertEquals(raw, snapshot.originalFor(display))
        assertEquals(setOf(tip), snapshot.accessKeys(raw))
        val earlier = profileSessionKey("alpha", "earlier")
        val held = raw.copy(aliases = raw.aliases + earlier)
        assertEquals(setOf(tip, earlier), snapshot.accessKeys(held))
        assertTrue(snapshot.matches(raw, canonical, current, display))
        assertFalse(snapshot.matches(raw, canonical, old, display))
        val archived = ShareDirectorySnapshot(state, listOf(raw.copy(archived = true)))
        assertTrue(archived.isOpen(old))
        assertFalse(archived.isOpen(current))
        assertFalse(archived.matches(raw, canonical, current, display))

        state.knownForkLinks = listOf(SessionForkLink(profileSessionKey("alpha", "different"), tip, "Other", "Branch"))
        val reassigned = ShareDirectorySnapshot(state)
        assertEquals(canonical, reassigned.index.canonicalKey(raw))
        assertNull(reassigned.originalFor(display))
        assertEquals(setOf(root, tip), reassigned.accessKeys(raw))
        assertFalse(reassigned.matches(raw, canonical, current, display))
        state.knownForkLinks = listOf(link)
        state.directory = SessionDirectory(stored = listOf(raw, raw.copy(title = "Conflicting copy")))
        assertNull(ShareDirectorySnapshot(state).originalFor(display))
        assertSeparate()
    }

    @Test
    fun aBubbleOnlyDraftCannotBeOrphanedWhenTheMainComposerIsEmpty() {
        assertTrue(old.saveComposer(ComposerQueue(), "", emptyList()))
        val bubble = drafts.bubble("alpha", "root")
        assertTrue(bubble.update("bubble only", sending = true, sync = true))
        assertFalse(old.hasComposerDraft)
        assertTrue(old.transferQueuedComposerTo(current))
        assertNull(drafts.bubble("alpha", "root").read())
        assertEquals("bubble only", drafts.bubble("alpha", "tip").read()?.text)
        assertTrue(drafts.bubble("alpha", "tip").read()?.uncertain == true)
        assertEquals("latest", current.input)
        assertEquals(listOf(newer), current.draftAttachments)
        assertNull(current.queueDispatch(true, NativeSessionActivity.Idle))
    }

    @Test
    fun aFailedDesktopRebindCanRetryTheSameDurableIdWithoutLosingTheOnlyDraft() {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val storage = AccountStorageScope.registered("account-" + "b".repeat(43))
        val store = ComposerDraftStore(device, storage)
        val owner = ChatState(store).apply { logged = true }
        try {
            val editor = owner.trackSession("runtime", "alpha").apply { storedSessionId = "disk" }
            owner.currentKey = editor.key
            val source = editor.composerSlot
            val target = localSessionSlot("alpha", "disk", false)
            val attached = NativeAttachment("runtime-new", "disk", JSONObject(), NativeChatContract.PlainDesktop)
            assertTrue(editor.saveComposer(held, "keep until confirmed", listOf(photo)))

            fun bind() {
                editor.useDirectoryAttachment(attached)
                owner.useSessionDraft(editor)
            }

            device.failures = 100
            bind()
            assertNull(editor.queueDispatch(true, NativeSessionActivity.Idle))
            val beforeRetry = ComposerDraftStore(device.reboot(), storage)
            assertEquals("keep until confirmed", beforeRetry.read(source))
            assertEquals(listOf(photo), beforeRetry.readAttachments(source))
            assertEquals(held, beforeRetry.readQueue(source))

            device.failures = 0
            bind()
            val reopened = ComposerDraftStore(device.reboot(), storage)
            assertEquals("keep until confirmed", reopened.read(target))
            assertEquals(listOf(photo), reopened.readAttachments(target))
            assertEquals(held, reopened.readQueue(target))
            assertTrue(reopened.read(source).isEmpty())
            assertTrue(reopened.readAttachments(source).isEmpty())
            assertEquals(ComposerQueue(), reopened.readQueue(source))
            assertNull(editor.queueDispatch(true, NativeSessionActivity.Idle))
        } finally {
            owner.appScope.cancel()
        }
    }

    private fun router(denied: SessionState? = null) =
        DirectorySessionRouter(
            state,
            archivedEntries = { emptyList() },
            forkLinks = { emptyList() },
            routinesSnapshots = { emptyMap() },
            isProfileActive = { true },
            canListSessions = { true },
            isSessionDenied = { it === denied },
            isPhysicalDenied = { _, _ -> false },
        )

    private val mark = ChatReadingPosition(listOf(ReadingMark(ReadingRow("user", 45L, null, 321L), null, 17, 43)), 7)

    @Test
    fun verifiedAliasMergeKeepsBothEditsAndOnlyTransfersAPositionOnTheSameTranscript() {
        old.storedSessionId = "tip"
        old.messages = listOf(ChatMsg("user", emptyList(), serverId = 45L))
        old.readingPosition = mark
        val before = old.historyEpoch
        val detached = mutableListOf<String>()
        val moved = router().mergeResolvedAliasShell(old, current) { detached += it.key }
        assertSame(current, moved.survivor)
        assertEquals(old.key, moved.removedDuplicateKey)
        assertTrue(moved.transferredComposer)
        assertEquals(listOf(old.key), detached)
        assertSame(current, state.current)
        assertFalse(old.key in state.sessions || old.key in state.order)
        assertTrue(old.historyEpoch > before)
        assertTrue(old.messages.isEmpty())
        assertEquals(mark, current.readingPosition)
        assertMerged()
        current.reloadDraftFromStore()
        assertMerged()
    }

    @Test
    fun anOlderPhysicalTranscriptCannotSupplyTheReadingPositionOfANewerOne() {
        old.readingPosition = mark
        val moved = router().mergeResolvedAliasShell(old, current)
        assertEquals(old.key, moved.removedDuplicateKey)
        assertNull(current.readingPosition)
        assertMerged()
    }

    @Test
    fun deniedTargetPendingSubmissionOrActiveTurnNeverDetachesEitherEditor() {
        fun blocked(check: DirectorySessionRouter) {
            val result = check.mergeResolvedAliasShell(old, current) { error("Detached despite unresolved ownership") }
            assertNull(result.removedDuplicateKey)
            assertFalse(result.transferredComposer)
            assertSeparate()
        }
        blocked(router(denied = current))
        old.nativePending = NativeCheckpoint("b".repeat(32), 9L, "pending", maybeAccepted = true)
        blocked(router())
        old.nativePending = null
        old.live = LiveTurn()
        blocked(router())
    }

    @Test
    fun unknownSourceArchiveAndExternalChannelCannotTurnIntoTheSameReadOnlyReason() {
        val check = router()
        state.directory = SessionDirectory()
        assertEquals(SessionWritePolicy.PendingSourceVerification, check.resolveWritePolicy(current))
        assertFalse(check.resolveWritePolicy(current).canWrite)
        state.directory = SessionDirectory(stored = listOf(entry))
        assertEquals(SessionWritePolicy.Writable, check.resolveWritePolicy(current))
        state.directory = SessionDirectory(stored = listOf(entry.copy(archived = true)))
        assertEquals(ReadOnlyReason.Archived, (check.resolveWritePolicy(current) as SessionWritePolicy.ReadOnly).reason)
        state.directory = SessionDirectory(stored = listOf(entry.copy(source = "telegram")))
        val channel = check.resolveWritePolicy(current) as SessionWritePolicy.ReadOnly
        assertEquals(ReadOnlyReason.ExternalChannel, channel.reason)
        assertEquals("Telegram", channel.channelLabel)
        assertNull(current.sourceChannel)
        assertSeparate()
    }

    @Test
    fun anArchiveProjectionCannotHideOneOfTwoUnmergedEditors() {
        val opened = mutableListOf<String>()
        val rows =
            sessionSidebarItems(
                state,
                onLocal = { opened += requireNotNull(state.sessions[it]?.sessionId) },
                onRemote = {},
                includeCached = true,
            )
        val remote = rows.single { it.directoryEntry != null }
        val archive = remote.copy(cloudArchived = true, directoryEntry = entry.copy(archived = true))
        val visible = mergeSidebarAllItems(rows, emptyList(), listOf(archive))
        visible.filter { it.hasLocalDraft }.forEach { it.onSelect() }
        assertEquals(listOf("root", "tip"), opened.sorted())
        assertSeparate()
    }

    @Test
    fun aReviewedIdleQueueDoesNotPauseItselfAgainBeforeDispatch() {
        current.sourceChannel = "desktop"
        assertTrue(current.saveComposer(held.copy(paused = false)))
        current.attachmentState = AttachmentState.Detached
        current.queueIdleConfirmed = true
        val candidate = requireNotNull(current.queueDispatch(true, NativeSessionActivity.Idle))
        assertEquals(held.entries.single(), candidate.head)
        assertFalse(candidate.verifyIdle)
        current.queueIdleConfirmed = false
        assertTrue(current.saveComposer(held))
        assertNull(current.queueDispatch(true, NativeSessionActivity.Idle))
    }

    @Test
    fun cachedParentCannotClaimTheChildWhenItWasMoreRecentlyActive() {
        val link = SessionForkLink(root, tip, "Parent", "Child")
        for (time in listOf(4L, 1L)) {
            val parent = DirectorySession(root, setOf(root, tip), "Parent", time, false, source = "desktop")
            val child = entry.copy(lastActiveAt = 2L)
            for (stored in listOf(listOf(parent, child), listOf(child, parent))) {
                state.directory = SessionDirectory(stored = stored)
                val rows = sessionSidebarItems(state, {}, {}, forkLinks = listOf(link), includeCached = true)
                val branch = rows.single { it.directoryEntry?.storedSessionId == tip }
                assertEquals(2, mergeSidebarAllItems(rows, emptyList(), emptyList()).size)
                assertTrue(branch.isFork)
                assertEquals(1, branch.forkDepth)
                assertEquals(setOf(tip), branch.sessionIds)
                assertEquals(setOf(root), rows.single { it.selected }.sessionIds)
                assertTrue(tip in rows.single { it.selected }.deletionReviewKeys())
                assertSeparate()
            }
        }
    }

    @Test
    fun serverOnlyForkDoesNotGiveTheParentItsStatusOrApprovalBadge() {
        val parent = DirectorySession(root, setOf(root, tip), "Parent", 4L, false, source = "desktop")
        for (branch in listOf(entry.copy(branchedFrom = "root"), entry.copy(forkAfterRowId = 4L))) {
            state.directory =
                SessionDirectory(stored = listOf(parent, branch), activities = mapOf(tip to NativeSessionActivity.Waiting))
            val rows = sessionSidebarItems(state, {}, {}, includeCached = true)
            val child = rows.single { it.directoryEntry?.storedSessionId == tip }
            val selected = rows.single { it.selected }
            assertEquals(SessionDisplayStatus.NeedsConfirmation, child.displayStatus)
            assertEquals(SessionDisplayStatus.Idle, selected.displayStatus)
            assertFalse(selected.matchesPendingApproval(setOf(tip)))
            assertFalse(child.matchesPendingApproval(setOf(root)))
            assertTrue(child.matchesPendingApproval(setOf(tip)))
            assertTrue(selected.matchesPendingApproval(setOf(root)))
            val sibling = SessionForkLink(root, profileSessionKey("alpha", "other"), "Parent", "Other")
            val projected = sessionSidebarItems(state, {}, {}, forkLinks = listOf(sibling), includeCached = true)
            assertTrue(projected.single { it.directoryEntry?.storedSessionId == tip }.isFork)
            assertSeparate()
        }
    }

    @Test
    fun aHiddenBotCannotReturnThroughLocalForkPlaceholders() {
        val denied = SessionForkLink(root, tip, "Parent", "Child")
        val allowed =
            SessionForkLink(profileSessionKey("beta", "root"), profileSessionKey("beta", "tip"), "Visible", "Branch")
        val opened = mutableListOf<String>()
        val visible =
            sessionSidebarItems(
                state,
                onLocal = { error("Hidden local editor") },
                onRemote = { opened += it.storedSessionId },
                forkLinks = listOf(denied, allowed),
                canDisplayProfile = { it == "beta" },
                includeCached = true,
            )
        assertEquals(listOf("Visible", "Branch"), visible.map { it.title })
        visible.forEach { it.onSelect() }
        assertEquals(listOf(allowed.parentSessionId, allowed.childSessionId), opened)
        assertSeparate()
    }

    @Test
    fun aForkSearchHitKeepsItsOwnRowTitleAndMenuTargetInEitherOrder() {
        val parent = DirectorySession(root, setOf(root, tip), "Parent", 4L, false, source = "desktop")
        val link = SessionForkLink(root, tip, "Parent", "Child")
        state.directory = SessionDirectory(stored = listOf(parent, entry))
        val rows = sessionSidebarItems(state, {}, {}, forkLinks = listOf(link), includeCached = true)
        val hits = listOf(parent, entry)
        val cached = hits.map { LocalSessionSearchHit(it, "found", 9L) }
        val cloud =
            hits.map {
                RemoteSessionSearchHit(it.storedSessionId.rawSessionId(), "root", "alpha", it.title, "found", "desktop")
            }
        for (visible in listOf(rows, rows.reversed())) {
            for (remote in listOf(true, false)) {
                val opened = mutableListOf<String>()
                val result =
                    mergeSidebarSearchResults(
                        visible = visible,
                        localHits = if (remote) emptyList() else cached,
                        remoteHits = if (remote) cloud else emptyList(),
                        terms = listOf("found"),
                        onRemoteHit = { opened += it.sessionId },
                        onLocalHit = { opened += it.entry.storedSessionId.rawSessionId() },
                    )
                assertEquals(2, result.size)
                for (target in hits) {
                    val row = result.single { it.item.title == target.title }.item
                    val id = target.storedSessionId.rawSessionId()
                    assertEquals("alpha" to id, resolveSidebarPhysicalSessionId(row))
                    assertEquals(target.storedSessionId, row.directoryEntry?.storedSessionId)
                    assertEquals(id == "tip", row.isFork)
                    row.onSelect()
                    assertEquals(id, opened.last())
                }
                assertSeparate()
            }
        }
    }

    @Test
    fun relatedActivityStillBlocksSingleAndBulkDeletionWithoutMislabelingTheOtherRow() {
        val parent = DirectorySession(root, setOf(root, tip), "Parent", 4L, false, source = "desktop")
        val items = listOf(parent, entry.copy(branchedFrom = "root"))
        for (busy in listOf(root, tip)) {
            for (activity in listOf(null, NativeSessionActivity.Waiting, NativeSessionActivity.Working)) {
                val activities = if (activity == null) emptyMap() else mapOf(busy to activity)
                state.directory = SessionDirectory(stored = items, activities = activities)
                val visible = sessionSidebarItems(state, {}, {}, includeCached = true)
                val rows = if (activity == null) applyPendingApprovalFlags(visible, setOf(busy)) else visible
                val other = rows.single { it.directoryEntry?.storedSessionId != busy }.copy(hasLocalDraft = false)
                assertFalse(other.hasPendingApproval)
                assertEquals(SessionDisplayStatus.Idle, other.displayStatus)
                assertFalse(assessSessionDelete(other, null).canDelete)
                assertFalse(assessBulkDeleteEligibility(other, null).selectable)
                assertTrue(selectAllBulkDeleteKeys(listOf(other)).isEmpty())
            }
        }
        assertSeparate()
    }

    @Test
    fun anOrdinaryCompressionChainStillSharesStatusSearchAndHistory() {
        state.directory =
            SessionDirectory(stored = listOf(entry), activities = mapOf(root to NativeSessionActivity.Working))
        val listed = sessionSidebarItems(state, {}, {}, includeCached = true).single { it.directoryEntry != null }
        assertFalse(listed.isFork)
        assertEquals(setOf(root, tip), listed.sessionIds)
        assertTrue(listed.matchesPendingApproval(setOf(root)))
        assertTrue(listed.matchesPendingApproval(setOf(tip)))
        assertEquals(SessionDisplayStatus.Thinking, listed.displayStatus)
        assertEquals("alpha" to "tip", resolveSidebarPhysicalSessionId(listed))
        val oldHit = RemoteSessionSearchHit("root", "root", "alpha", "Earlier", "found", "desktop")
        val older = mergeSidebarSearchResults(listOf(listed), emptyList(), listOf(oldHit), listOf("found")).single().item
        assertEquals(listed.key, older.key)
        assertNull(resolveSidebarPhysicalSessionId(older))
        assertSeparate()
    }

    @Test
    fun anArchivedBranchCannotCaptureOrHideTheActiveParentOrNarrowItsDeletionReview() {
        val segment = profileSessionKey("alpha", "deletion-only")
        val parent =
            DirectorySession(root, setOf(root, tip), "Parent", 20L, false, source = "desktop")
                .copy(deletionLineage = setOf(segment))
        val branch = entry.copy(archived = true, branchedFrom = "root")
        state.directory =
            SessionDirectory(stored = listOf(parent), activities = mapOf(tip to NativeSessionActivity.Waiting))
        val index = SessionIdentityIndex.from(state.directory, listOf(branch))
        val rows = sessionSidebarItems(state, {}, {}, includeCached = true, index = index)
        val active = rows.single { it.selected }
        assertEquals(setOf(root), active.sessionIds)
        assertEquals(SessionDisplayStatus.Idle, active.displayStatus)
        assertFalse(active.matchesPendingApproval(setOf(tip)))
        assertEquals(setOf(root, tip, segment), active.deletionReviewKeys())
        assertTrue(active.allowsSessionAccess("alpha") { bot, id -> bot == "alpha" && id == "tip" })
        assertFalse(active.allowsSessionAccess("alpha") { _, id -> id == "root" })
        assertFalse(active.allowsSessionAccess("beta") { _, _ -> false })
        assertTrue(active.allowsSessionAccess("alpha") { _, id -> id == "deletion-only" })
        val archived =
            active.copy(
                key = "session:$tip",
                selected = false,
                directoryEntry = branch,
                sessionIds = branch.routingKeys(index.forkChildKeys),
                localHistoryKey = tip,
                cloudArchived = true,
                isFork = true,
            )
        val all = mergeSidebarAllItems(rows, emptyList(), listOf(archived))
        assertEquals(2, all.size)
        assertSame(active, all.single { it.selected })
        assertTrue(all.single { it.isFork }.cloudArchived)
        assertSeparate()
    }

    @Test
    fun aMixedDraftIsLocalOnlyWhenBothDirectoryRowsReturn() {
        val parent = DirectorySession(root, setOf(root, tip), "Parent", 6L, false, source = "desktop")
        val child = entry.copy(branchedFrom = "root")
        state.directory = SessionDirectory(stored = listOf(parent, child))
        old.storedSessionId = "tip"
        old.sourceChannel = "desktop"
        val opened = mutableListOf<String>()
        val rows =
            sessionSidebarItems(
                state,
                { opened += it },
                { error("Draft must not open a cloud alias") },
                includeCached = true,
            )
        val all = mergeSidebarAllItems(rows, emptyList(), emptyList())
        assertEquals(3, all.size)
        val local = all.single { it.selected }
        assertEquals("local:${old.key}", local.key)
        assertTrue(local.hasLocalDraft)
        assertNull(resolveSidebarPhysicalSessionId(local))
        assertTrue(local.sessionIds.isEmpty())
        assertNull(ArchiveTarget.from(local))
        assertEquals(setOf(root, tip), local.accessReviewKeys())
        assertFalse(local.allowsSessionAccess("alpha") { _, id -> id == "tip" })
        assertFalse(local.matchesPendingApproval(setOf(tip)))
        assertFalse(local.matchesPendingApproval(setOf(root)))
        local.onSelect()
        assertEquals(listOf(old.key), opened)
        for (key in listOf("root", "tip")) {
            val filtered = sessionSidebarItems(state, {}, {}, includeCached = true, denied = { _, id -> id == key })
            assertFalse(filtered.any { it.key == local.key })
        }
        assertTrue(all.single { it.isFork }.hasLocalDraft)
        assertSeparate()
    }

    @Test
    fun aLocalSearchHitCanProveAForkBeforeItAppearsInTheDirectory() {
        val parent = DirectorySession(root, setOf(root), "Parent", 6L, false, source = "desktop")
        val child = entry.copy(branchedFrom = "root")
        state.directory = SessionDirectory(stored = listOf(parent))
        val shown = sessionSidebarItems(state, {}, {}).filter { it.directoryEntry != null }
        val hits = listOf(parent, child).map { LocalSessionSearchHit(it, "match", 14L) }
        val results = mergeSidebarSearchResults(shown, hits, emptyList(), listOf("match"))
        assertEquals(2, results.size)
        val branch = results.single { it.item.isFork }.item
        assertEquals("alpha" to "tip", resolveSidebarPhysicalSessionId(branch))
        assertEquals(setOf(tip), branch.sessionIds)
        assertTrue(root in branch.deletionReviewKeys())
        assertSeparate()
    }

    @Test
    fun aRemoteForkOutsideTheVisiblePageDoesNotReplaceItsParent() {
        val parent = DirectorySession(root, setOf(root, tip), "Parent", 6L, false, source = "desktop")
        state.directory = SessionDirectory(stored = listOf(parent))
        val visible = sessionSidebarItems(state, {}, {}).filter { it.directoryEntry != null }
        val a = RemoteSessionSearchHit("root", "root", "alpha", "Parent", "match", "desktop")
        val b = RemoteSessionSearchHit("tip", "root", "alpha", "Child", "match", "desktop")
        for (hits in listOf(listOf(a, b), listOf(b, a))) {
            val matches = mergeSidebarSearchResults(visible, emptyList(), hits, listOf("match"), forkChildKeys = setOf(tip))
            assertEquals(2, matches.size)
            val branch = matches.single { it.item.isFork }.item
            assertEquals("alpha" to "tip", resolveSidebarPhysicalSessionId(branch))
            assertEquals(setOf(tip), branch.sessionIds)
            assertTrue(root in branch.deletionReviewKeys())
        }
        assertSeparate()
    }

    @Test
    fun normalizedRowsKeepReviewAliasesOutOfBothDirectionsOfApprovalRouting() {
        val parent = DirectorySession(root, setOf(root, tip), "Parent", 4L, false, source = "desktop")
        val link = SessionForkLink(root, tip, parent.title, entry.title)
        state.directory = SessionDirectory(stored = listOf(entry, parent))
        val rows = sessionSidebarItems(state, {}, {}, forkLinks = listOf(link))
        for ((self, other) in listOf(root to tip, tip to root)) {
            val row = rows.single { it.directoryEntry?.storedSessionId == self }
            assertEquals(self, row.directoryEntry?.lineageRootId)
            assertEquals(setOf(self), row.sessionIds)
            assertEquals(setOf(other), row.deletionAliases)
            assertEquals(setOf(self), row.accessReviewKeys())
            assertTrue(row.matchesPendingApproval(setOf(self)))
            assertFalse(row.matchesPendingApproval(setOf(other)))
            val guarded = row.withActivityGuards(setOf(other))
            assertFalse(guarded.hasPendingApproval)
            assertEquals(R.string.parity_delete_blocked_related, guarded.deletionBlockedReasonRes)
            assertEquals(setOf(root, tip), guarded.deletionReviewKeys())
            assertTrue(guarded.allowsSessionAccess("alpha") { _, id -> id == other.rawSessionId() })
            assertFalse(guarded.allowsSessionAccess("alpha") { _, id -> id == self.rawSessionId() })
            assertEquals(self.rawSessionId(), ArchiveTarget.from(row)?.id)
            val foreign = row.copy(reviewAliases = setOf(profileSessionKey("beta", other.rawSessionId())))
            assertNull(ArchiveTarget.from(foreign))
            assertFalse(foreign.allowsSessionAccess("alpha") { _, _ -> false })
        }
        assertSeparate()
    }

    @Test
    fun localAndUnnormalizedApprovalRowsKeepTheirPhysicalOwnerDuringDisplay() {
        val childKeys = setOf(tip)
        val local =
            SessionSidebarItem(
                key = "local:${current.key}",
                title = "Child",
                status = null,
                selected = false,
                lastActiveAt = 5L,
                onSelect = {},
                localHistoryKey = tip,
                sessionIds = setOf(root, tip),
            )
        val remote =
            local.copy(
                key = "session:$tip",
                directoryEntry = entry,
                localHistoryKey = null,
            )
        val legacy = remote.copy(directoryEntry = entry.copy(sessionId = root, storedSessionId = tip))
        for (row in listOf(local, remote, legacy, remote.copy(sessionIds = setOf(tip)))) {
            val plain = SidebarRow(row.key, row.title, null)
            val pending = applyPendingApprovalFlags(listOf(row), setOf(root), childKeys).single()
            assertFalse(pending.hasPendingApproval)
            assertNull(resolveSidebarRowDisplayStatus(plain, pending, setOf(root), childKeys))
            assertEquals(
                SessionDisplayStatus.NeedsConfirmation.label,
                resolveSidebarRowDisplayStatus(plain, row, childKeys, childKeys),
            )
        }
        assertTrue(local.matchesPendingApproval(setOf(current.key), childKeys))
        assertFalse(local.copy(isQuarantined = true).matchesPendingApproval(setOf(current.key), childKeys))
        assertTrue(remote.matchesPendingApproval(setOf(root)))
    }

    @Test
    fun quarantineKeepsApprovalsLocalAfterARefreshOmitsTheForkLink() {
        val compressed = SessionIdentityIndex.from(SessionDirectory(stored = listOf(entry)))
        val verified = SessionIdentityIndex.from(SessionDirectory(stored = listOf(entry.copy(branchedFrom = "root"))))
        old.storedSessionId = "tip"
        assertEquals(setOf(old.key, root, tip), old.pendingApprovalKeys(compressed))
        assertEquals(setOf(old.key), old.pendingApprovalKeys(verified))
        old.applyQuarantinedWritePolicy()
        assertEquals(setOf(old.key), old.pendingApprovalKeys(compressed))
        assertEquals(setOf(current.key, tip), current.pendingApprovalKeys(verified))
    }

    @Test
    fun aLocalSearchResultUsesTheLinkedChildEvenWhenOnlyItsParentIsVisible() {
        val child = entry.copy(sessionId = root, storedSessionId = tip, title = "Child")
        val link = SessionForkLink(root, tip, "Parent", "Child")
        val parent = DirectorySession(root, setOf(root), "Parent", 30L, false, source = "desktop")
        state.directory = SessionDirectory(stored = listOf(parent))
        val index = SessionIdentityIndex.from(state.directory, forkLinks = listOf(link))
        val visible =
            sessionSidebarItems(state, {}, {}, index = index)
                .filter { it.directoryEntry?.storedSessionId == root }
        assertEquals(1, visible.size)
        val hit = LocalSessionSearchHit(child, "Text match", 42L)
        var clicked: LocalSessionSearchHit? = null
        val match =
            mergeSidebarSearchResults(
                visible = visible,
                localHits = listOf(hit),
                remoteHits = emptyList(),
                terms = listOf("match"),
                forkIndex = index,
                onLocalHit = { clicked = it },
            ).single().item
        assertEquals("Child", match.title)
        assertEquals("alpha" to "tip", resolveSidebarPhysicalSessionId(match))
        assertEquals(setOf(tip), match.sessionIds)
        assertFalse(match.matchesPendingApproval(setOf(root)))
        assertTrue(root in match.deletionReviewKeys())
        assertTrue(match.allowsSessionAccess("alpha") { _, id -> id == "root" })
        assertFalse(match.allowsSessionAccess("alpha") { _, id -> id == "tip" })
        match.onSelect()
        assertEquals(hit, clicked)
        assertEquals(tip, index.normalizedForRouting(requireNotNull(clicked).entry).sessionId)
        assertSeparate()
    }

    @Test
    fun permissionReviewKeepsUnresolvedAndForeignAliasesButSeparatesConfirmedBranches() {
        val alias = profileSessionKey("alpha", "older")
        val foreign = profileSessionKey("beta", "tip")
        val parent = DirectorySession(root, setOf(root, tip, alias), "Parent", 4L, false)
        val child = entry.copy(sessionId = root, aliases = setOf(root, tip, alias), branchedFrom = "root")
        val link = SessionForkLink(root, tip, "Parent", "Child")
        state.directory = SessionDirectory(stored = listOf(parent, child))
        val index = SessionIdentityIndex.from(state.directory, forkLinks = listOf(link))
        for ((row, self, other) in listOf(Triple(parent, root, tip), Triple(child, tip, root))) {
            val routed = index.normalizedForRouting(row)
            assertEquals(setOf(self, alias), row.branchAccessKeys(routed, index.forkChildKeys))
            val mixed = row.copy(aliases = row.aliases + foreign)
            assertTrue(foreign in mixed.branchAccessKeys(index.normalizedForRouting(mixed), index.forkChildKeys))
            val shown = sessionSidebarItems(state, {}, {}, index = index).single { it.directoryEntry?.storedSessionId == self }
            assertEquals(setOf(self, alias), shown.accessReviewKeys())
            assertTrue(shown.allowsSessionAccess("alpha") { _, id -> id == other.rawSessionId() })
            assertFalse(shown.allowsSessionAccess("alpha") { _, id -> id == "older" })
            assertEquals(setOf(root, tip, alias), shown.deletionReviewKeys())
        }
        val ordinary = entry.copy(aliases = entry.aliases + alias)
        assertEquals(setOf(root, tip, alias), ordinary.branchAccessKeys(ordinary, emptySet()))
        assertSeparate()
    }
}
