package app.hermes.android

import android.content.SharedPreferences
import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/**
 * Builds the read-only [TurnLivePolicySnapshot] published from `SideEffect`.
 * Takes only the collaborators read by policy checks (no `Activity`, no `Lifecycle`, no write sinks).
 */
internal fun buildRootTurnLivePolicy(
    isForegroundStarted: () -> Boolean,
    primaryBot: String?,
    dashboardAccount: DashboardAccount?,
    minimal: Boolean,
    state: ChatState,
    api: Api,
    navigation: MobileNavigation,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    taskAccess: TaskAccess,
    directoryRouter: DirectorySessionRouter,
    botPreferences: BotProfilePreferences,
    personalAccess: PersonalSessionAccess,
    historyLoader: SessionHistoryLoader,
    wave2: Wave2WorkspaceController,
    referenceAccess: ReferenceAccess,
    groups: HostedGroups,
    canDisplayProfile: (String?) -> Boolean,
    canChat: (String?) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    crossesForkBoundary: (SessionState) -> Boolean,
    canEditTarget: (SessionState) -> Boolean,
    roomSlot: (SessionState) -> String?,
    allowsPhoneLocation: (PhonePrompts, PhoneLocationPrecision) -> Boolean,
): TurnLivePolicySnapshot {
    val hostAllowsPhoneLocation = allowsPhoneLocation
    return TurnLivePolicySnapshot(
        isActivityStarted = isForegroundStarted,
        primaryBot = primaryBot,
        dashboardAccount = dashboardAccount,
        minimal = minimal,
        canDisplayProfile = canDisplayProfile,
        canChat = canChat,
        isSessionDenied = isSessionDenied,
        isSessionHidden = { profile, sid -> taskAccess.sessionHidden(profile, sid) },
        isAttachmentHidden = { profile, attached -> taskAccess.attachmentHidden(profile, attached) },
        crossesForkBoundary = crossesForkBoundary,
        crossesDirectoryForkBoundary = { s -> directoryRouter.identityIndex().crossesForkBoundary(s) },
        isDirectoryVerified = { profiles.directoryVerified },
        avatarGrant = { profile -> profiles.avatarGrant(profile) },
        canReceiveChat = { profile, grant -> profiles.canReceiveChat(profile, grant) },
        captureSessionEpoch = { key -> sprint.captureSessionEpoch(key) },
        isSessionEpochCurrent = { key, epoch -> sprint.isSessionEpochCurrent(key, epoch) },
        isServerQueueHeld = { key -> sprint.serverQueueHeld[key] == true },
        isServerQueueResuming = { key -> sprint.serverQueueResuming[key] == true },
        hasVerifiedWritableSource = { s ->
            s.hasVerifiedWritableSource(
                state.directory,
                sprint.routinesSnapshots,
                sprint.archivedEntries.values.flatten(),
                state.knownForkLinks,
            )
        },
        canEditTarget = canEditTarget,
        hasGroupRoom = { s -> roomSlot(s)?.let(groups::roomForDraft) != null },
        routeEpoch = { taskAccess.routeEpoch },
        isSingleEntryActive = { action, s ->
            action.active(
                taskAccess,
                s,
                sprint.serverQueueHeld[s.key] == true || sprint.serverQueueResuming[s.key] == true,
            )
        },
        isSingleEntryStillSending = { action, s, turn, attached ->
            action.stillSending(s, turn, taskAccess, attached)
        },
        mayDispatchRetryTicket = { ticket, attached -> ticket.mayDispatch(taskAccess, attached) },
        isDirectoryArchived = { s ->
            val index = directoryRouter.identityIndex()
            index.isArchived(s) || index.findDirectoryEntry(s)?.archived == true
        },
        isDirectoryDenied = { profile -> sprint.isDirectoryDenied(profile) },
        isProfileChatUnavailable = { profile -> profile in profiles.chatUnavailable },
        isAwaitingDirectoryCheck = { profiles.awaitingDirectoryCheck },
        isAwaitingRecovery = { s -> personalAccess.awaitingRecovery(s) },
        isHistoryProfileAllowed = { profile -> historyLoader.isProfileAllowed(profile) },
        isStructuredReplyAllowed = { wave2.hermesFeatures(api).structuredReply },
        isReferenceAllowed = { selection -> referenceAccess.allowed(selection) },
        allowsPhoneLocation = { profile, locationUse ->
            hostAllowsPhoneLocation(botPreferences.prompts(profile), locationUse)
        },
        matchesPromptSnapshot = { profile, phonePrompt, fingerprint, first ->
            botPreferences
                .prompts(profile)
                .matchesPromptSnapshot(phonePrompt, fingerprint, first)
        },
        isInChatDestination = { navigation.page == HomePage.Chat },
        isWorkspaceOpen = { navigation.workspace != null },
    )
}

/**
 * Builds [TurnSettlementPorts] using only collaborators read during commit, stop, review,
 * and `retryLast` settlement.
 */
