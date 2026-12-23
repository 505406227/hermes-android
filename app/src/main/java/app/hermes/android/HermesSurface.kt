package app.hermes.android

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesMotionTokens
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular

/** M3 5-tier tonal surface hierarchy mapped directly to `MaterialTheme.colorScheme`. */
internal enum class HermesSurfaceLevel {
    Lowest,
    Low,
    Standard,
    High,
    Highest,
}

@Composable
internal fun hermesSurfaceColor(level: HermesSurfaceLevel): Color {
    val scheme = MaterialTheme.colorScheme
    return when (level) {
        HermesSurfaceLevel.Lowest -> scheme.surfaceContainerLowest
        HermesSurfaceLevel.Low -> scheme.surfaceContainerLow
        HermesSurfaceLevel.Standard -> scheme.surfaceContainer
        HermesSurfaceLevel.High -> scheme.surfaceContainerHigh
        HermesSurfaceLevel.Highest -> scheme.surfaceContainerHighest
    }
}

/** Expressive tonal surface modifier using clean `surfaceContainer*` layers instead of border noise. */
@Composable
internal fun Modifier.hermesTonalSurface(
    level: HermesSurfaceLevel = HermesSurfaceLevel.Low,
    shape: Shape = MaterialTheme.shapes.medium,
    elevation: Dp = 0.dp,
): Modifier {
    val container = hermesSurfaceColor(level)
    val lifted =
        if (elevation > 0.dp) {
            shadow(
                elevation = elevation,
                shape = shape,
                clip = false,
                ambientColor = LocalPalette.current.shadow.copy(alpha = 0.24f),
                spotColor = LocalPalette.current.shadow.copy(alpha = 0.30f),
            )
        } else {
            Modifier
        }
    return this.then(lifted).clip(shape).background(container, shape)
}

/** 浮起的表面：轻量 M3 色调抬升阴影与柔和边界，供输入框与悬浮卡片使用。 */
internal fun Modifier.hermesFloat(
    p: Palette,
    shape: Shape,
    elevation: Dp = 10.dp,
): Modifier {
    val cappedElevation = elevation.coerceAtMost(3.dp)
    return shadow(
        elevation = cappedElevation,
        shape = shape,
        clip = false,
        ambientColor = p.shadow.copy(alpha = 0.22f),
        spotColor = p.shadow.copy(alpha = 0.28f),
    ).border(0.5.dp, p.line.copy(alpha = 0.45f), shape)
}

/** 需要用户处理的卡片（审批、澄清）：待处理时以强调描边和轻抬升突出，处理后平滑回落为低层色调卡。 */
@Composable
internal fun Modifier.hermesAttention(
    p: Palette,
    active: Boolean,
    shape: Shape = RoundedCornerShape(20.dp),
): Modifier {
    val scheme = MaterialTheme.colorScheme
    val colorSpec = HermesMotionTokens.effectsDefaultSpec<Color>()
    val elevationSpec = HermesMotionTokens.spatialFastSpec<Dp>()
    val borderColor by animateColorAsState(
        targetValue = if (active) p.accent.copy(alpha = 0.55f) else Color.Transparent,
        animationSpec = colorSpec,
        label = "卡片描边",
    )
    val base by animateColorAsState(
        targetValue = if (active) scheme.surfaceContainerHigh else scheme.surfaceContainerLow,
        animationSpec = colorSpec,
        label = "卡片底色",
    )
    val lift by animateDpAsState(
        targetValue = if (active) 2.dp else 0.dp,
        animationSpec = elevationSpec,
        label = "卡片抬升",
    )
    return this
        .then(
            if (lift > 0.dp) {
                Modifier.shadow(
                    elevation = lift,
                    shape = shape,
                    clip = false,
                    ambientColor = p.shadow.copy(alpha = 0.22f),
                    spotColor = p.shadow.copy(alpha = 0.28f),
                )
            } else {
                Modifier
            },
        ).clip(shape)
        .background(base, shape)
        .then(if (borderColor.alpha > 0f) Modifier.border(1.5.dp, borderColor, shape) else Modifier)
}

