package app.hermes.android

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive

internal class RootChatTopBarActions(
    val currentChatItem: () -> SessionSidebarItem?,
    val openTitleRename: (ComposerCommand, () -> Boolean) -> Boolean,
    val openTitleRenameOrNotice: (ComposerCommand, () -> Boolean) -> Unit,
    val openAgentsDestination: (ChatPanelMotion?) -> Unit,
    val openSubagentRequest: (ChatPanelMotion?, SubagentReadingRequest) -> Unit,
)

internal class ChatSplitPanelActions(
    val openAgentsDestination: (ChatPanelMotion?) -> Unit,
    val openSubagentRequest: (ChatPanelMotion?, SubagentReadingRequest) -> Unit,
)

internal class ChatSidePanelConfig(
    val owner: String,
    val sessionKey: String,
    val requestKey: Any = sessionKey,
    val enabled: Boolean,
    val availablePanes: Set<SplitSecondaryPane>,
    val contextSummary: SessionContextSummary?,
    val contextLoading: Boolean,
    val onOpenPanel: (() -> Unit)?,
    val onCompactContextAccepted: (() -> Boolean)?,
    val compactingContext: Boolean,
    val onOpenUsageAnalytics: () -> Unit,
    val btwExchanges: List<BtwExchange>,
    val onDismissBtw: (String) -> Unit,
    val backgroundTasks: List<BackgroundTaskItem>,
    val onDismissBackgroundTask: (String) -> Unit,
    val onSelectSubagentPane: () -> Unit,
    val onOpenCommandCenter: () -> Unit,
)

internal class SplitLayoutState(
    val accountKey: String,
    val activePane: SplitSecondaryPane?,
    val availablePanes: Set<SplitSecondaryPane>,
    val secondaryRatio: Float,
    val composerFocused: Boolean,
    val manualExpandedOverride: Boolean?,
    val onSelectPane: (SplitSecondaryPane) -> Unit,
    val onRatioChange: (Float) -> Unit,
    val onResetRatio: () -> Unit,
    val onCloseSplit: () -> Unit,
    val onManualExpandedOverrideChange: (Boolean) -> Unit,
    val secondarySummaryText: (SplitSecondaryPane) -> String,
)

internal class ChatTitleState(
    val visibleTitle: String,
    val instanceName: String,
    val minimal: Boolean,
    val showPrivateBotIdentity: Boolean,
    val activeChatProfile: String?,
    val avatarBitmap: Bitmap?,
    val privateWorking: Boolean,
    val botLabel: String?,
    val executionStatus: SessionDisplayStatus?,
    val otherSessionsAttention: Boolean,
    val compactHeight: Boolean,
    val onOpenBotQuickPanel: ((String) -> Unit)?,
)

internal class ChatRenameActions(
    val currentItem: () -> SessionSidebarItem?,
    val mutations: SidebarMutationCallbacks,
    val avatarGrant: (String) -> Any?,
    val canChat: (String?) -> Boolean,
    val canShowInlineRename: Boolean,
)

internal class ChatOverflowActions(
    val onNewChat: () -> Unit,
    val onDirectory: () -> Unit,
    val onRecents: () -> Unit,
    val onNavigateTab: (HomeTab) -> Unit,
    val actions: List<ConversationAction>,
    val organization: SessionOrganization,
    val forkChildKeys: Set<String>,
    val displaySettings: TranscriptDisplaySettings,
    val parameterState: SessionParameterState?,
    val onOpenModelParameters: (() -> Unit)?,
    val contextSummary: SessionContextSummary?,
    val onOpenContextUsage: (() -> Unit)?,
    val rememberBubbleAction: (@Composable () -> (() -> Unit)?)? = null,
    val toolsSheetExtras: @Composable (dismiss: () -> Unit) -> Unit = {},
)

internal class ChatTopBarNav(
    val openSidebar: () -> Unit,
    val openSearch: () -> Unit,
    val onBackToMessages: (() -> Unit)?,
    val searchController: CommandPaletteController,
)

internal class SplitToggleState(
    val open: Boolean,
    val canToggle: Boolean,
    val onToggle: () -> Unit,
)

/**
 * Owns side-panel and split-workspace state (including `subagentRequest` and btw/background auto-reveal).
 * Individual secondary panes subscribe only inside their own `*SplitPaneOwner` branch.
 */