internal fun notifyDirectoryPollingIfActive(
    accessGuard: RetirableTurnAccessGuard,
    directoryPollingRef: AtomicReference<DirectoryPolling>,
    profile: String?,
) {
    if (!accessGuard.retired) directoryPollingRef.get().changed(profile)
}

internal fun buildRootTurnSettlementPorts(
    accessGuard: RetirableTurnAccessGuard,
    ownerIdentity: () -> String,
    state: ChatState,
    api: Api,
    scope: CoroutineScope,
    prefs: SharedPreferences,
    accountKey: String,
    directoryPollingRef: AtomicReference<DirectoryPolling>,
    sprint: SprintWorkspaceController,
    taskAccess: TaskAccess,
    botPreferences: BotProfilePreferences,
    historyLoader: SessionHistoryLoader,
    persistence: WorkspacePersistenceCoordinator,
    localSearch: LocalSessionSearch,
    workgroupStore: WorkgroupDraftStore,
    resultInbox: ResultInboxStore,
    wave2: Wave2WorkspaceController,
    parity: ParityRootState,
    foregroundReplies: ForegroundVoiceReplies,
    captureSubagents: (SessionState, LiveTurn, NativeCompletion?) -> NativeSubagentCursor?,
    watchSubagents: (SessionState, Boolean) -> Unit,
    fetchTitle: (SessionState) -> Unit,
    handle401: (Int) -> Unit,
): TurnSettlementPorts {
    val hostCaptureSubagents = captureSubagents
    val hostWatchSubagents = watchSubagents
    val hostFetchTitle = fetchTitle
    val hostHandle401 = handle401
    return object : TurnSettlementPorts {
        override val state: ChatState = state
        override val scope: CoroutineScope = scope
        override val prefs: SharedPreferences = prefs
        override val ownerIdentity: () -> String = ownerIdentity

        override fun artifactSourceVerified(
            source: ReplyArtifactSource?,
            s: SessionState,
        ): ((ChatMsg) -> ChatMsg)? = source?.verified(s, taskAccess, wave2.libraryIndex)

        override fun searchInvalidationEpoch(storedSessionId: String): Long = localSearch.sessionInvalidationEpoch(storedSessionId)

        override fun searchLocalSupersedeEpoch(storedSessionId: String): Long = localSearch.sessionLocalSupersedeEpoch(storedSessionId)

        override fun recordCommitArtifacts(
            s: SessionState,
            turn: LiveTurn,
            message: ChatMsg,
            row: Long?,
            searchEntry: DirectorySession?,
            acceptedUser: ChatMsg?,
            notice: ChatMsg?,
            expectedSearchEpoch: Long?,
            expectedLocalSupersedeEpoch: Long?,
        ) {
            foregroundReplies.committed(s, turn, message)
            wave2.commitMoaProgressForRow(s.key, row)
            val indexedProfile = s.botProfile
            val indexedSid = s.historySessionId ?: s.sessionId
            if (!indexedProfile.isNullOrBlank() && !indexedSid.isNullOrBlank()) {
                wave2.indexSessionMessages(
                    indexedProfile,
                    indexedSid,
                    s.displayTitle,
                    listOf(message),
                    parity.receiveVerifiedTools(
                        api,
                        taskAccess,
                        s,
                        wave2.libraryIndex,
                        live = true,
                    ),
                )
                val target = taskAccess.locate(s)
                scope.launch {
                    parity.observeArtifacts(
                        api,
                        taskAccess,
                        target,
                        s,
                        listOf(message),
                        wave2.libraryIndex,
                        live = true,
                    )
                }
            }
            if (searchEntry != null) {
                localSearch.updateIndex(state.appScope) {
                    recordLocal(
                        searchEntry,
                        listOfNotNull(acceptedUser, notice, message),
                        expectedInvalidationEpoch = expectedSearchEpoch,
                        expectedLocalSupersedeEpoch = expectedLocalSupersedeEpoch,
                    )
                }
            }
        }

        override fun recordCommitUserOrNoticeSearch(
            searchEntry: DirectorySession,
            acceptedUser: ChatMsg?,
            notice: ChatMsg?,
            expectedSearchEpoch: Long?,
            expectedLocalSupersedeEpoch: Long?,
        ) {
            localSearch.updateIndex(state.appScope) {
                recordLocal(
                    searchEntry,
                    listOfNotNull(acceptedUser, notice),
                    expectedInvalidationEpoch = expectedSearchEpoch,
                    expectedLocalSupersedeEpoch = expectedLocalSupersedeEpoch,
                )
            }
        }

        override fun captureSubagents(
            s: SessionState,
            turn: LiveTurn,
            completion: NativeCompletion?,
        ): NativeSubagentCursor? = hostCaptureSubagents(s, turn, completion)

        override fun watchSubagents(
            s: SessionState,
            restart: Boolean,
        ) = hostWatchSubagents(s, restart)

        override fun fetchTitle(s: SessionState) = hostFetchTitle(s)

        override fun rememberSentPhotos(
            profile: String,
            stored: String,
            uploadSession: String,
            referenceRow: Long,
            checkpoint: NativeCheckpoint,
            pendingText: String,
        ) {
            api.sentPhotos()?.remember(
                profile,
                stored,
                uploadSession,
                referenceRow,
                checkpoint,
                pendingText,
            )
        }

        override fun rememberWorkgroupOriginals(
            s: SessionState,
            reply: ChatMsg,
            originalFiles: List<ComposerAttachment>,
        ) {
            workgroupStore.rememberOriginals(workgroupStore.sourceFor(s, reply), originalFiles)
        }

        override fun notifyDirectoryChanged(profile: String?) {
            notifyDirectoryPollingIfActive(accessGuard, directoryPollingRef, profile)
        }

        override fun completeRewindSubmittedRecovery(
            s: SessionState,
            submissionId: String,
        ) = sprint.completeRewindSubmittedRecovery(s, submissionId)

        override fun recordTerminalFailure(
            s: SessionState,
            turn: LiveTurn,
            checkpoint: NativeCheckpoint?,
            result: NativeCompletion,
            refusal: Exception?,
            submissionId: String,
            recoveredNotice: String?,
        ) {
            val rawMessage =
                result.providerInterruption ?: result.error.ifBlank { refusal?.message.orEmpty() }
            parity.errorRecoveryController.recoveries.record(
                taskAccess,
                s,
                ErrorSignal(
                    throwable = refusal,
                    httpStatus = (refusal as? ApiException)?.httpCode,
                    rawMessage = rawMessage,
                    requestId = submissionId,
                    partialState = executionState(turn, checkpoint, refusal != null, recoveredNotice != null),
                    isLocalRuntime = api.phone != null,
                    isStreamingPhase = !turn.native?.admissionId.isNullOrBlank(),
                    serverOrigin = api.origin.toString().trimEnd('/'),
                    accountId = accountKey,
                    botProfile = s.botProfile,
                    sessionId = s.sessionId ?: s.key,
                ),
                RecoveryKind.Terminal,
            )
        }

        override fun captureTurnResult(
            s: SessionState,
            turn: LiveTurn,
            result: NativeCompletion,
        ) = resultInbox.captureTurn(s, turn, result)

        override fun startPromptSuggestions(
            s: SessionState,
            turn: LiveTurn,
            profile: String,
            canShow: () -> Boolean,
        ) {
            if (!wave2.hermesFeatures(api).promptSuggestions) return
            val authGen = accessGuard.authGeneration
            val epoch = sprint.captureProfileEpoch(profile)
            val sessionEpoch = sprint.captureSessionEpoch(s.key)
            s.watchSuggestion(state.appScope, turn) {
                canShow() && sprint.isSessionAllowed(authGen, profile, epoch, s.key, sessionEpoch)
            }
        }

        override fun persistWorkspace(
            sync: Boolean,
            editComposer: ((SharedPreferences.Editor) -> Unit)?,
        ): Boolean = persistence.persist(sync = sync, editComposer = editComposer)

        override fun clearDraft(
            slot: String,
            expected: PendingDraft,
        ) = persistence.clearDraft(slot, expected = expected)

        override fun findSubmissionDraft(
            profile: String?,
            key: String,
            text: String,
            files: List<ComposerAttachment>,
            firstTurn: FirstTurnModel?,
        ): PendingDraft? = persistence.findSubmissionDraft(profile, key, text, files, firstTurn)

        override fun clearTransferredDraft(
            original: PendingDraft?,
            profile: String?,
            key: String,
            text: String,
            files: List<ComposerAttachment>,
            firstTurn: FirstTurnModel?,
        ) = persistence.clearTransferredDraft(original, profile, key, text, files, firstTurn)

        override fun requestSessionHistory(
            s: SessionState,
            force: Boolean,
        ) = historyLoader.requestSessionHistory(s, force = force)

        override fun stopPhoneWork(
            owner: String,
            stopped: StopRecord,
        ): Boolean = api.nativeGateway.stopPhoneWork(owner, stopped)

        override fun reviewObservedPrompt(
            s: SessionState,
            turn: LiveTurn,
            finish: (NativeCompletion) -> Unit,
            unauthorized: (Int) -> Unit,
        ): Boolean =
            s.reviewObservedPrompt(
                turn,
                scope,
                taskAccess,
                sprint,
                finish = finish,
                unauthorized = unauthorized,
                coordinator = state.turnExecution,
            )

        override fun reviewDetachedPrompt(
            s: SessionState,
            turn: LiveTurn,
            manual: Boolean,
            persist: () -> Boolean,
            finish: (NativeCompletion) -> Unit,
            unauthorized: (Int) -> Unit,
        ): Boolean =
            s.reviewDetachedPrompt(
                turn = turn,
                scope = scope,
                access = taskAccess,
                controller = sprint,
                manual = manual,
                persist = persist,
                finish = finish,
                unauthorized = unauthorized,
                coordinator = state.turnExecution,
            )

        override fun serverQueueSupportsHold(sessionKey: String): Boolean = sprint.serverQueueSupportsHold[sessionKey] == true

        override fun markServerQueueTemporarilyHeld(sessionKey: String) {
            sprint.serverQueueHeld[sessionKey] = true
            sprint.serverQueueError[sessionKey] = TEMPORARY_HOLD_NOTICE
        }

        override fun evaluateRetryLast(
            s: SessionState,
            turn: LiveTurn,
            action: NativeRecoveryAction,
            request: RetryLastRequest,
        ): RetryLastPlan {
            val location = taskAccess.locate(s) ?: return RetryLastPlan.Ignore
            val recovery = parity.errorRecoveryController
            val ticket =
                if (action == NativeRecoveryAction.BeforeAdmission) {
                    recovery.recoveries.ticket(s, taskAccess)
                } else {
                    null
                }
            return evaluateRetryLastPlan(
                session = s,
                turn = turn,
                currentSession = state.current,
                action = action,
                request = request,
                isActionable = taskAccess.actionable(location) === s,
                maySubmit = taskAccess.maySubmit(location),
                matchesPromptSnapshot = { profile, phonePrompt, fingerprint, first ->
                    botPreferences
                        .prompts(profile)
                        .matchesPromptSnapshot(phonePrompt, fingerprint, first)
                },
                hasActiveArmedRetry = {
                    ticket != null &&
                        recovery.scheduler.tasks.value
                            .any { it.isActive && ticket.sameOperation(it) }
                },
                cancelArmedRetryAndDismiss = {
                    if (ticket != null) {
                        recovery.scheduler.tasks.value
                            .filter { it.isActive && ticket.sameOperation(it) }
                            .forEach { recovery.cancelArmedRetry(it.taskId) }
                        recovery.recoveries.dismiss(ticket)
                    }
                },
            )
        }

        override fun handle401(genAtRequest: Int) = hostHandle401(genAtRequest)
    }
}

