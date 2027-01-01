package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import android.widget.Toast
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

@Stable
internal class RootStartupModeState {
    var checked by mutableStateOf(false)
}

@Composable
internal fun rememberRootStartupModeState(
    state: ChatState,
    accountKey: String,
    authGeneration: Int,
): RootStartupModeState = remember(state, accountKey, authGeneration) { RootStartupModeState() }

@Composable
internal fun MinimalStartupModeEffect(
    startupModeState: RootStartupModeState,
    state: ChatState,
    profiles: BotProfileStore,
    prefs: SharedPreferences,
    accountKey: String,
    minimal: Boolean,
    usageMode: UsageMode,
    navigation: MobileNavigation,
    initialPage: HomePage?,
    inboxState: RootResultAndInboxState,
    chooseRecentPrivate: () -> Unit,
    savePhoneEditor: () -> Unit,
) {
    val latestChooseRecentPrivate by rememberUpdatedState(chooseRecentPrivate)
    val latestSavePhoneEditor by rememberUpdatedState(savePhoneEditor)
    LaunchedEffect(
        state.restored,
        profiles.directoryVerified,
        usageMode,
        state.directory.hasResult,
        state.directory.error,
    ) {
        if (!startupModeState.checked && state.restored && profiles.directoryVerified) {
            val savedNewChat =
                prefs.getString("mo_current_editor:$accountKey", null) != null &&
                    state.current === state.composer
            if (minimal &&
                navigation.page == HomePage.Chat &&
                initialPage == null &&
                !savedNewChat &&
                !inboxState.hasColdStartPendingTarget
            ) {
                if (!state.directory.hasResult &&
                    state.directory.error == null &&
                    state.current === state.composer &&
                    !state.composer.hasComposerDraft
                ) {
                    return@LaunchedEffect
                }
                latestChooseRecentPrivate()
            }
            startupModeState.checked = true
        }
    }
    LaunchedEffect(
        state.logged,
        state.queueRestoreReady,
        startupModeState.checked,
        state.currentKey,
        state.composer.botProfile,
        state.composer.hasComposerDraft,
    ) {
        if (startupModeState.checked || state.composer.hasComposerDraft) latestSavePhoneEditor()
    }
}

@Composable
internal fun PhoneStartupHandoffEffect(
    dashboardAccount: DashboardAccount?,
    currentDashboardAccount: () -> DashboardAccount?,
    lastInteractionAt: () -> Long,
    state: ChatState,
    api: Api,
    accountKey: String,
    session: SessionState,
    profiles: BotProfileStore,
    startupProfiles: BotProfileCache?,
    sprint: SprintWorkspaceController,
    personalAccess: PersonalSessionAccess,
    taskAccess: TaskAccess,
    groups: HostedGroups,
    resultLock: AndroidPhoneLock,
    foreground: Lifecycle.State,
    canDisplayProfile: (String?) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    roomSlot: (SessionState) -> String?,
    saveReadingPositionNow: (SessionState) -> Unit,
) {
    val latestCurrentAccount by rememberUpdatedState(currentDashboardAccount)
    val latestLastInteractionAt by rememberUpdatedState(lastInteractionAt)
    val latestCanDisplayProfile by rememberUpdatedState(canDisplayProfile)
    val latestIsSessionDenied by rememberUpdatedState(isSessionDenied)
    val latestRoomSlot by rememberUpdatedState(roomSlot)
    val latestSaveReadingPositionNow by rememberUpdatedState(saveReadingPositionNow)
    val openedAtInteraction = remember(dashboardAccount) { latestLastInteractionAt() }
    LaunchedEffect(
        dashboardAccount,
        state.logged,
        state.queueRestoreReady,
        state.currentKey,
        state.current.botProfile,
        profiles.directoryVerified,
        profiles.directoryDenied,
        foreground,
    ) {
        val account = dashboardAccount ?: return@LaunchedEffect
        val handoff = account.startupHandoff ?: return@LaunchedEffect
        if (!state.logged ||
            latestCurrentAccount() !== account ||
            api.phone?.identity?.userId != handoff.home ||
            latestLastInteractionAt() != openedAtInteraction ||
            startupProfiles?.phonePreviewEpoch(handoff.bot) != handoff.previewEpoch ||
            foreground != Lifecycle.State.RESUMED ||
            !resultLock.unlocked()
        ) {
            account.startupHandoff = null
            return@LaunchedEffect
        }
        if (!state.queueRestoreReady || state.current !== session) return@LaunchedEffect
        if (state.current === state.composer &&
            state.current.botProfile == null &&
            !profiles.directoryDenied
        ) {
            return@LaunchedEffect
        }
        account.startupHandoff = null
        val (_, readingApplied) =
            applyPhoneStartupHandoff(
                handoff = handoff,
                accountKey = accountKey,
                current = state.current,
                isComposer = state.current === state.composer,
                canDisplay = { bot ->
                    bot != null &&
                        latestCanDisplayProfile(bot) &&
                        bot in
                        api.nativeGateway.knownDirectory
                            ?.profiles
                            .orEmpty() &&
                        !sprint.isDirectoryDenied(bot)
                },
                sessionDenied = { target ->
                    latestIsSessionDenied(target) ||
                        target.knownSessionKeys().any {
                            it in personalAccess.pending ||
                                taskAccess.sessionHidden(target.botProfile, it)
                        } ||
                        latestRoomSlot(target)?.let(groups::roomForDraft) != null
                },
            )
        if (readingApplied) latestSaveReadingPositionNow(state.current)
    }
}

