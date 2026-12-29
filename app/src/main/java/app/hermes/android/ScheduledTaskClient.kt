package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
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
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit

private const val MAX_CRON_AUX_BYTES = 1024L * 1024L

private const val CRON_ITEM_WRITE_RESTRICTED_NOTICE = "你只能查看这项任务"

private val cronPostNativeKeys =
    setOf(
        "name",
        "prompt",
        "schedule",
        "timezone",
        "deliver",
        "model",
        "provider",
        "base_url",
        "repeat",
        "catch_up",
        "grace_minutes",
        "skills",
        "script",
        "context_from",
        "enabled_toolsets",
        "workdir",
        "no_agent",
        "wrap_response",
        "paused_reason",
    )
private val cronPutOnlyFollowUpKeys =
    setOf(
        "reasoning_effort",
        "failure_deliver",
        "monitor_script",
        "monitor_url",
        "jitter_seconds",
        "attach_to_session",
        "skill",
        "interpreter",
        "pinned",
    )
private val allowedCronCreateKeys = cronPostNativeKeys + cronPutOnlyFollowUpKeys
private val allowedCronUpdateKeys = (allowedCronCreateKeys - "paused_reason") + "enabled"
private val allowedBlueprintOuterKeys =
    setOf(
        "key",
        "id",
        "title",
        "description",
        "category",
        "tags",
        "fields",
        "source",
        "plugin",
        "schedule",
        "scheduleHuman",
        "prefill",
    )
private val allowedBlueprintPrefillKeys = setOf("name", "prompt", "schedule", "timezone", "deliver")
private val skippedDeliveryTargetKeys = setOf("home_env_var")

internal enum class TaskAction(
    val path: String,
) {
    PAUSE("pause"),
    RESUME("resume"),
    TRIGGER("trigger"),
}

internal class ScheduledCreateRetryForbidden(
    code: Int,
    val savedId: String?,
    val followUpFailed: Boolean = false,
    val failedFields: List<String> = emptyList(),
) : ApiException(
        when {
            followUpFailed && savedId != null ->
                "计划已创建并启用，但部分高级选项未能保存。请打开该计划核对，避免重复创建。"
            savedId != null ->
                "已保存，未能开始定时执行。请先查看任务，避免重复创建。"
            else ->
                "无法确认是否创建成功。请先查看任务，避免重复创建。"
        },
        code,
    )

internal class ScheduledJobMissingException(
    message: String = "此 Bot 的任务列表中已找不到该任务",
) : ApiException(message, 404)

internal class ScheduledTaskPausedException(
    message: String = "该任务当前已暂停，请先确认启用后再立即执行",
) : ApiException(message, 409, maybeAccepted = false)

internal data class CronCreateWithReasoningResult(
    val task: ScheduledTask,
    val reasoningApplied: Boolean,
    val warning: String? = null,
)

internal data class MultiBotCronOverviewResult(
    val items: List<MultiBotCronJobItem>,
    val failedProfiles: Map<String, String> = emptyMap(),
)

