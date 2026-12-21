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
    val reference = file.deliveryReference()?.takeIf { it.large || it.media } ?: return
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
                .testTag(if (reference.media) "generated-file" else "large-generated-file"),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (showTitle) Text(file.title, style = MaterialTheme.typography.titleMedium)
            Text(
                "${file.profile} · ${deliverySubtitle(reference.media, reference.size)}",
                style = MaterialTheme.typography.bodyMedium,
            )
            val message =
                when {
                    !reference.canStage -> "文件大小无法在手机上安全暂存，请在原会话核对文件。"
                    client == null -> "无法核对来源，请回到原会话检查连接。"
                    reference.media -> "通过图片接口保存原件，服务端最多返回 25 MiB。大图可直接保存，无需打开预览。"
                    else -> "先在手机上核实完整文件，另需 32 MiB 可用空间，再写入所选位置。请保持此页打开。大文件不预览或转发。"
                }
            Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            status?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            if (job != null) {
                TextButton(onClick = { job?.cancel() }) { Text("取消保存") }
            } else if (reference.canStage && client != null) {
                fun save(downloads: Boolean) {
                    if (!allowed()) return
                    status = "正在核对来源…"
                    target(file.title, reference.mime, downloads) { original, permitted ->
                        val managed = client.prepareManagedSave(file, context.cacheDir, permitted)
                        var previous = -1L
                        var lastPhase = ""
                        PendingDelivery(original, managed, permitted) { phase, bytes ->
                            if (phase != lastPhase || bytes - previous >= 256 * 1024 || bytes == reference.size) {
                                previous = bytes
                                lastPhase = phase
                                status =
                                    when (phase) {
                                        "写入", "下载" -> {
                                            val total = if (reference.media) "" else " / " + formatArtifactSize(reference.size)
                                            "$phase · ${formatArtifactSize(bytes)}$total"
                                        }
                                        else -> "正在$phase…"
                                    }
                            }
                        }
                    }
                }
                Text(
                    "保存到下载会在核对完整后显示文件。另选位置时，中断可能留下不完整文件。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HermesButton(
                    text = "保存到下载",
                    style = HermesButtonStyle.Primary,
                    leadingIcon = AppIconName.Download,
                    onClick = { save(true) },
                )
                TextButton(onClick = { save(false) }) { Text("分块另存") }
            }
        }
    }
}
