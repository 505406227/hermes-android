package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

internal class WorkflowState {
    var revision by mutableStateOf(0)
    var writing by mutableStateOf(false)
    var openGoal by mutableStateOf(false)

    fun reset() {
        writing = false
        openGoal = false
        revision++
    }
}

internal fun SessionActionOwner.workflowRaw() = prefs.getString(key("workflow"), null)

internal fun SessionActionOwner.goalContinuationRaw(): String? =
    try {
        prefs.getString(key("goal-next"), null)
    } catch (_: ClassCastException) {
        null
    }

internal fun SessionActionOwner.hasGoalContinuationRecord(): Boolean = prefs.contains(key("goal-next"))

internal fun SessionActionOwner.saveGoalContinuationIfCurrent(
    expectedRaw: String?,
    expectedPresent: Boolean = expectedRaw != null,
    value: String?,
): Boolean {
    val nextKey = key("goal-next")
    val changes = PreferenceChanges()
    changes.stage(prefs, mapOf(nextKey to value)) {
        session.workflow.revision++
    }
    return changes.saveIfCurrent(prefs) {
        retainsAccess() &&
            prefs.contains(nextKey) == expectedPresent &&
            goalContinuationRaw() == expectedRaw
    }
}

internal fun SessionActionOwner.saveWorkflow(
    expected: String?,
    value: WorkflowReview?,
    next: GoalContinuation? = null,
): Boolean {
    if (!retainsAccess() ||
        workflowRaw() != expected ||
        next != null &&
        prefs.contains(key("goal-next"))
    ) {
        return false
    }
    val editor = prefs.edit().putString(key("workflow"), value?.encode())
    if (next != null) editor.putString(key("goal-next"), next.encode())
    if (!editor.commit()) return false
    session.workflow.revision++
    return true
}

private fun SessionState.idleForWorkflow() =
    live == null &&
        nativePending == null &&
        !preparingPhonePrompt &&
        !queue.paused &&
        queue.entries.isEmpty() &&
        queue.steering == null &&
        !replacement.writing &&
        sideImageDispatch == null

private suspend fun SessionActionOwner.goalSnapshot(
    connection: NativeGatewayConnection,
    epoch: String,
): SessionGoalSnapshot? =
    connection
        .call(
            "session.control.read",
            JSONObject().put("session_id", id),
            ::verify,
        ).checkedGoal(profile, id, epoch)

