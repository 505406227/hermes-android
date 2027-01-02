package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class RootWorkspaceLayerHostTest {
    @get:Rule val temp = TemporaryFolder()

    @Before
    fun setMain() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After
    fun resetMain() = Dispatchers.resetMain()

    private fun owner(
        profile: String = "alpha",
        server: String = "https://host.example",
        grant: Long = 10L,
    ) = TaskOwner(
        server = server,
        account = "acct-1",
        login = 3,
        authentication = 7L,
        profile = profile,
        grant = grant,
        profileEpoch = 1L to 2L,
    )

    private fun room(
        profile: String = "alpha",
        id: String = "room-1",
        name: String = "Design",
    ) = HostedGroupRoom(
        profile = profile,
        id = id,
        name = name,
        members = emptyList(),
        created = true,
        updatedAt = 100L,
    )

    private fun artifact(
        profile: String = "alpha",
        id: String = "art-1",
        sessionId: String = "sid-1",
    ) = SafeLibraryArtifact(
        id = id,
        kind = LibraryArtifactKind.ATTACHMENT,
        title = "Spec",
        subtitle = "md",
        sessionId = sessionId,
        profile = profile,
        sessionTitle = "Chat",
        timestampMs = 1_000L,
    )

    private fun tracked(
        profile: String = "alpha",
        server: String = "https://host.example",
        sessionId: String = "sid-1",
        slug: String = "report",
    ) = TrackedArtifact(
        scope =
            ArtifactSession(
                account = "acct-1",
                server = server,
                profile = profile,
                sessionId = sessionId,
            ),
        slug = slug,
        title = "Report",
        kind = ArtifactFilterKind.FILE,
        versions =
            listOf(
                ArtifactVersion(
                    versionNumber = 1,
                    contentHash = "hash-1",
                    timestampMs = 1_000L,
                    sourceKind = ArtifactSourceKind.TOOL_OUTPUT,
                ),
            ),
    )

    private fun scheduleTask(
        id: String = "job-1",
        profile: String = "alpha",
    ) = ScheduledTask(
        id = id,
        name = "Digest",
        prompt = "Summarize",
        schedule = TaskSchedule(kind = "cron", value = "0 9 * * *", display = "Daily 9am"),
        enabled = true,
        state = "idle",
        next = "",
        last = "",
        lastStatus = "",
        lastError = "",
        deliveryError = "",
        profile = profile,
    )

    private fun directorySession(
        profile: String = "alpha",
        rawId: String = "sid-1",
        aliases: Set<String> = emptySet(),
    ): DirectorySession {
        val qualified = profileSessionKey(profile, rawId)
        return DirectorySession(
            sessionId = qualified,
            aliases = aliases,
            title = "Thread",
            startedAt = 10L,
            running = false,
        )
    }

    @Test
    fun workspaceSourceProfileAndOwnerGuardsEnforceProfileAndRetention() {
        val alphaOwner = owner("alpha")
        val betaOwner = owner("beta")
        val art = artifact(profile = "alpha", id = "art-1")

        assertEquals(
            "alpha",
            workspaceSourceProfile(HermesWorkspace.Schedule(sourceProfile = "alpha")),
        )
        assertEquals(
            "alpha",
            workspaceSourceProfile(HermesWorkspace.Plans(route = ParallelRoute.Library, profile = "alpha")),
        )
        assertEquals("alpha", workspaceSourceProfile(HermesWorkspace.Library(profile = "alpha")))
        assertNull(workspaceSourceProfile(HermesWorkspace.Settings(profile = "alpha")))
        assertNull(workspaceSourceProfile(HermesWorkspace.Directory(HomeTab.Activity)))

        assertFalse(
            isSettingsOwnerMismatch(
                HermesWorkspace.Settings(profile = "alpha", requestedOwner = alphaOwner),
                retainsOwner = { it == alphaOwner },
            ),
        )
        assertTrue(
            isSettingsOwnerMismatch(
                HermesWorkspace.Settings(profile = "alpha", requestedOwner = betaOwner),
                retainsOwner = { true },
            ),
        )
        assertTrue(
            isSettingsOwnerMismatch(
                HermesWorkspace.Settings(profile = "alpha", requestedOwner = alphaOwner),
                retainsOwner = { false },
            ),
        )

        assertFalse(
            isLibraryAccessMismatch(
                HermesWorkspace.Library("alpha", "art-1", alphaOwner, art),
                retainsOwner = { it == alphaOwner },
                canReadArtifact = { it === art },
            ),
        )
        assertTrue(
            isLibraryAccessMismatch(
                HermesWorkspace.Library("alpha", "art-2", alphaOwner, art),
                retainsOwner = { true },
                canReadArtifact = { true },
            ),
        )
        assertTrue(
            isLibraryAccessMismatch(
                HermesWorkspace.Library("alpha", "art-1", alphaOwner, art),
                retainsOwner = { true },
                canReadArtifact = { false },
            ),
        )
        assertTrue(
            isScheduleOwnerMismatch(
                HermesWorkspace.Schedule(sourceProfile = "beta", requestedOwner = alphaOwner),
                retainsOwner = { true },
            ),
        )
        assertFalse(
            isScheduleOwnerMismatch(
                HermesWorkspace.Schedule(sourceProfile = "alpha", requestedOwner = alphaOwner),
                retainsOwner = { true },
            ),
        )
        assertTrue(
            canOpenTeammateTarget(
                TeammateDeliveryWait("d1", "alpha", "@alpha", "waiting", canNavigateToTarget = true),
                canDisplayProfile = { it == "alpha" },
            ),
        )
        assertFalse(
            canOpenTeammateTarget(
                TeammateDeliveryWait("d1", "alpha", "@alpha", "waiting", canNavigateToTarget = false),
                canDisplayProfile = { true },
            ),
        )
        assertFalse(
            canOpenTeammateTarget(
                TeammateDeliveryWait("d1", "alpha", "@alpha", "waiting", canNavigateToTarget = true),
                canDisplayProfile = { false },
            ),
        )
    }

    @Test
    fun canPlacePrivateDraftRequiresRecipientMatchAndExitGuards() {
        assertTrue(
            canPlacePrivateDraft(
                recipientMatches = true,
                canLeaveWorkspace = true,
                canLeavePane = true,
            ),
        )
        assertFalse(
            canPlacePrivateDraft(
                recipientMatches = false,
                canLeaveWorkspace = true,
                canLeavePane = true,
            ),
        )
        assertFalse(
            canPlacePrivateDraft(
                recipientMatches = true,
                canLeaveWorkspace = false,
                canLeavePane = true,
            ),
        )
        assertFalse(
            canPlacePrivateDraft(
                recipientMatches = true,
                canLeaveWorkspace = true,
                canLeavePane = false,
            ),
        )
    }

    @Test
    fun templateSourceDecisionAndPermissionEnforceOwnerRevocationAndUniqueRoom() {
        val alphaOwner = owner("alpha")
        val targetRoom = room(profile = "alpha", id = "room-1")
        val duplicateRoom = room(profile = "alpha", id = "room-1", name = "Duplicate")
        val qualifiedSession = profileSessionKey("alpha", "sid-1")
        val crossProfileSession = profileSessionKey("beta", "sid-1")

        var active = true
        val unscoped =
            TaskTemplate("t0", "Plain", "Hello", profile = null, room = null, session = null)
        val unscopedPermission =
            resolveTemplateSourcePermission(
                template = unscoped,
                active = { active },
                ownerForProfile = { alphaOwner },
                retains = { _, _ -> true },
                rooms = emptyList(),
                canReadRoom = { true },
                captureRoomRead = { { true } },
                captureSessionAccess = { _, _ -> { true } },
            )
        assertNotNull(unscopedPermission)
        assertTrue(unscopedPermission!!.invoke())
        active = false
        assertFalse(unscopedPermission.invoke())

        active = true
        assertEquals(
            TemplateSourceDecision.Denied,
            resolveTemplateSourceDecision(
                template =
                    TaskTemplate("t1", "Orphan", "Hello", profile = null, room = targetRoom.key),
                active = true,
                ownerForProfile = { alphaOwner },
                retains = { _, _ -> true },
                rooms = listOf(targetRoom),
                canReadRoom = { true },
            ),
        )
        assertEquals(
            TemplateSourceDecision.Denied,
            resolveTemplateSourceDecision(
                template =
                    TaskTemplate(
                        "t2",
                        "Retired",
                        "Hello",
                        profile = "alpha",
                        room = targetRoom.key,
                        ownerRetired = true,
                    ),
                active = true,
                ownerForProfile = { alphaOwner },
                retains = { _, _ -> true },
                rooms = listOf(targetRoom),
                canReadRoom = { true },
            ),
        )
        assertEquals(
            TemplateSourceDecision.Denied,
            resolveTemplateSourceDecision(
                template =
                    TaskTemplate(
                        "t3",
                        "CrossProfile",
                        "Hello",
                        profile = "alpha",
                        room = null,
                        session = crossProfileSession,
                    ),
                active = true,
                ownerForProfile = { alphaOwner },
                retains = { _, _ -> true },
                rooms = emptyList(),
                canReadRoom = { true },
            ),
        )
        assertEquals(
            TemplateSourceDecision.Denied,
            resolveTemplateSourceDecision(
                template =
                    TaskTemplate("t4", "DupRoom", "Hello", profile = "alpha", room = targetRoom.key),
                active = true,
                ownerForProfile = { alphaOwner },
                retains = { _, _ -> true },
                rooms = listOf(targetRoom, duplicateRoom),
                canReadRoom = { true },
            ),
        )

        var retainsOwner = true
        var sessionAllowed = true
        var roomAllowed = true
        val scopedTemplate =
            TaskTemplate(
                id = "t5",
                name = "Scoped",
                body = "Run",
                profile = "alpha",
                room = targetRoom.key,
                session = qualifiedSession,
            )
        val scopedPermission =
            resolveTemplateSourcePermission(
                template = scopedTemplate,
                active = { true },
                ownerForProfile = { if (it == "alpha") alphaOwner else null },
                retains = { requested, sid ->
                    requested == alphaOwner && retainsOwner && (sid == null || sid == "sid-1")
                },
                rooms = listOf(targetRoom),
                canReadRoom = { it === targetRoom },
                captureRoomRead = { { roomAllowed } },
                captureSessionAccess = { profile, sid ->
                    assertEquals("alpha", profile)
                    assertEquals("sid-1", sid)
                    ({ sessionAllowed })
                },
            )
        assertNotNull(scopedPermission)
        assertTrue(scopedPermission!!.invoke())

        sessionAllowed = false
        assertFalse(scopedPermission.invoke())
        sessionAllowed = true

        roomAllowed = false
        assertFalse(scopedPermission.invoke())
        roomAllowed = true

        retainsOwner = false
        assertFalse(scopedPermission.invoke())
    }

    @Test
    fun paletteOpenPreconditionsShortCircuitRevocationAndPendingEdits() {
        var permissionEvaluated = false
        assertEquals(
            PALETTE_RECORD_CHANGED_MESSAGE,
            validatePaletteOpenPreconditions(
                retainsOwner = false,
                permissionCheck = {
                    permissionEvaluated = true
                    true
                },
                minimal = false,
                canListSessions = true,
                canLeaveWorkspace = true,
                canLeavePane = true,
            ),
        )
        assertFalse(permissionEvaluated)

        assertEquals(
            PALETTE_RECORD_CHANGED_MESSAGE,
            validatePaletteOpenPreconditions(
                retainsOwner = true,
                permissionCheck = { false },
                minimal = false,
                canListSessions = true,
                canLeaveWorkspace = true,
                canLeavePane = true,
            ),
        )
        assertEquals(
            PALETTE_RECORD_CHANGED_MESSAGE,
            validatePaletteOpenPreconditions(
                retainsOwner = true,
                permissionCheck = null,
                minimal = true,
                canListSessions = true,
                canLeaveWorkspace = true,
                canLeavePane = true,
            ),
        )
        assertEquals(
            PALETTE_PENDING_EDIT_MESSAGE,
            validatePaletteOpenPreconditions(
                retainsOwner = true,
                permissionCheck = { true },
                minimal = false,
                canListSessions = true,
                canLeaveWorkspace = true,
                canLeavePane = false,
            ),
        )
        assertNull(
            validatePaletteOpenPreconditions(
                retainsOwner = true,
                permissionCheck = { true },
                minimal = false,
                canListSessions = true,
                canLeaveWorkspace = true,
                canLeavePane = true,
            ),
        )
    }

    @Test
    fun paletteRecordRouteValidatorsRejectStaleOwnersDuplicatesAndIdentityDrift() {
        val alphaOwner = owner("alpha")
        val betaOwner = owner("beta")
        val row = directorySession("alpha", "sid-1", aliases = setOf(profileSessionKey("alpha", "alias-1")))
        val rowClone = row.copy()

        assertTrue(isPaletteMessageOwnerValid(alphaOwner, alphaOwner))
        assertFalse(isPaletteMessageOwnerValid(betaOwner, alphaOwner))

        assertTrue(
            isPaletteSessionRowValid(
                row = row,
                profile = "alpha",
                directorySessions = listOf(row),
                isSessionHidden = { _, _ -> false },
            ),
        )
        assertFalse(
            isPaletteSessionRowValid(
                row = row,
                profile = "beta",
                directorySessions = listOf(row),
                isSessionHidden = { _, _ -> false },
            ),
        )
        assertFalse(
            isPaletteSessionRowValid(
                row = row,
                profile = "alpha",
                directorySessions = listOf(row, rowClone),
                isSessionHidden = { _, _ -> false },
            ),
        )
        assertFalse(
            isPaletteSessionRowValid(
                row = row,
                profile = "alpha",
                directorySessions = listOf(row),
                isSessionHidden = { _, id -> id == "alias-1" },
            ),
        )
        assertTrue(isPaletteSessionHistoryValid(hasHistory = false, resolvedLocalPresent = false, null, alphaOwner))
        assertFalse(isPaletteSessionHistoryValid(hasHistory = true, resolvedLocalPresent = true, betaOwner, alphaOwner))
        assertTrue(isPaletteSessionHistoryValid(hasHistory = true, resolvedLocalPresent = true, alphaOwner, alphaOwner))

        assertTrue(isPaletteSessionTargetValid("sid-1", { true }, { true }))
        assertFalse(isPaletteSessionTargetValid("", { true }, { true }))
        assertFalse(isPaletteSessionTargetValid(profileSessionKey("alpha", "sid-1"), { true }, { true }))
        assertFalse(isPaletteSessionTargetValid("sid-1", { true }, { false }))

        assertTrue(
            isPaletteSessionOpenStillValid(
                currentRow = row,
                expectedRow = row,
                targetBotProfile = "alpha",
                profile = "alpha",
                denied = false,
                stale = false,
                localMatchesTarget = true,
                retainsSession = { true },
            ),
        )
        assertFalse(
            isPaletteSessionOpenStillValid(
                currentRow = row,
                expectedRow = row,
                targetBotProfile = "alpha",
                profile = "alpha",
                denied = false,
                stale = true,
                localMatchesTarget = true,
                retainsSession = { true },
            ),
        )

        val currentRoom = room("alpha", "room-1")
        val copiedRoom = currentRoom.copy()
        assertTrue(isPaletteGroupRoomValid(currentRoom, "alpha", listOf(currentRoom)) { true })
        assertFalse(isPaletteGroupRoomValid(copiedRoom, "alpha", listOf(currentRoom)) { true })
        assertFalse(isPaletteGroupRoomValid(currentRoom, "beta", listOf(currentRoom)) { true })
        assertFalse(isPaletteGroupRoomValid(currentRoom, "alpha", listOf(currentRoom)) { false })

        val listing = ProjectListing(MobileProject("alpha", "proj-1", "Main", false, "", emptyList()))
        val copiedListing = listing.copy()
        assertTrue(
            isPaletteProjectListingValid(
                listing = listing,
                profile = "alpha",
                ownerGrant = 10L,
                visibleProfiles = setOf("alpha"),
                grants = mapOf("alpha" to 10L),
                entries = listOf(listing),
            ),
        )
        assertFalse(
            isPaletteProjectListingValid(
                listing = copiedListing,
                profile = "alpha",
                ownerGrant = 10L,
                visibleProfiles = setOf("alpha"),
                grants = mapOf("alpha" to 10L),
                entries = listOf(listing),
            ),
        )
        assertFalse(
            isPaletteProjectListingValid(
                listing = listing,
                profile = "alpha",
                ownerGrant = 9L,
                visibleProfiles = setOf("alpha"),
                grants = mapOf("alpha" to 10L),
                entries = listOf(listing),
            ),
        )
        val nullableGrants: Map<String, Long?> = mapOf("alpha" to null)
        assertFalse(
            isPaletteProjectListingValid(
                listing = listing,
                profile = "alpha",
                ownerGrant = 10L,
                visibleProfiles = listOf("alpha").toSet(),
                grants = nullableGrants.mapNotNull { (k, v) -> v?.let { k to it } }.toMap(),
                entries = listOf(listing),
            ),
        )

        val art = artifact("alpha", "art-1")
        assertTrue(isPaletteArtifactValid(art, "alpha") { it === art })
        assertFalse(isPaletteArtifactValid(art, "beta") { true })
        assertFalse(isPaletteArtifactValid(art, "alpha") { false })

        val trackedWithSlash = tracked(profile = "alpha", server = "https://host.example/", sessionId = "sid-1")
        assertTrue(
            isPaletteTrackedArtifactValid(
                item = trackedWithSlash,
                owner = alphaOwner,
                retainsSession = { requested, sid -> requested == alphaOwner && sid == "sid-1" },
                trackerCurrent = { _, _ -> true },
            ),
        )
        assertFalse(
            isPaletteTrackedArtifactValid(
                item = tracked(profile = "alpha", server = "https://other.example", sessionId = "sid-1"),
                owner = alphaOwner,
                retainsSession = { _, _ -> true },
                trackerCurrent = { _, _ -> true },
            ),
        )
        assertFalse(
            isPaletteTrackedArtifactValid(
                item = trackedWithSlash,
                owner = alphaOwner,
                retainsSession = { _, _ -> true },
                trackerCurrent = { _, _ -> false },
            ),
        )

        val job = scheduleTask("job-1", "alpha")
        assertTrue(isPaletteScheduleTaskValid(job, { false }, { listOf(job) }))
        assertFalse(isPaletteScheduleTaskValid(job, { true }, { listOf(job) }))
        assertFalse(isPaletteScheduleTaskValid(job, { false }, { listOf(job.copy(name = "Renamed")) }))
    }

    private fun searchFixture(generation: Int = 7): Triple<ChatState, MobileNavigation, RootSearchNavigationState> {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val state =
            ChatState(ComposerDraftStore(prefs)).apply {
                logged = true
                authGeneration = generation
            }
        val navigation = MobileNavigation(HomePage.Messages, "acct-1", generation)
        val searchState = RootSearchNavigationState(state, LocalSessionSearch.forTesting())
        return Triple(state, navigation, searchState)
    }

    @Test
    fun rootSearchNavigationStateOwnsProjectCatalogAndPaletteConversation() {
        val (state, _, searchState) = searchFixture()
        val catalogA = InboxProjects(mapOf("alpha" to 10L), listOf("alpha"))
        val catalogB = InboxProjects(mapOf("alpha" to 11L), listOf("alpha"))

        searchState.bindProjectCatalog(catalogA)
        assertSame(catalogA, searchState.projectCatalog)
        searchState.bindProjectCatalog(catalogB)
        searchState.clearProjectCatalog(catalogA)
        assertSame(catalogB, searchState.projectCatalog)
        searchState.clearProjectCatalog(catalogB)
        assertNull(searchState.projectCatalog)

        val other = SessionState("other")
        searchState.markPaletteConversation(state.current)
        assertFalse(searchState.consumePaletteConversation(other))
        assertSame(state.current, searchState.paletteConversation)
        assertTrue(searchState.consumePaletteConversation(state.current))
        assertNull(searchState.paletteConversation)
        assertFalse(searchState.consumePaletteConversation(state.current))
        searchState.markPaletteConversation(other)
        searchState.clearPaletteConversation()
        assertNull(searchState.paletteConversation)
    }

    @Test
    fun searchOriginFlowsCoverBlockedTabChatRoundTripAndOrdinarySearch() {
        val (state, navigation, searchState) = searchFixture(generation = 7)
        val detach = navigation.bindSearchOriginClearer(searchState::clearHistorySearchOrigin)
        var drawerClosed = 0

        // (a) Refused leave does not open search or alter origin; blocked tab switch keeps origin intact.
        assertFalse(
            searchState.openHistorySearch(
                query = "blocked",
                sessionQuery = null,
                navigation = navigation,
                current = state.current,
                canLeave = false,
                onOpened = { drawerClosed++ },
            ),
        )
        assertEquals(HomePage.Messages, navigation.page)
        assertNull(searchState.historySearchOrigin)
        assertEquals(0, drawerClosed)

        assertTrue(
            searchState.openHistorySearch(
                query = "first",
                sessionQuery = null,
                navigation = navigation,
                current = state.current,
                canLeave = true,
                onOpened = { drawerClosed++ },
            ),
        )
        val paletteOrigin = requireNotNull(searchState.historySearchOrigin)
        assertEquals(HomePage.Messages, paletteOrigin.page)
        assertEquals(HomePage.Search, navigation.page)
        assertEquals(1, drawerClosed)

        // (b) Search -> chat -> back to search preserves origin for exactly one restore.
        navigation.chat()
        assertEquals(HomePage.Chat, navigation.page)
        assertSame(paletteOrigin, searchState.historySearchOrigin)
        navigation.backFromChat()
        assertEquals(HomePage.Search, navigation.page)
        assertSame(paletteOrigin, searchState.takeHistorySearchOrigin(navigation))
        assertNull(searchState.takeHistorySearchOrigin(navigation))

        // (c) Palette -> search -> accepted tab switch -> ordinary search -> Back never restores old palette.
        assertTrue(
            searchState.openHistorySearch(
                query = "stale",
                sessionQuery = null,
                navigation = navigation,
                current = state.current,
                canLeave = true,
            ),
        )
        searchState.clearHistorySearchOrigin()
        navigation.selectTab(HomeTab.Conversations, "alpha")
        assertNull(searchState.historySearchOrigin)

        searchState.requestHistorySearch(HistorySearchRequest("leftover"))
        searchState.markPaletteConversation(state.current)
        searchState.openOrdinarySearch(navigation)
        assertEquals(HomePage.Search, navigation.page)
        assertNull(searchState.historySearchOrigin)
        assertNull(searchState.requestedHistorySearch)
        assertNull(searchState.paletteConversation)
        assertNull(searchState.takeHistorySearchOrigin(navigation))

        // Generation mismatch consumes unconditionally without returning stale origin.
        assertTrue(
            searchState.openHistorySearch(
                query = "gen",
                sessionQuery = null,
                navigation = navigation,
                current = state.current,
                canLeave = true,
            ),
        )
        assertNull(searchState.takeHistorySearchOrigin(MobileNavigation(HomePage.Search, "acct-1", generation = 8)))
        assertNull(searchState.historySearchOrigin)

        // Leaving HomePage.Search via openProjects clears origin synchronously.
        navigation.page = HomePage.Messages
        assertTrue(
            searchState.openHistorySearch(
                query = "proj",
                sessionQuery = null,
                navigation = navigation,
                current = state.current,
                canLeave = true,
            ),
        )
        navigation.openProjects()
        assertEquals(HomePage.Projects, navigation.page)
        assertNull(searchState.historySearchOrigin)
        detach()
    }

    @Test
    fun openPaletteProjectRefusesWhenPaneCannotLeaveWithoutRequestingOrNavigating() {
        val (_, navigation, searchState) = searchFixture(generation = 7)
        val alphaOwner = owner("alpha", grant = 10L)
        val listingB = ProjectListing(MobileProject("alpha", "proj-b", "B", false, "", emptyList()))
        val catalog = InboxProjects(mapOf("alpha" to 10L), listOf("alpha")).apply { entries = listOf(listingB) }
        searchState.bindProjectCatalog(catalog)
        navigation.page = HomePage.Chat
        val scheduleNavigation = ScheduleNavigation()
        val detach = scheduleNavigation.attach(inPane = true, ScheduleNavigation.Destination({ false }, { true }))

        val refused =
            openPaletteProjectIfAllowed(
                proof = PaletteProof.Project(listingB),
                owner = alphaOwner,
                retainsOwner = true,
                minimal = false,
                canListSessions = true,
                scheduleNavigation = scheduleNavigation,
                searchState = searchState,
                navigation = navigation,
            )
        assertEquals(PALETTE_PENDING_EDIT_MESSAGE, refused)
        assertNull(navigation.requestedProject)
        assertEquals(HomePage.Chat, navigation.page)

        detach()
        val accepted =
            openPaletteProjectIfAllowed(
                proof = PaletteProof.Project(listingB),
                owner = alphaOwner,
                retainsOwner = true,
                minimal = false,
                canListSessions = true,
                scheduleNavigation = scheduleNavigation,
                searchState = searchState,
                navigation = navigation,
            )
        assertNull(accepted)
        assertSame(listingB, navigation.requestedProject?.listing)
        assertEquals(HomePage.Projects, navigation.page)
    }

    @Test
    fun isDirectedProjectAllowedChecksVisibilityGrantAuthAndListingIdentity() {
        val alphaOwner = owner("alpha", grant = 10L)
        val listing = ProjectListing(MobileProject("alpha", "proj-1", "One", false, "", emptyList()))
        val directed = DirectedProject(alphaOwner, listing)
        val grants = mapOf<String, Long?>("alpha" to 10L)

        assertTrue(isDirectedProjectAllowed(directed, listOf("alpha"), grants, 7L, listOf(listing)))
        assertFalse(isDirectedProjectAllowed(directed, emptyList(), grants, 7L, listOf(listing)))
        assertFalse(
            isDirectedProjectAllowed(
                DirectedProject(owner("beta", grant = 10L), listing),
                listOf("alpha"),
                grants,
                7L,
                listOf(listing),
            ),
        )
        assertFalse(isDirectedProjectAllowed(directed, listOf("alpha"), mapOf("alpha" to 9L), 7L, listOf(listing)))
        assertFalse(isDirectedProjectAllowed(directed, listOf("alpha"), mapOf("alpha" to null), 7L, listOf(listing)))
        assertFalse(isDirectedProjectAllowed(directed, listOf("alpha"), grants, 8L, listOf(listing)))
        assertFalse(isDirectedProjectAllowed(directed, listOf("alpha"), grants, 7L, listOf(listing.copy())))
        assertFalse(isDirectedProjectAllowed(directed, listOf("alpha"), grants, 7L, listOf(listing, listing.copy())))
    }

    private class TestDevice(
        private val files: File,
        private val cache: File,
    ) : ContextWrapper(null) {
        private val backing = DeliveryPersistenceTest.Device(files)

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = files

        override fun getCacheDir(): File = cache

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences = backing.getSharedPreferences(name, mode)
    }

    private fun testSessionNavigation(
        state: ChatState,
        scope: CoroutineScope,
        directoryRouter: DirectorySessionRouter,
        groups: HostedGroups,
        access: RootSessionAccessPolicy,
        revealed: () -> Unit,
    ): SessionNavigationCoordinator =
        SessionNavigationCoordinator(
            state = state,
            scope = scope,
            directoryRouter = directoryRouter,
            access =
                object : SessionNavigationAccess {
                    override fun nextRoute(): String? = access.nextRoute()

                    override fun canStartChat(profile: String?): Boolean = access.canChat(profile)

                    override fun canDisplayProfile(profile: String?): Boolean = access.canDisplayProfile(profile)

                    override fun canListSessions(profile: String?): Boolean = access.canListSessions(profile)

                    override fun isSessionDenied(session: SessionState): Boolean = access.isSessionDenied(session)

                    override fun isPhysicalDenied(
                        profile: String?,
                        sessionId: String?,
                    ): Boolean = false

                    override fun crossesForkBoundary(session: SessionState): Boolean = access.crossesForkBoundary(session)
                },
            persistence =
                object : SessionNavigationPersistence {
                    override fun persist(): Boolean = true

                    override fun quarantineForkSession(session: SessionState) = Unit
                },
            groups =
                object : SessionNavigationGroups {
                    override fun bind(
                        draftKey: String,
                        room: HostedGroupRoom,
                    ) = groups.bind(draftKey, room)

                    override fun roomForDraft(draftKey: String): HostedGroupRoom? = groups.roomForDraft(draftKey)
                },
            reading =
                object : SessionNavigationReading {
                    override fun hydrate(
                        session: SessionState,
                        touch: Boolean,
                    ) = Unit

                    override fun touch(session: SessionState) = Unit

                    override fun saveNow(session: SessionState) = Unit

                    override fun enteringRead(entry: ConversationReads.Entry) = Unit
                },
            sync =
                object : SessionNavigationSync {
                    override fun requestHistory(session: SessionState) = Unit

                    override fun watchSubagents(session: SessionState) = Unit

                    override fun observeDirectorySession(session: SessionState) = Unit

                    override suspend fun reconcileObservedCheckpoint(
                        session: SessionState,
                        profile: String,
                        authGen: Int,
                        current: () -> Boolean,
                    ): ObservationReconcileOutcome = ObservationReconcileOutcome.Unconfirmed
                },
            destination =
                object : SessionNavigationDestination {
                    override fun selectBotProfile(profile: String) = Unit

                    override fun setNextProfile(profile: String?) = Unit

                    override fun setRequestedLocation(location: TimelineLocation?) = Unit

                    override fun setBotReturn(returnTo: HermesWorkspace.Settings?) = Unit

                    override fun revealDestinationChat() = revealed()
                },
        )

    private fun testParityRootState(
        device: Context,
        api: Api,
        accountKey: String,
        navigation: MobileNavigation,
    ): ParityRootState {
        val grantStore = MobileGrantStore(InMemoryMobileGrantStorage())
        val consentStore = RichEmbedConsentStore()
        return ParityRootState(
            navigation = navigation,
            serverRequestRouter = ServerRequestRouter(),
            webPreviewHost = WebPreviewHostController(),
            commandPaletteController =
                CommandPaletteController(
                    usageTracker = CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore()),
                    onDispatchTarget = { _, _ -> },
                ),
            errorRecoveryController =
                ErrorRecoveryController(
                    RetryAfterScheduler(
                        store = InMemoryRetryAfterTaskStore(),
                        backend = NoOpRetryAfterBackgroundBackend,
                    ),
                ),
            onboardingStore = OnboardingStore(device.accountPreferences("onboarding", accountKey), accountKey),
            mobileGrantStore = grantStore,
            mobileCoordinator = MobileExecutionCoordinator(grantStore),
            richEmbedConsentStore = consentStore,
            richEmbedMetadataClient = RichEmbedMetadataClient(consentStore, services = api.services),
            transcriptPlaybackMemory = TranscriptPlaybackMemory(),
            artifactTracker = ArtifactDiscoveryTracker(device, accountKey),
            capabilityClient = CapabilityManagementClient(api.origin, api.authenticatedHttpClient, { api.identity }),
            memoryClient = MemoryEditorClient(api.origin, api.authenticatedHttpClient, { api.identity }),
            keepAwakeController =
                KeepAwakeController(
                    object : PhoneKeepAwakeBackend {
                        override fun acquirePartialCpuLock(timeoutMs: Long): Boolean = true

                        override fun releasePartialCpuLock() = Unit

                        override fun readBatteryStatus(): BatteryStatusSnapshot = BatteryStatusSnapshot()
                    },
                ),
            agentProgressProjector = AgentProgressProjector(),
            agentProgressPublisher = AgentProgressNotificationPublisher(device),
            chatStatusBarConfigStore = ChatStatusBarConfigStore(device.accountPreferences("status", accountKey)),
        )
    }

    @Test
    fun authorizedCronTargetsFiltersCreatedVisibleReadableRooms() {
        val account = "w5-5-targets-${UUID.randomUUID()}"
        val device = DeliveryPersistenceTest.Device(temp.newFolder())
        val createdAlpha = room(profile = "alpha", id = "room-created", name = "Alpha Ready")
        val draftAlpha = room(profile = "alpha", id = "room-draft", name = "Alpha Draft").copy(created = false)
        val createdBeta = room(profile = "beta", id = "room-beta", name = "Beta Hidden")
        val snapshots = HostedGroupSnapshots(device, account)
        snapshots.saveRooms("alpha", listOf(createdAlpha, draftAlpha))
        snapshots.saveRooms("beta", listOf(createdBeta))
        val groups = HostedGroups(device, account) { error("No gateway") }

        assertEquals(
            listOf(CronRoomDeliveryOption(roomId = "room-created", hostProfile = "alpha", roomName = "Alpha Ready")),
            groups.authorizedCronTargets { it == "alpha" },
        )
        assertEquals(emptyList<CronRoomDeliveryOption>(), groups.authorizedCronTargets { false })
    }

    @Test
    fun rootWorkspaceLayerHostOmitsLoggedParameter() {
        val hostClass = Class.forName("app.hermes.android.RootWorkspaceLayerHostKt")
        val methods = hostClass.declaredMethods.filter { it.name == "RootWorkspaceLayerHost" }
        assertTrue(methods.isNotEmpty())
        val requiredParams =
            setOf(
                "app.hermes.android.AccountIdentityHandle",
                "app.hermes.android.WorkspaceSessionHandle",
                "app.hermes.android.DirectoryReadHandle",
                "app.hermes.android.CollaborationStoresHandle",
                "app.hermes.android.MainActivity",
                "app.hermes.android.RootHomeNavigationOwner",
                "app.hermes.android.RootForkHost",
                "app.hermes.android.RootResultAndInboxHost",
                "app.hermes.android.GroupAndWorkgroupState",
                "app.hermes.android.WorkspaceTaskPreviewController",
                "app.hermes.android.RootMessageFeedController",
                "app.hermes.android.RootForegroundHandoffHost",
            )
        val forbiddenParams =
            setOf(
                "app.hermes.android.RootAccountRuntime",
                "app.hermes.android.MobileNavigation",
                "app.hermes.android.ScheduleNavigation",
                "app.hermes.android.SessionNavigationCoordinator",
                "app.hermes.android.ParityRootState",
                "app.hermes.android.DashboardSessions",
                "app.hermes.android.LoginTabs",
                "app.hermes.android.HermesThemePreferences",
                "app.hermes.android.ParallelPlanSubmitter",
                "app.hermes.android.ApprovalJobSelectionStore",
                "app.hermes.android.AgentQuickPanelNavigationActions",
                "app.hermes.android.LibraryActions",
                "java.util.Set",
            )
        methods.forEach { method ->
            assertFalse(method.parameterTypes.any { it == Boolean::class.javaPrimitiveType })
            val paramNames = method.parameterTypes.map { it.name }.toSet()
            requiredParams.forEach { expected ->
                assertTrue("Expected $expected on RootWorkspaceLayerHost", expected in paramNames)
            }
            forbiddenParams.forEach { forbidden ->
                assertFalse("Unexpected $forbidden on RootWorkspaceLayerHost", forbidden in paramNames)
            }
        }
        assertTrue(hostClass.declaredMethods.none { it.name == "RootWorkspaceLayerHost\$default" })
        assertTrue(runCatching { Class.forName("app.hermes.android.WorkspaceDirectoryLocals") }.isFailure)
        assertTrue(runCatching { Class.forName("app.hermes.android.WorkspaceSettingsLocals") }.isFailure)
    }

    @Test
    fun rootPaletteRecordRouterPlacesDraftWithoutSetNextProfileAndReadsMinimalLive() =
        runTest(UnconfinedTestDispatcher()) {
            withDashboardTestApi { _, api ->
                val filesDir = temp.newFolder("palette-files")
                val cacheDir = temp.newFolder("palette-cache")
                val device = TestDevice(filesDir, cacheDir)
                val account = "w6-5-palette-${UUID.randomUUID()}"
                val prefs = device.getSharedPreferences("prefs", Context.MODE_PRIVATE)
                val scope = CoroutineScope(UnconfinedTestDispatcher())
                val state =
                    ChatState(ComposerDraftStore(prefs)).apply {
                        logged = true
                        authGeneration = 7
                    }
                val profiles =
                    BotProfileStore(
                        client = BotProfileClient(api.nativeGateway),
                        loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
                        dispatcher = UnconfinedTestDispatcher(),
                    )
                val createdRoom = room(profile = "alpha", id = "room-1", name = "Design")
                HostedGroupSnapshots(device, account).saveRooms("alpha", listOf(createdRoom))
                val groups = HostedGroups(device, account) { api.nativeGateway.forSession(it) }
                try {
                    runBlocking { profiles.refreshDirectory() }
                    val botPreferences = BotProfilePreferences(prefs, account)
                    botPreferences.setUsageMode(UsageMode.Standard)
                    val sprint =
                        SprintWorkspaceController(
                            context = device,
                            api = api,
                            accountKey = account,
                            scope = scope,
                            currentAuthGeneration = { state.authGeneration },
                            isLogged = { state.logged },
                        )
                    val wave2 =
                        Wave2WorkspaceController(
                            context = device,
                            api = api,
                            sprint = sprint,
                            accountKey = account,
                            scope = scope,
                            currentAuthGeneration = { state.authGeneration },
                            isLogged = { state.logged },
                            isProfileAllowed = { true },
                            directoryGrant = profiles::avatarGrant,
                        )
                    val taskAccess = TaskAccess(api, state, profiles, sprint)
                    val personalAccess = PersonalSessionAccess(prefs) { emptySet() }
                    val readingPositions = ChatReadingPositionStore(prefs, account)
                    val inputHistories = ComposerHistoryBook(device, account, api)
                    val access =
                        RootSessionAccessPolicy(
                            state = state,
                            profiles = profiles,
                            botPreferences = botPreferences,
                            groups = groups,
                            readingPositions = readingPositions,
                            inputHistories = inputHistories,
                        ).apply { bindDirectoryOwners(sprint, personalAccess, taskAccess) }
                    val navigation = MobileNavigation(HomePage.Chat, account, state.authGeneration)
                    val scheduleNavigation = ScheduleNavigation()
                    val directoryRouter =
                        DirectorySessionRouter(
                            state = state,
                            archivedEntries = access::currentArchivedEntries,
                            forkLinks = { state.knownForkLinks },
                            routinesSnapshots = { sprint.routinesSnapshots },
                            isProfileActive = access::canDisplayProfile,
                            canListSessions = access::canListSessions,
                            isSessionDenied = access::isSessionDenied,
                            isPhysicalDenied = taskAccess::sessionHidden,
                        )
                    var reveals = 0
                    val sessionNavigation =
                        testSessionNavigation(state, scope, directoryRouter, groups, access) { reveals++ }
                    val parity = testParityRootState(device, api, account, navigation)
                    val persistence =
                        WorkspacePersistenceCoordinator(
                            prefs = prefs,
                            accountKey = account,
                            isLogged = { state.logged },
                            isRestored = { true },
                            currentSession = { state.current },
                            composerSession = { state.composer },
                            sessionOrder = { state.order },
                            sessions = { state.sessions },
                            saveReadingPosition = {},
                            returningCheckpoints = { emptySet() },
                            commitReturnedDraftsIfWaiting = { null },
                        )
                    val accountLibrary =
                        AccountLibrary(
                            controller = wave2,
                            groups = groups,
                            current = { state.logged },
                            canDisplay = access::canDisplayProfile,
                            denied = taskAccess::sessionHidden,
                            aliases = access::sessionAliases,
                        )
                    val alphaOwner = requireNotNull(taskAccess.owner("alpha"))
                    state.composer.botProfile = "alpha"
                    val slot = state.privateDraftSlot("alpha")
                    state.composer.bindDraft(state.drafts, slot)
                    val recipient = PrivateDraftRecipient(alphaOwner, groups.attachmentScope(slot), state.composer)
                    val router =
                        RootPaletteRecordRouter(
                            state = state,
                            navigation = navigation,
                            sessionNavigation = sessionNavigation,
                            scheduleNavigation = scheduleNavigation,
                            taskAccess = taskAccess,
                            access = access,
                            sprint = sprint,
                            wave2 = wave2,
                            groups = groups,
                            parity = parity,
                            workspaces = WorkspaceReadStores(device, account),
                            accountLibrary = accountLibrary,
                            botPreferences = botPreferences,
                            persistence = persistence,
                            directoryRouter = directoryRouter,
                            attachmentIntake =
                                AttachmentIntake(state, ComposerAttachmentStore(device)) { _, _ -> true },
                            privateDraftRecipient = { if (it == "alpha") recipient else null },
                            localSnapshot = { UnreadSnapshot() },
                            revealDestinationChat = { reveals++ },
                            searchState = RootSearchNavigationState(state, LocalSessionSearch.forTesting()),
                        )

                    assertTrue(router.placePrivateDraft(recipient, "hello draft", emptyList()))
                    assertEquals("alpha", botPreferences.activeProfile)
                    assertEquals("alpha", state.nextBot)
                    assertSame(state.composer, state.current)
                    assertEquals(1, reveals)

                    val loadedRoom = groups.rooms.single { it.key == createdRoom.key }
                    assertNull(router.openPaletteRecord(PaletteProof.Group(loadedRoom), alphaOwner))
                    assertEquals(2, reveals)

                    botPreferences.setUsageMode(UsageMode.Minimal)
                    assertEquals(
                        PALETTE_RECORD_CHANGED_MESSAGE,
                        router.openPaletteRecord(PaletteProof.Group(loadedRoom), alphaOwner),
                    )
                    assertEquals(2, reveals)
                } finally {
                    scope.cancel()
                    state.appScope.cancel()
                    groups.close()
                    profiles.close()
                }
            }
        }
}
