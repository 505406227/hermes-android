package app.hermes.android

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class HermesButtonStyle {
    Primary,
    Tonal,
    Danger,
    Text,
}

@Composable
private fun rememberPressMotion(
    pressed: Boolean,
    enabled: Boolean,
    pressedScale: Float = 0.96f,
): Pair<Float, Float> {
    val reducedMotion = rememberReducedMotion()
    val spec = if (reducedMotion) snap<Float>() else tween<Float>(durationMillis = 120)
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) pressedScale else 1f,
        animationSpec = spec,
        label = "hermesPressScale",
    )
    val alpha by animateFloatAsState(
        targetValue =
            when {
                !enabled -> 0.38f
                pressed -> 0.82f
                else -> 1f
            },
        animationSpec = spec,
        label = "hermesPressAlpha",
    )
    return scale to alpha
}

@Composable
internal fun HermesButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: HermesButtonStyle = HermesButtonStyle.Primary,
    enabled: Boolean = true,
    destructive: Boolean = false,
    leadingIcon: AppIconName? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val (scale, alpha) = rememberPressMotion(pressed = pressed, enabled = enabled)
    val reducedMotion = rememberReducedMotion()
    val colorSpec = if (reducedMotion) snap<Color>() else tween<Color>(durationMillis = 120)

    val containerTarget =
        when (style) {
            HermesButtonStyle.Primary -> scheme.primary
            HermesButtonStyle.Tonal -> scheme.surfaceContainerHigh
            HermesButtonStyle.Danger -> semantic.dangerContainer
            HermesButtonStyle.Text -> if (pressed && enabled) scheme.surfaceContainerHigh else Color.Transparent
        }
    val containerColor by animateColorAsState(
        targetValue = containerTarget,
        animationSpec = colorSpec,
        label = "hermesButtonContainer",
    )
    val contentColor =
        when (style) {
            HermesButtonStyle.Primary -> scheme.onPrimary
            HermesButtonStyle.Tonal -> scheme.onSurface
            HermesButtonStyle.Danger -> ensureMinimumContrast(semantic.danger, semantic.dangerContainer, 4.5)
            HermesButtonStyle.Text -> if (destructive) semantic.danger else scheme.primary
        }

    val horizontalPadding = if (style == HermesButtonStyle.Text) 10.dp else 18.dp
    val heightModifier =
        if (style == HermesButtonStyle.Text) {
            Modifier.heightIn(min = 32.dp)
        } else {
            Modifier.height(40.dp)
        }

    Row(
        modifier =
            modifier
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    this.alpha = alpha
                }.then(heightModifier)
                .clip(CircleShape)
                .background(containerColor, CircleShape)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                ).padding(horizontal = horizontalPadding, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(if (style == HermesButtonStyle.Text) 4.dp else 6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingIcon != null) {
            AppIcon(
                name = leadingIcon,
                size = 17.dp,
                tint = contentColor,
            )
        }
        Text(
            text = text,
            color = contentColor,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun HermesIconButton(
    icon: AppIconName,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    selected: Boolean = false,
    tint: Color = Color.Unspecified,
    enabled: Boolean = true,
    badgeDot: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val actionAccent = LocalActionAccent.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val (scale, alpha) = rememberPressMotion(pressed = pressed, enabled = enabled)
    val reducedMotion = rememberReducedMotion()
    val colorSpec = if (reducedMotion) snap<Color>() else tween<Color>(durationMillis = 120)

    val touchSize = if (compact) 32.dp else 40.dp
    val iconSize = if (compact) 17.dp else 20.dp
    val bgTarget =
        when {
            selected -> scheme.primaryContainer
            pressed && enabled -> scheme.surfaceContainerHigh
            else -> Color.Transparent
        }
    val bgColor by animateColorAsState(
        targetValue = bgTarget,
        animationSpec = colorSpec,
        label = "hermesIconButtonBg",
    )
    val resolvedTint =
        when {
            tint != Color.Unspecified -> tint
            selected -> scheme.onPrimaryContainer
            compact -> scheme.onSurfaceVariant
            else -> scheme.onSurface
        }

    Box(
        modifier =
            modifier
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    this.alpha = alpha
                }.size(touchSize)
                .clip(CircleShape)
                .background(bgColor, CircleShape)
                .semantics {
                    this.contentDescription = contentDescription
                    this.role = Role.Button
                    if (selected) this.selected = true
                }.clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(
            name = icon,
            size = iconSize,
            tint = resolvedTint,
        )
        if (badgeDot) {
            Box(
                modifier =
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = if (compact) 4.dp else 7.dp, end = if (compact) 4.dp else 7.dp)
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(actionAccent, CircleShape),
            )
        }
    }
}

@Composable
internal fun HermesSendFab(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentDescription: String = "发送",
) {
    val scheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val (scale, alpha) = rememberPressMotion(pressed = pressed, enabled = enabled)

    Box(
        modifier =
            modifier
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    this.alpha = alpha
                }.size(40.dp)
                .clip(CircleShape)
                .background(scheme.primary, CircleShape)
                .semantics {
                    this.contentDescription = contentDescription
                    this.role = Role.Button
                }.clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(
            name = AppIconName.Send,
            size = 20.dp,
            tint = scheme.onPrimary,
        )
    }
}