@Composable
internal fun ChatSplitPanelOwner(
    scheduleNavigation: ScheduleNavigation,
    panel: ChatSidePanelConfig,
    split: SplitLayoutState,
    backEnabled: Boolean,
    secondaryPane: @Composable (
        pane: SplitSecondaryPane,
        subagentRequest: SubagentReadingRequest?,
        consumeSubagentRequest: () -> Unit,
        closePane: () -> Unit,
    ) -> Unit,
    content: @Composable (ChatPanelMotion?, Boolean, ChatSplitPanelActions) -> Unit,
) {
    var subagentRequest by remember(panel.owner, panel.requestKey) {
        mutableStateOf<SubagentReadingRequest?>(null)
    }
    val renderPane: @Composable (SplitSecondaryPane, () -> Unit) -> Unit = { pane, closePane ->
        secondaryPane(pane, subagentRequest, { subagentRequest = null }, closePane)
    }
    val splitActions =
        remember(panel, split.activePane, split.availablePanes) {
            ChatSplitPanelActions(
                openAgentsDestination = { targetPanel ->
                    when {
                        targetPanel?.showTasks() == true -> Unit
                        split.activePane != null && SplitSecondaryPane.SUBAGENT in panel.availablePanes ->
                            panel.onSelectSubagentPane()
                        else -> panel.onOpenCommandCenter()
                    }
                },
                openSubagentRequest = { targetPanel, request ->
                    if (targetPanel != null) {
                        if (targetPanel.showTasks()) subagentRequest = request
                    } else if (split.activePane != null) {
                        panel.onSelectSubagentPane()
                        subagentRequest = request
                    }
                },
            )
        }
    ChatSidePanel(
        scheduleNavigation = scheduleNavigation,
        owner = panel.owner,
        enabled = panel.enabled,
        panes = panel.availablePanes,
        secondary = renderPane,
        contextSummary = panel.contextSummary,
        contextLoading = panel.contextLoading,
        onOpenPanel = panel.onOpenPanel,
        onCompactContextAccepted = panel.onCompactContextAccepted,
        compactingContext = panel.compactingContext,
        onOpenUsageAnalytics = panel.onOpenUsageAnalytics,
        btwExchanges = panel.btwExchanges,
        onDismissBtw = panel.onDismissBtw,
        backgroundTasks = panel.backgroundTasks,
        onDismissBackgroundTask = panel.onDismissBackgroundTask,
    ) { sidePanel, panelVisible ->
        val chatBtwCount = panel.btwExchanges.size
        val chatBgCount = panel.backgroundTasks.size
        var seenBtwCount by remember(panel.sessionKey) { mutableIntStateOf(chatBtwCount) }
        var seenBgCount by remember(panel.sessionKey) { mutableIntStateOf(chatBgCount) }
        LaunchedEffect(panel.sessionKey, chatBtwCount, chatBgCount) {
            val added = chatBtwCount > seenBtwCount || chatBgCount > seenBgCount
            seenBtwCount = chatBtwCount
            seenBgCount = chatBgCount
            if (added) sidePanel?.showTasks()
        }
        SplitWorkspaceLayout(
            scheduleNavigation = scheduleNavigation,
            backEnabled = backEnabled && !panelVisible,
            activePane = split.activePane,
            availablePanes = split.availablePanes,
            secondaryRatio = split.secondaryRatio,
            composerFocused = split.composerFocused,
            onSelectPane = split.onSelectPane,
            onRatioChange = split.onRatioChange,
            onResetRatio = split.onResetRatio,
            onCloseSplit = split.onCloseSplit,
            secondarySummaryText = split.secondarySummaryText,
            secondaryContent = { pane -> renderPane(pane, split.onCloseSplit) },
            accountKey = split.accountKey,
            manualExpandedOverride = split.manualExpandedOverride,
            onManualExpandedOverrideChange = split.onManualExpandedOverrideChange,
        ) {
            content(sidePanel, panelVisible, splitActions)
        }
    }
}

/**
 * Pure chat top bar & rename owner. Holds zero references to `Activity`, `Api`, `AccountLibrary`,
 * `FirstQuestion`, `HostedGroups`, `SprintWorkspaceController`, or `Wave2WorkspaceController`.
 */
@Composable
internal fun ChatTopBarOwner(
    session: SessionState,
    uiAuth: Int,
    roomKey: String?,
    titleUi: ChatTitleState,
    rename: ChatRenameActions,
    overflow: ChatOverflowActions,
    nav: ChatTopBarNav,
    transcriptTools: TranscriptToolController,
    splitToggle: SplitToggleState?,
    splitActions: ChatSplitPanelActions,
    banner: @Composable ColumnScope.() -> Unit = {},
    content: @Composable ColumnScope.(RootChatTopBarActions) -> Unit,
) {
    val menuRevision = session.accessRevision
    var renaming by remember(session, uiAuth, menuRevision) {
        mutableStateOf<ChatTitleRequest?>(null)
    }
    renaming?.let { request ->
        val item = request.current(rename.currentItem())
        SessionEditDialog(
            ChatEdit.Rename,
            item,
            request.target.physical,
            rename.mutations,
            resolveSidebarRowActionPolicy(item, false, rename.mutations, null),
            initialTitle = request.argument,
            onSaved = request::clearCommand,
            recheck = { review ->
                if (renaming !== request || !rename.canChat(session.botProfile)) {
                    null
                } else {
                    request.current(rename.currentItem())?.takeIf { current ->
                        review.allows(
                            current,
                            resolveSidebarRowActionPolicy(current, false, rename.mutations, null),
                        )
                    }
                }
            },
        ) { renaming = null }
    }
    Column(Modifier.fillMaxSize()) {
        banner()
        if (!transcriptTools.isShareActive) {
            val renameItem = rename.currentItem()
            val renamePolicy = resolveSidebarRowActionPolicy(renameItem, false, rename.mutations, null)
            val renameKey = renameItem?.let(::resolveSidebarPhysicalSessionId)
            val renameTitleAction: (suspend (String) -> Result<Unit>)? =
                if (rename.canShowInlineRename &&
                    renameItem != null &&
                    renameKey != null &&
                    renamePolicy.canRename &&
                    rename.mutations.onRename != null
                ) {
                    { newTitle ->
                        saveChatTitle(renameItem, rename.currentItem(), rename.mutations, newTitle)
                    }
                } else {
                    null
                }
            TopBar(
                title = titleUi.visibleTitle,
                instance = titleUi.instanceName,
                minimal = titleUi.minimal,
                onSearch = nav.openSearch,
                searchController = nav.searchController,
                renameSessionKey =
                    listOf(
                        session,
                        uiAuth,
                        menuRevision,
                        renameKey,
                        renameKey?.first?.let(rename.avatarGrant),
                    ),
                renamePause = renamePolicy.shelfIssue.renamePause(),
                renameTitle = renameItem?.title,
                retainRename = {
                    val owner = ChatMenuTarget(renameItem, rename.mutations.retainEdit)
                    val retained = { owner.accepts(rename.currentItem()) }
                    retained
                },
                onRenameTitle = renameTitleAction,
                botIdentity = {
                    val bot = titleUi.activeChatProfile
                    val openPanel = titleUi.onOpenBotQuickPanel
                    if (titleUi.showPrivateBotIdentity && bot != null && openPanel != null) {
                        AgentAvatarLongPressTarget(
                            profileId = bot,
                            size = 34.dp,
                            onClick = { openPanel(bot) },
                            onLongPress = { openPanel(bot) },
                            modifier = Modifier.size(48.dp).testTag("chat-bot-avatar"),
                            contentDescription =
                                LocalHermesLocale.current
                                    .mobileGrantLabels
                                    .openPartnerQuickActions,
                            bitmap = titleUi.avatarBitmap,
                            working = titleUi.privateWorking,
                        )
                    }
                },
                botLabel = titleUi.botLabel,
                execution = titleUi.executionStatus,
                otherSessionsAttention = titleUi.otherSessionsAttention,
                onOpenSidebar = nav.openSidebar,
                onBackToMessages = nav.onBackToMessages,
                splitOpen = splitToggle?.open == true,
                onToggleSplit = splitToggle?.takeIf { it.canToggle }?.onToggle,
                overflow = { showSplitInMenu ->
                    if (titleUi.minimal) {
                        MinimalConversationMenu(overflow.onNewChat, overflow.onNavigateTab, overflow.onDirectory)
                    } else {
                        key(
                            uiAuth,
                            session.key,
                            roomKey,
                            menuRevision,
                            titleUi.activeChatProfile,
                        ) {
                            val bubbleAction = overflow.rememberBubbleAction?.invoke()
                            ChatOverflowMenu(
                                onNewChat = overflow.onNewChat,
                                onDirectory = overflow.onDirectory,
                                onRecents = overflow.onRecents,
                                splitOpen = splitToggle?.open == true,
                                onToggleSplit =
                                    if (showSplitInMenu && splitToggle?.canToggle == true) {
                                        splitToggle.onToggle
                                    } else {
                                        null
                                    },
                                bubbleOpen = SessionBubbleHost.current?.session === session,
                                onBubble = bubbleAction,
                                actions = overflow.actions,
                                target = rename.currentItem,
                                organization = overflow.organization,
                                mutations = rename.mutations,
                                forkChildKeys = overflow.forkChildKeys,
                            ) { tools, dismiss ->
                                SessionToolsSheet(
                                    title = titleUi.visibleTitle,
                                    settings = overflow.displaySettings,
                                    actions = tools,
                                    onDismiss = dismiss,
                                    parameterState = overflow.parameterState,
                                    onOpenModelParameters = overflow.onOpenModelParameters,
                                    contextSummary = overflow.contextSummary,
                                    onOpenContextUsage = overflow.onOpenContextUsage,
                                ) {
                                    overflow.toolsSheetExtras(dismiss)
                                }
                            }
                        }
                    }
                },
                compactHeight = titleUi.compactHeight,
            )
        }

        fun openTitleRename(
            request: ComposerCommand,
            sameEditor: () -> Boolean,
        ): Boolean {
            renaming =
                ChatTitleRequest.open(
                    request,
                    rename.currentItem(),
                    rename.mutations,
                    sameEditor,
                )
            return renaming != null
        }
        val actions =
            RootChatTopBarActions(
                currentChatItem = rename.currentItem,
                openTitleRename = ::openTitleRename,
                openTitleRenameOrNotice = { request, sameEditor ->
                    if (!openTitleRename(request, sameEditor)) {
                        session.queueNotice = "请先刷新对话列表，核对当前会话。"
                    }
                },
                openAgentsDestination = splitActions.openAgentsDestination,
                openSubagentRequest = splitActions.openSubagentRequest,
            )
        content(actions)
    }
}

