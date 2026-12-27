package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesSegmentedControl

/**
 * Chat tools opened from the conversation overflow menu.
 *
 * Replaces the legacy flat text-only dropdown with:
 * - Connected M3E toggle button group for the 3 [TranscriptDisplayMode] options
 * - 2-column iconized tonal action grid for [ConversationActionSection.Tools]
 * - Segmented grouped list items for Collaboration, Voice/Schedule, and Group Management
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SessionToolsSheet(
    title: String,
    settings: TranscriptDisplaySettings,
    actions: List<ConversationAction>,
    onDismiss: () -> Unit,
    parameterState: SessionParameterState? = null,
    onOpenModelParameters: (() -> Unit)? = null,
    contextSummary: SessionContextSummary? = null,
    onOpenContextUsage: (() -> Unit)? = null,
    contextActions: @Composable () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = scheme.surfaceContainer,
        contentColor = scheme.onSurface,
        dragHandle = { BottomSheetDefaults.DragHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = if (title.isBlank()) hermesString(AppStringKey.CHAT_NEW) else title,
                    style = typography.titleLargeEmphasized,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            contextActions()
            DisplayModeSection(settings)

            if (parameterState != null && parameterState.visible && onOpenModelParameters != null) {
                val locale = LocalHermesLocale.current
                val modelLabel =
                    if (parameterState.model.isBlank()) {
                        hermesString(AppStringKey.TOOLS_NO_MODEL)
                    } else {
                        locale.isolateTitle(shortModelDisplayName(parameterState.model))
                    }
                val subtitle =
                    buildList {
                        add(modelLabel)
                        if (parameterState.canSwitchReasoning) {
                            add(hermesString(AppStringKey.TOOLS_REASONING, reasoningEffortLabel(parameterState.reasoningEffort, locale)))
                        }
                        if (parameterState.canToggleFast && parameterState.serviceTier.equals("fast", ignoreCase = true)) {
                            add(hermesString(AppStringKey.TOOLS_FAST))
                        }
                    }.joinToString(" · ")
                SegmentedListItem(
                    onClick = {
                        onDismiss()
                        onOpenModelParameters()
                    },
                    shapes = hermesSegmentedListItemShapes(index = 0, count = 1),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    colors =
                        ListItemDefaults.segmentedColors(
                            containerColor = scheme.surfaceContainerHigh,
                            contentColor = scheme.onSurface,
                            leadingContentColor = scheme.onSecondaryContainer,
                            trailingContentColor = scheme.onSurfaceVariant,
                            supportingContentColor = scheme.onSurfaceVariant,
                        ),
                    leadingContent = {
                        Box(
                            modifier =
                                Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(scheme.secondaryContainer, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_robot),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = scheme.onSecondaryContainer,
                            )
                        }
                    },
                    supportingContent = {
                        Text(
                            text = subtitle,
                            style = typography.bodySmall,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    trailingContent = {
                        Icon(
                            painter = painterResource(R.drawable.ic_chevron_right),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                ) {
                    Text(
                        text = hermesString(AppStringKey.TOOLS_PARAMS),
                        style = typography.titleSmallEmphasized,
                    )
                }
            }

            val baseToolActions = actions.filter { it.section == ConversationActionSection.Tools }
            val toolActions =
                if (contextSummary != null && onOpenContextUsage != null) {
                    baseToolActions +
                        ConversationAction(
                            id = ConversationActionId.ContextUsage,
                            subtitle = contextSummary.toolsUsageLabel(LocalHermesLocale.current),
                            onClick = onOpenContextUsage,
                        )
                } else {
                    baseToolActions
                }
            if (toolActions.isNotEmpty()) {
                ToolActionGridSection(
                    title = hermesString(ConversationActionSection.Tools.titleKey),
                    actions = toolActions,
                    onDismiss = onDismiss,
                )
            }

            val listSections =
                listOf(
                    ConversationActionSection.Collaboration,
                    ConversationActionSection.GroupManage,
                )
            for (section in listSections) {
                val sectionActions = actions.filter { it.section == section }
                if (sectionActions.isNotEmpty()) {
                    SegmentedActionSection(
                        title = hermesString(section.titleKey),
                        actions = sectionActions,
                        onDismiss = onDismiss,
                    )
                }
            }
        }
    }
}

@Composable
private fun DisplayModeSection(settings: TranscriptDisplaySettings) {
    val modes = TranscriptDisplayMode.entries
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SheetSectionLabel(hermesString(AppStringKey.TOOLS_MESSAGES))
        val labels = modes.map { hermesString(it.labelKey) }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val density = LocalDensity.current
            val measure = rememberTextMeasurer()
            val type = MaterialTheme.typography.titleSmall
            val edge = HermesDesign.dimens.spacing.xs
            val slotWidth =
                with(density) {
                    val gaps = (modes.size - 1) * 3.dp.roundToPx()
                    (constraints.maxWidth - 2 * edge.roundToPx() - gaps) / modes.size - 2 * 8.dp.roundToPx()
                }
            if (labels.all { measure.measure(it, style = type, softWrap = false).size.width <= slotWidth }) {
                HermesSegmentedControl(
                    options = labels,
                    selectedIndex = modes.indexOf(settings.choice.mode),
                    onSelect = { settings.select(modes[it]) },
                    modifier = Modifier.fillMaxWidth(),
                    large = true,
                )
            } else {
                Column(Modifier.fillMaxWidth().selectableGroup()) {
                    modes.forEachIndexed { index, mode ->
                        val selected = settings.choice.mode == mode
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .selectable(selected = selected, role = Role.RadioButton) {
                                        if (!selected) settings.select(mode)
                                    }.padding(vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = selected, onClick = null)
                            Text(labels[index], style = type)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ToolActionGridSection(
    title: String,
    actions: List<ConversationAction>,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SheetSectionLabel(title)
        actions.chunked(2).forEach { pair ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                pair.forEach { action ->
                    Surface(
                        onClick = {
                            onDismiss()
                            action.onClick()
                        },
                        modifier = Modifier.weight(1f).heightIn(min = 82.dp),
                        shape = MaterialTheme.shapes.medium,
                        color = scheme.surfaceContainerHigh,
                        contentColor = scheme.onSurface,
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier =
                                        Modifier
                                            .size(34.dp)
                                            .clip(CircleShape)
                                            .background(scheme.secondaryContainer, CircleShape),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        painter = painterResource(action.iconRes),
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                        tint = scheme.onSecondaryContainer,
                                    )
                                }
                                Spacer(Modifier.weight(1f))
                                if (action.badgeCount > 0) {
                                    HermesCountBadge(count = action.badgeCount)
                                }
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = hermesString(action.id.labelKey),
                                    style = typography.titleSmallEmphasized,
                                    color = scheme.onSurface,
                                )
                                action.localizedSubtitle()?.let { subtitle ->
                                    Text(
                                        text = subtitle,
                                        style = typography.labelSmall,
                                        color = scheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
                if (pair.size == 1 && actions.size > 1) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SegmentedActionSection(
    title: String,
    actions: List<ConversationAction>,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SheetSectionLabel(title)
        Column(verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap)) {
            actions.forEachIndexed { index, action ->
                val colors =
                    if (action.destructive) {
                        hermesSegmentedListItemColors(destructive = true)
                    } else {
                        ListItemDefaults.segmentedColors(
                            containerColor = scheme.surfaceContainerHigh,
                            contentColor = scheme.onSurface,
                            leadingContentColor = scheme.onSecondaryContainer,
                            trailingContentColor = scheme.onSurfaceVariant,
                            supportingContentColor = scheme.onSurfaceVariant,
                        )
                    }
                SegmentedListItem(
                    onClick = {
                        onDismiss()
                        action.onClick()
                    },
                    shapes = hermesSegmentedListItemShapes(index = index, count = actions.size),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    colors = colors,
                    leadingContent = {
                        Box(
                            modifier =
                                Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (action.destructive) {
                                            scheme.error.copy(alpha = 0.14f)
                                        } else {
                                            scheme.secondaryContainer
                                        },
                                        CircleShape,
                                    ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painter = painterResource(action.iconRes),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = if (action.destructive) scheme.error else scheme.onSecondaryContainer,
                            )
                        }
                    },
                    supportingContent =
                        action.localizedSubtitle()?.let { subtitle ->
                            {
                                Text(
                                    text = subtitle,
                                    style = typography.bodySmall,
                                )
                            }
                        },
                    trailingContent = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (action.badgeCount > 0) {
                                HermesCountBadge(count = action.badgeCount)
                            }
                            Icon(
                                painter = painterResource(R.drawable.ic_chevron_right),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    },
                ) {
                    Text(
                        text = hermesString(action.id.labelKey),
                        style = typography.titleSmallEmphasized,
                    )
                }
            }
        }
    }
}

@Composable
private fun SheetSectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun ConversationAction.localizedSubtitle(): String? =
    id.subtitleKey?.let { hermesString(it) } ?: subtitle?.takeIf(String::isNotBlank)

internal fun SessionContextSummary.toolsUsageLabel(locale: HermesLocale): String {
    fun isolate(value: String): String = if (locale.isRtl) "\u2066$value\u2069" else value

    if (!usageKnown || usedTokens < 0) {
        val unknown = AppStrings.resolve(locale, AppStringKey.TOOLS_USAGE_UNKNOWN)
        if (maxTokens <= 0) return unknown
        val capacity = AppStrings.resolve(locale, AppStringKey.TOOLS_CAPACITY, isolate(formatTokenCount(maxTokens)))
        return "$unknown · $capacity"
    }
    val percent = usagePercent
    if (percent == null) {
        val usedKey = if (estimated) AppStringKey.TOOLS_ESTIMATED else AppStringKey.TOOLS_USED
        return AppStrings.resolve(locale, usedKey, isolate(formatTokenCount(usedTokens)))
    }
    val key = if (estimated) AppStringKey.TOOLS_USAGE_ESTIMATE else AppStringKey.TOOLS_USAGE
    val ratio = isolate("${formatTokenCount(usedTokens)} / ${formatTokenCount(maxTokens)}")
    return AppStrings.resolve(locale, key, isolate("$percent%"), ratio)
}
