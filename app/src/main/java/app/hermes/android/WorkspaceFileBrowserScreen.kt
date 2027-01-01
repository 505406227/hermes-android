package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FileActions(content: @Composable () -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) { content() }
}

@Composable
internal fun WorkspaceFileButton(
    text: String,
    style: HermesButtonStyle = HermesButtonStyle.Tonal,
    enabled: Boolean = true,
    icon: AppIconName? = null,
    click: () -> Unit,
) {
    HermesButton(
        text,
        click,
        style = style,
        enabled = enabled,
        leadingIcon = icon,
        maxLines = 3,
        destructive = style == HermesButtonStyle.Danger,
        centerWrappedLabel = true,
    )
}

@Composable
internal fun WorkspaceFileBrowserScreen(
    page: WorkspaceFileController,
    connectivity: ServiceIssue?,
    onPick: () -> Unit,
    onCopy: (WorkspaceDocument, Boolean) -> Unit,
) {
    SelfAppControlGuard.ProtectScreen()
    BackHandler(enabled = page.prompt == null, onBack = page::back)
    val doc = page.document
    val title =
        when {
            page.reviewing -> "核对"
            doc != null -> if (doc.dirty) "未保存" else "文件"
            page.artifacts -> "成果"
            else -> "文件"
        }
    Column(Modifier.fillMaxSize().testTag("workspace-files"), horizontalAlignment = Alignment.CenterHorizontally) {
        HermesPageTopBar(title, onBack = page::back) {
            when {
                page.busy -> HermesIconButton(AppIconName.Stop, "停止操作", page::back)
                doc != null && doc.dirty ->
                    HermesIconButton(
                        AppIconName.Check,
                        "保存更改",
                        { page.ask(FilePrompt.Overwrite(doc)) },
                        enabled = doc.editable && page.current(doc.file.artifact),
                    )
                doc != null ->
                    HermesIconButton(
                        AppIconName.Download,
                        "保存原件到手机",
                        { page.ask(FilePrompt.Copy(doc)) },
                        enabled = page.current(doc.file.artifact),
                    )
                !page.reviewing && !page.artifacts -> {
                    HermesIconButton(AppIconName.Refresh, "刷新目录", page::refresh)
                    if (page.folder.listing != null) {
                        HermesIconButton(AppIconName.More, "目录操作", { page.ask(FilePrompt.Details) })
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth().widthIn(max = 1240.dp).weight(1f), contentAlignment = Alignment.TopCenter) {
            when {
                doc != null -> WorkspaceFileDetails(page, doc, connectivity)
                page.reviewing -> SelectionReview(page, connectivity)
                else ->
                    RefreshableContent(
                        refreshing = page.busy,
                        onRefresh = if (page.artifacts || page.busy) null else page::refresh,
                        modifier = Modifier.fillMaxSize().testTag("workspace-refresh"),
                    ) { FileOverview(page, connectivity, onPick) }
            }
        }
    }
    page.prompt?.let { WorkspaceFilePrompt(page, it, onPick, onCopy) }
}

@Composable
private fun FileOverview(
    page: WorkspaceFileController,
    connectivity: ServiceIssue?,
    onPick: () -> Unit,
) {
    val folder = page.folder
    val listing = folder.listing
    val showingArtifacts = page.artifacts
    val changeable = !page.selecting && !page.sensitive && page.transfer == null && page.pendingUpload == null
    val entries =
        remember(listing, folder.query, folder.sort, folder.hidden) {
            filterAndSortWorkspaceEntries(listing?.entries.orEmpty(), folder.query, folder.sort, folder.hidden)
        }
    val discovered =
        remember(page.versionsChanged, page.source, page.showHiddenArtifacts, page.artifactKind) {
            page.items.filter {
                (it.isCardVisible || page.showHiddenArtifacts) &&
                    (page.artifactKind == ArtifactFilterKind.ALL || page.artifactKind == it.kind)
            }
        }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(324.dp),
        state = if (showingArtifacts) page.artifactPosition else folder.position,
        modifier = Modifier.widthIn(max = 1240.dp).fillMaxSize().testTag("workspace-grid"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "scope", span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FileActions {
                    FileArea.entries.forEach { area ->
                        HermesFilterChip(area.label, !showingArtifacts && folder.area == area, { page.choose(area) }, enabled = changeable)
                    }
                    if (page.source != null) {
                        HermesFilterChip("对话成果", showingArtifacts, page::showArtifacts, enabled = changeable)
                    }
                }
                FileScope(
                    page,
                    if (showingArtifacts) null else folder.area,
                    if (showingArtifacts) null else listing?.path ?: folder.requested,
                )
                FileFeedback(page, connectivity)
            }
        }
        if (showingArtifacts) {
            item(key = "artifact-filters", span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FileActions {
                        ArtifactFilterKind.entries.forEach { kind ->
                            HermesFilterChip(kind.label, page.artifactKind == kind, { page.artifactKind = kind })
                        }
                        val hidden = page.items.count { !it.isCardVisible }
                        if (hidden > 0 || page.showHiddenArtifacts) {
                            HermesFilterChip(
                                "含已隐藏项",
                                page.showHiddenArtifacts,
                                { page.showHiddenArtifacts = !page.showHiddenArtifacts },
                                count = hidden,
                            )
                        }
                    }
                    if (discovered.isEmpty()) {
                        FileHint(if (page.items.isEmpty()) "已载入的回复中还没有文件或链接。" else "没有符合条件的成果。")
                    }
                }
            }
            items(discovered, key = { phoneTextDigest(it.key) }) { item ->
                ArtifactDiscoveryCard(
                    item,
                    onOpen = { page.openArtifact(item) },
                    onViewHistory = { page.showHistory(item) },
                    onDismiss = { page.dismissArtifact(item) },
                    enabled = !page.busy,
                )
            }
        } else if (listing != null) {
            item(key = "directory", span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FileActions {
                        if (listing.parentPath != null) {
                            WorkspaceFileButton("上一级", enabled = !page.busy, icon = AppIconName.Back, click = page::up)
                        }
                        if (page.selecting) {
                            WorkspaceFileButton(
                                "核对 ${page.selected.size} 项",
                                HermesButtonStyle.Primary,
                                enabled = page.selected.isNotEmpty() && !page.busy,
                                click = page::review,
                            )
                            WorkspaceFileButton("结束选择", HermesButtonStyle.Text, !page.busy, click = page::finishSelection)
                        } else {
                            WorkspaceFileButton(
                                if (folder.tools) "收起筛选" else "查找与排序",
                                icon = AppIconName.Search,
                            ) { folder.tools = !folder.tools }
                            if (folder.area == FileArea.Managed) {
                                WorkspaceFileButton("上传", enabled = !page.busy, icon = AppIconName.Add, click = onPick)
                            }
                        }
                    }
                    if (folder.tools) DirectoryTools(page, entries)
                    if (page.selecting) FileHint("可跨目录选择。点文件夹名称进入，点复选框选择。")
                    if (listing.truncated) FileHint("目录只返回了部分项目。请缩小范围后查看。")
                    if (entries.isEmpty() && !page.busy) {
                        FileHint(
                            when {
                                folder.query.isNotEmpty() -> "当前目录没有匹配项。请调整搜索词。"
                                listing.entries.isNotEmpty() -> "这里只剩隐藏项。可在筛选中显示。"
                                folder.area == FileArea.Managed -> "这里还没有文件。可上传或新建文件夹。"
                                else -> "这里还没有文件。可返回上一级或切换目录。"
                            },
                        )
                    }
                }
            }
            items(entries, key = { phoneTextDigest(taskKey(it.area.name, it.path)) }) { entry -> DirectoryEntry(page, entry) }
        } else if (!page.busy) {
            item(key = "retry", span = { GridItemSpan(maxLineSpan) }) {
                WorkspaceFileButton("重新读取目录", icon = AppIconName.Refresh, click = page::refresh)
            }
        }
    }
}

