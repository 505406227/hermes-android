package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job

@Composable
internal fun ManagedSaveCard(
    file: SafeLibraryArtifact,
    actions: LibraryActions,
    allowed: DeliveryPermission,
    showTitle: Boolean,
) {
    val reference = file.deliveryReference()?.takeIf { it.large } ?: return
    if (!allowed()) return
    val owner = "${actions.owner}:delivery:${file.id}:${file.messageId}"
    key(owner) {
        val context = LocalContext.current
        val client = actions.deliveries
        var job by remember { mutableStateOf<Job?>(null) }
        var status by remember { mutableStateOf<String?>(null) }
        val target =
            rememberDeliveryTarget(
                owner,
                allowed,
                capture = { actions.capture(file.profile, file.sessionId) },
                onJob = { job = it },
                onMessage = { status = it },
            )
        Column(
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(0, 1)
                .padding(14.dp)
                .testTag("large-generated-file"),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (showTitle) Text(file.title, style = MaterialTheme.typography.titleMedium)
            Text(
                "${file.profile} · ${deliverySubtitle(false, reference.size)}",
                style = MaterialTheme.typography.bodyMedium,
            )
            val message =
                when {
                    !reference.canStage -> "本应用最多另存 256 MiB。请在原会话让 Bot 将文件拆分成较小的独立文件。"
                    client == null -> "无法核对来源，请回到原会话检查连接。"
                    else -> "取回当前路径的文件，暂不预览或转发。保存期间保持此页打开。如服务不支持，请在原会话让 Bot 拆分文件。"
                }
            Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            status?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            if (job != null) {
                TextButton(onClick = { job?.cancel() }) { Text("取消保存") }
            } else if (reference.canStage && client != null) {
                HermesButton(
                    text = "分块另存",
                    style = HermesButtonStyle.Tonal,
                    leadingIcon = AppIconName.Download,
                    onClick = {
                        if (!allowed()) return@HermesButton
                        status = "正在核对来源…"
                        target(file.title, reference.mime) { original, permitted ->
                            val managed = client.prepareManagedSave(file, context.cacheDir, permitted)
                            var previous = -1L
                            var lastPhase = ""
                            PendingDelivery(original, managed, permitted) { phase, bytes ->
                                if (phase != lastPhase || bytes - previous >= 256 * 1024 || bytes == reference.size) {
                                    previous = bytes
                                    lastPhase = phase
                                    status =
                                        when (phase) {
                                            "写入", "下载" -> "$phase · ${formatArtifactSize(bytes)} / ${formatArtifactSize(reference.size)}"
                                            else -> "正在$phase…"
                                        }
                                }
                            }
                        }
                    },
                )
            }
        }
    }
}
