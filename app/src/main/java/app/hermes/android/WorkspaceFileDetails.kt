package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

@Composable
internal fun FileHint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun FileScope(
    page: WorkspaceFileController,
    area: FileArea?,
    path: String?,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .hermesTonalSurface(HermesSurfaceLevel.Low, MaterialTheme.shapes.large)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            listOfNotNull(area?.label ?: "对话成果", page.scopeLabel).joinToString(" · "),
            color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.labelLarge,
        )
        if (path != null) {
            SelectionContainer {
                Text(path, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("workspace-full-path"))
            }
        }
    }
}

@Composable
internal fun FileFeedback(
    page: WorkspaceFileController,
    connectivity: ServiceIssue?,
) {
    val resources = LocalResources.current
    val modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    if (connectivity != null) {
        Text(
            connectionProblem(resources, connectivity),
            modifier,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    page.operation?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
    page.transferProgress?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
    page.feedback?.let { Text(it, modifier, style = MaterialTheme.typography.bodyMedium) }
    val problemText =
        page.deferredProblem?.let { deferred ->
            val localized = deferred.localizedMessage(resources)
            page.deferredProblemPrefixRes?.let { prefixRes ->
                joinLocalizedPrefix(resources, prefixRes, localized)
            } ?: localized
        } ?: page.problem
    problemText?.let { Text(it, modifier, color = MaterialTheme.colorScheme.error) }
}

@Composable
internal fun WorkspaceFileDetails(
    page: WorkspaceFileController,
    document: WorkspaceDocument,
    connectivity: ServiceIssue?,
) {
    val file = document.file
    val text = document.source
    val permitted = page.current(file.artifact)
    val canAct = !page.busy && permitted
    val previewLimit = if (file.area == FileArea.Managed) MAX_WORKSPACE_TEXT_EDIT_BYTES else 64 * 1024 * 1024
    LazyColumn(
        modifier = Modifier.widthIn(max = 900.dp).fillMaxSize().testTag("workspace-document"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "location") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(file.entry.name, style = MaterialTheme.typography.headlineSmall)
                FileScope(page, file.area, file.path)
                if (file.path != file.resolvedPath) FileHint("实际位置 ${file.resolvedPath}")
                val scope =
                    file.artifact
                        ?.latest
                        ?.let { "版本 ${it.versionNumber} · " }
                        .orEmpty()
                FileHint("$scope${formatArtifactSize(file.size)} · ${file.mime}")
                if (file.entry.isRuleFile) FileHint("这是规则文件。保存更改可能影响 Bot 的后续操作。")
                if (!permitted) Text(FILE_SOURCE_CHANGED, color = MaterialTheme.colorScheme.error)
                FileFeedback(page, connectivity)
                page.savedCopy?.let { OpenSavedDelivery(it) { reason -> page.feedback = reason } }
            }
        }
        item(key = "actions") {
            FileActions {
                if (document.dirty) {
                    WorkspaceFileButton("保存更改", HermesButtonStyle.Primary, canAct, AppIconName.Check) {
                        page.ask(FilePrompt.Overwrite(document))
                    }
                } else {
                    WorkspaceFileButton("保存原件", enabled = canAct, icon = AppIconName.Download) {
                        page.ask(FilePrompt.Copy(document))
                    }
                    if (file.area == FileArea.Workspace) {
                        if (page.canInsertHere) {
                            WorkspaceFileButton(
                                "引用到原对话草稿",
                                enabled = canAct,
                                icon = AppIconName.Comment,
                                click = page::insert,
                            )
                        } else {
                            FileHint("请先打开原对话，再将文件引用加入草稿。")
                        }
                    }
                    if (file.entry.isImage && file.size in 1..MAX_WORKSPACE_TEXT_EDIT_BYTES.toLong()) {
                        WorkspaceFileButton("查看图片", enabled = canAct, icon = AppIconName.Photo) {
                            page.ask(FilePrompt.Picture(document))
                        }
                    }
                }
            }
        }
        if (text == null || !document.editable) {
            item {
                when {
                    text?.binary == true -> FileHint("这不是文本文件。可保存原件后打开。")
                    text?.truncated == true -> FileHint("只显示部分内容。请保存原件后编辑。")
                    text != null && file.isPublished -> FileHint("这是导出时的版本。请在原文件中编辑。")
                    text != null -> FileHint("无法核实完整的 UTF-8 正文。请保存原件后编辑。")
                    file.size > previewLimit -> FileHint("文件超出预览范围。可分块保存原件。")
                    else -> WorkspaceFileButton("按文本打开", enabled = canAct, click = page::readText)
                }
            }
        }
        if (text != null && !text.binary) {
            item(key = "text") {
                WorkspaceEditor(page, document, editable = canAct && document.editable)
            }
        }
        if (document.canExport) {
            item(key = "formats") { ExportOptions(page, document, canAct) }
        } else if (text?.markdown == true && document.dirty && file.area == FileArea.Workspace) {
            item { FileHint("保存更改后，可导出这份报告。") }
        } else if (text?.markdown == true && file.area == FileArea.Managed) {
            item { FileHint("报告导出仅支持 Bot 工作区中的 Markdown 文件。") }
        }
    }
}

