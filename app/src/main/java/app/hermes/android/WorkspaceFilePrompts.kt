package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/** Scroll the entire confirmation, including the controls. At 320 dp and twice the
 * normal font size a fixed title and fixed button bar can leave no room for the path. */
@Composable
internal fun WorkspaceFilePrompt(
    page: WorkspaceFileController,
    choice: FilePrompt,
    onPick: () -> Unit,
    onCopy: (WorkspaceDocument, Boolean) -> Unit,
) {
    if (choice is FilePrompt.Picture) {
        WorkspaceDialog(onClose = page::rejectPrompt) {
            Column(Modifier.fillMaxSize()) {
                HermesPageTopBar("图片", page::rejectPrompt)
                val file = choice.document.file
                if (page.current(file.artifact)) {
                    PhotoReader(
                        phoneTextDigest(
                            taskKey(file.profile, file.sessionId, file.area.name, file.path, file.stat?.stamp, file.entry.version),
                        ),
                        file.entry.name,
                        Modifier.fillMaxWidth().weight(1f),
                        MaterialTheme.colorScheme.onSurface,
                    ) { page.picture(choice) }
                } else {
                    Text(FILE_SOURCE_CHANGED)
                }
            }
        }
        return
    }

    fun accept(action: () -> Unit) = page.confirm(choice, action)
    Dialog(
        onDismissRequest = page::rejectPrompt,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .imePadding()
                .padding(12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth().testTag("workspace-dialog"),
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .testTag("workspace-confirm")
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    when (choice) {
                        is FilePrompt.Actions -> {
                            val entry = choice.entry
                            Title(entry.name)
                            FileScope(page, entry.area, entry.path)
                            if (entry.target != null) {
                                Text("链接指向 ${entry.target}")
                                FileHint("为避免改动链接指向的文件，请先核对实际位置。")
                                WorkspaceFileButton("查看实际位置") { accept { page.openLinkLocation(entry) } }
                            } else {
                                FileActions {
                                    WorkspaceFileButton(if (entry.isDirectory) "进入文件夹" else "打开文件") {
                                        accept { page.open(entry) }
                                    }
                                    when (entry.area) {
                                        FileArea.Workspace -> WorkspaceFileButton("重命名") { accept { page.requestRename(entry) } }
                                        FileArea.Managed -> {
                                            WorkspaceFileButton("选择") { accept { page.startSelection(entry) } }
                                            WorkspaceFileButton("删除", HermesButtonStyle.Danger) {
                                                accept { page.ask(FilePrompt.Remove(listOf(entry))) }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        FilePrompt.Details -> {
                            val folder = page.folder
                            val listing = folder.listing
                            Title("目录操作")
                            FileScope(page, folder.area, listing?.path)
                            if (folder.area == FileArea.Managed) {
                                FileHint("文件存放在实例上。Bot 的工作区可能在另一台主机。")
                            } else {
                                FileHint("在此编辑、重命名和导出。上传、新建文件夹和删除请切换到实例文件。")
                            }
                            FileActions {
                                WorkspaceFileButton("输入目录") { accept { page.ask(FilePrompt.GoToPath) } }
                                if (folder.area == FileArea.Managed && !page.selecting) {
                                    WorkspaceFileButton("新建文件夹") { accept { page.ask(FilePrompt.NewFolder) } }
                                    WorkspaceFileButton("上传") { accept(onPick) }
                                    WorkspaceFileButton("多选") { accept { page.startSelection() } }
                                }
                                WorkspaceFileButton(if (folder.hidden) "隐藏点号文件" else "显示隐藏项") {
                                    accept { folder.hidden = !folder.hidden }
                                }
                            }
                        }
                        FilePrompt.GoToPath -> {
                            val listing = page.folder.listing
                            Title("打开目录")
                            FileScope(page, page.folder.area, listing?.path)
                            listing?.lockedRoot?.let { FileHint("授权目录 $it") }
                            NameInput(
                                listing?.path.orEmpty(),
                                "完整目录",
                                "打开",
                                valid = {
                                    isValidWorkspaceRemotePath(it) &&
                                        it != listing?.path &&
                                        (it.startsWith('/') || Regex("""[A-Za-z]:[/\\].*""").matches(it))
                                },
                            ) { value -> accept { page.openDirectory(value) } }
                        }
                        FilePrompt.NewFolder -> {
                            Title("新建文件夹")
                            FileScope(page, FileArea.Managed, page.folder.listing?.path)
                            NameInput("", "文件夹名称", "创建") { name -> accept { page.create(name) } }
                        }
                        is FilePrompt.Rename -> {
                            Title("重命名")
                            FileScope(page, choice.entry.area, choice.entry.path)
                            NameInput(choice.entry.name, "新名称", "重命名", valid = {
                                isSafeWorkspaceLeafName(it) && it != choice.entry.name
                            }) { name -> accept { page.rename(choice, name) } }
                        }
                        is FilePrompt.Stage -> {
                            Title("上传到实例")
                            FileScope(page, FileArea.Managed, choice.parent.path)
                            Text("${choice.name} · ${formatArtifactSize(choice.size)}")
                            FileHint("不会覆盖同名文件。")
                            NameInput(choice.name, "保存名称", "上传") { name ->
                                accept { choice.approval.complete(name) }
                            }
                        }
                        is FilePrompt.Remove -> {
                            Title("永久删除 ${choice.entries.size} 项？")
                            FileScope(page, FileArea.Managed, null)
                            FileHint("删除后无法撤销。只会删除文件和空文件夹。")
                            choice.entries.forEach { entry ->
                                Column {
                                    Text(entry.path)
                                    FileHint(if (entry.isDirectory) "文件夹" else formatArtifactSize(entry.sizeBytes))
                                }
                                HorizontalDivider()
                            }
                            WorkspaceFileButton("永久删除", HermesButtonStyle.Danger) { accept { page.remove(choice.entries) } }
                        }
                        is FilePrompt.History -> {
                            val item = choice.artifact
                            if (page.current(item)) {
                                Title("${item.title} · 版本记录")
                                FileScope(page, item.area.takeIf { item.path != null }, item.path ?: item.url)
                                FileHint("这里只记录来源和变化。打开时显示当前位置的内容。")
                                item.versions.asReversed().forEach { version ->
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text("第 ${version.versionNumber} 版 · ${workspaceTimestamp(version.timestampMs)}")
                                        val label =
                                            if (version.edited) {
                                                "在手机上编辑"
                                            } else {
                                                when (version.sourceKind) {
                                                    ArtifactSourceKind.REPORT_EXPORT -> version.summary
                                                    ArtifactSourceKind.MEDIA_DIRECTIVE -> "回复中的媒体"
                                                    ArtifactSourceKind.MARKDOWN_IMAGE -> "回复中的图片"
                                                    ArtifactSourceKind.MARKDOWN_LINK -> "回复中的链接"
                                                    ArtifactSourceKind.API_FILE_URL -> "回复中的文件"
                                                    ArtifactSourceKind.TOOL_OUTPUT -> "工具写入"
                                                }
                                            }
                                        FileHint(listOfNotNull(label, version.sizeBytes?.let(::formatArtifactSize)).joinToString(" · "))
                                    }
                                    HorizontalDivider()
                                }
                                WorkspaceFileButton(if (item.path == null) "打开链接" else "打开当前文件") {
                                    accept { page.openArtifact(item) }
                                }
                            } else {
                                Text(FILE_SOURCE_CHANGED)
                            }
                        }
                        is FilePrompt.Copy -> {
                            val file = choice.document.file
                            Title("保存原件到手机")
                            FileScope(page, file.area, file.path)
                            Text(formatArtifactSize(file.size))
                            FileHint("保存后，有权限访问该位置的应用也可能读取文件。")
                            FileActions {
                                WorkspaceFileButton("选择位置", HermesButtonStyle.Primary) { accept { onCopy(choice.document, false) } }
                                WorkspaceFileButton("存到下载目录") { accept { onCopy(choice.document, true) } }
                            }
                        }
                        is FilePrompt.Publish -> {
                            Title("导出 ${choice.format.label}")
                            val file = choice.document.file
                            FileScope(page, file.area, file.resolvedPath)
                            Text("将在原文件旁新建导出目录。")
                            if (choice.uncertain) {
                                Text("上次导出未确认。请先检查原目录，避免重复生成。", color = MaterialTheme.colorScheme.error)
                            }
                            WorkspaceFileButton(
                                if (choice.uncertain) "已核对，重新导出" else "导出",
                                HermesButtonStyle.Primary,
                            ) { accept { page.publish(choice) } }
                        }
                        is FilePrompt.Overwrite -> {
                            val file = choice.document.file
                            Title("保存到原文件？")
                            FileScope(page, file.area, file.resolvedPath)
                            FileHint("保存会替换原文件的全部内容。")
                            WorkspaceFileButton("保存并核对", HermesButtonStyle.Primary) { accept { page.save(choice.document) } }
                        }
                        FilePrompt.Discard -> {
                            Title("有未保存的更改")
                            page.document?.file?.let { FileScope(page, it.area, it.path) }
                            WorkspaceFileButton("放弃更改", HermesButtonStyle.Danger) { accept(page::closeDocument) }
                        }
                        FilePrompt.Stop -> {
                            Title("停止操作？")
                            Text("已发送的操作可能仍会完成。请检查原文件和保存位置。")
                            WorkspaceFileButton("停止操作", HermesButtonStyle.Danger) { accept(page::stop) }
                        }
                        FilePrompt.AbandonSelection -> {
                            Title("结束核对？")
                            Text("还有 ${page.failures.size} 项未完成。结束后会清除选择和错误提示。")
                            WorkspaceFileButton("结束核对") { accept(page::clearSelection) }
                        }
                        is FilePrompt.Picture -> Unit
                    }
                    WorkspaceFileButton(
                        when (choice) {
                            FilePrompt.Discard -> "继续编辑"
                            FilePrompt.Stop -> "继续等待"
                            is FilePrompt.History -> "关闭"
                            else -> "取消"
                        },
                        HermesButtonStyle.Text,
                        click = page::rejectPrompt,
                    )
                }
            }
        }
    }
}

@Composable
private fun Title(value: String) {
    Text(value, style = MaterialTheme.typography.titleLarge)
}

@Composable
private fun NameInput(
    initial: String,
    label: String,
    action: String,
    valid: (String) -> Boolean = ::isSafeWorkspaceLeafName,
    accept: (String) -> Unit,
) {
    var text by remember(initial) { mutableStateOf(initial) }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    WorkspaceFileButton(action, HermesButtonStyle.Primary, enabled = valid(text)) { accept(text) }
}
