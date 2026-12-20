package app.hermes.android

import java.util.UUID
import org.json.JSONObject

internal val validCronInstall = Regex("[0-9a-f]{32}")
private val pausedDigest = Regex("[0-9a-f]{64}")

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
            task.schedule.kind !in setOf("cron", "interval", "once") || task.schedule.value.isBlank()
        ) {
            throw ApiException("未能确认任务处于暂停状态，请先核对任务列表", 502, maybeAccepted = true)
        }
    }
}
