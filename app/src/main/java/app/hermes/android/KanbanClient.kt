package app.hermes.android

import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.concurrent.TimeUnit

private const val MAX_KANBAN_HTTP_BYTES: Long = 1024L * 1024L
internal const val MAX_KANBAN_LOG_TAIL_BYTES: Int = 16_384

internal val FORBIDDEN_KANBAN_FIELDS: Set<String> =
    setOf(
        "workspace_path",
        "workspace_kind",
        "skills",
        "project_id",
        "stored_path",
        "attachments",
        "config",
        "orchestration",
        "worktree_path",
        "repo_path",
        "cwd",
        "export_path",
        "archive_path",
    )

private val allowedKanbanCreateKeys: Set<String> =
    setOf(
        "title",
        "body",
        "assignee",
        "priority",
        "triage",
        "model_override",
        "provider_override",
        "reasoning_effort",
        "idempotency_key",
    )

private val kanbanIdempotencyKeyPattern = Regex("[A-Za-z0-9._:-]{1,128}")

private val allowedKanbanPatchKeys: Set<String> =
    setOf(
        "status",
        "assignee",
        "priority",
        "title",
        "body",
        "block_reason",
        "summary",
        "model_override",
        "provider_override",
        "clear_model_override",
        "reasoning_effort",
        "clear_reasoning_effort",
    )

private val kanbanSkippedResponseKeys: Set<String> =
    setOf(
        "workspace_path",
        "stored_path",
        "worktree_path",
        "repo_path",
        "cwd",
        "host_path",
        "file_path",
        "attachments",
        "project_path",
        "export_path",
        "archive_path",
    )

private val kanbanSafeSegmentPattern = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")

internal data class KanbanActiveWorker(
    val runId: String,
    val taskId: String,
    val boardSlug: String,
    val assignee: String?,
    val status: String,
    val startedAt: Long?,
)

internal data class KanbanRunSnapshot(
    val runId: String,
    val taskId: String,
    val status: String,
    val assignee: String?,
    val startedAt: Long?,
    val finishedAt: Long?,
    val summary: String,
)

internal class KanbanHttpException(
    message: String,
    httpCode: Int,
    retryable: Boolean,
    maybeAccepted: Boolean,
    retryAfterHeader: String? = null,
    val dateHeader: String? = null,
    val retryAfterMs: Long? = retryAfterMillis(retryAfterHeader, dateHeader),
) : ApiException(
        message = message,
        httpCode = httpCode,
        retryable = retryable,
        maybeAccepted = maybeAccepted,
        retryAfterHeader = retryAfterHeader,
    )

internal sealed interface KanbanWriteOutcome<out T> {
    data class Applied<T>(
        val value: T,
    ) : KanbanWriteOutcome<T>

    data class Blocked(
        val reason: String,
    ) : KanbanWriteOutcome<Nothing>

    data class Rejected(
        val reason: String,
    ) : KanbanWriteOutcome<Nothing>

    data class UnknownOutcome(
        val reason: String,
    ) : KanbanWriteOutcome<Nothing>

    data object Unavailable : KanbanWriteOutcome<Nothing>
}

/**
 * Kanban plugin client strictly scoped to safe `/api/plugins/kanban/` endpoints:
 * - Negative-caches 404/405 from `/boards` to hide Kanban silently when the plugin is absent.
 * - Enforces closed write allowlists (rejects `workspace_path`, `workspace_kind`, `skills`, `project_id`).
 * - NEVER calls `/export`, `/import`, `/config`, `/orchestration`, `/profiles/`, `/projects`, `/attachments`.
 * - Strips `workspace_path`, `stored_path`, and host absolute paths from all responses and logs.
 */
