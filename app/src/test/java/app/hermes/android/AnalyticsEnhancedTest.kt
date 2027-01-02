package app.hermes.android

import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy

class AnalyticsEnhancedTest {
    @Test
    fun missingMetricsStayNullAndRenderUnavailableInsteadOfFakeZero() {
        val sparseUsage =
            JSONObject(
                """{"period_days":30,"totals":{"total_input":1000,"total_output":200,"total_estimated_cost":0.05,"total_sessions":2}}""",
            )
        val snap = projectEnhancedAnalytics(30, sparseUsage, profile = "work", agentLabel = "工作助手")

        assertEquals(1200L, snap.totalTokens)
        assertEquals(1000L, snap.inputTokens)
        assertEquals(200L, snap.outputTokens)
        assertEquals(0.05, snap.estimatedCostUsd ?: -1.0, 0.0001)

        // Absent fields MUST remain null (never fabricated as 0)
        assertNull(snap.actualCostUsd)
        assertNull(snap.cacheReadTokens)
        assertNull(snap.reasoningTokens)
        assertNull(snap.cacheHitRate)
        assertNull(snap.avgTokensPerSecond)
        assertNull(snap.contextUsedTokens)

        // Formatting helpers display "暂无" for null
        assertEquals("暂无", formatNullableUsdCost(snap.actualCostUsd))
        assertEquals("暂无", formatNullableTokens(snap.reasoningTokens))
        assertEquals("暂无", formatNullableRatePercent(snap.cacheHitRate))
        assertEquals("暂无", formatNullableSpeed(snap.avgTokensPerSecond))
        assertEquals("$0.05", formatNullableUsdCost(snap.estimatedCostUsd))

        // Partial input without output MUST leave totalTokens null (never fabricate 0 for output)
        val inputOnly = JSONObject("""{"period_days":30,"totals":{"total_input":1000}}""")
        val partialSnap = projectEnhancedAnalytics(30, inputOnly)
        assertEquals(1000L, partialSnap.inputTokens)
        assertNull(partialSnap.outputTokens)
        assertNull(partialSnap.totalTokens)
        assertEquals("暂无", formatNullableTokens(partialSnap.totalTokens))
    }

