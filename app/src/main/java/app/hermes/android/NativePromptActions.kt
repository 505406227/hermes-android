package app.hermes.android

import androidx.compose.runtime.compositionLocalOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject

internal fun Part.pendingQuestionOrApproval(): Boolean =
    when (this) {
        is Part.Clarify -> resolved == null && !promptExpired()
        is Part.Approval -> resolved == null && !promptExpired()
        else -> false
    }

internal val LocalNativeApprovalWithReason =
    compositionLocalOf<((LiveTurn, Part.Approval, String, String?) -> Unit)?> { null }

internal fun answerNativeApproval(
    scope: CoroutineScope,
    session: SessionState,
    turn: LiveTurn,
    prompt: Part.Approval,
    choice: String,
    reason: String? = null,
) {
    if (!prompt.canRespond(choice, turn.native?.connection?.contract)) return
    submitNativePrompt(scope, session, turn, prompt, prompt.requestId, { connection, sid, generation ->
        connection.respondNativeApproval(sid, generation, prompt, choice, reason)
    }) { status ->
        val result =
            when (status) {
                NativePromptStatus.Resolved -> choice
                NativePromptStatus.Expired -> "invalid"
                else -> "已处理"
            }
        turn.resolveApproval(prompt.requestId, result)
    }
}

internal fun answerNativeClarification(
    scope: CoroutineScope,
    session: SessionState,
    turn: LiveTurn,
    prompt: Part.Clarify,
    skipAll: Boolean,
) {
    val id = prompt.requestId
    val answers = prompt.answers(turn.clarifyDrafts[id].orEmpty())
    if (!skipAll && answers.isEmpty()) return
    val native = turn.native ?: return
    submitNativePrompt(
        scope,
        session,
        turn,
        prompt,
        id,
        send@{ connection, sid, generation ->
            val execution = requireNotNull(generation)

            fun current(): Boolean =
                session.live === turn &&
                    !turn.finished &&
                    !native.stopping &&
                    !prompt.promptExpired() &&
                    native.canAnswer(prompt) &&
                    native.connection === connection &&
                    native.generation == execution &&
                    connection.subscription?.sessionId == sid
            if (prompt.batch) {
                // A lock is editable. Recheck this request before the first write, even on an unbroken connection.
                val snapshot =
                    connection.call(
                        "session.events.since",
                        JSONObject().put("session_id", sid).put("replay_epoch", native.epoch).put("last_sequence", native.sequence),
                    )
                if (!current() || prompt !in turn.parts) return@send NativePromptStatus.Review
                val open =
                    connection.recoverClarifications(sid, NativeAdmission(native.admissionId, execution), snapshot)
                        ?: throw ApiException("提交结果待核实", retryable = true)
                val latest = open.singleOrNull { it.requestId == id } ?: return@send NativePromptStatus.Expired
                if (latest != prompt) {
                    turn.showClarification(latest)
                    return@send NativePromptStatus.Review
                }
                connection.bindClarificationBatch(id, sid, execution)
            }
            connection.submitNativeClarification(
                sid,
                execution,
                prompt,
                answers,
                skipAll,
                beforeLock = { check(current()) },
            ) { qid, answer ->
                if (current()) turn.lockClarification(id, qid, answer)
            }
        },
    ) { status ->
        val result =
            when {
                status == NativePromptStatus.Expired -> "问题已过期"
                status == NativePromptStatus.AlreadyResolved -> "已处理"
                skipAll -> "已跳过"
                else -> "已回答"
            }
        turn.resolveClarification(id, result)
    }
}

private fun submitNativePrompt(
    scope: CoroutineScope,
    session: SessionState,
    turn: LiveTurn,
    prompt: Part,
    id: String,
    send: suspend (NativeGatewayConnection, String, Long?) -> NativePromptStatus,
    settled: (NativePromptStatus) -> Unit,
) {
    val native = turn.native ?: return
    val connection = native.connection ?: return
    val generation = native.generation
    if (!native.canAnswer(prompt)) return
    val sid = connection.subscription?.sessionId ?: return

    fun stillAttached() =
        session.live === turn &&
            !turn.finished &&
            connection.subscription?.sessionId == sid &&
            native.connection === connection &&
            native.generation == generation

    fun canDispatch() = stillAttached() && !prompt.promptExpired() && !native.stopping && native.canAnswer(prompt)

    if (!canDispatch() ||
        session.approvalBusy != null ||
        prompt !in turn.parts ||
        !prompt.pendingQuestionOrApproval() ||
        turn.awaitingClarify[id] === connection
    ) {
        return
    }

    fun pending() = turn.parts.any { it.promptSection() == prompt.promptSection() && it.pendingQuestionOrApproval() }

    session.approvalBusy = id
    turn.promptFeedback.remove(id)
    scope.launch {
        try {
            if (!canDispatch() || prompt !in turn.parts) return@launch
            val status = send(connection, sid, generation)
            if (!stillAttached()) return@launch
            if (status in listOf(NativePromptStatus.Review, NativePromptStatus.Open, NativePromptStatus.AwaitingSettlement) &&
                !pending()
            ) {
                return@launch
            }
            when (status) {
                NativePromptStatus.Review -> turn.promptFeedback[id] = CLARIFY_REVIEW_FEEDBACK
                NativePromptStatus.Open -> turn.promptFeedback[id] = "还有问题待提交"
                NativePromptStatus.AwaitingSettlement -> {
                    turn.awaitingClarify[id] = connection
                    turn.promptFeedback[id] = "已发送，等待确认"
                }
                else -> settled(status)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            if (stillAttached() && pending()) {
                turn.promptFeedback[id] = if (prompt is Part.Clarify) "提交结果待核实" else "尚未确认，请检查连接"
            }
        } finally {
            if (session.live === turn && session.approvalBusy == id) session.approvalBusy = null
        }
    }
}