@Composable
private fun DirectoryTools(
    page: WorkspaceFileController,
    entries: List<WorkspaceFileEntry>,
) {
    val folder = page.folder
    val searchFocus = LocalFocusManager.current
    CatalogSearchBar(
        query = folder.query,
        onQueryChange = { folder.query = it },
        placeholder = "查找当前目录",
        inputModifier = Modifier.testTag("workspace-directory-search"),
        onSearch = { searchFocus.clearFocus() },
    )
    val lackSize = entries.count { it.direct && !it.isDirectory && !it.sizeKnown }
    FileActions {
        WorkspaceFileSortOrder.entries.forEach { order ->
            if (order == WorkspaceFileSortOrder.NAME_ASC ||
                order == WorkspaceFileSortOrder.MODIFIED_DESC &&
                entries.any { it.modifiedAtMs > 0L } ||
                order == WorkspaceFileSortOrder.SIZE_DESC &&
                entries.any { it.sizeKnown && !it.isDirectory }
            ) {
                HermesFilterChip(order.label, folder.sort == order, { folder.sort = order })
            }
        }
        HermesFilterChip("显示隐藏项", folder.hidden, { folder.hidden = !folder.hidden })
    }
    if (folder.area == FileArea.Workspace && lackSize > 0) {
        WorkspaceFileButton("读取 $lackSize 项属性以排序", enabled = !page.busy) { page.readAttributes(entries) }
    }
}