/**
 * Builds [TurnConnectPorts] using only collaborators read during native connect, attach,
 * retry, and directory observation.
 */
internal fun buildRootTurnConnectPorts(
    ownerIdentity: () -> String,
    state: ChatState,
    api: Api,
    scope: CoroutineScope,
    prefs: SharedPreferences,
    accountKey: String,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    taskAccess: TaskAccess,
    directoryRouter: DirectorySessionRouter,
    historyLoader: SessionHistoryLoader,
    persistence: WorkspacePersistenceCoordinator,
    localSearch: LocalSessionSearch,
    artifactReconciler: SessionArtifactReconciler,
    attachmentStore: ComposerAttachmentStore,
    wave2: Wave2WorkspaceController,
    parity: ParityRootState,
    referenceAccess: ReferenceAccess,
    chatContracts: MutableMap<String, NativeChatContract>,
    canDisplayProfile: (String?) -> Boolean,
    sessionAliases: (String, String?) -> Set<String>,
    branchPrefs: (String?) -> SharedPreferences,
    captureSubagents: (SessionState, LiveTurn, NativeCompletion?) -> NativeSubagentCursor?,
    handle401: (Int) -> Unit,
): TurnConnectPorts {
    val hostSessionAliases = sessionAliases
    val hostBranchPrefs = branchPrefs
    val hostCaptureSubagents = captureSubagents
    val hostHandle401 = handle401
    return object : TurnConnectPorts {
        override val state: ChatState = state
        override val scope: CoroutineScope = scope
        override val prefs: SharedPreferences = prefs
        override val accountKey: String = accountKey
        override val ownerIdentity: () -> String = ownerIdentity

        override fun gatewayAuthGeneration(profile: String): Long = api.nativeGateway.withProfile(profile).authenticationGeneration

        override suspend fun openGateway(
            profile: String,
            expectedAuthentication: Long,
            reconnect: NativeReplayCursor?,
        ): NativeGatewayConnection =
            api.nativeGateway.withProfile(profile).open(
                expectedAuthentication = expectedAuthentication,
                reconnect = reconnect,
            )

        override fun socketRouteEpoch(profile: String): Long = api.services.epochFor(api.services.socket(profile))

        override fun checkUserOpening(
            profile: String,
            sessionId: String,
        ) = sprint.checkUserOpening(profile, sessionId)

        override suspend fun requireAuthorized(profile: String) {
            profiles.requireAuthorized(profile)
        }

        override fun onContractObserved(
            profile: String,
            contract: NativeChatContract,
        ) {
            chatContracts[profile] = contract
            if (contract != NativeChatContract.SessionAuthority) {
                sprint.clearPrivateAuthorityCachesForProfile(profile)
            }
        }

        override fun quarantineForkSession(s: SessionState) = persistence.quarantineForkSession(s)

        override fun sessionAliases(
            profile: String,
            id: String?,
        ): Set<String> = hostSessionAliases(profile, id)

        override fun reanchorArtifactSource(
            existing: ReplyArtifactSource?,
            s: SessionState,
            attached: NativeAttachment,
            requestedId: String?,
            aliases: Set<String>,
        ): ReplyArtifactSource? =
            artifactReconciler.reanchorAfterAttachment(
                existing = existing,
                session = s,
                attached = attached,
                requestedId = requestedId,
                aliases = aliases,
                access = taskAccess,
                allowCaptureAfterVerifiedResume = true,
            )

        override fun captureArtifactSource(s: SessionState): ReplyArtifactSource? =
            ReplyArtifactSource.capture(s, taskAccess, wave2.libraryIndex)

        override fun recordAttachmentSnapshot(
            sessionKey: String,
            attached: NativeAttachment,
            profile: String,
        ) = sprint.recordAttachmentSnapshot(sessionKey, attached, profile)

        override fun seedSessionParameters(
            sessionKey: String,
            profile: String,
            attached: NativeAttachment,
            firstTurn: FirstTurnModel?,
            firstTurnVerified: Boolean,
        ) = sprint.seedSessionParametersFromAttachment(
            sessionKey,
            profile,
            attached,
            firstTurn,
            firstTurnVerified,
        )

        override fun searchInvalidationEpoch(storedSessionId: String): Long = localSearch.sessionInvalidationEpoch(storedSessionId)

        override fun searchLocalSupersedeEpoch(storedSessionId: String): Long = localSearch.sessionLocalSupersedeEpoch(storedSessionId)

        override fun recordLocalSearchAccepted(
            entry: DirectorySession,
            accepted: ChatMsg,
            expectedEpoch: Long?,
            expectedSupersede: Long?,
        ) {
            localSearch.updateIndex(state.appScope) {
                recordLocal(
                    entry,
                    listOf(accepted),
                    expectedInvalidationEpoch = expectedEpoch,
                    expectedLocalSupersedeEpoch = expectedSupersede,
                )
            }
        }

        override fun persistWorkspace(sync: Boolean): Boolean = persistence.persist(sync = sync)

        override fun clearTransferredDraft(
            original: PendingDraft?,
            profile: String?,
            key: String,
            text: String,
            files: List<ComposerAttachment>,
            firstTurn: FirstTurnModel?,
        ) = persistence.clearTransferredDraft(original, profile, key, text, files, firstTurn)

        override fun observeRelay(
            attached: NativeAttachment,
            profile: String,
        ): RelayWindow? =
            if (api.phone != null) {
                runCatching { api.observeRelay(state.appScope, attached, profile) }.getOrNull()
            } else {
                null
            }

        override fun readAttachment(attachment: ComposerAttachment): ByteArray = attachmentStore.read(attachment)

        override suspend fun verifyPlacement(
            placement: ProjectPlacement,
            profile: String,
            attached: NativeAttachment,
            check: () -> Unit,
        ) = placement.verify(profile, attached, sprint.sessionControl, check)

        override suspend fun checkReferences(
            selection: ReferenceSelection,
            destination: ReferenceTarget,
            connection: NativeGatewayConnection,
        ) = referenceAccess.check(selection, destination, connection)

        override fun captureSubagents(
            s: SessionState,
            turn: LiveTurn,
        ) {
            hostCaptureSubagents(s, turn, null)
        }

        override fun markRewindSubmissionAccepted(
            s: SessionState,
            submissionId: String,
            admissionId: String,
        ) = sprint.markRewindSubmissionAccepted(s, submissionId, admissionId)

        override fun requestSessionHistory(
            s: SessionState,
            force: Boolean,
        ) = historyLoader.requestSessionHistory(s, force = force)

        override fun handle401(genAtRequest: Int) = hostHandle401(genAtRequest)

        override fun reportChatRouteFailure(
            profile: String,
            error: Exception,
            creating: Boolean,
            expectedGrant: Long,
        ) = profiles.reportChatRouteFailure(
            profile,
            error,
            creating = creating,
            expectedGrant = expectedGrant,
        )

        override fun recordSubmissionFailure(
            s: SessionState,
            turn: LiveTurn,
            pending: NativeCheckpoint,
            error: Exception,
            safe: Boolean,
            submissionId: String,
        ) {
            val failure = error as? ApiException
            parity.errorRecoveryController.recoveries.record(
                taskAccess,
                s,
                ErrorSignal(
                    throwable = error,
                    httpStatus = failure?.httpCode?.takeIf { it > 0 },
                    headers = failure?.retryAfterHeader?.let { mapOf("Retry-After" to it) }.orEmpty(),
                    serverOrigin = api.origin.toString().trimEnd('/'),
                    accountId = accountKey,
                    botProfile = s.botProfile,
                    sessionId = s.sessionId ?: s.key,
                    requestId = submissionId,
                    isLocalRuntime = api.phone != null,
                    partialState = executionState(turn, pending, safe, draftRetained = true),
                ),
                RecoveryKind.Submission,
            )
        }

        override fun clearRevokedSession(s: SessionState) {
            clearRevokedProfileHistory(
                listOf(s),
                profiles.awaitingDirectoryCheck,
                state.turnExecution,
                canDisplayProfile,
            )
        }

        override fun mergeResolvedAliasShell(
            s: SessionState,
            same: SessionState,
            cancelDuplicate: (SessionState) -> Unit,
        ): String? = directoryRouter.mergeResolvedAliasShell(s, same, cancelDuplicate).removedDuplicateKey

        override fun branchPrefs(profile: String?): SharedPreferences = hostBranchPrefs(profile)

        override fun launchForkConfirm(work: suspend () -> Unit): Job = state.appScope.launch { work() }
    }
}

