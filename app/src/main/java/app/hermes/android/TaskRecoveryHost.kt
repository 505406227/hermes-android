package app.hermes.android

import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Worker and in-process timer share one claim. Neither screen resume nor network return wakes it. */
@Composable
internal fun ScheduledRecoveryHost(
    controller: ErrorRecoveryController,
    access: TaskAccess,
    current: SessionState,
    onRunScheduled: suspend (RecoveryTicket, ArmedRetryTask) -> Result<Unit>,
) {
    val scheduler = controller.scheduler
    val latestSubmit by rememberUpdatedState(onRunScheduled)
    val jobs by scheduler.tasks.collectAsState()
    val network by DeviceNetwork.state.collectAsState()
    val scope = rememberCoroutineScope()
    val activeReport = controller.recoveries.ticket(current, access)?.report
    SideEffect {
        controller.recoveries.discardRevoked(access)
        if (activeReport == null) controller.dismissError() else controller.presentReport(activeReport)
    }
    LaunchedEffect(scheduler) {
        controller.invalidateUnwitnessedJobs()
    }
    jobs.filter { it.status == ArmedRetryStatus.ARMED }.forEach { task ->
        key(scheduler, access, task.taskId, task.idempotencyKey) {
            val ticket = controller.recoveries.ticket(task)
            val valid = ticket?.eligible(access) == true && network.epoch == access.routeEpoch
            if (ticket == null || !valid) {
                LaunchedEffect(task) {
                    val reason =
                        when {
                            ticket == null -> RetryInvalidationReason.PROCESS_RESTARTED
                            access.resolve(ticket.target) == null -> RetryInvalidationReason.PERMISSION_OR_GRANT_REVOKED
                            !ticket.sameNetwork(access) -> RetryInvalidationReason.NETWORK_CHANGED
                            !ticket.unchangedInput() -> RetryInvalidationReason.SUPERSEDED_BY_NEW_USER_INPUT
                            else -> RetryInvalidationReason.ALREADY_APPLIED_SIDE_EFFECTS
                        }
                    scheduler.invalidate(task, reason)
                }
            } else {
                suspend fun wake(): Boolean =
                    withContext(Dispatchers.Main.immediate) {
                        val nowValid = controller.recoveries.ticket(task) === ticket && ticket.eligible(access)
                        val outcomes =
                            triggerDueParityRetries(
                                controller,
                                ticket.context(revoked = !nowValid),
                                isTurnRunning = { !ticket.sameOperation(it) || !ticket.eligible(access) },
                                executeRetry = { claimed ->
                                    check(controller.recoveries.ticket(claimed) === ticket && ticket.eligible(access))
                                    latestSubmit(ticket, claimed).getOrThrow()
                                },
                                onExecutedOnce = { controller.recoveries.dismiss(ticket) },
                                taskId = task.taskId,
                            )
                        outcomes.singleOrNull() is RetryExecutionOutcome.ExecutedOnce
                    }

                DisposableEffect(ticket) {
                    val unregister = RetryAfterBackgroundRuntime.register(task) { wake() }
                    onDispose { unregister() }
                }
                LaunchedEffect(ticket) {
                    while (true) {
                        val remaining = task.retryAtEpochMs - System.currentTimeMillis()
                        if (remaining <= 0L) break
                        delay(remaining)
                    }
                    // The ARMED row disappears on claim. Only the root owns the dispatch coroutine.
                    scope.launch { wake() }
                }
            }
        }
    }
}

@Composable
internal fun ErrorRecoveryHost(
    controller: ErrorRecoveryController,
    ticket: RecoveryTicket,
    access: TaskAccess,
    stillVisible: () -> Boolean,
    onRetryInPlace: () -> Unit,
    onRestoreDraft: () -> Unit,
    onInspectPartialResults: () -> Unit,
    onCompactContext: () -> Unit,
    onOpenRoute: (ParityRoute) -> Unit,
    onSessionModel: () -> String?,
    onReconnectServer: () -> Unit,
    onSwitchServer: () -> Unit,
    onNewChat: () -> Unit,
) {
    val context = LocalContext.current
    val tasks by controller.scheduler.tasks.collectAsState()
    val armed = tasks.lastOrNull(ticket::sameOperation)
    var chooseConnection by remember(ticket) { mutableStateOf(false) }

    fun feedback(message: String) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()

    fun canAct() = stillVisible() && ticket.visible(access)

    fun arm() {
        if (!canAct()) return
        feedback(
            when (val outcome = ticket.arm(controller.scheduler, access)) {
                is ArmRetryOutcome.Armed -> if (outcome.backgroundScheduled) "已预约一次。" else "后台不可用。请保持应用运行。"
                is ArmRetryOutcome.Rejected -> outcome.detail
            },
        )
    }

    fun cancel(id: String) {
        if (!canAct() || id != armed?.taskId) return
        feedback(if (controller.cancelArmedRetry(id)) "已取消预约。" else "预约已变化。请核对记录。")
    }

    fun dismiss() {
        if (armed?.isActive != true) controller.recoveries.dismiss(ticket)
    }

    if (chooseConnection) {
        AlertDialog(
            onDismissRequest = { chooseConnection = false },
            title = { Text("重新选择连接？") },
            text = { Text("手机将断开当前连接。已保存的账号会保留。服务器上的任务可能仍在运行。") },
            confirmButton = {
                TextButton(onClick = {
                    if (chooseConnection && canAct()) {
                        chooseConnection = false
                        onSwitchServer()
                    }
                }) { Text("选择连接") }
            },
            dismissButton = { TextButton(onClick = { chooseConnection = false }) { Text("取消") } },
        )
    }
    val requester = remember(ticket) { BringIntoViewRequester() }
    DisposableEffect(controller, ticket) {
        controller.visibleCard = ticket to requester
        onDispose { if (controller.visibleCard?.second === requester) controller.visibleCard = null }
    }
    ErrorRecoveryCard(
        modifier = Modifier.bringIntoViewRequester(requester),
        report = ticket.report,
        armedTask = armed,
        onAction = { action ->
            if (canAct()) {
                if (action.kind == ErrorRecoveryActionKind.RETRY_IN_PLACE &&
                    (armed?.isActive == true || ticket.kind == RecoveryKind.Submission && !ticket.cleanOriginal())
                ) {
                    feedback("原任务已变化。请先核对记录。")
                } else {
                    dispatchParityErrorRecoveryAction(
                        action,
                        armed,
                        ::dismiss,
                        onRetryInPlace,
                        ::arm,
                        ::cancel,
                        onRestoreDraft,
                        onInspectPartialResults,
                        onCompactContext,
                        onOpenRoute,
                        onReconnectServer,
                        { chooseConnection = true },
                        onNewChat,
                        onSessionModel = { onSessionModel()?.let(::feedback) },
                        onOpenStorage = {
                            runCatching { context.startActivity(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)) }
                                .onFailure { feedback("请在系统设置中查看存储空间。") }
                        },
                    )
                }
            }
        },
        onArmRetryAfter = if (ticket.eligible(access)) ::arm else null,
        onCancelArmedRetry = ::cancel,
        onDismiss = if (armed?.isActive == true) null else ::dismiss,
    )
}
