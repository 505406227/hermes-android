package app.hermes.android

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.CoroutineScope

@Stable
internal interface ChatReadingRestorePort {
    val api: Api
    val accountKey: String
    val dashboardAccount: DashboardAccount?
    val state: ChatState
    val scope: CoroutineScope
    val profiles: BotProfileStore
    val access: RootSessionAccessPolicy
    val sprint: SprintWorkspaceController
    val taskAccess: TaskAccess
    val groups: HostedGroups
    val markers: MessageReadState
    val resultInbox: ResultInboxStore
    val accountLibrary: AccountLibrary
    val localSearch: LocalSessionSearch
    val historyLoader: SessionHistoryLoader
    val directoryRouter: DirectorySessionRouter
    val analyticsClient: AnalyticsAndPreviewClient

    fun onUnauthorized(authGeneration: Int)
}

@Stable
internal class RootReadingSession(
    val transcriptAvailable: Boolean,
    val timelineReading: TimelineReading,
    val linkPreviews: SessionLinkPreviews?,
    val transcriptTools: TranscriptToolController,
)

@Stable
internal class ChatReadingSurfaceState(
    val readingGate: ChatReadingGate,
    val mayRead: Boolean,
    val sharing: TranscriptSharing?,
    val sessionKeys: Set<String>,
    val sessionAccess: ChatSessionAccess,
    val historyPaging: ChatHistoryPaging,
)

