package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import org.json.JSONObject

/** A refused correction can still have been delivered. Release it only on an explicit, coherent refusal. */
internal fun JSONObject.steerDelivery(
    sessionId: String,
    generation: Long,
    text: String,
): SteerDelivery {
    val status = opt("status")
    val queued = status == "queued"
    if (!queued && status != "rejected" || has("ref") && optJSONObject("ref") == null) return SteerDelivery.Unknown
    for (row in listOfNotNull(this, optJSONObject("ref"))) {
        if (row.has("error") ||
            row.has("status") &&
            row.opt("status") != status ||
            row.has("session_id") &&
            row.opt("session_id") != sessionId ||
            row.has("text") &&
            row.opt("text") != text ||
            row.has("execution_generation") &&
            row.nativeInteger("execution_generation") != generation ||
            row.has("authority_epoch") &&
            row.nativeInteger("authority_epoch")?.let { it >= 0 } != true ||
            row.has("authority_epoch") &&
            has("authority_epoch") &&
            row.nativeInteger("authority_epoch") != nativeInteger("authority_epoch") ||
            row.has("ok") &&
            row.opt("ok") != queued ||
            listOf("accepted", "success", "delivered").any { row.has(it) && row.opt(it) != queued }
        ) {
            return SteerDelivery.Unknown
        }
    }
    return when {
        queued && nativeInteger("execution_generation") == generation -> SteerDelivery.Accepted
        !queued && opt("delivered") == false -> SteerDelivery.Rejected
        else -> SteerDelivery.Unknown
    }
}

/** Check ownership independently of success flags. A confirmed refusal can legitimately carry false. */
internal fun JSONObject.steerDelivery(
    target: RunningTarget,
    text: String,
): SteerDelivery {
    val expected = target.admission
    if (opt("text") != text ||
        nativeInteger("execution_generation") != expected.generation ||
        optJSONObject("ref")?.has("ref") == true ||
        !matchesReceiptProfileAliases(target.profile)
    ) {
        return SteerDelivery.Unknown
    }
    for (row in listOfNotNull(this, optJSONObject("ref"))) {
        if (row.has("profile") &&
            row.opt("profile") != target.profile ||
            row.has("admission_id") &&
            row.opt("admission_id") != expected.id ||
            row.has("replay_epoch") &&
            row.opt("replay_epoch") != target.epoch
        ) {
            return SteerDelivery.Unknown
        }
    }
    return steerDelivery(target.sessionId, expected.generation, text)
}

internal data class QueueDispatch(
    val session: SessionState,
    val head: QueuedPrompt,
    val verifyIdle: Boolean,
)

internal enum class PhotoDropDelivery { Send, Queue, Unavailable }

/** Recovered first messages stay in the Bot's new editor when a real follow-up is resumed. */
private val SessionState.keepsFirstDrafts: Boolean
    get() =
        sessionId == null &&
            hostedRoomKey == null &&
            projectStart == null &&
            (composerSlot == "new" || composerSlot == newComposerSlot(botProfile)) &&
            nativePending == null &&
            observedNative == null &&
            live == null &&
            !holdingQueue &&
            !desktopUnconfirmed &&
            feedback.pendingStop() == null &&
            queue.steering == null &&
            queue.entries.isNotEmpty() &&
            queue.entries.none { it.uncertain }

internal val SessionState.onlySavedFirstDrafts: Boolean
    get() = keepsFirstDrafts && queue.entries.all { it.draftOnly }

internal fun SessionState.reviewedQueueHead(): QueuedPrompt? =
    when {
        !queue.awaitingReview -> queue.entries.firstOrNull()
        keepsFirstDrafts -> queue.entries.firstOrNull { !it.draftOnly }
        else -> null
    }

/** The visible action and an older click must observe the same stop and steering barriers. */
internal fun SessionState.resumableQueueHead(): QueuedPrompt? {
    if (!queue.paused ||
        queue.steering != null ||
        feedback.pendingStop() != null ||
        live?.native?.stopping == true ||
        previewUnavailable ||
        directoryViewOnly ||
        placeholderSid
    ) {
        return null
    }
    return reviewedQueueHead()
}

