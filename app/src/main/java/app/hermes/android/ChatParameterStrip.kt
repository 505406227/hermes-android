package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular
import java.util.Locale

internal fun reasoningEffortLabel(effort: String?): String =
    when (effort?.trim()?.lowercase()) {
        null, "" -> "未知"
        "none", "off" -> "关"
        "minimal" -> "极低"
        "low" -> "低"
        "medium" -> "中等"
        "high" -> "高"
        "xhigh" -> "极高"
        "max" -> "最大"
        "ultra" -> "超强"
        PERSISTENT_EFFORT -> "持久"
        else -> effort.trim()
    }

internal fun isReasoningHighlighted(effort: String?): Boolean =
    effort?.trim()?.lowercase() in setOf("medium", "high", "xhigh", "max", "ultra", PERSISTENT_EFFORT)

internal fun formatTokenCount(tokens: Long): String {
    val safe = tokens.coerceAtLeast(0L)
    return when {
        safe >= 1_000_000L -> String.format(Locale.US, "%.1fM", safe / 1_000_000.0)
        safe >= 10_000L -> String.format(Locale.US, "%.1fk", safe / 1_000.0)
        else -> String.format(Locale.US, "%,d", safe)
    }
}

internal fun formatCacheWarmRemaining(
    warmUntilEpochSec: Long?,
    nowEpochSec: Long = System.currentTimeMillis() / 1000L,
): Pair<String, Boolean>? {
    if (warmUntilEpochSec == null || warmUntilEpochSec <= 0L) return null
    val remain = (warmUntilEpochSec - nowEpochSec).coerceAtLeast(0L)
    if (remain == 0L) return null
    val min = remain / 60L
    val sec = remain % 60L
    val text = if (min > 0L) "${min}m" else "${sec}s"
    return text to (remain >= 60L)
}

internal fun sanitizeModelConfirmationSummaryForDisplay(summary: String): String = sanitizeFreeTextHostPaths(summary)

internal fun formatModelConfirmationWarningForDisplay(warning: SessionModelWarning): String {
    val safeTitle = sanitizeFreeTextHostPaths(warning.title)
    val safeMessage = sanitizeFreeTextHostPaths(warning.message)
    return when {
        safeTitle.isNotBlank() && safeMessage.isNotBlank() -> "$safeTitle：$safeMessage"
        safeMessage.isNotBlank() -> safeMessage
        else -> safeTitle
    }
}

internal fun shouldAutoDismissModelSheet(
    requestedTarget: Pair<String, String>?,
    sawApplying: Boolean,
    state: SessionParameterState,
    pendingConfirmation: SessionMutationOutcome.ConfirmationRequired?,
    errorMessage: String?,
): Boolean {
    if (requestedTarget == null) return false
    if (state.applying) return false
    if (pendingConfirmation != null) return false
    if (!errorMessage.isNullOrBlank()) return false
    val (targetProvider, targetModel) = requestedTarget
    val matchedTarget =
        state.model == targetModel &&
            (targetProvider.isBlank() || state.provider.equals(targetProvider, ignoreCase = true))
    return matchedTarget || sawApplying
}

