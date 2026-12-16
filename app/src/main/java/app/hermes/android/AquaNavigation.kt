package app.hermes.android

import kotlin.math.sin
import kotlin.math.abs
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
    val edge = lerp(ink, colors.onPrimaryContainer, .38f)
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
    motion: SlidingMotion,
) {
    val colors = MaterialTheme.colorScheme
    val scale = LocalDensity.current.fontScale
    val reduced = rememberReducedMotion()
    val tabs = HomeTab.entries
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
        BoxWithConstraints(Modifier.widthIn(max = 344.dp).fillMaxWidth()) {
            val compact = (maxWidth - 10.dp) / tabs.size < 88.dp * scale.coerceAtLeast(1f)
            GlassTrack(
                motion, tabs.size, Modifier.fillMaxWidth().testTag("home-navigation"),
                navigation = true, pressed = pressed,
            ) {
                Row(
                    Modifier.fillMaxWidth().selectableGroup()
                        .slideSelection(motion, tabs.size, tab.ordinal) { select(tabs[it]) },
                ) {
                    for (entry in tabs) {
                        val active = entry == tab
                        val proximity = (1f - abs(motion.value - entry.ordinal)).coerceIn(0f, 1f)
                        val tint = lerp(colors.onSurfaceVariant, colors.primary, proximity)
                        Box(
                            Modifier.weight(1f).height(48.dp).testTag("home-${entry.name}")
                                .semantics { if (compact) contentDescription = entry.label }
                                .selectable(
                                    active, interactionSource = interactions, indication = null,
                                    role = Role.Tab, onClick = { if (!active) select(entry) },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Box {
                                    NavigationGlyph(entry, tint, if (reduced) entry.ordinal.toFloat() else motion.value)
                                    if (entry == HomeTab.Settings) {
                                        UpdateDot(Modifier.align(Alignment.TopEnd).offset(x = 3.dp, y = (-2).dp))
                                    }
                                }
                                if (!compact) {
                                    Text(
                                        entry.label, color = tint, style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold, maxLines = 1,
                                    )
                                }
                            }
                            if (reads != null && entry == HomeTab.Messages) {
                                UnreadBadge(
                                    reads.total, "unread-all", reads::mark,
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
}

/** All three glyphs share a 28-unit grid, a round 2-unit stroke and the same optical centre. */
@Composable
private fun NavigationGlyph(tab: HomeTab, ink: Color, position: Float) {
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
                    for (i in 0..2) {
                        val t = ((position - i * .12f) / .73f).coerceIn(0f, 1f)
                        val wave = sin(t * Math.PI).toFloat()
                        drawCircle(ink, 1.4f + .18f * wave, Offset(9f + 5f * i, 13.5f - 3.6f * wave))
                    }
                }
                HomeTab.Workbench -> {
                    fun tile(x: Float, y: Float) =
                        drawRoundRect(ink, Offset(x, y), Size(8.1f, 8.1f), CornerRadius(2.6f), style = pen)
                    val t = (position - 1f).coerceIn(-1f, 1f)
                    val spread = sin(abs(t) * Math.PI).toFloat()
                    // Four quadrants close into a grid. The loose corner turns on its own centre.
                    rotate(t * 90f, Offset(14f, 14f)) {
                        tile(3.8f - spread, 3.8f + .8f * spread)
                        tile(3.8f + spread, 16.1f + spread)
                        tile(16.1f + spread, 16.1f - spread)
                        rotate(45f * (1f - abs(t)), Offset(20.15f, 7.85f)) { tile(16.1f, 3.8f) }
                    }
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
                    rotate((position - 2f).coerceIn(-1f, .15f) * 90f, Offset(14f, 14f)) {
                        drawPath(rim, ink, style = pen)
                    }
                    drawCircle(ink, 4.1f, Offset(14f, 14f), style = pen)
                }
            }
        }
    }
}