    @Test
    fun enhancedAnalyticsDistinguishesEstimatedVsSettledComputesCacheHitRateAndBreakdowns() =
        runTest {
            val loopback = InetAddress.getLoopbackAddress()
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            val http =
                OkHttpClient
                    .Builder()
                    .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                    .proxy(Proxy.NO_PROXY)
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
                        },
                    ).build()
            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("localhost")
                        .build()
                val client = AnalyticsAndPreviewClient(origin, http, "acct-1", GatewayCapabilityCache())
                try {
                    server.enqueue(
                        MockResponse().setBody(
                            """{"period_days":7,"totals":{"total_input":6000,"total_output":2000,"total_cache_read":4000,"total_reasoning":500,"total_estimated_cost":1.25,"total_actual_cost":1.10,"total_sessions":4,"total_api_calls":12,"tokens_per_second":64.5},
                                "daily":[{"day":"2026-12-20","input_tokens":6000,"output_tokens":2000,"cache_read_tokens":4000,"reasoning_tokens":500,"estimated_cost":1.25,"actual_cost":1.10}],
                                "by_task":[{"task":"compression","input_tokens":500,"output_tokens":100,"estimated_cost":0.02,"api_calls":2}]}""",
                        ),
                    )
                    server.enqueue(
                        MockResponse().setBody(
                            """{"period_days":7,"totals":{"distinct_models":2},"models":[
                                {"model":"claude-sonnet-4","provider":"anthropic","input_tokens":4000,"output_tokens":1500,"cache_read_tokens":3000,"reasoning_tokens":500,"estimated_cost":1.00,"actual_cost":0.90,"api_calls":8,"tool_calls":10,"sessions":3,"avg_tokens_per_session":1833.3,"last_used_at":1766000000.0,"capabilities":{"context_window":200000,"supports_reasoning":true,"supports_vision":true,"supports_tools":true}},
                                {"model":"gpt-5","provider":"openai-api","input_tokens":2000,"output_tokens":500,"cache_read_tokens":1000,"estimated_cost":0.25,"actual_cost":0.20,"api_calls":4,"tool_calls":2,"sessions":1}
                            ]}""",
                        ),
                    )

                    val result = client.fetchEnhancedAnalytics("default", 7, agentLabel = "默认助手")
                    assertTrue(result is CachedProbeResult.Available)
                    val snap = (result as CachedProbeResult.Available).value

                    assertEquals(6000L, snap.inputTokens)
                    assertEquals(2000L, snap.outputTokens)
                    assertEquals(4000L, snap.cacheReadTokens)
                    assertEquals(500L, snap.reasoningTokens)
                    // Cache hit rate = 4000 / (6000 + 4000) = 0.40 -> 40.0%
                    assertEquals(0.4, snap.cacheHitRate ?: -1.0, 0.0001)
                    assertEquals("40.0%", formatNullableRatePercent(snap.cacheHitRate))
                    // Distinct estimated vs settled
                    assertEquals(1.25, snap.estimatedCostUsd ?: -1.0, 0.001)
                    assertEquals(1.10, snap.actualCostUsd ?: -1.0, 0.001)
                    assertEquals(64.5, snap.avgTokensPerSecond ?: -1.0, 0.01)
                    assertEquals("64.5 tok/s", formatNullableSpeed(snap.avgTokensPerSecond))

                    // Provider breakdown
                    assertEquals(2, snap.providers.size)
                    assertEquals("anthropic", snap.providers[0].provider)
                    assertEquals(0.90, snap.providers[0].actualCostUsd ?: -1.0, 0.001)
                    assertEquals(1.00, snap.providers[0].estimatedCostUsd ?: -1.0, 0.001)

                    // Agent & Aux task breakdown
                    assertEquals("默认助手", snap.agents.single().label)
                    assertEquals("compression", snap.auxTasks.single().task)
                    assertEquals(200_000, snap.models.first().contextWindow)
                } finally {
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun statusBarConfigReordersTogglesPersistsAndCapsPortraitSlots() {
        val initial = ChatStatusBarConfig()
        assertTrue(initial.portraitDisplayedItems().isEmpty())
        val enabled =
            initial
                .toggleVisibility(ChatStatusBarMetric.MODEL)
                .toggleVisibility(ChatStatusBarMetric.CONTEXT_OCCUPANCY)
                .toggleVisibility(ChatStatusBarMetric.GENERATION_SPEED)
                .toggleVisibility(ChatStatusBarMetric.SESSION_COST)
        assertEquals(4, enabled.portraitDisplayedItems().size)
        assertEquals(ChatStatusBarMetric.MODEL, enabled.portraitDisplayedItems()[0])

        val updated =
            enabled
                .toggleVisibility(ChatStatusBarMetric.CACHE_HIT_RATE)
                .moveUp(ChatStatusBarMetric.CACHE_HIT_RATE)
                .moveUp(ChatStatusBarMetric.CACHE_HIT_RATE)
                .moveUp(ChatStatusBarMetric.CACHE_HIT_RATE)
                .moveUp(ChatStatusBarMetric.CACHE_HIT_RATE) // now at index 0!
        assertEquals(ChatStatusBarMetric.CACHE_HIT_RATE, updated.items[0].metric)
        assertEquals(ChatStatusBarMetric.CACHE_HIT_RATE, updated.portraitDisplayedItems()[0])
        // Still capped to 4 portrait slots even with 5 enabled
        assertEquals(5, updated.visibleItems().size)
        assertEquals(4, updated.portraitDisplayedItems().size)

        val encoded = updated.toJsonString()
        val decoded = ChatStatusBarConfig.fromJsonString(encoded)
        assertEquals(updated, decoded)

        // Live chip formatting honors null-not-zero and prefers settled over estimated when available
        val live =
            parseSessionLiveMetrics(
                JSONObject(
                    """{"model":"claude-sonnet-4","input_tokens":3000,"output_tokens":1000,"cache_read_tokens":1000,"estimated_cost":0.12,"actual_cost":0.10,"context_used_tokens":50000,"context_window_tokens":200000,"tokens_per_second":42.3}""",
                ),
            )
        assertNotNull(live.contextOccupancyFraction)
        assertEquals("上下文 25.0%", formatChatStatusBarChip(ChatStatusBarMetric.CONTEXT_OCCUPANCY, live))
        assertEquals("42.3 tok/s", formatChatStatusBarChip(ChatStatusBarMetric.GENERATION_SPEED, live))
        assertEquals("实结 $0.10", formatChatStatusBarChip(ChatStatusBarMetric.SESSION_COST, live))
        assertEquals("缓存 25.0%", formatChatStatusBarChip(ChatStatusBarMetric.CACHE_HIT_RATE, live))

        val emptyLive = SessionLiveMetrics()
        assertEquals("费用 暂无", formatChatStatusBarChip(ChatStatusBarMetric.SESSION_COST, emptyLive))
        assertEquals("暂无", formatChatStatusBarChip(ChatStatusBarMetric.GENERATION_SPEED, emptyLive))
        assertFalse(formatChatStatusBarChip(ChatStatusBarMetric.CACHE_HIT_RATE, emptyLive).contains("0.0%"))
    }

    @Test
    fun partialMissingModelAmountsReturnNullInsteadOfUnderstatedTotals() {
        val usageJson = JSONObject("""{"period_days":7}""")
        val modelsJson =
            JSONObject()
                .put("period_days", 7)
                .put(
                    "models",
                    org.json
                        .JSONArray()
                        .put(
                            JSONObject()
                                .put("model", "claude-sonnet-4")
                                .put("provider", "anthropic")
                                .put("input_tokens", 1000)
                                .put("output_tokens", 200)
                                .put("estimated_cost", 1.00)
                                .put("actual_cost", 0.80)
                                .put("api_calls", 3),
                        ).put(
                            JSONObject()
                                .put("model", "claude-opus-4")
                                .put("provider", "anthropic")
                                .put("input_tokens", 500)
                                .put("output_tokens", 100),
                        ),
                )
        val snap = projectEnhancedAnalytics(7, usageJson, modelsJson)
        val provider = snap.providers.single()

        assertEquals(1500L, snap.inputTokens)
        assertEquals(300L, snap.outputTokens)
        assertNull("Partial missing estimated cost must not report $1.00", snap.estimatedCostUsd)
        assertNull("Partial missing actual cost must not report $0.80", snap.actualCostUsd)
        assertNull("Partial missing api_calls must not report 3", snap.totalApiCalls)
        assertNull("Provider partial missing estimated cost must be null", provider.estimatedCostUsd)
        assertNull("Provider partial missing actual cost must be null", provider.actualCostUsd)
        assertNull("Provider partial missing api_calls must be null", provider.apiCalls)
        assertEquals("暂无", formatNullableUsdCost(snap.estimatedCostUsd))
        assertEquals("暂无", formatNullableUsdCost(provider.estimatedCostUsd))
    }

    @Test
    fun contextBreakdownAndStatsWireLiveMetricsToStatusBarEndToEnd() {
        val sprint = OfflineComposerFixture().controller("acct-live")
        val statusBar =
            ChatStatusBarConfig()
                .toggleVisibility(ChatStatusBarMetric.TOKENS_IO)
                .toggleVisibility(ChatStatusBarMetric.SESSION_COST)
                .toggleVisibility(ChatStatusBarMetric.CACHE_HIT_RATE)
                .toggleVisibility(ChatStatusBarMetric.CONTEXT_OCCUPANCY)
                .copy(maxPortraitSlots = 4)

        val breakdown =
            JSONObject(
                """{"context_used":40000,"context_max":200000,"model":"claude-sonnet-4","context_estimated":true}""",
            )
        val stats =
            JSONObject()
                .put("profile", "spoofed")
                .put("prompt_tokens", 3000)
                .put("completion_tokens", 1000)
                .put("cached_tokens", 1000)
                .put("reasoning_tokens", 250)
                .put("estimated_cost_usd", 0.18)
                .put("settled_cost_usd", 0.12)
                .put("cache_hit_rate", 0.42)
                .put("tokens_per_s", 51.2)
        val summary = projectContextBreakdownAndStats(breakdown, stats)
        assertNotNull(summary.liveMetrics)
        val live =
            resolveActiveChatLiveMetrics(
                activeChatProfile = "work",
                primaryBot = "default",
                activeParamState = SessionParameterState(promptCacheHitPercent = 10),
                activeContextSummary = summary,
                sprint = sprint,
                includeCatalogFallback = false,
                defaultProfileFallback = null,
            )

        assertEquals("work", live.activeProfile)
        assertEquals("claude-sonnet-4", live.model)
        assertEquals(3000L, live.inputTokens)
        assertEquals(1000L, live.outputTokens)
        assertEquals(1000L, live.cacheReadTokens)
        assertEquals(250L, live.reasoningTokens)
        assertEquals(0.42, live.cacheHitRate ?: -1.0, 0.0001)
        assertEquals(0.18, live.estimatedCostUsd ?: -1.0, 0.0001)
        assertEquals(0.12, live.actualCostUsd ?: -1.0, 0.0001)
        assertEquals(51.2, live.tokensPerSecond ?: -1.0, 0.01)
        assertEquals(
            listOf(
                ChatStatusBarMetric.CONTEXT_OCCUPANCY,
                ChatStatusBarMetric.SESSION_COST,
                ChatStatusBarMetric.CACHE_HIT_RATE,
                ChatStatusBarMetric.TOKENS_IO,
            ),
            statusBar.liveItems(live, modelPicker = false),
        )
        assertEquals("入 3.0K / 出 1.0K", formatChatStatusBarChip(ChatStatusBarMetric.TOKENS_IO, live))
        assertEquals("实结 $0.12", formatChatStatusBarChip(ChatStatusBarMetric.SESSION_COST, live))
        assertEquals("缓存 42.0%", formatChatStatusBarChip(ChatStatusBarMetric.CACHE_HIT_RATE, live))
        assertEquals("上下文 ≈20.0%", formatChatStatusBarChip(ChatStatusBarMetric.CONTEXT_OCCUPANCY, live))

        // Estimated-only vs explicit settled zero vs cost_usd fallback
        val estimatedOnly =
            resolveActiveChatLiveMetrics(
                activeChatProfile = "work",
                primaryBot = null,
                activeParamState = SessionParameterState(promptCacheHitPercent = 35),
                activeContextSummary =
                    projectContextBreakdownAndStats(
                        breakdown = null,
                        stats = JSONObject("""{"input_tokens":1200,"estimated_cost_usd":0.09}"""),
                    ),
                sprint = sprint,
                includeCatalogFallback = false,
                defaultProfileFallback = null,
            )
        assertEquals(1200L, estimatedOnly.inputTokens)
        assertNull(estimatedOnly.outputTokens)
        assertNull(estimatedOnly.actualCostUsd)
        assertEquals(0.35, estimatedOnly.cacheHitRate ?: -1.0, 0.0001)
        assertEquals("入 1.2K / 出 暂无", formatChatStatusBarChip(ChatStatusBarMetric.TOKENS_IO, estimatedOnly))
        assertEquals("估算 $0.09", formatChatStatusBarChip(ChatStatusBarMetric.SESSION_COST, estimatedOnly))

        val settledZero =
            resolveActiveChatLiveMetrics(
                activeChatProfile = "work",
                primaryBot = null,
                activeParamState = SessionParameterState(promptCacheHitPercent = 75),
                activeContextSummary =
                    projectContextBreakdownAndStats(
                        breakdown = null,
                        stats =
                            JSONObject(
                                """{"input_tokens":0,"output_tokens":0,"estimated_cost":0.15,""" +
                                    """"actual_cost":0.0,"cache_hit_rate":0.0}""",
                            ),
                    ),
                sprint = sprint,
                includeCatalogFallback = false,
                defaultProfileFallback = null,
            )
        assertEquals("入 0 / 出 0", formatChatStatusBarChip(ChatStatusBarMetric.TOKENS_IO, settledZero))
        assertEquals("实结 $0.00", formatChatStatusBarChip(ChatStatusBarMetric.SESSION_COST, settledZero))
        assertEquals("缓存 0.0%", formatChatStatusBarChip(ChatStatusBarMetric.CACHE_HIT_RATE, settledZero))

        val costUsdEstimated =
            resolveActiveChatLiveMetrics(
                activeChatProfile = "work",
                primaryBot = null,
                activeParamState = null,
                activeContextSummary =
                    projectContextBreakdownAndStats(
                        breakdown = null,
                        stats = JSONObject("""{"cost_usd":0.04}"""),
                    ),
                sprint = sprint,
                includeCatalogFallback = false,
                defaultProfileFallback = null,
            )
        assertEquals(0.04, costUsdEstimated.estimatedCostUsd ?: -1.0, 0.0001)
        assertNull(costUsdEstimated.actualCostUsd)
        assertEquals("估算 $0.04", formatChatStatusBarChip(ChatStatusBarMetric.SESSION_COST, costUsdEstimated))

        val estimatedBeatsCostUsd =
            resolveActiveChatLiveMetrics(
                activeChatProfile = "work",
                primaryBot = null,
                activeParamState = null,
                activeContextSummary =
                    projectContextBreakdownAndStats(
                        breakdown = null,
                        stats = JSONObject("""{"estimated_cost_usd":0.09,"cost_usd":0.04}"""),
                    ),
                sprint = sprint,
                includeCatalogFallback = false,
                defaultProfileFallback = null,
            )
        assertEquals(0.09, estimatedBeatsCostUsd.estimatedCostUsd ?: -1.0, 0.0001)
        assertNull(estimatedBeatsCostUsd.actualCostUsd)
        assertEquals("估算 $0.09", formatChatStatusBarChip(ChatStatusBarMetric.SESSION_COST, estimatedBeatsCostUsd))

        val settledBeatsEstimatedAndCostUsd =
            resolveActiveChatLiveMetrics(
                activeChatProfile = "work",
                primaryBot = null,
                activeParamState = null,
                activeContextSummary =
                    projectContextBreakdownAndStats(
                        breakdown = null,
                        stats = JSONObject("""{"estimated_cost_usd":0.18,"cost_usd":0.15,"settled_cost_usd":0.11}"""),
                    ),
                sprint = sprint,
                includeCatalogFallback = false,
                defaultProfileFallback = null,
            )
        assertEquals(0.18, settledBeatsEstimatedAndCostUsd.estimatedCostUsd ?: -1.0, 0.0001)
        assertEquals(0.11, settledBeatsEstimatedAndCostUsd.actualCostUsd ?: -1.0, 0.0001)
        assertEquals("实结 $0.11", formatChatStatusBarChip(ChatStatusBarMetric.SESSION_COST, settledBeatsEstimatedAndCostUsd))
    }

    @Test
    fun invalidLiveStatsStayNullAndContextOccupancyNeverMixesSources() {
        val sprint = OfflineComposerFixture().controller("acct-guard")
        val statusBar =
            ChatStatusBarConfig()
                .toggleVisibility(ChatStatusBarMetric.TOKENS_IO)
                .toggleVisibility(ChatStatusBarMetric.SESSION_COST)
                .toggleVisibility(ChatStatusBarMetric.CACHE_HIT_RATE)
                .toggleVisibility(ChatStatusBarMetric.CONTEXT_OCCUPANCY)

        val invalidStats =
            JSONObject()
                .put("input_tokens", -1)
                .put("output_tokens", "NaN")
                .put("reasoning_tokens", "Infinity")
                .put("estimated_cost", -0.2)
                .put("actual_cost", JSONObject.NULL)
                .put("cache_hit_rate", -0.5)
                .put("tokens_per_s", -12.0)
        val invalidSummary = projectContextBreakdownAndStats(breakdown = null, stats = invalidStats)
        val invalidLive =
            resolveActiveChatLiveMetrics(
                activeChatProfile = "work",
                primaryBot = null,
                activeParamState = null,
                activeContextSummary = invalidSummary,
                sprint = sprint,
                includeCatalogFallback = false,
                defaultProfileFallback = null,
            )
        assertNull(invalidLive.inputTokens)
        assertNull(invalidLive.outputTokens)
        assertNull(invalidLive.reasoningTokens)
        assertNull(invalidLive.estimatedCostUsd)
        assertNull(invalidLive.actualCostUsd)
        assertNull(invalidLive.cacheHitRate)
        assertNull(invalidLive.tokensPerSecond)
        assertTrue(statusBar.liveItems(invalidLive, modelPicker = false).isEmpty())
        assertEquals("Token 暂无", formatChatStatusBarChip(ChatStatusBarMetric.TOKENS_IO, invalidLive))
        assertEquals("费用 暂无", formatChatStatusBarChip(ChatStatusBarMetric.SESSION_COST, invalidLive))

        val overflowLive =
            resolveActiveChatLiveMetrics(
                activeChatProfile = "work",
                primaryBot = null,
                activeParamState = null,
                activeContextSummary =
                    projectContextBreakdownAndStats(
                        breakdown = null,
                        stats =
                            JSONObject()
                                .put("input_tokens", 1e20)
                                .put("output_tokens", 1e20),
                    ),
                sprint = sprint,
                includeCatalogFallback = false,
                defaultProfileFallback = null,
            )
        assertNull(overflowLive.inputTokens)
        assertNull(overflowLive.outputTokens)
        assertTrue(statusBar.liveItems(overflowLive, modelPicker = false).isEmpty())

        // Partial breakdown must never borrow missing context field from stats
        val usedOnlyBreakdown =
            resolveActiveChatLiveMetrics(
                activeChatProfile = "work",
                primaryBot = null,
                activeParamState = null,
                activeContextSummary =
                    projectContextBreakdownAndStats(
                        breakdown = JSONObject("""{"context_used":500}"""),
                        stats = JSONObject("""{"context_window_tokens":2000,"input_tokens":100}"""),
                    ),
                sprint = sprint,
                includeCatalogFallback = false,
                defaultProfileFallback = null,
            )
        assertEquals(500L, usedOnlyBreakdown.contextUsedTokens)
        assertNull(usedOnlyBreakdown.contextWindowTokens)
        assertNull(usedOnlyBreakdown.contextOccupancyFraction)
        assertEquals(100L, usedOnlyBreakdown.inputTokens)

        val maxOnlyBreakdown =
            resolveActiveChatLiveMetrics(
                activeChatProfile = "work",
                primaryBot = null,
                activeParamState = null,
                activeContextSummary =
                    projectContextBreakdownAndStats(
                        breakdown = JSONObject("""{"context_max":2000}"""),
                        stats = JSONObject("""{"context_used_tokens":500}"""),
                    ),
                sprint = sprint,
                includeCatalogFallback = false,
                defaultProfileFallback = null,
            )
        assertNull(maxOnlyBreakdown.contextUsedTokens)
        assertEquals(2000L, maxOnlyBreakdown.contextWindowTokens)
        assertNull(maxOnlyBreakdown.contextOccupancyFraction)

        val statsOnlyContext =
            resolveActiveChatLiveMetrics(
                activeChatProfile = "work",
                primaryBot = null,
                activeParamState = null,
                activeContextSummary =
                    projectContextBreakdownAndStats(
                        breakdown = null,
                        stats = JSONObject("""{"context_used_tokens":500,"context_window_tokens":2000}"""),
                    ),
                sprint = sprint,
                includeCatalogFallback = false,
                defaultProfileFallback = null,
            )
        assertNull(statsOnlyContext.contextUsedTokens)
        assertNull(statsOnlyContext.contextWindowTokens)
        assertNull(statsOnlyContext.contextOccupancyFraction)
    }
}