/** 设置页与分组卡片：M3E 色调层级表面，无多余 1dp 边框噪点。 */
@Composable
internal fun Modifier.hermesCard(p: Palette): Modifier {
    val shape = MaterialTheme.shapes.large
    return this.clip(shape).background(p.surface, shape)
}

/** M3 Expressive grouped segmented-list gap between adjacent items in a section. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal val HermesSegmentedGap: Dp = ListItemDefaults.SegmentedGap

/** Keep custom rows and grouped settings on the same corner scale. */
@Composable
internal fun hermesSegmentedShape(
    index: Int,
    count: Int,
    outerRadius: Dp = HermesDesign.dimens.radii.segmentedOuter,
    innerRadius: Dp = HermesDesign.dimens.radii.segmentedInner,
): RoundedCornerShape =
    HermesDesign.dimens.radii
        .copy(segmentedOuter = outerRadius, segmentedInner = innerRadius)
        .segmentedRowShape(index, count)

@Composable
internal fun userMessageShape(interject: Boolean = false): RoundedCornerShape {
    val shape = HermesDesign.dimens.radii.userBubbleShape
    return if (interject) shape.copy(topEnd = shape.bottomEnd, bottomEnd = shape.topEnd) else shape
}

/** Only the reading surface changes. Selection, approval and reply actions stay in their existing scopes. */
@Composable
internal fun Modifier.assistantReadingSurface(): Modifier {
    if (!LocalHermesAppearance.current.botBubbleEnabled) return this
    val dimens = HermesDesign.dimens
    return clip(dimens.radii.botBubbleShape)
        .background(HermesDesign.colors.surfaceContainer)
        .padding(horizontal = dimens.spacing.bubbleHorizontal, vertical = dimens.spacing.bubbleVertical)
}

/** M3 Expressive `ListItemShapes` for grouped Settings / Sheet lists with press-corner morphing. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun hermesSegmentedListItemShapes(
    index: Int,
    count: Int,
): ListItemShapes = ListItemDefaults.segmentedShapes(index = index, count = count)

/** M3 Expressive `ListItemColors` for grouped Settings / Sheet lists, with destructive tinting. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun hermesSegmentedListItemColors(destructive: Boolean = false): ListItemColors {
    val scheme = MaterialTheme.colorScheme
    return if (destructive) {
        ListItemDefaults.segmentedColors(
            containerColor = scheme.errorContainer.copy(alpha = 0.55f),
            contentColor = scheme.onErrorContainer,
            leadingContentColor = scheme.error,
            trailingContentColor = scheme.onErrorContainer.copy(alpha = 0.75f),
            supportingContentColor = scheme.onErrorContainer.copy(alpha = 0.80f),
        )
    } else {
        ListItemDefaults.segmentedColors(
            containerColor = scheme.surfaceContainerLow,
            contentColor = scheme.onSurface,
            leadingContentColor = scheme.onSurfaceVariant,
            trailingContentColor = scheme.onSurfaceVariant,
            supportingContentColor = scheme.onSurfaceVariant,
        )
    }
}

/** Segmented tonal card modifier for custom rows (e.g., switch or slider rows inside a section). */
@Composable
internal fun Modifier.hermesSegmentedCard(
    index: Int,
    count: Int,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
): Modifier {
    val shape = hermesSegmentedShape(index = index, count = count)
    return this.clip(shape).background(containerColor, shape)
}

/** Semantic & tonal badge color roles resolved from active `ColorScheme` and `LocalHermesSemanticColors`. */
internal enum class HermesBadgeTone {
    Neutral,
    Primary,
    Secondary,
    Tertiary,
    Success,
    Warning,
    Danger,
    Waiting,
}

@Immutable
internal data class HermesToneColors(
    val container: Color,
    val content: Color,
)

