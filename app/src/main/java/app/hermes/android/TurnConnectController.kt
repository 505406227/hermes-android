package app.hermes.android

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure-Kotlin native connection, retry, and directory-observation orchestration extracted from `MainActivity.kt`.
 * Uses only narrow [TurnAccessGuard] + [TurnConnectPorts]; preserves `Long` gateway auth generation and
 * `NativeReplayCursor?` reconnect contract (#1743, #1744).
 */
internal class TurnConnectController(
    private val access: TurnAccessGuard,
    private val ports: TurnConnectPorts,
    private val settlement: TurnSettlementController,
) {
    fun connectNativeGuarded(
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
        markLeasePromoted: () -> Unit,
    ) {
        val state = ports.state
        val outcomeReported = AtomicBoolean(false)
        var offered = prepared

        fun reportOutcome(result: Result<Unit>) {
            offered?.connection?.close()
            offered = null
            if (onAdmissionOutcome != null && outcomeReported.compareAndSet(false, true)) {
                onAdmissionOutcome(result)
            }
        }
        val native =
            turn.native ?: run {
                reportOutcome(Result.failure(ApiException("会话连接未就绪")))
                return
            }
        if ((preflightLease == null && state.turnExecution.hasActiveOwner(s)) ||
            (preflightLease != null && (s.runJob?.isCompleted == false || !preflightLease.isCurrent()))
        ) {
            reportOutcome(Result.failure(ApiException("当前会话正在发送其他消息")))
            return
        }
        val text = s.pendingText
        val submissionId = s.lastCreateKey
        val auth = access.authGeneration
        val target =
            s.botProfile ?: run {
                reportOutcome(Result.failure(ApiException("目标 Bot 不可用")))
                return
            }
        if (!access.canChat(target)) {
            reportOutcome(Result.failure(ApiException("当前不可对话，草稿已保留", maybeAccepted = false)))
            return
        }
        if (access.crossesDirectoryForkBoundary(s)) {
            ports.quarantineForkSession(s)
            reportOutcome(Result.failure(ApiException("当前会话已分叉，请从列表重新选择原会话，草稿已保留", maybeAccepted = false)))
            return
        }
        val grant =
            if (access.isDirectoryVerified()) {
                access.avatarGrant(target)
            } else {
                null
            } ?: run {
                reportOutcome(Result.failure(ApiException("当前不可对话，草稿已保留", maybeAccepted = false)))
                return
            }
        val requiredSessionEpoch = expectedSessionEpoch ?: access.captureSessionEpoch(s.key)
        val gatewayAuth: Long = ports.gatewayAuthGeneration(target)

        // Local ownership stays true when a route failure marks the Bot temporarily chat-unavailable,
        // while preserving login, gateway auth, turn identity, epoch, grant, and revocation checks (#1751).
        fun ownsLocalTurn(): Boolean =
            access.isLogged &&
                ports.gatewayAuthGeneration(target) == gatewayAuth &&
                state.sessions[s.key] === s &&
                s.live === turn &&
                !turn.finished &&
                s.botProfile == target &&
                access.avatarGrant(target) == grant &&
                access.canDisplayProfile(target) &&
                !access.isSessionDenied(s) &&
                !access.crossesDirectoryForkBoundary(s) &&
                access.isSessionEpochCurrent(s.key, requiredSessionEpoch)

        fun ownsTurn(attached: NativeAttachment? = null): Boolean =
            ownsLocalTurn() &&
                access.canReceiveChat(target, grant) &&
                (attached == null || !access.isAttachmentHidden(target, attached))

        fun queueStillValid(attached: NativeAttachment? = null): Boolean =
            queueRoute == null ||
                queueRoute == access.routeEpoch() &&
                !access.isServerQueueHeld(s.key) &&
                !access.isServerQueueResuming(s.key) &&
                attached?.queueHeld != true &&
                (singleEntry == null || access.isSingleEntryStillSending(singleEntry, s, turn, attached))

        fun retryStillValid(attached: NativeAttachment? = null): Boolean =
            native.admissionId.isNotBlank() ||
                (
                    reviewDelivery?.canSend() != false &&
                        (retryTicket == null || allowRetry() && access.mayDispatchRetryTicket(retryTicket, attached))
                )

        fun readyToConnect(attached: NativeAttachment? = null): Boolean {
            if (!retryStillValid(attached)) {
                if (ownsTurn() && native.admissionId.isBlank()) {
                    native.notice = "原任务已变化。请核对记录。"
                    native.recoveryAction =
                        if (s.nativePending?.hasSubmissionRisk == true) {
                            NativeRecoveryAction.Reconnect
                        } else {
                            NativeRecoveryAction.BeforeAdmission
                        }
                }
                reportOutcome(Result.failure(ApiException("原任务已变化。已停止预约。")))
                return false
            }
            if (!ownsTurn(attached)) {
                reportOutcome(Result.failure(ApiException(REVOKED_BOT_HISTORY_ERROR, httpCode = 403, maybeAccepted = false)))
                return false
            }
            // A stale roster must never authorize a new send. Recheck it in the retry loop.
            return true
        }

        if (!readyToConnect()) return
        s.pendingPhoneStop()?.let { settlement.blockStoppedPhoneTurn(s, it) }
        val retry = if (retrySubmission) NativeSubmissionRetry() else null
        native.notice = null
        native.recoveryAction = null
        var lostConnection = false
        val terminalOutcome = AtomicReference<Result<Unit>?>(null)
        val job =
            ports.scope.launch(start = CoroutineStart.LAZY) {
                val reconnect = NativeReconnectBudget(SystemClock::elapsedRealtime)
                while (true) {
                    reconnect.beginAttempt()
                    if (!readyToConnect()) return@launch
                    val checkpoint = s.nativePending ?: return@launch
                    var relayWindow: RelayWindow? = null
                    var connection: NativeGatewayConnection? = null
                    try {
                        fun checkTakeover() {
                            val allowed = allowTakeover ?: return
                            if (!allowed() || s.nativePending !== checkpoint || !checkpoint.hasSubmissionRisk) {
                                throw NativeTurnUnconfirmed()
                            }
                            ports.checkUserOpening(target, s.sessionId ?: throw NativeTurnUnconfirmed())
                        }
                        checkTakeover()
                        if (checkpoint.plainDesktop && checkpoint.maybeAccepted) throw DesktopDeliveryUnknown()
                        if (!access.canChat(target)) {
                            ports.requireAuthorized(target)
                            if (!readyToConnect() || !access.canChat(target)) return@launch
                        }
                        val first = offered
                        offered = null
                        val ownerIdentity = ports.ownerIdentity()
                        connection = first?.connection ?: ports.openGateway(
                            target,
                            gatewayAuth,
                            reconnect = s.reconnectCursor(ownerIdentity, checkpoint, native),
                        )
                        if (!readyToConnect()) return@launch
                        if (!access.canChat(target)) throw NativeReconnectNeeded()
                        ports.onContractObserved(target, connection.contract)
                        if (access.crossesDirectoryForkBoundary(s)) {
                            withContext(Dispatchers.Main.immediate) { ports.quarantineForkSession(s) }
                            throw FirstTurnMismatch("当前会话已分叉，请从列表重新选择原会话，原稿已保留")
                        }
                        if (access.isDirectoryArchived(s)) {
                            withContext(Dispatchers.Main.immediate) { s.applyArchivedWritePolicy(crossesFork = false) }
                            throw FirstTurnMismatch("当前会话已归档，无法继续发送，原稿已保留")
                        }
                        val originalId = s.resumeSessionId(connection.contract)
                        if (originalId.isNullOrBlank() && s.sourceChannel.isNullOrBlank() && !s.directoryViewOnly) {
                            s.sourceChannel = "local"
                        }
                        if ((checkpoint.references != null || checkpoint.reply != null) && originalId.isNullOrBlank()) {
                            throw ReferenceUnavailable()
                        }
                        if (checkpoint.placement != null && originalId.isNullOrBlank()) throw ProjectOpeningError("未找到已创建的项目会话")
                        if (checkpoint.maybeAccepted && originalId.isNullOrBlank()) throw NativeTurnUnconfirmed()
                        if (connection.contract == NativeChatContract.PlainDesktop &&
                            !checkpoint.maybeAccepted &&
                            (checkpoint.attachments.isNotEmpty() || checkpoint.uploads != NativeUploadState())
                        ) {
                            throw NativeAttachmentInvalid("此聊天连接不支持附件上传，原稿已保留")
                        }
                        val attached =
                            first?.attached
                                ?: attachNative(
                                    connection,
                                    originalId,
                                    submissionId,
                                    aliases = ports.sessionAliases(target, originalId),
                                    firstTurn = checkpoint.firstTurn,
                                ) {
                                    checkTakeover()
                                    if (!ownsTurn() ||
                                        !access.canChat(target) ||
                                        !retryStillValid() ||
                                        !checkpoint.hasSubmissionRisk &&
                                        !queueStillValid()
                                    ) {
                                        throw FirstTurnMismatch("会话目标已变化，原稿已保留")
                                    }
                                }
                        if (!readyToConnect(attached)) return@launch
                        if (!access.canChat(target)) throw NativeReconnectNeeded()
                        if (!checkpoint.maybeAccepted && checkpoint.admissionId.isBlank()) {
                            if (mobileSendOwnership?.verifyForTurn(s, submissionId, access.dashboardAccount) == false) {
                                throw FirstTurnMismatch("手机接收已停止或状态已变化，原稿已保留")
                            }
                            checkpoint.firstTurn?.let { selected ->
                                if (selected.profile != target) throw FirstTurnMismatch()
                                selected.verify(attached)
                            }
                        }
                        if (checkpoint.placement != null &&
                            (originalId != attached.resumeSessionId || s.storedSessionId != attached.storedSessionId)
                        ) {
                            throw ProjectOpeningError("项目会话已变化，原稿已保留")
                        }
                        if ((checkpoint.maybeAccepted || s.retainedSubagents.isNotEmpty()) && attached.resumeSessionId != originalId) {
                            throw NativeTurnUnconfirmed()
                        }
                        if (reviewDelivery != null && native.admissionId.isBlank()) {
                            reviewDelivery.attach(target, attached.storedSessionId)
                        }
                        s.useNativeAttachmentIdentity(attached)
                        val reanchoredSource =
                            ports.reanchorArtifactSource(
                                existing = turn.artifactSource,
                                s = s,
                                attached = attached,
                                requestedId = originalId,
                                aliases = ports.sessionAliases(target, originalId),
                            )
                        turn.artifactSource = reanchoredSource ?: turn.artifactSource
                        ports.recordAttachmentSnapshot(s.key, attached, target)
                        ports.seedSessionParameters(
                            s.key,
                            target,
                            attached,
                            checkpoint.firstTurn,
                            firstTurnVerified = !checkpoint.maybeAccepted && checkpoint.admissionId.isBlank(),
                        )
                        s.searchEntry(state.directory)?.storedSessionId?.let { boundStoredId ->
                            if (turn.searchInvalidationStoredId != boundStoredId) {
                                turn.searchInvalidationStoredId = boundStoredId
                                turn.searchInvalidationEpoch = ports.searchInvalidationEpoch(boundStoredId)
                                turn.searchLocalSupersedeEpoch = ports.searchLocalSupersedeEpoch(boundStoredId)
                            }
                        }
                        state.useSessionDraft(s)
                        if (s.permanentReadOnlyPolicy() == null) s.placeholderSid = false
                        s.stale = false
                        val recovery = checkpoint.epoch.isNotBlank()
                        val phone =
                            checkpoint.bindPhoneInput(
                                ports.accountKey,
                                target,
                                attached,
                                submissionId,
                                originalId.isNullOrBlank() || first != null,
                                s.firstPhoneInput,
                                native.ordinaryPhonePreview,
                                ordinaryPromptFingerprint = native.ordinaryPhonePromptFingerprint,
                            )
                        s.firstPhoneInput = phone.pending
                        val anchored = phone.checkpoint.beforeSubmit(attached.snapshot)
                        s.nativePending = anchored
                        if (!recovery && connection.contract == NativeChatContract.SessionAuthority) {
                            val epoch = attached.snapshot.clean("replay_epoch")
                            val seq = attached.snapshot.optLong("last_sequence")
                            native.beginAt(epoch, seq)
                            s.nativePending = anchored.copy(epoch = epoch, firstSequence = seq)
                        }
                        if (!readyToConnect(attached)) return@launch
                        if (!access.canChat(target)) throw NativeReconnectNeeded()

                        fun canReceive(): Boolean = ownsTurn(attached) && s.sessionId == attached.resumeSessionId

                        fun canSubmit(): Boolean =
                            canReceive() &&
                                access.canChat(target) &&
                                s.feedback.pendingStop() == null &&
                                retryStillValid(attached) &&
                                queueStillValid(attached) &&
                                (
                                    mobileSendOwnership == null ||
                                        mobileSendOwnership.verifyForTurn(s, submissionId, access.dashboardAccount)
                                )

                        if (!ports.persistWorkspace(sync = true)) throw ApiException("发送记录未能保存")
                        val saved = checkNotNull(s.nativePending)
                        val original = native.originalDraft
                        if (original != null &&
                            s.unmovedDraftSlot == null &&
                            state.sessions[s.receiptEditorKey]?.unmovedDraftSlot == null &&
                            s.lastCreateKey == submissionId &&
                            turn.createKey == submissionId &&
                            s.pendingText == text
                        ) {
                            ports.prefs.withPreferenceWriter {
                                if (original.transferredToSession(s.sessionId, readSavedSessionIndex(ports.prefs).entries)) {
                                    ports.clearTransferredDraft(
                                        original,
                                        s.botProfile,
                                        submissionId,
                                        text,
                                        saved.returnedAttachments(),
                                        saved.firstTurn,
                                    )
                                }
                            }
                        }
                        if (!saved.maybeAccepted && saved.admissionId.isBlank()) {
                            relayWindow = ports.observeRelay(attached, target)
                        }
                        val completion =
                            native.read(
                                connection,
                                attached,
                                turn,
                                text,
                                submissionId,
                                recovery,
                                saved,
                                retry,
                                firstPhoneInput = phone.pending,
                                onLive = reconnect::connected,
                                onReceipt = { receipt ->
                                    if (canReceive()) s.reviewStop(turn, connection, receipt)
                                },
                                onReplayTruncated = {
                                    val physicalId = s.historySessionId
                                    val matchesPhysical =
                                        !physicalId.isNullOrBlank() &&
                                            (
                                                physicalId == attached.storedSessionId ||
                                                    (
                                                        attached.contract == NativeChatContract.SessionAuthority &&
                                                            attached.storedSessionId == attached.sessionId &&
                                                            physicalId == s.storedSessionId
                                                    )
                                            )
                                    if (canReceive() &&
                                        !access.isSessionDenied(s) &&
                                        access.canDisplayProfile(s.botProfile) &&
                                        matchesPhysical &&
                                        !access.isSessionHidden(s.botProfile, physicalId) &&
                                        !access.isSessionHidden(s.botProfile, attached.storedSessionId) &&
                                        !access.isSessionHidden(s.botProfile, attached.sessionId)
                                    ) {
                                        ports.requestSessionHistory(s, force = true)
                                    }
                                },
                                readAttachment = ports::readAttachment,
                                uploadOwner = NativeUploadOwner(ownerIdentity, target),
                                checkPlacement = { placement, afterUpload ->
                                    if (first == null || afterUpload) {
                                        ports.verifyPlacement(placement, target, attached) {
                                            if (!canSubmit() || access.isDirectoryDenied(target)) {
                                                throw ProjectOpeningError("项目权限已变化，原稿已保留")
                                            }
                                        }
                                    }
                                },
                                checkReferences = { selection ->
                                    val destination = s.referenceDestination(state.directory) ?: throw ReferenceUnavailable()
                                    if (!canSubmit()) throw ReferenceUnavailable()
                                    ports.checkReferences(selection, destination, connection)
                                },
                                allowSubmit = {
                                    if (saved.reply != null &&
                                        (!saved.reply.matches(target, s.sessionId) || !access.isStructuredReplyAllowed())
                                    ) {
                                        throw ReferenceUnavailable()
                                    }
                                    if (saved.references != null &&
                                        (
                                            !access.isReferenceAllowed(saved.references) ||
                                                saved.references.target != s.referenceDestination(state.directory)
                                        )
                                    ) {
                                        throw ReferenceUnavailable()
                                    }
                                    if (saved.locationUse != null && !access.allowsPhoneLocation(target, saved.locationUse)) {
                                        throw ApiException("位置授权已改变，请核对草稿后重新发送。", httpCode = 403, maybeAccepted = false)
                                    }
                                    if (saved.phonePrompt.isNotBlank() &&
                                        !access.matchesPromptSnapshot(
                                            target,
                                            saved.phonePrompt,
                                            saved.phonePromptFingerprint,
                                            saved.phonePromptFirst,
                                        )
                                    ) {
                                        throw ApiException(
                                            "手机附加说明或自定义块设置已变更，原稿、附件与引用已保留，请核对后重新发送。",
                                            httpCode = 403,
                                            maybeAccepted = false,
                                        )
                                    }
                                    canSubmit() && access.hasVerifiedWritableSource(s)
                                },
                                onSubmitAccepted = {
                                    if (canReceive()) {
                                        relayWindow?.admitted()
                                        s.reconcileLiveInput()
                                        reportOutcome(Result.success(Unit))
                                    } else {
                                        reportOutcome(
                                            Result.failure(
                                                ApiException(REVOKED_BOT_HISTORY_ERROR, httpCode = 403, maybeAccepted = false),
                                            ),
                                        )
                                    }
                                },
                                onSubagentEvent = { event ->
                                    if (canReceive() &&
                                        s.sessionId == event.sessionId &&
                                        access.canDisplayProfile(s.botProfile) &&
                                        !access.isSessionHidden(s.botProfile, event.sessionId)
                                    ) {
                                        turn.seedDispatchedSubagents(event.nativeSubagentDispatch())
                                        ports.captureSubagents(s, turn)
                                    }
                                },
                            ) { next ->
                                if (!canReceive()) return@read false
                                if (s.live === turn && next.admissionId.isNotBlank()) {
                                    s.feedback.resolve(SessionIssue.Receipt, submissionId)
                                    s.feedback.resolve(SessionIssue.Sending, submissionId)
                                    s.messages = s.messages.advanceNativeFailures(next.admissionId, native.generation)
                                    if (submissionId.isNotBlank()) {
                                        ports.markRewindSubmissionAccepted(s, submissionId, next.admissionId)
                                    }
                                }
                                if (next.admissionId.isNotBlank() && s.nativePending?.admissionId.isNullOrBlank()) {
                                    val entry =
                                        s.searchEntry(state.directory)?.takeIf {
                                            access.canDisplayProfile(s.botProfile) && !access.isSessionDenied(s)
                                        }
                                    val accepted = native.userMessage?.copy(nativeAdmissionId = next.admissionId)
                                    if (entry != null && accepted != null) {
                                        val expectedEpoch =
                                            if (turn.searchInvalidationStoredId == entry.storedSessionId) {
                                                turn.searchInvalidationEpoch
                                            } else {
                                                ports.searchInvalidationEpoch(entry.storedSessionId)
                                            }
                                        val expectedSupersede =
                                            if (turn.searchInvalidationStoredId == entry.storedSessionId) {
                                                turn.searchLocalSupersedeEpoch
                                            } else {
                                                ports.searchLocalSupersedeEpoch(entry.storedSessionId)
                                            }
                                        ports.recordLocalSearchAccepted(entry, accepted, expectedEpoch, expectedSupersede)
                                    }
                                }
                                s.firstPhoneInput = s.firstPhoneInput?.afterCheckpoint(submissionId, next)
                                s.nativePending = next
                                ports.persistWorkspace(sync = true)
                            }
                        if (canReceive()) {
                            settlement.finishNative(s, turn, completion)
                        }
                        return@launch
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        if (error is DesktopDeliveryUnknown) {
                            reportOutcome(Result.failure(ApiException(DESKTOP_DELIVERY_NOTICE, maybeAccepted = true)))
                            if (access.isLogged && s.live === turn) {
                                settlement.holdDesktopDelivery(s, turn)
                            }
                            return@launch
                        }
                        if (error is ApiException && error.httpCode == 401) {
                            reportOutcome(Result.failure(error))
                            if (!access.retired) ports.handle401(auth)
                            return@launch
                        }
                        val stillOwned = ownsTurn()
                        if (stillOwned) {
                            ports.reportChatRouteFailure(target, error, creating = s.sessionId == null, expectedGrant = grant)
                        }
                        val refusedBeforeSubmit =
                            error is ReferenceUnavailable ||
                                error is ProjectOpeningError ||
                                error is NativeAttachmentInvalid ||
                                error is FirstPhoneInputChanged ||
                                error is FirstTurnMismatch ||
                                (error is ApiException && error.httpCode == 403 && !error.maybeAccepted) ||
                                (error is NativeGatewayRpcException && !retryableNativeFailure(error))
                        if (refusedBeforeSubmit && s.nativePending?.maybeAccepted == false && native.admissionId.isBlank()) {
                            val refusalMessage = nativePreSubmitRefusalMessage(error, access.isProfileChatUnavailable(target))
                            settlement.finishNative(s, turn, NativeCompletion("failed", refusalMessage), refusal = error)
                            if (stillOwned &&
                                access.isLogged &&
                                state.sessions[s.key] === s &&
                                s.botProfile == target &&
                                access.avatarGrant(target) == grant &&
                                !access.isSessionDenied(s) &&
                                s.queueNotice == null
                            ) {
                                s.feedback.report(SessionIssue.Sending, refusalMessage, submissionId)
                            }
                            terminalOutcome.set(Result.failure(preserveNativePermissionError(error, refusalMessage)))
                            return@launch
                        }
                        // Recovery of transport is never permission to issue a new prompt.
                        // Reconnecting a conversation can resume work and dismiss notifications.
                        val pending = s.nativePending
                        if (pending != null && !pending.hasSubmissionRisk && native.admissionId.isBlank() && ownsLocalTurn()) {
                            native.connection = null
                            native.notice = "发送中断。原稿已保留。"
                            native.recoveryAction = NativeRecoveryAction.BeforeAdmission
                            val failure = error as? ApiException
                            val safe = s.noSubmissionEffects(turn, pending) && failure?.maybeAccepted != true
                            ports.recordSubmissionFailure(s, turn, pending, error, safe, submissionId)
                            terminalOutcome.set(Result.failure(error))
                            return@launch
                        }
                        if (pending?.hasSubmissionRisk == true && retryableNativeFailure(error)) {
                            lostConnection = true
                            reportOutcome(Result.failure(ApiException("连接中断。请核对原消息。", maybeAccepted = true)))
                            return@launch
                        }
                        if (!checkpoint.hasSubmissionRisk && !queueStillValid() || reconnect.failed(retryableNativeFailure(error))) {
                            val notice =
                                when (error) {
                                    is NativeSubmissionUnconfirmed -> error.message
                                    is NativeAttachmentInvalid -> error.message
                                    is NativeTurnUnconfirmed -> "暂时收不到回复"
                                    is NativeGatewayRpcException ->
                                        if (error.reason == "not_found") "找不到这次对话，请先查看历史" else "还不确定消息是否送达"
                                    else -> "还不确定消息是否送达"
                                }
                            if (ownsLocalTurn()) {
                                native.notice = notice
                                native.recoveryAction =
                                    if (error is NativeSubmissionUnconfirmed && s.feedback.pendingStop() == null) {
                                        NativeRecoveryAction.RetryMessage
                                    } else {
                                        NativeRecoveryAction.Reconnect
                                    }
                            }
                            val maybeAccepted =
                                s.nativePending?.maybeAccepted == true ||
                                    error is NativeTurnUnconfirmed ||
                                    error is NativeSubmissionUnconfirmed
                            val preserved =
                                preserveNativePermissionError(
                                    error,
                                    notice ?: "发送结果未确认，草稿已保留",
                                )
                            val reported =
                                if (preserved === error) {
                                    preserved
                                } else {
                                    ApiException(
                                        notice ?: "发送结果未确认，草稿已保留",
                                        maybeAccepted = maybeAccepted,
                                    )
                                }
                            reportOutcome(Result.failure(reported))
                            return@launch
                        }
                    } finally {
                        relayWindow?.finish()
                        native.connection = null
                        native.stopCheckedOn = null
                        native.stopping = false
                        connection?.close()
                    }
                    NativeReconnectWake.pause(reconnect.nextDelayMs())
                }
            }
        val attached =
            state.turnExecution.attachJob(
                session = s,
                kind = ExecutionKind.TURN,
                job = job,
                turn = turn,
                lease = preflightLease,
            ) { cause, wasCurrent ->
                val deferred = terminalOutcome.get()
                if (deferred != null) {
                    reportOutcome(deferred)
                } else {
                    if (wasCurrent && lostConnection && cause == null && ownsTurn()) {
                        settlement.inspectInterrupted(s, turn, manual = false)
                    }
                    val hasRisk =
                        s.nativePending?.hasSubmissionRisk == true ||
                            !turn.native?.admissionId.isNullOrBlank()
                    val outcomeError =
                        when {
                            cause is CancellationException && !hasRisk ->
                                ApiException("已停止发送，原稿已保留", maybeAccepted = false)
                            cause is CancellationException ->
                                ApiException("已停止发送，送达状态待核对，原稿已保留", maybeAccepted = true)
                            cause is Exception -> cause
                            else -> ApiException("发送未完成，草稿已保留", maybeAccepted = hasRisk)
                        }
                    reportOutcome(Result.failure(outcomeError))
                }
            }
        if (attached == null) {
            job.cancel()
            reportOutcome(Result.failure(ApiException("当前会话正在发送其他消息")))
            return
        }
        markLeasePromoted()
        job.start()
    }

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
    ) {
        var leasePromoted = false
        try {
            connectNativeGuarded(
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
                markLeasePromoted = { leasePromoted = true },
            )
        } finally {
            if (!leasePromoted) preflightLease?.release()
        }
    }

    suspend fun observeDirectoryTurn(
        s: SessionState,
        connection: NativeGatewayConnection,
        attached: NativeAttachment,
        checkpoint: NativeCheckpoint,
        active: NativeAdmission?,
        onLive: () -> Unit,
        observeSessionEpoch: Long? = null,
        artifactSource: ReplyArtifactSource? = null,
    ) {
        val state = ports.state
        if (access.retired ||
            !access.isLogged ||
            access.isSessionDenied(s) ||
            !access.canDisplayProfile(s.botProfile) ||
            access.isSessionHidden(s.botProfile, attached.sessionId) ||
            (observeSessionEpoch != null && !access.isSessionEpochCurrent(s.key, observeSessionEpoch))
        ) {
            return
        }
        val turn =
            s.live ?: LiveTurn().also {
                it.artifactSource = artifactSource
                it.native = NativeTurnStream(checkpoint)
                s.live = it
            }
        val native = checkNotNull(turn.native)
        check(native.admissionId == checkpoint.admissionId)
        if (active != null && active.id == checkpoint.admissionId) {
            native.bind(active.id, active.generation)
            s.messages = s.messages.advanceNativeFailures(active.id, active.generation)
        }
        native.recoveryAction = null
        s.observedNative = checkpoint
        s.invalidateStaleStop(turn)
        s.queueIdleConfirmed = false
        ports.persistWorkspace(sync = true)
        val result =
            native.observeAttached(
                connection,
                attached,
                turn,
                onLive = onLive,
                onReceipt = { receipt ->
                    if (access.isLogged &&
                        state.sessions[s.key] === s &&
                        !access.isSessionDenied(s) &&
                        (observeSessionEpoch == null || access.isSessionEpochCurrent(s.key, observeSessionEpoch))
                    ) {
                        s.reviewStop(turn, connection, receipt)
                    }
                },
                onReplayTruncated = {
                    val physicalId = s.historySessionId
                    val matchesPhysical =
                        !physicalId.isNullOrBlank() &&
                            (
                                physicalId == attached.storedSessionId ||
                                    (
                                        attached.contract == NativeChatContract.SessionAuthority &&
                                            attached.storedSessionId == attached.sessionId &&
                                            physicalId == s.storedSessionId
                                    )
                            )
                    if (access.isLogged &&
                        state.sessions[s.key] === s &&
                        s.live === turn &&
                        s.sessionId == attached.resumeSessionId &&
                        matchesPhysical &&
                        !access.isSessionDenied(s) &&
                        access.canDisplayProfile(s.botProfile) &&
                        !access.isSessionHidden(s.botProfile, physicalId) &&
                        !access.isSessionHidden(s.botProfile, attached.storedSessionId) &&
                        !access.isSessionHidden(s.botProfile, attached.sessionId) &&
                        (observeSessionEpoch == null || access.isSessionEpochCurrent(s.key, observeSessionEpoch))
                    ) {
                        ports.requestSessionHistory(s, force = true)
                    }
                },
                onSubagentEvent = { event ->
                    if (access.isLogged &&
                        state.sessions[s.key] === s &&
                        s.live === turn &&
                        s.sessionId == event.sessionId &&
                        !access.isSessionDenied(s) &&
                        access.canDisplayProfile(s.botProfile) &&
                        !access.isSessionHidden(s.botProfile, event.sessionId) &&
                        (observeSessionEpoch == null || access.isSessionEpochCurrent(s.key, observeSessionEpoch))
                    ) {
                        turn.seedDispatchedSubagents(event.nativeSubagentDispatch())
                        ports.captureSubagents(s, turn)
                    }
                },
            ) {
                if (!access.isLogged ||
                    state.sessions[s.key] !== s ||
                    s.live !== turn ||
                    access.isSessionDenied(s) ||
                    !access.canDisplayProfile(s.botProfile) ||
                    access.isSessionHidden(s.botProfile, attached.sessionId) ||
                    (observeSessionEpoch != null && !access.isSessionEpochCurrent(s.key, observeSessionEpoch))
                ) {
                    return@observeAttached false
                }
                // 消息过程保存在内存，冷启动仍需从首次观察的位置重播。
                if (native.admissionId == checkpoint.admissionId &&
                    native.epoch.isNotBlank() &&
                    native.epoch != checkpoint.epoch
                ) {
                    s.observedNative = checkpoint.copy(epoch = native.epoch, firstSequence = 0L)
                }
                ports.persistWorkspace(sync = true)
            }
        if (access.isLogged &&
            state.sessions[s.key] === s &&
            !access.isSessionDenied(s) &&
            !access.isSessionHidden(s.botProfile, attached.sessionId) &&
            (observeSessionEpoch == null || access.isSessionEpochCurrent(s.key, observeSessionEpoch))
        ) {
            settlement.finishNative(s, turn, result)
        }
    }

    fun directoryObservationFailed(
        s: SessionState,
        reconnect: NativeReconnectBudget,
        error: Exception,
        attemptedResume: Boolean,
    ): Boolean {
        if (!access.isLogged || ports.state.sessions[s.key] !== s) return true
        if (error is ApiException && error.httpCode == 401) {
            ports.handle401(access.authGeneration)
            return true
        }
        if (s.directoryLegacy &&
            s.observedNative == null &&
            error is NativeGatewayRpcException &&
            error.reason in setOf("not_found", "permission_denied")
        ) {
            s.attachmentState = AttachmentState.Unattachable
            s.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable)
            ports.persistWorkspace()
            return true
        }
        // A socket may reconnect before the first resume. Never repeat a resume after a lost acknowledgement.
        if (!attemptedResume && !reconnect.failed(retryableNativeFailure(error))) return false
        val native = s.live?.native
        if (native != null) {
            native.notice = "无法取得这次回复"
            native.recoveryAction = NativeRecoveryAction.Reconnect
        } else {
            if (!access.canDisplayProfile(s.botProfile)) {
                ports.clearRevokedSession(s)
            } else {
                s.attachmentState = AttachmentState.Detached
                s.queueNotice = "未能接管。可刷新历史后重试。"
            }
        }
        return true
    }

    fun observeDirectorySession(s: SessionState) {
        if (access.retired || !access.isLogged) return
        val state = ports.state
        if (s.placeholderSid || access.isSessionDenied(s)) return
        if (!access.canDisplayProfile(s.botProfile)) {
            ports.clearRevokedSession(s)
            return
        }
        if (s.sessionId.isNullOrBlank() ||
            state.turnExecution.hasActiveOwner(s) ||
            s.nativePending != null ||
            !access.canChat(s.botProfile)
        ) {
            return
        }
        if (s.lastCreateKey.isNotBlank() && s.pendingText.isNotBlank()) return
        if (s.live != null && s.observedNative == null) return
        val target = s.botProfile ?: return
        val observeSessionEpoch = access.captureSessionEpoch(s.key)
        s.pendingPhoneStop()?.let { settlement.blockStoppedPhoneTurn(s, it) }
        val gatewayAuth: Long = ports.gatewayAuthGeneration(target)
        val grant = access.avatarGrant(target) ?: return
        val accessRevision = s.accessRevision
        val route = ports.socketRouteEpoch(target)

        fun mayOpen(): Boolean =
            access.isLogged &&
                state.current === s &&
                state.sessions[s.key] === s &&
                ports.gatewayAuthGeneration(target) == gatewayAuth &&
                access.avatarGrant(target) == grant &&
                s.botProfile == target &&
                s.accessRevision == accessRevision &&
                !access.isSessionDenied(s) &&
                !access.crossesDirectoryForkBoundary(s) &&
                access.canChat(target) &&
                !s.directoryViewOnly &&
                access.isSessionEpochCurrent(s.key, observeSessionEpoch) &&
                ports.socketRouteEpoch(target) == route &&
                access.isActivityStarted()
        if (!mayOpen()) return
        val artifactSource = ports.captureArtifactSource(s)
        s.directoryOpening = true
        val job =
            state.appScope.launch(start = CoroutineStart.LAZY) {
                val reconnect = NativeReconnectBudget(SystemClock::elapsedRealtime)
                var attemptedResume = false
                while (true) {
                    reconnect.beginAttempt()
                    if (!mayOpen()) {
                        if (access.isLogged &&
                            s.accessRevision == accessRevision &&
                            s.botProfile == target &&
                            s.runJob === coroutineContext[Job]
                        ) {
                            s.live?.native?.let { native ->
                                native.recoveryAction = NativeRecoveryAction.Reconnect
                                native.notice = "连接已中断。请在原对话中重新连接。"
                            }
                        }
                        return@launch
                    }
                    if (!access.isHistoryProfileAllowed(s.botProfile)) {
                        withContext(Dispatchers.Main) {
                            if (access.isLogged && state.sessions[s.key] === s) {
                                ports.clearRevokedSession(s)
                            }
                        }
                        return@launch
                    }
                    var connection: NativeGatewayConnection? = null
                    try {
                        val observed = s.observedNative
                        val ownerIdentity = ports.ownerIdentity()
                        connection =
                            ports.openGateway(
                                target,
                                gatewayAuth,
                                reconnect = s.reconnectCursor(ownerIdentity, observed, s.live?.native),
                            )
                        if (!access.isLogged ||
                            state.sessions[s.key] !== s ||
                            s.runJob !== coroutineContext[Job] ||
                            access.isSessionDenied(s) ||
                            !access.isSessionEpochCurrent(s.key, observeSessionEpoch)
                        ) {
                            return@launch
                        }
                        ports.onContractObserved(target, connection.contract)
                        val observedContract = connection.contract
                        if (access.crossesDirectoryForkBoundary(s)) {
                            withContext(Dispatchers.Main.immediate) { ports.quarantineForkSession(s) }
                            return@launch
                        }
                        if (access.isDirectoryArchived(s)) {
                            withContext(Dispatchers.Main.immediate) { s.applyArchivedWritePolicy(crossesFork = false) }
                            return@launch
                        }
                        val requested = s.resumeSessionId(observedContract)?.takeIf(String::isNotBlank) ?: return@launch
                        if (access.isSessionHidden(target, requested)) return@launch
                        val resolveDirectoryId =
                            s.attachmentState == AttachmentState.Detached &&
                                observed == null &&
                                s.retainedSubagents.isEmpty()
                        val attached =
                            attachNative(
                                connection,
                                requested,
                                requestId = "",
                                allowResolvedSession = resolveDirectoryId && s.pendingForkSnapshot != requested,
                                aliases = ports.sessionAliases(target, requested),
                                beforeSend = {
                                    if (!mayOpen() ||
                                        s.resumeSessionId(observedContract) != requested ||
                                        access.isSessionHidden(target, requested)
                                    ) {
                                        throw CancellationException("会话或授权已变化")
                                    }
                                    attemptedResume = true
                                },
                            )
                        if (!mayOpen() ||
                            s.runJob !== coroutineContext[Job] ||
                            s.resumeSessionId(observedContract) != requested ||
                            s.observedNative !== observed ||
                            access.isAttachmentHidden(target, attached)
                        ) {
                            return@launch
                        }
                        if ((observed != null || s.retainedSubagents.isNotEmpty() || s.forkPreview.isNotEmpty()) &&
                            attached.resumeSessionId != requested
                        ) {
                            throw NativeTurnUnconfirmed()
                        }
                        val sameCandidates =
                            state.sessions.values.filter {
                                it !== s &&
                                    !it.placeholderSid &&
                                    it.hostedRoomKey == null &&
                                    !it.previewUnavailable &&
                                    !it.stale &&
                                    it.botProfile == s.botProfile &&
                                    it.resumeSessionId(attached.contract) == attached.resumeSessionId
                            }
                        val same = sameCandidates.singleOrNull()
                        if (sameCandidates.size > 1) return@launch
                        if (same != null) {
                            val removedKey =
                                ports.mergeResolvedAliasShell(s, same) { duplicate ->
                                    duplicate.subagentWatchJob?.cancel()
                                    duplicate.subagentWatchJob = null
                                }
                            if (removedKey == null) return@launch
                            ports.persistWorkspace()
                            observeDirectorySession(same)
                            return@launch
                        }
                        val previousTranscript = s.historySessionId
                        s.useDirectoryAttachment(attached)
                        val reanchoredSource =
                            ports.reanchorArtifactSource(
                                existing = artifactSource,
                                s = s,
                                attached = attached,
                                requestedId = requested,
                                aliases = ports.sessionAliases(target, requested),
                            )
                        ports.recordAttachmentSnapshot(s.key, attached, target)
                        ports.seedSessionParameters(s.key, target, attached, firstTurn = null, firstTurnVerified = true)
                        if (s.pendingForkSnapshot == attached.sessionId) {
                            ports.launchForkConfirm {
                                val confirmed =
                                    withContext(Dispatchers.IO) {
                                        if (!access.isLogged) return@withContext null
                                        try {
                                            ParallelStore(
                                                ports.branchPrefs(s.botProfile),
                                            ).confirmForkSnapshot(attached.sessionId, attached.snapshot)
                                        } catch (_: ParallelFailure) {
                                            // The next explicit open can confirm the receipt without recreating this fork.
                                            null
                                        }
                                    }
                                if (access.isLogged && confirmed != null && s.pendingForkSnapshot == attached.sessionId) {
                                    s.pendingForkSnapshot = null
                                }
                            }
                        }
                        state.useSessionDraft(s)
                        if (previousTranscript != s.historySessionId) ports.requestSessionHistory(s)
                        val active = attached.snapshot.activeAdmission(attached.sessionId)
                        val checkpoint =
                            observed ?: active?.let {
                                NativeCheckpoint(attached.snapshot.clean("replay_epoch"), 0L, it.id, maybeAccepted = true)
                            }
                        if (checkpoint == null) {
                            s.queueIdleConfirmed = !attached.snapshot.optBoolean("running")
                            ports.persistWorkspace()
                            return@launch
                        }
                        observeDirectoryTurn(
                            s,
                            connection,
                            attached,
                            checkpoint,
                            active,
                            reconnect::connected,
                            observeSessionEpoch,
                            artifactSource = reanchoredSource ?: artifactSource,
                        )
                        return@launch
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (s.runJob !== coroutineContext[Job]) return@launch
                        if (mayOpen()) ports.reportChatRouteFailure(target, error, expectedGrant = grant)
                        if (directoryObservationFailed(s, reconnect, error, attemptedResume)) return@launch
                    } finally {
                        val native = s.live?.native
                        if (connection != null && native != null && native.connection === connection) {
                            native.connection = null
                            native.stopCheckedOn = null
                            native.stopping = false
                        }
                        connection?.close()
                    }
                    NativeReconnectWake.pause(reconnect.nextDelayMs())
                }
            }
        val attached =
            state.turnExecution.attachJob(
                session = s,
                kind = ExecutionKind.DIRECTORY_OBSERVE,
                job = job,
                onCompleted = { _, wasCurrent ->
                    if (wasCurrent) s.directoryOpening = false
                },
            )
        if (attached == null) {
            s.directoryOpening = false
            job.cancel()
            return
        }
        job.start()
    }
}

