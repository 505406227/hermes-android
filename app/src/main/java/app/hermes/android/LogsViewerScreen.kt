package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesEmptyStateArt
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.launch

@Immutable
internal data class LogsViewerUiState(
    val selectedFile: ServerLogFile = ServerLogFile.AGENT,
    val levelFilter: LogLevelFilter = LogLevelFilter.ALL,
    val componentFilter: String? = null,
    val searchQuery: String = "",
    val liveFollow: Boolean = true,
    val entries: List<ParsedLogEntry> = emptyList(),
    val availableComponents: List<String> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val queryRevision: Long = 0,
)

internal fun LogsViewerUiState.changeLogFilter(
    file: ServerLogFile = selectedFile,
    level: LogLevelFilter = levelFilter,
    component: String? = componentFilter,
    search: String = searchQuery,
    refresh: Boolean = false,
): LogsViewerUiState {
    val switching = selectedFile != file
    if (!refresh && !switching && level == levelFilter && component == componentFilter && search == searchQuery) return this
    return copy(
        selectedFile = file,
        levelFilter = level,
        componentFilter = if (switching) null else component,
        searchQuery = if (switching) "" else search,
        entries = if (refresh && !switching) entries else emptyList(),
        availableComponents = if (switching) emptyList() else availableComponents,
        loading = true,
        error = null,
        queryRevision = queryRevision + 1,
    )
}

internal fun Result<LogBatchResult>.deniedLogAccess(): Boolean {
    val failure = exceptionOrNull() as? ApiException
    return failure?.httpCode == 401 || failure?.httpCode == 403
}

