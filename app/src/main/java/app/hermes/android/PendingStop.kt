package app.hermes.android

import org.json.JSONObject

internal const val STOP_UNKNOWN = "本机待发已暂停，远端停止结果待核对。不会自动再次停止。"
internal const val STOP_SENT = "停止请求已送达，正在等原任务结束。本机待发已暂停。"
internal const val STOP_RETRY = "原任务仍在运行，本机待发已暂停。可再次请求停止。"
internal const val STOP_CHANGED = "任务或权限已变化，原来的停止请求已失效。"

internal fun SessionState.canRequestStop(turn: LiveTurn): Boolean {
    val native = turn.native ?: return false
    return live === turn &&
        !turn.finished &&
        native.held == null &&
        !native.stopping &&
        !directoryViewOnly &&
        !previewUnavailable &&
        !replacement.writing &&
        feedback.pendingStop() == null
}

/** Stored in the account-specific conversation slot. Contains no text or repeatable command.
 * Before the admission arrives only a submission id may be known. It permits a receipt
 * check, never an interrupt on whichever task happens to occupy the session. */
internal data class StopRecord(
    val profile: String,
    val sid: String,
    val epoch: String,
    val admission: String,
    val generation: Long?,
    val submission: String,
) {
    fun key(): String =
        JSONObject()
            .put("bot", profile)
            .put("sid", sid)
            .put("epoch", epoch)
            .put(
                "admission",
                admission,
            ).put("generation", generation)
            .put("submission", submission)
            .toString()

    fun belongsTo(
        s: SessionState,
        turn: LiveTurn,
    ): Boolean {
        val native = turn.native ?: return false
        return s.live === turn &&
            !turn.finished &&
            !s.previewUnavailable &&
            !s.directoryViewOnly &&
            s.botProfile == profile &&
            s.sessionId == sid &&
            (epoch.isBlank() || native.epoch == epoch) &&
            (submission.isBlank() || s.lastCreateKey == submission) &&
            (
                admission.isBlank() ||
                    native.admissionId.isBlank() ||
                    native.admissionId == admission
            ) &&
            (generation == null || native.generation == null || native.generation == generation)
    }

    fun phoneTarget(): RunningTarget? {
        if (profile.isBlank() || sid.isBlank() || epoch.isBlank() || admission.isBlank()) return null
        if (generation == null || generation < 0) return null
        return RunningTarget(profile, sid, epoch, NativeAdmission(admission, generation))
    }

    fun canRevokePhone(): Boolean =
        phoneTarget() != null ||
            profile.isNotBlank() &&
            sid.isNotBlank() &&
            epoch.isNotBlank() &&
            submission.isNotBlank() &&
            (generation == null || generation >= 0)

    fun verifiedExecution(
        s: SessionState,
        turn: LiveTurn,
        connection: NativeGatewayConnection,
    ): RunningTarget? {
        val native = turn.native ?: return null
        if (!belongsTo(s, turn) ||
            native.connection !== connection ||
            native.inputQueued ||
            native.held != null ||
            admission.isBlank() ||
            epoch.isBlank() ||
            generation == null ||
            native.admissionId != admission ||
            native.generation != generation
        ) {
            return null
        }
        return phoneTarget()?.takeIf { connection.ownsExecution(it) }
    }

    fun matchesReceipt(receipt: JSONObject): Boolean =
        receipt.matchesActionOwner(profile, sid) &&
            receipt.optJSONObject("ref")?.opt("session_id") == sid &&
            receipt.opt("admission_id") == admission &&
            admission.isNotBlank() &&
            generation != null &&
            receipt.nativeInteger("execution_generation") == generation &&
            (!receipt.has("replay_epoch") || receipt.opt("replay_epoch") == epoch) &&
            (
                submission.isBlank() ||
                    receipt.matchesExpectedSubmissionId("submission_id", submission) &&
                    receipt.matchesExpectedSubmissionId("input_id", submission)
            )

    companion object {
        fun capture(
            s: SessionState,
            turn: LiveTurn,
        ): StopRecord? {
            val stream = turn.native ?: return null
            val sid = s.sessionId?.takeIf(String::isNotBlank) ?: return null
            val bot = s.botProfile ?: return null
            val admission = stream.admissionId.ifBlank { s.nativePending?.admissionId.orEmpty() }
            if (admission.isBlank() && s.lastCreateKey.isBlank()) return null
            return StopRecord(bot, sid, stream.epoch, admission, stream.generation, s.lastCreateKey)
                .takeIf { it.belongsTo(s, turn) }
        }

        fun read(value: String): StopRecord? =
            runCatching {
                val row = JSONObject(value)
                StopRecord(
                    row.getString("bot"),
                    row.getString("sid"),
                    row.getString("epoch"),
                    row.getString("admission"),
                    row.nativeInteger("generation"),
                    row.getString("submission"),
                ).takeIf {
                    it.profile.isNotBlank() &&
                        it.sid.isNotBlank() &&
                        (it.admission.isNotBlank() || it.submission.isNotBlank())
                }
            }.getOrNull()
    }
}