@Composable
internal fun StartupTaskDestinationEffect(
    dashboardAccount: DashboardAccount?,
    currentDashboardAccount: () -> DashboardAccount?,
    startupModeChecked: Boolean,
    directoryVerified: Boolean,
    state: ChatState,
    taskAccess: TaskAccess,
    navigation: MobileNavigation,
    scheduleNavigation: ScheduleNavigation,
    inboxState: RootResultAndInboxState,
    isSessionDenied: (SessionState) -> Boolean,
    openWorkspaceSession: (
        id: String,
        profile: String?,
        sourceHint: String?,
        beforeOpen: (SessionState, DirectorySession?) -> Boolean,
    ) -> Boolean,
) {
    val latestCurrentAccount by rememberUpdatedState(currentDashboardAccount)
    val latestIsSessionDenied by rememberUpdatedState(isSessionDenied)
    val latestOpenWorkspaceSession by rememberUpdatedState(openWorkspaceSession)
    LaunchedEffect(dashboardAccount, startupModeChecked, directoryVerified) {
        val account = dashboardAccount ?: return@LaunchedEffect
        val destination = account.taskDestination ?: return@LaunchedEffect
        if (!startupModeChecked || !directoryVerified || latestCurrentAccount() !== account) {
            return@LaunchedEffect
        }
        account.taskDestination = null
        val profile = destination.owner.profile
        val sid = destination.sessionId
        val owner = taskAccess.owner(profile)
        if (owner == null ||
            owner.account != destination.owner.account ||
            !taskAccess.retains(owner, sid) ||
            navigation.workspace != null ||
            navigation.overlay != null ||
            !scheduleNavigation.canLeavePane() ||
            !scheduleNavigation.canLeaveWorkspace() ||
            inboxState.requestedResult != null ||
            inboxState.requestedPrompt != null ||
            inboxState.openResult != null
        ) {
            state.hint = "未打开原任务。请在动态中重新选择。"
            return@LaunchedEffect
        }
        val opened =
            latestOpenWorkspaceSession(
                sid,
                profile,
                if (destination.scheduled) "cron" else null,
            ) { target, entry ->
                taskAccess.retains(owner, sid) &&
                    target.botProfile == profile &&
                    !latestIsSessionDenied(target) &&
                    !target.previewUnavailable &&
                    entry?.allKnownKeys()?.none { taskAccess.sessionHidden(profile, it) } != false
            }
        if (!opened) state.hint = "无法核对原任务。请在动态中刷新。"
    }
}

