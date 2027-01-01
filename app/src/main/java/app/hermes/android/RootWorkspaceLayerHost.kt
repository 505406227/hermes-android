package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.hermes.android.designsystem.HermesIcon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal const val PALETTE_RECORD_CHANGED_MESSAGE = "内容或权限已变化。请重新搜索。"
internal const val PALETTE_PENDING_EDIT_MESSAGE = "请先完成当前修改。"
internal const val PALETTE_MESSAGE_STALE_MESSAGE = "消息已变化。请重新搜索。"

internal class RootUpdatePanelState internal constructor(
    private val openState: MutableState<Boolean>,
) {
    var open: Boolean
        get() = openState.value
        set(value) {
            openState.value = value
        }

    fun show() {
        openState.value = true
    }

    fun dismiss() {
        openState.value = false
    }
}

@Composable
internal fun rememberRootUpdatePanelState(
    originKey: String,
    authGeneration: Int,
): RootUpdatePanelState {
    val ctx = LocalContext.current
    val openState =
        rememberSaveable(originKey, authGeneration) {
            mutableStateOf(AndroidUpdates.hasPendingInstallAfterPermission(ctx))
        }
    LaunchedEffect(ctx, authGeneration) {
        if (AndroidUpdates.hasPendingInstallAfterPermission(ctx)) {
            openState.value = true
        }
    }
    return remember(openState) { RootUpdatePanelState(openState) }
}

@Composable
internal fun RootUpdateSheetOverlay(panel: RootUpdatePanelState) {
    if (!panel.open) return
    val ctx = LocalContext.current
    AndroidUpdates.get(ctx)?.let { updates ->
        AppUpdateSheet(updates) { panel.dismiss() }
    } ?: LaunchedEffect(Unit) {
        panel.dismiss()
    }
}

internal class RootWorkspaceCore(
    val api: Api,
    val state: ChatState,
    val accountKey: String,
    val navigation: MobileNavigation,
    val sessionNavigation: SessionNavigationCoordinator,
    val scheduleNavigation: ScheduleNavigation,
    val taskAccess: TaskAccess,
    val profiles: BotProfileStore,
    val sprint: SprintWorkspaceController,
    val wave2: Wave2WorkspaceController,
    val groups: HostedGroups,
    val parity: ParityRootState,
)

internal class RootWorkspaceStores(
    val workspaces: WorkspaceReadStores,
    val accountLibrary: AccountLibrary,
    val libraryActions: LibraryActions,
    val localSearch: LocalSessionSearch,
    val botPreferences: BotProfilePreferences,
    val persistence: WorkspacePersistenceCoordinator,
    val directoryPolling: DirectoryPolling,
    val directoryRouter: DirectorySessionRouter,
    val attachmentStore: ComposerAttachmentStore,
    val attachmentIntake: AttachmentIntake,
)

internal class RootSessionPolicies(
    val canDisplayProfile: (String?) -> Boolean,
    val canListSessions: (String?) -> Boolean,
    val canEditTarget: (SessionState) -> Boolean,
    val isSessionDenied: (SessionState) -> Boolean,
    val roomSlot: (SessionState) -> String?,
    val privateDraftRecipient: (String) -> PrivateDraftRecipient?,
    val localSnapshot: (SessionState) -> UnreadSnapshot,
    val nextRoute: () -> String?,
    val setNextProfile: (String?) -> Unit,
    val revealDestinationChat: () -> Unit,
)

internal class RootWorkspaceLocals(
    val forkChildKeys: Set<String>,
    val agentDistributionClient: AgentDistributionClient?,
    val botProfileClient: BotProfileClient,
    val subagentControlClient: SubagentControlClient,
    val agentActions: AgentQuickPanelNavigationActions,
    val approvalJobSelections: ApprovalJobSelectionStore,
)

internal class RootSettingsServerHost(
    val dashboard: DashboardSessions,
    val dashboardAccount: DashboardAccount?,
    val loginTabs: LoginTabs,
    val savedLogins: Set<String>?,
    val serverNotice: String?,
    val onServerNotice: (String?) -> Unit,
    val connectionStatus: ServerHealthState,
    val onSelectSavedServer: (String) -> Unit,
    val onLeaveWorkspace: (() -> Unit) -> Unit,
    val onSwitchServer: () -> Unit,
    val onClaimLegacy: (() -> Unit)?,
    val onSignOut: (Int, String?) -> Unit,
)

internal class RootSettingsCapabilities(
    val botCreator: DashboardBotCreator,
    val chatConnections: Map<String, Long>,
    val chatContracts: Map<String, NativeChatContract>,
    val capabilitySnapshots: Map<String, ProfileCapabilitySnapshot>,
    val networkRevision: Int,
    val creationModels: (String) -> BotCreationCatalog,
    val refreshCapabilities: (String?, Boolean, Boolean, Boolean) -> Unit,
    val onUnauthorized: (Int) -> Unit,
)

internal class RootSettingsScope(
    val servers: RootSettingsServerHost,
    val capabilities: RootSettingsCapabilities,
    val displaySettings: TranscriptDisplaySettings,
    val themePreferences: HermesThemePreferences,
    val settingsHomeScroll: ScrollState,
    val primaryBot: String?,
    val accountInfo: AuthAccountInfo?,
    val minimal: Boolean,
    val usageMode: UsageMode,
    val onChangeMode: (UsageMode) -> Unit,
)

internal class RootScheduleScope(
    val verifiedRoutes: List<String>,
    val scheduledDrafts: ScheduledDraftStore,
    val planSubmitter: ParallelPlanSubmitter,
    val branchPrefs: (String?) -> SharedPreferences,
    val openScheduledInquiry: (ScheduledInquiry, Int, String?) -> Boolean,
    val onUnauthorized: (Int) -> Unit,
)

internal class RootTransferScope(
    val sharedContent: SharedContentInbox?,
    val currentAssistDraft: () -> PhoneAssistDraft?,
    val clearAssistDraft: () -> Unit,
    val currentPendingLibraryDraft: () -> LibraryDraft?,
    val clearPendingLibraryDraft: () -> Unit,
    val showFirstQuestion: Boolean,
    val postponeFirstQuestion: () -> Unit,
    val currentRoom: HostedGroupRoom?,
    val isSameDashboardAccount: () -> Boolean,
    val canReadAssistPage: () -> Boolean,
    val shareAccountLabel: () -> String,
)

internal class RootPaletteCallbacks(
    val minimal: Boolean,
    val paletteCatalog: () -> InboxProjects?,
    val onRequestedProject: (DirectedProject) -> Unit,
    val onPaletteConversation: (SessionState?) -> Unit,
)

internal sealed interface TemplateSourceDecision {
    data object Denied : TemplateSourceDecision

    data object UnscopedActive : TemplateSourceDecision

    data class Scoped(
        val owner: TaskOwner,
        val rawSessionId: String?,
        val room: HostedGroupRoom?,
    ) : TemplateSourceDecision
}

