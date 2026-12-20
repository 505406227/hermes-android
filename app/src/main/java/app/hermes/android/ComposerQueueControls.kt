package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

/** A rejected correction can still have been delivered. Only an explicit refusal can release the waiting card. */
internal fun JSONObject.steerDelivery(
    sessionId: String,
    generation: Long,
    text: String,
): SteerDelivery {
    val returned = nativeInteger("execution_generation")
    if (has("error") ||
        (has("session_id") && opt("session_id") != sessionId) ||
        (has("text") && opt("text") != text) ||
        (has("execution_generation") && returned != generation)
    ) {
        return SteerDelivery.Unknown
    }
    return when (nativeText("status")) {
        "queued" ->
            if (!hasReceiptError() &&
                returned == generation &&
                (!has("delivered") || opt("delivered") == true)
            ) {
                SteerDelivery.Accepted
            } else {
                SteerDelivery.Unknown
            }
        "rejected" -> if (opt("delivered") == false) SteerDelivery.Rejected else SteerDelivery.Unknown
        else -> SteerDelivery.Unknown
    }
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
        directoryOpening ||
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
    return QueueDispatch(this, first, directoryNeedsAttach || (!queueIdleConfirmed && !activityKnown))
}

internal fun SessionState.queueTurnId(): String? = lastCreateKey.ifBlank { live?.native?.admissionId.orEmpty() }.ifBlank { null }

internal fun SessionState.enqueuePrompt(
    text: String,
    previousTurn: LiveTurn? = live,
    attachments: List<ComposerAttachment> = draftAttachments,
    consumeDraft: Boolean = true,
    fromBubble: Boolean = false,
): Boolean {
    if ((text.isBlank() && attachments.isEmpty()) || directoryViewOnly || (consumeDraft && queue.steering?.keptDraft == true)) return false
    val entries = queue.entries.toMutableList()
    val sources = if (consumeDraft) queue.draftReferences else null
    entries += QueuedPrompt(Api.newIdempotencyKey(), text, attachments, sources, fromBubble, queue.draftReply.takeIf { consumeDraft })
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
    val remainingText = if (consumeDraft) draftWithoutQueuedText(input, text) else input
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
): ComposerQueueActions {
    fun ownsSession() = state.logged && (state.sessions[session.key] === session || state.composer === session)

    fun canSubmit(): Boolean {
        if (!ownsSession()) return false
        if (!allowSend()) {
            session.feedback.report(SessionIssue.Access, REVOKED_BOT_HISTORY_ERROR)
            return false
        }
        return true
    }

    return ComposerQueueActions(
        enqueue = { if (canSubmit()) session.enqueuePrompt(it) },
        steerInput = { text, turn -> if (canSubmit()) steerPrompt(state, session, turn, text, allowSend = allowSend) },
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
        move = { id, target -> if (ownsSession()) session.moveQueuedPrompt(id, target) },
        edit = { id, text -> if (ownsSession()) session.saveComposer(session.queue.edit(id, text)) },
        remove = { if (ownsSession()) session.saveComposer(session.queue.remove(it)) },
        toComposer = { if (ownsSession()) session.returnPrompt(it) },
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
                steerPrompt(state, session, turn, item.text, id, allowSend = allowSend)
            }
        },
        dragging = { if (ownsSession()) session.holdQueue(it) },
        reviewed = { if (ownsSession()) session.saveComposer(session.queue.reviewed(it)) },
    )
}

/** Stage locally before touching the socket so process death cannot turn an uncertain steer into a new turn. */
internal fun steerPrompt(
    state: ChatState,
    session: SessionState,
    turn: LiveTurn,
    raw: String,
    cardId: String? = null,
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
    val previous = session.queue
    val access = session.accessRevision
    val index = cardId?.let { id -> previous.entries.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: return }
    val item = index?.let(previous.entries::get) ?: QueuedPrompt(Api.newIdempotencyKey(), raw)
    if (item.uncertain || item.draftOnly || item.hasSources || (cardId == null && previous.hasSources)) return
    if (item.text.isBlank() || item.attachments.isNotEmpty() || (cardId == null && session.draftAttachments.isNotEmpty())) return
    val staged = SteeringPrompt(item, index)
    val remaining = if (index == null) previous else previous.remove(item.id)
    val draft = if (index == null) draftWithoutQueuedText(session.input, raw) else session.input
    if (!session.saveComposer(remaining.copy(steering = staged), draft)) return
    val afterRow = session.messages.maxOfOrNull { it.serverId ?: 0L }
    native.steering = true
    state.appScope.launch {
        try {
            if (!allowSend() || session.accessRevision != access || session.live !== turn || turn.finished) {
                if (session.queue.steering
                        ?.prompt
                        ?.id == item.id
                ) {
                    session.saveComposer(session.queue.copy(steering = null).holdForReview(item))
                }
                return@launch
            }
            val delivery =
                try {
                    val reply =
                        connection.call(
                            "session.steer",
                            JSONObject().put("session_id", sessionId).put("execution_generation", generation).put("text", item.text.trim()),
                        )
                    reply.steerDelivery(sessionId, generation, item.text.trim())
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    error.steerResult()
                }
            if (state.sessions[session.key] !== session ||
                session.accessRevision != access ||
                session.queue.steering
                    ?.prompt
                    ?.id != item.id
            ) {
                return@launch
            }
            val result = session.queue.settleSteer(delivery, session.input, session.draftAttachments.isNotEmpty())
            val interrupted =
                session.queue.steering?.originalIndex != null &&
                    delivery == SteerDelivery.Rejected &&
                    (turn.finished || session.live !== turn)
            val next = if (interrupted) result.queue.copy(paused = true) else result.queue
            if (!session.saveComposer(next, result.draft)) return@launch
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
