package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.util.Locale

internal fun reasoningEffortLabel(effort: String?): String =
    when (effort?.trim()?.lowercase()) {
        null, "", "none", "off" -> "关"
        "minimal" -> "极低"
        "low" -> "低"
        "medium" -> "中"
        "high" -> "高"
        "xhigh" -> "极高"
        "max" -> "最大"
        "ultra" -> "超强"
        else -> effort.trim()
    }

internal fun isReasoningHighlighted(effort: String?): Boolean =
    effort?.trim()?.lowercase() in setOf("medium", "high", "xhigh", "max", "ultra")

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
        shape = RoundedCornerShape(28.dp),
        containerColor = scheme.surfaceContainerHigh,
        title = {
            Text(
                text = "确认切换模型",
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "${pendingConfirmation.targetProvider} / ${pendingConfirmation.targetModel}",
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = scheme.onSurface,
                )
                if (safeSummary.isNotBlank()) {
                    Text(safeSummary, fontSize = 12.sp, lineHeight = 18.sp, color = scheme.onSurfaceVariant)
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

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ContextUsageSheet(
    summary: SessionContextSummary,
    canCompact: Boolean = false,
    isStreaming: Boolean = false,
    compacting: Boolean = false,
    onCompact: (() -> Unit)? = null,
    nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val typography = MaterialTheme.typography
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val clampedPercent = summary.usagePercent
    val percentTone =
        when {
            (summary.usageFraction ?: 0.0) >= 0.90 -> HermesBadgeTone.Danger
            (summary.usageFraction ?: 0.0) >= 0.75 -> HermesBadgeTone.Warning
            else -> HermesBadgeTone.Primary
        }
    val sliceColors =
        listOf(
            scheme.secondary,
            scheme.primary,
            scheme.tertiary,
            semantic.success,
            semantic.warning,
        )

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = scheme.surfaceContainer,
        contentColor = scheme.onSurface,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text =
                            when {
                                !summary.usageKnown -> if (summary.maxTokens > 0) "容量 ${formatTokenCount(summary.maxTokens)}" else "用量明细"
                                summary.maxTokens <= 0 -> "已用 ${formatTokenCount(summary.usedTokens)} tokens"
                                else -> "${formatTokenCount(summary.usedTokens)} / ${formatTokenCount(summary.maxTokens)} tokens"
                            },
                        style = typography.titleMediumEmphasized.tabular(),
                        color = scheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    if (clampedPercent != null) {
                        val label = if (summary.estimated) "约 $clampedPercent%" else "$clampedPercent%"
                        HermesTonalBadge(text = label, tone = percentTone, tabular = true)
                    }
                }
                if (clampedPercent != null) {
                    val barLayout = remember(summary) { computeContextBarLayout(summary) }
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .height(10.dp)
                                .clip(CircleShape)
                                .background(scheme.surfaceContainerHighest),
                    ) {
                        if (summary.categories.isNotEmpty()) {
                            barLayout.segments.forEach { segment ->
                                Box(
                                    Modifier
                                        .fillMaxHeight()
                                        .weight(segment.weight)
                                        .background(sliceColors[segment.colorIndex % sliceColors.size]),
                                )
                            }
                        } else {
                            barLayout.segments.forEach { segment ->
                                Box(
                                    Modifier
                                        .fillMaxHeight()
                                        .weight(segment.weight)
                                        .background(scheme.primary),
                                )
                            }
                        }
                        if (barLayout.remainingWeight > 0f) {
                            Spacer(Modifier.fillMaxHeight().weight(barLayout.remainingWeight))
                        }
                    }
                }
                if (summary.model.isNotBlank()) {
                    Text(
                        text = "当前模型：${summary.model}",
                        style = typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }

            if (summary.categories.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap)) {
                    SettingsSectionHeader("分类拆解")
                    val totalUsed = summary.usedTokens.takeIf { summary.usageKnown && it > 0 }
                    summary.categories.forEachIndexed { idx, slice ->
                        val share = totalUsed?.let { (slice.tokens.toDouble() * 100 / it).toInt().coerceIn(0, 100) }
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .hermesSegmentedCard(
                                        index = idx,
                                        count = summary.categories.size,
                                        containerColor = scheme.surfaceContainerHigh,
                                    ).padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(sliceColors[idx % sliceColors.size]),
                            )
                            Text(
                                text = slice.label,
                                style = typography.bodyMedium,
                                color = scheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = formatTokenCount(slice.tokens) + (share?.let { " · $it%" } ?: ""),
                                style = typography.labelMedium.tabular(),
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            val hasCacheInfo =
                summary.cacheReadTokens != null ||
                    summary.cacheWriteTokens != null ||
                    summary.promptCacheWarmUntilEpochSec != null ||
                    (summary.tokensPerSecond != null && summary.tokensPerSecond.isFinite() && summary.tokensPerSecond > 0.0)
            if (hasCacheInfo) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(scheme.surfaceContainerHigh, RoundedCornerShape(16.dp))
                            .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("上下文缓存与吞吐", style = typography.titleSmallEmphasized, color = scheme.onSurface)
                    if (summary.cacheReadTokens != null || summary.cacheWriteTokens != null) {
                        val cacheLine =
                            listOfNotNull(
                                summary.cacheReadTokens?.let { "读取 ${formatTokenCount(it)}" },
                                summary.cacheWriteTokens?.let { "写入 ${formatTokenCount(it)}" },
                            ).joinToString(" · ")
                        Text(cacheLine, style = typography.bodySmall.tabular(), color = scheme.onSurfaceVariant)
                    }
                    val warm = formatCacheWarmRemaining(summary.promptCacheWarmUntilEpochSec, nowEpochSec)
                    if (warm != null) {
                        Text(
                            text = "缓存有效期剩余：${warm.first}",
                            style = typography.bodySmall.tabular(),
                            color = if (warm.second) semantic.success else scheme.onSurfaceVariant,
                        )
                    }
                    summary.tokensPerSecond?.takeIf { it.isFinite() && it > 0.0 }?.let { tps ->
                        Text(
                            text = String.format(Locale.US, "生成速度：%.1f tok/s", tps),
                            style = typography.bodySmall.tabular(),
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (canCompact && onCompact != null) {
                HermesButton(
                    text =
                        when {
                            compacting -> "压缩中"
                            isStreaming -> "稍后压缩"
                            else -> "压缩上下文"
                        },
                    style = HermesButtonStyle.Tonal,
                    enabled = !isStreaming && !compacting,
                    onClick = {
                        onDismiss()
                        onCompact()
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

internal data class PendingRewindBannerSpec(
    val headline: String,
    val subtitle: String,
    val primaryLabel: String,
    val secondaryBringBackLabel: String? = null,
)

internal fun pendingRewindBannerSpec(
    recovery: PendingRewindRecovery,
    hasBringBackDraftOnly: Boolean,
): PendingRewindBannerSpec =
    when {
        recovery.canCheckProgressOnly ->
            PendingRewindBannerSpec(
                headline =
                    if (recovery.rewoundConfirmed) {
                        "上次提交结果待核对，草稿已保留"
                    } else {
                        "上次编辑重发待核对，草稿已保留"
                    },
                subtitle = "核对服务端执行状态，不会重复回退或重发",
                primaryLabel = "核对进度",
                secondaryBringBackLabel = null,
            )
        recovery.rewoundConfirmed ->
            PendingRewindBannerSpec(
                headline = "历史已回退，修改后的草稿已为你保留",
                subtitle =
                    recovery.reason.ifBlank {
                        if (hasBringBackDraftOnly) {
                            "可带回输入框修改，或直接继续重发"
                        } else {
                            "点击继续重发修改后的草稿"
                        }
                    },
                primaryLabel = "继续重发",
                secondaryBringBackLabel = if (hasBringBackDraftOnly) "带回草稿" else null,
            )
        else ->
            PendingRewindBannerSpec(
                headline = "上次编辑重发尚未发出，草稿已保留",
                subtitle =
                    recovery.reason.ifBlank {
                        if (hasBringBackDraftOnly) {
                            "可带回输入框修改，或继续重发"
                        } else {
                            "点击继续重发修改后的草稿"
                        }
                    },
                primaryLabel = "继续重发",
                secondaryBringBackLabel = if (hasBringBackDraftOnly) "带回草稿" else null,
            )
    }

internal fun resolvePendingRewindPrimaryAction(
    recovery: PendingRewindRecovery,
    onRestoreDraft: () -> Unit,
    onCheckProgress: (() -> Unit)? = null,
): () -> Unit =
    if (recovery.canCheckProgressOnly) {
        onCheckProgress ?: onRestoreDraft
    } else {
        onRestoreDraft
    }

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
    val shape = RoundedCornerShape(16.dp)
    val spec = pendingRewindBannerSpec(recovery, hasBringBackDraftOnly = onBringBackDraftOnly != null)
    val bringBackLabel = spec.secondaryBringBackLabel
    val primaryAction = resolvePendingRewindPrimaryAction(recovery, onRestoreDraft, onCheckProgress)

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
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(spec.headline, style = typography.labelLarge, color = semantic.onWarningContainer)
                Text(
                    text = spec.subtitle,
                    style = typography.bodySmall,
                    color = semantic.onWarningContainer.copy(alpha = 0.86f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            HermesIconButton(
                icon = AppIconName.Close,
                contentDescription = "关闭恢复提示",
                compact = true,
                tint = semantic.onWarningContainer,
                onClick = onDismiss,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(end = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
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
                onClick = primaryAction,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ServerQueueHeldBanner(
    queuedCount: Int,
    reason: String,
    resuming: Boolean,
    error: String? = null,
    onResume: () -> Unit,
    onClearOrInspect: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val semantic = LocalHermesSemanticColors.current
    val typography = MaterialTheme.typography
    val shape = RoundedCornerShape(16.dp)
    Column(modifier = modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(semantic.warningContainer, shape)
                    .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = if (queuedCount > 0) "待发队列已暂停（$queuedCount 条待发）" else "待发队列已暂停",
                    style = typography.titleSmallEmphasized.tabular(),
                    color = semantic.onWarningContainer,
                )
                Text(
                    text = reason.ifBlank { "上次回复中断，确认后再继续发送" },
                    style = typography.bodySmall,
                    color = semantic.onWarningContainer.copy(alpha = 0.86f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onClearOrInspect != null) {
                HermesIconButton(
                    icon = AppIconName.More,
                    contentDescription = "管理暂停队列",
                    compact = true,
                    enabled = !resuming,
                    tint = semantic.onWarningContainer,
                    onClick = onClearOrInspect,
                )
            }
            HermesButton(
                text = if (resuming) "恢复中" else "恢复发送",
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
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun BtwExchangeCard(
    p: Palette,
    exchange: BtwExchange,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val actionAccent = LocalActionAccent.current
    val typography = MaterialTheme.typography
    val context = LocalContext.current
    val reducedMotion = rememberReducedMotion()
    var collapsed by remember(exchange.taskId) { mutableStateOf(false) }
    var copiedFlash by remember(exchange.taskId) { mutableIntStateOf(0) }
    LaunchedEffect(copiedFlash) {
        if (copiedFlash > 0) {
            delay(700L)
            copiedFlash = 0
        }
    }
    val shape = RoundedCornerShape(16.dp)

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
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                HermesTonalBadge(text = "旁路回答 · 未记入主对话", tone = HermesBadgeTone.Tertiary, tabular = false)
                Spacer(Modifier.weight(1f))
                if (!exchange.answer.isNullOrBlank()) {
                    HermesIconButton(
                        icon = AppIconName.Copy,
                        contentDescription = "复制旁路回答",
                        compact = true,
                        tint = if (copiedFlash > 0) actionAccent else Color.Unspecified,
                        onClick = {
                            try {
                                val cb = context.getSystemService(ClipboardManager::class.java)
                                checkNotNull(cb).setPrimaryClip(ClipData.newPlainText("旁路回答", exchange.answer))
                                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                                    copiedFlash++
                                } else {
                                    copiedFlash++
                                }
                            } catch (_: RuntimeException) {
                                Toast.makeText(context, "复制失败", Toast.LENGTH_SHORT).show()
                            }
                        },
                    )
                }
                HermesIconButton(
                    icon = if (collapsed) AppIconName.ChevronRight else AppIconName.ChevronDown,
                    contentDescription = if (collapsed) "展开旁路回答" else "折叠旁路回答",
                    compact = true,
                    onClick = { collapsed = !collapsed },
                )
                HermesIconButton(
                    icon = AppIconName.Close,
                    contentDescription = "关闭旁路卡片",
                    compact = true,
                    onClick = onDismiss,
                )
            }
            Text(
                text = "问：${exchange.question}",
                style = typography.labelMedium,
                color = scheme.onSurfaceVariant,
                maxLines = if (collapsed) 1 else 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (!collapsed) {
                when {
                    exchange.pending -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (!reducedMotion) {
                                LoadingIndicator(modifier = Modifier.size(16.dp), color = scheme.tertiary)
                            }
                            Text("正在思考旁路提问…", style = typography.bodySmall, color = scheme.onSurfaceVariant)
                        }
                    }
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