internal fun SessionState.pendingPhoneStop(): StopRecord? {
    val stored = feedback.pendingStop()?.operation?.let(StopRecord::read) ?: return null
    return stored.takeIf { it.profile == botProfile && it.sid == sessionId && it.canRevokePhone() }
}

internal fun SessionState.stopAction(turn: LiveTurn): String? {
    val native = turn.native ?: return null
    val ref = feedback.pendingStop()?.operation?.let(StopRecord::read) ?: return null
    if (!ref.belongsTo(this, turn) || native.stopping || replacement.writing) return null
    val connection = native.connection
    return if (connection != null &&
        native.stopCheckedOn === connection &&
        ref.verifiedExecution(this, turn, connection) != null
    ) {
        "重试停止"
    } else {
        "核对"
    }
}

/** Reuse the actual receipt reader on reconnect. Never dispatch a write from this path. */
internal fun SessionState.reviewStop(
    turn: LiveTurn,
    connection: NativeGatewayConnection,
    receipt: JSONObject,
) {
    val native = turn.native ?: return
    val issue = feedback.pendingStop() ?: return
    if (live !== turn || native.connection !== connection || native.stopping) return
    native.stopCheckedOn = null
    val original = StopRecord.read(issue.operation)
    if (original == null ||
        !original.belongsTo(this, turn) ||
        connection.subscription?.sessionId != original.sid ||
        original.epoch.isNotBlank() &&
        connection.subscription?.replayEpoch != original.epoch
    ) {
        feedback.resolve(SessionIssue.Stop, issue.operation)
        feedback.report(SessionIssue.StopOutcome, STOP_CHANGED, issue.operation)
        return
    }
    val current = StopRecord.capture(this, turn) ?: return
    val target = current.verifiedExecution(this, turn, connection)
    if (current.matchesReceipt(receipt) &&
        target != null &&
        receipt.opt("status") in setOf("started", "running")
    ) {
        connection.stopPhoneWork(target)
        native.stopCheckedOn = connection
        feedback.report(SessionIssue.Stop, STOP_RETRY, current.key())
    } else if (receipt.opt("status") != "terminal") {
        feedback.report(SessionIssue.Stop, STOP_UNKNOWN, issue.operation)
    }
}

internal fun SessionState.endStop(turn: LiveTurn) {
    val issue = feedback.pendingStop() ?: return
    val matches = StopRecord.read(issue.operation)?.belongsTo(this, turn) == true
    feedback.resolve(SessionIssue.Stop, issue.operation)
    if (!matches) feedback.report(SessionIssue.StopOutcome, STOP_CHANGED, issue.operation)
}

internal fun SessionState.invalidateStaleStop(turn: LiveTurn) {
    val issue = feedback.pendingStop() ?: return
    if (StopRecord.read(issue.operation)?.belongsTo(this, turn) != true) endStop(turn)
}

internal fun SessionState.stillBeforeSubmission(turn: LiveTurn): Boolean =
    live === turn &&
        !turn.finished &&
        nativePending?.maybeAccepted == false &&
        nativePending?.admissionId.isNullOrBlank() &&
        turn.native?.admissionId.isNullOrBlank()