/**
 * Builds [TurnDispatchPorts] using only collaborators read during prompt preparation,
 * project opening, draft persistence, and send dispatch (no `Activity` coupling).
 */
internal fun buildRootTurnDispatchPorts(
    state: ChatState,
    api: Api,
    scope: CoroutineScope,
    prefs: SharedPreferences,
    accountKey: String,
    mobileActions: MobileActionChat?,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    taskAccess: TaskAccess,
    botPreferences: BotProfilePreferences,
    persistence: WorkspacePersistenceCoordinator,
    attachmentStore: ComposerAttachmentStore,
    wave2: Wave2WorkspaceController,
    foregroundReplies: ForegroundVoiceReplies,
    chatContracts: MutableMap<String, NativeChatContract>,
    preparePhonePromptSnapshot: suspend (
        settings: PhonePrompts,
        first: Boolean,
        onOrdinary: (PhonePromptPreview) -> Unit,
    ) -> PhonePromptPreview,
    effectiveLocaleResources: () -> Pair<Resources, HermesLocale>,
    sendGroup: (SessionState, String, List<ComposerAttachment>, Boolean, (Boolean) -> Unit) -> Boolean,
    inputHistoryFor: (SessionState) -> ComposerHistory?,
    handle401: (Int) -> Unit,
): TurnDispatchPorts {
    val hostSendGroup = sendGroup
    val hostInputHistoryFor = inputHistoryFor
    val hostHandle401 = handle401
    return object : TurnDispatchPorts {
        override val state: ChatState = state
        override val scope: CoroutineScope = scope
        override val prefs: SharedPreferences = prefs
        override val accountKey: String = accountKey
        override val mobileActions: MobileActionChat? = mobileActions

        override fun captureProjectOpeningGuard(opening: ProjectOpening): () -> Boolean {
            val owner = opening.project.profile
            val captured = botPreferences.prompts(owner)
            return { botPreferences.prompts(owner) == captured }
        }

        override fun persistWorkspace(
            sync: Boolean,
            editComposer: ((SharedPreferences.Editor) -> Unit)?,
        ): Boolean = persistence.persist(sync = sync, editComposer = editComposer)

        override fun sendGroup(
            s: SessionState,
            text: String,
            files: List<ComposerAttachment>,
            consumeDraft: Boolean,
            finishEdit: (Boolean) -> Unit,
        ): Boolean = hostSendGroup(s, text, files, consumeDraft, finishEdit)

        override fun inputHistoryFor(target: SessionState): ComposerHistory? = hostInputHistoryFor(target)

        override fun captureArtifactSource(s: SessionState): ReplyArtifactSource? =
            ReplyArtifactSource.capture(s, taskAccess, wave2.libraryIndex)

        override fun findSubmissionDraft(
            profile: String?,
            key: String,
            text: String,
            files: List<ComposerAttachment>,
            firstTurn: FirstTurnModel?,
        ): PendingDraft? = persistence.findSubmissionDraft(profile, key, text, files, firstTurn)

        override fun chatContract(profile: String?): NativeChatContract? = profile?.let(chatContracts::get)

        override fun setChatContract(
            profile: String,
            contract: NativeChatContract,
        ) {
            chatContracts[profile] = contract
        }

        override suspend fun preparePhonePrompt(
            session: SessionState,
            profile: String,
            first: Boolean,
            onOrdinary: (PhonePromptPreview, String?) -> Unit,
        ): PreparedPhonePrompt? {
            val settings = botPreferences.prompts(profile)
            val snapshot =
                preparePhonePromptSnapshot(settings, first) { preview ->
                    onOrdinary(preview, settings.snapshotFingerprint(first = false))
                }
            if (session.botProfile != profile || settings != botPreferences.prompts(profile)) return null
            return PreparedPhonePrompt(snapshot, settings.snapshotFingerprint(first), first)
        }

        override suspend fun prepareProjectOpening(
            opening: ProjectOpening,
            hasAttachments: Boolean,
            firstTurn: FirstTurnModel?,
            current: () -> Boolean,
            allowed: (NativeAttachment) -> Boolean,
        ): PreparedProjectSession {
            val (resources, activeLocale) = effectiveLocaleResources()
            return opening.prepare(
                api.nativeGateway,
                sprint.sessionControl,
                prefs,
                profiles,
                hasAttachments,
                firstTurn = firstTurn,
                current = current,
                allowed = allowed,
                resources = resources,
                locale = activeLocale,
            )
        }

        override fun persistNewSessionDraft(
            key: String,
            text: String,
            profile: String?,
            attachments: List<ComposerAttachment>,
            phonePrompt: String,
            phonePromptFingerprint: String?,
            phonePromptFirst: Boolean,
            locationUse: PhoneLocationPrecision?,
            fromQueue: Boolean,
            firstTurn: FirstTurnModel?,
            separateDraft: Boolean,
            onPersisted: (PendingDraft) -> Unit,
            editComposer: (SharedPreferences.Editor) -> Unit,
        ): Boolean =
            persistence.persistDraft(
                key,
                text,
                key,
                native = true,
                attachments = attachments,
                profile = profile,
                phonePrompt = phonePrompt,
                phonePromptFingerprint = phonePromptFingerprint,
                phonePromptFirst = phonePromptFirst,
                locationUse = locationUse,
                fromQueue = fromQueue,
                firstTurn = firstTurn,
                separateDraft = separateDraft,
                onPersisted = onPersisted,
                editComposer = editComposer,
            )

        override fun rememberSentAttachments(
            sessionKey: String,
            attachments: List<ComposerAttachment>,
            profile: String?,
        ) = sprint.rememberSentAttachments(sessionKey, attachments, attachmentStore, profile)

        override fun startedForegroundReply(
            s: SessionState,
            turn: LiveTurn,
            restoring: Boolean,
        ) = foregroundReplies.started(s, turn, restoring)

        override fun buildSingleQueueAction(
            s: SessionState,
            entry: QueuedPrompt,
        ): LocalQueueAction? {
            val location = taskAccess.locate(s) ?: return null
            return LocalQueueAction(
                target = location,
                queue = s.queue,
                operation = LocalQueueOperation.SendOne,
                entry = entry,
                route = taskAccess.routeEpoch,
                server = null,
            )
        }

        override fun handle401(genAtRequest: Int) = hostHandle401(genAtRequest)
    }
}

