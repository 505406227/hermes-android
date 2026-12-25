package app.hermes.android

import android.content.ActivityNotFoundException
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import java.io.File

@Composable
internal fun ManagedSaveCard(
    file: SafeLibraryArtifact,
    actions: LibraryActions,
    allowed: DeliveryPermission,
    showTitle: Boolean,
    onPreview: (() -> Unit)? = null,
) {
    val reference = file.deliveryReference()?.takeIf { it.large || it.media } ?: return
    if (!allowed()) return
    val record = actions.resolveGenerated(file) ?: file
    val edited = record.let(actions.editor)?.edited == true
    val owner = record.saveOwner(actions.owner)
    key(owner) {
        val client = actions.deliveries
        Column(
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(0, 1)
                .then(if (onPreview != null) Modifier.clickable(onClickLabel = "预览文件", onClick = onPreview) else Modifier)
                .padding(14.dp)
                .testTag(if (reference.media) "generated-file" else "large-generated-file"),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (showTitle) {
                if (onPreview != null) {
                    DocumentHeading(file.title, image = reference.mime.startsWith("image/"), preview = true)
                } else {
                    Text(file.title, style = MaterialTheme.typography.titleMedium)
                }
            }
            val botLabel = rememberBotDisplayLabel(file.profile)
            Text(
                "$botLabel · ${deliverySubtitle(reference.media, reference.size)}",
                style = MaterialTheme.typography.bodyMedium,
            )
            val message =
                when {
                    edited -> "已在手机上编辑"
                    !reference.canStage -> "文件大小无法在手机上安全暂存，请在原会话查看文件。"
                    client == null -> "无法确认来源，请回到原会话检查连接。"
                    reference.media -> "服务端上限 25 MiB"
                    else -> null
                }
            if (message != null) {
                Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!edited && reference.canStage && client != null) {
                ManagedSaveActions(record, actions, owner, allowed, file.title, reference.mime) { cache, permitted ->
                    client.prepareManagedSave(record, cache, permitted)
                }
            }
        }
    }
}

@Composable
internal fun ManagedSaveActions(
    file: SafeLibraryArtifact,
    actions: LibraryActions,
    owner: String,
    allowed: DeliveryPermission,
    name: String,
    mime: String,
    report: ReportFormat? = null,
    prepare: suspend (File, DeliveryPermission) -> ManagedSave,
) {
    val context = LocalContext.current
    val edited = (actions.resolveGenerated(file) ?: file).let(actions.editor)?.edited == true
    var job by remember(owner) { mutableStateOf<Job?>(null) }
    var status by remember(owner) { mutableStateOf<String?>(null) }
    var saved by remember(owner) { mutableStateOf<SavedDelivery?>(null) }
    if (edited) {
        LaunchedEffect(owner) { job?.cancel() }
        return
    }
    val target =
        rememberDeliveryTarget(
            owner,
            allowed,
            capture = {
                val canonical = actions.resolveGenerated(file)
                if (canonical != null) {
                    actions.captureItem(canonical, transfer = true)
                } else if (actions.editor(file)?.edited == true) {
                    { false }
                } else {
                    val grant = actions.capture(file.profile, file.sessionId)
                    val network = actions.networkGrant()
                    val check: DeliveryPermission = {
                        grant?.invoke() == true && network() && allowed() && actions.editor(file)?.edited != true
                    }
                    check
                }
            },
            onJob = { job = it },
            onSaved = { saved = it },
            onMessage = { status = it },
        )

    fun save(downloads: Boolean) {
        if (!allowed() || job != null) return
        saved = null
        status = "正在读取来源…"
        target(name, mime, downloads) { original, permitted ->
            val managed = prepare(context.cacheDir, permitted)
            var previous = -1L
            var lastPhase = ""
            PendingDelivery(original, managed, permitted) { phase, bytes ->
                if (phase != lastPhase || bytes - previous >= 256 * 1024 || bytes == managed.size) {
                    previous = bytes
                    lastPhase = phase
                    status =
                        when (phase) {
                            "写入", "下载" -> {
                                val total = if (managed.size == 0L) "" else " / " + formatArtifactSize(managed.size)
                                "$phase · ${formatArtifactSize(bytes)}$total"
                            }
                            else -> "正在$phase…"
                        }
                }
            }
        }
    }
    status?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
    if (job != null || !status.isNullOrBlank()) {
        Text(
            "保存时需另留 32 MiB 空间并保持此页打开；另存中断可能留下不完整文件。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (job != null) {
        TextButton(onClick = { job?.cancel() }) { Text("取消保存") }
        return
    }
    saved?.let { delivery -> OpenSavedDelivery(delivery) { status = it } }
    HermesButton(
        text = if (report == null) "保存到下载" else "保存 ${report.label} 到下载",
        style = HermesButtonStyle.Primary,
        leadingIcon = AppIconName.Download,
        onClick = { save(true) },
    )
    TextButton(onClick = { save(false) }) { Text(if (report == null) "另存到其他位置" else "另存 ${report.label} 到其他位置") }
}

@Composable
internal fun OpenSavedDelivery(
    delivery: SavedDelivery,
    report: (String) -> Unit,
) {
    val context = LocalContext.current
    TextButton(onClick = {
        val intent = delivery.viewIntent()
        if (intent == null) {
            report("来源已失效，请从系统文件管理器查看已保存的文件")
        } else {
            try {
                context.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                report("文件已保存。请安装支持此格式的阅读器后，从文件管理器打开。")
            } catch (_: SecurityException) {
                report("无法从此处打开，请在所选保存位置查看文件")
            }
        }
    }) { Text("打开已保存的文件") }
}
