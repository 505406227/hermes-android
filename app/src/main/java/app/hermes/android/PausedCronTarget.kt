package app.hermes.android

import java.util.UUID
import org.json.JSONObject

internal val validCronInstall = Regex("[0-9a-f]{32}")
private val pausedDigest = Regex("[0-9a-f]{64}")

/** The native store rewrites intervals to minutes and can display a one-shot in another offset. */
internal fun TaskSchedule.matchesPausedRequest(wire: String): Boolean {
    fun intervalMinutes(expression: String): Long? {
        val input = parseCronScheduleExpression("interval", expression) ?: return null
        if (input.kind != CronScheduleKind.INTERVAL) return null
        return input.intervalValue * when (input.intervalUnit) {
            CronIntervalUnit.MINUTES -> 1L
            CronIntervalUnit.HOURS -> 60L
            CronIntervalUnit.DAYS -> 1_440L
        }
    }
    return when (kind) {
        "cron" -> wire.isNotBlank() && wire.trim() == value.trim()
        "once" -> taskInstant(wire)?.let { it == taskInstant(value) } == true
        "interval" -> intervalMinutes(wire)?.let { it == intervalMinutes(value) } == true
        else -> false
    }
}

internal class PausedCronTarget(
    val issuedBy: ScheduledTaskClient,
    val draftId: UUID,
    val profile: String,
    val installId: String,
) {
    fun verifyReceipt(row: JSONObject, task: ScheduledTask, fields: JSONObject) {
        val receipt = row.optJSONObject("paused_draft")
        if (receipt == null || receipt.nativeText("id") != draftId.toString() ||
            !pausedDigest.matches(receipt.nativeText("digest")) || row.opt("enabled") != false ||
            row.nativeText("state") != "paused" || !row.has("next_run_at") || !row.isNull("next_run_at") ||
            !row.isNull("last_run_at") || row.has("error") || row.opt("success") == false || row.opt("ok") == false ||
            row.has("install_id") && row.nativeText("install_id") != installId ||
            task.profile != profile || task.isRunning || !task.paused || task.enabled ||
            task.name != fields.nativeText("name") || task.prompt != fields.nativeText("prompt").trim() ||
            !task.schedule.matchesPausedRequest(fields.nativeText("schedule"))
        ) {
            throw ApiException("未能确认任务处于暂停状态，请先核对任务列表", 502, maybeAccepted = true)
        }
    }
}
