package app.hermes.android

import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import java.util.concurrent.atomic.AtomicBoolean

/** Click intent captured at user action time so late turn mutations never upgrade an inspect into a resend. */
internal enum class RetryLastIntent {
    /** Read-only verification ("核对结果"). Never connects to submit or replays. */
    InspectOnly,

    /** Retry-in-place without explicit replay confirmation (submits only when strictly BeforeAdmission). */
    RetryIfUnaccepted,

    /** Explicit user confirmation ("确认重试"). Allows single-use replay for RetryMessage or BeforeAdmission submit. */
    ConfirmReplay,
}

/** Immutable turn identity captured when a retry/inspect affordance is presented or clicked. */
internal data class RetryLastIdentity(
    val turn: LiveTurn,
    val native: NativeTurnStream,
    val createKey: String,
    val admissionId: String,
    val generation: Long?,
    val recoveryAction: NativeRecoveryAction,
) {
    fun matches(
        currentTurn: LiveTurn,
        currentNative: NativeTurnStream,
        currentAction: NativeRecoveryAction,
    ): Boolean =
        turn === currentTurn &&
            native === currentNative &&
            createKey == currentTurn.createKey &&
            admissionId == currentNative.admissionId &&
            generation == currentNative.generation &&
            recoveryAction == currentAction
}

/** Click-time intent paired with optional immutable turn identity for `TurnSettlementController.retryLast`. */
internal data class RetryLastRequest(
    val intent: RetryLastIntent,
    val identity: RetryLastIdentity? = null,
) {
    private val consumed = AtomicBoolean(false)

    internal val isConsumed: Boolean get() = consumed.get()

    internal fun consumeForReplay(): Boolean = consumed.compareAndSet(false, true)

    fun matches(
        currentTurn: LiveTurn,
        currentNative: NativeTurnStream,
        currentAction: NativeRecoveryAction,
    ): Boolean = identity?.matches(currentTurn, currentNative, currentAction) ?: true

    companion object {
        fun capture(
            intent: RetryLastIntent,
            turn: LiveTurn,
            native: NativeTurnStream,
            recoveryAction: NativeRecoveryAction,
        ): RetryLastRequest =
            RetryLastRequest(
                intent = intent,
                identity =
                    RetryLastIdentity(
                        turn = turn,
                        native = native,
                        createKey = turn.createKey,
                        admissionId = native.admissionId,
                        generation = native.generation,
                        recoveryAction = recoveryAction,
                    ),
            )

        fun inspectOnly(
            turn: LiveTurn,
            native: NativeTurnStream,
            recoveryAction: NativeRecoveryAction = NativeRecoveryAction.Reconnect,
        ): RetryLastRequest = capture(RetryLastIntent.InspectOnly, turn, native, recoveryAction)

        fun confirmReplay(
            turn: LiveTurn,
            native: NativeTurnStream,
            recoveryAction: NativeRecoveryAction,
        ): RetryLastRequest = capture(RetryLastIntent.ConfirmReplay, turn, native, recoveryAction)
    }
}

/**
 * Outcome returned by `TurnSettlementPorts.evaluateRetryLast` so `TurnSettlementController` never
 * reaches directly into `TaskAccess`, `BotProfilePreferences`, or error-recovery controllers.
 */
internal sealed interface RetryLastPlan {
    data object Ignore : RetryLastPlan

    data class Notice(
        val message: String,
    ) : RetryLastPlan

    data object Inspect : RetryLastPlan

    data class Connect(
        val retrySubmission: Boolean,
    ) : RetryLastPlan
}

/** Prepared phone prompt snapshot paired with its fingerprint and first-input flag. */
internal data class PreparedPhonePrompt(
    val snapshot: PhonePromptPreview,
    val fingerprint: String?,
    val first: Boolean,
)

