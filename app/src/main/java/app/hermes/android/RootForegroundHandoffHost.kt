package app.hermes.android

import android.content.Context
import android.widget.Toast
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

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

internal fun isHandoffAccountReady(
    dashboardAccount: DashboardAccount?,
    api: Api,
    currentDashboardAccount: DashboardAccount?,
    authGeneration: Int,
    uiAuth: Int,
    queueRestoreReady: Boolean,
    taskAccessActive: Boolean,
    directoryVerified: Boolean,
    directoryDenied: Boolean,
): Boolean =
    dashboardAccount != null &&
        dashboardAccount.api === api &&
        currentDashboardAccount === dashboardAccount &&
        authGeneration == uiAuth &&
        queueRestoreReady &&
        taskAccessActive &&
        directoryVerified &&
        !directoryDenied

internal fun canHostHandoffPrivateChat(
    state: ChatState,
    session: SessionState,
    navigation: MobileNavigation,
    currentRoom: HostedGroupRoom?,
    canEditTarget: (SessionState) -> Boolean,
): Boolean {
    val currentComposer =
        session === state.composer &&
            navigation.page == HomePage.Chat &&
            navigation.workspace == null
    return state.current === session &&
        currentRoom == null &&
        session.canHostForegroundHandoff(currentComposer) &&
        canEditTarget(session)
}

internal fun guardHandoffRecovery(
    item: ForegroundHandoffItem,
    failure: ForegroundHandoffRetry,
    onReviewReceipt: () -> Unit,
    visible: () -> Boolean,
    hasDashboardAccount: () -> Boolean,
    handoffAccountReady: () -> Boolean,
    lifecycleResumed: () -> Boolean,
    resultUnlocked: () -> Boolean,
    hasMobileActionChat: () -> Boolean,
    currentSessionProfile: () -> String?,
    handoffPrivateChat: () -> Boolean,
    canShowHandoff: (String) -> Boolean,
    readLatestItem: (String) -> ForegroundHandoffItem?,
): HandoffRecovery {
    val profile = item.subject.botProfile
    return failure.recovery(onReviewReceipt).guarded {
        hasDashboardAccount() &&
            visible() &&
            handoffAccountReady() &&
            lifecycleResumed() &&
            resultUnlocked() &&
            !hasMobileActionChat() &&
            currentSessionProfile() == profile &&
            handoffPrivateChat() &&
            canShowHandoff(profile) &&
            item == readLatestItem(profile)
    }
}

@Stable
internal class RootForegroundHandoffHost(
    val mobileHandoffs: List<ForegroundHandoffItem>,
    val coordinator: RootForegroundHandoffCoordinator,
    private val accountReadyAction: () -> Boolean,
    private val canShowAction: (String) -> Boolean,
    private val privateChatAction: () -> Boolean,
    private val recoverAction: (ForegroundHandoffItem, ForegroundHandoffRetry, () -> Boolean) -> HandoffRecovery,
    val mobileActions: MobileActionChat?,
) {
    fun accountReady(): Boolean = accountReadyAction()

    fun canShow(profile: String): Boolean = canShowAction(profile)

    fun privateChat(): Boolean = privateChatAction()

    fun recover(
        item: ForegroundHandoffItem,
        failure: ForegroundHandoffRetry,
        visible: () -> Boolean,
    ): HandoffRecovery = recoverAction(item, failure, visible)
}

