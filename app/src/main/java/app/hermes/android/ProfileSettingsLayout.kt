package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesWallpaperArea

@Composable
internal fun ProfileSettingsLayout(
    title: String,
    onBack: () -> Unit,
    backEnabled: Boolean = true,
    action: @Composable () -> Unit = {},
    scrollState: ScrollState = rememberScrollState(),
    refreshing: Boolean = false,
    onRefresh: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    BackHandler(enabled = LocalPaneBackEnabled.current) { if (backEnabled) onBack() }
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .imePadding(),
    ) {
        HermesPageTopBar(title, onBack, backEnabled, action)
        RefreshableContent(
            refreshing,
            onRefresh,
            Modifier.fillMaxWidth().weight(1f).readingWallpaper(HermesWallpaperArea.Settings),
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                content = content,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SettingsSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = title,
        modifier = modifier.padding(start = 8.dp, top = 8.dp, bottom = 2.dp),
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.labelLargeEmphasized,
    )
}

@Composable
internal fun SettingsSegmentedGroup(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
        content = content,
    )
}

@Composable
internal fun SettingsControlSection(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    SettingsSectionHeader(title)
    Column(
        Modifier.fillMaxWidth().hermesSegmentedCard(index = 0, count = 1).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        content = content,
    )
}

/** Standardized matte confirmation dialog for Settings actions (28dp radius, clear danger CTA, concise impact). */
@Composable
internal fun SettingsConfirmDialog(
    title: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    impact: String? = null,
    cancelLabel: String = "取消",
    destructive: Boolean = false,
    confirmEnabled: Boolean = true,
    body: (@Composable () -> Unit)? = null,
    properties: DialogProperties = DialogProperties(),
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val stackVertically = LocalDensity.current.fontScale >= 1.5f
    val confirmAction: () -> Unit = {
        if (destructive) {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        }
        onConfirm()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = properties,
        containerColor = scheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
            )
        },
        text =
            if (body != null || !impact.isNullOrBlank()) {
                {
                    if (body != null) {
                        body()
                    } else {
                        Text(
                            text = impact.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.verticalScroll(rememberScrollState()),
                        )
                    }
                }
            } else {
                null
            },
        confirmButton = {
            if (stackVertically) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesButton(
                        text = confirmLabel,
                        onClick = confirmAction,
                        style = if (destructive) HermesButtonStyle.Danger else HermesButtonStyle.Primary,
                        enabled = confirmEnabled,
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = Int.MAX_VALUE,
                        centerWrappedLabel = true,
                    )
                    HermesButton(
                        text = cancelLabel,
                        onClick = onDismiss,
                        style = HermesButtonStyle.Tonal,
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = Int.MAX_VALUE,
                        centerWrappedLabel = true,
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesButton(
                        text = cancelLabel,
                        onClick = onDismiss,
                        style = HermesButtonStyle.Tonal,
                        modifier = Modifier.weight(1f),
                    )
                    HermesButton(
                        text = confirmLabel,
                        onClick = confirmAction,
                        style = if (destructive) HermesButtonStyle.Danger else HermesButtonStyle.Primary,
                        enabled = confirmEnabled,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        },
    )
}

/** Shared matte confirmation dialog alias for non-Settings screens. */
@Composable
internal fun HermesConfirmDialog(
    title: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    impact: String? = null,
    cancelLabel: String = "取消",
    destructive: Boolean = false,
    confirmEnabled: Boolean = true,
    body: (@Composable () -> Unit)? = null,
    properties: DialogProperties = DialogProperties(),
) = SettingsConfirmDialog(
    title = title,
    confirmLabel = confirmLabel,
    onConfirm = onConfirm,
    onDismiss = onDismiss,
    impact = impact,
    cancelLabel = cancelLabel,
    destructive = destructive,
    confirmEnabled = confirmEnabled,
    body = body,
    properties = properties,
)

