package app.hermes.android

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.remember
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Draw the folds once at the size of the header. No full-window blur or bitmap. */
@Composable
internal fun Modifier.foldedHeader(): Modifier {
    val palette = MaterialTheme.colorScheme
    return drawWithCache {
        val w = size.width
        val h = size.height
        fun face(x: Float, y: Float, b: Float, c: Float, e: Float, f: Float) = Path().apply {
            moveTo(w * x, h * y)
            lineTo(w * b, h * c)
            lineTo(w * e, h * f)
            close()
        }
        val facet = face(.22f, .0f, .82f, .0f, .63f, .78f)
        val ridge = face(.63f, .78f, .82f, .0f, 1.15f, .0f)
        val light = face(.0f, .0f, .59f, .0f, .43f, .57f)
        val tint = Brush.verticalGradient(listOf(palette.primary.copy(.10f), Color.Transparent))
        val sky = Brush.linearGradient(listOf(palette.primary.copy(.02f), palette.primary.copy(.15f)))
        val aqua = Brush.linearGradient(listOf(palette.tertiary.copy(.23f), palette.tertiary.copy(.03f)))
        onDrawBehind {
            drawRect(tint)
            drawPath(facet, sky)
            drawPath(ridge, aqua)
            drawPath(light, palette.surface.copy(.46f))
        }
    }
}

@Composable
internal fun Modifier.glassSurface(shape: Shape, elevation: Dp = 8.dp): Modifier {
    val colors = MaterialTheme.colorScheme
    val night = colors.surface.luminance() < .4f
    val top = if (night) colors.surfaceContainerHighest else colors.surfaceContainerLowest
    val bottom = if (night) colors.surfaceContainer else colors.surfaceContainerLow
    val rim = Brush.linearGradient(
        listOf(Color.White.copy(if (night) .26f else .98f), colors.primary.copy(.14f), colors.tertiary.copy(.22f)),
    )
    return shadow(elevation, shape, clip = false, ambientColor = colors.primary, spotColor = colors.onSurface.copy(.32f))
        .background(Brush.verticalGradient(listOf(top, bottom)), shape)
        .border(1.dp, rim, shape)
}

@Composable
internal fun Modifier.foldedAccent(shape: Shape): Modifier {
    val colors = MaterialTheme.colorScheme
    val ink = colors.primary
    val edge = lerp(ink, colors.tertiary, .82f)
    return clip(shape).drawWithCache {
        val w = size.width
        val h = size.height
        val fill = Brush.linearGradient(listOf(ink, lerp(ink, edge, .32f), edge))
        val light = Path().apply {
            moveTo(w * .35f, 0f)
            lineTo(w, 0f)
            lineTo(w * .73f, h)
            close()
        }
        val fold = Path().apply {
            moveTo(w * .73f, h)
            lineTo(w, 0f)
            lineTo(w, h)
            close()
        }
        onDrawBehind {
            drawRect(fill)
            drawPath(light, Color.White.copy(.095f))
            drawPath(fold, Color.Black.copy(.09f))
        }
    }
}

@Composable
internal fun HomeNavigationBar(
    tab: HomeTab,
    select: (HomeTab) -> Unit,
    reads: ConversationReads? = null,
) {
    val colors = MaterialTheme.colorScheme
    val reduced = rememberReducedMotion()
    val scale = LocalDensity.current.fontScale
    Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
        BoxWithConstraints(
            Modifier.widthIn(max = 344.dp).fillMaxWidth().glassSurface(CircleShape, 10.dp).padding(5.dp)
                .selectableGroup(),
        ) {
            val cell = maxWidth / HomeTab.entries.size
            val compact = cell < 88.dp * scale.coerceAtLeast(1f)
            val left by animateDpAsState(
                cell * tab.ordinal,
                animationSpec = if (reduced) snap() else tween(220),
                label = "navigation",
            )
            Box(Modifier.offset(x = left).width(cell).height(48.dp).foldedAccent(CircleShape))
            Row {
                for (entry in HomeTab.entries) {
                    val active = entry == tab
                    val tint = if (active) colors.onPrimary else colors.onSurfaceVariant
                    val interactions = remember { MutableInteractionSource() }
                    val pressed by interactions.collectIsPressedAsState()
                    Box(
                        Modifier.width(cell).height(48.dp).testTag("home-${entry.name}")
                            .semantics { if (compact) contentDescription = entry.label }
                            .background(if (pressed) tint.copy(.12f) else Color.Transparent, CircleShape)
                            .selectable(active, interactionSource = interactions, indication = null, role = Role.Tab,
                                onClick = { select(entry) }),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            NavigationGlyph(entry, tint)
                            if (!compact) {
                                Text(
                                    entry.label,
                                    color = tint,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1,
                                )
                            }
                        }
                        if (reads != null && entry == HomeTab.Messages) {
                            UnreadBadge(
                                reads.total,
                                "unread-all",
                                reads::mark,
                                Modifier.offset(x = if (compact) 12.dp else 9.dp - 17.dp * scale, y = (-14).dp),
                                all = true,
                            )
                        }
                    }
                }
            }

        }
    }
}

/** All three glyphs share a 28-unit grid, a round 2-unit stroke and the same optical centre. */
@Composable
private fun NavigationGlyph(tab: HomeTab, ink: Color) {
    Canvas(Modifier.size(25.dp)) {
        scale(size.width / 28f, pivot = Offset.Zero) {
            val pen = Stroke(width = 2.25f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            when (tab) {
                HomeTab.Messages -> {
                    val body = Path().apply {
                        moveTo(14f, 3.5f)
                        cubicTo(6.5f, 3.5f, 2.8f, 7f, 2.8f, 13.4f)
                        cubicTo(2.8f, 16.7f, 4.3f, 19.3f, 6.2f, 20.9f)
                        lineTo(5.1f, 25f)
                        lineTo(11.1f, 22.9f)
                        cubicTo(20.4f, 24.4f, 25.2f, 20.1f, 25.2f, 13.4f)
                        cubicTo(25.2f, 7.1f, 21.5f, 3.5f, 14f, 3.5f)
                        close()
                    }
                    drawPath(body, ink, style = pen)
                    for (x in listOf(9f, 14f, 19f)) drawCircle(ink, 1.4f, Offset(x, 13.5f))
                }
                HomeTab.Workbench -> {
                    fun tile(x: Float, y: Float) =
                        drawRoundRect(ink, Offset(x, y), Size(8.1f, 8.1f), CornerRadius(2.6f), style = pen)
                    tile(3.8f, 3.8f)
                    tile(3.8f, 16.1f)
                    tile(16.1f, 16.1f)
                    rotate(45f, Offset(20.15f, 7.85f)) { tile(16.1f, 3.8f) }
                }
                HomeTab.Settings -> {
                    val rim = Path()
                    for (n in 0 until 8) {
                        val theta = n * Math.PI / 4
                        for ((i, r) in listOf(11.5f, 11.5f, 9.6f, 9.6f).withIndex()) {
                            val angle = theta + (i - .5) * Math.PI / 16
                            val x = 14f + r * kotlin.math.cos(angle).toFloat()
                            val y = 14f + r * kotlin.math.sin(angle).toFloat()
                            if (n == 0 && i == 0) rim.moveTo(x, y) else rim.lineTo(x, y)
                        }
                    }
                    rim.close()
                    drawPath(rim, ink, style = pen)
                    drawCircle(ink, 4.1f, Offset(14f, 14f), style = pen)
                }
            }
        }
    }
}
