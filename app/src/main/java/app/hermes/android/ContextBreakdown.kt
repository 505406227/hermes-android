package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import app.hermes.android.designsystem.HermesShimmerBox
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
    val used =
        when {
            !summary.usageKnown -> "—"
            summary.estimated -> "约 ${number(summary.usedTokens)}"
            else -> number(summary.usedTokens)
        }
    val capacity = summary.maxTokens.takeIf { it > 0 }?.let(::number) ?: "—"
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Text("上下文 · Token", style = type.labelMedium, color = colors.onSurfaceVariant)
        if (!summary.usageKnown) {
            HermesShimmerBox(
                modifier = Modifier.fillMaxWidth(0.55f).height(20.dp),
                shape = RoundedCornerShape(6.dp),
            )
            HermesShimmerBox(
                modifier = Modifier.fillMaxWidth().height(5.dp),
                shape = CircleShape,
            )
        } else {
            Text("$used / $capacity", style = type.titleMedium.tabular(), fontWeight = FontWeight.Bold, color = colors.onSurface)
        }
        val categories = summary.categories
        if (categories.count { it.tokens > 0 } > 1) {
            val layout = computeContextBarLayout(summary)
            Row(Modifier.fillMaxWidth().height(5.dp).clip(CircleShape)) {
                layout.segments.forEach {
                    Box(Modifier.weight(it.weight).height(5.dp).background(slices[it.colorIndex % slices.size]))
                }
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
