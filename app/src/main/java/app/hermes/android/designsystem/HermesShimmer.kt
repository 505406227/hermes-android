package app.hermes.android.designsystem

import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.hermes.android.HermesSegmentedGap
import app.hermes.android.hermesSegmentedCard

/**
 * Matte M3 Expressive loading shimmer block driven by [HermesMotionTokens.ShimmerMotion].
 * Sweeps `surfaceContainerLow -> surfaceContainerHigh -> surfaceContainerLow`, and collapses
 * to a static matte `surfaceContainer` fill when [rememberHermesReducedMotion] is enabled.
 */
@Composable
fun HermesShimmerBox(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(10.dp),
) {
    val scheme = HermesDesign.colors
    HermesShimmerFill(
        modifier = modifier,
        shape = shape,
        baseColor = scheme.surfaceContainerLow,
        highlightColor = scheme.surfaceContainerHigh,
        staticColor = scheme.surfaceContainer,
    )
}

/**
 * Matte capsule shimmer placeholder matching model, reasoning, and status pill dimensions.
 */
@Composable
fun HermesShimmerPill(
    width: Dp,
    height: Dp = 32.dp,
    modifier: Modifier = Modifier,
) {
    HermesShimmerBox(
        modifier = modifier.size(width = width, height = height),
        shape = RoundedCornerShape(HermesDesign.dimens.radii.pill),
    )
}

/**
 * Matte segmented placeholder card matching [hermesSegmentedCard] shape, height, and padding.
 */
@Composable
fun HermesShimmerCard(
    lines: Int = 2,
    showLeadingCircle: Boolean = false,
    index: Int = 0,
    count: Int = 1,
    modifier: Modifier = Modifier,
) {
    val scheme = HermesDesign.colors
    val safeLines = lines.coerceAtLeast(1)
    val lineShape = RoundedCornerShape(6.dp)
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .hermesSegmentedCard(index = index, count = count, containerColor = scheme.surfaceContainerLow)
                .heightIn(min = 58.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .clearAndSetSemantics {
                    progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
                },
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showLeadingCircle) {
            HermesShimmerFill(
                modifier = Modifier.size(36.dp),
                shape = CircleShape,
                baseColor = scheme.surfaceContainer,
                highlightColor = scheme.surfaceContainerHigh,
                staticColor = scheme.surfaceContainerHigh,
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (line in 0 until safeLines) {
                val widthFraction =
                    when {
                        line == 0 && safeLines == 1 -> 0.62f
                        line == 0 -> 0.54f
                        line % 3 == 1 -> 0.86f
                        line % 3 == 2 -> 0.68f
                        else -> 0.52f
                    }
                HermesShimmerFill(
                    modifier =
                        Modifier
                            .fillMaxWidth(widthFraction)
                            .height(if (line == 0) 14.dp else 11.dp),
                    shape = lineShape,
                    baseColor = scheme.surfaceContainer,
                    highlightColor = scheme.surfaceContainerHigh,
                    staticColor = scheme.surfaceContainerHigh,
                )
            }
        }
    }
}

/**
 * Grouped segmented shimmer list separated by [HermesSegmentedGap].
 */
@Composable
fun HermesShimmerList(
    count: Int = 4,
    lines: Int = 2,
    showLeadingCircle: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val safeCount = count.coerceAtLeast(1)
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clearAndSetSemantics {
                    progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
                },
        verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
    ) {
        for (index in 0 until safeCount) {
            HermesShimmerCard(
                lines = lines,
                showLeadingCircle = showLeadingCircle,
                index = index,
                count = safeCount,
            )
        }
    }
}

/**
 * Three matte shimmer transcript bubbles (assistant, user, assistant) respecting bubble shape tokens.
 */
