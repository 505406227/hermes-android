package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import app.hermes.android.designsystem.HermesShimmerBox
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

@Composable
internal fun PausedCronSwitch(
    job: ScheduledTask,
    client: ScheduledTaskClient?,
    label: String,
    enabled: Boolean,
    activate: ((CronActivationReview) -> Unit)?,
    onUnauthorized: () -> Unit,
) {
    if (client == null || activate == null || job.profile != client.profile) {
        ProfileSettingSwitch(
            title = "启用定时任务",
            supporting = "当前连接无法安全确认单条任务的写入范围。请在 $label 的管理端核对后启用。",
            checked = false,
            enabled = false,
            onCheckedChange = {},
        )
        return
    }
    var revision by remember(client, job) { mutableIntStateOf(0) }
    var review by remember(client, job, revision) { mutableStateOf<CronActivationReview?>(null) }
    var status by remember(client, job, revision) { mutableStateOf("正在读取原计划状态…") }
    var checking by remember(client, job, revision) { mutableStateOf(true) }
    var retry by remember(client, job, revision) { mutableStateOf(false) }
    var confirm by remember(review, enabled) { mutableStateOf(false) }
    val resources = LocalResources.current
    LaunchedEffect(client, job, revision) {
        checking = true
        try {
            val checked = client.reviewPausedTask(job)
            currentCoroutineContext().ensureActive()
            review = checked
            status =
                if (checked.schedulerRunning == false) {
                    "服务器调度未运行。可以启用计划，启动调度后才会执行。"
                } else {
                    "已核对本机保存的暂停计划。确认后启用，执行时间由服务器调度决定。"
                }
        } catch (error: ApiException) {
            currentCoroutineContext().ensureActive()
            if (error.httpCode == 401) onUnauthorized()
            status = scheduledFailure(error, resources = resources)
            retry =
                when (error) {
                    is CronActivationProblem -> error.retryCheck
                    else -> error.httpCode !in setOf(401, 403, 404, 405) && !error.maybeAccepted
                }
        } finally {
            checking = false
        }
    }
    val checked = review
    val allowed = checked != null && enabled && checked.forDisplay(client, job)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ProfileSettingSwitch(
            title = "启用定时任务",
            supporting = if (checking) "" else status,
            checked = false,
            enabled = allowed,
            onCheckedChange = { if (it && allowed) confirm = true },
        )
        if (checking) {
            HermesShimmerBox(
                modifier = Modifier.fillMaxWidth(0.62f).height(12.dp).padding(horizontal = 16.dp),
            )
        }
    }
    if (retry) TextButton(onClick = { revision++ }, enabled = enabled) { Text("重新核对") }
    if (confirm && allowed) {
        PausedCronConfirmation(
            task = checked.task,
            label = label,
            schedulerRunning = checked.schedulerRunning,
            dismiss = { confirm = false },
            proceed = {
                if (confirm && checked.forDisplay(client, job)) {
                    confirm = false
                    review = null
                    status = "请核对启用结果"
                    retry = true
                    activate(checked)
                }
            },
        )
    }
}

@Composable
internal fun PausedCronConfirmation(
    task: ScheduledTask,
    label: String,
    dismiss: () -> Unit,
    schedulerRunning: Boolean? = null,
    proceed: () -> Unit,
) {
    val owner = if (label == task.profile) label else "$label（${task.profile}）"
    val delivery = task.deliver?.takeUnless(::isLocalCronDeliver) ?: "仅保存到服务器"
    val repeat = task.repeat?.let { "共 $it 次" } ?: "持续执行"
    HermesConfirmDialog(
        title = "启用定时任务？",
        confirmLabel = "确认启用",
        cancelLabel = "取消",
        onConfirm = proceed,
        onDismiss = dismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        body = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("$owner · ${task.name}")
                if (schedulerRunning == false) Text("服务器调度未运行，启用后仍需在服务器启动调度。")
                Text("服务器无法锁定核对后的版本。请勿同时在其他设备编辑或启用这份计划。")
                Text("${task.schedule.label(timezone = task.timezone)} · $repeat")
                task.model?.let { Text("模型 · $it") }
                task.provider?.let { Text("服务商 · $it") }
                Text("发送到 · $delivery")
                if (task.catchUp == true) Text("错过计划时允许补跑，请核对执行时间。")
                task.graceMinutes?.let { Text("宽限时间 · $it 分钟") }
                Text(task.prompt, style = MaterialTheme.typography.bodyMedium)
            }
        },
    )
}
