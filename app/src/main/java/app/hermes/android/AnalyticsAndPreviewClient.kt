package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.concurrent.TimeUnit

private const val MAX_ANALYTICS_HTTP_BYTES: Long = 1024L * 1024L

private val analyticsSkippedKeys: Set<String> =
    setOf(
        "api_key",
        "key_env",
        "credentials",
        "billing",
        "payment",
        "config_raw",
        "raw_config",
        "cwd",
        "file_path",
        "host_path",
        "workspace_path",
    )

private val githubOwnerPattern = Regex("^[A-Za-z0-9](?:[A-Za-z0-9]|-(?=[A-Za-z0-9])){0,38}$")
private val githubRepoPattern = Regex("^[A-Za-z0-9._-]{1,100}$")
private val linearWorkspacePattern = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")
private val linearIdentifierPattern = Regex("^[A-Za-z][A-Za-z0-9]{0,9}-[1-9][0-9]{0,9}$")

internal fun isValidGitHubPrParams(
    owner: String,
    repo: String,
    number: Int,
): Boolean =
    githubOwnerPattern.matches(owner) &&
        githubRepoPattern.matches(repo) &&
        repo != "." &&
        repo != ".." &&
        ".." !in repo &&
        number > 0

internal fun isValidLinearIssueParams(
    workspace: String,
    identifier: String,
): Boolean =
    linearWorkspacePattern.matches(workspace) &&
        linearIdentifierPattern.matches(identifier)

private data class UsageInFlightKey(
    val origin: String,
    val accountKey: String,
    val authGeneration: Long,
    val profile: String,
    val queryParams: List<Pair<String, String?>>,
)

private class UsageFlight(
    val deferred: Deferred<JSONObject>,
    var readers: Int = 0,
)

private fun canonicalQueryParams(url: HttpUrl): List<Pair<String, String?>> =
    url.queryParameterNames
        .sorted()
        .flatMap { name ->
            url.queryParameterValues(name).map { value -> name to value }
        }

/**
 * Read-only Analytics & Same-Origin GitHub PR / Linear Issue Proxy client:
 * - Allowed routes ONLY:
 *   `GET /api/analytics/usage`, `GET /api/analytics/models`,
 *   `GET /api/git/github-pr`, `GET /api/linear/issue`.
 * - NEVER calls `/api/config/raw`, other `/api/git/` host-path routes, or third-party hosts directly.
 */
