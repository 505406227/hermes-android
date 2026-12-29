package app.hermes.android

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Retained strictly for paused-draft plainness checks (`PausedCronTarget.isPlainCronPlan`).
 * Full mobile Cron CRUD supports all 26 upstream authored fields.
 */
internal val FORBIDDEN_CRON_FIELDS: Set<String> =
    setOf(
        "script",
        "monitor_script",
        "monitor_url",
        "interpreter",
        "workdir",
        "no_agent",
        "base_url",
        "skills",
        "skill",
        "enabled_toolsets",
        "context_from",
        "attach_to_session",
    )

@Immutable
internal data class CronIncident(
    val id: String = "",
    val status: String = "",
    val message: String = "",
    val startedAt: String = "",
    val resolvedAt: String = "",
    val count: Int = 1,
)

@Immutable
internal data class CronExtendedFieldsInput(
    val rawScheduleExpr: String? = null,
    val script: String? = null,
    val noAgent: Boolean? = null,
    val monitorScript: String? = null,
    val monitorUrl: String? = null,
    val skills: List<String>? = null,
    val skill: String? = null,
    val contextFrom: List<String>? = null,
    val failureDeliver: String? = null,
    val jitterSeconds: Int? = null,
    val baseUrl: String? = null,
    val enabledToolsets: List<String>? = null,
    val workdir: String? = null,
    val attachToSession: Boolean? = null,
    val wrapResponse: Boolean? = null,
)

@Immutable
internal data class CronBlueprintField(
    val name: String,
    val label: String,
    val type: String = "text",
    val required: Boolean = false,
    val defaultValue: String = "",
    val placeholder: String = "",
    val options: List<String> = emptyList(),
)

@Immutable
internal data class CronBlueprintItem(
    val key: String,
    val title: String,
    val description: String = "",
    val category: String = "",
    val tags: List<String> = emptyList(),
    val source: String = "builtin",
    val plugin: String? = null,
    val schedule: String = "",
    val scheduleHuman: String = "",
    val fields: List<CronBlueprintField> = emptyList(),
    val prefill: SafeCronBlueprintPrefill? = null,
)

