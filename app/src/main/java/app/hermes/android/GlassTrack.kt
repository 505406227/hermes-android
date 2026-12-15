package app.hermes.android

import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.round

/**
 * The tray, moving lens and labels are separate planes. The shader only sees the first
 * two. Text, accessibility bounds, hit targets and badges never bend with the rim.
 */
@Composable
internal fun GlassTrack(
    motion: SlidingMotion,
    count: Int,
    modifier: Modifier = Modifier,
    navigation: Boolean = false,
    selected: Boolean = true,
    pressed: Boolean = false,
    menuOpen: Boolean = false,
    content: @Composable () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val night = scheme.surface.luminance() < .38f
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val reading = LocalReadingLayer.current
    val reduced = rememberReducedMotion()
    val lift = animateFloatAsState(
        if (motion.held || pressed || menuOpen) 1f else 0f,
        if (reduced) snap() else spring(dampingRatio = .78f, stiffness = 552f),
        label = "lens pressure",
    )
    val gap = if (navigation) 5.dp else 3.dp
    val floor = if (night) scheme.surfaceContainerHigh else scheme.surfaceContainerLowest
    val shadowColor = scheme.onSurface.copy(if (night) .06f else .36f)
    val ink = scheme.primary
    val gold = scheme.tertiaryContainer
    val edge = if (night) Color.White.copy(.36f) else Color.White
    val tray = if (navigation) floor else lerp(scheme.surfaceContainer, ink, if (night) .07f else .032f)
    var origin by remember { mutableStateOf(Offset.Zero) }
    val position = {
        val value = motion.value.coerceIn(0f, count - 1f)
        if (rtl) count - 1f - value else value
    }
    val shader = if (Build.VERSION.SDK_INT >= 33 && selected && !reduced) {
        Modifier.refract(gap.value, count, position) { lift.value }
    } else Modifier
    Box(
        modifier.shadow(
            if (navigation) 9.dp else 2.dp, CircleShape, clip = false,
            ambientColor = shadowColor, spotColor = shadowColor,
        ),
    ) {
        Canvas(
            Modifier.matchParentSize().onGloballyPositioned {
                if (reading != null) origin = it.positionInRoot()
            }.clip(CircleShape).then(shader),
        ) {
            val h = size.height
            val w = size.width
            if (w <= 0f || h <= 0f) return@Canvas
            val inset = gap.toPx()
            val span = (w - 2f * inset) / count
            if (span <= 0f) return@Canvas
            val radius = CornerRadius(h / 2f)
            val line = .9.dp.toPx()
            val progress = position()
            val press = if (reduced) 0f else lift.value
            val between = if (reduced) 0f else abs(progress - round(progress)) * 2f
            val center = Offset(inset + (progress + .5f) * span, h / 2f)
            drawRect(tray.copy(if (navigation) .80f else .76f))
            if (reading != null) {
                val offset = reading.origin - origin
                clipRect {
                    translate(offset.x, offset.y) { drawLayer(reading.layer) }
                }
                drawRect(tray.copy(if (night) .83f else .78f))
            }
            // A cool pool below a warm, oblique reflection. Its crest follows the finger.
            val basin = Offset(center.x - .18f * span, h * 1.28f)
            drawRect(Brush.radialGradient(
                listOf(ink.copy(.24f + .13f * press), Color.Transparent), basin, span * .92f,
            ))
            drawRect(Brush.radialGradient(
                listOf(gold.copy(.44f + .2f * press), Color.Transparent),
                Offset(center.x + span * .57f, h * -.17f), span * .62f,
            ))
            val outside = Brush.linearGradient(
                listOf(edge.copy(if (night) .35f else .98f), ink.copy(.12f), edge.copy(if (night) .2f else .97f)),
            )
            val pad = Offset(line * .5f, line * .5f)
            drawRoundRect(outside, pad, Size(w - line, h - line), radius, style = Stroke(line))
            if (!selected) return@Canvas

            val width = span * (1f + between * .105f) + press * inset * .72f
            val height = h - inset * 2f + inset * (press * .93f - between * .6f)
            val top = center - Offset(width / 2f, height / 2f)
            val shape = Size(width, height)
            val corner = CornerRadius(height / 2f)
            val depth = if (night) Color.Black else scheme.onPrimaryContainer
            drawRoundRect(depth.copy(.12f), top + Offset(0f, inset * .55f), shape, corner)
            val clear = if (night) scheme.surfaceContainerHighest else floor
            val bloom = lerp(clear, ink, if (night) .27f else .11f)
            val glass = Brush.linearGradient(
                listOf(clear.copy(.98f), bloom.copy(.94f - .17f * press), clear.copy(.94f)),
                start = top, end = top + Offset(width * .26f, height * 1.35f),
            )
            drawRoundRect(glass, top, shape, corner)
            val caustic = Brush.radialGradient(
                listOf(ink.copy(.15f + .14f * press), Color.Transparent),
                Offset(center.x + width * (.18f + between * .12f), h + h * .5f), height * .98f,
            )
            drawRoundRect(caustic, top, shape, corner)
            val bevel = Brush.linearGradient(
                0f to edge, .33f to ink.copy(.14f), .63f to edge.copy(.25f), 1f to edge,
                start = top + Offset(width * .08f, 0f), end = top + Offset(width * .92f, height),
            )
            drawRoundRect(bevel, top, shape, corner, style = Stroke(line * (1.45f + press)))
        }
        Box(Modifier.padding(gap)) {
            if (selected) {
                // The sharp reflection sits above the refracted material and below the labels.
                BoxWithConstraints(Modifier.matchParentSize()) {
                    Canvas(Modifier.width(maxWidth / count).fillMaxHeight().graphicsLayer {
                        translationX = (if (rtl) -1 else 1) * size.width *
                            motion.value.coerceIn(0f, count - 1f)
                    }.testTag(if (navigation) "home-indicator" else "choice-indicator")) {
                        val glint = size.height * .96f
                        val shine = if (night) .32f else .9f
                        val sweep = (motion.value - round(motion.value)) * .1f
                        val alpha = if (reduced) shine else shine * (.65f + lift.value * .31f)
                        drawArc(
                            Color.White.copy(alpha.coerceIn(0f, 1f)), 196f + 80f * sweep, 51f, false,
                            Offset(size.height * .02f, size.height * .02f),
                            Size(glint, glint), style = Stroke(1.15.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round),
                        )
                    }
                }
            }
            content()
        }
    }
}

