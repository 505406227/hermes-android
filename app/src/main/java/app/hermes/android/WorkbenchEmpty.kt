package app.hermes.android

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp

/** A stack of prints or a dial. The empty shelf never depicts a Bot or a fictitious result. */
@Composable
internal fun WorkbenchEmpty(
    label: String,
    schedule: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val paper = if (colors.surface.luminance() < 0.5f) colors.surfaceContainerHigh else colors.surfaceContainerLowest
    val cobalt = colors.primary
    val gold = lerp(colors.tertiaryContainer, colors.tertiary, .23f)
    Column(
        modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
    ) {
        Canvas(Modifier.width(112.dp).height(82.dp)) {
            scale(size.width / 112f, pivot = Offset.Zero) {
                val sunrise = Brush.linearGradient(listOf(colors.tertiaryContainer, gold))
                val dusk = Brush.linearGradient(listOf(colors.primaryContainer, cobalt))
                drawOval(cobalt.copy(.07f), Offset(16f, 70f), Size(80f, 7f))
                if (schedule) {
                    drawCircle(sunrise, 26f, Offset(69f, 39f))
                    drawCircle(dusk, 32f, Offset(48f, 38f))
                    drawCircle(paper.copy(.88f), 29f, Offset(55f, 39f))
                    drawArc(gold, 270f, 75f, false, Offset(29f, 13f), Size(52f, 52f), style = Stroke(5f, cap = StrokeCap.Round))
                    drawLine(cobalt, Offset(55f, 39f), Offset(55f, 23f), 3.4f, StrokeCap.Round)
                    drawLine(cobalt, Offset(55f, 39f), Offset(69f, 48f), 3.4f, StrokeCap.Round)
                    drawCircle(cobalt, 3.4f, Offset(55f, 39f))
                    drawCircle(colors.tertiary, 3f, Offset(84f, 13f))
                } else {
                    val center = Offset(56f, 39f)
                    rotate(-16f, center) {
                        drawRoundRect(dusk, Offset(19f, 11f), Size(62f, 54f), CornerRadius(9f))
                    }
                    rotate(12f, center) {
                        drawRoundRect(sunrise, Offset(34f, 9f), Size(59f, 54f), CornerRadius(9f))
                    }
                    drawRoundRect(paper.copy(.94f), Offset(25f, 19f), Size(65f, 48f), CornerRadius(8f))
                    drawRoundRect(cobalt.copy(.18f), Offset(25f, 19f), Size(65f, 48f), CornerRadius(8f), style = Stroke(1.2f))
                    drawCircle(gold, 6.5f, Offset(70f, 33f))
                    val ridge =
                        Path().apply {
                            moveTo(32f, 59f)
                            lineTo(50f, 33f)
                            lineTo(64f, 50f)
                            lineTo(73f, 43f)
                            lineTo(83f, 59f)
                            close()
                        }
                    drawPath(ridge, dusk)
                    val fold =
                        Path().apply {
                            moveTo(50f, 33f)
                            lineTo(54f, 59f)
                            lineTo(75f, 59f)
                            close()
                        }
                    drawPath(fold, cobalt.copy(.65f))
                }
            }
        }
        Text(label, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    }
}