/**
 * Read-only recomposition-sensitive policy snapshot published strictly from `SideEffect` (#1743).
 * Contains zero write sinks so a recomposition can only veto stale work, never redirect writes.
 * Navigation destination and workspace open state are read dynamically from `MobileNavigation`
 * (never snapshotted here, #1745).
 */
internal class TurnLivePolicySnapshot(
    val isActivityStarted: () -> Boolean,
    val primaryBot: String?,
    val dashboardAccount: DashboardAccount?,
    val minimal: Boolean,
    val canDisplayProfile: (String?) -> Boolean,
    val canChat: (String?) -> Boolean,
    val isSessionDenied: (SessionState) -> Boolean,
    val isSessionHidden: (String?, String?) -> Boolean,
    val isAttachmentHidden: (String?, NativeAttachment) -> Boolean,
    val crossesForkBoundary: (SessionState) -> Boolean,
    val crossesDirectoryForkBoundary: (SessionState) -> Boolean,
    val isDirectoryVerified: () -> Boolean,
    val avatarGrant: (String) -> Long?,
    val canReceiveChat: (String, Long) -> Boolean,
    val captureSessionEpoch: (String) -> Long,
    val isSessionEpochCurrent: (String, Long) -> Boolean,
    val isServerQueueHeld: (String) -> Boolean,
    val isServerQueueResuming: (String) -> Boolean,
    val hasVerifiedWritableSource: (SessionState) -> Boolean,
    val canEditTarget: (SessionState) -> Boolean,
    val hasGroupRoom: (SessionState) -> Boolean,
    val routeEpoch: () -> Long,
    val isSingleEntryActive: (LocalQueueAction, SessionState) -> Boolean,
    val isSingleEntryStillSending: (LocalQueueAction, SessionState, LiveTurn, NativeAttachment?) -> Boolean,
    val mayDispatchRetryTicket: (RecoveryTicket, NativeAttachment?) -> Boolean,
    val isDirectoryArchived: (SessionState) -> Boolean,
    val isDirectoryDenied: (String) -> Boolean,
    val isProfileChatUnavailable: (String) -> Boolean,
    val isAwaitingDirectoryCheck: () -> Boolean,
    val isAwaitingRecovery: (SessionState) -> Boolean,
    val isHistoryProfileAllowed: (String?) -> Boolean,
    val isStructuredReplyAllowed: () -> Boolean,
    val isReferenceAllowed: (ReferenceSelection) -> Boolean,
    val allowsPhoneLocation: (String, PhoneLocationPrecision) -> Boolean,
    val matchesPromptSnapshot: (String, String, String?, Boolean) -> Boolean,
    val isInChatDestination: () -> Boolean,
    val isWorkspaceOpen: () -> Boolean,
)

/**
 * Pure read-only veto guard checked before and after suspensions (#1743).
 * Once retired or after auth generation advances, every permission check denies immediately.
 */
internal interface TurnAccessGuard {
    val retired: Boolean
    val isLogged: Boolean
    val authGeneration: Int
    val primaryBot: String?
    val dashboardAccount: DashboardAccount?
    val isMinimalMode: Boolean

    fun isActivityStarted(): Boolean

    fun isWorkspaceOpen(): Boolean

    fun canDisplayProfile(profile: String?): Boolean

    fun canChat(profile: String?): Boolean

    fun isSessionDenied(s: SessionState): Boolean

    fun isSessionHidden(
        profile: String?,
        sessionId: String?,
    ): Boolean

    fun isAttachmentHidden(
        profile: String?,
        attached: NativeAttachment,
    ): Boolean

    fun crossesForkBoundary(s: SessionState): Boolean

    fun crossesDirectoryForkBoundary(s: SessionState): Boolean

    fun isDirectoryVerified(): Boolean

    fun avatarGrant(profile: String): Long?

    fun canReceiveChat(
        profile: String,
        grant: Long,
    ): Boolean

    fun captureSessionEpoch(sessionKey: String): Long

    fun isSessionEpochCurrent(
        sessionKey: String,
        epoch: Long,
    ): Boolean

