package app.hermes.android

import android.content.SharedPreferences
import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/** Identity tuple controlling when [TurnOrchestrator] is recreated. */
internal data class TurnOwnerKey(
    val state: ChatState,
    val api: Api,
    val accountKey: String,
    val logged: Boolean,
    val authGeneration: Int,
    val gatewayAuthGeneration: Long,
    val dashboardAccount: DashboardAccount?,
)

/**
 * Builds the read-only [TurnLivePolicySnapshot] published from `SideEffect`.
 * Takes only narrow account handles plus UI-policy inputs (no `Activity`, no `Lifecycle`, no write sinks).
 */
internal fun buildRootTurnLivePolicy(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    directory: DirectoryReadHandle,
    collaboration: CollaborationStoresHandle,
    isForegroundStarted: () -> Boolean,
    navigation: MobileNavigation,
    allowsPhoneLocation: (PhonePrompts, PhoneLocationPrecision) -> Boolean,
): TurnLivePolicySnapshot =
    TurnLivePolicySnapshot(
        isActivityStarted = isForegroundStarted,
        primaryBot = workspace.primaryBot,
        dashboardAccount = identity.dashboardAccount,
        minimal = identity.minimal,
        canDisplayProfile = workspace.access::canDisplayProfile,
        canChat = workspace.access::canChat,
        isSessionDenied = workspace.access::isSessionDenied,
        isSessionHidden = { profile, sid -> workspace.taskAccess.sessionHidden(profile, sid) },
        isAttachmentHidden = { profile, attached -> workspace.taskAccess.attachmentHidden(profile, attached) },
        crossesForkBoundary = workspace.access::crossesForkBoundary,
        crossesDirectoryForkBoundary = { s ->
            directory.directoryOwner.directoryRouter
                .identityIndex()
                .crossesForkBoundary(s)
        },
        isDirectoryVerified = { workspace.profiles.directoryVerified },
        avatarGrant = { profile -> workspace.profiles.avatarGrant(profile) },
        canReceiveChat = { profile, grant -> workspace.profiles.canReceiveChat(profile, grant) },
        captureSessionEpoch = { key -> workspace.sprint.captureSessionEpoch(key) },
        isSessionEpochCurrent = { key, epoch -> workspace.sprint.isSessionEpochCurrent(key, epoch) },
        isServerQueueHeld = { key -> workspace.sprint.serverQueueHeld[key] == true },
        isServerQueueResuming = { key -> workspace.sprint.serverQueueResuming[key] == true },
        hasVerifiedWritableSource = { s ->
            s.hasVerifiedWritableSource(
                identity.state.directory,
                workspace.sprint.routinesSnapshots,
                workspace.sprint.archivedEntries.values
                    .flatten(),
                identity.state.knownForkLinks,
            )
        },
        canEditTarget = workspace.access::canEditTarget,
        hasGroupRoom = { s -> workspace.access.roomSlot(s)?.let(collaboration.groups::roomForDraft) != null },
        routeEpoch = { workspace.taskAccess.routeEpoch },
        isSingleEntryActive = { action, s ->
            action.active(
                workspace.taskAccess,
                s,
                workspace.sprint.serverQueueHeld[s.key] == true || workspace.sprint.serverQueueResuming[s.key] == true,
            )
        },
        isSingleEntryStillSending = { action, s, turn, attached ->
            action.stillSending(s, turn, workspace.taskAccess, attached)
        },
        mayDispatchRetryTicket = { ticket, attached -> ticket.mayDispatch(workspace.taskAccess, attached) },
        isDirectoryArchived = { s ->
            val index = directory.directoryOwner.directoryRouter.identityIndex()
            index.isArchived(s) || index.findDirectoryEntry(s)?.archived == true
        },
        isDirectoryDenied = { profile -> workspace.sprint.isDirectoryDenied(profile) },
        isProfileChatUnavailable = { profile -> profile in workspace.profiles.chatUnavailable },
        isAwaitingDirectoryCheck = { workspace.profiles.awaitingDirectoryCheck },
        isAwaitingRecovery = { s -> workspace.personalAccess.awaitingRecovery(s) },
        isHistoryProfileAllowed = { profile -> directory.directoryOwner.historyLoader.isProfileAllowed(profile) },
        isStructuredReplyAllowed = { workspace.wave2.hermesFeatures(identity.api).structuredReply },
        isReferenceAllowed = { selection -> directory.directoryOwner.referenceAccess.allowed(selection) },
        allowsPhoneLocation = { profile, locationUse ->
            allowsPhoneLocation(identity.botPreferences.prompts(profile), locationUse)
        },
        matchesPromptSnapshot = { profile, phonePrompt, fingerprint, first ->
            identity.botPreferences
                .prompts(profile)
                .matchesPromptSnapshot(phonePrompt, fingerprint, first)
        },
        isInChatDestination = { navigation.page == HomePage.Chat },
        isWorkspaceOpen = { navigation.workspace != null },
    )