internal fun workspaceSourceProfile(page: HermesWorkspace): String? =
    when (page) {
        is HermesWorkspace.Schedule -> page.sourceProfile
        is HermesWorkspace.Plans -> page.profile
        is HermesWorkspace.Library -> page.profile
        is HermesWorkspace.Settings, is HermesWorkspace.Directory -> null
    }

internal fun isSettingsOwnerMismatch(
    page: HermesWorkspace.Settings,
    retainsOwner: (TaskOwner) -> Boolean,
): Boolean = page.requestedOwner?.let { it.profile != page.profile || !retainsOwner(it) } == true

internal fun isLibraryAccessMismatch(
    page: HermesWorkspace.Library,
    retainsOwner: (TaskOwner) -> Boolean,
    canReadArtifact: (SafeLibraryArtifact) -> Boolean,
): Boolean =
    page.requestedOwner?.let { it.profile != page.profile || !retainsOwner(it) } == true ||
        page.requestedArtifact?.let {
            it.id != page.artifactId || it.profile != page.profile || !canReadArtifact(it)
        } == true

internal fun isScheduleOwnerMismatch(
    page: HermesWorkspace.Schedule,
    retainsOwner: (TaskOwner) -> Boolean,
): Boolean = page.requestedOwner?.let { it.profile != page.sourceProfile || !retainsOwner(it) } == true

internal fun canOpenTeammateTarget(
    wait: TeammateDeliveryWait,
    canDisplayProfile: (String) -> Boolean,
): Boolean = wait.canNavigateToTarget && canDisplayProfile(wait.targetProfile)

internal fun canPlacePrivateDraft(
    recipientMatches: Boolean,
    canLeaveWorkspace: Boolean,
    canLeavePane: Boolean,
): Boolean = recipientMatches && canLeaveWorkspace && canLeavePane

internal fun resolveTemplateSourceDecision(
    template: TaskTemplate,
    active: Boolean,
    ownerForProfile: (String) -> TaskOwner?,
    retains: (TaskOwner, String?) -> Boolean,
    rooms: List<HostedGroupRoom>,
    canReadRoom: (HostedGroupRoom) -> Boolean,
): TemplateSourceDecision {
    if (!active || template.sourceUnavailable) return TemplateSourceDecision.Denied
    val profile =
        template.profile
            ?: return if (template.room == null && template.session == null) {
                TemplateSourceDecision.UnscopedActive
            } else {
                TemplateSourceDecision.Denied
            }
    val owner = ownerForProfile(profile) ?: return TemplateSourceDecision.Denied
    val sid = template.session
    val rawSessionId = sid?.rawSessionId()
    if (sid?.sessionProfile()?.let { it != profile } == true || !retains(owner, rawSessionId)) {
        return TemplateSourceDecision.Denied
    }
    val room =
        template.room?.let { id ->
            rooms.singleOrNull { it.profile == profile && it.key == id && canReadRoom(it) }
                ?: return TemplateSourceDecision.Denied
        }
    return TemplateSourceDecision.Scoped(owner = owner, rawSessionId = rawSessionId, room = room)
}

internal fun resolveTemplateSourcePermission(
    template: TaskTemplate,
    active: () -> Boolean,
    ownerForProfile: (String) -> TaskOwner?,
    retains: (TaskOwner, String?) -> Boolean,
    rooms: List<HostedGroupRoom>,
    canReadRoom: (HostedGroupRoom) -> Boolean,
    captureRoomRead: (HostedGroupRoom) -> DeliveryPermission,
    captureSessionAccess: (String, String) -> DeliveryPermission,
): DeliveryPermission? =
    when (
        val decision =
            resolveTemplateSourceDecision(
                template = template,
                active = active(),
                ownerForProfile = ownerForProfile,
                retains = retains,
                rooms = rooms,
                canReadRoom = canReadRoom,
            )
    ) {
        TemplateSourceDecision.Denied -> null
        TemplateSourceDecision.UnscopedActive -> ({ active() })
        is TemplateSourceDecision.Scoped -> {
            val checkRoom = decision.room?.let(captureRoomRead)
            val checkSession =
                decision.rawSessionId?.let { rawId -> captureSessionAccess(decision.owner.profile, rawId) }
            val owner = decision.owner
            ({ retains(owner, null) && checkSession?.invoke() != false && checkRoom?.invoke() != false })
        }
    }

internal fun validatePaletteOpenPreconditions(
    retainsOwner: Boolean,
    permissionCheck: DeliveryPermission?,
    minimal: Boolean,
    canListSessions: Boolean,
    canLeaveWorkspace: Boolean,
    canLeavePane: Boolean,
): String? =
    when {
        !retainsOwner || permissionCheck?.invoke() == false || minimal || !canListSessions ->
            PALETTE_RECORD_CHANGED_MESSAGE
        !canLeaveWorkspace || !canLeavePane -> PALETTE_PENDING_EDIT_MESSAGE
        else -> null
    }

internal fun isPaletteMessageOwnerValid(
    historyOwner: TaskOwner,
    owner: TaskOwner,
): Boolean = historyOwner == owner

internal fun isPaletteSessionRowValid(
    row: DirectorySession,
    profile: String,
    directorySessions: List<DirectorySession>,
    isSessionHidden: (String, String) -> Boolean,
): Boolean =
    row.sessionId.sessionProfile() == profile &&
        directorySessions.singleOrNull { it.sessionId == row.sessionId } == row &&
        row.allKnownKeys().none { isSessionHidden(profile, it.rawSessionId()) }

internal fun isPaletteSessionHistoryValid(
    hasHistory: Boolean,
    resolvedLocalPresent: Boolean,
    historyOwner: TaskOwner?,
    owner: TaskOwner,
): Boolean = !hasHistory || (resolvedLocalPresent && historyOwner == owner)

internal fun isPaletteSessionTargetValid(
    rawSessionId: String,
    retainsSession: () -> Boolean,
    localMatchesRow: () -> Boolean,
): Boolean =
    rawSessionId.isNotBlank() &&
        rawSessionId.sessionProfile() == null &&
        retainsSession() &&
        localMatchesRow()

internal fun isPaletteSessionOpenStillValid(
    currentRow: DirectorySession?,
    expectedRow: DirectorySession,
    targetBotProfile: String?,
    profile: String,
    denied: Boolean,
    stale: Boolean,
    localMatchesTarget: Boolean,
    retainsSession: () -> Boolean,
): Boolean =
    currentRow == expectedRow &&
        targetBotProfile == profile &&
        !denied &&
        !stale &&
        localMatchesTarget &&
        retainsSession()

internal fun isPaletteGroupRoomValid(
    room: HostedGroupRoom,
    profile: String,
    rooms: List<HostedGroupRoom>,
    canReadRoom: (HostedGroupRoom) -> Boolean,
): Boolean =
    room.profile == profile &&
        rooms.singleOrNull { it.key == room.key } === room &&
        canReadRoom(room)

