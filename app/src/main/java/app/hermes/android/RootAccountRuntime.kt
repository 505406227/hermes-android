package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

/**
 * Signed-in gate at the root of an account session. Keeps login rendering, prompt deadline
 * observation, and fallback [LocalApprovalJobSelectionStore] provisioning out of `MainActivity.Root`.
 */
@Composable
internal fun SignedInRootEntry(
    state: ChatState,
    accountKey: String = "",
    onLogin: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    if (!state.logged) {
        onLogin()
        return
    }
    ObservePromptDeadlines(state)
    val existingApprovalStore = LocalApprovalJobSelectionStore.current
    if (existingApprovalStore != null) {
        content()
    } else {
        val fallbackStore = remember(accountKey, state.authGeneration) { ApprovalJobSelectionStore() }
        CompositionLocalProvider(
            LocalApprovalJobSelectionStore provides fallbackStore,
            content = content,
        )
    }
}

@Stable
internal class AccountIdentityHandle(
    private val appContext: Context,
    val api: Api,
    val accountKey: String,
    val dashboardAccount: DashboardAccount?,
    val state: ChatState,
    val prefs: SharedPreferences,
    val scope: CoroutineScope,
    val botPreferences: BotProfilePreferences,
) {
    val minimal: Boolean get() = botPreferences.activeMode == UsageMode.Minimal

    fun branchPrefs(profile: String?): SharedPreferences = branchPrefsFor(appContext, prefs, accountKey, profile)
}

@Stable
internal class WorkspaceSessionHandle(
    val profiles: BotProfileStore,
    val access: RootSessionAccessPolicy,
    val sprint: SprintWorkspaceController,
    val wave2: Wave2WorkspaceController,
    val taskAccess: TaskAccess,
    val persistence: WorkspacePersistenceCoordinator,
    val lifecycle: RootWorkspaceLifecycleOwner,
    val personalAccess: PersonalSessionAccess,
    val chatContracts: SnapshotStateMap<String, NativeChatContract>,
    val workspaces: WorkspaceReadStores,
) {
    val primaryBot: String? get() = profiles.directory?.defaultProfile
    val botLabels: Map<String, String> get() = profiles.summaries.mapValues { (k, v) -> v.label.ifBlank { k } }
}

@Stable
internal class AccountLiveEnvironment(
    private val api: Api,
    private val state: ChatState,
    val connectionState: RootConnectionStatusState,
    private val capabilityReads: CapabilityReads,
    private val networkState: State<NetworkEnvironment>,
    private val chatConnectionsState: State<Map<String, Long>>,
    private val forkLinksState: State<List<SessionForkLink>>,
) {
    val networkRoute: RootNetworkRouteState
        get() = resolveRootNetworkRoute(api.services, networkState.value, state.logged)
    val capabilitySnapshots: Map<String, ProfileCapabilitySnapshot> get() = capabilityReads.values
    val chatConnections: Map<String, Long> get() = chatConnectionsState.value
    val forkLinks: List<SessionForkLink> get() = forkLinksState.value
}

@Stable
internal class DirectoryReadHandle(
    val directoryOwner: SessionDirectoryObservationOwner,
    val localSearch: LocalSessionSearch,
    val organization: SessionOrganization,
    val archives: ArchiveChanges,
    val markers: MessageReadState,
    val resultInbox: ResultInboxStore,
    val conversationReads: RootConversationReads,
    val environment: AccountLiveEnvironment,
    val filters: SessionDirectoryFilterState = SessionDirectoryFilterState(),
)

@Stable
internal class CollaborationStoresHandle(
    val groups: HostedGroups,
    private val groupPeersState: State<GroupPeerCoordinator>,
    val groupPresets: GroupPresets,
    val groupRoomRefresh: RootGroupRoomRefreshCoordinator,
    val workgroupStore: WorkgroupDraftStore,
    val attachmentStore: ComposerAttachmentStore,
    val accountLibrary: AccountLibrary,
    val scheduledDrafts: ScheduledDraftStore,
    val templates: TaskTemplateStore,
    val attachmentIntake: AttachmentIntake,
) {
    val groupPeers: GroupPeerCoordinator get() = groupPeersState.value
}

/**
 * Narrow, capability-scoped facade held strictly in `MainActivity.kt`. Keeps account-internal
 * stores (`inputHistories`, `readingPositions`, `capabilityReads`, `evictionCoordinator`,
 * `directoryHandles`, `activeProfiles`, `network`, `agentDistributionClient`, `botProfileClient`,
 * `appContext`) private or deleted while handing focused handles and ports to downstream hosts.
 */