internal enum class UnavailableRouteRefreshResult {
    Ignored,
    RefreshedBeforeAdmission,
    InspectStarted,
    InspectUnavailable,
    Failed,
    Unauthorized,
}

/**
 * Refreshes profile availability after a route failure marked a Bot chat-unavailable (#1754, #1755, #1756).
 * Never resends a prompt: clears unavailable state only after verifying the same authorized owner,
 * inspects only for uncertain (`Reconnect`) turns, and surfaces explicit feedback on failure.
 */
internal suspend fun refreshUnavailableRouteForTurn(
    profile: String,
    native: NativeTurnStream,
    recoveryAction: NativeRecoveryAction,
    stillOwns: () -> Boolean,
    isPermissionDeniedSince: () -> Boolean = { false },
    refreshProfile: suspend (String) -> Unit,
    clearUnavailable: (String) -> Unit,
    onInspect: () -> Boolean,
    onUnauthorized: () -> Unit,
    formatError: (Exception) -> String,
): UnavailableRouteRefreshResult {
    if (!stillOwns()) return UnavailableRouteRefreshResult.Ignored
    val previousNotice = native.notice
    native.notice = "正在刷新 Bot 状态…"
    try {
        refreshProfile(profile)
    } catch (cancelled: CancellationException) {
        if (stillOwns()) native.notice = previousNotice
        throw cancelled
    } catch (error: ApiException) {
        if (error.httpCode == 401) {
            onUnauthorized()
            return UnavailableRouteRefreshResult.Unauthorized
        }
        return if (stillOwns()) {
            native.notice = "刷新失败：${formatError(error)}。原稿已保留。"
            UnavailableRouteRefreshResult.Failed
        } else if (isPermissionDeniedSince()) {
            native.notice = "无法读取此 Bot 资料，原路由状态与草稿已保留。"
            UnavailableRouteRefreshResult.Failed
        } else {
            UnavailableRouteRefreshResult.Ignored
        }
    } catch (error: Exception) {
        return if (stillOwns()) {
            native.notice = "刷新失败：${formatError(error)}。原稿已保留。"
            UnavailableRouteRefreshResult.Failed
        } else if (isPermissionDeniedSince()) {
            native.notice = "无法读取此 Bot 资料，原路由状态与草稿已保留。"
            UnavailableRouteRefreshResult.Failed
        } else {
            UnavailableRouteRefreshResult.Ignored
        }
    }
    if (!stillOwns()) return UnavailableRouteRefreshResult.Ignored
    clearUnavailable(profile)
    return if (recoveryAction == NativeRecoveryAction.Reconnect) {
        native.notice = "已刷新连接状态，正在核对原消息…"
        if (!onInspect()) {
            if (stillOwns()) {
                native.notice = "已刷新连接状态，暂无法核对原消息。请点击「核对结果」或查看原会话。"
            }
            UnavailableRouteRefreshResult.InspectUnavailable
        } else {
            UnavailableRouteRefreshResult.InspectStarted
        }
    } else {
        native.notice = "已刷新连接状态，未自动重发。请确认后手动重试。"
        UnavailableRouteRefreshResult.RefreshedBeforeAdmission
    }
}