internal fun isPaletteProjectListingValid(
    listing: ProjectListing,
    profile: String,
    ownerGrant: Long,
    visibleProfiles: Set<String>,
    grants: Map<String, Long>,
    entries: List<ProjectListing>,
): Boolean {
    val project = listing.project
    return project.profile == profile &&
        profile in visibleProfiles &&
        ownerGrant == grants[profile] &&
        entries.singleOrNull { it.project.id == project.id && it.project.profile == profile } === listing
}

internal fun isPaletteArtifactValid(
    item: SafeLibraryArtifact,
    profile: String,
    canReadArtifact: (SafeLibraryArtifact) -> Boolean,
): Boolean = item.profile == profile && canReadArtifact(item)

internal fun isPaletteTrackedArtifactValid(
    item: TrackedArtifact,
    owner: TaskOwner,
    retainsSession: (TaskOwner, String) -> Boolean,
    trackerCurrent: (TrackedArtifact, TaskOwner) -> Boolean,
): Boolean =
    item.profile == owner.profile &&
        item.serverOrigin.trimEnd('/') == owner.server.trimEnd('/') &&
        retainsSession(owner, item.sessionId.rawSessionId()) &&
        trackerCurrent(item, owner)

internal fun isPaletteScheduleTaskValid(
    task: ScheduledTask,
    cannotReadJob: (String) -> Boolean,
    cachedJobs: () -> List<ScheduledTask>?,
): Boolean = !cannotReadJob(task.id) && cachedJobs()?.singleOrNull { it.id == task.id } == task

internal class RootPaletteRecordRouter(
    private val core: RootWorkspaceCore,
    private val stores: RootWorkspaceStores,
    private val policies: RootSessionPolicies,
    private val palette: RootPaletteCallbacks,
) {
    fun placePrivateDraft(
        recipient: PrivateDraftRecipient,
        text: String,
        files: List<ComposerAttachment>,
    ): Boolean {
        val profile = recipient.owner.profile
        if (!canPlacePrivateDraft(
                recipientMatches = policies.privateDraftRecipient(profile) == recipient,
                canLeaveWorkspace = core.scheduleNavigation.canLeaveWorkspace(),
                canLeavePane = core.scheduleNavigation.canLeavePane(),
            )
        ) {
            return false
        }
        val saved =
            core.state.preparePrivateDraft(profile, recipient.binding.slot) { draft ->
                policies.canEditTarget(draft) &&
                    draft.addPreparedDraft(text, files, stores.attachmentIntake.remainingPhotoSlots(draft))
            } ?: return false
        if (core.state.composer !== saved) return false
        stores.botPreferences.select(profile)
        policies.setNextProfile(profile)
        core.state.nextBot = profile
        core.state.openComposer()
        stores.persistence.persist()
        core.wave2.closeSplit()
        policies.revealDestinationChat()
        return true
    }

    fun templateSource(template: TaskTemplate): DeliveryPermission? =
        resolveTemplateSourcePermission(
            template = template,
            active = { core.taskAccess.active },
            ownerForProfile = core.taskAccess::owner,
            retains = core.taskAccess::retains,
            rooms = core.groups.rooms,
            canReadRoom = core.groups::canReadRoom,
            captureRoomRead = core.groups::captureRoomRead,
            captureSessionAccess = core.sprint::captureDeliveryAccess,
        )

    fun openPaletteRecord(
        proof: PaletteProof,
        owner: TaskOwner,
    ): String? {
        val profile = owner.profile
        validatePaletteOpenPreconditions(
            retainsOwner = core.taskAccess.retains(owner),
            permissionCheck = proof.permission,
            minimal = palette.minimal,
            canListSessions = policies.canListSessions(profile),
            canLeaveWorkspace = core.scheduleNavigation.canLeaveWorkspace(),
            canLeavePane = core.scheduleNavigation.canLeavePane(),
        )?.let { return it }

        when (proof) {
            is PaletteProof.Message -> {
                if (!isPaletteMessageOwnerValid(proof.history.location.owner, owner)) {
                    return PALETTE_MESSAGE_STALE_MESSAGE
                }
                val target = proof.history.resolve(core.taskAccess) ?: return PALETTE_MESSAGE_STALE_MESSAGE
                val location = target.locateHistoryMessage(proof.row) ?: return PALETTE_MESSAGE_STALE_MESSAGE
                val entry = ConversationReads.Entry(target, policies.localSnapshot(target))
                if (!core.sessionNavigation.openLocalEntryAt(entry, location)) {
                    return PALETTE_MESSAGE_STALE_MESSAGE
                }
                palette.onPaletteConversation(target)
            }
            is PaletteProof.Session -> {
                val row = proof.entry
                if (row != null &&
                    !isPaletteSessionRowValid(
                        row = row,
                        profile = profile,
                        directorySessions = core.state.directory.sessions(),
                        isSessionHidden = core.taskAccess::sessionHidden,
                    )
                ) {
                    return PALETTE_RECORD_CHANGED_MESSAGE
                }
                val local = proof.history?.resolve(core.taskAccess)
                if (!isPaletteSessionHistoryValid(
                        hasHistory = proof.history != null,
                        resolvedLocalPresent = local != null,
                        historyOwner = proof.history?.location?.owner,
                        owner = owner,
                    )
                ) {
                    return PALETTE_RECORD_CHANGED_MESSAGE
                }
                if (row == null) {
                    if (local == null ||
                        !core.sessionNavigation.openLocalEntry(
                            ConversationReads.Entry(local, policies.localSnapshot(local)),
                        )
                    ) {
                        return PALETTE_RECORD_CHANGED_MESSAGE
                    }
                } else {
                    val raw = row.sessionId.rawSessionId()
                    if (!isPaletteSessionTargetValid(
                            rawSessionId = raw,
                            retainsSession = { core.taskAccess.retains(owner, raw) },
                            localMatchesRow = {
                                stores.directoryRouter
                                    .identityIndex()
                                    .findLocalSession(row, core.state.sessions.values) === local
                            },
                        )
                    ) {
                        return PALETTE_RECORD_CHANGED_MESSAGE
                    }
                    val opened =
                        core.sessionNavigation.openWorkspaceSession(
                            id = raw,
                            profile = profile,
                            sourceHint = row.source,
                        ) { target, current ->
                            isPaletteSessionOpenStillValid(
                                currentRow = current,
                                expectedRow = row,
                                targetBotProfile = target.botProfile,
                                profile = profile,
                                denied = policies.isSessionDenied(target),
                                stale = target.stale,
                                localMatchesTarget = local == null || local === target,
                                retainsSession = { core.taskAccess.retains(owner, raw) },
                            )
                        }
                    if (!opened) return PALETTE_RECORD_CHANGED_MESSAGE
                }
                palette.onPaletteConversation(core.state.current)
            }
            is PaletteProof.Group -> {
                val room = proof.room
                if (!isPaletteGroupRoomValid(room, profile, core.groups.rooms, core.groups::canReadRoom)) {
                    return PALETTE_RECORD_CHANGED_MESSAGE
                }
                core.sessionNavigation.openGroup(room)
                policies.revealDestinationChat()
                palette.onPaletteConversation(core.state.current)
            }
            is PaletteProof.Project -> {
                val catalog = palette.paletteCatalog() ?: return PALETTE_RECORD_CHANGED_MESSAGE
                if (!isPaletteProjectListingValid(
                        listing = proof.listing,
                        profile = profile,
                        ownerGrant = owner.grant,
                        visibleProfiles = catalog.visible,
                        grants = catalog.grants,
                        entries = catalog.entries,
                    )
                ) {
                    return PALETTE_RECORD_CHANGED_MESSAGE
                }
                palette.onRequestedProject(DirectedProject(owner, proof.listing))
                core.navigation.openProjects()
            }
            is PaletteProof.Artifact -> {
                val item = proof.item
                if (!isPaletteArtifactValid(item, profile, stores.accountLibrary::canRead)) {
                    return PALETTE_RECORD_CHANGED_MESSAGE
                }
                core.navigation.showDetail(HermesWorkspace.Library(profile, item.id, owner, item))
            }
            is PaletteProof.Tracked -> {
                val item = proof.item
                if (!isPaletteTrackedArtifactValid(
                        item = item,
                        owner = owner,
                        retainsSession = core.taskAccess::retains,
                        trackerCurrent = core.parity.artifactTracker::current,
                    ) ||
                    !core.parity.openForBot(
                        ParityRoute.WorkspaceFiles(),
                        owner,
                        RouteFocus.File(item, !proof.openFile),
                    )
                ) {
                    return PALETTE_RECORD_CHANGED_MESSAGE
                }
            }
            is PaletteProof.Schedule -> {
                val cache = stores.workspaces.forProfile(profile)
                if (!isPaletteScheduleTaskValid(proof.task, cache::cannotReadJob, cache::cachedJobs)) {
                    return PALETTE_RECORD_CHANGED_MESSAGE
                }
                core.navigation.showDetail(
                    HermesWorkspace.Schedule(
                        sourceProfile = profile,
                        taskId = proof.task.id,
                        requestedOwner = owner,
                    ),
                )
            }
        }
        return null
    }
}