@Composable
internal fun rememberRootReadingSession(
    port: ChatReadingRestorePort,
    session: SessionState,
    currentRoom: HostedGroupRoom?,
    currentRoomSlot: String?,
    visibility: SessionHistoryVisibility,
    resources: () -> Resources,
): RootReadingSession {
    val transcriptAvailable =
        resolveTranscriptAvailable(
            currentRoom = currentRoom,
            showVerifiedHistory = visibility.showVerifiedHistory,
            showSessionHistory = visibility.showSessionHistory,
            canDisplayProfile = port.access::canDisplayProfile,
        )
    val timelineReading =
        rememberTimelineReading(
            api = port.api,
            accountKey = port.accountKey,
            state = port.state,
            sprint = port.sprint,
            taskAccess = port.taskAccess,
            access = port.access,
            historyLoader = port.historyLoader,
            session = session,
            showVerifiedHistory = visibility.showVerifiedHistory,
            onUnauthorized = port::onUnauthorized,
            resources = resources,
        )
    val linkPreviews =
        rememberSessionLinkPreviews(
            api = port.api,
            analytics = port.analyticsClient,
            scope = port.scope,
            timelineReading = timelineReading,
            showVerifiedHistory = visibility.showVerifiedHistory,
            session = session,
            taskAccess = port.taskAccess,
            state = port.state,
            onUnauthorized = port::onUnauthorized,
        )
    val transcriptTools =
        rememberRootTranscriptToolController(
            state = port.state,
            groups = port.groups,
            access = port.access,
            historyLoader = port.historyLoader,
            session = session,
            currentRoom = currentRoom,
            currentRoomSlot = currentRoomSlot,
            transcriptAvailable = transcriptAvailable,
        )
    return remember(transcriptAvailable, timelineReading, linkPreviews, transcriptTools) {
        RootReadingSession(
            transcriptAvailable = transcriptAvailable,
            timelineReading = timelineReading,
            linkPreviews = linkPreviews,
            transcriptTools = transcriptTools,
        )
    }
}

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
internal fun ColumnScope.ChatReadingAndBannersHost(
    target: ActiveChatSessionTarget,
    port: ChatReadingRestorePort,
    readingSession: RootReadingSession,
    activity: MainActivity,
    chatHeight: Dp,
    mixedForkHistory: Boolean,
    panelVisible: Boolean,
    homeNav: RootHomeNavigationOwner,
    wave2: Wave2WorkspaceController,
    referenceControls: ConversationReferences,
    mobileActions: MobileActionChat?,
    handoffHost: RootForegroundHandoffHost,
    feedController: RootMessageFeedController,
    resultAccess: RootResultAndInboxAccess,
    resultCoordinator: RootResultAndInboxCoordinator,
    displayChoice: TranscriptDisplayChoice?,
    hasPendingReview: () -> Boolean,
    onRetryHistory: (SessionState) -> Unit,
    pendingGroupBanner: @Composable () -> Unit,
    directoryOwner: SessionDirectoryObservationOwner,
    personalAccess: PersonalSessionAccess,
    persistence: WorkspacePersistenceCoordinator,
    localSnapshot: (SessionState) -> UnreadSnapshot,
    content: @Composable ColumnScope.(ChatReadingSurfaceState) -> Unit,
) {
    val session = target.session
    val currentRoom = target.room
    val navigation = homeNav.navigation
    val scheduleNavigation = homeNav.scheduleNavigation
    val drawer = homeNav.drawer
    val parity = homeNav.parity
    val searchState = homeNav.searchState
    val inboxState = homeNav.inboxState
    val weighted = Modifier.weight(1f)
    MinimalPendingGroupBanner(target.minimal, chatHeight, session.live != null, pendingGroupBanner)
    SessionDeliveryHost(
        session = session,
        room = currentRoom,
        isDenied = target.isPrivateSessionDeniedForDelivery(),
        deniedContent = {
            Column(weighted.fillMaxWidth(), verticalArrangement = Arrangement.Center) {
                RootConversationRecheckHost(
                    current = session,
                    state = port.state,
                    api = port.api,
                    profiles = port.profiles,
                    accountKey = port.accountKey,
                    sprint = port.sprint,
                    personalAccess = personalAccess,
                    persistence = persistence,
                    directoryOwner = directoryOwner,
                    canListSessions = port.access::canListSessions,
                    onUnauthorized = port::onUnauthorized,
                    onOpenTarget = { rechecked ->
                        homeNav.sessionNavigation.openLocalEntry(
                            ConversationReads.Entry(rechecked, localSnapshot(rechecked)),
                        )
                    },
                )
            }
        },
    ) {
        val currentDrawerLeaves by rememberUpdatedState(LocalDrawerLeavesChatVisible.current)
        val panelCoversChat by rememberUpdatedState(panelVisible)
        val currentMultiSelect by rememberUpdatedState(navigation.settingsOrigin?.selecting == true)
        val currentPendingReview by rememberUpdatedState(hasPendingReview)
        val currentReferenceControls by rememberUpdatedState(referenceControls)
        val lockedTarget = target
        val currentTarget by rememberUpdatedState(target)

        fun matchesLockedTarget(active: ActiveChatSessionTarget): Boolean =
            active.session === lockedTarget.session &&
                active.capturedAuth == lockedTarget.capturedAuth &&
                active.room?.key == lockedTarget.room?.key &&
                active.roomSlot == lockedTarget.roomSlot &&
                active.profile == lockedTarget.profile &&
                active.sessionBotProfile == lockedTarget.sessionBotProfile &&
                active.composerSlot == lockedTarget.composerSlot &&
                active.accessRevision == lockedTarget.accessRevision &&
                lockedTarget.isLockedTargetCurrent(port.groups)

        fun mayReadNow(): Boolean {
            val active = currentTarget
            if (!matchesLockedTarget(active)) return false
            return evaluateChatMayReadNow(
                drawerLeavesChatVisible = currentDrawerLeaves(),
                workspaceOpen = navigation.workspace != null,
                page = navigation.page,
                hasNavigationOverlay = navigation.overlay != null,
                commandPaletteVisible = parity.commandPaletteController.visible,
                hasParityReview = parity.review != null,
                hasParityStopRequest = parity.stopRequest != null,
                multiSelectDeleteMode = currentMultiSelect,
                sidePanelOpen = scheduleNavigation.sidePanelOpen,
                hasRequestedRooms = inboxState.effectiveRequestedRooms(active.minimal) != null,
                hasPendingReview = currentPendingReview(),
                referenceControlsVisible = currentReferenceControls.visible,
                panelCoversChat = panelCoversChat,
                drawerCurrentValue = drawer.currentValue,
                drawerTargetValue = drawer.targetValue,
                splitActive = wave2.splitState.activePane != null,
                inGroupRoom = active.room != null,
                showVerifiedHistory = active.showVerifiedHistory,
                showSessionHistory = active.showSessionHistory,
                sessionDenied = active.isDeniedNow(),
            )
        }

        fun readingAllowed(): Boolean {
            val active = currentTarget
            if (!matchesLockedTarget(active)) return false
            return evaluateChatReadingAllowed(
                mayReadNow = mayReadNow(),
                inGroupRoom = active.room != null,
                logged = active.isAuthCurrent(),
                authMatches = active.isAuthCurrent(),
                canChatProfile = active.canChatNow(lockedTarget.sessionBotProfile),
                canListProfile = active.canListSessionsNow(lockedTarget.sessionBotProfile),
                page = navigation.page,
                isCurrentSession = active.isCurrent(),
            )
        }

        val mayRead = mayReadNow()
        val readingGate =
            ChatReadingGate(
                mayReadNow = ::mayReadNow,
                mayRead = mayRead,
                readingAllowed = ::readingAllowed,
            )
        val activeChatProfile = target.profile
        val ctx = LocalContext.current
        val liveBannerRegRevision by MobileRegistration.revision.collectAsState()
        val liveBannerSubject =
            remember(ctx, port.api.origin, port.dashboardAccount, activeChatProfile, liveBannerRegRevision) {
                resolveActiveMobileGrantSubject(ctx, port.api, port.dashboardAccount, activeChatProfile)
            }
        val liveBannerEntries by parity.mobileCoordinator.ledgerFlow.collectAsState()
        val liveExecutionBannerActive =
            liveBannerSubject != null &&
                liveBannerEntries.any {
                    it.subject.matches(liveBannerSubject) && !it.status.terminal
                }
        mobileActions?.Banner(
            session = session,
            visible = mayRead && currentRoom == null,
            suppressBanner = liveExecutionBannerActive,
        )
        ForegroundMobileGrantReceiver(
            account = port.dashboardAccount,
            profile = activeChatProfile,
            inPrivateChatForeground =
                mayRead &&
                    handoffHost.privateChat() &&
                    port.state.queueRestoreReady &&
                    !inboxState.showResults &&
                    inboxState.openResult == null &&
                    target.canChatNow(activeChatProfile),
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
                                handoffHost.accountReady() &&
                                handoffHost.privateChat() &&
                                handoffHost.canShow(bot) &&
                                session.botProfile == bot &&
                                !inboxState.showResults &&
                                inboxState.openResult == null &&
                                mobileActions?.current == null &&
                                !liveExecutionBannerActive
                        },
                        notice = { port.state.hint = it },
                    )
                }
            },
            pendingNotice = { subject, failure ->
                handoffHost.mobileHandoffs.firstOrNull { it.subject.matches(subject) }?.let { item ->
                    ForegroundHandoffBanner(
                        item,
                        item.botLabel(feedController.botFilterOptions),
                        recovery = failure?.let { handoffHost.recover(item, it, readingGate.mayReadNow) },
                    )
                }
            },
        )
        val onConversationDisplayed: @Composable (Boolean) -> Unit = { visible ->
            resultAccess.reads.AcknowledgeEntry(
                session,
                visible && readingGate.mayRead,
                target.isAuthCurrent() &&
                    !target.isDeniedNow() &&
                    if (currentRoom == null) {
                        target.canListSessionsNow(session.botProfile)
                    } else {
                        target.canReadRoomNow(port.groups, currentRoom)
                    },
                currentRoom?.let(port.groups::captureRoomRead),
            )
            ReadingPresence(
                activity,
                port.api.nativeGateway,
                port.dashboardAccount?.storage?.identity ?: port.accountKey,
                port.resultInbox,
                session,
                visible && readingGate.mayRead && readingGate.readingAllowed(),
                readingGate.readingAllowed,
            )
        }
        val sharing =
            buildTranscriptSharing(
                target = target,
                port = port,
                transcriptAvailable = readingSession.transcriptAvailable,
                mayRead = mayRead,
                transcriptTools = readingSession.transcriptTools,
            )
        val sessionKeys =
            resolveActiveChatSessionKeys(
                target = target,
                mayRead = mayRead,
                directoryRouter = port.directoryRouter,
            )
        ObserveTimelineProgressiveLoad(
            timelineReading = readingSession.timelineReading,
            historySessionId = session.historySessionId,
            mayRead = mayRead,
            currentRoom = currentRoom,
        )
        ParityChatInlineBanners(
            parity = parity,
            api = port.api,
            dashboardAccount = port.dashboardAccount,
            activeProfile = target.profile ?: port.profiles.directory?.defaultProfile,
            session = session,
            commandCenterSnapshot = resultAccess.taskSnapshot,
            onRequestStop = { item -> parity.chooseStop(session, item.source.location, item) },
            minimal = target.minimal,
            onJumpToCommandCenterItem = { item ->
                item.source.result?.let(resultCoordinator::showResultDetails)
                    ?: resultCoordinator.reviewTask(item)
            },
        )
        ObserveHistoryErrorRecovery(
            historyError = session.historyError,
            session = session,
            parity = parity,
            taskAccess = port.taskAccess,
            api = port.api,
            accountKey = port.accountKey,
        )
        val sessionAccess =
            buildChatSessionAccess(
                target = target,
                hint = port.state.hint,
                mixedForkHistory = mixedForkHistory,
                directoryVerified = port.profiles.directoryVerified,
                defaultProfile = port.profiles.directory?.defaultProfile,
                groups = port.groups,
                onDeviceEngine = port.api.phone != null,
                availableHeight = chatHeight,
            )
        val historyPaging =
            buildChatHistoryPaging(
                target = target,
                port = port,
                searchState = searchState,
                inboxState = inboxState,
                mayRead = mayRead,
                navigation = navigation,
                sessionKeys = sessionKeys,
                resultEntries = resultAccess.resultEntries,
                displayChoice = displayChoice,
                onRetryHistory = onRetryHistory,
                onConversationDisplayed = onConversationDisplayed,
            )
        val surfaceState =
            ChatReadingSurfaceState(
                readingGate = readingGate,
                mayRead = mayRead,
                sharing = sharing,
                sessionKeys = sessionKeys,
                sessionAccess = sessionAccess,
                historyPaging = historyPaging,
            )
        with(this@ChatReadingAndBannersHost) { content(surfaceState) }
    }
}

