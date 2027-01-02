package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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

internal fun assembleChatTurnActions(
    target: ActiveChatSessionTarget,
    port: ChatInputTaskPort,
    turnCommands: RootTurnCommands,
    parity: ParityRootState,
    slashHandle: RootChatSlashAndReplyHandle,
    onRetryHistory: (SessionState) -> Unit,
    onTakeOver: ((LiveTurn) -> Unit)?,
    onRefreshUnavailableRoute: (() -> Unit)?,
    recoveryActions: (@Composable (() -> Unit) -> Unit)?,
): ChatTurnActions {
    val session = target.session
    val location = port.taskAccess.locate(session)
    val canAct = { target.isLockedTargetCurrent(port.groups) }
    return ChatTurnActions(
        onSend = { text ->
            if (canAct()) {
                turnCommands.send(session, text, fromEditor = true, rememberInput = true)
            }
        },
        onStop = { turn ->
            if (canAct()) {
                turnCommands.stop(session, turn)
            }
        },
        onRetry = {
            turnCommands.retryLastIfActionable(
                port.taskAccess,
                location,
                session,
                RetryLastRequest(RetryLastIntent.InspectOnly),
            )
        },
        onRetryAction = { request ->
            turnCommands.retryLastIfActionable(port.taskAccess, location, session, request)
        },
        onReviewRunning =
            buildChatTurnReviewAction(
                target = target,
                taskAccess = port.taskAccess,
                onInspectInterrupted = { s, turn, manual ->
                    turnCommands.inspectInterrupted(s, turn, manual = manual)
                },
                onRetryHistory = onRetryHistory,
            ),
        onTakeOver = onTakeOver,
        onRefreshUnavailableRoute = onRefreshUnavailableRoute,
        onSettled = { turnCommands.commitTurn(session, it) },
        onTogglePart = { row, index ->
            if (canAct()) {
                turnCommands.toggleTimelinePart(session, row, index)
            }
        },
        onApproval = { turn, part, choice ->
            answerNativeApproval(
                port.scope,
                session,
                turn,
                part,
                choice,
                isPresented = slashHandle.replyVisible,
                allowed = slashHandle.retainsReplyTarget,
            )
        },
        onClarify = { turn, part, skip ->
            answerNativeClarification(
                port.scope,
                session,
                turn,
                part,
                skip,
                isPresented = slashHandle.replyVisible,
                allowed = slashHandle.retainsReplyTarget,
            )
        },
        runningInput = port.runningInput(),
        allowSessionApproval = target.isPrivateAuthority && session.hostedRoomKey == null,
        verifiedLiveReply =
            buildVerifiedLiveReplyAction(
                target = target,
                taskAccess = port.taskAccess,
                libraryIndex = port.wave2.libraryIndex,
                artifactReconciler = port.artifactReconciler,
            ),
        onVerifyLiveReply =
            buildOnVerifyLiveReplyAction(
                target = target,
                api = port.api,
                taskAccess = port.taskAccess,
                parity = parity,
                wave2 = port.wave2,
                artifactReconciler = port.artifactReconciler,
                onRequestSessionHistory = { s, force ->
                    port.historyLoader.requestSessionHistory(s, force = force)
                },
            ),
        recoveryActions = recoveryActions,
    )
}

@Composable
internal fun buildChatTurnActions(
    target: ActiveChatSessionTarget,
    port: ChatInputTaskPort,
    turnCommands: RootTurnCommands,
    parity: ParityRootState,
    slashHandle: RootChatSlashAndReplyHandle,
    onRetryHistory: (SessionState) -> Unit,
    onRefreshUnavailableRoute: (() -> Unit)?,
    recoveryActions: (@Composable (() -> Unit) -> Unit)?,
): ChatTurnActions =
    assembleChatTurnActions(
        target = target,
        port = port,
        turnCommands = turnCommands,
        parity = parity,
        slashHandle = slashHandle,
        onRetryHistory = onRetryHistory,
        onTakeOver =
            reviewedPromptTakeover(target.session, port.taskAccess) { turn ->
                performChatTurnTakeover(
                    turn = turn,
                    target = target,
                    state = port.state,
                    taskAccess = port.taskAccess,
                    sprint = port.sprint,
                    onObserveDirectorySession = turnCommands::observeDirectorySession,
                    onConnectNative = { s, t, allow ->
                        turnCommands.connectNative(s, t, retrySubmission = false, allowTakeover = allow)
                    },
                )
            },
        onRefreshUnavailableRoute = onRefreshUnavailableRoute,
        recoveryActions = recoveryActions,
    )

internal fun buildChatChoiceCardActions(
    target: ActiveChatSessionTarget,
    turnCommands: RootTurnCommands,
    groups: HostedGroups,
): ChoiceCardActions {
    val session = target.session
    val isEligible: () -> Boolean = {
        target.isCurrentUnforked(requirePrivateRoom = true) &&
            target.isCurrentRoomState(groups)
    }
    return ChoiceCardActions(
        cardPhaseFor = { cardKey -> turnCommands.choicePhaseFor(session, cardKey) },
        onChooseOption = { cardKey, card, option, onSettled ->
            turnCommands.chooseCardOptionIfCurrent(
                s = session,
                cardKey = cardKey,
                card = card,
                option = option,
                isCurrent = isEligible,
                onSettled = { outcome ->
                    if (isEligible()) onSettled(outcome)
                },
            )
        },
    )
}

@Composable
internal fun ProvideChatSurfaceLocals(
    target: ActiveChatSessionTarget,
    port: ChatInputTaskPort,
    parity: ParityRootState,
    feedController: RootMessageFeedController,
    resultCoordinator: RootResultAndInboxCoordinator,
    approvalJobSelections: ApprovalJobSelectionStore,
    webDraft: WebDraftDelivery?,
    readChild: ((SubagentReadingRequest) -> Unit)?,
    slashHandle: RootChatSlashAndReplyHandle,
    content: @Composable () -> Unit,
) {
    val session = target.session
    val activeChatProfile = target.profile
    CompositionLocalProvider(
        LocalShelfForkKeys provides feedController.archivedForkChildKeys,
        LocalSubagentReader provides readChild,
        LocalPromptGuard provides slashHandle.mayReply,
        LocalComposerHistory provides port.inputHistoryFor(session),
        LocalCapabilityManagementClient provides parity.capabilityClient,
        LocalMemoryEditorClient provides parity.memoryClient,
        LocalWebPreviewHost provides parity.webPreviewHost,
        LocalWebDraft provides webDraft,
        LocalAgentQuickPanelActions provides resultCoordinator.agentActions,
        LocalApprovalJobSelectionStore provides approvalJobSelections,
        LocalApprovalReviewContext provides
            ApprovalReviewContext(
                botName = activeChatProfile,
                botProfile = activeChatProfile,
                sessionLabel = session.title?.takeIf(String::isNotBlank),
                sessionId = session.sessionId,
                accountKey = port.accountKey,
            ),
        LocalNativeApprovalWithReason provides { turn, part, choice, reason ->
            answerNativeApproval(
                port.scope,
                session,
                turn,
                part,
                choice,
                reason,
                isPresented = slashHandle.replyVisible,
                allowed = slashHandle.retainsReplyTarget,
            )
        },
        LocalNativeApprovalWithInclude provides { turn, part, choice, reason, include ->
            answerNativeApproval(
                port.scope,
                session,
                turn,
                part,
                choice,
                reason,
                include,
                isPresented = slashHandle.replyVisible,
                allowed = slashHandle.retainsReplyTarget,
            )
        },
        content = content,
    )
}