internal fun SessionState.photoDropDelivery(): PhotoDropDelivery {
    val turn = live
    return when {
        directoryViewOnly || placeholderSid || (turn?.finished == false && turn.native == null) ->
            PhotoDropDelivery.Unavailable
        turn?.finished == false ||
            nativePending != null ||
            observedNative != null ||
            ((queue.paused || queue.entries.isNotEmpty()) && !onlySavedFirstDrafts) ||
            queue.steering != null -> PhotoDropDelivery.Queue
        !canSubmitInDirectory() -> PhotoDropDelivery.Unavailable
        runJob?.isActive == true && sessionId != null -> PhotoDropDelivery.Queue
        else -> PhotoDropDelivery.Send
    }
}

internal fun SessionState.queueDispatch(
    activityKnown: Boolean,
    activity: NativeSessionActivity?,
): QueueDispatch? {
    val first = queue.entries.firstOrNull() ?: return null
    if (desktopUnconfirmed ||
        previewUnavailable ||
        queue.paused ||
        queue.awaitingReview ||
        feedback.pendingStop() != null ||
        holdingQueue ||
        queue.steering != null ||
        sessionId.isNullOrBlank() ||
        directoryViewOnly ||
        attachmentState == AttachmentState.Attaching ||
        unmovedDraftSlot != null ||
        runJob?.isActive == true ||
        live?.finished == false ||
        nativePending != null ||
        observedNative != null ||
        placeholderSid
    ) {
        return null
    }
    val busy = activity != null && activity != NativeSessionActivity.Idle
    if (busy && !queueIdleConfirmed) return null
    return QueueDispatch(
        this,
        first,
        !queueIdleConfirmed && (attachmentState == AttachmentState.Detached || !activityKnown),
    )
}

internal fun SessionState.queueTurnId(): String? = lastCreateKey.ifBlank { live?.native?.admissionId.orEmpty() }.ifBlank { null }

internal fun SessionState.enqueuePrompt(
    text: String,
    previousTurn: LiveTurn? = live,
    attachments: List<ComposerAttachment> = draftAttachments,
    consumeDraft: Boolean = true,
    fromBubble: Boolean = false,
    consumedInput: String? = null,
    choiceOrigin: QueuedChoiceCardOrigin? = null,
): Boolean {
    if (consumedInput != null && (!consumeDraft || input != consumedInput)) return false
    if ((text.isBlank() && attachments.isEmpty()) || directoryViewOnly || (consumeDraft && queue.steering?.keptDraft == true)) return false
    val entries = queue.entries.toMutableList()
    val sources = if (consumeDraft) queue.draftReferences else null
    entries +=
        QueuedPrompt(
            id = Api.newIdempotencyKey(),
            text = text,
            attachments = attachments,
            references = sources,
            fromBubble = fromBubble,
            reply = queue.draftReply.takeIf { consumeDraft },
            separateDraft = fromBubble || !consumeDraft,
            choiceOrigin = choiceOrigin,
        )
    val next =
        queue.copy(
            entries = entries,
            draftReferences = if (consumeDraft) null else queue.draftReferences,
            draftReply = if (consumeDraft) null else queue.draftReply,
            paused =
                queue.paused ||
                    feedback.pendingStop() != null ||
                    (previousTurn?.finished == true && previousTurn.endedStatus != "completed"),
        )
    val remainingText = if (consumeDraft) draftWithoutQueuedText(input, consumedInput ?: text) else input
    return saveComposer(next, remainingText, if (consumeDraft) draftAttachments - attachments.toSet() else draftAttachments)
}

private fun SessionState.resumeQueue(id: String): Boolean {
    if (queue.awaitingReview || resumableQueueHead()?.id != id) return false
    val runningId = queueTurnId()?.takeIf { live?.finished == false }
    return saveComposer(queue.copy(paused = false, resumedTurn = runningId)).also {
        if (it) {
            desktopUnconfirmed = false
            feedback.resolve(SessionIssue.Receipt, "desktop")
        }
    }
}

