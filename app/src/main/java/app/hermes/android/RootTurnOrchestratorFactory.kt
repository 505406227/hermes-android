package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import java.util.concurrent.atomic.AtomicReference

/**
 * Publishes the latest read-only [TurnLivePolicySnapshot] on every recomposition, retiring
 * [orchestrator] strictly when leaving composition or changing `turnOwnerKey`.
 */
@Composable
internal fun TurnOrchestratorLifecycleEffect(
    orchestrator: TurnOrchestrator,
    buildPolicy: () -> TurnLivePolicySnapshot,
) {
    SideEffect {
        orchestrator.publishPolicy(buildPolicy())
    }
    DisposableEffect(orchestrator) {
        onDispose { orchestrator.retire() }
    }
}

/**
 * Composes one retirable [TurnOrchestrator] bound strictly to `(state, state.authGeneration)`
 * from narrow domain port builders.
 */
internal fun createRootTurnOrchestrator(
    state: ChatState,
    accountKey: String,
    initialPolicy: TurnLivePolicySnapshot,
    settlementPorts: (accessGuard: RetirableTurnAccessGuard, ownerIdentity: () -> String) -> TurnSettlementPorts,
    connectPorts: (ownerIdentity: () -> String) -> TurnConnectPorts,
    dispatchPorts: () -> TurnDispatchPorts,
    onBeforeTurnDispatch: (
        (session: SessionState, profile: String, turnStartedAt: Long, projectOpening: ProjectOpening?) -> Unit
    )? = null,
): TurnOrchestrator {
    val accessGuard = RetirableTurnAccessGuard(state, state.authGeneration, initialPolicy)
    val ownerId = { accessGuard.dashboardAccount?.storage?.identity ?: accountKey }
    return TurnOrchestrator(
        access = accessGuard,
        settlementPorts = settlementPorts(accessGuard, ownerId),
        connectPorts = connectPorts(ownerId),
        dispatchPorts = dispatchPorts(),
    ).also { orchestrator ->
        orchestrator.dispatch.onBeforeTurnDispatch = onBeforeTurnDispatch
    }
}

/** Bundle of turn orchestration, cold-start restore, and hosted-group send runtime handles. */
@Stable
internal class RootTurnRuntime(
    val orchestrator: TurnOrchestrator,
    val commands: RootTurnCommands,
    val coldStartRestore: ColdStartRestoreCoordinator,
    private val mobileActionsRef: AtomicReference<MobileActionChat?> = AtomicReference(null),
) {
    @Composable
    fun BindMobileActions(mobileActions: MobileActionChat?) {
        DisposableEffect(mobileActionsRef, mobileActions) {
            mobileActionsRef.set(mobileActions)
            onDispose { mobileActionsRef.compareAndSet(mobileActions, null) }
        }
    }
}

/**
 * Remembers the account-scoped [RootTurnRuntime], reading live [DirectoryPolling] directly from
 * [DirectoryReadHandle.directoryOwner] without a duplicate `AtomicReference`, and reading dynamic
 * callbacks (`mobileActions`, `hasPendingGroupEvent`, `parity`, `onClearSearchMatches`) via
 * [rememberUpdatedState] or CAS-bound [RootTurnRuntime.BindMobileActions].
 */
@Composable
internal fun rememberRootTurnRuntime(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    directory: DirectoryReadHandle,
    collaboration: CollaborationStoresHandle,
    activity: MainActivity,
    navigation: MobileNavigation,
    parity: ParityRootState,
    displaySettings: TranscriptDisplaySettings,
    inboxState: RootResultAndInboxState,
    searchState: RootSearchNavigationState,
): RootTurnRuntime {
    val latestInboxState = rememberUpdatedState(inboxState)
    val latestSearchState = rememberUpdatedState(searchState)
    return rememberRootTurnRuntimeImpl(
        identity = identity,
        workspace = workspace,
        directory = directory,
        collaboration = collaboration,
        activity = activity,
        navigation = navigation,
        parity = parity,
        displaySettings = displaySettings,
        mobileActionsProvider = null,
        hasPendingGroupEvent = { latestInboxState.value.requestedGroupEvent != null },
        onClearSearchMatches = { keys, localKeys ->
            latestSearchState.value.clearSearchMatchesForKeys(keys, localKeys)
        },
    )
}