    fun isServerQueueHeld(sessionKey: String): Boolean

    fun isServerQueueResuming(sessionKey: String): Boolean

    fun hasVerifiedWritableSource(s: SessionState): Boolean

    fun isAwaitingDirectoryCheck(): Boolean

    fun isAwaitingRecovery(s: SessionState): Boolean

    fun isDirectoryArchived(s: SessionState): Boolean

    fun isDirectoryDenied(profile: String): Boolean

    fun isProfileChatUnavailable(profile: String): Boolean

    fun isHistoryProfileAllowed(profile: String?): Boolean

    fun isStructuredReplyAllowed(): Boolean

    fun isReferenceAllowed(selection: ReferenceSelection): Boolean

    fun allowsPhoneLocation(
        profile: String,
        locationUse: PhoneLocationPrecision,
    ): Boolean

    fun matchesPromptSnapshot(
        profile: String,
        phonePrompt: String,
        fingerprint: String?,
        first: Boolean,
    ): Boolean

    fun canEditTarget(s: SessionState): Boolean

    fun hasGroupRoom(s: SessionState): Boolean

    fun routeEpoch(): Long

    fun isSingleEntryActive(
        action: LocalQueueAction,
        s: SessionState,
    ): Boolean

    fun isSingleEntryStillSending(
        action: LocalQueueAction,
        s: SessionState,
        turn: LiveTurn,
        attached: NativeAttachment?,
    ): Boolean

    fun mayDispatchRetryTicket(
        ticket: RecoveryTicket,
        attached: NativeAttachment?,
    ): Boolean

    fun isInChatDestination(): Boolean
}

/**
 * Retirable guard bound strictly to one `(ownerState, ownerAuthGeneration)` tuple.
 * Calling [retire] on `DisposableEffect.onDispose` immediately vetoes all stale work.
 */
