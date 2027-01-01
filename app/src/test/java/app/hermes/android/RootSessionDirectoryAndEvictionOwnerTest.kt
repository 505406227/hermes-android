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
}