@Composable
internal fun KanbanSplitPaneOwner(
    wave2: Wave2WorkspaceController,
    uiAuth: Int,
    authorizedBots: List<Pair<String, String>>,
    drawer: DrawerState,
    onQuote: (String) -> Boolean,
    onUnauthorized: (Int) -> Unit,
    onClose: () -> Unit,
) {
    val paneScope = rememberCoroutineScope()
    val visible by rememberUpdatedState(LocalPaneBackEnabled.current)
    ParityKanbanSplitPane(
        wave2 = wave2,
        uiAuth = uiAuth,
        authorizedBots = authorizedBots,
        isSplitSecondary = true,
        onBack = onClose,
        onQuoteToChat = { quote ->
            if (paneScope.isActive &&
                visible &&
                drawer.currentValue == DrawerValue.Closed &&
                drawer.targetValue == DrawerValue.Closed
            ) {
                onQuote(quote)
            }
        },
        onUnauthorized = onUnauthorized,
    )
}

@Composable
internal fun AnalyticsSplitPaneOwner(
    wave2: Wave2WorkspaceController,
    profile: String?,
    accountKey: String,
    uiAuth: Int,
    online: Boolean,
    authorizedBots: List<Pair<String, String>>,
    paramState: SessionParameterState?,
    contextSummary: SessionContextSummary?,
    onUnauthorized: (Int) -> Unit,
    onClose: () -> Unit,
) {
    val splitMetrics =
        SessionLiveMetrics(
            model = paramState?.model?.ifBlank { null } ?: contextSummary?.model?.ifBlank { null },
            activeProfile = profile,
            reasoningEffort = paramState?.reasoningEffort,
            cacheReadTokens = contextSummary?.cacheReadTokens,
            cacheHitRate = paramState?.promptCacheHitPercent?.let { it / 100.0 },
            contextUsedTokens = contextSummary?.knownUsedTokens,
            contextWindowTokens = contextSummary?.maxTokens?.takeIf { it > 0 },
            contextEstimated = contextSummary?.estimated == true,
            tokensPerSecond = contextSummary?.tokensPerSecond,
        )
    ParityAnalyticsSplitPane(
        wave2 = wave2,
        profile = profile,
        uiAuth = uiAuth,
        online = online,
        isSplitPane = true,
        onBack = onClose,
        onUnauthorized = onUnauthorized,
        accountKey = accountKey,
        authorizedBots = authorizedBots,
        liveMetrics = splitMetrics,
    )
}

@Composable
internal fun RoutinesSplitPaneOwner(
    sprint: SprintWorkspaceController,
    authorizedBots: List<Pair<String, String>>,
    avatars: Map<String, Bitmap>,
    uiAuth: Int,
    online: Boolean,
    onContinueInChat: RoutineContinuation,
    onUnauthorized: (Int) -> Unit,
    onClose: () -> Unit,
) {
    ParityRoutinesInboxSplitPane(
        sprint = sprint,
        authorizedBots = authorizedBots,
        avatars = avatars,
        uiAuth = uiAuth,
        online = online,
        isSplitSecondary = true,
        onBack = onClose,
        onContinueInChat = onContinueInChat,
        onUnauthorized = onUnauthorized,
    )
}

