package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

private sealed interface GoalDiscardTarget {
    data class Draft(
        val key: String,
    ) : GoalDiscardTarget

    data class Continuation(
        val owner: SessionActionOwner,
        val key: String,
        val raw: String?,
        val present: Boolean,
    ) : GoalDiscardTarget
}

@Composable
internal fun PendingGoalContinuationHost(
    owner: SessionActionOwner,
    features: HermesFeatures,
    onStarted: () -> Unit,
    showBanner: Boolean = true,
) {
    val ui = owner.session.workflow
    val hasGoalNext = remember(owner, ui.revision) { owner.hasGoalContinuationRecord() }
    val goalNextRaw = remember(owner, ui.revision) { owner.goalContinuationRaw() }
    val goalNext = remember(goalNextRaw) { GoalContinuation.decode(goalNextRaw) }
    if (ui.openGoal && owner.allowed()) {
        GoalControlDialog(owner, features, onStarted) {
            ui.openGoal = false
        }
    }
    if (!showBanner || !hasGoalNext || ui.writing || !owner.allowed()) return
    val scheme = MaterialTheme.colorScheme
    val label =
        when {
            goalNext == null -> "上次继续提示记录不完整，请核对当前目标"
            goalNext.attempted ->
                goalNext.receipt?.takeIf { it.session == owner.id }?.label
                    ?: "继续提示结果未确认，不会自动重发"
            else -> "目标已恢复，有待核对的继续提示，尚未发送"
        }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(bottom = 6.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(scheme.surfaceContainerLow, RoundedCornerShape(14.dp))
                .padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = scheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        HermesButton(
            text = "核对提示",
            style = HermesButtonStyle.Text,
            onClick = { if (owner.allowed()) ui.openGoal = true },
            modifier = Modifier.testTag("goal-continuation-review"),
        )
    }
}

