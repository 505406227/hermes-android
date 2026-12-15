package app.hermes.android

import java.time.Instant
import java.time.ZoneId

internal class ScheduledEvent(
    val key: String,
    val profile: String,
    val job: String,
    val name: String,
    val time: Instant,
    val status: String,
    val inquiry: ScheduledInquiry?,
    val planZone: String?,
)

/** Each run must prove its own origin. A job's last result is never a per-run status. */
internal fun scheduledEvents(
    task: ScheduledTask,
    owner: String,
    rows: List<ScheduledRun>,
    now: Instant,
    zone: ZoneId,
): List<ScheduledEvent> {
    if (task.profile != owner || owner == "current" || owner == "all" || !nativeProfileName.matches(owner)) return emptyList()
    val prefix = "$owner:${task.id}:"
    val events = mutableListOf<ScheduledEvent>()
    val owned = rows.filter { it.profile == owner && (it.job == task.id || it.document && it.id.startsWith("cron_output:${task.id}:")) }
    val executions = owned.groupingBy { it.execution ?: it.id }.eachCount()
    val ids = owned.groupingBy { it.id }.eachCount()
    for (row in owned.distinctBy { it.id }) {
        val date = taskInstant(row.started)?.takeIf { it > Instant.EPOCH && it <= now } ?: continue
        val unique = ids[row.id] == 1 && executions[row.execution ?: row.id] == 1
        val inquiry = if (unique) row.inquiry(owner, task.id, task.name, zone)?.takeIf { it.ended <= now } else null
        val status =
            when {
                inquiry != null -> "已结束"
                row.document -> "记录于"
                else -> "状态待确认"
            }
        events += ScheduledEvent("${prefix}run:${row.id}", owner, task.id, task.name, date, status, inquiry, task.timezone)
    }
    val next = taskInstant(task.next)
    if (task.scheduleEnabled && next != null && next > now) {
        events += ScheduledEvent("${prefix}next", owner, task.id, task.name, next, "待执行", null, task.timezone)
    }
    return events.sortedBy { it.time }
}

internal suspend fun ScheduledTaskClient.verifyInquiry(
    expected: ScheduledInquiry,
    limit: Int,
    zone: ZoneId = ZoneId.systemDefault(),
): ScheduledInquiry? {
    if (profile != expected.profile) return null
    val task = list().singleOrNull { it.id == expected.jobId && it.profile == profile } ?: return null
    val runs = listedHistory(task.id, limit).rows ?: return null
    return scheduledEvents(task, profile, runs, Instant.now(), zone)
        .singleOrNull { it.inquiry == expected }
        ?.inquiry
}