@Composable
fun HermesShimmerChatBubbles(modifier: Modifier = Modifier) {
    val radii = HermesDesign.dimens.radii
    val spacing = HermesDesign.dimens.spacing
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clearAndSetSemantics {
                    progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
                },
        verticalArrangement = Arrangement.spacedBy(spacing.messageGap),
    ) {
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
            HermesShimmerBox(
                modifier = Modifier.fillMaxWidth(0.76f).height(64.dp),
                shape = radii.botBubbleShape,
            )
        }
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            HermesShimmerBox(
                modifier = Modifier.fillMaxWidth(0.56f).height(44.dp),
                shape = radii.userBubbleShape,
            )
        }
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
            HermesShimmerBox(
                modifier = Modifier.fillMaxWidth(0.68f).height(88.dp),
                shape = radii.botBubbleShape,
            )
        }
    }
}

/**
 * Matte KPI card grid skeleton matching dashboard and analytics metric layouts.
 */
@Composable
fun HermesShimmerKpiGrid(
    rows: Int = 2,
    columns: Int = 2,
    modifier: Modifier = Modifier,
) {
    val scheme = HermesDesign.colors
    val safeRows = rows.coerceAtLeast(1)
    val safeColumns = columns.coerceAtLeast(1)
    val cardShape = RoundedCornerShape(HermesDesign.dimens.radii.card)
    val barShape = RoundedCornerShape(6.dp)
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clearAndSetSemantics {
                    progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
                },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        repeat(safeRows) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                repeat(safeColumns) {
                    Column(
                        modifier =
                            Modifier
                                .weight(1f)
                                .clip(cardShape)
                                .background(scheme.surfaceContainerLow, cardShape)
                                .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        HermesShimmerFill(
                            modifier = Modifier.fillMaxWidth(0.46f).height(10.dp),
                            shape = barShape,
                            baseColor = scheme.surfaceContainer,
                            highlightColor = scheme.surfaceContainerHigh,
                            staticColor = scheme.surfaceContainerHigh,
                        )
                        HermesShimmerFill(
                            modifier = Modifier.fillMaxWidth(0.62f).height(22.dp),
                            shape = RoundedCornerShape(8.dp),
                            baseColor = scheme.surfaceContainer,
                            highlightColor = scheme.surfaceContainerHigh,
                            staticColor = scheme.surfaceContainerHigh,
                        )
                        HermesShimmerFill(
                            modifier = Modifier.fillMaxWidth(0.74f).height(10.dp),
                            shape = barShape,
                            baseColor = scheme.surfaceContainer,
                            highlightColor = scheme.surfaceContainerHigh,
                            staticColor = scheme.surfaceContainerHigh,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HermesShimmerFill(
    modifier: Modifier,
    shape: Shape,
    baseColor: Color,
    highlightColor: Color,
    staticColor: Color,
) {
    if (rememberHermesReducedMotion()) {
        Box(
            modifier = modifier.clip(shape).background(staticColor, shape),
        )
        return
    }
    val transition = rememberInfiniteTransition(label = "hermesShimmer")
    val fraction =
        transition.animateFloat(
            initialValue = HermesMotionTokens.ShimmerMotion.StartFraction,
            targetValue = HermesMotionTokens.ShimmerMotion.EndFraction,
            animationSpec = HermesMotionTokens.ShimmerMotion.infiniteSweepSpec(),
            label = "hermesShimmerSweep",
        )
    Box(
        modifier =
            modifier
                .clip(shape)
                .drawBehind {
                    val width = size.width.coerceAtLeast(1f)
                    val height = size.height.coerceAtLeast(1f)
                    val centerX = width * (0.5f - fraction.value * 0.5f)
                    val halfBand = width * 0.65f
                    drawRect(
                        brush =
                            Brush.linearGradient(
                                colors = listOf(baseColor, highlightColor, baseColor),
                                start = Offset(centerX - halfBand, 0f),
                                end = Offset(centerX + halfBand, height * 0.35f),
                            ),
                    )
                },
    )
}