internal class RetirableTurnAccessGuard(
    private val ownerState: ChatState,
    private val ownerAuthGeneration: Int,
    initialPolicy: TurnLivePolicySnapshot,
) : TurnAccessGuard {
    @Volatile
    override var retired: Boolean = false
        private set

    @Volatile
    internal var policy: TurnLivePolicySnapshot = initialPolicy
        private set

    fun publishPolicy(next: TurnLivePolicySnapshot) {
        if (!retired) policy = next
    }

    fun retire() {
        retired = true
    }

    private fun alive(): Boolean = !retired && ownerState.logged && ownerState.authGeneration == ownerAuthGeneration

    override val isLogged: Boolean get() = alive()
    override val authGeneration: Int get() = ownerAuthGeneration
    override val primaryBot: String? get() = if (alive()) policy.primaryBot else null
    override val dashboardAccount: DashboardAccount? get() = if (alive()) policy.dashboardAccount else null
    override val isMinimalMode: Boolean get() = !alive() || policy.minimal

    override fun isActivityStarted(): Boolean = alive() && policy.isActivityStarted()

    override fun isWorkspaceOpen(): Boolean = !alive() || policy.isWorkspaceOpen()

    override fun canDisplayProfile(profile: String?): Boolean = alive() && policy.canDisplayProfile(profile)

    override fun canChat(profile: String?): Boolean = alive() && policy.canChat(profile)

    override fun isSessionDenied(s: SessionState): Boolean = !alive() || policy.isSessionDenied(s)

    override fun isSessionHidden(
        profile: String?,
        sessionId: String?,
    ): Boolean = !alive() || policy.isSessionHidden(profile, sessionId)

    override fun isAttachmentHidden(
        profile: String?,
        attached: NativeAttachment,
    ): Boolean = !alive() || policy.isAttachmentHidden(profile, attached)

    override fun crossesForkBoundary(s: SessionState): Boolean = alive() && policy.crossesForkBoundary(s)

    override fun crossesDirectoryForkBoundary(s: SessionState): Boolean = alive() && policy.crossesDirectoryForkBoundary(s)

    override fun isDirectoryVerified(): Boolean = alive() && policy.isDirectoryVerified()

    override fun avatarGrant(profile: String): Long? = if (alive()) policy.avatarGrant(profile) else null

    override fun canReceiveChat(
        profile: String,
        grant: Long,
    ): Boolean = alive() && policy.canReceiveChat(profile, grant)

    override fun captureSessionEpoch(sessionKey: String): Long = if (alive()) policy.captureSessionEpoch(sessionKey) else -1L

    override fun isSessionEpochCurrent(
        sessionKey: String,
        epoch: Long,
    ): Boolean = alive() && epoch >= 0L && policy.isSessionEpochCurrent(sessionKey, epoch)

    override fun isServerQueueHeld(sessionKey: String): Boolean = !alive() || policy.isServerQueueHeld(sessionKey)

    override fun isServerQueueResuming(sessionKey: String): Boolean = alive() && policy.isServerQueueResuming(sessionKey)

    override fun hasVerifiedWritableSource(s: SessionState): Boolean = alive() && policy.hasVerifiedWritableSource(s)

    override fun isAwaitingDirectoryCheck(): Boolean = !alive() || policy.isAwaitingDirectoryCheck()

    override fun isAwaitingRecovery(s: SessionState): Boolean = !alive() || policy.isAwaitingRecovery(s)

    override fun isDirectoryArchived(s: SessionState): Boolean = alive() && policy.isDirectoryArchived(s)

    override fun isDirectoryDenied(profile: String): Boolean = !alive() || policy.isDirectoryDenied(profile)

    override fun isProfileChatUnavailable(profile: String): Boolean = alive() && policy.isProfileChatUnavailable(profile)

    override fun isHistoryProfileAllowed(profile: String?): Boolean = alive() && policy.isHistoryProfileAllowed(profile)

    override fun isStructuredReplyAllowed(): Boolean = alive() && policy.isStructuredReplyAllowed()

    override fun isReferenceAllowed(selection: ReferenceSelection): Boolean = alive() && policy.isReferenceAllowed(selection)

    override fun allowsPhoneLocation(
        profile: String,
        locationUse: PhoneLocationPrecision,
    ): Boolean = alive() && policy.allowsPhoneLocation(profile, locationUse)

    override fun matchesPromptSnapshot(
        profile: String,
        phonePrompt: String,
        fingerprint: String?,
        first: Boolean,
    ): Boolean = alive() && policy.matchesPromptSnapshot(profile, phonePrompt, fingerprint, first)

    override fun canEditTarget(s: SessionState): Boolean = alive() && policy.canEditTarget(s)

    override fun hasGroupRoom(s: SessionState): Boolean = alive() && policy.hasGroupRoom(s)

    override fun routeEpoch(): Long = if (alive()) policy.routeEpoch() else -1L

    override fun isSingleEntryActive(
        action: LocalQueueAction,
        s: SessionState,
    ): Boolean = alive() && policy.isSingleEntryActive(action, s)

    override fun isSingleEntryStillSending(
        action: LocalQueueAction,
        s: SessionState,
        turn: LiveTurn,
        attached: NativeAttachment?,
    ): Boolean = alive() && policy.isSingleEntryStillSending(action, s, turn, attached)

    override fun mayDispatchRetryTicket(
        ticket: RecoveryTicket,
        attached: NativeAttachment?,
    ): Boolean = alive() && policy.mayDispatchRetryTicket(ticket, attached)

    override fun isInChatDestination(): Boolean = alive() && policy.isInChatDestination()
}

/** Narrow write/side-effect ports bound immutably to one account for `TurnSettlementController`. */
internal interface TurnSettlementPorts {
    val state: ChatState
    val scope: CoroutineScope
    val prefs: SharedPreferences
    val ownerIdentity: () -> String

    fun artifactSourceVerified(
        source: ReplyArtifactSource?,
        s: SessionState,
    ): ((ChatMsg) -> ChatMsg)?