internal fun NativeComposerActions.executeShortcut(request: WorkflowReview) {
    val ui = session.workflow
    if (ui.writing || !owner.allowed()) return

    fun blocked(): String? =
        when {
            !request.sameEditor(session) || !session.idleForWorkflow() -> "任务或原稿已变化，快捷指令未发送"
            owner.workflowRaw() != null -> "请先核对上次指令"
            request.resume && owner.prefs.contains(owner.key("goal-next")) -> "请先到当前目标核对上次继续提示"
            else -> request.unavailable()
        }
    blocked()?.let {
        session.queueNotice = it
        return
    }
    ui.writing = true
    state.appScope.launch {
        var writing: WorkflowReview? = null
        var accepted = false
        try {
            val ok =
                owner.attached(write = true) { connection, attached ->
                    val epoch = attached.snapshot.nativeText("replay_epoch")
                    if (epoch.isBlank() || blocked() != null) return@attached false
                    val marker = request.copy(epoch = epoch, attempted = true)

                    fun clear() = owner.saveWorkflow(marker.encode(), null)
                    val result =
                        controller.sessionControl.dispatchSafeWorkflowCommand(
                            connection,
                            owner.profile,
                            owner.id,
                            request.name,
                            request.argument,
                            connectionGeneration = connection.connectionGeneration,
                            beforeSend = {
                                owner.verify()
                                if (blocked() != null ||
                                    connection.subscription != NativeGatewaySubscription(owner.id, epoch) ||
                                    !owner.saveWorkflow(null, marker)
                                ) {
                                    throw NativeAttachmentInvalid("无法记录本次指令，原稿已保留")
                                }
                                writing = marker
                            },
                        )
                    if (!owner.retainsAccess()) return@attached false
                    when (result) {
                        SafeWorkflowDispatchResult.Unconfirmed -> {
                            // Keep the durable attempted marker. The command may already have changed the goal or memory.
                            if (owner.allowed()) session.queueNotice = "指令结果未确认，原稿已保留，请先核对原会话"
                        }
                        is SafeWorkflowDispatchResult.SendTurn -> {
                            accepted = true
                            // Store the generated content before a fallible read. An unverified resume
                            // can be copied, but can never fall through to an ordinary message.
                            val retained = marker.generated(result, null)
                            if (!owner.saveWorkflow(marker.encode(), retained)) return@attached false
                            if (request.name == "goal" && owner.allowed()) {
                                val goal = owner.goalSnapshot(connection, epoch)
                                val next = marker.continuation(result, goal)
                                if (next != null && owner.saveWorkflow(retained.encode(), null, next)) {
                                    ui.openGoal = owner.allowed()
                                } else {
                                    owner.saveWorkflow(
                                        retained.encode(),
                                        marker.generated(result, goal),
                                    )
                                }
                            }
                            if (owner.allowed() &&
                                request.sameEditor(session)
                            ) {
                                session.saveComposer(session.queue, "")
                            }
                        }
                        is SafeWorkflowDispatchResult.OutputNotice -> {
                            accepted = true
                            clear()
                            if (owner.allowed()) {
                                session.queueNotice =
                                    result.text.ifBlank { "指令已处理，请核对会话" }
                            }
                        }
                        is SafeWorkflowDispatchResult.Rejected -> {
                            clear()
                            if (owner.allowed()) session.queueNotice = result.reason
                        }
                        SafeWorkflowDispatchResult.Unavailable -> {
                            clear()
                            if (owner.allowed()) session.queueNotice = "当前服务不支持这条指令，原稿已保留"
                        }
                    }
                    true
                }
            if (ok != true && owner.allowed()) session.queueNotice = "无法核实这次指令，请先检查原会话"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (!accepted && error.definitelyDeclined(NativeWrite.Workflow)) {
                writing?.let { owner.saveWorkflow(it.encode(), null) }
            }
            if (owner.retainsAccess()) {
                session.queueNotice =
                    owner.errorMessage(error, writing != null)
            }
        } finally {
            if (owner.retainsAccess()) ui.writing = false
        }
    }
}

internal fun NativeComposerActions.confirmGenerated(
    review: WorkflowReview,
    start: suspend (WorkflowReview) -> Boolean,
) {
    val ui = session.workflow
    if (ui.writing || review.copyOnly || review.attempted || !owner.allowed()) return
    ui.writing = true
    state.appScope.launch {
        try {
            val submitted =
                owner.attached { connection, attached ->
                    val epoch = attached.snapshot.nativeText("replay_epoch")
                    val goal =
                        if (review.name == "goal") {
                            owner.goalSnapshot(connection, epoch)
                        } else {
                            null
                        }
                    owner.verify()
                    if (!review.acceptsGenerated(epoch, goal) ||
                        !session.idleForWorkflow() ||
                        attached.queueHeld ||
                        attached.snapshot.opt("running") == true ||
                        attached.snapshot.optJSONArray("pending")?.length() != 0
                    ) {
                        return@attached false
                    }
                    val locked = review.copy(attempted = true)
                    if (!owner.saveWorkflow(review.encode(), locked)) return@attached false
                    val started = start(review)
                    owner.saveWorkflow(locked.encode(), if (started) null else review)
                    started
                }
            if (submitted != true && owner.allowed()) session.queueNotice = "原任务、会话或权限已变化，未能启动提示"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (owner.retainsAccess()) session.queueNotice = owner.errorMessage(error, false)
        } finally {
            if (owner.retainsAccess()) ui.writing = false
        }
    }
}
