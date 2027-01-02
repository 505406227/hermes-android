package app.hermes.android

import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private val CommentBlue = Color(WebCommentTokens.ACCENT_BLUE_ARGB)
private val CommentFill = Color(WebCommentTokens.ACCENT_FILL_ARGB)
private val CommentPillBg = Color(WebCommentTokens.PILL_BG_ARGB)
private val CommentPillFg = Color(WebCommentTokens.PILL_FG_ARGB)
private val CommentPillSend = Color(WebCommentTokens.PILL_SEND_ARGB)

/**
 * Interactive touch overlay for Live Element Comment Mode:
 * - Tap or long-press picks a DOM element via [onInspectPoint]
 * - Dragging in [WebCommentSelectionTool.BOX_SELECT] draws a marquee and emits [onInspectRect]
 * - When a draft is active, dragging/pinching adjusts its range smoothly ([onAdjustDraftRect])
 * - Displays all saved numbered markers (#1, #2, #3...) simultaneously; tapping a marker opens edit
 */
@Composable
internal fun WebCommentTouchOverlay(
    state: WebCommentSessionState,
    viewport: WebCommentViewport,
    onInspectPoint: (cssX: Float, cssY: Float) -> Unit,
    onInspectRect: (WebCommentRect) -> Unit,
    onAdjustDraftRect: (WebCommentRect) -> Unit,
    onSelectPin: (WebCommentPin) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    var surfaceSize by remember { mutableStateOf(IntSize.Zero) }
    var marqueeStart by remember { mutableStateOf<Offset?>(null) }
    var marqueeEnd by remember { mutableStateOf<Offset?>(null) }

    val vpW = if (viewport.width > 1f) viewport.width else (surfaceSize.width / density.density).coerceAtLeast(1f)
    val vpH = if (viewport.height > 1f) viewport.height else (surfaceSize.height / density.density).coerceAtLeast(1f)
    val scaleX = if (surfaceSize.width > 0) surfaceSize.width / vpW else density.density
    val scaleY = if (surfaceSize.height > 0) surfaceSize.height / vpH else density.density

    fun pxToCss(offset: Offset): Offset =
        Offset(
            x = (offset.x / scaleX).coerceIn(0f, vpW),
            y = (offset.y / scaleY).coerceIn(0f, vpH),
        )

    val draft = state.draft
    val latestDraftRect by rememberUpdatedState(draft?.rect)
    val latestOnAdjustDraftRect by rememberUpdatedState(onAdjustDraftRect)
    val gestureModifier =
        when {
            draft != null ->
                Modifier.pointerInput(draft.draftId, vpW, vpH, scaleX, scaleY) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val currentRect = latestDraftRect ?: return@detectTransformGestures
                        val panCssX = pan.x / scaleX
                        val panCssY = pan.y / scaleY
                        val adjusted =
                            currentRect.adjustedByPinchAndDrag(
                                panX = panCssX,
                                panY = panCssY,
                                scale = zoom,
                                viewportWidth = vpW,
                                viewportHeight = vpH,
                            )
                        latestOnAdjustDraftRect(adjusted)
                    }
                }
            state.tool == WebCommentSelectionTool.BOX_SELECT ->
                Modifier.pointerInput(state.tool, vpW, vpH, scaleX, scaleY) {
                    detectDragGestures(
                        onDragStart = { start ->
                            marqueeStart = start
                            marqueeEnd = start
                        },
                        onDragCancel = {
                            marqueeStart = null
                            marqueeEnd = null
                        },
                        onDragEnd = {
                            val s = marqueeStart
                            val e = marqueeEnd
                            marqueeStart = null
                            marqueeEnd = null
                            if (s != null && e != null) {
                                val cssStart = pxToCss(s)
                                val cssEnd = pxToCss(e)
                                val rect =
                                    WebCommentRect(
                                        x = cssStart.x,
                                        y = cssStart.y,
                                        width = cssEnd.x - cssStart.x,
                                        height = cssEnd.y - cssStart.y,
                                    ).clampedTo(vpW, vpH, minSize = 12f)
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onInspectRect(rect)
                            }
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            marqueeEnd = change.position
                        },
                    )
                }
            else ->
                Modifier.pointerInput(state.tool, vpW, vpH, scaleX, scaleY) {
                    detectTapGestures(
                        onTap = { pos ->
                            val css = pxToCss(pos)
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onInspectPoint(css.x, css.y)
                        },
                        onLongPress = { pos ->
                            val css = pxToCss(pos)
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onInspectPoint(css.x, css.y)
                        },
                    )
                }
        }

    Box(
        modifier =
            modifier
                .fillMaxSize()
                .onSizeChanged { surfaceSize = it }
                .then(gestureModifier)
                .testTag("web-comment-overlay"),
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val strokePx = with(density) { 2.dp.toPx() }
            val cornerPx = with(density) { 4.dp.toPx() }
            // Render saved pin outlines
            for (pin in state.stack.pins) {
                val left = pin.rect.x * scaleX
                val top = pin.rect.y * scaleY
                val width = (pin.rect.width * scaleX).coerceAtLeast(2f)
                val height = (pin.rect.height * scaleY).coerceAtLeast(2f)
                drawRoundRect(
                    color = CommentFill,
                    topLeft = Offset(left, top),
                    size = Size(width, height),
                    cornerRadius = CornerRadius(cornerPx, cornerPx),
                )
                drawRoundRect(
                    color = CommentBlue,
                    topLeft = Offset(left, top),
                    size = Size(width, height),
                    cornerRadius = CornerRadius(cornerPx, cornerPx),
                    style = Stroke(width = strokePx),
                )
            }
            // Render active draft outline with corner handles
            if (draft != null) {
                val left = draft.rect.x * scaleX
                val top = draft.rect.y * scaleY
                val width = (draft.rect.width * scaleX).coerceAtLeast(4f)
                val height = (draft.rect.height * scaleY).coerceAtLeast(4f)
                drawRoundRect(
                    color = CommentFill,
                    topLeft = Offset(left, top),
                    size = Size(width, height),
                    cornerRadius = CornerRadius(cornerPx, cornerPx),
                )
                drawRoundRect(
                    color = CommentBlue,
                    topLeft = Offset(left, top),
                    size = Size(width, height),
                    cornerRadius = CornerRadius(cornerPx, cornerPx),
                    style = Stroke(width = strokePx * 1.25f),
                )
                val handleRadius = with(density) { 5.dp.toPx() }
                val corners =
                    listOf(
                        Offset(left, top),
                        Offset(left + width, top),
                        Offset(left, top + height),
                        Offset(left + width, top + height),
                    )
                for (c in corners) {
                    drawCircle(color = Color.White, radius = handleRadius + 2f, center = c)
                    drawCircle(color = CommentBlue, radius = handleRadius, center = c)
                }
            }
            // Render live box-selection marquee
            val ms = marqueeStart
            val me = marqueeEnd
            if (ms != null && me != null) {
                val left = minOf(ms.x, me.x)
                val top = minOf(ms.y, me.y)
                val width = kotlin.math.abs(me.x - ms.x).coerceAtLeast(2f)
                val height = kotlin.math.abs(me.y - ms.y).coerceAtLeast(2f)
                drawRect(
                    color = CommentFill,
                    topLeft = Offset(left, top),
                    size = Size(width, height),
                )
                drawRect(
                    color = CommentBlue,
                    topLeft = Offset(left, top),
                    size = Size(width, height),
                    style =
                        Stroke(
                            width = strokePx,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f),
                        ),
                )
            }
        }

        // Numbered marker badges for all saved pins (coexist simultaneously; numbers never shift on delete)
        val markerHalfPx = with(density) { (WebCommentTokens.MARKER_SIZE_DP / 2f).dp.toPx() }
        for (pin in state.stack.pins) {
            val bx = (pin.rect.x * scaleX - markerHalfPx).roundToInt().coerceIn(0, (surfaceSize.width - 44).coerceAtLeast(0))
            val by = (pin.rect.y * scaleY - markerHalfPx).roundToInt().coerceIn(0, (surfaceSize.height - 44).coerceAtLeast(0))
            CommentPinBadge(
                number = pin.number,
                modifier =
                    Modifier
                        .offset { IntOffset(bx, by) }
                        .clickable { onSelectPin(pin) }
                        .testTag("comment-pin-${pin.number}"),
            )
        }

        // Active draft badge
        if (draft != null) {
            val draftNum =
                if (draft.editingPinId != null) {
                    state.stack.pins
                        .firstOrNull { it.id == draft.editingPinId }
                        ?.number ?: state.stack.nextNumber
                } else {
                    state.stack.nextNumber
                }
            val dx = (draft.rect.x * scaleX - markerHalfPx).roundToInt().coerceIn(0, (surfaceSize.width - 44).coerceAtLeast(0))
            val dy = (draft.rect.y * scaleY - markerHalfPx).roundToInt().coerceIn(0, (surfaceSize.height - 44).coerceAtLeast(0))
            CommentPinBadge(
                number = draftNum,
                highlighted = true,
                modifier =
                    Modifier
                        .offset { IntOffset(dx, dy) }
                        .testTag("comment-draft-pin"),
            )
        }
    }
}

