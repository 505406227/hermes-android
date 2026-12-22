package app.hermes.android.designsystem

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.InfiniteRepeatableSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * App-level reduced-motion override provided by `HermesTheme` (backed by Appearance settings).
 * Combined with system [Settings.Global.ANIMATOR_DURATION_SCALE] and Compose [MotionDurationScale]
 * inside [rememberHermesReducedMotion].
 */
val LocalHermesReducedMotion = compositionLocalOf { false }

/**
 * Returns `true` when motion should collapse to instant transitions (`snap()` / static states),
 * unifying:
 * 1. In-app preference ([LocalHermesReducedMotion], R18),
 * 2. Compose test/runtime [MotionDurationScale] (`scaleFactor == 0f`), and
 * 3. Live Android system `Settings.Global.ANIMATOR_DURATION_SCALE == 0f`.
 */
@Composable
fun rememberHermesReducedMotion(): Boolean {
    val localOverride = LocalHermesReducedMotion.current
    val composeScaleZero =
        rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor == 0f
    val context = LocalContext.current
    var systemScaleZero by remember(context) {
        mutableStateOf(readSystemAnimatorScaleZero(context))
    }

    DisposableEffect(context) {
        val resolver = runCatching { context.contentResolver }.getOrNull()
        val uri =
            runCatching {
                Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE)
            }.getOrNull()
        if (resolver == null || uri == null) {
            onDispose { }
        } else {
            val observer =
                object : ContentObserver(Handler(Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) {
                        systemScaleZero = readSystemAnimatorScaleZero(context)
                    }
                }
            val registered =
                runCatching {
                    resolver.registerContentObserver(uri, false, observer)
                    true
                }.getOrDefault(false)
            onDispose {
                if (registered) {
                    runCatching { resolver.unregisterContentObserver(observer) }
                }
            }
        }
    }

    return localOverride || composeScaleZero || systemScaleZero
}

private fun readSystemAnimatorScaleZero(context: Context): Boolean =
    runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }.getOrDefault(false)

/**
 * Canonical Jetpack Compose motion tokens for Hermes Android (Android 14+ / M3 Expressive).
 *
 * Exposed via `HermesDesign.motion` in `HermesTheme.kt`, and accessible statically as
 * `HermesMotionTokens.Durations`, `HermesMotionTokens.Easings`, `HermesMotionTokens.Springs`,
 * `HermesMotionTokens.BubbleTimers`, and `HermesMotionTokens.SpotlightMotion`.
 */
@Suppress("ktlint:standard:property-naming")
object HermesMotionTokens {
    val durations: Durations get() = Durations
    val displacements: Displacements get() = Displacements
    val easings: Easings get() = Easings
    val springs: Springs get() = Springs
    val bubbleTimers: BubbleTimers get() = BubbleTimers
    val typewriter: TypewriterCadence get() = TypewriterCadence
    val spotlight: SpotlightMotion get() = SpotlightMotion
    val shimmer: ShimmerMotion get() = ShimmerMotion
    val predictiveBack: PredictiveBackMotion get() = PredictiveBackMotion

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    val expressiveScheme: MotionScheme = MotionScheme.expressive()

