package app.hermes.android

import android.content.SharedPreferences
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/** Core platform and session runtime handles bound to one `Root` turn owner. */
internal class RootTurnContext(
    val activity: MainActivity,
    val state: ChatState,
    val api: Api,
    val scope: CoroutineScope,
    val prefs: SharedPreferences,
    val accountKey: String,
    val dashboardAccount: DashboardAccount?,
    val mobileActions: MobileActionChat?,
    val navigation: MobileNavigation,
    val displaySettings: TranscriptDisplaySettings,
    val directoryPollingRef: AtomicReference<DirectoryPolling>,
)

/** Authorization, routing, and profile preference collaborators for turn orchestration. */
internal class RootTurnAuthDeps(
    val profiles: BotProfileStore,
    val sprint: SprintWorkspaceController,
    val taskAccess: TaskAccess,
    val directoryRouter: DirectorySessionRouter,
    val botPreferences: BotProfilePreferences,
    val personalAccess: PersonalSessionAccess,
)

/** Persistence, history, local search, attachment, and artifact collaborators. */
internal class RootTurnStorageDeps(
    val historyLoader: SessionHistoryLoader,
    val persistence: WorkspacePersistenceCoordinator,
    val localSearch: LocalSessionSearch,
    val artifactReconciler: SessionArtifactReconciler,
    val attachmentStore: ComposerAttachmentStore,
    val workgroupStore: WorkgroupDraftStore,
    val resultInbox: ResultInboxStore,
)

/** Feature controllers and mutable gateway contract cache referenced by turn ports. */
internal class RootTurnFeatureDeps(
    val wave2: Wave2WorkspaceController,
    val parity: ParityRootState,
    val referenceAccess: ReferenceAccess,
    val foregroundReplies: ForegroundVoiceReplies,
    val groups: HostedGroups,
    val chatContracts: MutableMap<String, NativeChatContract>,
)

/** Narrow host callbacks still owned by `MainActivity.Root`. */
internal class RootTurnHostCallbacks(
    val canDisplayProfile: (String?) -> Boolean,
    val canChat: (String?) -> Boolean,
    val isSessionDenied: (SessionState) -> Boolean,
    val crossesForkBoundary: (SessionState) -> Boolean,
    val canEditTarget: (SessionState) -> Boolean,
    val roomSlot: (SessionState) -> String?,
    val sessionAliases: (String, String?) -> Set<String>,
    val inputHistoryFor: (SessionState) -> ComposerHistory?,
    val branchPrefs: (String?) -> SharedPreferences,
    val handle401: (Int) -> Unit,
    val captureSubagents: (SessionState, LiveTurn, NativeCompletion?) -> NativeSubagentCursor?,
    val watchSubagents: (SessionState, Boolean) -> Unit,
    val fetchTitle: (SessionState) -> Unit,
    val sendGroup: (SessionState, String, List<ComposerAttachment>, Boolean, (Boolean) -> Unit) -> Boolean,
    val clearSearchMatchesForKeys: (Set<String>, Set<String>) -> Unit,
)

/**
 * Factory assembling `TurnLivePolicySnapshot` and `TurnOrchestrator` from narrow typed
 * collaborators so `MainActivity.kt` stays free of inline port implementations.
 */
