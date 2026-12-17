package app.hermes.android

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.abs

@Composable
internal fun rememberTabPosition(index: Int): State<Float> =
    animateFloatAsState(
        targetValue = index.toFloat(),
        animationSpec = if (rememberReducedMotion()) snap() else tween(245, easing = FastOutSlowInEasing),
        label = "tab position",
    )

/** Animate shared corners, not the whole header. Read frame values only when drawing. */
@Composable
internal fun Modifier.foldedHeader(
    position: () -> Float = { 0f },
    visible: Boolean = true,
    behindStatusBar: Boolean = false,
    centeredTitle: Boolean = false,
): Modifier {
    val top = if (behindStatusBar) WindowInsets.statusBars.getTop(LocalDensity.current).toFloat() else 0f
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
        val h = size.height + top
        val path = Path()
        val blue = palette.primary
        val night = palette.surface.luminance() < .4f
        val glass = palette.surfaceContainerLowest
        val ochre = lerp(palette.tertiaryContainer, palette.tertiary, if (night) .42f else .23f)
        val light = Brush.verticalGradient(listOf(blue.copy(.07f), Color.Transparent), endY = h)
        val prism = Brush.linearGradient(
            listOf(blue.copy(.10f), blue.copy(if (night) .64f else .90f)),
            Offset(.32f * w, .15f * h), Offset(.61f * w, .40f * h),
        )
        val reflection = Brush.linearGradient(listOf(ochre.copy(.90f), palette.tertiary.copy(.48f)))
        val titleLight = if (centeredTitle) {
            Brush.verticalGradient(
                0f to palette.surface.copy(alpha = 0f),
                .36f to palette.surface.copy(alpha = .76f),
                .80f to palette.surface.copy(alpha = .86f),
                1f to palette.surface.copy(alpha = .58f),
                endY = h,
            )
        } else null
        val line = 1.dp.toPx()
        fun Path.facet(x: Float, y: Float, b: Float, c: Float, e: Float, f: Float) {
            reset()
            moveTo(w * x, h * y)
            lineTo(w * b, h * c)
            lineTo(w * e, h * f)
            close()
        }
        onDrawBehind {
            translate(top = -top) {
                val driftX = drift?.value ?: .5f
                val slide = if (animate) position().coerceIn(0f, 1f) else 0f
                val start = 1f - entrance.value
                val seam = .578f + .087f * driftX - .196f * slide + start * .16f
                val knot = .655f - .055f * driftX + .052f * slide - start * .102f
                val depth = .59f + driftX * .116f - .19f * slide
                val fade = if (h > 86.dp.toPx()) .87f else 1f
                drawRect(light, size = androidx.compose.ui.geometry.Size(w, h))
                // Leave a clear margin over the server title and the two trailing actions.
                path.facet(.21f, 0f, seam, 0f, knot, depth)
                drawPath(path, prism)
                path.facet(seam, 0f, .76f + .06f * driftX, 0f, knot, depth)
                drawPath(path, reflection)
                path.facet(.28f + .075f * driftX, 0f, .49f - .052f * slide, 0f, knot - .17f, fade)
                drawPath(path, glass.copy(if (night) .54f else .59f))
                path.facet(seam, 0f, knot, depth, .45f + slide * .04f, .18f)
                drawPath(path, palette.onPrimaryContainer.copy(if (night) .24f else .41f))
                path.facet(knot, depth, .81f - .045f * driftX, .015f, 1.16f, .60f + .08f * slide)
                drawPath(path, palette.tertiaryContainer.copy(.48f))
                path.facet(knot, depth, seam, 0f, .71f - .07f * slide, 0f)
                drawPath(path, ochre.copy(.65f))
                path.facet(knot, depth, 1.12f, .91f, .68f, fade)
                drawPath(path, blue.copy(.13f))
                drawLine(glass.copy(.67f), Offset(knot * w, depth * h), Offset(seam * w, 0f), line)
                if (titleLight != null) drawRect(titleLight)
            }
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
    reselect: Int? = null,
) {
    if (options.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val motion = rememberSlidingMotion(selectedIndex, position)
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    GlassTrack(
        motion = motion, count = options.size, modifier = modifier,
        selected = selectedIndex in options.indices, pressed = pressed, menuOpen = menuExpanded,
    ) {
        Row(
            Modifier.selectableGroup().slideSelection(motion, options.size, selectedIndex, enabled, onSelect),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            options.forEachIndexed { index, label ->
                val active = selectedIndex == index
                val strength = (1f - abs(motion.value - index)).coerceIn(0f, 1f)
                val ink = lerp(colors.onSurfaceVariant, colors.primary, strength)
                val project = index == 0 && firstMenu != null
                Box(
                    Modifier.weight(1f)
                        .semantics { if (project && active) onClick(if (menuExpanded) "收起项目" else "筛选私聊", null) }
                        .selectable(
                            selected = active, enabled = enabled, role = Role.Tab,
                            interactionSource = interactions, indication = null,
                        ) {
                            motion.releaseToSource()
                            if (!active || project || index == reselect) onSelect(index)
                        }
                        .heightIn(min = if (large) 52.dp else HandTarget)
                        .padding(horizontal = 7.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label, color = ink.copy(alpha = if (enabled) 1f else .5f),
                        style = if (large) MaterialTheme.typography.titleSmall else MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = if (large) 1 else 2, overflow = TextOverflow.Ellipsis,
                    )
                    if (project) firstMenu.invoke(menuExpanded)
                }
            }
        }
    }
}
