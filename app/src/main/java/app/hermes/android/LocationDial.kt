package app.hermes.android

import android.os.SystemClock
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesMotionTokens
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

/** The ridge selects a reuse window. The dot is the actual age, never an animation of a successful fix. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LocationDial(
    minutes: Int,
    place: PhonePlace?,
    loading: Boolean,
    message: String,
    refresh: (() -> Unit)?,
    change: (Int) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val feedback = LocalHapticFeedback.current
    var drag by remember(minutes) { mutableStateOf<Float?>(null) }
    val chosen = drag?.roundToInt() ?: minutes
    val ridge by animateFloatAsState(chosen.toFloat(), HermesMotionTokens.spatialFastSpec(), label = "reuse")
    val motion = !rememberReducedMotion()
    val sweep =
        remember {
            androidx.compose.animation.core
                .Animatable(-1f)
        }
    LaunchedEffect(loading, motion) {
        if (motion && loading) {
            while (true) {
                sweep.snapTo(-1f)
                sweep.animateTo(
                    10f,
                    androidx.compose.animation.core
                        .tween(1400),
                )
                delay(140)
            }
        }
    }
    val age by produceState(0L, place) {
        while (place != null) {
            value = (SystemClock.elapsedRealtimeNanos() - place.sampledNanos).coerceAtLeast(0)
            delay(1000)
        }
        value = 0
    }
    val outdated = age > locationLifetime(chosen)
    val accent = colors.primary
    val marker = if (outdated) colors.error else colors.tertiary
    val scale = if (chosen == 0) "每次重新定位" else "最多沿用 $chosen 分钟"
    val seconds = age / 1_000_000_000
    val stamp = if (seconds < 60) "$seconds 秒前" else "${seconds / 60} 分钟前"
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(scale, style = MaterialTheme.typography.titleMedium, color = accent)
                val status =
                    when {
                        loading -> "正在定位…"
                        message.isNotEmpty() -> message
                        place == null -> "暂无位置"
                        chosen == 0 -> "上次定位 · $stamp"
                        outdated -> "已过期 · 发送时重新定位"
                        else -> "上次定位 · $stamp"
                    }
                Text(status, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            if (refresh != null) HermesIconButton(AppIconName.Refresh, "刷新位置", refresh, enabled = !loading)
        }
        val slider = remember { SliderState(minutes.toFloat(), 8, 0f..9f) }
        SideEffect { if (drag == null) slider.value = minutes.toFloat() }
        Slider(
            state = slider,
            onValueChange = {
                if (chosen != it.roundToInt()) feedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                slider.value = it
                drag = it
            },
            onValueChangeFinished = {
                drag?.roundToInt()?.takeIf { it != minutes }?.let(change)
                drag = null
            },
            modifier =
                Modifier.fillMaxWidth().semantics {
                    contentDescription = "位置有效期"
                    stateDescription = scale
                },
            thumb = {
                Canvas(Modifier.size(18.dp, 44.dp)) {
                    drawLine(
                        accent,
                        Offset(center.x, 4.dp.toPx()),
                        Offset(center.x, size.height - 5.dp.toPx()),
                        3.dp.toPx(),
                        StrokeCap.Round,
                    )
                }
            },
            track = {
                Canvas(Modifier.fillMaxWidth().height(44.dp)) {
                    val unit = size.width / 9
                    for (i in 0..45) {
                        val tick = i / 5f
                        val weight = (1f - abs(tick - ridge) / 1.65f).coerceAtLeast(0f)
                        val wave = if (loading && motion) (1f - abs(tick - sweep.value)).coerceAtLeast(0f) else 0f
                        val height = (7f * wave + (if (i % 5 == 0) 10f else 4f) + 17f * weight * weight).dp.toPx()
                        val x = tick * unit
                        val y = size.height - 8.dp.toPx()
                        val ink = if (tick <= ridge) accent else colors.outline
                        drawLine(
                            ink.copy(alpha = if (i % 5 == 0) .95f else .46f),
                            Offset(x, y),
                            Offset(x, y - height),
                            if (i % 5 == 0) 2.dp.toPx() else 1.dp.toPx(),
                            StrokeCap.Round,
                        )
                    }
                    if (place != null) {
                        val x = (age / 60_000_000_000f).coerceAtMost(9f) * unit
                        drawCircle(colors.surface, 5.dp.toPx(), Offset(x, size.height - 4.dp.toPx()))
                        drawCircle(marker, 3.5.dp.toPx(), Offset(x, size.height - 4.dp.toPx()))
                    }
                }
            },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            for (i in 0..9) {
                Text(
                    "$i",
                    Modifier.width(18.dp).clearAndSetSemantics {},
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (chosen == i) FontWeight.Bold else FontWeight.Normal,
                    color = if (chosen == i) accent else colors.onSurfaceVariant,
                )
            }
        }
        if (place !=
            null
        ) {
            Text(place.label, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
}
