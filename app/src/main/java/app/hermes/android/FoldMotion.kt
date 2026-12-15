package app.hermes.android

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.round

@Composable
internal fun rememberTabPosition(index: Int): State<Float> =
    animateFloatAsState(
        targetValue = index.toFloat(),
        animationSpec = if (rememberReducedMotion()) snap() else tween(245, easing = FastOutSlowInEasing),
        label = "tab position",
    )

/** Animate shared corners, not the whole header. Read frame values only when drawing. */
@Composable
internal fun Modifier.foldedHeader(position: () -> Float = { 0f }, visible: Boolean = true): Modifier {
    val palette = MaterialTheme.colorScheme
    val animate = visible && !rememberReducedMotion()
    val entrance = remember(animate) { Animatable(if (animate) 0f else 1f) }
    LaunchedEffect(entrance) {
        if (animate) entrance.animateTo(1f, tween(530))
    }
    val drift = if (animate) {
        rememberInfiniteTransition(label = "folds").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(4300, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "fold light",
        )
    } else {
        null
    }
    return drawWithCache {
        val w = size.width
        val h = size.height
        val facet = Path()
        val ridge = Path()
        val light = Path()
        val tint = Brush.verticalGradient(listOf(palette.primary.copy(.105f), Color.Transparent))
        val sky = Brush.linearGradient(listOf(palette.primary.copy(.035f), palette.primary.copy(.195f)))
        val aqua = Brush.linearGradient(listOf(palette.tertiary.copy(.26f), palette.tertiary.copy(.045f)))
        val glint = palette.surface.copy(.46f)
        val edge = palette.surface.copy(.45f)
        val stroke = 1.dp.toPx()
        fun Path.fold(x: Float, y: Float, b: Float, c: Float, e: Float, f: Float) {
            reset()
            moveTo(w * x, h * y)
            lineTo(w * b, h * c)
            lineTo(w * e, h * f)
            close()
        }
        onDrawBehind {
            val phase = drift?.value ?: 0f
            val slide = if (animate) position().coerceIn(0f, 1f) else 0f
            val entering = 1f - entrance.value
            val peak = .59f + phase * .11f - slide * .24f + entering * .16f
            val depth = .82f - phase * .15f + slide * .11f - entering * .24f
            val seam = .84f - phase * .07f - slide * .22f + entering * .1f
            facet.fold(.18f + slide * .11f, 0f, seam, 0f, peak, depth)
            ridge.fold(peak, depth, seam, 0f, 1.18f - slide * .15f, 0f)
            light.fold(-.08f, 0f, .55f + phase * .12f, 0f, .38f + slide * .28f - phase * .08f, .6f + phase * .12f)
            drawRect(tint)
            drawPath(facet, sky)
            drawPath(ridge, aqua)
            drawPath(light, glint)
            drawLine(edge, Offset(peak * w, depth * h), Offset(seam * w, 0f), stroke)
        }
    }
}

/** A single moving lens. The tab hit targets never move with the lens. */
@Composable
internal fun SlidingChoices(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    large: Boolean = false,
    position: (() -> Float)? = null,
    firstMenu: (@Composable (Boolean) -> Unit)? = null,
    menuExpanded: Boolean = false,
) {
    if (options.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val reduce = rememberReducedMotion()
    val indicator = if (position == null && !reduce) rememberTabPosition(selectedIndex) else null
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1f else -1f
    val expansion = animateFloatAsState(if (menuExpanded) 1f else 0f, if (reduce) snap() else tween(180), label = "project lens")
    Box(modifier.background(colors.surfaceContainerHigh.copy(.82f), CircleShape).padding(3.dp)) {
        if (selectedIndex in options.indices) BoxWithConstraints(Modifier.matchParentSize()) {
            val cell = maxWidth / options.size
            Box(
                Modifier.width(cell).fillMaxHeight().graphicsLayer {
                    val progress = if (reduce) selectedIndex.toFloat() else
                        (position?.invoke() ?: indicator!!.value).coerceIn(0f, options.lastIndex.toFloat())
                    translationX = direction * size.width * progress
                    val stretch = abs(progress - round(progress)) * 2f
                    scaleX = 1f + .07f * stretch - .025f * expansion.value
                    scaleY = 1f - .045f * stretch + .045f * expansion.value
                    translationY = 2.dp.toPx() * expansion.value
                }.glassSurface(CircleShape, 3.dp).testTag("choice-indicator"),
            )
        }
        Row(Modifier.selectableGroup(), verticalAlignment = Alignment.CenterVertically) {
            options.forEachIndexed { index, label ->
                val active = selectedIndex == index
                val ink by animateColorAsState(
                    if (active) colors.primary else colors.onSurfaceVariant,
                    animationSpec = if (reduce) snap() else tween(155),
                    label = "choice ink",
                )
                val project = index == 0 && firstMenu != null
                Box(
                    Modifier.weight(1f).clip(CircleShape)
                        .semantics { if (project && active) onClick(if (menuExpanded) "收起项目" else "筛选私聊", null) }
                        .selectable(selected = active, enabled = enabled, role = Role.Tab) {
                            if (!active || project) onSelect(index)
                        }
                        .heightIn(min = if (large) 52.dp else HandTarget)
                        .padding(horizontal = 7.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label, color = ink.copy(alpha = if (enabled) 1f else .5f),
                        style = if (large) MaterialTheme.typography.titleSmall else MaterialTheme.typography.labelLarge,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        maxLines = if (large) 1 else 2, overflow = TextOverflow.Ellipsis,
                    )
                    if (project) firstMenu?.invoke(menuExpanded)
                }
            }
        }
    }
}
