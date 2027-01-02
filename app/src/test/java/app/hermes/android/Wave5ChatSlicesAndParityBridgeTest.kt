package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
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
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalCoroutinesApi::class)
class Wave5ChatSlicesAndParityBridgeTest {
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
    private lateinit var api: Api
    private lateinit var account: String
    private lateinit var prefs: ChatReadingPositionStoreTest.InMemoryReadingPrefs
    private lateinit var profiles: BotProfileStore
    private lateinit var state: ChatState
    private lateinit var sprint: SprintWorkspaceController
    private lateinit var taskAccess: TaskAccess
    private lateinit var session: SessionState
    private lateinit var device: DeliveryPersistenceTest.Device
    private lateinit var groups: HostedGroups
    private val extraGroups = mutableListOf<HostedGroups>()
    private lateinit var markers: MessageReadState
    private lateinit var navigation: MobileNavigation
    private lateinit var index: LibraryArtifactIndex
    private lateinit var access: RootSessionAccessPolicy

    @Before
    fun setup() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        roster = listOf(profile, "other")
        api = Api(origin, client, auth)
        account = "w5-5-${UUID.randomUUID()}"
        prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("No profile requests") },
                loadDirectory = { NativeProfileDirectory(roster.first(), roster) },
                dispatcher = Dispatchers.Unconfined,
            )
        runBlocking { profiles.refreshDirectory() }
        state = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
        sprint =
            SprintWorkspaceController(
                OfflineComposerFixture(),
                api,
                account,
                state.appScope,
                { state.authGeneration },
                { state.logged },
            )
        taskAccess = TaskAccess(api, state, profiles, sprint)
        session =
            state.trackSession("sid-1", profile, fromNativeCreate = true).apply {
                sourceChannel = "cli"
            }
        state.currentKey = session.key
        device = DeliveryPersistenceTest.Device(temp.newFolder())
        groups = HostedGroups(device, account) { error("No gateway") }
        markers = MessageReadState(prefs, account)
        navigation = MobileNavigation(HomePage.Chat, account, state.authGeneration)
        index = LibraryArtifactIndex(device, account)
        access =
            RootSessionAccessPolicy(
                state = state,
                profiles = profiles,
                botPreferences = BotProfilePreferences(prefs, account),
                groups = groups,
                readingPositions = ChatReadingPositionStore(prefs, account),
                inputHistories = ComposerHistoryBook(device, account, api),
            ).apply {
                bindDirectoryOwners(
                    sprint,
                    PersonalSessionAccess(prefs, recoverSources = { emptySet() }),
                    taskAccess,
                )
            }
    }

    @After
    fun tearDown() {
        extraGroups.forEach(HostedGroups::close)
        extraGroups.clear()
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

    private fun makeTarget(
        session: SessionState = this.session,
        capturedAuth: Int = state.authGeneration,
        profile: String? = session.botProfile,
        room: HostedGroupRoom? = null,
        minimal: Boolean = false,
        showVerifiedHistory: Boolean = true,
        showSessionHistory: Boolean = true,
        isPrivateAuthority: Boolean = true,
        crossesForkBoundary: (SessionState) -> Boolean = { access.crossesForkBoundary(it) },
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
            access = access,
            crossesForkBoundary = crossesForkBoundary,
        )

    private fun seedBoundDraftRoom(
        roomId: String = "room-1",
        roomProfile: String = profile,
    ): Pair<HostedGroups, HostedGroupRoom> {
        val roomKey = "group:${roomProfile.length}:$roomProfile:$roomId"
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
                .put("name", "Design")
                .put("created", false)
                .put("updated_at", 1.0)
                .put("members", JSONArray().put(member))
        device
            .accountPreferences("groups", account)
            .edit()
            .putString("bind:$roomKey", roomJson.toString())
            .commit()
        val seededGroups = HostedGroups(device, account) { error("No gateway") }.also(extraGroups::add)
        val seededRoom = requireNotNull(seededGroups.roomForDraft(roomKey))
        return seededGroups to seededRoom
    }

    private fun liveTurnWithNative(checkpoint: NativeCheckpoint = NativeCheckpoint()): LiveTurn =
        LiveTurn().apply {
            native =
                NativeTurnStream(checkpoint).apply {
                    recoveryAction = NativeRecoveryAction.BeforeAdmission
                }
        }

    @Test
    fun chatSessionAccessRetryAndReadStateEnforceForkAndAuthGuards() {
        val blockedTarget =
            makeTarget(
                showVerifiedHistory = false,
                showSessionHistory = true,
            )
        val blocked =
            buildChatSessionAccess(
                target = blockedTarget,
                hint = "hint",
                mixedForkHistory = true,
                directoryVerified = true,
                defaultProfile = "fallback",
                groups = groups,
                onDeviceEngine = true,
                availableHeight = 640.dp,
            )
        assertFalse(blocked.allowHistory)
        assertEquals("这份草稿关联了两个会话。请从列表重新选择原会话。", blocked.historyBlockedMessage)
        assertTrue(blocked.allowAttachments)
        assertTrue(blocked.allowChat)
        assertEquals(profile, blocked.assistantProfile)
        assertTrue(blocked.onDeviceEngine)

        var retries = 0
        val retryAction = buildRetryHistoryAction(blockedTarget, taskAccess) { retries++ }
        retryAction()
        assertEquals(1, retries)

        // Revoking the profile on the exact original SID still invokes onRetryHistory so
        // retryHistory can run clearRevokedProfileHistory instead of silently dropping.
        refreshRoster(listOf("other"))
        retryAction()
        assertEquals(2, retries)

        refreshRoster(listOf(profile, "other"))
        val currentTarget = makeTarget()
        assertSame(markers, readStateForActiveChat(currentTarget, markers, true, navigation))
        assertNull(readStateForActiveChat(currentTarget, markers, false, navigation))
        val staleAuthTarget = makeTarget(capturedAuth = state.authGeneration + 1)
        assertNull(readStateForActiveChat(staleAuthTarget, markers, true, navigation))
        navigation.page = HomePage.Messages
        assertNull(readStateForActiveChat(currentTarget, markers, true, navigation))
        navigation.page = HomePage.Chat
        state.logged = false
        assertNull(readStateForActiveChat(currentTarget, markers, true, navigation))
    }

    @Test
    fun turnReviewTakeoverVerifiedLiveReplyAndAmbiguousCallIdGuardOwnershipAndRevocation() {
        val turn = liveTurnWithNative()
        session.live = turn
        val target = makeTarget()
        var inspected = 0
        var retried = 0
        val review =
            buildChatTurnReviewAction(
                target = target,
                taskAccess = taskAccess,
                onInspectInterrupted = { _, _, manual ->
                    if (manual) inspected++
                },
                onRetryHistory = { retried++ },
            )
        review(turn)
        assertEquals(0, inspected)
        assertEquals(1, retried)

        review(LiveTurn())
        assertEquals(1, retried)

        val checkpoint = NativeCheckpoint(admissionId = "adm-1", maybeAccepted = true)
        session.nativePending = checkpoint
        sprint.markPhysicalSessionDenied(profileSessionKey(profile, "sid-1"))
        performChatTurnTakeover(
            turn = turn,
            target = target,
            state = state,
            taskAccess = taskAccess,
            sprint = sprint,
            onObserveDirectorySession = { error("Should not observe denied session") },
            onConnectNative = { _, _, _ -> error("Should not connect denied session") },
        )
        assertEquals("当前无法接管。请先核对会话。", session.queueNotice)

        val cleanSession = state.trackSession("sid-clean", profile, fromNativeCreate = true)
        state.currentKey = cleanSession.key
        cleanSession.live = turn
        cleanSession.nativePending = checkpoint
        val cleanTarget = makeTarget(session = cleanSession)
        var capturedAllow: (() -> Boolean)? = null
        performChatTurnTakeover(
            turn = turn,
            target = cleanTarget,
            state = state,
            taskAccess = taskAccess,
            sprint = sprint,
            onObserveDirectorySession = { error("Should not observe") },
            onConnectNative = { _, _, allow -> capturedAllow = allow },
        )
        val allowTakeover = requireNotNull(capturedAllow)
        assertTrue(allowTakeover())

        cleanSession.nativePending = checkpoint.copy(admissionId = "adm-2")
        assertFalse(allowTakeover())
        cleanSession.nativePending = checkpoint
        assertTrue(allowTakeover())

        val other = state.trackSession("sid-other", profile, fromNativeCreate = true)
        state.currentKey = other.key
        assertFalse(allowTakeover())
        state.currentKey = cleanSession.key
        assertTrue(allowTakeover())

        refreshRoster(listOf("other"))
        assertFalse(allowTakeover())
        refreshRoster(listOf(profile, "other"))

        val verified =
            buildVerifiedLiveReplyAction(
                cleanTarget,
                taskAccess,
                index,
                SessionArtifactReconciler(index, ConfirmedDeliveries(index::sourceOwner)),
            )
        assertNull(verified(turn, emptyList()))

        cleanSession.storedSessionId = "h-1"
        cleanSession.historyEpoch = 3L
        assertTrue(
            shouldRefreshAmbiguousCallId(
                target = cleanTarget,
                ambiguousRefreshed = AtomicBoolean(false),
                expectedHistory = "h-1",
                expectedEpoch = 3L,
                expectedOwner = "owner-a",
                currentOwner = "owner-a",
            ),
        )
        val dedup = AtomicBoolean(false)
        assertTrue(
            shouldRefreshAmbiguousCallId(
                target = cleanTarget,
                ambiguousRefreshed = dedup,
                expectedHistory = "h-1",
                expectedEpoch = 3L,
                expectedOwner = "owner-a",
                currentOwner = "owner-a",
            ),
        )
        assertFalse(
            shouldRefreshAmbiguousCallId(
                target = cleanTarget,
                ambiguousRefreshed = dedup,
                expectedHistory = "h-1",
                expectedEpoch = 3L,
                expectedOwner = "owner-a",
                currentOwner = "owner-a",
            ),
        )
        assertFalse(
            shouldRefreshAmbiguousCallId(
                target = cleanTarget,
                ambiguousRefreshed = AtomicBoolean(false),
                expectedHistory = "h-2",
                expectedEpoch = 3L,
                expectedOwner = "owner-a",
                currentOwner = "owner-a",
            ),
        )
        assertFalse(
            shouldRefreshAmbiguousCallId(
                target = cleanTarget,
                ambiguousRefreshed = AtomicBoolean(false),
                expectedHistory = "h-1",
                expectedEpoch = 4L,
                expectedOwner = "owner-a",
                currentOwner = "owner-a",
            ),
        )
        assertFalse(
            shouldRefreshAmbiguousCallId(
                target = cleanTarget,
                ambiguousRefreshed = AtomicBoolean(false),
                expectedHistory = "h-1",
                expectedEpoch = 3L,
                expectedOwner = "owner-a",
                currentOwner = "owner-b",
            ),
        )
        assertFalse(
            shouldRefreshAmbiguousCallId(
                target = makeTarget(session = cleanSession, crossesForkBoundary = { true }),
                ambiguousRefreshed = AtomicBoolean(false),
                expectedHistory = "h-1",
                expectedEpoch = 3L,
                expectedOwner = "owner-a",
                currentOwner = "owner-a",
            ),
        )
        state.authGeneration += 1
        assertFalse(
            shouldRefreshAmbiguousCallId(
                target = cleanTarget,
                ambiguousRefreshed = AtomicBoolean(false),
                expectedHistory = "h-1",
                expectedEpoch = 3L,
                expectedOwner = "owner-a",
                currentOwner = "owner-a",
            ),
        )
    }

    @Test
    fun groupActionsAndContinueEnforceRevocationStaleTargetPostCallAuthAnd401() =
        runBlocking {
            assertEquals(
                Result.success(Unit),
                executeGroupContinueDiscussion(
                    eventId = "evt-1",
                    continueCall = {},
                    isAuthCurrent = { true },
                    onUnauthorized = { error("Unexpected 401") },
                ),
            )

            var unauthorizedCalls = 0
            var preDriftContinueCalls = 0
            val drifted =
                executeGroupContinueDiscussion(
                    eventId = "evt-2",
                    continueCall = { preDriftContinueCalls++ },
                    isAuthCurrent = { false },
                    onUnauthorized = { unauthorizedCalls++ },
                )
            assertTrue(drifted.isFailure)
            assertEquals("登录状态已变化", drifted.exceptionOrNull()?.message)
            assertEquals(401, (drifted.exceptionOrNull() as? ApiException)?.httpCode)
            assertEquals(0, preDriftContinueCalls)
            assertEquals(0, unauthorizedCalls)

            var postAuthCurrent = true
            val postDrifted =
                executeGroupContinueDiscussion(
                    eventId = "evt-2b",
                    continueCall = { postAuthCurrent = false },
                    isAuthCurrent = { postAuthCurrent },
                    onUnauthorized = { unauthorizedCalls++ },
                )
            assertTrue(postDrifted.isFailure)
            assertEquals("登录状态已变化", postDrifted.exceptionOrNull()?.message)
            assertEquals(401, (postDrifted.exceptionOrNull() as? ApiException)?.httpCode)
            assertEquals(0, unauthorizedCalls)

            val thrown401 =
                executeGroupContinueDiscussion(
                    eventId = "evt-3",
                    continueCall = { throw ApiException("expired", 401) },
                    isAuthCurrent = { true },
                    onUnauthorized = { unauthorizedCalls++ },
                )
            assertTrue(thrown401.isFailure)
            assertEquals(1, unauthorizedCalls)

            val thrown500 =
                executeGroupContinueDiscussion(
                    eventId = "evt-4",
                    continueCall = { throw ApiException("boom", 500) },
                    isAuthCurrent = { true },
                    onUnauthorized = { unauthorizedCalls++ },
                )
            assertTrue(thrown500.isFailure)
            assertEquals(1, unauthorizedCalls)

            var rethrown = false
            try {
                executeGroupContinueDiscussion(
                    eventId = "evt-5",
                    continueCall = { throw CancellationException("cancelled") },
                    isAuthCurrent = { true },
                    onUnauthorized = { unauthorizedCalls++ },
                )
            } catch (_: CancellationException) {
                rethrown = true
            }
            assertTrue(rethrown)

            val (seededGroups, room) = seedBoundDraftRoom()
            val roomSession =
                state.trackSession("sid-room", profile, fromNativeCreate = true).apply {
                    hostedRoomKey = room.key
                }
            state.currentKey = roomSession.key
            val roomTarget =
                makeTarget(
                    session = roomSession,
                    room = room,
                    showVerifiedHistory = false,
                    showSessionHistory = true,
                )
            val inboxState = RootResultAndInboxState(state.authGeneration, { state.authGeneration }, { state.logged })
            var opened = 0
            val openEvent = buildGroupOpenEventAction(roomTarget, seededGroups, { opened++ }, inboxState, state)
            openEvent(room, "evt-9")
            assertEquals(1, opened)

            val revokedRoom = room.copy(profile = "revoked-profile", id = "room-2")
            openEvent(revokedRoom, "evt-10")
            assertEquals(1, opened)
            assertEquals("来源群已不可访问", state.hint)

            val other = state.trackSession("sid-other", profile, fromNativeCreate = true)
            state.currentKey = other.key
            openEvent(room, "evt-11")
            assertEquals(1, opened)
            state.currentKey = roomSession.key

            var kept = 0
            val cacheDir = temp.newFolder("wave2-cache")
            val wave2Device =
                object : ContextWrapper(device) {
                    override fun getApplicationContext(): Context = this

                    override fun getFilesDir(): File = device.filesDir

                    override fun getCacheDir(): File = cacheDir

                    override fun getSharedPreferences(
                        name: String,
                        mode: Int,
                    ): SharedPreferences = device.getSharedPreferences(name, mode)
                }
            val wave2 =
                Wave2WorkspaceController(
                    context = wave2Device,
                    api = api,
                    sprint = sprint,
                    accountKey = account,
                    scope = state.appScope,
                    currentAuthGeneration = { state.authGeneration },
                    isLogged = { state.logged },
                    isProfileAllowed = { true },
                    directoryGrant = profiles::avatarGrant,
                )
            val library =
                AccountLibrary(
                    controller = wave2,
                    groups = seededGroups,
                    current = { true },
                    canDisplay = { true },
                    denied = { _, _ -> false },
                    aliases = { _, _ -> emptySet() },
                )
            val keepAction =
                requireNotNull(
                    buildGroupKeepAction(
                        target = roomTarget,
                        groups = seededGroups,
                        mayRead = true,
                        canReadRoom = true,
                        state = state,
                        room = room,
                        accountLibrary = library,
                    ),
                )
            val event =
                HostedGroupEvent(
                    seq = 1L,
                    id = "e-1",
                    memberId = profile,
                    author = profile,
                    text = "hi",
                    mine = false,
                    threadId = "t-1",
                    files = emptyList(),
                )
            state.hint = ""
            seededGroups.retainProfiles(setOf("other"))
            keepAction(event, null)
            assertEquals(0, kept)
            assertEquals("", state.hint)

            val historyLoader =
                SessionHistoryLoader(
                    api = api,
                    state = state,
                    scope = state.appScope,
                    authGeneration = state.authGeneration,
                    localSearch = Wave8NoopHistorySearch(),
                    canDisplayProfile = access::canDisplayProfile,
                    onUnauthorized = {},
                    archivedEntries = { sprint.archivedEntries.values.flatten() },
                )
            val groupPort =
                object : ChatInputTaskPort {
                    override val api: Api = this@Wave5ChatSlicesAndParityBridgeTest.api
                    override val accountKey: String = account
                    override val dashboardAccount: DashboardAccount? = null
                    override val state: ChatState = this@Wave5ChatSlicesAndParityBridgeTest.state
                    override val prefs: SharedPreferences = this@Wave5ChatSlicesAndParityBridgeTest.prefs
                    override val scope = this@Wave5ChatSlicesAndParityBridgeTest.state.appScope
                    override val profiles: BotProfileStore = this@Wave5ChatSlicesAndParityBridgeTest.profiles
                    override val groups: HostedGroups = seededGroups
                    override val workgroupStore: WorkgroupDraftStore = WorkgroupDraftStore(device, account)
                    override val attachmentStore: ComposerAttachmentStore = ComposerAttachmentStore(device)
                    override val attachmentIntake: AttachmentIntake =
                        AttachmentIntake(state, attachmentStore) { _, _ -> true }
                    override val sprint: SprintWorkspaceController = this@Wave5ChatSlicesAndParityBridgeTest.sprint
                    override val wave2: Wave2WorkspaceController = wave2
                    override val taskAccess: TaskAccess = this@Wave5ChatSlicesAndParityBridgeTest.taskAccess
                    override val chatContracts: Map<String, NativeChatContract> = emptyMap()
                    override val referenceAccess: ReferenceAccess = ReferenceAccess(api, taskAccess) { emptyList() }
                    override val foregroundReplies: ForegroundVoiceReplies =
                        ForegroundVoiceReplies(account, state.appScope) { _, _, _ -> }
                    override val artifactReconciler: SessionArtifactReconciler =
                        SessionArtifactReconciler(index, ConfirmedDeliveries(index::sourceOwner))
                    override val historyLoader: SessionHistoryLoader = historyLoader
                    override val observationCoordinator: SessionObservationCoordinator =
                        SessionObservationCoordinator(
                            readStoredReceipt = { _, _, _, _ -> error("No stored receipt") },
                            onClearedStaleObserved = { _, _ -> },
                            onTerminalObserved = { _, _, _ -> },
                            onUnauthorized = {},
                        )
                    override val markers: MessageReadState = this@Wave5ChatSlicesAndParityBridgeTest.markers

                    override fun runningInput(): RunningInput = RunningInput.Queue

                    override fun inputHistoryFor(session: SessionState): ComposerHistory? = null

                    override fun notifyDirectoryChanged(profile: String?) = Unit

                    override fun onUnauthorized(authGeneration: Int) = Unit
                }
            val groupTurnCommands = createWave8TestTurnCommands(state, prefs, account, historyLoader)
            val groupSessionNavigation =
                SessionNavigationCoordinator(
                    state = state,
                    scope = state.appScope,
                    directoryRouter =
                        DirectorySessionRouter(
                            state = state,
                            archivedEntries = { sprint.archivedEntries.values.flatten() },
                            forkLinks = { state.knownForkLinks },
                            routinesSnapshots = { sprint.routinesSnapshots },
                            isProfileActive = access::canDisplayProfile,
                            canListSessions = access::canListSessions,
                            isSessionDenied = access::isSessionDenied,
                            isPhysicalDenied = taskAccess::sessionHidden,
                        ),
                    access =
                        object : SessionNavigationAccess {
                            override fun nextRoute(): String? = profile

                            override fun canStartChat(profile: String?): Boolean = access.canChat(profile)

                            override fun canDisplayProfile(profile: String?): Boolean = access.canDisplayProfile(profile)

                            override fun canListSessions(profile: String?): Boolean = access.canListSessions(profile)

                            override fun isSessionDenied(session: SessionState): Boolean = access.isSessionDenied(session)

                            override fun isPhysicalDenied(
                                profile: String?,
                                sessionId: String?,
                            ): Boolean = taskAccess.sessionHidden(profile, sessionId)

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
                            ) = Unit

                            override fun roomForDraft(draftKey: String): HostedGroupRoom? = seededGroups.roomForDraft(draftKey)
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

                            override fun revealDestinationChat() = Unit
                        },
                )
            val groupSlice =
                buildChatGroupSlice(
                    target = roomTarget,
                    port = groupPort,
                    turnCommands = groupTurnCommands,
                    palette = LightPalette,
                    mayRead = true,
                    sharing = null,
                    accountLibrary = library,
                    inboxState = inboxState,
                    sessionNavigation = groupSessionNavigation,
                    openMemberApproval = {},
                    showMeeting = { _, _ -> error("Should not show meeting for group room") },
                )
            inboxState.clearGroupEvent()
            groupSlice.onRevealGroupEvent("evt-revoked")
            assertNull(inboxState.requestedGroupEvent)
            assertNull(groupSlice.onWorkgroupProposal)

            var meetingShown = 0
            val privateTarget = makeTarget(session = session, room = null)
            state.currentKey = session.key
            val privateProposal =
                requireNotNull(
                    buildPrivateWorkgroupProposalAction(
                        target = privateTarget,
                        primaryBot = profile,
                        workgroupStore = WorkgroupDraftStore(device, account),
                        attachmentStore = ComposerAttachmentStore(device),
                        showMeeting = { _, _ -> meetingShown++ },
                    ),
                )
            val msg = ChatMsg(role = "assistant", parts = listOf(Part.Text("plan")))
            val proposal = WorkgroupProposal(project = "Demo", stage = WorkgroupStage.DESIGN, brief = "Prompt")
            privateProposal(msg, proposal)
            assertEquals(1, meetingShown)
            session.forkQuarantined = true
            privateProposal(msg, proposal)
            assertEquals(1, meetingShown)
            session.forkQuarantined = false
            state.currentKey = other.key
            privateProposal(msg, proposal)
            assertEquals(1, meetingShown)
        }

    @Test
    fun slashWorkflowRewriteUnavailableRouteRefreshAndRewindEnforceInvariants() =
        runBlocking {
            val location = requireNotNull(taskAccess.locate(session))
            val route = taskAccess.routeEpoch
            assertTrue(isNativeComposerTargetCurrent(state, session) { false })
            assertFalse(isNativeComposerTargetCurrent(state, session) { true })

            val target = makeTarget()
            assertTrue(
                isSlashCommandAllowed(
                    target = target,
                    chatOwnsKeyboard = true,
                    isImporting = false,
                    taskAccess = taskAccess,
                    commandRoute = route,
                    reviewedTask = location,
                ),
            )
            assertFalse(
                isSlashCommandAllowed(
                    target = makeTarget(minimal = true),
                    chatOwnsKeyboard = true,
                    isImporting = false,
                    taskAccess = taskAccess,
                    commandRoute = route,
                    reviewedTask = location,
                ),
            )
            assertFalse(
                isSlashCommandAllowed(
                    target = makeTarget(showVerifiedHistory = false),
                    chatOwnsKeyboard = true,
                    isImporting = false,
                    taskAccess = taskAccess,
                    commandRoute = route,
                    reviewedTask = location,
                ),
            )
            assertFalse(
                isSlashCommandAllowed(
                    target = target,
                    chatOwnsKeyboard = true,
                    isImporting = false,
                    taskAccess = taskAccess,
                    commandRoute = route + 1,
                    reviewedTask = location,
                ),
            )

            assertNull(
                buildConfirmWorkflowTurnAction(
                    target = makeTarget(isPrivateAuthority = false),
                    onStartNative = { _, _, _, _ -> true },
                ),
            )
            var startedDisplay: String? = null
            val confirm =
                requireNotNull(
                    buildConfirmWorkflowTurnAction(
                        target = target,
                        onStartNative = { _, _, _, display ->
                            startedDisplay = display
                            true
                        },
                    ),
                )
            val review = WorkflowReview("plan", "/plan go", "e1", "id1", prompt = "p", display = "shown")
            assertTrue(confirm(review))
            assertEquals("shown", startedDisplay)

            startedDisplay = null
            val mismatched =
                requireNotNull(
                    buildConfirmWorkflowTurnAction(
                        target = makeTarget(profile = "other"),
                        onStartNative = { _, _, _, _ ->
                            startedDisplay = "bad"
                            true
                        },
                    ),
                )
            assertFalse(mismatched(review))
            assertNull(startedDisplay)

            val forked =
                requireNotNull(
                    buildConfirmWorkflowTurnAction(
                        target = makeTarget(crossesForkBoundary = { true }),
                        onStartNative = { _, _, _, _ ->
                            startedDisplay = "bad"
                            true
                        },
                    ),
                )
            assertFalse(forked(review))
            assertNull(startedDisplay)

            var rewriteStarts = 0
            val rewritePrivate =
                requireNotNull(
                    buildChatRewriteAsNewAction(
                        target = target,
                        mayRead = true,
                        toolsEditable = true,
                        groups = groups,
                        chatContracts = mapOf(profile to NativeChatContract.PlainDesktop),
                        scope = state.appScope,
                        onSendGroup = { _, _, _ -> error("Not a group") },
                        onStartRewritten = { _, _, _, _ ->
                            rewriteStarts++
                            true
                        },
                    ),
                )
            val other = state.trackSession("sid-other", profile, fromNativeCreate = true)
            state.currentKey = other.key
            assertFalse(rewritePrivate("hi") {})
            assertEquals(0, rewriteStarts)
            state.currentKey = session.key
            assertTrue(rewritePrivate("hi") {})
            assertEquals(1, rewriteStarts)

            val (seededGroups, room) = seedBoundDraftRoom(roomId = "room-rw")
            val roomSession =
                state.trackSession("sid-room-rw", profile, fromNativeCreate = true).apply {
                    hostedRoomKey = room.key
                }
            state.currentKey = roomSession.key
            var groupSends = 0
            val rewriteGroup =
                requireNotNull(
                    buildChatRewriteAsNewAction(
                        target = makeTarget(session = roomSession, room = room),
                        mayRead = true,
                        toolsEditable = true,
                        groups = seededGroups,
                        chatContracts = emptyMap(),
                        scope = state.appScope,
                        onSendGroup = { _, _, _ ->
                            groupSends++
                            true
                        },
                        onStartRewritten = { _, _, _, _ -> error("Not private") },
                    ),
                )
            assertTrue(rewriteGroup("msg") {})
            assertEquals(1, groupSends)
            seededGroups.retainProfiles(setOf("other"))
            assertFalse(rewriteGroup("msg") {})
            assertEquals(1, groupSends)

            val live = liveTurnWithNative()
            val native = requireNotNull(live.native)
            session.live = live
            profiles.reportChatRouteFailure(profile, ApiException("missing", 404))
            val refreshTracked =
                requireNotNull(
                    buildUnavailableRouteRefreshForSession(
                        target = target,
                        api = api,
                        profiles = profiles,
                        sprint = sprint,
                        taskAccess = taskAccess,
                        inFlight = AtomicBoolean(false),
                        scope = state.appScope,
                        retryLast = { _, _ -> false },
                        handle401 = {},
                    ),
                )
            state.currentKey = other.key
            assertFalse(target.isCurrent())
            assertTrue(target.isTracked())
            refreshTracked()
            assertTrue(native.notice.orEmpty().startsWith("刷新失败："))
            native.notice = "before-remove"
            state.sessions.remove(session.key)
            assertFalse(target.isTracked())
            refreshTracked()
            assertEquals("before-remove", native.notice)

            val pendingCalls = mutableListOf<String>()
            val noAuthRewind =
                buildRootChatRewindActions(
                    target = makeTarget(session = other, isPrivateAuthority = true),
                    state = state,
                    authoritativeHistoryCurrent = false,
                    expectedHistoryFingerprint = null,
                    commandRoute = route,
                    stillPendingRewrite = {
                        pendingCalls.add("checked")
                        false
                    },
                    sprint = sprint,
                    taskAccess = taskAccess,
                    onReloadHistory = {},
                    attachmentStore = ComposerAttachmentStore(device),
                    supportsStructuredReply = { false },
                    onApplyLocalRewind = { _, _ -> },
                    onSubmitRewoundTurn = { _, _, _, _ -> },
                    handle401 = {},
                )
            assertNull(noAuthRewind.onEditResend)
            assertNull(noAuthRewind.onUndoLastTurn)
            assertNull(noAuthRewind.onRegenerateLast)
            assertNotNull(noAuthRewind.onRestorePendingRewind)
            assertNotNull(noAuthRewind.onCheckPendingRewindProgress)
            noAuthRewind.onRestorePendingRewind?.invoke()
            noAuthRewind.onCheckPendingRewindProgress?.invoke()
            assertEquals(2, pendingCalls.size)

            val noPrivateRewind =
                buildRootChatRewindActions(
                    target = makeTarget(session = other, isPrivateAuthority = false),
                    state = state,
                    authoritativeHistoryCurrent = true,
                    expectedHistoryFingerprint = null,
                    commandRoute = route,
                    stillPendingRewrite = { false },
                    sprint = sprint,
                    taskAccess = taskAccess,
                    onReloadHistory = {},
                    attachmentStore = ComposerAttachmentStore(device),
                    supportsStructuredReply = { false },
                    onApplyLocalRewind = { _, _ -> },
                    onSubmitRewoundTurn = { _, _, _, _ -> },
                    handle401 = {},
                )
            assertNotNull(noPrivateRewind.onEditResend)
            assertNotNull(noPrivateRewind.onUndoLastTurn)
            assertNotNull(noPrivateRewind.onRegenerateLast)
            assertNull(noPrivateRewind.onRestorePendingRewind)
            assertNull(noPrivateRewind.onCheckPendingRewindProgress)
            assertNull(noPrivateRewind.onBringBackPendingRewindDraft)

            val noSidRewind =
                buildRootChatRewindActions(
                    target =
                        makeTarget(
                            session = SessionState("draft-no-sid").apply { botProfile = profile },
                            isPrivateAuthority = true,
                        ),
                    state = state,
                    authoritativeHistoryCurrent = false,
                    expectedHistoryFingerprint = null,
                    commandRoute = route,
                    stillPendingRewrite = { false },
                    sprint = sprint,
                    taskAccess = taskAccess,
                    onReloadHistory = {},
                    attachmentStore = ComposerAttachmentStore(device),
                    supportsStructuredReply = { false },
                    onApplyLocalRewind = { _, _ -> },
                    onSubmitRewoundTurn = { _, _, _, _ -> },
                    handle401 = {},
                )
            assertNull(noSidRewind.onRestorePendingRewind)
            assertNull(noSidRewind.onCheckPendingRewindProgress)

            val rewindSlice =
                buildChatRewindSlice(
                    target = makeTarget(session = other),
                    authoritativeHistoryCurrent = true,
                    pendingRewrite = null,
                    rewindActions = noPrivateRewind,
                    regeneratingSessionKey = other.key,
                )
            assertTrue(rewindSlice.canEditResend)
            assertTrue(rewindSlice.regenerateBusy)
            other.live = liveTurnWithNative()
            val busySlice =
                buildChatRewindSlice(
                    target = makeTarget(session = other),
                    authoritativeHistoryCurrent = true,
                    pendingRewrite = null,
                    rewindActions = noPrivateRewind,
                    regeneratingSessionKey = null,
                )
            assertFalse(busySlice.canEditResend)
            assertFalse(busySlice.canRegenerateLast)
            assertFalse(busySlice.regenerateBusy)
        }

    @Test
    fun stopParityTurnCoversRefusedCompletedAcknowledgedAndUnconfirmed() {
        val location = requireNotNull(taskAccess.locate(session))
        val refused = stopParityTurn(location, taskAccess) { _, _ -> error("No live turn") }
        assertTrue(refused is TaskReceipt.Refused)
        assertEquals("任务已变化。请重新核对。", refused.message)

        val turn = liveTurnWithNative()
        session.nativePending = NativeCheckpoint(maybeAccepted = false)
        session.live = turn
        val liveLoc = requireNotNull(taskAccess.locate(session))
        val completed =
            stopParityTurn(liveLoc, taskAccess) { target, _ ->
                target.live = null
                target.nativePending = null
            }
        assertTrue(completed is TaskReceipt.Completed)
        assertEquals("已取消本机发送。", completed.message)

        val dispatchedTurn = liveTurnWithNative(NativeCheckpoint(admissionId = "adm-1", maybeAccepted = true))
        session.live = dispatchedTurn
        val dispatchedLoc = requireNotNull(taskAccess.locate(session))
        val ack =
            stopParityTurn(dispatchedLoc, taskAccess) { target, _ ->
                target.feedback.report(SessionIssue.Stop, "已发送停止", operation = "op-1", stopDispatched = true)
            }
        assertTrue(ack is TaskReceipt.Acknowledged)
        assertEquals("已发送停止", ack.message)

        session.feedback.resolve(SessionIssue.Stop)
        val unconfirmed =
            stopParityTurn(dispatchedLoc, taskAccess) { target, _ ->
                target.feedback.report(SessionIssue.Stop, "待核对", operation = "op-2", stopDispatched = false)
            }
        assertTrue(unconfirmed is TaskReceipt.Unconfirmed)
        assertEquals("待核对", unconfirmed.message)

        session.feedback.resolve(SessionIssue.Stop)
        val fallback = stopParityTurn(dispatchedLoc, taskAccess) { _, _ -> }
        assertTrue(fallback is TaskReceipt.Unconfirmed)
        assertEquals("尚未确认任务状态。请核对原会话。", fallback.message)
    }

    @Test
    fun runScheduledParityRecoveryChecksSchedulerEligibilityAndPromptSnapshot() =
        runBlocking {
            val now = 1_700_000_000_000L
            val report =
                ErrorRecoveryClassifier.classify(
                    ErrorSignal(
                        httpStatus = 429,
                        headers = mapOf("Retry-After" to "30"),
                        nowMs = now,
                        partialState = ErrorPartialExecutionState(ErrorDeliveryState.NOT_SENT),
                    ),
                )
            val checkpoint =
                NativeCheckpoint(
                    phonePrompt = "extra",
                    phonePromptFingerprint = "stale-fp",
                    phonePromptFirst = false,
                )
            session.lastCreateKey = "sub-1"
            session.pendingText = "hello"
            session.nativePending = checkpoint
            session.live = liveTurnWithNative(checkpoint)
            val location = requireNotNull(taskAccess.locate(session))
            val ticket =
                RecoveryTicket(
                    location,
                    RecoveryKind.Submission,
                    report,
                    session,
                    routeEpoch = taskAccess.routeEpoch,
                )
            val scheduler = RetryAfterScheduler(InMemoryRetryAfterTaskStore(), nowProvider = { now })
            val armed =
                (ticket.arm(scheduler, taskAccess) as ArmRetryOutcome.Armed).task
            val botPreferences = BotProfilePreferences(prefs, account)

            val notExecuting =
                runScheduledParityRecovery(
                    ticket = ticket,
                    task = armed,
                    scheduler = scheduler,
                    taskAccess = taskAccess,
                    botPreferences = botPreferences,
                    connectNative = { _, _, _, _, _, _ -> error("Must not connect") },
                )
            assertTrue(notExecuting.isFailure)
            assertEquals("原任务已变化。请先核对记录。", notExecuting.exceptionOrNull()?.message)

            val context =
                RetryContextSnapshot(
                    activeServerOrigin = ticket.scope.serverOrigin,
                    activeAccountId = ticket.scope.accountId,
                    activeBotProfile = ticket.scope.botProfile,
                    activeSessionId = ticket.scope.sessionId,
                    currentAuthEpoch = ticket.scope.authEpoch,
                    currentGrantRevision = ticket.scope.grantRevision,
                    sessionTurnEpochs = mapOf(ticket.scope.sessionId to ticket.scope.sessionTurnEpoch),
                )
            var capturedResult: Result<Unit>? = null
            val dueResult =
                scheduler.triggerDueTask(
                    taskId = armed.taskId,
                    context = context,
                    nowMs = armed.retryAtEpochMs,
                    executor = { liveTask ->
                        runScheduledParityRecovery(
                            ticket = ticket,
                            task = liveTask,
                            scheduler = scheduler,
                            taskAccess = taskAccess,
                            botPreferences = botPreferences,
                            connectNative = { _, _, _, _, _, _ -> error("Must not connect on prompt mismatch") },
                        ).also { capturedResult = it }
                    },
                )
            assertTrue(dueResult is RetryExecutionOutcome.Failed)
            val err = requireNotNull(capturedResult?.exceptionOrNull() as? ApiException)
            assertEquals(403, err.httpCode)
            assertFalse(err.maybeAccepted)
            assertEquals("手机附加说明或自定义块设置已变更，已取消旧预约并保留原稿。", err.message)
        }

    @Test
    fun paletteDraftAndWorkspaceOpenersEnforceRetentionAndOwnerGuards() {
        val actor = requireNotNull(taskAccess.owner(profile))
        val scheduleNavigation = ScheduleNavigation()
        val persistence =
            WorkspacePersistenceCoordinator(
                prefs = prefs,
                accountKey = account,
                isLogged = { state.logged },
                isRestored = { state.restored },
                currentSession = { state.current },
                composerSession = { state.composer },
                sessionOrder = { state.order },
                sessions = { state.sessions },
                saveReadingPosition = {},
                returningCheckpoints = { emptySet() },
                commitReturnedDraftsIfWaiting = { null },
            )
        val detach = scheduleNavigation.attach(inPane = true, ScheduleNavigation.Destination({ false }, { true }))
        val blocked =
            handlePaletteDraftAction(
                actor = actor,
                selectBot = false,
                taskAccess = taskAccess,
                scheduleNavigation = scheduleNavigation,
                privateDraftRecipient = { null },
                state = state,
                persistence = persistence,
                canChat = { true },
                openBotDraft = { _, _ -> },
                revealDestinationChat = {},
            )
        assertEquals("目标已变化。请先完成当前操作。", blocked)
        detach()

        val noRecipient =
            handlePaletteDraftAction(
                actor = actor,
                selectBot = false,
                taskAccess = taskAccess,
                scheduleNavigation = scheduleNavigation,
                privateDraftRecipient = { null },
                state = state,
                persistence = persistence,
                canChat = { true },
                openBotDraft = { _, _ -> },
                revealDestinationChat = {},
            )
        assertEquals("请先处理该 Bot 的工作组草稿或检查权限。", noRecipient)

        state.composer.botProfile = profile
        val slot = state.privateDraftSlot(profile)
        state.composer.bindDraft(state.drafts, slot)
        val recipient =
            PrivateDraftRecipient(
                owner = actor,
                binding = groups.attachmentScope(slot),
                editor = state.composer,
            )
        var revealed = false
        val opened =
            handlePaletteDraftAction(
                actor = actor,
                selectBot = false,
                taskAccess = taskAccess,
                scheduleNavigation = scheduleNavigation,
                privateDraftRecipient = { recipient },
                state = state,
                persistence = persistence,
                canChat = { true },
                openBotDraft = { _, _ -> },
                revealDestinationChat = { revealed = true },
            )
        assertNull(opened)
        assertTrue(revealed)
        assertSame(state.composer, state.current)

        var hint: String? = null
        openPaletteScheduledTasks("missing", null, taskAccess, navigation) { hint = it }
        assertEquals(CHANGED_ROUTE_OWNER, hint)
        hint = null
        openPaletteLibrary("missing", null, taskAccess, navigation) { hint = it }
        assertEquals(CHANGED_ROUTE_OWNER, hint)

        hint = null
        openPaletteScheduledTasks(profile, null, taskAccess, navigation) { hint = it }
        assertNull(hint)
        val schedPage = navigation.workspace as HermesWorkspace.Schedule
        assertEquals(profile, schedPage.sourceProfile)
        assertEquals(actor, schedPage.requestedOwner)

        hint = null
        openPaletteLibrary(profile, null, taskAccess, navigation) { hint = it }
        assertNull(hint)
        val libPage = navigation.workspace as HermesWorkspace.Library
        assertEquals(profile, libPage.profile)
        assertEquals(actor, libPage.requestedOwner)
    }

    @Test
    fun buildTranscriptSharingEnforcesMinimalAuthForkRoomAndRevocationGuards() {
        val transcriptTools =
            TranscriptToolController(
                target = null,
                currentSession = { state.current },
                canRead = { true },
                isAvailable = true,
            )
        val (seededGroups, room) = seedBoundDraftRoom(roomId = "room-share")
        val cacheDir = temp.newFolder("share-wave2-cache")
        val wave2Device =
            object : ContextWrapper(device) {
                override fun getApplicationContext(): Context = this

                override fun getFilesDir(): File = device.filesDir

                override fun getCacheDir(): File = cacheDir

                override fun getSharedPreferences(
                    name: String,
                    mode: Int,
                ): SharedPreferences = device.getSharedPreferences(name, mode)
            }
        val wave2 =
            Wave2WorkspaceController(
                context = wave2Device,
                api = api,
                sprint = sprint,
                accountKey = account,
                scope = state.appScope,
                currentAuthGeneration = { state.authGeneration },
                isLogged = { state.logged },
                isProfileAllowed = { true },
                directoryGrant = profiles::avatarGrant,
            )
        val library =
            AccountLibrary(
                controller = wave2,
                groups = seededGroups,
                current = { true },
                canDisplay = { true },
                denied = { _, _ -> false },
                aliases = { _, _ -> emptySet() },
            )
        val shareHistoryLoader =
            SessionHistoryLoader(
                api = api,
                state = state,
                scope = state.appScope,
                authGeneration = state.authGeneration,
                localSearch = Wave8NoopHistorySearch(),
                canDisplayProfile = access::canDisplayProfile,
                onUnauthorized = {},
                archivedEntries = { sprint.archivedEntries.values.flatten() },
            )
        val shareResultInbox = ResultInboxStore.get(wave2Device, account)
        val sharePort =
            object : ChatReadingRestorePort {
                override val api: Api = this@Wave5ChatSlicesAndParityBridgeTest.api
                override val accountKey: String = account
                override val dashboardAccount: DashboardAccount? = null
                override val state: ChatState = this@Wave5ChatSlicesAndParityBridgeTest.state
                override val scope = this@Wave5ChatSlicesAndParityBridgeTest.state.appScope
                override val profiles: BotProfileStore = this@Wave5ChatSlicesAndParityBridgeTest.profiles
                override val access: RootSessionAccessPolicy = this@Wave5ChatSlicesAndParityBridgeTest.access
                override val sprint: SprintWorkspaceController = this@Wave5ChatSlicesAndParityBridgeTest.sprint
                override val taskAccess: TaskAccess = this@Wave5ChatSlicesAndParityBridgeTest.taskAccess
                override val groups: HostedGroups = seededGroups
                override val markers: MessageReadState = this@Wave5ChatSlicesAndParityBridgeTest.markers
                override val resultInbox: ResultInboxStore = shareResultInbox
                override val accountLibrary: AccountLibrary = library
                override val localSearch: LocalSessionSearch = LocalSessionSearch.forTesting(owner = account)
                override val historyLoader: SessionHistoryLoader = shareHistoryLoader
                override val directoryRouter: DirectorySessionRouter =
                    DirectorySessionRouter(
                        state = state,
                        archivedEntries = { sprint.archivedEntries.values.flatten() },
                        forkLinks = { state.knownForkLinks },
                        routinesSnapshots = { sprint.routinesSnapshots },
                        isProfileActive = access::canDisplayProfile,
                        canListSessions = access::canListSessions,
                        isSessionDenied = access::isSessionDenied,
                        isPhysicalDenied = taskAccess::sessionHidden,
                    )
                override val analyticsClient: AnalyticsAndPreviewClient = wave2.analytics
                override val activeSplitPane: SplitSecondaryPane? = null
                override val personalAccess: PersonalSessionAccess =
                    PersonalSessionAccess(prefs, recoverSources = { emptySet() })
                override val persistence: WorkspacePersistenceCoordinator =
                    WorkspacePersistenceCoordinator(
                        prefs = prefs,
                        accountKey = account,
                        isLogged = { state.logged },
                        isRestored = { state.restored },
                        currentSession = { state.current },
                        composerSession = { state.composer },
                        sessionOrder = { state.order },
                        sessions = { state.sessions },
                        saveReadingPosition = {},
                        returningCheckpoints = { emptySet() },
                        commitReturnedDraftsIfWaiting = { null },
                    )
                override val directoryOwner: SessionDirectoryObservationOwner
                    get() = error("Unused in pure test")

                override fun onUnauthorized(authGeneration: Int) = Unit
            }
        try {
            val privateTarget = makeTarget()
            assertNull(
                buildTranscriptSharing(
                    target = makeTarget(minimal = true),
                    port = sharePort,
                    transcriptAvailable = true,
                    mayRead = true,
                    transcriptTools = transcriptTools,
                ),
            )
            assertNull(
                buildTranscriptSharing(
                    target = privateTarget,
                    port = sharePort,
                    transcriptAvailable = false,
                    mayRead = true,
                    transcriptTools = transcriptTools,
                ),
            )

            val sharing =
                requireNotNull(
                    buildTranscriptSharing(
                        target = privateTarget,
                        port = sharePort,
                        transcriptAvailable = true,
                        mayRead = true,
                        transcriptTools = transcriptTools,
                    ),
                )
            assertTrue(sharing.allowed())
            assertNotNull(sharing.keep)
            assertNotNull(sharing.open)
            val anchor = ShareAnchor.Group("evt-share-anchor")
            sharing.open?.invoke(anchor)
            assertTrue(transcriptTools.isShareActive)
            transcriptTools.close()

            val other = state.trackSession("sid-share-other", profile, fromNativeCreate = true)
            state.currentKey = other.key
            assertFalse(sharing.allowed())
            state.hint = "unchanged"
            val sampleMsg = ChatMsg(role = "assistant", parts = listOf(Part.Text("hi")))
            sharing.keep?.invoke(sampleMsg, "hi", null)
            assertEquals("unchanged", state.hint)
            sharing.open?.invoke(anchor)
            assertFalse(transcriptTools.isShareActive)

            state.currentKey = session.key
            session.forkQuarantined = true
            assertFalse(sharing.allowed())
            session.forkQuarantined = false

            state.authGeneration += 1
            assertFalse(sharing.allowed())
            state.authGeneration = privateTarget.capturedAuth

            state.logged = false
            assertFalse(sharing.allowed())
            state.logged = true

            val roomSession =
                state.trackSession("sid-share-room", profile, fromNativeCreate = true).apply {
                    hostedRoomKey = room.key
                }
            state.currentKey = roomSession.key
            val roomSharing =
                requireNotNull(
                    buildTranscriptSharing(
                        target = makeTarget(session = roomSession, room = room),
                        port = sharePort,
                        transcriptAvailable = true,
                        mayRead = true,
                        transcriptTools = transcriptTools,
                    ),
                )
            assertNull(roomSharing.keep)
            assertTrue(roomSharing.allowed())
            seededGroups.retainProfiles(setOf("other"))
            assertFalse(roomSharing.allowed())

            state.currentKey = session.key
            sprint.markPhysicalSessionDenied(profileSessionKey(profile, "sid-1"))
            assertFalse(sharing.allowed())
        } finally {
            shareResultInbox.deactivate()
        }
    }

    @Test
    fun buildRootStructuredActionsEnforcesTargetAuthOwnerAndRoomGuards() {
        val transcriptTools =
            TranscriptToolController(
                target = null,
                currentSession = { state.current },
                canRead = { true },
                isAvailable = true,
            )
        val destination = ReferenceTarget(profile, "proj-1", "sid-1")
        val referenceAccess = ReferenceAccess(api, taskAccess) { emptyList() }
        val referenceControls =
            ConversationReferences(
                session = session,
                target = destination,
                access = referenceAccess,
                current = { true },
                unauthorized = {},
                openSource = { _, _ -> },
            )
        val forkCoordinator =
            RootForkAndInquiryCoordinator(
                createForkAction = { _, _, _ -> },
                startForkAction = { _, _ -> },
                showForkComparisonAction = {},
                canPrepareInquiryAction = { _, _ -> false },
                openScheduledInquiryAction = { _, _, _ -> false },
                insertConfirmedInquiryAction = { _, _ -> },
            )
        val groupWorkgroup = GroupAndWorkgroupState()
        val target = makeTarget()
        val actions =
            buildRootStructuredActions(
                target = target,
                state = state,
                groups = groups,
                currentRoomSlot = null,
                roomProfile = profile,
                toolsEditable = true,
                forkContext = null,
                destination = destination,
                referenceControls = referenceControls,
                transcriptTools = transcriptTools,
                forkCoordinator = forkCoordinator,
                groupWorkgroup = groupWorkgroup,
                taskAccess = taskAccess,
                showMeeting = { _, _ -> },
            )
        val byId = actions.associateBy { it.id }
        assertTrue(ConversationActionId.Reference in byId)
        val reviewAction = requireNotNull(byId[ConversationActionId.IndependentReview])
        val delegateAction = requireNotNull(byId[ConversationActionId.Delegate])

        reviewAction.onClick()
        assertNotNull(groupWorkgroup.collaboration.independentReview)
        groupWorkgroup.dismissIndependentReview()

        delegateAction.onClick()
        assertNotNull(groupWorkgroup.collaboration.delegateDraft)
        groupWorkgroup.dismissDelegateDraft()

        val other = state.trackSession("sid-act-other", profile, fromNativeCreate = true)
        state.currentKey = other.key
        state.hint = ""
        reviewAction.onClick()
        assertNull(groupWorkgroup.collaboration.independentReview)
        assertEquals(CHANGED_ROUTE_OWNER, state.hint)
        state.hint = ""
        delegateAction.onClick()
        assertNull(groupWorkgroup.collaboration.delegateDraft)
        assertEquals(CHANGED_ROUTE_OWNER, state.hint)

        state.currentKey = session.key
        state.authGeneration += 1
        state.hint = ""
        reviewAction.onClick()
        assertNull(groupWorkgroup.collaboration.independentReview)
        assertEquals(CHANGED_ROUTE_OWNER, state.hint)
        state.hint = ""
        delegateAction.onClick()
        assertNull(groupWorkgroup.collaboration.delegateDraft)
        assertEquals(CHANGED_ROUTE_OWNER, state.hint)
        state.authGeneration = target.capturedAuth

        state.logged = false
        state.hint = ""
        reviewAction.onClick()
        assertNull(groupWorkgroup.collaboration.independentReview)
        assertEquals(CHANGED_ROUTE_OWNER, state.hint)
        state.logged = true

        sprint.markPhysicalSessionDenied(profileSessionKey(profile, "sid-1"))
        state.hint = ""
        reviewAction.onClick()
        assertNull(groupWorkgroup.collaboration.independentReview)
        assertEquals(CHANGED_ROUTE_OWNER, state.hint)
        state.hint = ""
        delegateAction.onClick()
        assertNull(groupWorkgroup.collaboration.delegateDraft)
        assertEquals(CHANGED_ROUTE_OWNER, state.hint)

        val minimalActions =
            buildRootStructuredActions(
                target = makeTarget(minimal = true),
                state = state,
                groups = groups,
                currentRoomSlot = null,
                roomProfile = profile,
                toolsEditable = true,
                forkContext = null,
                destination = destination,
                referenceControls = referenceControls,
                transcriptTools = transcriptTools,
                forkCoordinator = forkCoordinator,
                groupWorkgroup = groupWorkgroup,
                taskAccess = taskAccess,
                showMeeting = { _, _ -> },
            ).map { it.id }
        assertFalse(ConversationActionId.Reference in minimalActions)
        assertFalse(ConversationActionId.IndependentReview in minimalActions)
        assertFalse(ConversationActionId.Delegate in minimalActions)

        val (_, room) = seedBoundDraftRoom(roomId = "room-act")
        val roomActions =
            buildRootStructuredActions(
                target = makeTarget(room = room),
                state = state,
                groups = groups,
                currentRoomSlot = room.key,
                roomProfile = room.profile,
                toolsEditable = true,
                forkContext = null,
                destination = null,
                referenceControls = referenceControls,
                transcriptTools = transcriptTools,
                forkCoordinator = forkCoordinator,
                groupWorkgroup = groupWorkgroup,
                taskAccess = taskAccess,
                showMeeting = { _, _ -> },
            ).map { it.id }
        assertFalse(ConversationActionId.Reference in roomActions)
        assertFalse(ConversationActionId.IndependentReview in roomActions)
        assertFalse(ConversationActionId.Delegate in roomActions)
    }
}
