package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CoroutineScope

/**
 * Signed-in gate at the root of an account session. Keeps login rendering and prompt deadline
 * observation out of `MainActivity.Root`.
 */
@Composable
internal fun SignedInRootEntry(
    state: ChatState,
    onLogin: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    if (!state.logged) {
        onLogin()
        return
    }
    ObservePromptDeadlines(state)
    content()
}

/**
 * Strictly non-UI, account-scoped runtime core shared across turn orchestration, cold-start
 * restore, observers, and workspace hosts. Dynamic environment reads go through Compose [State]
 * holders so recompositions never expose stale snapshots.
 */
@Stable
internal class RootAccountRuntime(
    val appContext: Context,
    val api: Api,
    val accountKey: String,
    val dashboardAccount: DashboardAccount?,
    val state: ChatState,
    val prefs: SharedPreferences,
    val scope: CoroutineScope,
    val botPreferences: BotProfilePreferences,
    val scheduledDrafts: ScheduledDraftStore,
    val markers: MessageReadState,
    val groupPresets: GroupPresets,
    val inputHistories: ComposerHistoryBook,
    val templates: TaskTemplateStore,
    val localSearch: LocalSessionSearch,
    val profiles: BotProfileStore,
    val botCreator: DashboardBotCreator,
    val chatContracts: SnapshotStateMap<String, NativeChatContract>,
    val workspaces: WorkspaceReadStores,
    val resultInbox: ResultInboxStore,
    val groups: HostedGroups,
    val groupPeers: GroupPeerCoordinator,
    val workgroupStore: WorkgroupDraftStore,
    val readingPositions: ChatReadingPositionStore,
    val attachmentStore: ComposerAttachmentStore,
    val access: RootSessionAccessPolicy,
    val sprint: SprintWorkspaceController,
    val organization: SessionOrganization,
    val personalAccess: PersonalSessionAccess,
    val archives: ArchiveChanges,
    val wave2: Wave2WorkspaceController,
    val taskAccess: TaskAccess,
    val agentDistributionClient: AgentDistributionClient?,
    val botProfileClient: BotProfileClient,
    val subagentControlClient: SubagentControlClient,
    val accountLibrary: AccountLibrary,
    val groupRoomRefresh: RootGroupRoomRefreshCoordinator,
    val connectionState: RootConnectionStatusState,
    val capabilityReads: CapabilityReads,
    val persistence: WorkspacePersistenceCoordinator,
    val lifecycle: RootWorkspaceLifecycleOwner,
    val accountSwitch: RootAccountSwitchCoordinator,
    val evictionCoordinator: SessionEvictionCoordinator,
    val directoryOwner: SessionDirectoryObservationOwner,
    val directoryHandles: DirectoryObservationHandles,
    val directoryPolling: DirectoryPolling,
    val conversationReads: RootConversationReads,
    private val networkState: State<NetworkEnvironment>,
    private val chatConnectionsState: State<Map<String, Long>>,
    private val forkLinksState: State<List<SessionForkLink>>,
) {
    val directoryRouter: DirectorySessionRouter get() = directoryHandles.directoryRouter
    val artifactReconciler: SessionArtifactReconciler get() = directoryHandles.artifactReconciler
    val observationCoordinator: SessionObservationCoordinator get() = directoryHandles.observationCoordinator
    val historyLoader: SessionHistoryLoader get() = directoryHandles.historyLoader
    val referenceAccess: ReferenceAccess get() = directoryHandles.referenceAccess
    val foregroundReplies: ForegroundVoiceReplies get() = directoryHandles.foregroundReplies
    val activeProfiles: SnapshotStateMap<String?, Boolean> get() = directoryHandles.activeProfiles
    val transcripts: SessionTranscriptCache get() = directoryHandles.historyLoader.transcripts
    val capabilitySnapshots: Map<String, ProfileCapabilitySnapshot> get() = capabilityReads.values
    val primaryBot: String? get() = profiles.directory?.defaultProfile
    val network: NetworkEnvironment get() = networkState.value
    val networkRoute: RootNetworkRouteState get() = resolveRootNetworkRoute(api.services, networkState.value, state.logged)
    val chatConnections: Map<String, Long> get() = chatConnectionsState.value
    val forkLinks: List<SessionForkLink> get() = forkLinksState.value
    val minimal: Boolean get() = botPreferences.activeMode == UsageMode.Minimal

    fun branchPrefs(profile: String?): SharedPreferences = branchPrefsFor(appContext, prefs, accountKey, profile)
}