internal class AnalyticsAndPreviewClient(
    private val origin: HttpUrl,
    client: OkHttpClient,
    private val accountKey: String,
    private val capabilityCache: GatewayCapabilityCache,
    private val authGeneration: () -> Long = { 0L },
    private val currentProfile: () -> String? = { null },
    private val flightScope: CoroutineScope? = null,
) {
    init {
        require(origin.isHttps && origin.encodedPath == "/" && origin.query == null && origin.fragment == null)
        require(origin.username.isEmpty() && origin.password.isEmpty())
    }

    private val usageEndpoint = requireNotNull(origin.resolve("/api/analytics/usage"))
    private val modelsEndpoint = requireNotNull(origin.resolve("/api/analytics/models"))
    private val githubPrEndpoint = requireNotNull(origin.resolve("/api/git/github-pr"))
    private val linearIssueEndpoint = requireNotNull(origin.resolve("/api/linear/issue"))
    private val usageInFlightMutex = Mutex()
    private val usageInFlight = HashMap<UsageInFlightKey, UsageFlight>()
    private val http =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()

    private fun validateProfile(profile: String) {
        if (!nativeProfileName.matches(profile) || profile == "all") {
            throw ApiException("无效的 Bot 名称", 400)
        }
        if (profile == "current" && currentProfile() != profile) {
            throw ApiException("Dashboard 将 current 解释为当前 Bot，无法单独定位同名 Bot", 400)
        }
    }

    private fun capKey(
        profile: String,
        endpoint: String,
    ) = GatewayCapabilityKey(
        dashboardOrigin = origin.toString(),
        accountKey = accountKey,
        authGeneration = authGeneration(),
        canonicalProfile = profile,
        connectionGeneration = 0L,
        methodOrEndpoint = endpoint,
    )

    suspend fun fetchAnalytics(
        profile: String,
        days: Int,
        onUsage: (AnalyticsDashboardSnapshot) -> Unit,
    ): CachedProbeResult<AnalyticsDashboardSnapshot> {
        try {
            validateProfile(profile)
        } catch (error: ApiException) {
            return CachedProbeResult.Denied(error.message.orEmpty())
        }
        if (days !in ANALYTICS_PERIOD_DAYS) {
            return CachedProbeResult.Denied("统计时间范围必须在 1 至 365 天之间")
        }
        val usageKey = capKey(profile, "GET /api/analytics/usage")
        val usageProbe = fetchUsageProbe(usageKey, profile, days)
        val usageJson =
            when (usageProbe) {
                is CachedProbeResult.Available -> usageProbe.value
                CachedProbeResult.Unsupported -> return CachedProbeResult.Unsupported
                is CachedProbeResult.Denied -> return usageProbe
                is CachedProbeResult.ResourceUnavailable -> return usageProbe
                is CachedProbeResult.TransientFailure -> return usageProbe
            }
        if (usageJson.has("period_days") && usageJson.nativeInteger("period_days") != days.toLong()) {
            return CachedProbeResult.TransientFailure(ApiException("统计时段不匹配", 502))
        }
        val usage = projectAnalyticsDashboard(days, usageJson)
        // The standard endpoint already supplies a by-model summary. Never hold
        // the totals and trend hostage to provider metadata on the detail endpoint.
        if (!usage.hasUsage() || usageJson.has("models")) return CachedProbeResult.Available(usage)
        onUsage(usage)
        val modelsKey = capKey(profile, "GET /api/analytics/models")
        val modelsProbe =
            capabilityCache.probeHttpOnce(modelsKey, resourceScoped = false) {
                val url =
                    modelsEndpoint
                        .newBuilder()
                        .addQueryParameter("days", days.toString())
                        .addQueryParameter("profile", profile)
                        .build()
                executeStrictGetObject(url, profile)
            }
        val detail =
            (modelsProbe as? CachedProbeResult.Available)
                ?.value
                ?.takeIf { !it.has("period_days") || it.nativeInteger("period_days") == days.toLong() }
        return CachedProbeResult.Available(if (detail == null) usage else projectAnalyticsDashboard(days, usageJson, detail))
    }

    /**
     * Fetches the full Section T enhanced analytics snapshot combining `/api/analytics/usage` and
     * `/api/analytics/models` while strictly preserving `null` (never fabricating `0`) for absent
     * fields, separating estimated vs actual/settled cost, and deriving cache hit rate & breakdowns.
     */
    suspend fun fetchEnhancedAnalytics(
        profile: String,
        days: Int,
        agentLabel: String = profile,
        onUsage: (EnhancedAnalyticsSnapshot) -> Unit = {},
    ): CachedProbeResult<EnhancedAnalyticsSnapshot> {
        try {
            validateProfile(profile)
        } catch (error: ApiException) {
            return CachedProbeResult.Denied(error.message.orEmpty())
        }
        if (days !in ANALYTICS_PERIOD_DAYS) {
            return CachedProbeResult.Denied("统计时间范围必须在 1 至 365 天之间")
        }
        val usageKey = capKey(profile, "GET /api/analytics/usage")
        val usageProbe = fetchUsageProbe(usageKey, profile, days)
        val usageJson =
            when (usageProbe) {
                is CachedProbeResult.Available -> usageProbe.value
                CachedProbeResult.Unsupported -> return CachedProbeResult.Unsupported
                is CachedProbeResult.Denied -> return usageProbe
                is CachedProbeResult.ResourceUnavailable -> return usageProbe
                is CachedProbeResult.TransientFailure -> return usageProbe
            }
        if (usageJson.has("period_days") && usageJson.nativeInteger("period_days") != days.toLong()) {
            return CachedProbeResult.TransientFailure(ApiException("统计时段不匹配", 502))
        }
        val partial = projectEnhancedAnalytics(days, usageJson, modelsJson = null, profile = profile, agentLabel = agentLabel)
        onUsage(partial)
        val modelsKey = capKey(profile, "GET /api/analytics/models")
        val modelsProbe =
            capabilityCache.probeHttpOnce(modelsKey, resourceScoped = false) {
                val url =
                    modelsEndpoint
                        .newBuilder()
                        .addQueryParameter("days", days.toString())
                        .addQueryParameter("profile", profile)
                        .build()
                executeStrictGetObject(url, profile)
            }
        val detail =
            (modelsProbe as? CachedProbeResult.Available)
                ?.value
                ?.takeIf { !it.has("period_days") || it.nativeInteger("period_days") == days.toLong() }
        return CachedProbeResult.Available(
            if (detail == null) partial else projectEnhancedAnalytics(days, usageJson, detail, profile = profile, agentLabel = agentLabel),
        )
    }

    private suspend fun fetchUsageProbe(
        usageKey: GatewayCapabilityKey,
        profile: String,
        days: Int,
    ): CachedProbeResult<JSONObject> =
        capabilityCache.probeHttpOnce(usageKey, resourceScoped = false) {
            val url =
                usageEndpoint
                    .newBuilder()
                    .addQueryParameter("days", days.toString())
                    .addQueryParameter("profile", profile)
                    .build()
            executeUsageSingleFlight(usageKey, profile, url)
        }

    private fun ensureUsageAuthorityValid(
        usageKey: GatewayCapabilityKey,
        profile: String,
    ) {
        if (authGeneration() != usageKey.authGeneration) {
            throw CancellationException("analytics auth generation changed")
        }
        validateProfile(profile)
    }

    private suspend fun executeUsageSingleFlight(
        usageKey: GatewayCapabilityKey,
        profile: String,
        url: HttpUrl,
    ): JSONObject {
        val flightKey =
            UsageInFlightKey(
                origin = usageKey.dashboardOrigin,
                accountKey = usageKey.accountKey,
                authGeneration = usageKey.authGeneration,
                profile = profile,
                queryParams = canonicalQueryParams(url),
            )
        val sharedScope = flightScope
        if (sharedScope != null) {
            return executeSharedUsageSingleFlight(sharedScope, flightKey, usageKey, profile, url)
        }
        while (true) {
            currentCoroutineContext().ensureActive()
            ensureUsageAuthorityValid(usageKey, profile)
            val owned = CompletableDeferred<JSONObject>()
            val (flight, isLeader) =
                usageInFlightMutex.withLock {
                    currentCoroutineContext().ensureActive()
                    ensureUsageAuthorityValid(usageKey, profile)
                    val current = usageInFlight[flightKey]
                    if (current != null) {
                        current to false
                    } else {
                        UsageFlight(owned).also { usageInFlight[flightKey] = it } to true
                    }
                }
            if (!isLeader) {
                val result =
                    try {
                        flight.deferred.await()
                    } catch (_: CancellationException) {
                        // Propagate only if this waiter was cancelled or authority changed; if the
                        // leader was cancelled while this waiter remains active, loop to elect a
                        // fresh leader.
                        currentCoroutineContext().ensureActive()
                        ensureUsageAuthorityValid(usageKey, profile)
                        continue
                    }
                currentCoroutineContext().ensureActive()
                ensureUsageAuthorityValid(usageKey, profile)
                return result
            }
            try {
                val result = executeStrictGetObject(url, profile)
                withContext(NonCancellable) {
                    usageInFlightMutex.withLock {
                        if (usageInFlight[flightKey] === flight) {
                            usageInFlight.remove(flightKey)
                        }
                    }
                    owned.complete(result)
                }
                currentCoroutineContext().ensureActive()
                ensureUsageAuthorityValid(usageKey, profile)
                return result
            } catch (error: Throwable) {
                withContext(NonCancellable) {
                    usageInFlightMutex.withLock {
                        if (usageInFlight[flightKey] === flight) {
                            usageInFlight.remove(flightKey)
                        }
                    }
                    owned.completeExceptionally(error)
                }
                throw error
            }
        }
    }

    private suspend fun executeSharedUsageSingleFlight(
        scope: CoroutineScope,
        flightKey: UsageInFlightKey,
        usageKey: GatewayCapabilityKey,
        profile: String,
        url: HttpUrl,
    ): JSONObject {
        currentCoroutineContext().ensureActive()
        ensureUsageAuthorityValid(usageKey, profile)
        val flight =
            usageInFlightMutex.withLock {
                currentCoroutineContext().ensureActive()
                ensureUsageAuthorityValid(usageKey, profile)
                val existing = usageInFlight[flightKey]
                val selected =
                    if (existing != null && !existing.deferred.isCompleted) {
                        existing
                    } else {
                        existing?.deferred?.cancel()
                        val task =
                            scope.async(start = CoroutineStart.LAZY) {
                                executeStrictGetObject(url, profile)
                            }
                        UsageFlight(task).also { usageInFlight[flightKey] = it }
                    }
                selected.readers++
                selected
            }
        return try {
            val result = flight.deferred.await()
            currentCoroutineContext().ensureActive()
            ensureUsageAuthorityValid(usageKey, profile)
            result
        } finally {
            withContext(NonCancellable) {
                usageInFlightMutex.withLock {
                    flight.readers--
                    val isCurrentEntry = usageInFlight[flightKey] === flight
                    if (flight.readers == 0) {
                        if (isCurrentEntry) {
                            usageInFlight.remove(flightKey)
                        }
                        flight.deferred.cancel()
                    } else if (isCurrentEntry && flight.deferred.isCompleted) {
                        usageInFlight.remove(flightKey)
                    }
                }
            }
        }
    }

    /** Only explicit requests pass the current profile and the specific resource, never the source message. */
    suspend fun fetchExternalPreview(
        profile: String,
        ref: ExternalPreviewRef,
        guard: () -> Unit,
    ): ExternalIssuePreviewData {
        guard()
        validateProfile(profile)
        require(parseExternalPreviewUrl(ref.canonicalUrl) == ref)
        val url =
            when (ref) {
                is ExternalPreviewRef.GitHubPr ->
                    githubPrEndpoint
                        .newBuilder()
                        .addQueryParameter("owner", ref.owner)
                        .addQueryParameter("repo", ref.repo)
                        .addQueryParameter("number", ref.number.toString())
                is ExternalPreviewRef.LinearIssue ->
                    linearIssueEndpoint
                        .newBuilder()
                        .addQueryParameter("workspace", ref.workspace)
                        .addQueryParameter("identifier", ref.identifier)
            }.addQueryParameter("profile", profile).build()
        val json = executeStrictGetObject(url, profile, guard)
        guard()
        val data =
            when (ref) {
                is ExternalPreviewRef.GitHubPr ->
                    projectGitHubPrPreview(json, ref.owner, ref.repo, ref.number, requireIdentity = true)
                        ?.let { ExternalIssuePreviewData.GitHub(it) }
                is ExternalPreviewRef.LinearIssue ->
                    projectLinearIssuePreview(json, ref.workspace, ref.identifier)
                        ?.let { ExternalIssuePreviewData.Linear(it) }
            }
        return data?.takeIf { it.cacheKey == ref.cacheKey && it.url == ref.canonicalUrl }
            ?: throw ApiException("无法核对链接预览。", 502)
    }

    private suspend fun executeStrictGetObject(
        url: HttpUrl,
        expectedProfile: String,
        guard: (() -> Unit)? = null,
    ): JSONObject {
        guard?.invoke()
        val request =
            Request
                .Builder()
                .url(url)
                .apply { if (guard != null) tag(NativeWriteGuard::class.java, NativeWriteGuard(guard)) }
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .get()
                .build()
        return http
            .newCall(request)
            .awaitResponse(
                onFailure = { ApiException("网络或服务暂不可用", retryable = true) },
            ) { response ->
                try {
                    if (!response.isSuccessful) {
                        throw ApiException(
                            httpMessage(response.code),
                            httpCode = response.code,
                            retryable = response.code == 429 || (response.code in 500..599 && response.code != 501),
                        )
                    }
                    val source = response.body.source()
                    val tooLarge =
                        response.body.contentLength() > MAX_ANALYTICS_HTTP_BYTES ||
                            source.request(MAX_ANALYTICS_HTTP_BYTES + 1)
                    if (tooLarge) {
                        throw ApiException("统计或摘要数据超过 1 MiB 上限", 503, retryable = true)
                    }
                    val raw =
                        Charsets.UTF_8
                            .newDecoder()
                            .decode(ByteBuffer.wrap(source.readByteArray()))
                            .toString()
                    val obj =
                        StrictJsonReader(raw, skipKeys = analyticsSkippedKeys).read() as? JSONObject
                            ?: throw ApiException("服务器返回的数据格式无效", 502)
                    if (obj.has("profile") && !obj.isNull("profile") && obj.opt("profile") != expectedProfile) {
                        throw ApiException("返回数据与所选 Bot 不一致", 502)
                    }
                    obj
                } catch (error: ApiException) {
                    throw error
                } catch (error: Exception) {
                    when (error) {
                        is JSONException,
                        is IllegalArgumentException,
                        is CharacterCodingException,
                        -> throw ApiException("服务器返回的数据格式无效", 502)
                        is IOException -> throw ApiException("读取服务器响应失败", 503, retryable = true)
                        else -> throw error
                    }
                }
            }
    }
}

