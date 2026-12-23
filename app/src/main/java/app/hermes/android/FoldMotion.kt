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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalDensity
import app.hermes.android.designsystem.HermesMotionTokens
import app.hermes.android.designsystem.HermesThemePack

@Composable
internal fun rememberTabPosition(index: Int): State<Float> =
    animateFloatAsState(
        targetValue = index.toFloat(),
        animationSpec =
            if (rememberReducedMotion()) {
                snap()
            } else {
                tween(
                    HermesMotionTokens.Durations.TabPositionMs,
                    easing = FastOutSlowInEasing,
                )
            },
        label = "tab position",
    )

internal val LocalMinimalMode = compositionLocalOf { false }

/** Animate shared corners, not the whole header. Read frame values only when drawing. */
@Composable
internal fun Modifier.foldedHeader(
    position: () -> Float = { 0f },
    visible: Boolean = true,
    behindStatusBar: Boolean = false,
    centeredTitle: Boolean = false,
): Modifier {
    if (!visible ||
        LocalMinimalMode.current ||
        rememberReducedMotion() ||
        LocalHermesAppearance.current.themePack != HermesThemePack.Window
    ) {
        return this
    }
    val top = if (behindStatusBar) WindowInsets.statusBars.getTop(LocalDensity.current).toFloat() else 0f
    val palette = MaterialTheme.colorScheme
    val entrance = remember { Animatable(0f) }
    LaunchedEffect(entrance) { entrance.animateTo(1f, tween(HermesMotionTokens.Durations.FoldHeaderEnterMs)) }
    val drift by rememberInfiniteTransition(label = "folds").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec =
            infiniteRepeatable(
                tween(HermesMotionTokens.Durations.FoldHeaderDriftMs, easing = FastOutSlowInEasing),
                RepeatMode.Reverse,
            ),
        label = "fold light",
    )
    return drawWithCache {
        val w = size.width
        val h = size.height + top
        val path = Path()
        // Non-overlapping facets never tint the background by more than 10%.
        val blue = palette.primary.copy(alpha = if (centeredTitle) .045f else .075f)
        val gold = palette.tertiary.copy(alpha = if (centeredTitle) .06f else .10f)

        fun Path.facet(
            x: Float,
            y: Float,
            b: Float,
            c: Float,
            e: Float,
            f: Float,
        ) {
            reset()
            moveTo(w * x, h * y)
            lineTo(w * b, h * c)
            lineTo(w * e, h * f)
            close()
        }
        onDrawBehind {
            translate(top = -top) {
                val slide = position().coerceIn(0f, 1f)
                val start = 1f - entrance.value
                val seam = .578f + .087f * drift - .196f * slide + start * .16f
                val knot = .655f - .055f * drift + .052f * slide - start * .102f
                val depth = .59f + drift * .116f - .19f * slide
                path.facet(.21f, 0f, seam, 0f, knot, depth)
                drawPath(path, blue)
                path.facet(seam, 0f, .82f + .06f * drift, 0f, knot, depth)
                drawPath(path, gold)
                path.facet(knot, depth, .82f + .06f * drift, 0f, 1.12f, .8f)
                drawPath(path, blue)
            }
        }
    }
}