    fun searchInvalidationEpoch(storedSessionId: String): Long

    fun searchLocalSupersedeEpoch(storedSessionId: String): Long

    fun recordCommitArtifacts(
        s: SessionState,
        turn: LiveTurn,
        message: ChatMsg,
        row: Long?,
        searchEntry: DirectorySession?,
        acceptedUser: ChatMsg?,
        notice: ChatMsg?,
        expectedSearchEpoch: Long?,
        expectedLocalSupersedeEpoch: Long?,
    )

    fun recordCommitUserOrNoticeSearch(
        searchEntry: DirectorySession,
        acceptedUser: ChatMsg?,
        notice: ChatMsg?,
        expectedSearchEpoch: Long?,
        expectedLocalSupersedeEpoch: Long?,
    )

    fun captureSubagents(
        s: SessionState,
        turn: LiveTurn,
        completion: NativeCompletion? = null,
    ): NativeSubagentCursor?

    fun watchSubagents(
        s: SessionState,
        restart: Boolean = false,
    )

    fun fetchTitle(s: SessionState)

    fun rememberSentPhotos(
        profile: String,
        stored: String,
        uploadSession: String,
        referenceRow: Long,
        checkpoint: NativeCheckpoint,
        pendingText: String,
    )

    fun rememberWorkgroupOriginals(
        s: SessionState,
        reply: ChatMsg,
        originalFiles: List<ComposerAttachment>,
    )

    fun notifyDirectoryChanged(profile: String?)

    fun completeRewindSubmittedRecovery(
        s: SessionState,
        submissionId: String,
    )

    fun recordTerminalFailure(
        s: SessionState,
        turn: LiveTurn,
        checkpoint: NativeCheckpoint?,
        result: NativeCompletion,
        refusal: Exception?,
        submissionId: String,
        recoveredNotice: String?,
    )

    fun captureTurnResult(
        s: SessionState,
        turn: LiveTurn,
        result: NativeCompletion,
    )

    fun startPromptSuggestions(
        s: SessionState,
        turn: LiveTurn,
        profile: String,
        canShow: () -> Boolean,
    )

    fun persistWorkspace(
        sync: Boolean = false,
        editComposer: ((SharedPreferences.Editor) -> Unit)? = null,
    ): Boolean

    fun clearDraft(
        slot: String,
        expected: PendingDraft,
    )

    fun findSubmissionDraft(
        profile: String?,
        key: String,
        text: String,
        files: List<ComposerAttachment>,
        firstTurn: FirstTurnModel?,
    ): PendingDraft?

    fun clearTransferredDraft(
        original: PendingDraft?,
        profile: String?,
        key: String,
        text: String,
        files: List<ComposerAttachment>,
        firstTurn: FirstTurnModel?,
    )

    fun requestSessionHistory(
        s: SessionState,
        force: Boolean = false,
    )

    fun stopPhoneWork(
        owner: String,
        stopped: StopRecord,
    ): Boolean

    fun reviewObservedPrompt(
        s: SessionState,
        turn: LiveTurn,
        finish: (NativeCompletion) -> Unit,
        unauthorized: (Int) -> Unit,
    ): Boolean

    fun reviewDetachedPrompt(
        s: SessionState,
        turn: LiveTurn,
        manual: Boolean,
        persist: () -> Boolean,
        finish: (NativeCompletion) -> Unit,
        unauthorized: (Int) -> Unit,
    ): Boolean

    fun serverQueueSupportsHold(sessionKey: String): Boolean

    fun markServerQueueTemporarilyHeld(sessionKey: String)

    fun evaluateRetryLast(
        s: SessionState,
        turn: LiveTurn,
        action: NativeRecoveryAction,
        request: RetryLastRequest,
    ): RetryLastPlan

    fun handle401(genAtRequest: Int)
}

/** Narrow write/side-effect ports bound immutably to one account for `TurnConnectController` (#1744 types). */
internal interface TurnConnectPorts {
    val state: ChatState
    val scope: CoroutineScope
    val prefs: SharedPreferences
    val accountKey: String
    val ownerIdentity: () -> String