@Stable
internal class RootAccountScope(
    val identity: AccountIdentityHandle,
    val workspace: WorkspaceSessionHandle,
    val directory: DirectoryReadHandle,
    val collaboration: CollaborationStoresHandle,
    val botCreator: DashboardBotCreator,
    val accountSwitch: RootAccountSwitchCoordinator,
    val subagentControlClient: SubagentControlClient,
    private val observerResources: RootAccountObserverResources,
    private val distributionClient: AgentDistributionClient?,
    private val profileClient: BotProfileClient,
    private val clearSearchRef: AtomicReference<((Set<String>, Set<String>) -> Unit)?> = AtomicReference(null),
) {
    private val chatChromeRuntime =
        object : ChatSessionControlPort, ChatSplitWorkspacePort, ChatTopBarChromePort {
            override val state get() = identity.state
            override val scope get() = identity.scope
            override val profiles get() = workspace.profiles
            override val sprint get() = workspace.sprint
            override val taskAccess get() = workspace.taskAccess
            override val access get() = workspace.access
            override val botPreferences get() = identity.botPreferences
            override val chatContracts get() = workspace.chatContracts
            override val capabilitySnapshots get() = directory.environment.capabilitySnapshots
            override val networkOnline get() = directory.environment.networkRoute.networkOnline
            override val networkRestricted get() = directory.environment.networkRoute.networkRestricted
            override val networkRevision get() = directory.environment.networkRoute.networkRevision
            override val accountKey get() = identity.accountKey
            override val groups get() = collaboration.groups
            override val wave2 get() = workspace.wave2
            override val organization get() = directory.organization
            override val accountLibrary get() = collaboration.accountLibrary
            override val scheduledDrafts get() = collaboration.scheduledDrafts
            override val cronClientKey get() = identity.api

            override fun refreshCapabilities(
                targetProfile: String?,
                includeDetails: Boolean,
                manual: Boolean,
            ) = directory.directoryOwner.refreshCapabilities(targetProfile, includeDetails, manual)

            override fun requestSessionHistory(
                session: SessionState,
                force: Boolean,
            ) = directory.directoryOwner.historyLoader.requestSessionHistory(session, force = force)

            override fun notifyDirectoryChanged(profile: String?) = directory.directoryOwner.directoryPolling.changed(profile)

            override fun historyFingerprint(key: String): TranscriptFingerprint = directory.directoryOwner.historyLoader.fingerprint(key)

            override fun onUnauthorized(authGen: Int) = workspace.lifecycle.handle401(authGen)

            override fun hermesFeatures(): HermesFeatures = workspace.wave2.hermesFeatures(identity.api)

            override fun directoryIdentityIndex(): SessionIdentityIndex = directory.directoryOwner.directoryRouter.identityIndex()

            override fun displayStatus(
                session: SessionState,
                activity: NativeSessionActivity?,
            ): SessionDisplayStatus = directory.directoryOwner.observationCoordinator.displayStatus(session, activity)

            override suspend fun loadHistoryPage(
                sid: String,
                offset: Int,
                pagination: SessionState?,
                stillCurrent: () -> Boolean,
            ): HistoryPage? = directory.directoryOwner.historyLoader.loadHistoryPage(sid, offset, pagination, stillCurrent)

            override fun refreshLibraryDirectory() = directory.directoryOwner.directoryPolling.pull()

            override fun workspaceCacheFor(profile: String?): WorkspaceReadCache = workspace.workspaces.forProfile(profile)

            override fun createCronClient(
                profile: String,
                authorizedRoomDeliveries: () -> Set<String>,
            ): ScheduledTaskClient =
                identity.api.scheduledTasks(
                    profile = profile,
                    grant = { workspace.profiles.profileGrant(profile) },
                    authorizedRoomDeliveries = authorizedRoomDeliveries,
                )

            override suspend fun loadMultiBotCron(
                excludeProfile: String,
                authorizedBots: List<Pair<String, String>>,
                force: Boolean,
                onAvailable: (String, List<MultiBotCronJobItem>) -> Unit,
            ): Result<MultiBotCronOverviewResult> =
                try {
                    Result.success(
                        loadMultiBotCronOverview(
                            origin = identity.api.origin,
                            client = identity.api.authenticatedHttpClient,
                            authorizedBots = authorizedBots.filterNot { it.first == excludeProfile },
                            cacheForProfile = workspace.workspaces::forProfile,
                            force = force,
                            onAvailable = onAvailable,
                        ),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: ApiException) {
                    Result.failure(error)
                } catch (error: Exception) {
                    Result.failure(error)
                }
        }

    val chatSessionControl: ChatSessionControlPort
        get() = chatChromeRuntime
    val chatSplitWorkspace: ChatSplitWorkspacePort
        get() = chatChromeRuntime
    val chatTopBarChrome: ChatTopBarChromePort
        get() = chatChromeRuntime

    val chatReadingRestore: ChatReadingRestorePort =
        object : ChatReadingRestorePort {
            override val api get() = identity.api
            override val accountKey get() = identity.accountKey
            override val dashboardAccount get() = identity.dashboardAccount
            override val state get() = identity.state
            override val scope get() = identity.scope
            override val profiles get() = workspace.profiles
            override val access get() = workspace.access
            override val sprint get() = workspace.sprint
            override val taskAccess get() = workspace.taskAccess
            override val groups get() = collaboration.groups
            override val markers get() = directory.markers
            override val resultInbox get() = directory.resultInbox
            override val accountLibrary get() = collaboration.accountLibrary
            override val localSearch get() = directory.localSearch
            override val historyLoader get() = directory.directoryOwner.historyLoader
            override val directoryRouter get() = directory.directoryOwner.directoryRouter
            override val analyticsClient get() = workspace.wave2.analytics
            override val activeSplitPane: SplitSecondaryPane? get() = workspace.wave2.splitState.activePane
            override val personalAccess: PersonalSessionAccess get() = workspace.personalAccess
            override val persistence: WorkspacePersistenceCoordinator get() = workspace.persistence
            override val directoryOwner: SessionDirectoryObservationOwner get() = directory.directoryOwner

            override fun onUnauthorized(authGeneration: Int) = workspace.lifecycle.handle401(authGeneration)
        }

    val chatInputTask: ChatInputTaskPort =
        object : ChatInputTaskPort {
            override val api get() = identity.api
            override val accountKey get() = identity.accountKey
            override val dashboardAccount get() = identity.dashboardAccount
            override val state get() = identity.state
            override val prefs get() = identity.prefs
            override val scope get() = identity.scope
            override val profiles get() = workspace.profiles
            override val groups get() = collaboration.groups
            override val workgroupStore get() = collaboration.workgroupStore
            override val attachmentStore get() = collaboration.attachmentStore
            override val sprint get() = workspace.sprint
            override val wave2 get() = workspace.wave2
            override val taskAccess get() = workspace.taskAccess
            override val chatContracts get() = workspace.chatContracts
            override val referenceAccess get() = directory.directoryOwner.referenceAccess
            override val foregroundReplies get() = directory.directoryOwner.foregroundReplies
            override val artifactReconciler get() = directory.directoryOwner.artifactReconciler
            override val historyLoader get() = directory.directoryOwner.historyLoader
            override val observationCoordinator get() = directory.directoryOwner.observationCoordinator
            override val markers get() = directory.markers
            override val attachmentIntake: AttachmentIntake get() = collaboration.attachmentIntake

            override fun runningInput(): RunningInput = identity.botPreferences.runningInput()

            override fun inputHistoryFor(session: SessionState): ComposerHistory? = workspace.access.inputHistoryFor(session)

            override fun notifyDirectoryChanged(profile: String?) = directory.directoryOwner.directoryPolling.changed(profile)

            override fun onUnauthorized(authGeneration: Int) = workspace.lifecycle.handle401(authGeneration)
        }

    @Composable
    fun ProvideAccountClients(content: @Composable () -> Unit) {
        CompositionLocalProvider(
            LocalAgentDistributionClient provides distributionClient,
            LocalBotProfileClient provides profileClient,
            LocalSubagentControlClient provides subagentControlClient,
            content = content,
        )
    }

    @Composable
    fun BindRuntimeObservers(
        activity: MainActivity,
        turnRuntime: RootTurnRuntime,
        inviteGroup: Boolean,
        homeNav: RootHomeNavigationOwner,
    ) {
        val searchState = homeNav.searchState
        DisposableEffect(clearSearchRef, searchState) {
            val callback = searchState::clearSearchMatchesForKeys
            clearSearchRef.set(callback)
            onDispose { clearSearchRef.compareAndSet(callback, null) }
        }
        BindRuntimeObservers(
            activity = activity,
            turnRuntime = turnRuntime,
            inviteGroup = inviteGroup,
            directoryFilters = directory.filters,
            searchState = searchState,
            onDirectorySession = homeNav.sessionNavigation::directorySession,
        )
    }

    @Composable
    fun BindRuntimeObservers(
        activity: MainActivity,
        turnRuntime: RootTurnRuntime,
        inviteGroup: Boolean,
        directoryFilters: SessionDirectoryFilterState,
        searchState: RootSearchNavigationState,
        onDirectorySession: (DirectorySession) -> SessionState,
    ) {
        val selectedOrigin = activity.dashboard.servers.firstOrNull { it.origin == identity.api.origin }
        BindAccountRuntimeObservers(
            lifecycleOwner = activity,
            resources = observerResources,
            turnRuntime = turnRuntime,
            selectedOrigin = selectedOrigin,
            inviteGroup = inviteGroup,
            selectedBotFilter = directoryFilters.selectedBotFilter,
            onClearSelectedBotFilter = directoryFilters::clearBotFilter,
            onClearRevokedSearchMatches = {
                searchState.clearRevokedSearchMatches(
                    workspace.access::canDisplayProfile,
                    workspace.access::canListSessions,
                )
            },
            onDirectorySession = onDirectorySession,
        )
    }
}

/**
 * Remembers and binds the private account scope and its core lifecycle effects, preserving every
 * original `remember` key and LIFO teardown order. Dynamic snapshots (`network`, `forkLinks`,
 * `chatConnections`, `groupPeers`) and callbacks (`activity`, `navigation`, `parity`) are read
 * through [rememberUpdatedState] / [collectAsState] so handles remain stable across credential or
 * environment updates.
 */
@Composable
internal fun rememberRootAccountScope(
    activity: MainActivity,
    api: Api,
    state: ChatState,
    searchDatabaseName: String,
    prefs: SharedPreferences,
    accountKey: String,
    dashboardAccount: DashboardAccount?,
    botPreferences: BotProfilePreferences,
    recorder: VoiceAudioRecorderBackend?,
    navigation: MobileNavigation,
    parity: ParityRootState,
    onSignOut: (String?) -> Unit,
): RootAccountScope {
    val directoryFilters = rememberSessionDirectoryFilterState(state.authGeneration)
    val clearSearchRef = remember { AtomicReference<((Set<String>, Set<String>) -> Unit)?>(null) }
    return rememberRootAccountScope(
        activity = activity,
        api = api,
        state = state,
        searchDatabaseName = searchDatabaseName,
        prefs = prefs,
        accountKey = accountKey,
        dashboardAccount = dashboardAccount,
        botPreferences = botPreferences,
        recorder = recorder,
        navigation = navigation,
        parity = parity,
        directoryFilters = directoryFilters,
        clearSearchRef = clearSearchRef,
        onSignOut = onSignOut,
    )
}

@Composable
internal fun rememberRootAccountScope(
    activity: MainActivity,
    api: Api,
    state: ChatState,
    searchDatabaseName: String,
    prefs: SharedPreferences,
    accountKey: String,
    dashboardAccount: DashboardAccount?,
    botPreferences: BotProfilePreferences,
    recorder: VoiceAudioRecorderBackend?,
    navigation: MobileNavigation,
    parity: ParityRootState,
    directoryFilters: SessionDirectoryFilterState,
    clearSearchRef: AtomicReference<((Set<String>, Set<String>) -> Unit)?>,
    onSignOut: (String?) -> Unit,
): RootAccountScope {
    val dashboard = activity.dashboard
    val lifecycleOwner = activity.lifecycle
    val currentActivity = rememberUpdatedState(activity)
    val currentNavigation = rememberUpdatedState(navigation)
    val currentParity = rememberUpdatedState(parity)
    val ctx = LocalContext.current
    val appContext = ctx.applicationContext
    val scope = rememberCoroutineScope()
    val scheduledDrafts = remember(accountKey) { ScheduledDraftStore(ctx.accountPreferences("scheduledDrafts", accountKey)) }
    val markers = remember(prefs, accountKey) { MessageReadState(prefs, accountKey) }
    val groupPresets = remember(prefs, accountKey) { GroupPresets(prefs, accountKey) }
    val inputHistories = remember(api, accountKey, state.authGeneration) { ComposerHistoryBook(appContext, accountKey, api) }
    val templates =
        remember(api, accountKey, state.authGeneration, api.nativeGateway.authenticationGeneration) {
            TaskTemplateStore(appContext, accountKey)
        }
    val localSearch = remember(ctx, searchDatabaseName, state.logged, state.authGeneration) { LocalSessionSearch(ctx, searchDatabaseName) }
    val profiles =
        rememberRootBotProfileStore(api, accountKey, state, botPreferences, inputHistories, groupPresets, templates, localSearch)
    val botCreator = remember(profiles) { DashboardBotCreator(api) }
    val chatContracts = remember(profiles) { mutableStateMapOf<String, NativeChatContract>() }
    val workspaces = remember(profiles) { WorkspaceReadStores(appContext, accountKey) }
    val resultInbox = remember(api) { ResultInboxStore.get(ctx, accountKey) }
    val groups = remember(profiles) { HostedGroups(appContext, accountKey, api.nativeGateway::withProfile) }
    DisposableEffect(groups, profiles) {
        onDispose {
            groups.close()
            profiles.close()
        }
    }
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
    val groupPeersState = rememberUpdatedState(groupPeers)
    val workgroupStore = remember(profiles) { WorkgroupDraftStore(appContext, accountKey) }
    val readingPositions = remember(api) { ChatReadingPositionStore(ctx.accountPreferences("readingPositions", accountKey), accountKey) }
    val access = rememberRootSessionAccessPolicy(state, profiles, botPreferences, groups, readingPositions, inputHistories)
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
                revokeDiscoveries = { profile, sid ->
                    currentParity.value.artifactTracker.revoke(api.origin.toString(), profile, sid)
                },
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
                personalSessionSources(organization, templates, recoverAliases = true, parents = forkParentMapFor(state, sprint))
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
                onToast = { Toast.makeText(ctx, it, Toast.LENGTH_SHORT).show() },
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
    val botProfileClient = remember(api, accountKey) { BotProfileClient(api.nativeGateway) }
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
    val chatConnectionsState = api.nativeGateway.activeChatConnections.collectAsState()
    val forkLinks = rememberRootForkLinks(ctx, prefs, accountKey, state, access.routes)
    val forkLinksState = rememberUpdatedState(forkLinks)
    val attachmentStore = remember(appContext) { ComposerAttachmentStore(appContext) }
    RootAttachmentCleanupEffect(ctx, prefs, api, accountKey, attachmentStore, groups, workgroupStore)
    val attachmentIntake =
        rememberComposerAttachmentIntake(
            state,
            attachmentStore,
            access::canEditTarget,
            roomScope = { target -> access.roomSlot(target)?.let(groups::attachmentScope) },
            profileAccess = { it.botProfile?.let(api.nativeGateway::phoneProfileAccess) },
        ) { owner, files ->
            access.canEditTarget(owner) &&
                owner.addDraftAttachments(files, attachmentStore::hasFile)
        }
    val persistence = rememberWorkspacePersistenceCoordinator(prefs, state, accountKey, access::saveReadingPositionNow)
    val lifecycle =
        rememberRootWorkspaceLifecycleOwner(
            context = ctx,
            api = api,
            state = state,
            wave2 = wave2,
            sprint = sprint,
            profiles = profiles,
            groups = groups,
            clearAssistDraft = { currentActivity.value.assistDraft = null },
            saveReadingPosition = access::saveReadingPositionNow,
            onSignOut = onSignOut,
            ownerKey = lifecycleOwner,
        )
    val latestLifecycle = rememberUpdatedState(lifecycle)
    BindWorkspaceLifecycleObservers(lifecycleOwner, dashboardAccount, wave2, lifecycle)
    val accountSwitch =
        rememberRootAccountSwitchCoordinator(
            dashboard = dashboard,
            api = api,
            state = state,
            scope = scope,
            phoneOrigin = phoneOrigin,
            openServerLogin = { originKey ->
                currentNavigation.value.workspace =
                    HermesWorkspace.Settings(
                        botPreferences.activeProfile ?: profiles.directory?.defaultProfile,
                        initialSection = ConsolidatedSettingsSection.SERVER_ACCOUNT,
                        serverToLogin = originKey,
                    )
            },
            onFailureHint = { state.hint = it },
        )
    BindListeningTtsEffect(ctx, accountKey, state, wave2, lifecycle::handle401)
    LaunchedEffect(resultInbox) { resultInbox.start() }
    LaunchedEffect(lifecycleOwner, api, state.authGeneration) {
        val generation = state.authGeneration
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (!withContext(Dispatchers.IO) { api.hasSession() }) latestLifecycle.value.handle401(generation)
        }
    }
    LaunchedEffect(state.hint) {
        if (state.hint != null) {
            delay(2_500L)
            state.hint = null
        }
    }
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
                    archives,
                    personalAccess,
                    organization,
                    templates,
                    workgroupStore,
                    workspaces,
                    resultInbox,
                    readingPositions,
                    parity.artifactTracker,
                ),
            onClearSearchMatches = { keys, localKeys -> clearSearchRef.get()?.invoke(keys, localKeys) },
        )
    val directoryOwner =
        rememberSessionDirectoryObservationOwner(
            state = state,
            api = api,
            scope = scope,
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
                    networkRevision = resolveRootNetworkRoute(api.services, network, state.logged).networkRevision,
                    includeExternalChannels = directoryFilters.includeExternalChannels,
                    verifiedRoutes = access.verifiedRoutes,
                    forkLinks = forkLinks,
                ),
            onUnauthorized = lifecycle::handle401,
        )
    val conversationReads =
        rememberRootConversationReads(
            api,
            state,
            profiles,
            groups,
            sprint,
            markers,
            directoryOwner.directoryRouter,
            resultInbox,
            { currentParity.value.onboardingStore.mastered(GuidanceCue.Unread) },
        )
    val identityHandle =
        remember(appContext, api, accountKey, dashboardAccount, state, prefs, scope, botPreferences) {
            AccountIdentityHandle(appContext, api, accountKey, dashboardAccount, state, prefs, scope, botPreferences)
        }
    val workspaceHandle =
        remember(profiles, access, sprint, wave2, taskAccess, persistence, lifecycle, personalAccess, chatContracts, workspaces) {
            WorkspaceSessionHandle(
                profiles,
                access,
                sprint,
                wave2,
                taskAccess,
                persistence,
                lifecycle,
                personalAccess,
                chatContracts,
                workspaces,
            )
        }
    val liveEnvironment =
        remember(api, state, connectionState, capabilityReads, networkState, chatConnectionsState, forkLinksState) {
            AccountLiveEnvironment(api, state, connectionState, capabilityReads, networkState, chatConnectionsState, forkLinksState)
        }
    val directoryHandle =
        remember(
            directoryOwner,
            localSearch,
            organization,
            archives,
            markers,
            resultInbox,
            conversationReads,
            liveEnvironment,
            directoryFilters,
        ) {
            DirectoryReadHandle(
                directoryOwner,
                localSearch,
                organization,
                archives,
                markers,
                resultInbox,
                conversationReads,
                liveEnvironment,
                directoryFilters,
            )
        }
    val collaborationHandle =
        remember(
            groups,
            groupPeersState,
            groupPresets,
            groupRoomRefresh,
            workgroupStore,
            attachmentStore,
            accountLibrary,
            scheduledDrafts,
            templates,
            attachmentIntake,
        ) {
            CollaborationStoresHandle(
                groups,
                groupPeersState,
                groupPresets,
                groupRoomRefresh,
                workgroupStore,
                attachmentStore,
                accountLibrary,
                scheduledDrafts,
                templates,
                attachmentIntake,
            )
        }
    val observerResources =
        remember(
            identityHandle,
            workspaceHandle,
            directoryHandle,
            collaborationHandle,
            readingPositions,
            capabilityReads,
            networkState,
        ) {
            RootAccountObserverResources(
                identityHandle,
                workspaceHandle,
                directoryHandle,
                collaborationHandle,
                readingPositions,
                capabilityReads,
                networkState,
            )
        }
    return remember(
        identityHandle,
        workspaceHandle,
        directoryHandle,
        collaborationHandle,
        botCreator,
        accountSwitch,
        subagentControlClient,
        observerResources,
        agentDistributionClient,
        botProfileClient,
        clearSearchRef,
    ) {
        RootAccountScope(
            identity = identityHandle,
            workspace = workspaceHandle,
            directory = directoryHandle,
            collaboration = collaborationHandle,
            botCreator = botCreator,
            accountSwitch = accountSwitch,
            subagentControlClient = subagentControlClient,
            observerResources = observerResources,
            distributionClient = agentDistributionClient,
            profileClient = botProfileClient,
            clearSearchRef = clearSearchRef,
        )
    }
}

/**
 * Binds [inboxState] clearing to [lifecycle] via identity-checked CAS so [RootAccountScope]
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
