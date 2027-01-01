package app.hermes.android

import androidx.compose.runtime.Composable
import java.util.concurrent.atomic.AtomicBoolean

internal fun buildChatTurnReviewAction(
    session: SessionState,
    taskAccess: TaskAccess,
    onInspectInterrupted: (SessionState, LiveTurn, Boolean) -> Unit,
    onRetryHistory: (SessionState) -> Unit,
): (LiveTurn) -> Unit =
    { turn ->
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
    session: SessionState,
    state: ChatState,
    taskAccess: TaskAccess,
    sprint: SprintWorkspaceController,
    canChat: (String?) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    onObserveDirectorySession: (SessionState) -> Unit,
    onConnectNative: (SessionState, LiveTurn, () -> Boolean) -> Unit,
) {
    if (state.current === session &&
        session.live === turn &&
        canChat(session.botProfile) &&
        !isSessionDenied(session) &&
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
        val target = taskAccess.locate(session)
        val checkpoint = session.nativePending
        onConnectNative(session, turn) {
            target != null &&
                state.current === session &&
                session.nativePending === checkpoint &&
                route == taskAccess.routeEpoch &&
                taskAccess.maySubmit(target) &&
                taskAccess.actionable(target) === session &&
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
    session: SessionState,
    state: ChatState,
    taskAccess: TaskAccess,
    sprint: SprintWorkspaceController,
    canChat: (String?) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    onObserveDirectorySession: (SessionState) -> Unit,
    onConnectNative: (SessionState, LiveTurn, () -> Boolean) -> Unit,
): ((LiveTurn) -> Unit)? =
    reviewedPromptTakeover(session, taskAccess) { turn ->
        performChatTurnTakeover(
            turn = turn,
            session = session,
            state = state,
            taskAccess = taskAccess,
            sprint = sprint,
            canChat = canChat,
            isSessionDenied = isSessionDenied,
            onObserveDirectorySession = onObserveDirectorySession,
            onConnectNative = onConnectNative,
        )
    }

internal fun buildVerifiedLiveReplyAction(
    session: SessionState,
    taskAccess: TaskAccess,
    libraryIndex: LibraryArtifactIndex,
    artifactReconciler: SessionArtifactReconciler,
): (LiveTurn, List<Part>) -> VerifiedLiveReply? =
    { liveTurn, parts ->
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

internal fun buildOnVerifyLiveReplyAction(
    session: SessionState,
    state: ChatState,
    api: Api,
    taskAccess: TaskAccess,
    parity: ParityRootState,
    wave2: Wave2WorkspaceController,
    artifactReconciler: SessionArtifactReconciler,
    isSessionDenied: (SessionState) -> Boolean,
    crossesForkBoundary: (SessionState) -> Boolean,
    onRequestSessionHistory: (SessionState, Boolean) -> Unit,
): (LiveTurn, ChatMsg) -> Unit =
    { _, verifiedRow ->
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
            val expectedAuth = state.authGeneration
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
                    if (ambiguousRefreshed.compareAndSet(false, true) &&
                        state.logged &&
                        state.authGeneration == expectedAuth &&
                        state.current === session &&
                        !isSessionDenied(session) &&
                        !crossesForkBoundary(session) &&
                        session.historySessionId == expectedHistory &&
                        session.historyEpoch == expectedEpoch &&
                        wave2.libraryIndex.sourceOwner(bot) == expectedOwner
                    ) {
                        onRequestSessionHistory(session, true)
                    }
                },
            )
        }
    }