/**
 * Streamlined [buildRootTurnLivePolicy] overload reading router/history/reference owners from
 * [directoryOwner] and profile/session access callbacks from [access].
 */
internal fun buildRootTurnLivePolicy(
    isForegroundStarted: () -> Boolean,
    primaryBot: String?,
    dashboardAccount: DashboardAccount?,
    minimal: Boolean,
    state: ChatState,
    api: Api,
    navigation: MobileNavigation,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    taskAccess: TaskAccess,
    botPreferences: BotProfilePreferences,
    personalAccess: PersonalSessionAccess,
    wave2: Wave2WorkspaceController,
    groups: HostedGroups,
    access: RootSessionAccessPolicy,
    directoryOwner: SessionDirectoryObservationOwner,
    allowsPhoneLocation: (PhonePrompts, PhoneLocationPrecision) -> Boolean,
): TurnLivePolicySnapshot =
    buildRootTurnLivePolicy(
        isForegroundStarted = isForegroundStarted,
        primaryBot = primaryBot,
        dashboardAccount = dashboardAccount,
        minimal = minimal,
        state = state,
        api = api,
        navigation = navigation,
        profiles = profiles,
        sprint = sprint,
        taskAccess = taskAccess,
        directoryRouter = directoryOwner.directoryRouter,
        botPreferences = botPreferences,
        personalAccess = personalAccess,
        historyLoader = directoryOwner.historyLoader,
        wave2 = wave2,
        referenceAccess = directoryOwner.referenceAccess,
        groups = groups,
        canDisplayProfile = access::canDisplayProfile,
        canChat = access::canChat,
        isSessionDenied = access::isSessionDenied,
        crossesForkBoundary = access::crossesForkBoundary,
        canEditTarget = access::canEditTarget,
        roomSlot = access::roomSlot,
        allowsPhoneLocation = allowsPhoneLocation,
    )