/**
 * Remembers the account-scoped [RootTurnRuntime] with explicit dynamic callback providers.
 */
@Composable
internal fun rememberRootTurnRuntime(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    directory: DirectoryReadHandle,
    collaboration: CollaborationStoresHandle,
    activity: MainActivity,
    navigation: MobileNavigation,
    parity: ParityRootState,
    displaySettings: TranscriptDisplaySettings,
    mobileActionsProvider: () -> MobileActionChat?,
    hasPendingGroupEvent: () -> Boolean,
    onClearSearchMatches: (Set<String>, Set<String>) -> Unit,
): RootTurnRuntime =
    rememberRootTurnRuntimeImpl(
        identity = identity,
        workspace = workspace,
        directory = directory,
        collaboration = collaboration,
        activity = activity,
        navigation = navigation,
        parity = parity,
        displaySettings = displaySettings,
        mobileActionsProvider = mobileActionsProvider,
        hasPendingGroupEvent = hasPendingGroupEvent,
        onClearSearchMatches = onClearSearchMatches,
    )

@Composable
private fun rememberRootTurnRuntimeImpl(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    directory: DirectoryReadHandle,
    collaboration: CollaborationStoresHandle,
    activity: MainActivity,
    navigation: MobileNavigation,
    parity: ParityRootState,
    displaySettings: TranscriptDisplaySettings,
    mobileActionsProvider: (() -> MobileActionChat?)?,
    hasPendingGroupEvent: () -> Boolean,
    onClearSearchMatches: (Set<String>, Set<String>) -> Unit,
): RootTurnRuntime {
    val latestIdentity = rememberUpdatedState(identity)
    val latestWorkspace = rememberUpdatedState(workspace)
    val latestDirectory = rememberUpdatedState(directory)
    val latestCollaboration = rememberUpdatedState(collaboration)
    val latestParity = rememberUpdatedState(parity)
    val latestMobileActionsProvider = rememberUpdatedState(mobileActionsProvider)
    val latestHasPendingGroupEvent = rememberUpdatedState(hasPendingGroupEvent)
    val latestClearSearchMatches = rememberUpdatedState(onClearSearchMatches)
    val turnOwnerKey =
        TurnOwnerKey(
            state = identity.state,
            api = identity.api,
            accountKey = identity.accountKey,
            logged = identity.state.logged,
            authGeneration = identity.state.authGeneration,
            gatewayAuthGeneration = identity.api.nativeGateway.authenticationGeneration,
            dashboardAccount = identity.dashboardAccount,
        )
    val mobileActionsRef =
        remember(turnOwnerKey, activity, identity.prefs, identity.scope) {
            AtomicReference<MobileActionChat?>(null)
        }

    fun currentTurnLivePolicy(): TurnLivePolicySnapshot =
        buildRootTurnLivePolicy(
            identity = latestIdentity.value,
            workspace = latestWorkspace.value,
            directory = latestDirectory.value,
            collaboration = latestCollaboration.value,
            isForegroundStarted = { activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) },
            navigation = navigation,
            allowsPhoneLocation = { settings, required -> activity.allowsPhoneLocation(settings, required) },
        )

    val turnOrchestrator =
        remember(turnOwnerKey, activity, identity.prefs, identity.scope) {
            createRootTurnOrchestrator(
                state = identity.state,
                accountKey = identity.accountKey,
                initialPolicy = currentTurnLivePolicy(),
                settlementPorts = { accessGuard, ownerIdentity ->
                    buildRootTurnSettlementPorts(
                        identity = identity,
                        workspace = workspace,
                        directory = directory,
                        collaboration = collaboration,
                        accessGuard = accessGuard,
                        ownerIdentity = ownerIdentity,
                        directoryPolling = { latestDirectory.value.directoryOwner.directoryPolling },
                        parityProvider = { latestParity.value },
                        handle401 = { gen -> latestWorkspace.value.lifecycle.handle401(gen) },
                    )
                },
                connectPorts = { ownerIdentity ->
                    buildRootTurnConnectPorts(
                        identity = identity,
                        workspace = workspace,
                        directory = directory,
                        collaboration = collaboration,
                        ownerIdentity = ownerIdentity,
                        parityProvider = { latestParity.value },
                        handle401 = { gen -> latestWorkspace.value.lifecycle.handle401(gen) },
                    )
                },
                dispatchPorts = {
                    buildRootTurnDispatchPorts(
                        identity = identity,
                        workspace = workspace,
                        directory = directory,
                        collaboration = collaboration,
                        mobileActionsProvider = {
                            val provider = latestMobileActionsProvider.value
                            if (provider != null) provider() else mobileActionsRef.get()
                        },
                        preparePhonePromptSnapshot = { settings, first, onOrdinary ->
                            preparePhonePrompt(activity, settings, first = first, onOrdinary = onOrdinary)
                        },
                        effectiveLocaleResources = {
                            val activeLocale = activity.localeManager.effectiveLocale.value
                            activity.forHermesLocale(activeLocale).resources to activeLocale
                        },
                        sendGroup = { s, text, files, consumeDraft, finishEdit ->
                            val expectedGatewayAuth = turnOwnerKey.gatewayAuthGeneration
                            if (!identity.state.logged ||
                                identity.state.authGeneration != turnOwnerKey.authGeneration ||
                                identity.api.nativeGateway.authenticationGeneration != expectedGatewayAuth
                            ) {
                                finishEdit(false)
                                false
                            } else {
                                sendHostedGroupMessage(
                                    scope = identity.scope,
                                    appState = identity.state,
                                    groups = collaboration.groups,
                                    session = s,
                                    text = text,
                                    files = files,
                                    consumeDraft = consumeDraft,
                                    roomSlot = workspace.access::roomSlot,
                                    hasPendingGroupEvent = { latestHasPendingGroupEvent.value() },
                                    onUnauthorized = workspace.lifecycle::handle401,
                                    persist = workspace.persistence::persist,
                                    finishEdit = finishEdit,
                                )
                            }
                        },
                        handle401 = { gen -> latestWorkspace.value.lifecycle.handle401(gen) },
                    )
                },
                onBeforeTurnDispatch = { session, profile, turnStartedAt, projectOpening ->
                    val currentWorkspace = latestWorkspace.value
                    val currentIdentity = latestIdentity.value
                    val owner = currentWorkspace.taskAccess.owner(profile)
                    if (owner != null && currentWorkspace.taskAccess.retains(owner)) {
                        currentWorkspace.sprint.captureGitTurnBaselineAsync(
                            session = session,
                            ownerKey = gitTurnOwnerKey(owner),
                            profile = profile,
                            authGeneration = currentIdentity.state.authGeneration,
                            turnStartedAt = turnStartedAt,
                            owner = owner,
                            projectOpening = projectOpening,
                        )
                    }
                },
            )
        }
    val turnCommands =
        remember(
            turnOrchestrator,
            identity.state,
            directory.directoryOwner.historyLoader,
            directory.localSearch,
            displaySettings,
        ) {
            RootTurnCommands(
                orchestrator = turnOrchestrator,
                state = identity.state,
                historyLoader = directory.directoryOwner.historyLoader,
                localSearch = directory.localSearch,
                displaySettings = displaySettings,
                clearSearchMatchesForKeys = { keys, localKeys -> latestClearSearchMatches.value(keys, localKeys) },
            )
        }
    TurnOrchestratorLifecycleEffect(turnOrchestrator, ::currentTurnLivePolicy)
    val coldStartRestore =
        rememberRootColdStartRestore(
            identity = identity,
            workspace = workspace,
            directoryOwner = directory.directoryOwner,
            groups = collaboration.groups,
            turnCommands = turnCommands,
        )
    return remember(turnOrchestrator, turnCommands, coldStartRestore, mobileActionsRef) {
        RootTurnRuntime(
            orchestrator = turnOrchestrator,
            commands = turnCommands,
            coldStartRestore = coldStartRestore,
            mobileActionsRef = mobileActionsRef,
        )
    }
}