@Stable
internal class RootForegroundHandoffCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val lifecycleState: () -> Lifecycle.State,
    private val dashboardAccount: () -> DashboardAccount?,
    private val state: ChatState,
    private val navigation: MobileNavigation,
    private val scheduleNavigation: ScheduleNavigation,
    private val parity: ParityRootState,
    private val wave2State: () -> Wave2WorkspaceController,
    private val drawer: DrawerState,
    private val inboxStateProvider: () -> RootResultAndInboxState,
    private val resultLock: AndroidPhoneLock,
    private val sessionState: () -> SessionState,
    private val workspaceState: () -> HermesWorkspace?,
    private val minimalState: () -> Boolean,
    private val uiAuthState: () -> Int,
    private val multiSelectDeleteModeState: () -> Boolean,
    private val currentFeedState: () -> List<MessageFeedRow>,
    private val handoffAccountReady: () -> Boolean,
    private val handoffPrivateChat: () -> Boolean,
    private val canShowHandoff: (String) -> Boolean,
    private val canChangeTab: () -> Boolean,
    private val hasPendingReview: () -> Boolean,
    private val saveReadingPositionNow: (SessionState) -> Unit,
    private val openBotDraft: (String, Int) -> Unit,
    private val leaveFork: () -> Unit,
    private val revealDestinationChat: () -> Unit,
) {
    var history by mutableStateOf<ForegroundHandoffItem?>(null)
        private set

    fun clearHistory() {
        history = null
    }

    fun navigate(
        subject: MobileGrantSubject,
        expectedSessionEpoch: Long,
        displayed: ForegroundHandoffItem? = null,
        openDraft: Boolean = false,
    ) {
        val account = dashboardAccount() ?: return
        if (!handoffAccountReady() ||
            lifecycleState() != Lifecycle.State.RESUMED ||
            !resultLock.unlocked() ||
            !canShowHandoff(subject.botProfile)
        ) {
            return
        }
        val item =
            readForegroundHandoff(
                context,
                account,
                subject.botProfile,
                parity.mobileGrantStore,
                parity.mobileCoordinator,
            )
        val workspace = workspaceState()
        val session = sessionState()
        val minimal = minimalState()
        val wave2 = wave2State()
        val inboxState = inboxStateProvider()
        val alreadyInChat = navigation.page == HomePage.Chat && workspace == null
        val destination =
            item?.destination(
                subject,
                expectedSessionEpoch,
                session.botProfile,
                handoffPrivateChat(),
                System.currentTimeMillis(),
                displayed,
            )
        if (destination == null) {
            Toast
                .makeText(
                    context,
                    "手机请求状态已变化，请查看当前的待处理列表",
                    Toast.LENGTH_SHORT,
                ).show()
            return
        }
        if (alreadyInChat &&
            destination == ForegroundHandoffDestination.CURRENT_CHAT &&
            drawer.currentValue == DrawerValue.Closed &&
            wave2.splitState.activePane == null
        ) {
            return
        }
        if (state.current !== session ||
            !canChangeTab() ||
            hasPendingReview() ||
            navigation.overlay != null ||
            parity.review != null ||
            parity.stopRequest != null ||
            parity.commandPaletteController.visible ||
            parity.errorRecoveryController.activeReport != null ||
            scheduleNavigation.sidePanelOpen ||
            multiSelectDeleteModeState() ||
            inboxState.requestedPrompt != null ||
            inboxState.requestedGroupAction != null ||
            inboxState.effectiveRequestedRooms(minimal) != null ||
            (workspace != null && !navigation.atRoot) ||
            navigation.page !in setOf(HomePage.Chat, HomePage.Messages, HomePage.History)
        ) {
            Toast
                .makeText(
                    context,
                    "请先完成当前操作，再到会话列表查看手机请求",
                    Toast.LENGTH_LONG,
                ).show()
            return
        }
        if (navigation.page == HomePage.Chat) saveReadingPositionNow(session)
        if (openDraft) {
            if (displayed != null &&
                workspace == null &&
                navigation.page == HomePage.History &&
                history?.subject?.matches(subject) == true &&
                history?.sessionEpoch == expectedSessionEpoch &&
                displayed.privateRows(currentFeedState()).isEmpty()
            ) {
                openBotDraft(subject.botProfile, uiAuthState())
            }
            return
        }
        leaveFork()
        wave2.closeSplit()
        scope.launch(start = CoroutineStart.UNDISPATCHED) { drawer.snapTo(DrawerValue.Closed) }
        when (destination) {
            ForegroundHandoffDestination.CURRENT_CHAT -> revealDestinationChat()
            ForegroundHandoffDestination.PRIVATE_HISTORY -> {
                history = item
                navigation.selectTab(HomeTab.Conversations, null)
                navigation.page = HomePage.History
            }
        }
    }

    fun open(
        subject: MobileGrantSubject,
        expectedSessionEpoch: Long,
    ) = navigate(subject, expectedSessionEpoch)
}