    fun gatewayAuthGeneration(profile: String): Long

    suspend fun openGateway(
        profile: String,
        expectedAuthentication: Long,
        reconnect: NativeReplayCursor? = null,
    ): NativeGatewayConnection

    fun socketRouteEpoch(profile: String): Long

    fun checkUserOpening(
        profile: String,
        sessionId: String,
    )

    suspend fun requireAuthorized(profile: String)

    fun onContractObserved(
        profile: String,
        contract: NativeChatContract,
    )

    fun quarantineForkSession(s: SessionState)

    fun sessionAliases(
        profile: String,
        id: String?,
    ): Set<String>

    fun reanchorArtifactSource(
        existing: ReplyArtifactSource?,
        s: SessionState,
        attached: NativeAttachment,
        requestedId: String?,
        aliases: Set<String>,
    ): ReplyArtifactSource?

    fun captureArtifactSource(s: SessionState): ReplyArtifactSource?

    fun recordAttachmentSnapshot(
        sessionKey: String,
        attached: NativeAttachment,
        profile: String,
    )

    fun seedSessionParameters(
        sessionKey: String,
        profile: String,
        attached: NativeAttachment,
        firstTurn: FirstTurnModel?,
        firstTurnVerified: Boolean,
    )

    fun searchInvalidationEpoch(storedSessionId: String): Long

    fun searchLocalSupersedeEpoch(storedSessionId: String): Long

    fun recordLocalSearchAccepted(
        entry: DirectorySession,
        accepted: ChatMsg,
        expectedEpoch: Long?,
        expectedSupersede: Long?,
    )

    fun persistWorkspace(sync: Boolean = false): Boolean

    fun clearTransferredDraft(
        original: PendingDraft?,
        profile: String?,
        key: String,
        text: String,
        files: List<ComposerAttachment>,
        firstTurn: FirstTurnModel?,
    )

    fun observeRelay(
        attached: NativeAttachment,
        profile: String,
    ): RelayWindow?

    fun readAttachment(attachment: ComposerAttachment): ByteArray

    suspend fun verifyPlacement(
        placement: ProjectPlacement,
        profile: String,
        attached: NativeAttachment,
        check: () -> Unit,
    )

    suspend fun checkReferences(
        selection: ReferenceSelection,
        destination: ReferenceTarget,
        connection: NativeGatewayConnection,
    )

    fun captureSubagents(
        s: SessionState,
        turn: LiveTurn,
    )

    fun markRewindSubmissionAccepted(
        s: SessionState,
        submissionId: String,
        admissionId: String,
    )

    fun requestSessionHistory(
        s: SessionState,
        force: Boolean = false,
    )

    fun handle401(genAtRequest: Int)

    fun reportChatRouteFailure(
        profile: String,
        error: Exception,
        creating: Boolean = false,
        expectedGrant: Long,
    )

    fun recordSubmissionFailure(
        s: SessionState,
        turn: LiveTurn,
        pending: NativeCheckpoint,
        error: Exception,
        safe: Boolean,
        submissionId: String,
    )

    fun clearRevokedSession(s: SessionState)

    fun mergeResolvedAliasShell(
        s: SessionState,
        same: SessionState,
        cancelDuplicate: (SessionState) -> Unit,
    ): String?

    fun branchPrefs(profile: String?): SharedPreferences

    fun launchForkConfirm(work: suspend () -> Unit): Job
}

/** Narrow write/side-effect ports bound immutably to one account for `TurnDispatchController`. */
internal interface TurnDispatchPorts {
    val state: ChatState
    val scope: CoroutineScope
    val prefs: SharedPreferences
    val accountKey: String
    val mobileActions: MobileActionChat?

    fun captureProjectOpeningGuard(opening: ProjectOpening): () -> Boolean