@Composable
internal fun hermesToneColors(tone: HermesBadgeTone): HermesToneColors {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    return when (tone) {
        HermesBadgeTone.Neutral -> HermesToneColors(scheme.surfaceContainerHighest, scheme.onSurfaceVariant)
        HermesBadgeTone.Primary -> HermesToneColors(scheme.primaryContainer, scheme.onPrimaryContainer)
        HermesBadgeTone.Secondary -> HermesToneColors(scheme.secondaryContainer, scheme.onSecondaryContainer)
        HermesBadgeTone.Tertiary -> HermesToneColors(scheme.tertiaryContainer, scheme.onTertiaryContainer)
        HermesBadgeTone.Success -> HermesToneColors(semantic.successContainer, semantic.onSuccessContainer)
        HermesBadgeTone.Warning -> HermesToneColors(semantic.warningContainer, semantic.onWarningContainer)
        HermesBadgeTone.Danger -> HermesToneColors(semantic.dangerContainer, semantic.onDangerContainer)
        HermesBadgeTone.Waiting -> HermesToneColors(semantic.waitingContainer, semantic.onWaitingContainer)
    }
}

/** Compact M3 Expressive tonal status pill with optional tabular numerals. */
@Composable
internal fun HermesTonalBadge(
    text: String,
    modifier: Modifier = Modifier,
    tone: HermesBadgeTone = HermesBadgeTone.Neutral,
    tabular: Boolean = true,
) {
    val colors = hermesToneColors(tone)
    val baseStyle = MaterialTheme.typography.labelSmall
    val style = if (tabular) baseStyle.tabular() else baseStyle
    Box(
        modifier =
            modifier
                .clip(CircleShape)
                .background(colors.container, CircleShape)
                .padding(horizontal = 8.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = text, color = colors.content, style = style, maxLines = 1)
    }
}

/** Numeric counter badge for Inbox, Unread Results, Listening Queue, and Scheduled Tasks. */
@Composable
internal fun HermesCountBadge(
    count: Int,
    modifier: Modifier = Modifier,
    urgent: Boolean = false,
    maxDisplay: Int = 99,
) {
    if (count <= 0) return
    val scheme = MaterialTheme.colorScheme
    val container = if (urgent) scheme.error else scheme.primary
    val content = if (urgent) scheme.onError else scheme.onPrimary
    val label = if (count > maxDisplay) "$maxDisplay+" else count.toString()
    Box(
        modifier =
            modifier
                .defaultMinSize(minWidth = 22.dp, minHeight = 20.dp)
                .clip(CircleShape)
                .background(container, CircleShape)
                .padding(horizontal = 6.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = content,
            style = MaterialTheme.typography.labelSmall.tabular(),
            maxLines = 1,
        )
    }
}

/** 开关配色：严格基于当前主题的 primary/onPrimary 与 surfaceContainerHighest，兼容动态取色与深浅模式。 */
@Composable
internal fun hermesSwitchColors(p: Palette): SwitchColors {
    val scheme = MaterialTheme.colorScheme
    return SwitchDefaults.colors(
        checkedThumbColor = p.accentInk,
        checkedTrackColor = p.accent,
        checkedBorderColor = p.accent,
        uncheckedThumbColor = scheme.outline,
        uncheckedTrackColor = scheme.surfaceContainerHighest,
        uncheckedBorderColor = scheme.outline,
        disabledCheckedThumbColor = p.accentInk.copy(alpha = 0.7f),
        disabledCheckedTrackColor = p.accent.copy(alpha = 0.38f),
        disabledUncheckedThumbColor = scheme.onSurface.copy(alpha = 0.38f),
        disabledUncheckedTrackColor = scheme.surfaceContainerHighest.copy(alpha = 0.5f),
        disabledUncheckedBorderColor = scheme.outline.copy(alpha = 0.38f),
    )
}

/** 强调色画刷：克制的单色调微光泽，既贴合 M3 Expressive 又保持像素颜色辨识度。 */
internal fun accentBrush(p: Palette): Brush = Brush.linearGradient(listOf(lerp(p.accent, p.accentInk, 0.06f), p.accent))

/** 顶栏底边：轻量化发丝分隔线，去掉旧版 10dp 伪阴影。 */
@Composable
internal fun HermesEdgeShadow(p: Palette) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(0.5.dp)
            .background(p.line.copy(alpha = 0.45f)),
    )
}