/** Lean command wrappers over [TurnOrchestrator] plus local rewind and transcript part-detail toggling. */
internal class RootTurnCommands(
    val orchestrator: TurnOrchestrator,
    private val state: ChatState,
    private val historyLoader: SessionHistoryLoader,
    private val localSearch: LocalSessionSearch,
    private val displaySettings: TranscriptDisplaySettings,
    private val clearSearchMatchesForKeys: (Set<String>, Set<String>) -> Unit,
) {
    fun sendGroup(
        s: SessionState,
        text: String,
        files: List<ComposerAttachment>,
        consumeDraft: Boolean,
        finishEdit: (Boolean) -> Unit = {},
    ): Boolean = orchestrator.sendGroup(s, text, files, consumeDraft, finishEdit)

    fun commitTurn(
        s: SessionState,
        turn: LiveTurn,
    ) = orchestrator.commitTurn(s, turn)

    fun holdDesktopDelivery(
        s: SessionState,
        turn: LiveTurn? = s.live,
    ) = orchestrator.holdDesktopDelivery(s, turn)

    fun inspectInterrupted(
        s: SessionState,
        turn: LiveTurn,
        manual: Boolean,
    ) = orchestrator.inspectInterrupted(s, turn, manual)

    fun connectNative(
        s: SessionState,
        turn: LiveTurn,
        retrySubmission: Boolean = false,
        onAdmissionOutcome: ((Result<Unit>) -> Unit)? = null,
        expectedSessionEpoch: Long? = null,
        prepared: PreparedProjectSession? = null,
        reviewDelivery: ReviewDelivery? = null,
        retryTicket: RecoveryTicket? = null,
        singleEntry: LocalQueueAction? = null,
        queueRoute: Long? = null,
        allowTakeover: (() -> Boolean)? = null,
        allowRetry: () -> Boolean = { true },
        mobileSendOwnership: MobileTemporarySendOwnership? = null,
        preflightLease: ExecutionLease? = null,
    ) = orchestrator.connectNative(
        s = s,
        turn = turn,
        retrySubmission = retrySubmission,
        onAdmissionOutcome = onAdmissionOutcome,
        expectedSessionEpoch = expectedSessionEpoch,
        prepared = prepared,
        reviewDelivery = reviewDelivery,
        retryTicket = retryTicket,
        singleEntry = singleEntry,
        queueRoute = queueRoute,
        allowTakeover = allowTakeover,
        allowRetry = allowRetry,
        mobileSendOwnership = mobileSendOwnership,
        preflightLease = preflightLease,
    )

    fun observeDirectorySession(s: SessionState) = orchestrator.observeDirectorySession(s)

    suspend fun startNative(
        s: SessionState,
        text: String,
        key: String,
        restoring: Boolean = false,
        fromQueue: Boolean = false,
        attachments: List<ComposerAttachment> =
            if (restoring) s.nativePending?.attachments.orEmpty() else s.draftAttachments,
        consumeDraft: Boolean = true,
        onAdmissionOutcome: ((Result<Unit>) -> Unit)? = null,
        displayText: String? = null,
        rewrittenReply: DraftReply? = null,
        singleEntry: LocalQueueAction? = null,
        reviewDelivery: ReviewDelivery? = null,
    ): Boolean =
        orchestrator.startNative(
            s = s,
            text = text,
            key = key,
            restoring = restoring,
            fromQueue = fromQueue,
            attachments = attachments,
            consumeDraft = consumeDraft,
            onAdmissionOutcome = onAdmissionOutcome,
            displayText = displayText,
            rewrittenReply = rewrittenReply,
            singleEntry = singleEntry,
            reviewDelivery = reviewDelivery,
        )

    fun applyLocalRewind(
        target: SessionState,
        targetMessageId: Long,
        newHeadId: Long?,
    ) {
        target.live?.takeIf { it.finished }?.let { commitTurn(target, it) }
        target.applyLocalRewindState(targetMessageId, newHeadId)
        val rewindSessionKeys = target.knownSessionKeys()
        historyLoader.invalidateSessionReads(rewindSessionKeys)
        clearSearchMatchesForKeys(rewindSessionKeys, setOf(target.key))
        if (rewindSessionKeys.isNotEmpty()) {
            localSearch.updateIndex(state.appScope) {
                for (storedId in rewindSessionKeys) {
                    pruneAfterRewind(storedId, targetMessageId, newHeadId)
                }
            }
        }
    }

    suspend fun submitRewoundTurn(
        target: SessionState,
        submissionId: String,
        draft: String,
        attachments: List<ComposerAttachment>,
        reply: DraftReply?,
    ) = orchestrator.submitRewoundTurn(target, submissionId, draft, attachments, reply)

    suspend fun sendDroppedPhoto(
        s: SessionState,
        file: ComposerAttachment,
    ): Boolean = orchestrator.sendDroppedPhoto(s, file)

    suspend fun dispatchQueued(
        s: SessionState,
        item: QueuedPrompt,
        singleEntry: LocalQueueAction? = null,
        onAdmissionOutcome: ((Result<Unit>) -> Unit)? = null,
    ): Boolean = orchestrator.dispatchQueued(s, item, singleEntry, onAdmissionOutcome)

    suspend fun restorePending(
        s: SessionState,
        text: String,
        key: String,
    ): Boolean = orchestrator.restorePending(s, text, key)

    suspend fun sendPlainText(
        s: SessionState,
        text: String,
        key: String,
    ): Boolean = orchestrator.sendPlainText(s, text, key)

    fun choicePhaseFor(
        s: SessionState,
        cardKey: String,
    ): ChoiceCardPhase = orchestrator.choicePhaseFor(s, cardKey)

    fun chooseCardOptionIfCurrent(
        s: SessionState,
        cardKey: String,
        card: AssistantCard.Choices,
        option: String,
        isCurrent: () -> Boolean,
        onSettled: (ChoiceSelectionOutcome) -> Unit,
    ): Boolean {
        if (!isCurrent() || option !in card.options || s.hostedRoomKey != null) return false
        return orchestrator.chooseCardOption(s, cardKey, card, option) { outcome ->
            if (isCurrent()) onSettled(outcome)
        }
    }

    fun send(
        s: SessionState,
        text: String,
        fromEditor: Boolean = false,
        rememberInput: Boolean = false,
    ) = orchestrator.send(s, text, fromEditor, rememberInput)

    fun stop(
        s: SessionState,
        turn: LiveTurn,
    ) = orchestrator.stop(s, turn)

    fun retryLast(
        s: SessionState,
        confirmReplay: Boolean = false,
    ): Boolean = orchestrator.retryLast(s, confirmReplay)

    fun retryLast(
        s: SessionState,
        request: RetryLastRequest,
    ): Boolean = orchestrator.retryLast(s, request)

    fun retryLastIfActionable(
        taskAccess: TaskAccess,
        location: TaskLocation?,
        session: SessionState,
        request: RetryLastRequest,
    ): Boolean =
        if (taskAccess.actionable(location) === session) {
            retryLast(session, request)
        } else {
            false
        }

    private fun toggleHistoryPart(
        s: SessionState,
        msgIndex: Int,
        partIndex: Int,
    ) {
        val list = s.displayHistory.toMutableList()
        val m = list.getOrNull(msgIndex) ?: return
        val parts = m.parts.toMutableList()
        val part = parts.getOrNull(partIndex) ?: return
        parts[partIndex] = togglePartDetail(part, displaySettings.choice)
        list[msgIndex] = m.copy(parts = parts)
        if (s.showingPreview) s.cachedPreview = list else s.messages = list
    }

    fun toggleTimelinePart(
        s: SessionState,
        row: SubagentTimelineMessage,
        partIndex: Int,
    ) {
        row.sourcePart(s.displayHistory, partIndex)?.let { (messageIndex, sourceIndex) ->
            toggleHistoryPart(s, messageIndex, sourceIndex)
        }
    }
}
