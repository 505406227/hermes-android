package app.hermes.android

import org.json.JSONObject
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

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
    val model: String? = null,
    val provider: String? = null,
    val reasoningEffort: String? = null,
    val repeat: Int? = null,
    val catchUp: Boolean? = null,
    val graceMinutes: Int? = null,
    val pausedDraft: PausedDraftReceipt? = null,
) {
    val paused get() = state == "paused"
    val isRunning get() = state.equals("running", ignoreCase = true) || liveRunning == true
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
        private fun decodeLiveRunning(json: JSONObject): Boolean? {
            if (!json.has("live_execution")) return null
            if (json.isNull("live_execution")) return false
            val live = json.optJSONObject("live_execution") ?: return null
            val status = live.text("status").trim().lowercase()
            return if (status.isEmpty()) {
                live.length() > 0
            } else {
                status in setOf("running", "claimed")
            }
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

        fun decode(json: JSONObject): ScheduledTask {
            val id = requireNotNull(json.opt("id") as? String)
            require(jobIdPattern.matches(id))
            // Project ONLY safe fields; FORBIDDEN_CRON_FIELDS (script, workdir, base_url, skills, etc.) are never read.
            val model = (json.opt("model") as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 }
            val provider = (json.opt("provider") as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 100 }
            val reasoningEffort = (json.opt("reasoning_effort") as? String)?.trim()?.takeIf { it in allowedReasoningEfforts }
            val repeat = decodeRepeat(json)
            val catchUp = json.opt("catch_up") as? Boolean
            val graceMinutes = json.nativeInteger("grace_minutes")?.takeIf { it in 1L..1440L }?.toInt()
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
                liveRunning = decodeLiveRunning(json),
                model = model,
                provider = provider,
                reasoningEffort = reasoningEffort,
                repeat = repeat,
                catchUp = catchUp,
                graceMinutes = graceMinutes,
                pausedDraft = PausedDraftReceipt.decode(json),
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
): String =
    taskInstant(value)?.let { instant ->
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm XXX").withZone(zone).format(instant)
    } ?: value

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