internal class KanbanClient(
    private val origin: HttpUrl,
    client: OkHttpClient,
    private val accountKey: String,
    private val capabilityCache: GatewayCapabilityCache,
    private val authGeneration: () -> Long = { 0L },
) {
    init {
        require(origin.isHttps && origin.encodedPath == "/" && origin.query == null && origin.fragment == null)
        require(origin.username.isEmpty() && origin.password.isEmpty())
    }

    private val baseEndpoint = requireNotNull(origin.resolve("/api/plugins/kanban/"))
    private val http =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()

    private fun probeKey(endpoint: String = "GET /api/plugins/kanban/boards") =
        GatewayCapabilityKey(
            dashboardOrigin = origin.toString(),
            accountKey = accountKey,
            authGeneration = authGeneration(),
            canonicalProfile = "kanban",
            connectionGeneration = 0L,
            methodOrEndpoint = endpoint,
        )

    private fun activeWorkersProbeKey() = probeKey("GET /api/plugins/kanban/workers/active")

    private fun endpointProbeKey(
        method: String,
        url: HttpUrl,
    ): GatewayCapabilityKey {
        // Normalize dynamic task/run ID segments so per-endpoint negative caching never poisons /boards.
        val normalized =
            url.encodedPath
                .replace(Regex("/tasks/[^/]+/comments$"), "/tasks/{id}/comments")
                .replace(Regex("/tasks/[^/]+/reassign$"), "/tasks/{id}/reassign")
                .replace(Regex("/tasks/[^/]+/log$"), "/tasks/{id}/log")
                .replace(Regex("/tasks/[^/]+$"), "/tasks/{id}")
                .replace(Regex("/runs/[^/]+/terminate$"), "/runs/{id}/terminate")
                .replace(Regex("/runs/[^/]+$"), "/runs/{id}")
        return probeKey("$method $normalized")
    }

    private fun isNegativeCached(): Boolean = capabilityCache.support(probeKey()) == CapabilitySupport.UNSUPPORTED

    private fun requireSafeSegment(
        value: String,
        label: String,
    ): String {
        val trimmed = value.trim()
        if (trimmed.isEmpty() || ".." in trimmed || !kanbanSafeSegmentPattern.matches(trimmed)) {
            throw ApiException("无效的$label", 400)
        }
        return trimmed
    }

    suspend fun probeBoards(): CachedProbeResult<List<KanbanBoardSummary>> =
        capabilityCache.probeHttpOnce(probeKey(), resourceScoped = false) {
            val url = baseEndpoint.newBuilder().addPathSegment("boards").build()
            val parsed = executeStrictJson(url, method = "GET")
            projectKanbanBoards(parsed)
        }

    suspend fun loadBoard(
        boardSlug: String,
        includeArchived: Boolean = false,
    ): CachedProbeResult<KanbanBoardSnapshot> {
        if (isNegativeCached()) return CachedProbeResult.Unsupported
        val slug =
            try {
                requireSafeSegment(boardSlug, "看板标识")
            } catch (error: ApiException) {
                return CachedProbeResult.Denied(error.message.orEmpty())
            }
        val url =
            baseEndpoint
                .newBuilder()
                .addPathSegment("board")
                .addQueryParameter("board", slug)
                .addQueryParameter("include_archived", includeArchived.toString())
                .build()
        val endpointKey = endpointProbeKey("GET", url)
        if (capabilityCache.support(endpointKey) == CapabilitySupport.UNSUPPORTED) return CachedProbeResult.Unsupported
        return executeReadProbe(resourceScoped = true, capabilityKey = endpointKey) {
            val json = executeStrictJson(url, method = "GET") as? JSONObject ?: throw ApiException("看板数据格式无效", 502)
            projectKanbanBoardSnapshot(json, slug)
        }
    }

    suspend fun loadTaskDetail(
        boardSlug: String,
        taskId: String,
        includeLog: Boolean = true,
        tailBytes: Int = MAX_KANBAN_LOG_TAIL_BYTES,
    ): CachedProbeResult<KanbanTaskDetail> {
        if (isNegativeCached()) return CachedProbeResult.Unsupported
        val slug: String
        val cleanTaskId: String
        try {
            slug = requireSafeSegment(boardSlug, "看板标识")
            cleanTaskId = requireSafeSegment(taskId, "任务标识")
        } catch (error: ApiException) {
            return CachedProbeResult.Denied(error.message.orEmpty())
        }
        val detailUrl =
            baseEndpoint
                .newBuilder()
                .addPathSegment("tasks")
                .addPathSegment(cleanTaskId)
                .addQueryParameter("board", slug)
                .build()
        val detailKey = endpointProbeKey("GET", detailUrl)
        if (capabilityCache.support(detailKey) == CapabilitySupport.UNSUPPORTED) return CachedProbeResult.Unsupported
        val detailProbe =
            executeReadProbe(resourceScoped = true, capabilityKey = detailKey) {
                val json = executeStrictJson(detailUrl, method = "GET") as? JSONObject ?: throw ApiException("任务详情格式无效", 502)
                val detail = projectKanbanTaskDetail(json)
                if (detail.card.id != cleanTaskId) throw ApiException("任务详情标识不匹配", 502)
                detail
            }
        if (detailProbe !is CachedProbeResult.Available || !includeLog) {
            return detailProbe
        }
        val logProbe = loadTaskLog(slug, cleanTaskId, tailBytes)
        return when (logProbe) {
            is CachedProbeResult.Available ->
                CachedProbeResult.Available(
                    detailProbe.value.copy(
                        runLogTail = logProbe.value.first,
                        runLogTruncated = logProbe.value.second,
                    ),
                )
            else -> detailProbe
        }
    }

    suspend fun loadTaskLog(
        boardSlug: String,
        taskId: String,
        tailBytes: Int = MAX_KANBAN_LOG_TAIL_BYTES,
    ): CachedProbeResult<Pair<String, Boolean>> {
        if (isNegativeCached()) return CachedProbeResult.Unsupported
        val slug: String
        val cleanTaskId: String
        try {
            slug = requireSafeSegment(boardSlug, "看板标识")
            cleanTaskId = requireSafeSegment(taskId, "任务标识")
        } catch (error: ApiException) {
            return CachedProbeResult.Denied(error.message.orEmpty())
        }
        val boundedTail = tailBytes.coerceIn(1, MAX_KANBAN_LOG_TAIL_BYTES)
        val url =
            baseEndpoint
                .newBuilder()
                .addPathSegment("tasks")
                .addPathSegment(cleanTaskId)
                .addPathSegment("log")
                .addQueryParameter("board", slug)
                .addQueryParameter("tail", boundedTail.toString())
                .build()
        val logKey = endpointProbeKey("GET", url)
        if (capabilityCache.support(logKey) == CapabilitySupport.UNSUPPORTED) return CachedProbeResult.Unsupported
        return executeReadProbe(resourceScoped = true, capabilityKey = logKey) {
            val raw = executeStrictJson(url, method = "GET")
            val (text, serverTruncated) =
                when (raw) {
                    is JSONObject -> {
                        val content =
                            (raw.opt("log") as? String)
                                ?: (raw.opt("text") as? String)
                                ?: (raw.opt("output") as? String)
                                ?: ""
                        content to (raw.opt("truncated") == true)
                    }
                    is String -> raw to false
                    else -> "" to false
                }
            val scrubbed = sanitizeFreeTextHostPaths(text)
            val truncated = serverTruncated || scrubbed.length > MAX_KANBAN_LOG_TAIL_BYTES
            scrubbed.take(MAX_KANBAN_LOG_TAIL_BYTES) to truncated
        }
    }

    suspend fun activeWorkers(): CachedProbeResult<List<KanbanActiveWorker>> {
        if (isNegativeCached()) return CachedProbeResult.Unsupported
        val workersKey = activeWorkersProbeKey()
        if (capabilityCache.support(workersKey) == CapabilitySupport.UNSUPPORTED) return CachedProbeResult.Unsupported
        val url =
            baseEndpoint
                .newBuilder()
                .addPathSegment("workers")
                .addPathSegment("active")
                .build()
        return executeReadProbe(resourceScoped = false, capabilityKey = workersKey) {
            projectActiveWorkers(executeStrictJson(url, method = "GET")).also {
                capabilityCache.markSupported(workersKey)
            }
        }
    }

    suspend fun loadRun(runId: String): CachedProbeResult<KanbanRunSnapshot> {
        if (isNegativeCached()) return CachedProbeResult.Unsupported
        val cleanRunId =
            try {
                requireSafeSegment(runId, "运行标识")
            } catch (error: ApiException) {
                return CachedProbeResult.Denied(error.message.orEmpty())
            }
        val url =
            baseEndpoint
                .newBuilder()
                .addPathSegment("runs")
                .addPathSegment(cleanRunId)
                .build()
        val runKey = endpointProbeKey("GET", url)
        if (capabilityCache.support(runKey) == CapabilitySupport.UNSUPPORTED) return CachedProbeResult.Unsupported
        return executeReadProbe(resourceScoped = true, capabilityKey = runKey) {
            val json = executeStrictJson(url, method = "GET") as? JSONObject ?: throw ApiException("运行状态格式无效", 502)
            projectKanbanRun(json, cleanRunId)
        }
    }

    fun validateCreateTaskFields(
        fields: JSONObject,
        authorizedProfiles: Set<String>? = null,
    ): JSONObject {
        for (key in fields.keys()) {
            if (key in FORBIDDEN_KANBAN_FIELDS || key !in allowedKanbanCreateKeys) {
                throw ApiException("看板新建任务不允许提交字段：$key", 400)
            }
        }
        val title = (fields.opt("title") as? String)?.trim().orEmpty()
        if (title.isEmpty() || title.codePointCount(0, title.length) > 200) {
            throw ApiException("任务标题须为 1 至 200 字", 400)
        }
        if (fields.has("body") && !fields.isNull("body")) {
            val body = fields.opt("body") as? String ?: throw ApiException("任务描述格式无效", 400)
            if (body.codePointCount(0, body.length) > 20_000) throw ApiException("任务描述不能超过 20000 字", 400)
        }
        validateOptionalAssignee(fields, authorizedProfiles, allowEmptyUnassign = false)
        validateOptionalPriorityAndModel(fields)
        if (fields.has("triage") && !fields.isNull("triage") && fields.opt("triage") !is Boolean) {
            throw ApiException("triage 必须为布尔值", 400)
        }
        if (fields.has("idempotency_key") && !fields.isNull("idempotency_key")) {
            val key = (fields.opt("idempotency_key") as? String)?.trim().orEmpty()
            if (!kanbanIdempotencyKeyPattern.matches(key)) {
                throw ApiException("幂等键格式无效", 400)
            }
        }
        return JSONObject(fields.toString())
    }

    fun validatePatchTaskFields(
        fields: JSONObject,
        authorizedProfiles: Set<String>? = null,
    ): JSONObject {
        if (fields.length() == 0) throw ApiException("请至少提供一项要修改的任务字段", 400)
        for (key in fields.keys()) {
            if (key in FORBIDDEN_KANBAN_FIELDS || key !in allowedKanbanPatchKeys) {
                throw ApiException("看板编辑任务不允许提交字段：$key", 400)
            }
        }
        if (fields.has("title")) {
            val title = (fields.opt("title") as? String)?.trim().orEmpty()
            if (title.isEmpty() || title.codePointCount(0, title.length) > 200) {
                throw ApiException("任务标题须为 1 至 200 字", 400)
            }
        }
        if (fields.has("body") && !fields.isNull("body")) {
            val body = fields.opt("body") as? String ?: throw ApiException("任务描述格式无效", 400)
            if (body.codePointCount(0, body.length) > 20_000) throw ApiException("任务描述不能超过 20000 字", 400)
        }
        if (fields.has("status") && !fields.isNull("status")) {
            val status = (fields.opt("status") as? String)?.trim().orEmpty()
            if (status.isEmpty() || status.length > 64) throw ApiException("无效的任务状态", 400)
        }
        if (fields.has("block_reason") && !fields.isNull("block_reason")) {
            val blockReason = fields.opt("block_reason") as? String ?: throw ApiException("阻塞原因格式无效", 400)
            if (blockReason.codePointCount(0, blockReason.length) > 1000) throw ApiException("阻塞原因最多 1000 字", 400)
        }
        if (fields.has("summary") && !fields.isNull("summary")) {
            val summary = fields.opt("summary") as? String ?: throw ApiException("任务总结格式无效", 400)
            if (summary.codePointCount(0, summary.length) > 4000) throw ApiException("任务总结最多 4000 字", 400)
        }
        for (boolKey in listOf("clear_model_override", "clear_reasoning_effort")) {
            if (fields.has(boolKey) && fields.opt(boolKey) !is Boolean) {
                throw ApiException("$boolKey 必须为布尔值", 400)
            }
        }
        validateOptionalAssignee(fields, authorizedProfiles, allowEmptyUnassign = true)
        validateOptionalPriorityAndModel(fields)
        return JSONObject(fields.toString())
    }

    private fun validateOptionalAssignee(
        fields: JSONObject,
        authorizedProfiles: Set<String>?,
        allowEmptyUnassign: Boolean = false,
    ) {
        if (!fields.has("assignee") || fields.isNull("assignee")) return
        val raw = fields.opt("assignee") as? String ?: throw ApiException("指派的 Bot 名称无效", 400)
        val assignee = raw.trim()
        if (assignee.isEmpty()) {
            if (allowEmptyUnassign) return
            throw ApiException("指派的 Bot 名称无效", 400)
        }
        if (!nativeProfileName.matches(assignee)) {
            throw ApiException("指派的 Bot 名称无效", 400)
        }
        if (authorizedProfiles != null && assignee !in authorizedProfiles) {
            throw ApiException("不能指派未授权的 Bot：$assignee", 403)
        }
    }

    private fun validateOptionalPriorityAndModel(fields: JSONObject) {
        if (fields.has("priority") && !fields.isNull("priority")) {
            val priority = fields.nativeInteger("priority") ?: throw ApiException("优先级必须为整数", 400)
            if (priority !in 0L..10L) throw ApiException("优先级超出范围", 400)
        }
        if (fields.has("model_override") && !fields.isNull("model_override")) {
            val model = (fields.opt("model_override") as? String)?.trim().orEmpty()
            if (model.isEmpty() || model.codePointCount(0, model.length) > 200) throw ApiException("模型覆盖格式无效", 400)
        }
        if (fields.has("provider_override") && !fields.isNull("provider_override")) {
            val provider = (fields.opt("provider_override") as? String)?.trim().orEmpty()
            if (provider.isEmpty() || provider.codePointCount(0, provider.length) > 100) throw ApiException("服务商覆盖格式无效", 400)
        }
        if (fields.has("reasoning_effort") && !fields.isNull("reasoning_effort")) {
            val effort = (fields.opt("reasoning_effort") as? String)?.trim().orEmpty()
            if (effort !in allowedReasoningEfforts) throw ApiException("无效的推理档位", 400)
        }
    }

    suspend fun createTask(
        boardSlug: String,
        draft: KanbanTaskWriteDraft,
        authorizedProfiles: Set<String>? = null,
        beforeSend: () -> Unit = {},
        idempotencyKey: String = draft.idempotencyKey?.trim()?.takeIf(String::isNotEmpty) ?: Api.newIdempotencyKey(),
    ): KanbanWriteOutcome<KanbanTaskCard> {
        val payload =
            JSONObject()
                .put("title", draft.title.trim())
                .put("idempotency_key", idempotencyKey)
                .apply {
                    if (draft.body.isNotBlank()) put("body", draft.body)
                    val assignee = draft.assignee?.trim().orEmpty()
                    if (assignee.isNotEmpty()) put("assignee", assignee)
                    put("priority", draft.priority)
                    val modelOverride = draft.modelOverride?.trim().orEmpty()
                    if (modelOverride.isNotEmpty()) put("model_override", modelOverride)
                    val providerOverride = draft.providerOverride?.trim().orEmpty()
                    if (providerOverride.isNotEmpty()) put("provider_override", providerOverride)
                    val reasoningEffort = draft.reasoningEffort?.trim().orEmpty()
                    if (reasoningEffort.isNotEmpty()) put("reasoning_effort", reasoningEffort)
                }
        return createTaskRaw(boardSlug, payload, authorizedProfiles, beforeSend)
    }

    suspend fun createTaskRaw(
        boardSlug: String,
        fields: JSONObject,
        authorizedProfiles: Set<String>? = null,
        beforeSend: () -> Unit = {},
    ): KanbanWriteOutcome<KanbanTaskCard> {
        if (isNegativeCached()) return KanbanWriteOutcome.Unavailable
        val slug: String
        val validated: JSONObject
        try {
            slug = requireSafeSegment(boardSlug, "看板标识")
            validated = validateCreateTaskFields(fields, authorizedProfiles)
        } catch (error: ApiException) {
            return KanbanWriteOutcome.Rejected(error.message.orEmpty().ifBlank { "任务参数无效" })
        }
        val url =
            baseEndpoint
                .newBuilder()
                .addPathSegment("tasks")
                .addQueryParameter("board", slug)
                .build()
        return executeWrite(url, "POST", validated, beforeSend) { parsed ->
            val obj = parsed as? JSONObject ?: throw uncertainWriteResponse("看板返回格式无效")
            val cardObj = obj.optJSONObject("task") ?: obj
            projectKanbanTaskCard(cardObj) ?: throw uncertainWriteResponse("看板返回任务无效")
        }
    }

    suspend fun patchTaskRaw(
        boardSlug: String,
        taskId: String,
        fields: JSONObject,
        authorizedProfiles: Set<String>? = null,
        beforeSend: () -> Unit = {},
    ): KanbanWriteOutcome<KanbanTaskCard> {
        if (isNegativeCached()) return KanbanWriteOutcome.Unavailable
        val slug: String
        val cleanId: String
        val validated: JSONObject
        try {
            slug = requireSafeSegment(boardSlug, "看板标识")
            cleanId = requireSafeSegment(taskId, "任务标识")
            validated = validatePatchTaskFields(fields, authorizedProfiles)
        } catch (error: ApiException) {
            return KanbanWriteOutcome.Rejected(error.message.orEmpty().ifBlank { "任务修改参数无效" })
        }
        val url =
            baseEndpoint
                .newBuilder()
                .addPathSegment("tasks")
                .addPathSegment(cleanId)
                .addQueryParameter("board", slug)
                .build()
        return executeWrite(url, "PATCH", validated, beforeSend) { parsed ->
            val obj = parsed as? JSONObject ?: throw uncertainWriteResponse("看板返回格式无效")
            val cardObj = obj.optJSONObject("task") ?: obj
            val card = projectKanbanTaskCard(cardObj) ?: throw uncertainWriteResponse("看板返回任务无效")
            if (card.id != cleanId) throw uncertainWriteResponse("看板返回任务标识不匹配")
            card
        }
    }

    suspend fun addComment(
        boardSlug: String,
        taskId: String,
        body: String,
        beforeSend: () -> Unit = {},
    ): KanbanWriteOutcome<KanbanCommentItem?> {
        if (isNegativeCached()) return KanbanWriteOutcome.Unavailable
        val slug: String
        val cleanId: String
        try {
            slug = requireSafeSegment(boardSlug, "看板标识")
            cleanId = requireSafeSegment(taskId, "任务标识")
        } catch (error: ApiException) {
            return KanbanWriteOutcome.Rejected(error.message.orEmpty())
        }
        val trimmed = body.trim()
        if (trimmed.isEmpty() || trimmed.codePointCount(0, trimmed.length) > 4_000) {
            return KanbanWriteOutcome.Rejected("评论须为 1 至 4000 字")
        }
        val payload = JSONObject().put("author", "mobile").put("body", trimmed)
        val url =
            baseEndpoint
                .newBuilder()
                .addPathSegment("tasks")
                .addPathSegment(cleanId)
                .addPathSegment("comments")
                .addQueryParameter("board", slug)
                .build()
        return executeWrite(url, "POST", payload, beforeSend) { parsed ->
            val obj = parsed as? JSONObject ?: throw uncertainWriteResponse("评论返回格式无效")
            val commentObj = obj.optJSONObject("comment")
            if (commentObj != null && (commentObj.has("body") || commentObj.has("id"))) {
                return@executeWrite projectKanbanComment(commentObj)
            }
            if (obj.has("body") || obj.has("id")) {
                return@executeWrite projectKanbanComment(obj)
            }
            // Upstream 1.1.2 plugin_api.py:886-893 responds {"ok": true} without a comment row; caller re-reads detail.
            val ok = obj.opt("ok") as? Boolean ?: throw uncertainWriteResponse("评论返回内容不完整")
            if (!ok) throw uncertainWriteResponse("服务端未确认评论发布成功")
            null
        }
    }

    suspend fun reassignTask(
        boardSlug: String,
        taskId: String,
        targetProfile: String,
        authorizedProfiles: Set<String>,
        reclaimFirst: Boolean = false,
        beforeSend: () -> Unit = {},
    ): KanbanWriteOutcome<KanbanReassignReceipt> {
        if (isNegativeCached()) return KanbanWriteOutcome.Unavailable
        val slug: String
        val cleanId: String
        try {
            slug = requireSafeSegment(boardSlug, "看板标识")
            cleanId = requireSafeSegment(taskId, "任务标识")
        } catch (error: ApiException) {
            return KanbanWriteOutcome.Rejected(error.message.orEmpty())
        }
        val cleanProfile = targetProfile.trim()
        if (!nativeProfileName.matches(cleanProfile) || cleanProfile !in authorizedProfiles) {
            return KanbanWriteOutcome.Rejected("所选改派 Bot 不在当前账号已授权目录中")
        }
        // Upstream plugin_api.py:1118-35 defaults reclaim_first to false; only reclaim when explicitly confirmed.
        val payload = JSONObject().put("profile", cleanProfile).put("reclaim_first", reclaimFirst)
        val url =
            baseEndpoint
                .newBuilder()
                .addPathSegment("tasks")
                .addPathSegment(cleanId)
                .addPathSegment("reassign")
                .addQueryParameter("board", slug)
                .build()
        return executeWrite(url, "POST", payload, beforeSend) { parsed ->
            val obj = parsed as? JSONObject ?: throw uncertainWriteResponse("改派返回格式无效")
            val taskObj = obj.optJSONObject("task")
            if (taskObj != null) {
                val card = projectKanbanTaskCard(taskObj) ?: throw uncertainWriteResponse("改派返回任务无效")
                if (card.id != cleanId) throw uncertainWriteResponse("改派返回任务标识不匹配")
                return@executeWrite KanbanReassignReceipt(taskId = card.id, assignee = card.assignee, card = card)
            }
            // Upstream 1.1.2 plugin_api.py:1124-1135 responds {"ok": true, "task_id": ..., "assignee": ...}.
            val ok = obj.opt("ok") as? Boolean ?: throw uncertainWriteResponse("改派返回缺少确认状态")
            if (!ok) throw uncertainWriteResponse("服务端未确认改派成功")
            val returnedTaskId = (obj.opt("task_id") as? String)?.trim().orEmpty()
            if (returnedTaskId.isEmpty() || returnedTaskId != cleanId) {
                throw uncertainWriteResponse("改派返回任务标识不匹配")
            }
            val nextAssignee =
                when {
                    !obj.has("assignee") || obj.isNull("assignee") -> null
                    obj.opt("assignee") is String -> (obj.opt("assignee") as String).trim().ifEmpty { null }
                    else -> throw uncertainWriteResponse("改派返回指派对象无效")
                }
            KanbanReassignReceipt(taskId = returnedTaskId, assignee = nextAssignee, card = null)
        }
    }

    suspend fun terminateRun(
        runId: String,
        confirmed: Boolean,
        boardSlug: String,
        taskId: String,
        reason: String? = null,
        beforeSend: () -> Unit = {},
    ): KanbanWriteOutcome<Boolean> {
        if (isNegativeCached()) return KanbanWriteOutcome.Unavailable
        if (!confirmed) return KanbanWriteOutcome.Rejected("终止运行中的 Worker 需要二次确认")
        val cleanBoard: String
        val cleanRunId: String
        try {
            // Keep (board, task, runId) strictly validated locally; wire sends board + run_id (+ optional reason).
            cleanBoard = requireSafeSegment(boardSlug, "看板标识")
            requireSafeSegment(taskId, "任务标识")
            cleanRunId = requireSafeSegment(runId, "运行标识")
        } catch (error: ApiException) {
            return KanbanWriteOutcome.Rejected(error.message.orEmpty())
        }
        val cleanTaskId = taskId.trim()
        // Upstream plugin_api.py:1066-1084 accepts board + run_id (+ optional reason), not request-body task_id.
        val payload =
            JSONObject().apply {
                reason?.trim()?.takeIf(String::isNotEmpty)?.let { put("reason", it.take(500)) }
            }
        val url =
            baseEndpoint
                .newBuilder()
                .addPathSegment("runs")
                .addPathSegment(cleanRunId)
                .addPathSegment("terminate")
                .addQueryParameter("board", cleanBoard)
                .build()
        return executeWrite(url, "POST", payload, beforeSend) { parsed ->
            val obj = parsed as? JSONObject ?: throw uncertainWriteResponse("终止返回格式无效")
            val ok = obj.opt("ok") as? Boolean ?: throw uncertainWriteResponse("终止返回缺少确认状态")
            if (!ok) throw uncertainWriteResponse("服务端未确认终止运行")
            if (obj.has("task_id") && !obj.isNull("task_id")) {
                val returnedTask = (obj.opt("task_id") as? String)?.trim().orEmpty()
                if (returnedTask != cleanTaskId) throw uncertainWriteResponse("终止返回任务标识不匹配")
            }
            val returnedRun = obj.optRunIdString("run_id")
            if (returnedRun != cleanRunId) {
                throw uncertainWriteResponse("终止返回缺少或未匹配运行标识，请刷新看板核对运行状态")
            }
            true
        }
    }

    private suspend fun <T> executeReadProbe(
        resourceScoped: Boolean,
        capabilityKey: GatewayCapabilityKey = probeKey(),
        block: suspend () -> T,
    ): CachedProbeResult<T> =
        try {
            CachedProbeResult.Available(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiException) {
            when {
                error.httpCode == 401 -> throw error
                error.httpCode == 403 -> CachedProbeResult.Denied(error.message.orEmpty().ifBlank { "没有权限" })
                error.httpCode == 405 || error.httpCode == 501 || (error.httpCode == 404 && !resourceScoped) -> {
                    capabilityCache.markUnsupported(capabilityKey)
                    CachedProbeResult.Unsupported
                }
                error.httpCode == 404 -> CachedProbeResult.ResourceUnavailable("看板条目不存在")
                else -> CachedProbeResult.TransientFailure(error)
            }
        } catch (error: Exception) {
            CachedProbeResult.TransientFailure(error)
        }

    private fun uncertainWriteResponse(message: String): ApiException =
        ApiException(
            message = message,
            httpCode = 502,
            retryable = false,
            maybeAccepted = true,
        )

    private suspend fun <T> executeWrite(
        url: HttpUrl,
        method: String,
        body: JSONObject,
        beforeSend: () -> Unit,
        decode: (Any) -> T,
    ): KanbanWriteOutcome<T> {
        val endpointKey = endpointProbeKey(method, url)
        if (capabilityCache.support(endpointKey) == CapabilitySupport.UNSUPPORTED) {
            return KanbanWriteOutcome.Unavailable
        }
        return try {
            val parsed = executeStrictJson(url, method = method, body = body, beforeSend = beforeSend)
            KanbanWriteOutcome.Applied(decode(parsed))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiException) {
            when {
                error is AuthRefreshBackoffApiException ||
                    error is ServiceReadDeferred ||
                    error is RpcActionDeferred -> throw error
                error.httpCode == 401 || error.httpCode == 429 -> throw error
                error.httpCode == 403 -> KanbanWriteOutcome.Rejected("当前账号无权修改此看板任务")
                error.httpCode == 404 || error.httpCode == 405 || error.httpCode == 501 -> {
                    if (error.httpCode == 405 || error.httpCode == 501) capabilityCache.markUnsupported(endpointKey)
                    KanbanWriteOutcome.Unavailable
                }
                error.httpCode == 409 ->
                    KanbanWriteOutcome.Blocked(
                        sanitizeFreeTextHostPaths(error.message.orEmpty()).ifBlank { "看板状态冲突，请刷新后重试" },
                    )
                error.maybeAccepted ->
                    KanbanWriteOutcome.UnknownOutcome(
                        error.message.orEmpty().ifBlank { "请求已发出但未收到明确回执，请刷新看板核对，系统不会自动重发。" },
                    )
                else -> KanbanWriteOutcome.Rejected(error.message.orEmpty().ifBlank { "看板操作未能完成" })
            }
        }
    }

    private suspend fun executeStrictJson(
        url: HttpUrl,
        method: String,
        body: JSONObject? = null,
        beforeSend: () -> Unit = {},
    ): Any {
        val write = method != "GET"
        val requestBody =
            if (write) {
                OneShotRequestBody(body?.toString().orEmpty().encodeToByteArray(), "application/json".toMediaType())
            } else {
                null
            }
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .method(method, requestBody)
                .apply { if (write) tag(NativeWriteGuard::class.java, NativeWriteGuard(beforeSend)) }
                .build()
        beforeSend()
        return http.newCall(request).awaitResponse(
            onFailure = { err -> mapKanbanTransportFailure(err, write) },
        ) { response ->
            try {
                if (!response.isSuccessful) {
                    val conflictDetail =
                        if (response.code == 409) {
                            extractSanitizedErrorDetail(response)
                        } else {
                            null
                        }
                    val retryAfterHeader = if (response.code == 429 || response.code == 503) response.header("Retry-After") else null
                    val dateHeader = if (response.code == 429 || response.code == 503) response.header("Date") else null
                    throw KanbanHttpException(
                        message = conflictDetail ?: httpMessage(response.code),
                        httpCode = response.code,
                        retryable = response.code == 429 || (response.code in 500..599 && response.code != 501),
                        maybeAccepted = write && (response.code == 408 || (response.code in 500..599 && response.code != 501)),
                        retryAfterHeader = retryAfterHeader,
                        dateHeader = dateHeader,
                    )
                }
                val source = response.body.source()
                if (response.body.contentLength() > MAX_KANBAN_HTTP_BYTES || source.request(MAX_KANBAN_HTTP_BYTES + 1)) {
                    throw ApiException(
                        "看板返回数据超过 1 MiB 上限",
                        503,
                        retryable = !write,
                        maybeAccepted = write,
                    )
                }
                val raw =
                    Charsets.UTF_8
                        .newDecoder()
                        .decode(ByteBuffer.wrap(source.readByteArray()))
                        .toString()
                if (raw.isBlank()) {
                    if (write) {
                        throw uncertainWriteResponse("看板已返回成功状态但响应内容为空，请刷新看板核对。")
                    }
                    JSONObject()
                } else {
                    StrictJsonReader(raw, skipKeys = kanbanSkippedResponseKeys).read()
                }
            } catch (error: Exception) {
                when (error) {
                    is ApiException -> throw error
                    is JSONException,
                    is IllegalArgumentException,
                    is CharacterCodingException,
                    ->
                        throw ApiException(
                            "看板数据格式无效",
                            502,
                            retryable = false,
                            maybeAccepted = write,
                        )
                    is IOException ->
                        throw ApiException(
                            "读取看板响应失败",
                            503,
                            retryable = !write,
                            maybeAccepted = write,
                        )
                    else -> throw error
                }
            }
        }
    }

    private fun extractSanitizedErrorDetail(response: Response): String? {
        val snippet = runCatching { response.peekBody(4096).string() }.getOrNull() ?: return null
        val json = runCatching { StrictJsonReader(snippet, skipKeys = kanbanSkippedResponseKeys).read() as? JSONObject }.getOrNull()
        val raw =
            (json?.opt("detail") as? String)
                ?: (json?.opt("error") as? String)
                ?: (json?.opt("message") as? String)
                ?: return null
        return sanitizeFreeTextHostPaths(raw).take(300).takeIf { it.isNotEmpty() }
    }
}

internal fun mapKanbanTransportFailure(
    err: Throwable,
    write: Boolean,
): Throwable {
    val unwrapped = if (err is NativeWriteGuardAbortedException) err.originalCause else err
    if (unwrapped is DeferredServiceReadIOException) return unwrapped.deferred
    if (unwrapped is AuthRefreshBackoffIOException) return unwrapped.toApiException()
    if (unwrapped is AuthRefreshBackoffException) return AuthRefreshBackoffApiException(unwrapped)
    if (unwrapped is ServiceReadDeferred ||
        unwrapped is RpcActionDeferred ||
        unwrapped is AuthRefreshBackoffApiException
    ) {
        return unwrapped
    }
    val cause = unwrapped.cause
    if (cause is DeferredServiceReadIOException) return cause.deferred
    if (cause is AuthRefreshBackoffIOException) return cause.toApiException()
    if (cause is AuthRefreshBackoffException) return AuthRefreshBackoffApiException(cause)
    if (cause is ServiceReadDeferred || cause is RpcActionDeferred || cause is AuthRefreshBackoffApiException) {
        return cause
    }
    return ApiException("看板服务暂不可用", retryable = true, maybeAccepted = write)
}

internal fun projectKanbanBoards(parsed: Any): List<KanbanBoardSummary> {
    val rows =
        when (parsed) {
            is JSONArray -> parsed
            is JSONObject -> parsed.optJSONArray("boards") ?: parsed.optJSONArray("items") ?: JSONArray()
            else -> throw ApiException("看板目录格式无效", 502)
        }
    return buildList {
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val slug = (row.opt("slug") as? String)?.trim()?.takeIf(kanbanSafeSegmentPattern::matches) ?: continue
            val name = sanitizeFreeTextHostPaths((row.opt("name") as? String).orEmpty()).ifBlank { slug }.take(120)
            val taskCount = row.nativeInteger("task_count")?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt() ?: 0
            val isCurrent = row.opt("is_current") == true || row.opt("current") == true
            add(KanbanBoardSummary(slug = slug, name = name, taskCount = taskCount, isCurrent = isCurrent))
        }
    }
}

