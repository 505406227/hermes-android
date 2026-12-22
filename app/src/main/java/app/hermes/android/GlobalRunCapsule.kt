package app.hermes.android

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Immutable
internal data class GlobalRunCapsuleState(
    val visible: Boolean = false,
    val activeCount: Int = 0,
    val attentionCount: Int = 0,
    val activeSubagentCount: Int = 0,
    val backgroundProcessCount: Int = 0,
    val primaryLabel: String = "",
    val accessibilityLabel: String = "",
    val urgent: Boolean = false,
    val quickItems: List<CommandCenterItem> = emptyList(),
)

/**
 * Shared projection for Android persistent foreground/progress notifications so notification text
 * stays 100% consistent with [GlobalRunCapsule].
 */
@Immutable
internal data class OngoingRunNotificationSummary(
    val title: String,
    val text: String,
    val activeCount: Int,
    val attentionCount: Int,
    val progressPercent: Int?,
)

internal fun deriveGlobalRunCapsuleState(
    snapshot: CommandCenterSnapshot,
    alwaysShowWhenIdle: Boolean = false,
    maxQuickItems: Int = 5,
): GlobalRunCapsuleState {
    val counts = snapshot.counts
    val active = counts.totalActive
    val attention = counts.totalAttention
    val visible = alwaysShowWhenIdle || active > 0 || attention > 0
    val label =
        when {
            attention > 0 && active > 0 -> "$attention 待确认 · $active 运行中"
            attention > 0 -> "$attention 项待确认"
            active > 0 && counts.activeSubagents > 0 -> "$active 运行中 · ${counts.activeSubagents} 子代理"
            active > 0 && counts.backgroundProcesses > 0 -> "$active 运行中 · ${counts.backgroundProcesses} 进程"
            active > 0 -> "$active 项运行中"
            else -> "全部空闲"
        }
    val accessibility =
        buildString {
            append("全局运行状态：")
            append(label)
            if (counts.pendingApprovals > 0) append("，${counts.pendingApprovals} 项待审批")
            if (counts.pendingClarifications > 0) append("，${counts.pendingClarifications} 项待澄清")
            if (counts.deliveryErrors > 0) append("，${counts.deliveryErrors} 项投递异常")
        }
    val quickItems =
        snapshot.items
            .filter { it.needsAttention || it.isActive }
            .take(maxQuickItems.coerceAtLeast(1))
    return GlobalRunCapsuleState(
        visible = visible,
        activeCount = active,
        attentionCount = attention,
        activeSubagentCount = counts.activeSubagents,
        backgroundProcessCount = counts.backgroundProcesses,
        primaryLabel = label,
        accessibilityLabel = accessibility,
        urgent = attention > 0,
        quickItems = quickItems,
    )
}

internal fun buildOngoingRunNotificationSummary(snapshot: CommandCenterSnapshot): OngoingRunNotificationSummary? {
    val capsule = deriveGlobalRunCapsuleState(snapshot, alwaysShowWhenIdle = false)
    if (!capsule.visible) return null
    val lead = capsule.quickItems.firstOrNull()
    val progressPercent =
        capsule.quickItems
            .mapNotNull { it.progressFraction }
            .takeIf { it.isNotEmpty() }
            ?.average()
            ?.times(100.0)
            ?.toInt()
            ?.coerceIn(0, 100)
    val detail =
        lead?.let { "${it.source.agentLabel} · ${it.title}" }
            ?: capsule.primaryLabel
    return OngoingRunNotificationSummary(
        title = "Hermes · ${capsule.primaryLabel}",
        text = detail,
        activeCount = capsule.activeCount,
        attentionCount = capsule.attentionCount,
        progressPercent = progressPercent,
    )
}

/**
 * Lightweight floating/persistent Global Running Status Capsule (Section J).
 * Displays active & pending-attention counts across screens; tapping expands a compact quick-jump
 * popover to locate or stop specific tasks, or opens the full [CommandCenterScreen].
 */
