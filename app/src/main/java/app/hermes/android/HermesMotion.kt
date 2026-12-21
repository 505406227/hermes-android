package app.hermes.android

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** 全应用共用的动效参数与 M3 Expressive 弹簧物理规格；时长、位移与弹簧系数只在这里改。 */
internal object HermesMotion {
    const val ENTER_MS = 240
    const val REVEAL_MS = 200
    const val AVATAR_FADE_MS = 160
    val enterRise: Dp = 10.dp
    val revealRise: Dp = 4.dp

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    val expressiveScheme: MotionScheme = MotionScheme.expressive()

    /** Bouncy spatial springs for layout/transform motion (chevrons, pills, cards, reveals). */
    fun <T> spatialFast(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.72f, stiffness = 700f)

    fun <T> spatialDefault(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.78f, stiffness = 380f)

    fun <T> spatialSlow(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.80f, stiffness = 200f)

    /** Critically damped effects springs for color and opacity (zero overshoot). */
    fun <T> effectsFast(): FiniteAnimationSpec<T> = spring(dampingRatio = 1.0f, stiffness = 1200f)

    fun <T> effectsDefault(): FiniteAnimationSpec<T> = spring(dampingRatio = 1.0f, stiffness = 600f)

    fun <T> effectsSlow(): FiniteAnimationSpec<T> = spring(dampingRatio = 1.0f, stiffness = 300f)

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Composable
    fun <T> spatialFastSpec(): FiniteAnimationSpec<T> =
        if (rememberReducedMotion()) snap() else MaterialTheme.motionScheme.fastSpatialSpec()

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Composable
    fun <T> spatialDefaultSpec(): FiniteAnimationSpec<T> =
        if (rememberReducedMotion()) snap() else MaterialTheme.motionScheme.defaultSpatialSpec()

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Composable
    fun <T> spatialSlowSpec(): FiniteAnimationSpec<T> =
        if (rememberReducedMotion()) snap() else MaterialTheme.motionScheme.slowSpatialSpec()

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Composable
    fun <T> effectsFastSpec(): FiniteAnimationSpec<T> =
        if (rememberReducedMotion()) snap() else MaterialTheme.motionScheme.fastEffectsSpec()

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Composable
    fun <T> effectsDefaultSpec(): FiniteAnimationSpec<T> =
        if (rememberReducedMotion()) snap() else MaterialTheme.motionScheme.defaultEffectsSpec()

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Composable
    fun <T> effectsSlowSpec(): FiniteAnimationSpec<T> =
        if (rememberReducedMotion()) snap() else MaterialTheme.motionScheme.slowEffectsSpec()
}

/** Returns true when system animator duration scale is 0 (reduced motion / instant tests). */
@Composable
internal fun rememberReducedMotion(): Boolean =
    LocalReduceMotion.current || rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor == 0f

/**
 * 首次组合时淡入并轻微上浮，之后不再动。
 * 只改 graphicsLayer，不改布局，所以不影响阅读位置记录；系统关闭动画时直接到位。
 * [enabled] 只在节点创建时读取，用来区分“新出现”和“历史里本来就有”。
 */
internal fun Modifier.hermesEnter(
    enabled: Boolean,
    durationMs: Int = HermesMotion.ENTER_MS,
    rise: Dp = HermesMotion.enterRise,
): Modifier =
    composed {
        // Read once even if a local message is acknowledged before the entrance finishes.
        // Preserve the drawing layer for completed history without starting an idle animation.
        if (!remember { enabled }) return@composed graphicsLayer {}
        val reducedMotion = rememberReducedMotion()
        val progress = remember { Animatable(if (reducedMotion) 1f else 0f) }
        val spec =
            if (durationMs <= HermesMotion.REVEAL_MS) {
                HermesMotion.spatialFastSpec<Float>()
            } else {
                HermesMotion.spatialDefaultSpec<Float>()
            }
        LaunchedEffect(reducedMotion) {
            if (progress.value < 1f) {
                if (reducedMotion || coroutineContext[MotionDurationScale]?.scaleFactor == 0f) {
                    progress.snapTo(1f)
                } else {
                    progress.animateTo(1f, spec)
                }
            }
        }
        val risePx = with(LocalDensity.current) { rise.toPx() }
        graphicsLayer {
            val v = progress.value
            alpha = v.coerceIn(0f, 1f)
            translationY = (1f - v) * risePx
        }
    }

/** 首帧之后才为 true。用来让“用户操作后才出现”的内容淡入，而打开页面时已展开的内容不动。 */
@Composable
internal fun rememberMotionArmed(): Boolean {
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { armed = true }
    return armed
}

/** 展开箭头：状态变化时平滑转 90°（可自定义角度）；首次显示或关闭动画时直接到位。 */
@Composable
internal fun Modifier.hermesChevron(
    open: Boolean,
    closedDegrees: Float = 0f,
    openDegrees: Float = 90f,
): Modifier {
    val angle by animateFloatAsState(
        targetValue = if (open) openDegrees else closedDegrees,
        animationSpec = HermesMotion.spatialFastSpec(),
        label = "展开箭头",
    )
    return graphicsLayer { rotationZ = angle }
}

/** 切换会话时聊天内容短暂淡入：[key] 一变就从透明重新开始。读取放在 graphicsLayer 里，不触发重组。 */
@Composable
internal fun rememberSwitchFade(key: Any?): () -> Float {
    val reducedMotion = rememberReducedMotion()
    val fade = remember(key, reducedMotion) { Animatable(if (reducedMotion) 1f else 0f) }
    val spec = HermesMotion.effectsFastSpec<Float>()
    LaunchedEffect(key, reducedMotion) {
        if (fade.value < 1f) {
            if (coroutineContext[MotionDurationScale]?.scaleFactor == 0f) {
                fade.snapTo(1f)
            } else {
                fade.animateTo(1f, spec)
            }
        }
    }
    return { fade.value.coerceIn(0f, 1f) }
}