internal class ScheduledTaskClient(
    origin: HttpUrl,
    client: OkHttpClient,
    val profile: String,
    val allowItemWrites: Boolean = true,
    private val writeGuard: NativeWriteGuard? = null,
    private val activation: PausedCronActivation? = null,
    private val automaticReadAccess: WorkspaceReadAccess? = null,
    private val authorizedRoomDeliveries: () -> Set<String> = { emptySet() },
) {
    private val jobs = requireNotNull(origin.resolve("/api/cron/jobs"))
    private val deliveryTargetsEndpoint = requireNotNull(origin.resolve("/api/cron/delivery-targets"))
    private val blueprintsEndpoint = requireNotNull(origin.resolve("/api/cron/blueprints"))
    private val blueprintInstantiateEndpoint = requireNotNull(origin.resolve("/api/cron/blueprints/instantiate"))
    private val sessions = requireNotNull(origin.resolve("/api/sessions"))
    private val http =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()

    // An expired keep-alive socket can be recovered before these read-only responses.
    // Keep every mutation on the single-attempt transport, including calls with an empty body.
    private val readHttp = http.newBuilder().retryOnConnectionFailure(true).build()

    private fun newCall(request: Request): Call = (if (request.method == "GET") readHttp else http).newCall(request)

    @Volatile
    private var listedIds: Set<String> = emptySet()

    @Volatile
    private var verifiedDeliverTargets: Set<String>? = null

    internal fun authorizedRoomTargets(): Set<String> = authorizedRoomDeliveries()

    private fun checkProfile() {
        if (!nativeProfileName.matches(profile) || profile in setOf("all", "current")) {
            throw ApiException("有同名 Bot，请重新选择", 400)
        }
    }

    suspend fun list(): List<ScheduledTask> = listForOwner(guarded = false)

    private suspend fun listForOwner(guarded: Boolean): List<ScheduledTask> =
        request(jobs, guardRead = guarded) { raw ->
            val rows = if (guarded) StrictJsonReader(raw).read() as JSONArray else JSONArray(raw)
            val tasks = List(rows.length()) { checkedJob(rows.getJSONObject(it)) }
            if (tasks.distinctBy { it.id }.size != tasks.size) throw ApiException("发现重复任务，请刷新后再试", 403)
            listedIds = tasks.mapTo(mutableSetOf()) { it.id }
            tasks
        }

    private fun checkedJob(
        row: JSONObject,
        id: String? = null,
    ): ScheduledTask {
        if (row.opt("profile") != profile ||
            listOf("profile_name", "owner").any { row.has(it) && row.opt(it) != profile } ||
            (id != null && row.opt("id") != id)
        ) {
            throw ApiException("任务信息已变化，请刷新后重试", 403)
        }
        return ScheduledTask.decode(row)
    }

    private fun job(id: String): HttpUrl {
        if (!jobIdPattern.matches(id)) throw ApiException("无效的任务 ID")
        return jobs.newBuilder().addPathSegment(id).build()
    }

    private suspend fun listedJob(
        id: String,
        refresh: Boolean = false,
    ): HttpUrl {
        val url = job(id)
        if ((refresh || id !in listedIds) && list().none { it.id == id }) {
            throw ScheduledJobMissingException()
        }
        return url
    }

    suspend fun get(id: String): ScheduledTask = request(listedJob(id)) { checkedJob(JSONObject(it), id) }

    fun validateWriteFields(
        fields: JSONObject,
        creating: Boolean,
    ): JSONObject {
        val allowedKeys = if (creating) allowedCronCreateKeys else allowedCronUpdateKeys
        for (key in fields.keys()) {
            require(key in allowedKeys) { "不支持的定时任务字段：$key" }
        }
        val normalized = JSONObject(fields.toString())
        val isNoAgent = normalized.opt("no_agent") == true
        val scriptText = (normalized.opt("script") as? String)?.trim().orEmpty()
        if (creating) {
            val name = (fields.opt("name") as? String)?.trim().orEmpty()
            require(name.isNotEmpty() && name.codePointCount(0, name.length) <= 200) { "请填写 1 至 200 字的任务名称" }
            normalized.put("name", name)
            val prompt = (fields.opt("prompt") as? String).orEmpty()
            val scriptOnly = isNoAgent && scriptText.isNotEmpty()
            require((prompt.isNotBlank() || scriptOnly) && prompt.codePointCount(0, prompt.length) <= 5000) {
                "任务内容须为 1 至 5000 字（纯脚本模式可留空）"
            }
            normalized.put("prompt", prompt)
            val schedule = (fields.opt("schedule") as? String)?.trim().orEmpty()
            require(schedule.isNotEmpty()) { "请选择执行时间" }
            normalized.put("schedule", schedule)
        } else {
            require(fields.length() > 0) { "请至少修改一项任务配置" }
            if (fields.has("name")) {
                val name = (fields.opt("name") as? String)?.trim().orEmpty()
                require(name.isNotEmpty() && name.codePointCount(0, name.length) <= 200) { "请填写 1 至 200 字的任务名称" }
                normalized.put("name", name)
            }
            if (fields.has("prompt")) {
                val prompt = fields.opt("prompt") as? String ?: throw IllegalArgumentException("任务内容格式无效")
                require(prompt.codePointCount(0, prompt.length) <= 5000) { "任务内容最多 5000 字" }
            }
            if (fields.has("schedule")) {
                val schedule = (fields.opt("schedule") as? String)?.trim().orEmpty()
                require(schedule.isNotEmpty()) { "执行时间格式无效" }
                normalized.put("schedule", schedule)
            }
        }
        if (fields.has("timezone") && !fields.isNull("timezone")) {
            val tz = (fields.opt("timezone") as? String)?.trim().orEmpty()
            require(isValidIanaTimezone(tz)) { "时区格式无效" }
            normalized.put("timezone", tz)
        }
        if (fields.has("deliver") && !fields.isNull("deliver")) {
            val deliver = (fields.opt("deliver") as? String)?.trim().orEmpty()
            if (deliver.startsWith("room:", ignoreCase = true)) {
                require(CRON_ROOM_DELIVERY_PATTERN.matches(deliver)) { "托管群投递目标格式无效" }
            } else {
                require(deliver.isNotEmpty() && deliver.none { it == '/' || it == '\\' || it.isISOControl() }) { "投递目标格式无效" }
            }
            normalized.put("deliver", deliver)
        }
        if (fields.has("failure_deliver") && !fields.isNull("failure_deliver")) {
            val failureDeliver = (fields.opt("failure_deliver") as? String)?.trim().orEmpty()
            if (failureDeliver.startsWith("room:", ignoreCase = true)) {
                require(CRON_ROOM_DELIVERY_PATTERN.matches(failureDeliver)) { "失败投递托管群格式无效" }
            } else {
                require(failureDeliver.isNotEmpty() && failureDeliver.none { it == '/' || it == '\\' || it.isISOControl() }) {
                    "失败投递目标格式无效"
                }
            }
            normalized.put("failure_deliver", failureDeliver)
        }
        val hasModel = fields.has("model")
        val hasProvider = fields.has("provider")
        if (hasModel || hasProvider) {
            val modelNull = hasModel && fields.isNull("model")
            val providerNull = hasProvider && fields.isNull("provider")
            if (modelNull || providerNull) {
                require(!creating && (!hasModel || modelNull) && (!hasProvider || providerNull)) {
                    "清除模型覆盖仅支持在编辑任务时同时清空模型与服务商"
                }
            } else {
                require(hasModel && hasProvider) { "指定定时任务模型时必须同时指定 provider" }
                val model = (fields.opt("model") as? String)?.trim().orEmpty()
                val provider = (fields.opt("provider") as? String)?.trim().orEmpty()
                require(model.isNotEmpty() && model.codePointCount(0, model.length) <= 200 && model.none { it.isISOControl() }) {
                    "模型名称格式无效"
                }
                require(
                    provider.isNotEmpty() &&
                        provider.codePointCount(0, provider.length) <= 100 &&
                        provider.none { it == '/' || it == '\\' || it.isISOControl() },
                ) { "服务商名称格式无效" }
                normalized.put("model", model)
                normalized.put("provider", provider)
            }
        }
        if (fields.has("reasoning_effort") && !fields.isNull("reasoning_effort")) {
            val effort = (fields.opt("reasoning_effort") as? String)?.trim().orEmpty()
            require(effort in sessionReasoningEfforts) { "无效的推理档位" }
            normalized.put("reasoning_effort", effort)
        }
        if (fields.has("repeat") && !fields.isNull("repeat")) {
            val repeat = fields.nativeInteger("repeat") ?: throw IllegalArgumentException("重复次数必须为正整数")
            require(repeat in 1L..Int.MAX_VALUE.toLong()) { "重复次数必须为正整数" }
        }
        if (fields.has("catch_up") && !fields.isNull("catch_up")) {
            require(fields.opt("catch_up") is Boolean) { "catch_up 必须为布尔值" }
        }
        if (fields.has("grace_minutes") && !fields.isNull("grace_minutes")) {
            val grace = fields.nativeInteger("grace_minutes") ?: throw IllegalArgumentException("补跑宽限分钟数必须为整数")
            require(grace in 0L..1440L) { "补跑宽限分钟数须在 0 至 1440 之间" }
        }
        if (fields.has("jitter_seconds") && !fields.isNull("jitter_seconds")) {
            val jitter = fields.nativeInteger("jitter_seconds") ?: throw IllegalArgumentException("随机抖动秒数必须为整数")
            require(jitter in 0L..3_600L) { "随机抖动秒数须在 0 至 3600 之间" }
        }
        if (fields.has("no_agent") && !fields.isNull("no_agent")) {
            require(fields.opt("no_agent") is Boolean) { "no_agent 必须为布尔值" }
        }
        if (fields.has("wrap_response") && !fields.isNull("wrap_response")) {
            require(fields.opt("wrap_response") is Boolean) { "wrap_response 必须为布尔值" }
        }
        if (fields.has("enabled") && !fields.isNull("enabled")) {
            require(fields.opt("enabled") is Boolean) { "enabled 必须为布尔值" }
        }
        if (fields.has("pinned") && !fields.isNull("pinned")) {
            require(fields.opt("pinned") is Boolean) { "pinned 必须为布尔值" }
        }
        if (fields.has("script") && !fields.isNull("script")) {
            val script = fields.opt("script") as? String ?: throw IllegalArgumentException("script 必须为字符串")
            require(script.length <= 16_000) { "脚本内容过长" }
        }
        if (fields.has("monitor_script") && !fields.isNull("monitor_script")) {
            val ms = fields.opt("monitor_script") as? String ?: throw IllegalArgumentException("monitor_script 必须为字符串")
            require(ms.length <= 8_000) { "监控脚本过长" }
        }
        if (fields.has("monitor_url") && !fields.isNull("monitor_url")) {
            val url = (fields.opt("monitor_url") as? String)?.trim().orEmpty()
            require(
                url.isNotEmpty() &&
                    url.length <= 2048 &&
                    (url.startsWith("https://", true) || url.startsWith("http://", true)) &&
                    url.none(Char::isWhitespace),
            ) { "monitor_url 格式无效" }
            normalized.put("monitor_url", url)
        }
        if (fields.has("base_url") && !fields.isNull("base_url")) {
            val url = (fields.opt("base_url") as? String)?.trim().orEmpty()
            require(
                url.isNotEmpty() &&
                    url.length <= 2048 &&
                    (url.startsWith("https://", true) || url.startsWith("http://", true)) &&
                    url.none(Char::isWhitespace),
            ) { "base_url 格式无效" }
            normalized.put("base_url", url)
        }
        for (listKey in listOf("skills", "context_from", "enabled_toolsets")) {
            if (fields.has(listKey) && !fields.isNull(listKey)) {
                val arr = fields.optJSONArray(listKey) ?: throw IllegalArgumentException("$listKey 必须为字符串数组")
                require(arr.length() <= 64) { "$listKey 项数过多" }
                for (i in 0 until arr.length()) {
                    val item = arr.opt(i) as? String ?: throw IllegalArgumentException("$listKey 仅支持字符串元素")
                    require(item.isNotBlank() && item.length <= 256 && item.none(Char::isISOControl)) { "$listKey 包含无效值" }
                }
            }
        }
        if (fields.has("attach_to_session") && !fields.isNull("attach_to_session")) {
            require(fields.opt("attach_to_session") is Boolean) { "attach_to_session 必须为布尔值" }
        }
        for (textKey in listOf("skill", "workdir", "interpreter", "paused_reason")) {
            if (fields.has(textKey) && !fields.isNull(textKey)) {
                val text = (fields.opt(textKey) as? String)?.trim().orEmpty()
                require(text.isNotEmpty() && text.length <= 1024 && text.none(Char::isISOControl)) { "$textKey 格式无效" }
                normalized.put(textKey, text)
            }
        }
        return normalized
    }

    suspend fun create(fields: JSONObject): ScheduledTask = submitCreation(fields, null)

    private fun pausedRoute(id: java.util.UUID) =
        jobs
            .newBuilder()
            .addPathSegment("paused")
            .addPathSegment(id.toString())
            .build()

    suspend fun pausedTarget(draftId: java.util.UUID): PausedCronTarget {
        checkProfile()
        checkRequestOwner()
        val target =
            request(pausedRoute(draftId), guardRead = true) { raw ->
                val result = StrictJsonReader(raw, maxDepth = 3, maxKeys = 8).read() as JSONObject
                val install = result.nativeText("install_id")
                if (result.nativeText("profile") != profile ||
                    !validCronInstall.matches(install) ||
                    result.has("error") ||
                    result.opt("ok") == false ||
                    result.opt("success") == false
                ) {
                    throw ApiException("无法核实目标服务器与 Bot", 403)
                }
                PausedCronTarget(this, draftId, profile, install)
            }
        checkRequestOwner()
        return target
    }

    suspend fun createPaused(
        fields: JSONObject,
        target: PausedCronTarget,
    ): ScheduledTask {
        checkRequestOwner()
        if (target.issuedBy !== this || target.profile != profile || !validCronInstall.matches(target.installId)) {
            throw taskOwnerChanged()
        }
        val created = submitCreation(fields, target)
        activation?.remember(target, created)
        return created
    }

    /** A list has no installation ID. Verify the routed target on both sides of a fresh scoped read. */
    suspend fun recoverPaused(slot: ScheduledDraftStore.Slot): PausedDraftLookup {
        val install = slot.draft?.pausedInstall ?: return PausedDraftLookup.Unknown
        val expected = slot.request ?: return PausedDraftLookup.Unknown
        if (!slot.submitted || slot.draft?.target != profile || slot.partialSave) return PausedDraftLookup.Unknown
        val id = slot.draftId
        val target = pausedTarget(id)
        if (target.installId != install) return PausedDraftLookup.TargetChanged
        val matches = listForOwner(guarded = true).filter { it.pausedDraft?.id == id }
        if (pausedTarget(id).installId != install) return PausedDraftLookup.TargetChanged
        if (!slot.stillPending(id) || matches.isEmpty()) return PausedDraftLookup.Unknown
        val row = matches.singleOrNull() ?: return PausedDraftLookup.Changed
        if (!target.matches(row, expected) || slot.savedId?.let { it != row.id } == true) return PausedDraftLookup.Changed
        activation?.remember(target, row)
        return PausedDraftLookup.Matched(row)
    }

    private suspend fun readActivation(
        ticket: CronActivationTicket,
        expected: ScheduledTask,
    ): ScheduledTask {
        checkRequestOwner()
        if (profile != ticket.profile || pausedTarget(ticket.draft).installId != ticket.install) throw ScheduledTargetChanged()
        // Resolve optional destination permissions before the final full
        // listing. No slow target discovery should follow that snapshot.
        val deliver = expected.deliver
        if (!isLocalCronDeliver(deliver) && deliver != null) {
            if (!deliver.startsWith("room:", ignoreCase = true)) deliveryTargets()
            ensureDeliverTargetAllowed(deliver)
        }
        val rows = listForOwner(guarded = true)
        val job = rows.singleOrNull { it.pausedDraft?.id == ticket.draft } ?: throw ScheduledTargetChanged()
        val expectedFailure =
            normalizeCronDeliverSelection(expected.failureDeliver)?.let {
                if (isExplicitLocalCronDeliver(it)) CRON_DELIVER_LOCAL else it
            }
        val actualFailure =
            normalizeCronDeliverSelection(job.failureDeliver)?.let {
                if (isExplicitLocalCronDeliver(it)) CRON_DELIVER_LOCAL else it
            }
        if (job.id != ticket.jobId ||
            job.deliver != deliver ||
            actualFailure != expectedFailure ||
            rows.any { it.id != job.id && it.name.equals(job.id, ignoreCase = true) }
        ) {
            throw ScheduledTargetChanged()
        }
        if (pausedTarget(ticket.draft).installId != ticket.install) throw ScheduledTargetChanged()
        checkRequestOwner()
        return job
    }

    suspend fun reviewPausedTask(task: ScheduledTask): CronActivationReview {
        if (activation == null || writeGuard == null) throw CronActivationProblem(CRON_ITEM_WRITE_RESTRICTED_NOTICE)
        return activation.review(this, task, { readActivation(it, task) }, ::checkRequestOwner)
    }

    suspend fun enablePausedTask(review: CronActivationReview): ScheduledTask {
        if (activation == null || writeGuard == null || review.client !== this) throw taskOwnerChanged()
        return activation.check(this, review.task, review, { readActivation(it, review.task) }, ::checkRequestOwner)
    }

    private suspend fun submitCreation(
        fields: JSONObject,
        paused: PausedCronTarget?,
    ): ScheduledTask {
        checkProfile()
        val validated = validateWriteFields(fields, creating = true)
        val requestedDeliver =
            if (validated.has("deliver") && !validated.isNull("deliver")) {
                normalizeCronDeliverSelection(validated.opt("deliver") as? String)
            } else {
                null
            }
        val requestedFailureDeliver =
            if (validated.has("failure_deliver") && !validated.isNull("failure_deliver")) {
                normalizeCronDeliverSelection(validated.opt("failure_deliver") as? String)
            } else {
                null
            }
        if (requestedDeliver != null && !requestedDeliver.equals(CRON_DELIVER_LOCAL, ignoreCase = true)) {
            ensureDeliverTargetAllowed(requestedDeliver)
        }
        if (requestedFailureDeliver != null && requestedFailureDeliver.startsWith("room:", ignoreCase = true)) {
            ensureDeliverTargetAllowed(requestedFailureDeliver)
        }
        val postFields = JSONObject()
        val followUpFields = JSONObject()
        for (key in validated.keys()) {
            if (key in cronPutOnlyFollowUpKeys) {
                followUpFields.put(key, validated.get(key))
            } else {
                postFields.put(key, validated.get(key))
            }
        }
        val allowLocalFailureFollowUp =
            paused != null &&
                allowItemWrites &&
                followUpFields.length() == 1 &&
                followUpFields.has("failure_deliver") &&
                !followUpFields.isNull("failure_deliver") &&
                isExplicitLocalCronDeliver(followUpFields.opt("failure_deliver") as? String)
        if (followUpFields.length() > 0 && !allowLocalFailureFollowUp) {
            if (paused != null) {
                throw ApiException("暂存草稿暂不支持高级监控或思考等级字段", 400)
            }
            if (!allowItemWrites) {
                rejectSingleItemWrite()
            }
        }
        val created =
            if (paused == null) {
                request(jobs, "POST", postFields) { checkedJob(JSONObject(it)) }
            } else {
                // The legacy create route can silently discard unknown fields and schedule immediately.
                val url =
                    pausedRoute(paused.draftId)
                        .newBuilder()
                        .addQueryParameter("expected_profile", paused.profile)
                        .addQueryParameter("expected_install", paused.installId)
                        .build()
                val result =
                    request(url, "POST", postFields.put("paused", true), creating = true) { raw ->
                        val row = StrictJsonReader(raw, maxDepth = 16, maxKeys = 256).read() as JSONObject
                        val task = checkedJob(row)
                        paused.verifyReceipt(task, postFields)
                        task
                    }
                try {
                    checkRequestOwner()
                } catch (_: ApiException) {
                    throw ApiException("保存后账号或 Bot 已变化，请先核对任务", 403, maybeAccepted = true)
                }
                result
            }
        verifyReturnedDeliver(requestedDeliver, created)
        listedIds = listedIds + created.id
        if (allowLocalFailureFollowUp) {
            try {
                editDirect(created.id, followUpFields)
                val readback =
                    listForOwner(guarded = true).singleOrNull { it.id == created.id }
                        ?: throw ApiException("暂存草稿已保存，但未能读回核实失败投递设置", 502, maybeAccepted = true)
                if (!readback.paused || readback.enabled || !isExplicitLocalCronDeliver(readback.failureDeliver)) {
                    throw ApiException("暂存草稿已保存，但失败投递设置或暂停状态不符，请先核对任务", 502, maybeAccepted = true)
                }
                return readback
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                throw ScheduledCreateRetryForbidden(
                    code = error.httpCode,
                    savedId = created.id,
                    followUpFailed = true,
                    failedFields = listOf("failure_deliver"),
                )
            }
        }
        if (paused == null && followUpFields.length() > 0 && allowItemWrites) {
            return try {
                editDirect(created.id, followUpFields)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                throw ScheduledCreateRetryForbidden(
                    code = error.httpCode,
                    savedId = created.id,
                    followUpFailed = true,
                    failedFields = followUpFields.keys().asSequence().toList(),
                )
            }
        }
        return created
    }

    private suspend fun editDirect(
        id: String,
        fields: JSONObject,
    ): ScheduledTask {
        val validated = validateWriteFields(fields, creating = false)
        val url = job(id)
        return request(url, "PUT", JSONObject().put("updates", validated)) { checkedJob(JSONObject(it), id) }
    }

    suspend fun create(
        input: CronTaskWriteInput,
        allowedDeliverTargets: Set<String>? = null,
        zone: ZoneId = ZoneId.systemDefault(),
        now: Instant = Instant.now(),
        advanced: CronAdvancedOptionsInput? = null,
    ): ScheduledTask =
        create(
            buildCronWritePayload(
                original = null,
                input = input,
                allowedDeliverTargets = allowedDeliverTargets,
                zone = zone,
                now = now,
                advanced = advanced,
                authorizedRoomDeliveries = authorizedRoomDeliveries(),
                creating = true,
            ),
        )

    /**
     * Creates a job via `POST /api/cron/jobs` (never sending `reasoning_effort` in POST) and,
     * only when admin mode is enabled and `advanced.reasoningEffort` was requested, follows up
     * with an explicit `PUT /api/cron/jobs/{id}` to apply `reasoning_effort`.
     */
    suspend fun createWithOptionalReasoning(
        input: CronTaskWriteInput,
        advanced: CronAdvancedOptionsInput? = null,
        allowedDeliverTargets: Set<String>? = null,
        zone: ZoneId = ZoneId.systemDefault(),
        now: Instant = Instant.now(),
    ): CronCreateWithReasoningResult {
        val desiredEffort = advanced?.reasoningEffort?.trim()?.takeIf { it.isNotEmpty() }
        if (desiredEffort != null) {
            require(desiredEffort in sessionReasoningEfforts) { "请重新选择思考等级" }
        }
        val createAdvanced =
            if (desiredEffort != null) {
                advanced.copy(reasoningEffort = null)
            } else {
                advanced
            }
        val created = create(input, allowedDeliverTargets, zone, now, createAdvanced)
        if (desiredEffort == null) {
            return CronCreateWithReasoningResult(created, reasoningApplied = false)
        }
        if (!allowItemWrites) {
            return CronCreateWithReasoningResult(
                task = created,
                reasoningApplied = false,
                warning = "已创建任务，暂时无法修改思考等级。",
            )
        }
        return try {
            val updated = edit(created.id, JSONObject().put("reasoning_effort", desiredEffort))
            CronCreateWithReasoningResult(updated, reasoningApplied = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiException) {
            if (error.httpCode == 401) throw error
            CronCreateWithReasoningResult(
                task = created,
                reasoningApplied = false,
                warning = "已创建任务，思考等级未保存。请重新编辑。",
            )
        }
    }

    private suspend fun ensureDeliverTargetAllowed(deliver: String) {
        if (deliver.startsWith("room:", ignoreCase = true)) {
            val authorizedRooms = authorizedRoomDeliveries()
            if (!isValidCronRoomDelivery(deliver, authorizedRooms)) {
                throw ApiException("当前群聊不可用，请重新选择", 400)
            }
            return
        }
        ensureExternalDeliverTargetAllowed(deliver)
    }

    private suspend fun ensureExternalDeliverTargetAllowed(deliver: String) {
        val verified =
            verifiedDeliverTargets ?: run {
                deliveryTargets()
                verifiedDeliverTargets.orEmpty()
            }
        if (deliver !in verified) {
            throw ApiException("无法发送到此处，请重新选择", 400)
        }
    }

    private fun verifyReturnedDeliver(
        requestedDeliver: String?,
        returned: ScheduledTask,
    ) {
        val actualDeliver = normalizeCronDeliverSelection(returned.deliver)
        val matches =
            when {
                requestedDeliver == null -> isLocalCronDeliver(actualDeliver)
                requestedDeliver.equals(CRON_DELIVER_LOCAL, ignoreCase = true) -> isExplicitLocalCronDeliver(actualDeliver)
                else -> actualDeliver == requestedDeliver
            }
        if (!matches) {
            throw ApiException("发送目标已变化，请刷新并检查任务设置", 502, maybeAccepted = true)
        }
    }

    private fun rejectSingleItemWrite(): Nothing = throw ApiException(CRON_ITEM_WRITE_RESTRICTED_NOTICE, 403)

    private suspend fun writableTask(
        id: String,
        guarded: Boolean = writeGuard != null,
    ): Pair<HttpUrl, ScheduledTask> {
        checkProfile()
        if (!allowItemWrites) rejectSingleItemWrite()
        val url = job(id)
        val live = listForOwner(guarded = guarded).firstOrNull { it.id == id } ?: throw ScheduledJobMissingException()
        return url to live
    }

    private suspend fun writableJob(id: String): HttpUrl = writableTask(id).first

    suspend fun edit(
        id: String,
        fields: JSONObject,
    ): ScheduledTask {
        checkProfile()
        if (!allowItemWrites) rejectSingleItemWrite()
        val validated = validateWriteFields(fields, creating = false)
        val hasDeliverUpdate = validated.has("deliver") && !validated.isNull("deliver")
        val requestedDeliver =
            if (hasDeliverUpdate) {
                normalizeCronDeliverSelection(validated.opt("deliver") as? String)
            } else {
                null
            }
        val hasFailureDeliverKey = validated.has("failure_deliver")
        val hasFailureDeliverUpdate = hasFailureDeliverKey && !validated.isNull("failure_deliver")
        val requestedFailureDeliver =
            if (hasFailureDeliverUpdate) {
                normalizeCronDeliverSelection(validated.opt("failure_deliver") as? String)
            } else {
                null
            }
        if (requestedDeliver != null && !requestedDeliver.equals(CRON_DELIVER_LOCAL, ignoreCase = true)) {
            ensureDeliverTargetAllowed(requestedDeliver)
        }
        if (requestedFailureDeliver != null && requestedFailureDeliver.startsWith("room:", ignoreCase = true)) {
            ensureDeliverTargetAllowed(requestedFailureDeliver)
        }
        val (url, beforeTask) = writableTask(id)
        val safePausedFailureEdit =
            beforeTask.pausedDraft != null &&
                beforeTask.paused &&
                !beforeTask.enabled &&
                activation != null &&
                validated.length() == 1 &&
                hasFailureDeliverKey &&
                (validated.isNull("failure_deliver") || isExplicitLocalCronDeliver(requestedFailureDeliver))
        val preValidatedTicket =
            if (safePausedFailureEdit) {
                activation.requireMatchingTicket(this, beforeTask)
            } else {
                null
            }
        val updated = request(url, "PUT", JSONObject().put("updates", validated)) { checkedJob(JSONObject(it), id) }
        if (hasDeliverUpdate) {
            verifyReturnedDeliver(requestedDeliver, updated)
        }
        if (safePausedFailureEdit) {
            val readback =
                listForOwner(guarded = true).singleOrNull { it.id == id }
                    ?: throw ApiException("编辑后未能读回暂停任务，请刷新核对", 502, maybeAccepted = true)
            val failureMatches =
                if (validated.isNull("failure_deliver")) {
                    readback.failureDeliver == null
                } else {
                    isExplicitLocalCronDeliver(readback.failureDeliver)
                }
            if (!failureMatches || !readback.paused || readback.enabled) {
                throw ApiException("暂停任务的失败投递或状态与预期不符，请刷新核对", 502, maybeAccepted = true)
            }
            activation.updateSafePausedEdit(this, beforeTask, readback, preValidatedTicket)
            return readback
        }
        return updated
    }

    suspend fun edit(
        original: ScheduledTask,
        input: CronTaskWriteInput,
        allowedDeliverTargets: Set<String>? = null,
        zone: ZoneId = ZoneId.systemDefault(),
        now: Instant = Instant.now(),
        advanced: CronAdvancedOptionsInput? = null,
    ): ScheduledTask {
        checkProfile()
        if (!allowItemWrites) rejectSingleItemWrite()
        val payload =
            buildCronWritePayload(
                original = original,
                input = input,
                allowedDeliverTargets = allowedDeliverTargets,
                zone = zone,
                now = now,
                advanced = advanced,
                authorizedRoomDeliveries = authorizedRoomDeliveries(),
                creating = false,
            )
        if (payload.length() == 0) return original
        return edit(original.id, payload)
    }

    suspend fun act(
        id: String,
        action: TaskAction,
        allowPausedTrigger: Boolean = false,
    ): ScheduledTask {
        val (url, liveJob) = writableTask(id)
        if (action == TaskAction.TRIGGER && (liveJob.paused || !liveJob.scheduleEnabled) && !allowPausedTrigger) {
            throw ScheduledTaskPausedException()
        }
        return request(url.newBuilder().addPathSegment(action.path).build(), "POST") { checkedJob(JSONObject(it), id) }
    }

    /**
     * When admin mode is off (`allowItemWrites == false`), fails closed locally with 0 outbound HTTP calls.
     * When enabled, refreshes the target Bot's job list before sending `POST /api/cron/jobs/{id}/cancel?profile=...`
     * and validates exact `job_id == id` and Boolean `cancelled` without ever auto-retrying on uncertainty.
     */
    suspend fun cancelRun(
        id: String,
        expectedExecutionId: String? = null,
    ): CronCancelOutcome {
        checkProfile()
        if (!allowItemWrites) return CronCancelOutcome.Rejected(CRON_ITEM_WRITE_RESTRICTED_NOTICE)
        val targetRunId =
            if (expectedExecutionId != null) {
                expectedExecutionId.trim().takeIf(String::isNotEmpty)
                    ?: return CronCancelOutcome.Rejected("缺少待取消的运行标识，已停止取消")
            } else {
                null
            }
        val (url, liveJob) =
            try {
                checkRequestOwner()
                val (taskUrl, fresh) = writableTask(id, guarded = true)
                taskUrl.newBuilder().addPathSegment("cancel").build() to fresh
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) throw error
                return CronCancelOutcome.Rejected(error.message.orEmpty().ifBlank { "无法核实该任务归属，已停止取消" })
            }
        if (!liveJob.canCancelLiveExecution) {
            return CronCancelOutcome.NotRunning
        }
        if (targetRunId != null && liveJob.liveExecutionId != targetRunId) {
            return CronCancelOutcome.Rejected("当前运行已变更为新的执行记录，已取消本次操作，请刷新后核对")
        }
        return try {
            requestStrict(url, method = "POST") { raw ->
                val reply = StrictJsonReader(raw).read() as? JSONObject ?: throw JSONException("cancel response must be object")
                if (listOf("profile", "profile_name", "owner").any { reply.has(it) && !reply.isNull(it) && reply.opt(it) != profile }) {
                    throw ApiException("任务所属 Bot 已变化，请刷新后重试", 403)
                }
                val returnedJobId = reply.opt("job_id") as? String
                val cancelledFlag = reply.opt("cancelled") as? Boolean
                if (returnedJobId != id || cancelledFlag == null) {
                    throw JSONException("cancel response missing exact job_id or boolean cancelled")
                }
                val expectedReceiptId = targetRunId ?: liveJob.liveExecutionId
                val returnedExecId =
                    (reply.opt("execution_id") as? String)?.trim()?.takeIf {
                        it.isNotEmpty() && it.length <= 128 && it.none(Char::isISOControl)
                    }
                if (expectedReceiptId != null && returnedExecId != expectedReceiptId) {
                    val reason =
                        if (returnedExecId == null) {
                            "服务端未返回本次运行标识，无法确认是否已停止目标运行，请刷新查看。"
                        } else {
                            "服务端返回了另一条运行标识，无法确认原运行状态，请刷新查看。"
                        }
                    return@requestStrict CronCancelOutcome.Uncertain(reason)
                }
                if (cancelledFlag) CronCancelOutcome.Cancelled else CronCancelOutcome.NotRunning
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiException) {
            when {
                error.httpCode == 401 -> throw error
                error.httpCode in setOf(404, 405) -> CronCancelOutcome.Unsupported
                error.maybeAccepted || error.httpCode in setOf(0, 408, 500, 502, 503, 504) ->
                    CronCancelOutcome.Uncertain(error.message.orEmpty().ifBlank { "无法确认是否取消，请刷新后查看" })
                else -> CronCancelOutcome.Rejected(error.message.orEmpty().ifBlank { "无法取消本次运行" })
            }
        }
    }

    /**
     * Read-only `GET /api/cron/delivery-targets`: projects ONLY `{id, name, home_target_set}`,
     * streaming-skipping `home_env_var` inside `StrictJsonReader` without inserting it into JSON trees.
     */
    suspend fun deliveryTargets(): List<CronDeliveryTargetOption> =
        try {
            val options =
                requestStrict(deliveryTargetsEndpoint, method = "GET") { raw ->
                    parseDeliveryTargets(raw, profile)
                }
            verifiedDeliverTargets =
                options
                    .filter { it.homeTargetSet }
                    .mapTo(mutableSetOf(CRON_DELIVER_LOCAL)) { it.id }
            options
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiException) {
            if (error.httpCode in setOf(404, 405)) {
                verifiedDeliverTargets = setOf(CRON_DELIVER_LOCAL)
                emptyList()
            } else {
                throw error
            }
        }

    suspend fun safeBlueprintPrefills(zone: ZoneId = ZoneId.systemDefault()): List<SafeCronBlueprintPrefill> =
        try {
            requestStrict(blueprintsEndpoint, method = "GET") { raw ->
                parseSafeBlueprintPrefills(raw, profile, zone)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiException) {
            if (error.httpCode in setOf(404, 405)) emptyList() else throw error
        }

    /**
     * Full `GET /api/cron/blueprints` catalog including both built-in and profile plugin blueprints
     * with their parameter `fields[]` for `POST /api/cron/blueprints/instantiate`.
     */
    suspend fun blueprints(zone: ZoneId = ZoneId.systemDefault()): List<CronBlueprintItem> =
        try {
            requestStrict(blueprintsEndpoint, method = "GET") { raw ->
                parseCronBlueprints(raw, profile, zone)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiException) {
            if (error.httpCode in setOf(404, 405)) emptyList() else throw error
        }

    /**
     * Instantiates a blueprint via `POST /api/cron/blueprints/instantiate?profile=<profile>`
     * with exact upstream `AutomationBlueprintInstantiate` payload `{blueprint, values}`.
     */
    suspend fun instantiateBlueprint(
        blueprintKey: String,
        values: Map<String, Any?> = emptyMap(),
    ): ScheduledTask {
        checkProfile()
        val cleanKey = blueprintKey.trim()
        require(cleanKey.isNotEmpty() && cleanKey.length <= 128 && cleanKey.none { it == '/' || it == '\\' || it.isISOControl() }) {
            "无效的蓝图标识"
        }
        val valuesJson = JSONObject()
        for ((k, v) in values) {
            val cleanField = k.trim()
            if (cleanField.isNotEmpty() && cleanField.length <= 128) {
                valuesJson.put(cleanField, v ?: JSONObject.NULL)
            }
        }
        val body = JSONObject().put("blueprint", cleanKey).put("values", valuesJson)
        val created = request(blueprintInstantiateEndpoint, "POST", body, creating = true) { checkedJob(JSONObject(it)) }
        listedIds = listedIds + created.id
        return created
    }

    suspend fun deleteJob(id: String) {
        val url = writableJob(id)
        request(url, "DELETE") { raw ->
            if (raw.isNotBlank() && JSONObject(raw).opt("ok") != true) throw taskNetworkError(true)
        }
        listedIds = listedIds - id
    }

    suspend fun history(
        id: String,
        limit: Int = 20,
    ): ScheduledHistoryRead {
        listedJob(id, refresh = true)
        return listedHistory(id, limit)
    }

    internal suspend fun listedHistory(
        id: String,
        limit: Int,
    ): ScheduledHistoryRead {
        val pageSize = limit.coerceIn(1, 100)
        val url =
            listedJob(id)
                .newBuilder()
                .addPathSegment("runs")
                .addQueryParameter("limit", pageSize.toString())
                .build()
        val rows =
            try {
                request(url) { raw ->
                    val reply = JSONObject(raw)
                    val runs = reply.getJSONArray("runs")
                    require(runs.length() <= pageSize && (!reply.has("limit") || reply.pageInt("limit") == pageSize))
                    runs
                }
            } catch (e: ApiException) {
                if (e.httpCode == 404 || e.httpCode == 405) return ScheduledHistoryRead(null)
                throw e
            }
        // v1.0.8 treats the profile query as a hint. A job ID or a matching
        // plan cannot identify the owner of a profile-less output or ledger row.
        val parsed = ArrayList<ScheduledRun>(rows.length())
        var withheld = false
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: throw ApiException("执行记录格式无效")
            if (listOf("profile", "profile_name", "owner").any { !row.isNull(it) && row.opt(it) != profile }) {
                throw ApiException("执行记录来自其他 Bot，已停止读取", 403)
            }
            val run =
                try {
                    ScheduledRun.decode(id, row)
                } catch (_: Exception) {
                    throw ApiException("执行记录与所选任务不符", 403)
                }
            val kind = row.text("source")
            val belongs = if (run.document) kind == "cron_output" else row.text("cron_job_id") == id || run.id.startsWith("cron_${id}_")
            if (row.opt("profile") != profile || !belongs || (!run.document && kind !in setOf("", "cron"))) {
                withheld = true
                continue
            }
            parsed.add(run)
        }
        return ScheduledHistoryRead(parsed, withheld)
    }

    suspend fun runReply(run: ScheduledRun): String? {
        if (run.document || run.profile != profile) throw unverifiedRunSession()
        val limit = 50
        val url =
            runSessionUrl(run.id)
                .newBuilder()
                .addPathSegment("messages")
                .addQueryParameter("limit", limit.toString())
                .addQueryParameter("order", "latest")
                .addQueryParameter("include_compacted", "true")
                .build()
        var offset = 0
        var verifiedSession = run.id
        while (true) {
            val pageUrl = url.newBuilder().addQueryParameter("offset", offset.toString()).build()
            val (returnedSession, page, reply) =
                request(pageUrl) { raw ->
                    val wire = JSONObject(raw)
                    if (!ownsRunSession(wire)) throw unverifiedRunSession()
                    val pageSession = wire.nativeText("session_id")
                    val history = wire.checkedHistoryPage(profile, pageSession, limit, offset)
                    val rows = wire.getJSONArray("messages")
                    val visible =
                        history.messages.indices.reversed().firstNotNullOfOrNull { index ->
                            val message = history.messages[index]
                            if (rows.getJSONObject(index).opt("role") == "assistant" &&
                                message.role == "assistant" &&
                                !message.isInternalNotification
                            ) {
                                message.sessionSearchBody()?.text
                            } else {
                                null
                            }
                        }
                    Triple(pageSession, history, visible)
                }
            if (returnedSession != verifiedSession) {
                if (offset != 0) throw unverifiedRunSession()
                verifyCompressionChain(run.id, returnedSession)
                verifiedSession = returnedSession
            }
            if (reply != null) return reply
            if (!page.hasMore || page.messages.isEmpty()) return null
            offset += page.messages.size
        }
    }

    private fun runSessionUrl(id: String): HttpUrl {
        if (id.isBlank() || id == "." || id == ".." || '/' in id || '\\' in id) throw unverifiedRunSession()
        return sessions.newBuilder().addPathSegment(id).build()
    }

    private fun ownsRunSession(row: JSONObject): Boolean =
        row.opt("profile") == profile && listOf("profile_name", "owner").all { row.isNull(it) || row.opt(it) == profile }

    private suspend fun verifyCompressionChain(
        requested: String,
        returned: String,
    ) {
        if (returned.isBlank()) throw unverifiedRunSession()
        val origin = runSessionUrl(requested)
        val root = request(origin) { JSONObject(it) }
        if (!ownsRunSession(root) ||
            root.opt("id") != requested ||
            root.opt("end_reason") != "compression" ||
            (!root.isNull("source") && root.opt("source") != "cron")
        ) {
            throw unverifiedRunSession()
        }
        // Timeline resolves the exact run ID and verifies both endpoint owners inside this profile.
        // Let Dashboard choose the continuation across forks and overlapping compression timestamps.
        val timeline =
            origin
                .newBuilder()
                .addPathSegment("timeline")
                .addQueryParameter("limit", "1")
                .build()
        val resolved = request(timeline) { JSONObject(it) }
        if (!ownsRunSession(resolved) || resolved.opt("session_id") != returned) throw unverifiedRunSession()
    }

    private fun checkRequestOwner() {
        try {
            writeGuard?.verify?.invoke()
        } catch (_: Exception) {
            throw taskOwnerChanged()
        }
    }

    private fun taskOwnerChanged() = ApiException("账号或目标 Bot 已更改，请重新选择", 403)

    private suspend fun <T> request(
        url: HttpUrl,
        method: String = "GET",
        fields: JSONObject? = null,
        guardRead: Boolean = false,
        creating: Boolean = method == "POST" && url == jobs,
        decode: (String) -> T,
    ): T {
        checkProfile()
        val write = method != "GET"
        if (automaticReadAccess != null) {
            check(!write)
            automaticReadAccess.admit(url.encodedPath)
        }
        if (write) checkRequestOwner()
        val body =
            if (write) {
                OneShotRequestBody(
                    fields?.toString().orEmpty().encodeToByteArray(),
                    "application/json".toMediaType(),
                )
            } else {
                null
            }
        val req =
            Request
                .Builder()
                .url(url.newBuilder().addQueryParameter("profile", profile).build())
                .header("Accept", "application/json")
                .method(method, body)
                .apply { if ((write || guardRead) && writeGuard != null) tag(NativeWriteGuard::class.java, writeGuard) }
                .build()
        return suspendCancellableCoroutine { continuation ->
            val call = newCall(req)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        val failure =
                            when (e) {
                                is NativeWriteGuardAbortedException -> taskOwnerChanged()
                                is DeferredServiceReadIOException -> e.deferred
                                is AuthRefreshBackoffIOException -> e.toApiException()
                                else -> taskNetworkError(write)
                            }
                        continuation.resumeWith(Result.failure(failure))
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use {
                                    automaticReadAccess?.verify()
                                    if (!it.isSuccessful) throw responseError(it, write, creating = creating)
                                    val source = it.body.source()
                                    require(!source.request(8L * 1024 * 1024 + 1))
                                    val raw = source.readUtf8()
                                    if (method == "DELETE" && it.code != 204 && raw.isBlank()) throw taskNetworkError(true)
                                    decode(raw).also { automaticReadAccess?.verify() }
                                }
                            }.recoverCatching { error ->
                                if (error is CancellationException) throw error
                                if (error is ApiException) {
                                    if (write && response.isSuccessful) {
                                        throw ApiException(
                                            error.message.orEmpty().ifBlank { taskNetworkError(true).message.orEmpty() },
                                            error.httpCode,
                                            retryable = false,
                                            maybeAccepted = true,
                                        )
                                    }
                                    throw error
                                }
                                throw if (write) taskNetworkError(true) else ApiException("无法读取任务数据，请刷新")
                            }
                        continuation.resumeWith(result)
                    }
                },
            )
        }
    }

    private fun responseError(
        response: Response,
        write: Boolean,
        creating: Boolean,
    ): ApiException {
        val code = response.code
        if (creating && code !in setOf(401, 403)) {
            val body =
                runCatching {
                    StrictJsonReader(response.peekBody(16_384).string(), maxDepth = 8, maxKeys = 64).read() as? JSONObject
                }.getOrNull()
            val detail = body?.optJSONObject("detail") ?: body
            if (code == 409 &&
                response.request.url.encodedPath
                    .startsWith("/api/cron/jobs/paused/")
            ) {
                // Only this specific native rejection is issued before the store is touched.
                return if (body?.opt("detail") == "The target machine or profile has changed.") {
                    ScheduledTargetChanged()
                } else {
                    ScheduledDraftConflict()
                }
            }
            // A proxy can return a bare 424. Only an explicit receipt identifies an unregistered job.
            if (code == 424 || detail?.opt("retry_create") == false) {
                val savedId =
                    (detail?.opt("job_id") as? String)?.takeIf { id ->
                        jobIdPattern.matches(id) &&
                            detail.opt("job_saved") == true &&
                            detail.opt("scheduler_registered") == false &&
                            detail.opt("retry_create") == false &&
                            listOf(body, detail).all { it?.has("profile") != true || it.opt("profile") == profile }
                    }
                return ScheduledCreateRetryForbidden(code, savedId)
            }
        }
        return when {
            code == 401 -> ApiException(LOGIN_EXPIRED_MESSAGE, code)
            code == 409 -> ApiException("任务已开始运行，请稍后查看结果", code)
            code == 405 -> ApiException("此服务器不支持这项操作", code)
            write && (code in 500..599 || code == 408) -> taskNetworkError(true, code)
            else -> ApiException(httpMessage(code), code)
        }
    }

    private suspend fun <T> requestStrict(
        url: HttpUrl,
        method: String,
        decode: (String) -> T,
    ): T {
        check(automaticReadAccess == null)
        checkProfile()
        val write = method != "GET"
        if (write) checkRequestOwner()
        val body =
            if (write) {
                OneShotRequestBody(ByteArray(0), "application/json".toMediaType())
            } else {
                null
            }
        val req =
            Request
                .Builder()
                .url(url.newBuilder().addQueryParameter("profile", profile).build())
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .method(method, body)
                .apply { if (write && writeGuard != null) tag(NativeWriteGuard::class.java, writeGuard) }
                .build()
        return suspendCancellableCoroutine { continuation ->
            val call = newCall(req)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        val failure =
                            when (e) {
                                is NativeWriteGuardAbortedException -> taskOwnerChanged()
                                is DeferredServiceReadIOException -> e.deferred
                                is AuthRefreshBackoffIOException -> e.toApiException()
                                else -> taskNetworkError(write)
                            }
                        continuation.resumeWith(Result.failure(failure))
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use {
                                    if (!it.isSuccessful) throw responseError(it, write, creating = false)
                                    val source = it.body.source()
                                    if (it.body.contentLength() > MAX_CRON_AUX_BYTES || source.request(MAX_CRON_AUX_BYTES + 1)) {
                                        throw ApiException("服务器返回的任务辅助数据超过 1 MiB 上限", 503, retryable = true)
                                    }
                                    val raw =
                                        Charsets.UTF_8
                                            .newDecoder()
                                            .decode(ByteBuffer.wrap(source.readByteArray()))
                                            .toString()
                                    decode(raw)
                                }
                            }.recoverCatching { error ->
                                when (error) {
                                    is ApiException -> {
                                        if (write && response.isSuccessful) throw taskNetworkError(true)
                                        throw error
                                    }
                                    is IOException -> throw taskNetworkError(write)
                                    is JSONException,
                                    is IllegalArgumentException,
                                    is CharacterCodingException,
                                    -> throw if (write) taskNetworkError(true) else ApiException("无法读取任务数据，请刷新", 502)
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

private fun parseStrictJson(
    raw: String,
    skipKeys: Set<String> = emptySet(),
): Any = StrictJsonReader(raw, skipKeys = skipKeys).read()

internal fun parseDeliveryTargets(
    raw: String,
    expectedProfile: String,
): List<CronDeliveryTargetOption> {
    val parsed = parseStrictJson(raw, skipKeys = skippedDeliveryTargetKeys)
    val rows =
        when (parsed) {
            is JSONArray -> parsed
            is JSONObject -> {
                if (parsed.has("profile") && parsed.opt("profile") != expectedProfile) {
                    throw ApiException("投递目标与所选 Bot 不一致", 403)
                }
                parsed.optJSONArray("targets") ?: parsed.optJSONArray("delivery_targets") ?: throw ApiException("投递目标格式无效", 502)
            }
            else -> throw ApiException("投递目标格式无效", 502)
        }
    return buildList {
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            // `home_env_var` is skipped at streaming JSON decode time; project ONLY {id, name, home_target_set}.
            val id = (row.opt("id") as? String)?.trim()?.takeIf { it.isNotEmpty() && '/' !in it && '\\' !in it } ?: continue
            val name = (row.opt("name") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: id
            val homeTargetSet = row.opt("home_target_set") as? Boolean ?: false
            add(CronDeliveryTargetOption(id = id, name = name, homeTargetSet = homeTargetSet))
        }
    }.distinctBy { it.id }
}

internal fun parseSafeBlueprintPrefills(
    raw: String,
    expectedProfile: String,
    zone: ZoneId = ZoneId.systemDefault(),
): List<SafeCronBlueprintPrefill> {
    val parsed = parseStrictJson(raw)
    val rows =
        when (parsed) {
            is JSONArray -> parsed
            is JSONObject -> {
                if (parsed.has("profile") && parsed.opt("profile") != expectedProfile) {
                    throw ApiException("蓝图目录与所选 Bot 不一致", 403)
                }
                parsed.optJSONArray("blueprints") ?: parsed.optJSONArray("items") ?: throw ApiException("蓝图目录格式无效", 502)
            }
            else -> throw ApiException("蓝图目录格式无效", 502)
        }
    return buildList {
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            // Closed outer allowlist: reject `command`, `skills`, `script`, `no_agent`, unknown or execution keys.
            if (!row.keys().asSequence().all { it in allowedBlueprintOuterKeys }) continue
            if (row.has("plugin") && !row.isNull("plugin")) continue
            if (row.has("source") && !row.isNull("source") && row.opt("source") != "builtin") continue
            // Entries without a structured `prefill` object yield no prefill.
            val prefill = row.opt("prefill") as? JSONObject ?: continue
            // Closed inner allowlist: accept only prompt-only fields (+ explicit local deliver from v1.0.0).
            if (!prefill.keys().asSequence().all { it in allowedBlueprintPrefillKeys }) continue
            if (prefill.has("deliver") && !prefill.isNull("deliver")) {
                val rawDeliver = prefill.opt("deliver") as? String ?: continue
                val normalizedDeliver = rawDeliver.trim()
                if (normalizedDeliver.isNotEmpty() && !normalizedDeliver.equals(CRON_DELIVER_LOCAL, ignoreCase = true)) {
                    continue
                }
            }
            val name = (prefill.opt("name") as? String)?.trim().orEmpty()
            val prompt = (prefill.opt("prompt") as? String)?.trim().orEmpty()
            val scheduleExpr = (prefill.opt("schedule") as? String)?.trim().orEmpty()
            if (name.isEmpty() || name.codePointCount(0, name.length) > 200) continue
            if (prompt.isEmpty() || prompt.codePointCount(0, prompt.length) > 5000) continue
            if (scheduleExpr.isEmpty()) continue
            val scheduleInput = parseCronScheduleExpression("", scheduleExpr, zone) ?: continue
            val timezone =
                if (prefill.has("timezone") && !prefill.isNull("timezone")) {
                    val tz = (prefill.opt("timezone") as? String)?.trim().orEmpty()
                    if (!isValidIanaTimezone(tz)) continue
                    tz
                } else {
                    null
                }
            val key =
                (row.opt("key") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: (row.opt("id") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "bp-$index"
            val title = (row.opt("title") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: name
            val description = (row.opt("description") as? String)?.trim().orEmpty()
            add(
                SafeCronBlueprintPrefill(
                    key = key,
                    title = title,
                    description = description,
                    name = name,
                    prompt = prompt,
                    scheduleInput = scheduleInput,
                    timezone = timezone,
                ),
            )
        }
    }
}

internal fun parseCronBlueprints(
    raw: String,
    expectedProfile: String,
    zone: ZoneId = ZoneId.systemDefault(),
): List<CronBlueprintItem> {
    val parsed = parseStrictJson(raw)
    val rows =
        when (parsed) {
            is JSONArray -> parsed
            is JSONObject -> {
                if (parsed.has("profile") && !parsed.isNull("profile") && parsed.opt("profile") != expectedProfile) {
                    throw ApiException("蓝图目录与所选 Bot 不一致", 403)
                }
                parsed.optJSONArray("blueprints") ?: parsed.optJSONArray("items") ?: throw ApiException("蓝图目录格式无效", 502)
            }
            else -> throw ApiException("蓝图目录格式无效", 502)
        }
    return buildList {
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val key =
                (row.opt("key") as? String)?.trim()?.takeIf(String::isNotEmpty)
                    ?: (row.opt("id") as? String)?.trim()?.takeIf(String::isNotEmpty)
                    ?: continue
            val title = (row.opt("title") as? String)?.trim()?.takeIf(String::isNotEmpty) ?: key
            val description = (row.opt("description") as? String)?.trim().orEmpty()
            val category = (row.opt("category") as? String)?.trim().orEmpty()
            val tags =
                buildList {
                    val arr = row.optJSONArray("tags")
                    if (arr != null) {
                        for (i in 0 until minOf(arr.length(), 16)) {
                            (arr.opt(i) as? String)?.trim()?.takeIf(String::isNotEmpty)?.let(::add)
                        }
                    }
                }
            val source = (row.opt("source") as? String)?.trim()?.ifBlank { "builtin" } ?: "builtin"
            val plugin = (row.opt("plugin") as? String)?.trim()?.takeIf(String::isNotEmpty)
            val schedule = (row.opt("schedule") as? String)?.trim().orEmpty()
            val scheduleHuman =
                (row.opt("scheduleHuman") as? String)?.trim()?.takeIf(String::isNotEmpty)
                    ?: (row.opt("schedule_human") as? String)?.trim().orEmpty()
            val fields =
                buildList {
                    val arr = row.optJSONArray("fields")
                    if (arr != null) {
                        for (i in 0 until minOf(arr.length(), 32)) {
                            val f = arr.optJSONObject(i) ?: continue
                            val name = (f.opt("name") as? String)?.trim()?.takeIf(String::isNotEmpty) ?: continue
                            val label = (f.opt("label") as? String)?.trim()?.takeIf(String::isNotEmpty) ?: name
                            val type = (f.opt("type") as? String)?.trim()?.ifBlank { "text" } ?: "text"
                            val required = f.opt("required") == true
                            val defaultValue =
                                f
                                    .opt("default")
                                    ?.takeUnless { it == JSONObject.NULL }
                                    ?.toString()
                                    .orEmpty()
                            val placeholder = (f.opt("placeholder") as? String)?.trim().orEmpty()
                            val options =
                                buildList {
                                    val opts = f.optJSONArray("options")
                                    if (opts != null) {
                                        for (j in 0 until minOf(opts.length(), 32)) {
                                            when (val opt = opts.opt(j)) {
                                                is String -> opt.trim().takeIf(String::isNotEmpty)?.let(::add)
                                                is JSONObject ->
                                                    ((opt.opt("value") as? String) ?: (opt.opt("id") as? String))
                                                        ?.trim()
                                                        ?.takeIf(String::isNotEmpty)
                                                        ?.let(::add)
                                            }
                                        }
                                    }
                                }
                            add(CronBlueprintField(name, label, type, required, defaultValue, placeholder, options))
                        }
                    }
                }
            val prefillObj = row.optJSONObject("prefill")
            val prefill =
                if (prefillObj != null) {
                    val pName = (prefillObj.opt("name") as? String)?.trim().orEmpty()
                    val pPrompt = (prefillObj.opt("prompt") as? String)?.trim().orEmpty()
                    val pSchedule = (prefillObj.opt("schedule") as? String)?.trim().orEmpty()
                    val scheduleInput = parseCronScheduleExpression("", pSchedule, zone)
                    if (pName.isNotEmpty() && pPrompt.isNotEmpty() && scheduleInput != null) {
                        val tz = (prefillObj.opt("timezone") as? String)?.trim()?.takeIf(::isValidIanaTimezone)
                        SafeCronBlueprintPrefill(key, title, description, pName, pPrompt, scheduleInput, tz)
                    } else {
                        null
                    }
                } else {
                    null
                }
            add(CronBlueprintItem(key, title, description, category, tags, source, plugin, schedule, scheduleHuman, fields, prefill))
        }
    }
}

private fun unverifiedRunSession() = ApiException("无法核实此报告与所选 Bot 的本次执行属于同一会话", 403)

private fun taskNetworkError(
    write: Boolean,
    status: Int = 0,
): ApiException =
    if (write) {
        ApiException("请求结果未确认，请刷新核对后再操作", status, maybeAccepted = true)
    } else {
        ApiException("连接失败，请刷新重试", status)
    }

/**
 * Loads a multi-Bot cron overview by concurrently calling per-Bot `GET /api/cron/jobs?profile=<P>`
 * and tagging every row with its verified canonical `ownerProfile`.
 * Never uses profile=all or profile=current. Listing does not require single-item write access.
 */
internal suspend fun loadMultiBotCronOverview(
    origin: HttpUrl,
    client: OkHttpClient,
    authorizedBots: List<Pair<String, String>>,
    cacheForProfile: ((String) -> WorkspaceReadCache)? = null,
    force: Boolean = false,
    onAvailable: (String, List<MultiBotCronJobItem>) -> Unit = { _, _ -> },
): MultiBotCronOverviewResult {
    val validBots =
        authorizedBots
            .map { (profile, label) -> profile.trim() to label.trim().ifBlank { profile.trim() } }
            .distinctBy { it.first }
    for ((profile, _) in validBots) {
        if (!nativeProfileName.matches(profile) || profile in setOf("all", "current")) {
            throw ApiException("无法按此名称唯一定位定时任务的 Bot：$profile", 400)
        }
    }
    if (validBots.isEmpty()) return MultiBotCronOverviewResult(emptyList())
    val results =
        coroutineScope {
            validBots
                .map { (profile, label) ->
                    async {
                        val scoped = ScheduledTaskClient(origin, client, profile)
                        try {
                            val tasks = scoped.jobs(cacheForProfile?.invoke(profile), force)
                            val owned =
                                tasks.map { task ->
                                    if (task.profile != profile) {
                                        throw ApiException("任务所属 Bot 已变化，请刷新后重试", 403)
                                    }
                                    MultiBotCronJobItem(
                                        ownerProfile = profile,
                                        ownerLabel = label,
                                        task = task,
                                    )
                                }
                            onAvailable(profile, owned)
                            Triple(profile, owned, null as String?)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: ApiException) {
                            if (error.httpCode == 401) throw error
                            Triple(profile, emptyList<MultiBotCronJobItem>(), error.message.orEmpty().ifBlank { "拉取失败" })
                        } catch (_: Exception) {
                            Triple(profile, emptyList<MultiBotCronJobItem>(), "拉取失败")
                        }
                    }
                }.awaitAll()
        }
    val allItems =
        results
            .flatMap { it.second }
            .sortedWith(
                compareBy<MultiBotCronJobItem>(
                    { !it.task.isRunning },
                    { it.task.next.ifBlank { "\uFFFF" } },
                    { it.ownerProfile },
                    { it.task.name },
                ),
            )
    val failures =
        buildMap {
            for ((profile, _, error) in results) {
                if (error != null) put(profile, error)
            }
        }
    return MultiBotCronOverviewResult(items = allItems, failedProfiles = failures)
}