/**
 * Streamlined [buildRootTurnSettlementPorts] overload reading `historyLoader` and
 * `foregroundReplies` from [directoryOwner]. Keeps [directoryPollingRef] explicit so
 * `turnOwnerKey` stays strictly separate from [directoryOwner].
 */
internal fun buildRootTurnSettlementPorts(
    accessGuard: RetirableTurnAccessGuard,
    ownerIdentity: () -> String,
    state: ChatState,
    api: Api,
    scope: CoroutineScope,
    prefs: SharedPreferences,
    accountKey: String,
    directoryPollingRef: AtomicReference<DirectoryPolling>,
    sprint: SprintWorkspaceController,
    taskAccess: TaskAccess,
    botPreferences: BotProfilePreferences,
    persistence: WorkspacePersistenceCoordinator,
    localSearch: LocalSessionSearch,
    workgroupStore: WorkgroupDraftStore,
    resultInbox: ResultInboxStore,
    wave2: Wave2WorkspaceController,
    parity: ParityRootState,
    directoryOwner: SessionDirectoryObservationOwner,
    captureSubagents: (SessionState, LiveTurn, NativeCompletion?) -> NativeSubagentCursor?,
    watchSubagents: (SessionState, Boolean) -> Unit,
    fetchTitle: (SessionState) -> Unit,
    handle401: (Int) -> Unit,
): TurnSettlementPorts =
    buildRootTurnSettlementPorts(
        accessGuard = accessGuard,
        ownerIdentity = ownerIdentity,
        state = state,
        api = api,
        scope = scope,
        prefs = prefs,
        accountKey = accountKey,
        directoryPollingRef = directoryPollingRef,
        sprint = sprint,
        taskAccess = taskAccess,
        botPreferences = botPreferences,
        historyLoader = directoryOwner.historyLoader,
        persistence = persistence,
        localSearch = localSearch,
        workgroupStore = workgroupStore,
        resultInbox = resultInbox,
        wave2 = wave2,
        parity = parity,
        foregroundReplies = directoryOwner.foregroundReplies,
        captureSubagents = captureSubagents,
        watchSubagents = watchSubagents,
        fetchTitle = fetchTitle,
        handle401 = handle401,
    )