@Composable
internal fun CommentPinBadge(
    number: Int,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
) {
    Box(
        modifier =
            modifier
                .size(if (highlighted) 26.dp else WebCommentTokens.MARKER_SIZE_DP.dp)
                .clip(CircleShape)
                .background(CommentBlue)
                .border(2.dp, Color.White, CircleShape)
                .semantics {
                    contentDescription = "批注标记 #$number"
                    role = Role.Button
                },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = number.toString(),
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
    }
}

/**
 * Compact mobile Comment Mode control strip below the browser toolbar:
 * switches between Tap Element and Box Select, offers Expand-to-Parent, Review, and One-Tap Handoff.
 */
@Composable
internal fun WebCommentToolbarStrip(
    p: Palette,
    state: WebCommentSessionState,
    canExpandParent: Boolean,
    onSelectTool: (WebCommentSelectionTool) -> Unit,
    onSelectParent: () -> Unit,
    onOpenReview: () -> Unit,
    onHandoffToComposer: () -> Unit,
    onExitCommentMode: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .background(p.surface)
                .border(0.5.dp, p.line)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 10.dp, vertical = 6.dp)
                .testTag("web-comment-toolbar"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CommentModePillChip(
            label = "点选元素",
            selected = state.tool == WebCommentSelectionTool.ELEMENT_TAP,
            p = p,
            onClick = { onSelectTool(WebCommentSelectionTool.ELEMENT_TAP) },
        )
        CommentModePillChip(
            label = "框选区域",
            selected = state.tool == WebCommentSelectionTool.BOX_SELECT,
            p = p,
            onClick = { onSelectTool(WebCommentSelectionTool.BOX_SELECT) },
        )
        if (canExpandParent) {
            CommentModePillChip(
                label = "上一层",
                selected = false,
                p = p,
                onClick = onSelectParent,
            )
        }
        if (state.pinCount > 0) {
            CommentModePillChip(
                label = "批注 (${state.pinCount})",
                selected = false,
                p = p,
                onClick = onOpenReview,
            )
            Box(
                modifier =
                    Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(CommentBlue)
                        .clickable(onClick = onHandoffToComposer)
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .testTag("web-comment-handoff-btn"),
            ) {
                Text(
                    text = "添加到输入框",
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }
        CommentModePillChip(
            label = "退出批注",
            selected = false,
            p = p,
            onClick = onExitCommentMode,
        )
    }
}

@Composable
private fun CommentModePillChip(
    label: String,
    selected: Boolean,
    p: Palette,
    onClick: () -> Unit,
) {
    Box(
        modifier =
            Modifier
                .clip(RoundedCornerShape(16.dp))
                .background(if (selected) CommentBlue.copy(alpha = 0.16f) else p.chip)
                .border(1.dp, if (selected) CommentBlue else p.line, RoundedCornerShape(16.dp))
                .clickable(onClick = onClick)
                .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text(
            text = label,
            color = if (selected) CommentBlue else p.ink,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

/**
 * Floating annotation note editor for the active draft selection.
 * Saving appends/updates the pin stack ONLY — NEVER auto-sends a chat message.
 */
@Composable
internal fun WebCommentDraftBar(
    draft: WebCommentDraft,
    pinNumber: Int,
    onNoteChange: (String) -> Unit,
    onExpandParent: (() -> Unit)?,
    onCancel: () -> Unit,
    onSave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val targetSummary =
        draft.identity?.let(WebCommentRedactor::formatIdentityLine)
            ?: "区域 ${draft.rect.width.roundToInt()}×${draft.rect.height.roundToInt()}px"
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(CommentPillBg)
                .border(1.dp, CommentPillFg.copy(alpha = 0.14f), RoundedCornerShape(18.dp))
                .padding(12.dp)
                .testTag("web-comment-draft-bar"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CommentPinBadge(number = pinNumber)
            Column(Modifier.weight(1f)) {
                Text(
                    text = targetSummary,
                    color = CommentPillFg,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                draft.identity?.selector?.takeIf { it.isNotBlank() }?.let { sel ->
                    Text(
                        text = sel,
                        color = CommentPillFg.copy(alpha = 0.65f),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (onExpandParent != null) {
                Text(
                    text = "父元素",
                    color = CommentBlue,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier =
                        Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(onClick = onExpandParent)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
            Text(
                text = "取消",
                color = CommentPillFg.copy(alpha = 0.7f),
                fontSize = 12.sp,
                modifier =
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onCancel)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier =
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(CommentPillFg.copy(alpha = 0.10f))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                if (draft.note.isEmpty()) {
                    Text(
                        text = "输入批注（可双指缩放或拖动框选调整范围，保存不会发送）",
                        color = CommentPillFg.copy(alpha = 0.45f),
                        fontSize = 13.sp,
                        maxLines = 2,
                    )
                }
                BasicTextField(
                    value = draft.note,
                    onValueChange = onNoteChange,
                    textStyle = TextStyle(color = CommentPillFg, fontSize = 13.sp),
                    cursorBrush = SolidColor(CommentBlue),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    modifier = Modifier.fillMaxWidth().testTag("web-comment-note-input"),
                )
            }
            Box(
                modifier =
                    Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(CommentPillSend)
                        .clickable(onClick = onSave)
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                        .testTag("web-comment-save-pin"),
            ) {
                Text(
                    text = if (draft.editingPinId != null) "更新" else "保存批注",
                    color = CommentPillFg,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

/**
 * Grouped review panel showing all saved annotations for the active tab/session,
 * organized by page DOM region, with edit/delete and safe one-tap handoff into composer.
 */
@Composable
internal fun WebCommentReviewSheet(
    p: Palette,
    pins: List<WebCommentPin>,
    provenance: WebPreviewProvenance?,
    onEditPin: (WebCommentPin) -> Unit,
    onDeletePin: (WebCommentPin) -> Unit,
    onHandoffToComposer: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val packaged = remember(pins) { WebCommentPackager.packageStack(pins) }
    val groups = remember(packaged) { WebCommentPackager.groupComments(packaged) }
    val pinsByNumber = remember(pins) { pins.associateBy { it.number } }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(max = 460.dp)
                .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                .background(p.raised)
                .border(1.dp, p.line, RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                .padding(14.dp)
                .testTag("web-comment-review-sheet"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = "网页批注 (${pins.size})",
                    color = p.ink,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                val provText =
                    provenance
                        ?.let { listOf(it.botProfile, it.sourceLabel).filter(String::isNotBlank).joinToString(" · ") }
                        .orEmpty()
                Text(
                    text =
                        if (provText.isNotBlank()) {
                            "$provText · 敏感表单字段已自动脱敏"
                        } else {
                            "按页面区域分组 · 敏感表单字段已自动脱敏"
                        },
                    color = p.ink2,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            HermesIconButton(AppIconName.Close, "关闭批注清单", onDismiss, compact = true)
        }

        if (pins.isEmpty()) {
            Text(
                text = "还没有保存批注。点选页面元素或拖动画框添加批注。",
                color = p.ink2,
                fontSize = 13.sp,
                modifier = Modifier.padding(vertical = 16.dp),
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for ((groupIndex, group) in groups.withIndex()) {
                    if (groups.size > 1) {
                        item(key = "group-$groupIndex-${group.key}") {
                            val title =
                                if (group.label.isNotBlank()) {
                                    "区域 ${groupIndex + 1} · ${group.label} (${group.items.size})"
                                } else {
                                    "区域 ${groupIndex + 1} · 自由框选 (${group.items.size})"
                                }
                            Text(
                                text = title,
                                color = CommentBlue,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }
                    items(group.items, key = { it.number }) { item ->
                        val pin = pinsByNumber[item.number] ?: return@items
                        CommentReviewRow(
                            p = p,
                            pin = pin,
                            onEdit = { onEditPin(pin) },
                            onDelete = { onDeletePin(pin) },
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "仅插入输入框供复核，不会自动发送",
                    color = p.ink2,
                    fontSize = 11.sp,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier =
                        Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(CommentBlue)
                            .clickable(onClick = onHandoffToComposer)
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                            .testTag("web-comment-review-handoff"),
                ) {
                    Text(
                        text = "添加到输入框 (${pins.size})",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
private fun CommentReviewRow(
    p: Palette,
    pin: WebCommentPin,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val bitmap =
        produceState<ImageBitmap?>(null, pin.crop?.imageBytes) {
            val bytes = pin.crop?.imageBytes
            value =
                if (bytes == null || bytes.isEmpty()) {
                    null
                } else {
                    withContext(Dispatchers.Default) {
                        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
                    }
                }
        }.value
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(p.surface)
                .border(1.dp, p.line, RoundedCornerShape(14.dp))
                .padding(10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        CommentPinBadge(number = pin.number)
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            val heading =
                pin.identity?.let(WebCommentRedactor::formatIdentityLine)
                    ?: "自由区域 ${pin.rect.width.roundToInt()}×${pin.rect.height.roundToInt()}px"
            Text(
                text = heading,
                color = p.ink,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            pin.identity?.selector?.takeIf { it.isNotBlank() }?.let { sel ->
                Text(
                    text = sel,
                    color = p.ink2,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (pin.note.isNotBlank()) {
                Text(
                    text = pin.note,
                    color = p.ink,
                    fontSize = 13.sp,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (bitmap != null) {
                Spacer(Modifier.height(2.dp))
                Image(
                    bitmap = bitmap,
                    contentDescription = "批注 #${pin.number} 局部截图",
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(64.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .border(0.5.dp, p.line, RoundedCornerShape(8.dp)),
                    contentScale = ContentScale.Fit,
                    alignment = Alignment.CenterStart,
                )
            }
        }
        Column(horizontalAlignment = Alignment.End) {
            HermesIconButton(AppIconName.Edit, "编辑批注 #${pin.number}", onEdit, compact = true)
            HermesIconButton(AppIconName.Trash, "删除批注 #${pin.number}", onDelete, compact = true)
        }
    }
}

/**
 * Inline per-site permission prompt banner surfaced by GeckoView's [PermissionDelegate].
 * Never auto-grants sensitive site permissions; offers Allow Once, Allow Site, or Deny.
 */
@Composable
internal fun WebSitePermissionBanner(
    p: Palette,
    prompt: PendingSitePermissionPrompt,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .background(p.raised)
                .border(0.5.dp, p.line)
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .testTag("web-site-permission-banner"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            AppIcon(AppIconName.Shield, size = 16.dp, tint = p.accent)
            Text(
                text = "${prompt.request.origin} 请求「${prompt.request.kind.label}」权限",
                color = p.ink,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PermissionChoiceChip("拒绝", p, false) { prompt.resolve(SitePermissionDecision.DENY_SITE) }
            PermissionChoiceChip("本次允许", p, true) { prompt.resolve(SitePermissionDecision.ALLOW_ONCE) }
            if (!prompt.request.isPrivateTab) {
                PermissionChoiceChip("此站点允许", p, true) { prompt.resolve(SitePermissionDecision.ALLOW_SITE) }
            }
        }
    }
}

@Composable
private fun PermissionChoiceChip(
    label: String,
    p: Palette,
    primary: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier =
            Modifier
                .clip(RoundedCornerShape(14.dp))
                .background(if (primary) p.accentSoft else p.chip)
                .border(1.dp, if (primary) p.accent else p.line, RoundedCornerShape(14.dp))
                .clickable(onClick = onClick)
                .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(
            text = label,
            color = if (primary) p.accent else p.ink2,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}