internal class RootTurnFactory(
    private val context: RootTurnContext,
    private val auth: RootTurnAuthDeps,
    private val storage: RootTurnStorageDeps,
    private val features: RootTurnFeatureDeps,
    private val callbacks: RootTurnHostCallbacks,
) {
    fun buildPolicy(
        primaryBot: String?,
        dashboardAccount: DashboardAccount?,
        minimal: Boolean,
    ): TurnLivePolicySnapshot =
        TurnLivePolicySnapshot(
            isActivityStarted = { context.activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) },
            primaryBot = primaryBot,
            dashboardAccount = dashboardAccount,
            minimal = minimal,
            canDisplayProfile = callbacks.canDisplayProfile,
            canChat = callbacks.canChat,
            isSessionDenied = callbacks.isSessionDenied,
            isSessionHidden = { profile, sid -> auth.taskAccess.sessionHidden(profile, sid) },
            isAttachmentHidden = { profile, attached -> auth.taskAccess.attachmentHidden(profile, attached) },
            crossesForkBoundary = callbacks.crossesForkBoundary,
            crossesDirectoryForkBoundary = { s -> auth.directoryRouter.identityIndex().crossesForkBoundary(s) },
            isDirectoryVerified = { auth.profiles.directoryVerified },
            avatarGrant = { profile -> auth.profiles.avatarGrant(profile) },
            canReceiveChat = { profile, grant -> auth.profiles.canReceiveChat(profile, grant) },
            captureSessionEpoch = { key -> auth.sprint.captureSessionEpoch(key) },
            isSessionEpochCurrent = { key, epoch -> auth.sprint.isSessionEpochCurrent(key, epoch) },
            isServerQueueHeld = { key -> auth.sprint.serverQueueHeld[key] == true },
            isServerQueueResuming = { key -> auth.sprint.serverQueueResuming[key] == true },
            hasVerifiedWritableSource = { s ->
                s.hasVerifiedWritableSource(
                    context.state.directory,
                    auth.sprint.routinesSnapshots,
                    auth.sprint.archivedEntries.values.flatten(),
                    context.state.knownForkLinks,
                )
            },
            canEditTarget = callbacks.canEditTarget,
            hasGroupRoom = { s -> callbacks.roomSlot(s)?.let(features.groups::roomForDraft) != null },
            routeEpoch = { auth.taskAccess.routeEpoch },
            isSingleEntryActive = { action, s ->
                action.active(
                    auth.taskAccess,
                    s,
                    auth.sprint.serverQueueHeld[s.key] == true || auth.sprint.serverQueueResuming[s.key] == true,
                )
            },
            isSingleEntryStillSending = { action, s, turn, attached ->
                action.stillSending(s, turn, auth.taskAccess, attached)
            },
            mayDispatchRetryTicket = { ticket, attached -> ticket.mayDispatch(auth.taskAccess, attached) },
            isDirectoryArchived = { s ->
                val index = auth.directoryRouter.identityIndex()
                index.isArchived(s) || index.findDirectoryEntry(s)?.archived == true
            },
            isDirectoryDenied = { profile -> auth.sprint.isDirectoryDenied(profile) },
            isProfileChatUnavailable = { profile -> profile in auth.profiles.chatUnavailable },
            isAwaitingDirectoryCheck = { auth.profiles.awaitingDirectoryCheck },
            isAwaitingRecovery = { s -> auth.personalAccess.awaitingRecovery(s) },
            isHistoryProfileAllowed = { profile -> storage.historyLoader.isProfileAllowed(profile) },
            isStructuredReplyAllowed = { features.wave2.hermesFeatures(context.api).structuredReply },
            isReferenceAllowed = { selection -> features.referenceAccess.allowed(selection) },
            allowsPhoneLocation = { profile, locationUse ->
                context.activity.allowsPhoneLocation(auth.botPreferences.prompts(profile), locationUse)
            },
            matchesPromptSnapshot = { profile, phonePrompt, fingerprint, first ->
                auth.botPreferences.prompts(profile).matchesPromptSnapshot(phonePrompt, fingerprint, first)
            },
            isInChatDestination = { context.navigation.page == HomePage.Chat },
            isWorkspaceOpen = { context.navigation.workspace != null },
        )

    fun buildOrchestrator(
        primaryBot: String?,
        minimal: Boolean,
    ): TurnOrchestrator {
        val initialPolicy = buildPolicy(primaryBot, context.dashboardAccount, minimal)
        val accessGuard = RetirableTurnAccessGuard(context.state, context.state.authGeneration, initialPolicy)
        val ownerId = { accessGuard.dashboardAccount?.storage?.identity ?: context.accountKey }
        val settlementPorts = buildSettlementPorts(accessGuard, ownerId)
        val connectPorts = buildConnectPorts(ownerId)
        val dispatchPorts = buildDispatchPorts()
        return TurnOrchestrator(accessGuard, settlementPorts, connectPorts, dispatchPorts)
    }

    private fun buildSettlementPorts(
        accessGuard: RetirableTurnAccessGuard,
        ownerId: () -> String,
    ): TurnSettlementPorts =
        object : TurnSettlementPorts {
            override val state: ChatState = context.state
            override val scope: CoroutineScope = context.scope
            override val prefs: SharedPreferences = context.prefs
            override val ownerIdentity: () -> String = ownerId

            override fun artifactSourceVerified(
                source: ReplyArtifactSource?,
                s: SessionState,
            ): ((ChatMsg) -> ChatMsg)? = source?.verified(s, auth.taskAccess, features.wave2.libraryIndex)

            override fun searchInvalidationEpoch(storedSessionId: String): Long =
                storage.localSearch.sessionInvalidationEpoch(storedSessionId)

            override fun searchLocalSupersedeEpoch(storedSessionId: String): Long =
                storage.localSearch.sessionLocalSupersedeEpoch(storedSessionId)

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
                features.foregroundReplies.committed(s, turn, message)
                features.wave2.commitMoaProgressForRow(s.key, row)
                val indexedProfile = s.botProfile
                val indexedSid = s.historySessionId ?: s.sessionId
                if (!indexedProfile.isNullOrBlank() && !indexedSid.isNullOrBlank()) {
                    features.wave2.indexSessionMessages(
                        indexedProfile,
                        indexedSid,
                        s.displayTitle,
                        listOf(message),
                        features.parity.receiveVerifiedTools(
                            context.api,
                            auth.taskAccess,
                            s,
                            features.wave2.libraryIndex,
                            live = true,
                        ),
                    )
                    val target = auth.taskAccess.locate(s)
                    context.scope.launch {
                        features.parity.observeArtifacts(
                            context.api,
                            auth.taskAccess,
                            target,
                            s,
                            listOf(message),
                            features.wave2.libraryIndex,
                            live = true,
                        )
                    }
                }
                if (searchEntry != null) {
                    storage.localSearch.updateIndex(context.state.appScope) {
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
                storage.localSearch.updateIndex(context.state.appScope) {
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
            ): NativeSubagentCursor? = callbacks.captureSubagents(s, turn, completion)

            override fun watchSubagents(
                s: SessionState,
                restart: Boolean,
            ) = callbacks.watchSubagents(s, restart)

            override fun fetchTitle(s: SessionState) = callbacks.fetchTitle(s)

            override fun rememberSentPhotos(
                profile: String,
                stored: String,
                uploadSession: String,
                referenceRow: Long,
                checkpoint: NativeCheckpoint,
                pendingText: String,
            ) {
                context.api.sentPhotos()?.remember(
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
                storage.workgroupStore.rememberOriginals(storage.workgroupStore.sourceFor(s, reply), originalFiles)
            }

            override fun notifyDirectoryChanged(profile: String?) {
                if (!accessGuard.retired) context.directoryPollingRef.get().changed(profile)
            }

            override fun completeRewindSubmittedRecovery(
                s: SessionState,
                submissionId: String,
            ) = auth.sprint.completeRewindSubmittedRecovery(s, submissionId)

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
                features.parity.errorRecoveryController.recoveries.record(
                    auth.taskAccess,
                    s,
                    ErrorSignal(
                        throwable = refusal,
                        httpStatus = (refusal as? ApiException)?.httpCode,
                        rawMessage = rawMessage,
                        requestId = submissionId,
                        partialState = executionState(turn, checkpoint, refusal != null, recoveredNotice != null),
                        isLocalRuntime = context.api.phone != null,
                        isStreamingPhase = !turn.native?.admissionId.isNullOrBlank(),
                        serverOrigin = context.api.origin.toString().trimEnd('/'),
                        accountId = context.accountKey,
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
            ) = storage.resultInbox.captureTurn(s, turn, result)

            override fun startPromptSuggestions(
                s: SessionState,
                turn: LiveTurn,
                profile: String,
                canShow: () -> Boolean,
            ) {
                if (!features.wave2.hermesFeatures(context.api).promptSuggestions) return
                val authGen = accessGuard.authGeneration
                val epoch = auth.sprint.captureProfileEpoch(profile)
                val sessionEpoch = auth.sprint.captureSessionEpoch(s.key)
                s.watchSuggestion(context.state.appScope, turn) {
                    canShow() && auth.sprint.isSessionAllowed(authGen, profile, epoch, s.key, sessionEpoch)
                }
            }

            override fun persistWorkspace(
                sync: Boolean,
                editComposer: ((SharedPreferences.Editor) -> Unit)?,
            ): Boolean = storage.persistence.persist(sync = sync, editComposer = editComposer)

            override fun clearDraft(
                slot: String,
                expected: PendingDraft,
            ) = storage.persistence.clearDraft(slot, expected = expected)

            override fun findSubmissionDraft(
                profile: String?,
                key: String,
                text: String,
                files: List<ComposerAttachment>,
                firstTurn: FirstTurnModel?,
            ): PendingDraft? = storage.persistence.findSubmissionDraft(profile, key, text, files, firstTurn)

            override fun clearTransferredDraft(
                original: PendingDraft?,
                profile: String?,
                key: String,
                text: String,
                files: List<ComposerAttachment>,
                firstTurn: FirstTurnModel?,
            ) = storage.persistence.clearTransferredDraft(original, profile, key, text, files, firstTurn)

            override fun requestSessionHistory(
                s: SessionState,
                force: Boolean,
            ) = storage.historyLoader.requestSessionHistory(s, force = force)

            override fun stopPhoneWork(
                owner: String,
                stopped: StopRecord,
            ): Boolean = context.api.nativeGateway.stopPhoneWork(owner, stopped)

            override fun reviewObservedPrompt(
                s: SessionState,
                turn: LiveTurn,
                finish: (NativeCompletion) -> Unit,
                unauthorized: (Int) -> Unit,
            ): Boolean =
                s.reviewObservedPrompt(
                    turn,
                    context.scope,
                    auth.taskAccess,
                    auth.sprint,
                    finish = finish,
                    unauthorized = unauthorized,
                    coordinator = context.state.turnExecution,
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
                    scope = context.scope,
                    access = auth.taskAccess,
                    controller = auth.sprint,
                    manual = manual,
                    persist = persist,
                    finish = finish,
                    unauthorized = unauthorized,
                    coordinator = context.state.turnExecution,
                )

            override fun serverQueueSupportsHold(sessionKey: String): Boolean =
                auth.sprint.serverQueueSupportsHold[sessionKey] == true

            override fun markServerQueueTemporarilyHeld(sessionKey: String) {
                auth.sprint.serverQueueHeld[sessionKey] = true
                auth.sprint.serverQueueError[sessionKey] = TEMPORARY_HOLD_NOTICE
            }

            override fun evaluateRetryLast(
                s: SessionState,
                turn: LiveTurn,
                action: NativeRecoveryAction,
                request: RetryLastRequest,
            ): RetryLastPlan {
                val location = auth.taskAccess.locate(s) ?: return RetryLastPlan.Ignore
                val recovery = features.parity.errorRecoveryController
                val ticket =
                    if (action == NativeRecoveryAction.BeforeAdmission) {
                        recovery.recoveries.ticket(s, auth.taskAccess)
                    } else {
                        null
                    }
                return evaluateRetryLastPlan(
                    session = s,
                    turn = turn,
                    currentSession = context.state.current,
                    action = action,
                    request = request,
                    isActionable = auth.taskAccess.actionable(location) === s,
                    maySubmit = auth.taskAccess.maySubmit(location),
                    matchesPromptSnapshot = { profile, phonePrompt, fingerprint, first ->
                        auth.botPreferences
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

            override fun handle401(genAtRequest: Int) = callbacks.handle401(genAtRequest)
        }

    private fun buildConnectPorts(ownerId: () -> String): TurnConnectPorts =
        object : TurnConnectPorts {
            override val state: ChatState = context.state
            override val scope: CoroutineScope = context.scope
            override val prefs: SharedPreferences = context.prefs
            override val accountKey: String = context.accountKey
            override val ownerIdentity: () -> String = ownerId

            override fun gatewayAuthGeneration(profile: String): Long =
                context.api.nativeGateway.withProfile(profile).authenticationGeneration

            override suspend fun openGateway(
                profile: String,
                expectedAuthentication: Long,
                reconnect: NativeReplayCursor?,
            ): NativeGatewayConnection =
                context.api.nativeGateway.withProfile(profile).open(
                    expectedAuthentication = expectedAuthentication,
                    reconnect = reconnect,
                )

            override fun socketRouteEpoch(profile: String): Long =
                context.api.services.epochFor(context.api.services.socket(profile))

            override fun checkUserOpening(
                profile: String,
                sessionId: String,
            ) = auth.sprint.checkUserOpening(profile, sessionId)

            override suspend fun requireAuthorized(profile: String) {
                auth.profiles.requireAuthorized(profile)
            }

            override fun onContractObserved(
                profile: String,
                contract: NativeChatContract,
            ) {
                features.chatContracts[profile] = contract
                if (contract != NativeChatContract.SessionAuthority) {
                    auth.sprint.clearPrivateAuthorityCachesForProfile(profile)
                }
            }

            override fun quarantineForkSession(s: SessionState) = storage.persistence.quarantineForkSession(s)

            override fun sessionAliases(
                profile: String,
                id: String?,
            ): Set<String> = callbacks.sessionAliases(profile, id)

            override fun reanchorArtifactSource(
                existing: ReplyArtifactSource?,
                s: SessionState,
                attached: NativeAttachment,
                requestedId: String?,
                aliases: Set<String>,
            ): ReplyArtifactSource? =
                storage.artifactReconciler.reanchorAfterAttachment(
                    existing = existing,
                    session = s,
                    attached = attached,
                    requestedId = requestedId,
                    aliases = aliases,
                    access = auth.taskAccess,
                    allowCaptureAfterVerifiedResume = true,
                )

            override fun captureArtifactSource(s: SessionState): ReplyArtifactSource? =
                ReplyArtifactSource.capture(s, auth.taskAccess, features.wave2.libraryIndex)

            override fun recordAttachmentSnapshot(
                sessionKey: String,
                attached: NativeAttachment,
                profile: String,
            ) = auth.sprint.recordAttachmentSnapshot(sessionKey, attached, profile)

            override fun seedSessionParameters(
                sessionKey: String,
                profile: String,
                attached: NativeAttachment,
                firstTurn: FirstTurnModel?,
                firstTurnVerified: Boolean,
            ) = auth.sprint.seedSessionParametersFromAttachment(
                sessionKey,
                profile,
                attached,
                firstTurn,
                firstTurnVerified,
            )

            override fun searchInvalidationEpoch(storedSessionId: String): Long =
                storage.localSearch.sessionInvalidationEpoch(storedSessionId)

            override fun searchLocalSupersedeEpoch(storedSessionId: String): Long =
                storage.localSearch.sessionLocalSupersedeEpoch(storedSessionId)

            override fun recordLocalSearchAccepted(
                entry: DirectorySession,
                accepted: ChatMsg,
                expectedEpoch: Long?,
                expectedSupersede: Long?,
            ) {
                storage.localSearch.updateIndex(context.state.appScope) {
                    recordLocal(
                        entry,
                        listOf(accepted),
                        expectedInvalidationEpoch = expectedEpoch,
                        expectedLocalSupersedeEpoch = expectedSupersede,
                    )
                }
            }

            override fun persistWorkspace(sync: Boolean): Boolean = storage.persistence.persist(sync = sync)

            override fun clearTransferredDraft(
                original: PendingDraft?,
                profile: String?,
                key: String,
                text: String,
                files: List<ComposerAttachment>,
                firstTurn: FirstTurnModel?,
            ) = storage.persistence.clearTransferredDraft(original, profile, key, text, files, firstTurn)

            override fun observeRelay(
                attached: NativeAttachment,
                profile: String,
            ): RelayWindow? =
                if (context.api.phone != null) {
                    runCatching { context.api.observeRelay(context.state.appScope, attached, profile) }.getOrNull()
                } else {
                    null
                }

            override fun readAttachment(attachment: ComposerAttachment): ByteArray =
                storage.attachmentStore.read(attachment)

            override suspend fun verifyPlacement(
                placement: ProjectPlacement,
                profile: String,
                attached: NativeAttachment,
                check: () -> Unit,
            ) = placement.verify(profile, attached, auth.sprint.sessionControl, check)

            override suspend fun checkReferences(
                selection: ReferenceSelection,
                destination: ReferenceTarget,
                connection: NativeGatewayConnection,
            ) = features.referenceAccess.check(selection, destination, connection)

            override fun captureSubagents(
                s: SessionState,
                turn: LiveTurn,
            ) {
                callbacks.captureSubagents(s, turn, null)
            }

            override fun markRewindSubmissionAccepted(
                s: SessionState,
                submissionId: String,
                admissionId: String,
            ) = auth.sprint.markRewindSubmissionAccepted(s, submissionId, admissionId)

            override fun requestSessionHistory(
                s: SessionState,
                force: Boolean,
            ) = storage.historyLoader.requestSessionHistory(s, force = force)

            override fun handle401(genAtRequest: Int) = callbacks.handle401(genAtRequest)

            override fun reportChatRouteFailure(
                profile: String,
                error: Exception,
                creating: Boolean,
                expectedGrant: Long,
            ) = auth.profiles.reportChatRouteFailure(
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
                features.parity.errorRecoveryController.recoveries.record(
                    auth.taskAccess,
                    s,
                    ErrorSignal(
                        throwable = error,
                        httpStatus = failure?.httpCode?.takeIf { it > 0 },
                        headers = failure?.retryAfterHeader?.let { mapOf("Retry-After" to it) }.orEmpty(),
                        serverOrigin = context.api.origin.toString().trimEnd('/'),
                        accountId = context.accountKey,
                        botProfile = s.botProfile,
                        sessionId = s.sessionId ?: s.key,
                        requestId = submissionId,
                        isLocalRuntime = context.api.phone != null,
                        partialState = executionState(turn, pending, safe, draftRetained = true),
                    ),
                    RecoveryKind.Submission,
                )
            }

            override fun clearRevokedSession(s: SessionState) {
                clearRevokedProfileHistory(
                    listOf(s),
                    auth.profiles.awaitingDirectoryCheck,
                    context.state.turnExecution,
                    callbacks.canDisplayProfile,
                )
            }

            override fun mergeResolvedAliasShell(
                s: SessionState,
                same: SessionState,
                cancelDuplicate: (SessionState) -> Unit,
            ): String? = auth.directoryRouter.mergeResolvedAliasShell(s, same, cancelDuplicate).removedDuplicateKey

            override fun branchPrefs(profile: String?): SharedPreferences = callbacks.branchPrefs(profile)

            override fun launchForkConfirm(work: suspend () -> Unit): Job = context.state.appScope.launch { work() }
        }

    private fun buildDispatchPorts(): TurnDispatchPorts =
        object : TurnDispatchPorts {
            override val state: ChatState = context.state
            override val scope: CoroutineScope = context.scope
            override val prefs: SharedPreferences = context.prefs
            override val accountKey: String = context.accountKey
            override val mobileActions: MobileActionChat? = context.mobileActions

            override fun captureProjectOpeningGuard(opening: ProjectOpening): () -> Boolean {
                val owner = opening.project.profile
                val captured = auth.botPreferences.prompts(owner)
                return { auth.botPreferences.prompts(owner) == captured }
            }

            override fun persistWorkspace(
                sync: Boolean,
                editComposer: ((SharedPreferences.Editor) -> Unit)?,
            ): Boolean = storage.persistence.persist(sync = sync, editComposer = editComposer)

            override fun sendGroup(
                s: SessionState,
                text: String,
                files: List<ComposerAttachment>,
                consumeDraft: Boolean,
                finishEdit: (Boolean) -> Unit,
            ): Boolean = callbacks.sendGroup(s, text, files, consumeDraft, finishEdit)

            override fun inputHistoryFor(target: SessionState): ComposerHistory? = callbacks.inputHistoryFor(target)

            override fun captureArtifactSource(s: SessionState): ReplyArtifactSource? =
                ReplyArtifactSource.capture(s, auth.taskAccess, features.wave2.libraryIndex)

            override fun findSubmissionDraft(
                profile: String?,
                key: String,
                text: String,
                files: List<ComposerAttachment>,
                firstTurn: FirstTurnModel?,
            ): PendingDraft? = storage.persistence.findSubmissionDraft(profile, key, text, files, firstTurn)

            override fun chatContract(profile: String?): NativeChatContract? =
                profile?.let(features.chatContracts::get)

            override fun setChatContract(
                profile: String,
                contract: NativeChatContract,
            ) {
                features.chatContracts[profile] = contract
            }

            override suspend fun preparePhonePrompt(
                session: SessionState,
                profile: String,
                first: Boolean,
                onOrdinary: (PhonePromptPreview, String?) -> Unit,
            ): PreparedPhonePrompt? {
                val settings = auth.botPreferences.prompts(profile)
                val snapshot =
                    preparePhonePrompt(context.activity, settings, first = first) { preview ->
                        onOrdinary(preview, settings.snapshotFingerprint(first = false))
                    }
                if (session.botProfile != profile || settings != auth.botPreferences.prompts(profile)) return null
                return PreparedPhonePrompt(snapshot, settings.snapshotFingerprint(first), first)
            }

            override suspend fun prepareProjectOpening(
                opening: ProjectOpening,
                hasAttachments: Boolean,
                firstTurn: FirstTurnModel?,
                current: () -> Boolean,
                allowed: (NativeAttachment) -> Boolean,
            ): PreparedProjectSession {
                val activeLocale = context.activity.localeManager.effectiveLocale.value
                return opening.prepare(
                    context.api.nativeGateway,
                    auth.sprint.sessionControl,
                    context.prefs,
                    auth.profiles,
                    hasAttachments,
                    firstTurn = firstTurn,
                    current = current,
                    allowed = allowed,
                    resources = context.activity.forHermesLocale(activeLocale).resources,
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
                storage.persistence.persistDraft(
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
            ) = auth.sprint.rememberSentAttachments(sessionKey, attachments, storage.attachmentStore, profile)

            override fun startedForegroundReply(
                s: SessionState,
                turn: LiveTurn,
                restoring: Boolean,
            ) = features.foregroundReplies.started(s, turn, restoring)

            override fun handle401(genAtRequest: Int) = callbacks.handle401(genAtRequest)
        }
}

/** Command wrappers over [TurnOrchestrator] plus local rewind and transcript part-detail toggling. */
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