/**
 * Remembers and binds the non-UI account runtime, preserving every original `remember` key and
 * lifecycle effect. Callbacks that can rebuild with UI state (`onRevokeDiscoveries`,
 * `onOpenServerLogin`, `clearAssistDraft`, `onSignOut`) and dynamic snapshots (`network`,
 * `forkLinks`, `chatConnections`) are read through [rememberUpdatedState] / [collectAsState] so
 * closures never capture stale owners.
 */
@Composable
internal fun rememberRootAccountRuntime(
    dashboard: DashboardSessions,
    lifecycleOwner: Lifecycle,
    api: Api,
    state: ChatState,
    searchDatabaseName: String,
    prefs: SharedPreferences,
    accountKey: String,
    dashboardAccount: DashboardAccount?,
    accountPreferences: BotProfilePreferences?,
    recorder: VoiceAudioRecorderBackend?,
    includeExternalChannels: Boolean,
    artifactTracker: ArtifactDiscoveryTracker,
    onRevokeDiscoveries: (profile: String, sessionId: String?) -> Unit,
    onClearSearchMatches: (Set<String>, Set<String>) -> Unit,
    onMarkedConversationRead: () -> Unit,
    onOpenServerLogin: (originKey: String, suggestedProfile: String?) -> Unit,
    onSignOut: (String?) -> Unit,
    clearAssistDraft: () -> Unit,
): RootAccountRuntime {
    val ctx = LocalContext.current
    val appContext = ctx.applicationContext
    val scope = rememberCoroutineScope()
    val botPreferences = accountPreferences ?: remember(prefs, api, accountKey) { BotProfilePreferences(prefs, accountKey) }
    val scheduledDrafts = remember(accountKey) { ScheduledDraftStore(ctx.accountPreferences("scheduledDrafts", accountKey)) }
    val markers = remember(prefs, accountKey) { MessageReadState(prefs, accountKey) }
    val groupPresets = remember(prefs, accountKey) { GroupPresets(prefs, accountKey) }
    val inputHistories =
        remember(api, accountKey, state.authGeneration) {
            ComposerHistoryBook(appContext, accountKey, api)
        }
    val templates =
        remember(api, accountKey, state.authGeneration, api.nativeGateway.authenticationGeneration) {
            TaskTemplateStore(appContext, accountKey)
        }
    val localSearch = remember(ctx, searchDatabaseName, state.logged, state.authGeneration) { LocalSessionSearch(ctx, searchDatabaseName) }
    val profiles =
        rememberRootBotProfileStore(
            api = api,
            accountKey = accountKey,
            state = state,
            botPreferences = botPreferences,
            inputHistories = inputHistories,
            groupPresets = groupPresets,
            templates = templates,
            localSearch = localSearch,
        )
    val botCreator = remember(profiles) { DashboardBotCreator(api) }
    val chatContracts = remember(profiles) { mutableStateMapOf<String, NativeChatContract>() }
    val workspaces = remember(profiles) { WorkspaceReadStores(appContext, accountKey) }
    val resultInbox = remember(api) { ResultInboxStore.get(ctx, accountKey) }
    val groups = remember(profiles) { HostedGroups(appContext, accountKey, api.nativeGateway::withProfile) }
    val groupPeers =
        remember(groups, dashboard.credentialRevision) {
            val auth = state.authGeneration
            GroupPeerCoordinator(
                dashboard,
                api,
                groups,
                profiles,
                current = { state.logged && state.authGeneration == auth },
            )
        }
    val workgroupStore = remember(profiles) { WorkgroupDraftStore(appContext, accountKey) }
    val readingPositions =
        remember(api) {
            ChatReadingPositionStore(ctx.accountPreferences("readingPositions", accountKey), accountKey)
        }
    val access =
        rememberRootSessionAccessPolicy(
            state = state,
            profiles = profiles,
            botPreferences = botPreferences,
            groups = groups,
            readingPositions = readingPositions,
            inputHistories = inputHistories,
        )
    val currentOnRevokeDiscoveries = rememberUpdatedState(onRevokeDiscoveries)
    val sprint =
        remember(api, accountKey, chatContracts, profiles, state.logged, state.authGeneration) {
            SprintWorkspaceController(
                context = appContext,
                api = api,
                accountKey = accountKey,
                scope = scope,
                currentAuthGeneration = { state.authGeneration },
                isLogged = { state.logged },
                isProfileAllowed = access::canDisplayProfile,
                sessionAliases = access::sessionAliases,
                chatDraftPrefs = prefs,
                modelProfilePreferences = botPreferences,
                modelProfiles = profiles,
                revokeDiscoveries = { profile, sid -> currentOnRevokeDiscoveries.value(profile, sid) },
                onContractObserved = { profile, contract -> chatContracts[profile] = contract },
            )
        }
    val organization =
        remember(api, accountKey, state, sprint) {
            SessionOrganization(ctx.accountPreferences("shelves", accountKey)) { forkChildKeysFor(state, sprint) }
        }
    val personalAccess =
        remember(api, accountKey, organization, templates) {
            PersonalSessionAccess(
                ctx.accountPreferences("personalAccess", accountKey),
                savedSessions = { readSavedSessionIndex(prefs).entries },
            ) {
                personalSessionSources(
                    organization,
                    templates,
                    recoverAliases = true,
                    parents = forkParentMapFor(state, sprint),
                )
            }
        }
    val archives = remember(organization, state.authGeneration) { ArchiveChanges() }
    val wave2 =
        remember(api, sprint, accountKey, state.logged, state.authGeneration, recorder) {
            Wave2WorkspaceController(
                context = appContext,
                api = api,
                sprint = sprint,
                accountKey = accountKey,
                scope = scope,
                currentAuthGeneration = { state.authGeneration },
                isLogged = { state.logged },
                isProfileAllowed = access::canDisplayProfile,
                directoryGrant = profiles::avatarGrant,
                recorder = recorder,
                onToast = { shortMsg ->
                    Toast.makeText(ctx, shortMsg, Toast.LENGTH_SHORT).show()
                },
            )
        }
    val taskAccess =
        remember(api, state, profiles, sprint, personalAccess, state.authGeneration, api.nativeGateway.authenticationGeneration) {
            TaskAccess(api, state, profiles, sprint, personalAccess)
        }
    BindRootSessionAccessOwners(access, sprint, personalAccess, taskAccess)
    val agentDistributionClient =
        remember(api, accountKey, state.logged, state.authGeneration, api.nativeGateway.authenticationGeneration) {
            runCatching { api.nativeGateway.agentDistributionClient() }.getOrNull()
        }
    val botProfileClient =
        remember(api, accountKey) {
            BotProfileClient(api.nativeGateway)
        }
    val subagentControlClient =
        remember(api, accountKey, profiles, sprint, taskAccess, state.authGeneration) {
            createGuardedSubagentControlClient(api, state, profiles, sprint, taskAccess)
        }
    val accountLibrary =
        remember(wave2, groups) {
            val generation = state.authGeneration
            AccountLibrary(
                wave2,
                groups,
                { state.logged && state.authGeneration == generation },
                access::canDisplayProfile,
                { profile, id -> sprint.isDirectoryDenied(profile) || taskAccess.sessionHidden(profile, id) },
                access::sessionAliases,
                api.sentPhotos(),
            )
        }
    BindAccountLibraryEffects(accountLibrary, groups, templates)
    ListeningSession(accountKey, state.logged, profiles, groups, workspaces)
    val groupRoomRefresh = rememberRootGroupRoomRefreshCoordinator(groups, state.authGeneration)
    val connectionState = rememberRootConnectionStatusState(api, state, workspaces)
    val capabilityReads = remember(api, state.logged, state.authGeneration) { CapabilityReads(scope) }
    val network = rememberDeviceNetwork(ctx, lifecycleOwner)
    val networkState = rememberUpdatedState(network)
    val networkRoute = resolveRootNetworkRoute(api.services, network, state.logged)
    val chatConnectionsState = api.nativeGateway.activeChatConnections.collectAsState()
    val routes = access.routes
    val verifiedRoutes = access.verifiedRoutes
    val forkLinks = rememberRootForkLinks(ctx, prefs, accountKey, state, routes)
    val forkLinksState = rememberUpdatedState(forkLinks)
    val attachmentStore = remember(appContext) { ComposerAttachmentStore(appContext) }
    RootAttachmentCleanupEffect(ctx, prefs, api, accountKey, attachmentStore, groups, workgroupStore)
    val persistence =
        rememberWorkspacePersistenceCoordinator(
            prefs = prefs,
            state = state,
            accountKey = accountKey,
            saveReadingPosition = access::saveReadingPositionNow,
        )
    val lifecycle =
        rememberRootWorkspaceLifecycleOwner(
            context = ctx,
            api = api,
            state = state,
            wave2 = wave2,
            sprint = sprint,
            profiles = profiles,
            groups = groups,
            clearAssistDraft = clearAssistDraft,
            saveReadingPosition = access::saveReadingPositionNow,
            onSignOut = onSignOut,
            ownerKey = lifecycleOwner,
        )
    BindWorkspaceLifecycleObservers(lifecycleOwner, dashboardAccount, wave2, lifecycle)
    val currentOpenServerLogin = rememberUpdatedState(onOpenServerLogin)
    val accountSwitch =
        rememberRootAccountSwitchCoordinator(
            dashboard = dashboard,
            api = api,
            state = state,
            scope = scope,
            phoneOrigin = phoneOrigin,
            openServerLogin = { originKey ->
                currentOpenServerLogin.value(originKey, botPreferences.activeProfile ?: profiles.directory?.defaultProfile)
            },
            onFailureHint = { failure -> state.hint = failure },
        )
    BindListeningTtsEffect(ctx, accountKey, state, wave2, lifecycle::handle401)
    val evictionCoordinator =
        rememberSessionEvictionCoordinator(
            state = state,
            api = api,
            profiles = profiles,
            accountKey = accountKey,
            sprint = sprint,
            wave2 = wave2,
            persistence = persistence,
            stores =
                RootSessionEvictionStores(
                    archives = archives,
                    personalAccess = personalAccess,
                    organization = organization,
                    templates = templates,
                    workgroupStore = workgroupStore,
                    workspaces = workspaces,
                    resultInbox = resultInbox,
                    readingPositions = readingPositions,
                    artifactTracker = artifactTracker,
                ),
            onClearSearchMatches = onClearSearchMatches,
        )
    val directoryBinding =
        rememberSessionDirectoryObservationOwner(
            state = state,
            api = api,
            profiles = profiles,
            accountKey = accountKey,
            sprint = sprint,
            taskAccess = taskAccess,
            wave2 = wave2,
            persistence = persistence,
            localSearch = localSearch,
            capabilityReads = capabilityReads,
            chatContracts = chatContracts,
            eviction = evictionCoordinator,
            environment =
                RootDirectoryEnvironment(
                    servers = dashboard.servers,
                    networkRevision = networkRoute.networkRevision,
                    includeExternalChannels = includeExternalChannels,
                    verifiedRoutes = verifiedRoutes,
                    forkLinks = forkLinks,
                ),
            onUnauthorized = lifecycle::handle401,
        )
    val directoryOwner = directoryBinding.owner
    val directoryHandles = directoryBinding.handles
    val directoryPolling = directoryBinding.directoryPolling
    val conversationReads =
        rememberRootConversationReads(
            api = api,
            state = state,
            profiles = profiles,
            groups = groups,
            sprint = sprint,
            markers = markers,
            directoryRouter = directoryHandles.directoryRouter,
            resultInbox = resultInbox,
            onMarked = onMarkedConversationRead,
        )
    return remember(
        appContext,
        api,
        accountKey,
        dashboardAccount,
        state,
        prefs,
        scope,
        botPreferences,
        scheduledDrafts,
        markers,
        groupPresets,
        inputHistories,
        templates,
        localSearch,
        profiles,
        botCreator,
        chatContracts,
        workspaces,
        resultInbox,
        groups,
        groupPeers,
        workgroupStore,
        readingPositions,
        attachmentStore,
        access,
        sprint,
        organization,
        personalAccess,
        archives,
        wave2,
        taskAccess,
        agentDistributionClient,
        botProfileClient,
        subagentControlClient,
        accountLibrary,
        groupRoomRefresh,
        connectionState,
        capabilityReads,
        persistence,
        lifecycle,
        accountSwitch,
        evictionCoordinator,
        directoryOwner,
        directoryHandles,
        directoryPolling,
        conversationReads,
        networkState,
        chatConnectionsState,
        forkLinksState,
    ) {
        RootAccountRuntime(
            appContext = appContext,
            api = api,
            accountKey = accountKey,
            dashboardAccount = dashboardAccount,
            state = state,
            prefs = prefs,
            scope = scope,
            botPreferences = botPreferences,
            scheduledDrafts = scheduledDrafts,
            markers = markers,
            groupPresets = groupPresets,
            inputHistories = inputHistories,
            templates = templates,
            localSearch = localSearch,
            profiles = profiles,
            botCreator = botCreator,
            chatContracts = chatContracts,
            workspaces = workspaces,
            resultInbox = resultInbox,
            groups = groups,
            groupPeers = groupPeers,
            workgroupStore = workgroupStore,
            readingPositions = readingPositions,
            attachmentStore = attachmentStore,
            access = access,
            sprint = sprint,
            organization = organization,
            personalAccess = personalAccess,
            archives = archives,
            wave2 = wave2,
            taskAccess = taskAccess,
            agentDistributionClient = agentDistributionClient,
            botProfileClient = botProfileClient,
            subagentControlClient = subagentControlClient,
            accountLibrary = accountLibrary,
            groupRoomRefresh = groupRoomRefresh,
            connectionState = connectionState,
            capabilityReads = capabilityReads,
            persistence = persistence,
            lifecycle = lifecycle,
            accountSwitch = accountSwitch,
            evictionCoordinator = evictionCoordinator,
            directoryOwner = directoryOwner,
            directoryHandles = directoryHandles,
            directoryPolling = directoryPolling,
            conversationReads = conversationReads,
            networkState = networkState,
            chatConnectionsState = chatConnectionsState,
            forkLinksState = forkLinksState,
        )
    }
}

/**
 * Binds [inboxState] clearing to [lifecycle] via identity-checked CAS so `RootAccountRuntime`
 * never holds a UI-layer [RootResultAndInboxState] reference directly.
 */
@Composable
internal fun BindLifecycleInboxClearer(
    lifecycle: RootWorkspaceLifecycleOwner,
    inboxState: RootResultAndInboxState,
) {
    DisposableEffect(lifecycle, inboxState) {
        val clearer: () -> Unit = { inboxState.clearAll() }
        lifecycle.bindInboxClearer(clearer)
        onDispose { lifecycle.unbindInboxClearer(clearer) }
    }
}