@Composable
internal fun <T> SettingsChoiceLine(
    items: List<T>,
    current: T,
    title: (T) -> String,
    enabled: Boolean = true,
    select: (T) -> Unit,
) {
    HermesSegmentedControl(
        options = items.map(title),
        selectedIndex = items.indexOf(current),
        enabled = enabled,
        onSelect = { select(items[it]) },
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Used only while a section has no content yet, or a user action is pending. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SettingsProgress(modifier: Modifier = Modifier.fillMaxWidth()) {
    Box(
        modifier.heightIn(min = 32.dp).clearAndSetSemantics {
            progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
        },
        contentAlignment = Alignment.Center,
    ) {
        if (rememberReducedMotion()) {
            Icon(painterResource(R.drawable.ic_schedule), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            LoadingIndicator(modifier = Modifier.size(22.dp))
        }
    }
}

@DrawableRes
internal fun defaultSettingsNoticeIcon(tone: HermesBadgeTone): Int =
    when (tone) {
        HermesBadgeTone.Danger,
        HermesBadgeTone.Warning,
        -> R.drawable.ic_shield
        HermesBadgeTone.Success -> R.drawable.ic_check
        HermesBadgeTone.Neutral,
        HermesBadgeTone.Primary,
        HermesBadgeTone.Secondary,
        HermesBadgeTone.Tertiary,
        HermesBadgeTone.Waiting,
        -> R.drawable.ic_info
    }

@Composable
internal fun SettingsNoticeCard(
    text: String,
    modifier: Modifier = Modifier,
    tone: HermesBadgeTone = HermesBadgeTone.Neutral,
    @DrawableRes iconRes: Int? = defaultSettingsNoticeIcon(tone),
) {
    val colors = hermesToneColors(tone)
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(shape)
                .background(colors.container, shape)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (iconRes != null) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = colors.content,
            )
        }
        Text(
            text = text,
            color = colors.content,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/** Top-level destinations always come with the same leading slot, label and disclosure area. */
@Composable
internal fun SettingsHomeRow(
    title: String,
    @DrawableRes icon: Int,
    modifier: Modifier = Modifier,
    index: Int = 0,
    count: Int = 1,
    value: String = "",
    valueLtr: Boolean = false,
    status: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val largeFont = LocalDensity.current.fontScale >= 1.3f
    val valueStyle =
        if (valueLtr) {
            MaterialTheme.typography.bodyMedium.copy(
                textDirection = TextDirection.Ltr,
            )
        } else {
            MaterialTheme.typography.bodyMedium
        }
    ProfileSettingsRow(
        title = title,
        iconRes = icon,
        index = index,
        count = count,
        modifier = modifier,
        supportingContent =
            if (largeFont && value.isNotBlank()) {
                {
                    if (valueLtr) {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                            Text(
                                value,
                                Modifier.width(IntrinsicSize.Max),
                                color = scheme.onSurfaceVariant,
                                style = valueStyle,
                            )
                        }
                    } else {
                        Text(
                            value,
                            Modifier.fillMaxWidth(),
                            color = scheme.onSurfaceVariant,
                            style = valueStyle,
                        )
                    }
                }
            } else {
                null
            },
        trailing =
            if (status != null || (!largeFont && value.isNotBlank())) {
                {
                    status?.invoke()
                    if (!largeFont && value.isNotBlank()) {
                        Text(
                            value,
                            Modifier.widthIn(max = 108.dp),
                            color = scheme.onSurfaceVariant,
                            style = valueStyle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            } else {
                null
            },
        onClick = onClick,
    )
}

@Composable
internal fun ProfileSettingsRow(
    title: String,
    value: String = "",
    enabled: Boolean = true,
    @DrawableRes iconRes: Int? = null,
    index: Int = 0,
    count: Int = 1,
    destructive: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    showChevron: Boolean = true,
    modifier: Modifier = Modifier,
    supportingContent: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val containerColor =
        if (destructive) {
            scheme.errorContainer.copy(alpha = 0.55f)
        } else {
            scheme.surfaceContainerLow
        }
    val titleColor =
        when {
            destructive -> scheme.onErrorContainer
            enabled -> scheme.onSurface
            else -> scheme.onSurfaceVariant
        }
    val valueColor =
        if (destructive) {
            scheme.onErrorContainer.copy(alpha = 0.80f)
        } else {
            scheme.onSurfaceVariant
        }
    val iconTint =
        when {
            destructive -> scheme.error
            enabled -> scheme.primary
            else -> scheme.onSurfaceVariant
        }
    val clickModifier =
        if (onClick != null) {
            Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        } else {
            Modifier
        }
    Row(
        modifier
            .fillMaxWidth()
            .hermesSegmentedCard(index = index, count = count, containerColor = containerColor)
            .heightIn(min = 58.dp)
            .then(clickModifier)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (iconRes != null) {
            Box(
                modifier = Modifier.size(28.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = null,
                    modifier = Modifier.size(21.dp),
                    tint = iconTint,
                )
            }
        }
        Column(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                modifier = Modifier.fillMaxWidth(),
                color = titleColor,
                style = MaterialTheme.typography.titleMedium,
            )
            if (value.isNotEmpty()) {
                Text(
                    text = value,
                    modifier = Modifier.fillMaxWidth(),
                    color = valueColor,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // Names and descriptions share the title's width. Independent actions keep their trailing slot.
            supportingContent?.invoke()
        }
        trailing?.invoke()
        if (showChevron && onClick != null) {
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = if (destructive) scheme.onErrorContainer.copy(alpha = 0.75f) else scheme.onSurfaceVariant,
            )
        }
    }
}
