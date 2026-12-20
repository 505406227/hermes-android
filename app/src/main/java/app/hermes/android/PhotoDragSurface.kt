package app.hermes.android

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

@Composable
internal fun PhotoDragChatColumn(
    p: Palette,
    drag: ComposerPhotoDrag,
    session: SessionState,
    modifier: Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    var origin by remember { mutableStateOf(Offset.Zero) }
    Box(modifier.fillMaxSize().onGloballyPositioned { origin = it.localToRoot(Offset.Zero) }) {
        Column(Modifier.fillMaxSize().padding(horizontal = 20.dp), content = content)
        val photo = drag.photo ?: return@Box
        if (drag.sourceBounds.isEmpty) return@Box
        val lift = remember(photo) { Animatable(1f) }
        val reduced = rememberReducedMotion()
        LaunchedEffect(lift, reduced) {
            if (reduced) lift.snapTo(1f) else lift.animateTo(1.06f, tween(120))
        }
        val target = drag.target
        val delivery = session.photoDropDelivery()
        val label =
            when (target) {
                PhotoDropTarget.Draft ->
                    if (session.draftAttachments.any { it.sourceUri == photo.uri.toString() }) "已在输入框" else "松手加入输入框"
                PhotoDropTarget.Message -> if (delivery == PhotoDropDelivery.Queue) "松手预览后排队" else "松手预览后发送"
                null -> if (delivery == PhotoDropDelivery.Unavailable) "拖到输入框添加" else "拖到输入框或消息区"
            }
        Box(Modifier.matchParentSize().clipToBounds()) {
            if (target != null) {
                Canvas(Modifier.matchParentSize()) {
                    val rect = if (target == PhotoDropTarget.Draft) drag.composerBounds else drag.messageBounds
                    val corner = CornerRadius(if (target == PhotoDropTarget.Draft) 24.dp.toPx() else 12.dp.toPx())
                    drawRoundRect(p.accent.copy(alpha = .09f), rect.topLeft - origin, rect.size, corner)
                    drawRoundRect(p.accent.copy(alpha = .78f), rect.topLeft - origin, rect.size, corner, style = Stroke(1.5.dp.toPx()))
                }
            }
            val shape = RoundedCornerShape(13.dp)
            val picture =
                Modifier
                    .layout { measurable, constraints ->
                        val size = drag.sourceBounds.size * lift.value
                        val image = measurable.measure(Constraints.fixed(size.width.roundToInt(), size.height.roundToInt()))
                        layout(constraints.maxWidth, constraints.maxHeight) {
                            val pos = drag.previewBounds(lift.value).topLeft - origin
                            image.place(pos.x.roundToInt(), pos.y.roundToInt())
                        }
                    }.testTag("photo-drag-preview")
                    .drawWithContent {
                        val source = drag.sourceBounds
                        val visible = drag.visibleSourceBounds
                        val hidden = ((1.06f - lift.value) / .06f).coerceIn(0f, 1f)
                        if (source == visible || hidden == 0f) {
                            drawContent()
                        } else {
                            clipRect(
                                (visible.left - source.left) * hidden * size.width / source.width,
                                (visible.top - source.top) * hidden * size.height / source.height,
                                size.width * (1f - (source.right - visible.right) / source.width * hidden),
                                size.height * (1f - (source.bottom - visible.bottom) / source.height * hidden),
                            ) { this@drawWithContent.drawContent() }
                        }
                    }.shadow(5.dp, shape)
                    .clip(shape)
                    .background(p.field)
                    .border(1.dp, p.chip, shape)
            val bitmap = drag.thumbnail
            if (bitmap == null) {
                ComposerPicture(photo.uri, 288, p, picture, ContentScale.Crop, null)
            } else {
                Image(bitmap, null, picture, contentScale = ContentScale.Crop)
            }
            Text(
                label,
                color = p.bg,
                fontSize = 13.sp,
                maxLines = 1,
                modifier =
                    Modifier
                        .layout { measurable, constraints ->
                            val badge = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                            layout(constraints.maxWidth, constraints.maxHeight) {
                                val rect = drag.previewBounds(lift.value).translate(-origin)
                                val gap = 5.dp.toPx()
                                val above = rect.top - gap - badge.height
                                val y = if (above >= 0f) above else rect.bottom + gap
                                val x = rect.center.x - badge.width / 2f
                                badge.place(
                                    x.roundToInt().coerceIn(0, constraints.maxWidth - badge.width),
                                    y.roundToInt().coerceIn(0, constraints.maxHeight - badge.height),
                                )
                            }
                        }.background(p.ink, RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }
}
