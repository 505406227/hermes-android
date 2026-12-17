package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal data class AnalyticsOwner(
    val profile: String,
    val auth: Int,
    val grant: Long,
)

private const val USAGE_PREFIX = "usage.v1."
private const val FRESH_USAGE = 5 * 60_000L
private const val FAILED_RETRY = 10_000L

// Only store the fields drawn by the phone. The server may include private
// billing data or arbitrary model metadata in the same response.
internal fun AnalyticsDashboardSnapshot.savedUsage(): String {
    fun List<Pair<String, Int>>.counts() = JSONArray().also { rows ->
        take(8).forEach { (name, count) -> rows.put(JSONObject().put("name", name).put("count", count)) }
    }
    return JSONObject()
        .put("period_days", periodDays)
        .put("total_tokens", totalTokens)
        .put("total_estimated_cost", totalCostUsd)
        .put("total_sessions", totalSessions)
        .put("total_api_calls", totalApiCalls)
        .put("tools", topTools.counts())
        .put("skills", topSkills.counts())
        .put("daily", JSONArray().also { rows ->
            daily.forEach {
                rows.put(JSONObject().put("day", it.dayLabel)
                    .put("input_tokens", it.inputTokens).put("output_tokens", it.outputTokens)
                    .put("estimated_cost", it.estimatedCostUsd))
            }
        })
        .put("models", JSONArray().also { rows ->
            models.forEach {
                rows.put(JSONObject().put("model", it.model).put("provider", it.provider)
                    .put("input_tokens", it.inputTokens).put("output_tokens", it.outputTokens)
                    .put("cache_read_tokens", it.cacheReadTokens).put("estimated_cost", it.estimatedCostUsd)
                    .put("api_calls", it.apiCalls).put("tool_calls", it.toolCalls))
            }
        }).toString()
}

internal fun restoredUsage(days: Int, raw: String): AnalyticsDashboardSnapshot? = runCatching {
    val json = JSONObject(raw)
    require(json.nativeInteger("period_days") == days.toLong() && json.has("total_tokens"))
    projectAnalyticsDashboard(days, json)
}.getOrNull()

/**
 * Prepared once per visible profile, not once per click. The workspace store
 * supplies account/site separation, offline clearing and shared in-flight reads.
 * Each period has its own publication target. Network callbacks never select a tab.
 */