/** The queue sheet has one immutable target. Never move an entry to the head to simulate send-one. */
internal suspend fun LocalQueueAction.dispatch(
    state: ChatState,
    access: TaskAccess,
    sprint: SprintWorkspaceController,
    finish: (SessionState, LiveTurn) -> Unit,
    start: suspend (SessionState, QueuedPrompt, LocalQueueAction?, (Result<Unit>) -> Unit) -> Boolean,
): TaskReceipt {
    val changed = TaskReceipt.Refused("会话或队列已变化。请核对后再操作。")
    val unavailable = TaskReceipt.Refused("无法保存。请检查手机存储。")
    val session = access.actionable(target) ?: return changed

    fun blocked() = sprint.serverQueueHeld[session.key] == true || sprint.serverQueueResuming[session.key] == true
    if (state.current !== session || !active(access, session, blocked())) return changed
    when (operation) {
        LocalQueueOperation.Pause -> return if (session.saveComposer(queue.pauseWaiting())) {
            TaskReceipt.Completed("手机队列已暂停。")
        } else {
            unavailable
        }
        LocalQueueOperation.Remove -> {
            val id = requireNotNull(entry).id
            return if (session.saveComposer(queue.remove(id))) {
                TaskReceipt.Completed("已移除这条消息。")
            } else {
                unavailable
            }
        }
        LocalQueueOperation.Continue -> {
            if (state.composer !== session || !session.sessionId.isNullOrBlank()) {
                val snapshot = server
                val confirmedIdle =
                    snapshot != null &&
                        snapshot.verified &&
                        snapshot.sessionId == session.sessionId &&
                        !snapshot.isPausedOrHeld &&
                        snapshot.running == null &&
                        snapshot.rows.isEmpty() &&
                        snapshot.hidden.isEmpty()
                return if (session.resumeQueue(requireNotNull(entry).id)) {
                    // An explicit continuation can use the exact reviewed idle queue. The
                    // dispatcher must never attach to a session merely to find out if it is idle.
                    if (confirmedIdle) {
                        session.queueIdleConfirmed = true
                    }
                    TaskReceipt.Completed("手机队列已恢复。")
                } else {
                    changed
                }
            }
        }
        LocalQueueOperation.SendOne ->
            if (
                server?.running != null || !server?.rows.isNullOrEmpty() || !server?.hidden.isNullOrEmpty()
            ) {
                return changed
            }
    }

    val item = entry ?: return changed
    val finished = session.live?.takeIf { it.finished }
    val selection =
        if (finished == null) {
            this
        } else {
            finish(session, finished)
            val updated = access.locate(session) ?: return changed
            if (updated.owner != target.owner ||
                updated.sessionEpoch != target.sessionEpoch ||
                !target.identifies(session) ||
                session.live != null ||
                state.current !== session
            ) {
                return changed
            }
            copy(target = updated)
        }
    if (!selection.active(access, session, blocked())) return changed
    val result = kotlinx.coroutines.CompletableDeferred<TaskReceipt>()
    val started =
        start(session, item, selection.takeIf { operation == LocalQueueOperation.SendOne }) { response ->
            val current =
                access.retains(target.owner, target.sessionId) &&
                    state.sessions[session.key] === session &&
                    session.accessRevision == target.accessRevision &&
                    session.lastCreateKey == item.id &&
                    session.botProfile == target.owner.profile &&
                    sprint.isSessionEpochCurrent(session.key, target.sessionEpoch)
            result.complete(admission(response, current))
        }
    return if (started) result.await() else TaskReceipt.Refused("发送未开始。请检查会话和原稿。")
}

internal fun SessionState.returnPrompt(id: String) {
    val item = queue.entries.firstOrNull { it.id == id } ?: return
    if (item.uncertain || previewUnavailable) return
    if (item.draftOnly || item.separateDraft) {
        if (input.isNotEmpty() || draftAttachments.isNotEmpty() || queue.hasSources) {
            queueNotice = "请先处理当前草稿，再取回这份原稿"
            return
        }
        if (item.reply?.matches(botProfile, sessionId) == false ||
            item.firstTurn
                ?.takeIf { it.valid }
                ?.profile
                ?.let { it != botProfile } == true
        ) {
            queueNotice = "草稿来自其他会话或 Bot，未放入输入框"
            return
        }
        if (!fitsComposerAttachments(item.attachments)) return
        val restored =
            queue.remove(id).copy(
                draftReferences = item.references,
                draftReply = item.reply,
                firstTurn = if (sessionId == null) item.firstTurn ?: queue.firstTurn else queue.firstTurn,
            )
        saveComposer(restored, item.text, item.attachments)
        return
    }
    val merged = (draftAttachments + item.attachments).distinctBy { it.id }
    if (!fitsComposerAttachments(merged)) return
    if ((queue.draftReferences != item.references || queue.draftReply != item.reply) &&
        queue.separateSources(item.references, input, draftAttachments, item.reply)
    ) {
        queueNotice = "请先处理当前草稿，避免混用会话引用"
        return
    }
    val restored =
        queue.remove(id).copy(
            draftReferences = item.references ?: queue.draftReferences,
            draftReply =
                item.reply ?: queue.draftReply,
        )
    saveComposer(restored, appendQueuedText(input, item.text), merged)
}

