package app.hermes.android

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal const val UNREAD_WATERDROP_SNAP_THRESHOLD_DP: Float = 56f

private val WaterdropSnapBackSpring =
    spring<Offset>(
        dampingRatio = 0.55f,
        stiffness = 450f,
    )

@Composable
internal fun UnreadBadge(
    unread: UnreadSnapshot,
    tag: String,
    prepare: (UnreadSnapshot) -> PendingRead?,
    modifier: Modifier = Modifier,
    all: Boolean = false,
    dot: Boolean = false,
    counterAlignment: Alignment = Alignment.Center,
    prominent: Boolean = false,
    selected: Boolean = false,
    onClick: (() -> Unit)? = null,
    onCommittedBurst: ((Offset) -> Unit)? = null,
    previewDragOffset: Offset? = null,
) {
    val colors = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    var burstOriginOffset by remember(tag) { mutableStateOf<Offset?>(null) }
    val burstProgress = remember(tag) { Animatable(0f) }
    var burstJob by remember(tag) { mutableStateOf<Job?>(null) }

    if (unread.count <= 0) {
        val activeBurst = burstOriginOffset
        if (activeBurst != null) {
            Box(Modifier.size(1.dp), contentAlignment = Alignment.Center) {
                UnreadWaterdropBurstPopup(
                    offset = activeBurst,
                    progress = burstProgress.value,
                    color = colors.error,
                )
            }
        }
        return
    }

    val target = rememberGuidanceTarget(GuidanceCue.Unread, tag to unread)
    val currentTarget by rememberUpdatedState(target)
    val accent = guidanceAccent(target)
    val feedback = LocalHapticFeedback.current
    val snapshot by rememberUpdatedState(unread)
    val begin by rememberUpdatedState(prepare)
    val currentOnClick by rememberUpdatedState(onClick)
    val currentOnCommittedBurst by rememberUpdatedState(onCommittedBurst)
    val currentReducedMotion by rememberUpdatedState(reducedMotion)

    var liveTravel by remember(tag) { mutableStateOf(Offset.Zero) }
    var dragging by remember(tag) { mutableStateOf(false) }
    var snapped by remember(tag) { mutableStateOf(false) }
    var armed by remember(tag) { mutableStateOf(false) }

    val snapBackOffset = remember(tag) { Animatable(Offset.Zero, Offset.VectorConverter) }
    var snapBackActive by remember(tag) { mutableStateOf(false) }
    var snapBackSnapped by remember(tag) { mutableStateOf(false) }
    var snapBackJob by remember(tag) { mutableStateOf<Job?>(null) }

    val thresholdPx = with(density) { UNREAD_WATERDROP_SNAP_THRESHOLD_DP.dp.toPx() }
    val isPreviewing = previewDragOffset != null && previewDragOffset != Offset.Zero
    val effectiveTravel =
        when {
            isPreviewing -> previewDragOffset!!
            dragging -> liveTravel
            snapBackActive -> snapBackOffset.value
            else -> Offset.Zero
        }
    val effectiveSnapped =
        when {
            isPreviewing -> previewDragOffset!!.getDistance() >= thresholdPx
            dragging -> snapped
            snapBackActive -> snapBackSnapped
            else -> false
        }
    val effectiveArmed =
        when {
            isPreviewing -> previewDragOffset!!.getDistance() >= thresholdPx
            dragging -> armed
            else -> false
        }
    val showDragOverlay = effectiveTravel != Offset.Zero

    val label = if (all) "全部标为已读" else "标为已读"
    Box(
        modifier
            .size(HandTarget)
            .border(1.5.dp, accent, CircleShape)
            .testTag(tag)
            .clearAndSetSemantics {
                if (currentOnClick != null) {
                    role = Role.Tab
                    this.selected = selected
                    contentDescription = if (all) "全部" else label
                    onClick(label = if (all) "查看全部会话" else label) {
                        currentOnClick?.invoke()
                        true
                    }
                }
                stateDescription = if (dot) "已标为未读" else "${unread.count} 项未读"
                customActions = listOf(CustomAccessibilityAction(label) { begin(unread)?.finish(snapshot) == true })
            }.pointerInput(tag, thresholdPx) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    snapBackJob?.cancel()
                    snapBackActive = false
                    snapBackSnapped = false
                    val captured = begin(snapshot)
                    val attempt = currentTarget
                    var peak = 0f
                    var localTravel = Offset.Zero
                    var localArmed = false
                    var localSnapped = false

                    fun move(position: Offset) {
                        localTravel = position - down.position
                        val distance = localTravel.getDistance()
                        peak = maxOf(peak, distance)
                        val nextArmed = distance >= thresholdPx
                        if (nextArmed && !localArmed) {
                            feedback.performHapticFeedback(HapticFeedbackType.LongPress)
                            localSnapped = true
                        } else if (!nextArmed && localSnapped && distance < thresholdPx * 0.42f) {
                            localSnapped = false
                        }
                        localArmed = nextArmed
                        liveTravel = localTravel
                        armed = localArmed
                        snapped = localSnapped
                    }

                    val start =
                        awaitTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                    if (start == null) {
                        val up = currentEvent.changes.firstOrNull { it.id == down.id }
                        if (up != null && !up.pressed && !up.isConsumed) {
                            currentOnClick?.invoke()
                        }
                        return@awaitEachGesture
                    }

                    dragging = true
                    var committed = false
                    var released = false
                    try {
                        move(start.position)
                        released =
                            drag(start.id) { change ->
                                change.consume()
                                move(change.position)
                            }
                        when {
                            released && localArmed -> {
                                committed = captured?.finish(snapshot) == true
                                if (committed) attempt?.mastered() else attempt?.cancel()
                            }
                            released &&
                                captured != null &&
                                currentTarget === attempt &&
                                peak < thresholdPx &&
                                localTravel.getDistance() >= thresholdPx * 0.62f &&
                                localTravel.getDistance() >= peak * 0.9f -> attempt?.missed()
                            else -> attempt?.cancel()
                        }
                    } finally {
                        val releaseTravel = localTravel
                        val wasSnapped = localSnapped
                        dragging = false
                        liveTravel = Offset.Zero
                        armed = false
                        snapped = false
                        if (committed) {
                            currentOnCommittedBurst?.invoke(releaseTravel)
                            if (!currentReducedMotion && currentOnCommittedBurst == null) {
                                burstJob?.cancel()
                                burstOriginOffset = releaseTravel
                                burstJob =
                                    scope.launch {
                                        burstProgress.snapTo(0f)
                                        burstProgress.animateTo(1f, tween(240, easing = FastOutSlowInEasing))
                                        burstOriginOffset = null
                                    }
                            }
                        } else if (releaseTravel != Offset.Zero && !currentReducedMotion) {
                            snapBackJob?.cancel()
                            snapBackActive = true
                            snapBackSnapped = wasSnapped
                            snapBackJob =
                                scope.launch {
                                    try {
                                        snapBackOffset.snapTo(releaseTravel)
                                        snapBackOffset.animateTo(Offset.Zero, WaterdropSnapBackSpring)
                                    } finally {
                                        snapBackActive = false
                                        snapBackSnapped = false
                                    }
                                }
                        }
                    }
                }
            },
        contentAlignment = counterAlignment,
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (!showDragOverlay) {
                Counter(
                    count = unread.count,
                    dot = dot,
                    prominent = prominent,
                    selected = selected,
                    attachedToBridge = false,
                    detachedArmed = false,
                )
                GuidanceHint(target, if (all) R.string.parity_hint_all else null)
            } else {
                // Keep identical resting anchor layout footprint while rendering unclipped waterdrop overlay.
                Box(Modifier.graphicsLayer { alpha = 0f }) {
                    Counter(
                        count = unread.count,
                        dot = dot,
                        prominent = prominent,
                        selected = selected,
                        attachedToBridge = false,
                        detachedArmed = false,
                    )
                }
                if (!effectiveSnapped) {
                    WaterdropBridgePopup(
                        count = unread.count,
                        dot = dot,
                        prominent = prominent,
                        travel = effectiveTravel,
                        thresholdPx = thresholdPx,
                        fillColor = colors.error,
                    )
                } else {
                    Popup(
                        alignment = Alignment.Center,
                        offset = effectiveTravel.round(),
                        properties = PopupProperties(focusable = false, clippingEnabled = false),
                    ) {
                        Counter(
                            count = unread.count,
                            dot = dot,
                            prominent = prominent,
                            selected = false,
                            attachedToBridge = false,
                            detachedArmed = effectiveArmed,
                        )
                    }
                }
            }
            val activeBurst = burstOriginOffset
            if (activeBurst != null) {
                UnreadWaterdropBurstPopup(
                    offset = activeBurst,
                    progress = burstProgress.value,
                    color = colors.error,
                )
            }
        }
    }
}

