package app.hermes.android

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.max

internal val ANALYTICS_PERIOD_DAYS: List<Int> = listOf(7, 30, 90)
private val ANALYTICS_PERIOD_LABELS: List<String> = listOf("近 7 天", "近 30 天", "近 90 天")

@Immutable
internal data class ModelUsageShareRow(
    val breakdown: ModelUsageBreakdown,
    val totalTokens: Long,
    val shareFraction: Float,
    val sharePercentLabel: String,
)

@Immutable
internal data class DailyBarPoint(
    val dayLabel: String,
    val inputTokens: Long,
    val outputTokens: Long,
    val totalTokens: Long,
    val estimatedCostUsd: Double,
    val inputFraction: Float,
    val outputFraction: Float,
)

internal fun resolveAnalyticsPeriodIndex(periodDays: Int): Int {
    val idx = ANALYTICS_PERIOD_DAYS.indexOf(periodDays)
    return if (idx >= 0) idx else 1
}

internal fun formatCompactTokens(tokens: Long): String {
    val safe = tokens.coerceAtLeast(0L)
    return when {
        safe >= 1_000_000_000L -> String.format(Locale.US, "%.2fB", safe / 1_000_000_000.0)
        safe >= 1_000_000L -> String.format(Locale.US, "%.2fM", safe / 1_000_000.0)
        safe >= 1_000L -> String.format(Locale.US, "%.1fK", safe / 1_000.0)
        else -> safe.toString()
    }
}

internal fun formatUsdCost(costUsd: Double): String {
    if (!costUsd.isFinite() || costUsd <= 0.0) return "$0.00"
    return when {
        costUsd < 0.01 -> String.format(Locale.US, "$%.4f", costUsd)
        costUsd < 1000.0 -> String.format(Locale.US, "$%.2f", costUsd)
        else -> String.format(Locale.US, "$%,.2f", costUsd)
    }
}

internal fun formatSharePercent(
    part: Long,
    total: Long,
): String {
    if (total <= 0L || part <= 0L) return "0.0%"
    val pct = (part.toDouble() / total.toDouble() * 100.0).coerceIn(0.0, 100.0)
    return String.format(Locale.US, "%.1f%%", pct)
}

internal fun computeModelUsageShares(models: List<ModelUsageBreakdown>): List<ModelUsageShareRow> {
    if (models.isEmpty()) return emptyList()
    val sorted =
        models
            .map { m ->
                val total = m.inputTokens.coerceAtLeast(0L) + m.outputTokens.coerceAtLeast(0L)
                m to total
            }.sortedByDescending { it.second }
    val grandTotal = sorted.sumOf { it.second }
    return sorted.map { (m, total) ->
        val fraction = if (grandTotal > 0L) (total.toDouble() / grandTotal.toDouble()).toFloat().coerceIn(0f, 1f) else 0f
        ModelUsageShareRow(
            breakdown = m,
            totalTokens = total,
            shareFraction = fraction,
            sharePercentLabel = formatSharePercent(total, grandTotal),
        )
    }
}

internal fun computeDailyBarPoints(daily: List<DailyUsagePoint>): List<DailyBarPoint> {
    if (daily.isEmpty()) return emptyList()
    val totals = daily.map { it.inputTokens.coerceAtLeast(0L) + it.outputTokens.coerceAtLeast(0L) }
    val maxTotal = totals.maxOrNull()?.coerceAtLeast(0L) ?: 0L
    return daily.mapIndexed { idx, pt ->
        val input = pt.inputTokens.coerceAtLeast(0L)
        val output = pt.outputTokens.coerceAtLeast(0L)
        val total = totals[idx]
        val inFrac = if (maxTotal > 0L) (input.toDouble() / maxTotal.toDouble()).toFloat().coerceIn(0f, 1f) else 0f
        val outFrac = if (maxTotal > 0L) (output.toDouble() / maxTotal.toDouble()).toFloat().coerceIn(0f, 1f) else 0f
        DailyBarPoint(
            dayLabel = pt.dayLabel,
            inputTokens = input,
            outputTokens = output,
            totalTokens = total,
            estimatedCostUsd = pt.estimatedCostUsd.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
            inputFraction = inFrac,
            outputFraction = outFrac,
        )
    }
}

