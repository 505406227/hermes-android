package app.hermes.android

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import app.hermes.android.designsystem.HermesMotionTokens
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.delay
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import kotlin.math.abs

/**
 * Inline detached worker hold state matching official Hermes v1.0.8 Desktop (`detached-worker-pause.tsx`).
 * While `nowMs < checkDeadlineAtMs`, shows a slim inline progress row; once expired, reveals inline actions.
 */
internal data class InlineDetachedHold(
    val checkDeadlineAtMs: Long,
    val firstDetectedAtMs: Long = checkDeadlineAtMs - 15_000L,
    val rechecking: Boolean = false,
    val statusNotice: String? = null,
)

@Composable
internal fun rememberQueueCardDrag(
    session: SessionState,
    actions: ComposerQueueActions,
    onComposerHover: (Boolean) -> Unit,
): QueueCardDrag {
    val latestActions = rememberUpdatedState(actions)
    val latestHover = rememberUpdatedState(onComposerHover)
    val feedback = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    return remember(session, scope, feedback) {
        QueueCardDrag(
            scope,
            hold = { latestActions.value.dragging(it) },
            showComposer = { latestHover.value(it) },
            vibrate = { feedback.performHapticFeedback(HapticFeedbackType.LongPress) },
        )
    }
}

/**
 * Unified local + server inline queue section above the composer, matching official Hermes v1.0.8 Desktop
 * (`queue-panel.tsx`, `detached-worker-pause.tsx`). Zero separate outer held card, zero modal funnels.
 */
