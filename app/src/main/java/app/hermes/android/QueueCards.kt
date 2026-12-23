package app.hermes.android

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import app.hermes.android.designsystem.HermesMotionTokens
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import kotlin.math.abs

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

@Composable
internal fun QueueCards(
    p: Palette,
    queue: ComposerQueue,
    resumeId: String?,
    actions: ComposerQueueActions,
    live: LiveTurn?,
    composerBounds: Rect,
    drag: QueueCardDrag,
    modifier: Modifier = Modifier,
    collapseSignal: Int = 0,
    canSteer: Boolean = live != null && !live.finished,
) {
    val latestActions = rememberUpdatedState(actions)

    var detail by remember { mutableStateOf<String?>(null) }
    var mode by remember { mutableStateOf(QueueDeckMode.Stack) }
    var draggedHeight by remember { mutableStateOf<Dp?>(null) }
    var deck by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val list = rememberLazyListState()
    val density = LocalDensity.current
    val row = with(density) { (14.sp.toDp() + 24.dp).coerceAtLeast(if (queue.paused) 52.dp else 48.dp) }
    val threshold = with(density) { 64.dp.toPx() }
    val entries = queue.entries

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
    LaunchedEffect(collapseSignal) {
        if (detail == null && drag.card == null) mode = QueueDeckMode.Stack
    }
    LaunchedEffect(entries.size) {
        if (entries.size <= 3) mode = QueueDeckMode.Stack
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

    BoxWithConstraints(modifier.fillMaxWidth().zIndex(1f)) {
        // The parent has already measured the editor and the attachment picker.
        val available = if (maxHeight == Dp.Infinity) row * 10 else maxHeight
        val natural = row * entries.size
        val listHeight = natural.coerceAtMost(available)
        val stackHeight = (row + 8.dp).coerceAtMost(listHeight)
        val peekHeight = (row * 3 + 8.dp).coerceAtMost(listHeight)
        val isStack = entries.size > 3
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
                                anchors
                                    .minBy {
                                        abs((releasedAt - it.second).value)
                                    }.first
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
            if (!showAll) {
                val scheme = MaterialTheme.colorScheme
                val shape = RoundedCornerShape(18.dp)
                for (layer in 2 downTo 1) {
                    val backSurface = if (layer == 2) scheme.surfaceContainerHigh else scheme.surfaceContainer
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .padding(
                                start = (layer * 5).dp,
                                end = (layer * 5).dp,
                                bottom = ((2 - layer) * 4).dp,
                            ).fillMaxWidth()
                            .height((row - 4.dp).coerceAtLeast(0.dp))
                            .background(backSurface, shape)
                            .border(0.5.dp, scheme.outlineVariant.copy(alpha = 0.5f), shape),
                    )
                }
            }
            LazyColumn(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(
                            if (showAll) height else (height - 8.dp).coerceAtLeast(0.dp),
                        ).testTag("queue-list"),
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
                                            HeldQueueCard(entry, index + 1, live, canSteerCard, at),
                                            coordinates.localToRoot(at),
                                        )
                                    }
                                },
                                finish = { released ->
                                    if (drag.card?.entry?.id ==
                                        entry.id
                                    ) {
                                        finish(released)
                                    }
                                },
                            )
                        val stacked =
                            if (!showAll &&
                                index == shown.lastIndex
                            ) {
                                entries.size - shown.size
                            } else {
                                0
                            }

                        fun open() {
                            if (stacked > 0 && !entry.uncertain) {
                                mode =
                                    if (mode ==
                                        QueueDeckMode.Stack
                                    ) {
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
                        QueueCardFace(
                            p,
                            entry,
                            index + 1,
                            row,
                            modifier =
                                Modifier
                                    .onGloballyPositioned { cardLayout = it }
                                    .draggableHandle(
                                        dragGestureDetector = detector,
                                        onDragStopped = {
                                            if (drag.card?.entry?.id ==
                                                entry.id
                                            ) {
                                                finish(false)
                                            }
                                        },
                                    ).graphicsLayer { alpha = if (dragging) 0.18f else 1f },
                            stacked = stacked,
                            paused = queue.paused && index == 0,
                            onClick = ::open,
                            onResume =
                                { actions.resume(entry.id) }.takeIf {
                                    queue.paused && entry.id == resumeId
                                },
                            alternatives = otherActions,
                        )
                    }
                }
            }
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
                    shape = RoundedCornerShape(18.dp)
                },
            dragHint = hint,
        )
    }
}
