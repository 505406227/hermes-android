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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.zIndex
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun ProfileSettingsLayout(
    title: String,
    onBack: () -> Unit,
    backEnabled: Boolean = true,
    action: @Composable () -> Unit = {},
    bottom: (@Composable () -> Unit)? = null,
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
        val home = bottom != null
        val reading = if (home) rememberReadingLayer() else null
        CompositionLocalProvider(LocalReadingLayer provides reading) {
            if (bottom == null) HermesPageTopBar(title, onBack, backEnabled, action)
            else Box(Modifier.zIndex(1f).fillMaxWidth().foldedHeader(behindStatusBar = true)) { HomeTitle(title) }
            RefreshableContent(
                refreshing, onRefresh,
                Modifier.fillMaxWidth().weight(1f).readingWallpaper(WallArea.Settings),
            ) {
                val viewport = if (home) Modifier.underNavigation().fadeReadingEdges().recordReadingLayer(reading) else Modifier
                Column(
                    Modifier.fillMaxSize().then(viewport).verticalScroll(scrollState)
                        .padding(
                            start = 16.dp, end = 16.dp,
                            top = if (home) FeedTopOverlap + 10.dp else 10.dp,
                            bottom = if (home) FeedBottomOverlap + 10.dp else 10.dp,
                        ),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    content = content,
                )
            }
            bottom?.invoke()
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
        modifier = modifier.padding(start = 8.dp, top = 4.dp, bottom = 2.dp),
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
        Modifier.fillMaxWidth().hermesSegmentedCard(index = 0, count = 1).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
        content = content,
    )
}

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

@Composable
internal fun SettingsNoticeCard(
    text: String,
    modifier: Modifier = Modifier,
    tone: HermesBadgeTone = HermesBadgeTone.Neutral,
    @DrawableRes iconRes: Int? = R.drawable.ic_info,
) {
    val colors = hermesToneColors(tone)
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.medium)
                .background(colors.container)
                .padding(horizontal = 14.dp, vertical = 12.dp),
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
    index: Int = 0,
    count: Int = 1,
    value: String = "",
    status: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    ProfileSettingsRow(
        title = title,
        iconRes = icon,
        index = index,
        count = count,
        trailing = {
            status?.invoke()
            if (value.isNotBlank()) {
                Text(
                    value, Modifier.widthIn(max = 108.dp), color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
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
        Modifier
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
                    modifier = Modifier.size(22.dp),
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
                color = titleColor,
                style = MaterialTheme.typography.titleMedium,
            )
            if (value.isNotEmpty()) {
                Text(
                    text = value,
                    color = valueColor,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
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