/** Native shader scoped to a capsule-sized render node. Older devices use the same vector lighting. */
@RequiresApi(33)
@Composable
private fun Modifier.refract(
    insetDp: Float,
    count: Int,
    position: () -> Float,
    lift: () -> Float,
): Modifier {
    val lens = remember { runCatching { RuntimeShader(LensSource) }.getOrNull() } ?: return this
    return graphicsLayer {
        val pad = insetDp * density
        val width = (size.width - 2f * pad) / count
        if (width > 0f && size.height > 2f * pad) {
            val value = position()
            val force = lift()
            val stretch = 2f * abs(value - round(value))
            lens.setFloatUniform("bounds", size.width, size.height)
            lens.setFloatUniform("glass", pad + (value + .5f) * width,
                (width * (1f + stretch * .105f) + force * pad * .72f) * .5f,
                (size.height - 2f * pad + pad * (force * .93f - stretch * .6f)) * .5f, force)
            renderEffect = android.graphics.RenderEffect.createRuntimeShaderEffect(lens, "under").asComposeRenderEffect()
        }
    }
}

internal const val LensSource = """
uniform shader under;
uniform float2 bounds;
uniform float4 glass;

half4 main(float2 xy) {
    float h = bounds.y * 0.5;
    float2 d = xy - float2(glass.x, h);
    float r = min(glass.y, glass.z);
    float reach = glass.y - r;
    d.x -= clamp(d.x, -reach, reach);
    float len = max(length(d), 0.01);
    float2 n = d / len;
    float edge = (r - len) / r;
    float inside = smoothstep(-0.02, 0.025, edge);
    float bevel = (1.0 - smoothstep(0.0, 0.42, edge)) * inside;
    float slope = bevel * (0.145 + glass.w * 0.13);
    float2 grab = xy - n * r * slope;
    float2 hi = bounds - float2(0.5);
    half4 base = under.eval(clamp(grab, float2(0.5), hi));
    float spec = pow(abs(dot(n, float2(0.54, 0.84166))), 5.0);
    float line = 1.0 - smoothstep(0.005, 0.079, abs(edge - 0.042));
    float glint = line * (0.16 + 0.69 * spec) + bevel * 0.08 * spec;
    float dim = (1.0 - smoothstep(0.0, 0.13, abs(edge - 0.145))) * (1.0 - spec) * 0.105;
    base.rgb = mix(base.rgb * (1.0 - dim), half3(base.a), half(glint));
    return base;
}
"""
