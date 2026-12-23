package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

private const val JOBS = "tasks/list"

private fun jobPrefix(id: String) = "tasks/item/$id/"

private fun historyKey(
    id: String,
    limit: Int,
) = jobPrefix(id) + "history/page/$limit"

private fun replyKey(
    id: String,
    run: ScheduledRun,
) = jobPrefix(id) + "history/reply/" + run.id

private fun ScheduledTask.json() =
    JSONObject()
        .put("id", id)
        .put("profile", profile)
        .put("name", name)
        .put("prompt", prompt)
        .put("enabled", enabled)
        .put("state", state)
        .put("schedule", JSONObject().put("kind", schedule.kind).put(if (schedule.kind == "once") "run_at" else "expr", schedule.value))
        .put("schedule_form_locked", schedule.preserveOriginal)
        .put("schedule_display", schedule.display)
        .put("next_run_at", next)
        .put("last_run_at", last)
        .put("last_status", lastStatus)
        .put("last_error", lastError)
        .put("last_delivery_error", deliveryError)
        .apply {
            timezone?.let { put("timezone", it) }
            deliver?.let { put("deliver", it) }
            when (liveRunning) {
                true -> put("live_execution", JSONObject().put("status", "running"))
                false -> put("live_execution", JSONObject.NULL)
                null -> Unit
            }
        }

internal fun ScheduledRun.json() =
    JSONObject()
        .put("id", id)
        .put("profile", profile)
        .put("title", title)
        .put("started_at", started)
        .put("ended_at", ended)
        .put("preview", preview)
        .put("is_active", active)
        .put(
            "source",
            if (document) {
                "cron_output"
            } else if (confirmedSession) {
                "cron"
            } else {
                ""
            },
        ).put("cron_job_id", job.ifBlank { null })
        .put("cron_execution_id", execution)
        .apply { if (confirmedSession) put("scheduler_owned", false) }

private fun <T> objects(
    raw: String,
    decode: (JSONObject) -> T,
): List<T> = JSONArray(raw).let { array -> List(array.length()) { decode(array.getJSONObject(it)) } }

internal fun WorkspaceReadCache.cachedJobs(): List<ScheduledTask>? =
    peek(JOBS)?.let { runCatching { objects(it, ScheduledTask::decode) }.getOrNull() }

internal fun WorkspaceReadCache.cachedJob(id: String): ScheduledTask? =
    peek(jobPrefix(id) + "detail")?.let { runCatching { ScheduledTask.decode(JSONObject(it)) }.getOrNull() }

internal fun WorkspaceReadCache.expireJob(id: String?) = expireWhere { it == JOBS || (id != null && it.startsWith(jobPrefix(id))) }

internal fun WorkspaceReadCache.removeCachedJob(id: String) {
    rewriteCached(JOBS) { raw ->
        val filtered = objects(raw, ScheduledTask::decode).filterNot { it.id == id }
        JSONArray(filtered.map { it.json() }).toString()
    }
    removeWhere { it.startsWith(jobPrefix(id)) }
}

internal fun WorkspaceReadCache.cannotReadJob(id: String?) = isBlocked("tasks/") || (id != null && isBlocked(jobPrefix(id)))

internal fun WorkspaceReadCache.cannotReadRuns(id: String) = cannotReadJob(id) || isBlocked(jobPrefix(id) + "history/")

internal fun WorkspaceReadCache.cannotReadRun(
    id: String,
    runId: String,
) = cannotReadRuns(id) || isBlocked(jobPrefix(id) + "history/reply/" + runId)

internal fun WorkspaceReadCache.handleJobError(
    error: Exception,
    id: String? = null,
) {
    if (error !is ApiException) return
    if (id == null && error.httpCode == 403) block("tasks/")
    if (id != null && error.httpCode in listOf(403, 404)) {
        block(jobPrefix(id))
        removeWhere { it == JOBS }
    }
}

