package app.hermes.android

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.tabular
import java.time.LocalDate
import kotlin.math.roundToInt

/**
 * Single-hand edge node scrubber + on-demand timeline trigger (replaces any traditional scrollbar).
 * Displays discrete user-question nodes with a localized focus curve, subtle bookmark dots,
 * drag-to-preview bubble, and snap-on-release jump.
 */
@Composable
internal fun ConversationTimelineEdgeRail(
    nodes: List<ConversationTimelineNode>,
    activeIndex: Int,
    onJumpToNode: (ConversationTimelineNode) -> Unit,
    onOpenSheet: () -> Unit,
    modifier: Modifier = Modifier,
    questionsOnlyActive: Boolean = false,
) {
    if (nodes.isEmpty()) return
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val safeActive = activeIndex.coerceIn(0, nodes.lastIndex)
    val reducedMotion = rememberReducedMotion()
    val compact = nodes.size > 99 || LocalDensity.current.fontScale > 1.35f
    var railHeightPx by remember { mutableFloatStateOf(1f) }
    var scrubbingIndex by remember { mutableStateOf<Int?>(null) }
    var dragY by remember { mutableFloatStateOf(0f) }

    // Keep visible ticks bounded on ultra-long chats while preserving exact index mapping during scrub.
    val visibleSlots = remember(nodes.size) { minOf(nodes.size, 24) }

    fun indexForOffset(yPx: Float): Int {
        if (nodes.size <= 1 || railHeightPx <= 1f) return 0
        val fraction = (yPx / railHeightPx).coerceIn(0f, 1f)
        return (fraction * nodes.lastIndex).roundToInt().coerceIn(0, nodes.lastIndex)
    }

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val scrubbed = scrubbingIndex?.let { nodes.getOrNull(it) }
        AnimatedVisibility(
            visible = scrubbed != null,
            enter = if (reducedMotion) fadeIn(snap()) else fadeIn(tween(120)),
            exit = if (reducedMotion) fadeOut(snap()) else fadeOut(tween(120)),
        ) {
            if (scrubbed != null) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = scheme.surfaceContainerHigh,
                    tonalElevation = 3.dp,
                    shadowElevation = 4.dp,
                    border = BorderStroke(0.5.dp, scheme.outlineVariant.copy(alpha = 0.6f)),
                    modifier = Modifier.widthIn(min = 160.dp, max = 236.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "第 ${scrubbed.turnNumber} / ${nodes.size} 问",
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.primary,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (scrubbed.bookmarked) {
                                AppIcon(AppIconName.Star, size = 13.dp, tint = scheme.tertiary)
                            }
                            val time = scrubbed.timeLabel
                            if (time.isNotEmpty()) {
                                Text(
                                    text = time,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = scheme.onSurfaceVariant,
                                )
                            }
                        }
                        Text(
                            text = scrubbed.preview,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!scrubbed.loadedInTranscript) {
                            Text(
                                text = "松手加载更早历史",
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.primary,
                            )
                        }
                    }
                }
            }
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Surface(
                shape = CircleShape,
                color = if (questionsOnlyActive) scheme.primaryContainer else scheme.surfaceContainerHigh.copy(alpha = 0.92f),
                border = BorderStroke(0.5.dp, scheme.outlineVariant.copy(alpha = 0.55f)),
                modifier =
                    Modifier
                        .testTag("timeline-rail-trigger")
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onOpenSheet)
                        .semantics {
                            role = Role.Button
                            contentDescription = "打开对话提问时间轴，当前第 ${safeActive + 1} 问，共 ${nodes.size} 问"
                        },
            ) {
                Box(
                    modifier = Modifier.widthIn(min = 48.dp).heightIn(min = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    val ink = if (questionsOnlyActive) scheme.onPrimaryContainer else scheme.onSurfaceVariant
                    if (compact) {
                        AppIcon(AppIconName.Comment, size = 18.dp, tint = ink)
                    } else {
                        Text(
                            text = "${safeActive + 1}/${nodes.size}",
                            style = MaterialTheme.typography.labelSmall.tabular(),
                            color = ink,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 5.dp),
                        )
                    }
                }
            }

            Box(
                modifier =
                    Modifier
                        .width(48.dp)
                        .heightIn(min = 56.dp, max = 188.dp)
                        .height((visibleSlots * 9).coerceIn(56, 188).dp)
                        .onSizeChanged { railHeightPx = it.height.toFloat().coerceAtLeast(1f) }
                        .pointerInput(nodes) {
                            detectVerticalDragGestures(
                                onDragStart = { offset ->
                                    dragY = offset.y
                                    val next = indexForOffset(dragY)
                                    scrubbingIndex = next
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                },
                                onVerticalDrag = { change, dragAmount ->
                                    change.consume()
                                    dragY = (dragY + dragAmount).coerceIn(0f, railHeightPx)
                                    val next = indexForOffset(dragY)
                                    if (next != scrubbingIndex) {
                                        scrubbingIndex = next
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    }
                                },
                                onDragEnd = {
                                    val target = scrubbingIndex?.let { nodes.getOrNull(it) }
                                    scrubbingIndex = null
                                    if (target != null) {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onJumpToNode(target)
                                    }
                                },
                                onDragCancel = {
                                    scrubbingIndex = null
                                },
                            )
                        }.clickable(role = Role.Button, onClick = onOpenSheet)
                        .semantics {
                            role = Role.Button
                            contentDescription = "拖动定位提问节点或点按展开时间轴"
                        },
                contentAlignment = Alignment.CenterEnd,
            ) {
                val activeColor = scheme.primary
                val bookmarkColor = scheme.tertiary
                val mutedColor = scheme.onSurfaceVariant.copy(alpha = 0.36f)
                Canvas(
                    modifier =
                        Modifier
                            .fillMaxHeight()
                            .width(22.dp)
                            .padding(vertical = 6.dp),
                ) {
                    val slotCount = visibleSlots.coerceAtLeast(1)
                    val stepY = if (slotCount == 1) 0f else size.height / (slotCount - 1)
                    val mappedActiveSlot =
                        if (nodes.size <= 1) 0 else ((safeActive.toFloat() / nodes.lastIndex) * (slotCount - 1)).roundToInt()
                    val mappedScrubSlot =
                        scrubbingIndex?.let { idx ->
                            if (nodes.size <= 1) 0 else ((idx.toFloat() / nodes.lastIndex) * (slotCount - 1)).roundToInt()
                        }
                    for (slot in 0 until slotCount) {
                        val nodeIdx =
                            if (slotCount == 1) 0 else ((slot.toFloat() / (slotCount - 1)) * nodes.lastIndex).roundToInt()
                        val node = nodes[nodeIdx]
                        val weight = timelineNodeFocusWeight(slot, mappedActiveSlot, mappedScrubSlot)
                        val barWidth = (6.dp.toPx() + 12.dp.toPx() * ((weight - 0.5f) * 2f).coerceIn(0f, 1f))
                        val y = if (slotCount == 1) size.height / 2f else slot * stepY
                        val isFocused = slot == mappedScrubSlot || (mappedScrubSlot == null && slot == mappedActiveSlot)
                        val color =
                            when {
                                isFocused -> activeColor
                                node.bookmarked -> bookmarkColor
                                else -> mutedColor
                            }
                        drawLine(
                            color = color,
                            start = Offset(size.width - barWidth, y),
                            end = Offset(size.width, y),
                            strokeWidth = if (isFocused) 3.dp.toPx() else 2.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Full single-hand bottom sheet for Section F — Conversation Question Timeline.
 * Supports on-demand node expansion/preview, jump with upward pagination, date jump,
 * "questions only" reading mode toggle, key-question bookmarking, branch-from-node,
 * search linkage, and one-tap return to the pre-jump reading position.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ConversationTimelineSheet(
    nodes: List<ConversationTimelineNode>,
    activeIndex: Int,
    questionsOnlyReadingMode: Boolean,
    canReturnToPreviousPosition: Boolean,
    hasMoreTimelineHistory: Boolean = false,
    loadingTimelineHistory: Boolean = false,
    timelineError: String? = null,
    initialSearchQuery: String = "",
    onJumpToNode: (ConversationTimelineNode) -> Unit,
    onReturnToPreviousPosition: () -> Unit,
    onToggleQuestionsOnly: (Boolean) -> Unit,
    onToggleBookmark: (ConversationTimelineNode) -> Unit,
    onBranchFromNode: ((ConversationTimelineNode) -> Unit)? = null,
    onSearchInConversation: ((String) -> Unit)? = null,
    onLoadMoreTimelineHistory: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val haptics = LocalHapticFeedback.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val today = remember { LocalDate.now() }

    var searchQuery by rememberSaveable(initialSearchQuery) { mutableStateOf(initialSearchQuery) }
    var bookmarkedOnly by rememberSaveable { mutableStateOf(false) }
    var selectedDate by remember { mutableStateOf<LocalDate?>(null) }
    var expandedNodeId by remember { mutableStateOf<String?>(null) }
    var pendingScrollNodeId by remember { mutableStateOf<String?>(null) }

    val filter =
        remember(searchQuery, bookmarkedOnly, selectedDate, questionsOnlyReadingMode) {
            TimelineFilter(
                query = searchQuery,
                bookmarkedOnly = bookmarkedOnly,
                dateFilter = selectedDate,
                questionsOnlyReadingMode = questionsOnlyReadingMode,
            )
        }
    val filteredNodes = remember(nodes, filter) { filterTimelineNodes(nodes, filter) }
    val dateGroups = remember(nodes, today) { timelineDateGroups(nodes, today) }
    val bookmarkedCount = remember(nodes) { nodes.count { it.bookmarked } }
    val listState = rememberLazyListState()

    LaunchedEffect(activeIndex, filteredNodes.size) {
        if (!filter.hasActiveNarrowing && pendingScrollNodeId == null && filteredNodes.isNotEmpty()) {
            val target = activeIndex.coerceIn(0, filteredNodes.lastIndex)
            listState.scrollToItem(target)
        }
    }

    LaunchedEffect(pendingScrollNodeId, filteredNodes) {
        val targetId = pendingScrollNodeId ?: return@LaunchedEffect
        val targetIdx =
            filteredNodes
                .indexOfFirst { it.id == targetId }
                .takeIf { it >= 0 }
                ?: filteredNodes.indexOfFirst { it.dateKey == null }.takeIf { it >= 0 }
        if (targetIdx != null) {
            if (reducedMotion) listState.scrollToItem(targetIdx) else listState.animateScrollToItem(targetIdx)
        }
        pendingScrollNodeId = null
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = scheme.surfaceContainer,
        contentColor = scheme.onSurface,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "提问时间轴",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                )
                HermesTonalBadge(
                    text = "${nodes.size} 问",
                    tone = HermesBadgeTone.Primary,
                )
                if (canReturnToPreviousPosition) {
                    HermesButton(
                        text = "回到原位",
                        style = HermesButtonStyle.Tonal,
                        onClick = {
                            onReturnToPreviousPosition()
                            onDismiss()
                        },
                    )
                }
            }

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("筛选提问内容或轮次") },
                singleLine = true,
                leadingIcon = {
                    AppIcon(AppIconName.Search, size = 18.dp, tint = scheme.onSurfaceVariant)
                },
                trailingIcon =
                    if (searchQuery.isNotEmpty()) {
                        {
                            HermesIconButton(
                                icon = AppIconName.Close,
                                contentDescription = "清空筛选",
                                compact = true,
                                onClick = { searchQuery = "" },
                            )
                        }
                    } else {
                        null
                    },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().testTag("timeline-search-field"),
            )

            // Edge-faded horizontal filter & date-jump chip rail (no traditional scrollbar).
            val chipScroll = rememberScrollState()
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .drawWithContent {
                            drawContent()
                            val fadeWidth = 18.dp.toPx()
                            if (chipScroll.canScrollForward) {
                                drawRect(
                                    brush =
                                        Brush.horizontalGradient(
                                            colors = listOf(Color.Transparent, scheme.surfaceContainer),
                                            startX = size.width - fadeWidth,
                                            endX = size.width,
                                        ),
                                )
                            }
                        }.horizontalScroll(chipScroll),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HermesFilterChip(
                    label = "只看提问",
                    selected = questionsOnlyReadingMode,
                    onClick = { onToggleQuestionsOnly(!questionsOnlyReadingMode) },
                )
                HermesFilterChip(
                    label = "重点标记",
                    selected = bookmarkedOnly,
                    count = bookmarkedCount.takeIf { it > 0 },
                    onClick = { bookmarkedOnly = !bookmarkedOnly },
                )
                if (dateGroups.size > 1 || (dateGroups.size == 1 && dateGroups.first().date != null)) {
                    for (group in dateGroups) {
                        val isSelected = selectedDate != null && selectedDate == group.date
                        HermesFilterChip(
                            label = group.label,
                            selected = isSelected,
                            count = group.count,
                            onClick = {
                                if (isSelected) {
                                    selectedDate = null
                                } else if (group.date != null) {
                                    selectedDate = group.date
                                } else {
                                    selectedDate = null
                                    pendingScrollNodeId = nodes.getOrNull(group.firstNodeIndex)?.id
                                }
                            },
                        )
                    }
                }
            }

            if (timelineError != null) {
                Text(timelineError, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
            if (hasMoreTimelineHistory && onLoadMoreTimelineHistory != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "当前为部分提问",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                    TextButton(
                        enabled = !loadingTimelineHistory,
                        onClick = onLoadMoreTimelineHistory,
                    ) {
                        Text(
                            if (loadingTimelineHistory) {
                                "正在读取…"
                            } else if (timelineError != null) {
                                "重试"
                            } else {
                                "读取更多提问"
                            },
                        )
                    }
                }
            }

            if (filteredNodes.isEmpty()) {
                SettingsNoticeCard(
                    text =
                        when {
                            nodes.isEmpty() -> "还没有提问"
                            bookmarkedOnly -> "点提问旁的星标，即可在这里查看。"
                            searchQuery.isNotBlank() -> "没有匹配的提问"
                            else -> "当前筛选条件下暂无提问"
                        },
                    tone = HermesBadgeTone.Neutral,
                )
                if (searchQuery.isNotBlank() && onSearchInConversation != null) {
                    HermesButton(
                        text = "在已加载的消息中查找",
                        style = HermesButtonStyle.Tonal,
                        leadingIcon = AppIconName.Search,
                        onClick = {
                            onSearchInConversation(searchQuery)
                            onDismiss()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).testTag("timeline-questions"),
                    contentPadding = PaddingValues(vertical = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    itemsIndexed(filteredNodes, key = { _, node -> node.id }) { idx, node ->
                        val isActive = nodes.getOrNull(activeIndex)?.id == node.id
                        val isExpanded = expandedNodeId == node.id
                        TimelineNodeRow(
                            node = node,
                            today = today,
                            isFirst = idx == 0,
                            isLast = idx == filteredNodes.lastIndex,
                            isActive = isActive,
                            isExpanded = isExpanded,
                            reducedMotion = reducedMotion,
                            onJump = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onJumpToNode(node)
                                onDismiss()
                            },
                            onToggleExpand = {
                                expandedNodeId = if (isExpanded) null else node.id
                            },
                            onToggleBookmark = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                onToggleBookmark(node)
                            },
                            onBranch =
                                if (node.canBranch && onBranchFromNode != null) {
                                    {
                                        onBranchFromNode(node)
                                        onDismiss()
                                    }
                                } else {
                                    null
                                },
                            onSearchLinked =
                                if (onSearchInConversation != null) {
                                    {
                                        onSearchInConversation(node.preview.take(40))
                                        onDismiss()
                                    }
                                } else {
                                    null
                                },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimelineNodeRow(
    node: ConversationTimelineNode,
    today: LocalDate,
    isFirst: Boolean,
    isLast: Boolean,
    isActive: Boolean,
    isExpanded: Boolean,
    reducedMotion: Boolean,
    onJump: () -> Unit,
    onToggleExpand: () -> Unit,
    onToggleBookmark: () -> Unit,
    onBranch: (() -> Unit)?,
    onSearchLinked: (() -> Unit)?,
) {
    val scheme = MaterialTheme.colorScheme
    val railColor = scheme.outlineVariant.copy(alpha = 0.7f)
    val dotColor =
        when {
            isActive -> scheme.primary
            node.bookmarked -> scheme.tertiary
            else -> scheme.onSurfaceVariant.copy(alpha = 0.65f)
        }
    val containerColor =
        when {
            isActive -> scheme.primaryContainer.copy(alpha = 0.55f)
            isExpanded -> scheme.surfaceContainerHigh
            else -> Color.Transparent
        }
    val sizeAnim =
        if (reducedMotion) {
            Modifier
        } else {
            Modifier.animateContentSize(animationSpec = tween(durationMillis = 160))
        }

    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(containerColor)
                .then(sizeAnim)
                .clickable(role = Role.Button, onClick = onJump)
                .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        // Left vertical timeline rail + node dot
        Box(
            modifier = Modifier.width(24.dp).height(44.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxHeight().width(24.dp)) {
                val centerX = size.width / 2f
                val centerY = size.height / 2f
                if (!isFirst) {
                    drawLine(railColor, Offset(centerX, 0f), Offset(centerX, centerY - 6.dp.toPx()), strokeWidth = 1.5.dp.toPx())
                }
                if (!isLast) {
                    drawLine(railColor, Offset(centerX, centerY + 6.dp.toPx()), Offset(centerX, size.height), strokeWidth = 1.5.dp.toPx())
                }
                if (isActive) {
                    drawCircle(color = dotColor.copy(alpha = 0.22f), radius = 8.dp.toPx(), center = Offset(centerX, centerY))
                }
                drawCircle(
                    color = dotColor,
                    radius = if (isActive || node.bookmarked) 4.5.dp.toPx() else 3.5.dp.toPx(),
                    center = Offset(centerX, centerY),
                )
            }
        }

        Column(
            modifier = Modifier.weight(1f).padding(start = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FlowRow(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "第 ${node.turnNumber} 问",
                        style = MaterialTheme.typography.labelMedium.tabular(),
                        color = if (isActive) scheme.primary else scheme.onSurfaceVariant,
                        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
                    )
                    if (node.dateKey != null) {
                        Text(
                            text =
                                buildString {
                                    append(formatTimelineDateLabel(node.dateKey, today))
                                    if (node.timeLabel.isNotEmpty()) {
                                        append(" · ")
                                        append(node.timeLabel)
                                    }
                                },
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    if (node.attachmentCount > 0) {
                        HermesTonalBadge(
                            text = "${node.attachmentCount} 附件",
                            tone = HermesBadgeTone.Secondary,
                        )
                    }
                    if (!node.loadedInTranscript) {
                        HermesTonalBadge(
                            text = "更早历史",
                            tone = HermesBadgeTone.Waiting,
                            tabular = false,
                        )
                    }
                }
                HermesIconButton(
                    icon = if (node.bookmarked) AppIconName.Star else AppIconName.StarOff,
                    contentDescription = if (node.bookmarked) "取消重点标记" else "标记为重点提问",
                    compact = true,
                    selected = node.bookmarked,
                    tint = if (node.bookmarked) scheme.tertiary else scheme.onSurfaceVariant,
                    glyphSize = 18.dp,
                    onClick = onToggleBookmark,
                )
                HermesIconButton(
                    icon = if (isExpanded) AppIconName.ChevronDown else AppIconName.ChevronRight,
                    contentDescription = if (isExpanded) "收起提问摘要" else "展开提问摘要和操作",
                    compact = true,
                    glyphSize = 18.dp,
                    onClick = onToggleExpand,
                )
            }

            Text(
                text = if (isExpanded) node.fullText else node.preview,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurface,
                maxLines = if (isExpanded) 12 else 2,
                overflow = TextOverflow.Ellipsis,
            )

            AnimatedVisibility(
                visible = isExpanded,
                enter = if (reducedMotion) fadeIn(snap()) else expandVertically(tween(150)) + fadeIn(tween(150)),
                exit = if (reducedMotion) fadeOut(snap()) else shrinkVertically(tween(120)) + fadeOut(tween(120)),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.45f))
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        HermesButton(
                            text = if (node.loadedInTranscript) "跳到此提问" else "加载并跳转",
                            style = HermesButtonStyle.Primary,
                            onClick = onJump,
                        )
                        if (onBranch != null) {
                            HermesButton(
                                text = "从此分支",
                                style = HermesButtonStyle.Tonal,
                                leadingIcon = AppIconName.Branch,
                                onClick = onBranch,
                            )
                        }
                        if (onSearchLinked != null) {
                            HermesButton(
                                text = "搜相关",
                                style = HermesButtonStyle.Text,
                                leadingIcon = AppIconName.Search,
                                onClick = onSearchLinked,
                            )
                        }
                    }
                }
            }
        }
    }
}
