package app.hermes.android

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.Dp
import kotlin.math.PI
import kotlin.math.sin

private val outline = Stroke(1.85f, cap = StrokeCap.Round, join = StrokeJoin.Round)

/** One-shot feedback follows the result. A held control follows its real open/playing state. */
@Composable
internal fun ActionGlyph(
    name: AppIconName,
    size: Dp,
    tint: Color,
    pressed: Boolean,
    selected: Boolean,
    signal: Int,
) {
    when (name) {
        AppIconName.Copy, AppIconName.Branch, AppIconName.Speaker, AppIconName.Edit,
        AppIconName.Add, AppIconName.Attach, AppIconName.NewChat, AppIconName.More,
        AppIconName.Menu, AppIconName.SplitH, AppIconName.SplitV, AppIconName.Mic,
        AppIconName.Back, AppIconName.Search, AppIconName.Send -> Unit
        else -> {
            AppIcon(name, size = size, tint = tint.copy(alpha = tint.alpha * if (pressed) .66f else 1f))
            return
        }
    }
    val reduced = rememberReducedMotion()
    val pressure = animateFloatAsState(
        if (pressed && !reduced) 1f else 0f, if (reduced) snap() else tween(if (pressed) 75 else 125),
        label = "touch",
    )
    val opened = animateFloatAsState(
        if (selected) 1f else 0f, if (reduced) snap() else tween(236),
        label = "action state",
    )
    val stroke = remember(name) { Animatable(1f) }
    LaunchedEffect(name, signal, reduced) {
        if (reduced || signal == 0) {
            stroke.snapTo(1f)
        } else {
            stroke.snapTo(0f)
            val duration = when (name) {
                AppIconName.Copy -> 490
                AppIconName.Branch -> 410
                AppIconName.Speaker -> 385
                else -> 285
            }
            stroke.animateTo(1f, tween(duration, easing = LinearEasing))
        }
    }
    val speaking = if (selected && name == AppIconName.Speaker && !reduced) {
        rememberInfiniteTransition(label = "speech").animateFloat(
            0f, 1f, infiniteRepeatable(tween(1060, easing = LinearEasing), RepeatMode.Restart),
            label = "sound front",
        )
    } else null
    Canvas(Modifier.size(size)) {
        val down = pressure.value
        val open = opened.value
        val time = stroke.value
        val lift = sin(time * PI).toFloat().coerceAtLeast(0f)
        scale(this.size.width / 24f, pivot = Offset.Zero) {
            when (name) {
                AppIconName.Copy -> pages(tint, time, down)
                AppIconName.Branch -> branch(tint, time, down)
                AppIconName.Speaker -> speaker(tint, speaking?.value, down, selected)
                AppIconName.Edit -> rewrite(tint, maxOf(lift, down))
                AppIconName.Add, AppIconName.NewChat, AppIconName.Attach -> {
                    rotate(45f * open + down * 10f, Offset(12f, 12f)) {
                        val reach = 7.6f - 1.4f * open
                        drawLine(tint, Offset(12f - reach, 12f), Offset(12f + reach, 12f), 2.15f, StrokeCap.Round)
                        drawLine(tint, Offset(12f, 12f - reach), Offset(12f, 12f + reach), 2.15f, StrokeCap.Round)
                    }
                }
                AppIconName.More -> {
                    for (i in -1..1) {
                        val x = 12f + i * 6f * (1f - open)
                        val y = 12f + i * 6f * open - down * (1 - i * i) * 2f
                        drawLine(tint, Offset(x - 6f * open, y), Offset(x + 6f * open + .01f, y),
                            3.25f - 1.3f * open, StrokeCap.Round)
                    }
                }
                AppIconName.Menu, AppIconName.SplitH, AppIconName.SplitV -> {
                    val move = if (name == AppIconName.Menu) 9f + 4f * maxOf(open, down, lift)
                        else 12f + 1.6f * down
                    val span = 1.65f * open
                    if (name == AppIconName.SplitH) {
                        drawRoundRect(tint, Offset(3f, 4f), Size(18f, move - 4f - span), CornerRadius(1.8f), style = outline)
                        drawRoundRect(tint, Offset(3f, move + span), Size(18f, 20f - move - span), CornerRadius(1.8f), style = outline)
                    } else {
                        drawRoundRect(tint, Offset(3f, 4f), Size(move - 3f - span, 16f), CornerRadius(1.8f), style = outline)
                        drawRoundRect(tint, Offset(move + span, 4f), Size(21f - move - span, 16f), CornerRadius(1.8f), style = outline)
                    }
                }
                AppIconName.Mic -> {
                    val depth = maxOf(down, lift)
                    drawRoundRect(tint, Offset(9f, 3f + depth * 3.8f), Size(6f, 12f - depth * 3.8f),
                        CornerRadius(3f), style = outline)
                    drawArc(tint, 0f, 180f, false, Offset(5.5f, 5f), Size(13f, 13f), style = outline)
                    drawLine(tint, Offset(12f, 18f), Offset(12f, 21f), 1.85f)
                    drawLine(tint, Offset(9f, 21f), Offset(15f, 21f), 1.85f, StrokeCap.Round)
                }
                AppIconName.Search -> {
                    val focus = maxOf(down, lift)
                    drawCircle(tint, 6.7f + focus * 1.6f, Offset(10.5f, 10.5f), style = outline)
                    drawLine(tint, Offset(15.4f + focus, 15.4f + focus), Offset(20.3f, 20.3f), 2f, StrokeCap.Round)
                }
                AppIconName.Back, AppIconName.Send -> {
                    val send = name == AppIconName.Send
                    val displacement = if (send) 2.1f * down - 3.4f * lift else -2.6f * maxOf(down, lift)
                    rotate(if (send) 0f else -90f, Offset(12f, 12f)) {
                        val arrow = Path().apply {
                            moveTo(4.5f, 12f + displacement)
                            lineTo(12f, 4.5f + displacement)
                            lineTo(19.5f, 12f + displacement)
                            moveTo(12f, 4.5f + displacement)
                            lineTo(12f, 20f - down)
                        }
                        drawPath(arrow, tint, style = outline)
                    }
                }
                else -> Unit
            }
        }
    }
}