    /** Exact millisecond durations extracted from the interactive prototype and production Compose baseline. */
    object Durations {
        const val InstantMs: Int = 0
        const val MicroPressMs: Int = 100
        const val IconPressMs: Int = 120
        const val UnreadGhostMs: Int = 120
        const val StateHoverMs: Int = 140
        const val ModalScrimFadeMs: Int = 140
        const val AvatarFadeMs: Int = 160
        const val DrawerScrimFadeMs: Int = 160
        const val ToastFadeMs: Int = 160
        const val DismissZoneMs: Int = 160
        const val SplitDotMorphMs: Int = 160
        const val TableEdgeFadeMs: Int = 160
        const val TopBarScrollMs: Int = 180
        const val RowSwipeSettleMs: Int = 180
        const val CoachDimFadeMs: Int = 180
        const val PredictiveBackResetMs: Int = 180
        const val RevealMs: Int = 200
        const val DrawerSlideMs: Int = 200
        const val BottomSheetEnterMs: Int = 200
        const val CoachCardEnterMs: Int = 200
        const val SplitPaneSwapMs: Int = 200
        const val BubbleRadiusMorphMs: Int = 220
        const val BubbleTuckMs: Int = 220
        const val EnterMs: Int = 240
        const val BubbleMorphMs: Int = 240
        const val BubbleEnterMs: Int = 240
        const val TabPositionMs: Int = 245
        const val PanelSettleBaseMs: Int = 100
        const val PanelSettleTravelMs: Int = 130
        const val BubbleDimFadeMs: Int = 350
        const val UploadProgressMs: Int = 350
        const val PredictiveBackFlashMs: Int = 400
        const val FoldHeaderEnterMs: Int = 530
        const val BubbleWaveBarMs: Int = 550
        const val ComposerWaveBarMs: Int = 800
        const val BubbleWorkingPulseMs: Int = 1_000
        const val LiveDotPulseMs: Int = 1_100
        const val BubbleThinkingDotMs: Int = 1_100
        const val PreviewDotBounceMs: Int = 1_200
        const val JumpHighlightMs: Int = 1_400
        const val ShimmerSweepMs: Int = 1_450
        const val SpotlightPulseMs: Int = 1_900
        const val AvatarClipPulseMs: Int = 2_000
        const val BotFloatMs: Int = 2_200
        const val AvatarClipRippleMs: Int = 2_200
        const val AvatarClipScanMs: Int = 2_400
        const val FoldHeaderDriftMs: Int = 4_300
    }

    /** Spatial displacement tokens (applied exclusively on `graphicsLayer` so layout anchors stay stable). */
    object Displacements {
        val EnterRise: Dp = 10.dp
        val RevealRise: Dp = 4.dp
        val CoachCardRise: Dp = 6.dp
        val ToastRise: Dp = 12.dp
        val BubbleEnterShiftX: Dp = 14.dp
        val BubbleTuckShiftX: Dp = 10.dp
    }

