package app.hermes.android

import androidx.compose.runtime.mutableStateMapOf

internal enum class RecoveryKind { Submission, History, Terminal }

/** Only a transport refusal before any admission, upload or action can be explicitly scheduled. */
internal fun SessionState.noSubmissionEffects(
    turn: LiveTurn,
    checkpoint: NativeCheckpoint,
): Boolean {
    val stream = turn.native ?: return false
    if (live !== turn ||
        turn.finished ||
        turn.waitingApproval ||
        stream.held != null ||
        stream.completion != null ||
        stream.stopping ||
        feedback.pendingStop() != null ||
        observedNative != null ||
        directoryViewOnly ||
        stale ||
        previewUnavailable ||
        hostedRoomKey != null ||
        desktopUnconfirmed ||
        nativePending != checkpoint ||
        lastCreateKey.isBlank() ||
        checkpoint.maybeAccepted ||
        checkpoint.admissionId.isNotBlank() ||
        checkpoint.inputQueued ||
        checkpoint.uploads != NativeUploadState() ||
        stream.inputQueued ||
        stream.admissionId.isNotBlank() ||
        stream.generation != null ||
        stream.confirmedInputRow != null ||
        stream.inputEvidence != null ||
        turn.parts.any { it !is Part.Error && it !is Part.Note }
    ) {
        return false
    }
    return pendingText.isNotBlank() || checkpoint.attachments.isNotEmpty()
}

internal fun executionState(
    turn: LiveTurn,
    checkpoint: NativeCheckpoint?,
    refused: Boolean,
    draftRetained: Boolean,
): ErrorPartialExecutionState {
    val stream = turn.native
    val tools = turn.parts.count { it is Part.Tool || it is Part.Subagent }
    val partial = turn.parts.any { it is Part.Text && it.text.isNotEmpty() || it is Part.Reasoning || it is Part.Interim }
    val possible =
        checkpoint == null ||
            checkpoint.maybeAccepted ||
            checkpoint.admissionId.isNotEmpty() ||
            stream?.admissionId?.isNotBlank() == true ||
            stream?.generation != null ||
            stream?.confirmedInputRow != null ||
            checkpoint.uploads != NativeUploadState() ||
            !refused
    return ErrorPartialExecutionState(
        deliveryState =
            when {
                tools > 0 || partial -> ErrorDeliveryState.PARTIAL_OUTPUT_OR_TOOLS_RAN
                possible -> ErrorDeliveryState.MAYBE_ACCEPTED
                else -> ErrorDeliveryState.CONFIRMED_FAILED_NO_SIDE_EFFECTS
            },
        draftPreserved = draftRetained,
        hasPartialOutput = partial,
        executedToolCount = tools,
        hasNonIdempotentSideEffects = tools > 0,
    )
}

/**
 * In-memory, single-owner evidence for a failed operation. Never substitute the foreground editor,
 * regenerate a prompt or persist its contents in WorkManager. Losing this witness invalidates the job.
 */
