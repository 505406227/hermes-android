package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesSegmentedControl

/**
 * M3 Expressive Session Hub bottom sheet launched from the TopBar title pill.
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
                    text = title.ifBlank { "新会话" },
                    style = typography.titleLargeEmphasized,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            contextActions()
            DisplayModeSection(settings)

            if (parameterState != null && parameterState.visible && onOpenModelParameters != null) {
                val modelLabel = shortModelDisplayName(parameterState.model)
                val subtitle =
                    buildString {
                        append(modelLabel)
                        if (parameterState.canSwitchReasoning) {
                            append(" · 推理 ")
                            append(reasoningEffortLabel(parameterState.reasoningEffort))
                        }
                        if (parameterState.canToggleFast && parameterState.serviceTier.equals("fast", ignoreCase = true)) {
                            append(" · 极速")
                        }
                    }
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
                            maxLines = 1,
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
                        text = "模型与推理参数",
                        style = typography.titleSmallEmphasized,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            val baseToolActions = actions.filter { it.section == ConversationActionSection.Tools }
            val toolActions =
                if (contextSummary != null && onOpenContextUsage != null) {
                    baseToolActions +
                        ConversationAction(
                            id = ConversationActionId.Search,
                            label = "上下文用量",
                            subtitle =
                                "已用 ${contextSummary.percent.coerceIn(0, 100)}% · " +
                                    "${formatTokenCount(contextSummary.usedTokens)} / ${formatTokenCount(contextSummary.maxTokens)}",
                            iconRes = R.drawable.ic_info,
                            section = ConversationActionSection.Tools,
                            onClick = onOpenContextUsage,
                        )
                } else {
                    baseToolActions
                }
            if (toolActions.isNotEmpty()) {
                ToolActionGridSection(
                    title = ConversationActionSection.Tools.title,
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
                        title = section.title,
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
        SheetSectionLabel("消息展示")
        HermesSegmentedControl(
            options = modes.map { it.label },
            selectedIndex = modes.indexOf(settings.choice.mode),
            onSelect = { settings.select(modes[it]) },
            modifier = Modifier.fillMaxWidth(),
            large = true,
        )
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
                                    text = action.label,
                                    style = typography.titleSmallEmphasized,
                                    color = scheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                action.subtitle?.takeIf(String::isNotBlank)?.let { subtitle ->
                                    Text(
                                        text = subtitle,
                                        style = typography.labelSmall,
                                        color = scheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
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
                        action.subtitle?.takeIf(String::isNotBlank)?.let { subtitle ->
                            {
                                Text(
                                    text = subtitle,
                                    style = typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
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
                        text = action.label,
                        style = typography.titleSmallEmphasized,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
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
