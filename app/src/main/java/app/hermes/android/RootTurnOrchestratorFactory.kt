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

/** Identity tuple controlling when [TurnOrchestrator] and `directoryPollingRef` are recreated. */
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
 * Takes only [RootAccountRuntime] plus UI-policy inputs (no `Activity`, no `Lifecycle`, no write sinks).
 */
internal fun buildRootTurnLivePolicy(
    runtime: RootAccountRuntime,
    isForegroundStarted: () -> Boolean,
    minimal: Boolean,
    navigation: MobileNavigation,
    allowsPhoneLocation: (PhonePrompts, PhoneLocationPrecision) -> Boolean,
): TurnLivePolicySnapshot =
    TurnLivePolicySnapshot(
        isActivityStarted = isForegroundStarted,
        primaryBot = runtime.primaryBot,
        dashboardAccount = runtime.dashboardAccount,
        minimal = minimal,
        canDisplayProfile = runtime.access::canDisplayProfile,
        canChat = runtime.access::canChat,
        isSessionDenied = runtime.access::isSessionDenied,
        isSessionHidden = { profile, sid -> runtime.taskAccess.sessionHidden(profile, sid) },
        isAttachmentHidden = { profile, attached -> runtime.taskAccess.attachmentHidden(profile, attached) },
        crossesForkBoundary = runtime.access::crossesForkBoundary,
        crossesDirectoryForkBoundary = { s ->
            runtime.directoryOwner.directoryRouter
                .identityIndex()
                .crossesForkBoundary(s)
        },
        isDirectoryVerified = { runtime.profiles.directoryVerified },
        avatarGrant = { profile -> runtime.profiles.avatarGrant(profile) },
        canReceiveChat = { profile, grant -> runtime.profiles.canReceiveChat(profile, grant) },
        captureSessionEpoch = { key -> runtime.sprint.captureSessionEpoch(key) },
        isSessionEpochCurrent = { key, epoch -> runtime.sprint.isSessionEpochCurrent(key, epoch) },
        isServerQueueHeld = { key -> runtime.sprint.serverQueueHeld[key] == true },
        isServerQueueResuming = { key -> runtime.sprint.serverQueueResuming[key] == true },
        hasVerifiedWritableSource = { s ->
            s.hasVerifiedWritableSource(
                runtime.state.directory,
                runtime.sprint.routinesSnapshots,
                runtime.sprint.archivedEntries.values
                    .flatten(),
                runtime.state.knownForkLinks,
            )
        },
        canEditTarget = runtime.access::canEditTarget,
        hasGroupRoom = { s -> runtime.access.roomSlot(s)?.let(runtime.groups::roomForDraft) != null },
        routeEpoch = { runtime.taskAccess.routeEpoch },
        isSingleEntryActive = { action, s ->
            action.active(
                runtime.taskAccess,
                s,
                runtime.sprint.serverQueueHeld[s.key] == true || runtime.sprint.serverQueueResuming[s.key] == true,
            )
        },
        isSingleEntryStillSending = { action, s, turn, attached ->
            action.stillSending(s, turn, runtime.taskAccess, attached)
        },
        mayDispatchRetryTicket = { ticket, attached -> ticket.mayDispatch(runtime.taskAccess, attached) },
        isDirectoryArchived = { s ->
            val index = runtime.directoryOwner.directoryRouter.identityIndex()
            index.isArchived(s) || index.findDirectoryEntry(s)?.archived == true
        },
        isDirectoryDenied = { profile -> runtime.sprint.isDirectoryDenied(profile) },
        isProfileChatUnavailable = { profile -> profile in runtime.profiles.chatUnavailable },
        isAwaitingDirectoryCheck = { runtime.profiles.awaitingDirectoryCheck },
        isAwaitingRecovery = { s -> runtime.personalAccess.awaitingRecovery(s) },
        isHistoryProfileAllowed = { profile -> runtime.directoryOwner.historyLoader.isProfileAllowed(profile) },
        isStructuredReplyAllowed = { runtime.wave2.hermesFeatures(runtime.api).structuredReply },
        isReferenceAllowed = { selection -> runtime.directoryOwner.referenceAccess.allowed(selection) },
        allowsPhoneLocation = { profile, locationUse ->
            allowsPhoneLocation(runtime.botPreferences.prompts(profile), locationUse)
        },
        matchesPromptSnapshot = { profile, phonePrompt, fingerprint, first ->
            runtime.botPreferences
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
    directoryPollingRef: AtomicReference<DirectoryPolling>,
    profile: String?,
) {
    if (!accessGuard.retired) directoryPollingRef.get().changed(profile)
}

internal fun buildRootTurnSettlementPorts(
    runtime: RootAccountRuntime,
    accessGuard: RetirableTurnAccessGuard,
    ownerIdentity: () -> String,
    prefs: SharedPreferences,
    directoryPollingRef: AtomicReference<DirectoryPolling>,
    parityProvider: () -> ParityRootState,
    handle401: (Int) -> Unit,
): TurnSettlementPorts {
    val hostHandle401 = handle401
    return object : TurnSettlementPorts {
        override val state: ChatState = runtime.state
        override val scope: CoroutineScope = runtime.scope
        override val prefs: SharedPreferences = prefs
        override val ownerIdentity: () -> String = ownerIdentity

        override fun artifactSourceVerified(
            source: ReplyArtifactSource?,
            s: SessionState,
        ): ((ChatMsg) -> ChatMsg)? = source?.verified(s, runtime.taskAccess, runtime.wave2.libraryIndex)

        override fun searchInvalidationEpoch(storedSessionId: String): Long = runtime.localSearch.sessionInvalidationEpoch(storedSessionId)

        override fun searchLocalSupersedeEpoch(storedSessionId: String): Long =
            runtime.localSearch.sessionLocalSupersedeEpoch(storedSessionId)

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
            runtime.directoryOwner.foregroundReplies.committed(s, turn, message)
            runtime.wave2.commitMoaProgressForRow(s.key, row)
            val indexedProfile = s.botProfile
            val indexedSid = s.historySessionId ?: s.sessionId
            if (!indexedProfile.isNullOrBlank() && !indexedSid.isNullOrBlank()) {
                val parity = parityProvider()
                runtime.wave2.indexSessionMessages(
                    indexedProfile,
                    indexedSid,
                    s.displayTitle,
                    listOf(message),
                    parity.receiveVerifiedTools(
                        runtime.api,
                        runtime.taskAccess,
                        s,
                        runtime.wave2.libraryIndex,
                        live = true,
                    ),
                )
                val target = runtime.taskAccess.locate(s)
                runtime.scope.launch {
                    parity.observeArtifacts(
                        runtime.api,
                        runtime.taskAccess,
                        target,
                        s,
                        listOf(message),
                        runtime.wave2.libraryIndex,
                        live = true,
                    )
                }
            }
            if (searchEntry != null) {
                runtime.localSearch.updateIndex(runtime.state.appScope) {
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
            runtime.localSearch.updateIndex(runtime.state.appScope) {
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
        ): NativeSubagentCursor? = runtime.directoryOwner.captureSubagents(s, turn, completion)

        override fun watchSubagents(
            s: SessionState,
            restart: Boolean,
        ) = runtime.directoryOwner.watchSubagents(s, restart)

        override fun fetchTitle(s: SessionState) = runtime.directoryOwner.fetchTitle(s)

        override fun rememberSentPhotos(
            profile: String,
            stored: String,
            uploadSession: String,
            referenceRow: Long,
            checkpoint: NativeCheckpoint,
            pendingText: String,
        ) {
            runtime.api.sentPhotos()?.remember(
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
            runtime.workgroupStore.rememberOriginals(runtime.workgroupStore.sourceFor(s, reply), originalFiles)
        }

        override fun notifyDirectoryChanged(profile: String?) {
            notifyDirectoryPollingIfActive(accessGuard, directoryPollingRef, profile)
        }

        override fun completeRewindSubmittedRecovery(
            s: SessionState,
            submissionId: String,
        ) = runtime.sprint.completeRewindSubmittedRecovery(s, submissionId)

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
                runtime.taskAccess,
                s,
                ErrorSignal(
                    throwable = refusal,
                    httpStatus = (refusal as? ApiException)?.httpCode,
                    rawMessage = rawMessage,
                    requestId = submissionId,
                    partialState = executionState(turn, checkpoint, refusal != null, recoveredNotice != null),
                    isLocalRuntime = runtime.api.phone != null,
                    isStreamingPhase = !turn.native?.admissionId.isNullOrBlank(),
                    serverOrigin =
                        runtime.api.origin
                            .toString()
                            .trimEnd('/'),
                    accountId = runtime.accountKey,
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
        ) = runtime.resultInbox.captureTurn(s, turn, result)

        override fun startPromptSuggestions(
            s: SessionState,
            turn: LiveTurn,
            profile: String,
            canShow: () -> Boolean,
        ) {
            if (!runtime.wave2.hermesFeatures(runtime.api).promptSuggestions) return
            val authGen = accessGuard.authGeneration
            val epoch = runtime.sprint.captureProfileEpoch(profile)
            val sessionEpoch = runtime.sprint.captureSessionEpoch(s.key)
            s.watchSuggestion(runtime.state.appScope, turn) {
                canShow() && runtime.sprint.isSessionAllowed(authGen, profile, epoch, s.key, sessionEpoch)
            }
        }

        override fun persistWorkspace(
            sync: Boolean,
            editComposer: ((SharedPreferences.Editor) -> Unit)?,
        ): Boolean = runtime.persistence.persist(sync = sync, editComposer = editComposer)

        override fun clearDraft(
            slot: String,
            expected: PendingDraft,
        ) = runtime.persistence.clearDraft(slot, expected = expected)

        override fun findSubmissionDraft(
            profile: String?,
            key: String,
            text: String,
            files: List<ComposerAttachment>,
            firstTurn: FirstTurnModel?,
        ): PendingDraft? = runtime.persistence.findSubmissionDraft(profile, key, text, files, firstTurn)

        override fun clearTransferredDraft(
            original: PendingDraft?,
            profile: String?,
            key: String,
            text: String,
            files: List<ComposerAttachment>,
            firstTurn: FirstTurnModel?,
        ) = runtime.persistence.clearTransferredDraft(original, profile, key, text, files, firstTurn)

        override fun requestSessionHistory(
            s: SessionState,
            force: Boolean,
        ) = runtime.directoryOwner.historyLoader.requestSessionHistory(s, force = force)

        override fun stopPhoneWork(
            owner: String,
            stopped: StopRecord,
        ): Boolean = runtime.api.nativeGateway.stopPhoneWork(owner, stopped)

        override fun reviewObservedPrompt(
            s: SessionState,
            turn: LiveTurn,
            finish: (NativeCompletion) -> Unit,
            unauthorized: (Int) -> Unit,
        ): Boolean =
            s.reviewObservedPrompt(
                turn,
                runtime.scope,
                runtime.taskAccess,
                runtime.sprint,
                finish = finish,
                unauthorized = unauthorized,
                coordinator = runtime.state.turnExecution,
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
                scope = runtime.scope,
                access = runtime.taskAccess,
                controller = runtime.sprint,
                manual = manual,
                persist = persist,
                finish = finish,
                unauthorized = unauthorized,
                coordinator = runtime.state.turnExecution,
            )

        override fun serverQueueSupportsHold(sessionKey: String): Boolean = runtime.sprint.serverQueueSupportsHold[sessionKey] == true

        override fun markServerQueueTemporarilyHeld(sessionKey: String) {
            runtime.sprint.serverQueueHeld[sessionKey] = true
            runtime.sprint.serverQueueError[sessionKey] = TEMPORARY_HOLD_NOTICE
        }

        override fun evaluateRetryLast(
            s: SessionState,
            turn: LiveTurn,
            action: NativeRecoveryAction,
            request: RetryLastRequest,
        ): RetryLastPlan {
            val location = runtime.taskAccess.locate(s) ?: return RetryLastPlan.Ignore
            val recovery = parityProvider().errorRecoveryController
            val ticket =
                if (action == NativeRecoveryAction.BeforeAdmission) {
                    recovery.recoveries.ticket(s, runtime.taskAccess)
                } else {
                    null
                }
            return evaluateRetryLastPlan(
                session = s,
                turn = turn,
                currentSession = runtime.state.current,
                action = action,
                request = request,
                isActionable = runtime.taskAccess.actionable(location) === s,
                maySubmit = runtime.taskAccess.maySubmit(location),
                matchesPromptSnapshot = { profile, phonePrompt, fingerprint, first ->
                    runtime.botPreferences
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
    runtime: RootAccountRuntime,
    ownerIdentity: () -> String,
    prefs: SharedPreferences,
    parityProvider: () -> ParityRootState,
    handle401: (Int) -> Unit,
): TurnConnectPorts {
    val hostHandle401 = handle401
    return object : TurnConnectPorts {
        override val state: ChatState = runtime.state
        override val scope: CoroutineScope = runtime.scope
        override val prefs: SharedPreferences = prefs
        override val accountKey: String = runtime.accountKey
        override val ownerIdentity: () -> String = ownerIdentity

        override fun gatewayAuthGeneration(profile: String): Long =
            runtime.api.nativeGateway
                .withProfile(profile)
                .authenticationGeneration

        override suspend fun openGateway(
            profile: String,
            expectedAuthentication: Long,
            reconnect: NativeReplayCursor?,
        ): NativeGatewayConnection =
            runtime.api.nativeGateway.withProfile(profile).open(
                expectedAuthentication = expectedAuthentication,
                reconnect = reconnect,
            )

        override fun socketRouteEpoch(profile: String): Long = runtime.api.services.epochFor(runtime.api.services.socket(profile))

        override fun checkUserOpening(
            profile: String,
            sessionId: String,
        ) = runtime.sprint.checkUserOpening(profile, sessionId)

        override suspend fun requireAuthorized(profile: String) {
            runtime.profiles.requireAuthorized(profile)
        }

        override fun onContractObserved(
            profile: String,
            contract: NativeChatContract,
        ) {
            runtime.chatContracts[profile] = contract
            if (contract != NativeChatContract.SessionAuthority) {
                runtime.sprint.clearPrivateAuthorityCachesForProfile(profile)
            }
        }

        override fun quarantineForkSession(s: SessionState) = runtime.persistence.quarantineForkSession(s)

        override fun sessionAliases(
            profile: String,
            id: String?,
        ): Set<String> = runtime.access.sessionAliases(profile, id)

        override fun reanchorArtifactSource(
            existing: ReplyArtifactSource?,
            s: SessionState,
            attached: NativeAttachment,
            requestedId: String?,
            aliases: Set<String>,
        ): ReplyArtifactSource? =
            runtime.directoryOwner.artifactReconciler.reanchorAfterAttachment(
                existing = existing,
                session = s,
                attached = attached,
                requestedId = requestedId,
                aliases = aliases,
                access = runtime.taskAccess,
                allowCaptureAfterVerifiedResume = true,
            )

        override fun captureArtifactSource(s: SessionState): ReplyArtifactSource? =
            ReplyArtifactSource.capture(s, runtime.taskAccess, runtime.wave2.libraryIndex)

        override fun recordAttachmentSnapshot(
            sessionKey: String,
            attached: NativeAttachment,
            profile: String,
        ) = runtime.sprint.recordAttachmentSnapshot(sessionKey, attached, profile)

        override fun seedSessionParameters(
            sessionKey: String,
            profile: String,
            attached: NativeAttachment,
            firstTurn: FirstTurnModel?,
            firstTurnVerified: Boolean,
        ) = runtime.sprint.seedSessionParametersFromAttachment(
            sessionKey,
            profile,
            attached,
            firstTurn,
            firstTurnVerified,
        )

        override fun searchInvalidationEpoch(storedSessionId: String): Long = runtime.localSearch.sessionInvalidationEpoch(storedSessionId)

        override fun searchLocalSupersedeEpoch(storedSessionId: String): Long =
            runtime.localSearch.sessionLocalSupersedeEpoch(storedSessionId)

        override fun recordLocalSearchAccepted(
            entry: DirectorySession,
            accepted: ChatMsg,
            expectedEpoch: Long?,
            expectedSupersede: Long?,
        ) {
            runtime.localSearch.updateIndex(runtime.state.appScope) {
                recordLocal(
                    entry,
                    listOf(accepted),
                    expectedInvalidationEpoch = expectedEpoch,
                    expectedLocalSupersedeEpoch = expectedSupersede,
                )
            }
        }

        override fun persistWorkspace(sync: Boolean): Boolean = runtime.persistence.persist(sync = sync)

        override fun clearTransferredDraft(
            original: PendingDraft?,
            profile: String?,
            key: String,
            text: String,
            files: List<ComposerAttachment>,
            firstTurn: FirstTurnModel?,
        ) = runtime.persistence.clearTransferredDraft(original, profile, key, text, files, firstTurn)

        override fun observeRelay(
            attached: NativeAttachment,
            profile: String,
        ): RelayWindow? =
            if (runtime.api.phone != null) {
                runCatching { runtime.api.observeRelay(runtime.state.appScope, attached, profile) }.getOrNull()
            } else {
                null
            }

        override fun readAttachment(attachment: ComposerAttachment): ByteArray = runtime.attachmentStore.read(attachment)

        override suspend fun verifyPlacement(
            placement: ProjectPlacement,
            profile: String,
            attached: NativeAttachment,
            check: () -> Unit,
        ) = placement.verify(profile, attached, runtime.sprint.sessionControl, check)

        override suspend fun checkReferences(
            selection: ReferenceSelection,
            destination: ReferenceTarget,
            connection: NativeGatewayConnection,
        ) = runtime.directoryOwner.referenceAccess.check(selection, destination, connection)

        override fun captureSubagents(
            s: SessionState,
            turn: LiveTurn,
        ) {
            runtime.directoryOwner.captureSubagents(s, turn, null).let { }
        }

        override fun markRewindSubmissionAccepted(
            s: SessionState,
            submissionId: String,
            admissionId: String,
        ) = runtime.sprint.markRewindSubmissionAccepted(s, submissionId, admissionId)

        override fun requestSessionHistory(
            s: SessionState,
            force: Boolean,
        ) = runtime.directoryOwner.historyLoader.requestSessionHistory(s, force = force)

        override fun handle401(genAtRequest: Int) = hostHandle401(genAtRequest)

        override fun reportChatRouteFailure(
            profile: String,
            error: Exception,
            creating: Boolean,
            expectedGrant: Long,
        ) = runtime.profiles.reportChatRouteFailure(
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
                runtime.taskAccess,
                s,
                ErrorSignal(
                    throwable = error,
                    httpStatus = failure?.httpCode?.takeIf { it > 0 },
                    headers = failure?.retryAfterHeader?.let { mapOf("Retry-After" to it) }.orEmpty(),
                    serverOrigin =
                        runtime.api.origin
                            .toString()
                            .trimEnd('/'),
                    accountId = runtime.accountKey,
                    botProfile = s.botProfile,
                    sessionId = s.sessionId ?: s.key,
                    requestId = submissionId,
                    isLocalRuntime = runtime.api.phone != null,
                    partialState = executionState(turn, pending, safe, draftRetained = true),
                ),
                RecoveryKind.Submission,
            )
        }

        override fun clearRevokedSession(s: SessionState) {
            clearRevokedProfileHistory(
                listOf(s),
                runtime.profiles.awaitingDirectoryCheck,
                runtime.state.turnExecution,
                runtime.access::canDisplayProfile,
            )
        }

        override fun mergeResolvedAliasShell(
            s: SessionState,
            same: SessionState,
            cancelDuplicate: (SessionState) -> Unit,
        ): String? =
            runtime.directoryOwner.directoryRouter
                .mergeResolvedAliasShell(s, same, cancelDuplicate)
                .removedDuplicateKey

        override fun branchPrefs(profile: String?): SharedPreferences = runtime.branchPrefs(profile)

        override fun launchForkConfirm(work: suspend () -> Unit): Job = runtime.state.appScope.launch { work() }
    }
}

/**
 * Builds [TurnDispatchPorts] using [runtime] collaborators and a dynamic [mobileActionsProvider]
 * so recomposing `MobileActionChat` never leaves a stale capture inside [TurnDispatchController].
 */
internal fun buildRootTurnDispatchPorts(
    runtime: RootAccountRuntime,
    prefs: SharedPreferences,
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
        override val state: ChatState = runtime.state
        override val scope: CoroutineScope = runtime.scope
        override val prefs: SharedPreferences = prefs
        override val accountKey: String = runtime.accountKey
        override val mobileActions: MobileActionChat?
            get() = mobileActionsProvider()

        override fun captureProjectOpeningGuard(opening: ProjectOpening): () -> Boolean {
            val owner = opening.project.profile
            val captured = runtime.botPreferences.prompts(owner)
            return { runtime.botPreferences.prompts(owner) == captured }
        }

        override fun persistWorkspace(
            sync: Boolean,
            editComposer: ((SharedPreferences.Editor) -> Unit)?,
        ): Boolean = runtime.persistence.persist(sync = sync, editComposer = editComposer)

        override fun sendGroup(
            s: SessionState,
            text: String,
            files: List<ComposerAttachment>,
            consumeDraft: Boolean,
            finishEdit: (Boolean) -> Unit,
        ): Boolean = hostSendGroup(s, text, files, consumeDraft, finishEdit)

        override fun inputHistoryFor(target: SessionState): ComposerHistory? = runtime.access.inputHistoryFor(target)

        override fun captureArtifactSource(s: SessionState): ReplyArtifactSource? =
            ReplyArtifactSource.capture(s, runtime.taskAccess, runtime.wave2.libraryIndex)

        override fun findSubmissionDraft(
            profile: String?,
            key: String,
            text: String,
            files: List<ComposerAttachment>,
            firstTurn: FirstTurnModel?,
        ): PendingDraft? = runtime.persistence.findSubmissionDraft(profile, key, text, files, firstTurn)

        override fun chatContract(profile: String?): NativeChatContract? = profile?.let(runtime.chatContracts::get)

        override fun setChatContract(
            profile: String,
            contract: NativeChatContract,
        ) {
            runtime.chatContracts[profile] = contract
        }

        override suspend fun preparePhonePrompt(
            session: SessionState,
            profile: String,
            first: Boolean,
            onOrdinary: (PhonePromptPreview, String?) -> Unit,
        ): PreparedPhonePrompt? {
            val settings = runtime.botPreferences.prompts(profile)
            val snapshot =
                preparePhonePromptSnapshot(settings, first) { preview ->
                    onOrdinary(preview, settings.snapshotFingerprint(first = false))
                }
            if (session.botProfile != profile || settings != runtime.botPreferences.prompts(profile)) return null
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
                runtime.api.nativeGateway,
                runtime.sprint.sessionControl,
                prefs,
                runtime.profiles,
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
            runtime.persistence.persistDraft(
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
        ) = runtime.sprint.rememberSentAttachments(sessionKey, attachments, runtime.attachmentStore, profile)

        override fun startedForegroundReply(
            s: SessionState,
            turn: LiveTurn,
            restoring: Boolean,
        ) = runtime.foregroundReplies.started(s, turn, restoring)

        override fun buildSingleQueueAction(
            s: SessionState,
            entry: QueuedPrompt,
        ): LocalQueueAction? {
            val location = runtime.taskAccess.locate(s) ?: return null
            return LocalQueueAction(
                target = location,
                queue = s.queue,
                operation = LocalQueueOperation.SendOne,
                entry = entry,
                route = runtime.taskAccess.routeEpoch,
                server = null,
            )
        }

        override fun handle401(genAtRequest: Int) = hostHandle401(genAtRequest)
    }
}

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

/** Bundle of turn orchestration, cold-start restore, and hosted-group send runtime handles. */
@Stable
internal class RootTurnRuntime(
    val directoryPollingRef: AtomicReference<DirectoryPolling>,
    val orchestrator: TurnOrchestrator,
    val commands: RootTurnCommands,
    val coldStartRestore: ColdStartRestoreCoordinator,
    private val sendGroupAction: (
        session: SessionState,
        text: String,
        files: List<ComposerAttachment>,
        consumeDraft: Boolean,
        finishEdit: (Boolean) -> Unit,
    ) -> Boolean,
) {
    fun sendGroup(
        s: SessionState,
        text: String,
        files: List<ComposerAttachment>,
        consumeDraft: Boolean,
        finishEdit: (Boolean) -> Unit = {},
    ): Boolean = sendGroupAction(s, text, files, consumeDraft, finishEdit)
}

/**
 * Remembers the account-scoped [RootTurnRuntime], keeping [directoryPollingRef] synced via
 * [TurnOrchestratorLifecycleEffect] and reading dynamic callbacks (`mobileActionsProvider`,
 * `hasPendingGroupEvent`, `parity`, `onClearSearchMatches`, `runtime`) via [rememberUpdatedState].
 */
@Composable
internal fun rememberRootTurnRuntime(
    runtime: RootAccountRuntime,
    activity: MainActivity,
    prefs: SharedPreferences,
    minimal: Boolean,
    navigation: MobileNavigation,
    parity: ParityRootState,
    displaySettings: TranscriptDisplaySettings,
    mobileActionsProvider: () -> MobileActionChat?,
    hasPendingGroupEvent: () -> Boolean,
    onClearSearchMatches: (Set<String>, Set<String>) -> Unit,
): RootTurnRuntime {
    val latestRuntime = rememberUpdatedState(runtime)
    val latestParity = rememberUpdatedState(parity)
    val latestMobileActionsProvider = rememberUpdatedState(mobileActionsProvider)
    val latestHasPendingGroupEvent = rememberUpdatedState(hasPendingGroupEvent)
    val latestClearSearchMatches = rememberUpdatedState(onClearSearchMatches)
    val sendGroupAction: (
        SessionState,
        String,
        List<ComposerAttachment>,
        Boolean,
        (Boolean) -> Unit,
    ) -> Boolean = { s, text, files, consumeDraft, finishEdit ->
        val currentRuntime = latestRuntime.value
        sendHostedGroupMessage(
            scope = currentRuntime.scope,
            appState = currentRuntime.state,
            groups = currentRuntime.groups,
            session = s,
            text = text,
            files = files,
            consumeDraft = consumeDraft,
            roomSlot = currentRuntime.access::roomSlot,
            hasPendingGroupEvent = { latestHasPendingGroupEvent.value() },
            onUnauthorized = currentRuntime.lifecycle::handle401,
            persist = currentRuntime.persistence::persist,
            finishEdit = finishEdit,
        )
    }
    val turnOwnerKey =
        TurnOwnerKey(
            state = runtime.state,
            api = runtime.api,
            accountKey = runtime.accountKey,
            logged = runtime.state.logged,
            authGeneration = runtime.state.authGeneration,
            gatewayAuthGeneration = runtime.api.nativeGateway.authenticationGeneration,
            dashboardAccount = runtime.dashboardAccount,
        )
    val directoryPollingRef = remember(turnOwnerKey) { AtomicReference(runtime.directoryPolling) }

    fun currentTurnLivePolicy(): TurnLivePolicySnapshot =
        buildRootTurnLivePolicy(
            runtime = latestRuntime.value,
            isForegroundStarted = { activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) },
            minimal = minimal,
            navigation = navigation,
            allowsPhoneLocation = { settings, required -> activity.allowsPhoneLocation(settings, required) },
        )

    val turnOrchestrator =
        remember(turnOwnerKey, activity, prefs, runtime.scope) {
            createRootTurnOrchestrator(
                state = runtime.state,
                accountKey = runtime.accountKey,
                initialPolicy = currentTurnLivePolicy(),
                settlementPorts = { accessGuard, ownerIdentity ->
                    buildRootTurnSettlementPorts(
                        runtime = runtime,
                        accessGuard = accessGuard,
                        ownerIdentity = ownerIdentity,
                        prefs = prefs,
                        directoryPollingRef = directoryPollingRef,
                        parityProvider = { latestParity.value },
                        handle401 = { gen -> latestRuntime.value.lifecycle.handle401(gen) },
                    )
                },
                connectPorts = { ownerIdentity ->
                    buildRootTurnConnectPorts(
                        runtime = runtime,
                        ownerIdentity = ownerIdentity,
                        prefs = prefs,
                        parityProvider = { latestParity.value },
                        handle401 = { gen -> latestRuntime.value.lifecycle.handle401(gen) },
                    )
                },
                dispatchPorts = {
                    buildRootTurnDispatchPorts(
                        runtime = runtime,
                        prefs = prefs,
                        mobileActionsProvider = { latestMobileActionsProvider.value() },
                        preparePhonePromptSnapshot = { settings, first, onOrdinary ->
                            preparePhonePrompt(activity, settings, first = first, onOrdinary = onOrdinary)
                        },
                        effectiveLocaleResources = {
                            val activeLocale = activity.localeManager.effectiveLocale.value
                            activity.forHermesLocale(activeLocale).resources to activeLocale
                        },
                        sendGroup = sendGroupAction,
                        handle401 = { gen -> latestRuntime.value.lifecycle.handle401(gen) },
                    )
                },
            )
        }
    val turnCommands =
        remember(turnOrchestrator, runtime.state, runtime.historyLoader, runtime.localSearch, displaySettings) {
            RootTurnCommands(
                orchestrator = turnOrchestrator,
                state = runtime.state,
                historyLoader = runtime.historyLoader,
                localSearch = runtime.localSearch,
                displaySettings = displaySettings,
                clearSearchMatchesForKeys = { keys, localKeys -> latestClearSearchMatches.value(keys, localKeys) },
            )
        }
    TurnOrchestratorLifecycleEffect(directoryPollingRef, runtime.directoryPolling, turnOrchestrator, ::currentTurnLivePolicy)
    val coldStartRestore = rememberRootColdStartRestore(runtime, turnCommands)
    return remember(directoryPollingRef, turnOrchestrator, turnCommands, coldStartRestore) {
        RootTurnRuntime(
            directoryPollingRef = directoryPollingRef,
            orchestrator = turnOrchestrator,
            commands = turnCommands,
            coldStartRestore = coldStartRestore,
            sendGroupAction = sendGroupAction,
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
