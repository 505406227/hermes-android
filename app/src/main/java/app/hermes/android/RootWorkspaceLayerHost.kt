package app.hermes.android

import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

@Stable
internal class RootUpdatePanelState(
    initialOpen: Boolean = false,
) {
    var open: Boolean by mutableStateOf(initialOpen)
        private set

    fun show() {
        open = true
    }

    fun dismiss() {
        open = false
    }

    companion object {
        val Saver: Saver<RootUpdatePanelState, Boolean> =
            androidx.compose.runtime.saveable.Saver(
                save = { it.open },
                restore = { RootUpdatePanelState(it) },
            )
    }
}

@Composable
internal fun rememberRootUpdatePanelState(
    originKey: String,
    authGeneration: Int,
): RootUpdatePanelState {
    val ctx = LocalContext.current
    val panel =
        rememberSaveable(
            originKey,
            authGeneration,
            saver = RootUpdatePanelState.Saver,
        ) {
            RootUpdatePanelState(AndroidUpdates.hasPendingInstallAfterPermission(ctx))
        }
    LaunchedEffect(ctx, authGeneration) {
        if (AndroidUpdates.hasPendingInstallAfterPermission(ctx)) {
            panel.show()
        }
    }
    return panel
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
    activity: MainActivity,
    homeNav: RootHomeNavigationOwner,
    forkHost: RootForkHost,
    resultHost: RootResultAndInboxHost,
    groupWorkgroup: GroupAndWorkgroupState,
    taskPreview: WorkspaceTaskPreviewController,
    feedController: RootMessageFeedController,
    handoffHost: RootForegroundHandoffHost,
    displaySettings: TranscriptDisplaySettings,
    hasPendingReview: () -> Boolean,
    onSwitchServer: () -> Unit,
    onClaimLegacy: (() -> Unit)?,
) {
    val state = identity.state
    val navigation = homeNav.navigation
    val homeState = homeNav.homeState
    val scheduleNavigation = homeNav.scheduleNavigation
    val parity = homeNav.parity
    val settingsHomeScroll = key(identity.accountKey, state.authGeneration) { rememberScrollState() }
    val savedLogins =
        rememberServerLogins(
            activity.dashboard,
            identity.api.origin.toString(),
            state.authGeneration,
            visible = navigation.workspace is HermesWorkspace.Settings || groupWorkgroup.showGroupManage,
        )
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
            is HermesWorkspace.Directory -> {
                val currentInbox by rememberUpdatedState(resultHost.inboxItems)
                val currentFeed by rememberUpdatedState(feedController.feed)
                val localizedResources by rememberUpdatedState(
                    (LocalLocalizedContext.current ?: LocalContext.current.forHermesLocale(LocalHermesLocale.current)).resources,
                )
                val activityPreview =
                    RootActivityTaskPreviewOwner(
                        state = state,
                        profiles = workspace.profiles,
                        access = workspace.access,
                        taskAccess = workspace.taskAccess,
                        groups = collaboration.groups,
                        transcriptsProvider = { directory.directoryOwner.transcripts },
                        controller = taskPreview,
                        navigation = navigation,
                        scheduleNavigation = scheduleNavigation,
                        parity = parity,
                        inboxState = homeNav.inboxState,
                        resultAccess = resultHost.access,
                        resultCoordinator = resultHost.coordinator,
                        feedController = feedController,
                        handoffCoordinator = handoffHost.coordinator,
                        currentInbox = { currentInbox },
                        currentFeed = { currentFeed },
                        hasPendingReview = hasPendingReview,
                        entryMatchesCurrent = directory.directoryOwner::entryMatchesCurrent,
                        resourcesProvider = { localizedResources },
                    )
                CompositionLocalProvider(
                    LocalShelfForkKeys provides workspace.access.currentForkChildKeys(directory.environment.forkLinks),
                    LocalWebPreviewHost provides parity.webPreviewHost,
                ) {
                    homeState.SaveableStateProvider("directory:${page.tab.name}") {
                        RootDirectoryWorkspaceHost(
                            tab = page.tab,
                            services = identity.api.services,
                            profiles = workspace.profiles,
                            artifacts = collaboration.accountLibrary.visible,
                            feedController = feedController,
                            homeNav = homeNav,
                            inboxItems = resultHost.inboxItems,
                            mobileHandoffs = handoffHost.mobileHandoffs,
                            results = resultHost.access.resultEntries,
                            activityPreview = activityPreview,
                            onOpenResult = resultHost.coordinator::showResultDetails,
                        )
                    }
                }
            }
            is HermesWorkspace.Settings ->
                CompositionLocalProvider(
                    LocalCapabilityManagementClient provides parity.capabilityClient,
                    LocalMemoryEditorClient provides parity.memoryClient,
                    LocalAgentQuickPanelActions provides resultHost.coordinator.agentActions,
                ) {
                    RootSettingsWorkspacePage(
                        page = page,
                        identity = identity,
                        workspace = workspace,
                        directory = directory,
                        botCreator = botCreator,
                        accountSwitch = accountSwitch,
                        navigation = navigation,
                        sessionNavigation = homeNav.sessionNavigation,
                        displaySettings = displaySettings,
                        themePreferences = activity.themePreferences,
                        parity = parity,
                        dashboard = activity.dashboard,
                        loginTabs = activity.loginTabs,
                        savedLogins = savedLogins,
                        onSwitchServer = onSwitchServer,
                        onClaimLegacy = onClaimLegacy,
                        settingsHomeScroll = settingsHomeScroll,
                        onChangeMode = { homeNav.changeMode(it) },
                    )
                }
            is HermesWorkspace.Library ->
                RootLibraryWorkspacePage(
                    page = page,
                    state = state,
                    taskAccess = workspace.taskAccess,
                    accountLibrary = collaboration.accountLibrary,
                    wave2 = workspace.wave2,
                    onPullDirectory = { directory.directoryOwner.directoryPolling.pull() },
                    libraryActions = homeNav.libraryActions(),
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
                    openScheduledInquiry = forkHost.coordinator::openScheduledInquiry,
                )
            is HermesWorkspace.Plans ->
                RootPlansWorkspacePage(
                    page = page,
                    identity = identity,
                    workspaces = workspace.workspaces,
                    localSearch = directory.localSearch,
                    onUnauthorized = workspace.lifecycle::handle401,
                    navigation = navigation,
                    sessionNavigation = homeNav.sessionNavigation,
                    planSubmitter = forkHost.planSubmitter,
                )
        }
    }
}