@Composable
internal fun rememberRootForegroundHandoffHost(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    activity: MainActivity,
    activeTarget: ActiveChatSessionTarget,
    homeNav: RootHomeNavigationOwner,
    feedController: RootMessageFeedController,
    resultLock: AndroidPhoneLock,
    mobileActions: MobileActionChat?,
    hasPendingReview: () -> Boolean,
): RootForegroundHandoffHost {
    val session = activeTarget.session
    val currentRoom = activeTarget.room
    val scope = identity.scope
    val dashboardAccount = identity.dashboardAccount
    val api = identity.api
    val state = identity.state
    val minimal = identity.minimal
    val profiles = workspace.profiles
    val taskAccess = workspace.taskAccess
    val wave2 = workspace.wave2
    val access = workspace.access
    val navigation = homeNav.navigation
    val scheduleNavigation = homeNav.scheduleNavigation
    val parity = homeNav.parity
    val drawer = homeNav.drawer
    val inboxState = homeNav.inboxState
    val sessionNavigation = homeNav.sessionNavigation
    val context = LocalContext.current
    val foreground by activity.lifecycle.currentStateFlow.collectAsState()
    val uiAuth = state.authGeneration
    val verifiedRoutes = access.verifiedRoutes
    val latestDashboardAccount by rememberUpdatedState(dashboardAccount)
    val latestApi by rememberUpdatedState(api)
    val latestProfiles by rememberUpdatedState(profiles)
    val latestTaskAccess by rememberUpdatedState(taskAccess)
    val latestAccess by rememberUpdatedState(access)
    val latestSession by rememberUpdatedState(session)
    val latestCurrentRoom by rememberUpdatedState(currentRoom)
    val latestMobileActions by rememberUpdatedState(mobileActions)
    val latestSessionNavigation by rememberUpdatedState(sessionNavigation)
    val latestWave2 by rememberUpdatedState(wave2)
    val latestInboxState by rememberUpdatedState(inboxState)
    val latestHomeNav by rememberUpdatedState(homeNav)
    val latestMinimal by rememberUpdatedState(minimal)
    val latestUiAuth by rememberUpdatedState(uiAuth)
    val latestFeedController by rememberUpdatedState(feedController)
    val latestHasPendingReview by rememberUpdatedState(hasPendingReview)

    fun handoffAccountReady(): Boolean =
        isHandoffAccountReady(
            dashboardAccount = latestDashboardAccount,
            api = latestApi,
            currentDashboardAccount = activity.dashboard.account,
            authGeneration = state.authGeneration,
            uiAuth = latestUiAuth,
            queueRestoreReady = state.queueRestoreReady,
            taskAccessActive = latestTaskAccess.active,
            directoryVerified = latestProfiles.directoryVerified,
            directoryDenied = latestProfiles.directoryDenied,
        )

    fun canShowHandoff(profile: String): Boolean =
        latestAccess.canChat(profile) &&
            latestAccess.canListSessions(profile) &&
            latestTaskAccess.owner(profile) != null

    fun handoffPrivateChat(): Boolean =
        canHostHandoffPrivateChat(
            state = state,
            session = latestSession,
            navigation = navigation,
            currentRoom = latestCurrentRoom,
            canEditTarget = latestAccess::canEditTarget,
        )

    fun recoverHandoff(
        item: ForegroundHandoffItem,
        failure: ForegroundHandoffRetry,
        visible: () -> Boolean,
    ): HandoffRecovery {
        val profile = item.subject.botProfile
        return guardHandoffRecovery(
            item = item,
            failure = failure,
            onReviewReceipt = {
                latestTaskAccess.owner(profile)?.let { owner ->
                    parity.openForBot(
                        ParityRoute.MobileGrants,
                        owner,
                        RouteFocus.MobileReceipt(item.subject, item.sessionEpoch),
                    )
                }
            },
            visible = visible,
            hasDashboardAccount = { latestDashboardAccount != null },
            handoffAccountReady = ::handoffAccountReady,
            lifecycleResumed = { activity.lifecycle.currentState == Lifecycle.State.RESUMED },
            resultUnlocked = resultLock::unlocked,
            hasMobileActionChat = { latestMobileActions?.current != null },
            currentSessionProfile = { latestSession.botProfile },
            handoffPrivateChat = ::handoffPrivateChat,
            canShowHandoff = ::canShowHandoff,
            readLatestItem = { targetProfile ->
                val account = latestDashboardAccount ?: return@guardHandoffRecovery null
                readForegroundHandoff(
                    context,
                    account,
                    targetProfile,
                    parity.mobileGrantStore,
                    parity.mobileCoordinator,
                )
            },
        )
    }

    val mobileHandoffs =
        rememberForegroundHandoffs(
            dashboardAccount,
            if (foreground == Lifecycle.State.RESUMED && handoffAccountReady()) verifiedRoutes else emptyList(),
            ::canShowHandoff,
            parity.mobileGrantStore,
            parity.mobileCoordinator,
            resultLock,
        )
    val coordinator =
        remember(navigation, uiAuth, dashboardAccount) {
            val capturedUiAuth = uiAuth
            val capturedAccount = dashboardAccount
            RootForegroundHandoffCoordinator(
                context = context,
                scope = scope,
                lifecycleState = { activity.lifecycle.currentState },
                dashboardAccount = { capturedAccount },
                state = state,
                navigation = navigation,
                scheduleNavigation = scheduleNavigation,
                parity = parity,
                wave2State = { latestWave2 },
                drawer = drawer,
                inboxStateProvider = { latestInboxState },
                resultLock = resultLock,
                sessionState = { latestSession },
                workspaceState = { navigation.workspace },
                minimalState = { latestMinimal },
                uiAuthState = { capturedUiAuth },
                multiSelectDeleteModeState = { navigation.settingsOrigin?.selecting == true },
                currentFeedState = { latestFeedController.feed },
                handoffAccountReady = {
                    state.authGeneration == capturedUiAuth &&
                        latestDashboardAccount === capturedAccount &&
                        handoffAccountReady()
                },
                handoffPrivateChat = ::handoffPrivateChat,
                canShowHandoff = ::canShowHandoff,
                canChangeTab = { latestHomeNav.canChangeTab() },
                hasPendingReview = { latestHasPendingReview() },
                saveReadingPositionNow = { latestAccess.saveReadingPositionNow(it) },
                openBotDraft = { target, auth ->
                    if (state.authGeneration == capturedUiAuth && auth == capturedUiAuth) {
                        latestSessionNavigation.openBotDraft(target, auth)
                    }
                },
                leaveFork = { latestHomeNav.leaveFork() },
                revealDestinationChat = { latestHomeNav.revealDestinationChat() },
            )
        }
    LaunchedEffect(navigation.page) {
        if (navigation.page != HomePage.History) coordinator.clearHistory()
    }

    BindMobileHandoffNotifications(
        activity,
        dashboardAccount,
        state,
        inboxState.noticeOpenings,
        ready = { profiles.directoryVerified && !profiles.directoryDenied && state.queueRestoreReady },
        onOpen = coordinator::open,
    )

    return RootForegroundHandoffHost(
        mobileHandoffs = mobileHandoffs,
        coordinator = coordinator,
        accountReadyAction = ::handoffAccountReady,
        canShowAction = ::canShowHandoff,
        privateChatAction = ::handoffPrivateChat,
        recoverAction = ::recoverHandoff,
        mobileActions = mobileActions,
    )
}