@Composable
private fun WaterdropBridgePopup(
    count: Int,
    dot: Boolean,
    prominent: Boolean,
    travel: Offset,
    thresholdPx: Float,
    fillColor: Color,
) {
    Popup(
        alignment = Alignment.Center,
        properties = PopupProperties(focusable = false, clippingEnabled = false),
    ) {
        Box(
            modifier = Modifier.size(188.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val origin = Offset(size.width / 2f, size.height / 2f)
                val dragged = origin + travel
                val dx = dragged.x - origin.x
                val dy = dragged.y - origin.y
                val distance = travel.getDistance()
                if (distance > 0.5f) {
                    val tension = (distance / thresholdPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
                    val draggedRadius =
                        when {
                            dot -> 6.dp.toPx()
                            prominent -> 13.5.dp.toPx()
                            else -> 10.5.dp.toPx()
                        }
                    val originRadius = (draggedRadius * 0.86f * (1f - 0.68f * tension)).coerceAtLeast(2.6.dp.toPx())
                    val ux = dx / distance
                    val uy = dy / distance
                    val nx = -uy
                    val ny = ux

                    val p1 = Offset(origin.x + nx * originRadius, origin.y + ny * originRadius)
                    val p2 = Offset(origin.x - nx * originRadius, origin.y - ny * originRadius)
                    val p3 = Offset(dragged.x - nx * draggedRadius, dragged.y - ny * draggedRadius)
                    val p4 = Offset(dragged.x + nx * draggedRadius, dragged.y + ny * draggedRadius)

                    val pinch = (1f - tension).coerceIn(0f, 1f)
                    val c1a =
                        Offset(
                            origin.x + dx * 0.28f + nx * (originRadius * 0.45f * pinch),
                            origin.y + dy * 0.28f + ny * (originRadius * 0.45f * pinch),
                        )
                    val c2a =
                        Offset(
                            origin.x + dx * 0.62f + nx * (draggedRadius * 0.28f * pinch),
                            origin.y + dy * 0.62f + ny * (draggedRadius * 0.28f * pinch),
                        )
                    val c1b =
                        Offset(
                            origin.x + dx * 0.62f - nx * (draggedRadius * 0.28f * pinch),
                            origin.y + dy * 0.62f - ny * (draggedRadius * 0.28f * pinch),
                        )
                    val c2b =
                        Offset(
                            origin.x + dx * 0.28f - nx * (originRadius * 0.45f * pinch),
                            origin.y + dy * 0.28f - ny * (originRadius * 0.45f * pinch),
                        )

                    val bridgePath =
                        Path().apply {
                            moveTo(p1.x, p1.y)
                            cubicTo(c1a.x, c1a.y, c2a.x, c2a.y, p4.x, p4.y)
                            lineTo(p3.x, p3.y)
                            cubicTo(c1b.x, c1b.y, c2b.x, c2b.y, p2.x, p2.y)
                            close()
                        }
                    drawCircle(color = fillColor, radius = originRadius, center = origin)
                    drawPath(path = bridgePath, color = fillColor)
                    drawCircle(color = fillColor, radius = draggedRadius * 0.96f, center = dragged)
                }
            }
            Box(modifier = Modifier.offset { travel.round() }) {
                Counter(
                    count = count,
                    dot = dot,
                    prominent = prominent,
                    selected = false,
                    attachedToBridge = true,
                    detachedArmed = false,
                )
            }
        }
    }
}

@Composable
internal fun UnreadWaterdropBurstPopup(
    offset: Offset,
    progress: Float,
    color: Color = MaterialTheme.colorScheme.error,
) {
    val p = progress.coerceIn(0f, 1f)
    if (p >= 1f) return
    Popup(
        alignment = Alignment.Center,
        offset = offset.round(),
        properties = PopupProperties(focusable = false, clippingEnabled = false),
    ) {
        Canvas(Modifier.size(88.dp)) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val alpha = (1f - p).coerceIn(0f, 1f)
            val ringRadius = (10.dp + 18.dp * p).toPx()
            val ringStroke = (2.dp * (1f - p * 0.75f)).toPx().coerceAtLeast(0.5f)
            drawCircle(
                color = color.copy(alpha = alpha * 0.55f),
                radius = ringRadius,
                center = center,
                style = Stroke(width = ringStroke),
            )
            val particleCount = 7
            val maxTravel = 28.dp.toPx()
            val minTravel = 5.dp.toPx()
            for (i in 0 until particleCount) {
                val angle = (2.0 * PI * i / particleCount) + 0.32
                val radiusScale = if (i % 2 == 0) 1f else 0.72f
                val travelDist = minTravel + (maxTravel * radiusScale) * p
                val dropletRadius = (4.2.dp.toPx() * radiusScale * (1f - p)).coerceAtLeast(0f)
                if (dropletRadius > 0.3f) {
                    val pos =
                        Offset(
                            center.x + (cos(angle) * travelDist).toFloat(),
                            center.y + (sin(angle) * travelDist).toFloat(),
                        )
                    drawCircle(
                        color = color.copy(alpha = alpha * 0.92f),
                        radius = dropletRadius,
                        center = pos,
                    )
                }
            }
        }
    }
}

