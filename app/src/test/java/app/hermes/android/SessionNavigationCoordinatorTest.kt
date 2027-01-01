package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionNavigationCoordinatorTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = TestScope(dispatcher)
    private var acceptDraftCommits = true
    private val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs { acceptDraftCommits }
    private val drafts = ComposerDraftStore(prefs)
    private lateinit var state: ChatState
    private lateinit var access: FakeAccess
    private lateinit var persistence: FakePersistence
    private lateinit var groups: FakeGroups
    private lateinit var reading: FakeReading
    private lateinit var sync: FakeSync
    private lateinit var destination: FakeDestination
    private lateinit var router: DirectorySessionRouter
    private lateinit var coordinator: SessionNavigationCoordinator
    private val events = mutableListOf<String>()
    private var now = 1_000L
    private var archivedEntries: List<DirectorySession> = emptyList()
    private var routineSnapshots = emptyMap<String, RoutinesInboxSnapshot>()
    private var forkLinks: List<SessionForkLink> = emptyList()
    private val activeProfiles = mutableSetOf<String?>()

    private inner class FakeAccess : SessionNavigationAccess {
        var nextRouteValue: String? = "alpha"
        var startableProfiles = mutableSetOf<String?>("alpha", "beta")
        var displayableProfiles = mutableSetOf<String?>("alpha", "beta")
        var listableProfiles = mutableSetOf<String?>("alpha", "beta")
        var deniedSessions = mutableSetOf<SessionState>()
        var physicalDenied = mutableSetOf<Pair<String?, String?>>()
        var forkBoundarySessions = mutableSetOf<SessionState>()

        override fun nextRoute(): String? = nextRouteValue

        override fun canStartChat(profile: String?): Boolean = profile in startableProfiles

        override fun canDisplayProfile(profile: String?): Boolean = profile in displayableProfiles

        override fun canListSessions(profile: String?): Boolean = profile in listableProfiles

        override fun isSessionDenied(session: SessionState): Boolean = session in deniedSessions

        override fun isPhysicalDenied(
            profile: String?,
            sessionId: String?,
        ): Boolean = (profile to sessionId) in physicalDenied

        override fun crossesForkBoundary(session: SessionState): Boolean = session in forkBoundarySessions
    }

    private inner class FakePersistence : SessionNavigationPersistence {
        var persistResult = true
        var persistCalls = 0
        val quarantined = mutableListOf<SessionState>()

        override fun persist(): Boolean {
            persistCalls++
            events += "persist"
            return persistResult
        }

        override fun quarantineForkSession(session: SessionState) {
            quarantined += session
            session.applyQuarantinedWritePolicy()
            events += "quarantine:${session.key}"
        }
    }

    private inner class FakeGroups : SessionNavigationGroups {
        val rooms = LinkedHashMap<String, HostedGroupRoom>()

        override fun bind(
            draftKey: String,
            room: HostedGroupRoom,
        ) {
            rooms[draftKey] = room
            events += "bindGroup:$draftKey"
        }

        override fun roomForDraft(draftKey: String): HostedGroupRoom? = rooms[draftKey]
    }

    private inner class FakeReading : SessionNavigationReading {
        val hydrated = mutableListOf<Pair<SessionState, Boolean>>()
        val touched = mutableListOf<SessionState>()
        val saved = mutableListOf<SessionState>()
        val entered = mutableListOf<ConversationReads.Entry>()
        var onTouch: ((SessionState) -> Unit)? = null

        override fun hydrate(
            session: SessionState,
            touch: Boolean,
        ) {
            hydrated += session to touch
            events += "hydrate:${session.key}:$touch"
        }

        override fun touch(session: SessionState) {
            touched += session
            events += "touch:${session.key}"
            onTouch?.invoke(session)
        }

        override fun saveNow(session: SessionState) {
            saved += session
            events += "save:${session.key}"
        }

        override fun enteringRead(entry: ConversationReads.Entry) {
            entered += entry
            events += "entering:${entry.target.key}"
        }
    }

    private inner class FakeSync : SessionNavigationSync {
        val historyRequests = mutableListOf<SessionState>()
        val watched = mutableListOf<SessionState>()
        val observed = mutableListOf<SessionState>()
        val reconcileCalls = mutableListOf<Triple<SessionState, String, Int>>()
        var lastReconcileCurrent: (() -> Boolean)? = null
        var reconcileOutcome: ObservationReconcileOutcome = ObservationReconcileOutcome.Unconfirmed

        override fun requestHistory(session: SessionState) {
            historyRequests += session
            events += "history:${session.key}"
        }

        override fun watchSubagents(session: SessionState) {
            watched += session
            events += "watch:${session.key}"
        }

        override fun observeDirectorySession(session: SessionState) {
            observed += session
            events += "observe:${session.key}"
        }

        override suspend fun reconcileObservedCheckpoint(
            session: SessionState,
            profile: String,
            authGen: Int,
            current: () -> Boolean,
        ): ObservationReconcileOutcome {
            reconcileCalls += Triple(session, profile, authGen)
            lastReconcileCurrent = current
            events += "reconcile:${session.key}"
            return reconcileOutcome
        }
    }

    private inner class FakeDestination : SessionNavigationDestination {
        val selectedProfiles = mutableListOf<String>()
        val nextProfiles = mutableListOf<String?>()
        val requestedLocations = mutableListOf<TimelineLocation?>()
        val botReturns = mutableListOf<HermesWorkspace.Settings?>()
        var revealCalls = 0

        override fun selectBotProfile(profile: String) {
            selectedProfiles += profile
            events += "selectBot:$profile"
        }

        override fun setNextProfile(profile: String?) {
            nextProfiles += profile
            events += "setNext:$profile"
        }

        override fun setRequestedLocation(location: TimelineLocation?) {
            requestedLocations += location
            events += "setLocation:${location?.rowId}"
        }

        override fun setBotReturn(returnTo: HermesWorkspace.Settings?) {
            botReturns += returnTo
            events += "setReturn:${returnTo?.profile}"
        }

        override fun revealDestinationChat() {
            revealCalls++
            events += "reveal"
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        state =
            ChatState(drafts).apply {
                logged = true
                authGeneration = 7
            }
        access = FakeAccess()
        persistence = FakePersistence()
        groups = FakeGroups()
        reading = FakeReading()
        sync = FakeSync()
        destination = FakeDestination()
        router =
            DirectorySessionRouter(
                state = state,
                archivedEntries = { archivedEntries },
                forkLinks = { forkLinks },
                routinesSnapshots = { routineSnapshots },
                isProfileActive = { it in activeProfiles },
                canListSessions = access::canListSessions,
                isSessionDenied = access::isSessionDenied,
                isPhysicalDenied = access::isPhysicalDenied,
                onForkQuarantined = { persistence.persist() },
            )
        coordinator =
            SessionNavigationCoordinator(
                state = state,
                scope = scope,
                directoryRouter = router,
                access = access,
                persistence = persistence,
                groups = groups,
                reading = reading,
                sync = sync,
                destination = destination,
                nowMs = { now },
            )
    }

    @After
    fun tearDown() {
        state.appScope.cancel()
        scope.cancel()
        Dispatchers.resetMain()
    }

    private fun sampleRoom(
        profile: String = "alpha",
        id: String = "room-1",
    ): HostedGroupRoom =
        HostedGroupRoom(
            profile = profile,
            id = id,
            name = "Design",
            members = listOf(HostedGroupMember(profile = profile)),
            created = true,
            updatedAt = 10L,
        )

    private fun directoryEntry(
        rawId: String,
        profile: String = "alpha",
        storedId: String = rawId,
        source: String = "cli",
        archived: Boolean = false,
        title: String = "Session $rawId",
        lastActiveAt: Long = 100L,
        branchedFrom: String? = null,
    ): DirectorySession {
        val qId = profileSessionKey(profile, rawId)
        val qStored = profileSessionKey(profile, storedId)
        return DirectorySession(
            sessionId = qId,
            aliases = setOf(qId, qStored),
            title = title,
            startedAt = 10L,
            running = false,
            lastActiveAt = lastActiveAt,
            storedSessionId = qStored,
            lineageRootId = qStored,
            archived = archived,
            source = source,
            branchedFrom = branchedFrom,
        )
    }

    @Test
    fun newChatPreservesExistingSessionDraftAndRespectsGroupComposerBinding() {
        val existing = state.trackSession("s1", "alpha")
        assertTrue(existing.saveComposer(ComposerQueue(), "keep me", emptyList()))
        state.currentKey = existing.key

        coordinator.newChat()

        assertSame(state.composer, state.current)
        assertEquals("alpha", state.current.botProfile)
        assertEquals("keep me", existing.input)
        assertEquals(1, persistence.persistCalls)

        val room = sampleRoom()
        groups.rooms[state.composer.composerSlot] = room
        assertTrue(state.composer.saveComposer(ComposerQueue(), "group draft", emptyList()))
        access.nextRouteValue = "beta"

        coordinator.newChat()

        assertEquals("beta", state.current.botProfile)
        assertEquals("", state.current.input)
        assertEquals("group draft", drafts.read(newComposerSlot("alpha")))
        assertEquals(2, persistence.persistCalls)

        val unboundPrefs = ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
        val unboundState =
            ChatState(unboundPrefs).apply {
                logged = true
                authGeneration = 7
            }
        val unboundGroups = FakeGroups()
        unboundGroups.rooms[unboundState.composer.composerSlot] = room
        assertTrue(unboundState.composer.saveComposer(ComposerQueue(), "keep unbound", emptyList()))
        val unboundRouter =
            DirectorySessionRouter(
                state = unboundState,
                archivedEntries = { emptyList() },
                forkLinks = { emptyList() },
                routinesSnapshots = { emptyMap() },
                isProfileActive = { false },
                canListSessions = access::canListSessions,
                isSessionDenied = access::isSessionDenied,
                isPhysicalDenied = access::isPhysicalDenied,
            )
        val unboundCoordinator =
            SessionNavigationCoordinator(
                state = unboundState,
                scope = scope,
                directoryRouter = unboundRouter,
                access = FakeAccess().apply { nextRouteValue = "beta" },
                persistence = persistence,
                groups = unboundGroups,
                reading = reading,
                sync = sync,
                destination = destination,
                nowMs = { now },
            )
        unboundCoordinator.newChat()
        assertEquals("beta", unboundState.current.botProfile)
        assertNull(unboundPrefs.initialProfile)
        assertEquals("keep unbound", unboundPrefs.read("new"))
        unboundState.appScope.cancel()
    }

    @Test
    fun openBotDraftRefusesInvalidAuthBlankAndUnavailableTargetsThenOpensValidDraft() {
        state.logged = false
        assertFalse(coordinator.openBotDraft("beta", expectedAuth = 7))
        assertEquals(0, persistence.persistCalls)

        state.logged = true
        assertFalse(coordinator.openBotDraft("beta", expectedAuth = 6))
        assertEquals(0, persistence.persistCalls)

        assertFalse(coordinator.openBotDraft("   ", expectedAuth = 7))
        assertEquals("此 Bot 暂时不可对话，请刷新名单", state.hint)
        assertEquals(0, destination.revealCalls)

        state.hint = null
        access.startableProfiles.remove("gamma")
        assertFalse(coordinator.openBotDraft("gamma", expectedAuth = 7))
        assertEquals("此 Bot 暂时不可对话，请刷新名单", state.hint)
        assertEquals(0, persistence.persistCalls)

        events.clear()
        val returnTarget = HermesWorkspace.Settings("alpha")
        assertTrue(coordinator.openBotDraft("beta", expectedAuth = 7, returnTo = returnTarget))
        assertEquals("beta", state.current.botProfile)
        assertEquals(
            listOf("selectBot:beta", "setNext:beta", "persist", "reveal", "setReturn:alpha"),
            events,
        )
        assertEquals(listOf(returnTarget), destination.botReturns)
    }

    @Test
    fun groupDraftPromotionSelectAndOpenRefuseBlankKeys() {
        val room = sampleRoom()
        val blankTarget = SessionState("")
        assertFalse(coordinator.selectGroup(blankTarget))
        assertEquals(0, persistence.persistCalls)

        state.composer.botProfile = "alpha"
        assertTrue(state.composer.saveComposer(ComposerQueue(), "hello room", emptyList()))
        groups.rooms[state.composer.composerSlot] = room

        assertTrue(coordinator.openGroup(room))
        assertEquals(room.key, state.current.hostedRoomKey)
        assertEquals("hello room", state.current.input)
        assertSame(state.current, groups.rooms[room.key]?.let { coordinator.draftForGroup(it) })
        assertEquals(1, persistence.persistCalls)
    }

    @Test
    fun switchToPreservesDraftsAndPendingDraftTableWithoutClearingLeavingSlot() {
        val first = state.trackSession("s1", "alpha")
        val second = state.trackSession("s2", "alpha")
        assertTrue(first.saveComposer(ComposerQueue(), "draft one", emptyList()))
        assertTrue(second.saveComposer(ComposerQueue(), "draft two", emptyList()))
        val pendingSlot = "00000000-0000-4000-8000-000000000001"
        val pendingRaw =
            encodeDraftTable(
                listOf(
                    PendingDraft(
                        text = "unacked prompt",
                        createKey = pendingSlot,
                        updatedAt = 1_000L,
                        slot = pendingSlot,
                        native = true,
                        botProfile = "alpha",
                    ),
                ),
            ).toString()
        prefs.edit().putString(KEY_DRAFT, pendingRaw).commit()
        state.currentKey = first.key

        assertFalse(coordinator.switchTo("   "))
        assertFalse(coordinator.switchTo("missing"))
        assertEquals(first.key, state.currentKey)
        assertEquals(pendingRaw, prefs.getString(KEY_DRAFT, null))
        assertEquals(0, persistence.persistCalls)

        assertTrue(coordinator.switchTo(first.key))
        assertEquals(0, persistence.persistCalls)
        assertTrue(reading.saved.isEmpty())
        assertEquals(pendingRaw, prefs.getString(KEY_DRAFT, null))

        now = 42_000L
        events.clear()
        assertTrue(coordinator.switchTo(second.key))

        assertEquals(second.key, state.currentKey)
        assertEquals(42_000L, second.updatedAt)
        assertEquals("draft one", first.input)
        assertEquals("draft two", second.input)
        assertEquals(pendingRaw, prefs.getString(KEY_DRAFT, null))
        assertEquals(
            listOf(
                "save:${first.key}",
                "touch:${second.key}",
                "watch:${second.key}",
                "persist",
            ),
            events,
        )

        state.currentKey = state.composer.key
        events.clear()
        assertTrue(coordinator.switchTo(first.key))
        assertTrue(events.none { it.startsWith("save:") })
        assertTrue(events.none { it.startsWith("clearDraft:") })
        assertEquals(pendingRaw, prefs.getString(KEY_DRAFT, null))
    }

    @Test
    fun directorySessionHydratesWithoutTouchAndQuarantinesForkBoundary() {
        val normalEntry = directoryEntry("d1", title = "Normal", source = "desktop")
        state.directory = SessionDirectory(stored = listOf(normalEntry))

        val normal = coordinator.directorySession(normalEntry)
        assertEquals("Normal", normal.title)
        assertEquals(SessionWritePolicy.Writable, normal.writePolicy)
        assertEquals(listOf(normal to false), reading.hydrated)

        val parentEntry = directoryEntry("parent", source = "desktop")
        val childEntry =
            directoryEntry(
                "child",
                source = "desktop",
                branchedFrom = profileSessionKey("alpha", "parent"),
            )
        state.directory = SessionDirectory(stored = listOf(parentEntry, childEntry))
        forkLinks =
            listOf(
                SessionForkLink(
                    parentSessionId = profileSessionKey("alpha", "parent"),
                    childSessionId = profileSessionKey("alpha", "child"),
                    parentTitle = "Parent",
                    childTitle = "Child",
                ),
            )
        val preQuarantined = state.trackSession("child", "alpha").apply { forkQuarantined = true }

        val quarantined = coordinator.directorySession(childEntry)
        assertSame(preQuarantined, quarantined)
        assertTrue(quarantined.forkQuarantined)
        assertEquals(SessionWritePolicy.PendingSourceVerification, quarantined.writePolicy)
        assertTrue(quarantined in persistence.quarantined)
    }

    @Test
    fun selectDirectorySessionRespectsArchivedReadOnlyAndReconcileGuards() {
        val archived = directoryEntry("arch", source = "desktop", archived = true)
        state.directory = SessionDirectory(stored = listOf(archived))

        assertTrue(coordinator.selectDirectorySession(archived))
        assertTrue(state.current.archivedKnown)
        assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived), state.current.writePolicy)
        assertTrue(sync.observed.isEmpty())
        assertEquals(listOf(state.current), sync.historyRequests)

        val activeEntry = directoryEntry("live1", source = "desktop")
        activeProfiles += "alpha"
        state.directory =
            SessionDirectory(
                stored = listOf(archived, activeEntry),
                activities = mapOf(profileSessionKey("alpha", "live1") to NativeSessionActivity.Working),
            )
        assertTrue(coordinator.selectDirectorySession(activeEntry))
        assertEquals(listOf(state.current), sync.observed)

        val observedEntry = directoryEntry("obs1", source = "desktop")
        val obsSession = state.trackSession("obs1", "alpha")
        obsSession.observedNative = NativeCheckpoint(admissionId = "adm-1")
        state.directory = SessionDirectory(stored = listOf(observedEntry))
        assertTrue(coordinator.selectDirectorySession(observedEntry))
        assertEquals(1, sync.reconcileCalls.size)
        val currentCheck = requireNotNull(sync.lastReconcileCurrent)
        assertTrue(currentCheck())

        access.forkBoundarySessions += obsSession
        assertFalse(currentCheck())
        access.forkBoundarySessions.clear()
        obsSession.forkQuarantined = true
        assertFalse(currentCheck())

        sync.observed.clear()
        sync.reconcileCalls.clear()
        activeProfiles += "alpha"
        state.directory =
            SessionDirectory(
                stored = listOf(observedEntry),
                activities = mapOf(profileSessionKey("alpha", "obs1") to NativeSessionActivity.Working),
            )
        assertTrue(coordinator.selectDirectorySession(observedEntry))
        assertTrue(sync.observed.isEmpty())
        assertTrue(sync.reconcileCalls.isEmpty())
        assertEquals(SessionWritePolicy.PendingSourceVerification, obsSession.writePolicy)
    }

    @Test
    fun openWorkspaceSessionRefusesInvalidDeniedAndUnwritableDraftTargets() {
        val extEntry = directoryEntry("ext1", source = "telegram")
        val writableEntry = directoryEntry("w1", source = "desktop")
        state.directory = SessionDirectory(stored = listOf(extEntry, writableEntry))

        assertFalse(coordinator.openWorkspaceSession("", profile = "alpha"))
        assertFalse(coordinator.openWorkspaceSession("   ", profile = "alpha"))
        assertFalse(coordinator.openWorkspaceSession(profileSessionKey("alpha", "w1"), profile = "alpha"))
        access.physicalDenied += "alpha" to "w1"
        assertFalse(coordinator.openWorkspaceSession("w1", profile = "alpha"))
        access.physicalDenied.clear()

        assertFalse(
            coordinator.openWorkspaceSession("w1", profile = "alpha", beforeOpen = { _, _ -> false }),
        )
        assertTrue(state.sessions.values.none { it.sessionId == "w1" })

        assertFalse(coordinator.openWorkspaceSession("ext1", profile = "alpha", draft = "blocked"))
        assertEquals(0, destination.revealCalls)
        assertTrue(destination.requestedLocations.isEmpty())

        val stale =
            state.trackSession("stale1", "alpha").apply {
                stale = true
                sourceChannel = "desktop"
            }
        assertFalse(coordinator.openWorkspaceSession("stale1", profile = "alpha", draft = "nope"))
        assertTrue(stale.input.isEmpty())

        assertTrue(
            coordinator.openWorkspaceSession(
                id = "w1",
                rowId = 12L,
                profile = "alpha",
                draft = "queued note",
                revealChat = false,
            ),
        )
        assertEquals("queued note", state.current.input)
        assertEquals(12L, destination.requestedLocations.single()?.rowId)
        assertEquals(0, destination.revealCalls)

        val unlisted =
            state.trackSession("u1", "alpha").apply {
                sourceChannel = "desktop"
                observedNative = NativeCheckpoint(admissionId = "adm-u1")
            }
        assertTrue(coordinator.openWorkspaceSession("u1", profile = "alpha", rowId = null, revealChat = true))
        assertTrue(reading.hydrated.any { it.first === unlisted && it.second })
        assertEquals(1, destination.revealCalls)
        val unlistedGuard = requireNotNull(sync.lastReconcileCurrent)
        assertTrue(unlistedGuard())
        unlisted.forkQuarantined = true
        assertTrue(unlistedGuard())
        state.authGeneration++
        assertFalse(unlistedGuard())

        val evictedEntry = directoryEntry("evict1", source = "desktop")
        state.directory = SessionDirectory(stored = listOf(extEntry, writableEntry, evictedEntry))
        sync.historyRequests.clear()
        destination.requestedLocations.clear()
        destination.revealCalls = 0
        reading.onTouch = { session ->
            if (session.sessionId == "evict1") {
                state.sessions.remove(session.key)
            }
        }
        assertFalse(coordinator.openWorkspaceSession("evict1", rowId = 9L, profile = "alpha", revealChat = true))
        reading.onTouch = null
        assertTrue(sync.historyRequests.isEmpty())
        assertTrue(destination.requestedLocations.isEmpty())
        assertEquals(0, destination.revealCalls)
    }

    private fun routineTarget(): SessionState {
        val item = RoutinesInboxItem("cron", "alpha", "job", "Daily", 2L, "ok", unread = false, running = false)
        routineSnapshots = mapOf("alpha" to RoutinesInboxSnapshot(supported = true, items = listOf(item)))
        state.directory = SessionDirectory(stored = listOf(directoryEntry("cron", source = "cron")))
        return state.trackSession("cron", "alpha")
    }

    private fun syncedRoutineTarget(): SessionState {
        val target = routineTarget()
        router.syncDirectoryWritePolicies(state.directory.sessions())
        assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel, "Cron"), target.writePolicy)
        assertFalse(target.routineContinuationUnlocked)
        return target
    }

    @Test
    fun finishedRoutineAlreadyOpenedForReadingCanReceiveItsDraft() {
        val target = routineTarget()
        assertTrue(coordinator.selectDirectorySession(state.directory.sessions().single()))
        assertSame(target, state.current)
        assertTrue(target.directoryViewOnly)
        assertTrue(coordinator.continueRoutineInChat("alpha", "cron", "reply") { true })
        assertFalse(target.directoryViewOnly)
        assertEquals("reply", drafts.read(target.composerSlot))
        assertTrue(target.routineContinuationUnlocked)
        assertTrue(sync.observed.isEmpty())
    }

    @Test
    fun syncThenRejectedDraftDoesNotUnlockTheReportUntilTheRetryIsSaved() {
        val original = state.current
        val target = syncedRoutineTarget()
        val old = target.writePolicy
        assertTrue(target.saveComposer(ComposerQueue(), "before"))
        acceptDraftCommits = false
        assertFalse(coordinator.continueRoutineInChat("alpha", "cron", "reply") { true })
        assertSame(original, state.current)
        assertEquals(old, target.writePolicy)
        assertFalse(target.routineContinuationUnlocked)
        assertEquals("before", drafts.read(target.composerSlot))
        acceptDraftCommits = true
        assertTrue(coordinator.continueRoutineInChat("alpha", "cron", "reply") { true })
        router.syncDirectoryWritePolicies(state.directory.sessions())
        assertSame(target, state.current)
        assertEquals("before\n\nreply", drafts.read(target.composerSlot))
        assertTrue(target.writePolicy.canWrite)
        assertTrue(target.routineContinuationUnlocked)
    }

    @Test
    fun aRestoredCronReportCanResumeFromItsVerifiedInboxBeforeDirectoryRefresh() {
        val target = syncedRoutineTarget()
        state.directory = SessionDirectory()
        assertTrue(coordinator.continueRoutineInChat("alpha", "cron", "reply") { true })
        assertSame(target, state.current)
        assertFalse(target.directoryViewOnly)
        assertEquals("reply", target.input)
        assertEquals("reply", drafts.read(target.composerSlot))
    }

    @Test
    fun aVerifiedReportCanOpenAFreshDraftWhenTheDirectoryHasNotLoaded() {
        val unused = routineTarget()
        state.sessions.remove(unused.key)
        state.directory = SessionDirectory()
        val original = state.current
        routineSnapshots = emptyMap()
        assertFalse(coordinator.continueRoutineInChat("alpha", "cron", "reply") { true })
        assertSame(original, state.current)
        assertFalse(state.sessions.values.any { it.sessionId == "cron" })
        val verified = routineTarget()
        state.sessions.remove(verified.key)
        state.directory = SessionDirectory()
        assertTrue(coordinator.continueRoutineInChat("alpha", "cron", "reply") { true })
        assertEquals("cron", state.current.sessionId)
        assertEquals("alpha", state.current.botProfile)
        assertEquals("reply", state.current.input)
        assertFalse(state.current.directoryViewOnly)
    }

    @Test
    fun cronReadOnlyExceptionNeverOverridesAnEditorOwnerChannelOrAuthorizationChange() {
        val original = state.current
        val target = syncedRoutineTarget()
        val old = target.writePolicy
        val item = routineSnapshots.getValue("alpha").items.single()

        fun rejected() {
            assertFalse(coordinator.continueRoutineInChat("alpha", "cron", "reply") { true })
            assertSame(original, state.current)
            assertFalse(target.routineContinuationUnlocked)
            assertEquals(old, target.writePolicy)
            assertEquals("", drafts.read(target.composerSlot))
        }
        target.receiptEditorKey = "other-editor"
        rejected()
        target.receiptEditorKey = null
        target.sourceChannel = "telegram"
        rejected()
        target.sourceChannel = "cron"
        val active = routineSnapshots
        for (changed in listOf(item.copy(running = true), item.copy(profile = "other"), item.copy(sessionId = "different"))) {
            routineSnapshots = mapOf("alpha" to RoutinesInboxSnapshot(supported = true, items = listOf(changed)))
            rejected()
        }
        routineSnapshots = active
        reading.onTouch = { state.authGeneration++ }
        rejected()
        reading.onTouch = { access.physicalDenied.add("alpha" to "cron") }
        rejected()
    }

    @Test
    fun routineNeverPromotesAReadOnlyOrUnverifiedTargetOrLeavesTheOriginalChat() {
        val original = state.current
        val target = routineTarget()
        assertTrue(target.saveComposer(ComposerQueue(), "base"))

        fun rejected() {
            assertFalse(coordinator.continueRoutineInChat("alpha", "cron", "reply") { true })
            assertSame(original, state.current)
            assertFalse(target.routineContinuationUnlocked)
            assertEquals("base", target.input)
            assertEquals("base", drafts.read(target.composerSlot))
            assertEquals(0, destination.revealCalls)
            assertTrue(sync.historyRequests.isEmpty())
        }
        target.writePolicy = SessionWritePolicy.PendingSourceVerification
        rejected()
        target.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
        rejected()
        target.writePolicy = SessionWritePolicy.Writable
        target.archivedKnown = true
        rejected()
        target.archivedKnown = false
        for (entry in listOf(
            directoryEntry("cron", source = ""),
            directoryEntry("cron", source = "telegram"),
            directoryEntry("cron", source = "cron", archived = true),
        )) {
            state.directory = SessionDirectory(stored = listOf(entry))
            rejected()
        }
        state.directory = SessionDirectory(stored = listOf(directoryEntry("cron", source = "cron")))
        target.sourceChannel = "telegram"
        rejected()
        target.sourceChannel = null
        target.hostedRoomKey = "group"
        rejected()
    }

    @Test
    fun sourceOrEditorChangesBeforeAppendDoNotSwitchChatOrLeaveTheRoutineUnlocked() {
        val original = state.current
        val target = routineTarget()
        for (mutate in listOf<(SessionState) -> Unit>(
            { it.hostedRoomKey = "group" },
            { it.writePolicy = SessionWritePolicy.PendingSourceVerification },
            { it.archivedKnown = true },
            { access.physicalDenied.add("alpha" to "cron") },
            { state.directory = SessionDirectory(stored = listOf(directoryEntry("cron", source = ""))) },
        )) {
            reading.onTouch = mutate
            assertFalse(coordinator.continueRoutineInChat("alpha", "cron", "reply") { true })
            assertSame(original, state.current)
            assertTrue(target.input.isEmpty())
            assertFalse(target.routineContinuationUnlocked)
            assertEquals(0, destination.revealCalls)
            assertTrue(sync.historyRequests.isEmpty())
            target.hostedRoomKey = null
            target.writePolicy = SessionWritePolicy.Writable
            target.archivedKnown = false
            access.physicalDenied.clear()
        }
    }

    @Test
    fun failedInboxCleanupSurvivesReopeningAndNeverRewritesAnEditedDestination() {
        val target = routineTarget()
        val item = routineSnapshots.getValue("alpha").items.single()
        val transfers = RoutineDraftTransfers()
        var original = "    process(value)\n    return value\n"
        var clearAttempts = 0
        var canClear = false

        fun continueDraft(guard: RoutineDraftTransfers) =
            handleInboxReplyAndContinue(
                item = item,
                reply = original,
                onContinueInChat = coordinator::continueRoutineInChat,
                isStillCurrent = { true },
                transfers = guard,
                clearReplyDraft = {
                    clearAttempts++
                    canClear
                },
                onCleanupUnconfirmed = {},
            )
        assertTrue(target.saveComposer(ComposerQueue(), "base"))
        assertEquals(ROUTINE_CLEAR_UNCONFIRMED, continueDraft(transfers).exceptionOrNull()?.message)
        assertEquals("base\n\n$original", target.input)
        transfers.retainProfiles(emptySet())
        assertEquals(ROUTINE_CLEAR_UNCONFIRMED, continueDraft(transfers).exceptionOrNull()?.message)
        assertTrue(target.saveComposer(ComposerQueue(), "independent edit"))
        assertEquals(ROUTINE_CLEAR_UNCONFIRMED, continueDraft(RoutineDraftTransfers()).exceptionOrNull()?.message)
        assertEquals("independent edit", target.input)
        assertEquals("independent edit", drafts.read(target.composerSlot))
        assertEquals(1, clearAttempts)
        assertEquals(1, destination.revealCalls)
        original = "a new draft"
        canClear = true
        assertTrue(continueDraft(RoutineDraftTransfers()).isSuccess)
        assertTrue(continueDraft(RoutineDraftTransfers()).isSuccess)
        assertEquals("independent edit\n\na new draft\n\na new draft", target.input)
        assertEquals(3, clearAttempts)
    }

    @Test
    fun aRejectedChatCommitKeepsTheOriginalEditorAndRetryAppendsExactlyOnce() {
        val original = state.current
        val target = routineTarget()
        val slot = target.composerSlot
        assertTrue(target.saveComposer(ComposerQueue(), "before"))
        var transferred = 0
        acceptDraftCommits = false
        assertFalse(
            coordinator.continueRoutineInChat("alpha", "cron", "reply", onWritten = {
                transferred++
                true
            }) { true },
        )
        assertSame(original, state.current)
        assertFalse(target.routineContinuationUnlocked)
        assertEquals(0, transferred)
        assertEquals(0, destination.revealCalls)
        assertEquals("before", target.input)
        assertEquals("before", drafts.read(slot))
        acceptDraftCommits = true
        assertTrue(
            coordinator.continueRoutineInChat("alpha", "cron", "reply", onWritten = {
                assertFalse(it)
                assertSame(original, state.current)
                assertEquals("before\n\nreply", drafts.read(slot))
                transferred++
                true
            }) { true },
        )
        assertSame(target, state.current)
        assertEquals(1, transferred)
        assertEquals("before\n\nreply", target.input)
        assertEquals("before\n\nreply", drafts.read(slot))
    }

    @Test
    fun routineContinuationAppendsOnlyToTheSelectedUnchangedEditor() {
        val original = state.current
        val target = routineTarget()
        val queue = ComposerQueue(listOf(QueuedPrompt("id", "held")), paused = true)
        assertTrue(target.saveComposer(queue, "before"))
        reading.onTouch = { touched ->
            if (touched === target) touched.saveComposer(queue, "newer")
        }
        assertFalse(coordinator.continueRoutineInChat("alpha", "cron", "reply") { true })
        assertEquals("newer", target.input)
        assertSame(original, state.current)
        assertFalse(target.routineContinuationUnlocked)
        assertEquals(0, destination.revealCalls)
        reading.onTouch = null
        assertTrue(coordinator.continueRoutineInChat("alpha", "cron", "reply") { true })
        assertSame(target, state.current)
        assertEquals("newer\n\nreply", target.input)
        assertEquals(queue, target.queue)
        assertTrue(target.hasConfirmedPersistedDraft)
        assertEquals(1, destination.revealCalls)
        assertTrue(sync.observed.isEmpty())
    }

    @Test
    fun sourceEditedDuringSelectionNeverPublishesThePreviousReply() {
        val original = state.current
        val target = routineTarget()
        val slot = target.composerSlot
        assertTrue(target.saveComposer(ComposerQueue(), "before"))
        var current = true
        reading.onTouch = { current = false }
        assertFalse(coordinator.continueRoutineInChat("alpha", "cron", "old") { current })
        assertSame(original, state.current)
        assertFalse(target.routineContinuationUnlocked)
        assertEquals("before", target.input)
        assertEquals("before", drafts.read(slot))
        assertEquals(0, destination.revealCalls)
    }

    @Test
    fun rejectedRoutineRetryNeverPublishesOrDuplicatesTheOriginalReply() {
        val original = state.current
        val target = routineTarget()
        val slot = target.composerSlot
        assertTrue(target.saveComposer(ComposerQueue(), "base"))
        target.feedback.report(SessionIssue.DraftStore, "unconfirmed", "quick_reply")
        repeat(2) {
            assertFalse(coordinator.continueRoutineInChat("alpha", "cron", "reply") { true })
            assertEquals("base", target.input)
            assertEquals("base", drafts.read(slot))
            assertSame(original, state.current)
            assertFalse(target.routineContinuationUnlocked)
        }
        target.feedback.resolve(SessionIssue.DraftStore, "quick_reply")
        target.detachDraft()
        assertFalse(coordinator.continueRoutineInChat("alpha", "cron", "reply") { true })
        assertEquals("base", target.input)
        assertEquals("base", drafts.read(slot))
        assertEquals(0, destination.revealCalls)
    }

    @Test
    fun evictedOrReauthenticatedRoutineTargetCannotReceiveTheReply() {
        val evicted = routineTarget()
        reading.onTouch = { touched -> state.sessions.remove(touched.key) }
        assertFalse(coordinator.continueRoutineInChat("alpha", "cron", "reply") { true })
        assertTrue(evicted.input.isEmpty())
        val fresh = state.trackSession("cron", "alpha")
        reading.onTouch = { state.authGeneration++ }
        assertFalse(coordinator.continueRoutineInChat("alpha", "cron", "reply") { true })
        assertTrue(fresh.input.isEmpty())
        assertEquals(0, destination.revealCalls)
    }

    @Test
    fun openLocalEntryAtEnforcesValidationAndRevealsBeforeMarkingRead() {
        val target =
            state.trackSession("local1", "alpha").apply {
                sourceChannel = "desktop"
                messages = listOf(ChatMsg("assistant", listOf(Part.Text("hi")), serverId = 55L))
            }
        val other = state.trackSession("other", "alpha").apply { sourceChannel = "desktop" }
        val validEntry = ConversationReads.Entry(target, UnreadSnapshot(count = 1))
        val missingSession = SessionState("gone").apply { botProfile = "alpha" }
        val missingEntry = ConversationReads.Entry(missingSession, UnreadSnapshot())

        assertFalse(coordinator.openLocalEntry(missingEntry))
        assertEquals(0, destination.revealCalls)
        assertTrue(reading.entered.isEmpty())

        access.deniedSessions += target
        assertFalse(coordinator.openLocalEntry(validEntry))
        access.deniedSessions.clear()

        access.listableProfiles.remove("alpha")
        assertFalse(coordinator.openLocalEntry(validEntry))
        access.listableProfiles.add("alpha")

        val foreignLocation = TimelineLocation(other.key, 99L).boundTo(other)
        assertFalse(coordinator.openLocalEntryAt(validEntry, foreignLocation))
        assertTrue(reading.entered.isEmpty())

        target.holdForAccessLoss()
        assertFalse(coordinator.openLocalEntry(validEntry))
        val freshEntry = ConversationReads.Entry(target, UnreadSnapshot(count = 1))

        val jumpLocation = requireNotNull(target.locateHistoryRow(55L))
        events.clear()
        assertTrue(coordinator.openLocalEntryAt(freshEntry, jumpLocation))
        assertEquals(listOf(jumpLocation), destination.requestedLocations)
        assertTrue(sync.historyRequests.isEmpty())
        assertRevealBeforeEntering(target.key)

        events.clear()
        activeProfiles += "alpha"
        state.directory =
            SessionDirectory(
                stored = listOf(directoryEntry("local1", source = "desktop")),
                activities = mapOf(profileSessionKey("alpha", "local1") to NativeSessionActivity.Working),
            )
        assertTrue(coordinator.openLocalEntry(freshEntry))
        assertEquals(listOf(target), sync.historyRequests)
        assertEquals(listOf(target), sync.observed)
        assertRevealBeforeEntering(target.key)

        val room = sampleRoom()
        val groupTarget = coordinator.draftForGroup(room)
        val groupEntry = ConversationReads.Entry(groupTarget, UnreadSnapshot(count = 1))
        sync.historyRequests.clear()
        events.clear()
        assertTrue(coordinator.openLocalEntry(groupEntry))
        assertTrue(sync.historyRequests.isEmpty())
        assertRevealBeforeEntering(groupTarget.key)
    }

    private fun assertRevealBeforeEntering(sessionKey: String) {
        val revealIdx = events.indexOf("reveal")
        val enteringIdx = events.indexOf("entering:$sessionKey")
        assertTrue("Expected reveal before entering:$sessionKey in $events", revealIdx >= 0 && enteringIdx > revealIdx)
    }

    @Test
    fun chooseRecentPrivatePicksPassiveDirectoryLatestLocalOrFreshChat() {
        val local =
            state.trackSession("local", "alpha").apply {
                sourceChannel = "desktop"
                updatedAt = 200L
            }
        val newerRemote = directoryEntry("remote", source = "desktop", lastActiveAt = 500L)
        val archivedRemote = directoryEntry("archived", source = "desktop", archived = true, lastActiveAt = 900L)
        val externalRemote = directoryEntry("tg", source = "telegram", lastActiveAt = 999L)
        state.directory = SessionDirectory(stored = listOf(newerRemote, archivedRemote, externalRemote))
        activeProfiles += "alpha"
        state.directory =
            state.directory.copy(
                activities = mapOf(profileSessionKey("alpha", "remote") to NativeSessionActivity.Working),
            )

        state.currentKey = state.composer.key
        coordinator.chooseRecentPrivate()
        assertEquals("remote", state.current.sessionId)
        assertTrue(sync.observed.isEmpty())

        val currentRemote = state.current
        state.directory =
            state.directory.copy(
                stored =
                    state.directory.sessions() +
                        directoryEntry("evenNewer", source = "desktop", lastActiveAt = 2_000L),
            )
        sync.historyRequests.clear()
        persistence.persistCalls = 0
        coordinator.chooseRecentPrivate()
        assertSame(currentRemote, state.current)
        assertTrue(sync.historyRequests.isEmpty())
        assertEquals(0, persistence.persistCalls)

        val deniedNewer = directoryEntry("deniedNewer", source = "desktop", lastActiveAt = 5_000L)
        access.physicalDenied += "alpha" to profileSessionKey("alpha", "deniedNewer")
        local.updatedAt = 1_000L
        state.directory = SessionDirectory(stored = listOf(deniedNewer, newerRemote))
        state.currentKey = state.composer.key
        sync.historyRequests.clear()
        coordinator.chooseRecentPrivate()
        assertSame(local, state.current)
        assertEquals(listOf(local), sync.historyRequests)
        access.physicalDenied.clear()

        state.sessions.clear()
        state.directory = SessionDirectory(stored = emptyList())
        access.nextRouteValue = "beta"
        state.currentKey = state.composer.key
        state.composer.sourceChannel = "telegram"
        persistence.persistCalls = 0
        coordinator.chooseRecentPrivate()
        assertSame(state.composer, state.current)
        assertEquals("beta", state.current.botProfile)
        assertEquals(1, persistence.persistCalls)
    }

    @Test
    fun workspaceSessionOpenerForwardsEveryArgumentAndBeforeOpen() {
        val opener: WorkspaceSessionOpener = coordinator
        val activeEntry = directoryEntry("op1", source = "desktop")
        val archivedEntry = directoryEntry("op2", source = "desktop", archived = true)
        state.directory = SessionDirectory(stored = listOf(activeEntry, archivedEntry))

        var capturedTarget: SessionState? = null
        var capturedEntry: DirectorySession? = null
        assertFalse(
            opener.openSession(
                id = "op1",
                profile = "alpha",
                rowId = 7L,
                draft = "should not apply",
                sourceHint = "desktop",
                archived = false,
            ) { target, entry ->
                capturedTarget = target
                capturedEntry = entry
                false
            },
        )
        assertEquals("alpha", capturedTarget?.botProfile)
        assertEquals(activeEntry, capturedEntry)
        assertTrue(state.sessions.values.none { it.sessionId == "op1" })
        assertTrue(destination.requestedLocations.isEmpty())

        assertTrue(
            opener.openSession(
                id = "op1",
                profile = "alpha",
                rowId = 42L,
                draft = "forwarded draft",
                sourceHint = "desktop",
                archived = false,
            ) { target, entry ->
                target.botProfile == "alpha" && entry == activeEntry
            },
        )
        assertEquals("op1", state.current.sessionId)
        assertEquals("forwarded draft", state.current.input)
        assertEquals(42L, destination.requestedLocations.single()?.rowId)
        assertEquals(1, destination.revealCalls)

        assertTrue(
            opener.openSession(
                id = "op2",
                profile = "alpha",
                sourceHint = "desktop",
                archived = true,
            ) { target, entry ->
                target.botProfile == "alpha" && entry == archivedEntry
            },
        )
        assertEquals("op2", state.current.sessionId)
        assertTrue(state.current.archivedKnown)
        assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived), state.current.writePolicy)

        val unlisted = state.trackSession("op-unlisted", "alpha")
        assertTrue(
            opener.openSession(
                id = "op-unlisted",
                profile = "alpha",
                sourceHint = "cron",
                archived = false,
            ) { target, entry ->
                target === unlisted && entry == null
            },
        )
        assertSame(unlisted, state.current)
        assertEquals("cron", unlisted.sourceChannel)
    }
}
