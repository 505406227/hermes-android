package app.hermes.android

import androidx.compose.runtime.Composable
import java.util.concurrent.atomic.AtomicBoolean

internal fun buildChatTurnReviewAction(
    target: ActiveChatSessionTarget,
    taskAccess: TaskAccess,
    onInspectInterrupted: (SessionState, LiveTurn, Boolean) -> Unit,
    onRetryHistory: (SessionState) -> Unit,
): (LiveTurn) -> Unit =
    { turn ->
        val session = target.session
        if (taskAccess.locate(session) != null &&
            session.live === turn &&
            !turn.finished
        ) {
            val native = turn.native
            if (native?.connection?.contract == NativeChatContract.SessionAuthority) {
                native.reviewStatus()
            } else if (session.observedPrompt(turn) != null) {
                onInspectInterrupted(session, turn, true)
            } else {
                onRetryHistory(session)
            }
        }
    }

internal fun performChatTurnTakeover(
    turn: LiveTurn,
    target: ActiveChatSessionTarget,
    state: ChatState,
    taskAccess: TaskAccess,
    sprint: SprintWorkspaceController,
    onObserveDirectorySession: (SessionState) -> Unit,
    onConnectNative: (SessionState, LiveTurn, () -> Boolean) -> Unit,
) {
    val session = target.session
    if (target.isCurrent() &&
        session.live === turn &&
        target.canChatNow(session.botProfile) &&
        !target.isDeniedNow() &&
        session.hasVerifiedWritableSource(
            state.directory,
            sprint.routinesSnapshots,
            sprint.archivedEntries.values.flatten(),
            state.knownForkLinks,
        )
    ) {
        if (session.observedPrompt(turn) != null) {
            onObserveDirectorySession(session)
            return
        }
        val route = taskAccess.routeEpoch
        val location = taskAccess.locate(session)
        val checkpoint = session.nativePending
        onConnectNative(session, turn) {
            location != null &&
                target.isCurrent() &&
                session.nativePending === checkpoint &&
                route == taskAccess.routeEpoch &&
                taskAccess.maySubmit(location) &&
                target.ownsTask(taskAccess, location, requireActionable = true) &&
                session.hasVerifiedWritableSource(
                    state.directory,
                    sprint.routinesSnapshots,
                    sprint.archivedEntries.values.flatten(),
                    state.knownForkLinks,
                )
        }
    } else {
        session.queueNotice = "当前无法接管。请先核对会话。"
    }
}

@Composable
internal fun buildChatTurnTakeoverAction(
    target: ActiveChatSessionTarget,
    state: ChatState,
    taskAccess: TaskAccess,
    sprint: SprintWorkspaceController,
    onObserveDirectorySession: (SessionState) -> Unit,
    onConnectNative: (SessionState, LiveTurn, () -> Boolean) -> Unit,
): ((LiveTurn) -> Unit)? =
    reviewedPromptTakeover(target.session, taskAccess) { turn ->
        performChatTurnTakeover(
            turn = turn,
            target = target,
            state = state,
            taskAccess = taskAccess,
            sprint = sprint,
            onObserveDirectorySession = onObserveDirectorySession,
            onConnectNative = onConnectNative,
        )
    }

internal fun buildVerifiedLiveReplyAction(
    target: ActiveChatSessionTarget,
    taskAccess: TaskAccess,
    libraryIndex: LibraryArtifactIndex,
    artifactReconciler: SessionArtifactReconciler,
): (LiveTurn, List<Part>) -> VerifiedLiveReply? =
    { liveTurn, parts ->
        val session = target.session
        val bot = session.botProfile
        val expectedOwner = bot?.let(libraryIndex::sourceOwner)
        if (expectedOwner == null) {
            null
        } else {
            artifactReconciler.buildVerifiedLiveReply(
                session = session,
                live = liveTurn,
                parts = parts,
                access = taskAccess,
                expectedOwner = expectedOwner,
            )
        }
    }

internal fun shouldRefreshAmbiguousCallId(
    target: ActiveChatSessionTarget,
    ambiguousRefreshed: AtomicBoolean,
    expectedHistory: String?,
    expectedEpoch: Long,
    expectedOwner: String?,
    currentOwner: String?,
): Boolean =
    ambiguousRefreshed.compareAndSet(false, true) &&
        target.isCurrent() &&
        !target.isDeniedNow() &&
        !target.crossesForkNow() &&
        target.session.historySessionId == expectedHistory &&
        target.session.historyEpoch == expectedEpoch &&
        currentOwner == expectedOwner