@Composable
internal fun SubagentSplitPaneOwner(
    request: SubagentReadingRequest?,
    consumeRequest: () -> Unit,
    state: ChatState,
    session: SessionState,
    profile: String,
    uiAuth: Int,
    isPrivateAuthority: Boolean,
    roster: List<SubagentRosterItem>,
    worktrees: List<SafeWorktreeItem>,
    sprint: SprintWorkspaceController,
    wave2: Wave2WorkspaceController,
    taskAccess: TaskAccess,
    historyLoader: SessionHistoryLoader,
    subagentControlClient: SubagentControlClient,
    canDisplayProfile: (String?) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    onOpenTeammateTarget: (TeammateDeliveryWait) -> Unit,
    onUnauthorized: (Int) -> Unit,
) {
    val parent = session.sessionId ?: session.key

    fun stillCurrent() =
        state.authGeneration == uiAuth &&
            state.logged &&
            state.current === session &&
            canDisplayProfile(profile) &&
            !isSessionDenied(session) &&
            !historyLoader.crossesForkBoundary(session) &&
            parent == (session.sessionId ?: session.key) &&
            !session.previewUnavailable
    CompositionLocalProvider(
        LocalSubagentControlClient provides subagentControlClient,
        LocalTeammateTargetOpener provides onOpenTeammateTarget,
    ) {
        SubagentHistoryPane(
            request = request,
            consumeRequest = consumeRequest,
            session = session,
            access = taskAccess,
            profile = profile,
            roster = roster,
            worktrees = worktrees,
            controller = sprint,
            sessionActions = null,
            btwExchanges =
                if (isPrivateAuthority) sprint.btwExchanges[session.key].orEmpty() else emptyList(),
            onDismissBtw = { taskId -> sprint.dismissBtw(session.key, taskId) },
            backgroundTasks =
                if (isPrivateAuthority) {
                    wave2.backgroundTasksBySession[session.key].orEmpty()
                } else {
                    emptyList()
                },
            onDismissBackgroundTask = { taskId ->
                wave2.dismissBackgroundTask(session.key, taskId)
            },
            load = { part ->
                if (stillCurrent() &&
                    part.childSessionId?.let { !taskAccess.sessionHidden(profile, it) } == true
                ) {
                    sprint.loadSubagentThread(profile, parent, part, uiAuth, onUnauthorized)
                }
            },
            page = { sid, offset ->
                if (stillCurrent()) {
                    historyLoader
                        .loadHistoryPage(
                            profileSessionKey(profile, sid),
                            offset,
                            pagination = session,
                            stillCurrent = ::stillCurrent,
                        ).takeIf { stillCurrent() }
                } else {
                    null
                }
            },
        )
    }
}

