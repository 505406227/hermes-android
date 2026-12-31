package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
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
import app.hermes.android.designsystem.HermesBannerAction
import app.hermes.android.designsystem.HermesEmptyState
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.HermesShimmerKpiGrid
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.tabular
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

internal const val ANALYTICS_UNAVAILABLE_LABEL = "暂无"

private val AUX_TASK_LABELS: Map<String, String> =
    BUILTIN_AUXILIARY_SLOTS.associate { it.key.lowercase() to it.title.substringBefore(" (") } +
        mapOf(
            "title_gen" to "会话标题生成",
            "web_extract" to "网页正文提取",
            "session_search" to "历史会话检索",
            "flush_memories" to "记忆写入整理",
            "memory" to "记忆整理",
            "skills_hub" to "技能市场辅助",
            "browser_vision" to "浏览器视觉理解",
            "summary" to "内容摘要",
            "summarization" to "内容摘要",
            "subagent" to "子任务执行",
            "cron" to "定时任务",
            "chat" to "主对话",
            "main" to "主对话",
            "background" to "后台任务",
        )

internal fun localizeAnalyticsProvider(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return "未知提供商"
    ProviderCatalog.byId(trimmed)?.let { return it.displayName }
    return when (trimmed.lowercase()) {
        "local" -> "本地模型"
        "unknown" -> "未知提供商"
        else -> trimmed
    }
}

internal fun localizeAuxTask(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return "未知任务"
    return AUX_TASK_LABELS[trimmed.lowercase()] ?: trimmed
}

internal fun formatNullableTokens(tokens: Long?): String =
    if (tokens == null || tokens < 0L) ANALYTICS_UNAVAILABLE_LABEL else formatCompactTokens(tokens)

internal fun formatNullableUsdCost(costUsd: Double?): String =
    if (costUsd == null || !costUsd.isFinite() || costUsd < 0.0) {
        ANALYTICS_UNAVAILABLE_LABEL
    } else if (costUsd == 0.0) {
        "$0.00"
    } else {
        formatUsdCost(costUsd)
    }

internal fun formatNullableRatePercent(fraction: Double?): String =
    if (fraction == null || !fraction.isFinite() || fraction < 0.0) {
        ANALYTICS_UNAVAILABLE_LABEL
    } else {
        String.format(Locale.US, "%.1f%%", (fraction * 100.0).coerceIn(0.0, 100.0))
    }

internal fun formatContextOccupancy(live: SessionLiveMetrics?): String {
    val fraction = live?.contextOccupancyFraction ?: return ANALYTICS_UNAVAILABLE_LABEL
    val percent = formatNullableRatePercent(fraction)
    return if (live.contextEstimated) "≈$percent" else percent
}

internal fun formatNullableSpeed(tokensPerSecond: Double?): String =
    if (tokensPerSecond == null || !tokensPerSecond.isFinite() || tokensPerSecond <= 0.0) {
        ANALYTICS_UNAVAILABLE_LABEL
    } else {
        String.format(Locale.US, "%.1f tok/s", tokensPerSecond)
    }

/** Only the live strip omits unavailable values. Settings still preview all
 * configured fields so they can be enabled or reordered before data arrives. */
internal fun ChatStatusBarConfig.liveItems(
    live: SessionLiveMetrics,
    modelPicker: Boolean,
): List<ChatStatusBarMetric> =
    visibleItems()
        .filter { item ->
            when (item) {
                ChatStatusBarMetric.MODEL -> !modelPicker && !live.model.isNullOrBlank()
                ChatStatusBarMetric.CONTEXT_OCCUPANCY -> live.contextOccupancyFraction != null
                ChatStatusBarMetric.GENERATION_SPEED -> live.tokensPerSecond?.isFinite() == true
                ChatStatusBarMetric.SESSION_COST -> live.actualCostUsd?.isFinite() == true || live.estimatedCostUsd?.isFinite() == true
                ChatStatusBarMetric.CACHE_HIT_RATE -> live.cacheHitRate?.isFinite() == true
                ChatStatusBarMetric.REASONING_EFFORT -> !live.reasoningEffort.isNullOrBlank()
                ChatStatusBarMetric.TOKENS_IO -> live.inputTokens != null || live.outputTokens != null
                ChatStatusBarMetric.ACTIVE_PROFILE -> !live.activeProfile.isNullOrBlank()
            }
        }.take(maxPortraitSlots.coerceIn(1, 8))

