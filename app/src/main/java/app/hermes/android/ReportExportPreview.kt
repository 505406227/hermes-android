package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesShimmerBox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ReportExportPreview(
    item: SafeLibraryArtifact,
    actions: LibraryActions,
    onVerified: (Boolean) -> Unit = {},
) {
    val exports = actions.reportExports ?: return
    if (!actions.canRead(item)) return
    key(actions.owner, item.inIndexScope(item.id), item.messageId, item.payloadText, item.writeDigest) {
        var reload by remember { mutableIntStateOf(0) }
        var preview by remember(reload) { mutableStateOf<ReportPreview?>(null) }
        var failure by remember(reload) { mutableStateOf<String?>(null) }
        var working by remember { mutableStateOf<ReportFormat?>(null) }
        var confirmRetry by remember(reload) { mutableStateOf<ReportFormat?>(null) }
        val scope = rememberCoroutineScope()
        LaunchedEffect(reload, exports) {
            onVerified(false)
            try {
                val loaded = exports.preview(item) { actions.canRead(item) }
                preview = loaded
                onVerified(loaded.lease.current())
            } catch (stop: CancellationException) {
                throw stop
            } catch (error: ApiException) {
                failure = error.message ?: "无法预览原件"
            }
        }
        val report = preview
        val palette = MaterialTheme.colorScheme
        Column(
            Modifier.fillMaxWidth().testTag("report-preview"),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (report != null) {
                LibraryBodyText(sanitizeLibraryTextPayload(report.content))
                Text("导出完整报告", style = MaterialTheme.typography.titleSmall)
                if (report.truncated) Text("这里只显示开头。导出时会使用完整原文。", style = MaterialTheme.typography.bodySmall)
                FileHint("这是原路径中的当前版本。导出时会在原报告旁新建文件夹。")
            } else if (failure == null) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .hermesTonalSurface(HermesSurfaceLevel.Low, MaterialTheme.shapes.large)
                        .padding(12.dp)
                        .semantics { contentDescription = "正在加载报告与可用格式" },
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    listOf(0.48f, 0.90f, 0.82f, 0.74f, 0.56f).forEach { fraction ->
                        HermesShimmerBox(
                            modifier = Modifier.fillMaxWidth(fraction).height(12.dp),
                            shape = RoundedCornerShape(6.dp),
                        )
                    }
                }
            }
            failure?.let {
                Text(it, color = palette.error, style = MaterialTheme.typography.bodyMedium)
            }
            for (format in ReportFormat.entries) {
                val existing = report?.let { exports.receipt(it, format) }
                if (report != null && existing != null) {
                    key(format, existing.marker) {
                        PublishedFileRow(actions, exports, report, existing)
                    }
                }
                val unavailable = report?.unavailable?.get(format)
                val uncertain = report != null && exports.uncertain(report, format)
                val retry = uncertain || existing != null
                val confirm = retry && confirmRetry == format
                if (uncertain) {
                    Text(
                        "上次${format.label}导出尚未确认，请先查看原工作区。再次导出可能生成第二份。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else if (existing != null && confirm) {
                    Text(
                        "请先检查原工作区。重新生成会另建导出文件夹，之前的文件会保留。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                HermesButton(
                    text =
                        when {
                            working == format -> "正在导出 ${format.label}…"
                            confirm -> "确认再次导出 ${format.label}"
                            existing != null -> "重新生成 ${format.label}"
                            uncertain -> "重新导出 ${format.label}"
                            else -> "导出 ${format.label}"
                        },
                    style = HermesButtonStyle.Tonal,
                    enabled =
                        report != null &&
                            unavailable == null &&
                            working == null &&
                            actions.canRead(item),
                    modifier = Modifier.fillMaxWidth().testTag("report-export-${format.extension}"),
                    onClick = {
                        if (report != null && working == null && actions.canRead(item)) {
                            if (retry && !confirm) {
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
                if (unavailable !=
                    null
                ) {
                    Text(
                        unavailable,
                        color = palette.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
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
    val item = report.item
    Text(
        "上次导出位置 · ${published.folder} / ${published.name}",
        style = MaterialTheme.typography.bodyMedium,
    )
    if (published.images > 0) {
        Text("只保存 Markdown 正文。配图保留在服务端的导出文件夹中。", style = MaterialTheme.typography.bodySmall)
    }
    ManagedSaveActions(
        file = item,
        actions = actions,
        owner = "${actions.owner}:${item.inIndexScope(item.id)}:${report.digest}:${published.name}:${published.marker}",
        allowed = { actions.canRead(item) && report.lease.current() },
        name = published.name,
        mime = published.mime,
        report = published.format,
    ) { _, permitted ->
        exports.prepareSave(report, published, permitted)
    }
}
