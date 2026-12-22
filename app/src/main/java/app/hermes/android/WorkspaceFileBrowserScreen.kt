package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Immutable
internal data class WorkspaceFileBrowserUiState(
    val serverLabel: String = "本机",
    val serverOrigin: String = "",
    val profile: String = "default",
    val sessionId: String? = null,
    val listing: WorkspaceDirectoryListing? = null,
    val openedTextFile: WorkspaceFileTextContent? = null,
    val trackedArtifacts: List<TrackedArtifact> = emptyList(),
    val reportPreflight: WorkspaceReportExportPreflight? = null,
    val loading: Boolean = false,
    val saving: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun WorkspaceFileBrowserScreen(
    state: WorkspaceFileBrowserUiState,
    isSplitPane: Boolean = false,
    onRefresh: () -> Unit = {},
    onOpenDirectory: (String) -> Unit = {},
    onNavigateUp: () -> Unit = {},
    onOpenFile: (WorkspaceFileEntry) -> Unit = {},
    onCloseEditor: () -> Unit = {},
    onSaveTextFile: (path: String, text: String) -> Unit = { _, _ -> },
    onCreateFolder: (parentPath: String, name: String) -> Unit = { _, _ -> },
    onRenameEntry: (fromPath: String, newName: String) -> Unit = { _, _ -> },
    onDeleteEntries: (List<String>) -> Unit = {},
    onDownloadEntry: (WorkspaceFileEntry) -> Unit = {},
    onTriggerUpload: (directoryPath: String) -> Unit = {},
    onExportReport: (sourcePath: String, format: String) -> Unit = { _, _ -> },
    onAttachToChat: (WorkspaceFileEntry) -> Unit = {},
    onDismissArtifact: (sessionId: String, slug: String) -> Unit = { _, _ -> },
    onOpenArtifact: (TrackedArtifact) -> Unit = {},
    onBack: () -> Unit = {},
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val listing = state.listing

    var searchQuery by rememberSaveable { mutableStateOf("") }
    var sortOrder by rememberSaveable { mutableStateOf(WorkspaceFileSortOrder.NAME_ASC) }
    var showHidden by rememberSaveable { mutableStateOf(false) }
    var multiSelectMode by rememberSaveable { mutableStateOf(false) }
    var selectedPaths by remember { mutableStateOf(emptySet<String>()) }
    var activeTab by rememberSaveable { mutableStateOf(0) } // 0 = Files, 1 = Artifacts
    var artifactFilter by rememberSaveable { mutableStateOf(ArtifactFilterKind.ALL) }
    var showMkdirDialog by rememberSaveable { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<WorkspaceFileEntry?>(null) }
    var deleteConfirmPaths by remember { mutableStateOf<List<String>?>(null) }
    var historyArtifact by remember { mutableStateOf<TrackedArtifact?>(null) }

    BackHandler(enabled = !isSplitPane) {
        when {
            state.openedTextFile != null -> onCloseEditor()
            multiSelectMode -> {
                multiSelectMode = false
                selectedPaths = emptySet()
            }
            listing?.parentPath != null -> onNavigateUp()
            else -> onBack()
        }
    }

    val rootModifier =
        if (isSplitPane) {
            Modifier.fillMaxSize().background(scheme.surface)
        } else {
            Modifier
                .fillMaxSize()
                .background(scheme.surface)
                .statusBarsPadding()
                .navigationBarsPadding()
                .displayCutoutPadding()
        }

    Column(modifier = rootModifier) {
        if (!isSplitPane) {
            HermesPageTopBar(
                title = "工作区文件与成果",
                onBack = onBack,
                action = {
                    if (activeTab == 0 && listing != null && state.openedTextFile == null) {
                        HermesIconButton(
                            icon = AppIconName.Add,
                            contentDescription = "新建文件夹",
                            onClick = { showMkdirDialog = true },
                        )
                    }
                    HermesIconButton(
                        icon = AppIconName.Refresh,
                        contentDescription = "刷新文件列表",
                        onClick = onRefresh,
                        enabled = !state.loading,
                    )
                },
            )
        }

        // Provenance header: Server + Agent + Path
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .hermesTonalSurface(HermesSurfaceLevel.Low, RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = "${state.serverLabel} · Agent: ${state.profile}",
                style = MaterialTheme.typography.labelMedium,
                color = scheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = state.openedTextFile?.path ?: listing?.path?.ifBlank { "工作区根目录" } ?: "加载中…",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                fontFamily = FontFamily.Monospace,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (state.openedTextFile == null) {
            Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                HermesSegmentedControl(
                    options = listOf("文件浏览", "成果版本 (${state.trackedArtifacts.size})"),
                    selectedIndex = activeTab,
                    onSelect = { activeTab = it },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        if (!state.error.isNullOrBlank()) {
            WorkspaceBanner(
                text = state.error,
                containerColor = semantic.dangerContainer,
                contentColor = semantic.onDangerContainer,
            )
        } else if (!state.notice.isNullOrBlank()) {
            WorkspaceBanner(
                text = state.notice,
                containerColor = semantic.successContainer,
                contentColor = semantic.onSuccessContainer,
            )
        }

        when {
            state.openedTextFile != null -> {
                WorkspaceInlineTextEditor(
                    file = state.openedTextFile,
                    saving = state.saving,
                    reportPreflight = state.reportPreflight,
                    onSave = { updatedText -> onSaveTextFile(state.openedTextFile.path, updatedText) },
                    onExportReport = { fmt -> onExportReport(state.openedTextFile.path, fmt) },
                    onClose = onCloseEditor,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
            activeTab == 0 -> {
                // Search & action toolbar
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    placeholder = { Text("搜索文件名、路径或类型…") },
                    singleLine = true,
                )

                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (listing?.parentPath != null) {
                        HermesFilterChip(
                            label = "上一级",
                            selected = false,
                            onClick = onNavigateUp,
                        )
                    }
                    if (listing != null) {
                        HermesFilterChip(
                            label = "上传文件",
                            selected = false,
                            onClick = { onTriggerUpload(listing.path) },
                        )
                    }
                    HermesFilterChip(
                        label = if (multiSelectMode) "退出多选 (${selectedPaths.size})" else "多选",
                        selected = multiSelectMode,
                        onClick = {
                            multiSelectMode = !multiSelectMode
                            if (!multiSelectMode) selectedPaths = emptySet()
                        },
                    )
                    WorkspaceFileSortOrder.entries.forEach { order ->
                        HermesFilterChip(
                            label = order.label,
                            selected = sortOrder == order,
                            onClick = { sortOrder = order },
                        )
                    }
                    HermesFilterChip(
                        label = if (showHidden) "含隐藏文件" else "仅可见文件",
                        selected = showHidden,
                        onClick = { showHidden = !showHidden },
                    )
                }

                if (multiSelectMode && selectedPaths.isNotEmpty()) {
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp)
                                .hermesTonalSurface(HermesSurfaceLevel.High, RoundedCornerShape(14.dp))
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "已选 ${selectedPaths.size} 项",
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.weight(1f),
                        )
                        HermesButton(
                            text = "批量删除",
                            style = HermesButtonStyle.Danger,
                            onClick = { deleteConfirmPaths = selectedPaths.toList() },
                        )
                    }
                }

                val entries =
                    remember(listing, searchQuery, sortOrder, showHidden) {
                        filterAndSortWorkspaceEntries(
                            entries = listing?.entries.orEmpty(),
                            query = searchQuery,
                            sortOrder = sortOrder,
                            showHidden = showHidden,
                        )
                    }

                RefreshableContent(
                    refreshing = state.loading,
                    onRefresh = onRefresh,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                ) {
                    if (entries.isEmpty() && !state.loading) {
                        Box(
                            modifier = Modifier.fillMaxSize().padding(32.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (searchQuery.isBlank()) "当前目录为空" else "未找到匹配文件",
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(entries, key = { it.path }) { entry ->
                                val isSelected = entry.path in selectedPaths
                                WorkspaceFileRowCard(
                                    entry = entry,
                                    multiSelectMode = multiSelectMode,
                                    selected = isSelected,
                                    onClick = {
                                        if (multiSelectMode) {
                                            selectedPaths =
                                                if (isSelected) selectedPaths - entry.path else selectedPaths + entry.path
                                        } else if (entry.isDirectory) {
                                            onOpenDirectory(entry.path)
                                        } else {
                                            onOpenFile(entry)
                                        }
                                    },
                                    onDownload = { onDownloadEntry(entry) },
                                    onRename = { renameTarget = entry },
                                    onDelete = { deleteConfirmPaths = listOf(entry.path) },
                                    onAttach = { onAttachToChat(entry) },
                                )
                            }
                        }
                    }
                }
            }
            else -> {
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ArtifactFilterKind.entries.forEach { kind ->
                        HermesFilterChip(
                            label = kind.label,
                            selected = artifactFilter == kind,
                            onClick = { artifactFilter = kind },
                        )
                    }
                }
                val filteredArtifacts =
                    remember(state.trackedArtifacts, artifactFilter) {
                        state.trackedArtifacts.filter {
                            artifactFilter == ArtifactFilterKind.ALL || it.kind == artifactFilter
                        }
                    }
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (filteredArtifacts.isEmpty()) {
                        item(key = "empty_artifacts") {
                            Text(
                                text = "当前还没有已发现的成果版本",
                                color = scheme.onSurfaceVariant,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    } else {
                        items(filteredArtifacts, key = { "${it.sessionId}:${it.slug}" }) { artifact ->
                            ArtifactDiscoveryCard(
                                artifact = artifact,
                                onOpen = { onOpenArtifact(artifact) },
                                onViewHistory = { historyArtifact = artifact },
                                onDismiss = { onDismissArtifact(artifact.sessionId, artifact.slug) },
                            )
                        }
                    }
                }
            }
        }
    }

    if (showMkdirDialog && listing != null) {
        var folderName by rememberSaveable { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showMkdirDialog = false },
            title = { Text("新建文件夹") },
            text = {
                OutlinedTextField(
                    value = folderName,
                    onValueChange = { folderName = it },
                    label = { Text("文件夹名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = isSafeWorkspaceLeafName(folderName),
                    onClick = {
                        showMkdirDialog = false
                        onCreateFolder(listing.path, folderName.trim())
                    },
                ) { Text("创建") }
            },
            dismissButton = {
                TextButton(onClick = { showMkdirDialog = false }) { Text("取消") }
            },
        )
    }

    renameTarget?.let { target ->
        var newName by remember(target.path) { mutableStateOf(target.name) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("重命名") },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text("新名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = isSafeWorkspaceLeafName(newName) && newName.trim() != target.name,
                    onClick = {
                        renameTarget = null
                        onRenameEntry(target.path, newName.trim())
                    },
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("取消") }
            },
        )
    }

    deleteConfirmPaths?.let { paths ->
        AlertDialog(
            onDismissRequest = { deleteConfirmPaths = null },
            title = { Text("确认删除 (${paths.size})") },
            text = {
                Text(
                    "将从 ${state.serverLabel} (${state.profile}) 永久删除以下项目：\n" +
                        paths.take(5).joinToString("\n") { "• ${workspaceFileBasename(it)}" } +
                        if (paths.size > 5) "\n… 等共 ${paths.size} 项" else "",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteConfirmPaths = null
                        selectedPaths = selectedPaths - paths.toSet()
                        onDeleteEntries(paths)
                    },
                ) { Text("删除", color = semantic.danger) }
            },
            dismissButton = {
                TextButton(onClick = { deleteConfirmPaths = null }) { Text("取消") }
            },
        )
    }

    historyArtifact?.let { artifact ->
        ArtifactVersionHistoryDialog(
            artifact = artifact,
            onOpen = {
                historyArtifact = null
                onOpenArtifact(artifact)
            },
            onDismiss = { historyArtifact = null },
        )
    }
}

