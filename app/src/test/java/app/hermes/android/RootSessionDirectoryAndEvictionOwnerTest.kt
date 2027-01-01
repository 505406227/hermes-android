package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RootSessionDirectoryAndEvictionOwnerTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
    private val drafts = ComposerDraftStore(prefs)
    private lateinit var state: ChatState
    private lateinit var access: FakeNavAccess
    private lateinit var destination: FakeNavDestination
    private lateinit var coordinator: SessionNavigationCoordinator

    private class FakeNavAccess : SessionNavigationAccess {
        var nextRouteValue: String? = "alpha"
        var startableProfiles = mutableSetOf<String?>("alpha", "beta")
        var displayableProfiles = mutableSetOf<String?>("alpha", "beta")
        var listableProfiles = mutableSetOf<String?>("alpha", "beta")

        override fun nextRoute(): String? = nextRouteValue

        override fun canStartChat(profile: String?): Boolean = profile in startableProfiles

        override fun canDisplayProfile(profile: String?): Boolean = profile in displayableProfiles

        override fun canListSessions(profile: String?): Boolean = profile in listableProfiles

        override fun isSessionDenied(session: SessionState): Boolean = false

        override fun isPhysicalDenied(
            profile: String?,
            sessionId: String?,
        ): Boolean = false

        override fun crossesForkBoundary(session: SessionState): Boolean = false
    }

    private class FakeNavDestination : SessionNavigationDestination {
        val selectedProfiles = mutableListOf<String>()
        val nextProfiles = mutableListOf<String?>()
        var revealCalls = 0

        override fun selectBotProfile(profile: String) {
            selectedProfiles += profile
        }

        override fun setNextProfile(profile: String?) {
            nextProfiles += profile
        }

        override fun setRequestedLocation(location: TimelineLocation?) = Unit

        override fun setBotReturn(returnTo: HermesWorkspace.Settings?) = Unit

        override fun revealDestinationChat() {
            revealCalls++
        }
    }

    private object NoopPersistence : SessionNavigationPersistence {
        override fun persist(): Boolean = true

        override fun quarantineForkSession(session: SessionState) {
            session.applyQuarantinedWritePolicy()
        }
    }

    private object NoopGroups : SessionNavigationGroups {
        override fun bind(
            draftKey: String,
            room: HostedGroupRoom,
        ) = Unit

        override fun roomForDraft(draftKey: String): HostedGroupRoom? = null
    }

    private object NoopReading : SessionNavigationReading {
        override fun hydrate(
            session: SessionState,
            touch: Boolean,
        ) = Unit

        override fun touch(session: SessionState) = Unit

        override fun saveNow(session: SessionState) = Unit

        override fun enteringRead(entry: ConversationReads.Entry) = Unit
    }

    private object NoopSync : SessionNavigationSync {
        override fun requestHistory(session: SessionState) = Unit

        override fun watchSubagents(session: SessionState) = Unit

        override fun observeDirectorySession(session: SessionState) = Unit

        override suspend fun reconcileObservedCheckpoint(
            session: SessionState,
            profile: String,
            authGen: Int,
            current: () -> Boolean,
        ): ObservationReconcileOutcome = ObservationReconcileOutcome.Unconfirmed
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        state =
            ChatState(drafts).apply {
                logged = true
                authGeneration = 7
            }
        access = FakeNavAccess()
        destination = FakeNavDestination()
        val router =
            DirectorySessionRouter(
                state = state,
                archivedEntries = { emptyList() },
                forkLinks = { emptyList() },
                routinesSnapshots = { emptyMap() },
                isProfileActive = { false },
                canListSessions = access::canListSessions,
                isSessionDenied = access::isSessionDenied,
                isPhysicalDenied = access::isPhysicalDenied,
                onForkQuarantined = {},
            )
        coordinator =
            SessionNavigationCoordinator(
                state = state,
                scope = scope,
                directoryRouter = router,
                access = access,
                persistence = NoopPersistence,
                groups = NoopGroups,
                reading = NoopReading,
                sync = NoopSync,
                destination = destination,
            )
    }

    @After
    fun tearDown() {
        state.appScope.cancel()
        scope.cancel()
        Dispatchers.resetMain()
    }

    private fun teammateWait(
        targetProfile: String = "beta",
        canNavigate: Boolean = true,
    ) = TeammateDeliveryWait(
        deliveryId = "del-1",
        targetProfile = targetProfile,
        targetHandle = "@beta",
        state = "waiting",
        canNavigateToTarget = canNavigate,
    )

    private fun directoryRow(
        profile: String,
        rawId: String,
        storedId: String = rawId,
        branchedFrom: String? = null,
    ): DirectorySession =
        DirectorySession(
            sessionId = profileSessionKey(profile, rawId),
            aliases = emptySet(),
            title = rawId,
            startedAt = 100L,
            running = false,
            storedSessionId = profileSessionKey(profile, storedId),
            branchedFrom = branchedFrom?.let { profileSessionKey(profile, it) },
        )

    @Test
    fun openTeammateTargetRefusesUnavailableProfileWithoutChangingPreference() {
        access.startableProfiles.remove("beta")

        val opened =
            openTeammateTarget(
                wait = teammateWait("beta"),
                expectedAuth = 7,
                currentAuth = { state.authGeneration },
                isLogged = { state.logged },
                canChangeTab = { true },
                canDisplayProfile = access::canDisplayProfile,
                openBotDraft = coordinator::openBotDraft,
            )

        assertFalse(opened)
        assertTrue(destination.selectedProfiles.isEmpty())
        assertTrue(destination.nextProfiles.isEmpty())
        assertEquals(0, destination.revealCalls)
    }

    @Test
    fun openTeammateTargetRefusesWhenTabLockedWithoutChangingPreference() {
        val opened =
            openTeammateTarget(
                wait = teammateWait("beta"),
                expectedAuth = 7,
                currentAuth = { state.authGeneration },
                isLogged = { state.logged },
                canChangeTab = { false },
                canDisplayProfile = access::canDisplayProfile,
                openBotDraft = coordinator::openBotDraft,
            )

        assertFalse(opened)
        assertTrue(destination.selectedProfiles.isEmpty())
        assertTrue(destination.nextProfiles.isEmpty())
        assertNull(state.hint)
    }

    @Test
    fun openTeammateTargetRefusesWhenAuthChangedBeforeOrDuringOpen() {
        var preference: String? = "alpha"
        state.authGeneration = 8

        val staleBefore =
            openTeammateTarget(
                wait = teammateWait("beta"),
                expectedAuth = 7,
                currentAuth = { state.authGeneration },
                isLogged = { state.logged },
                canChangeTab = { true },
                canDisplayProfile = access::canDisplayProfile,
                openBotDraft = coordinator::openBotDraft,
                onOpened = { preference = it },
            )

        assertFalse(staleBefore)
        assertEquals("alpha", preference)
        assertTrue(destination.selectedProfiles.isEmpty())

        val staleDuring =
            openTeammateTarget(
                wait = teammateWait("beta"),
                expectedAuth = 8,
                currentAuth = { state.authGeneration },
                isLogged = { state.logged },
                canChangeTab = { true },
                canDisplayProfile = { true },
                openBotDraft = { _, _ ->
                    state.authGeneration = 9
                    true
                },
                onOpened = { preference = it },
            )

        assertFalse(staleDuring)
        assertEquals("alpha", preference)
    }

    @Test
    fun openTeammateTargetRefusesHiddenProfileBlankTargetAndNonNavigableWait() {
        access.displayableProfiles.remove("beta")
        assertFalse(
            openTeammateTarget(
                wait = teammateWait("beta"),
                expectedAuth = 7,
                currentAuth = { state.authGeneration },
                isLogged = { state.logged },
                canChangeTab = { true },
                canDisplayProfile = access::canDisplayProfile,
                openBotDraft = coordinator::openBotDraft,
            ),
        )
        assertFalse(
            openTeammateTarget(
                wait = teammateWait(targetProfile = " "),
                expectedAuth = 7,
                currentAuth = { state.authGeneration },
                isLogged = { state.logged },
                canChangeTab = { true },
                canDisplayProfile = { true },
                openBotDraft = coordinator::openBotDraft,
            ),
        )
        assertFalse(
            openTeammateTarget(
                wait = teammateWait(targetProfile = "alpha", canNavigate = false),
                expectedAuth = 7,
                currentAuth = { state.authGeneration },
                isLogged = { state.logged },
                canChangeTab = { true },
                canDisplayProfile = access::canDisplayProfile,
                openBotDraft = coordinator::openBotDraft,
            ),
        )
        assertTrue(destination.selectedProfiles.isEmpty())
    }

    @Test
    fun openTeammateTargetWithCoordinatorDefaultNoOpWritesPreferenceOnce() {
        val opened =
            openTeammateTarget(
                wait = teammateWait("beta"),
                expectedAuth = 7,
                currentAuth = { state.authGeneration },
                isLogged = { state.logged },
                canChangeTab = { true },
                canDisplayProfile = access::canDisplayProfile,
                openBotDraft = coordinator::openBotDraft,
            )

        assertTrue(opened)
        assertEquals(listOf("beta"), destination.selectedProfiles)
        assertEquals(1, destination.selectedProfiles.size)
        assertEquals(listOf("beta"), destination.nextProfiles)
        assertEquals(1, destination.revealCalls)
        assertEquals("beta", state.current.botProfile)
    }

    @Test
    fun openTeammateTargetUpdatesPreferenceAndOpensDraftOnlyOnSuccess() {
        var preference: String? = "alpha"

        val opened =
            openTeammateTarget(
                wait = teammateWait("beta"),
                expectedAuth = 7,
                currentAuth = { state.authGeneration },
                isLogged = { state.logged },
                canChangeTab = { true },
                canDisplayProfile = access::canDisplayProfile,
                openBotDraft = { target, auth ->
                    coordinator.openBotDraft(target, auth)
                },
                onOpened = { preference = it },
            )

        assertTrue(opened)
        assertEquals("beta", preference)
        assertEquals(listOf("beta"), destination.selectedProfiles)
        assertEquals(listOf("beta"), destination.nextProfiles)
        assertEquals(1, destination.revealCalls)
        assertEquals("beta", state.current.botProfile)
    }

    @Test
    fun resolveEvictionOwnerIdsPreservesNormalIdsAndBlocksForkBoundaryLeak() {
        val parentRow = directoryRow("alpha", "parent-1")
        val childRow = directoryRow("alpha", "child-1", branchedFrom = "parent-1")
        val combined = listOf(parentRow, childRow)
        val childKey = profileSessionKey("alpha", "child-1")
        val forkChildKeys = setOf(childKey)
        val forkParents = mapOf(childKey to setOf(profileSessionKey("alpha", "parent-1")))

        val normal =
            SessionState("local-normal").apply {
                botProfile = "alpha"
                sessionId = "sid-a"
                storedSessionId = "stored-a"
                confirmedRealSid = "real-a"
            }
        val otherOwner =
            SessionState("local-other").apply {
                botProfile = "beta"
                sessionId = "sid-b"
            }
        val crossed =
            SessionState("local-crossed").apply {
                botProfile = "alpha"
                sessionId = "child-1"
                storedSessionId = "parent-1"
                confirmedRealSid = "parent-real"
            }

        val normalIds =
            resolveEvictionOwnerIds(
                sid = profileSessionKey("alpha", "sid-a"),
                owner = "alpha",
                matchedSessions = listOf(normal, otherOwner),
                forkChildKeys = forkChildKeys,
                combinedEntries = combined,
                forkParents = forkParents,
                sessionAliases = { _, _ -> setOf("alias-a") },
            )
        assertEquals(setOf("sid-a", "alias-a", "stored-a", "real-a"), normalIds)

        val crossedIds =
            resolveEvictionOwnerIds(
                sid = childKey,
                owner = "alpha",
                matchedSessions = listOf(crossed),
                forkChildKeys = forkChildKeys,
                combinedEntries = combined,
                forkParents = forkParents,
                sessionAliases = { _, _ -> setOf("child-alias") },
            )
        assertEquals(setOf("child-1", "child-alias"), crossedIds)
    }

    @Test
    fun visibleSessionWindowRejectsStaleEpochWritesAndClearsOnRebind() {
        val epoch1 = Any()
        val epoch2 = Any()
        val row1 = directoryRow("alpha", "s1")
        val row2 = directoryRow("alpha", "s2")
        val window = VisibleSessionWindow(epoch1)

        assertTrue(window.updateIfCurrent(epoch1, listOf(row1)))
        assertEquals(listOf(row1), window.items)

        assertFalse(window.bind(epoch1))
        assertEquals(listOf(row1), window.items)

        assertTrue(window.bind(epoch2))
        assertTrue(window.items.isEmpty())

        assertFalse(window.updateIfCurrent(epoch1, listOf(row1)))
        assertTrue(window.items.isEmpty())

        assertTrue(window.updateIfCurrent(epoch2, listOf(row2)))
        assertEquals(listOf(row2), window.items)
    }

    @Test
    fun shouldAcceptFetchedTitleEnforcesAuthRevisionDenialAndValueGuards() {
        assertTrue(
            shouldAcceptFetchedTitle(
                logged = true,
                authGeneration = 7,
                expectedAuthGeneration = 7,
                retained = true,
                canDisplayProfile = true,
                sameSessionInstance = true,
                sameProfile = true,
                sameAccessRevision = true,
                sameTitleRevision = true,
                sameHistorySessionId = true,
                sessionDenied = false,
                fetchedTitle = "Renamed",
                currentTitle = "Old",
            ),
        )
        assertFalse(
            shouldAcceptFetchedTitle(
                logged = true,
                authGeneration = 8,
                expectedAuthGeneration = 7,
                retained = true,
                canDisplayProfile = true,
                sameSessionInstance = true,
                sameProfile = true,
                sameAccessRevision = true,
                sameTitleRevision = true,
                sameHistorySessionId = true,
                sessionDenied = false,
                fetchedTitle = "Renamed",
                currentTitle = "Old",
            ),
        )
        assertFalse(
            shouldAcceptFetchedTitle(
                logged = true,
                authGeneration = 7,
                expectedAuthGeneration = 7,
                retained = true,
                canDisplayProfile = true,
                sameSessionInstance = true,
                sameProfile = true,
                sameAccessRevision = true,
                sameTitleRevision = true,
                sameHistorySessionId = true,
                sessionDenied = true,
                fetchedTitle = "Renamed",
                currentTitle = "Old",
            ),
        )
        assertFalse(
            shouldAcceptFetchedTitle(
                logged = true,
                authGeneration = 7,
                expectedAuthGeneration = 7,
                retained = true,
                canDisplayProfile = true,
                sameSessionInstance = true,
                sameProfile = true,
                sameAccessRevision = true,
                sameTitleRevision = true,
                sameHistorySessionId = true,
                sessionDenied = false,
                fetchedTitle = "Old",
                currentTitle = "Old",
            ),
        )
        assertFalse(
            shouldAcceptFetchedTitle(
                logged = true,
                authGeneration = 7,
                expectedAuthGeneration = 7,
                retained = true,
                canDisplayProfile = true,
                sameSessionInstance = true,
                sameProfile = true,
                sameAccessRevision = true,
                sameTitleRevision = true,
                sameHistorySessionId = true,
                sessionDenied = false,
                fetchedTitle = "  ",
                currentTitle = "Old",
            ),
        )
    }

    @Test
    fun markDirectoryDeniedResetsOnlyDeniedBotWithoutRevokingOthersOrPhysicalReads() {
        val observation =
            SessionObservationCoordinator(
                readStoredReceipt = { _, _, _, _ -> JSONObject() },
                onClearedStaleObserved = { _, _ -> },
                onTerminalObserved = { _, _, _ -> },
                onUnauthorized = {},
            )
        val alphaBefore = observation.activity("alpha", grant = 1L, gateway = 10L)
        val betaBefore = observation.activity("beta", grant = 2L, gateway = 10L)
        val deniedCalls = mutableListOf<Pair<String, Boolean>>()
        val forgottenArchives = mutableListOf<String>()
        var invalidatedNotifications = 0
        val archivedEntries =
            mutableMapOf(
                "alpha" to listOf(directoryRow("alpha", "a-1")),
                "beta" to listOf(directoryRow("beta", "b-1")),
            )

        markDirectoryDeniedCore(
            profile = "alpha",
            setDirectoryDenied = { bot, denied -> deniedCalls += bot to denied },
            resetActivity = observation::resetActivity,
            forgetArchives = { forgottenArchives += it },
            invalidateDeniedNotifications = { invalidatedNotifications++ },
            removeArchivedEntries = { archivedEntries.remove(it) },
        )

        assertEquals(listOf("alpha" to true), deniedCalls)
        assertEquals(listOf("alpha"), forgottenArchives)
        assertEquals(1, invalidatedNotifications)
        assertFalse("alpha" in archivedEntries)
        assertTrue("beta" in archivedEntries)
        assertSame(betaBefore, observation.activity("beta", grant = 2L, gateway = 10L))

        val alphaRegranted = observation.activity("alpha", grant = 1L, gateway = 10L)
        assertNotSame(alphaBefore, alphaRegranted)

        // Separately authorized physical history read stays reconcilable even with no directory activity.
        val physicalSession =
            SessionState("local-phys").apply {
                botProfile = "alpha"
                sessionId = "phys-1"
                observedNative =
                    NativeCheckpoint(
                        epoch = "ep-1",
                        firstSequence = 1L,
                        admissionId = "adm-1",
                    )
                messages =
                    listOf(
                        ChatMsg(
                            role = "assistant",
                            parts = listOf(Part.Text("done")),
                            nativeAdmissionId = "adm-1",
                            completedReply = true,
                        ),
                    )
            }
        val reconciled =
            observation.reconcileAfterHistorySync(
                session = physicalSession,
                activity = null,
                identityIndex = { SessionIdentityIndex.from(SessionDirectory(), emptyList(), emptyList()) },
                canObserve = { true },
            )
        assertTrue(reconciled)
        assertNull(physicalSession.observedNative)
    }

    @Test
    fun isRootSessionDeniedMatchesPreviewDirectoryRecoveryAndAllPhysicalIds() {
        val base =
            SessionState("s-1").apply {
                botProfile = "alpha"
                sessionId = "sid-1"
                storedSessionId = "stored-1"
                confirmedRealSid = "real-1"
            }

        assertFalse(
            isRootSessionDenied(
                session = base,
                awaitingDirectoryCheck = false,
                awaitingRecovery = { false },
                isPhysicalHidden = { _, _ -> false },
            ),
        )
        assertTrue(
            isRootSessionDenied(
                session = SessionState("s-prev").apply { previewUnavailable = true },
                awaitingDirectoryCheck = false,
                awaitingRecovery = { false },
                isPhysicalHidden = { _, _ -> false },
            ),
        )
        assertTrue(
            isRootSessionDenied(
                session = base,
                awaitingDirectoryCheck = true,
                awaitingRecovery = { false },
                isPhysicalHidden = { _, _ -> false },
            ),
        )
        assertTrue(
            isRootSessionDenied(
                session = base,
                awaitingDirectoryCheck = false,
                awaitingRecovery = { it === base },
                isPhysicalHidden = { _, _ -> false },
            ),
        )
        for (hiddenId in listOf("sid-1", "stored-1", "real-1")) {
            assertTrue(
                isRootSessionDenied(
                    session = base,
                    awaitingDirectoryCheck = false,
                    awaitingRecovery = { false },
                    isPhysicalHidden = { profile, id -> profile == "alpha" && id == hiddenId },
                ),
            )
        }
    }

    @Test
    fun commitDirectoryRefreshSkipsProfileRevokedDuringInFlightReadAndRecoversOnFreshRead() =
        runTest(dispatcher) {
            val revocations = DeliveryRevocations()
            val observation =
                SessionObservationCoordinator(
                    readStoredReceipt = { _, _, _, _ -> JSONObject() },
                    onClearedStaleObserved = { _, _ -> },
                    onTerminalObserved = { _, _, _ -> },
                    onUnauthorized = {},
                )
            val denied = mutableMapOf("alpha" to false, "beta" to false)
            val archivedEntries = mutableMapOf<String, List<DirectorySession>>()
            val reconciledProfiles = mutableListOf<String>()
            val evictedKeys = mutableListOf<String>()
            val recordedCompletes = mutableListOf<Boolean>()
            val reconciledObservedProfiles = mutableListOf<String>()
            state.directory = SessionDirectory(stored = emptyList(), checkedThrough = 1_000L)

            fun setDirectoryDenied(
                profile: String,
                value: Boolean,
            ) {
                if (denied[profile] == value) return
                if (value) revocations.revoke(profile)
                denied[profile] = value
            }

            fun markDenied(profile: String) {
                markDirectoryDeniedCore(
                    profile = profile,
                    setDirectoryDenied = ::setDirectoryDenied,
                    resetActivity = observation::resetActivity,
                    forgetArchives = {},
                    invalidateDeniedNotifications = {},
                    removeArchivedEntries = { archivedEntries.remove(it) },
                )
            }

            val alphaActive = directoryRow("alpha", "a-active")
            val alphaArchived = directoryRow("alpha", "a-arch").copy(archived = true)
            val betaActive = directoryRow("beta", "b-active")
            val betaArchived = directoryRow("beta", "b-arch").copy(archived = true)

            val roster = listOf("alpha", "beta")
            val staleGuards = roster.associateWith { revocations.capture(it, emptySet()) }
            val fullReads =
                mutableMapOf(
                    "alpha" to observation.activity("alpha", 1L, 10L).beginDirectoryRead(),
                    "beta" to observation.activity("beta", 2L, 10L).beginDirectoryRead(),
                )
            val betaGate = CompletableDeferred<DirectoryResponse>()
            val pages = mutableMapOf<String, DirectoryResponse>()

            val fetchJob =
                async {
                    pages["alpha"] = DirectoryResponse(Result.success(listOf(alphaActive, alphaArchived)))
                    pages["beta"] = betaGate.await()
                    commitDirectoryRefreshResults(
                        state = state,
                        rosterProfiles = roster,
                        pages = pages,
                        byProfile = emptyMap(),
                        fullReads = fullReads,
                        deleted = mapOf("alpha" to setOf(profileSessionKey("alpha", "a-del"))),
                        archivedEntries = archivedEntries,
                        requestedAt = 2_000L,
                        isFreshProfile = { profile -> staleGuards[profile]?.invoke() == true },
                        isPageCurrent = { true },
                        canDisplayProfile = { true },
                        isDirectoryDenied = { profile -> denied[profile] == true },
                        setDirectoryDenied = ::setDirectoryDenied,
                        markDirectoryDenied = ::markDenied,
                        reconcileArchives = { profile, _ -> reconciledProfiles += profile },
                        evictUnavailable = { evictedKeys += it },
                        syncDirectoryWritePolicies = {},
                        reconcileObserved = { checks -> reconciledObservedProfiles += checks.keys },
                        recordDirectory = { _, complete -> recordedCompletes += complete },
                    )
                }

            // While beta is suspended, manual recheck hits 403 and denies alpha.
            markDenied("alpha")
            betaGate.complete(DirectoryResponse(Result.success(listOf(betaActive, betaArchived))))

            val firstComplete = fetchJob.await()
            assertFalse(firstComplete)
            assertEquals(1_000L, state.directory.checkedThrough)
            assertEquals(true, denied["alpha"])
            assertEquals(false, denied["beta"])
            assertEquals(listOf(betaActive), state.directory.sessions())
            assertNull(archivedEntries["alpha"])
            assertEquals(listOf(betaArchived), archivedEntries["beta"])
            assertEquals(listOf("beta"), reconciledProfiles)
            assertTrue(evictedKeys.isEmpty())
            assertEquals(listOf("beta"), reconciledObservedProfiles)
            assertEquals(listOf(false), recordedCompletes)

            // Re-grant alpha and run a fresh auto-read: both bots commit and checkedThrough advances.
            setDirectoryDenied("alpha", false)
            val freshGuards = roster.associateWith { revocations.capture(it, emptySet()) }
            val freshFullReads =
                mutableMapOf(
                    "alpha" to observation.activity("alpha", 1L, 10L).beginDirectoryRead(),
                    "beta" to observation.activity("beta", 2L, 10L).beginDirectoryRead(),
                )
            reconciledProfiles.clear()
            reconciledObservedProfiles.clear()
            recordedCompletes.clear()

            val secondComplete =
                commitDirectoryRefreshResults(
                    state = state,
                    rosterProfiles = roster,
                    pages = pages,
                    byProfile = emptyMap(),
                    fullReads = freshFullReads,
                    deleted = emptyMap(),
                    archivedEntries = archivedEntries,
                    requestedAt = 3_000L,
                    isFreshProfile = { profile -> freshGuards[profile]?.invoke() == true },
                    isPageCurrent = { true },
                    canDisplayProfile = { true },
                    isDirectoryDenied = { profile -> denied[profile] == true },
                    setDirectoryDenied = ::setDirectoryDenied,
                    markDirectoryDenied = ::markDenied,
                    reconcileArchives = { profile, _ -> reconciledProfiles += profile },
                    evictUnavailable = { evictedKeys += it },
                    syncDirectoryWritePolicies = {},
                    reconcileObserved = { checks -> reconciledObservedProfiles += checks.keys },
                    recordDirectory = { _, complete -> recordedCompletes += complete },
                )

            assertTrue(secondComplete)
            assertEquals(3_000L, state.directory.checkedThrough)
            assertEquals(false, denied["alpha"])
            assertEquals(setOf(alphaActive, betaActive), state.directory.sessions().toSet())
            assertEquals(listOf(alphaArchived), archivedEntries["alpha"])
            assertEquals(listOf(betaArchived), archivedEntries["beta"])
            assertEquals(listOf("alpha", "beta"), reconciledProfiles)
            assertEquals(listOf("alpha", "beta"), reconciledObservedProfiles)
            assertEquals(listOf(true), recordedCompletes)
        }

    @Test
    fun commitDirectoryRefreshNonDenialRevocationKeepsPriorActiveAndArchivedRows() {
        val alphaOld = directoryRow("alpha", "old-active")
        val alphaArchived = directoryRow("alpha", "old-arch").copy(archived = true)
        val alphaNew = directoryRow("alpha", "new-active")
        val betaOld = directoryRow("beta", "old-beta")
        val betaActive = directoryRow("beta", "active")
        state.directory = SessionDirectory(stored = listOf(alphaOld, betaOld), checkedThrough = 1_000L)
        val archivedEntries = mutableMapOf("alpha" to listOf(alphaArchived))
        val revocations = DeliveryRevocations()
        val guards = listOf("alpha", "beta").associateWith { revocations.capture(it, emptySet()) }
        // Non-denial revocation (e.g. cache clear) invalidates alpha without marking directory denied.
        revocations.revoke("alpha")
        var recordedComplete: Boolean? = null
        val complete =
            commitDirectoryRefreshResults(
                state = state,
                rosterProfiles = listOf("alpha", "beta"),
                pages =
                    mapOf(
                        "alpha" to DirectoryResponse(Result.success(listOf(alphaNew))),
                        "beta" to DirectoryResponse(Result.success(listOf(betaActive))),
                    ),
                byProfile = emptyMap(),
                fullReads = mutableMapOf(),
                deleted = emptyMap(),
                archivedEntries = archivedEntries,
                requestedAt = 2_000L,
                isFreshProfile = { profile -> guards[profile]?.invoke() == true },
                isPageCurrent = { true },
                canDisplayProfile = { true },
                isDirectoryDenied = { false },
                setDirectoryDenied = { _, _ -> },
                markDirectoryDenied = {},
                reconcileArchives = { _, _ -> },
                evictUnavailable = {},
                syncDirectoryWritePolicies = {},
                reconcileObserved = {},
                recordDirectory = { _, done -> recordedComplete = done },
            )
        assertFalse(complete)
        assertEquals(1_000L, state.directory.checkedThrough)
        assertEquals(setOf(alphaOld, betaActive), state.directory.sessions().toSet())
        assertEquals(listOf(alphaArchived), archivedEntries["alpha"])
        assertEquals(false, recordedComplete)

        // When alpha loses display permission, stale active rows must NOT be backfilled.
        state.directory = SessionDirectory(stored = listOf(alphaOld, betaOld), checkedThrough = 1_000L)
        var displayRevokedComplete: Boolean? = null
        val hiddenResult =
            commitDirectoryRefreshResults(
                state = state,
                rosterProfiles = listOf("alpha", "beta"),
                pages =
                    mapOf(
                        "alpha" to DirectoryResponse(Result.success(listOf(alphaNew))),
                        "beta" to DirectoryResponse(Result.success(listOf(betaActive))),
                    ),
                byProfile = emptyMap(),
                fullReads = mutableMapOf(),
                deleted = emptyMap(),
                archivedEntries = mutableMapOf(),
                requestedAt = 2_500L,
                isFreshProfile = { profile -> guards[profile]?.invoke() == true },
                isPageCurrent = { true },
                canDisplayProfile = { profile -> profile != "alpha" },
                isDirectoryDenied = { false },
                setDirectoryDenied = { _, _ -> },
                markDirectoryDenied = {},
                reconcileArchives = { _, _ -> },
                evictUnavailable = {},
                syncDirectoryWritePolicies = {},
                reconcileObserved = {},
                recordDirectory = { _, done -> displayRevokedComplete = done },
            )
        assertFalse(hiddenResult)
        assertEquals(1_000L, state.directory.checkedThrough)
        assertEquals(listOf(betaActive), state.directory.sessions())
        assertEquals(false, displayRevokedComplete)

        // When alpha is directory-denied, stale active rows must NOT be backfilled either.
        state.directory = SessionDirectory(stored = listOf(alphaOld, betaOld), checkedThrough = 1_000L)
        var deniedComplete: Boolean? = null
        val deniedResult =
            commitDirectoryRefreshResults(
                state = state,
                rosterProfiles = listOf("alpha", "beta"),
                pages =
                    mapOf(
                        "alpha" to DirectoryResponse(Result.success(listOf(alphaNew))),
                        "beta" to DirectoryResponse(Result.success(listOf(betaActive))),
                    ),
                byProfile = emptyMap(),
                fullReads = mutableMapOf(),
                deleted = emptyMap(),
                archivedEntries = mutableMapOf(),
                requestedAt = 2_800L,
                isFreshProfile = { profile -> guards[profile]?.invoke() == true },
                isPageCurrent = { true },
                canDisplayProfile = { true },
                isDirectoryDenied = { profile -> profile == "alpha" },
                setDirectoryDenied = { _, _ -> },
                markDirectoryDenied = {},
                reconcileArchives = { _, _ -> },
                evictUnavailable = {},
                syncDirectoryWritePolicies = {},
                reconcileObserved = {},
                recordDirectory = { _, done -> deniedComplete = done },
            )
        assertFalse(deniedResult)
        assertEquals(1_000L, state.directory.checkedThrough)
        assertEquals(listOf(betaActive), state.directory.sessions())
        assertEquals(false, deniedComplete)
    }

    @Test
    fun sessionDirectoryFilterStateScopesBotFilterAndExternalToggle() {
        val filters = SessionDirectoryFilterState(authGeneration = 7)
        assertNull(filters.selectedBotFilter)
        assertFalse(filters.includeExternalChannels)

        filters.selectBotFilter("beta")
        filters.updateIncludeExternalChannels(true)
        assertEquals("beta", filters.selectedBotFilter)
        assertTrue(filters.includeExternalChannels)

        assertFalse(filters.retainAllowed { it == "beta" || it == "alpha" })
        assertEquals("beta", filters.selectedBotFilter)

        assertTrue(filters.retainAllowed { it == "alpha" })
        assertNull(filters.selectedBotFilter)
        assertTrue(filters.includeExternalChannels)

        filters.selectBotFilter("alpha")
        filters.clearBotFilter()
        assertNull(filters.selectedBotFilter)

        val nextAuthFilters = SessionDirectoryFilterState(authGeneration = 8)
        assertNull(nextAuthFilters.selectedBotFilter)
        assertFalse(nextAuthFilters.includeExternalChannels)
    }

    @Test
    fun profilesDirectoryRefreshStateGuardsOverlapAndStaleCompletions() =
        runTest(dispatcher) {
            val refreshState = ProfilesDirectoryRefreshState()
            val profilesA = Any()
            val profilesB = Any()
            var currentProfiles: Any = profilesA
            var currentAuth = 7
            var pulls = 0
            val unauthorized = mutableListOf<Int>()
            val firstCall = CompletableDeferred<Unit>()
            val secondCall = CompletableDeferred<Unit>()
            var launches = 0

            val startedA =
                refreshState.launchIfIdle(
                    scope = scope,
                    capturedProfiles = profilesA,
                    capturedAuth = 7,
                    isLogged = { true },
                    currentAuth = { currentAuth },
                    currentProfiles = { currentProfiles },
                    isAllowed = { true },
                    isAlreadyVerified = { false },
                    isVerifiedAfter = { true },
                    onPullDirectory = { pulls++ },
                    refreshDirectory = {
                        launches++
                        firstCall.await()
                    },
                    onUnauthorized = { unauthorized += it },
                )
            assertTrue(startedA)
            assertTrue(refreshState.refreshing)
            assertEquals(1, launches)

            // Overlapping launch for the same store is rejected.
            val overlapping =
                refreshState.launchIfIdle(
                    scope = scope,
                    capturedProfiles = profilesA,
                    capturedAuth = 7,
                    isLogged = { true },
                    currentAuth = { currentAuth },
                    currentProfiles = { currentProfiles },
                    isAllowed = { true },
                    isAlreadyVerified = { false },
                    onPullDirectory = { pulls++ },
                    refreshDirectory = { launches++ },
                    onUnauthorized = { unauthorized += it },
                )
            assertFalse(overlapping)
            assertEquals(1, launches)

            // Switching store instance resets refreshing so B can launch independently.
            currentProfiles = profilesB
            assertTrue(refreshState.bind(profilesB))
            assertFalse(refreshState.refreshing)

            val startedB =
                refreshState.launchIfIdle(
                    scope = scope,
                    capturedProfiles = profilesB,
                    capturedAuth = 7,
                    isLogged = { true },
                    currentAuth = { currentAuth },
                    currentProfiles = { currentProfiles },
                    isAllowed = { true },
                    isAlreadyVerified = { false },
                    isVerifiedAfter = { true },
                    onPullDirectory = { pulls++ },
                    refreshDirectory = {
                        launches++
                        secondCall.await()
                    },
                    onUnauthorized = { unauthorized += it },
                )
            assertTrue(startedB)
            assertTrue(refreshState.refreshing)
            assertEquals(2, launches)

            // Stale completion from A must not clear B's refreshing flag or trigger pull/401.
            firstCall.completeExceptionally(ApiException("unauthorized", httpCode = 401))
            assertTrue(refreshState.refreshing)
            assertEquals(0, pulls)
            assertTrue(unauthorized.isEmpty())

            // Current B completion clears refreshing and triggers directory pull once.
            secondCall.complete(Unit)
            assertFalse(refreshState.refreshing)
            assertEquals(1, pulls)

            // Auth change before 401 ignores stale unauthorized callback.
            val thirdCall = CompletableDeferred<Unit>()
            refreshState.launchIfIdle(
                scope = scope,
                capturedProfiles = profilesB,
                capturedAuth = 7,
                isLogged = { true },
                currentAuth = { currentAuth },
                currentProfiles = { currentProfiles },
                isAllowed = { true },
                isAlreadyVerified = { false },
                onPullDirectory = { pulls++ },
                refreshDirectory = { thirdCall.await() },
                onUnauthorized = { unauthorized += it },
            )
            currentAuth = 8
            thirdCall.completeExceptionally(ApiException("unauthorized", httpCode = 401))
            assertTrue(unauthorized.isEmpty())
            assertTrue(refreshState.refreshing)

            // Changing authGeneration on the same store instance resets refreshing and runs cleanly.
            assertTrue(
                refreshState.launchIfIdle(
                    scope = scope,
                    capturedProfiles = profilesB,
                    capturedAuth = 8,
                    isLogged = { true },
                    currentAuth = { currentAuth },
                    currentProfiles = { currentProfiles },
                    isAllowed = { true },
                    isAlreadyVerified = { false },
                    onPullDirectory = { pulls++ },
                    refreshDirectory = { throw ApiException("unauthorized", httpCode = 401) },
                    onUnauthorized = { unauthorized += it },
                ),
            )
            assertFalse(refreshState.refreshing)
            assertEquals(listOf(8), unauthorized)
        }

    @Test
    fun sessionAliasesFromSeparatesLinearAliasesFromForkBoundariesAndMissingEntries() {
        val parentKey = profileSessionKey("alpha", "parent-1")
        val aliasKey = profileSessionKey("alpha", "alias-1")
        val childKey = profileSessionKey("alpha", "child-1")
        val parent =
            DirectorySession(
                sessionId = parentKey,
                aliases = setOf(parentKey, aliasKey, childKey, ""),
                title = "Parent",
                startedAt = 1L,
                running = false,
                storedSessionId = parentKey,
            )
        val child =
            DirectorySession(
                sessionId = childKey,
                aliases = setOf(childKey, parentKey),
                title = "Child",
                startedAt = 2L,
                running = false,
                storedSessionId = profileSessionKey("alpha", "child-stored"),
                branchedFrom = parentKey,
                archived = true,
            )
        val directory = SessionDirectory(stored = listOf(parent))
        val archived = listOf(child)

        assertEquals(
            setOf("parent-1", "alias-1"),
            sessionAliasesFrom(directory, archived, emptyList(), "alpha", "parent-1"),
        )
        assertEquals(
            setOf("child-1", "child-stored"),
            sessionAliasesFrom(directory, archived, emptyList(), "alpha", "child-1"),
        )
        assertTrue(
            sessionAliasesFrom(directory, archived, emptyList(), "alpha", "missing").isEmpty(),
        )
    }
}
