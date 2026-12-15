package app.hermes.android

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos

@Composable
internal fun ResponseWaitingDots(
    p: Palette,
    description: String = "正在等待回复",
) {
    val phase =
        if (rememberReducedMotion()) {
            null
        } else {
            rememberInfiniteTransition(label = "waiting").animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(1200, easing = LinearEasing)),
                label = "waiting phase",
            )
        }
    val textHeight = with(LocalDensity.current) { 22.sp.toDp() }
    Canvas(
        modifier = Modifier.size(24.dp, textHeight),
        contentDescription = description,
    ) {
        drawWaitingDots(phase?.value, p.ink)
    }
}

internal fun DrawScope.drawWaitingDots(
    time: Float?,
    color: Color,
) {
    val radius = 2.5.dp.toPx()
    repeat(3) { index ->
        val pulse = if (time == null) 0f else cos(2 * PI * (time - index / 3.0)).toFloat()
        drawCircle(
            color = color,
            radius = radius,
            center = Offset(center.x + (9 * (index - 1)).dp.toPx(), center.y),
            alpha = 0.70f + 0.18f * pulse,
        )
    }
}
