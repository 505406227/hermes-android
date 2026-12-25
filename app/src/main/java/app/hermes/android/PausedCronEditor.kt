package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesShimmerBox

internal class PausedCronOption(
    val target: PausedCronTarget? = null,
    val reason: String = "",
    val retry: (() -> Unit)? = null,
    val checking: Boolean = false,
)

@Composable
internal fun rememberPausedCronOption(
    client: ScheduledTaskClient?,
    slot: ScheduledDraftStore.Slot,
    onUnauthorized: () -> Unit,
): PausedCronOption {
    if (client == null) return PausedCronOption(reason = "请先选择有权限的 Bot")
    var revision by remember(client, slot) { mutableIntStateOf(0) }
    var status by remember(client, slot, revision) {
        mutableStateOf(PausedCronOption(reason = "", checking = true))
    }
    LaunchedEffect(client, slot, revision) {
        status =
            try {
                PausedCronOption(target = client.pausedTarget(slot.draftId))
            } catch (error: ApiException) {
                when (error.httpCode) {
                    401 -> {
                        onUnauthorized()
                        PausedCronOption(reason = "请重新登录")
                    }
                    403 -> PausedCronOption(reason = "无法核实目标 Bot 或权限，暂不能保存为暂停")
                    404, 405, 501 -> PausedCronOption(reason = "此服务不支持暂停创建。未提交的草稿保留在手机上。")
                    else -> PausedCronOption(reason = "暂时无法核实目标服务器，草稿保留在手机上。", retry = { revision++ })
                }
            }
    }
    return status
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PausedCronPicker(
    option: PausedCronOption,
    install: String?,
    editable: Boolean,
    select: (String?) -> Unit,
) {
    val target = option.target
    val changed = install != null && target != null && install != target.installId
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("保存方式", style = MaterialTheme.typography.titleSmall)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            HermesFilterChip("创建并启用", selected = install == null, enabled = editable, onClick = {
                select(null)
            })
            HermesFilterChip(
                "先保存，暂不执行",
                selected = install != null,
                enabled = editable && target != null,
                onClick = { if (target != null) select(target.installId) },
            )
        }
        val instruction =
            when {
                changed -> "目标服务器已变化。请核对后重新选择保存方式。"
                target == null -> option.reason
                install == null -> ""
                else -> "将保存到 ${target.profile}。支持核对原计划的服务可在任务详情中确认启用，保存时不会启动。"
            }
        if (target == null && option.checking) {
            HermesShimmerBox(modifier = Modifier.fillMaxWidth(0.58f).height(12.dp))
        } else if (instruction.isNotBlank()) {
            Text(
                instruction,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        option.retry?.let { retry ->
            TextButton(onClick = retry, enabled = editable, modifier = Modifier.heightIn(min = 48.dp)) { Text("重新检查") }
        }
    }
}