/**
 * Streamlined [buildRootTurnConnectPorts] overload reading router/history/reconciler/reference
 * owners from [directoryOwner] and profile/alias access callbacks from [access].
 */
internal fun buildRootTurnConnectPorts(
    ownerIdentity: () -> String,
    state: ChatState,
    api: Api,
    scope: CoroutineScope,
    prefs: SharedPreferences,
    accountKey: String,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    taskAccess: TaskAccess,
    persistence: WorkspacePersistenceCoordinator,
    localSearch: LocalSessionSearch,
    attachmentStore: ComposerAttachmentStore,
    wave2: Wave2WorkspaceController,
    parity: ParityRootState,
    chatContracts: MutableMap<String, NativeChatContract>,
    access: RootSessionAccessPolicy,
    directoryOwner: SessionDirectoryObservationOwner,
    branchPrefs: (String?) -> SharedPreferences,
    captureSubagents: (SessionState, LiveTurn, NativeCompletion?) -> NativeSubagentCursor?,
    handle401: (Int) -> Unit,
): TurnConnectPorts =
    buildRootTurnConnectPorts(
        ownerIdentity = ownerIdentity,
        state = state,
        api = api,
        scope = scope,
        prefs = prefs,
        accountKey = accountKey,
        profiles = profiles,
        sprint = sprint,
        taskAccess = taskAccess,
        directoryRouter = directoryOwner.directoryRouter,
        historyLoader = directoryOwner.historyLoader,
        persistence = persistence,
        localSearch = localSearch,
        artifactReconciler = directoryOwner.artifactReconciler,
        attachmentStore = attachmentStore,
        wave2 = wave2,
        parity = parity,
        referenceAccess = directoryOwner.referenceAccess,
        chatContracts = chatContracts,
        canDisplayProfile = access::canDisplayProfile,
        sessionAliases = access::sessionAliases,
        branchPrefs = branchPrefs,
        captureSubagents = captureSubagents,
        handle401 = handle401,
    )

