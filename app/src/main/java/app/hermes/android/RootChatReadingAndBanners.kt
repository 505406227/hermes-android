package app.hermes.android

import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext

internal class ChatReadingGate(
    val mayReadNow: () -> Boolean,
    val mayRead: Boolean,
    val readingAllowed: () -> Boolean,
)

internal fun evaluateChatMayReadNow(
    drawerLeavesChatVisible: Boolean,
    workspaceOpen: Boolean,
    page: HomePage,
    hasNavigationOverlay: Boolean,
    commandPaletteVisible: Boolean,
    hasParityReview: Boolean,
    hasParityStopRequest: Boolean,
    multiSelectDeleteMode: Boolean,
    sidePanelOpen: Boolean,
    hasRequestedRooms: Boolean,
    hasPendingReview: Boolean,
    referenceControlsVisible: Boolean,
    panelCoversChat: Boolean,
    drawerCurrentValue: DrawerValue,
    drawerTargetValue: DrawerValue,
    splitActive: Boolean,
    inGroupRoom: Boolean,
    showVerifiedHistory: Boolean,
    showSessionHistory: Boolean,
    sessionDenied: Boolean,
): Boolean =
    drawerLeavesChatVisible &&
        !workspaceOpen &&
        page == HomePage.Chat &&
        !hasNavigationOverlay &&
        !commandPaletteVisible &&
        !hasParityReview &&
        !hasParityStopRequest &&
        !multiSelectDeleteMode &&
        !sidePanelOpen &&
        !hasRequestedRooms &&
        !hasPendingReview &&
        !referenceControlsVisible &&
        !panelCoversChat &&
        drawerCurrentValue == DrawerValue.Closed &&
        drawerTargetValue == DrawerValue.Closed &&
        !splitActive &&
        (if (inGroupRoom) showSessionHistory else showVerifiedHistory) &&
        !sessionDenied

internal fun evaluateChatReadingAllowed(
    mayReadNow: Boolean,
    inGroupRoom: Boolean,
    logged: Boolean,
    authMatches: Boolean,
    canChatProfile: Boolean,
    canListProfile: Boolean,
    page: HomePage,
    isCurrentSession: Boolean,
): Boolean =
    mayReadNow &&
        !inGroupRoom &&
        logged &&
        authMatches &&
        canChatProfile &&
        canListProfile &&
        page == HomePage.Chat &&
        isCurrentSession