internal fun buildOnVerifyLiveReplyAction(
    target: ActiveChatSessionTarget,
    api: Api,
    taskAccess: TaskAccess,
    parity: ParityRootState,
    wave2: Wave2WorkspaceController,
    artifactReconciler: SessionArtifactReconciler,
    onRequestSessionHistory: (SessionState, Boolean) -> Unit,
): (LiveTurn, ChatMsg) -> Unit =
    { _, verifiedRow ->
        val session = target.session
        val bot = session.botProfile
        val sid =
            artifactReconciler.canonicalHistorySessionId(
                session,
                listOf(verifiedRow),
            )
        if (!bot.isNullOrBlank() &&
            !sid.isNullOrBlank() &&
            verifiedRow.serverId != null
        ) {
            val expectedHistory = session.historySessionId
            val expectedEpoch = session.historyEpoch
            val expectedOwner = wave2.libraryIndex.sourceOwner(bot)
            val ambiguousRefreshed = AtomicBoolean(false)
            wave2.indexSessionMessages(
                bot,
                sid,
                session.displayTitle,
                listOf(verifiedRow),
                parity.receiveVerifiedTools(
                    api,
                    taskAccess,
                    session,
                    wave2.libraryIndex,
                    live = true,
                ),
                onAmbiguousCallId = {
                    if (shouldRefreshAmbiguousCallId(
                            target = target,
                            ambiguousRefreshed = ambiguousRefreshed,
                            expectedHistory = expectedHistory,
                            expectedEpoch = expectedEpoch,
                            expectedOwner = expectedOwner,
                            currentOwner = wave2.libraryIndex.sourceOwner(bot),
                        )
                    ) {
                        onRequestSessionHistory(session, true)
                    }
                },
            )
        }
    }

@Composable
internal fun buildChatTurnActions(
    target: ActiveChatSessionTarget,
    state: ChatState,
    api: Api,
    taskAccess: TaskAccess,
    sprint: SprintWorkspaceController,
    parity: ParityRootState,
    wave2: Wave2WorkspaceController,
    artifactReconciler: SessionArtifactReconciler,
    runningInput: RunningInput,
    onRefreshUnavailableRoute: (() -> Unit)?,
    recoveryActions: (@Composable (() -> Unit) -> Unit)?,
    onSend: (String) -> Unit,
    onStop: (LiveTurn) -> Unit,
    onRetryLastIfActionable: (TaskLocation?, SessionState, RetryLastRequest) -> Unit,
    onInspectInterrupted: (SessionState, LiveTurn, Boolean) -> Unit,
    onRetryHistory: (SessionState) -> Unit,
    onObserveDirectorySession: (SessionState) -> Unit,
    onConnectNative: (SessionState, LiveTurn, () -> Boolean) -> Unit,
    onSettled: (LiveTurn) -> Unit,
    onTogglePart: (SubagentTimelineMessage, Int) -> Unit,
    onApproval: (LiveTurn, Part.Approval, String) -> Unit,
    onClarify: (LiveTurn, Part.Clarify, Boolean) -> Unit,
    onRequestSessionHistory: (SessionState, Boolean) -> Unit,
): ChatTurnActions {
    val session = target.session
    val location = taskAccess.locate(session)
    return ChatTurnActions(
        onSend = onSend,
        onStop = onStop,
        onRetry = {
            onRetryLastIfActionable(
                location,
                session,
                RetryLastRequest(RetryLastIntent.InspectOnly),
            )
        },
        onRetryAction = { request ->
            onRetryLastIfActionable(location, session, request)
        },
        onReviewRunning =
            buildChatTurnReviewAction(
                target = target,
                taskAccess = taskAccess,
                onInspectInterrupted = onInspectInterrupted,
                onRetryHistory = onRetryHistory,
            ),
        onTakeOver =
            buildChatTurnTakeoverAction(
                target = target,
                state = state,
                taskAccess = taskAccess,
                sprint = sprint,
                onObserveDirectorySession = onObserveDirectorySession,
                onConnectNative = onConnectNative,
            ),
        onRefreshUnavailableRoute = onRefreshUnavailableRoute,
        onSettled = onSettled,
        onTogglePart = onTogglePart,
        onApproval = onApproval,
        onClarify = onClarify,
        runningInput = runningInput,
        allowSessionApproval = target.isPrivateAuthority && session.hostedRoomKey == null,
        verifiedLiveReply =
            buildVerifiedLiveReplyAction(
                target = target,
                taskAccess = taskAccess,
                libraryIndex = wave2.libraryIndex,
                artifactReconciler = artifactReconciler,
            ),
        onVerifyLiveReply =
            buildOnVerifyLiveReplyAction(
                target = target,
                api = api,
                taskAccess = taskAccess,
                parity = parity,
                wave2 = wave2,
                artifactReconciler = artifactReconciler,
                onRequestSessionHistory = onRequestSessionHistory,
            ),
        recoveryActions = recoveryActions,
    )
}