@Composable
internal fun RootWorkspaceLayerHost(
    core: RootWorkspaceCore,
    stores: RootWorkspaceStores,
    policies: RootSessionPolicies,
    locals: RootWorkspaceLocals,
    settings: RootSettingsScope,
    schedule: RootScheduleScope,
    homeState: SaveableStateHolder,
    directoryContent: @Composable (HomeTab) -> Unit,
) {
    val pageAuth = core.state.authGeneration
    CompositionLocalProvider(
        LocalShelfForkKeys provides locals.forkChildKeys,
        LocalCapabilityManagementClient provides core.parity.capabilityClient,
        LocalMemoryEditorClient provides core.parity.memoryClient,
        LocalWebPreviewHost provides core.parity.webPreviewHost,
        LocalAgentDistributionClient provides locals.agentDistributionClient,
        LocalBotProfileClient provides locals.botProfileClient,
        LocalSubagentControlClient provides locals.subagentControlClient,
        LocalAgentQuickPanelActions provides locals.agentActions,
        LocalApprovalJobSelectionStore provides locals.approvalJobSelections,
    ) {
        WorkspaceLayer(
            core.navigation.workspace,
            onClose = {
                if (core.scheduleNavigation.canLeaveWorkspace()) core.navigation.closeWorkspace()
            },
        ) { page ->
            val sourceProfile = workspaceSourceProfile(page)
            if (sourceProfile != null && !policies.canDisplayProfile(sourceProfile)) {
                LaunchedEffect(page) { core.navigation.workspace = null }
                return@WorkspaceLayer
            }
            when (page) {
                is HermesWorkspace.Directory ->
                    homeState.SaveableStateProvider("directory:${page.tab.name}") { directoryContent(page.tab) }
                is HermesWorkspace.Settings ->
                    RootSettingsWorkspaceContent(
                        page = page,
                        pageAuth = pageAuth,
                        core = core,
                        stores = stores,
                        policies = policies,
                        settings = settings,
                    )
                is HermesWorkspace.Library ->
                    RootLibraryWorkspaceContent(
                        page = page,
                        core = core,
                        stores = stores,
                        homeState = homeState,
                    )
                is HermesWorkspace.Schedule ->
                    RootScheduleWorkspaceContent(
                        page = page,
                        pageAuth = pageAuth,
                        core = core,
                        stores = stores,
                        policies = policies,
                        schedule = schedule,
                    )
                is HermesWorkspace.Plans ->
                    ParallelWorkspace(
                        route = page.route,
                        api = core.api,
                        prefs = schedule.branchPrefs(page.profile),
                        gateway = core.api.nativeGateway.forSession(page.profile),
                        onDismiss = { core.navigation.workspace = null },
                        onOpenSession = {
                            core.sessionNavigation.openWorkspaceSession(it, profile = page.profile)
                        },
                        onSubmit = { id, text, key ->
                            schedule.planSubmitter.submit(page.profile, pageAuth, id, text, key)
                        },
                        onUnauthorized = { schedule.onUnauthorized(pageAuth) },
                        onOpenSource = { id, row ->
                            core.sessionNavigation.openWorkspaceSession(id, row, page.profile)
                        },
                        onReturnToSource = { id, draft ->
                            pageAuth == core.state.authGeneration &&
                                core.sessionNavigation.openWorkspaceSession(
                                    id,
                                    profile = page.profile,
                                    draft = draft,
                                )
                        },
                        workScope = core.state.appScope,
                        cache = stores.workspaces.forProfile(page.profile),
                        localHistory = { id ->
                            stores.localSearch.historyPreview(profileSessionKey(page.profile, id))
                        },
                    )
            }
        }
    }
}

