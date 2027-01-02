package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular
import java.util.Locale

@Composable
internal fun ContextUsageDialog(
    summary: SessionContextSummary,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        ContextBreakdown(
            summary,
            Modifier.matteTonalSurface(
                shape = RoundedCornerShape(28.dp),
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                elevation = 16.dp,
            ),
        )
    }
}

/** The ring already encodes fullness. Show exact values and the available categories here. */
@Composable
internal fun ContextBreakdown(
    summary: SessionContextSummary,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val semantic = LocalHermesSemanticColors.current
    val slices = listOf(colors.primary, colors.tertiary, semantic.warning, colors.secondary, semantic.success, colors.error)

    fun number(tokens: Long) = String.format(Locale.US, "%,d", tokens.coerceAtLeast(0))
    val locale = LocalHermesLocale.current
    val context = LocalContext.current
    val usageDescription = summary.toolsUsageLabel(LocalResources.current, locale)
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Text(stringResource(R.string.parity_tools_context), style = type.labelMedium, color = colors.onSurfaceVariant)
        Text(
            summary.contextTokenCounts(context, locale),
            modifier = Modifier.semantics { contentDescription = usageDescription },
            style = type.titleMedium.tabular(),
            fontWeight = FontWeight.Bold,
            color = colors.onSurface,
        )
        val categories = summary.categories
        val layout = computeContextBarLayout(summary)
        if (layout.segments.isNotEmpty()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(CircleShape)
                    .background(colors.surfaceContainerHighest),
            ) {
                layout.segments.forEach {
                    Box(Modifier.weight(it.weight).height(5.dp).background(slices[it.colorIndex % slices.size]))
                }
                if (layout.uncategorizedWeight > 0f) {
                    Box(Modifier.weight(layout.uncategorizedWeight).height(5.dp).background(colors.onSurfaceVariant))
                }
                if (layout.remainingWeight > 0f) Spacer(Modifier.weight(layout.remainingWeight))
            }
        }
        for ((index, category) in categories.withIndex()) {
            if (category.tokens >= 0) ContextPair(category.label, number(category.tokens), slices[index % slices.size])
        }
        val extra =
            buildList {
                summary.cacheReadTokens?.takeIf { it >= 0 }?.let { add("缓存读取" to number(it)) }
                summary.cacheWriteTokens?.takeIf { it >= 0 }?.let { add("缓存写入" to number(it)) }
                formatCacheWarmRemaining(summary.promptCacheWarmUntilEpochSec)?.let { add("缓存有效期" to it.first) }
                summary.tokensPerSecond?.takeIf { it.isFinite() && it > 0 }?.let {
                    add("生成速度" to String.format(Locale.US, "%.1f tok/s", it))
                }
            }
        if (extra.isNotEmpty()) HorizontalDivider(color = colors.outlineVariant.copy(.65f))
        extra.forEach { (label, value) -> ContextPair(label, value) }
    }
}

@Composable
private fun ContextPair(
    label: String,
    value: String,
    ink: Color? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (ink != null) Box(Modifier.size(8.dp).background(ink, CircleShape))
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.labelMedium.tabular(), color = scheme.onSurface)
    }
}
