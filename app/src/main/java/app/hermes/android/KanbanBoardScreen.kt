package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesEmptyStateArt
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.hermesChevron
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal val KANBAN_ALLOWED_CREATE_FIELDS: Set<String> =
    setOf(
        "title",
        "body",
        "assignee",
        "priority",
        "triage",
        "model_override",
        "provider_override",
        "reasoning_effort",
    )

internal val KANBAN_ALLOWED_PATCH_FIELDS: Set<String> =
    setOf(
        "status",
        "assignee",
        "priority",
        "title",
        "body",
        "block_reason",
        "summary",
        "model_override",
        "provider_override",
        "clear_model_override",
        "reasoning_effort",
        "clear_reasoning_effort",
    )

internal val KANBAN_FORBIDDEN_FIELDS: Set<String> =
    setOf(
        "workspace_path",
        "workspace_kind",
        "skills",
        "project_id",
        "stored_path",
    )

private val kanbanDefaultColumns = listOf("backlog", "in_progress", "review", "done")

internal fun resolveVisibleKanbanColumns(snapshot: KanbanBoardSnapshot): List<String> =
    if (snapshot.columns.isNotEmpty()) {
        snapshot.columns.distinct()
    } else if (snapshot.tasksByColumn.isNotEmpty()) {
        snapshot.tasksByColumn.keys.toList()
    } else {
        kanbanDefaultColumns
    }

internal fun kanbanColumnDisplayLabel(column: String): String =
    when (column.trim().lowercase()) {
        "backlog", "todo", "pending", "queued", "triage" -> "待处理"
        "in_progress", "doing", "running", "active" -> "进行中"
        "review", "in_review", "qa", "verify" -> "待验收"
        "done", "completed", "closed" -> "已完成"
        "blocked" -> "已阻塞"
        else -> column.trim().ifEmpty { "未分类" }
    }

internal fun nextKanbanColumn(
    columns: List<String>,
    currentStatus: String,
): String? {
    val idx = columns.indexOfFirst { it.equals(currentStatus, ignoreCase = true) }
    if (idx < 0 || idx >= columns.lastIndex) return null
    return columns[idx + 1]
}

internal fun kanbanPriorityLabel(priority: Int): String =
    when {
        priority >= 3 -> "紧急"
        priority == 2 -> "高"
        priority == 1 -> "中"
        else -> "普通"
    }

internal fun kanbanPriorityTone(priority: Int): HermesBadgeTone =
    when {
        priority >= 3 -> HermesBadgeTone.Danger
        priority == 2 -> HermesBadgeTone.Warning
        priority == 1 -> HermesBadgeTone.Primary
        else -> HermesBadgeTone.Neutral
    }

internal fun sanitizeKanbanText(raw: String): String = sanitizeMaintenanceDisplayText(raw)

internal fun validateKanbanTaskDraft(
    draft: KanbanTaskWriteDraft,
    authorizedProfiles: Set<String> = emptySet(),
): String? {
    val cleanTitle = draft.title.trim()
    if (cleanTitle.isEmpty() || cleanTitle.codePointCount(0, cleanTitle.length) > 200) {
        return "任务标题须为 1 至 200 字"
    }
    if (draft.body.codePointCount(0, draft.body.length) > 10_000) {
        return "任务说明最多 10000 字"
    }
    if (draft.priority !in 0..3) {
        return "优先级超出有效范围"
    }
    val assignee = draft.assignee?.trim()?.takeIf(String::isNotEmpty)
    if (assignee != null) {
        if (!nativeProfileName.matches(assignee)) {
            return "指派 Bot 名称格式无效"
        }
        if (authorizedProfiles.isNotEmpty() && assignee !in authorizedProfiles) {
            return "所选 Bot 不在当前账号已授权列表中"
        }
    }
    val effort = draft.reasoningEffort?.trim()?.takeIf(String::isNotEmpty)
    if (effort != null && effort !in allowedReasoningEfforts) {
        return "不支持的推理档位"
    }
    val model = draft.modelOverride?.trim()?.takeIf(String::isNotEmpty)
    if (model != null && (model.any(Char::isISOControl) || model.length > 160)) {
        return "模型名称格式无效"
    }
    val provider = draft.providerOverride?.trim()?.takeIf(String::isNotEmpty)
    if (provider != null && (provider.any(Char::isISOControl) || '/' in provider || '\\' in provider)) {
        return "服务商名称格式无效"
    }
    return null
}

internal fun resolveKanbanMoveConflictMessage(
    httpCode: Int,
    blockReason: String?,
    fallback: String? = null,
): String {
    val cleanFallback = sanitizeKanbanText(fallback.orEmpty())
    val cleanReason = sanitizeKanbanText(blockReason.orEmpty())
    val conflictReason = cleanFallback.ifBlank { cleanReason }
    return when {
        httpCode == 409 && conflictReason.isNotBlank() -> "前置任务尚未完成：$conflictReason"
        httpCode == 409 -> "前置依赖未满足，暂不可移入目标列"
        cleanReason.isNotBlank() -> cleanReason
        cleanFallback.isNotBlank() -> cleanFallback
        else -> "状态流转失败，请刷新重试"
    }
}