@Composable
private fun RootSettingsWorkspaceContent(
    page: HermesWorkspace.Settings,
    pageAuth: Int,
    core: RootWorkspaceCore,
    stores: RootWorkspaceStores,
    policies: RootSessionPolicies,
    settings: RootSettingsScope,
) {
    val ctx = LocalContext.current
    val servers = settings.servers
    val capabilities = settings.capabilities
    if (isSettingsOwnerMismatch(page, core.taskAccess::retains)) {
        ProfileSettingsLayout("无法继续", onBack = core.navigation::closeWorkspace) {
            SettingsNoticeCard(CHANGED_ROUTE_OWNER)
        }
        return
    }
    var settingsSelectedProfile by rememberSaveable(
        page.profile,
        page.requestedOwner,
    ) { mutableStateOf(page.profile) }
    val settingsProfile = settingsSelectedProfile ?: settings.primaryBot
    LaunchedEffect(
        settingsProfile,
        core.profiles.directoryVerified,
        capabilities.networkRevision,
        settingsProfile?.let(capabilities.chatConnections::get),
    ) {
        if (settingsProfile != null) capabilities.refreshCapabilities(settingsProfile, false, false, false)
    }
    val capabilitySnap = settingsProfile?.let(capabilities.capabilitySnapshots::get) ?: ProfileCapabilitySnapshot()
    val activeOriginKey = core.api.origin.toString()
    val localServerLabel = stringResource(R.string.parity_top_this_phone)
    val settingsServerEntries =
        servers.dashboard.phoneSettingsEntry(localServerLabel) +
            servers.dashboard.servers.map { srv ->
                val isCurrent = srv.originKey == activeOriginKey
                SettingsServerEntry(
                    originKey = srv.originKey,
                    name = servers.dashboard.label(srv) ?: srv.display.removePrefix("https://"),
                    address = srv.display,
                    health = core.wave2.serverHealthByOrigin[srv.originKey],
                    isCurrent = isCurrent,
                    signedIn = isCurrent || servers.savedLogins?.contains(srv.originKey) == true,
                    checkingLogin = !isCurrent && servers.savedLogins == null,
                    authProviders = core.wave2.authProvidersByOrigin[srv.originKey].orEmpty(),
                    healthCheck = core.wave2.serverChecksByOrigin[srv.originKey] ?: ServerCheck(),
                    discoveryPending = !isCurrent && core.wave2.loginChecksByOrigin[srv.originKey]?.checking == true,
                    discoveryChecked = !isCurrent && srv.originKey in core.wave2.authProvidersByOrigin,
                    loginCheck = core.wave2.loginChecksByOrigin[srv.originKey] ?: ServerCheck(),
                    discoveryError = core.wave2.authDiscoveryErrors[srv.originKey],
                    lastProvider = servers.dashboard.lastProvider(srv),
                )
            }
    val storageAccess =
        remember(
            core.accountKey,
            stores.botPreferences,
            settings.displaySettings,
            stores.localSearch,
            stores.workspaces,
            servers.dashboardAccount,
            core.api,
            pageAuth,
            core.api.nativeGateway.authenticationGeneration,
        ) {
            val gatewayAuth = core.api.nativeGateway.authenticationGeneration
            StorageAccess(
                core.accountKey,
                PersonalSettingsStore(
                    stores.botPreferences,
                    settings.displaySettings,
                    settings.themePreferences,
                    voices = ctx.voicePreferences(core.accountKey),
                ),
                stores.localSearch,
                stores.workspaces,
                TemporaryFiles(ctx.cacheDir, ctx.filesDir),
                core.api.sentPhotos(),
                SettingsFileGrant(
                    core.accountKey,
                    servers.dashboardAccount ?: core.api,
                    pageAuth,
                    gatewayAuth,
                ),
                legacyRecords =
                    servers.dashboardAccount?.let {
                        LegacyRecordsCleaner(
                            ctx.applicationContext,
                            it.storage,
                            servers.dashboard.migration,
                        )
                    },
            ) {
                core.state.logged &&
                    core.state.authGeneration == pageAuth &&
                    core.api.nativeGateway.authenticationGeneration == gatewayAuth &&
                    (servers.dashboardAccount == null || servers.dashboard.account === servers.dashboardAccount)
            }
        }
    ProfileSettingsScreen(
        store = core.profiles,
        phoneControlProfile = settingsProfile,
        phoneControlSlot = { index, count ->
            InlinePhoneControlSwitchRow(
                profile = settingsProfile,
                profileLabel =
                    settingsProfile?.let { id ->
                        core.profiles.summaries[id]?.label?.takeIf(String::isNotBlank) ?: id
                    },
                store = core.parity.mobileGrantStore,
                coordinator = core.parity.mobileCoordinator,
                index = index,
                count = count,
                wrappedInCard = true,
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                leadingIcon = HermesIcon.Pointer,
            )
        },
        botCreator = capabilities.botCreator,
        creationModels = capabilities.creationModels,
        onMessageBot = { target, managed ->
            val section =
                if (managed) {
                    ConsolidatedSettingsSection.MANAGED_PROFILE
                } else {
                    ConsolidatedSettingsSection.PROFILE
                }
            core.sessionNavigation.openBotDraft(
                target,
                pageAuth,
                HermesWorkspace.Settings(target, section, page.openBot),
            )
        },
        chatContract = settingsProfile?.let(capabilities.chatContracts::get),
        profile = page.profile,
        preferences = stores.botPreferences,
        onBack = { if (core.navigation.workspace === page) core.navigation.closeWorkspace() },
        openBot = page.openBot,
        initialBotField = page.requestedField,
        usageMode = settings.usageMode,
        onUsageMode = settings.onChangeMode,
        onOpenModule = core.parity::openRoute,
        onSearch = { core.parity.commandPaletteController.open() },
        managementPage = core.navigation.managementPage,
        analyticsOwner =
            settingsProfile
                ?.takeUnless { settings.minimal }
                ?.let { core.wave2.analyticsOwner(it, pageAuth) },
        usage = core.wave2.usage,
        onUnauthorized = capabilities.onUnauthorized,
        homeScroll = settings.settingsHomeScroll,
        onOpenArchive =
            if (settings.minimal) {
                null
            } else {
                {
                    core.navigation.fromSettings(settingsProfile, selecting = false)
                    core.navigation.workspace = null
                }
            },
        onSignOut = { servers.onSignOut(pageAuth, null) },
        serverAddress =
            if (core.api.phone != null) {
                localServerLabel
            } else {
                core.api.origin
                    .toString()
                    .removeSuffix("/")
            },
        connectionStatus = servers.connectionStatus,
        onSwitchServer = { servers.onLeaveWorkspace(servers.onSwitchServer) },
        onClaimLegacy = servers.onClaimLegacy?.let { claim -> { servers.onLeaveWorkspace(claim) } },
        themePreferences = settings.themePreferences,
        storage = storageAccess,
        accountInfo =
            settings.accountInfo
                ?: core.api.userId?.let { AuthAccountInfo(authenticated = true, subject = it) },
        snapshotProfile = settingsProfile,
        capabilitySnapshot = capabilitySnap,
        onRefreshCapabilities = { selected, manual ->
            capabilities.refreshCapabilities(selected, true, manual, false)
        },
        onSkillsChanged = { capabilities.refreshCapabilities(it, true, false, true) },
        onSelectedProfileChange = { settingsSelectedProfile = it },
        modelCatalog = settingsProfile?.let { core.sprint.modelCatalogFor(it, pageAuth) },
        modelCatalogLoading = settingsProfile?.let { core.sprint.modelCatalogLoading[it] == true } == true,
        modelCatalogError = settingsProfile?.let(core.sprint.modelCatalogErrors::get),
        modelCatalogWatch =
            settingsProfile?.let {
                core.sprint.modelCatalogWatch(
                    it,
                    pageAuth,
                    core.wave2.hermesFeatures(core.api),
                    capabilities.onUnauthorized,
                )
            },
        onReloadModelCatalog = { target ->
            core.sprint.loadModelCatalog(
                target,
                pageAuth,
                force = true,
                onUnauthorized = capabilities.onUnauthorized,
            )
        },
        initialExpandedSection = page.initialSection,
        savedServers = settingsServerEntries,
        serverNotice = servers.serverNotice,
        serverToLogin = page.serverToLogin,
        onSelectSavedServer = servers.onSelectSavedServer,
        onRenameServer = { key, name ->
            val server = servers.dashboard.servers.firstOrNull { it.originKey == key }
            server != null && servers.dashboard.rename(server, name)
        },
        onOpenServers = { core.wave2.refreshStaleHealth(servers.dashboard.servers, pageAuth) },
        onCheckServer = { key ->
            servers.dashboard.servers.firstOrNull { it.originKey == key }?.let {
                core.wave2.refreshServerHealth(listOf(it), pageAuth, force = true)
            }
        },
        onDiscoverLogin = { key ->
            servers.dashboard.servers.firstOrNull { it.originKey == key }?.let {
                core.wave2.probeAuthProviders(it, servers.dashboard, pageAuth)
            }
        },
        onSignOutSaved = { key ->
            servers.dashboard.servers
                .firstOrNull { it.originKey == key && it.originKey != activeOriginKey }
                ?.let {
                    servers.dashboard.signOutSaved(it)
                    core.wave2.forgetServer(it.originKey)
                    servers.onServerNotice(servers.dashboard.error)
                }
        },
        onRetryDiscovery = { originKey ->
            servers.dashboard.servers.firstOrNull { it.originKey == originKey }?.let {
                core.wave2.probeAuthProviders(it, servers.dashboard, pageAuth, force = true)
            }
        },
        onAddServer = { newServer ->
            runCatching {
                if (newServer.isCleartextHttp) {
                    servers.dashboard.confirmPrivateServer(newServer)
                } else {
                    servers.dashboard.addServer(newServer)
                }
            }.fold(
                { Result.success(Unit) },
                { Result.failure(ApiException("无法保存服务器。请重试。")) },
            )
        },
        onRemoveServer = { originKey ->
            val target = servers.dashboard.servers.firstOrNull { it.originKey == originKey }
            if (target != null) {
                servers.dashboard.remove(target)
                core.wave2.forgetServer(target.originKey)
                servers.onServerNotice(servers.dashboard.error)
            }
        },
        onStartNousLogin = { originKey ->
            val target =
                servers.dashboard.servers.firstOrNull { it.originKey == originKey }
                    ?: return@ProfileSettingsScreen Result.failure(ApiException("未找到该服务器"))
            val err = servers.dashboard.signInSecondaryWithNous(target, servers.loginTabs)
            if (err == null) {
                core.wave2.forgetServer(target.originKey)
                core.wave2.refreshServerHealth(listOf(target), pageAuth, force = true)
                Result.success(Unit)
            } else {
                Result.failure(ApiException(err))
            }
        },
        onPasswordLogin = { originKey, provider, username, password ->
            val target = servers.dashboard.servers.firstOrNull { it.originKey == originKey }
            if (target == null) {
                password.fill('\u0000')
                Result.failure(ApiException("未找到该服务器"))
            } else {
                val err =
                    servers.dashboard.signInSecondaryWithPassword(target, provider, username, password)
                if (err == null) {
                    core.wave2.forgetServer(target.originKey)
                    core.wave2.refreshServerHealth(listOf(target), pageAuth, force = true)
                    Result.success(Unit)
                } else {
                    Result.failure(ApiException(err))
                }
            }
        },
        cloudMachines = core.wave2.cloudSnapshot,
        cloudDiscoveryChecked = core.wave2.cloudDiscoveryChecked,
        onOpenCloudMachines =
            if (core.api.phone != null) {
                null
            } else {
                {
                    core.wave2.refreshCloudMachines(
                        refresh = false,
                        authGen = pageAuth,
                        onUnauthorized = capabilities.onUnauthorized,
                    )
                }
            },
        onRefreshCloudMachines = {
            core.wave2.refreshCloudMachines(
                refresh = true,
                authGen = pageAuth,
                onUnauthorized = capabilities.onUnauthorized,
            )
        },
        onAddCloudMachineServer = { cloudServer ->
            servers.dashboard.addServer(cloudServer)
            core.wave2.refreshServerHealth(listOf(cloudServer), pageAuth, force = true)
        },
        voiceOwner = core.accountKey,
        serverTtsSupported = ListeningServerTtsBridge.serverTtsSupportedState,
        onOpenListeningQueue = { ListeningQueue.openPanel = true },
        listeningQueueCount = ListeningQueue.items.size,
        onStartMultiSelectDelete = {
            core.navigation.fromSettings(settingsProfile, selecting = true)
            core.navigation.workspace = null
        },
        cleanupTarget = core.wave2.cleanupTarget(settingsProfile ?: settings.primaryBot, pageAuth),
        onCountEmptySessions = { core.wave2.countEmptySessions(it, capabilities.onUnauthorized) },
        onDeleteEmptySessions = { target, confirmed ->
            core.wave2
                .deleteEmptySessions(target, confirmed, capabilities.onUnauthorized)
                .also {
                    if (it.isSuccess || (it.exceptionOrNull() as? ApiException)?.maybeAccepted == true) {
                        stores.directoryPolling.changed()
                    }
                }
        },
    )
}