internal fun projectAnalyticsDashboard(
    periodDays: Int,
    usageJson: JSONObject,
    modelsJson: JSONObject? = null,
): AnalyticsDashboardSnapshot {
    val totals = usageJson.optJSONObject("totals") ?: usageJson
    val dailyArr = usageJson.optJSONArray("daily")
    val daily =
        buildList {
            if (dailyArr != null) {
                for (index in 0 until dailyArr.length()) {
                    val row = dailyArr.optJSONObject(index) ?: continue
                    val dayLabel =
                        (row.opt("day") as? String)?.trim()
                            ?: (row.opt("date") as? String)?.trim()
                            ?: (row.opt("label") as? String)?.trim()
                            ?: continue
                    if (dayLabel.isEmpty()) continue
                    val input = row.nonNegLong("input_tokens")
                    val output = row.nonNegLong("output_tokens")
                    val cost = row.nonNegDouble("estimated_cost", "estimated_cost_usd", "cost_usd", "cost")
                    add(DailyUsagePoint(dayLabel = dayLabel.take(32), inputTokens = input, outputTokens = output, estimatedCostUsd = cost))
                }
            }
        }
    val modelsArr =
        modelsJson?.optJSONArray("models")
            ?: usageJson.optJSONArray("models")
            ?: usageJson.optJSONArray("by_model")
    val models =
        buildList {
            if (modelsArr != null) {
                for (index in 0 until modelsArr.length()) {
                    val row = modelsArr.optJSONObject(index) ?: continue
                    val model = (row.opt("model") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    val provider = (row.opt("provider") as? String)?.trim().orEmpty()
                    val tokensObj = row.optJSONObject("tokens")
                    val input = tokensObj?.optNonNegLong("input", "input_tokens") ?: row.nonNegLong("input_tokens")
                    val output = tokensObj?.optNonNegLong("output", "output_tokens") ?: row.nonNegLong("output_tokens")
                    val cacheRead = tokensObj?.optNonNegLong("cache_read", "cache_read_tokens") ?: row.nonNegLong("cache_read_tokens")
                    val apiCalls = row.nonNegInt("api_calls", "calls")
                    val toolCalls = row.nonNegInt("tool_calls")
                    val costsObj = row.optJSONObject("costs")
                    val costUsd =
                        costsObj?.optNonNegDouble("total_usd", "estimated_usd", "usd")
                            ?: row.nonNegDouble("estimated_cost", "estimated_cost_usd", "cost_usd", "cost")
                    add(
                        ModelUsageBreakdown(
                            model = model.take(160),
                            provider = provider.take(80),
                            inputTokens = input,
                            outputTokens = output,
                            cacheReadTokens = cacheRead,
                            apiCalls = apiCalls,
                            toolCalls = toolCalls,
                            estimatedCostUsd = costUsd,
                        ),
                    )
                }
            }
        }
    val topTools = projectNameCountList(usageJson.opt("tools"))
    val topSkills = projectNameCountList(usageJson.optJSONObject("skills")?.optJSONArray("top_skills") ?: usageJson.opt("skills"))
    val input = totals.optNonNegLong("total_input", "input_tokens")
    val output = totals.optNonNegLong("total_output", "output_tokens")
    val totalTokens =
        totals.optNonNegLong("total_tokens")
            ?: if (input != null || output != null) (input ?: 0L) + (output ?: 0L) else daily.sumOf { it.inputTokens + it.outputTokens }
    val totalCostUsd =
        totals.optNonNegDouble("total_estimated_cost", "estimated_cost_usd", "total_cost_usd", "cost_usd")
            ?: daily.sumOf { it.estimatedCostUsd }
    val totalSessions = totals.nonNegInt("total_sessions", "sessions")
    val apiCalls = totals.optNonNegLong("total_api_calls", "api_calls") ?: models.sumOf { it.apiCalls.toLong() }
    return AnalyticsDashboardSnapshot(
        periodDays = periodDays,
        totalTokens = totalTokens,
        totalCostUsd = totalCostUsd,
        totalSessions = totalSessions,
        totalApiCalls = apiCalls,
        daily = daily,
        models = models,
        topTools = topTools,
        topSkills = topSkills,
        loading = false,
        error = null,
    )
}

private fun projectNameCountList(raw: Any?): List<Pair<String, Int>> =
    when (raw) {
        is JSONArray ->
            buildList {
                for (index in 0 until raw.length()) {
                    val row = raw.optJSONObject(index) ?: continue
                    val name = (row.opt("name") ?: row.opt("tool") ?: row.opt("skill")) as? String ?: continue
                    if (name.isBlank()) continue
                    val count = row.nonNegInt("total_count", "count", "calls", "uses")
                    add(name.trim().take(80) to count)
                }
            }
        is JSONObject ->
            raw
                .keys()
                .asSequence()
                .mapNotNull { key ->
                    val count = raw.nativeInteger(key)?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt() ?: return@mapNotNull null
                    key
                        .trim()
                        .takeIf { it.isNotEmpty() }
                        ?.take(80)
                        ?.let { it to count }
                }.sortedByDescending { it.second }
                .take(30)
                .toList()
        else -> emptyList()
    }

internal fun projectGitHubPrPreview(
    json: JSONObject,
    owner: String,
    repo: String,
    number: Int,
    requireIdentity: Boolean = false,
): GitHubPrPreview? {
    if (!isValidGitHubPrParams(owner, repo, number)) return null
    val row = json.optJSONObject("pr") ?: json.optJSONObject("pull_request") ?: json
    if ((requireIdentity || row.has("owner")) && !owner.equals(row.opt("owner") as? String, ignoreCase = true)) return null
    if ((requireIdentity || row.has("repo")) && !repo.equals(row.opt("repo") as? String, ignoreCase = true)) return null
    if ((requireIdentity || row.has("number")) && row.nativeInteger("number") != number.toLong()) return null
    val title = sanitizeFreeTextHostPaths((row.opt("title") as? String).orEmpty()).take(240)
    if (title.isEmpty()) return null
    val merged = row.opt("merged") == true
    val rawState = (row.opt("state") as? String)?.trim()?.lowercase().orEmpty()
    val state =
        when {
            merged || rawState == "merged" -> "merged"
            rawState == "closed" -> "closed"
            rawState == "open" -> "open"
            else -> "未知"
        }
    val draft = row.opt("draft") == true
    val rawHeadRef =
        (row.opt("head_ref") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: (row.opt("headRef") as? String)?.trim().orEmpty()
    val headRef = rawHeadRef.take(120)
    val rawBaseRef =
        (row.opt("base_ref") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: (row.opt("baseRef") as? String)?.trim().orEmpty()
    val baseRef = rawBaseRef.take(120)
    val author = (row.opt("author") as? String)?.trim().orEmpty().take(80)
    val additions = row.nativeInteger("additions")?.takeIf { it >= 0L }?.toInt()
    val deletions = row.nativeInteger("deletions")?.takeIf { it >= 0L }?.toInt()
    val changedFiles =
        (row.nativeInteger("changed_files") ?: row.nativeInteger("changedFiles"))?.takeIf { it >= 0L }?.toInt()
    val rawBody = (row.opt("body_excerpt") as? String) ?: (row.opt("bodyExcerpt") as? String) ?: (row.opt("body") as? String) ?: ""
    val bodyExcerpt = sanitizeFreeTextHostPaths(rawBody).take(600)
    val safeUrl = "https://github.com/$owner/$repo/pull/$number"
    if (row.has("url")) {
        val given = parseExternalPreviewUrl(row.opt("url") as? String ?: return null) ?: return null
        if (!safeUrl.equals(given.canonicalUrl, ignoreCase = true)) return null
    }
    return GitHubPrPreview(
        owner = owner,
        repo = repo,
        number = number,
        title = title,
        state = state,
        draft = draft,
        headRef = headRef,
        baseRef = baseRef,
        author = author,
        additions = additions,
        deletions = deletions,
        changedFiles = changedFiles,
        bodyExcerpt = bodyExcerpt,
        url = safeUrl,
    )
}

internal fun projectLinearIssuePreview(
    json: JSONObject,
    workspace: String,
    identifier: String,
): LinearIssuePreview? {
    if (!isValidLinearIssueParams(workspace, identifier)) return null
    val row = json.optJSONObject("issue") ?: json
    if (!workspace.equals(row.opt("workspace") as? String, ignoreCase = true) ||
        !identifier.equals(row.opt("identifier") as? String, ignoreCase = true)
    ) {
        return null
    }
    val title = sanitizeFreeTextHostPaths((row.opt("title") as? String).orEmpty()).take(240)
    if (title.isEmpty()) return null
    val stateName =
        (row.opt("state_name") as? String)?.trim()
            ?: (row.opt("stateName") as? String)?.trim()
            ?: (row.optJSONObject("state")?.opt("name") as? String)?.trim()
            ?: ""
    val stateType =
        (row.opt("state_type") as? String)?.trim()
            ?: (row.opt("stateType") as? String)?.trim()
            ?: (row.optJSONObject("state")?.opt("type") as? String)?.trim()
            ?: ""
    val stateColor =
        (row.opt("state_color") as? String)?.trim()
            ?: (row.opt("stateColor") as? String)?.trim()
            ?: (row.optJSONObject("state")?.opt("color") as? String)?.trim()
            ?: ""
    val priorityLabel =
        (row.opt("priority_label") as? String)?.trim()
            ?: (row.opt("priorityLabel") as? String)?.trim()
            ?: ""
    val assignee =
        (row.opt("assignee") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: (row.optJSONObject("assignee")?.opt("name") as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val teamName =
        (row.opt("team_name") as? String)?.trim()
            ?: (row.opt("teamName") as? String)?.trim()
            ?: (row.optJSONObject("team")?.opt("name") as? String)?.trim()
            ?: ""
    val labelsArr = row.optJSONArray("labels")
    val labels =
        buildList {
            if (labelsArr != null) {
                for (index in 0 until labelsArr.length()) {
                    val label =
                        when (val entry = labelsArr.opt(index)) {
                            is String -> entry.trim()
                            is JSONObject -> (entry.opt("name") as? String)?.trim().orEmpty()
                            else -> ""
                        }
                    if (label.isNotEmpty()) add(label.take(40))
                }
            }
        }.distinct().take(10)
    val rawBody = (row.opt("body_excerpt") as? String) ?: (row.opt("bodyExcerpt") as? String) ?: (row.opt("description") as? String) ?: ""
    val bodyExcerpt = sanitizeFreeTextHostPaths(rawBody).take(600)
    val safeUrl = "https://linear.app/$workspace/issue/$identifier"
    if (row.has("url")) {
        val given = parseExternalPreviewUrl(row.opt("url") as? String ?: return null) ?: return null
        if (!safeUrl.equals(given.canonicalUrl, ignoreCase = true)) return null
    }
    return LinearIssuePreview(
        workspace = workspace,
        identifier = identifier,
        title = title,
        stateName = stateName.take(64),
        stateType = stateType.take(40),
        stateColor = stateColor.take(16),
        priorityLabel = priorityLabel.take(40),
        assignee = assignee?.take(80),
        teamName = teamName.take(80),
        labels = labels,
        bodyExcerpt = bodyExcerpt,
        url = safeUrl,
    )
}

private fun JSONObject.optNonNegLong(vararg keys: String): Long? {
    for (key in keys) {
        val value =
            nativeInteger(key)?.takeIf { it >= 0L }
                ?: (opt(key) as? Double)?.takeIf { it.isFinite() && it >= 0.0 }?.toLong()
        if (value != null) return value
    }
    return null
}

private fun JSONObject.nonNegLong(key: String): Long = optNonNegLong(key) ?: 0L

private fun JSONObject.nonNegInt(vararg keys: String): Int {
    for (key in keys) {
        val value = nativeInteger(key)?.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.toInt()
        if (value != null) return value
    }
    return 0
}

private fun JSONObject.optNonNegDouble(vararg keys: String): Double? {
    for (key in keys) {
        val value = (opt(key) as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0.0 }
        if (value != null) return value
    }
    return null
}

private fun JSONObject.nonNegDouble(vararg keys: String): Double = optNonNegDouble(*keys) ?: 0.0

// ── Section T: Enhanced Analytics (Null-Not-Zero, Estimated vs Settled, Multi-Dim & Status Bar) ──

@Immutable
internal data class DailyEnhancedUsagePoint(
    val dayLabel: String,
    val inputTokens: Long?,
    val outputTokens: Long?,
    val cacheReadTokens: Long?,
    val reasoningTokens: Long?,
    val estimatedCostUsd: Double?,
    val actualCostUsd: Double?,
)

@Immutable
internal data class EnhancedModelUsage(
    val model: String,
    val provider: String,
    val inputTokens: Long?,
    val outputTokens: Long?,
    val cacheReadTokens: Long?,
    val reasoningTokens: Long?,
    val cacheHitRate: Double?,
    val estimatedCostUsd: Double?,
    val actualCostUsd: Double?,
    val apiCalls: Int?,
    val toolCalls: Int?,
    val sessions: Int?,
    val avgTokensPerSession: Double?,
    val lastUsedAtEpochSeconds: Double?,
    val contextWindow: Int?,
    val supportsReasoning: Boolean?,
    val supportsVision: Boolean?,
    val supportsTools: Boolean?,
    val avgTokensPerSecond: Double?,
)

@Immutable
internal data class ProviderUsageBreakdown(
    val provider: String,
    val inputTokens: Long?,
    val outputTokens: Long?,
    val cacheReadTokens: Long?,
    val reasoningTokens: Long?,
    val cacheHitRate: Double?,
    val estimatedCostUsd: Double?,
    val actualCostUsd: Double?,
    val apiCalls: Int?,
    val modelCount: Int,
)

@Immutable
internal data class AgentUsageBreakdown(
    val profile: String,
    val label: String,
    val totalTokens: Long?,
    val inputTokens: Long?,
    val outputTokens: Long?,
    val cacheReadTokens: Long?,
    val reasoningTokens: Long?,
    val estimatedCostUsd: Double?,
    val actualCostUsd: Double?,
    val sessions: Int?,
    val apiCalls: Long?,
)

@Immutable
internal data class AuxTaskUsageBreakdown(
    val task: String,
    val inputTokens: Long?,
    val outputTokens: Long?,
    val cacheReadTokens: Long?,
    val reasoningTokens: Long?,
    val estimatedCostUsd: Double?,
    val apiCalls: Int?,
)

@Immutable
internal data class SessionLiveMetrics(
    val model: String? = null,
    val activeProfile: String? = null,
    val reasoningEffort: String? = null,
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val cacheReadTokens: Long? = null,
    val reasoningTokens: Long? = null,
    val cacheHitRate: Double? = null,
    val estimatedCostUsd: Double? = null,
    val actualCostUsd: Double? = null,
    val contextUsedTokens: Long? = null,
    val contextWindowTokens: Long? = null,
    val tokensPerSecond: Double? = null,
) {
    val contextOccupancyFraction: Double?
        get() {
            val used = contextUsedTokens ?: return null
            val win = contextWindowTokens ?: return null
            if (win <= 0L) return null
            return (used.toDouble() / win.toDouble()).coerceIn(0.0, 1.0)
        }
}

@Immutable
internal data class EnhancedAnalyticsSnapshot(
    val periodDays: Int = 30,
    val totalTokens: Long? = null,
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val cacheReadTokens: Long? = null,
    val reasoningTokens: Long? = null,
    val cacheHitRate: Double? = null,
    val estimatedCostUsd: Double? = null,
    val actualCostUsd: Double? = null,
    val totalSessions: Int? = null,
    val totalApiCalls: Long? = null,
    val distinctModels: Int? = null,
    val avgTokensPerSecond: Double? = null,
    val contextUsedTokens: Long? = null,
    val contextWindowTokens: Long? = null,
    val daily: List<DailyEnhancedUsagePoint> = emptyList(),
    val models: List<EnhancedModelUsage> = emptyList(),
    val providers: List<ProviderUsageBreakdown> = emptyList(),
    val agents: List<AgentUsageBreakdown> = emptyList(),
    val auxTasks: List<AuxTaskUsageBreakdown> = emptyList(),
    val topTools: List<Pair<String, Int>> = emptyList(),
    val topSkills: List<Pair<String, Int>> = emptyList(),
    val confirmed: Boolean = true,
    val loading: Boolean = false,
    val error: String? = null,
)

internal enum class ChatStatusBarMetric(
    val wireKey: String,
    val label: String,
    val defaultVisible: Boolean,
) {
    MODEL("model", "当前模型", false),
    CONTEXT_OCCUPANCY("context_occupancy", "上下文占用", false),
    GENERATION_SPEED("generation_speed", "生成速度 (tok/s)", false),
    SESSION_COST("session_cost", "费用（估算/结算）", false),
    CACHE_HIT_RATE("cache_hit_rate", "缓存命中率", false),
    REASONING_EFFORT("reasoning_effort", "推理档位", false),
    TOKENS_IO("tokens_io", "输入/输出 Token", false),
    ACTIVE_PROFILE("active_profile", "当前 Agent", false),
}

@Immutable
internal data class ChatStatusBarMetricItem(
    val metric: ChatStatusBarMetric,
    val visible: Boolean,
)

private const val STATUS_BAR_CONFIG_PREF_KEY = "hermes.chat.status_bar.metrics.v2"

@Immutable
internal data class ChatStatusBarConfig(
    val items: List<ChatStatusBarMetricItem> = defaultItems(),
    val maxPortraitSlots: Int = 4,
) {
    fun visibleItems(): List<ChatStatusBarMetric> = items.filter { it.visible }.map { it.metric }

    fun portraitDisplayedItems(): List<ChatStatusBarMetric> = visibleItems().take(maxPortraitSlots.coerceIn(1, 8))

    fun toggleVisibility(metric: ChatStatusBarMetric): ChatStatusBarConfig =
        copy(
            items =
                items.map { item ->
                    if (item.metric == metric) item.copy(visible = !item.visible) else item
                },
        )

    fun move(
        fromIndex: Int,
        toIndex: Int,
    ): ChatStatusBarConfig {
        if (fromIndex !in items.indices || toIndex !in items.indices || fromIndex == toIndex) return this
        val mutable = items.toMutableList()
        val moved = mutable.removeAt(fromIndex)
        mutable.add(toIndex, moved)
        return copy(items = mutable)
    }

    fun moveUp(metric: ChatStatusBarMetric): ChatStatusBarConfig {
        val idx = items.indexOfFirst { it.metric == metric }
        return if (idx > 0) move(idx, idx - 1) else this
    }

    fun moveDown(metric: ChatStatusBarMetric): ChatStatusBarConfig {
        val idx = items.indexOfFirst { it.metric == metric }
        return if (idx in 0 until items.lastIndex) move(idx, idx + 1) else this
    }

    fun toJsonString(): String {
        val arr = JSONArray()
        items.forEach { item ->
            arr.put(JSONObject().put("key", item.metric.wireKey).put("visible", item.visible))
        }
        return JSONObject()
            .put("maxPortraitSlots", maxPortraitSlots)
            .put("items", arr)
            .toString()
    }

    companion object {
        fun defaultItems(): List<ChatStatusBarMetricItem> =
            ChatStatusBarMetric.entries.map { ChatStatusBarMetricItem(it, it.defaultVisible) }

        fun fromJsonString(raw: String?): ChatStatusBarConfig {
            if (raw.isNullOrBlank()) return ChatStatusBarConfig()
            return runCatching {
                val obj = StrictJsonReader(raw).read() as? JSONObject ?: return ChatStatusBarConfig()
                val slots = obj.nativeInteger("maxPortraitSlots")?.toInt()?.coerceIn(1, 8) ?: 4
                val arr = obj.optJSONArray("items")
                val seen = LinkedHashSet<ChatStatusBarMetric>()
                val parsed = ArrayList<ChatStatusBarMetricItem>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val row = arr.optJSONObject(i) ?: continue
                        val key = (row.opt("key") as? String)?.trim() ?: continue
                        val metric = ChatStatusBarMetric.entries.firstOrNull { it.wireKey == key } ?: continue
                        if (seen.add(metric)) {
                            parsed.add(ChatStatusBarMetricItem(metric, row.optBoolean("visible", metric.defaultVisible)))
                        }
                    }
                }
                ChatStatusBarMetric.entries.forEach { metric ->
                    if (seen.add(metric)) parsed.add(ChatStatusBarMetricItem(metric, metric.defaultVisible))
                }
                ChatStatusBarConfig(items = parsed, maxPortraitSlots = slots)
            }.getOrDefault(ChatStatusBarConfig())
        }
    }
}

internal class ChatStatusBarConfigStore(
    private val prefs: SharedPreferences,
    private val scopeKey: String = "",
) {
    private val storageKey: String =
        if (scopeKey.isBlank()) STATUS_BAR_CONFIG_PREF_KEY else "$STATUS_BAR_CONFIG_PREF_KEY.$scopeKey"

    fun load(): ChatStatusBarConfig = ChatStatusBarConfig.fromJsonString(prefs.getString(storageKey, null))

    fun save(config: ChatStatusBarConfig) {
        prefs.edit().putString(storageKey, config.toJsonString()).apply()
    }
}

internal fun computeCacheHitRate(
    inputTokens: Long?,
    cacheReadTokens: Long?,
    explicitRate: Double? = null,
): Double? {
    if (explicitRate != null && explicitRate.isFinite() && explicitRate >= 0.0) {
        return if (explicitRate > 1.0) (explicitRate / 100.0).coerceIn(0.0, 1.0) else explicitRate.coerceIn(0.0, 1.0)
    }
    if (cacheReadTokens == null || inputTokens == null) return null
    val denom = inputTokens + cacheReadTokens
    if (denom <= 0L) return null
    return (cacheReadTokens.toDouble() / denom.toDouble()).coerceIn(0.0, 1.0)
}

internal fun projectEnhancedAnalytics(
    periodDays: Int,
    usageJson: JSONObject,
    modelsJson: JSONObject? = null,
    profile: String = "default",
    agentLabel: String = profile,
): EnhancedAnalyticsSnapshot {
    val totals = modelsJson?.optJSONObject("totals") ?: usageJson.optJSONObject("totals") ?: usageJson
    val usageTotals = usageJson.optJSONObject("totals") ?: usageJson

    val dailyArr = usageJson.optJSONArray("daily")
    val daily =
        buildList {
            if (dailyArr != null) {
                for (i in 0 until dailyArr.length()) {
                    val row = dailyArr.optJSONObject(i) ?: continue
                    val dayLabel =
                        (row.opt("day") as? String)?.trim()
                            ?: (row.opt("date") as? String)?.trim()
                            ?: (row.opt("label") as? String)?.trim()
                            ?: continue
                    if (dayLabel.isEmpty()) continue
                    add(
                        DailyEnhancedUsagePoint(
                            dayLabel = dayLabel.take(32),
                            inputTokens = row.optNonNegLong("input_tokens"),
                            outputTokens = row.optNonNegLong("output_tokens"),
                            cacheReadTokens = row.optNonNegLong("cache_read_tokens", "cache_read"),
                            reasoningTokens = row.optNonNegLong("reasoning_tokens"),
                            estimatedCostUsd = row.optNonNegDouble("estimated_cost", "estimated_cost_usd"),
                            actualCostUsd = row.optNonNegDouble("actual_cost", "actual_cost_usd", "settled_cost", "settled_cost_usd"),
                        ),
                    )
                }
            }
        }

    val modelsArr =
        modelsJson?.optJSONArray("models")
            ?: usageJson.optJSONArray("models")
            ?: usageJson.optJSONArray("by_model")
    val models =
        buildList {
            if (modelsArr != null) {
                for (i in 0 until modelsArr.length()) {
                    val row = modelsArr.optJSONObject(i) ?: continue
                    val model = (row.opt("model") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    val provider =
                        (row.opt("provider") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                            ?: (row.opt("billing_provider") as? String)?.trim().orEmpty()
                    val tokensObj = row.optJSONObject("tokens")
                    val input = tokensObj?.optNonNegLong("input", "input_tokens") ?: row.optNonNegLong("input_tokens")
                    val output = tokensObj?.optNonNegLong("output", "output_tokens") ?: row.optNonNegLong("output_tokens")
                    val cacheRead =
                        tokensObj?.optNonNegLong("cache_read", "cache_read_tokens")
                            ?: row.optNonNegLong("cache_read_tokens", "cache_read")
                    val reasoning =
                        tokensObj?.optNonNegLong("reasoning", "reasoning_tokens")
                            ?: row.optNonNegLong("reasoning_tokens")
                    val costsObj = row.optJSONObject("costs")
                    val estimated =
                        costsObj?.optNonNegDouble("estimated_usd", "total_usd")
                            ?: row.optNonNegDouble("estimated_cost", "estimated_cost_usd")
                    val actual =
                        costsObj?.optNonNegDouble("actual_usd", "settled_usd")
                            ?: row.optNonNegDouble("actual_cost", "actual_cost_usd", "settled_cost", "settled_cost_usd")
                    val caps = row.optJSONObject("capabilities")
                    val explicitHitRate = row.optNonNegDouble("cache_hit_rate")
                    add(
                        EnhancedModelUsage(
                            model = model.take(160),
                            provider = provider.take(80),
                            inputTokens = input,
                            outputTokens = output,
                            cacheReadTokens = cacheRead,
                            reasoningTokens = reasoning,
                            cacheHitRate = computeCacheHitRate(input, cacheRead, explicitHitRate),
                            estimatedCostUsd = estimated,
                            actualCostUsd = actual,
                            apiCalls = row.optNonNegInt("api_calls", "calls"),
                            toolCalls = row.optNonNegInt("tool_calls"),
                            sessions = row.optNonNegInt("sessions"),
                            avgTokensPerSession = row.optNonNegDouble("avg_tokens_per_session"),
                            lastUsedAtEpochSeconds = row.optNonNegDouble("last_used_at"),
                            contextWindow = caps?.optNonNegInt("context_window") ?: row.optNonNegInt("context_window"),
                            supportsReasoning = caps?.optBooleanOrNull("supports_reasoning"),
                            supportsVision = caps?.optBooleanOrNull("supports_vision"),
                            supportsTools = caps?.optBooleanOrNull("supports_tools"),
                            avgTokensPerSecond = row.optNonNegDouble("tokens_per_second", "avg_tokens_per_second", "generation_speed"),
                        ),
                    )
                }
            }
        }

    val byTaskArr = usageJson.optJSONArray("by_task")
    val auxTasks =
        buildList {
            if (byTaskArr != null) {
                for (i in 0 until byTaskArr.length()) {
                    val row = byTaskArr.optJSONObject(i) ?: continue
                    val task = (row.opt("task") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    add(
                        AuxTaskUsageBreakdown(
                            task = task,
                            inputTokens = row.optNonNegLong("input_tokens"),
                            outputTokens = row.optNonNegLong("output_tokens"),
                            cacheReadTokens = row.optNonNegLong("cache_read_tokens"),
                            reasoningTokens = row.optNonNegLong("reasoning_tokens"),
                            estimatedCostUsd = row.optNonNegDouble("estimated_cost", "estimated_cost_usd"),
                            apiCalls = row.optNonNegInt("api_calls", "calls"),
                        ),
                    )
                }
            }
        }

    val input =
        usageTotals.optNonNegLong("total_input", "input_tokens")
            ?: totals.optNonNegLong("total_input", "input_tokens")
            ?: sumAllOrNullLongs(models.map { it.inputTokens })
    val output =
        usageTotals.optNonNegLong("total_output", "output_tokens")
            ?: totals.optNonNegLong("total_output", "output_tokens")
            ?: sumAllOrNullLongs(models.map { it.outputTokens })
    val cacheRead =
        usageTotals.optNonNegLong("total_cache_read", "cache_read_tokens")
            ?: totals.optNonNegLong("total_cache_read", "cache_read_tokens")
            ?: sumAllOrNullLongs(models.map { it.cacheReadTokens })
    val reasoning =
        usageTotals.optNonNegLong("total_reasoning", "reasoning_tokens")
            ?: totals.optNonNegLong("total_reasoning", "reasoning_tokens")
            ?: sumAllOrNullLongs(models.map { it.reasoningTokens })
    val totalTokens =
        usageTotals.optNonNegLong("total_tokens")
            ?: totals.optNonNegLong("total_tokens")
            ?: if (input != null && output != null) input + output else null
    val estimatedCost =
        usageTotals.optNonNegDouble("total_estimated_cost", "estimated_cost_usd", "estimated_cost")
            ?: totals.optNonNegDouble("total_estimated_cost", "estimated_cost_usd", "estimated_cost")
            ?: sumAllOrNullDoubles(models.map { it.estimatedCostUsd })
    val actualCost =
        usageTotals.optNonNegDouble("total_actual_cost", "actual_cost_usd", "actual_cost", "settled_cost", "settled_cost_usd")
            ?: totals.optNonNegDouble("total_actual_cost", "actual_cost_usd", "actual_cost", "settled_cost", "settled_cost_usd")
            ?: sumAllOrNullDoubles(models.map { it.actualCostUsd })
    val sessions = usageTotals.optNonNegInt("total_sessions", "sessions") ?: totals.optNonNegInt("total_sessions", "sessions")
    val apiCalls =
        usageTotals.optNonNegLong("total_api_calls", "api_calls")
            ?: totals.optNonNegLong("total_api_calls", "api_calls")
            ?: sumAllOrNullLongs(models.map { it.apiCalls?.toLong() })
    val avgTps =
        usageTotals.optNonNegDouble("tokens_per_second", "avg_tokens_per_second", "generation_speed")
            ?: totals.optNonNegDouble("tokens_per_second", "avg_tokens_per_second", "generation_speed")
            ?: models.mapNotNull { it.avgTokensPerSecond }.takeIf { it.isNotEmpty() }?.average()
    val explicitHitRate = usageTotals.optNonNegDouble("cache_hit_rate") ?: totals.optNonNegDouble("cache_hit_rate")
    val hitRate = computeCacheHitRate(input, cacheRead, explicitHitRate)
    val providers = computeProviderUsageBreakdown(models)

    val agentEntry =
        AgentUsageBreakdown(
            profile = profile,
            label = agentLabel.ifBlank { profile },
            totalTokens = totalTokens,
            inputTokens = input,
            outputTokens = output,
            cacheReadTokens = cacheRead,
            reasoningTokens = reasoning,
            estimatedCostUsd = estimatedCost,
            actualCostUsd = actualCost,
            sessions = sessions,
            apiCalls = apiCalls,
        )

    return EnhancedAnalyticsSnapshot(
        periodDays = periodDays,
        totalTokens = totalTokens,
        inputTokens = input,
        outputTokens = output,
        cacheReadTokens = cacheRead,
        reasoningTokens = reasoning,
        cacheHitRate = hitRate,
        estimatedCostUsd = estimatedCost,
        actualCostUsd = actualCost,
        totalSessions = sessions,
        totalApiCalls = apiCalls,
        distinctModels =
            totals.optNonNegInt("distinct_models") ?: models
                .map { it.model }
                .distinct()
                .size
                .takeIf { it > 0 },
        avgTokensPerSecond = avgTps,
        contextUsedTokens = usageTotals.optNonNegLong("context_used_tokens", "context_tokens"),
        contextWindowTokens = usageTotals.optNonNegLong("context_window_tokens", "context_window"),
        daily = daily,
        models = models,
        providers = providers,
        agents = if (totalTokens != null || sessions != null || apiCalls != null) listOf(agentEntry) else emptyList(),
        auxTasks = auxTasks,
        topTools = projectNameCountList(usageJson.opt("tools")),
        topSkills = projectNameCountList(usageJson.optJSONObject("skills")?.optJSONArray("top_skills") ?: usageJson.opt("skills")),
        confirmed = true,
        loading = false,
        error = null,
    )
}

internal fun computeProviderUsageBreakdown(models: List<EnhancedModelUsage>): List<ProviderUsageBreakdown> {
    if (models.isEmpty()) return emptyList()
    return models
        .groupBy { it.provider.ifBlank { "未标注提供商" } }
        .map { (provider, rows) ->
            val input = sumAllOrNullLongs(rows.map { it.inputTokens })
            val output = sumAllOrNullLongs(rows.map { it.outputTokens })
            val cache = sumAllOrNullLongs(rows.map { it.cacheReadTokens })
            val reasoning = sumAllOrNullLongs(rows.map { it.reasoningTokens })
            val est = sumAllOrNullDoubles(rows.map { it.estimatedCostUsd })
            val act = sumAllOrNullDoubles(rows.map { it.actualCostUsd })
            val calls = sumAllOrNullInts(rows.map { it.apiCalls })
            ProviderUsageBreakdown(
                provider = provider,
                inputTokens = input,
                outputTokens = output,
                cacheReadTokens = cache,
                reasoningTokens = reasoning,
                cacheHitRate = computeCacheHitRate(input, cache),
                estimatedCostUsd = est,
                actualCostUsd = act,
                apiCalls = calls,
                modelCount = rows.map { it.model }.distinct().size,
            )
        }.sortedByDescending { (it.inputTokens ?: 0L) + (it.outputTokens ?: 0L) }
}

internal fun parseSessionLiveMetrics(json: JSONObject): SessionLiveMetrics {
    val input = json.optNonNegLong("input_tokens", "prompt_tokens")
    val output = json.optNonNegLong("output_tokens", "completion_tokens")
    val cacheRead = json.optNonNegLong("cache_read_tokens", "cached_tokens")
    val reasoning = json.optNonNegLong("reasoning_tokens")
    val explicitHit = json.optNonNegDouble("cache_hit_rate")
    return SessionLiveMetrics(
        model = (json.opt("model") as? String)?.trim()?.takeIf { it.isNotEmpty() },
        activeProfile = (json.opt("profile") as? String)?.trim()?.takeIf { it.isNotEmpty() },
        reasoningEffort = (json.opt("reasoning_effort") as? String)?.trim()?.takeIf { it.isNotEmpty() },
        inputTokens = input,
        outputTokens = output,
        cacheReadTokens = cacheRead,
        reasoningTokens = reasoning,
        cacheHitRate = computeCacheHitRate(input, cacheRead, explicitHit),
        estimatedCostUsd = json.optNonNegDouble("estimated_cost", "estimated_cost_usd"),
        actualCostUsd = json.optNonNegDouble("actual_cost", "actual_cost_usd", "settled_cost"),
        contextUsedTokens = json.optNonNegLong("context_used_tokens", "context_tokens", "used_tokens"),
        contextWindowTokens = json.optNonNegLong("context_window_tokens", "context_window", "max_tokens"),
        tokensPerSecond = json.optNonNegDouble("tokens_per_second", "generation_speed", "tok_per_sec"),
    )
}

private fun JSONObject.optNonNegInt(vararg keys: String): Int? {
    for (key in keys) {
        val value = nativeInteger(key)?.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.toInt()
        if (value != null) return value
    }
    return null
}

private fun JSONObject.optBooleanOrNull(key: String): Boolean? =
    when (val v = opt(key)) {
        is Boolean -> v
        else -> null
    }

private fun sumAllOrNullLongs(values: List<Long?>): Long? {
    if (values.isEmpty() || values.any { it == null }) return null
    return values.sumOf { it ?: 0L }
}

private fun sumAllOrNullInts(values: List<Int?>): Int? {
    if (values.isEmpty() || values.any { it == null }) return null
    return values.sumOf { it ?: 0 }
}

private fun sumAllOrNullDoubles(values: List<Double?>): Double? {
    if (values.isEmpty() || values.any { it == null || !it.isFinite() }) return null
    return values.sumOf { it ?: 0.0 }
}