@Composable
private fun ExportOptions(
    page: WorkspaceFileController,
    document: WorkspaceDocument,
    canAct: Boolean,
) {
    val checked = document.preflight
    Column(
        Modifier.fillMaxWidth().hermesTonalSurface(HermesSurfaceLevel.Low, MaterialTheme.shapes.large).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("导出报告", style = MaterialTheme.typography.titleMedium)
        if (checked == null) {
            WorkspaceFileButton("检查可用格式", enabled = canAct, click = page::formats)
        } else {
            FileActions {
                for (format in ReportFormat.entries) {
                    if (document.offered(format)) {
                        WorkspaceFileButton("导出 ${format.label}", enabled = canAct) { page.offer(format) }
                    }
                }
            }
            for (status in checked.formats.filterNot { it.available }.groupBy { it.reason }) {
                val labels =
                    status.value.mapNotNull { option ->
                        ReportFormat.entries.find { it.extension == option.format }?.label
                    }
                FileHint("${labels.joinToString("、")} · ${status.key ?: "当前不可用"}")
            }
            WorkspaceFileButton("重新检查", HermesButtonStyle.Text, canAct, click = page::formats)
        }
        document.output?.let { report ->
            SelectionContainer { Text(report.outputPath) }
            if (report.images > 0) FileHint("包含 ${report.images} 张图片。")
            if (document.exportedFile != null) {
                WorkspaceFileButton("打开导出文件", enabled = canAct, click = page::openOutput)
            } else if (!page.busy) {
                FileHint("已收到导出路径，文件版本未确认。请到原目录核对。")
            }
        }
    }
}

/** Soft page breaks are visual only. Keep every original character, including CRLF
 * and UTF-16 pairs, in the draft. Never write the displayed page as the whole file. */
private const val EDITOR_PAGE = 8192

internal fun workspacePageEnd(
    text: String,
    start: Int,
): Int {
    if (text.length - start <= EDITOR_PAGE) return text.length
    var end = start + EDITOR_PAGE
    for (index in end - 1 downTo start + EDITOR_PAGE / 2) {
        if (text[index] == '\n') return index + 1
    }
    if (text[end - 1].isHighSurrogate() || text[end - 1] == '\r' && text[end] == '\n') end--
    return end
}

@Composable
private fun WorkspaceEditor(
    page: WorkspaceFileController,
    document: WorkspaceDocument,
    editable: Boolean,
) {
    val draft = document.draft
    val start = document.section.start
    val end = document.section.end
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (start != 0 || end < draft.length) {
            FileActions {
                WorkspaceFileButton("上一段", enabled = document.section.prior.isNotEmpty() && !page.busy) {
                    page.moveSection(document, forward = false)
                }
                WorkspaceFileButton("下一段", enabled = end < draft.length && !page.busy) {
                    page.moveSection(document, forward = true)
                }
            }
            FileHint("分段显示。保存时会写入完整文件。")
        }
        OutlinedTextField(
            value = draft.substring(start, end),
            onValueChange = { section -> if (editable) page.editSection(document, section) },
            readOnly = !editable,
            modifier = Modifier.fillMaxWidth().testTag("workspace-text"),
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            minLines = 5,
            maxLines = 14,
            label = { Text(if (document.editable) "编辑正文" else "只读预览") },
        )
    }
}
