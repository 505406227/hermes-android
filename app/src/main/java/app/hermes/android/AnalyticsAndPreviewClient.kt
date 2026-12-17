package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.concurrent.TimeUnit

private const val MAX_ANALYTICS_HTTP_BYTES: Long = 1024L * 1024L
private const val MAX_PREVIEW_LINKS_PER_MESSAGE = 6
private const val MAX_PREVIEW_CONCURRENCY = 2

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

private val githubOwnerPattern = Regex("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})$")
private val githubRepoPattern = Regex("^[A-Za-z0-9._-]{1,100}$")
private val linearWorkspacePattern = Regex("^[a-z0-9][a-z0-9-]{0,63}$")
private val linearIdentifierPattern = Regex("^[A-Za-z][A-Za-z0-9]{0,15}-[1-9][0-9]{0,7}$")
private val githubPrUrlPattern =
    Regex("""^https://github\.com/([A-Za-z0-9](?:[A-Za-z0-9-]{0,38}))/([A-Za-z0-9._-]{1,100})/pull/([1-9][0-9]{0,7})(?:[/?#].*)?$""")
private val linearIssueUrlPattern =
    Regex("""^https://linear\.app/([a-z0-9][a-z0-9-]{0,63})/issue/([A-Za-z][A-Za-z0-9]{0,15}-[1-9][0-9]{0,7})(?:[/?#].*)?$""")
private val inlineHttpsUrlPattern = Regex("""https://[^\s<>"'`)\]}，。！？；：]+""")

internal sealed interface ExternalIssueRef {
    val canonicalUrl: String

    data class GitHubPr(
        val owner: String,
        val repo: String,
        val number: Int,
    ) : ExternalIssueRef {
        override val canonicalUrl: String get() = "https://github.com/$owner/$repo/pull/$number"
    }

    data class LinearIssue(
        val workspace: String,
        val identifier: String,
    ) : ExternalIssueRef {
        override val canonicalUrl: String get() = "https://linear.app/$workspace/issue/$identifier"
    }
}

internal sealed interface ExternalIssuePreviewItem {
    data class GitHub(
        val preview: GitHubPrPreview,
    ) : ExternalIssuePreviewItem

    data class Linear(
        val preview: LinearIssuePreview,
    ) : ExternalIssuePreviewItem
}

internal fun parseGitHubPrUrl(url: String): ExternalIssueRef.GitHubPr? {
    val trimmed = url.trim().trimEnd('.', ',', ';', ')', ']')
    if (trimmed.isEmpty() || '@' in trimmed) return null
    val match = githubPrUrlPattern.matchEntire(trimmed) ?: return null
    val owner = match.groupValues[1]
    val repo = match.groupValues[2]
    val number = match.groupValues[3].toIntOrNull() ?: return null
    if (!isValidGitHubPrParams(owner, repo, number)) return null
    return ExternalIssueRef.GitHubPr(owner = owner, repo = repo, number = number)
}

internal fun parseLinearIssueUrl(url: String): ExternalIssueRef.LinearIssue? {
    val trimmed = url.trim().trimEnd('.', ',', ';', ')', ']')
    if (trimmed.isEmpty() || '@' in trimmed) return null
    val match = linearIssueUrlPattern.matchEntire(trimmed) ?: return null
    val workspace = match.groupValues[1]
    val identifier = match.groupValues[2]
    if (!isValidLinearIssueParams(workspace, identifier)) return null
    return ExternalIssueRef.LinearIssue(workspace = workspace, identifier = identifier.uppercase())
}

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
        number in 1..99_999_999

internal fun isValidLinearIssueParams(
    workspace: String,
    identifier: String,
): Boolean =
    linearWorkspacePattern.matches(workspace) &&
        linearIdentifierPattern.matches(identifier)