    /** Material 3 Expressive and baseline cubic-bezier easing curves. */
    object Easings {
        val Standard: Easing = CubicBezierEasing(0.2f, 0.0f, 0.0f, 1.0f)
        val StandardDecelerate: Easing = CubicBezierEasing(0.0f, 0.0f, 0.0f, 1.0f)
        val StandardAccelerate: Easing = CubicBezierEasing(0.3f, 0.0f, 1.0f, 1.0f)
        val EmphasizedDecelerate: Easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1.0f)
        val EmphasizedAccelerate: Easing = CubicBezierEasing(0.3f, 0.0f, 0.8f, 0.15f)
        val BubbleOvershoot: Easing = CubicBezierEasing(0.2f, 0.9f, 0.25f, 1.0f)
        val FastOutSlowIn: Easing = FastOutSlowInEasing
        val Linear: Easing = LinearEasing
    }

    /** Spatial (lightly bouncy) and effects (critically damped, zero overshoot) spring physics. */
    object Springs {
        const val SpatialFastDamping: Float = 0.72f
        const val SpatialFastStiffness: Float = 700f
        const val SpatialDefaultDamping: Float = 0.78f
        const val SpatialDefaultStiffness: Float = 380f
        const val SpatialSlowDamping: Float = 0.80f
        const val SpatialSlowStiffness: Float = 200f

        const val EffectsDamping: Float = 1.0f
        const val EffectsFastStiffness: Float = 1_200f
        const val EffectsDefaultStiffness: Float = 600f
        const val EffectsSlowStiffness: Float = 300f

        const val SlidingLensDamping: Float = 0.85f
        const val SlidingLensStiffness: Float = 515f
        const val SlidingLensVisibilityThreshold: Float = 0.002f
        const val SlidingLensMaxVelocity: Float = 6f
        const val SlidingLensSyncTimeoutMs: Long = 290L

        fun <T> spatialFast(): FiniteAnimationSpec<T> = spring(dampingRatio = SpatialFastDamping, stiffness = SpatialFastStiffness)

        fun <T> spatialDefault(): FiniteAnimationSpec<T> = spring(dampingRatio = SpatialDefaultDamping, stiffness = SpatialDefaultStiffness)

        fun <T> spatialSlow(): FiniteAnimationSpec<T> = spring(dampingRatio = SpatialSlowDamping, stiffness = SpatialSlowStiffness)

        fun <T> effectsFast(): FiniteAnimationSpec<T> = spring(dampingRatio = EffectsDamping, stiffness = EffectsFastStiffness)

        fun <T> effectsDefault(): FiniteAnimationSpec<T> = spring(dampingRatio = EffectsDamping, stiffness = EffectsDefaultStiffness)

        fun <T> effectsSlow(): FiniteAnimationSpec<T> = spring(dampingRatio = EffectsDamping, stiffness = EffectsSlowStiffness)

        fun slidingLens(): FiniteAnimationSpec<Float> =
            spring(
                dampingRatio = SlidingLensDamping,
                stiffness = SlidingLensStiffness,
                visibilityThreshold = SlidingLensVisibilityThreshold,
            )
    }

    /** Floating bubble auto-standby countdown, dimming warning, scroll extension, and prompt timeout tokens. */
    object BubbleTimers {
        const val ShortReplyMaxChars: Int = 30
        const val MediumReplyMaxChars: Int = 120
        const val ShortReplyStandbyMs: Long = 5_000L
        const val MediumReplyStandbyMs: Long = 10_000L
        const val LongReplyStandbyMs: Long = 18_000L
        const val ActionsStandbyMs: Long = 8_000L
        const val DimLeadMs: Long = 1_500L
        const val DimmedAlpha: Float = 0.72f
        const val StandbyHandleAlpha: Float = 0.78f
        const val ScrollExtendDeltaMs: Long = 10_000L
        const val ScrollExtendReadingFloorMs: Long = 10_000L
        const val ScrollExtendActionsFloorMs: Long = 8_000L
        const val ScrollExtendMaxMs: Long = 30_000L
        const val ScrollExtendDebounceMs: Long = 400L
        const val CountdownTickMs: Long = 100L
        const val ApprovalDefaultTimeoutSec: Int = 48
        const val ClarifyDefaultTimeoutSec: Int = 55
        const val ApprovalTickMs: Long = 1_000L
        const val ThinkingHoldMs: Long = 450L
        const val WorkingHoldMs: Long = 950L
        const val QueuedFollowUpDelayMs: Long = 900L

        fun adaptiveStandbyMillis(textLength: Int): Long =
            when {
                textLength <= ShortReplyMaxChars -> ShortReplyStandbyMs
                textLength <= MediumReplyMaxChars -> MediumReplyStandbyMs
                else -> LongReplyStandbyMs
            }

        fun extendedStandbyMillis(
            currentRemainingMs: Long,
            inActionsState: Boolean,
        ): Long {
            val floor = if (inActionsState) ScrollExtendActionsFloorMs else ScrollExtendReadingFloorMs
            val candidate = maxOf(floor, currentRemainingMs.coerceAtLeast(0L) + ScrollExtendDeltaMs)
            return minOf(ScrollExtendMaxMs, candidate)
        }

        fun shouldDimBeforeStandby(
            remainingMs: Long,
            willTuckToStandby: Boolean,
        ): Boolean = willTuckToStandby && remainingMs in 1L..DimLeadMs
    }

    /** Typewriter streaming cadence for main chat transcript and floating session bubble. */
    object TypewriterCadence {
        const val ChatTickMs: Long = 24L
        const val ChatBacklogThreshold: Int = 80
        const val ChatBaseCharsPerTick: Int = 2
        const val ChatBurstCharsPerTick: Int = 4
        const val ChatDirectStartDelayMs: Long = 160L
        const val ChatToolStepAdvanceMs: Long = 460L
        const val ChatPostToolStartDelayMs: Long = 920L

        const val BubbleTickMs: Long = 28L
        const val BubbleBacklogThreshold: Int = 120
        const val BubbleBaseCharsPerTick: Int = 1
        const val BubbleBurstCharsPerTick: Int = 2

        fun chatCharsPerTick(remainingChars: Int): Int =
            if (remainingChars > ChatBacklogThreshold) ChatBurstCharsPerTick else ChatBaseCharsPerTick

        fun bubbleCharsPerTick(remainingChars: Int): Int =
            if (remainingChars > BubbleBacklogThreshold) BubbleBurstCharsPerTick else BubbleBaseCharsPerTick
    }

    /** Onboarding multi-hole spotlight cutout and anchored coach-mark motion & geometry constants. */
    object SpotlightMotion {
        const val PulseDurationMs: Int = Durations.SpotlightPulseMs
        const val CoachEnterDurationMs: Int = Durations.CoachCardEnterMs
        const val DotMorphDurationMs: Int = 200
        const val DimFadeDurationMs: Int = Durations.CoachDimFadeMs
        const val DrawerTrackMaxMs: Long = 280L

        val RingStrokeWidth: Dp = 2.dp
        val HaloMinSpread: Dp = 3.dp
        val HaloMaxSpread: Dp = 7.dp
        const val HaloMinAlpha: Float = 0.10f
        const val HaloMaxAlpha: Float = 0.24f
        const val BackdropScrimAlpha: Float = 0.44f

        val CutoutCornerRadius: Dp = 14.dp
        val RingCornerRadius: Dp = 16.dp
        val WalkthroughCutoutPadding: Dp = 5.dp
        val ProgressiveCutoutPadding: Dp = 4.dp
        val CoachCardClearance: Dp = 12.dp
        val CoachCardMaxWidth: Dp = 316.dp
        val CoachCardHorizontalMargin: Dp = 12.dp
        val CoachCardEnterOffsetY: Dp = Displacements.CoachCardRise
        val DotInactiveWidth: Dp = 6.dp
        val DotActiveWidth: Dp = 16.dp

        fun infinitePulseSpec(): InfiniteRepeatableSpec<Float> =
            infiniteRepeatable(
                animation = tween(durationMillis = PulseDurationMs, easing = Easings.FastOutSlowIn),
                repeatMode = RepeatMode.Reverse,
            )
    }

    /** Skeleton shimmer sweep cadence (`surfaceContainer -> surfaceHigh -> surfaceContainer`). */
    object ShimmerMotion {
        const val SweepDurationMs: Int = Durations.ShimmerSweepMs
        const val StartFraction: Float = 2f
        const val EndFraction: Float = -2f

        fun infiniteSweepSpec(): InfiniteRepeatableSpec<Float> =
            infiniteRepeatable(
                animation = tween(durationMillis = SweepDurationMs, easing = Easings.FastOutSlowIn),
                repeatMode = RepeatMode.Restart,
            )
    }

    /** Android 14 predictive back surface preview and edge indicator motion constants. */
    object PredictiveBackMotion {
        const val MaxScaleReduction: Float = 0.055f
        val MaxSurfaceTranslateX: Dp = 12.dp
        val MaxSurfaceCornerRadius: Dp = 18.dp

        val PillSize: Dp = 44.dp
        val PillEdgeInset: Dp = 6.dp
        val PillVerticalMargin: Dp = 48.dp
        val PillMaxShiftX: Dp = 14.dp
        const val PillMinScale: Float = 0.76f
        const val PillScaleRange: Float = 0.28f
        const val PillBaseAlpha: Float = 0.25f
        const val PillAlphaGain: Float = 0.90f

        const val ResetDurationMs: Int = Durations.PredictiveBackResetMs
        const val FlashDurationMs: Int = Durations.PredictiveBackFlashMs
    }

    /** Dynamic settle duration matching `ChatSidePanel.kt` (`100..230 ms`). */
    fun panelSettleDurationMs(
        distancePx: Float,
        widthPx: Float,
    ): Int {
        if (widthPx <= 0f) return Durations.PanelSettleBaseMs
        val ratio = (distancePx / widthPx).coerceIn(0f, 1f)
        return (Durations.PanelSettleBaseMs + Durations.PanelSettleTravelMs * ratio).roundToInt()
    }

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Composable
    fun <T> spatialFastSpec(): FiniteAnimationSpec<T> =
        if (rememberHermesReducedMotion()) snap() else MaterialTheme.motionScheme.fastSpatialSpec()

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Composable
    fun <T> spatialDefaultSpec(): FiniteAnimationSpec<T> =
        if (rememberHermesReducedMotion()) snap() else MaterialTheme.motionScheme.defaultSpatialSpec()

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Composable
    fun <T> spatialSlowSpec(): FiniteAnimationSpec<T> =
        if (rememberHermesReducedMotion()) snap() else MaterialTheme.motionScheme.slowSpatialSpec()

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Composable
    fun <T> effectsFastSpec(): FiniteAnimationSpec<T> =
        if (rememberHermesReducedMotion()) snap() else MaterialTheme.motionScheme.fastEffectsSpec()

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Composable
    fun <T> effectsDefaultSpec(): FiniteAnimationSpec<T> =
        if (rememberHermesReducedMotion()) snap() else MaterialTheme.motionScheme.defaultEffectsSpec()

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Composable
    fun <T> effectsSlowSpec(): FiniteAnimationSpec<T> =
        if (rememberHermesReducedMotion()) snap() else MaterialTheme.motionScheme.slowEffectsSpec()

    @Composable
    fun <T> tweenOrSnap(
        durationMillis: Int,
        easing: Easing = Easings.Standard,
        delayMillis: Int = 0,
    ): FiniteAnimationSpec<T> =
        if (rememberHermesReducedMotion()) {
            snap()
        } else {
            tween(durationMillis = durationMillis, delayMillis = delayMillis, easing = easing)
        }

    @Composable
    fun <T> springOrSnap(spec: FiniteAnimationSpec<T>): FiniteAnimationSpec<T> = if (rememberHermesReducedMotion()) snap() else spec
}