internal fun composerQueueActions(
    state: ChatState,
    session: SessionState,
    onResumeComposer: (QueuedPrompt) -> Unit = {},
    allowSend: () -> Boolean = { true },
    isTargetCurrent: () -> Boolean = { true },
): ComposerQueueActions {
    fun ownsSession() = state.logged && (state.sessions[session.key] === session || state.composer === session)

    fun canMutate() = ownsSession() && isTargetCurrent()

    fun canSubmit(): Boolean {
        if (!canMutate()) return false
        if (!allowSend()) {
            session.feedback.report(SessionIssue.Access, REVOKED_BOT_HISTORY_ERROR)
            return false
        }
        return true
    }

    return ComposerQueueActions(
        enqueue = { if (canSubmit()) session.enqueuePrompt(it) },
        steerInput = { text, turn ->
            if (canSubmit()) {
                steerPrompt(
                    state,
                    session,
                    turn,
                    text,
                    allowSend = { isTargetCurrent() && allowSend() },
                )
            }
        },
        resume = { id ->
            if (canSubmit()) {
                val head = session.resumableQueueHead()?.takeIf { it.id == id }
                if (state.composer === session && session.sessionId.isNullOrBlank()) {
                    // 常驻新建页先保持盘上 paused=true，交由 startNative 在写盘瞬间原子出队并解除暂停，
                    // 避免采集手机上下文期间切 Bot 或进程退出后留下无 SID 且未暂停的死锁队列
                    if (session.queue.paused && head != null) onResumeComposer(head)
                } else {
                    session.resumeQueue(id)
                }
            }
        },
        move = { id, target -> if (canMutate()) session.moveQueuedPrompt(id, target) },
        edit = { id, text ->
            if (canMutate()) session.saveComposer(session.queue.edit(id, text), rollbackOnFailure = true)
        },
        remove = {
            if (canMutate()) session.saveComposer(session.queue.remove(it))
        },
        toComposer = { if (canMutate()) session.returnPrompt(it) },
        steerCard = { id, turn ->
            val item = session.queue.entries.firstOrNull { it.id == id }
            if (canSubmit() &&
                item != null &&
                !item.uncertain &&
                !item.draftOnly &&
                item.attachments.isEmpty() &&
                !item.hasSources &&
                turn != null
            ) {
                steerPrompt(
                    state,
                    session,
                    turn,
                    item.text,
                    id,
                    allowSend = { isTargetCurrent() && allowSend() },
                )
            }
        },
        dragging = { holding ->
            if (if (holding) canMutate() else ownsSession()) session.holdQueue(holding)
        },
        reviewed = { if (canMutate()) session.saveComposer(session.queue.reviewed(it)) },
    )
}

@Composable
internal fun rememberComposerQueueActions(
    target: ActiveChatSessionTarget,
    state: ChatState,
    groups: HostedGroups,
    scope: CoroutineScope,
    turnCommands: RootTurnCommands,
): ComposerQueueActions {
    val session = target.session
    val lockedTarget = target
    val latestGroups by rememberUpdatedState(groups)
    return remember(
        state,
        session,
        lockedTarget.capturedAuth,
        lockedTarget.room?.key,
        lockedTarget.roomSlot,
        lockedTarget.profile,
        lockedTarget.sessionBotProfile,
        lockedTarget.composerSlot,
        lockedTarget.accessRevision,
        scope,
        turnCommands,
    ) {
        val lockedProfile = lockedTarget.sessionBotProfile ?: lockedTarget.profile
        composerQueueActions(
            state = state,
            session = session,
            isTargetCurrent = {
                lockedTarget.isLockedTargetCurrent(latestGroups) &&
                    lockedTarget.canEditTargetNow(session)
            },
            allowSend = { lockedTarget.canChatNow(lockedProfile) },
            onResumeComposer = { head ->
                val activeGroups = latestGroups
                if (lockedTarget.isLockedTargetCurrent(activeGroups) &&
                    lockedTarget.canEditTargetNow(session) &&
                    lockedTarget.canChatNow(lockedProfile)
                ) {
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        if (lockedTarget.isLockedTargetCurrent(latestGroups) &&
                            lockedTarget.canEditTargetNow(session) &&
                            lockedTarget.canChatNow(lockedProfile)
                        ) {
                            turnCommands.dispatchQueued(
                                s = session,
                                item = head,
                            )
                        }
                    }
                }
            },
        )
    }
}