@Composable
private fun DirectoryEntry(
    page: WorkspaceFileController,
    entry: WorkspaceFileEntry,
) {
    val selected = entry.path in page.selected
    val accessible = !page.busy && entry.direct
    val select = page.selecting && !entry.isDirectory
    val description =
        when {
            entry.brokenLink -> "链接已失效。"
            entry.target != null -> "链接指向 ${entry.target}"
            entry.isDirectory -> "文件夹"
            entry.isRuleFile -> "规则文件"
            entry.isImage -> "图片"
            else -> entry.mimeType.ifBlank { "文件" }
        }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .hermesTonalSurface(if (selected) HermesSurfaceLevel.High else HermesSurfaceLevel.Low, MaterialTheme.shapes.large)
                .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (page.selecting && entry.direct) {
            Checkbox(
                checked = selected,
                enabled = accessible,
                onCheckedChange = { page.toggle(entry) },
                modifier = Modifier.semantics { stateDescription = if (selected) "已选择 ${entry.name}" else "未选择 ${entry.name}" },
            )
        } else {
            AppIcon(
                when {
                    entry.isDirectory -> AppIconName.Library
                    entry.isRuleFile -> AppIconName.Shield
                    entry.isImage -> AppIconName.Photo
                    else -> AppIconName.Doc
                },
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 10.dp),
            )
        }
        Column(
            Modifier
                .weight(1f)
                .heightIn(min = 56.dp)
                .clickable(
                    enabled = accessible,
                    role = Role.Button,
                    onClickLabel = if (select) "切换选择" else "打开",
                ) { if (select) page.toggle(entry) else page.open(entry) }
                .padding(vertical = 8.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(entry.name, style = MaterialTheme.typography.titleSmall)
            FileHint(
                listOfNotNull(
                    description,
                    formatArtifactSize(entry.sizeBytes).takeIf { !entry.isDirectory && entry.sizeKnown },
                    entry.modifiedAtMs.takeIf { it > 0L }?.let(::workspaceTimestamp),
                ).joinToString(" · "),
            )
        }
        if (!page.selecting && !entry.brokenLink) {
            HermesIconButton(AppIconName.More, "${entry.name} 的操作", { page.ask(FilePrompt.Actions(entry)) }, enabled = !page.busy)
        }
    }
}

@Composable
private fun SelectionReview(
    page: WorkspaceFileController,
    connectivity: ServiceIssue?,
) {
    val resources = LocalResources.current
    val entries = page.selected.values.toList()
    LazyColumn(
        Modifier.widthIn(max = 840.dp).fillMaxSize().testTag("workspace-review"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            FileScope(page, FileArea.Managed, null)
            FileFeedback(page, connectivity)
            Text("已选 ${entries.size} 项", style = MaterialTheme.typography.titleMedium)
            if (page.unknown.isNotEmpty()) FileHint("有 ${page.unknown.size} 项结果未确认。先核对原目录。")
        }
        items(entries, key = { phoneTextDigest(it.path) }) { entry ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(entry.path)
                (page.deferredFailures[entry.path]?.localizedMessage(resources) ?: page.failures[entry.path])?.let {
                    Text(it, color = MaterialTheme.colorScheme.error)
                }
                WorkspaceFileButton("移出选择", HermesButtonStyle.Text, !page.busy) { page.unselect(entry.path) }
                HorizontalDivider()
            }
        }
        item {
            FileActions {
                if (page.failures.isNotEmpty()) {
                    WorkspaceFileButton("核对原目录", enabled = !page.busy, click = page::verifySelection)
                }
                WorkspaceFileButton(
                    "删除 ${entries.size} 项",
                    HermesButtonStyle.Danger,
                    !page.busy && page.unknown.isEmpty(),
                ) { page.ask(FilePrompt.Remove(entries)) }
                WorkspaceFileButton("继续选择", HermesButtonStyle.Text, !page.busy, click = page::back)
            }
        }
    }
}

@Composable
internal fun ArtifactDiscoveryCard(
    artifact: TrackedArtifact,
    onOpen: () -> Unit,
    onViewHistory: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier.fillMaxWidth().hermesTonalSurface(HermesSurfaceLevel.Standard, MaterialTheme.shapes.large).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AppIcon(
                when (artifact.kind) {
                    ArtifactFilterKind.IMAGE -> AppIconName.Photo
                    ArtifactFilterKind.LINK -> AppIconName.Browser
                    else -> AppIconName.Doc
                },
                tint = scheme.primary,
            )
            Spacer(Modifier.width(8.dp))
            Text(artifact.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (artifact.isCardVisible) {
                HermesIconButton(AppIconName.Close, "隐藏 ${artifact.title}，有新版本时恢复", onDismiss, enabled = enabled)
            }
        }
        FileHint(artifact.provenanceSummary)
        FileActions {
            WorkspaceFileButton(
                if (artifact.path == null) "打开链接" else "查看当前文件",
                enabled = enabled,
                click = onOpen,
            )
            WorkspaceFileButton("版本记录 ${artifact.latestVersionNumber}", HermesButtonStyle.Text, enabled, click = onViewHistory)
            if (!artifact.isCardVisible) {
                WorkspaceFileButton("恢复显示", HermesButtonStyle.Text, enabled, click = onDismiss)
            }
        }
    }
}

internal fun workspaceTimestamp(value: Long): String =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(value))