@Composable
internal fun SessionModelConfirmation(
    state: SessionParameterState,
    pendingConfirmation: SessionMutationOutcome.ConfirmationRequired,
    onConfirmModelSwitch: (SessionMutationOutcome.ConfirmationRequired) -> Unit,
    onDismissConfirmation: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val safeSummary = sanitizeModelConfirmationSummaryForDisplay(pendingConfirmation.summary)
    AlertDialog(
        onDismissRequest = {
            if (!state.applying) {
                onDismissConfirmation()
            }
        },
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = scheme.surfaceContainerHigh,
        title = {
            Text(
                text = "确认切换模型",
                style = MaterialTheme.typography.titleMedium,
                color = scheme.onSurface,
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "${pendingConfirmation.targetProvider} / ${pendingConfirmation.targetModel}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurface,
                )
                if (safeSummary.isNotBlank()) {
                    Text(safeSummary, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                }
                pendingConfirmation.warnings.forEach { warn ->
                    val warningText = formatModelConfirmationWarningForDisplay(warn)
                    if (warningText.isNotBlank()) {
                        SettingsNoticeCard(
                            text = warningText,
                            tone = HermesBadgeTone.Warning,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HermesButton(
                    text = "取消",
                    style = HermesButtonStyle.Tonal,
                    enabled = !state.applying,
                    onClick = {
                        onDismissConfirmation()
                    },
                    modifier = Modifier.weight(1f),
                )
                HermesButton(
                    text = if (state.applying) "切换中" else "确认切换",
                    style = HermesButtonStyle.Primary,
                    enabled = !state.applying,
                    onClick = {
                        onConfirmModelSwitch(pendingConfirmation)
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        },
    )
}

internal data class ContextBarSegment(
    val colorIndex: Int,
    val weight: Float,
)

internal data class ContextBarLayout(
    val segments: List<ContextBarSegment>,
    val remainingWeight: Float,
)

/**
 * Computes linear [RowScope.weight] proportions for the stacked context usage bar so each
 * slice reflects its true share of the total window without nested `fillMaxWidth` decay.
 */
internal fun computeContextBarLayout(summary: SessionContextSummary): ContextBarLayout {
    val maxTokens = summary.maxTokens.coerceAtLeast(1L)
    if (summary.categories.isNotEmpty()) {
        val positive =
            summary.categories.mapIndexedNotNull { idx, cat ->
                val tokens = cat.tokens.coerceAtLeast(0L)
                if (tokens > 0L) idx to tokens else null
            }
        val catSum = positive.sumOf { it.second }
        if (catSum <= 0L) {
            return ContextBarLayout(segments = emptyList(), remainingWeight = 1f)
        }
        val totalDenom = maxOf(maxTokens, catSum).toDouble()
        val segments =
            positive.mapNotNull { (idx, tokens) ->
                val w = (tokens.toDouble() / totalDenom).toFloat()
                if (w.isFinite() && w > 0f) ContextBarSegment(idx, w) else null
            }
        val remaining = (maxTokens - catSum).coerceAtLeast(0L)
        val remainingWeight =
            if (remaining > 0L) {
                (remaining.toDouble() / totalDenom).toFloat().takeIf { it.isFinite() && it > 0f } ?: 0f
            } else {
                0f
            }
        return ContextBarLayout(segments = segments, remainingWeight = remainingWeight)
    }

    val used = minOf(summary.usedTokens.coerceAtLeast(0L), maxTokens)
    if (used <= 0L) {
        return ContextBarLayout(segments = emptyList(), remainingWeight = 1f)
    }
    val usedWeight = (used.toDouble() / maxTokens.toDouble()).toFloat()
    val remaining = (maxTokens - used).coerceAtLeast(0L)
    val remainingWeight =
        if (remaining > 0L) {
            (remaining.toDouble() / maxTokens.toDouble()).toFloat().takeIf { it.isFinite() && it > 0f } ?: 0f
        } else {
            0f
        }
    val segments =
        if (usedWeight.isFinite() && usedWeight > 0f) {
            listOf(ContextBarSegment(colorIndex = 1, weight = usedWeight))
        } else {
            emptyList()
        }
    return ContextBarLayout(segments = segments, remainingWeight = remainingWeight)
}

internal data class PendingRewindBannerSpec(
    val headline: String,
    val primaryLabel: String,
    val secondaryBringBackLabel: String? = null,
)

internal fun pendingRewindBannerSpec(
    recovery: PendingRewindRecovery,
    hasBringBackDraftOnly: Boolean,
): PendingRewindBannerSpec =
    if (recovery.canCheckProgressOnly) {
        PendingRewindBannerSpec(
            headline = if (recovery.rewoundConfirmed) "还不确定修改后是否已送达" else "还不确定是否已撤回",
            primaryLabel = "核对结果",
            secondaryBringBackLabel = if (hasBringBackDraftOnly && recovery.canCopyUnverifiedDraft) "取回草稿" else null,
        )
    } else {
        PendingRewindBannerSpec(
            headline = if (recovery.rewoundConfirmed) "已撤回，修改尚未发送" else "修改尚未发送",
            primaryLabel = "继续发送",
            secondaryBringBackLabel = if (hasBringBackDraftOnly) "编辑草稿" else null,
        )
    }

internal fun resolvePendingRewindPrimaryAction(
    recovery: PendingRewindRecovery,
    onRestoreDraft: () -> Unit,
    onCheckProgress: (() -> Unit)? = null,
): (() -> Unit)? =
    if (recovery.canCheckProgressOnly) {
        onCheckProgress
    } else {
        onRestoreDraft
    }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PendingRewindRecoveryBanner(
    recovery: PendingRewindRecovery,
    onRestoreDraft: () -> Unit,
    onDismiss: () -> Unit,
    onBringBackDraftOnly: (() -> Unit)? = null,
    onCheckProgress: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val semantic = LocalHermesSemanticColors.current
    val typography = MaterialTheme.typography
    val shape = MaterialTheme.shapes.medium
    val spec = pendingRewindBannerSpec(recovery, hasBringBackDraftOnly = onBringBackDraftOnly != null)
    val bringBackLabel = spec.secondaryBringBackLabel
    val primaryAction = resolvePendingRewindPrimaryAction(recovery, onRestoreDraft, onCheckProgress)
    var discarding by remember(recovery) { mutableStateOf(false) }
    var confirmingSend by remember(recovery) { mutableStateOf(false) }
    if (confirmingSend && !recovery.canCheckProgressOnly && primaryAction != null) {
        val effect =
            if (recovery.rewoundConfirmed) {
                "原问答已撤回。将发送下面的修改。"
            } else {
                "将撤回原问题及后续记录，再发送下面的修改。"
            }
        ModelDecision(
            title = "继续发送修改？",
            message =
                buildString {
                    append(effect).append("工具可能再次执行，模型和工具可能产生费用。")
                    if (recovery.attachmentIds.isNotEmpty()) append("\n原附件 · ").append(recovery.attachmentIds.size)
                    if (recovery.reply != null) append("\n包含原回复引用")
                    append("\n\n").append(recovery.draftText)
                },
            confirm = "确认发送",
            onDismiss = { confirmingSend = false },
        ) {
            if (confirmingSend) {
                confirmingSend = false
                primaryAction()
            }
        }
    }
    if (discarding) {
        AlertDialog(
            onDismissRequest = { discarding = false },
            title = { Text("丢弃这份本机恢复记录？") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("这不会撤销服务器上的操作。丢弃后，下面的修改将无法通过此记录找回。")
                    SelectionContainer { Text(recovery.draftText) }
                    if (recovery.attachmentIds.isNotEmpty()) Text("包含 ${recovery.attachmentIds.size} 个原附件")
                }
            },
            dismissButton = { HermesButton("保留", style = HermesButtonStyle.Text, onClick = { discarding = false }) },
            confirmButton = {
                HermesButton("丢弃记录", style = HermesButtonStyle.Danger, onClick = {
                    discarding = false
                    onDismiss()
                })
            },
        )
    }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp)
                .clip(shape)
                .background(semantic.warningContainer, shape)
                .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(spec.headline, modifier = Modifier.weight(1f), style = typography.labelLarge, color = semantic.onWarningContainer)
            HermesIconButton(
                icon = AppIconName.Close,
                contentDescription = "丢弃恢复记录",
                compact = true,
                tint = semantic.onWarningContainer,
                onClick = { discarding = true },
            )
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(end = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (bringBackLabel != null && onBringBackDraftOnly != null) {
                HermesButton(
                    text = bringBackLabel,
                    style = HermesButtonStyle.Text,
                    onClick = onBringBackDraftOnly,
                )
            }
            HermesButton(
                text = spec.primaryLabel,
                style = HermesButtonStyle.Text,
                enabled = primaryAction != null,
                onClick = {
                    if (recovery.canCheckProgressOnly) primaryAction?.invoke() else confirmingSend = true
                },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun ServerQueueHeldBanner(
    queuedCount: Int,
    resuming: Boolean,
    error: String? = null,
    onResume: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val semantic = LocalHermesSemanticColors.current
    val typography = MaterialTheme.typography
    val shape = MaterialTheme.shapes.medium
    Column(modifier = modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FlowRow(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(semantic.warningContainer, shape)
                    .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = if (queuedCount > 0) "$queuedCount 条消息已暂停发送" else "已暂停发送",
                modifier = Modifier.align(Alignment.CenterVertically),
                style = typography.titleSmallEmphasized.tabular(),
                color = semantic.onWarningContainer,
            )
            HermesButton(
                text = "查看队列",
                style = HermesButtonStyle.Primary,
                enabled = !resuming,
                onClick = onResume,
            )
        }
        if (!error.isNullOrBlank()) {
            SettingsNoticeCard(text = error, tone = HermesBadgeTone.Danger)
        }
    }
}

/**
 * Distinct side-question card for `/btw` exchanges so users never confuse it with the main transcript.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun BtwExchangeCard(
    p: Palette,
    exchange: BtwExchange,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    var collapsed by remember(exchange.cardId) { mutableStateOf(false) }
    val shape = MaterialTheme.shapes.medium

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape),
    ) {
        Box(
            Modifier
                .width(3.dp)
                .heightIn(min = 56.dp)
                .background(scheme.tertiary),
        )
        Column(
            modifier = Modifier.weight(1f).padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                HermesTonalBadge(text = "临时提问", tone = HermesBadgeTone.Tertiary, tabular = false)
                Spacer(Modifier.weight(1f))
                if (!exchange.answer.isNullOrBlank()) CopyMessageButton(exchange.answer, reply = true)
                HermesIconButton(
                    icon = if (collapsed) AppIconName.ChevronRight else AppIconName.ChevronDown,
                    contentDescription = if (collapsed) "展开回答" else "折叠回答",
                    compact = true,
                    onClick = { collapsed = !collapsed },
                )
                HermesIconButton(
                    icon = AppIconName.Close,
                    contentDescription = "关闭临时提问",
                    compact = true,
                    onClick = onDismiss,
                )
            }
            Text(
                text = exchange.question,
                style = typography.labelMedium,
                color = scheme.onSurfaceVariant,
                maxLines = if (collapsed) 1 else Int.MAX_VALUE,
                overflow = TextOverflow.Ellipsis,
            )
            if (!collapsed) {
                when {
                    exchange.pending -> ResponseWaitingDots(p)
                    !exchange.error.isNullOrBlank() -> {
                        SettingsNoticeCard(text = exchange.error, tone = HermesBadgeTone.Danger)
                    }
                    !exchange.answer.isNullOrBlank() -> {
                        AssistantMessageBody(p = p, source = exchange.answer, allowTableExport = false)
                    }
                }
            }
        }
    }
}