internal suspend fun ScheduledTaskClient.jobs(
    cache: WorkspaceReadCache?,
    force: Boolean,
): List<ScheduledTask> {
    if (cache == null) return list()
    val raw =
        cache.read(JOBS, force, { cache.handleJobError(it) }, onPublished = { confirmed ->
            cache.unblock("tasks/")
            val ids = objects(confirmed, ScheduledTask::decode).mapTo(mutableSetOf()) { it.id }
            cache.removeWhere { it.startsWith("tasks/item/") && it.removePrefix("tasks/item/").substringBefore('/') !in ids }
        }) {
            JSONArray(list().map { it.json() }).toString()
        }
    return objects(raw, ScheduledTask::decode)
}

internal suspend fun ScheduledTaskClient.jobDetail(
    id: String,
    cache: WorkspaceReadCache?,
    force: Boolean,
): ScheduledTask {
    if (cache == null) return get(id)
    val raw =
        cache.read(jobPrefix(id) + "detail", force, {
            cache.handleJobError(it, id)
        }, { cache.unblock(jobPrefix(id)) }) { get(id).json().toString() }
    return ScheduledTask.decode(JSONObject(raw))
}

internal data class ScheduledHistoryRead(
    val rows: List<ScheduledRun>?,
    val withheld: Boolean = false,
)

private fun historyRead(
    id: String,
    raw: String,
): ScheduledHistoryRead {
    val data = JSONObject(raw)
    return ScheduledHistoryRead(
        data.optJSONArray("runs")?.let { array -> List(array.length()) { ScheduledRun.decode(id, array.getJSONObject(it)) } },
        data.optBoolean("withheld"),
    )
}

internal fun WorkspaceReadCache.cachedRuns(
    id: String,
    limit: Int,
): ScheduledHistoryRead? = peek(historyKey(id, limit))?.let { runCatching { historyRead(id, it) }.getOrNull() }

internal suspend fun ScheduledTaskClient.jobRuns(
    id: String,
    limit: Int,
    cache: WorkspaceReadCache?,
    force: Boolean,
    fromTimeline: Boolean = false,
): ScheduledHistoryRead {
    suspend fun loadRows() = if (fromTimeline) listedHistory(id, limit) else history(id, limit)
    if (cache == null) return loadRows()
    val raw =
        cache.read(historyKey(id, limit), force, { error ->
            when {
                error is ScheduledJobMissingException -> cache.handleJobError(error, id)
                // The optional dashboard history has its own authorization, independent of the jobs endpoint.
                error is ApiException && error.httpCode in listOf(401, 403) -> cache.block(jobPrefix(id) + "history/")
            }
        }, { cache.unblock(jobPrefix(id) + "history/") }) {
            val history = loadRows()
            JSONObject()
                .put("runs", history.rows?.let { rows -> JSONArray(rows.map { it.json() }) })
                .put("withheld", history.withheld)
                .toString()
        }
    return historyRead(id, raw)
}

internal fun WorkspaceReadCache.cachedRunReply(
    id: String,
    run: ScheduledRun,
): String? = peek(replyKey(id, run))?.let { runCatching { JSONObject(it).text("reply") }.getOrNull() }

internal suspend fun ScheduledTaskClient.jobReply(
    id: String,
    run: ScheduledRun,
    cache: WorkspaceReadCache?,
    force: Boolean,
): String? {
    if (cache == null) return runReply(run)
    val key = replyKey(id, run)
    val raw =
        cache.read(key, force, { error ->
            if (error is ApiException && error.httpCode in listOf(401, 403, 404)) cache.block(key)
        }, { cache.unblock(key) }) { JSONObject().put("reply", runReply(run).orEmpty()).toString() }
    return JSONObject(raw).text("reply").ifEmpty { null }
}

/** Warm only the current Bot's native list and latest detail for the next workbench visit. */
internal suspend fun prewarmScheduledTasks(
    client: ScheduledTaskClient,
    cache: WorkspaceReadCache,
) {
    val jobs = client.jobs(cache, false)
    val next = jobs.maxByOrNull { it.last } ?: return
    try {
        client.jobDetail(next.id, cache, false)
    } catch (failure: ApiException) {
        // A server delay for detail is not a denial of history. History still verifies the list.
        if (failure !is ServiceReadDeferred && failure.httpCode !in setOf(429, 503)) throw failure
    }
    try {
        client.jobRuns(next.id, 20, cache, false)
    } catch (e: ApiException) {
        if (e.httpCode !in listOf(401, 403)) throw e
    }
}
