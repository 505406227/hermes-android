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
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.tabular
import java.time.LocalDate
import kotlin.math.roundToInt

/**
 * Single-hand auto-hiding edge node scrubber (replaces any traditional scrollbar).
 * Completely hidden and non-touch-intercepting when idle; fades in while scrolling or scrubbing,
 * shows a floating drag-to-preview bubble, and snaps on release. Purely a fast-scrub scrollbar
 * (tapping never opens a bottom sheet).
 */
@Composable
internal fun ConversationTimelineEdgeRail(
    nodes: List<ConversationTimelineNode>,
    activeIndex: Int,
    onJumpToNode: (ConversationTimelineNode) -> Unit,
    modifier: Modifier = Modifier,
    visible: Boolean = true,
    onScrubbingChanged: (Boolean) -> Unit = {},
    @Suppress("UNUSED_PARAMETER") onOpenSheet: (() -> Unit)? = null,
    questionsOnlyActive: Boolean = false,
) {
    if (nodes.isEmpty()) return
    val reducedMotion = rememberReducedMotion()
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = if (reducedMotion) fadeIn(snap()) else fadeIn(tween(150)),
        exit = if (reducedMotion) fadeOut(snap()) else fadeOut(tween(220)),
    ) {
        ConversationTimelineEdgeRailContent(
            nodes = nodes,
            activeIndex = activeIndex,
            interactive = visible,
            onJumpToNode = onJumpToNode,
            onScrubbingChanged = onScrubbingChanged,
            questionsOnlyActive = questionsOnlyActive,
        )
    }
}