internal fun shouldApplyKanbanDetailUpdate(
    activeTaskId: String?,
    requestTaskId: String,
    currentSeq: Int,
    requestSeq: Int,
): Boolean = activeTaskId == requestTaskId && currentSeq == requestSeq

internal fun buildSafeKanbanQuote(detail: KanbanTaskDetail): String {
    val title = sanitizeKanbanText(detail.card.title)
    val summary = sanitizeKanbanText(detail.fullSummary.ifBlank { detail.body })
    return buildString {
        append("关于看板任务「$title」（${kanbanColumnDisplayLabel(detail.card.status)}）：\n")
        if (summary.isNotBlank()) {
            append(summary.take(400))
            append("\n")
        }
        append("请帮我分析下一步推进方案。")
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun KanbanBoardScreen(
    snapshot: KanbanBoardSnapshot,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    isSplitSecondary: Boolean = false,
    authorizedBots: List<Pair<String, String>> = emptyList(),
    onSelectBoard: ((String) -> Unit)? = null,
    onRefresh: (() -> Unit)? = null,
    onLoadTaskDetail: (suspend (taskId: String) -> Result<KanbanTaskDetail>)? = null,
    onCreateTask: (suspend (KanbanTaskWriteDraft) -> Result<KanbanTaskCard>)? = null,
    onUpdateTask: (suspend (taskId: String, KanbanTaskWriteDraft) -> Result<KanbanTaskCard>)? = null,
    onMoveTask: (suspend (taskId: String, targetStatus: String) -> Result<KanbanTaskCard>)? = null,
    onReassignTask: (suspend (taskId: String, targetProfile: String) -> Result<KanbanTaskCard>)? = null,
    onAddComment: (suspend (taskId: String, body: String) -> Result<KanbanCommentItem>)? = null,
    onTerminateRun: (suspend (runId: String) -> Result<Unit>)? = null,
    onQuoteToChat: ((String) -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val columns = remember(snapshot) { resolveVisibleKanbanColumns(snapshot) }
    var selectedColumn by rememberSaveable(snapshot.activeBoardSlug) { mutableStateOf(columns.firstOrNull().orEmpty()) }
    LaunchedEffect(columns) {
        if (selectedColumn !in columns) selectedColumn = columns.firstOrNull().orEmpty()
    }

    var activeTaskId by rememberSaveable(snapshot.activeBoardSlug) { mutableStateOf<String?>(null) }
    var activeDetail by remember(snapshot.activeBoardSlug) { mutableStateOf<KanbanTaskDetail?>(null) }
    var detailRequestSeq by remember { mutableIntStateOf(0) }
    var detailLoading by remember(snapshot.activeBoardSlug) { mutableStateOf(false) }
    var detailError by remember(snapshot.activeBoardSlug) { mutableStateOf<String?>(null) }
    var boardNotice by remember { mutableStateOf<String?>(null) }
    var movingTaskIds by remember { mutableStateOf(emptySet<String>()) }
    var showCreateSheet by remember { mutableStateOf(false) }
    var editingDetail by remember { mutableStateOf<KanbanTaskDetail?>(null) }

    val botLabels = remember(authorizedBots) { authorizedBots.toMap() }
    val authorizedProfileSet = remember(authorizedBots) { authorizedBots.mapTo(mutableSetOf()) { it.first } }

    fun closeTaskDetail() {
        detailRequestSeq++
        activeTaskId = null
        activeDetail = null
        detailLoading = false
        detailError = null
    }

    fun openTask(card: KanbanTaskCard) {
        val reqSeq = ++detailRequestSeq
        activeTaskId = card.id
        activeDetail = KanbanTaskDetail(card = card)
        detailError = null
        boardNotice = null
        if (onLoadTaskDetail != null) {
            detailLoading = true
            scope.launch {
                val res = onLoadTaskDetail(card.id)
                if (!shouldApplyKanbanDetailUpdate(activeTaskId, card.id, detailRequestSeq, reqSeq)) return@launch
                detailLoading = false
                res
                    .onSuccess { loaded -> activeDetail = loaded }
                    .onFailure { err ->
                        detailError = sanitizeKanbanText(err.message.orEmpty()).ifBlank { "读取任务详情失败" }
                    }
            }
        } else {
            detailLoading = false
        }
    }

    fun moveCardTo(
        card: KanbanTaskCard,
        targetColumn: String,
    ) {
        val mover = onMoveTask ?: return
        if (card.id in movingTaskIds) return
        movingTaskIds = movingTaskIds + card.id
        boardNotice = null
        detailError = null
        scope.launch {
            val res = mover(card.id, targetColumn)
            movingTaskIds = movingTaskIds - card.id
            res
                .onSuccess { updated ->
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    if (activeTaskId == updated.id && activeDetail?.card?.id == updated.id) {
                        activeDetail = activeDetail?.copy(card = updated)
                    }
                }.onFailure { err ->
                    val code = (err as? ApiException)?.httpCode ?: 0
                    val msg = resolveKanbanMoveConflictMessage(code, card.blockReason, err.message)
                    if (activeTaskId == card.id) detailError = msg else boardNotice = msg
                }
        }
    }

    BackHandler(enabled = activeTaskId != null) {
        closeTaskDetail()
    }

    Column(
        modifier =
            modifier
                .fillMaxSize()
                .background(scheme.surface)
                .then(
                    if (!isSplitSecondary) {
                        Modifier.windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                    } else {
                        Modifier
                    },
                ).imePadding(),
    ) {
        // Standalone full-screen top bar; strictly omitted in split secondary pane!
        if (!isSplitSecondary) {
            HermesPageTopBar(
                title = if (activeTaskId != null) "任务详情" else "任务看板",
                onBack = {
                    if (activeTaskId != null) {
                        closeTaskDetail()
                    } else {
                        onBack()
                    }
                },
            ) {
                if (activeTaskId == null && onCreateTask != null) {
                    HermesIconButton(
                        icon = AppIconName.Add,
                        contentDescription = "新建任务",
                        onClick = { showCreateSheet = true },
                    )
                }
            }
        }

        if (!snapshot.error.isNullOrBlank()) {
            SettingsNoticeCard(
                text = sanitizeKanbanText(snapshot.error),
                tone = HermesBadgeTone.Danger,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }
        if (!boardNotice.isNullOrBlank() && activeTaskId == null) {
            SettingsNoticeCard(
                text = boardNotice.orEmpty(),
                tone = HermesBadgeTone.Warning,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }

        val currentDetail = activeDetail
        if (activeTaskId != null && currentDetail != null) {
            KanbanTaskDetailView(
                detail = currentDetail,
                columns = columns,
                loading = detailLoading,
                error = detailError,
                moving = currentDetail.card.id in movingTaskIds,
                isSplitSecondary = isSplitSecondary,
                authorizedBots = authorizedBots,
                onBackToList = { closeTaskDetail() },
                onMoveStatus = { nextStatus -> moveCardTo(currentDetail.card, nextStatus) },
                onRefreshDetail =
                    if (onLoadTaskDetail != null) {
                        {
                            val taskId = currentDetail.card.id
                            val reqSeq = ++detailRequestSeq
                            detailLoading = true
                            detailError = null
                            scope.launch {
                                val res = onLoadTaskDetail(taskId)
                                if (!shouldApplyKanbanDetailUpdate(activeTaskId, taskId, detailRequestSeq, reqSeq)) return@launch
                                detailLoading = false
                                res
                                    .onSuccess { activeDetail = it }
                                    .onFailure { err ->
                                        detailError = sanitizeKanbanText(err.message.orEmpty()).ifBlank { "刷新失败" }
                                    }
                            }
                        }
                    } else {
                        null
                    },
                onEditTask =
                    if (onUpdateTask != null) {
                        { editingDetail = currentDetail }
                    } else {
                        null
                    },
                onReassign =
                    if (onReassignTask != null) {
                        { profile ->
                            val taskId = currentDetail.card.id
                            val reqSeq = detailRequestSeq
                            scope.launch {
                                val res = onReassignTask(taskId, profile)
                                if (!shouldApplyKanbanDetailUpdate(activeTaskId, taskId, detailRequestSeq, reqSeq)) return@launch
                                res
                                    .onSuccess { updated ->
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        if (activeDetail?.card?.id == taskId) {
                                            activeDetail = activeDetail?.copy(card = updated)
                                        }
                                    }.onFailure { err ->
                                        detailError = sanitizeKanbanText(err.message.orEmpty()).ifBlank { "改派失败" }
                                    }
                            }
                        }
                    } else {
                        null
                    },
                onAddComment =
                    if (onAddComment != null) {
                        { text ->
                            val taskId = currentDetail.card.id
                            val reqSeq = detailRequestSeq
                            val res = onAddComment(taskId, text)
                            res.onSuccess { newComment ->
                                if (shouldApplyKanbanDetailUpdate(activeTaskId, taskId, detailRequestSeq, reqSeq) &&
                                    activeDetail?.card?.id == taskId
                                ) {
                                    activeDetail =
                                        activeDetail?.let { d ->
                                            d.copy(
                                                card = d.card.copy(commentCount = d.card.commentCount + 1),
                                                comments = d.comments + newComment,
                                            )
                                        }
                                }
                            }
                            res
                        }
                    } else {
                        null
                    },
                onTerminateRun =
                    if (onTerminateRun != null) {
                        { runId ->
                            val taskId = currentDetail.card.id
                            val reqSeq = detailRequestSeq
                            val res = onTerminateRun(runId)
                            res.onSuccess {
                                if (shouldApplyKanbanDetailUpdate(activeTaskId, taskId, detailRequestSeq, reqSeq) &&
                                    activeDetail?.card?.id == taskId
                                ) {
                                    activeDetail =
                                        activeDetail?.let { d ->
                                            d.copy(card = d.card.copy(activeRunId = null))
                                        }
                                }
                            }
                            res
                        }
                    } else {
                        null
                    },
                onQuoteToChat =
                    if (onQuoteToChat != null) {
                        { onQuoteToChat(buildSafeKanbanQuote(currentDetail)) }
                    } else {
                        null
                    },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        } else {
            // Board switcher (standalone full-screen only when >= 2 boards)
            if (!isSplitSecondary && snapshot.boards.size >= 2 && onSelectBoard != null) {
                LazyRow(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(snapshot.boards, key = { it.slug }) { board ->
                        HermesFilterChip(
                            label = board.name.ifBlank { board.slug },
                            selected = board.slug == snapshot.activeBoardSlug,
                            count = board.taskCount,
                            onClick = { onSelectBoard(board.slug) },
                        )
                    }
                }
            }

            RefreshableContent(
                refreshing = snapshot.loading,
                onRefresh = onRefresh,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) {
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val useMultiColumnBoard = !isSplitSecondary && maxWidth >= 600.dp && columns.size >= 2
                    if (useMultiColumnBoard) {
                        LazyRow(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(columns, key = { it }) { col ->
                                val colTasks = snapshot.tasksByColumn[col].orEmpty()
                                Column(
                                    modifier =
                                        Modifier
                                            .width(292.dp)
                                            .fillMaxHeight()
                                            .clip(RoundedCornerShape(16.dp))
                                            .background(scheme.surfaceContainer, RoundedCornerShape(16.dp))
                                            .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = kanbanColumnDisplayLabel(col),
                                            fontSize = 13.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = scheme.onSurface,
                                        )
                                        HermesTonalBadge(text = colTasks.size.toString(), tone = HermesBadgeTone.Neutral, tabular = true)
                                    }
                                    LazyColumn(
                                        modifier = Modifier.weight(1f).fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        if (colTasks.isEmpty() && snapshot.loading) {
                                            item(key = "shimmer-$col") {
                                                HermesShimmerList(count = 3, lines = 2)
                                            }
                                        } else if (colTasks.isEmpty()) {
                                            item(key = "empty-$col") {
                                                Text(
                                                    text = "暂无任务",
                                                    fontSize = 12.sp,
                                                    color = scheme.onSurfaceVariant,
                                                    modifier = Modifier.padding(12.dp),
                                                )
                                            }
                                        } else {
                                            items(colTasks, key = { it.id }) { card ->
                                                val nextCol = nextKanbanColumn(columns, card.status)
                                                KanbanTaskCardItem(
                                                    card = card,
                                                    botLabels = botLabels,
                                                    moving = card.id in movingTaskIds,
                                                    canAdvance = nextCol != null && onMoveTask != null,
                                                    nextColumnLabel = nextCol?.let(::kanbanColumnDisplayLabel),
                                                    onOpen = { openTask(card) },
                                                    onAdvance = { if (nextCol != null) moveCardTo(card, nextCol) },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        Column(modifier = Modifier.fillMaxSize()) {
                            // Column filter HermesFilterChip strip (+ split-pane "新建" entry so create stays reachable).
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                LazyRow(
                                    modifier = Modifier.weight(1f),
                                    contentPadding =
                                        PaddingValues(
                                            start = 16.dp,
                                            end = if (isSplitSecondary && onCreateTask != null) 8.dp else 16.dp,
                                        ),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    items(columns, key = { it }) { col ->
                                        val count = snapshot.tasksByColumn[col]?.size ?: 0
                                        HermesFilterChip(
                                            label = kanbanColumnDisplayLabel(col),
                                            selected = col == selectedColumn,
                                            count = count,
                                            onClick = { selectedColumn = col },
                                        )
                                    }
                                }
                                if (isSplitSecondary && onCreateTask != null) {
                                    HermesButton(
                                        text = "新建",
                                        onClick = { showCreateSheet = true },
                                        style = HermesButtonStyle.Tonal,
                                        leadingIcon = AppIconName.Add,
                                        modifier = Modifier.padding(end = 16.dp),
                                    )
                                }
                            }

                            val visibleTasks = snapshot.tasksByColumn[selectedColumn].orEmpty()
                            LazyColumn(
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (visibleTasks.isEmpty() && snapshot.loading) {
                                    item(key = "shimmer-col") {
                                        HermesShimmerList(count = 4, lines = 2)
                                    }
                                } else if (visibleTasks.isEmpty()) {
                                    item(key = "empty-col") {
                                        Column(
                                            modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            HermesEmptyStateArt(size = if (isSplitSecondary) 96.dp else 132.dp)
                                            Text(
                                                text = "「${kanbanColumnDisplayLabel(selectedColumn)}」还没有任务",
                                                fontSize = 12.sp,
                                                color = scheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                } else {
                                    items(visibleTasks, key = { it.id }) { card ->
                                        val nextCol = nextKanbanColumn(columns, card.status)
                                        KanbanTaskCardItem(
                                            card = card,
                                            botLabels = botLabels,
                                            moving = card.id in movingTaskIds,
                                            canAdvance = nextCol != null && onMoveTask != null,
                                            nextColumnLabel = nextCol?.let(::kanbanColumnDisplayLabel),
                                            onOpen = { openTask(card) },
                                            onAdvance = { if (nextCol != null) moveCardTo(card, nextCol) },
                                        )
                                    }
                                }
                                item(key = "bottom-spacer") { Spacer(Modifier.height(16.dp)) }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreateSheet && onCreateTask != null) {
        KanbanTaskEditorSheet(
            initialDetail = null,
            authorizedBots = authorizedBots,
            authorizedProfileSet = authorizedProfileSet,
            onSave = { draft ->
                val res = onCreateTask(draft)
                res.onSuccess { showCreateSheet = false }
                res.map {}
            },
            onDismiss = { showCreateSheet = false },
        )
    }

    val editTarget = editingDetail
    if (editTarget != null && onUpdateTask != null) {
        KanbanTaskEditorSheet(
            initialDetail = editTarget,
            authorizedBots = authorizedBots,
            authorizedProfileSet = authorizedProfileSet,
            onSave = { draft ->
                val res = onUpdateTask(editTarget.card.id, draft)
                res.onSuccess { updated ->
                    if (activeTaskId == updated.id && activeDetail?.card?.id == updated.id) {
                        activeDetail =
                            activeDetail?.copy(
                                card = updated,
                                body = draft.body,
                            )
                    }
                    editingDetail = null
                }
                res.map {}
            },
            onDismiss = { editingDetail = null },
        )
    }
}

@Composable
private fun KanbanTaskCardItem(
    card: KanbanTaskCard,
    botLabels: Map<String, String>,
    moving: Boolean,
    canAdvance: Boolean,
    onOpen: () -> Unit,
    onAdvance: () -> Unit,
    nextColumnLabel: String? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val running = !card.activeRunId.isNullOrBlank()
    val pulseAlpha =
        if (running && !reducedMotion) {
            val transition = rememberInfiniteTransition(label = "kanbanRunPulse")
            val animated by transition.animateFloat(
                initialValue = 0.4f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(750), RepeatMode.Reverse),
                label = "kanbanRunAlpha",
            )
            animated
        } else {
            1f
        }
    val safeTitle = remember(card.title) { sanitizeKanbanText(card.title) }
    val safePreview = remember(card.summaryPreview) { sanitizeKanbanText(card.summaryPreview) }
    val safeBlock = remember(card.blockReason) { card.blockReason?.let(::sanitizeKanbanText)?.takeIf(String::isNotBlank) }
    val assigneeLabel = card.assignee?.let { botLabels[it]?.ifBlank { it } ?: it }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(scheme.surfaceContainerLow, RoundedCornerShape(16.dp))
                .clickable(role = Role.Button, onClick = onOpen)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (running) {
                Box(
                    modifier =
                        Modifier
                            .size(8.dp)
                            .graphicsLayer { alpha = pulseAlpha }
                            .clip(CircleShape)
                            .background(LocalActionAccent.current, CircleShape)
                            .clearAndSetSemantics {},
                )
            }
            Text(
                text = safeTitle.ifBlank { "未命名任务" },
                modifier = Modifier.weight(1f),
                fontSize = 13.5.sp,
                lineHeight = 19.sp,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (card.priority > 0) {
                HermesTonalBadge(
                    text = kanbanPriorityLabel(card.priority),
                    tone = kanbanPriorityTone(card.priority),
                    tabular = false,
                )
            }
        }

        if (safePreview.isNotBlank()) {
            Text(
                text = safePreview,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = scheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (safeBlock != null) {
            Text(
                text = "阻塞：$safeBlock",
                fontSize = 11.sp,
                lineHeight = 15.sp,
                color = LocalHermesSemanticColors.current.warning,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (assigneeLabel != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f, fill = false),
                ) {
                    SmallAvatar(botKey = card.assignee, size = 20.dp)
                    Text(
                        text = assigneeLabel,
                        fontSize = 12.sp,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                Text(
                    text = "未指派",
                    fontSize = 12.sp,
                    color = scheme.onSurfaceVariant,
                )
            }
            if (card.commentCount > 0) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    AppIcon(
                        name = AppIconName.Comment,
                        size = 14.dp,
                        tint = scheme.onSurfaceVariant,
                    )
                    Text(
                        text = card.commentCount.toString(),
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            if (canAdvance) {
                HermesButton(
                    text = if (moving) "移动中" else nextColumnLabel?.let { "移至$it" } ?: "下一列",
                    onClick = onAdvance,
                    style = HermesButtonStyle.Tonal,
                    enabled = !moving,
                    maxLines = 2,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KanbanTaskDetailView(
    detail: KanbanTaskDetail,
    columns: List<String>,
    loading: Boolean,
    error: String?,
    moving: Boolean,
    isSplitSecondary: Boolean,
    authorizedBots: List<Pair<String, String>>,
    onBackToList: () -> Unit,
    onMoveStatus: (String) -> Unit,
    onRefreshDetail: (() -> Unit)?,
    onEditTask: (() -> Unit)?,
    onReassign: ((String) -> Unit)?,
    onAddComment: (suspend (String) -> Result<KanbanCommentItem>)?,
    onTerminateRun: (suspend (String) -> Result<Unit>)?,
    onQuoteToChat: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val card = detail.card
    val safeTitle = remember(card.title) { sanitizeKanbanText(card.title) }
    val safeBody = remember(detail.body) { sanitizeKanbanText(detail.body) }
    val safeSummary = remember(detail.fullSummary) { sanitizeKanbanText(detail.fullSummary) }
    val safeLog = remember(detail.runLogTail) { sanitizeKanbanText(detail.runLogTail) }
    val safeBlock = remember(card.blockReason) { card.blockReason?.let(::sanitizeKanbanText)?.takeIf(String::isNotBlank) }

    var commentDraft by remember(card.id) { mutableStateOf("") }
    var postingComment by remember(card.id) { mutableStateOf(false) }
    var commentError by remember(card.id) { mutableStateOf<String?>(null) }
    var confirmTerminate by remember(card.id) { mutableStateOf(false) }
    var terminating by remember(card.id) { mutableStateOf(false) }
    var terminateError by remember(card.id) { mutableStateOf<String?>(null) }

    RefreshableContent(
        refreshing = loading,
        onRefresh = onRefreshDetail,
        modifier = modifier,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (isSplitSecondary) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Start,
                ) {
                    HermesButton(
                        text = "返回列表",
                        onClick = onBackToList,
                        style = HermesButtonStyle.Text,
                        leadingIcon = AppIconName.Back,
                    )
                }
            }

            if (!error.isNullOrBlank()) {
                SettingsNoticeCard(text = error, tone = HermesBadgeTone.Danger)
            }
            if (safeBlock != null) {
                SettingsNoticeCard(text = "阻塞原因：$safeBlock", tone = HermesBadgeTone.Warning)
            }

            // Main card: title, priority, status segmented switch
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(scheme.surfaceContainerLow, RoundedCornerShape(16.dp))
                        .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = safeTitle.ifBlank { "未命名任务" },
                        modifier = Modifier.weight(1f),
                        fontSize = 15.sp,
                        lineHeight = 21.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                    )
                    HermesTonalBadge(
                        text = kanbanPriorityLabel(card.priority),
                        tone = kanbanPriorityTone(card.priority),
                        tabular = false,
                    )
                }

                if (columns.size in 2..4) {
                    val activeIndex = columns.indexOfFirst { it.equals(card.status, ignoreCase = true) }.coerceAtLeast(0)
                    HermesSegmentedControl(
                        options = columns.map(::kanbanColumnDisplayLabel),
                        selectedIndex = activeIndex,
                        enabled = !moving,
                        onSelect = { idx ->
                            val nextCol = columns.getOrNull(idx) ?: return@HermesSegmentedControl
                            if (!nextCol.equals(card.status, ignoreCase = true)) {
                                onMoveStatus(nextCol)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else if (columns.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        columns.forEach { col ->
                            HermesFilterChip(
                                label = kanbanColumnDisplayLabel(col),
                                selected = col.equals(card.status, ignoreCase = true),
                                enabled = !moving,
                                onClick = { if (!col.equals(card.status, ignoreCase = true)) onMoveStatus(col) },
                            )
                        }
                    }
                }

                // Bot assignment row
                if (authorizedBots.isNotEmpty() && onReassign != null) {
                    Text(
                        text = "指派 Bot",
                        fontSize = 11.sp,
                        color = scheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        authorizedBots.forEach { (profile, label) ->
                            HermesFilterChip(
                                label = label.ifBlank { profile },
                                selected = card.assignee == profile,
                                leadingContent = { SmallAvatar(botKey = profile, size = 16.dp) },
                                onClick = { if (card.assignee != profile) onReassign(profile) },
                            )
                        }
                    }
                } else if (!card.assignee.isNullOrBlank()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        SmallAvatar(botKey = card.assignee, size = 20.dp)
                        Text(
                            text = card.assignee,
                            fontSize = 12.sp,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }

                if (safeBody.isNotBlank()) {
                    Text(
                        text = safeBody,
                        fontSize = 13.5.sp,
                        lineHeight = 20.sp,
                        color = scheme.onSurface,
                    )
                } else if (loading) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        HermesShimmerBox(modifier = Modifier.fillMaxWidth(0.92f).height(13.dp))
                        HermesShimmerBox(modifier = Modifier.fillMaxWidth(0.68f).height(13.dp))
                    }
                }
                if (safeSummary.isNotBlank() && safeSummary != safeBody) {
                    HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.5f))
                    Text(
                        text = safeSummary,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = scheme.onSurfaceVariant,
                    )
                }

                // Action buttons row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (onQuoteToChat != null) {
                        HermesButton(
                            text = "引用提问",
                            onClick = onQuoteToChat,
                            style = HermesButtonStyle.Tonal,
                            leadingIcon = AppIconName.NewChat,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (onEditTask != null) {
                        HermesButton(
                            text = "编辑任务",
                            onClick = onEditTask,
                            style = HermesButtonStyle.Tonal,
                            leadingIcon = AppIconName.Edit,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            // Desensitized worker run log tail & terminate action
            if (!card.activeRunId.isNullOrBlank() || safeLog.isNotBlank()) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(scheme.surfaceContainerLow, RoundedCornerShape(16.dp))
                            .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = if (!card.activeRunId.isNullOrBlank()) "运行日志（进行中）" else "最近运行日志尾段",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = scheme.onSurface,
                        )
                        if (detail.runLogTruncated) {
                            HermesTonalBadge(text = "已截断", tone = HermesBadgeTone.Neutral, tabular = false)
                        }
                    }
                    if (safeLog.isNotBlank()) {
                        Box(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(scheme.surfaceContainer, RoundedCornerShape(12.dp))
                                    .padding(10.dp),
                        ) {
                            Text(
                                text = safeLog,
                                style = HermesCodeTextStyle,
                                color = scheme.onSurface,
                            )
                        }
                    } else {
                        Text(
                            text = "暂无运行日志输出",
                            fontSize = 12.sp,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    if (!terminateError.isNullOrBlank()) {
                        SettingsNoticeCard(text = terminateError.orEmpty(), tone = HermesBadgeTone.Danger)
                    }
                    if (!card.activeRunId.isNullOrBlank() && onTerminateRun != null) {
                        HermesButton(
                            text = if (terminating) "终止中…" else "终止运行",
                            onClick = { confirmTerminate = true },
                            style = HermesButtonStyle.Danger,
                            enabled = !terminating,
                            leadingIcon = AppIconName.Stop,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            // Comments section
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(scheme.surfaceContainerLow, RoundedCornerShape(16.dp))
                        .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "评论（${detail.comments.size}）",
                    style = MaterialTheme.typography.titleSmall.tabular(),
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                )
                if (detail.comments.isEmpty() && loading) {
                    HermesShimmerList(count = 2, lines = 2)
                } else if (detail.comments.isEmpty()) {
                    Text(
                        text = "还没有评论",
                        fontSize = 12.sp,
                        color = scheme.onSurfaceVariant,
                    )
                } else {
                    detail.comments.forEach { comment ->
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(scheme.surfaceContainer, RoundedCornerShape(12.dp))
                                    .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = sanitizeKanbanText(comment.author).ifBlank { "成员" },
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = scheme.primary,
                                )
                                if (comment.createdAt > 0L) {
                                    Text(
                                        text = formatKanbanTimestamp(comment.createdAt),
                                        style = MaterialTheme.typography.labelSmall.tabular(),
                                        color = scheme.onSurfaceVariant,
                                    )
                                }
                            }
                            Text(
                                text = sanitizeKanbanText(comment.body),
                                fontSize = 12.5.sp,
                                lineHeight = 18.sp,
                                color = scheme.onSurface,
                            )
                        }
                    }
                }
                if (!commentError.isNullOrBlank()) {
                    SettingsNoticeCard(text = commentError.orEmpty(), tone = HermesBadgeTone.Danger)
                }
                if (onAddComment != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = commentDraft,
                            onValueChange = {
                                commentDraft = it
                                commentError = null
                            },
                            enabled = !postingComment,
                            placeholder = { Text("写一条评论…", fontSize = 13.sp) },
                            maxLines = 4,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(20.dp),
                        )
                        HermesSendFab(
                            enabled = !postingComment && commentDraft.isNotBlank(),
                            contentDescription = "发表评论",
                            onClick = {
                                val trimmed = commentDraft.trim()
                                if (trimmed.isEmpty()) return@HermesSendFab
                                postingComment = true
                                commentError = null
                                scope.launch {
                                    val res = onAddComment(trimmed)
                                    postingComment = false
                                    res
                                        .onSuccess { commentDraft = "" }
                                        .onFailure { err ->
                                            commentError = sanitizeKanbanText(err.message.orEmpty()).ifBlank { "发表评论失败" }
                                        }
                                }
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    if (confirmTerminate && !card.activeRunId.isNullOrBlank() && onTerminateRun != null) {
        HermesConfirmDialog(
            title = "终止当前任务运行？",
            confirmLabel = if (terminating) "终止中…" else "确认终止",
            cancelLabel = "取消",
            impact = "将立即请求停止「$safeTitle」正在进行的执行，未完成的步骤不会自动恢复。",
            destructive = true,
            confirmEnabled = !terminating,
            onDismiss = { if (!terminating) confirmTerminate = false },
            onConfirm = {
                val runId = card.activeRunId
                terminating = true
                terminateError = null
                scope.launch {
                    val res = onTerminateRun(runId)
                    terminating = false
                    res
                        .onSuccess { confirmTerminate = false }
                        .onFailure { err ->
                            confirmTerminate = false
                            terminateError = sanitizeKanbanText(err.message.orEmpty()).ifBlank { "终止失败" }
                        }
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun KanbanTaskEditorSheet(
    initialDetail: KanbanTaskDetail?,
    authorizedBots: List<Pair<String, String>>,
    authorizedProfileSet: Set<String>,
    onSave: suspend (KanbanTaskWriteDraft) -> Result<Unit>,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val reducedMotion = rememberReducedMotion()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var title by remember { mutableStateOf(initialDetail?.card?.title.orEmpty()) }
    var body by remember { mutableStateOf(initialDetail?.body.orEmpty()) }
    var priority by remember { mutableIntStateOf(initialDetail?.card?.priority?.coerceIn(0, 3) ?: 0) }
    var assignee by remember { mutableStateOf(initialDetail?.card?.assignee) }
    var showAdvanced by remember { mutableStateOf(false) }
    var modelOverride by remember { mutableStateOf(initialDetail?.card?.modelOverride.orEmpty()) }
    var providerOverride by remember { mutableStateOf(initialDetail?.card?.providerOverride.orEmpty()) }
    var reasoningEffort by remember { mutableStateOf(initialDetail?.card?.reasoningEffort) }
    var saving by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(
        onDismissRequest = { if (!saving) onDismiss() },
        sheetState = sheetState,
        containerColor = scheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .imePadding()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(
                value = title,
                onValueChange = {
                    title = it
                    errorText = null
                },
                enabled = !saving,
                singleLine = true,
                label = { Text("任务标题") },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
            )
            OutlinedTextField(
                value = body,
                onValueChange = {
                    body = it
                    errorText = null
                },
                enabled = !saving,
                minLines = 3,
                maxLines = 8,
                label = { Text("任务说明") },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
            )

            Text("优先级", fontSize = 12.sp, color = scheme.onSurfaceVariant)
            HermesSegmentedControl(
                options = listOf("普通", "中", "高", "紧急"),
                selectedIndex = priority,
                enabled = !saving,
                onSelect = { priority = it },
                modifier = Modifier.fillMaxWidth(),
            )

            if (authorizedBots.isNotEmpty()) {
                Text("指派 Bot", fontSize = 12.sp, color = scheme.onSurfaceVariant)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HermesFilterChip(
                        label = "未指派",
                        selected = assignee == null,
                        enabled = !saving,
                        onClick = { assignee = null },
                    )
                    authorizedBots.forEach { (profile, label) ->
                        HermesFilterChip(
                            label = label.ifBlank { profile },
                            selected = assignee == profile,
                            enabled = !saving,
                            leadingContent = { SmallAvatar(botKey = profile, size = 16.dp) },
                            onClick = { assignee = profile },
                        )
                    }
                }
            }

            HermesListRow(
                title = "模型与推理覆盖（可选）",
                subtitle = "按需指定模型或推理强度",
                trailingContent = {
                    AppIcon(
                        name = AppIconName.ChevronDown,
                        size = 16.dp,
                        tint = scheme.onSurfaceVariant,
                        modifier = Modifier.hermesChevron(open = showAdvanced, closedDegrees = 0f, openDegrees = 180f),
                    )
                },
                onClick = { showAdvanced = !showAdvanced },
            )
            AnimatedVisibility(
                visible = showAdvanced,
                enter = if (reducedMotion) EnterTransition.None else fadeIn(tween(160)) + expandVertically(tween(160)),
                exit = if (reducedMotion) ExitTransition.None else fadeOut(tween(140)) + shrinkVertically(tween(140)),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = modelOverride,
                        onValueChange = { modelOverride = it },
                        enabled = !saving,
                        singleLine = true,
                        label = { Text("模型覆盖（留空跟随默认）") },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                    )
                    OutlinedTextField(
                        value = providerOverride,
                        onValueChange = { providerOverride = it },
                        enabled = !saving,
                        singleLine = true,
                        label = { Text("服务商覆盖（留空跟随默认）") },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        HermesFilterChip(
                            label = "默认推理",
                            selected = reasoningEffort == null,
                            enabled = !saving,
                            onClick = { reasoningEffort = null },
                        )
                        listOf("low", "medium", "high", "xhigh").forEach { effort ->
                            HermesFilterChip(
                                label = reasoningEffortLabel(effort),
                                selected = reasoningEffort == effort,
                                enabled = !saving,
                                onClick = { reasoningEffort = effort },
                            )
                        }
                    }
                }
            }

            if (!errorText.isNullOrBlank()) {
                SettingsNoticeCard(text = errorText.orEmpty(), tone = HermesBadgeTone.Danger)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HermesButton(
                    text = "取消",
                    onClick = onDismiss,
                    style = HermesButtonStyle.Tonal,
                    enabled = !saving,
                    modifier = Modifier.weight(1f),
                )
                val saveLabel =
                    when {
                        saving -> "保存中…"
                        initialDetail == null -> "创建任务"
                        else -> "保存修改"
                    }
                HermesButton(
                    text = saveLabel,
                    onClick = {
                        val draft =
                            KanbanTaskWriteDraft(
                                title = title.trim(),
                                body = body.trim(),
                                status = initialDetail?.card?.status,
                                assignee = assignee,
                                priority = priority,
                                modelOverride = modelOverride.trim().takeIf(String::isNotEmpty),
                                providerOverride = providerOverride.trim().takeIf(String::isNotEmpty),
                                reasoningEffort = reasoningEffort,
                            )
                        val validationErr = validateKanbanTaskDraft(draft, authorizedProfileSet)
                        if (validationErr != null) {
                            errorText = validationErr
                            return@HermesButton
                        }
                        saving = true
                        errorText = null
                        scope.launch {
                            val res = onSave(draft)
                            saving = false
                            res.onFailure { err ->
                                errorText = sanitizeKanbanText(err.message.orEmpty()).ifBlank { "保存失败" }
                            }
                        }
                    },
                    style = HermesButtonStyle.Primary,
                    enabled = !saving && title.isNotBlank(),
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

private fun formatKanbanTimestamp(epochSec: Long): String {
    if (epochSec <= 0L) return ""
    return runCatching {
        DateTimeFormatter
            .ofPattern("MM-dd HH:mm")
            .withZone(ZoneId.systemDefault())
            .format(Instant.ofEpochSecond(epochSec))
    }.getOrDefault("")
}