private fun DrawScope.pages(ink: Color, time: Float, pressure: Float) {
    val apart = when {
        time < .38f -> FastOutSlowInEasing.transform(time / .38f)
        time < .56f -> 1f
        else -> 1f - FastOutSlowInEasing.transform((time - .56f) / .44f)
    }
    val distance = 2.45f * apart - pressure * .75f
    val front = Offset(4f - distance, 7f + distance * .62f)
    val rear = Offset(8f + distance, 3f - distance * .62f)
    // The rear page ends exactly at the front page, including on a transparent wallpaper.
    val paper = Path().apply {
        moveTo(rear.x, front.y)
        lineTo(rear.x, rear.y + 2f)
        quadraticTo(rear.x, rear.y, rear.x + 2f, rear.y)
        lineTo(rear.x + 10f, rear.y)
        quadraticTo(rear.x + 12f, rear.y, rear.x + 12f, rear.y + 2f)
        lineTo(rear.x + 12f, rear.y + 12f)
        quadraticTo(rear.x + 12f, rear.y + 14f, rear.x + 10f, rear.y + 14f)
        lineTo(front.x + 12f, rear.y + 14f)
    }
    drawPath(paper, ink, style = outline)
    drawRoundRect(ink, front, Size(12f, 14f), CornerRadius(2f), style = outline)
}

private fun DrawScope.branch(ink: Color, time: Float, press: Float) {
    val open = if (time < .16f) 1f - time / .16f else FastOutSlowInEasing.transform((time - .16f) / .84f)
    drawLine(ink, Offset(12f, 12.75f), Offset(12f, 16.25f), 1.85f, StrokeCap.Round)
    drawCircle(ink, 2.25f, Offset(12f, 18.5f), style = outline)
    for (dir in listOf(-1f, 1f)) {
        val part = if (dir < 0) 1f else open
        val x = 12f + dir * (6f - press * 1.6f) * part
        val y = 12.75f - 4.5f * part
        val arm = Path().apply {
            moveTo(12f, 12.75f)
            cubicTo(x, 12.75f, x, 12.75f, x, y)
        }
        drawPath(arm, ink, style = outline)
        if (part > .12f) drawCircle(ink, part * 2.25f, Offset(x, y - part * 2.25f), style = outline)
    }
}

private fun DrawScope.speaker(ink: Color, phase: Float?, pressure: Float, active: Boolean) {
    val cone = Path().apply {
        moveTo(2.6f, 9f)
        lineTo(6.5f, 9f)
        lineTo(11.5f - pressure * 1.7f, 5f)
        lineTo(11.5f - pressure * 1.7f, 19f)
        lineTo(6.5f, 15f)
        lineTo(2.6f, 15f)
        close()
    }
    drawPath(cone, ink, style = outline)
    if (active) drawRoundRect(ink, Offset(14.1f, 9.6f), Size(4.8f, 4.8f), CornerRadius(.9f))
    for (i in 0..1) {
        val t = if (phase == null) .18f + i * .53f else (phase + i * .5f) % 1f
        val height = 2.3f + 5.3f * t
        val x = if (active) 16.4f + 4f * t else 14.8f + t * 5.4f
        val wave = Path().apply {
            moveTo(x, 12f - height)
            quadraticTo(x + height * .84f, 12f, x, 12f + height)
        }
        val alpha = if (phase == null) 1f else sin(t * PI).toFloat().coerceIn(.03f, 1f)
        drawPath(wave, ink.copy(alpha = ink.alpha * alpha), style = outline)
    }
}

private fun DrawScope.rewrite(ink: Color, amount: Float) {
    drawLine(ink, Offset(4f, 21f), Offset(19.6f - amount * 12f, 21f), 1.7f, StrokeCap.Round)
    translate(3.1f * (1f - amount), -amount * 1.3f) {
        val tip = Path().apply {
            moveTo(3f, 17.6f)
            lineTo(3f, 14f)
            lineTo(13.5f, 3.5f)
            quadraticTo(15f, 2f, 16.5f, 3.5f)
            lineTo(17.2f, 4.2f)
            quadraticTo(18.5f, 5.5f, 17.1f, 6.9f)
            lineTo(6.5f, 17.6f)
            close()
            moveTo(11.8f, 5.2f)
            lineTo(15.5f, 8.9f)
        }
        drawPath(tip, ink, style = outline)
    }
}
