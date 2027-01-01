package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import org.json.JSONObject

/** A detached reader can only inspect the saved submission. It has no handle that can resume,
 * write, acknowledge notifications, dispatch an approval, or send the next item in a queue. */
internal data class DetachedPrompt(
    val profile: String,
    val session: String,
    val submission: String,
    val checkpoint: NativeCheckpoint,
) {
    private val source =
        NativeAttachment(
            session,
            session,
            JSONObject().apply {
                if (checkpoint.epoch.isNotBlank()) put("replay_epoch", checkpoint.epoch)
            },
        )

    fun replayParams(): JSONObject {
        if (submission.isBlank() ||
            !checkpoint.hasSubmissionRisk ||
            checkpoint.plainDesktop ||
            checkpoint.firstSequence < 0L ||
            !checkpoint.epoch.matches(Regex("[a-f0-9]{32}"))
        ) {
            throw NativeTurnUnconfirmed()
        }
        return JSONObject()
            .put("session_id", session)
            .put("replay_epoch", checkpoint.epoch)
            .put("last_sequence", checkpoint.firstSequence)
    }

    /** A profile_id can be an opaque home path. Compare explicit echoes only within this read.
     * Keep it out of the saved checkpoint and never infer a Bot name from the path. */
    private class ReplayOwner {
        private var profileId: String? = null

        // The envelope checks already validate each field and agreement with its own ref.
        fun agreesWith(row: JSONObject): Boolean {
            val id =
                row.opt("profile_id") as? String
                    ?: row.optJSONObject("ref")?.opt("profile_id") as? String
                    ?: return true
            // Canonical names have already been checked against the Bot. Compare paths only to paths.
            if (nativeProfileName.matches(id)) return true
            if (profileId == null) profileId = id
            return profileId == id
        }
    }

    fun findAdmission(page: JSONObject): String? = findAdmission(page, ReplayOwner())

    /** Never associate by time, question text, display title or the currently active admission. */
    private fun findAdmission(
        page: JSONObject,
        owner: ReplayOwner,
    ): String? {
        fun validSource(row: JSONObject): Boolean =
            row.matchesCommandSource(profile, session, checkpoint.epoch) && row.actionSignalsAgree() && owner.agreesWith(row)

        if (submission.isBlank() ||
            !checkpoint.hasSubmissionRisk ||
            checkpoint.plainDesktop ||
            page.requireReplayIdentity(profile, session) != checkpoint.epoch ||
            !validSource(page) ||
            page.optBoolean("snapshot_required") ||
            page.optBoolean("truncated")
        ) {
            return null
        }
        val events = page.optJSONArray("events") ?: return null
        var found: String? = null
        for (index in 0 until events.length()) {
            val raw = events.optJSONObject(index) ?: return null
            val event = NativeEvent.read(raw)
            if (event.sessionId != session ||
                event.epoch != checkpoint.epoch ||
                event.seq <= checkpoint.firstSequence ||
                event.type != "session.info"
            ) {
                continue
            }
            if (raw.nativeInteger("seq") != event.seq || !validSource(raw) || !validSource(event.payload)) return null
            val pending = event.payload.optJSONArray("pending") ?: continue
            var matched = false
            for (slot in 0 until pending.length()) {
                val row = pending.optJSONObject(slot) ?: continue
                if (row.opt("input_id") != submission && row.opt("submission_id") != submission) continue
                if (matched || !source.acceptsPromptEnvelope(row, profile, submission) || !owner.agreesWith(row)) return null
                matched = true
                val next = (row.opt("admission_id") as? String)?.takeIf(String::isNotBlank) ?: return null
                if (found != null && found != next) return null
                found = next
            }
        }
        return found
    }

    suspend fun inspect(
        events: suspend (JSONObject) -> JSONObject,
        receipt: suspend (String) -> JSONObject,
    ): DetachedReceipt {
        if (!checkpoint.hasSubmissionRisk || checkpoint.plainDesktop || submission.isBlank() || session.isBlank()) {
            throw NativeTurnUnconfirmed()
        }
        val owner = ReplayOwner()
        val admission =
            checkpoint.admissionId.ifBlank {
                findAdmission(events(replayParams()), owner) ?: throw NativeTurnUnconfirmed()
            }
        val row = receipt(admission)
        if (row.opt("admission_id") != admission || !source.acceptsPromptEnvelope(row, profile, submission) || !owner.agreesWith(row)) {
            throw NativeTurnUnconfirmed()
        }
        val generation = row.nativeInteger("execution_generation")?.takeIf { it >= 0L }
        if (row.has("execution_generation") && !row.isNull("execution_generation") && generation == null) {
            throw NativeTurnUnconfirmed()
        }
        val status = parsePromptReceiptPhase(row) ?: throw NativeTurnUnconfirmed()
        return DetachedReceipt(this, admission, generation, status, row)
    }
}

internal enum class DetachedPhase(
    val notice: String,
) {
    Queued("消息已排队。可核对进度。"),
    Accepted("Hermes 已接收。可核对进度。"),
    Running("任务正在执行。接管会话可查看过程和处理请求。"),
    Unknown("Hermes 已接收，暂时无法确认执行结果。可核对进度或接管会话。"),
    Terminal("任务已结束。"),
}