/**
 * Builds an owner-pinned, double-tap-guarded refresh action outside `Root` bytecode (#1755, #1759).
 */
internal fun buildUnavailableRouteRefreshAction(
    profile: String,
    native: NativeTurnStream,
    recoveryAction: NativeRecoveryAction,
    inFlight: AtomicBoolean,
    scope: CoroutineScope,
    stillOwns: () -> Boolean,
    isPermissionDeniedSince: () -> Boolean = { false },
    refreshProfile: suspend (String) -> Unit,
    clearUnavailable: (String) -> Unit,
    onInspect: () -> Boolean,
    onUnauthorized: () -> Unit,
    formatError: (Exception) -> String,
): () -> Unit =
    {
        if (inFlight.compareAndSet(false, true)) {
            scope.launch {
                try {
                    refreshUnavailableRouteForTurn(
                        profile = profile,
                        native = native,
                        recoveryAction = recoveryAction,
                        stillOwns = stillOwns,
                        isPermissionDeniedSince = isPermissionDeniedSince,
                        refreshProfile = refreshProfile,
                        clearUnavailable = clearUnavailable,
                        onInspect = onInspect,
                        onUnauthorized = onUnauthorized,
                        formatError = formatError,
                    )
                } finally {
                    inFlight.set(false)
                }
            }
        }
    }