internal fun LogsViewerUiState.acceptLogResult(
    query: LogsViewerUiState,
    result: Result<LogBatchResult>,
    silent: Boolean,
): LogsViewerUiState {
    if (query.queryRevision != queryRevision) return this
    if (result.deniedLogAccess()) {
        return copy(
            liveFollow = false,
            entries = emptyList(),
            availableComponents = emptyList(),
            loading = false,
            error = "当前无法访问日志，请检查权限后刷新",
        )
    }
    if (silent && !liveFollow) return this
    val batch = result.getOrElse { return if (silent) this else copy(loading = false, error = it.message ?: "无法读取日志") }
    if (batch.file != selectedFile) return copy(loading = false, error = "日志来源已改变，请刷新")
    val components =
        if (componentFilter == null) {
            batch.availableComponents
        } else {
            (availableComponents + batch.availableComponents + componentFilter).distinct().sorted()
        }
    return copy(
        entries = filterLogEntriesLocally(batch.entries, levelFilter, componentFilter, searchQuery),
        availableComponents = components,
        loading = false,
        error = null,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun LogsViewerScreen(
    state: LogsViewerUiState,
    isSplitPane: Boolean = false,
    onSelectFile: (ServerLogFile) -> Unit = {},
    onSelectLevel: (LogLevelFilter) -> Unit = {},
    onSelectComponent: (String?) -> Unit = {},
    onSearchChange: (String) -> Unit = {},
    onToggleLiveFollow: (Boolean) -> Unit = {},
    onRefresh: () -> Unit = {},
    onCopyRedacted: (String) -> Unit = {},
    onShareRedacted: (String) -> Unit = {},
    onExportRedacted: (filename: String, content: String) -> Unit = { _, _ -> },
    onAnalyzeWithAi: (promptDraft: String) -> Unit = {},
    onOpenFailedTask: (taskRef: String) -> Unit = {},
    onBack: () -> Unit = {},
) {
    SelfAppControlGuard.ProtectScreen()
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    BackHandler(enabled = !isSplitPane, onBack = onBack)

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val showJumpToLatest by remember(state.entries.size) {
        derivedStateOf {
            val total = state.entries.size
            if (total == 0) {
                false
            } else {
                val lastVisible =
                    listState.layoutInfo.visibleItemsInfo
                        .lastOrNull()
                        ?.index ?: 0
                lastVisible < total - 2
            }
        }
    }

    LaunchedEffect(state.entries.size, state.liveFollow) {
        if (state.liveFollow && state.entries.isNotEmpty()) {
            listState.scrollToItem(state.entries.lastIndex)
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
                title = "日志查看器",
                onBack = onBack,
                action = {
                    HermesIconButton(
                        icon = AppIconName.Refresh,
                        contentDescription = "刷新日志",
                        onClick = onRefresh,
                        enabled = !state.loading,
                    )
                },
            )
        }

        // Source chips: all 8 server log files + local Android logs
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ServerLogFile.entries.forEach { file ->
                HermesFilterChip(
                    label = file.displayName,
                    selected = file == state.selectedFile,
                    onClick = { onSelectFile(file) },
                )
            }
        }

        // Level filter chips: ALL | DEBUG | INFO | WARNING | ERROR
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            LogLevelFilter.entries.forEach { level ->
                HermesFilterChip(
                    label = level.label,
                    selected = level == state.levelFilter,
                    onClick = { onSelectLevel(level) },
                )
            }
        }

        // Component filter chips (auto-discovered from entries)
        if (state.availableComponents.isNotEmpty()) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                HermesFilterChip(
                    label = "全部组件",
                    selected = state.componentFilter == null,
                    onClick = { onSelectComponent(null) },
                )
                state.availableComponents.forEach { comp ->
                    HermesFilterChip(
                        label = comp,
                        selected = state.componentFilter == comp,
                        onClick = { onSelectComponent(comp) },
                    )
                }
            }
        }

        // Search input + Live follow toggle
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val searchFocus = LocalFocusManager.current
            CatalogSearchBar(
                query = state.searchQuery,
                onQueryChange = onSearchChange,
                placeholder = if (state.selectedFile.isLocal) "筛选本机日志" else "搜索服务端日志",
                modifier = Modifier.weight(1f),
                inputModifier = Modifier.testTag("logs-search"),
                onSearch = { searchFocus.clearFocus() },
            )
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("实时", fontSize = 10.sp, color = scheme.onSurfaceVariant)
                Switch(
                    checked = state.liveFollow,
                    onCheckedChange = onToggleLiveFollow,
                    colors = hermesSwitchColors(LocalPalette.current),
                )
            }
        }
        Text(
            text = if (state.selectedFile.isLocal) "关键词仅在本机筛选。" else "停止输入后，关键词会自动发到当前服务器查询。",
            modifier = Modifier.padding(horizontal = 12.dp),
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
        )

        // Action bar: Copy / Share / Export / AI Analyze (all fail-closed redacted!)
        FlowRow(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val hasLines = state.entries.isNotEmpty()
            HermesButton(
                text = "复制",
                style = HermesButtonStyle.Tonal,
                leadingIcon = AppIconName.Copy,
                enabled = hasLines,
                onClick = {
                    val text = state.entries.joinToString("\n") { it.rawLine }
                    onCopyRedacted(LocalLogRedactor.redactFailClosed(text, includeBanner = true))
                },
            )
            HermesButton(
                text = "分享",
                style = HermesButtonStyle.Tonal,
                leadingIcon = AppIconName.Share,
                enabled = hasLines,
                onClick = {
                    val text = state.entries.joinToString("\n") { it.rawLine }
                    onShareRedacted(LocalLogRedactor.redactFailClosed(text, includeBanner = true))
                },
            )
            HermesButton(
                text = "导出",
                style = HermesButtonStyle.Tonal,
                leadingIcon = AppIconName.Download,
                enabled = hasLines,
                onClick = {
                    val text = state.entries.joinToString("\n") { it.rawLine }
                    onExportRedacted(
                        "hermes-${state.selectedFile.wireKey}-redacted.log",
                        LocalLogRedactor.redactFailClosed(text, includeBanner = true),
                    )
                },
            )
            HermesButton(
                text = "AI 分析",
                style = HermesButtonStyle.Primary,
                leadingIcon = AppIconName.Sparkle,
                enabled = hasLines,
                onClick = {
                    val focus =
                        state.entries
                            .filter { it.level == LogLevelFilter.ERROR || it.level == LogLevelFilter.WARNING }
                            .ifEmpty { state.entries }
                            .takeLast(60)
                    onAnalyzeWithAi(formatLogEntriesForAiAnalysis(state.selectedFile, focus))
                },
            )
        }

        if (!state.error.isNullOrBlank()) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(semantic.dangerContainer)
                        .padding(10.dp),
            ) {
                Text(state.error, color = semantic.onDangerContainer, fontSize = 12.sp)
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            RefreshableContent(
                refreshing = state.loading,
                onRefresh = onRefresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                if (state.loading && state.entries.isEmpty()) {
                    HermesShimmerList(
                        count = 6,
                        lines = 2,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                } else if (state.entries.isEmpty()) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
                    ) {
                        HermesEmptyStateArt(size = 96.dp)
                        Text("当前筛选条件下暂无日志记录", color = scheme.onSurfaceVariant, fontSize = 13.sp)
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(items = state.entries, key = { "${state.selectedFile.wireKey}:${it.index}" }) { entry ->
                            LogEntryCard(
                                entry = entry,
                                onOpenFailedTask = onOpenFailedTask,
                            )
                        }
                    }
                }
            }

            if (showJumpToLatest) {
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.BottomEnd)
                            .padding(16.dp),
                ) {
                    HermesButton(
                        text = "跳至最新",
                        style = HermesButtonStyle.Primary,
                        onClick = {
                            scope.launch {
                                if (state.entries.isNotEmpty()) {
                                    listState.animateScrollToItem(state.entries.lastIndex)
                                }
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun LogEntryCard(
    entry: ParsedLogEntry,
    onOpenFailedTask: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val (levelBg, levelFg) =
        when (entry.level) {
            LogLevelFilter.ERROR -> semantic.dangerContainer to semantic.onDangerContainer
            LogLevelFilter.WARNING -> semantic.warningContainer to semantic.onWarningContainer
            LogLevelFilter.INFO -> scheme.primaryContainer to scheme.onPrimaryContainer
            LogLevelFilter.DEBUG,
            LogLevelFilter.ALL,
            -> scheme.surfaceContainerHigh to scheme.onSurfaceVariant
        }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(scheme.surfaceContainerLow)
                .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier =
                    Modifier
                        .clip(CircleShape)
                        .background(levelBg, CircleShape)
                        .padding(horizontal = 6.dp, vertical = 1.dp),
            ) {
                Text(entry.level.label, color = levelFg, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            }
            if (!entry.component.isNullOrBlank()) {
                Text(
                    text = entry.component,
                    color = scheme.primary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            if (!entry.timestamp.isNullOrBlank()) {
                Text(
                    text = entry.timestamp,
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall.tabular(),
                )
            }
        }
        Text(
            text = entry.message,
            color = scheme.onSurface,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            lineHeight = 16.sp,
        )
        if (!entry.relatedTaskRef.isNullOrBlank()) {
            Text(
                text = "查看关联任务 / 会话: ${entry.relatedTaskRef} →",
                color = scheme.primary,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clickable { onOpenFailedTask(entry.relatedTaskRef) }.padding(vertical = 2.dp),
            )
        }
    }
}
