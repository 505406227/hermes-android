package app.hermes.android

import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext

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

@Composable
internal fun RootWorkspaceLayerHost(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    directory: DirectoryReadHandle,
    collaboration: CollaborationStoresHandle,
    botCreator: DashboardBotCreator,
    accountSwitch: RootAccountSwitchCoordinator,
    navigation: MobileNavigation,
    scheduleNavigation: ScheduleNavigation,
    sessionNavigation: SessionNavigationCoordinator,
    parity: ParityRootState,
    dashboard: DashboardSessions,
    loginTabs: LoginTabs,
    displaySettings: TranscriptDisplaySettings,
    themePreferences: HermesThemePreferences,
    savedLogins: Set<String>?,
    onSwitchServer: () -> Unit,
    onClaimLegacy: (() -> Unit)?,
    onChangeMode: (UsageMode) -> Unit,
    libraryActions: LibraryActions,
    openScheduledInquiry: (ScheduledInquiry, Int, String?) -> Boolean,
    planSubmitter: ParallelPlanSubmitter,
    approvalJobSelections: ApprovalJobSelectionStore,
    agentActions: AgentQuickPanelNavigationActions,
    homeState: SaveableStateHolder,
    directoryContent: @Composable (HomeTab) -> Unit,
) {
    val settingsHomeScroll = key(identity.accountKey, identity.state.authGeneration) { rememberScrollState() }
    WorkspaceLayer(
        navigation.workspace,
        onClose = {
            if (scheduleNavigation.canLeaveWorkspace()) navigation.closeWorkspace()
        },
    ) { page ->
        val sourceProfile = workspaceSourceProfile(page)
        if (sourceProfile != null && !workspace.access.canDisplayProfile(sourceProfile)) {
            LaunchedEffect(page) { navigation.workspace = null }
            return@WorkspaceLayer
        }
        when (page) {
            is HermesWorkspace.Directory ->
                CompositionLocalProvider(
                    LocalShelfForkKeys provides workspace.access.currentForkChildKeys(directory.environment.forkLinks),
                    LocalWebPreviewHost provides parity.webPreviewHost,
                    LocalApprovalJobSelectionStore provides approvalJobSelections,
                ) {
                    homeState.SaveableStateProvider("directory:${page.tab.name}") { directoryContent(page.tab) }
                }
            is HermesWorkspace.Settings ->
                CompositionLocalProvider(
                    LocalCapabilityManagementClient provides parity.capabilityClient,
                    LocalMemoryEditorClient provides parity.memoryClient,
                    LocalAgentQuickPanelActions provides agentActions,
                ) {
                    RootSettingsWorkspacePage(
                        page = page,
                        identity = identity,
                        workspace = workspace,
                        directory = directory,
                        botCreator = botCreator,
                        accountSwitch = accountSwitch,
                        navigation = navigation,
                        sessionNavigation = sessionNavigation,
                        displaySettings = displaySettings,
                        themePreferences = themePreferences,
                        parity = parity,
                        dashboard = dashboard,
                        loginTabs = loginTabs,
                        savedLogins = savedLogins,
                        onSwitchServer = onSwitchServer,
                        onClaimLegacy = onClaimLegacy,
                        settingsHomeScroll = settingsHomeScroll,
                        onChangeMode = onChangeMode,
                    )
                }
            is HermesWorkspace.Library ->
                RootLibraryWorkspacePage(
                    page = page,
                    state = identity.state,
                    taskAccess = workspace.taskAccess,
                    accountLibrary = collaboration.accountLibrary,
                    wave2 = workspace.wave2,
                    onPullDirectory = { directory.directoryOwner.directoryPolling.pull() },
                    libraryActions = libraryActions,
                    navigation = navigation,
                    homeState = homeState,
                )
            is HermesWorkspace.Schedule ->
                RootScheduleWorkspacePage(
                    page = page,
                    identity = identity,
                    workspace = workspace,
                    groups = collaboration.groups,
                    scheduledDrafts = collaboration.scheduledDrafts,
                    navigation = navigation,
                    scheduleNavigation = scheduleNavigation,
                    openScheduledInquiry = openScheduledInquiry,
                )
            is HermesWorkspace.Plans ->
                RootPlansWorkspacePage(
                    page = page,
                    identity = identity,
                    workspaces = workspace.workspaces,
                    localSearch = directory.localSearch,
                    onUnauthorized = workspace.lifecycle::handle401,
                    navigation = navigation,
                    sessionNavigation = sessionNavigation,
                    planSubmitter = planSubmitter,
                )
        }
    }
}
