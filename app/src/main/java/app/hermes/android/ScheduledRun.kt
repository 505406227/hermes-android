package app.hermes.android

import org.json.JSONObject
import java.time.Instant

internal data class ScheduledRun(
    val id: String,
    val title: String,
    val started: String,
    val preview: String,
    val document: Boolean,
    val active: Boolean,
    val ended: String = "",
    val profile: String? = null,
    val job: String = "",
    val execution: String? = null,
    val confirmedSession: Boolean = false,
) {
    val key: String get() = if (document) "$started/$id".replace(Regex(":exec:[0-9]+$"), ":exec") else id

    companion object {
        fun decode(
            jobId: String,
            json: JSONObject,
        ): ScheduledRun {
            val id = requireNotNull(json.opt("id") as? String)
            val document = json.text("source") == "cron_output" || id.startsWith("cron_output:")
            require(id.isNotBlank() && id != "." && id != ".." && '/' !in id && '\\' !in id)
            if (document) require(id.startsWith("cron_output:$jobId:"))
            val explicitJob = json.text("cron_job_id")
            require(explicitJob.isEmpty() || explicitJob == jobId)
            val excluded =
                listOf("status", "end_reason").any { key ->
                    json.text(key).trim().lowercase() in setOf("cancelled", "canceled", "missed", "skipped", "aborted", "interrupted")
                }
            val confirmed =
                !document &&
                    json.opt("source") == "cron" &&
                    explicitJob == jobId &&
                    !excluded &&
                    json.opt("is_active") == false &&
                    json.opt("scheduler_owned") == false
            return ScheduledRun(
                id,
                json.text("title"),
                json.runTime("started_at"),
                json.text("preview"),
                document,
                json.optBoolean("is_active") || json.optBoolean("scheduler_owned"),
                json.runTime("ended_at"),
                json.text("profile").ifEmpty { null },
                explicitJob,
                json.text("cron_execution_id").ifBlank { null },
                confirmed,
            )
        }
    }
}

internal fun verifiedScheduledRunSessionKey(
    profile: String,
    run: ScheduledRun,
): String? =
    if (!run.document && run.profile == profile && run.id.isNotBlank()) {
        profileSessionKey(profile, run.id)
    } else {
        null
    }

private fun JSONObject.runTime(key: String): String {
    val raw = opt(key)
    if (raw is Number) {
        val millis = raw.toDouble() * 1000
        if (!millis.isFinite() || millis < 0 || millis > Long.MAX_VALUE) return ""
        return Instant.ofEpochMilli(millis.toLong()).toString()
    }
    return (raw as? String).orEmpty()
}