/**
 * Builds [TurnSettlementPorts] using only collaborators read during commit, stop, review,
 * and `retryLast` settlement.
 */
internal fun notifyDirectoryPollingIfActive(
    accessGuard: RetirableTurnAccessGuard,
    directoryPolling: () -> DirectoryPolling,
    profile: String?,
) {
    if (!accessGuard.retired) directoryPolling().changed(profile)
}

internal fun buildRootTurnSettlementPorts(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    directory: DirectoryReadHandle,
    collaboration: CollaborationStoresHandle,
    accessGuard: RetirableTurnAccessGuard,
    ownerIdentity: () -> String,
    directoryPolling: () -> DirectoryPolling,
    parityProvider: () -> ParityRootState,
    handle401: (Int) -> Unit,
): TurnSettlementPorts {
    val hostHandle401 = handle401
    return object : TurnSettlementPorts {
        override val state: ChatState = identity.state
        override val scope: CoroutineScope = identity.scope
        override val prefs: SharedPreferences = identity.prefs
        override val ownerIdentity: () -> String = ownerIdentity

        override fun artifactSourceVerified(
            source: ReplyArtifactSource?,
            s: SessionState,
        ): ((ChatMsg) -> ChatMsg)? = source?.verified(s, workspace.taskAccess, workspace.wave2.libraryIndex)

        override fun searchInvalidationEpoch(storedSessionId: String): Long =
            directory.localSearch.sessionInvalidationEpoch(storedSessionId)

        override fun searchLocalSupersedeEpoch(storedSessionId: String): Long =
            directory.localSearch.sessionLocalSupersedeEpoch(storedSessionId)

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
            directory.directoryOwner.foregroundReplies.committed(s, turn, message)
            workspace.wave2.commitMoaProgressForRow(s.key, row)
            val indexedProfile = s.botProfile
            val indexedSid = s.historySessionId ?: s.sessionId
            if (!indexedProfile.isNullOrBlank() && !indexedSid.isNullOrBlank()) {
                val parity = parityProvider()
                workspace.wave2.indexSessionMessages(
                    indexedProfile,
                    indexedSid,
                    s.displayTitle,
                    listOf(message),
                    parity.receiveVerifiedTools(
                        identity.api,
                        workspace.taskAccess,
                        s,
                        workspace.wave2.libraryIndex,
                        live = true,
                    ),
                )
                val target = workspace.taskAccess.locate(s)
                identity.scope.launch {
                    parity.observeArtifacts(
                        identity.api,
                        workspace.taskAccess,
                        target,
                        s,
                        listOf(message),
                        workspace.wave2.libraryIndex,
                        live = true,
                    )
                }
            }
            if (searchEntry != null) {
                directory.localSearch.updateIndex(identity.state.appScope) {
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
            directory.localSearch.updateIndex(identity.state.appScope) {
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
        ): NativeSubagentCursor? = directory.directoryOwner.captureSubagents(s, turn, completion)

        override fun watchSubagents(
            s: SessionState,
            restart: Boolean,
        ) = directory.directoryOwner.watchSubagents(s, restart)

        override fun fetchTitle(s: SessionState) = directory.directoryOwner.fetchTitle(s)

        override fun rememberSentPhotos(
            profile: String,
            stored: String,
            uploadSession: String,
            referenceRow: Long,
            checkpoint: NativeCheckpoint,
            pendingText: String,
        ) {
            identity.api.sentPhotos()?.remember(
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
            collaboration.workgroupStore.rememberOriginals(collaboration.workgroupStore.sourceFor(s, reply), originalFiles)
        }

        override fun notifyDirectoryChanged(profile: String?) {
            notifyDirectoryPollingIfActive(accessGuard, directoryPolling, profile)
        }

        override fun completeRewindSubmittedRecovery(
            s: SessionState,
            submissionId: String,
        ) = workspace.sprint.completeRewindSubmittedRecovery(s, submissionId)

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
            parityProvider().errorRecoveryController.recoveries.record(
                workspace.taskAccess,
                s,
                ErrorSignal(
                    throwable = refusal,
                    httpStatus = (refusal as? ApiException)?.httpCode,
                    rawMessage = rawMessage,
                    requestId = submissionId,
                    partialState = executionState(turn, checkpoint, refusal != null, recoveredNotice != null),
                    isLocalRuntime = identity.api.phone != null,
                    isStreamingPhase = !turn.native?.admissionId.isNullOrBlank(),
                    serverOrigin =
                        identity.api.origin
                            .toString()
                            .trimEnd('/'),
                    accountId = identity.accountKey,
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
        ) = directory.resultInbox.captureTurn(s, turn, result)

        override fun startPromptSuggestions(
            s: SessionState,
            turn: LiveTurn,
            profile: String,
            canShow: () -> Boolean,
        ) {
            if (!workspace.wave2.hermesFeatures(identity.api).promptSuggestions) return
            val authGen = accessGuard.authGeneration
            val epoch = workspace.sprint.captureProfileEpoch(profile)
            val sessionEpoch = workspace.sprint.captureSessionEpoch(s.key)
            s.watchSuggestion(identity.state.appScope, turn) {
                canShow() && workspace.sprint.isSessionAllowed(authGen, profile, epoch, s.key, sessionEpoch)
            }
        }

        override fun persistWorkspace(
            sync: Boolean,
            editComposer: ((SharedPreferences.Editor) -> Unit)?,
        ): Boolean = workspace.persistence.persist(sync = sync, editComposer = editComposer)

        override fun clearDraft(
            slot: String,
            expected: PendingDraft,
        ) = workspace.persistence.clearDraft(slot, expected = expected)

        override fun findSubmissionDraft(
            profile: String?,
            key: String,
            text: String,
            files: List<ComposerAttachment>,
            firstTurn: FirstTurnModel?,
        ): PendingDraft? = workspace.persistence.findSubmissionDraft(profile, key, text, files, firstTurn)

        override fun clearTransferredDraft(
            original: PendingDraft?,
            profile: String?,
            key: String,
            text: String,
            files: List<ComposerAttachment>,
            firstTurn: FirstTurnModel?,
        ) = workspace.persistence.clearTransferredDraft(original, profile, key, text, files, firstTurn)

        override fun requestSessionHistory(
            s: SessionState,
            force: Boolean,
        ) = directory.directoryOwner.historyLoader.requestSessionHistory(s, force = force)

        override fun stopPhoneWork(
            owner: String,
            stopped: StopRecord,
        ): Boolean = identity.api.nativeGateway.stopPhoneWork(owner, stopped)

        override fun reviewObservedPrompt(
            s: SessionState,
            turn: LiveTurn,
            finish: (NativeCompletion) -> Unit,
            unauthorized: (Int) -> Unit,
        ): Boolean =
            s.reviewObservedPrompt(
                turn,
                identity.scope,
                workspace.taskAccess,
                workspace.sprint,
                finish = finish,
                unauthorized = unauthorized,
                coordinator = identity.state.turnExecution,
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
                scope = identity.scope,
                access = workspace.taskAccess,
                controller = workspace.sprint,
                manual = manual,
                persist = persist,
                finish = finish,
                unauthorized = unauthorized,
                coordinator = identity.state.turnExecution,
            )

        override fun serverQueueSupportsHold(sessionKey: String): Boolean = workspace.sprint.serverQueueSupportsHold[sessionKey] == true

        override fun markServerQueueTemporarilyHeld(sessionKey: String) {
            workspace.sprint.serverQueueHeld[sessionKey] = true
            workspace.sprint.serverQueueError[sessionKey] = TEMPORARY_HOLD_NOTICE
        }

        override fun evaluateRetryLast(
            s: SessionState,
            turn: LiveTurn,
            action: NativeRecoveryAction,
            request: RetryLastRequest,
        ): RetryLastPlan {
            val location = workspace.taskAccess.locate(s) ?: return RetryLastPlan.Ignore
            val recovery = parityProvider().errorRecoveryController
            val ticket =
                if (action == NativeRecoveryAction.BeforeAdmission) {
                    recovery.recoveries.ticket(s, workspace.taskAccess)
                } else {
                    null
                }
            return evaluateRetryLastPlan(
                session = s,
                turn = turn,
                currentSession = identity.state.current,
                action = action,
                request = request,
                isActionable = workspace.taskAccess.actionable(location) === s,
                maySubmit = workspace.taskAccess.maySubmit(location),
                matchesPromptSnapshot = { profile, phonePrompt, fingerprint, first ->
                    identity.botPreferences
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
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    directory: DirectoryReadHandle,
    collaboration: CollaborationStoresHandle,
    ownerIdentity: () -> String,
    parityProvider: () -> ParityRootState,
    handle401: (Int) -> Unit,
): TurnConnectPorts {
    val hostHandle401 = handle401
    return object : TurnConnectPorts {
        override val state: ChatState = identity.state
        override val scope: CoroutineScope = identity.scope
        override val prefs: SharedPreferences = identity.prefs
        override val accountKey: String = identity.accountKey
        override val ownerIdentity: () -> String = ownerIdentity

        override fun gatewayAuthGeneration(profile: String): Long =
            identity.api.nativeGateway
                .withProfile(profile)
                .authenticationGeneration

        override suspend fun openGateway(
            profile: String,
            expectedAuthentication: Long,
            reconnect: NativeReplayCursor?,
        ): NativeGatewayConnection =
            identity.api.nativeGateway.withProfile(profile).open(
                expectedAuthentication = expectedAuthentication,
                reconnect = reconnect,
            )

        override fun socketRouteEpoch(profile: String): Long = identity.api.services.epochFor(identity.api.services.socket(profile))

        override fun checkUserOpening(
            profile: String,
            sessionId: String,
        ) = workspace.sprint.checkUserOpening(profile, sessionId)

        override suspend fun requireAuthorized(profile: String) {
            workspace.profiles.requireAuthorized(profile)
        }

        override fun onContractObserved(
            profile: String,
            contract: NativeChatContract,
        ) {
            workspace.chatContracts[profile] = contract
            if (contract != NativeChatContract.SessionAuthority) {
                workspace.sprint.clearPrivateAuthorityCachesForProfile(profile)
            }
        }

        override fun quarantineForkSession(s: SessionState) = workspace.persistence.quarantineForkSession(s)

        override fun sessionAliases(
            profile: String,
            id: String?,
        ): Set<String> = workspace.access.sessionAliases(profile, id)

        override fun reanchorArtifactSource(
            existing: ReplyArtifactSource?,
            s: SessionState,
            attached: NativeAttachment,
            requestedId: String?,
            aliases: Set<String>,
        ): ReplyArtifactSource? =
            directory.directoryOwner.artifactReconciler.reanchorAfterAttachment(
                existing = existing,
                session = s,
                attached = attached,
                requestedId = requestedId,
                aliases = aliases,
                access = workspace.taskAccess,
                allowCaptureAfterVerifiedResume = true,
            )

        override fun captureArtifactSource(s: SessionState): ReplyArtifactSource? =
            ReplyArtifactSource.capture(s, workspace.taskAccess, workspace.wave2.libraryIndex)

        override fun recordAttachmentSnapshot(
            sessionKey: String,
            attached: NativeAttachment,
            profile: String,
        ) = workspace.sprint.recordAttachmentSnapshot(sessionKey, attached, profile)

        override fun seedSessionParameters(
            sessionKey: String,
            profile: String,
            attached: NativeAttachment,
            firstTurn: FirstTurnModel?,
            firstTurnVerified: Boolean,
        ) = workspace.sprint.seedSessionParametersFromAttachment(
            sessionKey,
            profile,
            attached,
            firstTurn,
            firstTurnVerified,
        )

        override fun searchInvalidationEpoch(storedSessionId: String): Long =
            directory.localSearch.sessionInvalidationEpoch(storedSessionId)

        override fun searchLocalSupersedeEpoch(storedSessionId: String): Long =
            directory.localSearch.sessionLocalSupersedeEpoch(storedSessionId)

        override fun recordLocalSearchAccepted(
            entry: DirectorySession,
            accepted: ChatMsg,
            expectedEpoch: Long?,
            expectedSupersede: Long?,
        ) {
            directory.localSearch.updateIndex(identity.state.appScope) {
                recordLocal(
                    entry,
                    listOf(accepted),
                    expectedInvalidationEpoch = expectedEpoch,
                    expectedLocalSupersedeEpoch = expectedSupersede,
                )
            }
        }

        override fun persistWorkspace(sync: Boolean): Boolean = workspace.persistence.persist(sync = sync)

        override fun clearTransferredDraft(
            original: PendingDraft?,
            profile: String?,
            key: String,
            text: String,
            files: List<ComposerAttachment>,
            firstTurn: FirstTurnModel?,
        ) = workspace.persistence.clearTransferredDraft(original, profile, key, text, files, firstTurn)

        override fun observeRelay(
            attached: NativeAttachment,
            profile: String,
        ): RelayWindow? =
            if (identity.api.phone != null) {
                runCatching { identity.api.observeRelay(identity.state.appScope, attached, profile) }.getOrNull()
            } else {
                null
            }

        override fun readAttachment(attachment: ComposerAttachment): ByteArray = collaboration.attachmentStore.read(attachment)

        override suspend fun verifyPlacement(
            placement: ProjectPlacement,
            profile: String,
            attached: NativeAttachment,
            check: () -> Unit,
        ) = placement.verify(profile, attached, workspace.sprint.sessionControl, check)

        override suspend fun checkReferences(
            selection: ReferenceSelection,
            destination: ReferenceTarget,
            connection: NativeGatewayConnection,
        ) = directory.directoryOwner.referenceAccess.check(selection, destination, connection)

        override fun captureSubagents(
            s: SessionState,
            turn: LiveTurn,
        ) {
            directory.directoryOwner.captureSubagents(s, turn, null).let { }
        }

        override fun markRewindSubmissionAccepted(
            s: SessionState,
            submissionId: String,
            admissionId: String,
        ) = workspace.sprint.markRewindSubmissionAccepted(s, submissionId, admissionId)

        override fun requestSessionHistory(
            s: SessionState,
            force: Boolean,
        ) = directory.directoryOwner.historyLoader.requestSessionHistory(s, force = force)

        override fun handle401(genAtRequest: Int) = hostHandle401(genAtRequest)

        override fun reportChatRouteFailure(
            profile: String,
            error: Exception,
            creating: Boolean,
            expectedGrant: Long,
        ) = workspace.profiles.reportChatRouteFailure(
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
            parityProvider().errorRecoveryController.recoveries.record(
                workspace.taskAccess,
                s,
                ErrorSignal(
                    throwable = error,
                    httpStatus = failure?.httpCode?.takeIf { it > 0 },
                    headers = failure?.retryAfterHeader?.let { mapOf("Retry-After" to it) }.orEmpty(),
                    serverOrigin =
                        identity.api.origin
                            .toString()
                            .trimEnd('/'),
                    accountId = identity.accountKey,
                    botProfile = s.botProfile,
                    sessionId = s.sessionId ?: s.key,
                    requestId = submissionId,
                    isLocalRuntime = identity.api.phone != null,
                    partialState = executionState(turn, pending, safe, draftRetained = true),
                ),
                RecoveryKind.Submission,
            )
        }

        override fun clearRevokedSession(s: SessionState) {
            clearRevokedProfileHistory(
                listOf(s),
                workspace.profiles.awaitingDirectoryCheck,
                identity.state.turnExecution,
                workspace.access::canDisplayProfile,
            )
        }

        override fun mergeResolvedAliasShell(
            s: SessionState,
            same: SessionState,
            cancelDuplicate: (SessionState) -> Unit,
        ): String? =
            directory.directoryOwner.directoryRouter
                .mergeResolvedAliasShell(s, same, cancelDuplicate)
                .removedDuplicateKey

        override fun branchPrefs(profile: String?): SharedPreferences = identity.branchPrefs(profile)

        override fun launchForkConfirm(work: suspend () -> Unit): Job = identity.state.appScope.launch { work() }
    }
}

/**
 * Builds [TurnDispatchPorts] using narrow account handles and a dynamic [mobileActionsProvider]
 * so recomposing `MobileActionChat` never leaves a stale capture inside [TurnDispatchController].
 */
internal fun buildRootTurnDispatchPorts(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    directory: DirectoryReadHandle,
    collaboration: CollaborationStoresHandle,
    mobileActionsProvider: () -> MobileActionChat?,
    preparePhonePromptSnapshot: suspend (
        settings: PhonePrompts,
        first: Boolean,
        onOrdinary: (PhonePromptPreview) -> Unit,
    ) -> PhonePromptPreview,
    effectiveLocaleResources: () -> Pair<Resources, HermesLocale>,
    sendGroup: (SessionState, String, List<ComposerAttachment>, Boolean, (Boolean) -> Unit) -> Boolean,
    handle401: (Int) -> Unit,
): TurnDispatchPorts {
    val hostSendGroup = sendGroup
    val hostHandle401 = handle401
    return object : TurnDispatchPorts {
        override val state: ChatState = identity.state
        override val scope: CoroutineScope = identity.scope
        override val prefs: SharedPreferences = identity.prefs
        override val accountKey: String = identity.accountKey
        override val mobileActions: MobileActionChat?
            get() = mobileActionsProvider()

        override fun captureProjectOpeningGuard(opening: ProjectOpening): () -> Boolean {
            val owner = opening.project.profile
            val captured = identity.botPreferences.prompts(owner)
            return { identity.botPreferences.prompts(owner) == captured }
        }

        override fun persistWorkspace(
            sync: Boolean,
            editComposer: ((SharedPreferences.Editor) -> Unit)?,
        ): Boolean = workspace.persistence.persist(sync = sync, editComposer = editComposer)

        override fun sendGroup(
            s: SessionState,
            text: String,
            files: List<ComposerAttachment>,
            consumeDraft: Boolean,
            finishEdit: (Boolean) -> Unit,
        ): Boolean = hostSendGroup(s, text, files, consumeDraft, finishEdit)

        override fun inputHistoryFor(target: SessionState): ComposerHistory? = workspace.access.inputHistoryFor(target)

        override fun captureArtifactSource(s: SessionState): ReplyArtifactSource? =
            ReplyArtifactSource.capture(s, workspace.taskAccess, workspace.wave2.libraryIndex)

        override fun findSubmissionDraft(
            profile: String?,
            key: String,
            text: String,
            files: List<ComposerAttachment>,
            firstTurn: FirstTurnModel?,
        ): PendingDraft? = workspace.persistence.findSubmissionDraft(profile, key, text, files, firstTurn)

        override fun chatContract(profile: String?): NativeChatContract? = profile?.let(workspace.chatContracts::get)

        override fun setChatContract(
            profile: String,
            contract: NativeChatContract,
        ) {
            workspace.chatContracts[profile] = contract
        }

        override suspend fun preparePhonePrompt(
            session: SessionState,
            profile: String,
            first: Boolean,
            onOrdinary: (PhonePromptPreview, String?) -> Unit,
        ): PreparedPhonePrompt? {
            val settings = identity.botPreferences.prompts(profile)
            val snapshot =
                preparePhonePromptSnapshot(settings, first) { preview ->
                    onOrdinary(preview, settings.snapshotFingerprint(first = false))
                }
            if (session.botProfile != profile || settings != identity.botPreferences.prompts(profile)) return null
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
                identity.api.nativeGateway,
                workspace.sprint.sessionControl,
                identity.prefs,
                workspace.profiles,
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
            workspace.persistence.persistDraft(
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
        ) = workspace.sprint.rememberSentAttachments(sessionKey, attachments, collaboration.attachmentStore, profile)

        override fun startedForegroundReply(
            s: SessionState,
            turn: LiveTurn,
            restoring: Boolean,
        ) = directory.directoryOwner.foregroundReplies.started(s, turn, restoring)

        override fun buildSingleQueueAction(
            s: SessionState,
            entry: QueuedPrompt,
        ): LocalQueueAction? {
            val location = workspace.taskAccess.locate(s) ?: return null
            return LocalQueueAction(
                target = location,
                queue = s.queue,
                operation = LocalQueueOperation.SendOne,
                entry = entry,
                route = workspace.taskAccess.routeEpoch,
                server = null,
            )
        }

        override fun handle401(genAtRequest: Int) = hostHandle401(genAtRequest)
    }
}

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
                            if (!identity.state.logged ||
                                identity.state.authGeneration != turnOwnerKey.authGeneration ||
                                identity.api.nativeGateway.authenticationGeneration != turnOwnerKey.gatewayAuthGeneration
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