/**
 * Syncs [directoryPollingRef] (guarded by `!accessGuard.retired` inside settlement ports) and
 * publishes the latest read-only [TurnLivePolicySnapshot] on every recomposition, retiring
 * [orchestrator] strictly when leaving composition or changing `turnOwnerKey`.
 */
@Composable
internal fun TurnOrchestratorLifecycleEffect(
    directoryPollingRef: AtomicReference<DirectoryPolling>,
    directoryPolling: DirectoryPolling,
    orchestrator: TurnOrchestrator,
    buildPolicy: () -> TurnLivePolicySnapshot,
) {
    SideEffect {
        directoryPollingRef.set(directoryPolling)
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
): TurnOrchestrator {
    val accessGuard = RetirableTurnAccessGuard(state, state.authGeneration, initialPolicy)
    val ownerId = { accessGuard.dashboardAccount?.storage?.identity ?: accountKey }
    return TurnOrchestrator(
        access = accessGuard,
        settlementPorts = settlementPorts(accessGuard, ownerId),
        connectPorts = connectPorts(ownerId),
        dispatchPorts = dispatchPorts(),
    )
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

    fun chooseCardOption(
        s: SessionState,
        cardKey: String,
        card: AssistantCard.Choices,
        option: String,
        onSettled: (ChoiceSelectionOutcome) -> Unit,
    ): Boolean = orchestrator.chooseCardOption(s, cardKey, card, option, onSettled)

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

    fun toggleHistoryPart(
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