internal fun shouldShowAnalyticsRefreshBar(snapshot: AnalyticsDashboardSnapshot): Boolean =
    snapshot.loading && (snapshot.daily.isNotEmpty() || snapshot.models.isNotEmpty() || snapshot.totalTokens > 0L)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AnalyticsScreen(
    snapshot: AnalyticsDashboardSnapshot,
    isSplitPane: Boolean = false,
    onSelectPeriodDays: (Int) -> Unit = {},
    onRefresh: () -> Unit = {},
    onBack: () -> Unit = {},
) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val periodIdx = resolveAnalyticsPeriodIndex(snapshot.periodDays)
    val bars = remember(snapshot.daily) { computeDailyBarPoints(snapshot.daily) }
    val modelShares = remember(snapshot.models) { computeModelUsageShares(snapshot.models) }
    val totalApiCalls = remember(snapshot.models) { snapshot.models.sumOf { it.apiCalls.coerceAtLeast(0) } }
    val isEmpty =
        !snapshot.loading &&
            snapshot.error == null &&
            snapshot.totalTokens <= 0L &&
            snapshot.daily.isEmpty() &&
            snapshot.models.isEmpty()

    val rootModifier =
        if (isSplitPane) {
            Modifier.fillMaxSize().background(scheme.surface)
        } else {
            Modifier
                .fillMaxSize()
                .background(scheme.surface)
                .statusBarsPadding()
                .navigationBarsPadding()
                .displayCutoutPadding()
        }

    Column(modifier = rootModifier) {
        if (!isSplitPane) {
            HermesPageTopBar(
                title = "用量统计",
                onBack = onBack,
                action = {
                    HermesIconButton(
                        icon = AppIconName.Refresh,
                        contentDescription = "刷新统计",
                        enabled = !snapshot.loading,
                        onClick = onRefresh,
                    )
                },
            )
        }

        // 7 / 30 / 90 day segmented control
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            HermesSegmentedControl(
                options = ANALYTICS_PERIOD_LABELS,
                selectedIndex = periodIdx,
                enabled = !snapshot.loading,
                onSelect = { idx ->
                    val days = ANALYTICS_PERIOD_DAYS.getOrElse(idx) { 30 }
                    onSelectPeriodDays(days)
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (shouldShowAnalyticsRefreshBar(snapshot)) {
            Box(
                modifier = Modifier.fillMaxWidth().height(4.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (reducedMotion) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else {
                    LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }

        when {
            snapshot.loading && snapshot.daily.isEmpty() && snapshot.models.isEmpty() -> {
                Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (!reducedMotion) {
                            LoadingIndicator(modifier = Modifier.size(32.dp))
                        }
                        Text(
                            text = "正在加载用量数据…",
                            color = scheme.onSurfaceVariant,
                            fontSize = 13.5.sp,
                        )
                    }
                }
            }
            isEmpty -> {
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        EmptyStateArt(size = 128.dp, contentDescription = "暂无用量数据插画")
                        Text(
                            text = "这段时间还没有用量记录",
                            color = scheme.onSurfaceVariant,
                            fontSize = 13.5.sp,
                        )
                    }
                }
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    snapshot.error?.takeIf { it.isNotBlank() }?.let { err ->
                        item(key = "error") {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                SettingsNoticeCard(text = err, tone = HermesBadgeTone.Danger)
                                HermesButton(
                                    text = "重试",
                                    style = HermesButtonStyle.Tonal,
                                    onClick = onRefresh,
                                )
                            }
                        }
                    }

                    // 2x2 KPI cards (all tabular numerals)
                    item(key = "kpi") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                AnalyticsKpiCard(
                                    label = "总 Token",
                                    value = formatCompactTokens(snapshot.totalTokens),
                                    modifier = Modifier.weight(1f),
                                )
                                AnalyticsKpiCard(
                                    label = "估算费用",
                                    value = formatUsdCost(snapshot.totalCostUsd),
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                AnalyticsKpiCard(
                                    label = "会话数",
                                    value = snapshot.totalSessions.coerceAtLeast(0).toString(),
                                    modifier = Modifier.weight(1f),
                                )
                                AnalyticsKpiCard(
                                    label = "模型调用",
                                    value = totalApiCalls.toString(),
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }

                    // Pure Compose Canvas clickable daily trend bar chart
                    if (bars.isNotEmpty()) {
                        item(key = "daily_chart") {
                            AnalyticsDailyBarChartCard(bars = bars)
                        }
                    }

                    // Model share distribution
                    if (modelShares.isNotEmpty()) {
                        item(key = "models_section") {
                            AnalyticsModelsCard(rows = modelShares)
                        }
                    }

                    // Read-only Top Skills & Tools counts
                    if (snapshot.topSkills.isNotEmpty()) {
                        item(key = "top_skills") {
                            AnalyticsTopCountsCard(
                                title = "高频技能（只读计数）",
                                items = snapshot.topSkills.take(8),
                            )
                        }
                    }
                    if (snapshot.topTools.isNotEmpty()) {
                        item(key = "top_tools") {
                            AnalyticsTopCountsCard(
                                title = "高频工具（只读计数）",
                                items = snapshot.topTools.take(8),
                            )
                        }
                    }

                    item(key = "bottom_spacer") {
                        Spacer(Modifier.height(12.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun AnalyticsKpiCard(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier =
            modifier
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            color = scheme.onSurfaceVariant,
            fontSize = 11.sp,
            maxLines = 1,
        )
        Text(
            text = value,
            color = scheme.onSurface,
            style = MaterialTheme.typography.titleLarge.tabular(),
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AnalyticsDailyBarChartCard(bars: List<DailyBarPoint>) {
    val scheme = MaterialTheme.colorScheme
    val actionAccent = LocalActionAccent.current
    val shape = RoundedCornerShape(16.dp)
    val defaultIndex =
        remember(bars) {
            val lastNonZero = bars.indexOfLast { it.totalTokens > 0L }
            if (lastNonZero >= 0) lastNonZero else (bars.lastIndex).coerceAtLeast(0)
        }
    var selectedIdx by remember(bars) { mutableIntStateOf(defaultIndex) }
    val active = bars.getOrNull(selectedIdx)

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "每日趋势",
                color = scheme.onSurface,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (active != null) {
                Text(
                    text = "${active.dayLabel} · ${formatCompactTokens(active.totalTokens)} · ${formatUsdCost(active.estimatedCostUsd)}",
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (active != null) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LegendChip(color = scheme.primary, text = "输入 ${formatCompactTokens(active.inputTokens)}")
                LegendChip(color = actionAccent, text = "输出 ${formatCompactTokens(active.outputTokens)}")
            }
        }

        Canvas(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(148.dp)
                    .semantics {
                        contentDescription =
                            if (active != null) {
                                "每日趋势柱状图，当前选中 ${active.dayLabel}，总计 ${formatCompactTokens(active.totalTokens)}"
                            } else {
                                "每日趋势柱状图"
                            }
                    }.pointerInput(bars) {
                        detectTapGestures { offset ->
                            if (bars.isEmpty() || size.width <= 0) return@detectTapGestures
                            val slotW = size.width.toFloat() / bars.size.toFloat()
                            val tapped = (offset.x / slotW).toInt().coerceIn(0, bars.lastIndex)
                            selectedIdx = tapped
                        }
                    },
        ) {
            val count = bars.size
            if (count == 0) return@Canvas
            val topPad = 8.dp.toPx()
            val bottomPad = 4.dp.toPx()
            val chartH = (size.height - topPad - bottomPad).coerceAtLeast(24f)
            val baseY = topPad + chartH

            // Subtle horizontal guide lines
            val guideColor = scheme.outlineVariant.copy(alpha = 0.5f)
            val midY = topPad + chartH * 0.5f
            drawLine(guideColor, Offset(0f, baseY), Offset(size.width, baseY), strokeWidth = 1.dp.toPx())
            drawLine(guideColor, Offset(0f, midY), Offset(size.width, midY), strokeWidth = 0.75.dp.toPx())

            val slotW = size.width / count.toFloat()
            val barW = (slotW * 0.62f).coerceIn(3.dp.toPx(), 24.dp.toPx())
            val radius = CornerRadius(minOf(barW / 2f, 5.dp.toPx()))

            bars.forEachIndexed { idx, pt ->
                val isSelected = idx == selectedIdx
                val cx = slotW * (idx + 0.5f)
                val left = cx - barW / 2f

                if (isSelected) {
                    drawRoundRect(
                        color = scheme.primaryContainer.copy(alpha = 0.45f),
                        topLeft = Offset(cx - slotW * 0.46f, topPad - 2.dp.toPx()),
                        size = Size(slotW * 0.92f, chartH + 4.dp.toPx()),
                        cornerRadius = CornerRadius(6.dp.toPx()),
                    )
                }

                val alpha = if (isSelected) 1f else 0.62f
                val totalFrac = (pt.inputFraction + pt.outputFraction).coerceIn(0f, 1f)
                val totalH = if (pt.totalTokens > 0L) max(4.dp.toPx(), totalFrac * chartH) else 2.dp.toPx()
                val outH =
                    if (pt.totalTokens > 0L && pt.outputTokens > 0L) {
                        (pt.outputTokens.toFloat() / pt.totalTokens.toFloat()) * totalH
                    } else {
                        0f
                    }
                val inH = (totalH - outH).coerceAtLeast(0f)

                if (inH > 0f) {
                    drawRoundRect(
                        color = scheme.primary.copy(alpha = alpha),
                        topLeft = Offset(left, baseY - inH),
                        size = Size(barW, inH),
                        cornerRadius = radius,
                    )
                }
                if (outH > 0f) {
                    drawRoundRect(
                        color = actionAccent.copy(alpha = alpha),
                        topLeft = Offset(left, baseY - inH - outH),
                        size = Size(barW, outH),
                        cornerRadius = radius,
                    )
                }
            }
        }

        // Sparse x-axis labels (start / middle / end)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = bars.first().dayLabel,
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall.tabular(),
            )
            if (bars.size >= 3) {
                Text(
                    text = bars[bars.size / 2].dayLabel,
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall.tabular(),
                )
            }
            if (bars.size >= 2) {
                Text(
                    text = bars.last().dayLabel,
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall.tabular(),
                )
            }
        }
    }
}

@Composable
private fun LegendChip(
    color: Color,
    text: String,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color, CircleShape))
        Text(
            text = text,
            color = scheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall.tabular(),
        )
    }
}

@Composable
private fun AnalyticsModelsCard(rows: List<ModelUsageShareRow>) {
    val scheme = MaterialTheme.colorScheme
    val actionAccent = LocalActionAccent.current
    val shape = RoundedCornerShape(16.dp)

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "模型消耗占比",
            color = scheme.onSurface,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
        rows.forEachIndexed { idx, row ->
            val m = row.breakdown
            val barColor = if (idx == 0) scheme.primary else actionAccent
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = m.model.ifBlank { "未知模型" },
                        modifier = Modifier.weight(1f),
                        color = scheme.onSurface,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = row.sharePercentLabel,
                        color = scheme.onSurface,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                // Proportion bar
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(CircleShape)
                            .background(scheme.surfaceContainerHighest, CircleShape),
                ) {
                    val widthFrac = row.shareFraction.coerceIn(0.02f, 1f)
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth(widthFrac)
                                .height(6.dp)
                                .clip(CircleShape)
                                .background(barColor, CircleShape),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val subtitle =
                        buildString {
                            if (m.provider.isNotBlank()) append(m.provider).append(" · ")
                            append(formatCompactTokens(row.totalTokens))
                            if (m.cacheReadTokens > 0L) {
                                append(" · 缓存 ")
                                append(formatCompactTokens(m.cacheReadTokens))
                            }
                        }
                    Text(
                        text = subtitle,
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "${m.apiCalls} 次 · ${formatUsdCost(m.estimatedCostUsd)}",
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun AnalyticsTopCountsCard(
    title: String,
    items: List<Pair<String, Int>>,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    val maxCount = items.maxOfOrNull { it.second.coerceAtLeast(0) }?.coerceAtLeast(1) ?: 1

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = title,
            color = scheme.onSurface,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
        items.forEach { (name, count) ->
            val safeCount = count.coerceAtLeast(0)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = name,
                    modifier = Modifier.weight(1f),
                    color = scheme.onSurface,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    modifier =
                        Modifier
                            .weight(0.6f)
                            .height(5.dp)
                            .clip(CircleShape)
                            .background(scheme.surfaceContainerHighest, CircleShape),
                ) {
                    val frac = (safeCount.toFloat() / maxCount.toFloat()).coerceIn(0.05f, 1f)
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth(frac)
                                .height(5.dp)
                                .clip(CircleShape)
                                .background(scheme.secondary, CircleShape),
                    )
                }
                Text(
                    text = safeCount.toString(),
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall.tabular(),
                )
            }
        }
    }
}
