package app.hermes.android

import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform

@Composable
internal fun PaperPlaneArt(modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    Canvas(modifier) {
        val factor = size.minDimension / 160f
        val ink = scheme.primary
        withTransform({ scale(factor, factor, Offset.Zero) }) {
            drawCircle(ink.copy(alpha = .052f), 61f, Offset(80f, 80f))
            drawOval(ink.copy(alpha = .12f), Offset(51f, 122f), Size(63f, 7f))
            val trace =
                Path().apply {
                    moveTo(10f, 104f)
                    cubicTo(31f, 124f, 61f, 93f, 42f, 90f)
                    cubicTo(25f, 87f, 27f, 127f, 67f, 95f)
                }
            drawPath(
                trace,
                ink.copy(alpha = .65f),
                style = Stroke(2.4f, cap = StrokeCap.Round, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 7f))),
            )
            drawPath(
                Path().apply {
                    moveTo(64f, 77f)
                    lineTo(128f, 34f)
                    lineTo(89f, 83f)
                    lineTo(68f, 100f)
                    close()
                },
                ink,
            )
            drawPath(
                Path().apply {
                    moveTo(68f, 100f)
                    lineTo(72f, 82f)
                    lineTo(89f, 83f)
                    close()
                },
                scheme.onPrimaryContainer,
            )
            drawPath(
                Path().apply {
                    moveTo(124f, 31f)
                    quadraticTo(133f, 28f, 130f, 38f)
                    lineTo(109f, 106f)
                    quadraticTo(107f, 112f, 100f, 107f)
                    lineTo(72f, 82f)
                    lineTo(116f, 45f)
                    lineTo(64f, 77f)
                    lineTo(36f, 68f)
                    quadraticTo(28f, 64f, 37f, 61f)
                    close()
                },
                scheme.primaryContainer,
            )
            drawPath(
                Path().apply {
                    moveTo(72f, 82f)
                    lineTo(116f, 45f)
                    lineTo(100f, 107f)
                    close()
                },
                ink.copy(alpha = .27f),
            )

            fun sparkle(
                x: Float,
                y: Float,
                radius: Float,
            ) {
                drawPath(
                    Path().apply {
                        moveTo(x, y - radius)
                        quadraticTo(x, y, x + radius, y)
                        quadraticTo(x, y, x, y + radius)
                        quadraticTo(x, y, x - radius, y)
                        quadraticTo(x, y, x, y - radius)
                        close()
                    },
                    ink.copy(alpha = .68f),
                )
            }
            sparkle(59f, 32f, 11f)
            sparkle(133f, 97f, 8f)
            drawCircle(ink.copy(alpha = .38f), 2.7f, Offset(42f, 41f))
        }
    }
}