@Composable
internal fun HermesFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    count: Int? = null,
    leadingContent: (@Composable () -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val (scale, alpha) = rememberPressMotion(pressed = pressed, enabled = enabled)
    val reducedMotion = rememberReducedMotion()
    val colorSpec = if (reducedMotion) snap<Color>() else tween<Color>(durationMillis = 120)

    val bgColor by animateColorAsState(
        targetValue = if (selected) scheme.primaryContainer else Color.Transparent,
        animationSpec = colorSpec,
        label = "hermesChipBg",
    )
    val borderColor by animateColorAsState(
        targetValue = if (selected) Color.Transparent else scheme.outlineVariant,
        animationSpec = colorSpec,
        label = "hermesChipBorder",
    )
    val textColor = if (selected) scheme.onPrimaryContainer else scheme.onSurfaceVariant

    Row(
        modifier =
            modifier
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    this.alpha = alpha
                }.height(32.dp)
                .clip(CircleShape)
                .background(bgColor, CircleShape)
                .border(width = 1.dp, color = borderColor, shape = CircleShape)
                .selectable(
                    selected = selected,
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    role = Role.Tab,
                    onClick = onClick,
                ).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingContent != null) {
            leadingContent()
        }
        Text(
            text = label,
            color = textColor,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (count != null) {
            Text(
                text = count.toString(),
                color = textColor.copy(alpha = 0.8f),
                style = MaterialTheme.typography.labelSmall.tabular(),
                maxLines = 1,
            )
        }
    }
}

@Composable
internal fun HermesSegmentedControl(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    large: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val colorSpec = if (reducedMotion) snap<Color>() else tween<Color>(durationMillis = 140)

    Row(
        modifier =
            modifier
                .height(if (large) 54.dp else 36.dp)
                .clip(CircleShape)
                .background(if (large) scheme.surfaceContainerHigh else scheme.surfaceContainer, CircleShape)
                .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEachIndexed { index, label ->
            val isSelected = index == selectedIndex
            val interactionSource = remember { MutableInteractionSource() }
            val pressed by interactionSource.collectIsPressedAsState()
            val (scale, alpha) = rememberPressMotion(pressed = pressed, enabled = enabled)
            val pillBg by animateColorAsState(
                targetValue = if (isSelected) (if (large) scheme.surface else scheme.surfaceContainerHighest) else Color.Transparent,
                animationSpec = colorSpec,
                label = "hermesSegmentBg",
            )
            Box(
                modifier =
                    Modifier
                        .weight(1f)
                        .height(if (large) 48.dp else 30.dp)
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            this.alpha = alpha
                        }.clip(CircleShape)
                        .background(pillBg, CircleShape)
                        .selectable(
                            selected = isSelected,
                            interactionSource = interactionSource,
                            indication = null,
                            enabled = enabled,
                            role = Role.Tab,
                            onClick = { if (!isSelected) onSelect(index) },
                        ).padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    color = if (isSelected) scheme.onSurface else scheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun HermesListRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: AppIconName? = null,
    leadingContent: (@Composable () -> Unit)? = null,
    trailingContent: (@Composable () -> Unit)? = null,
    selected: Boolean = false,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val (scale, alpha) = rememberPressMotion(pressed = pressed, enabled = enabled, pressedScale = 0.985f)
    val reducedMotion = rememberReducedMotion()
    val colorSpec = if (reducedMotion) snap<Color>() else tween<Color>(durationMillis = 120)
    val rowShape = RoundedCornerShape(16.dp)

    val bgColor by animateColorAsState(
        targetValue =
            when {
                selected -> scheme.primaryContainer
                pressed && enabled && onClick != null -> scheme.surfaceContainerHigh
                else -> Color.Transparent
            },
        animationSpec = colorSpec,
        label = "hermesListRowBg",
    )
    val titleColor = if (selected) scheme.onPrimaryContainer else scheme.onSurface
    val subtitleColor =
        if (selected) {
            scheme.onPrimaryContainer.copy(alpha = 0.78f)
        } else {
            scheme.onSurfaceVariant
        }

    val clickModifier =
        if (onClick != null) {
            Modifier.clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
        } else {
            Modifier
        }

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    this.alpha = if (onClick != null) alpha else 1f
                }.heightIn(min = 48.dp)
                .clip(rowShape)
                .background(bgColor, rowShape)
                .then(clickModifier)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when {
            leadingContent != null -> {
                leadingContent()
                Spacer(Modifier.width(10.dp))
            }
            icon != null -> {
                AppIcon(
                    name = icon,
                    size = 20.dp,
                    tint = if (selected) scheme.onPrimaryContainer else LocalContentColor.current,
                )
                Spacer(Modifier.width(10.dp))
            }
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                color = titleColor,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    color = subtitleColor,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailingContent != null) {
            Spacer(Modifier.width(8.dp))
            trailingContent()
        }
    }
}

@Composable
internal fun HermesBottomSheetHandle(modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(top = 8.dp, bottom = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier =
                Modifier
                    .size(width = 36.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(scheme.onSurface.copy(alpha = 0.30f), CircleShape),
        )
    }
}

@Composable
internal fun EmptyStateArt(
    modifier: Modifier = Modifier,
    size: Dp = 148.dp,
    contentDescription: String? = null,
) {
    val semanticsModifier =
        if (contentDescription != null) {
            Modifier.semantics {
                this.contentDescription = contentDescription
                this.role = Role.Image
            }
        } else {
            Modifier
        }
    PaperPlaneArt(modifier.size(size).then(semanticsModifier))
}