@Composable
internal fun ObserveTimelineProgressiveLoad(
    timelineReading: TimelineReading,
    historySessionId: String?,
    mayRead: Boolean,
    currentRoom: HostedGroupRoom?,
) {
    LaunchedEffect(timelineReading, historySessionId, mayRead, currentRoom) {
        if (mayRead && currentRoom == null && !historySessionId.isNullOrBlank()) {
            timelineReading.loadAllProgressively()
        }
    }
}

@Composable
internal fun ObserveHistoryErrorRecovery(
    historyError: String?,
    session: SessionState,
    parity: ParityRootState,
    taskAccess: TaskAccess,
    api: Api,
    accountKey: String,
) {
    LaunchedEffect(historyError, session.key) {
        val errText = historyError?.takeIf(String::isNotBlank) ?: return@LaunchedEffect
        parity.errorRecoveryController.recoveries.record(
            taskAccess,
            session,
            ErrorSignal(
                rawMessage = errText,
                partialState = ErrorPartialExecutionState(draftPreserved = false),
                serverOrigin = api.origin.toString().trimEnd('/'),
                accountId = accountKey,
                botProfile = session.botProfile,
                sessionId = session.sessionId ?: session.key,
            ),
            RecoveryKind.History,
        )
    }
}

internal fun resolveActiveChatSessionKeys(
    target: ActiveChatSessionTarget,
    mayRead: Boolean,
    directoryRouter: DirectorySessionRouter,
): Set<String> {
    if (!mayRead || !target.showVerifiedHistory || target.room != null) return emptySet()
    val session = target.session
    val id = session.historySessionId?.let { profileSessionKey(session.botProfile, it) }
    val index = directoryRouter.identityIndex()
    if (index.crossesForkBoundary(session)) return emptySet()
    return index.findDirectoryEntry(session)?.let {
        index.normalizedForRouting(it).routingKeys(
            index.forkChildKeys,
            target.currentForkParentMap(),
        )
    } ?: setOfNotNull(id)
}