internal fun projectKanbanBoardSnapshot(
    json: JSONObject,
    activeSlug: String,
): KanbanBoardSnapshot {
    val rawColumns = json.optJSONArray("columns")
    val columnTotals = LinkedHashMap<String, Int>()
    val inlineColumnTasks = ArrayList<Pair<String, JSONArray?>>()
    val columns =
        buildList {
            if (rawColumns != null) {
                for (index in 0 until rawColumns.length()) {
                    when (val entry = rawColumns.opt(index)) {
                        is String -> entry.trim().takeIf { it.isNotEmpty() }?.let(::add)
                        is JSONObject -> {
                            val col =
                                (entry.opt("id") as? String)?.trim()
                                    ?: (entry.opt("status") as? String)?.trim()
                                    ?: (entry.opt("name") as? String)?.trim()
                            if (!col.isNullOrEmpty()) {
                                add(col)
                                entry.nativeInteger("total")?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt()?.let { total ->
                                    columnTotals[col] = total
                                }
                                inlineColumnTasks.add(col to entry.optJSONArray("tasks"))
                            }
                        }
                    }
                }
            }
        }.distinct()
    val grouped = LinkedHashMap<String, MutableList<KanbanTaskCard>>()
    columns.forEach { grouped[it] = ArrayList() }
    val seenCardIds = HashSet<String>()

    fun addCards(
        arr: JSONArray?,
        fallbackStatus: String? = null,
    ) {
        if (arr == null) return
        for (index in 0 until arr.length()) {
            val row = arr.optJSONObject(index) ?: continue
            val card = projectKanbanTaskCard(row, fallbackStatus) ?: continue
            if (seenCardIds.add(card.id)) {
                grouped.getOrPut(card.status) { ArrayList() }.add(card)
            }
        }
    }

    inlineColumnTasks.forEach { (col, arr) ->
        addCards(arr, fallbackStatus = col)
    }
    val tasksByColObj = json.optJSONObject("tasks_by_column") ?: json.optJSONObject("columns_tasks")
    if (tasksByColObj != null) {
        for (colKey in tasksByColObj.keys()) {
            addCards(tasksByColObj.optJSONArray(colKey), fallbackStatus = colKey)
        }
    }
    addCards(json.optJSONArray("tasks"))
    val finalColumns = (columns + grouped.keys).distinct()
    val boards =
        if (json.has("boards")) {
            projectKanbanBoards(json)
        } else {
            emptyList()
        }
    return KanbanBoardSnapshot(
        available = true,
        boards = boards,
        activeBoardSlug = activeSlug,
        columns = finalColumns,
        tasksByColumn = grouped,
        columnTotals = columnTotals,
        loading = false,
        error = null,
    )
}

