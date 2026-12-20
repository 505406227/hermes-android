package app.hermes.android

import android.widget.Toast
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ReportExportPreview(item: SafeLibraryArtifact, actions: LibraryActions) {
    val exports = actions.reportExports ?: return
    if (!actions.canRead(item)) return
    key(actions.owner, item.id, item.messageId, item.payloadText) {
        var reload by remember { mutableIntStateOf(0) }
        var preview by remember(reload) { mutableStateOf<ReportPreview?>(null) }
        var failure by remember(reload) { mutableStateOf<String?>(null) }
        var working by remember { mutableStateOf<ReportFormat?>(null) }
        var confirmRetry by remember(reload) { mutableStateOf<ReportFormat?>(null) }
        val scope = rememberCoroutineScope()
        LaunchedEffect(reload, exports) {
            try {
                preview = exports.preview(item) { actions.canRead(item) }
            } catch (stop: CancellationException) {
                throw stop
            } catch (error: ApiException) {
                failure = error.message ?: "无法预览原件"
            }
        }
        val report = preview
        val palette = MaterialTheme.colorScheme
        Column(Modifier.fillMaxWidth().testTag("report-preview"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (report != null) {
                Text(sanitizeLibraryTextPayload(report.content.take(4096)), Modifier.hermesSegmentedCard(0, 1).padding(12.dp),
                    maxLines = 12, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                Text("导出完整报告", style = MaterialTheme.typography.titleSmall)
                Text("文件生成在服务端原报告旁的新文件夹中，可再单独保存到手机。", style = MaterialTheme.typography.bodySmall)
            } else if (failure == null) {
                Text("正在核实报告与可用格式…")
            }
            failure?.let { Text(it, color = palette.error, style = MaterialTheme.typography.bodyMedium) }
            for (format in ReportFormat.entries) {
                val existing = report?.let { exports.receipt(it, format) }
                if (report != null && existing != null) {
                    key(format) { PublishedFileRow(actions, exports, report, existing) }
                    continue
                }
                val unavailable = report?.unavailable?.get(format)
                val uncertain = report != null && exports.uncertain(report, format)
                val confirm = uncertain && confirmRetry == format
                if (uncertain) {
                    Text("上次${format.label}导出尚未确认，请先核对原工作区。再次导出可能生成第二份。", style = MaterialTheme.typography.bodySmall)
                }
                HermesButton(
                    text = when {
                        working == format -> "正在导出 ${format.label}…"
                        confirm -> "已核对，再次导出 ${format.label}"
                        uncertain -> "重新导出 ${format.label}"
                        else -> "导出 ${format.label}"
                    },
                    style = HermesButtonStyle.Tonal,
                    enabled = report != null && unavailable == null && working == null && actions.canRead(item),
                    modifier = Modifier.fillMaxWidth().testTag("report-export-${format.extension}"),
                    onClick = {
                        if (report != null && working == null && actions.canRead(item)) {
                            if (uncertain && !confirm) {
                                confirmRetry = format
                            } else {
                                working = format
                                confirmRetry = null
                                failure = null
                                scope.launch {
                                    try {
                                        exports.export(report, format, retryConfirmed = confirm)
                                    } catch (stop: CancellationException) {
                                        throw stop
                                    } catch (error: ApiException) {
                                        failure = error.message ?: "未能确认导出结果，请先检查原工作区"
                                    } finally {
                                        working = null
                                    }
                                }
                            }
                        }
                    },
                )
                if (unavailable != null) Text(unavailable, color = palette.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                if (confirm) TextButton(onClick = { confirmRetry = null }) { Text("取消") }
            }
            if (failure != null || report?.unavailable?.isNotEmpty() == true) {
                TextButton(onClick = { reload++ }, enabled = working == null) { Text("重新检查报告") }
            }
        }
    }
}

@Composable
private fun PublishedFileRow(
    actions: LibraryActions,
    exports: ReportExports,
    report: ReportPreview,
    published: PublishedReport,
) {
    val context = LocalContext.current
    val item = report.item
    val client = actions.deliveries ?: return
    val save = rememberDeliverySaver(
        owner = "${actions.owner}:${item.id}:${report.digest}:${published.name}:${published.marker}",
        allowed = { actions.canRead(item) },
        capture = { actions.capture(item.profile, item.sessionId) },
        recheck = { client.source(item, report.lease) },
    ) { if (it != null) Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
    Text("已生成到服务端 · ${published.folder} / ${published.name}", style = MaterialTheme.typography.bodyMedium)
    if (published.images > 0) {
        Text("只保存 Markdown 正文。配图保留在服务端的导出文件夹中。", style = MaterialTheme.typography.bodySmall)
    }
    HermesButton(
        text = "保存 ${published.format.label} 到手机", style = HermesButtonStyle.Tonal,
        leadingIcon = AppIconName.Download, modifier = Modifier.fillMaxWidth(),
        onClick = { save(published.name, published.mime) { exports.retrieve(report, published) } },
    )
}
