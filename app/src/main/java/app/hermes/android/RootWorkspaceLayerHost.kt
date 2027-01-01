package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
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
    navigation: MobileNavigation,
    scheduleNavigation: ScheduleNavigation,
    parity: ParityRootState,
    forkChildKeys: Set<String>,
    agentDistributionClient: AgentDistributionClient?,
    botProfileClient: BotProfileClient,
    subagentControlClient: SubagentControlClient,
    agentActions: AgentQuickPanelNavigationActions,
    approvalJobSelections: ApprovalJobSelectionStore,
    canDisplayProfile: (String?) -> Boolean,
    homeState: SaveableStateHolder,
    directoryContent: @Composable (HomeTab) -> Unit,
    settingsContent: @Composable (HermesWorkspace.Settings) -> Unit,
    libraryContent: @Composable (HermesWorkspace.Library) -> Unit,
    scheduleContent: @Composable (HermesWorkspace.Schedule) -> Unit,
    plansContent: @Composable (HermesWorkspace.Plans) -> Unit,
) {
    CompositionLocalProvider(
        LocalShelfForkKeys provides forkChildKeys,
        LocalCapabilityManagementClient provides parity.capabilityClient,
        LocalMemoryEditorClient provides parity.memoryClient,
        LocalWebPreviewHost provides parity.webPreviewHost,
        LocalAgentDistributionClient provides agentDistributionClient,
        LocalBotProfileClient provides botProfileClient,
        LocalSubagentControlClient provides subagentControlClient,
        LocalAgentQuickPanelActions provides agentActions,
        LocalApprovalJobSelectionStore provides approvalJobSelections,
    ) {
        WorkspaceLayer(
            navigation.workspace,
            onClose = {
                if (scheduleNavigation.canLeaveWorkspace()) navigation.closeWorkspace()
            },
        ) { page ->
            val sourceProfile = workspaceSourceProfile(page)
            if (sourceProfile != null && !canDisplayProfile(sourceProfile)) {
                LaunchedEffect(page) { navigation.workspace = null }
                return@WorkspaceLayer
            }
            when (page) {
                is HermesWorkspace.Directory ->
                    homeState.SaveableStateProvider("directory:${page.tab.name}") { directoryContent(page.tab) }
                is HermesWorkspace.Settings -> settingsContent(page)
                is HermesWorkspace.Library -> libraryContent(page)
                is HermesWorkspace.Schedule -> scheduleContent(page)
                is HermesWorkspace.Plans -> plansContent(page)
            }
        }
    }
}
