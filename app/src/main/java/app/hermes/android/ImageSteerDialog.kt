package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun ImageSteerDialog(
    session: SessionState,
    request: ImageSteerRequest,
    features: HermesFeatures,
    preference: RunningInput,
    actions: NativeComposerActions?,
    onQueue: () -> Unit,
    dismiss: () -> Unit,
) {
    val unchanged = request.sameDraft(session) && session.queue.steering == null
    val canSteer = unchanged && actions?.canSteer(request) == true
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("把图片发给哪一轮？") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "发给 " + session.attachmentRecipient,
                    style = MaterialTheme.typography.titleSmall,
                )
                if (request.caption.isNotBlank()) Text(request.caption)
                for (item in request.files) {
                    Text("图片 · ${item.name}")
                    if (item.processedCopy) {
                        Text(
                            processedPhotoNoticeFor(item),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                Text(
                    when {
                        !unchanged -> "草稿或任务已变化，请返回核对"
                        !features.mediaInput -> "${features.unavailable}，可排队作为下一轮发送"
                        !canSteer -> "当前任务暂时无法接收插话。可留在输入框或排队"
                        else -> "本轮插话会上传图片，当前任务需要调用看图工具才能查看。选择排队则在下一轮发送。"
                    },
                )
            }
        },
        confirmButton = {
            FlowRow {
                val queue: @Composable () -> Unit = {
                    TextButton(onClick = {
                        if (request.sameDraft(session) && session.queue.steering == null) onQueue()
                        dismiss()
                    }, enabled = unchanged) { Text("排队") }
                }
                if (preference == RunningInput.Interject) queue()
                TextButton(onClick = {
                    if (canSteer) actions.steer(request)
                    dismiss()
                }, enabled = canSteer) { Text("本轮插话") }
                if (preference == RunningInput.Queue) queue()
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}