@Composable
internal fun rememberChatReadingGate(
    panelVisible: Boolean,
    navigation: MobileNavigation,
    parity: ParityRootState,
    multiSelectDeleteMode: Boolean,
    scheduleNavigation: ScheduleNavigation,
    inboxState: RootResultAndInboxState,
    minimal: Boolean,
    hasPendingReview: () -> Boolean,
    referenceControls: ConversationReferences,
    drawer: DrawerState,
    wave2: Wave2WorkspaceController,
    currentRoom: HostedGroupRoom?,
    showVerifiedHistory: Boolean,
    showSessionHistory: Boolean,
    state: ChatState,
    session: SessionState,
    uiAuth: Int,
    access: RootSessionAccessPolicy,
): ChatReadingGate {
    val currentDrawerLeaves by rememberUpdatedState(LocalDrawerLeavesChatVisible.current)
    val panelCoversChat by rememberUpdatedState(panelVisible)
    val currentMultiSelect by rememberUpdatedState(multiSelectDeleteMode)
    val currentMinimal by rememberUpdatedState(minimal)
    val currentPendingReview by rememberUpdatedState(hasPendingReview)
    val currentReferenceControls by rememberUpdatedState(referenceControls)
    val currentRoomSnapshot by rememberUpdatedState(currentRoom)
    val currentVerifiedHistory by rememberUpdatedState(showVerifiedHistory)
    val currentSessionHistory by rememberUpdatedState(showSessionHistory)
    val currentSession by rememberUpdatedState(session)
    val currentUiAuth by rememberUpdatedState(uiAuth)
    val currentAccess by rememberUpdatedState(access)

    fun mayReadNow(): Boolean =
        evaluateChatMayReadNow(
            drawerLeavesChatVisible = currentDrawerLeaves(),
            workspaceOpen = navigation.workspace != null,
            page = navigation.page,
            hasNavigationOverlay = navigation.overlay != null,
            commandPaletteVisible = parity.commandPaletteController.visible,
            hasParityReview = parity.review != null,
            hasParityStopRequest = parity.stopRequest != null,
            multiSelectDeleteMode = currentMultiSelect,
            sidePanelOpen = scheduleNavigation.sidePanelOpen,
            hasRequestedRooms = inboxState.effectiveRequestedRooms(currentMinimal) != null,
            hasPendingReview = currentPendingReview(),
            referenceControlsVisible = currentReferenceControls.visible,
            panelCoversChat = panelCoversChat,
            drawerCurrentValue = drawer.currentValue,
            drawerTargetValue = drawer.targetValue,
            splitActive = wave2.splitState.activePane != null,
            inGroupRoom = currentRoomSnapshot != null,
            showVerifiedHistory = currentVerifiedHistory,
            showSessionHistory = currentSessionHistory,
            sessionDenied = currentAccess.isSessionDenied(currentSession),
        )

    fun readingAllowed(): Boolean =
        evaluateChatReadingAllowed(
            mayReadNow = mayReadNow(),
            inGroupRoom = currentRoomSnapshot != null,
            logged = state.logged,
            authMatches = state.authGeneration == currentUiAuth,
            canChatProfile = currentAccess.canChat(currentSession.botProfile),
            canListProfile = currentAccess.canListSessions(currentSession.botProfile),
            page = navigation.page,
            isCurrentSession = state.current === currentSession,
        )

    val mayRead = mayReadNow()
    return ChatReadingGate(
        mayReadNow = ::mayReadNow,
        mayRead = mayRead,
        readingAllowed = ::readingAllowed,
    )
}

@Composable
internal fun BindChatConversationDisplayed(
    visible: Boolean,
    readingGate: ChatReadingGate,
    activity: MainActivity,
    api: Api,
    dashboardAccount: DashboardAccount?,
    accountKey: String,
    resultInbox: ResultInboxStore,
    resultAccess: RootResultAndInboxAccess,
    state: ChatState,
    session: SessionState,
    uiAuth: Int,
    currentRoom: HostedGroupRoom?,
    groups: HostedGroups,
    access: RootSessionAccessPolicy,
) {
    resultAccess.reads.AcknowledgeEntry(
        session,
        visible && readingGate.mayRead,
        state.authGeneration == uiAuth &&
            !access.isSessionDenied(session) &&
            if (currentRoom == null) {
                access.canListSessions(session.botProfile)
            } else {
                access.canDisplayProfile(currentRoom.profile) && groups.canReadRoom(currentRoom)
            },
        currentRoom?.let(groups::captureRoomRead),
    )
    ReadingPresence(
        activity,
        api.nativeGateway,
        dashboardAccount?.storage?.identity ?: accountKey,
        resultInbox,
        session,
        visible && readingGate.mayRead && readingGate.readingAllowed(),
        readingGate.readingAllowed,
    )
}