@Composable
internal fun rememberRootForegroundHandoffCoordinator(
    context: Context,
    scope: CoroutineScope,
    lifecycleState: () -> Lifecycle.State,
    dashboardAccount: DashboardAccount?,
    state: ChatState,
    navigation: MobileNavigation,
    scheduleNavigation: ScheduleNavigation,
    parity: ParityRootState,
    wave2: Wave2WorkspaceController,
    drawer: DrawerState,
    inboxState: RootResultAndInboxState,
    resultLock: AndroidPhoneLock,
    session: SessionState,
    workspace: HermesWorkspace?,
    minimal: Boolean,
    uiAuth: Int,
    multiSelectDeleteMode: Boolean,
    currentFeed: List<MessageFeedRow>,
    handoffAccountReady: () -> Boolean,
    handoffPrivateChat: () -> Boolean,
    canShowHandoff: (String) -> Boolean,
    canChangeTab: () -> Boolean,
    hasPendingReview: () -> Boolean,
    saveReadingPositionNow: (SessionState) -> Unit,
    openBotDraft: (String, Int) -> Unit,
    leaveFork: () -> Unit,
    revealDestinationChat: () -> Unit,
): RootForegroundHandoffCoordinator {
    val latestLifecycleState by rememberUpdatedState(lifecycleState)
    val latestDashboardAccount by rememberUpdatedState(dashboardAccount)
    val latestWave2 by rememberUpdatedState(wave2)
    val latestInboxState by rememberUpdatedState(inboxState)
    val latestSession by rememberUpdatedState(session)
    val latestWorkspace by rememberUpdatedState(workspace)
    val latestMinimal by rememberUpdatedState(minimal)
    val latestUiAuth by rememberUpdatedState(uiAuth)
    val latestMultiSelectDeleteMode by rememberUpdatedState(multiSelectDeleteMode)
    val latestCurrentFeed by rememberUpdatedState(currentFeed)
    val latestHandoffAccountReady by rememberUpdatedState(handoffAccountReady)
    val latestHandoffPrivateChat by rememberUpdatedState(handoffPrivateChat)
    val latestCanShowHandoff by rememberUpdatedState(canShowHandoff)
    val latestCanChangeTab by rememberUpdatedState(canChangeTab)
    val latestHasPendingReview by rememberUpdatedState(hasPendingReview)
    val latestSaveReadingPositionNow by rememberUpdatedState(saveReadingPositionNow)
    val latestOpenBotDraft by rememberUpdatedState(openBotDraft)
    val latestLeaveFork by rememberUpdatedState(leaveFork)
    val latestRevealDestinationChat by rememberUpdatedState(revealDestinationChat)
    val coordinator =
        remember(navigation, uiAuth, dashboardAccount) {
            RootForegroundHandoffCoordinator(
                context = context,
                scope = scope,
                lifecycleState = { latestLifecycleState() },
                dashboardAccount = { latestDashboardAccount },
                state = state,
                navigation = navigation,
                scheduleNavigation = scheduleNavigation,
                parity = parity,
                wave2State = { latestWave2 },
                drawer = drawer,
                inboxStateProvider = { latestInboxState },
                resultLock = resultLock,
                sessionState = { latestSession },
                workspaceState = { latestWorkspace },
                minimalState = { latestMinimal },
                uiAuthState = { latestUiAuth },
                multiSelectDeleteModeState = { latestMultiSelectDeleteMode },
                currentFeedState = { latestCurrentFeed },
                handoffAccountReady = { latestHandoffAccountReady() },
                handoffPrivateChat = { latestHandoffPrivateChat() },
                canShowHandoff = { latestCanShowHandoff(it) },
                canChangeTab = { latestCanChangeTab() },
                hasPendingReview = { latestHasPendingReview() },
                saveReadingPositionNow = { latestSaveReadingPositionNow(it) },
                openBotDraft = { target, auth -> latestOpenBotDraft(target, auth) },
                leaveFork = { latestLeaveFork() },
                revealDestinationChat = { latestRevealDestinationChat() },
            )
        }
    LaunchedEffect(navigation.page) {
        if (navigation.page != HomePage.History) coordinator.clearHistory()
    }
    return coordinator
}