@Composable
private fun RootLibraryWorkspaceContent(
    page: HermesWorkspace.Library,
    core: RootWorkspaceCore,
    stores: RootWorkspaceStores,
    homeState: SaveableStateHolder,
) {
    if (isLibraryAccessMismatch(page, core.taskAccess::retains, stores.accountLibrary::canRead)) {
        ProfileSettingsLayout("无法继续", onBack = core.navigation::closeWorkspace) {
            SettingsNoticeCard("成果或访问权限已变化。请重新选择。")
        }
        return
    }
    LaunchedEffect(page) { core.wave2.refreshLibraryArtifacts() }
    RefreshableContent(
        refreshing = core.state.directory.manualRefreshing,
        onRefresh = {
            core.wave2.refreshLibraryArtifacts()
            stores.directoryPolling.pull()
        },
        modifier = Modifier.fillMaxSize(),
    ) {
        homeState.SaveableStateProvider("library:${page.profile}:${page.artifactId}") {
            LibraryArtifactsScreen(
                artifacts = stores.accountLibrary.visible,
                actions = stores.libraryActions,
                initialArtifactId = page.artifactId,
                isSplitPane = false,
                onBack = core.navigation::closeWorkspace,
            )
        }
    }
}

@Composable
private fun RootScheduleWorkspaceContent(
    page: HermesWorkspace.Schedule,
    pageAuth: Int,
    core: RootWorkspaceCore,
    stores: RootWorkspaceStores,
    policies: RootSessionPolicies,
    schedule: RootScheduleScope,
) {
    key(page.sourceProfile, page.blueprint, page.requestedOwner) {
        val profile = page.sourceProfile
        if (isScheduleOwnerMismatch(page, core.taskAccess::retains)) {
            ProfileSettingsLayout("定时任务", onBack = core.navigation::closeWorkspace) {
                SettingsNoticeCard(CHANGED_ROUTE_OWNER, tone = HermesBadgeTone.Neutral)
            }
        } else if (profile == null) {
            ProfileSettingsLayout("定时任务", onBack = core.navigation::closeWorkspace) {
                SettingsNoticeCard(text = "请先选择可访问的 Bot，再打开定时任务。", tone = HermesBadgeTone.Neutral)
            }
        } else {
            val authorizedBots =
                schedule.verifiedRoutes.map { prof ->
                    val label = core.profiles.summaries[prof]?.label?.takeIf(String::isNotBlank) ?: prof
                    prof to label
                }
            val hostedGroupTargets =
                core.groups.rooms
                    .filter {
                        it.created &&
                            policies.canDisplayProfile(it.profile) &&
                            core.groups.canReadRoom(it)
                    }.map { room ->
                        CronRoomDeliveryOption(
                            roomId = room.id,
                            hostProfile = room.profile,
                            roomName = room.name,
                        )
                    }
            val authorizedRoomWires = hostedGroupTargets.mapTo(mutableSetOf()) { it.wireTarget }
            val client =
                remember(core.api, schedule.verifiedRoutes, profile, authorizedRoomWires) {
                    core.api.scheduledTasks(
                        profile = profile,
                        grant = { core.profiles.profileGrant(profile) },
                        authorizedRoomDeliveries = { authorizedRoomWires },
                    )
                }
            val scheduleCache = stores.workspaces.forProfile(profile)
            ScheduledTasksScreen(
                client,
                core.navigation::closeWorkspace,
                { schedule.onUnauthorized(pageAuth) },
                scheduleNavigation = core.scheduleNavigation,
                cache = scheduleCache,
                drafts = schedule.scheduledDrafts,
                initialPrompt = page.prompt,
                executionBot = profile,
                initialTaskId = page.taskId,
                initialBlueprint = page.blueprint,
                blueprintAllowed = { page.requestedOwner?.let { core.taskAccess.retains(it) } != false },
                inWorkbench = false,
                onInquiry = { schedule.openScheduledInquiry(it, pageAuth, profile) },
                cacheForProfile = stores.workspaces::forProfile,
                avatars = core.profiles.avatars,
                authorizedBots = authorizedBots,
                onLoadMultiBotJobs =
                    if (authorizedBots.size >= 2) {
                        { force, publish ->
                            try {
                                val overview =
                                    loadMultiBotCronOverview(
                                        origin = core.api.origin,
                                        client = core.api.authenticatedHttpClient,
                                        authorizedBots = authorizedBots.filterNot { it.first == profile },
                                        cacheForProfile = stores.workspaces::forProfile,
                                        force = force,
                                        onAvailable = publish,
                                    )
                                Result.success(overview)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: ApiException) {
                                Result.failure(error)
                            } catch (error: Exception) {
                                Result.failure(error)
                            }
                        }
                    } else {
                        null
                    },
                clientForProfile = { owner ->
                    core.api.scheduledTasks(
                        profile = owner,
                        grant = { core.profiles.profileGrant(owner) },
                        authorizedRoomDeliveries = {
                            if (owner == profile) authorizedRoomWires else emptySet()
                        },
                    )
                },
                hostedGroupTargets = hostedGroupTargets,
                onLoadCatalog = { owner ->
                    core.sprint.loadModelCatalog(
                        owner,
                        pageAuth,
                        force = true,
                        onUnauthorized = schedule.onUnauthorized,
                    )
                },
                catalogForProfile = { owner -> core.sprint.modelCatalogFor(owner) },
            )
        }
    }
}