internal data class ScheduledTask(
    val id: String,
    val name: String,
    val prompt: String,
    val schedule: TaskSchedule,
    val enabled: Boolean,
    val state: String,
    val next: String,
    val last: String,
    val lastStatus: String,
    val lastError: String,
    val deliveryError: String,
    val profile: String? = null,
    val timezone: String? = null,
    val deliver: String? = null,
    val liveRunning: Boolean? = null,
    val liveExecutionId: String? = null,
    val hasExplicitEnabled: Boolean = true,
    val hasExplicitState: Boolean = state.isNotBlank(),
    val model: String? = null,
    val provider: String? = null,
    val reasoningEffort: String? = null,
    val repeat: Int? = null,
    val catchUp: Boolean? = null,
    val graceMinutes: Int? = null,
    val pausedDraft: PausedDraftReceipt? = null,
    // Full 26-field upstream v1.0.8 parity + notepad & incidents
    val skills: List<String> = emptyList(),
    val skill: String? = null,
    val baseUrl: String? = null,
    val script: String? = null,
    val noAgent: Boolean = false,
    val monitorScript: String? = null,
    val monitorUrl: String? = null,
    val contextFrom: List<String> = emptyList(),
    val originSummary: String? = null,
    val enabledToolsets: List<String>? = null,
    val workdir: String? = null,
    val attachToSession: Boolean? = null,
    val failureDeliver: String? = null,
    val jitterSeconds: Int? = null,
    val wrapResponse: Boolean? = null,
    val notepad: String? = null,
    val incidents: List<CronIncident> = emptyList(),
) {
    val paused get() = state == "paused"
    val isRunning get() = state.equals("running", ignoreCase = true) || liveRunning == true
    val hasActiveLiveExecution get() = liveRunning == true && !liveExecutionId.isNullOrBlank()
    val canCancelLiveExecution get() = isRunning && !liveExecutionId.isNullOrBlank()
    val terminal get() = state == "completed" || state == "error"
    val canResumeError get() = state == "error" && (schedule.kind == "cron" || schedule.kind == "interval")
    val stateLabel get() =
        when {
            isRunning -> "执行中"
            paused -> "已暂停"
            state == "completed" -> "已完成"
            state == "failed" || state == "error" -> "异常"
            !enabled -> "已停用"
            else -> "已启用"
        }

    companion object {
        private fun decodeLiveExecution(json: JSONObject): Pair<Boolean?, String?> {
            if (!json.has("live_execution")) return null to null
            if (json.isNull("live_execution")) return false to null
            val live = json.optJSONObject("live_execution") ?: return null to null
            val status = live.text("status").trim().lowercase()
            val running =
                if (status.isEmpty()) {
                    live.length() > 0
                } else {
                    status in setOf("running", "claimed")
                }
            val execId =
                (live.opt("id") as? String)?.trim()?.takeIf {
                    it.isNotEmpty() && it.length <= 128 && it.none(Char::isISOControl)
                }
            return running to execId
        }

        private fun decodeDeliver(json: JSONObject): String? {
            if (!json.has("deliver") || json.isNull("deliver")) return null
            val raw = json.opt("deliver") as? String ?: throw IllegalArgumentException("无效的投递目标字段")
            return raw.trim().ifEmpty { null }
        }

        private fun decodeRepeat(json: JSONObject): Int? {
            if (!json.has("repeat") || json.isNull("repeat")) return null
            val direct = json.nativeInteger("repeat")?.takeIf { it in 1L..Int.MAX_VALUE.toLong() }?.toInt()
            if (direct != null) return direct
            val nested = json.optJSONObject("repeat") ?: return null
            return nested.nativeInteger("times")?.takeIf { it in 1L..Int.MAX_VALUE.toLong() }?.toInt()
        }

        private fun decodeStringList(
            json: JSONObject,
            key: String,
        ): List<String> {
            val raw = json.opt(key) ?: return emptyList()
            return when (raw) {
                is JSONArray ->
                    buildList {
                        for (i in 0 until minOf(raw.length(), 64)) {
                            val item = (raw.opt(i) as? String)?.trim()
                            if (!item.isNullOrEmpty()) add(item)
                        }
                    }
                is String -> raw.split(',').map(String::trim).filter(String::isNotEmpty)
                else -> emptyList()
            }
        }

        private fun decodeOptionalStringList(
            json: JSONObject,
            key: String,
        ): List<String>? {
            if (!json.has(key) || json.isNull(key)) return null
            return decodeStringList(json, key)
        }

        private fun decodeOriginSummary(json: JSONObject): String? {
            if (!json.has("origin") || json.isNull("origin")) return null
            return when (val raw = json.opt("origin")) {
                is String -> raw.trim().ifEmpty { null }
                is JSONObject -> {
                    val platform = raw.text("platform").trim()
                    val chatName = raw.text("chat_name").ifBlank { raw.text("chat_id") }.trim()
                    listOf(platform, chatName).filter(String::isNotEmpty).joinToString(" · ").ifEmpty { null }
                }
                else -> null
            }
        }

        private fun decodeIncidents(json: JSONObject): List<CronIncident> {
            val arr = json.optJSONArray("incidents") ?: json.optJSONArray("recent_incidents") ?: return emptyList()
            return buildList {
                for (i in 0 until minOf(arr.length(), 32)) {
                    when (val row = arr.opt(i)) {
                        is JSONObject -> {
                            val message =
                                row
                                    .text("summary")
                                    .ifBlank { row.text("message") }
                                    .ifBlank { row.text("error") }
                                    .ifBlank { row.text("detail") }
                                    .trim()
                            val status = row.text("status").ifBlank { row.text("severity") }.trim()
                            val started =
                                row
                                    .text("started_at")
                                    .ifBlank { row.text("created_at") }
                                    .ifBlank { row.text("timestamp") }
                                    .trim()
                            val resolved = row.text("resolved_at").trim()
                            val count = (row.opt("count") as? Number)?.toInt()?.coerceAtLeast(1) ?: 1
                            val id = row.text("id").ifBlank { "inc-$i" }
                            if (message.isNotEmpty() || status.isNotEmpty() || started.isNotEmpty()) {
                                add(CronIncident(id, status, message, started, resolved, count))
                            }
                        }
                        is String -> {
                            val trimmed = row.trim()
                            if (trimmed.isNotEmpty()) add(CronIncident(id = "inc-$i", message = trimmed))
                        }
                    }
                }
            }
        }

        fun decode(json: JSONObject): ScheduledTask {
            val id = requireNotNull(json.opt("id") as? String)
            require(jobIdPattern.matches(id))
            val model = (json.opt("model") as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 }
            val provider = (json.opt("provider") as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 100 }
            val reasoningEffort =
                (json.opt("reasoning_effort") as? String)?.trim()?.takeIf { it in sessionReasoningEfforts }
            val repeat = decodeRepeat(json)
            val catchUp = json.opt("catch_up") as? Boolean
            val graceMinutes = json.nativeInteger("grace_minutes")?.takeIf { it in 0L..1440L }?.toInt()
            val jitterSeconds = json.nativeInteger("jitter_seconds")?.takeIf { it in 0L..86_400L }?.toInt()
            val skills = decodeStringList(json, "skills")
            val skill = (json.opt("skill") as? String)?.trim()?.takeIf(String::isNotEmpty)
            val notepad =
                when (val rawPad = json.opt("notepad")) {
                    is String -> rawPad.trim().ifEmpty { null }
                    is JSONObject ->
                        rawPad
                            .text("content")
                            .ifBlank { rawPad.text("text") }
                            .trim()
                            .ifEmpty { null }
                    else -> null
                }
            val (liveRunning, liveExecutionId) = decodeLiveExecution(json)
            val hasExplicitEnabled = json.has("enabled") && json.opt("enabled") is Boolean
            val hasExplicitState = json.has("state") && (json.opt("state") as? String)?.isNotBlank() == true
            return ScheduledTask(
                id = id,
                name = json.getString("name"),
                prompt = json.text("prompt"),
                schedule = TaskSchedule.decode(json),
                enabled = json.optBoolean("enabled", true),
                state = json.text("state"),
                next = json.text("next_run_at"),
                last = json.text("last_run_at"),
                lastStatus = json.text("last_status"),
                lastError = json.text("last_error"),
                deliveryError = json.text("last_delivery_error"),
                profile = json.text("profile").ifEmpty { null },
                timezone = json.text("timezone").ifEmpty { json.optJSONObject("schedule")?.text("timezone").orEmpty() }.ifEmpty { null },
                deliver = decodeDeliver(json),
                liveRunning = liveRunning,
                liveExecutionId = liveExecutionId,
                hasExplicitEnabled = hasExplicitEnabled,
                hasExplicitState = hasExplicitState,
                model = model,
                provider = provider,
                reasoningEffort = reasoningEffort,
                repeat = repeat,
                catchUp = catchUp,
                graceMinutes = graceMinutes,
                pausedDraft = PausedDraftReceipt.decode(json),
                skills = skills,
                skill = skill,
                baseUrl = (json.opt("base_url") as? String)?.trim()?.takeIf(String::isNotEmpty),
                script = (json.opt("script") as? String)?.takeIf(String::isNotBlank),
                noAgent = json.opt("no_agent") == true,
                monitorScript = (json.opt("monitor_script") as? String)?.takeIf(String::isNotBlank),
                monitorUrl = (json.opt("monitor_url") as? String)?.trim()?.takeIf(String::isNotEmpty),
                contextFrom = decodeStringList(json, "context_from"),
                originSummary = decodeOriginSummary(json),
                enabledToolsets = decodeOptionalStringList(json, "enabled_toolsets"),
                workdir = (json.opt("workdir") as? String)?.trim()?.takeIf(String::isNotEmpty),
                attachToSession = json.opt("attach_to_session") as? Boolean,
                failureDeliver = (json.opt("failure_deliver") as? String)?.trim()?.takeIf(String::isNotEmpty),
                jitterSeconds = jitterSeconds,
                wrapResponse = json.opt("wrap_response") as? Boolean,
                notepad = notepad,
                incidents = decodeIncidents(json),
            )
        }
    }
}