@Composable
private fun ConversationTimelineEdgeRailContent(
    nodes: List<ConversationTimelineNode>,
    activeIndex: Int,
    interactive: Boolean,
    onJumpToNode: (ConversationTimelineNode) -> Unit,
    onScrubbingChanged: (Boolean) -> Unit,
    questionsOnlyActive: Boolean,
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val safeActive = activeIndex.coerceIn(0, nodes.lastIndex)
    val reducedMotion = rememberReducedMotion()
    val currentNodes by rememberUpdatedState(nodes)
    val currentOnJumpToNode by rememberUpdatedState(onJumpToNode)
    val currentOnScrubbingChanged by rememberUpdatedState(onScrubbingChanged)
    var railHeightPx by remember { mutableFloatStateOf(1f) }
    var bubbleHeightPx by remember { mutableIntStateOf(0) }
    var scrubbingIndex by remember { mutableStateOf<Int?>(null) }
    var lastScrubbed by remember { mutableStateOf<ConversationTimelineNode?>(null) }
    var dragY by remember { mutableFloatStateOf(0f) }

    // Keep visible ticks bounded on ultra-long chats while preserving exact index mapping during scrub.
    val visibleSlots = remember(nodes.size) { minOf(nodes.size, 24) }
    val activeScrubNode = scrubbingIndex?.let { nodes.getOrNull(it) }
    LaunchedEffect(activeScrubNode) {
        if (activeScrubNode != null) lastScrubbed = activeScrubNode
    }

    fun indexForOffset(
        yPx: Float,
        nodeCount: Int,
        heightPx: Float,
        insetPx: Float,
    ): Int {
        if (nodeCount <= 1 || heightPx <= 1f) return 0
        val usable = (heightPx - insetPx * 2f).coerceAtLeast(1f)
        val fraction = ((yPx - insetPx) / usable).coerceIn(0f, 1f)
        return (fraction * (nodeCount - 1)).roundToInt().coerceIn(0, nodeCount - 1)
    }

    Box(
        contentAlignment = Alignment.CenterEnd,
    ) {
        val displayNode = activeScrubNode ?: lastScrubbed
        AnimatedVisibility(
            visible = activeScrubNode != null && displayNode != null,
            modifier =
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(end = 38.dp)
                    .offset {
                        val maxTop = (railHeightPx - bubbleHeightPx).roundToInt()
                        val targetY =
                            if (maxTop >= 0) {
                                (dragY - bubbleHeightPx / 2f).roundToInt().coerceIn(0, maxTop)
                            } else {
                                maxTop / 2
                            }
                        IntOffset(0, targetY)
                    },
            enter = if (reducedMotion) fadeIn(snap()) else fadeIn(tween(120)),
            exit = if (reducedMotion) fadeOut(snap()) else fadeOut(tween(120)),
        ) {
            if (displayNode != null) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = scheme.surfaceContainerHighest,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                    border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.65f)),
                    modifier =
                        Modifier
                            .widthIn(min = 160.dp, max = 236.dp)
                            .onSizeChanged { bubbleHeightPx = it.height },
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
                                text = "第 ${displayNode.turnNumber} / ${nodes.size} 问",
                                style = MaterialTheme.typography.labelMedium.tabular(),
                                color = scheme.primary,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (displayNode.bookmarked) {
                                AppIcon(AppIconName.Star, size = 13.dp, tint = scheme.tertiary)
                            }
                            val time = displayNode.timeLabel
                            if (time.isNotEmpty()) {
                                Text(
                                    text = time,
                                    style = MaterialTheme.typography.labelSmall.tabular(),
                                    color = scheme.onSurfaceVariant,
                                )
                            }
                        }
                        Text(
                            text = displayNode.preview,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!displayNode.loadedInTranscript) {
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

        val scrubGesture =
            if (interactive) {
                Modifier.pointerInput(Unit) {
                    val insetPx = 6.dp.toPx()
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        try {
                            val dragStart =
                                awaitVerticalTouchSlopOrCancellation(down.id) { change, _ ->
                                    change.consume()
                                    currentOnScrubbingChanged(true)
                                    val activeNodes = currentNodes
                                    if (activeNodes.isNotEmpty()) {
                                        dragY = change.position.y.coerceIn(0f, railHeightPx)
                                        val next = indexForOffset(dragY, activeNodes.size, railHeightPx, insetPx)
                                        scrubbingIndex = next
                                        lastScrubbed = activeNodes.getOrNull(next)
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    }
                                }
                            if (dragStart != null) {
                                val completed =
                                    verticalDrag(dragStart.id) { change ->
                                        change.consume()
                                        val activeNodes = currentNodes
                                        if (activeNodes.isNotEmpty()) {
                                            dragY = change.position.y.coerceIn(0f, railHeightPx)
                                            val next = indexForOffset(dragY, activeNodes.size, railHeightPx, insetPx)
                                            if (next != scrubbingIndex) {
                                                scrubbingIndex = next
                                                lastScrubbed = activeNodes.getOrNull(next)
                                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            }
                                        }
                                    }
                                if (completed) {
                                    val target = scrubbingIndex?.let { currentNodes.getOrNull(it) }
                                    if (target != null) {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        currentOnJumpToNode(target)
                                    }
                                }
                            } else {
                                val lifted = currentEvent.changes.firstOrNull { it.id == down.id }
                                val activeNodes = currentNodes
                                if (lifted != null && !lifted.pressed && !lifted.isConsumed && activeNodes.isNotEmpty()) {
                                    val target =
                                        activeNodes.getOrNull(
                                            indexForOffset(
                                                down.position.y.coerceIn(0f, railHeightPx),
                                                activeNodes.size,
                                                railHeightPx,
                                                insetPx,
                                            ),
                                        )
                                    if (target != null) {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        currentOnJumpToNode(target)
                                    }
                                }
                            }
                        } finally {
                            scrubbingIndex = null
                            currentOnScrubbingChanged(false)
                        }
                    }
                }
            } else {
                Modifier
            }

        Box(
            modifier =
                Modifier
                    .testTag("timeline-rail-trigger")
                    .systemGestureExclusion()
                    .width(44.dp)
                    .padding(end = 2.dp)
                    .heightIn(min = 56.dp, max = 200.dp)
                    .height((visibleSlots * 10).coerceIn(56, 200).dp)
                    .onSizeChanged { railHeightPx = it.height.toFloat().coerceAtLeast(1f) }
                    .then(scrubGesture)
                    .semantics {
                        contentDescription = "对话提问快速定位滑块，当前第 ${safeActive + 1} 问，共 ${nodes.size} 问"
                    },
            contentAlignment = Alignment.CenterEnd,
        ) {
            val activeColor = if (questionsOnlyActive) scheme.tertiary else scheme.primary
            val bookmarkColor = scheme.tertiary
            val mutedColor = scheme.onSurfaceVariant.copy(alpha = 0.34f)
            Canvas(
                modifier =
                    Modifier
                        .fillMaxHeight()
                        .width(16.dp)
                        .padding(vertical = 6.dp),
            ) {
                val slotCount = visibleSlots.coerceAtLeast(1)
                val stepY = if (slotCount == 1) 0f else size.height / (slotCount - 1)
                val mappedActiveSlot =
                    if (nodes.size <= 1) 0 else ((safeActive.toFloat() / nodes.lastIndex) * (slotCount - 1)).roundToInt()
                val mappedScrubSlot =
                    scrubbingIndex?.let { idx ->
                        val clamped = idx.coerceIn(0, nodes.lastIndex)
                        if (nodes.size <= 1) 0 else ((clamped.toFloat() / nodes.lastIndex) * (slotCount - 1)).roundToInt()
                    }
                for (slot in 0 until slotCount) {
                    val bucketStart =
                        if (slotCount == 1) 0 else ((slot.toFloat() / slotCount) * nodes.size).toInt().coerceIn(0, nodes.lastIndex)
                    val bucketEnd =
                        if (slotCount == 1) {
                            nodes.lastIndex
                        } else {
                            ((((slot + 1).toFloat() / slotCount) * nodes.size).toInt() - 1).coerceIn(bucketStart, nodes.lastIndex)
                        }
                    val hasBookmark = (bucketStart..bucketEnd).any { nodes[it].bookmarked }
                    val weight = timelineNodeFocusWeight(slot, mappedActiveSlot, mappedScrubSlot)
                    val focusT = ((weight - 0.5f) * 2f).coerceIn(0f, 1f)
                    val barWidth = 4.dp.toPx() + 7.dp.toPx() * focusT
                    val y = if (slotCount == 1) size.height / 2f else slot * stepY
                    val isFocused = slot == mappedScrubSlot || (mappedScrubSlot == null && slot == mappedActiveSlot)
                    val strokeWidth = if (isFocused) 3.dp.toPx() else 2.dp.toPx()
                    val endX = size.width - strokeWidth / 2f
                    val startX = (endX - barWidth).coerceAtLeast(strokeWidth / 2f)
                    val color =
                        when {
                            isFocused -> activeColor
                            hasBookmark -> bookmarkColor
                            else -> mutedColor
                        }
                    drawLine(
                        color = color,
                        start = Offset(startX, y),
                        end = Offset(endX, y),
                        strokeWidth = strokeWidth,
                        cap = StrokeCap.Round,
                    )
                }
            }
        }
    }
}

/**
 * Legacy timeline bottom sheet; timeline filters (`仅看提问` / `重点标记`) are now folded into
 * the Top-Bar Inline Expanding Search (`CommandPaletteSheet.kt`).
 */
@Deprecated("Timeline filters are folded into top-bar inline search.")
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
                    .imePadding()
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

            // Matte horizontal filter & date-jump chip rail (no gradient fade or scrollbar).
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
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
                SettingsNoticeCard(
                    text = timelineError,
                    tone = HermesBadgeTone.Danger,
                )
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
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .testTag("timeline-questions"),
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
                .height(IntrinsicSize.Min)
                .clip(RoundedCornerShape(16.dp))
                .background(containerColor)
                .then(sizeAnim)
                .clickable(role = Role.Button, onClick = onJump)
                .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        // Left vertical timeline rail + node dot anchored to top header row
        Box(
            modifier = Modifier.width(24.dp).fillMaxHeight(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Canvas(modifier = Modifier.fillMaxHeight().width(24.dp)) {
                val centerX = size.width / 2f
                val centerY = 16.dp.toPx().coerceAtMost(size.height / 2f)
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
                    icon = if (node.bookmarked) AppIconName.StarFill else AppIconName.Star,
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
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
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
