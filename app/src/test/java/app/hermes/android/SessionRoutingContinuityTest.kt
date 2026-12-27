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
}