@Composable
internal fun ChatForegroundMobileBanners(
    api: Api,
    dashboardAccount: DashboardAccount?,
    activeChatProfile: String?,
    session: SessionState,
    currentRoom: HostedGroupRoom?,
    readingGate: ChatReadingGate,
    mobileActions: MobileActionChat?,
    mobileHandoffs: List<ForegroundHandoffItem>,
    feedController: RootMessageFeedController,
    resultCoordinator: RootResultAndInboxCoordinator,
    parity: ParityRootState,
    state: ChatState,
    navigation: MobileNavigation,
    inboxState: RootResultAndInboxState,
    handoffAccountReady: () -> Boolean,
    handoffPrivateChat: () -> Boolean,
    canShowHandoff: (String) -> Boolean,
    canChat: (String?) -> Boolean,
    recoverHandoff: (ForegroundHandoffItem, ForegroundHandoffRetry, () -> Boolean) -> HandoffRecovery,
) {
    val ctx = LocalContext.current
    val liveBannerRegRevision by MobileRegistration.revision.collectAsState()
    val liveBannerSubject =
        remember(ctx, api.origin, dashboardAccount, activeChatProfile, liveBannerRegRevision) {
            resolveActiveMobileGrantSubject(ctx, api, dashboardAccount, activeChatProfile)
        }
    val liveBannerEntries by parity.mobileCoordinator.ledgerFlow.collectAsState()
    val liveExecutionBannerActive =
        liveBannerSubject != null &&
            liveBannerEntries.any {
                it.subject.matches(liveBannerSubject) && !it.status.terminal
            }
    mobileActions?.Banner(
        session = session,
        visible = readingGate.mayRead && currentRoom == null,
        suppressBanner = liveExecutionBannerActive,
    )
    ForegroundMobileGrantReceiver(
        account = dashboardAccount,
        profile = activeChatProfile,
        inPrivateChatForeground =
            readingGate.mayRead &&
                handoffPrivateChat() &&
                state.queueRestoreReady &&
                !inboxState.showResults &&
                inboxState.openResult == null &&
                canChat(activeChatProfile),
        hasExplicitActionChatSession = mobileActions?.current != null,
        activeSessionId = session.sessionId,
        receiptNotice = { account, bot, reviewScope ->
            val label = feedController.botFilterOptions.firstOrNull { it.profile == bot }?.label ?: bot
            val sid = session.historySessionId
            val accessRevision = session.accessRevision
            key(session, sid, accessRevision) {
                MobileChatReceiptBanner(
                    account,
                    bot,
                    label,
                    parity.mobileGrantStore,
                    resultCoordinator.resultLock,
                    liveBannerEntries,
                    reviewScope = reviewScope,
                    visible = {
                        navigation.workspace == null &&
                            sid == session.historySessionId &&
                            accessRevision == session.accessRevision &&
                            readingGate.mayReadNow() &&
                            handoffAccountReady() &&
                            handoffPrivateChat() &&
                            canShowHandoff(bot) &&
                            session.botProfile == bot &&
                            !inboxState.showResults &&
                            inboxState.openResult == null &&
                            mobileActions?.current == null &&
                            !liveExecutionBannerActive
                    },
                    notice = { state.hint = it },
                )
            }
        },
        pendingNotice = { subject, failure ->
            mobileHandoffs.firstOrNull { it.subject.matches(subject) }?.let { item ->
                ForegroundHandoffBanner(
                    item,
                    item.botLabel(feedController.botFilterOptions),
                    recovery = failure?.let { recoverHandoff(item, it, readingGate.mayReadNow) },
                )
            }
        },
    )
}

internal fun resolveActiveChatSessionKeys(
    mayRead: Boolean,
    showVerifiedHistory: Boolean,
    currentRoom: HostedGroupRoom?,
    session: SessionState,
    directoryRouter: DirectorySessionRouter,
    currentForkParentMap: () -> Map<String, Set<String>>,
): Set<String> {
    if (!mayRead || !showVerifiedHistory || currentRoom != null) return emptySet()
    val id = session.historySessionId?.let { profileSessionKey(session.botProfile, it) }
    val index = directoryRouter.identityIndex()
    if (index.crossesForkBoundary(session)) return emptySet()
    return index.findDirectoryEntry(session)?.let {
        index.normalizedForRouting(it).routingKeys(
            index.forkChildKeys,
            currentForkParentMap(),
        )
    } ?: setOfNotNull(id)
}