internal class AnalyticsReads(
    private val scope: CoroutineScope,
    private val store: (String) -> WorkspaceReadCache,
    private val allowed: (AnalyticsOwner) -> Boolean,
    private val fetch: suspend (String, Int, (AnalyticsDashboardSnapshot) -> Unit) -> CachedProbeResult<AnalyticsDashboardSnapshot>,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Reports(val owner: AnalyticsOwner, val cache: WorkspaceReadCache) {
        val revision = cache.accessRevision.value
        var days by mutableIntStateOf(30)
        var supported by mutableStateOf(true)
        val slots = mutableStateMapOf<Int, AnalyticsDashboardSnapshot>()
        val jobs = mutableMapOf<Int, Job>()
        val confirmed = mutableMapOf<Int, Long>()
        val failed = mutableMapOf<Int, Long>()
        var refusal = 0

        fun cancel() {
            jobs.values.toList().forEach { it.cancel() }
            jobs.clear()
        }
    }

    private val pages = mutableStateMapOf<String, Reports>()
    private fun page(owner: AnalyticsOwner) = pages[owner.profile]?.takeIf {
        it.owner == owner && it.revision == it.cache.accessRevision.value
    }

    fun accessRevision(owner: AnalyticsOwner) = store(owner.profile).accessRevision

    private fun reportsFor(owner: AnalyticsOwner): Reports = page(owner) ?: run {
        val previous = pages.remove(owner.profile)
        previous?.cancel()
        if (previous != null && previous.owner != owner) {
            previous.cache.removeWhere { it.startsWith(USAGE_PREFIX) }
        }
        Reports(owner, store(owner.profile)).also {
            if (previous?.owner == owner) it.days = previous.days
            pages[owner.profile] = it
        }
    }

    fun available(owner: AnalyticsOwner) = page(owner)?.supported != false
    fun selectedDays(owner: AnalyticsOwner?) = owner?.let { page(it)?.days } ?: 30

    fun select(owner: AnalyticsOwner, days: Int) {
        if (days in ANALYTICS_PERIOD_DAYS && allowed(owner)) reportsFor(owner).days = days
    }

    fun forOwner(owner: AnalyticsOwner): AnalyticsDashboardSnapshot {
        val reports = page(owner)?.takeIf { allowed(owner) }
        val days = reports?.days ?: 30
        return reports?.slots?.get(days) ?: AnalyticsDashboardSnapshot(periodDays = days, confirmed = false)
    }

    fun prepare(
        owner: AnalyticsOwner,
        online: Boolean = true,
        forceDays: Int? = null,
        onUnauthorized: (Int) -> Unit = {},
    ) {
        if (!allowed(owner) || (forceDays != null && forceDays !in ANALYTICS_PERIOD_DAYS)) return
        val reports = reportsFor(owner)
        val cache = reports.cache
        if (!reports.supported) return
        val before = reports.refusal
        for (days in listOf(reports.days) + (ANALYTICS_PERIOD_DAYS - reports.days)) {
            if (page(owner) !== reports || !allowed(owner)) break
            if ((forceDays != null && days != forceDays) || days in reports.jobs) continue
            val key = USAGE_PREFIX + days
            if (days !in reports.slots) {
                cache.peek(key)?.let { restoredUsage(days, it) }?.let {
                    reports.slots[days] = it
                    reports.confirmed[days] = cache.confirmedAt(key)
                }
            }
            val fresh = reports.confirmed[days]?.let { now() - it in 0 until FRESH_USAGE } == true
            val recentFailure = reports.failed[days]?.let { now() - it in 0 until FAILED_RETRY } == true
            if (!online || forceDays == null && (fresh || recentFailure)) continue
            val previous = reports.slots[days] ?: AnalyticsDashboardSnapshot(days, confirmed = false)
            reports.slots[days] = previous.copy(loading = true, error = null)
            fun current() = page(owner) === reports && allowed(owner) && reports.supported
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    var immediate: AnalyticsDashboardSnapshot? = null
                    val data = cache.read(key, force = true) {
                        if (!current()) throw CancellationException()
                        val result = fetch(owner.profile, days) { partial ->
                            if (current() && !previous.confirmed && partial.periodDays == days) {
                                reports.slots[days] = partial.copy(loading = true)
                            }
                        }
                        currentCoroutineContext().ensureActive()
                        if (!current()) throw CancellationException()
                        val snapshot = when (result) {
                            is CachedProbeResult.Available -> result.value
                            is CachedProbeResult.TransientFailure -> throw result.error
                            CachedProbeResult.Unsupported -> throw ApiException("unsupported", 404)
                            else -> throw ApiException("denied", 403)
                        }
                        require(snapshot.periodDays == days && snapshot.confirmed)
                        immediate = snapshot
                        snapshot.savedUsage()
                    }
                    if (!current()) return@launch
                    val ready = immediate ?: requireNotNull(restoredUsage(days, data))
                    reports.confirmed[days] = now()
                    reports.failed.remove(days)
                    reports.slots[days] = ready.copy(loading = false, error = null)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (!current()) return@launch
                    val status = (error as? ApiException)?.httpCode
                    if (status == 401 || status == 403 || status == 404 || status == 405) {
                        // Refusing one time range invalidates every cached range of this profile.
                        reports.refusal++
                        reports.cancel()
                        reports.slots.clear()
                        reports.confirmed.clear()
                        reports.supported = status != 404 && status != 405
                        cache.removeWhere { it.startsWith(USAGE_PREFIX) }
                        ANALYTICS_PERIOD_DAYS.forEach {
                            reports.failed[it] = now()
                            reports.slots[it] = AnalyticsDashboardSnapshot(it, confirmed = false, error = "无法查看统计")
                        }
                        if (status == 401) onUnauthorized(owner.auth)
                        return@launch
                    }
                    reports.failed[days] = now()
                    reports.slots[days] = (reports.slots[days] ?: previous).copy(loading = false, error = "暂时无法查看统计")
                } finally {
                    if (reports.jobs[days] === currentCoroutineContext()[Job]) reports.jobs.remove(days)
                }
            }
            reports.jobs[days] = job
            job.start()
            if (reports.refusal != before) break
        }
    }

    fun retain(profiles: Set<String>) {
        for (profile in pages.keys.toList() - profiles) {
            pages.remove(profile)?.apply {
                cancel()
                cache.removeWhere { it.startsWith(USAGE_PREFIX) }
            }
        }
    }

    fun clear() {
        pages.values.toList().forEach { it.cancel() }
        pages.clear()
    }
}