internal fun projectKanbanTaskCard(
    row: JSONObject,
    fallbackStatus: String? = null,
): KanbanTaskCard? {
    val id = (row.opt("id") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val title = sanitizeFreeTextHostPaths((row.opt("title") as? String).orEmpty()).ifBlank { "未命名任务" }.take(200)
    val status =
        (row.opt("status") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackStatus?.trim()?.takeIf { it.isNotEmpty() }
            ?: "todo"
    val priority = row.nativeInteger("priority")?.coerceIn(0L, 10L)?.toInt() ?: 0
    val assignee =
        (row.opt("assignee") as? String)?.trim()?.takeIf { it.isNotEmpty() && '/' !in it && '\\' !in it }
    val rawSummary = (row.opt("summary") as? String) ?: (row.opt("summary_preview") as? String) ?: ""
    val summaryPreview = sanitizeFreeTextHostPaths(rawSummary).take(300)
    val commentCount =
        row.nativeInteger("comment_count")?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt()
            ?: row.optJSONArray("comments")?.length()
            ?: 0
    // Upstream kanban_db.py:623 / plugin_api.py:224,1006-1018 may serialize run IDs as integers or strings.
    val activeRunId = row.optRunIdString("active_run_id", "current_run_id")
    val runStartedAt = row.optEpochSeconds("current_run_started_at")
    val blockReason = (row.opt("block_reason") as? String)?.let(::sanitizeFreeTextHostPaths)?.takeIf { it.isNotEmpty() }?.take(300)
    val modelOverride = (row.opt("model_override") as? String)?.trim()?.takeIf { it.isNotEmpty() }?.take(200)
    val providerOverride = (row.opt("provider_override") as? String)?.trim()?.takeIf { it.isNotEmpty() }?.take(100)
    val reasoningEffort = (row.opt("reasoning_effort") as? String)?.trim()?.takeIf { it in allowedReasoningEfforts }
    return KanbanTaskCard(
        id = id,
        title = title,
        status = status,
        priority = priority,
        assignee = assignee,
        summaryPreview = summaryPreview,
        commentCount = commentCount,
        activeRunId = activeRunId,
        currentRunStartedAt = runStartedAt,
        blockReason = blockReason,
        modelOverride = modelOverride,
        providerOverride = providerOverride,
        reasoningEffort = reasoningEffort,
    )
}

internal fun projectKanbanComment(row: JSONObject): KanbanCommentItem {
    val id = (row.opt("id") as? String)?.trim()?.ifEmpty { null } ?: "c-${row.optLong("created_at", 0L)}"
    val author = sanitizeFreeTextHostPaths((row.opt("author") as? String).orEmpty()).ifBlank { "未知" }.take(80)
    val body = sanitizeFreeTextHostPaths((row.opt("body") as? String).orEmpty()).take(4_000)
    val createdAt = row.optEpochSeconds("created_at") ?: 0L
    return KanbanCommentItem(id = id, author = author, body = body, createdAt = createdAt)
}

internal fun projectKanbanTaskDetail(json: JSONObject): KanbanTaskDetail {
    val taskObj = json.optJSONObject("task") ?: json
    val card = projectKanbanTaskCard(taskObj) ?: throw ApiException("任务详情缺少有效条目", 502)
    val body = sanitizeFreeTextHostPaths((taskObj.opt("body") as? String).orEmpty()).take(20_000)
    val fullSummary = sanitizeFreeTextHostPaths((taskObj.opt("summary") as? String).orEmpty()).take(4_000)
    val commentsArr = taskObj.optJSONArray("comments") ?: json.optJSONArray("comments")
    val comments =
        buildList {
            if (commentsArr != null) {
                for (index in 0 until commentsArr.length()) {
                    val row = commentsArr.optJSONObject(index) ?: continue
                    add(projectKanbanComment(row))
                }
            }
        }
    val runsArr = taskObj.optJSONArray("runs") ?: json.optJSONArray("runs")
    val runs =
        buildList {
            if (runsArr != null) {
                for (index in 0 until runsArr.length()) {
                    val row = runsArr.optJSONObject(index) ?: continue
                    val runId = row.optRunIdString("id", "run_id") ?: continue
                    val profile =
                        (row.opt("profile") as? String ?: row.opt("assignee") as? String)
                            ?.trim()
                            ?.takeIf(String::isNotEmpty)
                    val endedAt = row.optEpochSeconds("ended_at") ?: row.optEpochSeconds("finished_at")
                    val outcome =
                        (row.opt("outcome") as? String ?: row.opt("status") as? String)
                            ?.trim()
                            ?.takeIf(String::isNotEmpty)
                    add(KanbanTaskRunSummary(runId = runId, profile = profile, endedAt = endedAt, outcome = outcome))
                }
            }
        }
    return KanbanTaskDetail(
        card = card.copy(commentCount = maxOf(card.commentCount, comments.size)),
        body = body,
        fullSummary = fullSummary,
        comments = comments,
        runs = runs,
        detailLoaded = true,
    )
}

private fun projectActiveWorkers(parsed: Any): List<KanbanActiveWorker> {
    val rows =
        when (parsed) {
            is JSONArray -> parsed
            is JSONObject -> parsed.optJSONArray("workers") ?: parsed.optJSONArray("active") ?: JSONArray()
            else -> return emptyList()
        }
    return buildList {
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val runId = row.optRunIdString("run_id", "current_run_id", "active_run_id") ?: continue
            val taskId = (row.opt("task_id") as? String)?.trim().orEmpty()
            val board = (row.opt("board") as? String)?.trim().orEmpty()
            val assignee = (row.opt("assignee") as? String)?.trim()?.takeIf { it.isNotEmpty() && '/' !in it && '\\' !in it }
            val status = (row.opt("status") as? String)?.trim()?.ifBlank { "running" } ?: "running"
            val startedAt = row.optEpochSeconds("started_at")
            add(KanbanActiveWorker(runId, taskId, board, assignee, status, startedAt))
        }
    }
}

private fun projectKanbanRun(
    json: JSONObject,
    fallbackRunId: String,
): KanbanRunSnapshot {
    val row = json.optJSONObject("run") ?: json
    val runId = row.optRunIdString("id", "run_id") ?: fallbackRunId
    val taskId = (row.opt("task_id") as? String)?.trim().orEmpty()
    val status = (row.opt("status") as? String)?.trim()?.ifBlank { "unknown" } ?: "unknown"
    val assignee = (row.opt("assignee") as? String)?.trim()?.takeIf { it.isNotEmpty() && '/' !in it && '\\' !in it }
    val startedAt = row.optEpochSeconds("started_at")
    val finishedAt = row.optEpochSeconds("finished_at")
    val summary = sanitizeFreeTextHostPaths((row.opt("summary") as? String).orEmpty()).take(2_000)
    return KanbanRunSnapshot(runId, taskId, status, assignee, startedAt, finishedAt, summary)
}

private fun JSONObject.optRunIdString(vararg keys: String): String? {
    for (key in keys) {
        if (!has(key) || isNull(key)) continue
        val parsed =
            when (val raw = opt(key)) {
                is String -> raw.trim().takeIf { it.isNotEmpty() }
                is Long -> raw.takeIf { it > 0L }?.toString()
                is Int -> raw.takeIf { it > 0 }?.toString()
                is Short -> raw.takeIf { it > 0 }?.toString()
                is Byte -> raw.takeIf { it > 0 }?.toString()
                else -> null
            }
        if (parsed != null) return parsed
    }
    return null
}

private fun JSONObject.optEpochSeconds(key: String): Long? =
    when (val raw = opt(key)) {
        is Long -> raw.takeIf { it > 0L }
        is Int -> raw.toLong().takeIf { it > 0L }
        is Double -> raw.takeIf { it.isFinite() && it > 0.0 }?.toLong()
        else -> null
    }