/**
 * First-composition fade + subtle vertical rise drawn strictly inside `graphicsLayer`
 * so scroll/reading anchors (`ChatReadingPosition`) remain undisturbed.
 */
@Composable
fun Modifier.hermesEnter(
    enabled: Boolean,
    durationMs: Int = HermesMotionTokens.Durations.EnterMs,
    rise: Dp = HermesMotionTokens.Displacements.EnterRise,
): Modifier {
    val shouldAnimate = remember { enabled }
    if (!shouldAnimate) return this.graphicsLayer { }
    val reducedMotion = rememberHermesReducedMotion()
    val progress = remember { Animatable(if (reducedMotion) 1f else 0f) }
    val spec =
        if (durationMs <= HermesMotionTokens.Durations.RevealMs) {
            HermesMotionTokens.spatialFastSpec<Float>()
        } else {
            HermesMotionTokens.spatialDefaultSpec<Float>()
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
    return this.graphicsLayer {
        val v = progress.value
        alpha = v.coerceIn(0f, 1f)
        translationY = (1f - v) * risePx
    }
}

/** Becomes `true` after the first frame so user-triggered reveals animate while pre-expanded state stays still. */
@Composable
fun rememberHermesMotionArmed(): Boolean {
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { armed = true }
    return armed
}

/** Smoothly rotates disclosure chevrons on expand/collapse; snaps instantaneously under reduced motion. */
@Composable
fun Modifier.hermesChevron(
    open: Boolean,
    closedDegrees: Float = 0f,
    openDegrees: Float = 90f,
): Modifier {
    val angle by animateFloatAsState(
        targetValue = if (open) openDegrees else closedDegrees,
        animationSpec = HermesMotionTokens.spatialFastSpec(),
        label = "hermesChevron",
    )
    return this.graphicsLayer { rotationZ = angle }
}

/** Brief opacity crossfade when switching conversations; read in `graphicsLayer` to avoid recomposition. */
@Composable
fun rememberHermesSwitchFade(key: Any?): () -> Float {
    val reducedMotion = rememberHermesReducedMotion()
    val fade = remember(key, reducedMotion) { Animatable(if (reducedMotion) 1f else 0f) }
    val spec = HermesMotionTokens.effectsFastSpec<Float>()
    LaunchedEffect(key, reducedMotion) {
        if (fade.value < 1f) {
            if (reducedMotion || coroutineContext[MotionDurationScale]?.scaleFactor == 0f) {
                fade.snapTo(1f)
            } else {
                fade.animateTo(1f, spec)
            }
        }
    }
    return { fade.value.coerceIn(0f, 1f) }
}
