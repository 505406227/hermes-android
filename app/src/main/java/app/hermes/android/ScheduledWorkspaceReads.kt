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

internal fun ScheduledTask.toCacheJson(): JSONObject = json()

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
        .put("next_run_at", if (next.isEmpty()) JSONObject.NULL else next)
        .put("last_run_at", if (last.isEmpty()) JSONObject.NULL else last)
        .put("last_status", lastStatus)
        .put("last_error", lastError)
        .put("last_delivery_error", deliveryError)
        .apply {
            timezone?.let { put("timezone", it) }
            deliver?.let { put("deliver", it) }
            model?.let { put("model", it) }
            provider?.let { put("provider", it) }
            reasoningEffort?.let { put("reasoning_effort", it) }
            repeat?.let { put("repeat", it) }
            catchUp?.let { put("catch_up", it) }
            graceMinutes?.let { put("grace_minutes", it) }
            if (skills.isNotEmpty()) put("skills", JSONArray(skills))
            skill?.let { put("skill", it) }
            baseUrl?.let { put("base_url", it) }
            script?.let { put("script", it) }
            if (noAgent) put("no_agent", true)
            monitorScript?.let { put("monitor_script", it) }
            monitorUrl?.let { put("monitor_url", it) }
            if (contextFrom.isNotEmpty()) put("context_from", JSONArray(contextFrom))
            originSummary?.let { put("origin", it) }
            enabledToolsets?.let { put("enabled_toolsets", JSONArray(it)) }
            workdir?.let { put("workdir", it) }
            attachToSession?.let { put("attach_to_session", it) }
            failureDeliver?.let { put("failure_deliver", it) }
            jitterSeconds?.let { put("jitter_seconds", it) }
            wrapResponse?.let { put("wrap_response", it) }
            notepad?.let { put("notepad", it) }
            if (incidents.isNotEmpty()) {
                put(
                    "incidents",
                    JSONArray(
                        incidents.map { inc ->
                            JSONObject()
                                .put("id", inc.id)
                                .put("status", inc.status)
                                .put("summary", inc.message)
                                .put("started_at", inc.startedAt)
                                .put("resolved_at", inc.resolvedAt)
                                .put("count", inc.count)
                        },
                    ),
                )
            }
            pausedDraft?.takeIf { it.pristine }?.let { receipt ->
                put("paused_draft", JSONObject().put("id", receipt.id.toString()).put("digest", receipt.digest))
                receipt.install?.let { put("install_id", it) }
                put("created_at", receipt.created)
                put("paused_at", if (receipt.unchanged) receipt.created else JSONObject.NULL)
                if (!receipt.plain && isPlainCronPlan()) put("monitor_state", true)
            }
            when (liveRunning) {
                true ->
                    put(
                        "live_execution",
                        JSONObject().put("status", "running").apply {
                            liveExecutionId?.let { put("id", it) }
                        },
                    )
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

internal fun WorkspaceReadCache.removeCachedJob(
    id: String,
    ownerProfile: String? = null,
) {
    val cleanOwner = ownerProfile?.trim()?.takeIf(String::isNotEmpty)
    rewriteCached(JOBS) { raw ->
        val filtered =
            objects(raw, ScheduledTask::decode).filterNot {
                it.id == id && (cleanOwner == null || it.profile == cleanOwner)
            }
        JSONArray(filtered.map { it.json() }).toString()
    }
    val cachedOwner = if (cleanOwner != null) cachedJob(id)?.profile?.trim()?.takeIf(String::isNotEmpty) else null
    if (cleanOwner == null || cachedOwner == null || cachedOwner == cleanOwner) {
        removeWhere { it.startsWith(jobPrefix(id)) }
    }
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
) {
    fun displayRuns(owner: String): List<ScheduledRun> =
        rows
            .orEmpty()
            .filter { it.profile == owner }
            .distinctBy { it.key }
            .sortedByDescending { taskInstant(it.started)?.toEpochMilli() ?: Long.MIN_VALUE }
}

private fun historyRead(
    id: String,
    raw: String,
    owner: String,
): ScheduledHistoryRead {
    val data = JSONObject(raw)
    // Earlier previews stored unverified output separately. Never decode or assign it.
    var withheld = data.optBoolean("withheld") || (data.optJSONArray("unscoped_outputs")?.length() ?: 0) > 0
    val rows =
        data.optJSONArray("runs")?.let { array ->
            (0 until array.length()).mapNotNull { index ->
                val row = array.getJSONObject(index)
                if (row.opt("profile") == owner) {
                    ScheduledRun.decode(id, row)
                } else {
                    withheld = true
                    null
                }
            }
        }
    return ScheduledHistoryRead(rows, withheld)
}

internal fun WorkspaceReadCache.cachedRuns(
    id: String,
    limit: Int,
    owner: String,
): ScheduledHistoryRead? = peek(historyKey(id, limit))?.let { runCatching { historyRead(id, it, owner) }.getOrNull() }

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
    return historyRead(id, raw, profile)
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
