package app.hermes.android

import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.resolveHermesCoachCardPlacement
import kotlin.math.roundToInt

/** Inline help for a real prerequisite or recovery path. It has no timer and runs no action on its own. */
@Composable
internal fun ContextualHelp(
    message: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    textModifier: Modifier = Modifier,
    onDismiss: (() -> Unit)? = null,
) {
    val dimens = HermesDesign.dimens
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(dimens.radii.card)
    Surface(
        modifier = modifier.border(1.dp, scheme.outlineVariant, shape),
        shape = shape,
        color = scheme.surfaceContainerHigh,
        contentColor = scheme.onSurface,
    ) {
        Row(
            Modifier.padding(start = dimens.spacing.md, end = if (onDismiss == null) dimens.spacing.md else 0.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    message,
                    textModifier.padding(top = dimens.spacing.sm, bottom = if (onAction == null) dimens.spacing.sm else 0.dp),
                    style = HermesDesign.textStyles.coachBody,
                )
                if (onAction != null && !actionLabel.isNullOrBlank()) {
                    TextButton(onClick = onAction) { Text(actionLabel) }
                }
            }
            if (onDismiss != null) {
                HermesIconButton(AppIconName.Close, stringResource(R.string.parity_hint_dismiss), onDismiss)
            }
        }
    }
}

/** One short emphasis on the control itself. No pulse, no movement of the target. */
@Composable
internal fun guidanceAccent(target: GuidanceTarget?): Color {
    if (target == null || target.stage == GuidanceStage.Quiet) return Color.Transparent
    val color = HermesDesign.semanticColors.guidanceAccent
    if (rememberReducedMotion()) return color
    val alpha = remember(target) { Animatable(0f) }
    val spec = HermesDesign.motion.tweenOrSnap<Float>(160)
    LaunchedEffect(alpha) { alpha.animateTo(1f, spec) }
    return color.copy(alpha = alpha.value)
}

/** The popup is the size of its contents. It never takes focus or consumes taps outside its own bounds. */
@Composable
internal fun GuidanceHint(
    target: GuidanceTarget?,
    @StringRes message: Int? = null,
) {
    if (target == null || target.stage != GuidanceStage.Hint) return
    val geometry = HermesDesign.dimens
    val clearance = with(LocalDensity.current) { geometry.spacing.coachClearance.toPx() }
    val position = remember(clearance) { HintPosition(clearance) }
    val label =
        when {
            message != null -> message
            target.cue == GuidanceCue.Activity && LocalLayoutDirection.current == LayoutDirection.Rtl ->
                R.string.parity_start_swipe_right
            else -> target.cue.messageRes
        }
    Popup(
        popupPositionProvider = position,
        properties = PopupProperties(focusable = false, dismissOnBackPress = false, dismissOnClickOutside = false),
    ) {
        ContextualHelp(
            message = stringResource(label),
            modifier = Modifier.widthIn(max = geometry.sizes.coachCardWidth).testTag("guide-${target.cue.id}"),
            onDismiss = target::dismiss,
        )
    }
}

private class HintPosition(
    private val gap: Float,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val placement =
            resolveHermesCoachCardPlacement(
                primaryRing = with(anchorBounds) { Rect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat()) },
                cardWidthPx = popupContentSize.width.toFloat(),
                cardHeightPx = popupContentSize.height.toFloat(),
                hostWidthPx = windowSize.width.toFloat(),
                safeTopPx = gap,
                safeBottomPx = windowSize.height - gap,
                clearancePx = gap,
                horizontalMarginPx = gap,
                isLandscape = windowSize.width > windowSize.height,
            )
        return IntOffset(placement.cardLeftPx.roundToInt(), placement.cardTopPx.roundToInt())
    }
}
