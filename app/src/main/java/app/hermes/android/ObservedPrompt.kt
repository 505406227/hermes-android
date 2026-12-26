package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Another client submitted the turn. Only its observed admission is known, never a local submission to retry. */
internal fun SessionState.observedPrompt(turn: LiveTurn): NativeCheckpoint? {
    val stream = turn.native ?: return null
    val checkpoint = observedNative ?: return null
    return checkpoint.takeIf {
        live === turn &&
            !turn.finished &&
            turn.createKey.isEmpty() &&
            nativePending == null &&
            !checkpoint.plainDesktop &&
            checkpoint.admissionId.isNotBlank() &&
            stream.admissionId == checkpoint.admissionId &&
            stream.epoch == checkpoint.epoch &&
            stream.connection == null &&
            writePolicy.canWrite &&
            !stale &&
            !previewUnavailable
    }
}

/** A stored receipt is evidence of progress, never permission to bind, stop, answer or submit. */
internal fun SessionState.applyObservedReceipt(
    turn: LiveTurn,
    receipt: JSONObject,
): NativeCompletion? {
    val checkpoint = observedPrompt(turn) ?: throw NativeTurnUnconfirmed()
    val stream = turn.native ?: throw NativeTurnUnconfirmed()
    val session = sessionId?.takeIf(String::isNotBlank) ?: throw NativeTurnUnconfirmed()
    val profile = botProfile ?: throw NativeTurnUnconfirmed()
    val generation = receipt.nativeInteger("execution_generation")?.takeIf { it >= 0 }
    if (receipt.opt("admission_id") != checkpoint.admissionId ||
        !NativeAttachment(session, session, JSONObject()).acceptsPromptEnvelope(receipt, profile) ||
        listOfNotNull(receipt, receipt.optJSONObject("ref")).any {
            it.has("replay_epoch") && it.opt("replay_epoch") != checkpoint.epoch
        } ||
        receipt.has("execution_generation") &&
        !receipt.isNull("execution_generation") &&
        generation == null ||
        stream.generation != null &&
        generation != stream.generation
    ) {
        throw NativeTurnUnconfirmed()
    }
    val status =
        when (receipt.opt("status")) {
            "queued" -> DetachedPhase.Queued
            "admitted", "accepted" -> DetachedPhase.Accepted
            "started", "running" -> DetachedPhase.Running
            "terminal" -> {
                if (nativeOutcome(receipt.clean("outcome")) == null ||
                    receipt.has("result") &&
                    !receipt.isNull("result") &&
                    receipt.optJSONObject("result") == null
                ) {
                    throw NativeTurnUnconfirmed()
                }
                DetachedPhase.Terminal
            }
            else -> throw NativeTurnUnconfirmed()
        }
    if (status == DetachedPhase.Terminal) {
        stream.markGap(turn)
        return stream.completeFromReceipt(turn, session, receipt)
    }
    stream.recoveryAction = NativeRecoveryAction.Reconnect
    stream.notice = if (feedback.pendingStop() == null) status.notice else "任务尚未停止。请接管会话，再核对停止请求。"
    return null
}

internal fun SessionState.reviewObservedPrompt(
    turn: LiveTurn,
    scope: CoroutineScope,
    access: TaskAccess,
    controller: SprintWorkspaceController,
    finish: (NativeCompletion) -> Unit,
    unauthorized: (Int) -> Unit,
) {
    val checkpoint = observedPrompt(turn) ?: return
    if (runJob?.isActive == true) return
    val stream = turn.native ?: return
    val location = access.locate(this) ?: return
    val session = location.sessionId?.takeIf(String::isNotBlank) ?: return
    val route = access.routeEpoch
    val history = historyEpoch

    fun current() =
        access.routeEpoch == route &&
            access.actionable(location) === this &&
            history == historyEpoch &&
            observedPrompt(turn) === checkpoint
    if (!current()) return
    val job =
        scope.launch(start = CoroutineStart.LAZY) {
            if (!current()) return@launch
            stream.recoveryAction = null
            stream.notice = "正在核对结果…"
            try {
                val receipt = controller.readStoredReceipt(location.owner.profile, session, checkpoint.admissionId, ::current)
                if (current()) applyObservedReceipt(turn, receipt)?.let(finish)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (current() && failure is ApiException && failure.httpCode == 401) unauthorized(location.owner.login)
            } finally {
                if (observedPrompt(turn) === checkpoint && stream.recoveryAction == null) {
                    stream.notice = "未能核对结果。请检查连接或接管会话。"
                    stream.recoveryAction = NativeRecoveryAction.Reconnect
                }
            }
        }
    runJob = job
    job.invokeOnCompletion { if (runJob === job) runJob = null }
    job.start()
}