internal fun extractExternalIssueRefs(
    markdown: String,
    maxItems: Int = MAX_PREVIEW_LINKS_PER_MESSAGE,
): List<ExternalIssueRef> {
    if (markdown.isBlank() || ("github.com/" !in markdown && "linear.app/" !in markdown)) return emptyList()
    val bound = maxItems.coerceIn(1, MAX_PREVIEW_LINKS_PER_MESSAGE)
    val seen = LinkedHashSet<String>()
    val result = ArrayList<ExternalIssueRef>(bound)
    for (match in inlineHttpsUrlPattern.findAll(markdown)) {
        if (result.size >= bound) break
        val candidate = match.value
        val ref = parseGitHubPrUrl(candidate) ?: parseLinearIssueUrl(candidate) ?: continue
        if (seen.add(ref.canonicalUrl)) {
            result.add(ref)
        }
    }
    return result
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
) {
    init {
        require(origin.isHttps && origin.encodedPath == "/" && origin.query == null && origin.fragment == null)
        require(origin.username.isEmpty() && origin.password.isEmpty())
    }

    private val usageEndpoint = requireNotNull(origin.resolve("/api/analytics/usage"))
    private val modelsEndpoint = requireNotNull(origin.resolve("/api/analytics/models"))
    private val githubPrEndpoint = requireNotNull(origin.resolve("/api/git/github-pr"))
    private val linearIssueEndpoint = requireNotNull(origin.resolve("/api/linear/issue"))
    private val http =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()

    private val previewCacheLock = Any()
    private val previewCache = LinkedHashMap<String, ExternalIssuePreviewItem?>()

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
        val usageProbe =
            capabilityCache.probeHttpOnce(usageKey, resourceScoped = false) {
                val url =
                    usageEndpoint
                        .newBuilder()
                        .addQueryParameter("days", days.toString())
                        .addQueryParameter("profile", profile)
                        .build()
                executeStrictGetObject(url, profile)
            }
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
        val detail = (modelsProbe as? CachedProbeResult.Available)?.value
            ?.takeIf { !it.has("period_days") || it.nativeInteger("period_days") == days.toLong() }
        return CachedProbeResult.Available(if (detail == null) usage else projectAnalyticsDashboard(days, usageJson, detail))
    }

    private sealed interface PreviewLookupResult<out T> {
        data class Found<T>(
            val value: T,
        ) : PreviewLookupResult<T>

        data object TerminalUnavailable : PreviewLookupResult<Nothing>

        data object TransientFailure : PreviewLookupResult<Nothing>
    }

    private fun cachePreview(
        cacheKey: String,
        item: ExternalIssuePreviewItem?,
    ) {
        synchronized(previewCacheLock) {
            if (previewCache.size >= 256) {
                val first = previewCache.keys.firstOrNull()
                if (first != null) previewCache.remove(first)
            }
            previewCache[cacheKey] = item
        }
    }

    /**
     * Same-origin proxy `GET /api/git/github-pr?owner=&repo=&number=&profile=P`.
     * Returns `null` silently on 404/405/429/502/network errors; rethrows 401.
     */
    suspend fun fetchGitHubPrPreview(
        profile: String,
        owner: String,
        repo: String,
        number: Int,
    ): GitHubPrPreview? = (fetchGitHubPrPreviewInternal(profile, owner, repo, number) as? PreviewLookupResult.Found)?.value

    private suspend fun fetchGitHubPrPreviewInternal(
        profile: String,
        owner: String,
        repo: String,
        number: Int,
    ): PreviewLookupResult<GitHubPrPreview> {
        if (!nativeProfileName.matches(profile) || profile == "all" || (profile == "current" && currentProfile() != profile)) {
            return PreviewLookupResult.TerminalUnavailable
        }
        val cleanOwner = owner.trim()
        val cleanRepo = repo.trim()
        if (!isValidGitHubPrParams(cleanOwner, cleanRepo, number)) return PreviewLookupResult.TerminalUnavailable
        val key = capKey(profile, "GET /api/git/github-pr")
        if (capabilityCache.support(key) == CapabilitySupport.UNSUPPORTED) return PreviewLookupResult.TerminalUnavailable
        val url =
            githubPrEndpoint
                .newBuilder()
                .addQueryParameter("owner", cleanOwner)
                .addQueryParameter("repo", cleanRepo)
                .addQueryParameter("number", number.toString())
                .addQueryParameter("profile", profile)
                .build()
        return try {
            val json = executeStrictGetObject(url, profile)
            capabilityCache.markSupported(key)
            val projected = projectGitHubPrPreview(json, cleanOwner, cleanRepo, number)
            if (projected != null) PreviewLookupResult.Found(projected) else PreviewLookupResult.TransientFailure
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiException) {
            when (error.httpCode) {
                401 -> throw error
                405, 501 -> {
                    capabilityCache.markUnsupported(key)
                    PreviewLookupResult.TerminalUnavailable
                }
                404 -> PreviewLookupResult.TerminalUnavailable
                else -> PreviewLookupResult.TransientFailure
            }
        } catch (_: Exception) {
            PreviewLookupResult.TransientFailure
        }
    }

    /**
     * Same-origin proxy `GET /api/linear/issue?workspace=&identifier=&profile=P`.
     * Returns `null` silently on 404/405/429/502/network errors; rethrows 401.
     */
    suspend fun fetchLinearIssuePreview(
        profile: String,
        workspace: String,
        identifier: String,
    ): LinearIssuePreview? = (fetchLinearIssuePreviewInternal(profile, workspace, identifier) as? PreviewLookupResult.Found)?.value

    private suspend fun fetchLinearIssuePreviewInternal(
        profile: String,
        workspace: String,
        identifier: String,
    ): PreviewLookupResult<LinearIssuePreview> {
        if (!nativeProfileName.matches(profile) || profile == "all" || (profile == "current" && currentProfile() != profile)) {
            return PreviewLookupResult.TerminalUnavailable
        }
        val cleanWorkspace = workspace.trim().lowercase()
        val cleanIdentifier = identifier.trim().uppercase()
        if (!isValidLinearIssueParams(cleanWorkspace, cleanIdentifier)) return PreviewLookupResult.TerminalUnavailable
        val key = capKey(profile, "GET /api/linear/issue")
        if (capabilityCache.support(key) == CapabilitySupport.UNSUPPORTED) return PreviewLookupResult.TerminalUnavailable
        val url =
            linearIssueEndpoint
                .newBuilder()
                .addQueryParameter("workspace", cleanWorkspace)
                .addQueryParameter("identifier", cleanIdentifier)
                .addQueryParameter("profile", profile)
                .build()
        return try {
            val json = executeStrictGetObject(url, profile)
            capabilityCache.markSupported(key)
            val projected = projectLinearIssuePreview(json, cleanWorkspace, cleanIdentifier)
            if (projected != null) PreviewLookupResult.Found(projected) else PreviewLookupResult.TransientFailure
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiException) {
            when (error.httpCode) {
                401 -> throw error
                405, 501 -> {
                    capabilityCache.markUnsupported(key)
                    PreviewLookupResult.TerminalUnavailable
                }
                404 -> PreviewLookupResult.TerminalUnavailable
                else -> PreviewLookupResult.TransientFailure
            }
        } catch (_: Exception) {
            PreviewLookupResult.TransientFailure
        }
    }

    suspend fun fetchPreviewsForMessage(
        profile: String,
        sessionId: String,
        messageText: String,
        maxItems: Int = MAX_PREVIEW_LINKS_PER_MESSAGE,
        maxConcurrency: Int = MAX_PREVIEW_CONCURRENCY,
    ): Map<String, ExternalIssuePreviewItem> {
        val refs = extractExternalIssueRefs(messageText, maxItems = maxItems)
        if (refs.isEmpty()) return emptyMap()
        val gen = authGeneration()
        val semaphore = Semaphore(maxConcurrency.coerceIn(1, MAX_PREVIEW_CONCURRENCY))
        val fetched =
            coroutineScope {
                refs
                    .map { ref ->
                        async {
                            val cacheKey = "$gen|$profile|$sessionId|${ref.canonicalUrl}"
                            val cached =
                                synchronized(previewCacheLock) {
                                    if (cacheKey in previewCache) true to previewCache[cacheKey] else false to null
                                }
                            if (cached.first) {
                                ref.canonicalUrl to cached.second
                            } else {
                                val lookup =
                                    semaphore.withPermit {
                                        when (ref) {
                                            is ExternalIssueRef.GitHubPr ->
                                                when (val res = fetchGitHubPrPreviewInternal(profile, ref.owner, ref.repo, ref.number)) {
                                                    is PreviewLookupResult.Found ->
                                                        PreviewLookupResult.Found(ExternalIssuePreviewItem.GitHub(res.value))
                                                    PreviewLookupResult.TerminalUnavailable -> PreviewLookupResult.TerminalUnavailable
                                                    PreviewLookupResult.TransientFailure -> PreviewLookupResult.TransientFailure
                                                }
                                            is ExternalIssueRef.LinearIssue ->
                                                when (val res = fetchLinearIssuePreviewInternal(profile, ref.workspace, ref.identifier)) {
                                                    is PreviewLookupResult.Found ->
                                                        PreviewLookupResult.Found(ExternalIssuePreviewItem.Linear(res.value))
                                                    PreviewLookupResult.TerminalUnavailable -> PreviewLookupResult.TerminalUnavailable
                                                    PreviewLookupResult.TransientFailure -> PreviewLookupResult.TransientFailure
                                                }
                                        }
                                    }
                                when (lookup) {
                                    is PreviewLookupResult.Found -> {
                                        cachePreview(cacheKey, lookup.value)
                                        ref.canonicalUrl to lookup.value
                                    }
                                    PreviewLookupResult.TerminalUnavailable -> {
                                        cachePreview(cacheKey, null)
                                        ref.canonicalUrl to null
                                    }
                                    PreviewLookupResult.TransientFailure -> ref.canonicalUrl to null
                                }
                            }
                        }
                    }.awaitAll()
            }
        return buildMap {
            for ((url, item) in fetched) {
                if (item != null) put(url, item)
            }
        }
    }

    fun clearPreviewCache() {
        synchronized(previewCacheLock) { previewCache.clear() }
    }

    private suspend fun executeStrictGetObject(
        url: HttpUrl,
        expectedProfile: String,
    ): JSONObject {
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .get()
                .build()
        return suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        continuation.resumeWith(Result.failure(ApiException("网络或服务暂不可用", retryable = true)))
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use {
                                    if (!it.isSuccessful) {
                                        throw ApiException(
                                            httpMessage(it.code),
                                            httpCode = it.code,
                                            retryable = it.code == 429 || (it.code in 500..599 && it.code != 501),
                                        )
                                    }
                                    val source = it.body.source()
                                    val tooLarge =
                                        it.body.contentLength() > MAX_ANALYTICS_HTTP_BYTES ||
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
                                }
                            }.recoverCatching { error ->
                                when (error) {
                                    is ApiException -> throw error
                                    is JSONException,
                                    is IllegalArgumentException,
                                    is CharacterCodingException,
                                    -> throw ApiException("服务器返回的数据格式无效", 502)
                                    is IOException -> throw ApiException("读取服务器响应失败", 503, retryable = true)
                                    else -> throw error
                                }
                            }
                        continuation.resumeWith(result)
                    }
                },
            )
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
    val totalTokens = totals.optNonNegLong("total_tokens")
        ?: if (input != null || output != null) (input ?: 0L) + (output ?: 0L) else daily.sumOf { it.inputTokens + it.outputTokens }
    val totalCostUsd = totals.optNonNegDouble("total_estimated_cost", "estimated_cost_usd", "total_cost_usd", "cost_usd")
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
): GitHubPrPreview? {
    val row = json.optJSONObject("pr") ?: json.optJSONObject("pull_request") ?: json
    val title = sanitizeFreeTextHostPaths((row.opt("title") as? String).orEmpty()).take(240)
    if (title.isEmpty()) return null
    val merged = row.opt("merged") == true
    val rawState = (row.opt("state") as? String)?.trim()?.lowercase().orEmpty()
    val state =
        when {
            merged || rawState == "merged" -> "merged"
            rawState == "closed" -> "closed"
            else -> "open"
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
    val canonicalUrl = "https://github.com/$owner/$repo/pull/$number"
    val rawUrl = (row.opt("url") as? String)?.trim().orEmpty()
    val safeUrl =
        rawUrl.takeIf { candidate ->
            val parsed = runCatching { URI(candidate) }.getOrNull()
            parsed != null &&
                parsed.scheme.equals("https", true) &&
                parsed.host.equals("github.com", true) &&
                parsed.rawUserInfo == null
        } ?: canonicalUrl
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
    val row = json.optJSONObject("issue") ?: json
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
    val canonicalUrl = "https://linear.app/$workspace/issue/$identifier"
    val rawUrl = (row.opt("url") as? String)?.trim().orEmpty()
    val safeUrl =
        rawUrl.takeIf { candidate ->
            val parsed = runCatching { URI(candidate) }.getOrNull()
            parsed != null &&
                parsed.scheme.equals("https", true) &&
                parsed.host.equals("linear.app", true) &&
                parsed.rawUserInfo == null
        } ?: canonicalUrl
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