@Composable
internal fun RootTransferDestinationOverlay(
    core: RootWorkspaceCore,
    stores: RootWorkspaceStores,
    policies: RootSessionPolicies,
    transfer: RootTransferScope,
    minimal: Boolean,
) {
    val scope = rememberCoroutineScope()
    val pageDraft = transfer.currentAssistDraft()
    val forwarded = transfer.currentPendingLibraryDraft()
    val selectedTransfer = forwarded?.takeIf { pageDraft == null && !minimal && it.available(stores.libraryActions) }
    if (forwarded != null && selectedTransfer == null) {
        LaunchedEffect(forwarded) {
            if (transfer.currentPendingLibraryDraft() === forwarded) transfer.clearPendingLibraryDraft()
        }
    }
    val sharedContent = transfer.sharedContent
    if (selectedTransfer == null &&
        pageDraft == null &&
        (sharedContent == null || (sharedContent.batches.isEmpty() && sharedContent.notice == null))
    ) {
        return
    }
    val page =
        remember(pageDraft) {
            pageDraft?.let { draft ->
                MobilePageDestination(draft) {
                    if (transfer.currentAssistDraft() === draft) transfer.clearAssistDraft()
                }
            }
        }
    val shareAuth = core.state.authGeneration

    fun allowedRecipient(profile: String?) =
        profile != null &&
            core.taskAccess.owner(profile) != null &&
            transfer.isSameDashboardAccount()

    fun shareDirectory() = ShareDirectorySnapshot(core.state, core.sprint.archivedEntries.values.flatten())

    fun stillOpen(target: SessionState): Boolean = shareDirectory().isOpen(target)

    fun canShareWithEditor(
        target: SessionState,
        directory: ShareDirectorySnapshot,
    ): Boolean {
        if (!core.state.logged || core.state.authGeneration != shareAuth || !allowedRecipient(target.botProfile)) {
            return false
        }
        if (!policies.canEditTarget(target) ||
            policies.isSessionDenied(target) ||
            directory.index.crossesForkBoundary(target) ||
            target.stale ||
            target.placeholderSid ||
            target.preparingPhonePrompt ||
            target.workflow.writing ||
            target.replacement.writing ||
            target.sideImageDispatch != null ||
            target.rewrite != null ||
            target.queue.steering?.keptDraft == true
        ) {
            return false
        }
        val room = policies.roomSlot(target)?.let(core.groups::roomForDraft)
        if (room != null) return page == null && !minimal && core.groups.canReadRoom(room)
        if (target.hostedRoomKey != null || isExternalChannelSource(target.sourceChannel)) return false
        if (target.sessionId != null && !policies.canListSessions(target.botProfile)) return false
        return directory.isOpen(target)
    }

    fun canShareInto(target: SessionState): Boolean = canShareWithEditor(target, shareDirectory())

    fun canShareEntry(
        entry: DirectorySession,
        current: ShareDirectorySnapshot,
    ): Boolean {
        val owner = entry.sessionId.sessionProfile()
        return core.state.logged &&
            core.state.authGeneration == shareAuth &&
            allowedRecipient(owner) &&
            policies.canListSessions(owner) &&
            current.isOpen(entry) &&
            !entry.isExternalChannel &&
            !entry.isUnknownSource &&
            current.accessKeys(entry).none {
                it.sessionProfile() != owner || core.taskAccess.sessionHidden(owner, it.rawSessionId())
            }
    }

    fun placeIncoming(
        target: SessionState,
        batch: SharedContentBatch,
    ): Boolean {
        if (page == null) {
            return sharedContent?.place(
                batch,
                core.state,
                target,
                stores.attachmentIntake.remainingPhotoSlots(target),
                ::canShareInto,
            ) == true
        }
        if (transfer.currentAssistDraft() !== pageDraft || batch !== page.batch || !canShareInto(target)) return false
        if (!transfer.canReadAssistPage()) {
            page.dismiss()
            core.state.hint = "已关闭页面读取"
            return false
        }
        if (target !== core.state.composer &&
            core.state.sessions[target.key] !== target &&
            !core.state.savingPrivateDraft(target)
        ) {
            return false
        }
        return page.place(target)
    }

    fun place(
        target: SessionState,
        batch: SharedContentBatch,
        stillSelected: () -> Boolean = { true },
        open: () -> Unit,
    ) {
        if (!stillSelected() ||
            !canShareInto(target) ||
            !stillOpen(target) ||
            !core.scheduleNavigation.canLeaveWorkspace() ||
            !core.scheduleNavigation.canLeavePane()
        ) {
            core.state.hint = "原目标已变化或暂时不可编辑。请重新选择。"
            return
        }
        val request = selectedTransfer
        if (request == null) {
            if (placeIncoming(target, batch)) open()
            return
        }
        if (batch !== request.batch || transfer.currentPendingLibraryDraft() !== request || request.busy) return
        val owner = stores.attachmentIntake.dropOwner(target) ?: return
        scope.launch {
            val saved =
                request.place(
                    stores.libraryActions,
                    target,
                    stores.attachmentStore,
                    { stores.attachmentIntake.remainingPhotoSlots(target) },
                ) {
                    transfer.currentPendingLibraryDraft() === request &&
                        transfer.currentAssistDraft() == null &&
                        stores.attachmentIntake.owns(owner) &&
                        stillOpen(target) &&
                        canShareInto(target) &&
                        stillSelected()
                }
            if (saved) {
                if (transfer.currentPendingLibraryDraft() === request) transfer.clearPendingLibraryDraft()
                open()
            }
        }
    }

    fun placePrivate(
        target: SessionState,
        batch: SharedContentBatch,
    ) {
        place(target, batch) {
            policies.revealDestinationChat()
            core.sessionNavigation.switchTo(target.key)
        }
    }

    fun placeNew(
        recipient: PrivateDraftRecipient,
        batch: SharedContentBatch,
    ) {
        val profile = recipient.owner.profile
        val slot = recipient.binding.slot
        val original = core.state.composer

        fun permitted() =
            core.state.composer === original &&
                policies.privateDraftRecipient(profile) == recipient &&
                core.state.authGeneration == shareAuth &&
                allowedRecipient(profile)
        if (!permitted() ||
            !core.scheduleNavigation.canLeaveWorkspace() ||
            !core.scheduleNavigation.canLeavePane()
        ) {
            return
        }
        val target = core.state.privateCandidate(profile, slot) ?: return
        if (!canShareInto(target)) return

        fun finish() {
            stores.botPreferences.select(profile)
            policies.setNextProfile(profile)
            core.state.nextBot = profile
            core.state.openComposer()
            stores.persistence.persist()
            core.wave2.closeSplit()
            policies.revealDestinationChat()
        }
        val request = selectedTransfer
        if (request == null) {
            val prepared =
                core.state.preparePrivateDraft(profile, slot, target) {
                    permitted() && placeIncoming(it, batch)
                }
            if (prepared != null) finish()
            return
        }
        if (batch !== request.batch || transfer.currentPendingLibraryDraft() !== request || request.busy) return
        val editor = PasteTarget(target)
        scope.launch {
            val saved =
                request.place(
                    stores.libraryActions,
                    target,
                    stores.attachmentStore,
                    { stores.attachmentIntake.remainingPhotoSlots(target) },
                ) {
                    transfer.currentPendingLibraryDraft() === request &&
                        transfer.currentAssistDraft() == null &&
                        permitted() &&
                        canShareInto(target) &&
                        editor.current(target)
                }
            if (saved) {
                if (transfer.currentPendingLibraryDraft() === request) transfer.clearPendingLibraryDraft()
                if (permitted() && core.state.preparePrivateDraft(profile, slot, target) { true } != null) {
                    finish()
                }
            }
        }
    }

    SharedContentDestination(
        sharedContent,
        page,
        core.state,
        stores.attachmentStore,
        library = selectedTransfer,
        showFirstQuestion = transfer.showFirstQuestion,
        postponeFirstQuestion = transfer.postponeFirstQuestion,
        cancelLibrary = {
            selectedTransfer?.let { req ->
                if (transfer.currentPendingLibraryDraft() === req) transfer.clearPendingLibraryDraft()
            }
        },
        rooms =
            if (minimal || page != null) {
                emptyList()
            } else {
                core.groups.rooms.filter(core.groups::canReadRoom)
            },
        currentRoom = transfer.currentRoom,
        canEdit = ::canShareWithEditor,
        canUseEntry = ::canShareEntry,
        currentDirectory = ::shareDirectory,
        canDisplayProfile = ::allowedRecipient,
        newDrafts =
            (listOfNotNull(policies.nextRoute()) + core.profiles.directory?.profiles.orEmpty())
                .distinct()
                .filter(::allowedRecipient)
                .mapNotNull(policies.privateDraftRecipient),
        access = core.taskAccess,
        intake = stores.attachmentIntake,
        groupScope = core.groups::attachmentScope,
        server = transfer.shareAccountLabel(),
        onNew = ::placeNew,
        onLocal = ::placePrivate,
        onRemote = { entry, batch ->
            val directory = shareDirectory()
            if (entry in core.state.directory.sessions() && canShareEntry(entry, directory)) {
                val index = directory.index
                val canonical = index.canonicalKey(entry)
                val routed = index.normalizedForRouting(entry)
                val target = core.sessionNavigation.directorySession(routed)
                place(target, batch, {
                    val latest = shareDirectory()
                    entry in core.state.directory.sessions() &&
                        canShareEntry(entry, latest) &&
                        target.botProfile == entry.sessionId.sessionProfile() &&
                        latest.matches(entry, canonical, target, routed)
                }) {
                    policies.revealDestinationChat()
                    core.sessionNavigation.selectDirectorySession(routed)
                }
            }
        },
        onGroup = { group, batch ->
            if (page == null &&
                !minimal &&
                core.groups.rooms.any { it === group } &&
                core.groups.canReadRoom(group) &&
                allowedRecipient(group.profile)
            ) {
                val target = core.sessionNavigation.draftForGroup(group)
                val check = core.groups.captureRoomRead(group)
                place(target, batch, {
                    core.groups.rooms.any { it === group } &&
                        check() &&
                        target.hostedRoomKey == group.key &&
                        target.botProfile == group.profile
                }) {
                    policies.revealDestinationChat()
                    core.state.currentKey = target.key
                    stores.persistence.persist()
                }
            }
        },
    )
}