internal fun formatChatStatusBarChip(
    metric: ChatStatusBarMetric,
    live: SessionLiveMetrics,
): String =
    when (metric) {
        ChatStatusBarMetric.MODEL -> live.model ?: ANALYTICS_UNAVAILABLE_LABEL
        ChatStatusBarMetric.CONTEXT_OCCUPANCY -> "上下文 ${formatContextOccupancy(live)}"
        ChatStatusBarMetric.GENERATION_SPEED -> formatNullableSpeed(live.tokensPerSecond)
        ChatStatusBarMetric.SESSION_COST -> {
            when {
                live.actualCostUsd != null -> "实结 ${formatNullableUsdCost(live.actualCostUsd)}"
                live.estimatedCostUsd != null -> "估算 ${formatNullableUsdCost(live.estimatedCostUsd)}"
                else -> "费用 $ANALYTICS_UNAVAILABLE_LABEL"
            }
        }
        ChatStatusBarMetric.CACHE_HIT_RATE -> "缓存 ${formatNullableRatePercent(live.cacheHitRate)}"
        ChatStatusBarMetric.REASONING_EFFORT -> "推理 ${live.reasoningEffort ?: ANALYTICS_UNAVAILABLE_LABEL}"
        ChatStatusBarMetric.TOKENS_IO -> {
            if (live.inputTokens == null && live.outputTokens == null) {
                "Token $ANALYTICS_UNAVAILABLE_LABEL"
            } else {
                "入 ${formatNullableTokens(live.inputTokens)} / 出 ${formatNullableTokens(live.outputTokens)}"
            }
        }
        ChatStatusBarMetric.ACTIVE_PROFILE -> live.activeProfile ?: ANALYTICS_UNAVAILABLE_LABEL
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

internal fun AnalyticsDashboardSnapshot.hasUsage(): Boolean =
    totalTokens > 0L ||
        totalApiCalls > 0L ||
        totalSessions > 0 ||
        totalCostUsd > 0.0 ||
        daily.isNotEmpty() ||
        models.isNotEmpty() ||
        topSkills.isNotEmpty() ||
        topTools.isNotEmpty()

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AnalyticsScreen(
    snapshot: AnalyticsDashboardSnapshot,
    isSplitPane: Boolean = false,
    onSelectPeriodDays: (Int) -> Unit = {},
    onRefresh: () -> Unit = {},
    onBack: () -> Unit = {},
    enhanced: EnhancedAnalyticsSnapshot? = null,
    liveMetrics: SessionLiveMetrics? = null,
    agentBreakdown: List<AgentUsageBreakdown> = emptyList(),
    statusBarConfig: ChatStatusBarConfig = ChatStatusBarConfig(),
    onUpdateStatusBarConfig: ((ChatStatusBarConfig) -> Unit)? = null,
    enhancedLoading: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    BackHandler(enabled = !isSplitPane, onBack = onBack)
    val periodIdx = resolveAnalyticsPeriodIndex(snapshot.periodDays)
    val bars = remember(snapshot.daily) { computeDailyBarPoints(snapshot.daily) }
    val modelShares = remember(snapshot.models) { computeModelUsageShares(snapshot.models) }
    val totalApiCalls = snapshot.totalApiCalls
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
                onSelect = { idx ->
                    val days = ANALYTICS_PERIOD_DAYS.getOrElse(idx) { 30 }
                    if (days != snapshot.periodDays) onSelectPeriodDays(days)
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        val periods = rememberSaveableStateHolder()
        val content = Modifier.weight(1f).fillMaxWidth()
        periods.SaveableStateProvider(snapshot.periodDays) {
            RefreshableContent(snapshot.loading, onRefresh, content) {
                val showColdShimmer = !snapshot.confirmed && snapshot.loading && snapshot.error == null
                val showEmptyOrError =
                    if (snapshot.confirmed) {
                        !snapshot.hasUsage()
                    } else {
                        snapshot.error != null || !snapshot.loading
                    }
                if (showColdShimmer) {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        item(key = "kpi_shimmer") {
                            HermesShimmerKpiGrid(rows = 4, columns = 2)
                        }
                        item(key = "chart_shimmer") {
                            AnalyticsDailyBarChartSkeleton()
                        }
                        item(key = "list_shimmer") {
                            HermesShimmerList(count = 2, lines = 2)
                        }
                        if (onUpdateStatusBarConfig != null) {
                            item(key = "status_bar_customizer") {
                                ChatStatusBarMetricsCard(
                                    config = statusBarConfig,
                                    liveMetrics = liveMetrics ?: SessionLiveMetrics(),
                                    onUpdate = onUpdateStatusBarConfig,
                                )
                            }
                        }
                        item(key = "bottom_spacer") {
                            Spacer(Modifier.height(12.dp))
                        }
                    }
                } else if (showEmptyOrError) {
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                    ) {
                        if (snapshot.confirmed) {
                            HermesEmptyState(
                                icon = HermesIcon.Chart,
                                title = "这段时间还没有用量记录",
                                description = "开始对话后，这里会自动汇总 Token、费用和模型分布。",
                                primaryAction =
                                    HermesBannerAction(
                                        label = "刷新",
                                        icon = HermesIcon.Refresh,
                                        onClick = onRefresh,
                                    ),
                            )
                        } else {
                            val errorDesc =
                                snapshot.error
                                    ?.takeIf { it.isNotBlank() && it != "暂时无法查看统计" }
                                    ?: "请检查网络连接或稍后重试。"
                            HermesEmptyState(
                                icon = HermesIcon.Chart,
                                title = "暂时无法查看统计",
                                description = errorDesc,
                                primaryAction =
                                    HermesBannerAction(
                                        label = "重试",
                                        icon = HermesIcon.Refresh,
                                        onClick = onRefresh,
                                    ),
                            )
                        }
                        if (onUpdateStatusBarConfig != null) {
                            Spacer(Modifier.height(8.dp))
                            ChatStatusBarMetricsCard(
                                config = statusBarConfig,
                                liveMetrics = liveMetrics ?: SessionLiveMetrics(),
                                onUpdate = onUpdateStatusBarConfig,
                            )
                        }
                    }
                } else {
                    val waitEnhanced = enhanced == null && enhancedLoading
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        // 2x4 KPI cards (all tabular numerals; inline matte shimmer while enhanced metrics load)
                        item(key = "kpi") {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    AnalyticsKpiCard(
                                        label = "总 Token",
                                        value =
                                            if (enhanced != null) {
                                                formatNullableTokens(enhanced.totalTokens)
                                            } else {
                                                formatCompactTokens(snapshot.totalTokens)
                                            },
                                        modifier = Modifier.weight(1f),
                                    )
                                    AnalyticsKpiCard(
                                        label = "估算费用",
                                        value =
                                            if (enhanced != null) {
                                                formatNullableUsdCost(enhanced.estimatedCostUsd)
                                            } else {
                                                formatUsdCost(snapshot.totalCostUsd)
                                            },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    AnalyticsKpiCard(
                                        label = "实际结算费用",
                                        value = formatNullableUsdCost(enhanced?.actualCostUsd),
                                        loading = waitEnhanced,
                                        modifier = Modifier.weight(1f),
                                    )
                                    AnalyticsKpiCard(
                                        label = "缓存命中率",
                                        value = formatNullableRatePercent(enhanced?.cacheHitRate),
                                        loading = waitEnhanced,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    AnalyticsKpiCard(
                                        label = "输入 / 输出 Token",
                                        value =
                                            if (enhanced != null &&
                                                (enhanced.inputTokens != null || enhanced.outputTokens != null)
                                            ) {
                                                "${formatNullableTokens(
                                                    enhanced.inputTokens,
                                                )} / ${formatNullableTokens(enhanced.outputTokens)}"
                                            } else {
                                                ANALYTICS_UNAVAILABLE_LABEL
                                            },
                                        loading = waitEnhanced,
                                        modifier = Modifier.weight(1f),
                                    )
                                    AnalyticsKpiCard(
                                        label = "推理 Token",
                                        value = formatNullableTokens(enhanced?.reasoningTokens),
                                        loading = waitEnhanced,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    AnalyticsKpiCard(
                                        label = "会话数",
                                        value =
                                            if (enhanced != null) {
                                                enhanced.totalSessions?.toString() ?: ANALYTICS_UNAVAILABLE_LABEL
                                            } else {
                                                snapshot.totalSessions.coerceAtLeast(0).toString()
                                            },
                                        modifier = Modifier.weight(1f),
                                    )
                                    AnalyticsKpiCard(
                                        label = "模型调用",
                                        value =
                                            if (enhanced != null) {
                                                enhanced.totalApiCalls?.toString() ?: ANALYTICS_UNAVAILABLE_LABEL
                                            } else {
                                                totalApiCalls.toString()
                                            },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                if (enhanced?.avgTokensPerSecond != null ||
                                    liveMetrics?.tokensPerSecond != null ||
                                    liveMetrics?.contextOccupancyFraction != null
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        AnalyticsKpiCard(
                                            label = "平均生成速度",
                                            value = formatNullableSpeed(liveMetrics?.tokensPerSecond ?: enhanced?.avgTokensPerSecond),
                                            modifier = Modifier.weight(1f),
                                        )
                                        AnalyticsKpiCard(
                                            label = "实时上下文占用",
                                            value = formatContextOccupancy(liveMetrics),
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }
                        }

                        // Pure Compose Canvas clickable daily trend bar chart
                        if (bars.isNotEmpty()) {
                            item(key = "daily_chart") {
                                AnalyticsDailyBarChartCard(bars = bars)
                            }
                        }

                        // Provider breakdown (Section T-02)
                        val providers = enhanced?.providers.orEmpty()
                        if (providers.isNotEmpty()) {
                            item(key = "providers_section") {
                                AnalyticsProvidersCard(providers = providers)
                            }
                        }

                        // Agent breakdown (Section T-02)
                        val effectiveAgents = agentBreakdown.ifEmpty { enhanced?.agents.orEmpty() }
                        if (effectiveAgents.isNotEmpty()) {
                            item(key = "agents_section") {
                                AnalyticsAgentsCard(agents = effectiveAgents)
                            }
                        }

                        // Model share distribution
                        if (modelShares.isNotEmpty()) {
                            item(key = "models_section") {
                                AnalyticsModelsCard(rows = modelShares)
                            }
                        }

                        // Aux tasks cost/token breakdown
                        val auxTasks = enhanced?.auxTasks.orEmpty()
                        if (auxTasks.isNotEmpty()) {
                            item(key = "aux_tasks") {
                                AnalyticsAuxTasksCard(tasks = auxTasks)
                            }
                        }

                        // Read-only Top Skills & Tools counts
                        if (snapshot.topSkills.isNotEmpty()) {
                            item(key = "top_skills") {
                                AnalyticsTopCountsCard(
                                    title = "高频技能",
                                    items = snapshot.topSkills.take(8),
                                )
                            }
                        }
                        if (snapshot.topTools.isNotEmpty()) {
                            item(key = "top_tools") {
                                AnalyticsTopCountsCard(
                                    title = "高频工具",
                                    items = snapshot.topTools.take(8),
                                )
                            }
                        }

                        // Customizable chat status-bar metric selector/order/visibility (Section T-03)
                        if (onUpdateStatusBarConfig != null) {
                            item(key = "status_bar_customizer") {
                                ChatStatusBarMetricsCard(
                                    config = statusBarConfig,
                                    liveMetrics = liveMetrics ?: SessionLiveMetrics(),
                                    onUpdate = onUpdateStatusBarConfig,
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
}

@Composable
private fun AnalyticsKpiCard(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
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
        if (loading) {
            HermesShimmerBox(
                modifier = Modifier.fillMaxWidth(0.58f).height(24.dp),
                shape = RoundedCornerShape(8.dp),
            )
        } else {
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
}

@Composable
private fun AnalyticsDailyBarChartSkeleton() {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    val barHeights = listOf(0.32f, 0.56f, 0.44f, 0.78f, 0.62f, 0.88f, 0.52f)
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
            HermesShimmerBox(modifier = Modifier.fillMaxWidth(0.24f).height(14.dp), shape = RoundedCornerShape(6.dp))
            HermesShimmerBox(modifier = Modifier.fillMaxWidth(0.42f).height(11.dp), shape = RoundedCornerShape(6.dp))
        }
        Row(
            modifier = Modifier.fillMaxWidth().height(148.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            barHeights.forEach { frac ->
                HermesShimmerBox(
                    modifier = Modifier.weight(1f).height((136f * frac).dp),
                    shape = RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp, bottomStart = 2.dp, bottomEnd = 2.dp),
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            HermesShimmerBox(modifier = Modifier.fillMaxWidth(0.16f).height(10.dp), shape = RoundedCornerShape(4.dp))
            HermesShimmerBox(modifier = Modifier.fillMaxWidth(0.16f).height(10.dp), shape = RoundedCornerShape(4.dp))
        }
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
    var selectedDay by rememberSaveable { mutableStateOf<String?>(null) }
    val selectedIdx = bars.indexOfFirst { it.dayLabel == selectedDay }.takeIf { it >= 0 } ?: defaultIndex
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
                            selectedDay = bars.getOrNull(tapped)?.dayLabel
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
                            if (m.provider.isNotBlank()) append(localizeAnalyticsProvider(m.provider)).append(" · ")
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

@Composable
private fun AnalyticsProvidersCard(providers: List<ProviderUsageBreakdown>) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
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
            text = "提供商分布",
            color = scheme.onSurface,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
        providers.forEach { p ->
            val total =
                if (p.inputTokens != null && p.outputTokens != null) {
                    p.inputTokens + p.outputTokens
                } else {
                    null
                }
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = localizeAnalyticsProvider(p.provider),
                        color = scheme.onSurface,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "${formatNullableTokens(total)} · 缓存 ${formatNullableRatePercent(p.cacheHitRate)}",
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        maxLines = 1,
                    )
                }
                Text(
                    text = "估算 ${formatNullableUsdCost(
                        p.estimatedCostUsd,
                    )} · 实结 ${formatNullableUsdCost(p.actualCostUsd)} · 推理 ${formatNullableTokens(p.reasoningTokens)}",
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall.tabular(),
                )
            }
        }
    }
}

@Composable
private fun AnalyticsAgentsCard(agents: List<AgentUsageBreakdown>) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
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
            text = "Agent 消耗分布",
            color = scheme.onSurface,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
        agents.forEach { a ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(a.label, color = scheme.onSurface, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                    Text(
                        text =
                            "会话 ${a.sessions?.toString() ?: ANALYTICS_UNAVAILABLE_LABEL}" +
                                " · 调用 ${a.apiCalls?.toString() ?: ANALYTICS_UNAVAILABLE_LABEL}",
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = formatNullableTokens(a.totalTokens),
                        color = scheme.onSurface,
                        style = MaterialTheme.typography.labelMedium.tabular(),
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "估 ${formatNullableUsdCost(a.estimatedCostUsd)} / 实 ${formatNullableUsdCost(a.actualCostUsd)}",
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                    )
                }
            }
        }
    }
}

@Composable
private fun AnalyticsAuxTasksCard(tasks: List<AuxTaskUsageBreakdown>) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("辅助任务消耗", color = scheme.onSurface, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
        tasks.forEach { t ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = localizeAuxTask(t.task),
                    color = scheme.onSurface,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "入 ${formatNullableTokens(
                        t.inputTokens,
                    )} / 出 ${formatNullableTokens(t.outputTokens)} · ${formatNullableUsdCost(t.estimatedCostUsd)}",
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
internal fun ChatStatusBarMetricsCard(
    config: ChatStatusBarConfig,
    liveMetrics: SessionLiveMetrics,
    onUpdate: (ChatStatusBarConfig) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    val previewMetrics = config.portraitDisplayedItems()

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
                text = "聊天状态栏自定义指标",
                color = scheme.onSurface,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
            HermesButton(
                text = "恢复默认",
                style = HermesButtonStyle.Text,
                onClick = { onUpdate(ChatStatusBarConfig()) },
            )
        }
        Text(
            text = "竖屏聊天页按以下优先级最多展示前 ${config.maxPortraitSlots} 项启用指标，避免布局溢出：",
            color = scheme.onSurfaceVariant,
            fontSize = 11.5.sp,
        )

        // Live portrait status-bar preview strip
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .clip(RoundedCornerShape(10.dp))
                    .background(scheme.surface)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (previewMetrics.isEmpty()) {
                Text("已隐藏全部状态栏指标", color = scheme.onSurfaceVariant, fontSize = 11.5.sp)
            } else {
                previewMetrics.forEach { metric ->
                    Box(
                        modifier =
                            Modifier
                                .clip(CircleShape)
                                .background(scheme.primaryContainer, CircleShape)
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = formatChatStatusBarChip(metric, liveMetrics),
                            color = scheme.onPrimaryContainer,
                            style = MaterialTheme.typography.labelSmall.tabular(),
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        // Metric order + visibility controls
        val switchColors = hermesSwitchColors(LocalPalette.current)
        config.items.forEachIndexed { idx, entry ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${idx + 1}. ${entry.metric.label}",
                    color = scheme.onSurface,
                    fontSize = 12.5.sp,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                IconButton(
                    enabled = idx > 0,
                    onClick = { onUpdate(config.moveUp(entry.metric)) },
                    modifier = Modifier.size(48.dp),
                ) {
                    AppIcon(
                        name = AppIconName.ChevronDown,
                        size = 18.dp,
                        tint = if (idx > 0) scheme.onSurfaceVariant else scheme.onSurfaceVariant.copy(alpha = 0.38f),
                        modifier = Modifier.rotate(180f),
                        contentDescription = "上移 ${entry.metric.label}",
                    )
                }
                IconButton(
                    enabled = idx < config.items.lastIndex,
                    onClick = { onUpdate(config.moveDown(entry.metric)) },
                    modifier = Modifier.size(48.dp),
                ) {
                    AppIcon(
                        name = AppIconName.ChevronDown,
                        size = 18.dp,
                        tint = if (idx < config.items.lastIndex) scheme.onSurfaceVariant else scheme.onSurfaceVariant.copy(alpha = 0.38f),
                        contentDescription = "下移 ${entry.metric.label}",
                    )
                }
                Switch(
                    checked = entry.visible,
                    onCheckedChange = { onUpdate(config.toggleVisibility(entry.metric)) },
                    colors = switchColors,
                )
            }
        }
    }
}