@Composable
private fun Counter(
    count: Int,
    dot: Boolean,
    prominent: Boolean,
    selected: Boolean,
    attachedToBridge: Boolean,
    detachedArmed: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val sizeModifier =
        when {
            dot -> Modifier.size(12.dp)
            prominent -> Modifier.widthIn(min = 28.dp).heightIn(min = 28.dp)
            else -> Modifier.widthIn(min = 21.dp).heightIn(min = 21.dp)
        }
    val scale = if (detachedArmed) 1.08f else 1f
    val borderModifier =
        when {
            attachedToBridge -> Modifier
            prominent && selected -> Modifier.border(2.dp, colors.primaryContainer, CircleShape)
            else -> Modifier.border(1.5.dp, colors.surface, CircleShape)
        }
    Box(
        sizeModifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }.background(colors.error, CircleShape)
            .then(borderModifier),
        contentAlignment = Alignment.Center,
    ) {
        if (!dot) {
            Text(
                text = if (count > 99) "99+" else count.toString(),
                modifier =
                    Modifier.padding(
                        horizontal = if (prominent) 7.dp else 5.dp,
                        vertical = if (prominent) 2.dp else 1.dp,
                    ),
                style = MaterialTheme.typography.labelSmall,
                fontSize = if (prominent) 12.sp else 11.sp,
                maxLines = 1,
                fontWeight = FontWeight.Bold,
                color = colors.onError,
            )
        }
    }
}
