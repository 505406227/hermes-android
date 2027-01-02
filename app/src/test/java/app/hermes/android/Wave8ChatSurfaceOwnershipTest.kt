package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

internal class Wave8NoopHistorySearch : SessionHistorySearch {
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

internal fun createWave8TestTurnOrchestrator(
    state: ChatState,
    scope: CoroutineScope,
    prefs: SharedPreferences,
    accountKey: String,
    hasGroupRoom: (SessionState) -> Boolean = { it.hostedRoomKey != null },
    canChat: (String?) -> Boolean = { true },
    isSessionDenied: (SessionState) -> Boolean = { false },
    sendGroup: (SessionState, String, List<ComposerAttachment>, Boolean, (Boolean) -> Unit) -> Boolean = { _, _, _, _, _ -> false },
    chatContract: (String?) -> NativeChatContract? = { null },
): TurnOrchestrator {
    val policy =
        TurnLivePolicySnapshot(
            isActivityStarted = { true },
            primaryBot = "rose",
            dashboardAccount = null,
            minimal = false,
            canDisplayProfile = { true },
            canChat = canChat,
            isSessionDenied = isSessionDenied,
            isSessionHidden = { _, _ -> false },
            isAttachmentHidden = { _, _ -> false },
            crossesForkBoundary = { false },
            crossesDirectoryForkBoundary = { false },
            isDirectoryVerified = { true },
            avatarGrant = { 1L },
            canReceiveChat = { profile, _ -> canChat(profile) },
            captureSessionEpoch = { 1L },
            isSessionEpochCurrent = { _, epoch -> epoch == 1L },
            isServerQueueHeld = { false },
            isServerQueueResuming = { false },
            hasVerifiedWritableSource = { true },
            canEditTarget = { true },
            hasGroupRoom = hasGroupRoom,
            routeEpoch = { 1L },
            isSingleEntryActive = { _, _ -> true },
            isSingleEntryStillSending = { _, _, _, _ -> true },
            mayDispatchRetryTicket = { _, _ -> true },
            isDirectoryArchived = { false },
            isDirectoryDenied = { false },
            isProfileChatUnavailable = { false },
            isAwaitingDirectoryCheck = { false },
            isAwaitingRecovery = { false },
            isHistoryProfileAllowed = { true },
            isStructuredReplyAllowed = { false },
            isReferenceAllowed = { true },
            allowsPhoneLocation = { _, _ -> false },
            matchesPromptSnapshot = { _, _, _, _ -> true },
            isInChatDestination = { true },
            isWorkspaceOpen = { false },
        )
    val guard = RetirableTurnAccessGuard(state, state.authGeneration, policy)
    val settlement =
        object : TurnSettlementPorts {
            override val state: ChatState = state
            override val scope: CoroutineScope = scope
            override val prefs: SharedPreferences = prefs
            override val ownerIdentity: () -> String = { accountKey }

            override fun artifactSourceVerified(
                source: ReplyArtifactSource?,
                s: SessionState,
            ): ((ChatMsg) -> ChatMsg)? = null

            override fun searchInvalidationEpoch(storedSessionId: String): Long = 0L

            override fun searchLocalSupersedeEpoch(storedSessionId: String): Long = 0L

            override fun recordCommitArtifacts(
                s: SessionState,
                turn: LiveTurn,
                message: ChatMsg,
                row: Long?,
                searchEntry: DirectorySession?,
                acceptedUser: ChatMsg?,
                notice: ChatMsg?,
                expectedSearchEpoch: Long?,
                expectedLocalSupersedeEpoch: Long?,
            ) = Unit

            override fun recordCommitUserOrNoticeSearch(
                searchEntry: DirectorySession,
                acceptedUser: ChatMsg?,
                notice: ChatMsg?,
                expectedSearchEpoch: Long?,
                expectedLocalSupersedeEpoch: Long?,
            ) = Unit

            override fun captureSubagents(
                s: SessionState,
                turn: LiveTurn,
                completion: NativeCompletion?,
            ): NativeSubagentCursor? = null

            override fun watchSubagents(
                s: SessionState,
                restart: Boolean,
            ) = Unit

            override fun fetchTitle(s: SessionState) = Unit

            override fun rememberSentPhotos(
                profile: String,
                stored: String,
                uploadSession: String,
                referenceRow: Long,
                checkpoint: NativeCheckpoint,
                pendingText: String,
            ) = Unit

            override fun rememberWorkgroupOriginals(
                s: SessionState,
                reply: ChatMsg,
                originalFiles: List<ComposerAttachment>,
            ) = Unit

            override fun notifyDirectoryChanged(profile: String?) = Unit

            override fun completeRewindSubmittedRecovery(
                s: SessionState,
                submissionId: String,
            ) = Unit

            override fun recordTerminalFailure(
                s: SessionState,
                turn: LiveTurn,
                checkpoint: NativeCheckpoint?,
                result: NativeCompletion,
                refusal: Exception?,
                submissionId: String,
                recoveredNotice: String?,
            ) = Unit

            override fun captureTurnResult(
                s: SessionState,
                turn: LiveTurn,
                result: NativeCompletion,
            ) = Unit

            override fun startPromptSuggestions(
                s: SessionState,
                turn: LiveTurn,
                profile: String,
                canShow: () -> Boolean,
            ) = Unit

            override fun persistWorkspace(
                sync: Boolean,
                editComposer: ((SharedPreferences.Editor) -> Unit)?,
            ): Boolean = true

            override fun clearDraft(
                slot: String,
                expected: PendingDraft,
            ) = Unit

            override fun findSubmissionDraft(
                profile: String?,
                key: String,
                text: String,
                files: List<ComposerAttachment>,
                firstTurn: FirstTurnModel?,
            ): PendingDraft? = null

            override fun clearTransferredDraft(
                original: PendingDraft?,
                profile: String?,
                key: String,
                text: String,
                files: List<ComposerAttachment>,
                firstTurn: FirstTurnModel?,
            ) = Unit

            override fun requestSessionHistory(
                s: SessionState,
                force: Boolean,
            ) = Unit

            override fun stopPhoneWork(
                owner: String,
                stopped: StopRecord,
            ): Boolean = false

            override fun reviewObservedPrompt(
                s: SessionState,
                turn: LiveTurn,
                finish: (NativeCompletion) -> Unit,
                unauthorized: (Int) -> Unit,
            ): Boolean = false

            override fun reviewDetachedPrompt(
                s: SessionState,
                turn: LiveTurn,
                manual: Boolean,
                persist: () -> Boolean,
                finish: (NativeCompletion) -> Unit,
                unauthorized: (Int) -> Unit,
            ): Boolean = false

            override fun serverQueueSupportsHold(sessionKey: String): Boolean = false

            override fun markServerQueueTemporarilyHeld(sessionKey: String) = Unit

            override fun evaluateRetryLast(
                s: SessionState,
                turn: LiveTurn,
                action: NativeRecoveryAction,
                request: RetryLastRequest,
            ): RetryLastPlan = RetryLastPlan.Ignore

            override fun handle401(genAtRequest: Int) = Unit
        }
    val connect =
        object : TurnConnectPorts {
            override val state: ChatState = state
            override val scope: CoroutineScope = scope
            override val prefs: SharedPreferences = prefs
            override val accountKey: String = accountKey
            override val ownerIdentity: () -> String = { accountKey }

            override fun gatewayAuthGeneration(profile: String): Long = 0L

            override suspend fun openGateway(
                profile: String,
                expectedAuthentication: Long,
                reconnect: NativeReplayCursor?,
            ): NativeGatewayConnection = error("No network in unit test")

            override fun socketRouteEpoch(profile: String): Long = 1L

            override fun checkUserOpening(
                profile: String,
                sessionId: String,
            ) = Unit

            override suspend fun requireAuthorized(profile: String) = Unit

            override fun onContractObserved(
                profile: String,
                contract: NativeChatContract,
            ) = Unit

            override fun quarantineForkSession(s: SessionState) = Unit

            override fun sessionAliases(
                profile: String,
                id: String?,
            ): Set<String> = emptySet()

            override fun reanchorArtifactSource(
                existing: ReplyArtifactSource?,
                s: SessionState,
                attached: NativeAttachment,
                requestedId: String?,
                aliases: Set<String>,
            ): ReplyArtifactSource? = existing

            override fun captureArtifactSource(s: SessionState): ReplyArtifactSource? = null

            override fun recordAttachmentSnapshot(
                sessionKey: String,
                attached: NativeAttachment,
                profile: String,
            ) = Unit

            override fun seedSessionParameters(
                sessionKey: String,
                profile: String,
                attached: NativeAttachment,
                firstTurn: FirstTurnModel?,
                firstTurnVerified: Boolean,
            ) = Unit

            override fun searchInvalidationEpoch(storedSessionId: String): Long = 0L

            override fun searchLocalSupersedeEpoch(storedSessionId: String): Long = 0L

            override fun recordLocalSearchAccepted(
                entry: DirectorySession,
                accepted: ChatMsg,
                expectedEpoch: Long?,
                expectedSupersede: Long?,
            ) = Unit

            override fun persistWorkspace(sync: Boolean): Boolean = true

            override fun clearTransferredDraft(
                original: PendingDraft?,
                profile: String?,
                key: String,
                text: String,
                files: List<ComposerAttachment>,
                firstTurn: FirstTurnModel?,
            ) = Unit

            override fun observeRelay(
                attached: NativeAttachment,
                profile: String,
            ): RelayWindow? = null

            override fun readAttachment(attachment: ComposerAttachment): ByteArray = ByteArray(0)

            override suspend fun verifyPlacement(
                placement: ProjectPlacement,
                profile: String,
                attached: NativeAttachment,
                check: () -> Unit,
            ) = Unit

            override suspend fun checkReferences(
                selection: ReferenceSelection,
                destination: ReferenceTarget,
                connection: NativeGatewayConnection,
            ) = Unit

            override fun captureSubagents(
                s: SessionState,
                turn: LiveTurn,
            ) = Unit

            override fun markRewindSubmissionAccepted(
                s: SessionState,
                submissionId: String,
                admissionId: String,
            ) = Unit

            override fun requestSessionHistory(
                s: SessionState,
                force: Boolean,
            ) = Unit

            override fun handle401(genAtRequest: Int) = Unit

            override fun reportChatRouteFailure(
                profile: String,
                error: Exception,
                creating: Boolean,
                expectedGrant: Long,
            ) = Unit

            override fun recordSubmissionFailure(
                s: SessionState,
                turn: LiveTurn,
                pending: NativeCheckpoint,
                error: Exception,
                safe: Boolean,
                submissionId: String,
            ) = Unit

            override fun clearRevokedSession(s: SessionState) = Unit

            override fun mergeResolvedAliasShell(
                s: SessionState,
                same: SessionState,
                cancelDuplicate: (SessionState) -> Unit,
            ): String? = null

            override fun branchPrefs(profile: String?): SharedPreferences = prefs

            override fun launchForkConfirm(work: suspend () -> Unit): Job = scope.launch { work() }
        }
    val dispatch =
        object : TurnDispatchPorts {
            override val state: ChatState = state
            override val scope: CoroutineScope = scope
            override val prefs: SharedPreferences = prefs
            override val accountKey: String = accountKey
            override val mobileActions: MobileActionChat? = null

            override fun captureProjectOpeningGuard(opening: ProjectOpening): () -> Boolean = { true }

            override fun persistWorkspace(
                sync: Boolean,
                editComposer: ((SharedPreferences.Editor) -> Unit)?,
            ): Boolean = true

            override fun sendGroup(
                s: SessionState,
                text: String,
                files: List<ComposerAttachment>,
                consumeDraft: Boolean,
                finishEdit: (Boolean) -> Unit,
            ): Boolean = sendGroup(s, text, files, consumeDraft, finishEdit)

            override fun inputHistoryFor(target: SessionState): ComposerHistory? = null

            override fun captureArtifactSource(s: SessionState): ReplyArtifactSource? = null

            override fun findSubmissionDraft(
                profile: String?,
                key: String,
                text: String,
                files: List<ComposerAttachment>,
                firstTurn: FirstTurnModel?,
            ): PendingDraft? = null

            override fun chatContract(profile: String?): NativeChatContract? = chatContract(profile)

            override fun setChatContract(
                profile: String,
                contract: NativeChatContract,
            ) = Unit

            override suspend fun preparePhonePrompt(
                session: SessionState,
                profile: String,
                first: Boolean,
                onOrdinary: (preview: PhonePromptPreview, fingerprint: String?) -> Unit,
            ): PreparedPhonePrompt? = null

            override suspend fun prepareProjectOpening(
                opening: ProjectOpening,
                hasAttachments: Boolean,
                firstTurn: FirstTurnModel?,
                current: () -> Boolean,
                allowed: (NativeAttachment) -> Boolean,
            ): PreparedProjectSession = error("Unused in unit test")

            override fun persistNewSessionDraft(
                key: String,
                text: String,
                profile: String?,
                attachments: List<ComposerAttachment>,
                phonePrompt: String,
                phonePromptFingerprint: String?,
                phonePromptFirst: Boolean,
                locationUse: PhoneLocationPrecision?,
                fromQueue: Boolean,
                firstTurn: FirstTurnModel?,
                separateDraft: Boolean,
                onPersisted: (PendingDraft) -> Unit,
                editComposer: (SharedPreferences.Editor) -> Unit,
            ): Boolean = true

            override fun rememberSentAttachments(
                sessionKey: String,
                attachments: List<ComposerAttachment>,
                profile: String?,
            ) = Unit

            override fun startedForegroundReply(
                s: SessionState,
                turn: LiveTurn,
                restoring: Boolean,
            ) = Unit

            override fun handle401(genAtRequest: Int) = Unit
        }
    return TurnOrchestrator(guard, settlement, connect, dispatch)
}

internal fun createWave8TestTurnCommands(
    state: ChatState,
    prefs: SharedPreferences,
    accountKey: String,
    historyLoader: SessionHistoryLoader,
    hasGroupRoom: (SessionState) -> Boolean = { it.hostedRoomKey != null },
    canChat: (String?) -> Boolean = { true },
    isSessionDenied: (SessionState) -> Boolean = { false },
    sendGroup: (SessionState, String, List<ComposerAttachment>, Boolean, (Boolean) -> Unit) -> Boolean = { _, _, _, _, _ -> false },
    chatContract: (String?) -> NativeChatContract? = { null },
): RootTurnCommands =
    RootTurnCommands(
        orchestrator =
            createWave8TestTurnOrchestrator(
                state = state,
                scope = state.appScope,
                prefs = prefs,
                accountKey = accountKey,
                hasGroupRoom = hasGroupRoom,
                canChat = canChat,
                isSessionDenied = isSessionDenied,
                sendGroup = sendGroup,
                chatContract = chatContract,
            ),
        state = state,
        historyLoader = historyLoader,
        localSearch = LocalSessionSearch.forTesting(owner = accountKey),
        displaySettings = TranscriptDisplaySettings(prefs),
        clearSearchMatchesForKeys = { _, _ -> },
    )

internal fun createWave8TestParityRootState(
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

@OptIn(ExperimentalCoroutinesApi::class)
class Wave8ChatSurfaceOwnershipTest {
    @get:Rule val temp = TemporaryFolder()

    private val profile = "rose"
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
    private lateinit var device: DeliveryPersistenceTest.Device
    private lateinit var wave2Device: Context
    private lateinit var prefs: ChatReadingPositionStoreTest.InMemoryReadingPrefs
    private lateinit var profiles: BotProfileStore
    private lateinit var state: ChatState
    private lateinit var sprint: SprintWorkspaceController
    private lateinit var wave2: Wave2WorkspaceController
    private lateinit var groups: HostedGroups
    private val extraGroups = mutableListOf<HostedGroups>()
    private lateinit var taskAccess: TaskAccess
    private lateinit var access: RootSessionAccessPolicy
    private lateinit var historyLoader: SessionHistoryLoader
    private lateinit var markers: MessageReadState
    private lateinit var resultInbox: ResultInboxStore
    private lateinit var session: SessionState

    @Before
    fun setup() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        api = Api(origin, client, auth)
        account = "w8-2-${UUID.randomUUID()}"
        device = DeliveryPersistenceTest.Device(temp.newFolder())
        val cacheDir = temp.newFolder("w8-cache")
        wave2Device =
            object : ContextWrapper(device) {
                override fun getApplicationContext(): Context = this

                override fun getFilesDir(): File = device.filesDir

                override fun getCacheDir(): File = cacheDir

                override fun getSharedPreferences(
                    name: String,
                    mode: Int,
                ): SharedPreferences = device.getSharedPreferences(name, mode)
            }
        prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("No profile requests") },
                loadDirectory = { NativeProfileDirectory(profile, listOf(profile, "other")) },
                dispatcher = Dispatchers.Unconfined,
            )
        runBlocking { profiles.refreshDirectory() }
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
        wave2 =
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
        groups = HostedGroups(device, account) { error("No gateway") }
        val personalAccess = PersonalSessionAccess(prefs, recoverSources = { emptySet() })
        taskAccess = TaskAccess(api, state, profiles, sprint, personalAccess)
        access =
            RootSessionAccessPolicy(
                state = state,
                profiles = profiles,
                botPreferences = BotProfilePreferences(prefs, account),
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
                localSearch = Wave8NoopHistorySearch(),
                canDisplayProfile = access::canDisplayProfile,
                onUnauthorized = {},
                archivedEntries = { sprint.archivedEntries.values.flatten() },
            )
        markers = MessageReadState(prefs, account)
        resultInbox = ResultInboxStore.get(wave2Device, account)
        session = state.trackSession("sid-w8", profile, fromNativeCreate = true)
        state.currentKey = session.key
    }

    @After
    fun tearDown() {
        extraGroups.forEach(HostedGroups::close)
        extraGroups.clear()
        if (::groups.isInitialized) groups.close()
        if (::state.isInitialized) state.appScope.cancel()
        if (::profiles.isInitialized) profiles.close()
        if (::resultInbox.isInitialized) resultInbox.deactivate()
        if (::api.isInitialized) api.deactivate()
        Dispatchers.resetMain()
    }

    private fun makeTarget(
        session: SessionState = this.session,
        room: HostedGroupRoom? = null,
    ): ActiveChatSessionTarget =
        ActiveChatSessionTarget(
            state = state,
            session = session,
            capturedAuth = state.authGeneration,
            profile = session.botProfile,
            room = room,
            minimal = false,
            showVerifiedHistory = true,
            showSessionHistory = true,
            isPrivateAuthority = true,
            access = access,
            crossesForkBoundary = historyLoader::crossesForkBoundary,
        )

    private fun bindRoom(
        slot: String,
        roomId: String = "w8-room",
        created: Boolean = true,
    ): Pair<HostedGroups, HostedGroupRoom> {
        val member =
            JSONObject()
                .put("member_id", profile)
                .put("profile", profile)
                .put("handle", profile)
                .put("display_name", profile)
                .put("target", JSONObject().put("kind", "local").put("profile", profile))
        val roomJson =
            JSONObject()
                .put("profile", profile)
                .put("room_id", roomId)
                .put("name", "Room")
                .put("created", created)
                .put("updated_at", 1.0)
                .put("members", JSONArray().put(member))
        device
            .accountPreferences("groups", account)
            .edit()
            .putString("bind:$slot", roomJson.toString())
            .commit()
        val seeded = HostedGroups(device, account) { error("No gateway") }.also(extraGroups::add)
        return seeded to requireNotNull(seeded.roomForDraft(slot))
    }

    private fun makePort(targetGroups: HostedGroups = groups): ChatInputTaskPort {
        val index = LibraryArtifactIndex(wave2Device, account)
        return object : ChatInputTaskPort {
            override val api: Api = this@Wave8ChatSurfaceOwnershipTest.api
            override val accountKey: String = account
            override val dashboardAccount: DashboardAccount? = null
            override val state: ChatState = this@Wave8ChatSurfaceOwnershipTest.state
            override val prefs: SharedPreferences = this@Wave8ChatSurfaceOwnershipTest.prefs
            override val scope: CoroutineScope = this@Wave8ChatSurfaceOwnershipTest.state.appScope
            override val profiles: BotProfileStore = this@Wave8ChatSurfaceOwnershipTest.profiles
            override val groups: HostedGroups = targetGroups
            override val workgroupStore: WorkgroupDraftStore = WorkgroupDraftStore(wave2Device, account)
            override val attachmentStore: ComposerAttachmentStore = ComposerAttachmentStore(wave2Device)
            override val attachmentIntake: AttachmentIntake =
                AttachmentIntake(state, attachmentStore) { _, _ -> true }
            override val sprint: SprintWorkspaceController = this@Wave8ChatSurfaceOwnershipTest.sprint
            override val wave2: Wave2WorkspaceController = this@Wave8ChatSurfaceOwnershipTest.wave2
            override val taskAccess: TaskAccess = this@Wave8ChatSurfaceOwnershipTest.taskAccess
            override val chatContracts: Map<String, NativeChatContract> = emptyMap()
            override val referenceAccess: ReferenceAccess = ReferenceAccess(api, taskAccess) { emptyList() }
            override val foregroundReplies: ForegroundVoiceReplies =
                ForegroundVoiceReplies(account, state.appScope) { _, _, _ -> }
            override val artifactReconciler: SessionArtifactReconciler =
                SessionArtifactReconciler(index, ConfirmedDeliveries(index::sourceOwner))
            override val historyLoader: SessionHistoryLoader = this@Wave8ChatSurfaceOwnershipTest.historyLoader
            override val observationCoordinator: SessionObservationCoordinator =
                SessionObservationCoordinator(
                    readStoredReceipt = { _, _, _, _ -> error("No receipt") },
                    onClearedStaleObserved = { _, _ -> },
                    onTerminalObserved = { _, _, _ -> },
                    onUnauthorized = {},
                )
            override val markers: MessageReadState = this@Wave8ChatSurfaceOwnershipTest.markers

            override fun runningInput(): RunningInput = RunningInput.Queue

            override fun inputHistoryFor(session: SessionState): ComposerHistory? = null

            override fun notifyDirectoryChanged(profile: String?) = Unit

            override fun onUnauthorized(authGeneration: Int) = Unit
        }
    }

    @Test
    fun turnActionsAndChoiceCardsRecheckSessionAuthRoomAndPreserveSettled() {
        val port = makePort()
        val turnCommands = createWave8TestTurnCommands(state, prefs, account, historyLoader)
        val navigation = MobileNavigation(HomePage.Chat, account, state.authGeneration)
        val parity = createWave8TestParityRootState(wave2Device, api, account, navigation)
        val target = makeTarget()
        val slashHandle =
            RootChatSlashAndReplyHandle(
                reviewedTask = taskAccess.locate(session),
                commandRoute = taskAccess.routeEpoch,
                pendingRewrite = null,
                handoffProfile = profile,
                stillPendingRewrite = { false },
                chatSlashCaps = null,
                retainsReplyTarget = { true },
                replyVisible = { true },
                mayReply = { true },
                chooseCommandStop = {},
            )
        val actions =
            assembleChatTurnActions(
                target = target,
                port = port,
                turnCommands = turnCommands,
                parity = parity,
                slashHandle = slashHandle,
                onRetryHistory = {},
                onTakeOver = null,
                onRefreshUnavailableRoute = null,
                recoveryActions = null,
            )

        // Seed an existing queued prompt so send and choice selection settle synchronously into queue.
        session.saveComposer(ComposerQueue(entries = listOf(QueuedPrompt("seed", "first"))))
        actions.onSend("second")
        assertEquals(2, session.queue.entries.size)

        val reasoning = Part.Reasoning(segmentId = 0, text = "r", startedAtMs = 1L, done = true, userExpanded = false)
        val msg = ChatMsg("assistant", listOf(reasoning))
        session.messages = listOf(msg)
        val row = SubagentTimelineMessage(msg, historyIndex = 0)
        actions.onTogglePart(row, 0)
        assertEquals(true, (session.messages[0].parts[0] as Part.Reasoning).userExpanded)

        // Switch session: onSend, onStop, onTogglePart are blocked, while onSettled still commits!
        val pendingCheckpoint = NativeCheckpoint(maybeAccepted = false)
        val liveTurn = LiveTurn().apply { native = NativeTurnStream(pendingCheckpoint) }
        session.nativePending = pendingCheckpoint
        session.live = liveTurn
        val other = state.trackSession("sid-other", profile, fromNativeCreate = true)
        state.currentKey = other.key

        actions.onSend("blocked-send")
        assertEquals(2, session.queue.entries.size)
        actions.onTogglePart(row, 0)
        assertEquals(true, (session.messages[0].parts[0] as Part.Reasoning).userExpanded)
        actions.onStop(liveTurn)
        assertNotNull(session.live)
        assertFalse(liveTurn.finished)

        // onSettled is NEVER gated on target.isCurrent().
        actions.onSettled(liveTurn)
        assertNull(session.live)

        // Back to session: auth flip blocks onStop/onSend/onTogglePart while pre-submission stop works when current.
        state.currentKey = session.key
        val activeTurn = LiveTurn().apply { native = NativeTurnStream(pendingCheckpoint) }
        session.nativePending = pendingCheckpoint
        session.live = activeTurn
        state.authGeneration += 1
        actions.onStop(activeTurn)
        assertNotNull(session.live)
        assertFalse(activeTurn.finished)
        state.authGeneration = target.capturedAuth
        actions.onStop(activeTurn)
        assertTrue(activeTurn.finished)
        assertEquals("cancelled", activeTurn.endedStatus)
        assertNull(session.nativePending)
        assertTrue(session.queue.paused)
        actions.onSettled(activeTurn)
        assertNull(session.live)

        // Bound room appearing under private target blocks onSend and onTogglePart.
        val (roomGroups, _) = bindRoom(slot = "room-key-turn")
        val roomPort = makePort(targetGroups = roomGroups)
        val roomActions =
            assembleChatTurnActions(
                target = target,
                port = roomPort,
                turnCommands = turnCommands,
                parity = parity,
                slashHandle = slashHandle,
                onRetryHistory = {},
                onTakeOver = null,
                onRefreshUnavailableRoute = null,
                recoveryActions = null,
            )
        session.hostedRoomKey = "room-key-turn"
        roomActions.onSend("blocked-by-room")
        assertEquals(2, session.queue.entries.size)
        roomActions.onTogglePart(row, 0)
        assertEquals(true, (session.messages[0].parts[0] as Part.Reasoning).userExpanded)
        session.hostedRoomKey = null

        // Unpause after the pre-submission stop test so choice selection exercises enqueue gating.
        assertTrue(session.saveComposer(session.queue.copy(paused = false)))

        // Choice card checks isCurrentUnforked(requirePrivateRoom = true) && isCurrentRoomState(groups).
        val card = AssistantCard.Choices("Pick", listOf("A", "B"))
        val choiceActions = buildChatChoiceCardActions(target, turnCommands, roomGroups)
        var settledOutcome: ChoiceSelectionOutcome? = null
        assertTrue(choiceActions.onChooseOption("card-1", card, "A") { settledOutcome = it })
        assertEquals(ChoiceSelectionOutcome.Enqueued, settledOutcome)

        settledOutcome = null
        session.forkQuarantined = true
        assertFalse(choiceActions.onChooseOption("card-2", card, "B") { settledOutcome = it })
        assertNull(settledOutcome)
        session.forkQuarantined = false

        state.currentKey = other.key
        assertFalse(choiceActions.onChooseOption("card-3", card, "B") { settledOutcome = it })
        assertNull(settledOutcome)
        state.currentKey = session.key

        session.hostedRoomKey = "room-key-turn"
        assertFalse(choiceActions.onChooseOption("card-4", card, "B") { settledOutcome = it })
        assertNull(settledOutcome)
        session.hostedRoomKey = null
    }

    @Test
    fun composerQueueAndManualInviteRecheckOriginalSessionAuthAndRoomOnClick() {
        var targetCurrent = true
        var resumed: QueuedPrompt? = null
        val composer = state.composer
        composer.botProfile = profile
        state.currentKey = composer.key
        val queueActions =
            composerQueueActions(
                state = state,
                session = composer,
                onResumeComposer = { resumed = it },
                allowSend = { true },
                isTargetCurrent = { targetCurrent },
            )
        val first = QueuedPrompt("q-1", "one")
        val second = QueuedPrompt("q-2", "two")
        composer.saveComposer(ComposerQueue(entries = listOf(first, second), paused = true))

        queueActions.dragging(true)
        assertTrue(composer.holdingQueue)

        // When target becomes stale/revoked, mutating and submitting actions are blocked,
        // while dragging(false) STILL releases holdQueue.
        targetCurrent = false
        queueActions.enqueue("blocked")
        assertEquals(2, composer.queue.entries.size)
        queueActions.edit("q-1", "edited")
        assertEquals("one", composer.queue.entries[0].text)
        queueActions.move("q-2", "q-1")
        assertEquals("q-1", composer.queue.entries[0].id)
        queueActions.remove("q-1")
        assertEquals(2, composer.queue.entries.size)
        queueActions.toComposer("q-1")
        assertEquals("", composer.input)
        queueActions.resume("q-1")
        assertNull(resumed)
        queueActions.dragging(false)
        assertFalse(composer.holdingQueue)

        targetCurrent = true
        queueActions.resume("q-1")
        assertEquals(first, resumed)

        // Manual group invite rechecks original session, auth, groupSending, and room creation on click.
        val target = makeTarget(session = composer, room = null)
        val transcriptTools =
            TranscriptToolController(
                target = null,
                currentSession = { state.current },
                canRead = { true },
                isAvailable = true,
            )
        val referenceAccess = ReferenceAccess(api, taskAccess) { emptyList() }
        val referenceControls =
            ConversationReferences(
                session = composer,
                target = null,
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
        var meetings = 0
        val inviteAction =
            requireNotNull(
                buildRootStructuredActions(
                    target = target,
                    state = state,
                    groups = groups,
                    currentRoomSlot = composer.composerSlot,
                    roomProfile = profile,
                    toolsEditable = true,
                    forkContext = null,
                    destination = null,
                    referenceControls = referenceControls,
                    transcriptTools = transcriptTools,
                    forkCoordinator = forkCoordinator,
                    groupWorkgroup = groupWorkgroup,
                    taskAccess = taskAccess,
                    showMeeting = { _, _ -> meetings++ },
                ).firstOrNull { it.id == ConversationActionId.InviteGroup },
            )

        inviteAction.onClick()
        assertEquals(1, meetings)

        val other = state.trackSession("sid-other-invite", profile, fromNativeCreate = true)
        state.currentKey = other.key
        inviteAction.onClick()
        assertEquals(1, meetings)
        state.currentKey = composer.key

        state.authGeneration += 1
        inviteAction.onClick()
        assertEquals(1, meetings)
        state.authGeneration = target.capturedAuth

        composer.groupSending = true
        inviteAction.onClick()
        assertEquals(1, meetings)
        composer.groupSending = false

        val (createdGroups, _) = bindRoom(slot = composer.composerSlot, roomId = "created-invite", created = true)
        val staleInviteAction =
            requireNotNull(
                buildRootStructuredActions(
                    target = target,
                    state = state,
                    groups = createdGroups,
                    currentRoomSlot = composer.composerSlot,
                    roomProfile = profile,
                    toolsEditable = true,
                    forkContext = null,
                    destination = null,
                    referenceControls = referenceControls,
                    transcriptTools = transcriptTools,
                    forkCoordinator = forkCoordinator,
                    groupWorkgroup = groupWorkgroup,
                    taskAccess = taskAccess,
                    showMeeting = { _, _ -> meetings++ },
                ).firstOrNull { it.id == ConversationActionId.InviteGroup },
            )
        staleInviteAction.onClick()
        assertEquals(1, meetings)
    }

    private fun testApplier(): AbstractApplier<Unit> =
        object : AbstractApplier<Unit>(Unit) {
            override fun insertBottomUp(
                index: Int,
                instance: Unit,
            ) = Unit

            override fun insertTopDown(
                index: Int,
                instance: Unit,
            ) = Unit

            override fun move(
                from: Int,
                to: Int,
                count: Int,
            ) = Unit

            override fun remove(
                index: Int,
                count: Int,
            ) = Unit

            override fun onClear() = Unit
        }

    @Test
    fun rememberComposerQueueActionsLocksOriginalTargetAcrossRecompositionAndPendingSteer() =
        runTest {
            val testDispatcher = StandardTestDispatcher(testScheduler)
            var localState: ChatState? = null
            var localProfiles: BotProfileStore? = null
            var recomposer: Recomposer? = null
            var surface: Composition? = null
            var link: NativeGatewayConnection? = null
            try {
                Dispatchers.setMain(testDispatcher)
                val stateLocal = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
                localState = stateLocal
                val profilesLocal =
                    BotProfileStore(
                        BotProfileClient { _, _, _ -> error("No profile requests") },
                        loadDirectory = { NativeProfileDirectory(profile, listOf(profile, "other")) },
                        dispatcher = Dispatchers.Unconfined,
                    )
                localProfiles = profilesLocal
                val localSprint =
                    SprintWorkspaceController(
                        device,
                        api,
                        account,
                        stateLocal.appScope,
                        { stateLocal.authGeneration },
                        { stateLocal.logged },
                    )
                val localWave2 =
                    Wave2WorkspaceController(
                        context = wave2Device,
                        api = api,
                        sprint = localSprint,
                        accountKey = account,
                        scope = stateLocal.appScope,
                        currentAuthGeneration = { stateLocal.authGeneration },
                        isLogged = { stateLocal.logged },
                        isProfileAllowed = { true },
                        directoryGrant = profilesLocal::avatarGrant,
                    )
                val localGroups = HostedGroups(device, account) { error("No gateway") }.also(extraGroups::add)
                val localPersonalAccess = PersonalSessionAccess(prefs, recoverSources = { emptySet() })
                val localTaskAccess = TaskAccess(api, stateLocal, profilesLocal, localSprint, localPersonalAccess)
                val localAccess =
                    RootSessionAccessPolicy(
                        state = stateLocal,
                        profiles = profilesLocal,
                        botPreferences = BotProfilePreferences(prefs, account),
                        groups = localGroups,
                        readingPositions = ChatReadingPositionStore(prefs, account),
                        inputHistories = ComposerHistoryBook(device, account, api),
                    ).apply {
                        bindDirectoryOwners(localSprint, localPersonalAccess, localTaskAccess)
                    }
                val localHistoryLoader =
                    SessionHistoryLoader(
                        api = api,
                        state = stateLocal,
                        scope = stateLocal.appScope,
                        authGeneration = stateLocal.authGeneration,
                        localSearch = Wave8NoopHistorySearch(),
                        canDisplayProfile = localAccess::canDisplayProfile,
                        onUnauthorized = {},
                        archivedEntries = { localSprint.archivedEntries.values.flatten() },
                    )
                val localIndex = LibraryArtifactIndex(wave2Device, account)
                val localPort =
                    object : ChatInputTaskPort {
                        override val api: Api = this@Wave8ChatSurfaceOwnershipTest.api
                        override val accountKey: String = account
                        override val dashboardAccount: DashboardAccount? = null
                        override val state: ChatState = stateLocal
                        override val prefs: SharedPreferences = this@Wave8ChatSurfaceOwnershipTest.prefs
                        override val scope: CoroutineScope = stateLocal.appScope
                        override val profiles: BotProfileStore = profilesLocal
                        override val groups: HostedGroups = localGroups
                        override val workgroupStore: WorkgroupDraftStore = WorkgroupDraftStore(wave2Device, account)
                        override val attachmentStore: ComposerAttachmentStore = ComposerAttachmentStore(wave2Device)
                        override val attachmentIntake: AttachmentIntake =
                            AttachmentIntake(stateLocal, attachmentStore) { _, _ -> true }
                        override val sprint: SprintWorkspaceController = localSprint
                        override val wave2: Wave2WorkspaceController = localWave2
                        override val taskAccess: TaskAccess = localTaskAccess
                        override val chatContracts: Map<String, NativeChatContract> =
                            mapOf(profile to NativeChatContract.SessionAuthority)
                        override val referenceAccess: ReferenceAccess = ReferenceAccess(api, localTaskAccess) { emptyList() }
                        override val foregroundReplies: ForegroundVoiceReplies =
                            ForegroundVoiceReplies(account, stateLocal.appScope) { _, _, _ -> }
                        override val artifactReconciler: SessionArtifactReconciler =
                            SessionArtifactReconciler(localIndex, ConfirmedDeliveries(localIndex::sourceOwner))
                        override val historyLoader: SessionHistoryLoader = localHistoryLoader
                        override val observationCoordinator: SessionObservationCoordinator =
                            SessionObservationCoordinator(
                                readStoredReceipt = { _, _, _, _ -> error("No receipt") },
                                onClearedStaleObserved = { _, _ -> },
                                onTerminalObserved = { _, _, _ -> },
                                onUnauthorized = {},
                            )
                        override val markers: MessageReadState = this@Wave8ChatSurfaceOwnershipTest.markers

                        override fun runningInput(): RunningInput = RunningInput.Queue

                        override fun inputHistoryFor(session: SessionState): ComposerHistory? = null

                        override fun notifyDirectoryChanged(profile: String?) = Unit

                        override fun onUnauthorized(authGeneration: Int) = Unit
                    }
                val localTurnCommands = createWave8TestTurnCommands(stateLocal, prefs, account, localHistoryLoader)
                val navigation = MobileNavigation(HomePage.Chat, account, stateLocal.authGeneration)
                val attachmentIntake = AttachmentIntake(stateLocal, localPort.attachmentStore) { _, _ -> true }
                val recomposerLocal = Recomposer(coroutineContext)
                recomposer = recomposerLocal
                val surfaceLocal = Composition(testApplier(), recomposerLocal)
                surface = surfaceLocal
                val wire =
                    AuthoritySocketFixture(
                        owner = NativeUploadOwner(account, profile),
                        target = RunningTarget(profile, "sid-a", "epoch", NativeAdmission("turn", 4)),
                    ) { _, _ ->
                        JSONObject()
                            .put("status", "queued")
                            .put("text", "steer-a")
                            .put("execution_generation", 4)
                            .put("authority_epoch", 3)
                    }
                val linkLocal = wire.attach()
                link = linkLocal
                profilesLocal.refreshDirectory()
                val sessionA =
                    stateLocal.trackSession("sid-a", profile, fromNativeCreate = true).apply {
                        lastCreateKey = "orig-a"
                    }
                val sessionB = stateLocal.trackSession("sid-b", profile, fromNativeCreate = true)
                stateLocal.currentKey = sessionA.key

                val qA = QueuedPrompt("q-a", "steer-a")
                val qA2 = QueuedPrompt("q-a2", "second-a")
                assertTrue(sessionA.saveComposer(ComposerQueue(entries = listOf(qA, qA2), paused = true)))
                val qB = QueuedPrompt("q-b", "keep-b")
                assertTrue(sessionB.saveComposer(ComposerQueue(entries = listOf(qB), paused = true)))

                val turnA =
                    LiveTurn().apply {
                        native =
                            NativeTurnStream(NativeCheckpoint("epoch", 0, "turn", maybeAccepted = true)).apply {
                                bind("turn", 4)
                                connection = linkLocal
                            }
                    }
                sessionA.live = turnA

                fun targetFor(s: SessionState) =
                    ActiveChatSessionTarget(
                        state = stateLocal,
                        session = s,
                        capturedAuth = stateLocal.authGeneration,
                        profile = s.botProfile,
                        room = null,
                        minimal = false,
                        showVerifiedHistory = true,
                        showSessionHistory = true,
                        isPrivateAuthority = true,
                        access = localAccess,
                        crossesForkBoundary = localHistoryLoader::crossesForkBoundary,
                    )

                lateinit var composedActions: ComposerQueueActions
                lateinit var composedInline: ChatInlineGoalQueueOwner
                var composedNative: NativeComposerActions? = null

                fun compose(target: ActiveChatSessionTarget) {
                    surfaceLocal.setContent {
                        composedActions =
                            rememberComposerQueueActions(
                                target = target,
                                state = stateLocal,
                                groups = localGroups,
                                scope = stateLocal.appScope,
                                turnCommands = localTurnCommands,
                            )
                        composedInline =
                            rememberChatInlineGoalQueueOwner(
                                target = target,
                                port = localPort,
                                features = HermesFeatures(),
                                onInspectDetachedProgress = {},
                            )
                        composedNative =
                            rememberComposerActions(
                                target = target,
                                port = localPort,
                                navigation = navigation,
                                attachmentIntake = attachmentIntake,
                                turnCommands = localTurnCommands,
                                canReview = { false },
                            )
                    }
                }

                compose(targetFor(sessionA))
                val actionsA = composedActions
                val inlineOwnerA = requireNotNull(composedInline.owner)
                val nativeActionsA = requireNotNull(composedNative)
                assertTrue(inlineOwnerA.allowed())
                assertTrue(nativeActionsA.owner.allowed())

                // Stage steer for A while A is current; the coroutine is held by StandardTestDispatcher.
                actionsA.steerCard(qA.id, turnA)
                assertEquals(
                    qA.id,
                    sessionA.queue.steering
                        ?.prompt
                        ?.id,
                )
                assertEquals(0, wire.methods.count { it == "session.steer" })

                // Switch active session to B AND recompose so rememberUpdatedState slots point at B.
                stateLocal.currentKey = sessionB.key
                compose(targetFor(sessionB))
                assertFalse(inlineOwnerA.allowed())
                assertFalse(nativeActionsA.owner.allowed())

                // Release A's pending steer coroutine after recomposing to B: zero frames sent!
                testScheduler.runCurrent()
                assertEquals(0, wire.methods.count { it == "session.steer" })
                assertTrue(sessionA.messages.isEmpty())
                assertNull(sessionA.queue.steering)
                assertTrue(sessionA.queue.paused)
                val retained = sessionA.queue.entries.first { it.id == qA.id }
                assertFalse(retained.uncertain)

                val queueABefore = sessionA.queue
                val queueBBefore = sessionB.queue
                val inputABefore = sessionA.input
                val inputBBefore = sessionB.input

                // Retained A callbacks must not mutate A or B or send while B is current and recomposed.
                actionsA.enqueue("blocked-enqueue")
                actionsA.edit(qA.id, "mutated")
                actionsA.move(qA2.id, qA.id)
                actionsA.remove(qA.id)
                actionsA.toComposer(qA.id)
                actionsA.reviewed(qA.id)
                actionsA.resume(qA.id)
                actionsA.steerInput("blocked-steer", turnA)
                actionsA.steerCard(qA2.id, turnA)
                actionsA.dragging(true)
                testScheduler.runCurrent()

                assertEquals(queueABefore, sessionA.queue)
                assertEquals(inputABefore, sessionA.input)
                assertFalse(sessionA.holdingQueue)
                assertEquals(queueBBefore, sessionB.queue)
                assertEquals(inputBBefore, sessionB.input)
                assertEquals(0, wire.methods.count { it == "session.steer" })

                // Releasing an existing drag hold remains allowed even when stale.
                sessionA.holdQueue(true)
                actionsA.dragging(false)
                assertFalse(sessionA.holdingQueue)
            } finally {
                surface?.dispose()
                recomposer?.cancel()
                link?.close()
                localState?.appScope?.cancel()
                localProfiles?.close()
                Dispatchers.setMain(Dispatchers.Unconfined)
            }
        }

    @Test
    fun rememberComposerQueueActionsBlocksStaleCallbacksAfterSameComposerBotSwitchRoomBindAndRevocation() =
        runTest {
            var allowedProfiles = listOf(profile, "other")
            var dynamicProfiles: BotProfileStore? = null
            var localState: ChatState? = null
            var recomposer: Recomposer? = null
            var surface: Composition? = null
            try {
                val profilesLocal =
                    BotProfileStore(
                        BotProfileClient { _, _, _ -> error("No profile requests") },
                        loadDirectory = { NativeProfileDirectory(allowedProfiles.first(), allowedProfiles) },
                        dispatcher = Dispatchers.Unconfined,
                    )
                dynamicProfiles = profilesLocal
                val stateLocal = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
                localState = stateLocal
                val localSprint =
                    SprintWorkspaceController(
                        device,
                        api,
                        account,
                        stateLocal.appScope,
                        { stateLocal.authGeneration },
                        { stateLocal.logged },
                    )
                val localGroups = HostedGroups(device, account) { error("No gateway") }.also(extraGroups::add)
                val localPersonalAccess = PersonalSessionAccess(prefs, recoverSources = { emptySet() })
                val localTaskAccess = TaskAccess(api, stateLocal, profilesLocal, localSprint, localPersonalAccess)
                val localAccess =
                    RootSessionAccessPolicy(
                        state = stateLocal,
                        profiles = profilesLocal,
                        botPreferences = BotProfilePreferences(prefs, account),
                        groups = localGroups,
                        readingPositions = ChatReadingPositionStore(prefs, account),
                        inputHistories = ComposerHistoryBook(device, account, api),
                    ).apply {
                        bindDirectoryOwners(localSprint, localPersonalAccess, localTaskAccess)
                    }
                val localHistoryLoader =
                    SessionHistoryLoader(
                        api = api,
                        state = stateLocal,
                        scope = stateLocal.appScope,
                        authGeneration = stateLocal.authGeneration,
                        localSearch = Wave8NoopHistorySearch(),
                        canDisplayProfile = localAccess::canDisplayProfile,
                        onUnauthorized = {},
                        archivedEntries = { localSprint.archivedEntries.values.flatten() },
                    )
                val localTurnCommands = createWave8TestTurnCommands(stateLocal, prefs, account, localHistoryLoader)
                val recomposerLocal = Recomposer(coroutineContext)
                recomposer = recomposerLocal
                val surfaceLocal = Composition(testApplier(), recomposerLocal)
                surface = surfaceLocal
                profilesLocal.refreshDirectory()
                val composer = stateLocal.composer
                stateLocal.currentKey = composer.key

                fun targetFor(
                    s: SessionState,
                    targetGroups: HostedGroups = localGroups,
                ) = ActiveChatSessionTarget(
                    state = stateLocal,
                    session = s,
                    capturedAuth = stateLocal.authGeneration,
                    profile = s.botProfile,
                    room = localAccess.roomSlot(s)?.let(targetGroups::roomForDraft),
                    minimal = false,
                    showVerifiedHistory = true,
                    showSessionHistory = true,
                    isPrivateAuthority = true,
                    access = localAccess,
                    crossesForkBoundary = localHistoryLoader::crossesForkBoundary,
                )

                lateinit var composedActions: ComposerQueueActions

                fun compose(
                    target: ActiveChatSessionTarget,
                    targetGroups: HostedGroups = localGroups,
                ) {
                    surfaceLocal.setContent {
                        composedActions =
                            rememberComposerQueueActions(
                                target = target,
                                state = stateLocal,
                                groups = targetGroups,
                                scope = stateLocal.appScope,
                                turnCommands = localTurnCommands,
                            )
                    }
                }

                // 1) Same composer instance transitioning null -> rose via newChatFor(bindInitial = true).
                compose(targetFor(composer))
                val actionsInitial = composedActions
                stateLocal.newChatFor(profile, bindInitial = true)
                assertSame(composer, stateLocal.current)
                assertEquals(profile, composer.botProfile)
                val q1 = QueuedPrompt("q-1", "one")
                val q2 = QueuedPrompt("q-2", "two")
                assertTrue(composer.saveComposer(ComposerQueue(entries = listOf(q1, q2), paused = true)))
                compose(targetFor(composer))
                val actionsRose = composedActions
                assertNotSame(actionsInitial, actionsRose)
                actionsRose.edit(q1.id, "one-rose")
                assertEquals(
                    "one-rose",
                    composer.queue.entries
                        .first { it.id == q1.id }
                        .text,
                )
                val roseQueueBefore = composer.queue
                actionsInitial.enqueue("stale-initial")
                actionsInitial.edit(q1.id, "mutated")
                actionsInitial.remove(q1.id)
                actionsInitial.resume(q1.id)
                actionsInitial.dragging(true)
                assertEquals(roseQueueBefore, composer.queue)
                assertFalse(composer.holdingQueue)
                assertNull(composer.live)
                assertEquals("", composer.lastCreateKey)
                assertNull(composer.nativePending)

                // 2) Same composer instance switching Bot rose -> other and recomposing.
                composer.botProfile = "other"
                assertSame(composer, stateLocal.current)
                assertEquals("other", composer.botProfile)
                val qOther = QueuedPrompt("q-other", "other-msg")
                assertTrue(composer.saveComposer(ComposerQueue(entries = listOf(qOther), paused = true)))
                compose(targetFor(composer))
                val actionsOther = composedActions
                assertNotSame(actionsRose, actionsOther)
                actionsOther.edit(qOther.id, "other-msg-edited")
                assertEquals(
                    "other-msg-edited",
                    composer.queue.entries
                        .first { it.id == qOther.id }
                        .text,
                )
                val otherQueueBefore = composer.queue

                actionsRose.enqueue("stale")
                actionsRose.edit(qOther.id, "mutated")
                actionsRose.move(qOther.id, q1.id)
                actionsRose.remove(qOther.id)
                actionsRose.toComposer(qOther.id)
                actionsRose.reviewed(qOther.id)
                actionsRose.resume(qOther.id)
                actionsRose.dragging(true)
                assertEquals(otherQueueBefore, composer.queue)
                assertEquals("", composer.input)
                assertFalse(composer.holdingQueue)
                assertNull(composer.live)
                assertEquals("", composer.lastCreateKey)
                assertNull(composer.nativePending)

                // 3) Binding a room to composer's slot and recomposing with roomGroups blocks retained rose actions.
                composer.botProfile = profile
                assertTrue(composer.saveComposer(ComposerQueue(entries = listOf(q1, q2), paused = true)))
                compose(targetFor(composer))
                val actionsRoseFresh = composedActions
                val (roomGroups, _) = bindRoom(slot = composer.composerSlot, roomId = "bound-composer-room", created = true)
                compose(targetFor(composer, targetGroups = roomGroups), targetGroups = roomGroups)
                assertNotSame(actionsRoseFresh, composedActions)
                val boundQueueBefore = composer.queue
                actionsRoseFresh.enqueue("blocked-by-room")
                actionsRoseFresh.edit(q1.id, "blocked-edit")
                actionsRoseFresh.resume(q1.id)
                actionsRoseFresh.dragging(true)
                assertEquals(boundQueueBefore, composer.queue)
                assertFalse(composer.holdingQueue)
                assertNull(composer.live)
                assertEquals("", composer.lastCreateKey)
                assertNull(composer.nativePending)

                // 4) Revoking rose in the directory blocks enqueue and resume via live auth recheck.
                device
                    .accountPreferences("groups", account)
                    .edit()
                    .remove("bind:${composer.composerSlot}")
                    .commit()
                val cleanGroups = HostedGroups(device, account) { error("No gateway") }.also(extraGroups::add)
                assertNull(cleanGroups.roomForDraft(composer.composerSlot))
                compose(targetFor(composer, targetGroups = cleanGroups), targetGroups = cleanGroups)
                val actionsRoseLive = composedActions
                allowedProfiles = listOf("other")
                profilesLocal.refreshDirectory()
                val revokedQueueBefore = composer.queue
                actionsRoseLive.enqueue("blocked-by-revoke")
                actionsRoseLive.resume(q1.id)
                assertEquals(revokedQueueBefore, composer.queue)
                assertNull(composer.live)
                assertEquals("", composer.lastCreateKey)
                assertNull(composer.nativePending)

                // 5) Auth flip and holdForAccessLoss block retained actions with zero writes/sends.
                allowedProfiles = listOf(profile, "other")
                profilesLocal.refreshDirectory()
                stateLocal.authGeneration += 1
                val authQueueBefore = composer.queue
                actionsRoseLive.enqueue("blocked-by-auth")
                actionsRoseLive.resume(q1.id)
                actionsRoseLive.dragging(true)
                assertEquals(authQueueBefore, composer.queue)
                assertFalse(composer.holdingQueue)

                stateLocal.authGeneration -= 1
                composer.holdForAccessLoss()
                val accessQueueBefore = composer.queue
                actionsRoseLive.enqueue("blocked-by-access-rev")
                actionsRoseLive.edit(q1.id, "blocked-by-access-rev")
                actionsRoseLive.resume(q1.id)
                actionsRoseLive.dragging(true)
                assertEquals(accessQueueBefore, composer.queue)
                assertFalse(composer.holdingQueue)
                assertNull(composer.live)
                assertEquals("", composer.lastCreateKey)
                assertNull(composer.nativePending)
            } finally {
                surface?.dispose()
                recomposer?.cancel()
                localState?.appScope?.cancel()
                dynamicProfiles?.close()
            }
        }

    @Test
    fun sendGroupRoutesThroughTurnOrchestratorRetirement() {
        var calls = 0
        val finishResults = mutableListOf<Boolean>()
        val commands =
            createWave8TestTurnCommands(
                state = state,
                prefs = prefs,
                accountKey = account,
                historyLoader = historyLoader,
                sendGroup = { _, _, _, _, finishEdit ->
                    calls++
                    finishEdit(true)
                    true
                },
            )
        assertTrue(commands.sendGroup(session, "hi", emptyList(), consumeDraft = false) { finishResults += it })
        assertEquals(1, calls)
        assertEquals(listOf(true), finishResults)

        commands.orchestrator.retire()
        assertFalse(commands.sendGroup(session, "after-retire", emptyList(), consumeDraft = false) { finishResults += it })
        assertEquals(1, calls)
        assertEquals(listOf(true, false), finishResults)
    }

    @Test
    fun rememberRootTranscriptToolControllerLocksCanReadAcrossRecomposition() =
        runTest {
            var recomposer: Recomposer? = null
            var surface: Composition? = null
            try {
                val recomposerLocal = Recomposer(coroutineContext)
                recomposer = recomposerLocal
                val surfaceLocal = Composition(testApplier(), recomposerLocal)
                surface = surfaceLocal
                val sessionB = state.trackSession("sid-w8-b", profile, fromNativeCreate = true)
                lateinit var composedController: TranscriptToolController

                fun compose(s: SessionState) {
                    surfaceLocal.setContent {
                        composedController =
                            rememberRootTranscriptToolController(
                                state = state,
                                groups = groups,
                                access = access,
                                historyLoader = historyLoader,
                                session = s,
                                currentRoom = null,
                                currentRoomSlot = null,
                                transcriptAvailable = true,
                            )
                    }
                }

                compose(session)
                val controllerA = composedController
                assertTrue(controllerA.canOpen())

                state.currentKey = sessionB.key
                session.botProfile = "revoked"
                compose(sessionB)
                val controllerB = composedController
                assertNotSame(controllerA, controllerB)

                assertFalse(controllerA.canOpen())
                assertFalse(controllerA.openShare(null))
                assertFalse(controllerA.openSearchQuery("q"))
                assertNull(controllerA.request)
                assertTrue(controllerB.openSearchQuery("q"))
            } finally {
                surface?.dispose()
                recomposer?.cancel()
            }
        }

    @Test
    fun rememberComposerActionsAndInlineGoalQueueStayLockedAndSyncWithoutSideEffectLag() =
        runTest {
            var recomposer: Recomposer? = null
            var surface: Composition? = null
            try {
                val localChatContracts = mutableMapOf(profile to NativeChatContract.SessionAuthority)
                val basePort = makePort()
                val localPort =
                    object : ChatInputTaskPort by basePort {
                        override val chatContracts: Map<String, NativeChatContract> = localChatContracts
                    }
                val navigation = MobileNavigation(HomePage.Chat, account, state.authGeneration)
                val attachmentIntake = AttachmentIntake(state, basePort.attachmentStore) { _, _ -> true }
                val recomposerLocal = Recomposer(coroutineContext)
                recomposer = recomposerLocal
                val surfaceLocal = Composition(testApplier(), recomposerLocal)
                surface = surfaceLocal

                var composedNative: NativeComposerActions? = null
                lateinit var composedInline: ChatInlineGoalQueueOwner

                fun targetFor(
                    s: SessionState,
                    room: HostedGroupRoom? = null,
                    minimal: Boolean = false,
                    isPrivateAuthority: Boolean = true,
                ) = ActiveChatSessionTarget(
                    state = state,
                    session = s,
                    capturedAuth = state.authGeneration,
                    profile = s.botProfile,
                    room = room,
                    minimal = minimal,
                    showVerifiedHistory = true,
                    showSessionHistory = true,
                    isPrivateAuthority = isPrivateAuthority,
                    access = access,
                    crossesForkBoundary = historyLoader::crossesForkBoundary,
                )

                fun compose(
                    target: ActiveChatSessionTarget,
                    canReview: Boolean = false,
                ) {
                    surfaceLocal.setContent {
                        composedNative =
                            rememberComposerActions(
                                target = target,
                                port = localPort,
                                navigation = navigation,
                                attachmentIntake = attachmentIntake,
                                turnCommands = createWave8TestTurnCommands(state, prefs, account, historyLoader),
                                canReview = { canReview },
                            )
                        composedInline =
                            rememberChatInlineGoalQueueOwner(
                                target = target,
                                port = localPort,
                                features = HermesFeatures(),
                                onInspectDetachedProgress = {},
                            )
                    }
                }

                // H4: early return on minimal = true must still turn retained owner & reviewAvailable false.
                compose(targetFor(session, minimal = false), canReview = false)
                val nativeA = requireNotNull(composedNative)
                assertTrue(nativeA.owner.allowed())
                assertFalse(nativeA.reviewAvailable())

                compose(targetFor(session, minimal = true), canReview = true)
                assertNull(composedNative)
                assertFalse(nativeA.owner.allowed())
                assertFalse(nativeA.reviewAvailable())

                localChatContracts[profile] = NativeChatContract.PlainDesktop
                compose(targetFor(session, minimal = false), canReview = true)
                assertFalse(nativeA.owner.allowed())
                assertFalse(nativeA.reviewAvailable())

                // H5: inline queue flags must update synchronously and not leak across remember(null) to group rooms.
                localChatContracts[profile] = NativeChatContract.SessionAuthority
                val placeholder = state.trackSession("sid-h5-ph", profile, fromNativeCreate = true).apply { placeholderSid = true }
                state.currentKey = placeholder.key
                sprint.serverQueueHeld[placeholder.key] = true
                sprint.serverQueueError[placeholder.key] = "held-err"
                compose(targetFor(placeholder, isPrivateAuthority = true))
                assertNull(composedInline.owner)
                val initialQueue = composedInline.queueControlsSlice().serverQueue
                assertTrue(initialQueue.held)
                assertEquals("held-err", initialQueue.error)
                assertFalse(initialQueue.unconfirmed)

                sprint.serverQueueUnconfirmed[placeholder.key] = true
                compose(targetFor(placeholder, isPrivateAuthority = true))
                assertTrue(composedInline.queueControlsSlice().serverQueue.unconfirmed)

                val (_, room) = bindRoom(slot = "h5-room")
                val groupSession = state.trackSession("sid-h5-grp", profile, fromNativeCreate = true).apply { hostedRoomKey = room.key }
                state.currentKey = groupSession.key
                compose(targetFor(groupSession, room = room, isPrivateAuthority = false))
                assertNull(composedInline.owner)
                val groupQueue = composedInline.queueControlsSlice().serverQueue
                assertFalse(groupQueue.held)
                assertFalse(groupQueue.unconfirmed)
                assertFalse(groupQueue.resuming)
                assertNull(groupQueue.error)
            } finally {
                surface?.dispose()
                recomposer?.cancel()
            }
        }

    @Test
    fun sameComposerBotSwitchBlocksTurnQuoteInviteKeyboardAndRewriteActions() {
        val composer = state.composer
        state.newChatFor(profile, bindInitial = true)
        assertSame(composer, state.current)
        composer.saveComposer(ComposerQueue(entries = listOf(QueuedPrompt("seed-h6", "first"))))
        val target = makeTarget(session = composer, room = null)
        val navigation = MobileNavigation(HomePage.Chat, account, state.authGeneration)
        val turnCommands = createWave8TestTurnCommands(state, prefs, account, historyLoader)
        val parity = createWave8TestParityRootState(wave2Device, api, account, navigation)
        val slashHandle =
            RootChatSlashAndReplyHandle(
                reviewedTask = taskAccess.locate(composer),
                commandRoute = taskAccess.routeEpoch,
                pendingRewrite = null,
                handoffProfile = profile,
                stillPendingRewrite = { false },
                chatSlashCaps = null,
                retainsReplyTarget = { true },
                replyVisible = { true },
                mayReply = { true },
                chooseCommandStop = {},
            )
        val turnActions =
            assembleChatTurnActions(
                target = target,
                port = makePort(),
                turnCommands = turnCommands,
                parity = parity,
                slashHandle = slashHandle,
                onRetryHistory = {},
                onTakeOver = null,
                onRefreshUnavailableRoute = null,
                recoveryActions = null,
            )
        var rewrittenCalls = 0
        val rewritePlain =
            requireNotNull(
                buildChatRewriteAsNewAction(
                    target = target,
                    mayRead = true,
                    toolsEditable = true,
                    groups = groups,
                    chatContracts = mapOf(profile to NativeChatContract.PlainDesktop),
                    scope = state.appScope,
                    onSendGroup = { _, _, _ -> false },
                    onStartRewritten = { _, _, _, _ ->
                        rewrittenCalls++
                        true
                    },
                ),
            )
        assertTrue(target.canQuoteNow(groups))
        assertTrue(target.canOpenManualGroupInviteNow(state, groups))
        assertTrue(target.isKeyboardOwnerCurrent(navigation, groups))
        assertTrue(target.canUseToolAccountNow(groups))
        assertTrue(target.canUsePhoneAssistAccountNow(mayRead = true, groups = groups))

        // Switch Bot in-place on the SAME composer instance.
        composer.botProfile = "other"
        turnActions.onSend("blocked-after-bot-switch")
        assertEquals(1, composer.queue.entries.size)
        assertFalse(target.canQuoteNow(groups))
        assertFalse(target.canOpenManualGroupInviteNow(state, groups))
        assertFalse(target.isKeyboardOwnerCurrent(navigation, groups))
        assertFalse(target.canUseToolAccountNow(groups))
        assertFalse(target.canUsePhoneAssistAccountNow(mayRead = true, groups = groups))
        assertFalse(rewritePlain("blocked-rewrite") {})
        assertEquals(0, rewrittenCalls)
    }
}