    fun persistWorkspace(
        sync: Boolean = false,
        editComposer: ((SharedPreferences.Editor) -> Unit)? = null,
    ): Boolean

    fun sendGroup(
        s: SessionState,
        text: String,
        files: List<ComposerAttachment>,
        consumeDraft: Boolean,
        finishEdit: (Boolean) -> Unit = {},
    ): Boolean

    fun inputHistoryFor(target: SessionState): ComposerHistory?

    fun captureArtifactSource(s: SessionState): ReplyArtifactSource?

    fun findSubmissionDraft(
        profile: String?,
        key: String,
        text: String,
        files: List<ComposerAttachment>,
        firstTurn: FirstTurnModel?,
    ): PendingDraft?

    fun chatContract(profile: String?): NativeChatContract?

    fun setChatContract(
        profile: String,
        contract: NativeChatContract,
    )

    suspend fun preparePhonePrompt(
        session: SessionState,
        profile: String,
        first: Boolean,
        onOrdinary: (preview: PhonePromptPreview, fingerprint: String?) -> Unit,
    ): PreparedPhonePrompt?

    suspend fun prepareProjectOpening(
        opening: ProjectOpening,
        hasAttachments: Boolean,
        firstTurn: FirstTurnModel?,
        current: () -> Boolean,
        allowed: (NativeAttachment) -> Boolean,
    ): PreparedProjectSession

    fun persistNewSessionDraft(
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
    ): Boolean

    fun rememberSentAttachments(
        sessionKey: String,
        attachments: List<ComposerAttachment>,
        profile: String?,
    )

    fun startedForegroundReply(
        s: SessionState,
        turn: LiveTurn,
        restoring: Boolean,
    )

    fun buildSingleQueueAction(
        s: SessionState,
        entry: QueuedPrompt,
    ): LocalQueueAction? = null

    fun handle401(genAtRequest: Int)
}

/**
 * Coordinates the three pure-Kotlin turn orchestration controllers bound immutably to one account.
 * Recomposition updates only read-only [TurnLivePolicySnapshot] via [publishPolicy] (from `SideEffect`);
 * leaving composition or switching accounts calls [retire] (from `DisposableEffect.onDispose`).
 */