internal val jobIdPattern = Regex("[0-9a-f]{12}")

internal fun JSONObject.text(key: String): String = (opt(key) as? String).orEmpty()

internal fun taskInstant(value: String): Instant? = runCatching { OffsetDateTime.parse(value).toInstant() }.getOrNull()

internal fun taskTimestamp(
    value: String,
    zone: ZoneId = ZoneId.systemDefault(),
    includeOffset: Boolean = true,
): String =
    taskInstant(value)?.let { instant ->
        val local = instant.atZone(zone)
        // During a clock rollback, two different instants can have the same wall time.
        val showOffset = includeOffset || zone.rules.getValidOffsets(local.toLocalDateTime()).size > 1
        val pattern = if (showOffset) "yyyy-MM-dd HH:mm XXX" else "yyyy-MM-dd HH:mm"
        DateTimeFormatter.ofPattern(pattern).format(local)
    } ?: value

/** Compact device-time readouts only. Keep the offset when a different schedule zone is shown nearby. */
internal fun taskDeviceTime(
    value: String,
    taskTimezone: String? = null,
    deviceZone: ZoneId = ZoneId.systemDefault(),
): String {
    val source = taskTimezone?.trim().orEmpty()
    return taskTimestamp(value, deviceZone, includeOffset = source.isNotEmpty() && source != deviceZone.id)
}

internal fun taskResultStatus(raw: String): String =
    when (raw.lowercase()) {
        "ok", "success", "succeeded", "completed" -> "成功"
        "error", "failed" -> "失败"
        "delivery_failed" -> "投递失败"
        "blocked_config" -> "请检查任务设置"
        "running" -> "执行中"
        "skipped" -> "已跳过"
        "canceled", "cancelled" -> "已取消"
        "timeout", "timed_out" -> "超时"
        else -> ""
    }
