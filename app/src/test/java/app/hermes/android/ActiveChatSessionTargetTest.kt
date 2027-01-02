package app.hermes.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class ActiveChatSessionTargetTest {
    @get:Rule val temp = TemporaryFolder()

    private val profile = "rose"
    private var roster = listOf(profile, "other")
    private val origin = "https://example.invalid/".toHttpUrl()
    private val client = OkHttpClient.Builder().addInterceptor { error("No network") }.build()
    private val auth =
        HermesNativeAuth(
            origin,
            client,
            object : NativeCredentialStore {
                override fun read() = NativeCredentials("test", "fixture", 4_000_000_000L, "local-reader")

                override fun write(credentials: NativeCredentials?) = error("No credential changes")
            },
        )

    private class NoopHistorySearch : SessionHistorySearch {
        override fun beginHistoryRead(
            storedId: String,
            offset: Int,
        ) = TranscriptPreviewRead(storedId, offset, TranscriptPreviewPass(), true)

        override fun forgetSession(
            scope: CoroutineScope,
            storedId: String,
        ) = Unit

        override suspend fun restoreKnownNotices(
            storedId: String,
            messages: List<SessionMessage>,
        ) = messages

        override suspend fun recordHistory(
            storedId: String,
            messages: List<SessionMessage>,
            latestPageHasMore: Boolean,
            read: TranscriptPreviewRead,
        ) = Unit
    }

    private lateinit var api: Api
    private lateinit var account: String
    private lateinit var device: DeliveryPersistenceTest.Device
    private lateinit var prefs: ChatReadingPositionStoreTest.InMemoryReadingPrefs
    private lateinit var profiles: BotProfileStore
    private lateinit var botPreferences: BotProfilePreferences
    private lateinit var state: ChatState
    private lateinit var sprint: SprintWorkspaceController
    private lateinit var groups: HostedGroups
    private lateinit var personalAccess: PersonalSessionAccess
    private lateinit var taskAccess: TaskAccess
    private lateinit var access: RootSessionAccessPolicy
    private lateinit var historyLoader: SessionHistoryLoader
    private lateinit var session: SessionState

    @Before
    fun setup() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        roster = listOf(profile, "other")
        api = Api(origin, client, auth)
        account = "w6-target-${UUID.randomUUID()}"
        device = DeliveryPersistenceTest.Device(temp.newFolder())
        prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("No profile requests") },
                loadDirectory = { NativeProfileDirectory(roster.first(), roster) },
                dispatcher = Dispatchers.Unconfined,
            )
        runBlocking { profiles.refreshDirectory() }
        botPreferences = BotProfilePreferences(prefs, account)
        state = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
        sprint =
            SprintWorkspaceController(
                device,
                api,
                account,
                state.appScope,
                { state.authGeneration },
                { state.logged },
            )
        groups = HostedGroups(device, account) { error("No gateway") }
        personalAccess = PersonalSessionAccess(prefs, recoverSources = { emptySet() })
        taskAccess = TaskAccess(api, state, profiles, sprint, personalAccess)
        access =
            RootSessionAccessPolicy(
                state = state,
                profiles = profiles,
                botPreferences = botPreferences,
                groups = groups,
                readingPositions = ChatReadingPositionStore(prefs, account),
                inputHistories = ComposerHistoryBook(device, account, api),
            ).apply {
                bindDirectoryOwners(sprint, personalAccess, taskAccess)
            }
        historyLoader =
            SessionHistoryLoader(
                api = api,
                state = state,
                scope = state.appScope,
                authGeneration = state.authGeneration,
                localSearch = NoopHistorySearch(),
                canDisplayProfile = access::canDisplayProfile,
                onUnauthorized = {},
                archivedEntries = { sprint.archivedEntries.values.flatten() },
            )
        session = state.trackSession("sid-1", profile, fromNativeCreate = true)
        state.currentKey = session.key
    }

    @After
    fun tearDown() {
        if (::groups.isInitialized) groups.close()
        if (::state.isInitialized) state.appScope.cancel()
        if (::profiles.isInitialized) profiles.close()
        if (::api.isInitialized) api.deactivate()
        Dispatchers.resetMain()
    }

    private fun refreshRoster(next: List<String>) {
        roster = next
        runBlocking { profiles.refreshDirectory() }
    }

    private fun buildTarget(
        session: SessionState = this.session,
        capturedAuth: Int = state.authGeneration,
        profile: String? = session.botProfile,
        room: HostedGroupRoom? = null,
        minimal: Boolean = false,
        showVerifiedHistory: Boolean = true,
        showSessionHistory: Boolean = true,
        isPrivateAuthority: Boolean = true,
        policy: RootSessionAccessPolicy = access,
        crossesForkBoundary: (SessionState) -> Boolean = historyLoader::crossesForkBoundary,
    ): ActiveChatSessionTarget =
        ActiveChatSessionTarget(
            state = state,
            session = session,
            capturedAuth = capturedAuth,
            profile = profile,
            room = room,
            minimal = minimal,
            showVerifiedHistory = showVerifiedHistory,
            showSessionHistory = showSessionHistory,
            isPrivateAuthority = isPrivateAuthority,
            access = policy,
            crossesForkBoundary = crossesForkBoundary,
        )

    @Test
    fun switchDistinguishesIsCurrentFromIsTrackedUntilEvicted() {
        val target = buildTarget()
        assertTrue(target.isCurrent())
        assertTrue(target.isTracked())
        assertTrue(target.canReadHistoryNow())
        assertTrue(target.canWriteNow())

        val other = state.trackSession("sid-2", profile, fromNativeCreate = true)
        state.currentKey = other.key
        assertFalse(target.isCurrent())
        assertTrue(target.isTracked())
        assertFalse(target.canReadHistoryNow())
        assertFalse(target.canWriteNow())

        state.sessions.remove(session.key)
        assertFalse(target.isCurrent())
        assertFalse(target.isTracked())
    }

    @Test
    fun authFlipAndLogoutInvalidateCurrentTrackedAndWritePredicates() {
        val target = buildTarget()
        assertTrue(target.isAuthCurrent())
        assertTrue(target.isCurrentUnforked(requirePrivateRoom = true))
        assertTrue(target.isCurrentForProfile(profile))

        state.authGeneration += 1
        assertFalse(target.isAuthCurrent())
        assertFalse(target.isCurrent())
        assertFalse(target.isTracked())
        assertFalse(target.isCurrentUnforked())
        assertFalse(target.isCurrentForProfile(profile))
        assertFalse(target.canReadHistoryNow())
        assertFalse(target.canWriteNow())

        state.authGeneration = target.capturedAuth
        state.logged = false
        assertFalse(target.isAuthCurrent())
        assertFalse(target.isCurrent())
        assertFalse(target.isTracked())
    }

    @Test
    fun denialDistinctionsKeepAwaitingStatesSeparateFromPhysicalDenial() {
        val qualifiedSid = profileSessionKey(profile, "sid-1")
        val recoveringPrefs =
            ChatReadingPositionStoreTest.InMemoryReadingPrefs().apply {
                edit().putString("pending", "corrupted").apply()
            }
        val recoveringAccess =
            PersonalSessionAccess(recoveringPrefs, recoverSources = { setOf(qualifiedSid) })
        val recoveringTaskAccess = TaskAccess(api, state, profiles, sprint, recoveringAccess)
        val recoveringPolicy =
            RootSessionAccessPolicy(
                state = state,
                profiles = profiles,
                botPreferences = botPreferences,
                groups = groups,
                readingPositions = ChatReadingPositionStore(prefs, account),
                inputHistories = ComposerHistoryBook(device, account, api),
            ).apply {
                bindDirectoryOwners(sprint, recoveringAccess, recoveringTaskAccess)
            }
        val recoveringTarget = buildTarget(policy = recoveringPolicy)
        assertTrue(recoveringAccess.awaitingRecovery(session))
        assertFalse(sprint.isPhysicalSessionDenied(profile, "sid-1"))
        assertTrue(recoveringTarget.isSessionDenied)
        assertTrue(recoveringTaskAccess.sessionHidden(profile, "sid-1"))
        assertFalse(recoveringTarget.canReadHistoryNow())

        val awaitingAccount = "w6-await-${UUID.randomUUID()}"
        val awaitingPrefsName = "mo.bot-profiles." + UUID.nameUUIDFromBytes(awaitingAccount.encodeToByteArray())
        BotProfileCache(device, awaitingAccount).saveDirectory(NativeProfileDirectory(profile, listOf(profile)))
        assertTrue(
            device
                .getSharedPreferences(awaitingPrefsName, 0)
                .edit()
                .putInt("denied", 99)
                .commit(),
        )
        val awaitingProfiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("No profile requests") },
                loadDirectory = { NativeProfileDirectory(profile, listOf(profile)) },
                cache = BotProfileCache(device, awaitingAccount),
                dispatcher = Dispatchers.Unconfined,
            )
        try {
            assertTrue(awaitingProfiles.awaitingDirectoryCheck)
            val awaitingTaskAccess = TaskAccess(api, state, awaitingProfiles, sprint)
            val awaitingPolicy =
                RootSessionAccessPolicy(
                    state = state,
                    profiles = awaitingProfiles,
                    botPreferences = botPreferences,
                    groups = groups,
                    readingPositions = ChatReadingPositionStore(prefs, awaitingAccount),
                    inputHistories = ComposerHistoryBook(device, awaitingAccount, api),
                ).apply {
                    bindDirectoryOwners(sprint, personalAccess, awaitingTaskAccess)
                }
            val awaitingTarget = buildTarget(policy = awaitingPolicy)
            assertFalse(sprint.isPhysicalSessionDenied(profile, "sid-1"))
            assertTrue(awaitingTaskAccess.sessionHidden(profile, "sid-1"))
            assertTrue(awaitingTarget.isSessionDenied)
            assertFalse(awaitingTarget.isCurrentUnforked())
        } finally {
            awaitingProfiles.close()
        }

        val target = buildTarget()
        assertFalse(target.isSessionDenied)
        assertFalse(sprint.isPhysicalSessionDenied(profile, "sid-1"))
        sprint.markPhysicalSessionDenied(qualifiedSid)
        assertTrue(sprint.isPhysicalSessionDenied(profile, "sid-1"))
        assertFalse(profiles.awaitingDirectoryCheck)
        assertFalse(personalAccess.awaitingRecovery(session))
        assertTrue(target.isSessionDenied)
        assertFalse(target.canReadHistoryNow())
        assertFalse(target.canWriteNow())
    }

    @Test
    fun forkBoundaryDelegateInvokedLiveIncludingQuarantinedHistoryLoaderCheck() {
        var calls = 0
        var dynamicFork = false
        val dynamicTarget =
            buildTarget(
                crossesForkBoundary = {
                    calls++
                    dynamicFork
                },
            )
        assertEquals(0, calls)
        assertTrue(dynamicTarget.isCurrentUnforked())
        assertEquals(1, calls)
        dynamicFork = true
        assertFalse(dynamicTarget.isCurrentUnforked())
        assertEquals(2, calls)
        assertTrue(dynamicTarget.crossesForkNow())
        assertEquals(3, calls)

        val loaderTarget = buildTarget(crossesForkBoundary = historyLoader::crossesForkBoundary)
        assertFalse(loaderTarget.crossesForkNow())
        assertTrue(loaderTarget.isCurrentUnforked())
        session.forkQuarantined = true
        assertTrue(loaderTarget.crossesForkNow())
        assertFalse(loaderTarget.isCurrentUnforked())
        assertFalse(loaderTarget.isCurrentForProfile(profile))
        assertFalse(loaderTarget.canWriteNow())

        session.forkQuarantined = false
        val parent =
            DirectorySession(
                sessionId = profileSessionKey(profile, "parent"),
                aliases = setOf(profileSessionKey(profile, "parent")),
                title = "Parent",
                startedAt = 1L,
                running = false,
                storedSessionId = profileSessionKey(profile, "parent"),
            )
        val child =
            DirectorySession(
                sessionId = profileSessionKey(profile, "child"),
                aliases = setOf(profileSessionKey(profile, "child")),
                title = "Child",
                startedAt = 2L,
                running = false,
                storedSessionId = profileSessionKey(profile, "child"),
                branchedFrom = "parent",
            )
        val forkedSession =
            state.trackSession("parent", profile, fromNativeCreate = true).apply {
                storedSessionId = "child"
            }
        state.currentKey = forkedSession.key
        state.directory = state.directory.copy(stored = listOf(parent, child))
        state.knownForkLinks =
            listOf(
                SessionForkLink(
                    profileSessionKey(profile, "parent"),
                    profileSessionKey(profile, "child"),
                    "Parent",
                    "Child",
                ),
            )
        val forkedTarget = buildTarget(session = forkedSession)
        assertTrue(forkedTarget.crossesForkNow())
        assertFalse(forkedTarget.isCurrentUnforked())
    }

    @Test
    fun ownsTaskSeparatesResolveFromActionableAndRoomRevocationTakesEffectLive() {
        val location = requireNotNull(taskAccess.locate(session))
        val target = buildTarget()
        assertTrue(target.ownsTask(taskAccess, location, requireActionable = false))
        assertTrue(target.ownsTask(taskAccess, location, requireActionable = true))

        session.receiptEditorKey = "other"
        assertTrue(target.ownsTask(taskAccess, location, requireActionable = false))
        assertFalse(target.ownsTask(taskAccess, location, requireActionable = true))

        val room =
            HostedGroupRoom(
                profile = profile,
                id = "room-1",
                name = "Design",
                members = listOf(HostedGroupMember(profile)),
                created = false,
                updatedAt = 0L,
            )
        val roomTarget = buildTarget(room = room, showVerifiedHistory = false, showSessionHistory = true)
        assertTrue(roomTarget.historyReady)
        assertFalse(roomTarget.isCurrentUnforked(requirePrivateRoom = true))
        assertTrue(roomTarget.isCurrentUnforked(requirePrivateRoom = false))
        assertTrue(roomTarget.canReadRoomNow(groups, room))
        assertTrue(roomTarget.canReadHistoryNow())

        groups.retainProfiles(setOf("other"))
        assertFalse(roomTarget.canReadRoomNow(groups, room))

        refreshRoster(listOf("other"))
        assertFalse(roomTarget.canDisplayProfileNow(profile))
        assertFalse(roomTarget.canListSessionsNow(profile))
        assertFalse(roomTarget.canChatNow(profile))
    }

    @Test
    fun executionOwnerPreflightAndLazyJobStayDistinctFromRunJobIsActive() {
        val coordinator = TurnExecutionCoordinator()
        assertFalse(coordinator.hasActiveOwner(session))
        assertFalse(session.runJob?.isActive == true)

        val lease = requireNotNull(coordinator.tryAcquirePreflight(session))
        assertTrue(coordinator.hasActiveOwner(session))
        assertFalse(session.runJob?.isActive == true)
        lease.release()
        assertFalse(coordinator.hasActiveOwner(session))

        val lazyJob = state.appScope.launch(start = CoroutineStart.LAZY) {}
        session.runJob = lazyJob
        try {
            assertTrue(coordinator.hasActiveOwner(session))
            assertFalse(session.runJob?.isActive == true)
        } finally {
            lazyJob.cancel()
        }
    }

    @Test
    fun isVerifiedProfileNowMatchesVerifiedRoutesAndDirectoryState() {
        val target = buildTarget()
        assertTrue(target.isVerifiedProfileNow())
        assertTrue(target.isVerifiedProfileNow(profile))
        assertTrue(target.isVerifiedProfileNow("other"))
        assertFalse(target.isVerifiedProfileNow("ghost"))
        assertFalse(target.isVerifiedProfileNow(null))

        val nullProfileTarget = buildTarget(profile = null)
        assertFalse(nullProfileTarget.isVerifiedProfileNow())

        refreshRoster(listOf("other"))
        assertFalse(target.isVerifiedProfileNow(profile))
        assertTrue(target.isVerifiedProfileNow("other"))

        val unverifiedProfiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("No profile requests") },
                loadDirectory = { NativeProfileDirectory(profile, listOf(profile)) },
                dispatcher = Dispatchers.Unconfined,
            )
        try {
            assertFalse(unverifiedProfiles.directoryVerified)
            val unverifiedTaskAccess = TaskAccess(api, state, unverifiedProfiles, sprint)
            val unverifiedPolicy =
                RootSessionAccessPolicy(
                    state = state,
                    profiles = unverifiedProfiles,
                    botPreferences = botPreferences,
                    groups = groups,
                    readingPositions = ChatReadingPositionStore(prefs, account),
                    inputHistories = ComposerHistoryBook(device, account, api),
                ).apply {
                    bindDirectoryOwners(sprint, personalAccess, unverifiedTaskAccess)
                }
            val unverifiedTarget = buildTarget(policy = unverifiedPolicy)
            assertFalse(unverifiedTarget.isVerifiedProfileNow(profile))
        } finally {
            unverifiedProfiles.close()
        }
    }

    @Test
    fun visibleSplitSubagentRosterFiltersBySessionIdsAndHiddenAccess() {
        assertTrue(visibleSplitSubagentRoster(sprint, taskAccess, null, session).isEmpty())

        val emptyIdsSession = SessionState("draft-empty").apply { botProfile = profile }
        sprint.subagentRosters[profile] =
            listOf(
                SubagentRosterItem(
                    subagentId = "sub-1",
                    sessionId = "sid-1",
                    goal = "Primary",
                    status = "running",
                ),
                SubagentRosterItem(
                    subagentId = "sub-2",
                    sessionId = "hist-1",
                    goal = "History",
                    status = "done",
                ),
                SubagentRosterItem(
                    subagentId = "sub-3",
                    sessionId = "stored-1",
                    goal = "Stored",
                    status = "done",
                ),
                SubagentRosterItem(
                    subagentId = "sub-hidden",
                    sessionId = "sid-1",
                    goal = "Hidden sub",
                    status = "done",
                ),
                SubagentRosterItem(
                    subagentId = "sub-other",
                    sessionId = "sid-other",
                    goal = "Other",
                    status = "done",
                ),
                SubagentRosterItem(
                    subagentId = "sub-hidden-sid",
                    sessionId = "stored-hidden",
                    goal = "Hidden sid",
                    status = "done",
                ),
            )
        assertTrue(visibleSplitSubagentRoster(sprint, taskAccess, profile, emptyIdsSession).isEmpty())

        session.storedSessionId = "stored-1"
        val initial = visibleSplitSubagentRoster(sprint, taskAccess, profile, session)
        assertEquals(listOf("sub-1", "sub-3", "sub-hidden"), initial.map { it.subagentId })

        sprint.markPhysicalSessionDenied(profileSessionKey(profile, "sub-hidden"))
        val afterSubagentDeny = visibleSplitSubagentRoster(sprint, taskAccess, profile, session)
        assertEquals(listOf("sub-1", "sub-3"), afterSubagentDeny.map { it.subagentId })

        sprint.markPhysicalSessionDenied(profileSessionKey(profile, "stored-1"))
        val afterStoredDeny = visibleSplitSubagentRoster(sprint, taskAccess, profile, session)
        assertEquals(listOf("sub-1"), afterStoredDeny.map { it.subagentId })

        sprint.subagentRosters[profile] =
            sprint.subagentRosters[profile].orEmpty() +
            SubagentRosterItem(
                subagentId = "sub-4",
                sessionId = "stored-hidden",
                goal = "Hidden sid 2",
                status = "done",
            )
        session.storedSessionId = "stored-hidden"
        sprint.markPhysicalSessionDenied(profileSessionKey(profile, "stored-hidden"))
        val afterHiddenSessionId = visibleSplitSubagentRoster(sprint, taskAccess, profile, session)
        assertEquals(listOf("sub-1"), afterHiddenSessionId.map { it.subagentId })
    }

    private fun bindRoomInGroups(
        slot: String,
        roomId: String = "bound-1",
        roomProfile: String = profile,
        created: Boolean = false,
    ): Pair<HostedGroups, HostedGroupRoom> {
        val member =
            JSONObject()
                .put("member_id", roomProfile)
                .put("profile", roomProfile)
                .put("handle", roomProfile)
                .put("display_name", roomProfile)
                .put("target", JSONObject().put("kind", "local").put("profile", roomProfile))
        val roomJson =
            JSONObject()
                .put("profile", roomProfile)
                .put("room_id", roomId)
                .put("name", "Bound")
                .put("created", created)
                .put("updated_at", 1.0)
                .put("members", JSONArray().put(member))
        device
            .accountPreferences("groups", account)
            .edit()
            .putString("bind:$slot", roomJson.toString())
            .commit()
        val boundGroups = HostedGroups(device, account) { error("No gateway") }
        val room = requireNotNull(boundGroups.roomForDraft(slot))
        return boundGroups to room
    }

    @Test
    fun accountPermissionsEnforceSessionAuthRoomDenialForkAndMayRead() {
        val target = buildTarget(showVerifiedHistory = true)
        assertTrue(target.canUseToolAccountNow(groups))
        assertTrue(target.canUsePhoneAssistAccountNow(mayRead = true, groups = groups))
        assertFalse(target.canUsePhoneAssistAccountNow(mayRead = false, groups = groups))
        assertFalse(target.isPrivateSessionDeniedForDelivery())

        val noVerifiedTarget = buildTarget(showVerifiedHistory = false)
        assertFalse(noVerifiedTarget.canUseToolAccountNow(groups))
        assertTrue(noVerifiedTarget.canUsePhoneAssistAccountNow(mayRead = true, groups = groups))

        // phoneAssistAccount checks session.botProfile, NOT target.profile.
        val mismatchedAllowedProfile = buildTarget(profile = "other")
        refreshRoster(listOf("other"))
        assertFalse(mismatchedAllowedProfile.canUsePhoneAssistAccountNow(mayRead = true, groups = groups))
        refreshRoster(listOf(profile))
        val mismatchedRevokedProfile = buildTarget(profile = "other")
        assertTrue(mismatchedRevokedProfile.canUsePhoneAssistAccountNow(mayRead = true, groups = groups))
        refreshRoster(listOf(profile, "other"))

        val other = state.trackSession("sid-switch", profile, fromNativeCreate = true)
        state.currentKey = other.key
        assertFalse(target.canUseToolAccountNow(groups))
        assertFalse(target.canUsePhoneAssistAccountNow(mayRead = true, groups = groups))
        state.currentKey = session.key

        state.authGeneration += 1
        assertFalse(target.canUseToolAccountNow(groups))
        assertFalse(target.canUsePhoneAssistAccountNow(mayRead = true, groups = groups))
        state.authGeneration = target.capturedAuth

        state.logged = false
        assertFalse(target.canUseToolAccountNow(groups))
        assertFalse(target.canUsePhoneAssistAccountNow(mayRead = true, groups = groups))
        state.logged = true

        session.forkQuarantined = true
        assertFalse(target.canUseToolAccountNow(groups))
        assertFalse(target.canUsePhoneAssistAccountNow(mayRead = true, groups = groups))
        session.forkQuarantined = false

        val (boundGroups, boundRoom) = bindRoomInGroups(slot = "room-slot-acct")
        try {
            val composerTarget = buildTarget(session = state.composer, room = null)
            assertTrue(composerTarget.isCurrentRoomState(boundGroups))
            state.composer.hostedRoomKey = "room-slot-acct"
            assertFalse(composerTarget.isCurrentRoomState(boundGroups))
            assertFalse(composerTarget.canUseToolAccountNow(boundGroups))
            assertFalse(composerTarget.canUsePhoneAssistAccountNow(mayRead = true, groups = boundGroups))
            state.composer.hostedRoomKey = null

            val roomTarget = buildTarget(room = boundRoom)
            assertFalse(roomTarget.canUseToolAccountNow(boundGroups))
            assertFalse(roomTarget.canUsePhoneAssistAccountNow(mayRead = true, groups = boundGroups))
            assertFalse(roomTarget.isPrivateSessionDeniedForDelivery())
        } finally {
            boundGroups.close()
        }

        val noSidSession = SessionState("draft-nosid").apply { botProfile = profile }
        assertFalse(buildTarget(session = noSidSession).isPrivateSessionDeniedForDelivery())

        session.placeholderSid = true
        sprint.markPhysicalSessionDenied(profileSessionKey(profile, "sid-1"))
        assertFalse(target.isPrivateSessionDeniedForDelivery())
        session.placeholderSid = false
        assertTrue(target.isPrivateSessionDeniedForDelivery())
        assertFalse(target.canUseToolAccountNow(groups))
        assertFalse(target.canUsePhoneAssistAccountNow(mayRead = true, groups = groups))
    }

    @Test
    fun keyboardOwnershipSubmissionAndQuoteEnforceLiveWorkspaceRoomAndSameTurn() {
        val navigation = MobileNavigation(HomePage.Chat, account, state.authGeneration)
        val turnA = LiveTurn()
        val turnB = LiveTurn()
        session.live = turnA
        val keyboardOwner = requireNotNull(taskAccess.locate(session))
        val target = buildTarget()

        assertTrue(target.isKeyboardOwnerCurrent(navigation, groups))
        assertTrue(
            target.isKeyboardSubmissionAllowed(
                chatOwnsKeyboard = true,
                taskAccess = taskAccess,
                keyboardOwner = keyboardOwner,
                groups = groups,
            ),
        )
        assertTrue(target.canQuoteNow(groups))

        // navigation.workspace is read LIVE, never snapshotted.
        navigation.workspace = HermesWorkspace.Settings(profile = profile)
        assertFalse(target.isKeyboardOwnerCurrent(navigation, groups))
        navigation.workspace = null
        assertTrue(target.isKeyboardOwnerCurrent(navigation, groups))

        navigation.page = HomePage.Messages
        assertFalse(target.isKeyboardOwnerCurrent(navigation, groups))
        navigation.page = HomePage.Chat

        // sameTurn = true rejects a replaced turn on the same session.
        session.live = turnB
        assertFalse(
            target.isKeyboardSubmissionAllowed(
                chatOwnsKeyboard = true,
                taskAccess = taskAccess,
                keyboardOwner = keyboardOwner,
                groups = groups,
            ),
        )
        session.live = turnA

        session.stale = true
        assertFalse(
            target.isKeyboardSubmissionAllowed(
                chatOwnsKeyboard = true,
                taskAccess = taskAccess,
                keyboardOwner = keyboardOwner,
                groups = groups,
            ),
        )
        session.stale = false

        assertFalse(
            target.isKeyboardSubmissionAllowed(
                chatOwnsKeyboard = false,
                taskAccess = taskAccess,
                keyboardOwner = keyboardOwner,
                groups = groups,
            ),
        )

        val composer = state.composer
        composer.botProfile = profile
        state.currentKey = composer.key
        val (boundGroups, boundRoom) = bindRoomInGroups(slot = composer.composerSlot, created = false)
        try {
            val stalePrivateComposer = buildTarget(session = composer, room = null)
            assertFalse(stalePrivateComposer.isKeyboardOwnerCurrent(navigation, boundGroups))
            assertFalse(stalePrivateComposer.canQuoteNow(boundGroups))
            assertFalse(stalePrivateComposer.canOpenManualGroupInviteNow(state, boundGroups))

            val draftRoomTarget = buildTarget(session = composer, room = boundRoom)
            assertTrue(draftRoomTarget.isCurrentRoomState(boundGroups))
            assertTrue(draftRoomTarget.canOpenManualGroupInviteNow(state, boundGroups))
            composer.groupSending = true
            assertFalse(draftRoomTarget.canOpenManualGroupInviteNow(state, boundGroups))
            composer.groupSending = false

            boundGroups.retainProfiles(setOf("other"))
            assertFalse(draftRoomTarget.isCurrentRoomState(boundGroups))
            assertFalse(draftRoomTarget.canQuoteNow(boundGroups))
            assertFalse(draftRoomTarget.canOpenManualGroupInviteNow(state, boundGroups))
        } finally {
            boundGroups.close()
        }

        val (createdGroups, createdRoom) = bindRoomInGroups(slot = "created-slot", roomId = "created-1", created = true)
        try {
            composer.hostedRoomKey = "created-slot"
            val createdTarget = buildTarget(session = composer, room = createdRoom)
            assertFalse(createdTarget.canOpenManualGroupInviteNow(state, createdGroups))
            composer.hostedRoomKey = null
        } finally {
            createdGroups.close()
        }
    }

    @Test
    fun inspectSessionHistoryAndRecoveryGuardRejectUninspectableSessions() {
        val localScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        val localLoader =
            SessionHistoryLoader(
                api = api,
                state = state,
                scope = localScope,
                authGeneration = state.authGeneration,
                localSearch = NoopHistorySearch(),
                canDisplayProfile = access::canDisplayProfile,
                onUnauthorized = {},
                archivedEntries = { sprint.archivedEntries.values.flatten() },
            )
        val sampleReport =
            ErrorRecoveryClassifier.classify(
                ErrorSignal(rawMessage = "stream interrupted"),
            )

        fun assertNoDismissWhenUninspectable(
            target: ActiveChatSessionTarget,
            ticket: RecoveryTicket,
            capturedStoredSessionId: String? = target.session.storedSessionId,
        ) {
            var attempts = 0
            var dismissals = 0
            dispatchParityErrorRecoveryAction(
                action = ErrorRecoveryAction(ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS),
                armedTask = null,
                onDismiss = { dismissals++ },
                onRetryInPlace = {},
                onArmRetryAfter = {},
                onCancelArmedRetry = {},
                onRestoreDraft = {},
                onInspectPartialResults = {
                    attempts++
                    inspectPartialResultsForRecovery(
                        target = target,
                        recovery = ticket,
                        capturedStoredSessionId = capturedStoredSessionId,
                        taskAccess = taskAccess,
                        historyLoader = localLoader,
                    )
                },
                onCompactContext = {},
                onOpenRoute = {},
                onReconnectServer = {},
                onSwitchServer = {},
                onNewChat = {},
                onSessionModel = {},
            )
            assertEquals(1, attempts)
            assertEquals(0, dismissals)
        }

        try {
            // Placeholder SID: TaskLocation may exist, but inspection cannot start and error card stays visible.
            val placeholder = state.trackSession("local-1", profile, localArchive = true)
            val placeholderLoc = checkNotNull(taskAccess.locate(placeholder))
            val placeholderTicket = RecoveryTicket(placeholderLoc, RecoveryKind.Submission, sampleReport, placeholder)
            val placeholderTarget = buildTarget(session = placeholder, profile = profile)
            assertFalse(localLoader.inspectSessionHistory(placeholder))
            assertNoDismissWhenUninspectable(placeholderTarget, placeholderTicket)
            assertNull(placeholder.historyRequest)
            assertFalse(placeholder.historyRetrying)

            // Unassigned botProfile after ticket creation.
            val unassigned = state.trackSession("sid-unassigned", profile, fromNativeCreate = true)
            val unassignedLoc = checkNotNull(taskAccess.locate(unassigned))
            val unassignedTicket = RecoveryTicket(unassignedLoc, RecoveryKind.Submission, sampleReport, unassigned)
            unassigned.botProfile = null
            val unassignedTarget = buildTarget(session = unassigned, profile = null)
            assertFalse(localLoader.inspectSessionHistory(unassigned))
            assertNoDismissWhenUninspectable(unassignedTarget, unassignedTicket)
            assertNull(unassigned.historyRequest)
            assertFalse(unassigned.historyRetrying)

            // Blank or null historySessionId.
            val blank = state.trackSession("sid-blank", profile, fromNativeCreate = true)
            blank.storedSessionId = "   "
            val blankLoc = checkNotNull(taskAccess.locate(blank))
            val blankTicket = RecoveryTicket(blankLoc, RecoveryKind.Submission, sampleReport, blank)
            val blankTarget = buildTarget(session = blank, profile = profile)
            assertFalse(localLoader.inspectSessionHistory(blank))
            assertNoDismissWhenUninspectable(blankTarget, blankTicket)
            blank.storedSessionId = null
            blank.sessionId = ""
            assertFalse(localLoader.inspectSessionHistory(blank))
            blank.sessionId = null
            assertFalse(localLoader.inspectSessionHistory(blank))
            assertNull(blank.historyRequest)
            assertFalse(blank.historyRetrying)

            // Fork-quarantined session.
            val validLoc = checkNotNull(taskAccess.locate(session))
            val validTicket = RecoveryTicket(validLoc, RecoveryKind.Submission, sampleReport, session)
            val validTarget = buildTarget()
            session.forkQuarantined = true
            assertFalse(localLoader.inspectSessionHistory(session))
            assertNoDismissWhenUninspectable(validTarget, validTicket)
            assertNull(session.historyRequest)
            assertFalse(session.historyRetrying)
            session.forkQuarantined = false

            // Rebound storedSessionId blocks inspection.
            val originalStored = session.storedSessionId
            session.storedSessionId = "sid-rebound"
            assertNoDismissWhenUninspectable(validTarget, validTicket, capturedStoredSessionId = originalStored)
            assertNull(session.historyRequest)
            assertFalse(session.historyRetrying)
            session.storedSessionId = originalStored

            // Valid authorized session starts a real inspection fetch and returns true.
            assertTrue(localLoader.inspectSessionHistory(session))
            assertTrue(session.historyRetrying)
            assertEquals(profileSessionKey(profile, "sid-1"), session.historyRequest?.transcriptId)
            session.historyRequest = null
            session.historyRetrying = false

            // Recovery guard also returns true for the same valid ticket and triggers a single fetch.
            assertTrue(
                inspectPartialResultsForRecovery(
                    target = validTarget,
                    recovery = validTicket,
                    capturedStoredSessionId = originalStored,
                    taskAccess = taskAccess,
                    historyLoader = localLoader,
                ),
            )
            assertTrue(session.historyRetrying)
            assertEquals(profileSessionKey(profile, "sid-1"), session.historyRequest?.transcriptId)
            session.historyRequest = null
            session.historyRetrying = false

            // Revoked profile scrubs without starting a fetch or dismissing via inspect result.
            refreshRoster(listOf("other"))
            assertFalse(localLoader.inspectSessionHistory(session))
            assertNoDismissWhenUninspectable(validTarget, validTicket, capturedStoredSessionId = originalStored)
            assertEquals(REVOKED_BOT_HISTORY_ERROR, session.historyError)
            assertNull(session.historyRequest)
            assertFalse(session.historyRetrying)

            // Cancelled scope never leaves historyRetrying stuck or claims a check started.
            refreshRoster(listOf(profile, "other"))
            localScope.cancel()
            assertFalse(localLoader.inspectSessionHistory(session))
            assertNull(session.historyRequest)
            assertFalse(session.historyRetrying)
        } finally {
            localScope.cancel()
        }
    }
}