internal class TurnOrchestrator(
    val access: RetirableTurnAccessGuard,
    settlementPorts: TurnSettlementPorts,
    connectPorts: TurnConnectPorts,
    dispatchPorts: TurnDispatchPorts,
) {
    val settlement: TurnSettlementController
    val connect: TurnConnectController
    val dispatch: TurnDispatchController

    init {
        var connectTarget: TurnConnectController? = null
        settlement =
            TurnSettlementController(
                access = access,
                ports = settlementPorts,
                connectNative = { s, turn, retrySubmission ->
                    checkNotNull(connectTarget) { "TurnConnectController not yet initialized" }
                        .connectNative(s, turn, retrySubmission = retrySubmission)
                },
            )
        connect =
            TurnConnectController(
                access = access,
                ports = connectPorts,
                settlement = settlement,
            )
        connectTarget = connect
        dispatch =
            TurnDispatchController(
                access = access,
                ports = dispatchPorts,
                settlement = settlement,
                connect = connect,
            )
    }

    fun publishPolicy(next: TurnLivePolicySnapshot) {
        access.publishPolicy(next)
    }

    fun retire() {
        access.retire()
    }

    fun commitTurn(
        s: SessionState,
        turn: LiveTurn,
    ) = settlement.commitTurn(s, turn)

    fun finishNative(
        s: SessionState,
        turn: LiveTurn,
        result: NativeCompletion,
        refusal: Exception? = null,
        inspectedOnly: Boolean = false,
    ) = settlement.finishNative(s, turn, result, refusal, inspectedOnly)

    fun holdDesktopDelivery(
        s: SessionState,
        turn: LiveTurn? = s.live,
    ) = settlement.holdDesktopDelivery(s, turn)

    fun blockStoppedPhoneTurn(
        s: SessionState,
        stopped: StopRecord,
    ) = settlement.blockStoppedPhoneTurn(s, stopped)

    fun inspectInterrupted(
        s: SessionState,
        turn: LiveTurn,
        manual: Boolean,
    ) = settlement.inspectInterrupted(s, turn, manual)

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
    ) = connect.connectNative(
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

    fun observeDirectorySession(s: SessionState) = connect.observeDirectorySession(s)

    suspend fun startNative(
        s: SessionState,
        text: String,
        key: String,
        restoring: Boolean = false,
        fromQueue: Boolean = false,
        attachments: List<ComposerAttachment> = if (restoring) s.nativePending?.attachments.orEmpty() else s.draftAttachments,
        consumeDraft: Boolean = true,
        onAdmissionOutcome: ((Result<Unit>) -> Unit)? = null,
        displayText: String? = null,
        rewrittenReply: DraftReply? = null,
        singleEntry: LocalQueueAction? = null,
        reviewDelivery: ReviewDelivery? = null,
    ): Boolean =
        dispatch.startNative(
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

    suspend fun submitRewoundTurn(
        target: SessionState,
        submissionId: String,
        draft: String,
        attachments: List<ComposerAttachment>,
        reply: DraftReply?,
    ) = dispatch.submitRewoundTurn(target, submissionId, draft, attachments, reply)

    suspend fun sendDroppedPhoto(
        s: SessionState,
        file: ComposerAttachment,
    ): Boolean = dispatch.sendDroppedPhoto(s, file)

    suspend fun dispatchQueued(
        s: SessionState,
        item: QueuedPrompt,
        singleEntry: LocalQueueAction? = null,
        onAdmissionOutcome: ((Result<Unit>) -> Unit)? = null,
    ): Boolean =
        dispatch.startNative(
            s = s,
            text = item.text,
            key = item.id,
            fromQueue = true,
            attachments = item.attachments,
            consumeDraft = !item.separateDraft,
            onAdmissionOutcome = onAdmissionOutcome,
            singleEntry = singleEntry,
        )

    suspend fun restorePending(
        s: SessionState,
        text: String,
        key: String,
    ): Boolean =
        dispatch.startNative(
            s = s,
            text = text,
            key = key,
            restoring = true,
            attachments = s.nativePending?.attachments.orEmpty(),
        )

    suspend fun sendPlainText(
        s: SessionState,
        text: String,
        key: String,
    ): Boolean =
        dispatch.startNative(
            s = s,
            text = text,
            key = key,
            attachments = emptyList(),
            consumeDraft = false,
        )

    fun choicePhaseFor(
        s: SessionState,
        cardKey: String,
    ): ChoiceCardPhase = dispatch.choicePhaseFor(s, cardKey)

    fun chooseCardOption(
        s: SessionState,
        cardKey: String,
        card: AssistantCard.Choices,
        option: String,
        onSettled: (ChoiceSelectionOutcome) -> Unit,
    ): Boolean = dispatch.chooseCardOption(s, cardKey, card, option, onSettled)

    fun send(
        s: SessionState,
        text: String,
        fromEditor: Boolean = false,
        rememberInput: Boolean = false,
    ) = dispatch.send(s, text, fromEditor, rememberInput)

    fun sendGroup(
        s: SessionState,
        text: String,
        files: List<ComposerAttachment>,
        consumeDraft: Boolean,
        finishEdit: (Boolean) -> Unit = {},
    ): Boolean = dispatch.sendGroup(s, text, files, consumeDraft, finishEdit)

    fun stop(
        s: SessionState,
        turn: LiveTurn,
    ) = settlement.stop(s, turn)

    fun retryLast(
        s: SessionState,
        confirmReplay: Boolean = false,
    ): Boolean = settlement.retryLast(s, confirmReplay)

    fun retryLast(
        s: SessionState,
        request: RetryLastRequest,
    ): Boolean = settlement.retryLast(s, request)
}