@Composable
private fun WorkspaceFileRowCard(
    entry: WorkspaceFileEntry,
    multiSelectMode: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onDownload: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onAttach: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .hermesTonalSurface(
                    if (selected) HermesSurfaceLevel.High else HermesSurfaceLevel.Low,
                    RoundedCornerShape(16.dp),
                ).clickable(onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (multiSelectMode) {
                Checkbox(checked = selected, onCheckedChange = { onClick() })
                Spacer(Modifier.width(4.dp))
            } else {
                AppIcon(
                    name =
                        when {
                            entry.isDirectory -> AppIconName.Library
                            entry.isImage -> AppIconName.Photo
                            entry.isRuleFile -> AppIconName.Shield
                            else -> AppIconName.Doc
                        },
                    tint = if (entry.isDirectory) scheme.primary else scheme.onSurfaceVariant,
                    size = 20.dp,
                )
                Spacer(Modifier.width(10.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val meta =
                    buildList {
                        if (entry.isDirectory) {
                            add("目录")
                        } else {
                            add(formatArtifactSize(entry.sizeBytes))
                            if (entry.mimeType.isNotBlank()) add(entry.mimeType)
                        }
                        if (entry.isRuleFile) add("规则指令")
                    }.joinToString(" · ")
                Text(
                    text = meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (!multiSelectMode) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!entry.isDirectory) {
                    TextButton(onClick = onDownload) { Text("下载") }
                    TextButton(onClick = onAttach) { Text("引用到对话") }
                }
                TextButton(onClick = onRename) { Text("重命名") }
                TextButton(onClick = onDelete) { Text("删除") }
            }
        }
    }
}

@Composable
private fun WorkspaceInlineTextEditor(
    file: WorkspaceFileTextContent,
    saving: Boolean,
    reportPreflight: WorkspaceReportExportPreflight?,
    onSave: (String) -> Unit,
    onExportReport: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var draft by remember(file.path, file.text) { mutableStateOf(file.text) }
    val modified = draft != file.text
    val isMarkdown = file.path.endsWith(".md", ignoreCase = true) || file.path.endsWith(".markdown", ignoreCase = true)
    Column(
        modifier = modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (file.truncated) {
            Text(
                text = "文件较大（${formatArtifactSize(file.byteSize)}），当前仅展示前段，请下载完整文件后再编辑。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HermesButton(
                text = "返回列表",
                style = HermesButtonStyle.Tonal,
                onClick = onClose,
            )
            HermesButton(
                text = if (saving) "保存中…" else "保存修改",
                enabled = !file.truncated && !file.binary && modified && !saving,
                onClick = { onSave(draft) },
            )
            if (isMarkdown && reportPreflight?.supported == true) {
                reportPreflight.formats.filter { it.available && it.format in setOf("docx", "pdf") }.forEach { fmt ->
                    HermesButton(
                        text = "导出 ${fmt.format.uppercase()}",
                        style = HermesButtonStyle.Tonal,
                        onClick = { onExportReport(fmt.format) },
                    )
                }
            }
        }
        OutlinedTextField(
            value = draft,
            onValueChange = { if (!file.truncated && !file.binary) draft = it },
            modifier = Modifier.weight(1f).fillMaxWidth(),
            readOnly = file.truncated || file.binary,
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        )
    }
}

/**
 * In-chat automatic Artifact discovery card supporting provenance display,
 * version indicator, version history sheet, and persistent dismiss-until-rewritten action.
 */
@Composable
internal fun ArtifactDiscoveryCard(
    artifact: TrackedArtifact,
    onOpen: () -> Unit,
    onViewHistory: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .hermesTonalSurface(HermesSurfaceLevel.Standard, RoundedCornerShape(16.dp))
                .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AppIcon(
                name =
                    when (artifact.kind) {
                        ArtifactFilterKind.IMAGE -> AppIconName.Photo
                        ArtifactFilterKind.LINK -> AppIconName.Browser
                        else -> AppIconName.Doc
                    },
                tint = scheme.primary,
                size = 20.dp,
            )
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = artifact.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "v${artifact.latestVersionNumber} · ${artifact.provenanceSummary}",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            HermesIconButton(
                icon = AppIconName.Close,
                contentDescription = "关闭成果卡片（文件重写时将自动重新提示）",
                compact = true,
                onClick = onDismiss,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HermesButton(text = "查看", style = HermesButtonStyle.Tonal, onClick = onOpen)
            HermesButton(
                text = "版本历史 (${artifact.versions.size})",
                style = HermesButtonStyle.Text,
                onClick = onViewHistory,
            )
        }
    }
}

@Composable
private fun ArtifactVersionHistoryDialog(
    artifact: TrackedArtifact,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
) {
    val formatter = remember { DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${artifact.title} · 版本历史 (${artifact.versions.size}/$MAX_VERSIONS_PER_ARTIFACT)") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "来源: ${artifact.provenanceSummary}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                artifact.versions.asReversed().forEach { v ->
                    val time = formatter.format(Instant.ofEpochMilli(v.timestampMs))
                    val size = v.sizeBytes?.let { " · ${formatArtifactSize(it)}" }.orEmpty()
                    Text(
                        text = "v${v.versionNumber} · $time$size · ${v.summary.ifBlank { v.sourceKind.wireValue }}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onOpen) { Text("打开最新版本") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

@Composable
private fun WorkspaceBanner(
    text: String,
    containerColor: androidx.compose.ui.graphics.Color,
    contentColor: androidx.compose.ui.graphics.Color,
) {
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(containerColor)
                .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(text = text, color = contentColor, style = MaterialTheme.typography.bodySmall)
    }
}