internal class RecoveryTicket(
    val target: TaskLocation,
    val kind: RecoveryKind,
    val report: StructuredErrorReport,
    private val session: SessionState,
    private val routeEpoch: Long = 0,
) {
    val scope =
        RetryExecutionScope(
            target.owner.server,
            target.owner.account,
            target.owner.profile,
            target.sessionId ?: target.sessionKey,
            authEpoch = target.owner.authentication,
            grantRevision = target.owner.grant,
            sessionTurnEpoch = target.startedAt ?: session.historyEpoch,
        )
    val request =
        taskKey(
            kind.name,
            target.submission,
            target.sessionKey,
            target.admission,
            target.replayEpoch,
            target.generation?.toString(),
            target.accessRevision.toString(),
            target.owner.login.toString(),
            target.owner.profileEpoch.toString(),
            target.sessionEpoch.toString(),
        )
    private val turn = session.live
    private val checkpoint = session.nativePending
    private val draft = session.composerEditor.text
    private val draftFiles = session.draftAttachments
    private val rewrite = session.rewrite
    private val queue = session.queue
    private val history = session.historyEpoch
    private val lastRow = session.messages.lastOrNull()
    private val historyError = session.historyError
    private val textDigest = RetryAfterScheduler.sha256Base64Url(session.pendingText)
    private val payload = taskKey(textDigest, checkpoint?.encode()?.toString())
    private val digest = RetryAfterScheduler.sha256Base64Url(payload)
    val idempotencyKey = RetryAfterScheduler.computeIdempotencyKey(scope, request, digest)

    fun sameOperation(task: ArmedRetryTask): Boolean =
        task.scope == scope &&
            task.payloadDigest == digest &&
            task.idempotencyKey == idempotencyKey &&
            task.errorCategory == report.category &&
            task.retryAtEpochMs == report.retryAfter?.retryAtEpochMs

    fun visible(access: TaskAccess): Boolean {
        if (access.resolve(target) !== session) return false
        return when (kind) {
            RecoveryKind.Submission -> target.sameTurn(session) && session.live?.native?.recoveryAction != null
            RecoveryKind.History -> historyError != null && history == session.historyEpoch && session.historyError == historyError
            RecoveryKind.Terminal -> session.live == null || session.live === turn
        }
    }

    fun unchangedInput(): Boolean =
        session.live === turn &&
            session.lastCreateKey == target.submission &&
            session.accessRevision == target.accessRevision &&
            session.composerEditor.text === draft &&
            session.draftAttachments == draftFiles &&
            session.rewrite === rewrite &&
            session.queue == queue &&
            RetryAfterScheduler.sha256Base64Url(session.pendingText) == textDigest &&
            !session.replacement.writing

    fun cleanOriginal(): Boolean =
        kind == RecoveryKind.Submission &&
            turn != null &&
            checkpoint != null &&
            target.sameTurn(session) &&
            session.historyEpoch == history &&
            session.messages.lastOrNull() == lastRow &&
            session.runJob?.isActive != true &&
            turn.native?.recoveryAction != null &&
            session.noSubmissionEffects(turn, checkpoint) &&
            unchangedInput()

    fun sameNetwork(access: TaskAccess): Boolean = access.routeEpoch == routeEpoch && access.canReachTarget(target)

    fun eligible(access: TaskAccess): Boolean =
        sameNetwork(access) &&
            report.retryPolicy.canArmAutoRetry &&
            !report.partialState.hasPossibleSideEffects &&
            access.maySubmit(target) &&
            cleanOriginal()

    fun arm(
        scheduler: RetryAfterScheduler,
        access: TaskAccess,
    ): ArmRetryOutcome {
        if (!eligible(access)) return ArmRetryOutcome.Rejected(RetryInvalidationReason.POLICY_DISALLOWED, "任务已变化。请核对原消息。")
        return scheduler.armRetryOnce(report, scope, request, payload)
    }

    /** The socket may have attached a newly created chat; this never grants a different existing sid. */
    fun mayDispatch(
        access: TaskAccess,
        attached: NativeAttachment? = null,
    ): Boolean {
        if (!sameNetwork(access) ||
            !access.retains(target.owner, target.sessionId) ||
            access.session(target.sessionKey) !== session ||
            !unchangedInput() ||
            turn == null ||
            turn.finished ||
            turn.native?.admissionId?.isNotBlank() == true ||
            session.feedback.pendingStop() != null ||
            session.previewUnavailable ||
            session.directoryViewOnly ||
            session.botProfile != target.owner.profile ||
            session.stale ||
            session.historyEpoch != history ||
            session.messages.lastOrNull() != lastRow ||
            turn.parts.any { it !is Part.Error && it !is Part.Note }
        ) {
            return false
        }
        if (target.sessionId != null && session.sessionId != target.sessionId) return false
        if (attached != null &&
            (
                target.sessionId != null &&
                    target.sessionId != attached.resumeSessionId ||
                    target.historySessionId != null &&
                    target.historySessionId != attached.storedSessionId ||
                    !target.replayEpoch.isNullOrBlank() &&
                    attached.snapshot.nativeText("replay_epoch") != target.replayEpoch
            )
        ) {
            return false
        }
        return true
    }

    fun context(revoked: Boolean) =
        RetryContextSnapshot(
            scope.serverOrigin,
            scope.accountId,
            scope.botProfile,
            scope.sessionId,
            scope.authEpoch,
            scope.grantRevision,
            sessionTurnEpochs = mapOf(scope.sessionId to scope.sessionTurnEpoch),
            revoked = revoked,
        )
}

internal class TaskRecoveries {
    private val reports = mutableStateMapOf<String, RecoveryTicket>()

    fun record(
        access: TaskAccess,
        session: SessionState,
        signal: ErrorSignal,
        kind: RecoveryKind,
    ) {
        val target = access.locate(session) ?: return
        if (kind == RecoveryKind.History &&
            reports[session.key]?.let { it.kind == RecoveryKind.Submission && it.visible(access) } == true
        ) {
            return
        }
        val classified = ErrorRecoveryClassifier.classify(signal)
        val report =
            classified.copy(
                actions =
                    classified.actions.mapNotNull { action ->
                        when (action.kind) {
                            ErrorRecoveryActionKind.RETRY_IN_PLACE ->
                                when (kind) {
                                    RecoveryKind.History -> action.copy(labelOverride = "重新加载记录")
                                    RecoveryKind.Submission -> action.takeIf { !classified.partialState.hasPossibleSideEffects }
                                    RecoveryKind.Terminal -> null
                                }
                            ErrorRecoveryActionKind.ARM_RETRY_AFTER -> action.takeIf { kind == RecoveryKind.Submission }
                            ErrorRecoveryActionKind.RECOVER_DRAFT ->
                                action
                                    .takeIf { classified.partialState.draftPreserved }
                                    ?.copy(labelOverride = "查看原稿")
                            ErrorRecoveryActionKind.COMPACT_CONTEXT ->
                                action.takeIf {
                                    !session.sessionId.isNullOrBlank() &&
                                        session.live == null
                                }
                            ErrorRecoveryActionKind.RESTART_LOCAL_RUNTIME ->
                                action.takeIf { signal.isLocalRuntime }?.copy(
                                    labelOverride = "查看本机运行状态",
                                )
                            ErrorRecoveryActionKind.FREE_STORAGE -> action.copy(labelOverride = "查看手机存储空间")
                            ErrorRecoveryActionKind.RELOGIN -> action.copy(labelOverride = "重新选择连接")
                            ErrorRecoveryActionKind.RUN_DOCTOR -> action.copy(labelOverride = "查看诊断")
                            else -> action
                        }
                    },
            )
        reports[session.key] = RecoveryTicket(target, kind, report, session, access.routeEpoch)
    }

    fun ticket(
        session: SessionState,
        access: TaskAccess,
    ) = reports[session.key]?.takeIf { it.visible(access) }

    fun ticket(task: ArmedRetryTask) = reports.values.singleOrNull { it.sameOperation(task) }

    fun dismiss(ticket: RecoveryTicket) {
        if (reports[ticket.target.sessionKey] === ticket) reports.remove(ticket.target.sessionKey)
    }

    fun discardRevoked(access: TaskAccess) {
        reports.keys.filter { access.resolve(reports[it]?.target) == null }.forEach(reports::remove)
    }
}
