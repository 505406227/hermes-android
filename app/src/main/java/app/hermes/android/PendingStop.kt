package app.hermes.android

import androidx.compose.runtime.Immutable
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

internal fun SessionState.hasPendingStopFor(turn: LiveTurn): Boolean {
    val pending = feedback.pendingStop() ?: return false
    val record = StopRecord.read(pending.operation)
    // Fail closed if the persisted stop record is unreadable/legacy until invalidated or reviewed.
    // Otherwise match strictly via StopRecord.belongsTo so a stale record never blocks a new turn.
    return record == null || record.belongsTo(this, turn)
}

internal fun SessionState.blocksPromptResponses(turn: LiveTurn): Boolean {
    val native = turn.native ?: return false
    return native.stopping || hasPendingStopFor(turn)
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

internal enum class PendingStopAction(
    val label: String,
) {
    Check("核对"),
    Retry("重试停止"),
}

internal fun SessionState.stopAction(turn: LiveTurn): PendingStopAction? {
    val native = turn.native ?: return null
    val ref = feedback.pendingStop()?.operation?.let(StopRecord::read) ?: return null
    if (!ref.belongsTo(this, turn) || native.stopping || replacement.writing) return null
    val connection = native.connection
    return if (connection != null &&
        native.stopCheckedOn === connection &&
        ref.verifiedExecution(this, turn, connection) != null
    ) {
        PendingStopAction.Retry
    } else {
        PendingStopAction.Check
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

// ============================================================================
// 4-Tier Stop Granularity (Card A): Current Turn vs Goal/Task vs Process vs Subagent
// ============================================================================

internal enum class StopGranularityTier(
    val title: String,
    val scopeNote: String,
) {
    CURRENT_TURN(
        title = "停止本轮回复",
        scopeNote = "本机待发会暂停。关联目标和服务端队列可能暂停。",
    ),
    ENTIRE_GOAL_OR_TASK(
        title = "停止整个目标 / 循环任务",
        scopeNote = "暂停当前目标并中断本轮回复，防止自动续跑下一轮。",
    ),
    BACKGROUND_PROCESS(
        title = "终止后台进程",
        scopeNote = "只结束指定的后台命令进程，不打断主对话或其他子代理。",
    ),
    SPECIFIC_SUBAGENT(
        title = "停止指定子代理",
        scopeNote = "仅中止选中的子代理执行，主对话及其他子代理继续运行。",
    ),
}

@Immutable
internal data class ActiveStopSubagent(
    val subagentId: String,
    val label: String,
    val status: String = "running",
)

@Immutable
internal data class ActiveStopProcess(
    val processId: String,
    val commandPreview: String,
    val running: Boolean = true,
)

@Immutable
internal data class StopRpcStep(
    val method: String,
    val params: JSONObject,
)

@Immutable
internal data class GranularStopTarget(
    val id: String,
    val tier: StopGranularityTier,
    val title: String,
    val subtitle: String,
    val sessionId: String,
    val targetEntityId: String? = null,
    val requiresConfirmation: Boolean = false,
    val holdQueue: Boolean = false,
    val steps: List<StopRpcStep>,
)

/**
 * Builds the exact ordered RPC steps for each of the 4 stop tiers so users can
 * precisely stop (1) the current turn, (2) an entire active goal/task,
 * (3) one specific background process (or all processes with explicit confirmation),
 * or (4) one specific subagent without collateral interruption.
 */
internal fun buildGranularStopTargets(
    sessionId: String,
    turnRunning: Boolean,
    executionGeneration: Long? = null,
    holdQueueOnTurnStop: Boolean = true,
    activeGoal: SessionGoalSnapshot? = null,
    activeProcesses: List<ActiveStopProcess> = emptyList(),
    activeSubagents: List<ActiveStopSubagent> = emptyList(),
): List<GranularStopTarget> {
    val cleanSid = sessionId.trim()
    if (cleanSid.isEmpty()) return emptyList()
    val targets = mutableListOf<GranularStopTarget>()

    if (turnRunning) {
        val interruptParams =
            JSONObject()
                .put("session_id", cleanSid)
                .put("hold_queue", holdQueueOnTurnStop)
                .apply {
                    if (executionGeneration != null && executionGeneration >= 0L) {
                        put("execution_generation", executionGeneration)
                    }
                }
        targets +=
            GranularStopTarget(
                id = "turn:$cleanSid",
                tier = StopGranularityTier.CURRENT_TURN,
                title = StopGranularityTier.CURRENT_TURN.title,
                subtitle =
                    if (holdQueueOnTurnStop) {
                        "停止本轮回复，暂停队列。Hermes 也会暂停关联目标。"
                    } else {
                        "停止本轮回复。本机待发会暂停，服务端队列可能继续。"
                    },
                sessionId = cleanSid,
                requiresConfirmation = false,
                holdQueue = holdQueueOnTurnStop,
                steps = listOf(StopRpcStep("session.interrupt", interruptParams)),
            )
    }

    val goalObj = activeGoal?.goal
    if (goalObj != null && goalObj.status == "active") {
        val steps = mutableListOf<StopRpcStep>()
        steps += StopRpcStep("session.control", GoalChange(activeGoal, GoalAction.Pause).params(cleanSid))
        if (turnRunning) {
            val interruptParams =
                JSONObject()
                    .put("session_id", cleanSid)
                    .put("hold_queue", true)
                    .apply {
                        if (executionGeneration != null && executionGeneration >= 0L) {
                            put("execution_generation", executionGeneration)
                        }
                    }
            steps += StopRpcStep("session.interrupt", interruptParams)
        }
        targets +=
            GranularStopTarget(
                id = "goal:$cleanSid:${activeGoal.revision}",
                tier = StopGranularityTier.ENTIRE_GOAL_OR_TASK,
                title = "停止目标：${goalObj.title.take(28)}",
                subtitle = "暂停目标自动续跑${if (turnRunning) "并中止当前轮次" else ""}，进度和历史均会保留",
                sessionId = cleanSid,
                targetEntityId = activeGoal.revision,
                requiresConfirmation = true,
                holdQueue = true,
                steps = steps,
            )
    }

    val runningProcs =
        activeProcesses
            .filter { it.running && it.processId.isNotBlank() && it.processId == it.processId.trim() }
            .distinctBy { it.processId }
    for (proc in runningProcs) {
        val cleanPid = proc.processId.trim()
        targets +=
            GranularStopTarget(
                id = "proc:$cleanSid:$cleanPid",
                tier = StopGranularityTier.BACKGROUND_PROCESS,
                title = "结束进程 · ${proc.commandPreview.trim().ifBlank { cleanPid }.take(32)}",
                subtitle = "仅结束进程 $cleanPid。其他任务继续运行。",
                sessionId = cleanSid,
                targetEntityId = cleanPid,
                requiresConfirmation = false,
                steps =
                    listOf(
                        StopRpcStep(
                            "process.kill",
                            JSONObject()
                                .put("session_id", cleanSid)
                                .put("process_id", cleanPid),
                        ),
                    ),
            )
    }
    if (runningProcs.size >= 2) {
        targets +=
            GranularStopTarget(
                id = "proc-all:$cleanSid",
                tier = StopGranularityTier.BACKGROUND_PROCESS,
                title = "结束列出的后台进程（${runningProcs.size} 个）",
                subtitle = "只结束此会话中列出的进程。新进程和子代理继续运行。",
                sessionId = cleanSid,
                requiresConfirmation = true,
                steps =
                    runningProcs.map { proc ->
                        StopRpcStep(
                            "process.kill",
                            JSONObject().put("session_id", cleanSid).put("process_id", proc.processId),
                        )
                    },
            )
    }

    val runningSubagents =
        activeSubagents
            .filter {
                it.subagentId.isNotBlank() &&
                    it.subagentId == it.subagentId.trim() &&
                    subStateOf(it.status) in setOf(SubState.RUNNING, SubState.QUEUED)
            }.distinctBy { it.subagentId }
    for (sub in runningSubagents) {
        val cleanSub = sub.subagentId.trim()
        targets +=
            GranularStopTarget(
                id = "subagent:$cleanSid:$cleanSub",
                tier = StopGranularityTier.SPECIFIC_SUBAGENT,
                title = "停止子代理 · ${sub.label.trim().ifBlank { cleanSub }.take(32)}",
                subtitle = "仅中止子代理 $cleanSub。主对话继续运行。",
                sessionId = cleanSid,
                targetEntityId = cleanSub,
                requiresConfirmation = false,
                steps =
                    listOf(
                        StopRpcStep(
                            "subagent.interrupt",
                            JSONObject()
                                .put("session_id", cleanSid)
                                .put("subagent_id", cleanSub),
                        ),
                    ),
            )
    }

    return targets
}
