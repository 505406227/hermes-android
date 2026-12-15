package app.hermes.android

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.sin

/** Pinches the field's upper edge towards its centre as the submitted text lifts into a card. */
internal fun Modifier.composerMembrane(
    color: Color,
    progress: () -> Float,
): Modifier =
    drawWithCache {
        val w = size.width
        val h = size.height
        val radius = minOf(24.dp.toPx(), h / 2f, w / 2f)
        val path = Path()
        val lift = 10.dp.toPx()
        onDrawBehind {
            val fraction = progress()
            if (fraction <= 0f || fraction >= 1f) {
                drawRoundRect(color, cornerRadius = CornerRadius(radius))
            } else {
                val pinch = sin(PI * fraction).toFloat()
                val inset = (w / 2f - 1.dp.toPx()).coerceAtLeast(0f) * pinch
                val top = -lift * pinch
                val cap = radius * (1f - 0.68f * pinch)
                val neckTop = top + cap
                val neckBottom = h - radius
                val waist = neckTop + (neckBottom - neckTop) * 0.39f
                val control = (neckBottom - neckTop) * 0.2f
                path.reset()
                path.moveTo(cap, top)
                path.lineTo(w - cap, top)
                path.quadraticTo(w, top, w, neckTop)
                path.cubicTo(w, neckTop + control, w - inset, waist - control, w - inset, waist)
                path.cubicTo(w - inset, waist + control, w, neckBottom - control, w, neckBottom)
                path.quadraticTo(w, h, w - radius, h)
                path.lineTo(radius, h)
                path.quadraticTo(0f, h, 0f, neckBottom)
                path.cubicTo(0f, neckBottom - control, inset, waist + control, inset, waist)
                path.cubicTo(inset, waist - control, 0f, neckTop + control, 0f, neckTop)
                path.quadraticTo(0f, top, cap, top)
                path.close()
                drawPath(path, color)
            }
        }
    }