@Composable
internal fun QueueCards(
    p: Palette,
    queue: ComposerQueue,
    resumeId: String?,
    actions: ComposerQueueActions,
    live: LiveTurn?,
    composerBounds: Rect,
    drag: QueueCardDrag,
    collapseSignal: IntState,
    modifier: Modifier = Modifier,
    canSteer: Boolean = live != null && !live.finished,
    serverQueueHeld: Boolean = false,
    serverQueueCount: Int = 0,
    serverQueueUnconfirmed: Boolean = false,
    serverQueueResuming: Boolean = false,
    serverQueueError: String? = null,
    onResumeServerQueue: (() -> Unit)? = null,
    serverQueueRows: List<ServerQueueRow> = emptyList(),
    onDiscardLost: ((ServerQueueRow) -> Unit)? = null,
    onCancelServerRow: ((ServerQueueRow) -> Unit)? = null,
    detachedHold: InlineDetachedHold? = null,
    onRecheckDetachedHold: (() -> Unit)? = null,
    onInspectDetachedProgress: (() -> Unit)? = null,
    onKeepDetachedPaused: (() -> Unit)? = null,
    nowProvider: () -> Long = System::currentTimeMillis,
) {
    val latestActions = rememberUpdatedState(actions)
    val entries = queue.entries
    val hasAnyContent =
        entries.isNotEmpty() ||
            serverQueueRows.isNotEmpty() ||
            serverQueueHeld ||
            serverQueueCount > 0 ||
            detachedHold != null
    if (!hasAnyContent) return

    var detail by remember { mutableStateOf<String?>(null) }
    var mode by remember { mutableStateOf(QueueDeckMode.Stack) }
    var draggedHeight by remember { mutableStateOf<Dp?>(null) }
    var deck by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val list = rememberLazyListState()
    val density = LocalDensity.current
    val hasLostLocal = entries.any { it.uncertain }
    val row =
        with(density) {
            (14.sp.toDp() + 26.dp).coerceAtLeast(if (hasLostLocal) 54.dp else 44.dp)
        }
    val threshold = with(density) { 64.dp.toPx() }

    fun closeDetail() {
        if (detail != null) {
            detail = null
            latestActions.value.dragging(false)
        }
    }

    DisposableEffect(drag) {
        onDispose {
            drag.finish(false) { _, _ -> }
            closeDetail()
        }
    }
    // Only a stack of local cards can collapse. Keep the draft edit subscription here.
    val isStack = entries.size > 3
    if (isStack) {
        LaunchedEffect(collapseSignal.intValue) {
            if (detail == null && drag.card == null) mode = QueueDeckMode.Stack
        }
    } else {
        LaunchedEffect(entries.size) { mode = QueueDeckMode.Stack }
    }
    val selected = entries.firstOrNull { it.id == detail }
    if (selected != null) {
        QueueCardDetail(
            selected,
            entries.indexOf(selected) + 1,
            actions.edit,
            actions.remove,
            ::closeDetail,
            actions.reviewed,
            actions.toComposer,
        )
    } else if (detail != null) {
        LaunchedEffect(detail) { closeDetail() }
    }

    val totalCount =
        when {
            serverQueueRows.isNotEmpty() -> serverQueueRows.size + entries.size
            entries.isNotEmpty() -> entries.size
            else -> serverQueueCount
        }
    val hasLostRows = serverQueueRows.any { it.isLostUnknown } || serverQueueUnconfirmed || hasLostLocal
    val isPaused = queue.paused || serverQueueHeld || hasLostRows || detachedHold != null
    val hasError = !serverQueueError.isNullOrBlank()
    val canInlineResume = isPaused && (onResumeServerQueue != null || resumeId != null)
    val headerLabel =
        when {
            totalCount > 0 && isPaused -> "$totalCount 条排队 · 已暂停"
            totalCount > 0 -> "$totalCount 条排队"
            isPaused -> "队列已暂停"
            else -> "排队中"
        }

    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val panelShape = RoundedCornerShape(18.dp)

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(bottom = 6.dp)
                .clip(panelShape)
                .background(scheme.surfaceContainerLow, panelShape)
                .border(
                    0.5.dp,
                    if (hasError) semantic.danger.copy(alpha = 0.45f) else scheme.outlineVariant.copy(alpha = 0.55f),
                    panelShape,
                ).testTag("unified-queue-panel"),
    ) {
        // Unified slim inline header: `N 条排队 · 已暂停` + direct in-place `继续`
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 40.dp)
                    .padding(start = 12.dp, end = 8.dp, top = 4.dp, bottom = 4.dp)
                    .testTag("queue-inline-header"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            hasError -> semantic.danger
                            isPaused -> semantic.warning
                            else -> scheme.primary
                        },
                        CircleShape,
                    ),
            )
            Text(
                text = headerLabel,
                style = MaterialTheme.typography.labelLarge.tabular(),
                fontWeight = FontWeight.Medium,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (canInlineResume) {
                val resumePillShape = RoundedCornerShape(10.dp)
                Box(
                    modifier =
                        Modifier
                            .heightIn(min = 36.dp)
                            .clip(resumePillShape)
                            .clickable(
                                enabled = !serverQueueResuming,
                                role = Role.Button,
                                onClickLabel = "继续队列",
                            ) {
                                if (serverQueueHeld && onResumeServerQueue != null) {
                                    onResumeServerQueue()
                                } else if (resumeId != null) {
                                    actions.resume(resumeId)
                                } else {
                                    onResumeServerQueue?.invoke()
                                }
                            }.testTag("queue-inline-resume"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (serverQueueResuming) "恢复中…" else "继续",
                        modifier =
                            Modifier
                                .clip(resumePillShape)
                                .background(scheme.primaryContainer, resumePillShape)
                                .padding(horizontal = 12.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color =
                            if (serverQueueResuming) {
                                scheme.onPrimaryContainer.copy(alpha = 0.55f)
                            } else {
                                scheme.onPrimaryContainer
                            },
                        maxLines = 1,
                    )
                }
            }
        }

        if (hasError && serverQueueError != null) {
            Text(
                text = serverQueueError,
                style = MaterialTheme.typography.labelSmall,
                color = semantic.danger,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 6.dp),
            )
        }

        // Detached worker hold inline probe progress / expired recovery actions
        if (detachedHold != null) {
            HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.4f))
            DetachedHoldInlineRow(
                hold = detachedHold,
                onRecheck = onRecheckDetachedHold,
                onInspectProgress = onInspectDetachedProgress,
                onKeepPaused = onKeepDetachedPaused,
                nowProvider = nowProvider,
            )
        }

        // Server-side queue rows (including lost/unknown rows with inline `重启期间该轮次已丢失` + `丢弃`)
        if (serverQueueRows.isNotEmpty()) {
            serverQueueRows.forEachIndexed { idx, serverRow ->
                HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.4f))
                ServerQueueInlineRow(
                    row = serverRow,
                    number = idx + 1,
                    onDiscardLost = onDiscardLost?.let { discard -> { discard(serverRow) } },
                    onCancel =
                        if (serverRow.canCancel && !serverRow.isLostUnknown && onCancelServerRow != null) {
                            { onCancelServerRow(serverRow) }
                        } else {
                            null
                        },
                )
            }
        }

        // Local queue rows (preserves reorder, drag-to-composer, drag-to-steer, and >3 stack collapse)
        if (entries.isNotEmpty()) {
            HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.4f))
            val localNumberOffset = serverQueueRows.size
            BoxWithConstraints(Modifier.fillMaxWidth().zIndex(1f)) {
                val available = if (maxHeight == Dp.Infinity) row * 10 else maxHeight
                val dividerSpace = (entries.size - 1).coerceAtLeast(0).dp
                val natural = row * entries.size + dividerSpace
                val listHeight = natural.coerceAtMost(available)
                val stackHeight = (row + 4.dp).coerceAtMost(listHeight)
                val peekHeight = (row * 3 + 2.dp + 4.dp).coerceAtMost(listHeight)
                val resizing = draggedHeight != null
                val operating = drag.card != null
                val showAll = !isStack || mode == QueueDeckMode.List || resizing || operating
                val shown =
                    when {
                        showAll -> entries
                        mode == QueueDeckMode.Stack -> entries.take(1)
                        else -> entries.take(3)
                    }
                val wanted =
                    when {
                        resizing -> draggedHeight!!.coerceIn(stackHeight, listHeight)
                        showAll -> listHeight
                        mode == QueueDeckMode.Stack -> stackHeight
                        else -> peekHeight
                    }
                val height by animateDpAsState(
                    wanted,
                    if (resizing) snap() else HermesMotionTokens.spatialDefaultSpec(),
                    label = "队列展开高度",
                )
                val reorder =
                    rememberReorderableLazyListState(list) { from, to ->
                        if (drag.card?.entry?.id == from.key && drag.target == QueueDrop.Sort) {
                            latestActions.value.move(from.key as String, to.key as String)
                        }
                    }

                fun finish(released: Boolean) {
                    drag.finish(released) { held, target ->
                        when (target) {
                            QueueDrop.Composer -> actions.toComposer(held.entry.id)
                            QueueDrop.Steer -> actions.steerCard(held.entry.id, held.turn)
                            QueueDrop.Sort -> Unit
                        }
                    }
                }

                val touch =
                    QueueDeckTouch(
                        rowHeight = with(density) { row.toPx() },
                        allowOpening = isStack && mode != QueueDeckMode.List,
                        allowClosing = isStack && mode != QueueDeckMode.Stack && !list.canScrollBackward,
                        bounds = deck,
                        onPointer = { finger ->
                            val top = deck?.takeIf { it.isAttached }?.positionInRoot()?.y
                            if (top != null) {
                                drag.track(
                                    finger,
                                    composerBounds,
                                    top,
                                    threshold,
                                    drag.card?.canSteer == true,
                                )
                            }
                        },
                        draggingCard = { drag.card != null },
                        resize = { pixels ->
                            draggedHeight = with(density) { pixels.toDp() }.coerceIn(stackHeight, listHeight)
                        },
                        settle = {
                            val releasedAt = draggedHeight
                            if (releasedAt != null) {
                                val anchors =
                                    listOf(
                                        QueueDeckMode.Stack to stackHeight,
                                        QueueDeckMode.Peek to peekHeight,
                                        QueueDeckMode.List to listHeight,
                                    )
                                mode =
                                    if (releasedAt >= listHeight) {
                                        QueueDeckMode.List
                                    } else {
                                        anchors.minBy { abs((releasedAt - it.second).value) }.first
                                    }
                            }
                            draggedHeight = null
                        },
                    )
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(height)
                        .onGloballyPositioned { deck = it }
                        .queueDeckGestures(touch)
                        .testTag("queue-cards"),
                ) {
                    LazyColumn(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .height(height)
                                .testTag("queue-list"),
                        state = list,
                        userScrollEnabled = !resizing && (mode == QueueDeckMode.List || !isStack),
                    ) {
                        itemsIndexed(shown, key = { _, entry -> entry.id }) { index, entry ->
                            ReorderableItem(reorder, entry.id) { dragging ->
                                var cardLayout by remember { mutableStateOf<LayoutCoordinates?>(null) }
                                val canSteerCard =
                                    canSteer &&
                                        !isStack &&
                                        !entry.uncertain &&
                                        !entry.draftOnly &&
                                        entry.attachments.isEmpty() &&
                                        !entry.hasSources

                                val detector =
                                    rememberQueueDragDetector(
                                        lift = { at ->
                                            cardLayout?.takeIf { it.isAttached && !entry.uncertain }?.let { coordinates ->
                                                drag.lift(
                                                    HeldQueueCard(entry, localNumberOffset + index + 1, live, canSteerCard, at),
                                                    coordinates.localToRoot(at),
                                                )
                                            }
                                        },
                                        finish = { released ->
                                            if (drag.card?.entry?.id == entry.id) {
                                                finish(released)
                                            }
                                        },
                                    )
                                val stacked =
                                    if (!showAll && index == shown.lastIndex) {
                                        entries.size - shown.size
                                    } else {
                                        0
                                    }

                                fun open() {
                                    if (stacked > 0 && !entry.uncertain) {
                                        mode =
                                            if (mode == QueueDeckMode.Stack) {
                                                QueueDeckMode.Peek
                                            } else {
                                                QueueDeckMode.List
                                            }
                                    } else {
                                        actions.dragging(true)
                                        detail = entry.id
                                    }
                                }
                                val otherActions =
                                    buildList {
                                        if (entry.uncertain) {
                                            if (isStack && mode != QueueDeckMode.List) {
                                                add(
                                                    CustomAccessibilityAction("展开全部") {
                                                        mode = QueueDeckMode.List
                                                        true
                                                    },
                                                )
                                            }
                                            return@buildList
                                        }
                                        add(
                                            CustomAccessibilityAction("放回输入框") {
                                                actions.toComposer(entry.id)
                                                true
                                            },
                                        )
                                        entries.getOrNull(index - 1)?.let { previous ->
                                            add(
                                                CustomAccessibilityAction("上移") {
                                                    actions.move(entry.id, previous.id)
                                                    true
                                                },
                                            )
                                        }
                                        entries.getOrNull(index + 1)?.let { next ->
                                            add(
                                                CustomAccessibilityAction("下移") {
                                                    actions.move(entry.id, next.id)
                                                    true
                                                },
                                            )
                                        }
                                        if (canSteerCard) {
                                            add(
                                                CustomAccessibilityAction("立即插话") {
                                                    actions.steerCard(entry.id, live)
                                                    true
                                                },
                                            )
                                        }
                                        if (isStack && mode != QueueDeckMode.List) {
                                            add(
                                                CustomAccessibilityAction("展开全部") {
                                                    mode = QueueDeckMode.List
                                                    true
                                                },
                                            )
                                        }
                                        if (isStack && mode != QueueDeckMode.Stack) {
                                            add(
                                                CustomAccessibilityAction("收起队列") {
                                                    mode = QueueDeckMode.Stack
                                                    true
                                                },
                                            )
                                        }
                                    }
                                Column(Modifier.fillMaxWidth()) {
                                    if (index > 0) {
                                        HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.35f))
                                    }
                                    QueueCardFace(
                                        p = p,
                                        entry = entry,
                                        number = localNumberOffset + index + 1,
                                        height = row,
                                        modifier =
                                            Modifier
                                                .onGloballyPositioned { cardLayout = it }
                                                .draggableHandle(
                                                    dragGestureDetector = detector,
                                                    onDragStopped = {
                                                        if (drag.card?.entry?.id == entry.id) {
                                                            finish(false)
                                                        }
                                                    },
                                                ).graphicsLayer { alpha = if (dragging) 0.18f else 1f },
                                        stacked = stacked,
                                        paused = false,
                                        onClick = ::open,
                                        onResume = null,
                                        alternatives = otherActions,
                                        flat = true,
                                        lostCaption = if (entry.uncertain) "发送结果待核实" else null,
                                        onDiscardLost = null,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DetachedHoldInlineRow(
    hold: InlineDetachedHold,
    onRecheck: (() -> Unit)?,
    onInspectProgress: (() -> Unit)?,
    onKeepPaused: (() -> Unit)?,
    nowProvider: () -> Long,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    var nowMs by remember(hold.checkDeadlineAtMs) { mutableLongStateOf(nowProvider()) }
    LaunchedEffect(hold.checkDeadlineAtMs) {
        while (true) {
            val current = nowProvider()
            nowMs = current
            if (current >= hold.checkDeadlineAtMs) break
            delay(1_000L)
        }
    }
    val remainingMs = (hold.checkDeadlineAtMs - nowMs).coerceAtLeast(0L)
    val active = remainingMs > 0L

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .testTag(if (active) "detached-hold-probing" else "detached-hold-expired"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (active) {
            val remainingSec = ((remainingMs + 999L) / 1000L).coerceAtLeast(1L)
            val totalMs = (hold.checkDeadlineAtMs - hold.firstDetectedAtMs).coerceAtLeast(1_000L)
            val progress = ((nowMs - hold.firstDetectedAtMs).toFloat() / totalMs.toFloat()).coerceIn(0.05f, 1f)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "正在检查上一次运行",
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurface,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${remainingSec}s",
                    style = MaterialTheme.typography.labelMedium.tabular(),
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(CircleShape)
                        .background(scheme.surfaceContainerHighest, CircleShape),
            ) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth(progress)
                            .height(3.dp)
                            .clip(CircleShape)
                            .background(scheme.primary, CircleShape),
                )
            }
        } else {
            Text(
                text = "聊天已暂停。上一次运行可能仍在进行。",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurface,
            )
            hold.statusNotice?.takeIf(String::isNotBlank)?.let { notice ->
                Text(
                    text = notice,
                    style = MaterialTheme.typography.labelSmall,
                    color = semantic.warning,
                )
            }
            if (onRecheck != null || onInspectProgress != null || onKeepPaused != null) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (onRecheck != null) {
                        InlineQueueSubtleAction(
                            label = if (hold.rechecking) "检查中…" else "再次检查",
                            enabled = !hold.rechecking,
                            emphasized = true,
                            tag = "detached-hold-recheck",
                            onClick = onRecheck,
                        )
                    }
                    if (onInspectProgress != null) {
                        InlineQueueSubtleAction(
                            label = "查看进度",
                            enabled = true,
                            tag = "detached-hold-inspect",
                            onClick = onInspectProgress,
                        )
                    }
                    if (onKeepPaused != null) {
                        InlineQueueSubtleAction(
                            label = "保持暂停",
                            enabled = true,
                            tag = "detached-hold-keep-paused",
                            onClick = onKeepPaused,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun InlineQueueSubtleAction(
    label: String,
    enabled: Boolean,
    tag: String,
    emphasized: Boolean = false,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier =
            Modifier
                .heightIn(min = 34.dp)
                .clip(shape)
                .background(if (emphasized) scheme.surfaceContainerHigh else scheme.surfaceContainer, shape)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(horizontal = 10.dp, vertical = 5.dp)
                .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (emphasized) FontWeight.Medium else FontWeight.Normal,
            color =
                when {
                    !enabled -> scheme.onSurfaceVariant.copy(alpha = 0.45f)
                    emphasized -> scheme.primary
                    else -> scheme.onSurfaceVariant
                },
            maxLines = 1,
        )
    }
}

@Composable
private fun ServerQueueInlineRow(
    row: ServerQueueRow,
    number: Int,
    onDiscardLost: (() -> Unit)?,
    onCancel: (() -> Unit)?,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val typography = MaterialTheme.typography
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = if (row.isLostUnknown) 52.dp else 44.dp)
                .padding(start = 10.dp, end = 8.dp, top = 6.dp, bottom = 6.dp)
                .testTag("server-queue-row-${row.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(if (row.isLostUnknown) semantic.warningContainer else scheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = number.toString(),
                color = if (row.isLostUnknown) semantic.onWarningContainer else scheme.onSurfaceVariant,
                style = typography.labelSmall.tabular(),
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            val singleLineText =
                remember(row.text) {
                    row.text
                        .ifBlank { "附件消息" }
                        .replace('\r', ' ')
                        .replace('\n', ' ')
                }
            Text(
                text = singleLineText,
                style = typography.bodyMedium,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            when {
                row.isLostUnknown -> {
                    Text(
                        text = "重启期间该轮次已丢失",
                        style = typography.labelSmall,
                        color = semantic.warning,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("queue-lost-caption-${row.id}"),
                    )
                }
                row.transferring -> {
                    Text(
                        text = "转入执行中",
                        style = typography.labelSmall,
                        color = scheme.primary,
                        maxLines = 1,
                    )
                }
                row.status == "started" -> {
                    Text(
                        text = "执行中",
                        style = typography.labelSmall,
                        color = scheme.primary,
                        maxLines = 1,
                    )
                }
            }
        }
        if (row.isLostUnknown && onDiscardLost != null) {
            val pillShape = RoundedCornerShape(10.dp)
            Box(
                modifier =
                    Modifier
                        .heightIn(min = 38.dp)
                        .clip(pillShape)
                        .clickable(role = Role.Button, onClickLabel = "丢弃丢失轮次", onClick = onDiscardLost)
                        .testTag("queue-discard-lost-${row.id}"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "丢弃",
                    modifier =
                        Modifier
                            .clip(pillShape)
                            .background(semantic.dangerContainer, pillShape)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    style = typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = semantic.onDangerContainer,
                    maxLines = 1,
                )
            }
        } else if (onCancel != null) {
            HermesIconButton(
                icon = AppIconName.Close,
                contentDescription = "取消排队",
                compact = true,
                glyphSize = 16.dp,
                tint = scheme.onSurfaceVariant,
                onClick = onCancel,
                modifier = Modifier.testTag("queue-cancel-${row.id}"),
            )
        }
    }
}

/** Keep the held card above both the editor and the scrollable portion it came from. */
@Composable
internal fun BoxScope.QueueCardPreview(
    p: Palette,
    queue: ComposerQueue,
    drag: QueueCardDrag,
    reduced: Boolean,
) {
    val held = drag.card ?: return
    val index = queue.entries.indexOfFirst { it.id == held.entry.id }
    if (index < 0) return
    val row = with(LocalDensity.current) { (14.sp.toDp() + 24.dp).coerceAtLeast(48.dp) }
    var origin by remember { mutableStateOf(Offset.Zero) }
    val hint =
        when (drag.target) {
            QueueDrop.Steer -> "松开插话"
            QueueDrop.Composer -> "松开以放回输入框"
            QueueDrop.Sort -> null
        }
    Box(Modifier.matchParentSize().onGloballyPositioned { origin = it.positionInRoot() }) {
        QueueCardFace(
            p,
            held.entry,
            index + 1,
            row,
            modifier =
                Modifier.clearAndSetSemantics { }.graphicsLayer {
                    translationX = drag.point.x - held.grab.x - origin.x
                    translationY = drag.point.y - held.grab.y - origin.y
                    scaleX = if (reduced) 1f else 1.015f
                    scaleY = scaleX
                    shadowElevation = 4.dp.toPx()
                    shape = RoundedCornerShape(16.dp)
                },
            dragHint = hint,
        )
    }
}
