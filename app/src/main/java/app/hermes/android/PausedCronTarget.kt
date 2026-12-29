package app.hermes.android

import org.json.JSONObject
import java.util.UUID

internal val validCronInstall = Regex("[0-9a-f]{32}")
private val pausedDigest = Regex("[0-9a-f]{64}")
private val wireInterval = Regex("""every (\d{1,6})([mhd])""")

internal fun cronIntervalMinutes(expression: String): Long? {
    val match = wireInterval.matchEntire(expression.trim()) ?: return null
    val amount = match.groupValues[1].toLongOrNull() ?: return null
    val minutes =
        amount *
            when (match.groupValues[2]) {
                "m" -> 1L
                "h" -> 60L
                "d" -> 1_440L
                else -> return null
            }
    return minutes.takeIf { it in 1..525_600L }
}

/** The native store rewrites intervals to minutes and can display a one-shot in another offset. */
internal fun TaskSchedule.matchesPausedRequest(wire: String): Boolean =
    when (kind) {
        "cron" -> wire.isNotBlank() && wire.trim() == value.trim()
        "once" -> taskInstant(wire)?.let { it == taskInstant(value) } == true
        "interval" -> cronIntervalMinutes(wire)?.let { it == cronIntervalMinutes(value) } == true
        else -> false
    }

internal class PausedCronTarget(
    val issuedBy: ScheduledTaskClient,
    val draftId: UUID,
    val profile: String,
    val installId: String,
) {
    fun matches(
        task: ScheduledTask,
        creation: ScheduledCreation,
    ): Boolean {
        val receipt = task.pausedDraft ?: return false
        val repeat = if (task.schedule.kind == "once") 1 else creation.repeat
        return receipt.id == draftId &&
            receipt.pristine &&
            (receipt.install == null || receipt.install == installId) &&
            task.profile == profile &&
            !task.isRunning &&
            task.paused &&
            !task.enabled &&
            task.name == creation.name &&
            task.prompt.trim() == creation.prompt &&
            task.schedule.matchesPausedRequest(creation.schedule) &&
            task.timezone == creation.timezone &&
            task.model == creation.model &&
            task.provider == creation.provider &&
            task.repeat == repeat &&
            task.catchUp == creation.catchUp &&
            task.graceMinutes == creation.grace &&
            (
                if (isLocalCronDeliver(creation.deliver)) {
                    isExplicitLocalCronDeliver(task.deliver)
                } else {
                    creation.deliver ==
                        task.deliver
                }
            )
    }

    fun verifyReceipt(
        task: ScheduledTask,
        fields: JSONObject,
    ) {
        if (!matches(task, ScheduledCreation.from(fields))) {
            throw ApiException("未能确认任务处于暂停状态，请先核对任务列表", 502, maybeAccepted = true)
        }
    }
}

internal class PausedDraftReceipt private constructor(
    val id: UUID,
    val install: String?,
    val pristine: Boolean,
    val digest: String,
    val created: String,
    val unchanged: Boolean,
    val plain: Boolean,
) {
    override fun toString() = "PausedDraftReceipt(redacted)"

    companion object {
        fun decode(row: JSONObject): PausedDraftReceipt? {
            val receipt = row.optJSONObject("paused_draft") ?: return null
            val raw = receipt.nativeText("id")
            val id =
                runCatching { UUID.fromString(raw) }.getOrNull()?.takeIf { it.toString() == raw }
                    ?: return null
            val install = if (row.has("install_id")) row.nativeText("install_id") else null
            val repeat = row.optJSONObject("repeat")
            val pristine =
                pausedDigest.matches(receipt.nativeText("digest")) &&
                    row.opt("enabled") == false &&
                    row.nativeText("state") == "paused" &&
                    row.has("next_run_at") &&
                    row.isNull("next_run_at") &&
                    row.isNull("last_run_at") &&
                    !row.has("error") &&
                    row.opt("success") != false &&
                    row.opt("ok") != false &&
                    (repeat?.has("completed") != true || repeat.nativeInteger("completed") == 0L)
            val created = row.nativeText("created_at")
            return PausedDraftReceipt(
                id,
                install,
                pristine,
                receipt.nativeText("digest"),
                created,
                row.opt("paused_at") == created,
                row.isPlainCronPlan(),
            )
        }
    }
}

private val otherCronFields =
    FORBIDDEN_CRON_FIELDS +
        setOf("origin", "jitter_seconds", "wrap_response", "reasoning_effort", "continuity", "monitor_state")

/** Never extend a user confirmation to a script or other options absent from the mobile editor. */
internal fun JSONObject.isPlainCronPlan(): Boolean {
    val failureDeliverOk =
        isNull("failure_deliver") ||
            isExplicitLocalCronDeliver(opt("failure_deliver") as? String)
    if (!failureDeliverOk) return false
    return otherCronFields.all { key ->
        isNull(key) ||
            key == "no_agent" &&
            opt(key) == false ||
            (key == "skills" || key == "context_from") &&
            optJSONArray(key)?.length() == 0
    }
}

internal class ScheduledTargetChanged : ApiException("目标服务器或执行 Bot 已变化。草稿已保留，请重新核对目标。", 409)

internal class ScheduledDraftConflict : ApiException("原计划可能已保存、修改或删除，请核对后再决定。", 409, maybeAccepted = true)

internal sealed interface PausedDraftLookup {
    data class Matched(
        val task: ScheduledTask,
    ) : PausedDraftLookup

    data object TargetChanged : PausedDraftLookup

    data object Changed : PausedDraftLookup

    data object Unknown : PausedDraftLookup
}
