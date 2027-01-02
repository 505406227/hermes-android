package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-Kotlin prompt dispatch, preflight lease handoff, rewind submit, and dropped-photo orchestration
 * extracted from `MainActivity.kt`. Uses only narrow [TurnAccessGuard] + [TurnDispatchPorts] (#1743).
 */
internal class TurnDispatchController(
    private val access: TurnAccessGuard,
    private val ports: TurnDispatchPorts,
    private val settlement: TurnSettlementController,
    private val connect: TurnConnectController,
) {
    @Volatile
    var onBeforeTurnDispatch: (
        (session: SessionState, profile: String, turnStartedAt: Long, projectOpening: ProjectOpening?) -> Unit
    )? = null

    init {
        ports.state.onQueuedEntriesRemoved = ::onQueuedPromptsRemoved
        ports.state.onQueuedEntrySteerSettled = ::onQueuedPromptSteerSettled
    }

    suspend fun startNativeGuarded(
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
        preflightLease: ExecutionLease,
        markLeaseHandedOff: () -> Unit,
    ): Boolean {
        val state = ports.state
        if (access.retired || !access.isLogged) return false
        if (reviewDelivery != null &&
            (
                !reviewDelivery.canSend() ||
                    reviewDelivery.lane.profile != s.botProfile ||
                    reviewDelivery.lane.submission != key ||
                    s.sessionId != null ||
                    consumeDraft ||
                    restoring ||
                    fromQueue
            )
        ) {
            return false
        }
        val queueRoute = if (fromQueue && !restoring) access.routeEpoch() else null

        fun selectedEntry(): QueuedPrompt? {
            if (singleEntry == null) return s.reviewedQueueHead()
            if (!fromQueue || restoring || state.current !== s || !access.isSingleEntryActive(singleEntry, s)) {
                return null
            }
            return singleEntry.single(s)?.takeIf { it.text == text && it.attachments == attachments }
        }
        if (singleEntry != null && selectedEntry()?.id != key) return false
        if (restoring && s.nativePending?.hasSubmissionRisk != true) return false
        if (s.awaitingDraftCommit && !ports.persistWorkspace(sync = true)) {
            state.returnedDrafts.warn()
            return false
        }
        if ((text.isBlank() && attachments.isEmpty() && s.nativePending?.uploads?.damaged != true) ||
            key.isBlank() ||
            s.live != null ||
            s.preparingPhonePrompt
        ) {
            return false
        }
        if (!access.canChat(s.botProfile) && (!restoring || !access.canDisplayProfile(s.botProfile))) {
            if (!restoring) s.feedback.report(SessionIssue.Access, "当前不可对话，草稿已保留")
            return false
        }
        if (s.previewUnavailable ||
            access.isSessionHidden(s.botProfile, s.sessionId) ||
            access.isSessionHidden(s.botProfile, s.storedSessionId) ||
            s.directoryViewOnly ||
            s.placeholderSid ||
            !restoring &&
            !access.hasVerifiedWritableSource(s)
        ) {
            s.feedback.report(SessionIssue.Access, "此记录仅支持查看，请在绑定 Bot 的会话中发送")
            return false
        }
        s.feedback.resolve(SessionIssue.Access)
        if (!restoring &&
            fromQueue &&
            (
                !s.verifyAutomaticQueue() ||
                    selectedEntry()?.id != key ||
                    access.isServerQueueHeld(s.key) ||
                    access.isServerQueueResuming(s.key)
            )
        ) {
            return false
        }
        if (!restoring && consumeDraft && s.queue.steering?.keptDraft == true) {
            s.queueNotice = "图片插话还在核对中，请稍候"
            return false
        }
        if (!restoring && !fromQueue && s.desktopUnconfirmed) {
            s.desktopUnconfirmed = false
            s.feedback.resolve(SessionIssue.Receipt, "desktop")
        }
        if (!restoring && s.nativePending != null) {
            s.feedback.report(SessionIssue.Receipt, "上一条消息还在等待确认，核对前请勿重发", s.lastCreateKey)
            return false
        }
        val opening = s.projectStart
        val projectText = opening?.let { s.input }
        val projectFiles = opening?.let { s.draftAttachments }
        val projectPromptsCurrent = opening?.let(ports::captureProjectOpeningGuard)
        val startSessionEpoch = access.captureSessionEpoch(s.key)
        val startAccess = s.accessRevision
        val startAuth = access.authGeneration
        val startPhysicalSid = s.sessionId
        val startStoredSid = s.storedSessionId
        val artifactSource = if (restoring) null else ports.captureArtifactSource(s)
        val newSession = startPhysicalSid.isNullOrBlank()
        if (!restoring && s.firstPhoneInput?.belongsTo(ports.accountKey, s.botProfile, startPhysicalSid) != true) {
            s.firstPhoneInput = null
        }
        val needsFirstPhoneInput = newSession || s.firstPhoneInput != null
        val firstTurn = if (restoring) s.nativePending?.firstTurn else s.queue.firstTurn
        var originalDraft = if (restoring) ports.findSubmissionDraft(s.botProfile, key, text, attachments, firstTurn) else null
        if (!restoring &&
            firstTurn != null &&
            (!newSession || !firstTurn.valid || firstTurn.profile != s.botProfile || s.hostedRoomKey != null)
        ) {
            s.feedback.report(SessionIssue.FirstTurn, "请重新选择新会话模型，原稿已保留")
            return false
        }
        val queueEntry = if (fromQueue) s.queue.entries.firstOrNull { it.id == key } else null
        val isolateDraft = !consumeDraft || queueEntry?.separateDraft == true
        val sources =
            when {
                restoring -> s.nativePending?.references
                fromQueue -> queueEntry?.references
                consumeDraft -> s.queue.draftReferences
                else -> null
            }
        val reply =
            when {
                restoring -> s.nativePending?.reply
                fromQueue -> queueEntry?.reply
                consumeDraft -> s.queue.draftReply
                else -> rewrittenReply
            }
        if (!restoring &&
            reply != null &&
            (
                !reply.matches(s.botProfile, startPhysicalSid) ||
                    !access.isStructuredReplyAllowed() ||
                    ports.chatContract(s.botProfile) != NativeChatContract.SessionAuthority ||
                    displayText != null
            )
        ) {
            if (fromQueue) s.saveComposer(s.queue.copy(paused = true))
            s.feedback.report(SessionIssue.Sources, "未能核实原消息引用，草稿已保留。可改用文字引用")
            return false
        }
        if (!restoring &&
            sources != null &&
            (
                newSession ||
                    sources.target != s.referenceDestination(state.directory) ||
                    !access.isReferenceAllowed(sources) ||
                    ports.chatContract(s.botProfile) == NativeChatContract.PlainDesktop ||
                    displayText != null
            )
        ) {
            if (fromQueue) s.saveComposer(s.queue.copy(paused = true))
            s.feedback.report(SessionIssue.Sources, "无法核实会话引用，请检查来源或移除引用后再发送")
            return false
        }
        val resumingPausedComposer = fromQueue && singleEntry == null && newSession && state.composer === s
        var locationUse = s.nativePending?.locationUse
        var phonePromptFingerprint = s.nativePending?.phonePromptFingerprint
        var phonePromptFirst = s.nativePending?.phonePromptFirst ?: false
        var ordinaryPhonePreview: PhonePromptPreview? = null
        var ordinaryPhonePromptFingerprint: String? = null
        val clearDraft = !isolateDraft && !fromQueue && !restoring
        val initialEditorText = s.composerEditor.text
        val activeMobileActions = ports.mobileActions
        val boundMobileRequest = if (!restoring) activeMobileActions?.temporaryNewChatRequest(s) else null
        val initialMobileDraft: ComposerCommandDraft? =
            if (boundMobileRequest != null && clearDraft) {
                ComposerCommandDraft(s) {
                    access.isLogged &&
                        state.current === s &&
                        (state.composer === s || state.sessions[s.key] === s) &&
                        access.canEditTarget(s) &&
                        !access.isSessionDenied(s)
                }
            } else {
                null
            }
        val startBotProfile = s.botProfile
        val ownerAccount = access.dashboardAccount
        val mobileSendOwnership: MobileTemporarySendOwnership? =
            if (boundMobileRequest != null && activeMobileActions != null && ownerAccount != null && startBotProfile != null) {
                MobileTemporarySendOwnership(
                    controller = activeMobileActions,
                    request = boundMobileRequest,
                    session = s,
                    submitKey = key,
                    plan = boundMobileRequest.plan,
                    owner = ownerAccount,
                    profile = startBotProfile,
                )
            } else {
                null
            }
        if (boundMobileRequest != null && activeMobileActions != null) {
            val waitResult =
                if (boundMobileRequest.isReceiverReady) {
                    TemporaryFirstSendWaitResult.READY
                } else {
                    s.preparingPhonePrompt = true
                    try {
                        activeMobileActions.awaitTemporaryFirstSendReady(boundMobileRequest, s)
                    } finally {
                        s.preparingPhonePrompt = false
                    }
                }
            if (waitResult != TemporaryFirstSendWaitResult.READY) {
                if (access.isLogged && state.current === s) {
                    state.hint = "手机接收未就绪或已停止，草稿已保留。"
                }
                return false
            }
            val targetValidAfterWait =
                access.isLogged &&
                    s.accessRevision == startAccess &&
                    s.botProfile == mobileSendOwnership?.profile &&
                    (state.composer === s || state.sessions[s.key] === s) &&
                    s.sessionId == startPhysicalSid &&
                    s.storedSessionId == startStoredSid &&
                    access.isSessionEpochCurrent(s.key, startSessionEpoch) &&
                    access.canChat(s.botProfile) &&
                    !access.isSessionDenied(s) &&
                    !s.directoryViewOnly &&
                    !s.placeholderSid &&
                    !s.previewUnavailable &&
                    s.live == null &&
                    s.nativePending == null &&
                    !access.hasGroupRoom(s) &&
                    access.hasVerifiedWritableSource(s) &&
                    (initialMobileDraft == null || initialMobileDraft.current()) &&
                    mobileSendOwnership?.verifyBeforeSlotMove(access.dashboardAccount) == true
            if (!targetValidAfterWait) {
                if (access.isLogged) {
                    s.feedback.report(SessionIssue.Sending, "草稿或手机接收状态已变化，原稿已保留")
                }
                return false
            }
        }
        val phonePrompt =
            s.nativePending?.phonePrompt ?: run {
                if (ports.chatContract(s.botProfile) == NativeChatContract.PlainDesktop) return@run ""
                val originalSession = startPhysicalSid
                s.preparingPhonePrompt = true
                try {
                    val profile = s.botProfile ?: return false
                    val prepared =
                        ports.preparePhonePrompt(s, profile, needsFirstPhoneInput) { preview, fingerprint ->
                            ordinaryPhonePreview = preview
                            ordinaryPhonePromptFingerprint = fingerprint
                        }
                    if (access.retired || !access.isLogged) return false
                    if (prepared == null) {
                        if (!restoring) s.feedback.report(SessionIssue.Sending, "目标或提示词设置已变更，请核对草稿")
                        return false
                    }
                    val snapshot = prepared.snapshot
                    locationUse = snapshot.locationUse
                    phonePromptFingerprint = prepared.fingerprint
                    phonePromptFirst = prepared.first
                    if (!access.canDisplayProfile(s.botProfile) || !access.canChat(s.botProfile)) {
                        if (!restoring) s.feedback.report(SessionIssue.Access, REVOKED_BOT_HISTORY_ERROR)
                        return false
                    }
                    val currentHead = selectedEntry()
                    val queueHeadValid =
                        currentHead != null &&
                            currentHead.id == key &&
                            currentHead.text == text &&
                            currentHead.attachments == attachments &&
                            currentHead.references == sources &&
                            currentHead.reply == reply
                    val queueInvalid =
                        fromQueue &&
                            (
                                !queueHeadValid ||
                                    (
                                        !resumingPausedComposer &&
                                            singleEntry == null &&
                                            (s.queue.paused || !s.verifyAutomaticQueue())
                                    )
                            )
                    if (!access.isLogged ||
                        s.accessRevision != startAccess ||
                        (state.composer !== s && state.sessions[s.key] !== s) ||
                        s.sessionId != originalSession ||
                        s.storedSessionId != startStoredSid ||
                        !access.isSessionEpochCurrent(s.key, startSessionEpoch) ||
                        access.isSessionDenied(s) ||
                        s.directoryViewOnly ||
                        s.placeholderSid ||
                        !access.hasVerifiedWritableSource(s) ||
                        s.live != null ||
                        s.nativePending != null ||
                        access.hasGroupRoom(s) ||
                        queueInvalid
                    ) {
                        return false
                    }
                    snapshot.forMessage(attachments.any { it.isImage })
                } finally {
                    s.preparingPhonePrompt = false
                }
            }
        if (!access.isLogged ||
            reviewDelivery?.canSend() == false ||
            s.accessRevision != startAccess ||
            (!access.canChat(s.botProfile) && (!restoring || !access.canDisplayProfile(s.botProfile))) ||
            !access.isSessionEpochCurrent(s.key, startSessionEpoch) ||
            s.sessionId != startPhysicalSid ||
            s.storedSessionId != startStoredSid ||
            access.isSessionDenied(s) ||
            s.directoryViewOnly ||
            s.placeholderSid ||
            !restoring &&
            !access.hasVerifiedWritableSource(s)
        ) {
            return false
        }
        if (!restoring && firstTurn != s.queue.firstTurn) {
            s.feedback.report(SessionIssue.FirstTurn, "模型选择已变化，请重新发送")
            return false
        }
        if (!restoring && !isolateDraft && !fromQueue && (sources != s.queue.draftReferences || reply != s.queue.draftReply)) return false
        val ready =
            if (opening != null) {
                val owner = opening.project.profile
                if (!newSession ||
                    restoring ||
                    fromQueue ||
                    sources != null ||
                    s.queue != ComposerQueue(firstTurn = firstTurn) ||
                    !access.isInChatDestination() ||
                    state.current !== s
                ) {
                    return false
                }
                s.preparingPhonePrompt = true
                s.projectIssue = null
                try {
                    ports.prepareProjectOpening(
                        opening = opening,
                        hasAttachments = attachments.isNotEmpty(),
                        firstTurn = firstTurn,
                        current = {
                            access.isLogged &&
                                state.sessions[s.key] === s &&
                                state.current === s &&
                                access.isInChatDestination() &&
                                s.projectStart === opening &&
                                s.botProfile == owner &&
                                s.sessionId == null &&
                                s.storedSessionId == null &&
                                s.live == null &&
                                s.nativePending == null &&
                                access.canChat(owner) &&
                                !access.isSessionDenied(s) &&
                                !access.isDirectoryDenied(owner) &&
                                access.isSessionEpochCurrent(s.key, startSessionEpoch) &&
                                s.queue == ComposerQueue(firstTurn = firstTurn) &&
                                s.input == projectText &&
                                s.draftAttachments == projectFiles &&
                                projectPromptsCurrent?.invoke() != false
                        },
                        allowed = { attached ->
                            !access.isAttachmentHidden(owner, attached) &&
                                state.sessions.values.none { other ->
                                    other !== s &&
                                        other.botProfile == owner &&
                                        (other.sessionId == attached.resumeSessionId || other.historySessionId == attached.storedSessionId)
                                }
                        },
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (failure is ApiException && failure.httpCode == 401) {
                        if (!access.retired) ports.handle401(startAuth)
                    } else if (access.isLogged && s.projectStart === opening) {
                        s.projectIssue =
                            when {
                                failure is ProjectOpeningError -> failure.message
                                failure is FirstTurnMismatch -> failure.message
                                failure is ApiException &&
                                    failure.httpCode == 403 ||
                                    failure is NativeGatewayRpcException &&
                                    failure.code == 4003 -> "已无法访问项目或新会话，原稿已保留"
                                failure is NativeGatewayRpcException -> "服务器未接受项目建聊请求，原稿已保留"
                                else -> "未核实新会话，请重试，原稿已保留"
                            }
                    }
                    return false
                } finally {
                    s.preparingPhonePrompt = false
                }
            } else {
                null
            }
        if (queueRoute != null &&
            (
                access.routeEpoch() != queueRoute ||
                    access.isServerQueueHeld(s.key) ||
                    access.isServerQueueResuming(s.key) ||
                    selectedEntry()?.id != key
            )
        ) {
            return false
        }
        val remainingBase =
            when {
                singleEntry != null -> singleEntry.remainingAfterSingle()
                fromQueue -> s.queue.remove(key).copy(firstTurn = null)
                !isolateDraft && !restoring -> s.queue.clearSources().copy(firstTurn = null)
                newSession && !restoring && firstTurn != null -> s.queue.copy(firstTurn = null)
                else -> s.queue
            }
        // 常驻新建槽位在 followSubmission 迁走前仍保持 paused=true（有剩余项时），避免两行间退进程留下未暂停的新建队列
        val remaining =
            if (resumingPausedComposer && remainingBase.entries.isNotEmpty()) {
                remainingBase.copy(paused = true)
            } else if (resumingPausedComposer) {
                remainingBase.copy(paused = false)
            } else {
                remainingBase
            }
        if (clearDraft && initialMobileDraft != null && !initialMobileDraft.current()) {
            s.feedback.report(SessionIssue.Sending, "草稿或会话已变化，原稿已保留")
            return false
        }
        if (mobileSendOwnership != null && !mobileSendOwnership.verifyBeforeSlotMove(access.dashboardAccount)) {
            if (access.isLogged) {
                state.hint = "手机接收已停止或状态已变化，草稿已保留。"
            }
            return false
        }
        // Verify preflight ownership and non-retired guard ONCE before any irreversible mutation.
        if (access.retired || !access.isLogged || !preflightLease.isCurrent()) return false
        val nextText = if (clearDraft && s.composerEditor.text === initialEditorText && s.input.trim() == text.trim()) "" else s.input
        val nextFiles = if (clearDraft) s.draftAttachments - attachments.toSet() else s.draftAttachments
        val writeEditor: (SharedPreferences.Editor) -> Unit = { s.writeComposerCheckpoint(it, remaining, nextText, nextFiles) }
        if (newSession && ready == null && !restoring) {
            val saved =
                s.commitDraftSessionSend(ports.prefs, fromQueue) { rememberWrite ->
                    ports.persistNewSessionDraft(
                        key = key,
                        text = text,
                        profile = s.botProfile,
                        attachments = attachments,
                        phonePrompt = phonePrompt,
                        phonePromptFingerprint = phonePromptFingerprint,
                        phonePromptFirst = phonePromptFirst,
                        locationUse = locationUse,
                        fromQueue = fromQueue,
                        firstTurn = firstTurn,
                        separateDraft = isolateDraft,
                        onPersisted = {
                            originalDraft = it
                            s.setSavedComposer(remaining, nextText, nextFiles)
                        },
                        editComposer = { editor ->
                            rememberWrite(editor)
                            writeEditor(editor)
                        },
                    )
                }
            if (!saved) {
                val hint = if (ports.prefs.draftBackupBlocked()) DRAFT_BACKUP_FULL_HINT else "发送记录未能保存，请检查手机存储"
                if (fromQueue) s.pausePendingQueue(hint)
                s.feedback.report(SessionIssue.DraftStore, hint, "send")
                return false
            }
        }
        val now = System.currentTimeMillis()
        val visibleUserText =
            sources?.takeIf { it.valid }?.message(text, s.nativePending?.legacyInputFormat == true)
                ?: displayText?.takeIf(String::isNotBlank) ?: text
        val user =
            ChatMsg(
                "user",
                listOf(Part.Text(visibleUserText)),
                localSubmissionId = key,
                replyTo = reply?.message,
                sentAt =
                    s.nativePending?.inputSentAt?.takeIf { it > 0L }
                        ?: s.updatedAt.takeIf { restoring && it > 0L } ?: now,
                attachmentNames = attachments.map { it.name },
                attachmentIds = attachments.map { it.id },
            )
        s.lastCreateKey = key
        state.followSubmission(s)
        if (resumingPausedComposer && s.queue.entries.isNotEmpty() && s.queue.paused) {
            s.saveComposer(s.queue.copy(paused = false))
        }
        s.pendingText = text
        val checkpoint =
            s.nativePending ?: NativeCheckpoint(
                fromQueue = fromQueue,
                separateDraft = isolateDraft,
                attachments = attachments,
                phonePrompt = phonePrompt,
                phonePromptFingerprint = phonePromptFingerprint,
                phonePromptFirst = phonePromptFirst,
                locationUse = locationUse,
                references = sources,
                reply = reply,
                placement = ready?.start?.placement,
                firstTurn = firstTurn,
                inputSentAt = now,
                inputAfterRow = if (newSession) 0L else s.messages.maxOfOrNull { it.serverId ?: 0L }?.takeIf { it > 0L },
            )
        s.nativePending = checkpoint
        if (ready != null) {
            if (ready.attached.contract == NativeChatContract.SessionAuthority) {
                s.firstPhoneInput = FirstPhoneInput.created(ports.accountKey, ready.start.project.profile, ready.attached.sessionId, key)
            }
            if (
                !state.admitProject(
                    ports.prefs,
                    s,
                    ready,
                    remaining,
                    nextText,
                    nextFiles,
                ) {
                    ports.persistWorkspace(sync = true, editComposer = it)
                }
            ) {
                ready.connection.close()
                s.firstPhoneInput = null
                s.nativePending = null
                s.lastCreateKey = ""
                s.pendingText = ""
                return false
            }
            ports.setChatContract(ready.start.project.profile, ready.connection.contract)
        } else if (!newSession && !restoring) {
            if (!ports.persistWorkspace(sync = true, editComposer = writeEditor)) {
                rollbackExistingSessionSend(ports.prefs, s, fromQueue) { edit ->
                    ports.persistWorkspace(sync = false, editComposer = edit)
                }
                s.feedback.report(SessionIssue.DraftStore, "发送记录未能保存，请检查手机存储", "send")
                return false
            }
            s.setSavedComposer(remaining, nextText, nextFiles)
        }
        if (!isolateDraft) s.pendingInquiry = null
        if (!restoring) {
            s.feedback.resolve(SessionIssue.DraftStore, "send")
            s.feedback.resolve(SessionIssue.FirstTurn)
            if (!isolateDraft) {
                s.feedback.resolve(SessionIssue.Sources)
                if (!fromQueue) s.feedback.draftSubmitted(s.queue.entries)
                s.feedback.resolve(SessionIssue.Sending, key)
            }
        }
        if (!restoring) s.localMessageActivityAt = now
        if (attachments.isNotEmpty()) ports.rememberSentAttachments(s.key, attachments, s.botProfile)
        if (!restoring) s.updatedAt = now
        val turn = LiveTurn(createKey = key)
        turn.artifactSource = artifactSource
        turn.native =
            NativeTurnStream(checkpoint, originalDraft).also { stream ->
                stream.ordinaryPhonePreview = ordinaryPhonePreview
                stream.ordinaryPhonePromptFingerprint = ordinaryPhonePromptFingerprint
                stream.userMessage = user
                stream.onInputEvidence = { if (s.live === turn) s.reconcileLiveInput() }
            }
        s.live = turn
        s.invalidateStaleStop(turn)
        s.reconcileLiveInput()
        s.queueIdleConfirmed = false
        if (restoring) {
            // Release preflight lease so reviewDetachedPrompt can own s.runJob cleanly.
            markLeaseHandedOff()
            preflightLease.release()
            // No call to session.resume, no new prompt, upload, sensor reading or queue dispatch.
            settlement.inspectInterrupted(s, turn, manual = false)
            return true
        }
        ports.startedForegroundReply(s, turn, restoring)
        s.botProfile?.takeIf(String::isNotBlank)?.let { profile ->
            onBeforeTurnDispatch?.invoke(s, profile, now, opening)
        }
        val claimedChoiceEntries =
            if (fromQueue && !restoring) {
                claimQueuedChoiceForDispatch(s, key, queueEntry?.choiceOrigin)
            } else {
                emptyList()
            }
        val combinedAdmissionOutcome: ((Result<Unit>) -> Unit)? =
            if (claimedChoiceEntries.isEmpty()) {
                onAdmissionOutcome
            } else {
                { result ->
                    settleClaimedChoiceEntries(claimedChoiceEntries, key, classifyAdmissionOutcome(result))
                    onAdmissionOutcome?.invoke(result)
                }
            }
        markLeaseHandedOff()
        connect.connectNative(
            s,
            turn,
            onAdmissionOutcome = combinedAdmissionOutcome,
            expectedSessionEpoch = startSessionEpoch,
            prepared = ready,
            singleEntry = singleEntry,
            queueRoute = queueRoute,
            reviewDelivery = reviewDelivery,
            mobileSendOwnership = mobileSendOwnership,
            preflightLease = preflightLease,
        )
        return true
    }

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
    ): Boolean {
        if (access.retired || !access.isLogged) return false
        val preflightLease = ports.state.turnExecution.tryAcquirePreflight(s) ?: return false
        var leaseHandedOff = false
        try {
            return startNativeGuarded(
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
                preflightLease = preflightLease,
                markLeaseHandedOff = { leaseHandedOff = true },
            )
        } finally {
            if (!leaseHandedOff) preflightLease.release()
        }
    }

    suspend fun submitRewoundTurn(
        target: SessionState,
        submissionId: String,
        draft: String,
        attachments: List<ComposerAttachment>,
        reply: DraftReply?,
    ) {
        if (access.retired || !access.isLogged) {
            ensureRewoundSubmitStarted(false)
            return
        }
        target.live?.takeIf { it.finished }?.let { settlement.commitTurn(target, it) }
        val admission = CompletableDeferred<Result<Unit>>()
        val started =
            startNative(
                target,
                draft,
                submissionId,
                attachments = attachments,
                consumeDraft = false,
                onAdmissionOutcome = admission::complete,
                rewrittenReply = reply,
            )
        ensureRewoundSubmitStarted(started)
        val outcome = admission.await()
        if (outcome.isFailure) {
            throw outcome.exceptionOrNull()
                ?: ApiException("历史已回退，新消息提交结果待核对，原草稿已保留", maybeAccepted = true)
        }
    }

    suspend fun sendDroppedPhoto(
        s: SessionState,
        file: ComposerAttachment,
    ): Boolean {
        val state = ports.state
        if (!access.isLogged || (state.composer !== s && state.sessions[s.key] !== s)) return false
        if (!access.canDisplayProfile(s.botProfile)) {
            s.feedback.report(SessionIssue.Access, REVOKED_BOT_HISTORY_ERROR)
            return false
        }
        if (access.hasGroupRoom(s)) return ports.sendGroup(s, "", listOf(file), false) {}
        return when (s.photoDropDelivery()) {
            PhotoDropDelivery.Send -> {
                s.live?.takeIf { it.finished }?.let { settlement.commitTurn(s, it) }
                startNative(s, "", Api.newIdempotencyKey(), attachments = listOf(file), consumeDraft = false)
            }
            PhotoDropDelivery.Queue -> s.enqueuePrompt("", attachments = listOf(file), consumeDraft = false)
            PhotoDropDelivery.Unavailable -> {
                s.queueNotice = "当前会话暂时无法发送图片，可先加入输入框"
                false
            }
        }
    }

    private val choiceTrackerLock = Any()
    private val choicePhases = mutableStateMapOf<String, ChoiceCardPhase>()
    private val rejectedChoiceEntries = mutableMapOf<String, String>()

    private fun choiceTrackerKey(
        sessionKey: String,
        cardKey: String,
    ): String = "$sessionKey\u0000$cardKey"

    private fun verifiedChoiceSessionId(s: SessionState): String? = s.historySessionId?.rawSessionId()?.takeIf(String::isNotBlank)

    private fun choiceCardKeysFor(
        s: SessionState,
        cardKey: String,
    ): List<String> {
        val keys = linkedSetOf(cardKey)

        fun addAliases(
            message: ChatMsg?,
            suffix: String,
        ) {
            if (message == null) return
            message.serverId?.let { srvId -> keys += "srv:$srvId:$suffix" }
            message.nativeAdmissionId?.takeIf(String::isNotBlank)?.let { adm -> keys += "adm:$adm:$suffix" }
            message.localSubmissionId?.takeIf(String::isNotBlank)?.let { loc -> keys += "loc:$loc:$suffix" }
        }
        when {
            cardKey.startsWith("srv:") -> {
                val sep = cardKey.indexOf(':', 4)
                val serverId = if (sep > 4) cardKey.substring(4, sep).toLongOrNull() else null
                if (serverId != null) {
                    addAliases(s.messages.firstOrNull { it.serverId == serverId }, cardKey.substring(sep + 1))
                }
            }
            cardKey.startsWith("adm:") -> {
                val sep = cardKey.indexOf(':', 4)
                val admId = if (sep > 4) cardKey.substring(4, sep) else ""
                if (admId.isNotBlank()) {
                    addAliases(s.messages.firstOrNull { it.nativeAdmissionId == admId }, cardKey.substring(sep + 1))
                }
            }
            cardKey.startsWith("loc:") -> {
                val sep = cardKey.indexOf(':', 4)
                val locId = if (sep > 4) cardKey.substring(4, sep) else ""
                if (locId.isNotBlank()) {
                    addAliases(s.messages.firstOrNull { it.localSubmissionId == locId }, cardKey.substring(sep + 1))
                }
            }
        }
        return keys.toList()
    }

    private fun persistedChoicePhase(
        s: SessionState,
        candidateKeys: List<String>,
    ): ChoiceCardPhase? {
        val profile = s.botProfile?.takeIf(String::isNotBlank) ?: return null
        val sid = verifiedChoiceSessionId(s) ?: return null
        val match =
            (s.queue.entries.asSequence() + sequenceOf(s.queue.steering?.prompt).filterNotNull())
                .firstOrNull { entry ->
                    entry.separateDraft &&
                        candidateKeys.any { key -> entry.choiceOrigin?.matches(profile, sid, key) == true }
                } ?: return null
        val origin = match.choiceOrigin ?: return null
        return if (match.uncertain) {
            ChoiceCardPhase.Uncertain(origin.optionIndex, match.id)
        } else {
            ChoiceCardPhase.Enqueued(origin.optionIndex, match.id)
        }
    }

    fun choicePhaseFor(
        s: SessionState,
        cardKey: String,
    ): ChoiceCardPhase {
        val candidateKeys = choiceCardKeysFor(s, cardKey)
        val trackerKeys = candidateKeys.map { choiceTrackerKey(s.key, it) }
        val (inMemory, rejectedIds) =
            synchronized(choiceTrackerLock) {
                val active =
                    trackerKeys
                        .asSequence()
                        .mapNotNull { choicePhases[it] }
                        .firstOrNull { it !== ChoiceCardPhase.Idle }
                active to trackerKeys.mapNotNullTo(mutableSetOf()) { rejectedChoiceEntries[it] }
            }
        if (inMemory != null) return inMemory
        val persisted = persistedChoicePhase(s, candidateKeys) ?: return ChoiceCardPhase.Idle
        return if (persisted is ChoiceCardPhase.Enqueued && persisted.entryId in rejectedIds) {
            ChoiceCardPhase.Idle
        } else {
            persisted
        }
    }

    /**
     * Resets `Enqueued` choice cards back to `Idle` strictly when persisted composer state removes
     * matching queued prompt IDs. Normal in-flight dequeue uses `setSavedComposer` and never fires this.
     */
    private fun onQueuedPromptsRemoved(
        s: SessionState,
        entryIds: List<String>,
    ) {
        val ids = entryIds.filterTo(mutableSetOf()) { it.isNotBlank() }
        if (ids.isEmpty()) return
        val prefix = "${s.key}\u0000"
        synchronized(choiceTrackerLock) {
            choicePhases.entries
                .filter { (key, phase) ->
                    key.startsWith(prefix) && phase is ChoiceCardPhase.Enqueued && phase.entryId in ids
                }.map { it.key }
                .forEach { key ->
                    choicePhases[key] = ChoiceCardPhase.Idle
                }
            rejectedChoiceEntries.entries
                .filter { (key, id) -> key.startsWith(prefix) && id in ids }
                .map { it.key }
                .forEach { key ->
                    rejectedChoiceEntries.remove(key)
                }
        }
    }

    private fun onQueuedPromptSteerSettled(
        s: SessionState,
        entryId: String,
        persistedOrigin: QueuedChoiceCardOrigin?,
        delivery: SteerDelivery,
    ) {
        if (entryId.isBlank()) return
        val prefix = "${s.key}\u0000"
        val profile = s.botProfile
        val sid = verifiedChoiceSessionId(s)
        synchronized(choiceTrackerLock) {
            val matched =
                choicePhases.entries
                    .filter { (key, phase) ->
                        key.startsWith(prefix) &&
                            (
                                (phase is ChoiceCardPhase.Enqueued && phase.entryId == entryId) ||
                                    (phase is ChoiceCardPhase.Uncertain && phase.entryId == entryId)
                            )
                    }.map { (key, phase) ->
                        val optionIndex =
                            when (phase) {
                                is ChoiceCardPhase.Enqueued -> phase.index
                                is ChoiceCardPhase.Uncertain -> phase.index
                                else -> error("Unreachable phase: $phase")
                            }
                        key to optionIndex
                    }.toMutableList()
            if (persistedOrigin != null &&
                persistedOrigin.matches(profile, sid, persistedOrigin.cardKey)
            ) {
                val originKey = choiceTrackerKey(s.key, persistedOrigin.cardKey)
                val existing = choicePhases[originKey]
                val canClaimOrigin =
                    existing == null ||
                        existing === ChoiceCardPhase.Idle ||
                        (existing is ChoiceCardPhase.Enqueued && existing.entryId == entryId) ||
                        (existing is ChoiceCardPhase.Uncertain && existing.entryId == entryId)
                if (canClaimOrigin && matched.none { it.first == originKey }) {
                    matched += originKey to persistedOrigin.optionIndex
                }
            }
            matched.forEach { (key, optionIndex) ->
                when (delivery) {
                    SteerDelivery.Accepted -> {
                        choicePhases[key] = ChoiceCardPhase.Accepted(optionIndex)
                        rejectedChoiceEntries.remove(key)
                    }
                    SteerDelivery.Unknown -> {
                        choicePhases[key] = ChoiceCardPhase.Uncertain(optionIndex, entryId)
                        rejectedChoiceEntries.remove(key)
                    }
                    SteerDelivery.Rejected -> Unit
                }
            }
        }
    }

    private fun classifyAdmissionOutcome(result: Result<Unit>): ChoiceSelectionOutcome =
        if (result.isSuccess) {
            ChoiceSelectionOutcome.Accepted
        } else {
            val error = result.exceptionOrNull()
            val explicitRefusal =
                (error is ApiException && !error.maybeAccepted) ||
                    (error is NativeGatewayRpcException && error.isDefinitePreAdmissionRejection())
            if (explicitRefusal) {
                ChoiceSelectionOutcome.Rejected
            } else {
                ChoiceSelectionOutcome.Uncertain
            }
        }

    private fun claimQueuedChoiceForDispatch(
        s: SessionState,
        entryId: String,
        persistedOrigin: QueuedChoiceCardOrigin? = null,
    ): List<Pair<String, Int>> {
        if (entryId.isBlank()) return emptyList()
        val prefix = "${s.key}\u0000"
        val profile = s.botProfile
        val sid = verifiedChoiceSessionId(s)
        return synchronized(choiceTrackerLock) {
            val matched =
                choicePhases.entries
                    .filter { (key, phase) ->
                        key.startsWith(prefix) &&
                            (
                                (phase is ChoiceCardPhase.Enqueued && phase.entryId == entryId) ||
                                    (phase is ChoiceCardPhase.Uncertain && phase.entryId == entryId)
                            )
                    }.map { (key, phase) ->
                        val optionIndex =
                            when (phase) {
                                is ChoiceCardPhase.Enqueued -> phase.index
                                is ChoiceCardPhase.Uncertain -> phase.index
                                else -> error("Unreachable phase: $phase")
                            }
                        key to optionIndex
                    }.toMutableList()
            if (persistedOrigin != null &&
                persistedOrigin.matches(profile, sid, persistedOrigin.cardKey)
            ) {
                val originKey = choiceTrackerKey(s.key, persistedOrigin.cardKey)
                val existing = choicePhases[originKey]
                val canClaimOrigin =
                    existing == null ||
                        existing === ChoiceCardPhase.Idle ||
                        (existing is ChoiceCardPhase.Enqueued && existing.entryId == entryId) ||
                        (existing is ChoiceCardPhase.Uncertain && existing.entryId == entryId)
                if (canClaimOrigin && matched.none { it.first == originKey }) {
                    matched += originKey to persistedOrigin.optionIndex
                }
            }
            matched.onEach { (key, optionIndex) ->
                choicePhases[key] = ChoiceCardPhase.Waiting(optionIndex)
            }
        }
    }

    private fun settleClaimedChoiceEntries(
        claimed: List<Pair<String, Int>>,
        entryId: String,
        outcome: ChoiceSelectionOutcome,
    ) {
        synchronized(choiceTrackerLock) {
            for ((trackerKey, optionIndex) in claimed) {
                when (outcome) {
                    ChoiceSelectionOutcome.Enqueued -> {
                        choicePhases[trackerKey] = ChoiceCardPhase.Enqueued(optionIndex, entryId)
                        rejectedChoiceEntries.remove(trackerKey)
                    }
                    ChoiceSelectionOutcome.Accepted -> {
                        choicePhases[trackerKey] = ChoiceCardPhase.Accepted(optionIndex)
                        rejectedChoiceEntries.remove(trackerKey)
                    }
                    ChoiceSelectionOutcome.Uncertain -> {
                        choicePhases[trackerKey] = ChoiceCardPhase.Uncertain(optionIndex, entryId)
                        rejectedChoiceEntries.remove(trackerKey)
                    }
                    ChoiceSelectionOutcome.Rejected -> {
                        choicePhases[trackerKey] = ChoiceCardPhase.Idle
                        rejectedChoiceEntries[trackerKey] = entryId
                    }
                }
            }
        }
    }

    /**
     * Submits, retries an existing returned choice entry via `LocalQueueOperation.SendOne`, or
     * enqueues one `mo-choices` card option strictly isolated from the composer draft,
     * attachments, references, reply target, `pendingInquiry`, and input history
     * (#1836, #1842, #1843, #1847).
     */
    fun chooseCardOption(
        s: SessionState,
        cardKey: String,
        card: AssistantCard.Choices,
        option: String,
        onSettled: (ChoiceSelectionOutcome) -> Unit,
    ): Boolean {
        val trimmed = option.trim()
        if (access.retired || !access.isLogged) {
            synchronized(choiceTrackerLock) {
                choicePhases.clear()
                rejectedChoiceEntries.clear()
            }
            return false
        }
        val optionIndex =
            card.options
                .indexOf(option)
                .takeIf { it >= 0 }
                ?: card.options
                    .indexOfFirst { it.trim() == trimmed }
                    .takeIf { it >= 0 }
                ?: return false
        if (trimmed.isEmpty() || cardKey.isBlank()) return false
        val trackerKey = choiceTrackerKey(s.key, cardKey)
        if (choicePhaseFor(s, cardKey) !== ChoiceCardPhase.Idle) {
            return false
        }
        if (access.hasGroupRoom(s) || s.hostedRoomKey != null) return false
        blockedCommandNotice(trimmed)?.let {
            s.queueNotice = it
            return false
        }
        if (!access.canChat(s.botProfile)) {
            s.feedback.report(SessionIssue.Access, "当前不可对话，草稿已保留")
            return false
        }
        if (access.isSessionDenied(s) ||
            s.directoryViewOnly ||
            s.placeholderSid ||
            !access.hasVerifiedWritableSource(s)
        ) {
            s.feedback.report(SessionIssue.Access, "此记录仅支持查看，请在绑定 Bot 的会话中发送")
            return false
        }
        if (s.onQueuedEntriesRemoved == null) {
            s.onQueuedEntriesRemoved = ::onQueuedPromptsRemoved
        }
        val onlyDrafts = s.onlySavedFirstDrafts
        if (!s.canSubmitInDirectory()) return false
        val candidateTrackerKeys = choiceCardKeysFor(s, cardKey).map { choiceTrackerKey(s.key, it) }
        val rejectedId =
            synchronized(choiceTrackerLock) {
                candidateTrackerKeys.firstNotNullOfOrNull { rejectedChoiceEntries[it] }
            }
        val returnedEntry =
            rejectedId?.let { id ->
                s.queue.entries
                    .firstOrNull { it.id == id }
                    ?.takeIf { entry ->
                        entry.text == trimmed &&
                            entry.separateDraft &&
                            entry.attachments.isEmpty() &&
                            entry.references == null &&
                            entry.reply == null &&
                            !entry.uncertain &&
                            s.feedback.pendingStop() == null &&
                            !s.queue.awaitingReview
                    }
            }
        if (returnedEntry == null) {
            if (s.queue.paused && !onlyDrafts) return false
            if (s.queue.entries.isNotEmpty() && !onlyDrafts) {
                val originProfile = s.botProfile?.takeIf(String::isNotBlank)
                val originSid = verifiedChoiceSessionId(s)
                val choiceOrigin =
                    if (originProfile != null && originSid != null && isPersistableChoiceCardKey(cardKey)) {
                        QueuedChoiceCardOrigin(originProfile, originSid, cardKey, optionIndex)
                    } else {
                        null
                    }
                if (synchronized(choiceTrackerLock) {
                        candidateTrackerKeys.any { (choicePhases[it] ?: ChoiceCardPhase.Idle) !== ChoiceCardPhase.Idle }
                    }
                ) {
                    return false
                }
                val enqueued =
                    s.enqueuePrompt(
                        trimmed,
                        attachments = emptyList(),
                        consumeDraft = false,
                        choiceOrigin = choiceOrigin,
                    )
                if (enqueued) {
                    val entryId =
                        s.queue.entries
                            .lastOrNull()
                            ?.id
                            .orEmpty()
                    synchronized(choiceTrackerLock) {
                        choicePhases[trackerKey] = ChoiceCardPhase.Enqueued(optionIndex, entryId)
                        candidateTrackerKeys.forEach(rejectedChoiceEntries::remove)
                    }
                    onSettled(ChoiceSelectionOutcome.Enqueued)
                }
                return enqueued
            }
        }
        s.live?.takeIf { it.finished }?.let { settlement.commitTurn(s, it) }
        if (s.live != null || s.nativePending != null || s.preparingPhonePrompt) return false
        val singleAction =
            if (returnedEntry != null) {
                ports.buildSingleQueueAction(s, returnedEntry) ?: return false
            } else {
                null
            }
        val submissionKey = returnedEntry?.id ?: Api.newIdempotencyKey()
        synchronized(choiceTrackerLock) {
            if (candidateTrackerKeys.any { (choicePhases[it] ?: ChoiceCardPhase.Idle) !== ChoiceCardPhase.Idle }) {
                return false
            }
            choicePhases[trackerKey] = ChoiceCardPhase.Waiting(optionIndex)
        }
        val settled = AtomicBoolean(false)

        fun settle(outcome: ChoiceSelectionOutcome) {
            if (settled.compareAndSet(false, true)) {
                synchronized(choiceTrackerLock) {
                    when (outcome) {
                        ChoiceSelectionOutcome.Enqueued -> {
                            choicePhases[trackerKey] = ChoiceCardPhase.Enqueued(optionIndex, submissionKey)
                            candidateTrackerKeys.forEach(rejectedChoiceEntries::remove)
                        }
                        ChoiceSelectionOutcome.Accepted -> {
                            choicePhases[trackerKey] = ChoiceCardPhase.Accepted(optionIndex)
                            candidateTrackerKeys.forEach(rejectedChoiceEntries::remove)
                        }
                        ChoiceSelectionOutcome.Uncertain -> {
                            choicePhases[trackerKey] =
                                ChoiceCardPhase.Uncertain(optionIndex, submissionKey.takeIf { returnedEntry != null })
                            candidateTrackerKeys.forEach(rejectedChoiceEntries::remove)
                        }
                        ChoiceSelectionOutcome.Rejected -> {
                            choicePhases[trackerKey] = ChoiceCardPhase.Idle
                            candidateTrackerKeys.forEach(rejectedChoiceEntries::remove)
                            rejectedChoiceEntries[trackerKey] = submissionKey
                        }
                    }
                }
                onSettled(outcome)
            }
        }

        fun resetSyncFailure() {
            synchronized(choiceTrackerLock) {
                choicePhases[trackerKey] = ChoiceCardPhase.Idle
            }
        }
        var syncReturned = false
        var syncFailed = false
        ports.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val started =
                    startNative(
                        s = s,
                        text = trimmed,
                        key = submissionKey,
                        fromQueue = returnedEntry != null,
                        attachments = emptyList(),
                        consumeDraft = false,
                        singleEntry = singleAction,
                        onAdmissionOutcome = { result ->
                            settle(classifyAdmissionOutcome(result))
                        },
                    )
                if (!started) {
                    if (syncReturned) {
                        settle(ChoiceSelectionOutcome.Rejected)
                    } else {
                        resetSyncFailure()
                        syncFailed = true
                    }
                }
            } catch (cancelled: CancellationException) {
                if (syncReturned) {
                    val outcome =
                        if (s.nativePending?.hasSubmissionRisk == true) {
                            ChoiceSelectionOutcome.Uncertain
                        } else {
                            ChoiceSelectionOutcome.Rejected
                        }
                    settle(outcome)
                } else {
                    resetSyncFailure()
                    syncFailed = true
                }
                throw cancelled
            } catch (_: Exception) {
                if (syncReturned) {
                    val outcome =
                        if (s.nativePending?.hasSubmissionRisk == true) {
                            ChoiceSelectionOutcome.Uncertain
                        } else {
                            ChoiceSelectionOutcome.Rejected
                        }
                    settle(outcome)
                } else {
                    resetSyncFailure()
                    syncFailed = true
                }
            }
        }
        syncReturned = true
        return !syncFailed
    }

    fun send(
        s: SessionState,
        text: String,
        fromEditor: Boolean = false,
        rememberInput: Boolean = false,
    ) {
        if (access.retired || !access.isLogged) return
        if (s.queue.hasSources && (!fromEditor || access.hasGroupRoom(s))) {
            s.feedback.report(SessionIssue.Sources, "请先处理输入框中的会话引用")
            return
        }
        if (access.hasGroupRoom(s)) {
            ports.sendGroup(s, text.trim(), s.draftAttachments, true) {}
            return
        }
        if (!access.canChat(s.botProfile)) {
            s.feedback.report(SessionIssue.Access, "当前不可对话，草稿已保留")
            return
        }
        if (s.onQueuedEntriesRemoved == null) {
            s.onQueuedEntriesRemoved = ::onQueuedPromptsRemoved
        }
        val onlyDrafts = s.onlySavedFirstDrafts
        if (!s.canSubmitInDirectory() || (s.queue.paused && !onlyDrafts)) return
        if (s.queue.entries.isNotEmpty() && !onlyDrafts) {
            s.enqueuePrompt(text)
            return
        }
        val history =
            if (rememberInput &&
                fromEditor &&
                !access.isMinimalMode &&
                !s.queue.hasSources &&
                s.draftAttachments.isEmpty() &&
                s.input.trim() == text.trim() &&
                s.projectStart == null &&
                s.pendingInquiry == null
            ) {
                ports.inputHistoryFor(s)
            } else {
                null
            }
        val rememberAccepted = history?.afterAcceptance(text)
        val skipped = history?.omission(text)
        val historyRevision = history?.revision
        val accessRevision = s.accessRevision
        val profile = s.botProfile
        ports.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            startNative(s, text.trim(), Api.newIdempotencyKey(), onAdmissionOutcome = { result ->
                if (access.isLogged &&
                    result.isSuccess &&
                    s.accessRevision == accessRevision &&
                    s.botProfile == profile &&
                    !access.isSessionDenied(s)
                ) {
                    if (rememberAccepted != null) ports.scope.launch { rememberAccepted() }
                    if (skipped != null &&
                        history.active() &&
                        history.revision == historyRevision &&
                        ports.state.current === s &&
                        s.queueNotice == null
                    ) {
                        s.queueNotice = skipped
                    }
                }
            })
        }
    }

    fun sendGroup(
        s: SessionState,
        text: String,
        files: List<ComposerAttachment>,
        consumeDraft: Boolean,
        finishEdit: (Boolean) -> Unit = {},
    ): Boolean {
        if (access.retired || !access.isLogged) {
            finishEdit(false)
            return false
        }
        return ports.sendGroup(s, text, files, consumeDraft, finishEdit)
    }
}
