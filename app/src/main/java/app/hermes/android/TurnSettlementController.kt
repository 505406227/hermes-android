package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Pure-Kotlin settlement, stop, interrupted-review, and retry-last orchestration extracted from `MainActivity.kt`.
 * Uses only narrow [TurnAccessGuard] + [TurnSettlementPorts]; zero Compose, zero `hostProvider()` redirects (#1743).
 */
internal class TurnSettlementController(
    private val access: TurnAccessGuard,
    private val ports: TurnSettlementPorts,
    private val connectNative: (SessionState, LiveTurn, Boolean) -> Unit,
) {
    /** 原生回合完成后保留实际流式思考和子代理；未决审批随回合失效。 */
    fun commitTurn(
        s: SessionState,
        turn: LiveTurn,
    ) {
        val state = ports.state
        if (access.retired || !access.isLogged) return
        if (s.live !== turn || !state.turnExecution.claimCommit(turn)) return
        s.live = null
        s.approvalBusy = null
        if (s.previewUnavailable ||
            !access.canDisplayProfile(s.botProfile) ||
            access.isSessionHidden(s.botProfile, s.sessionId) ||
            access.isSessionHidden(s.botProfile, s.storedSessionId)
        ) {
            return
        }
        val recorded = turn.historyParts()
        val native = turn.native
        val verified = ports.artifactSourceVerified(turn.artifactSource, s)
        if (verified != null && native?.confirmedInputRow != null) {
            native.userMessage = native.userMessage?.let(verified)
        }
        val notice = native?.delegationNoticeMessage(turn.startedAt)
        s.messages = s.messages.withDelegationNotice(notice)
        val user = native?.userMessage
        val userRow = native?.confirmedInputRow
        val admission = native?.admissionId?.ifBlank { null }
        if (native != null) s.messages = s.messages.commitInput(native)
        val replayed = s.messages.runningTools(native, recorded.filterIsInstance<Part.Tool>())
        s.messages = s.messages.settleRunningTools(replayed)
        val parts = if (replayed.isEmpty()) recorded else recorded.filterNot { it is Part.Tool && it.callId in replayed }
        val searchEntry =
            s.searchEntry(state.directory)?.takeIf { access.canDisplayProfile(s.botProfile) && !access.isSessionDenied(s) }
        val expectedSearchEpoch =
            searchEntry?.let { entry ->
                if (turn.searchInvalidationStoredId == entry.storedSessionId) {
                    turn.searchInvalidationEpoch
                } else {
                    ports.searchInvalidationEpoch(entry.storedSessionId)
                }
            }
        val expectedLocalSupersedeEpoch =
            searchEntry?.let { entry ->
                if (turn.searchInvalidationStoredId == entry.storedSessionId) {
                    turn.searchLocalSupersedeEpoch
                } else {
                    ports.searchLocalSupersedeEpoch(entry.storedSessionId)
                }
            }
        val acceptedUser = user?.takeIf { userRow != null || admission != null }?.copy(serverId = userRow, nativeAdmissionId = admission)
        if (parts.isEmpty()) {
            if (searchEntry != null && (acceptedUser != null || notice != null)) {
                ports.recordCommitUserOrNoticeSearch(
                    searchEntry,
                    acceptedUser,
                    notice,
                    expectedSearchEpoch,
                    expectedLocalSupersedeEpoch,
                )
            }
            return
        }
        // sentAt 记回合开始时刻：刷新/冷启动合并时用来判断本地副本是否已被服务端收录（P2-10）
        val row = native?.completion?.assistantRowId
        val message =
            ChatMsg(
                "assistant",
                parts,
                serverId = row,
                sentAt = turn.startedAt,
                nativeAdmissionId = native?.admissionId?.ifBlank { null },
                completedReply = turn.endedStatus == "completed",
                nativeFailure = turn.failureHistory(),
            ).let { verified?.invoke(it) ?: it }
        s.messages = s.messages.commitAssistant(message)
        ports.recordCommitArtifacts(
            s = s,
            turn = turn,
            message = message,
            row = row,
            searchEntry = searchEntry,
            acceptedUser = acceptedUser,
            notice = notice,
            expectedSearchEpoch = expectedSearchEpoch,
            expectedLocalSupersedeEpoch = expectedLocalSupersedeEpoch,
        )
    }

    fun finishNativeGuarded(
        s: SessionState,
        turn: LiveTurn,
        native: NativeTurnStream,
        result: NativeCompletion,
        refusal: Exception? = null,
        inspectedOnly: Boolean = false,
    ) {
        val state = ports.state
        if (access.retired || !access.isLogged) return
        if (s.previewUnavailable ||
            !access.canDisplayProfile(s.botProfile) ||
            access.isSessionHidden(s.botProfile, s.sessionId) ||
            access.isSessionHidden(s.botProfile, s.storedSessionId)
        ) {
            s.live = null
            s.approvalBusy = null
            if (!access.isAwaitingDirectoryCheck() && !access.isAwaitingRecovery(s)) s.observedNative = null
            return
        }
        s.endStop(turn)
        native.completion = result
        if (native.confirmedInputRow != null) s.reconcileLiveInput()
        val referenceRow = result.userRowId
        val reads = native.referenceReads
        if (referenceRow != null && reads != null && native.admissionId.isNotBlank()) {
            s.sentReferences[referenceRow] = SentReferences(s.pendingText, reads)
        }
        native.notice = null
        native.recoveryAction = null
        val childCursor = ports.captureSubagents(s, turn, result)
        if (childCursor != null) s.subagentCursor = rewindSubagentCursor(s.subagentCursor, childCursor)
        if (native.admissionId.isNotBlank()) {
            s.messages = s.messages.advanceNativeFailures(native.admissionId, native.generation, result.userRowId ?: result.assistantRowId)
        }
        turn.sealReasoning(System.currentTimeMillis())
        val originalFiles = s.nativePending?.attachments.orEmpty()
        val checkpoint = s.nativePending
        val stored = s.historySessionId
        val uploadSession = s.sessionId
        val profile = s.botProfile
        if (checkpoint != null &&
            referenceRow != null &&
            stored != null &&
            uploadSession != null &&
            profile != null &&
            originalFiles.any { it.isImage } &&
            native.admissionId.isNotBlank() &&
            native.admissionId == checkpoint.admissionId
        ) {
            // Losing a display-only receipt must never make a completed prompt eligible for resubmission.
            try {
                ports.rememberSentPhotos(profile, stored, uploadSession, referenceRow, checkpoint, s.pendingText)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Best-effort startup download recovery.
            }
        }
        if (originalFiles.isNotEmpty() && result.status == "completed" && (s.botProfile == null || s.botProfile == access.primaryBot)) {
            val reply = ChatMsg("assistant", turn.parts.toList(), result.assistantRowId, turn.startedAt, native.admissionId)
            if (reply.workgroupMessageAction() != null) {
                ports.rememberWorkgroupOriginals(s, reply, originalFiles)
            }
        }
        val submissionId = s.lastCreateKey
        s.feedback.resolve(SessionIssue.Receipt, submissionId)
        val tempDraft = s.input
        val tempFiles = s.draftAttachments
        var finishedQueue = s.queue.afterCompletion(result, s.queueTurnId())
        if (inspectedOnly) finishedQueue = finishedQueue.pauseWaiting()
        var draft = tempDraft
        var files = tempFiles
        val unsent = s.nativePending?.takeIf { refusal != null && !it.maybeAccepted && native.admissionId.isBlank() }
        val hasUnsentContent = unsent != null && (unsent.attachments.isNotEmpty() || unsent.uploads.damaged || s.pendingText.isNotBlank())
        val unsentNewSession = hasUnsentContent && s.sessionId.isNullOrBlank()
        var recoveredNotice: String? = null
        var unsentTurnForNewSession: QueuedPrompt? = null
        var unsentFromQueueForNewSession = false
        val retainedPendingText = s.pendingText
        // applyRunEnded invalidates both submission keys.
        val transferredDraft =
            native.originalDraft?.takeIf {
                turn.createKey == submissionId &&
                    checkpoint != null &&
                    it.matchesPayload(profile, submissionId, retainedPendingText, checkpoint.returnedAttachments(), checkpoint.firstTurn)
            }
        var unreturnedDetachedReceipt = false
        if (unsentNewSession) {
            finishedQueue = finishedQueue.copy(firstTurn = unsent.firstTurn)
            val returnedFiles = unsent.returnedAttachments()
            val hadAttachment = returnedFiles.isNotEmpty()
            recoveredNotice =
                when {
                    refusal is FirstTurnMismatch -> refusal.message ?: "请重新选择模型，原稿已保留"
                    unsent.fromQueue -> if (hadAttachment) "这条消息已放回待发队列，可拖回输入框修改附件" else "消息未发出，已放回待发队列"
                    hadAttachment -> "消息已放回输入框，请检查附件后再发"
                    else -> "消息未发出，已放回输入框"
                }
            unsentTurnForNewSession =
                QueuedPrompt(
                    submissionId,
                    s.pendingText,
                    returnedFiles,
                    unsent.references,
                    reply = unsent.reply,
                    firstTurn = unsent.firstTurn,
                    separateDraft = unsent.separateDraft,
                )
            unsentFromQueueForNewSession = unsent.fromQueue
            s.messages = s.messages.filterNot { it.isLocalCopyOf(native.userMessage) }
            native.userMessage = null
        } else if (hasUnsentContent) {
            val editor = state.checkedReceiptEditor(s) { access.isSessionDenied(it) || access.crossesForkBoundary(it) }
            if (editor == null) {
                unreturnedDetachedReceipt = true
            } else {
                val editorQueue = if (editor === s) finishedQueue else editor.queue
                val editorDraft = if (editor === s) draft else editor.input
                val editorFiles = if (editor === s) files else editor.draftAttachments
                val recovered = recoverUnsubmittedNativeTurn(unsent, submissionId, s.pendingText, editorQueue, editorDraft, editorFiles)
                if (editor === s) {
                    finishedQueue = recovered.queue
                    draft = recovered.draft
                    files = recovered.files
                }
                val notice = if (refusal is FirstPhoneInputChanged) refusal.message ?: recovered.notice else recovered.notice
                recoveredNotice = notice
                state.returnedDrafts.stage(
                    editor,
                    submissionId,
                    NewChatDraft(recovered.queue, recovered.draft, recovered.files),
                    notice,
                    expected = transferredDraft?.takeIf { it.returnedTo(editor.botProfile, submissionId, recovered) },
                    checkpoint = s.returnedCheckpoint(editor, submissionId, retainedPendingText, checkpoint),
                )
                s.messages = s.messages.filterNot { it.isLocalCopyOf(native.userMessage) }
                native.userMessage = null
            }
        }
        if (native.admissionId.isNotBlank()) {
            s.localMessageActivityAt = System.currentTimeMillis()
            ports.notifyDirectoryChanged(s.botProfile)
            if (submissionId.isNotBlank()) {
                ports.completeRewindSubmittedRecovery(s, submissionId)
            }
        }
        if (!unreturnedDetachedReceipt) s.nativePending = null
        s.observedNative = null
        applyRunEnded(s, turn, result.status, result.error, System.currentTimeMillis())
        if (unreturnedDetachedReceipt) {
            s.lastCreateKey = submissionId
            s.pendingText = retainedPendingText
        }
        if ((refusal != null && result.status != "cancelled") || result.status in setOf("failed", "error") || result.error.isNotBlank()) {
            ports.recordTerminalFailure(s, turn, checkpoint, result, refusal, submissionId, recoveredNotice)
        }
        if (access.canDisplayProfile(s.botProfile)) {
            ports.captureTurnResult(s, turn, result)
        }
        if (!inspectedOnly &&
            result.status == "completed" &&
            result.storageIssue == null &&
            profile != null &&
            !access.isMinimalMode
        ) {
            ports.startPromptSuggestions(s, turn, profile) {
                access.isLogged &&
                    state.current === s &&
                    access.isInChatDestination() &&
                    !access.isWorkspaceOpen() &&
                    access.canChat(profile) &&
                    !access.isSessionDenied(s)
            }
        }
        s.queueIdleConfirmed = true
        if (recoveredNotice != null && s.sessionId.isNullOrBlank()) {
            state.returnUnsubmittedNewSession(
                session = s,
                submissionId = submissionId,
                queue = finishedQueue,
                draft = tempDraft,
                files = tempFiles,
                notice = recoveredNotice,
                prefs = ports.prefs,
                unsentTurn = unsentTurnForNewSession,
                unsentFromQueue = unsentFromQueueForNewSession,
                expected =
                    unsentTurnForNewSession?.let { item ->
                        transferredDraft?.takeIf { it.matchesPayload(s.botProfile, item.id, item.text, item.attachments, item.firstTurn) }
                    },
            )
            ports.persistWorkspace(sync = true)
            return
        }
        val saved =
            if (hasUnsentContent && !unreturnedDetachedReceipt) {
                ports.persistWorkspace(sync = true).also { if (!it) state.returnedDrafts.warn() }
            } else if (s.receiptEditorKey != null || (finishedQueue == s.queue && draft == s.input && files == s.draftAttachments)) {
                ports.persistWorkspace(sync = true)
            } else {
                val committed = ports.persistWorkspace(sync = true) { s.writeComposerCheckpoint(it, finishedQueue, draft, files) }
                if (committed) {
                    s.setSavedComposer(finishedQueue, draft, files)
                } else {
                    s.saveComposer(finishedQueue, draft, files)
                }
                committed
            }
        if (saved &&
            !hasUnsentContent &&
            transferredDraft != null &&
            s.unmovedDraftSlot == null &&
            state.sessions[s.receiptEditorKey]?.unmovedDraftSlot == null
        ) {
            ports.clearDraft(transferredDraft.slot, expected = transferredDraft)
        }
        if (state.currentKey != s.key || (SessionBubbleHost.current?.session === s && !access.isActivityStarted())) {
            commitTurn(s, turn)
        }
        if (!inspectedOnly) {
            if (childCursor != null) ports.watchSubagents(s, restart = true)
            ports.fetchTitle(s)
        } else if (state.current === s) {
            ports.requestSessionHistory(s, force = true)
        }
    }

    fun finishNative(
        s: SessionState,
        turn: LiveTurn,
        result: NativeCompletion,
        refusal: Exception? = null,
        inspectedOnly: Boolean = false,
    ) {
        if (access.retired || !access.isLogged) return
        val native = turn.native ?: return
        if (s.live !== turn || turn.finished || !ports.state.turnExecution.claimFinish(turn)) return
        try {
            finishNativeGuarded(s, turn, native, result, refusal, inspectedOnly)
        } catch (t: Throwable) {
            if (!turn.finished) ports.state.turnExecution.releaseFinishClaim(turn)
            throw t
        }
    }

    fun holdDesktopDelivery(
        s: SessionState,
        turn: LiveTurn? = s.live,
    ) {
        if (access.retired || !access.isLogged) return
        val state = ports.state
        val pending = s.nativePending ?: return
        val editor = state.checkedReceiptEditor(s) { access.isSessionDenied(it) || access.crossesForkBoundary(it) }
        val store = state.drafts
        val profile = s.botProfile
        if (editor == null || store == null || profile.isNullOrBlank() || editor.boundDraftSlot(store, profile) == null) {
            s.desktopUnconfirmed = true
            s.feedback.report(SessionIssue.Receipt, DESKTOP_DELIVERY_NOTICE, "desktop")
            turn?.native?.notice = DESKTOP_DELIVERY_NOTICE
            ports.persistWorkspace(sync = true)
            return
        }
        val keep = recoverDesktopDraft(pending, s.lastCreateKey, s.pendingText, editor.queue, editor.input, editor.draftAttachments)
        val paused = keep.queue
        s.desktopUnconfirmed = true
        s.feedback.pendingStop()?.let { stop ->
            s.feedback.resolve(SessionIssue.Stop, stop.operation)
            s.feedback.report(SessionIssue.StopOutcome, "旧版服务未确认停止，请核对原会话。本机待发已暂停。", stop.operation)
        }
        s.feedback.report(SessionIssue.Receipt, DESKTOP_DELIVERY_NOTICE, "desktop")
        val text = s.pendingText
        val key = s.lastCreateKey
        val files = pending.returnedAttachments()
        val original =
            if (turn == null) {
                ports.findSubmissionDraft(s.botProfile, key, text, files, pending.firstTurn)
            } else {
                turn.native?.originalDraft?.takeIf { s.live === turn && turn.createKey == key }
            }
        val prevEditorDesktop = editor.desktopUnconfirmed
        if (editor !== s) editor.desktopUnconfirmed = true
        s.nativePending = null
        s.pendingText = ""
        s.lastCreateKey = ""
        if (ports.persistWorkspace(sync = true) { editor.writeComposerCheckpoint(it, paused, keep.draft, keep.files) }) {
            if (editor !== s) editor.feedback.report(SessionIssue.Receipt, DESKTOP_DELIVERY_NOTICE, "desktop")
            editor.setSavedComposer(paused, keep.draft, keep.files)
            s.messages = s.messages.filterNot { it.isLocalCopyOf(turn?.native?.userMessage) }
            s.live = null
            if (editor.unmovedDraftSlot == null && s.unmovedDraftSlot == null && editor.botProfile == s.botProfile) {
                ports.clearTransferredDraft(
                    original?.takeIf { it.returnedTo(editor.botProfile, key, keep) },
                    editor.botProfile,
                    key,
                    text,
                    files,
                    pending.firstTurn,
                )
            }
            ports.requestSessionHistory(s, force = true)
        } else {
            editor.desktopUnconfirmed = prevEditorDesktop
            if (editor.queue.entries.isNotEmpty() && !editor.queue.paused) {
                editor.saveComposer(editor.queue.copy(paused = true))
            }
            s.nativePending = pending
            s.pendingText = text
            s.lastCreateKey = key
            turn?.native?.notice = DESKTOP_DELIVERY_NOTICE
        }
    }

    fun blockStoppedPhoneTurn(
        s: SessionState,
        stopped: StopRecord,
    ) {
        if (access.retired || !access.isLogged) return
        if (!ports.stopPhoneWork(ports.ownerIdentity(), stopped)) {
            s.feedback.report(SessionIssue.DraftStore, "本次手机操作已停用，停止记录未能保存，请检查手机存储", "phone-stop")
        }
    }

    fun inspectInterrupted(
        s: SessionState,
        turn: LiveTurn,
        manual: Boolean,
    ): Boolean {
        if (access.retired || !access.isLogged) return false
        if (s.observedNative != null) {
            if (manual && !access.isSessionDenied(s) && access.canDisplayProfile(s.botProfile)) {
                return ports.reviewObservedPrompt(
                    s,
                    turn,
                    finish = { result -> finishNative(s, turn, result, inspectedOnly = true) },
                    unauthorized = { auth -> if (!access.retired) ports.handle401(auth) },
                )
            }
            return false
        }
        if (access.isSessionDenied(s) || !access.canDisplayProfile(s.botProfile)) return false
        return ports.reviewDetachedPrompt(
            s = s,
            turn = turn,
            manual = manual,
            persist = { ports.persistWorkspace(sync = true) },
            finish = { result -> finishNative(s, turn, result, inspectedOnly = true) },
            unauthorized = { auth -> if (!access.retired) ports.handle401(auth) },
        )
    }

    fun stop(
        s: SessionState,
        turn: LiveTurn,
    ) {
        val state = ports.state
        if (!access.isLogged ||
            state.sessions[s.key] !== s ||
            access.isSessionDenied(s) ||
            !access.canDisplayProfile(s.botProfile) ||
            s.live !== turn ||
            turn.finished ||
            s.directoryViewOnly ||
            s.replacement.writing
        ) {
            return
        }
        val native = turn.native ?: return
        if (native.stopping || native.held != null || !s.holdWaitingForStop(turn)) return
        // Before hand-off the local coroutine is the only possible writer. Once uncertain,
        // keep its receipt reader alive and block any new submission until explicit review.
        if (s.stillBeforeSubmission(turn)) {
            val saved = s.nativePending ?: return
            state.turnExecution.invalidateAndCancel(s, expectedTurn = turn)
            if (s.nativePending === saved && s.stillBeforeSubmission(turn)) {
                finishNative(
                    s,
                    turn,
                    NativeCompletion("cancelled"),
                    refusal = ApiException("已停止发送，原稿已保留", maybeAccepted = false),
                )
            }
            return
        }
        val previous = s.feedback.pendingStop()
        val record = if (previous == null) StopRecord.capture(s, turn) else StopRecord.read(previous.operation)
        if (record == null || !record.belongsTo(s, turn)) {
            s.feedback.resolve(SessionIssue.Stop)
            s.feedback.report(SessionIssue.StopOutcome, if (previous == null) STOP_UNKNOWN else STOP_CHANGED)
            return
        }
        val key = previous?.operation ?: record.key()
        val connection = native.connection
        val desktop = connection?.contract == NativeChatContract.PlainDesktop
        val target = connection?.let { record.verifiedExecution(s, turn, it) }
        val confirmed = previous == null || s.stopAction(turn) == PendingStopAction.Retry
        native.stopCheckedOn = null
        // Revoke before any receipt review, including a stop in the offline
        // gap after the old transport closed. Do not infer a turn from a sid.
        if (target != null) connection.stopPhoneWork(target)
        if (record.canRevokePhone()) blockStoppedPhoneTurn(s, record)
        s.feedback.report(SessionIssue.Stop, STOP_UNKNOWN, key)
        if (!confirmed ||
            connection == null ||
            !access.canChat(s.botProfile) ||
            connection.subscription?.sessionId != record.sid ||
            target == null &&
            !desktop
        ) {
            when {
                connection != null && !desktop -> native.checkStopReceipt()
                s.runJob?.isActive == true -> NativeReconnectWake.fire()
                s.observedNative != null -> inspectInterrupted(s, turn, manual = true)
                s.nativePending?.hasSubmissionRisk == true -> inspectInterrupted(s, turn, manual = true)
                else -> s.feedback.report(SessionIssue.Stop, "本机待发已暂停，请查阅原会话确认任务状态", key)
            }
            return
        }
        val accessRevision = s.accessRevision
        val sessionEpoch = access.captureSessionEpoch(s.key)
        val grant = if (access.isDirectoryVerified()) access.avatarGrant(record.profile) else null
        if (grant == null) {
            when {
                !desktop -> native.checkStopReceipt()
                s.runJob?.isActive == true -> NativeReconnectWake.fire()
                s.observedNative != null -> inspectInterrupted(s, turn, manual = true)
                s.nativePending?.hasSubmissionRisk == true -> inspectInterrupted(s, turn, manual = true)
                else -> s.feedback.report(SessionIssue.Stop, "本机待发已暂停，请查阅原会话确认任务状态", key)
            }
            return
        }
        val stopIssue = s.feedback.pendingStop()
        native.stopping = true
        native.notice = null
        ports.scope.launch {
            fun retained(): Boolean =
                access.isLogged &&
                    state.sessions[s.key] === s &&
                    s.accessRevision == accessRevision &&
                    access.isSessionEpochCurrent(s.key, sessionEpoch) &&
                    access.canReceiveChat(record.profile, grant) &&
                    !access.isSessionDenied(s) &&
                    s.botProfile == record.profile &&
                    s.sessionId == record.sid

            fun current(): Boolean =
                retained() &&
                    record.belongsTo(s, turn) &&
                    native.connection === connection &&
                    connection.subscription?.sessionId == record.sid &&
                    !s.replacement.writing &&
                    s.feedback.pendingStop() === stopIssue
            try {
                if (!current()) return@launch
                val holdQueue = ports.serverQueueSupportsHold(s.key)
                val temporary =
                    connection.interruptTurn(record.sid, record.generation, holdQueue = holdQueue) {
                        if (!current() ||
                            !access.canChat(record.profile) ||
                            !desktop &&
                            (target == null || record.verifiedExecution(s, turn, connection) != target)
                        ) {
                            throw NativeTurnUnconfirmed()
                        }
                    }
                if (current()) s.feedback.report(SessionIssue.Stop, STOP_SENT, key, stopDispatched = true)
                if (temporary &&
                    retained() &&
                    (s.live === turn || turn.finished && s.live == null) &&
                    !access.isServerQueueResuming(s.key)
                ) {
                    ports.markServerQueueTemporarilyHeld(s.key)
                    s.feedback.report(SessionIssue.StopOutcome, TEMPORARY_HOLD_NOTICE, key)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (current() && !desktop) native.checkStopReceipt()
            } finally {
                if (native.connection === connection) native.stopping = false
            }
        }
    }

    fun retryLast(
        s: SessionState,
        confirmReplay: Boolean = false,
    ): Boolean =
        retryLast(
            s,
            RetryLastRequest(
                intent = if (confirmReplay) RetryLastIntent.ConfirmReplay else RetryLastIntent.RetryIfUnaccepted,
            ),
        )

    fun retryLast(
        s: SessionState,
        request: RetryLastRequest,
    ): Boolean {
        if (access.retired || !access.isLogged) return false
        val turn = s.live ?: return false
        val native = turn.native ?: return false
        val action = native.recoveryAction ?: return false
        if (request.isConsumed || !request.matches(turn, native, action)) return false
        when (val plan = ports.evaluateRetryLast(s, turn, action, request)) {
            RetryLastPlan.Ignore -> return false
            is RetryLastPlan.Notice -> {
                s.queueNotice = plan.message
                return false
            }
            RetryLastPlan.Inspect -> {
                return inspectInterrupted(s, turn, manual = true)
            }
            is RetryLastPlan.Connect -> {
                if (request.intent == RetryLastIntent.ConfirmReplay && !request.consumeForReplay()) {
                    return false
                }
                connectNative(s, turn, plan.retrySubmission)
                return true
            }
        }
    }
}

/**
 * Pure settlement-domain evaluator for `retryLast` (#1805 part 1).
 *
 * Keeps intent, turn/stream identity, phone-prompt snapshot drift, stop/revoke guards, and
 * maybe-accepted inspect-only semantics inside the settlement domain so UI wrappers cannot
 * upgrade a read-only inspect click into a resend when turn state changes late.
 */
internal fun evaluateRetryLastPlan(
    session: SessionState,
    turn: LiveTurn,
    currentSession: SessionState?,
    action: NativeRecoveryAction,
    request: RetryLastRequest,
    isActionable: Boolean,
    maySubmit: Boolean,
    matchesPromptSnapshot: (
        profile: String,
        phonePrompt: String,
        fingerprint: String?,
        first: Boolean,
    ) -> Boolean,
    hasActiveArmedRetry: () -> Boolean,
    cancelArmedRetryAndDismiss: () -> Unit,
): RetryLastPlan {
    val native = turn.native ?: return RetryLastPlan.Ignore
    if (request.isConsumed) return RetryLastPlan.Ignore
    if (!isActionable || turn.finished || currentSession !== session) return RetryLastPlan.Ignore
    if (!request.matches(turn, native, action)) return RetryLastPlan.Ignore
    if (native.reviewHeldTurn()) return RetryLastPlan.Ignore
    if (action == NativeRecoveryAction.BeforeAdmission) {
        val savedPrompt = session.nativePending
        val targetProfile = session.botProfile
        if (savedPrompt != null &&
            !savedPrompt.hasSubmissionRisk &&
            savedPrompt.phonePrompt.isNotBlank() &&
            targetProfile != null &&
            !matchesPromptSnapshot(
                targetProfile,
                savedPrompt.phonePrompt,
                savedPrompt.phonePromptFingerprint,
                savedPrompt.phonePromptFirst,
            )
        ) {
            cancelArmedRetryAndDismiss()
            return RetryLastPlan.Notice("手机附加说明或自定义块设置已变更，原稿、附件与引用已保留，请核对后重新发送。")
        }
        if (session.feedback.pendingStop() != null) {
            return RetryLastPlan.Notice("已停止发送，请先核对原任务状态。")
        }
        if (request.intent == RetryLastIntent.InspectOnly) {
            return RetryLastPlan.Inspect
        }
        if (!maySubmit || !session.stillBeforeSubmission(turn) || hasActiveArmedRetry()) {
            return RetryLastPlan.Notice("请先核对原任务和预约状态。")
        }
    } else if (session.observedNative == null && session.nativePending?.hasSubmissionRisk != true) {
        return RetryLastPlan.Notice("发送状态已变化。请检查原稿。")
    }
    if (session.observedNative != null ||
        action == NativeRecoveryAction.Reconnect ||
        request.intent == RetryLastIntent.InspectOnly
    ) {
        return RetryLastPlan.Inspect
    }
    if (session.feedback.pendingStop() != null) {
        return RetryLastPlan.Inspect
    }
    if (action == NativeRecoveryAction.RetryMessage && request.intent != RetryLastIntent.ConfirmReplay) {
        return RetryLastPlan.Inspect
    }
    return RetryLastPlan.Connect(
        retrySubmission =
            action == NativeRecoveryAction.RetryMessage &&
                request.intent == RetryLastIntent.ConfirmReplay,
    )
}