@Composable
internal fun GlobalRunCapsule(
    state: GlobalRunCapsuleState,
    onJumpToItem: (CommandCenterItem) -> Unit,
    onOpenCommandCenter: () -> Unit,
    modifier: Modifier = Modifier,
    onStopItem: ((CommandCenterItem) -> Unit)? = null,
) {
    if (!state.visible) return
    val palette = LocalPalette.current
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    var expanded by remember { mutableStateOf(false) }
    var pendingStop by remember { mutableStateOf<CommandCenterItem?>(null) }

    val pulseAlpha =
        if (!reducedMotion && state.activeCount > 0) {
            val transition = rememberInfiniteTransition(label = "globalRunCapsulePulse")
            val animated by transition.animateFloat(
                initialValue = 0.45f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
                label = "pulseAlpha",
            )
            animated
        } else {
            1f
        }

    Column(
        modifier = modifier.testTag("global-run-capsule"),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AnimatedVisibility(
            visible = expanded,
            enter = if (reducedMotion) EnterTransition.None else fadeIn() + expandVertically(),
            exit = if (reducedMotion) ExitTransition.None else fadeOut() + shrinkVertically(),
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .hermesFloat(palette, RoundedCornerShape(20.dp), elevation = 3.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(scheme.surfaceContainerHigh, RoundedCornerShape(20.dp))
                        .padding(12.dp)
                        .testTag("global-run-capsule-popover"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "活跃与待处理任务",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                    )
                    HermesButton(
                        text = "指挥中心",
                        style = HermesButtonStyle.Text,
                        onClick = {
                            expanded = false
                            onOpenCommandCenter()
                        },
                    )
                }
                if (state.quickItems.isEmpty()) {
                    Text(
                        text = "当前没有活跃任务",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                } else {
                    state.quickItems.forEach { item ->
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(scheme.surfaceContainerLow, RoundedCornerShape(14.dp))
                                    .clickable(role = Role.Button) {
                                        expanded = false
                                        onJumpToItem(item)
                                    }.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            BotAvatar(botKey = item.source.profile, size = 26.dp, working = item.isActive)
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = item.title,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = scheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${item.source.breadcrumb} · ${item.stage.label}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = scheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (item.canStop && onStopItem != null) {
                                HermesIconButton(
                                    icon = AppIconName.Stop,
                                    contentDescription = "停止任务",
                                    compact = true,
                                    onClick = { pendingStop = item },
                                )
                            } else {
                                AppIcon(AppIconName.ChevronRight, size = 16.dp, tint = scheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }

        // Compact floating pill trigger
        val container = if (state.urgent) scheme.errorContainer else scheme.primaryContainer
        val content = if (state.urgent) scheme.onErrorContainer else scheme.onPrimaryContainer
        val dotColor = if (state.urgent) scheme.error else scheme.primary
        Row(
            modifier =
                Modifier
                    .heightIn(min = 40.dp)
                    .hermesFloat(palette, CircleShape, elevation = 3.dp)
                    .clip(CircleShape)
                    .background(container, CircleShape)
                    .semantics { contentDescription = state.accessibilityLabel }
                    .clickable(role = Role.Button, onClickLabel = "展开全局运行状态") { expanded = !expanded }
                    .padding(horizontal = 14.dp, vertical = 8.dp)
                    .testTag("global-run-capsule-pill"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier =
                    Modifier
                        .size(8.dp)
                        .graphicsLayer { alpha = pulseAlpha }
                        .clip(CircleShape)
                        .background(dotColor, CircleShape),
            )
            Text(
                text = state.primaryLabel,
                style = MaterialTheme.typography.labelMedium.tabular(),
                fontWeight = FontWeight.SemiBold,
                color = content,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (state.attentionCount > 0) {
                HermesCountBadge(count = state.attentionCount, urgent = true)
            }
            AppIcon(
                name = if (expanded) AppIconName.ChevronDown else AppIconName.ChevronRight,
                size = 14.dp,
                tint = content,
            )
        }
    }

    pendingStop?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingStop = null },
            title = { Text("停止这项任务？") },
            text = { Text("${target.source.breadcrumb}\n${target.title}") },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingStop = null
                        onStopItem?.invoke(target)
                    },
                ) { Text("确认停止") }
            },
            dismissButton = { TextButton(onClick = { pendingStop = null }) { Text("取消") } },
        )
    }
}