@Composable
internal fun CronSplitPaneOwner(
    api: Api,
    cronProfile: String,
    verifiedRoutes: List<String>,
    authorizedBotPairs: List<Pair<String, String>>,
    authorizedCronRoomWires: Set<String>,
    hostedGroupCronTargets: List<CronRoomDeliveryOption>,
    uiAuth: Int,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    workspaces: WorkspaceReadStores,
    scheduledDrafts: ScheduledDraftStore,
    scheduleNavigation: ScheduleNavigation,
    onInquiry: (ScheduledInquiry, Int, String?) -> Boolean,
    onUnauthorized: (Int) -> Unit,
    onClose: () -> Unit,
) {
    val splitCronClient =
        remember(api, verifiedRoutes, cronProfile, authorizedCronRoomWires) {
            api.scheduledTasks(
                profile = cronProfile,
                grant = { profiles.profileGrant(cronProfile) },
                authorizedRoomDeliveries = { authorizedCronRoomWires },
            )
        }
    ScheduledTasksScreen(
        scheduleNavigation = scheduleNavigation,
        client = splitCronClient,
        onBack = onClose,
        onUnauthorized = { onUnauthorized(uiAuth) },
        cache = workspaces.forProfile(cronProfile),
        drafts = scheduledDrafts,
        executionBot = cronProfile,
        onInquiry = { onInquiry(it, uiAuth, null) },
        cacheForProfile = workspaces::forProfile,
        avatars = profiles.avatars,
        authorizedBots = authorizedBotPairs,
        onLoadMultiBotJobs =
            if (authorizedBotPairs.size >= 2) {
                { force, publish ->
                    try {
                        val res =
                            loadMultiBotCronOverview(
                                origin = api.origin,
                                client = api.authenticatedHttpClient,
                                authorizedBots =
                                    authorizedBotPairs.filterNot {
                                        it.first == cronProfile
                                    },
                                cacheForProfile = workspaces::forProfile,
                                force = force,
                                onAvailable = publish,
                            )
                        Result.success(res)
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
            api.scheduledTasks(
                profile = owner,
                grant = { profiles.profileGrant(owner) },
                authorizedRoomDeliveries = { authorizedCronRoomWires },
            )
        },
        hostedGroupTargets = hostedGroupCronTargets,
        onLoadCatalog = { owner ->
            sprint.loadModelCatalog(owner, uiAuth, force = true, onUnauthorized = onUnauthorized)
        },
        catalogForProfile = { owner -> sprint.modelCatalogFor(owner) },
        isSplitSecondary = true,
    )
}

@Composable
internal fun LibrarySplitPaneOwner(
    wave2: Wave2WorkspaceController,
    accountLibrary: AccountLibrary,
    libraryActions: LibraryActions,
    directoryPolling: DirectoryPolling,
    refreshing: Boolean,
    onClose: () -> Unit,
) {
    LaunchedEffect(Unit) { wave2.refreshLibraryArtifacts() }
    LibraryArtifactsScreen(
        artifacts = accountLibrary.visible,
        actions = libraryActions,
        isSplitPane = true,
        refreshing = refreshing,
        onRefresh = {
            wave2.refreshLibraryArtifacts()
            directoryPolling.pull()
        },
        onBack = onClose,
    )
}

internal fun resolveCurrentChatSidebarItem(
    state: ChatState,
    session: SessionState,
    uiAuth: Int,
    menuRevision: Long,
    currentRoom: HostedGroupRoom?,
    showVerifiedHistory: Boolean,
    routes: List<String>,
    profiles: BotProfileStore,
    directoryRouter: DirectorySessionRouter,
    taskAccess: TaskAccess,
    editRows: SessionEditRows,
    isSessionDenied: (SessionState) -> Boolean,
    canListSessions: (String?) -> Boolean,
): SessionSidebarItem? =
    if (!state.logged ||
        state.authGeneration != uiAuth ||
        profiles.loginExpired ||
        profiles.directoryDenied ||
        !session.matchesChatMenu(state.current, menuRevision) ||
        session.botProfile?.let(profiles::avatarGrant) == null ||
        isSessionDenied(session) ||
        !canListSessions(session.botProfile) ||
        currentRoom != null ||
        !showVerifiedHistory ||
        session.botProfile !in routes
    ) {
        null
    } else {
        sessionSidebarItems(
            state,
            onLocal = {},
            onRemote = {},
            forkLinks = state.knownForkLinks,
            canDisplayProfile = canListSessions,
            index = directoryRouter.identityIndex(),
        ).singleOrNull { it.selected }
            ?.takeIf {
                it.targetsHistory(session) &&
                    it.allowsSessionAccess(session.botProfile, taskAccess::sessionHidden)
            }?.withCurrentChatStatus(editRows)
    }

internal fun resolveChatTopBarTitleState(
    session: SessionState,
    currentRoom: HostedGroupRoom?,
    showVerifiedHistory: Boolean,
    showSessionHistory: Boolean,
    activeChatProfile: String?,
    currentInstanceName: String,
    currentGroupWorking: Boolean,
    minimal: Boolean,
    compactHeight: Boolean,
    visibleChatTitle: String,
    profiles: BotProfileStore,
    groups: HostedGroups,
    state: ChatState,
    directoryRouter: DirectorySessionRouter,
    observationCoordinator: SessionObservationCoordinator,
    taskSnapshot: CommandCenterSnapshot,
    taskAccess: TaskAccess,
    canDisplayProfile: (String?) -> Boolean,
    onOpenBotQuickPanel: ((String) -> Unit)?,
): ChatTitleState {
    val privateStatus =
        if (currentRoom == null && showVerifiedHistory && !session.previewUnavailable) {
            val activityStatus =
                activeChatProfile?.takeIf(canDisplayProfile)?.let {
                    directoryRouter
                        .identityIndex()
                        .sessionActivity(session, state.directory.activities)
                }
            observationCoordinator.displayStatus(session, activityStatus)
        } else {
            SessionDisplayStatus.Idle
        }
    val otherSessionsAttention =
        !minimal &&
            taskSnapshot.items.any { item ->
                item.needsAttention &&
                    taskAccess.resolve(item.source.location, sameTurn = true) !== session
            }
    val identityBot =
        if (!minimal &&
            currentRoom == null &&
            showVerifiedHistory &&
            !session.previewUnavailable
        ) {
            activeChatProfile?.takeIf(canDisplayProfile)
        } else {
            null
        }
    val botLabel =
        if (showSessionHistory &&
            (currentRoom == null || groups.canReadRoom(currentRoom))
        ) {
            (currentRoom?.profile ?: activeChatProfile)
                ?.takeIf(canDisplayProfile)
                ?.let { bot ->
                    profiles.summaries[bot]?.label?.takeIf(String::isNotBlank) ?: bot
                }
        } else {
            null
        }
    val executionStatus =
        when {
            !showSessionHistory -> null
            currentRoom == null -> privateStatus
            !groups.canReadRoom(currentRoom) -> null
            groups.history(currentRoom).actions.any { it.kind == "approval" } ->
                SessionDisplayStatus.NeedsConfirmation
            currentGroupWorking -> SessionDisplayStatus.Thinking
            else -> null
        }
    return ChatTitleState(
        visibleTitle = visibleChatTitle,
        instanceName = currentInstanceName,
        minimal = minimal,
        showPrivateBotIdentity = identityBot != null,
        activeChatProfile = identityBot ?: activeChatProfile,
        avatarBitmap = identityBot?.let(profiles.avatars::get),
        privateWorking = privateStatus == SessionDisplayStatus.Thinking,
        botLabel = botLabel,
        executionStatus = executionStatus,
        otherSessionsAttention = otherSessionsAttention,
        compactHeight = compactHeight,
        onOpenBotQuickPanel = onOpenBotQuickPanel,
    )
}

internal fun resolveChatBackToMessagesAction(
    splitActive: Boolean,
    scheduleNavigation: ScheduleNavigation,
    closeSplit: () -> Unit,
    canReturnFromChat: Boolean,
    backToMessages: () -> Unit,
): (() -> Unit)? =
    when {
        splitActive -> (
            {
                if (!scheduleNavigation.backInPane()) closeSplit()
            }
        )
        canReturnFromChat -> backToMessages
        else -> null
    }

@Composable
internal fun ChatSessionToolsExtras(
    roomReview: RoomResultReview?,
    resultEntries: List<TaskResult>,
    onShowResult: (TaskResult, () -> Unit) -> Boolean,
    activeChatProfile: String?,
    currentRoom: HostedGroupRoom?,
    showVerifiedHistory: Boolean,
    showSessionHistory: Boolean,
    canDisplayProfile: (String?) -> Boolean,
    privateChatReview: ChatReview?,
    editable: Boolean,
    allowOpen: () -> Boolean,
    onOpenOverlay: (ParityChatOverlay) -> Unit,
    onOpenRoute: (ParityRoute) -> Unit,
    dismiss: () -> Unit,
) {
    if (roomReview != null) {
        RoomResultTool(roomReview, resultEntries) { result ->
            onShowResult(result, dismiss)
        }
    }
    ConversationTools(
        profile =
            activeChatProfile?.takeIf {
                val verified = if (currentRoom == null) showVerifiedHistory else showSessionHistory
                verified && canDisplayProfile(it)
            },
        review = privateChatReview,
        editable = editable,
        canUseQueue = currentRoom == null && editable,
        openOverlay = { target ->
            dismiss()
            if (allowOpen()) onOpenOverlay(target)
        },
        openPage = { target ->
            dismiss()
            if (allowOpen()) onOpenRoute(target)
        },
    )
}

internal fun buildPrivateChatBubbleActionProvider(
    activity: MainActivity,
    state: ChatState,
    session: SessionState,
    uiAuth: Int,
    currentRoom: HostedGroupRoom?,
    dashboardAccount: DashboardAccount?,
    botPreferences: BotProfilePreferences,
    groups: HostedGroups,
    turnCommands: RootTurnCommands,
    resultAccess: RootResultAndInboxAccess,
    canChat: (String?) -> Boolean,
    canEditTarget: (SessionState) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    roomSlot: (SessionState) -> String?,
    localSnapshot: (SessionState) -> UnreadSnapshot,
    switchTo: (String) -> Unit,
    revealDestinationChat: () -> Unit,
): (@Composable () -> (() -> Unit)?)? {
    if (currentRoom != null || dashboardAccount == null) return null
    return {
        rememberBubbleAction(
            activity,
            state,
            session,
            preference = botPreferences::runningInput,
            allowed = { s ->
                state.logged &&
                    state.authGeneration == uiAuth &&
                    activity.dashboard.account === dashboardAccount &&
                    canChat(s.botProfile) &&
                    canEditTarget(s) &&
                    !isSessionDenied(s) &&
                    s.projectStart == null &&
                    s.pendingInquiry == null &&
                    roomSlot(s)?.let(groups::roomForDraft) == null
            },
            send = { s, text ->
                deliverBubbleText(
                    s,
                    text,
                    botPreferences.runningInput(),
                    steer = { turn, card ->
                        steerPrompt(state, s, turn, text, card) {
                            state.logged &&
                                state.authGeneration == uiAuth &&
                                canChat(s.botProfile) &&
                                !isSessionDenied(s)
                        }
                    },
                ) { message ->
                    turnCommands.sendPlainText(
                        s,
                        message,
                        Api.newIdempotencyKey(),
                    )
                }
            },
            visit = { s ->
                val snapshot = localSnapshot(s)
                switchTo(s.key)
                revealDestinationChat()
                if (state.current === s) {
                    resultAccess.reads.entering(s, snapshot)
                }
            },
        )
    }
}

internal fun buildSplitToggleState(
    wave2: Wave2WorkspaceController,
    scheduleNavigation: ScheduleNavigation,
    splitWindowAllowed: Boolean,
    availableSplitPanes: Set<SplitSecondaryPane>,
): SplitToggleState =
    SplitToggleState(
        open = wave2.splitState.activePane != null,
        canToggle = splitWindowAllowed && availableSplitPanes.isNotEmpty(),
        onToggle = {
            if (scheduleNavigation.canLeavePane()) {
                wave2.toggleSplit(availableSplitPanes)
            }
        },
    )

internal fun handleChatReplyJump(
    location: TimelineLocation,
    state: ChatState,
    session: SessionState,
    currentRoom: HostedGroupRoom?,
    showVerifiedHistory: Boolean,
    showSessionHistory: Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    timelineReading: TimelineReading,
    inboxState: RootResultAndInboxState,
) {
    val historyReady = if (currentRoom == null) showVerifiedHistory else showSessionHistory
    if (state.current === session &&
        historyReady &&
        !isSessionDenied(session) &&
        location.belongsTo(session)
    ) {
        if (location.reply?.message?.author != "user") {
            timelineReading.navigator.questionsOnlyReadingMode = false
        }
        inboxState.requestLocation(location)
    }
}

internal fun buildChatSidePanelConfig(
    uiAuth: Int,
    state: ChatState,
    session: SessionState,
    currentRoom: HostedGroupRoom?,
    minimal: Boolean,
    showVerifiedHistory: Boolean,
    showSessionHistory: Boolean,
    isPrivateAuthority: Boolean,
    activeChatProfile: String?,
    availableSplitPanes: Set<SplitSecondaryPane>,
    activeContextSummary: SessionContextSummary?,
    controlRoute: Long,
    controlTarget: TaskLocation?,
    compactActiveSession: (() -> Unit)?,
    workspaceOpen: Boolean,
    drawer: DrawerState,
    transcriptOpen: Boolean,
    sprint: SprintWorkspaceController,
    wave2: Wave2WorkspaceController,
    taskAccess: TaskAccess,
    botPreferences: BotProfilePreferences,
    navigation: MobileNavigation,
    canChat: (String?) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    onOpenUsageAnalytics: () -> Unit,
    onOpenCommandCenter: () -> Unit,
    handle401: (Int) -> Unit,
): ChatSidePanelConfig {
    val canRefreshPanelContext =
        isPrivateAuthority && activeChatProfile != null && session.sessionId != null && !session.placeholderSid
    val historyReady = if (currentRoom == null) showVerifiedHistory else showSessionHistory
    val onOpenPanel: (() -> Unit)? =
        if (canRefreshPanelContext && activeChatProfile != null) {
            { sprint.refreshContextSummary(session, activeChatProfile, uiAuth, handle401) }
        } else {
            null
        }
    val onCompactContextAccepted: (() -> Boolean)? =
        compactActiveSession?.let { compact ->
            {
                val accepted =
                    activeChatProfile != null &&
                        state.current === session &&
                        state.logged &&
                        state.authGeneration == uiAuth &&
                        taskAccess.routeEpoch == controlRoute &&
                        taskAccess.actionable(controlTarget) === session &&
                        botPreferences.activeMode != UsageMode.Minimal &&
                        navigation.page == HomePage.Chat &&
                        canChat(activeChatProfile) &&
                        session.controlsAvailable(activeChatProfile) &&
                        sprint.compactingSessionKey == null &&
                        !isSessionDenied(session)
                if (accepted) compact()
                accepted
            }
        }
    return ChatSidePanelConfig(
        owner = "$uiAuth:${session.key}:${currentRoom?.key.orEmpty()}",
        sessionKey = session.key,
        requestKey = Triple(session, uiAuth, session.accessRevision),
        enabled =
            !minimal &&
                historyReady &&
                wave2.splitState.activePane == null &&
                !transcriptOpen &&
                drawer.currentValue == DrawerValue.Closed &&
                drawer.targetValue == DrawerValue.Closed &&
                !workspaceOpen,
        availablePanes = availableSplitPanes,
        contextSummary = activeContextSummary,
        contextLoading = canRefreshPanelContext && sprint.contextLoading(session.key),
        onOpenPanel = onOpenPanel,
        onCompactContextAccepted = onCompactContextAccepted,
        compactingContext = sprint.compactingSessionKey == session.key,
        onOpenUsageAnalytics = onOpenUsageAnalytics,
        btwExchanges = if (isPrivateAuthority) sprint.btwExchanges[session.key].orEmpty() else emptyList(),
        onDismissBtw = { taskId -> sprint.dismissBtw(session.key, taskId) },
        backgroundTasks = if (isPrivateAuthority) wave2.backgroundTasksBySession[session.key].orEmpty() else emptyList(),
        onDismissBackgroundTask = { taskId -> wave2.dismissBackgroundTask(session.key, taskId) },
        onSelectSubagentPane = { wave2.selectSplitPane(SplitSecondaryPane.SUBAGENT, availableSplitPanes) },
        onOpenCommandCenter = onOpenCommandCenter,
    )
}

@Composable
internal fun SplitSecondaryPaneOwner(
    pane: SplitSecondaryPane,
    subagentRequest: SubagentReadingRequest?,
    consumeSubagentRequest: () -> Unit,
    closePane: () -> Unit,
    api: Api,
    accountKey: String,
    state: ChatState,
    session: SessionState,
    uiAuth: Int,
    isPrivateAuthority: Boolean,
    currentRoom: HostedGroupRoom?,
    showVerifiedHistory: Boolean,
    activeChatProfile: String?,
    primaryBot: String?,
    scheduleProfile: String?,
    verifiedRoutes: List<String>,
    authorizedBotPairs: List<Pair<String, String>>,
    hostedGroupCronTargets: List<CronRoomDeliveryOption>,
    authorizedCronRoomWires: Set<String>,
    splitSubagentRoster: List<SubagentRosterItem>,
    splitWorktrees: List<SafeWorktreeItem>,
    activeParamState: SessionParameterState?,
    activeContextSummary: SessionContextSummary?,
    controlTarget: TaskLocation?,
    drawer: DrawerState,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    wave2: Wave2WorkspaceController,
    workspaces: WorkspaceReadStores,
    scheduledDrafts: ScheduledDraftStore,
    accountLibrary: AccountLibrary,
    libraryActions: LibraryActions,
    directoryPolling: DirectoryPolling,
    historyLoader: SessionHistoryLoader,
    taskAccess: TaskAccess,
    sessionNavigation: SessionNavigationCoordinator,
    scheduleNavigation: ScheduleNavigation,
    subagentControlClient: SubagentControlClient,
    canDisplayProfile: (String?) -> Boolean,
    canChangeTab: () -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    addKanbanQuote: (NavigationOverlay.Page?, SessionState, String, Boolean) -> Boolean,
    openScheduledInquiry: (ScheduledInquiry, Int, String?) -> Boolean,
    handle401: (Int) -> Unit,
) {
    when (pane) {
        SplitSecondaryPane.KANBAN ->
            KanbanSplitPaneOwner(
                wave2 = wave2,
                uiAuth = uiAuth,
                authorizedBots = authorizedBotPairs,
                drawer = drawer,
                onQuote = { quote ->
                    addKanbanQuote(null, session, quote, taskAccess.resolve(controlTarget) === session)
                },
                onUnauthorized = handle401,
                onClose = closePane,
            )
        SplitSecondaryPane.ANALYTICS ->
            AnalyticsSplitPaneOwner(
                wave2 = wave2,
                profile = activeChatProfile ?: primaryBot,
                accountKey = accountKey,
                uiAuth = uiAuth,
                online = profiles.directoryVerified,
                authorizedBots = authorizedBotPairs,
                paramState = activeParamState,
                contextSummary = activeContextSummary,
                onUnauthorized = handle401,
                onClose = closePane,
            )
        SplitSecondaryPane.ROUTINES_INBOX ->
            RoutinesSplitPaneOwner(
                sprint = sprint,
                authorizedBots = authorizedBotPairs,
                avatars = profiles.avatars,
                uiAuth = uiAuth,
                online = profiles.directoryVerified,
                onContinueInChat = sessionNavigation::continueRoutineInChat,
                onUnauthorized = handle401,
                onClose = closePane,
            )
        SplitSecondaryPane.SUBAGENT ->
            if (currentRoom == null &&
                showVerifiedHistory &&
                !session.previewUnavailable &&
                activeChatProfile != null &&
                !isSessionDenied(session)
            ) {
                SubagentSplitPaneOwner(
                    request = subagentRequest,
                    consumeRequest = consumeSubagentRequest,
                    state = state,
                    session = session,
                    profile = activeChatProfile,
                    uiAuth = uiAuth,
                    isPrivateAuthority = isPrivateAuthority,
                    roster = splitSubagentRoster,
                    worktrees = splitWorktrees,
                    sprint = sprint,
                    wave2 = wave2,
                    taskAccess = taskAccess,
                    historyLoader = historyLoader,
                    subagentControlClient = subagentControlClient,
                    canDisplayProfile = canDisplayProfile,
                    isSessionDenied = isSessionDenied,
                    onOpenTeammateTarget = { wait ->
                        openTeammateTarget(
                            wait = wait,
                            expectedAuth = uiAuth,
                            currentAuth = { state.authGeneration },
                            isLogged = { state.logged },
                            canChangeTab = canChangeTab,
                            canDisplayProfile = canDisplayProfile,
                            openBotDraft = { target, auth ->
                                sessionNavigation.openBotDraft(target, auth)
                            },
                        )
                    },
                    onUnauthorized = handle401,
                )
            }
        SplitSecondaryPane.CRON ->
            (scheduleProfile ?: primaryBot)?.let { splitCronProfile ->
                CronSplitPaneOwner(
                    api = api,
                    cronProfile = splitCronProfile,
                    verifiedRoutes = verifiedRoutes,
                    authorizedBotPairs = authorizedBotPairs,
                    authorizedCronRoomWires = authorizedCronRoomWires,
                    hostedGroupCronTargets = hostedGroupCronTargets,
                    uiAuth = uiAuth,
                    profiles = profiles,
                    sprint = sprint,
                    workspaces = workspaces,
                    scheduledDrafts = scheduledDrafts,
                    scheduleNavigation = scheduleNavigation,
                    onInquiry = openScheduledInquiry,
                    onUnauthorized = handle401,
                    onClose = closePane,
                )
            }
        SplitSecondaryPane.LIBRARY ->
            LibrarySplitPaneOwner(
                wave2 = wave2,
                accountLibrary = accountLibrary,
                libraryActions = libraryActions,
                directoryPolling = directoryPolling,
                refreshing = state.directory.manualRefreshing,
                onClose = closePane,
            )
    }
}

internal fun buildSplitLayoutState(
    accountKey: String,
    activeChatProfile: String?,
    uiAuth: Int,
    availableSplitPanes: Set<SplitSecondaryPane>,
    verifiedRoutes: List<String>,
    splitSubagentRoster: List<SubagentRosterItem>,
    wave2: Wave2WorkspaceController,
    sprint: SprintWorkspaceController,
    accountLibrary: AccountLibrary,
): SplitLayoutState =
    SplitLayoutState(
        accountKey = accountKey,
        activePane = wave2.splitState.activePane,
        availablePanes = availableSplitPanes,
        secondaryRatio = wave2.splitState.secondaryRatio,
        composerFocused = wave2.splitState.composerFocused,
        manualExpandedOverride = wave2.splitState.manualExpandedOverride,
        onSelectPane = { pane -> wave2.selectSplitPane(pane, availableSplitPanes) },
        onRatioChange = wave2::updateSplitRatio,
        onResetRatio = wave2::resetSplitRatio,
        onCloseSplit = wave2::closeSplit,
        onManualExpandedOverrideChange = wave2::updateSplitManualExpandedOverride,
        secondarySummaryText = { pane ->
            formatSplitPaneCollapsedSummary(
                pane = pane,
                kanbanSnapshot = wave2.kanbanSnapshot,
                subagentRoster = splitSubagentRoster,
                routinesUnreadCount = countRoutinesInboxUnread(sprint.routinesSnapshots, verifiedRoutes.toSet()),
                libraryCount = accountLibrary.visible.size,
                analyticsPeriodDays = wave2.usage.selectedDays(wave2.analyticsOwner(activeChatProfile, uiAuth)),
            )
        },
    )

internal fun shouldShowMinimalPendingGroupBanner(
    minimal: Boolean,
    chatHeightDp: Float,
    hasLiveTurn: Boolean,
): Boolean = minimal && (chatHeightDp >= 390f || chatHeightDp >= 260f && !hasLiveTurn)

@Composable
internal fun MinimalPendingGroupBanner(
    minimal: Boolean,
    chatHeight: Dp,
    hasLiveTurn: Boolean,
    pendingGroupBanner: @Composable () -> Unit,
) {
    if (shouldShowMinimalPendingGroupBanner(minimal, chatHeight.value, hasLiveTurn)) {
        pendingGroupBanner()
    }
}

internal fun resolveActiveChatLiveMetrics(
    activeChatProfile: String?,
    primaryBot: String?,
    activeParamState: SessionParameterState?,
    activeContextSummary: SessionContextSummary?,
    sprint: SprintWorkspaceController,
): SessionLiveMetrics {
    val activeChatBotKey = activeChatProfile ?: primaryBot ?: "default"
    return SessionLiveMetrics(
        model =
            activeParamState?.model?.ifBlank { null }
                ?: activeContextSummary?.model?.ifBlank { null }
                ?: sprint.modelCatalogFor(activeChatBotKey)?.currentModel?.ifBlank { null },
        activeProfile = activeChatBotKey,
        reasoningEffort = activeParamState?.reasoningEffort,
        cacheReadTokens = activeContextSummary?.cacheReadTokens,
        cacheHitRate = activeParamState?.promptCacheHitPercent?.let { it / 100.0 },
        contextUsedTokens = activeContextSummary?.knownUsedTokens,
        contextWindowTokens = activeContextSummary?.maxTokens?.takeIf { it > 0 },
        contextEstimated = activeContextSummary?.estimated == true,
        tokensPerSecond = activeContextSummary?.tokensPerSecond,
    )
}

internal fun buildSubagentReader(
    availableSplitPanes: Set<SplitSecondaryPane>,
    sidePanel: ChatPanelMotion?,
    activeSplitPane: SplitSecondaryPane?,
    currentRoom: HostedGroupRoom?,
    showVerifiedHistory: Boolean,
    minimal: Boolean,
    state: ChatState,
    session: SessionState,
    uiAuth: Int,
    activeChatProfile: String?,
    historyLoader: SessionHistoryLoader,
    scheduleNavigation: ScheduleNavigation,
    access: RootSessionAccessPolicy,
    onOpenSubagentRequest: (ChatPanelMotion?, SubagentReadingRequest) -> Unit,
): ((SubagentReadingRequest) -> Unit)? =
    if (SplitSecondaryPane.SUBAGENT !in availableSplitPanes ||
        sidePanel == null &&
        activeSplitPane == null ||
        currentRoom != null ||
        !showVerifiedHistory ||
        minimal
    ) {
        null
    } else {
        { request ->
            if (state.logged &&
                state.authGeneration == uiAuth &&
                state.current === session &&
                !access.isSessionDenied(session) &&
                !historyLoader.crossesForkBoundary(session) &&
                access.canDisplayProfile(activeChatProfile) &&
                !session.previewUnavailable &&
                scheduleNavigation.canLeavePane()
            ) {
                onOpenSubagentRequest(sidePanel, request)
            }
        }
    }