internal fun parsePromptReceiptPhase(row: JSONObject): DetachedPhase? =
    when (row.opt("status")) {
        "queued" -> DetachedPhase.Queued
        "admitted", "accepted" -> DetachedPhase.Accepted
        "started", "running" -> DetachedPhase.Running
        "unknown" ->
            if ((row.has("outcome") && !row.isNull("outcome")) ||
                (row.has("result") && !row.isNull("result"))
            ) {
                null
            } else {
                DetachedPhase.Unknown
            }
        "terminal" ->
            if (nativeOutcome(row.clean("outcome")) == null ||
                row.has("result") &&
                !row.isNull("result") &&
                row.optJSONObject("result") == null
            ) {
                null
            } else {
                DetachedPhase.Terminal
            }
        else -> null
    }

internal data class DetachedReceipt(
    val origin: DetachedPrompt,
    val admission: String,
    val generation: Long?,
    val phase: DetachedPhase,
    private val row: JSONObject,
) {
    fun applyTo(
        turn: LiveTurn,
        stream: NativeTurnStream,
    ): NativeCompletion? {
        if (turn.native !== stream ||
            turn.finished ||
            turn.createKey != origin.submission ||
            origin.checkpoint.admissionId.isBlank() &&
            stream.epoch != origin.checkpoint.epoch ||
            stream.connection != null ||
            stream.admissionId.isNotBlank() &&
            stream.admissionId != admission ||
            stream.generation != null &&
            row.has("execution_generation") &&
            stream.generation != generation
        ) {
            throw NativeTurnUnconfirmed()
        }
        stream.bind(admission, generation, phase == DetachedPhase.Queued)
        stream.ordinaryPhonePreview = null
        if (phase != DetachedPhase.Terminal) {
            stream.notice = phase.notice
            stream.recoveryAction = NativeRecoveryAction.Reconnect
            return null
        }
        stream.markGap(turn)
        return stream.completeFromReceipt(turn, origin.session, row)
    }
}

/** Keep the interrupted task visible. A read cannot authorize continuing queued work. */
internal fun SessionState.reviewDetachedPrompt(
    turn: LiveTurn,
    scope: CoroutineScope,
    access: TaskAccess,
    controller: SprintWorkspaceController,
    manual: Boolean,
    persist: () -> Boolean,
    finish: (NativeCompletion) -> Unit,
    unauthorized: (Int) -> Unit,
    coordinator: TurnExecutionCoordinator? = null,
): Boolean {
    val stream = turn.native ?: return false
    val checkpoint = nativePending ?: return false
    if (turn.finished ||
        live !== turn ||
        (coordinator?.hasActiveOwner(this) ?: (runJob?.isCompleted == false)) ||
        stream.connection != null ||
        !checkpoint.hasSubmissionRisk ||
        checkpoint.plainDesktop
    ) {
        return false
    }
    pausePendingQueue("待发消息已暂停。核对本轮后可继续。")
    val pending = if (checkpoint.admissionId.isBlank()) "还不能确认消息是否送达。" else "已受理，结果待核对。"
    stream.notice = pending
    stream.recoveryAction = NativeRecoveryAction.Reconnect
    val location = access.locate(this) ?: return false
    val sid = location.sessionId?.takeIf(String::isNotBlank) ?: return false
    val route = access.routeEpoch
    val submission = location.submission
    if (submission.isBlank() || submission != turn.createKey || stream.admissionId != checkpoint.admissionId) return false
    val saved = DetachedPrompt(location.owner.profile, sid, submission, checkpoint)

    fun current() =
        access.routeEpoch == route &&
            access.actionable(location) === this &&
            !turn.finished &&
            nativePending === checkpoint &&
            stream.connection == null

    if (!current()) return false
    val job =
        scope.launch(start = CoroutineStart.LAZY) {
            if (!current()) return@launch
            stream.recoveryAction = null
            stream.notice = "正在核对结果…"
            try {
                val reply = controller.inspectDetachedPrompt(saved, manual, ::current)
                if (!current()) return@launch
                val completion = reply.applyTo(turn, stream)
                val confirmed =
                    checkpoint.copy(
                        admissionId = reply.admission,
                        maybeAccepted = true,
                        inputQueued = stream.inputQueued,
                    )
                nativePending = confirmed
                firstPhoneInput = firstPhoneInput?.afterCheckpoint(submission, confirmed)
                if (completion != null) {
                    finish(completion)
                } else if (!persist()) {
                    feedback.report(SessionIssue.DraftStore, "未能保存核对结果。请检查手机存储。", "send")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!current()) return@launch
                if (failure is ApiException && failure.httpCode == 401) {
                    unauthorized(location.owner.login)
                } else {
                    stream.notice = pending + "请检查连接或查看原会话。"
                    stream.recoveryAction = NativeRecoveryAction.Reconnect
                }
            } finally {
                if (live === turn &&
                    !turn.finished &&
                    stream.connection == null &&
                    nativePending === checkpoint &&
                    stream.recoveryAction == null
                ) {
                    stream.notice = pending
                    stream.recoveryAction = NativeRecoveryAction.Reconnect
                }
            }
        }
    if (coordinator != null) {
        if (coordinator.attachJob(this, ExecutionKind.DETACHED_REVIEW, job, turn = turn) == null) {
            job.cancel()
            return false
        }
    } else {
        runJob = job
        job.invokeOnCompletion { if (runJob === job) runJob = null }
    }
    return job.start()
}