@Composable
internal fun rememberChatComposerSlice(
    target: ActiveChatSessionTarget,
    port: ChatInputTaskPort,
    turnCommands: RootTurnCommands,
    homeNav: RootHomeNavigationOwner,
    attachmentIntake: AttachmentIntake,
    draftTargets: ChatDraftTargets,
    forkCoordinator: RootForkAndInquiryCoordinator,
    activeChatRuntimeSummary: RuntimeSummary?,
    mentionCandidates: List<BotMentionCandidate>,
    mayRead: Boolean,
    hasPendingReview: () -> Boolean,
): ChatComposerSlice {
    val session = target.session
    val keyboardOwner = port.taskAccess.locate(session)
    val latestHasPendingReview by rememberUpdatedState(hasPendingReview)
    val queueActions =
        rememberComposerQueueActions(
            target = target,
            state = port.state,
            groups = port.groups,
            scope = port.scope,
            turnCommands = turnCommands,
        )
    val nativeActions =
        rememberComposerActions(
            target = target,
            port = port,
            navigation = homeNav.navigation,
            attachmentIntake = attachmentIntake,
            turnCommands = turnCommands,
            canReview = {
                SLASH_MEDIA_CAPABILITY in activeChatRuntimeSummary?.capabilities.orEmpty()
            },
        )
    return ChatComposerSlice(
        queue = session.queue,
        queueActions = queueActions,
        attachmentIntake = attachmentIntake,
        onSendDroppedPhoto = turnCommands::sendDroppedPhoto,
        onQuote = { quote ->
            target.canQuoteNow(port.groups) && session.appendToDraft(quote)
        },
        references = draftTargets.referenceControls.takeIf { target.canOfferReferences },
        onInsertInquiry = { request ->
            forkCoordinator.insertConfirmedInquiry(request, target.capturedAuth)
        },
        nativeActions = nativeActions,
        features = port.wave2.hermesFeaturesForAuthority(port.api, target.isPrivateAuthority),
        mentionCandidates = mentionCandidates,
        onComposerFocusChanged = port.wave2::onComposerFocusChanged,
        keyboardOwnerCurrent = {
            target.isKeyboardOwnerCurrent(homeNav.navigation, port.groups)
        },
        keyboardSubmissionAllowed = {
            target.isKeyboardSubmissionAllowed(
                chatOwnsKeyboard =
                    homeNav.chatOwnsKeyboard(
                        target.capturedAuth,
                        session,
                        latestHasPendingReview,
                    ),
                taskAccess = port.taskAccess,
                keyboardOwner = keyboardOwner,
                groups = port.groups,
            )
        },
        onRewriteAsNew =
            buildChatRewriteAsNewAction(
                target = target,
                mayRead = mayRead,
                toolsEditable = target.toolsEditable,
                groups = port.groups,
                chatContracts = port.chatContracts,
                scope = port.scope,
                onSendGroup = { s, text, finishEdit ->
                    turnCommands.sendGroup(
                        s,
                        text,
                        emptyList(),
                        consumeDraft = false,
                        finishEdit = finishEdit,
                    )
                },
                onStartRewritten = { s, text, key, rewrittenReply ->
                    turnCommands.startNative(
                        s,
                        text,
                        key,
                        attachments = emptyList(),
                        consumeDraft = false,
                        rewrittenReply = rewrittenReply,
                    )
                },
            ),
    )
}