@Composable
internal fun GoalControlDialog(
    owner: SessionActionOwner,
    features: HermesFeatures,
    onStarted: () -> Unit,
    dismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val available by rememberUpdatedState(features)
    val onTurn by rememberUpdatedState(onStarted)
    val draftKey = owner.key("goal-edit")
    val nextKey = owner.key("goal-next")
    var draft by remember(owner) {
        mutableStateOf(GoalDraft.decode(owner.prefs.getString(draftKey, null)))
    }
    var nextRaw by remember(owner) { mutableStateOf(owner.goalContinuationRaw()) }
    var nextPresent by remember(owner) { mutableStateOf(owner.hasGoalContinuationRecord()) }
    val next = remember(nextRaw) { GoalContinuation.decode(nextRaw) }

    fun currentNext(): GoalContinuation? = GoalContinuation.decode(nextRaw)

    var view by remember(owner) { mutableStateOf<SessionGoalSnapshot?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var openRequired by remember(owner) { mutableStateOf(false) }
    var confirmedRoute by remember(owner) { mutableStateOf(owner.controlRoute) }
    var confirm by remember { mutableStateOf<GoalChange?>(null) }
    var confirmNext by remember { mutableStateOf<GoalContinuation?>(null) }
    var discard by remember { mutableStateOf<GoalDiscardTarget?>(null) }

    fun save(value: GoalDraft?) {
        owner.prefs
            .edit()
            .putString(draftKey, value?.encode())
            .apply()
        draft = value
    }

    fun saveNext(
        value: GoalContinuation?,
        expectedRaw: String? = nextRaw,
        expectedPresent: Boolean = nextPresent,
    ): Boolean {
        val encoded = value?.encode()
        val ok =
            owner.saveGoalContinuationIfCurrent(
                expectedRaw = expectedRaw,
                expectedPresent = expectedPresent,
                value = encoded,
            )
        if (ok) {
            nextRaw = encoded
            nextPresent = value != null
        } else {
            val reloadedRaw = owner.goalContinuationRaw()
            val reloadedPresent = owner.hasGoalContinuationRecord()
            if (reloadedRaw != nextRaw || reloadedPresent != nextPresent) {
                nextRaw = reloadedRaw
                nextPresent = reloadedPresent
                owner.session.workflow.revision++
            }
        }
        return ok
    }

    fun idle() =
        owner.session.run {
            live == null &&
                nativePending == null &&
                !preparingPhonePrompt &&
                queue.entries.isEmpty() &&
                queue.steering == null
        }

    fun request(
        change: GoalChange? = null,
        kickoff: GoalContinuation? = null,
        manual: Boolean = true,
        openSession: Boolean = false,
    ) {
        if (busy || !owner.allowed()) return
        val route = owner.controlRoute
        if ((change != null || kickoff != null) && route != confirmedRoute) {
            notice = "网络已变化，请刷新后再确认。"
            return
        }

        fun verifyTarget() {
            owner.verify()
            if (route != owner.controlRoute) throw NativeTurnUnconfirmed()
        }
        busy = true
        notice = null
        scope.launch {
            var submitted = false
            var prepared: GoalContinuation? = null
            var replied = false

            suspend fun read(
                connection: NativeGatewayConnection,
                attached: NativeAttachment,
            ): SessionGoalSnapshot? {
                val reply =
                    connection.call(
                        "session.control.read",
                        JSONObject().put("session_id", owner.id),
                        ::verifyTarget,
                    )
                verifyTarget()
                return reply.checkedGoal(owner.profile, owner.id, attached.snapshot.nativeText("replay_epoch")).also {
                    view = it
                }
            }
            try {
                verifyTarget()
                if (change == null && kickoff == null && !openSession) {
                    // Reading a goal or a previous continuation must not resume work or clear notifications.
                    val storedRaw = owner.goalContinuationRaw()
                    val storedPresent = owner.hasGoalContinuationRecord()
                    val stored = GoalContinuation.decode(storedRaw)
                    if (storedRaw != nextRaw || storedPresent != nextPresent) {
                        nextRaw = storedRaw
                        nextPresent = storedPresent
                        owner.session.workflow.revision++
                    }
                    val receipt = stored?.receipt
                    if (receipt != null && receipt.session == owner.id && !receipt.status.terminal) {
                        val updated =
                            try {
                                owner.readContinuation(receipt, manual)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                if (failure is ApiException && failure.httpCode == 401) throw failure
                                notice = "尚未核对继续提示。请稍后刷新。"
                                receipt
                            }
                        verifyTarget()
                        if (updated != receipt && !saveNext(stored.copy(receipt = updated))) notice = "回执未保存。请刷新核对。"
                    }
                    val result = owner.readGoal(manual)
                    verifyTarget()
                    view = result
                    openRequired = false
                    if (result == null) notice = "当前服务未提供完整目标状态。"
                    return@launch
                }
                val ok =
                    owner.attached(write = change != null || kickoff != null) {
                        connection,
                        attached,
                        ->
                        verifyTarget()
                        openRequired = false
                        if (change == null && kickoff == null) {
                            val storedRaw = owner.goalContinuationRaw()
                            val storedPresent = owner.hasGoalContinuationRecord()
                            val stored = GoalContinuation.decode(storedRaw)
                            if (storedRaw != nextRaw || storedPresent != nextPresent) {
                                nextRaw = storedRaw
                                nextPresent = storedPresent
                                owner.session.workflow.revision++
                            }
                            val receipt = stored?.receipt
                            if (receipt != null &&
                                receipt.session == owner.id &&
                                !receipt.status.terminal
                            ) {
                                val updated = receipt.refresh(connection, attached, ::verifyTarget)
                                if (updated != receipt) saveNext(stored.copy(receipt = updated))
                            }
                        }
                        val current = read(connection, attached) ?: return@attached false
                        if (kickoff != null) {
                            if (kickoff != currentNext() ||
                                kickoff.attempted ||
                                !available.goalEdit ||
                                !current.accepts(kickoff)
                            ) {
                                notice = "目标或服务能力已变化，未发送提示"
                                return@attached true
                            }
                            if (!idle() ||
                                attached.queueHeld ||
                                attached.snapshot.opt("running") == true ||
                                attached.snapshot.optJSONArray("pending")?.length() != 0
                            ) {
                                notice = "本会话还有未处理的任务，请等结束后再核对"
                                return@attached true
                            }
                            val receipt =
                                PromptActionReceipt.start(attached, kickoff.id) ?: return@attached false
                            val locked = kickoff.copy(attempted = true, receipt = receipt)
                            val reply =
                                connection.startGoalContinuation(
                                    owner.id,
                                    current,
                                    kickoff,
                                    prepare = {
                                        verifyTarget()
                                        if (!idle() ||
                                            !available.goalEdit ||
                                            currentNext() != kickoff
                                        ) {
                                            throw ApiException("目标已变化", 403)
                                        }
                                        if (!saveNext(locked)) throw NativeAttachmentInvalid("未能保存发送记录")
                                        prepared = locked
                                    },
                                ) {
                                    verifyTarget()
                                    if (!idle() || !available.goalEdit) throw ApiException("目标已变化", 403)
                                    submitted = true
                                }
                            replied = true
                            verifyTarget()
                            val updated = receipt.withReceipt(owner.profile, attached, reply)
                            if (!saveNext(locked.copy(receipt = updated))) notice = "回执暂未保存，请重新核对"
                            return@attached true
                        }
                        if (change == null) return@attached true
                        if (change.action == GoalAction.Resume && owner.prefs.contains(nextKey)) {
                            notice = "请先核对并清除上次继续提示，未恢复目标"
                            return@attached true
                        }
                        if (!current.accepts(change, available) ||
                            change.action == GoalAction.Edit &&
                            draft?.text != change.text
                        ) {
                            notice = "目标已有变化，已刷新。没有提交修改"
                            return@attached true
                        }
                        val reply =
                            connection.call("session.control", change.params(owner.id)) {
                                verifyTarget()
                                if (!current.accepts(change, available)) throw ApiException("服务状态已变化", 403)
                                submitted = true
                            }
                        replied = true
                        verifyTarget()
                        val after = reply.checkedGoal(owner.profile, owner.id, current.epoch)
                        view = after
                        if (after == null || !change.acknowledged(after)) {
                            notice = "服务未确认变更，请刷新核对"
                            return@attached true
                        }
                        when (change.action) {
                            GoalAction.Edit -> {
                                save(null)
                                notice = "目标已修改，未启动新任务"
                            }
                            GoalAction.Pause -> notice = "目标已暂停"
                            GoalAction.Resume -> {
                                val generated = GoalContinuation.from(reply, after)
                                notice =
                                    when {
                                        generated == null -> "目标已恢复，未另行提交消息"
                                        saveNext(generated) -> "目标已恢复。请核对下方继续提示，尚未发送"
                                        else -> "目标已恢复，未能保存继续提示，尚未发送"
                                    }
                            }
                        }
                        true
                    }
                if (ok != true) notice = "当前服务未提供完整目标状态"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (submitted &&
                    !replied &&
                    error.definitelyDeclined(
                        if (kickoff !=
                            null
                        ) {
                            NativeWrite.GoalPrompt
                        } else {
                            NativeWrite.Goal
                        },
                    )
                ) {
                    submitted = false
                }
                if (!submitted &&
                    !openSession &&
                    error is NativeGatewayRpcException &&
                    (error.code == 4001 || error.reason == "not_found") &&
                    owner.allowed()
                ) {
                    view = null
                    openRequired = true
                    notice = "请打开原会话查看目标。可能恢复等待中的任务并清除该会话的通知。"
                } else {
                    notice = owner.errorMessage(error, submitted)
                }
                if (submitted && change != null && owner.allowed() && route == owner.controlRoute) {
                    // Refresh even on a concurrent edit. Never issue the original write a second time.
                    try {
                        val current = owner.readGoal(manual = false)
                        verifyTarget()
                        view = current
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        view = null
                    }
                }
            } finally {
                if (prepared != null &&
                    !submitted &&
                    kickoff != null &&
                    owner.retainsAccess() &&
                    currentNext() == prepared
                ) {
                    saveNext(kickoff)
                }
                busy = false
                if (kickoff != null &&
                    submitted &&
                    replied &&
                    owner.allowed() &&
                    owner.controlRoute == route &&
                    currentNext()?.takeIf { it.id == kickoff.id }?.receipt?.status == ActionStatus.Started
                ) {
                    onTurn()
                }
            }
        }
    }

    LaunchedEffect(owner) { request(manual = false) }
    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text("当前目标") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (busy) Text("正在核对…")
                notice?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
                if (openRequired) {
                    TextButton(enabled = !busy, onClick = { request(openSession = true) }) { Text("打开原会话查看目标") }
                }
                val current = view
                val goal = current?.goal
                if (current != null) {
                    GoalReadout(current)
                    if (goal != null &&
                        current.revision.isNotBlank() &&
                        goal.status in setOf("active", "paused")
                    ) {
                        FlowRow {
                            val action =
                                if (goal.status == "active") GoalAction.Pause else GoalAction.Resume
                            TextButton(enabled = !busy, onClick = {
                                confirmedRoute = owner.controlRoute
                                confirm = GoalChange(current, action)
                            }) { Text(action.label) }
                            TextButton(
                                enabled = available.goalEdit && !busy && draft == null,
                                onClick = { save(GoalDraft(goal.title, goal.title)) },
                            ) {
                                Text("修改目标")
                            }
                        }
                        if (!available.goalEdit) Text("${available.unavailable}，暂不能编辑目标")
                    }
                }
                draft?.let { edit ->
                    HorizontalDivider()
                    val same = goal?.title == edit.original
                    if (!same) Text("原标题与当前目标不一致，草稿保留供复制")
                    OutlinedTextField(
                        value = edit.text,
                        onValueChange = { save(edit.copy(text = it)) },
                        label = { Text("目标草稿") },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        readOnly = !same || !available.goalEdit,
                    )
                    FlowRow {
                        val action = current?.let { GoalChange(it, GoalAction.Edit, edit.text) }
                        TextButton(
                            enabled =
                                !busy &&
                                    same &&
                                    action != null &&
                                    current.accepts(action, available),
                            onClick = {
                                confirmedRoute = owner.controlRoute
                                confirm = action
                            },
                        ) { Text("核对修改") }
                        TextButton(enabled = !busy, onClick = {
                            discard = GoalDiscardTarget.Draft(draftKey)
                        }) { Text("放弃草稿") }
                    }
                }
                val prompt = next
                if (prompt != null) {
                    HorizontalDivider()
                    Text("继续提示", style = MaterialTheme.typography.titleSmall)
                    val reason =
                        when {
                            prompt.attempted ->
                                prompt.receipt?.takeIf { it.session == owner.id }?.label
                                    ?: "这条提示可能已提交，请核对会话，不会自动重发"
                            current?.accepts(prompt) != true -> "目标已变化，保留上次内容供核对"
                            !available.goalEdit ||
                                !prompt
                                    .params(
                                        owner.id,
                                    ).validGoalContinuation() -> "无法核实目标轮次，核对后可手动复制"
                            !idle() -> "等待当前任务完成后再核对"
                            else -> null
                        }
                    if (reason != null) Text(reason)
                    SelectionContainer { Text(prompt.message) }
                    FlowRow {
                        if (prompt.attempted) {
                            TextButton(enabled = !busy, onClick = { request() }) { Text("核对结果") }
                        } else {
                            TextButton(enabled = !busy && reason == null, onClick = {
                                confirmedRoute = owner.controlRoute
                                confirmNext = prompt
                            }) { Text("核对发送") }
                        }
                        TextButton(enabled = !busy, onClick = {
                            discard = GoalDiscardTarget.Continuation(owner, nextKey, nextRaw, nextPresent)
                        }) { Text("清除提示") }
                    }
                } else if (nextPresent) {
                    HorizontalDivider()
                    Text("继续提示", style = MaterialTheme.typography.titleSmall)
                    Text("上次继续提示记录已损坏，请核对原会话后再清除，不会自动重发")
                    FlowRow {
                        TextButton(enabled = !busy, onClick = {
                            discard = GoalDiscardTarget.Continuation(owner, nextKey, nextRaw, nextPresent)
                        }) { Text("清除提示") }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = !busy, onClick = dismiss) { Text("关闭") } },
        dismissButton = { TextButton(enabled = !busy, onClick = { request() }) { Text("刷新") } },
    )
    confirm?.let { change ->
        GoalConfirm(
            change.action.label,
            buildString {
                append("操作会打开原会话，可能恢复等待中的任务并清除该会话的通知。\n\n")
                append(change.before.goal?.title)
                append("\n\n")
                append(
                    when (change.action) {
                        GoalAction.Pause -> "暂停后会清除等待条件，正在执行的本轮可能仍会完成。"
                        GoalAction.Resume -> "恢复目标并清除等待条件。若需发起新一轮，将单独确认。"
                        GoalAction.Edit -> "改为\n${change.text.trim()}\n\n仅修改目标文字。"
                    },
                )
            },
            { confirm = null },
        ) {
            confirm = null
            request(change)
        }
    }
    confirmNext?.let { prompt ->
        GoalConfirm(
            "发送继续提示",
            "打开原会话并提交提示，可能产生模型费用、恢复任务并清除通知。输入框内容不变。\n\n${prompt.message}",
            { confirmNext = null },
        ) {
            confirmNext = null
            request(kickoff = prompt)
        }
    }
    discard?.let { target ->
        val isDraft = target is GoalDiscardTarget.Draft
        GoalConfirm(
            if (isDraft) "放弃草稿" else "清除提示",
            "只清除本机保留的内容，已提交的操作不受影响。",
            { discard = null },
        ) {
            discard = null
            when (target) {
                is GoalDiscardTarget.Draft -> save(null)
                is GoalDiscardTarget.Continuation -> {
                    if (owner !== target.owner ||
                        !owner.allowed() ||
                        !saveNext(
                            value = null,
                            expectedRaw = target.raw,
                            expectedPresent = target.present,
                        )
                    ) {
                        notice = "继续提示已变化或未能清除，请刷新核对"
                    }
                }
            }
        }
    }
}

@Composable
private fun GoalReadout(view: SessionGoalSnapshot) {
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val goal = view.goal
            if (goal == null) {
                Text("此会话暂无目标")
            } else {
                Text(goal.title, style = MaterialTheme.typography.titleMedium)
                Text(goal.next, color = MaterialTheme.colorScheme.primary)
                if (goal.reason.isNotBlank()) Text(goal.reason)
                if (goal.max > 0) Text("已用 ${goal.used} / ${goal.max} 轮")
                goal.details.forEach { Text(it) }
                goal.criteria.forEach { Text("· $it") }
            }
            view.loop?.let {
                HorizontalDivider()
                Text("循环 · ${localizedLoopStatus(it)}")
            }
            view.heartbeat?.let {
                HorizontalDivider()
                Text("心跳 · $it")
            }
            view.updated?.let { Text("更新时间 $it", style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
private fun GoalConfirm(
    title: String,
    message: String,
    cancel: () -> Unit,
    accept: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text(title) },
        text = { Text(message, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = accept) { Text("确认$title") } },
        dismissButton = { TextButton(onClick = cancel) { Text("返回") } },
    )
}
