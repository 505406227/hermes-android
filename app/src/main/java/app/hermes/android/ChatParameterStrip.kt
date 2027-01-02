package app.hermes.android

import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale

@StringRes
internal fun reasoningEffortRes(effort: String?): Int? =
    when (effort?.trim()?.lowercase()) {
        null, "" -> R.string.parity_effort_unknown
        "none", "off" -> R.string.parity_effort_none
        "minimal" -> R.string.parity_effort_minimal
        "low" -> R.string.parity_effort_low
        "medium" -> R.string.parity_effort_medium
        "high" -> R.string.parity_effort_high
        "xhigh" -> R.string.parity_effort_xhigh
        "max" -> R.string.parity_effort_max
        "ultra" -> R.string.parity_effort_ultra
        PERSISTENT_EFFORT -> R.string.parity_effort_persistent
        else -> null
    }

@Composable
internal fun reasoningEffortLabel(effort: String?): String {
    val resId = reasoningEffortRes(effort)
    return if (resId != null) {
        stringResource(resId)
    } else {
        LocalHermesLocale.current.isolateTitle(effort.orEmpty().trim())
    }
}

internal fun reasoningEffortLabel(
    effort: String?,
    resources: Resources,
    locale: HermesLocale,
): String = reasoningEffortRes(effort)?.let(resources::getString) ?: locale.isolateTitle(effort.orEmpty().trim())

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
    HermesConfirmDialog(
        title = "确认切换模型",
        confirmLabel = if (state.applying) "切换中" else "确认切换",
        cancelLabel = "取消",
        confirmEnabled = !state.applying,
        onConfirm = { onConfirmModelSwitch(pendingConfirmation) },
        onDismiss = {
            if (!state.applying) {
                onDismissConfirmation()
            }
        },
        body = {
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
    )
}

private fun HermesLocale.contextNumber(value: String): String = if (isRtl) "\u2066$value\u2069" else value

internal fun SessionContextSummary.contextTokenCounts(
    resources: Resources,
    locale: HermesLocale,
): String {
    fun number(value: Long?) = value?.let { String.format(Locale.US, "%,d", it) } ?: "—"

    val used = knownUsedTokens
    val ratio = locale.contextNumber("${number(used)} / ${number(maxTokens.takeIf { it > 0 })}")
    if (used == null || !estimated) return ratio
    return resources.getString(R.string.chat_misc_context_tokens_about, ratio)
}

internal fun SessionContextSummary.contextTokenCounts(
    context: Context,
    locale: HermesLocale,
): String = contextTokenCounts(context.forHermesLocale(locale).resources, locale)

internal fun SessionContextSummary.contextTokenCounts(locale: HermesLocale): String {
    fun number(value: Long?) = value?.let { String.format(Locale.US, "%,d", it) } ?: "—"

    val used = knownUsedTokens
    val ratio = locale.contextNumber("${number(used)} / ${number(maxTokens.takeIf { it > 0 })}")
    if (used == null || !estimated) return ratio
    return when (locale) {
        HermesLocale.ZH_CN, HermesLocale.SYSTEM -> "约 $ratio"
        HermesLocale.AR -> "نحو $ratio"
        else -> "About $ratio"
    }
}

internal fun SessionContextSummary.contextPercentLabel(locale: HermesLocale): String? =
    usagePercent?.let { locale.contextNumber(if (estimated) "≈$it%" else "$it%") }

internal data class ContextBarSegment(
    val colorIndex: Int,
    val weight: Float,
)

internal data class ContextBarLayout(
    val segments: List<ContextBarSegment>,
    val remainingWeight: Float,
    val uncategorizedWeight: Float = 0f,
)

/**
 * Computes linear [RowScope.weight] proportions for the stacked context usage bar so each
 * slice reflects its true share of the total window without nested `fillMaxWidth` decay.
 */
internal fun computeContextBarLayout(summary: SessionContextSummary): ContextBarLayout {
    val fraction = summary.usageFraction?.takeIf { it > 0.0 } ?: return ContextBarLayout(emptyList(), 1f)
    val total = summary.categories.sumOf { it.tokens.coerceAtLeast(0L).toDouble() }
    val segments =
        if (total > 0.0) {
            // Category counts may be rounded or partial. Never fill beyond the measured usage.
            val scale = fraction / maxOf(total, summary.usedTokens.toDouble())
            summary.categories.mapIndexedNotNull { index, category ->
                if (category.tokens > 0L) ContextBarSegment(index, (category.tokens * scale).toFloat()) else null
            }
        } else {
            listOf(ContextBarSegment(colorIndex = 1, weight = fraction.toFloat()))
        }
    val uncategorized = if (total > 0 && total < summary.usedTokens) fraction * (1 - total / summary.usedTokens) else 0.0
    return ContextBarLayout(segments, (1.0 - fraction).toFloat(), uncategorized.toFloat())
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

/**
 * Lightweight Android-style rewind recovery pill (zero nested confirmation AlertDialogs).
 * Returns unsent edits to the composer instead of stacking modal confirmation cards.
 */
@Composable
internal fun PendingRewindRecoveryBanner(
    recovery: PendingRewindRecovery,
    onRestoreDraft: () -> Unit,
    onDismiss: () -> Unit,
    onBringBackDraftOnly: (() -> Unit)? = null,
    onCheckProgress: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    draftReturnedToComposer: Boolean = false,
) {
    val spec = pendingRewindBannerSpec(recovery, hasBringBackDraftOnly = onBringBackDraftOnly != null)
    val needsExplicitChoice = !recovery.rewoundConfirmed || recovery.attachmentIds.isNotEmpty() || recovery.reply != null
    val headline =
        when {
            draftReturnedToComposer && !needsExplicitChoice -> "修改未发出，已放回输入框"
            recovery.canCheckProgressOnly -> "修改结果未确认"
            else -> "修改未发出"
        }
    val primaryLabel: String?
    val primaryClick: (() -> Unit)?
    val secondaryLabel: String?
    val secondaryClick: (() -> Unit)?
    when {
        recovery.canCheckProgressOnly -> {
            primaryLabel = if (onCheckProgress != null) spec.primaryLabel else null
            primaryClick = onCheckProgress
            secondaryLabel = spec.secondaryBringBackLabel?.takeIf { onBringBackDraftOnly != null }
            secondaryClick = onBringBackDraftOnly
        }
        draftReturnedToComposer && !needsExplicitChoice -> {
            primaryLabel = null
            primaryClick = null
            secondaryLabel = null
            secondaryClick = null
        }
        else -> {
            primaryLabel = "继续重发"
            primaryClick = onRestoreDraft
            secondaryLabel = if (onBringBackDraftOnly != null) "放回输入框" else null
            secondaryClick = onBringBackDraftOnly
        }
    }

    ChatErrorToastPill(
        text = headline,
        tone = HermesBadgeTone.Warning,
        actionLabel = primaryLabel,
        onAction = primaryClick,
        secondaryActionLabel = secondaryLabel,
        onSecondaryAction = secondaryClick,
        onDismiss = onDismiss,
        modifier = modifier.testTag("pending-rewind-pill"),
    )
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
    val typography = MaterialTheme.typography
    var collapsed by remember(exchange.cardId) { mutableStateOf(false) }
    val shape = RoundedCornerShape(16.dp)

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min)
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape),
    ) {
        Box(
            Modifier
                .width(3.dp)
                .fillMaxHeight()
                .background(scheme.tertiary),
        )
        Column(
            modifier = Modifier.weight(1f).padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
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