/** Stage locally before touching the socket so process death cannot turn an uncertain steer into a new turn. */
internal fun steerPrompt(
    state: ChatState,
    session: SessionState,
    turn: LiveTurn,
    raw: String,
    cardId: String? = null,
    separateDraft: Boolean = false,
    commandInput: String? = null,
    onStaged: () -> Unit = {},
    allowSend: () -> Boolean = { true },
) {
    if (!allowSend()) {
        session.feedback.report(SessionIssue.Access, REVOKED_BOT_HISTORY_ERROR)
        return
    }
    val native = turn.native ?: return
    if (session.live !== turn || turn.finished) {
        if (cardId != null && session.queue.entries.any { it.id == cardId }) {
            session.saveComposer(session.queue.copy(paused = true))
            session.queueNotice = "原回合已结束，消息仍在待发列表"
        }
        return
    }
    if (!native.canControl ||
        native.stopping ||
        native.steering ||
        session.queue.steering != null ||
        session.feedback.pendingStop() != null
    ) {
        return
    }
    if (turn.parts.any { it.pendingQuestionOrApproval() }) return
    val connection = native.connection ?: return
    val generation = native.generation ?: return
    val sessionId = session.sessionId ?: return
    val proof = StopRecord.capture(session, turn)
    val target = proof?.verifiedExecution(session, turn, connection)
    if (proof == null || target == null) {
        session.queueNotice = "尚未确认本轮任务。请先核对记录。"
        return
    }
    val previous = session.queue
    val access = session.accessRevision
    val login = state.authGeneration
    val route = DeviceNetwork.state.value.epoch
    val index = cardId?.let { id -> previous.entries.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: return }
    if (commandInput != null &&
        (
            !separateDraft || index != null || session.input != commandInput || session.draftAttachments.isNotEmpty() || previous.hasSources
        )
    ) {
        return
    }
    val consumesInput = index == null && !separateDraft
    val item = index?.let(previous.entries::get) ?: QueuedPrompt(Api.newIdempotencyKey(), raw, separateDraft = separateDraft)
    if (item.uncertain || item.draftOnly || item.hasSources || (consumesInput && previous.hasSources)) return
    if (item.text.isBlank() || item.attachments.isNotEmpty() || (consumesInput && session.draftAttachments.isNotEmpty())) return
    val staged = SteeringPrompt(item, index)
    val remaining = if (index == null) previous else previous.remove(item.id)
    // Move only the reviewed command to the durable transfer. Recovery must never
    // drain this text into a new turn or overwrite a draft typed after staging.
    val draft =
        when {
            commandInput != null -> ""
            consumesInput -> draftWithoutQueuedText(session.input, raw)
            else -> session.input
        }
    if (!session.saveComposer(remaining.copy(steering = staged), draft)) return
    val afterRow = session.messages.maxOfOrNull { it.serverId ?: 0L }
    native.steering = true

    fun ownsStage(): Boolean =
        state.logged &&
            state.authGeneration == login &&
            state.sessions[session.key] === session &&
            session.accessRevision == access &&
            session.botProfile == target.profile &&
            session.sessionId == sessionId &&
            session.queue.steering === staged

    fun activeTarget(): Boolean =
        ownsStage() &&
            allowSend() &&
            DeviceNetwork.state.value.epoch == route &&
            turn.native === native &&
            proof.verifiedExecution(session, turn, connection) == target &&
            !native.stopping &&
            session.feedback.pendingStop() == null &&
            turn.promptParts.none(Part::pendingQuestionOrApproval)

    onStaged()
    state.appScope.launch {
        try {
            if (!activeTarget()) {
                if (ownsStage() && session.saveComposer(session.queue.copy(steering = null).holdForReview(item))) {
                    session.queueNotice = "任务或网络已变化。原文已保留。"
                }
                return@launch
            }
            val received =
                try {
                    val reply =
                        connection.call(
                            "session.steer",
                            JSONObject().put("session_id", sessionId).put("execution_generation", generation).put("text", item.text.trim()),
                        ) {
                            if (!activeTarget()) throw ApiException("任务已变化。请核对原文。", 403, maybeAccepted = false)
                        }
                    reply.steerDelivery(target, item.text.trim())
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    error.steerResult()
                }
            if (!ownsStage()) return@launch
            // The write may have landed even if this exact stream has since ended or been replaced.
            val delivery = if (activeTarget()) received else SteerDelivery.Unknown
            val result = session.queue.settleSteer(delivery, session.input, session.draftAttachments.isNotEmpty())
            if (!session.saveComposer(result.queue, result.draft)) return@launch
            state.onQueuedEntrySteerSettled?.invoke(session, item.id, item.choiceOrigin, delivery)
            when (delivery) {
                SteerDelivery.Rejected -> session.queueNotice = "插话未发出，原文已保留"
                SteerDelivery.Unknown -> session.feedback.report(SessionIssue.Interjection, "插话可能已送达，请点待核对卡片查看原文", item.id)
                SteerDelivery.Accepted -> {
                    val now = System.currentTimeMillis()
                    session.localMessageActivityAt = now
                    session.messages =
                        session.messages +
                        ChatMsg(
                            "user",
                            listOf(Part.Text(item.text), Part.Note(INTERJECT_LABEL)),
                            sentAt = now,
                            localInterjectionOf = native.admissionId.ifBlank { null },
                            interjectionAfterRow = afterRow,
                        )
                    if (session.live === turn) session.reconcileLiveInput()
                }
            }
        } finally {
            native.steering = false
        }
    }
}
