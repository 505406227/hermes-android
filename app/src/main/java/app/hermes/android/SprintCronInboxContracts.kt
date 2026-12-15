package app.hermes.android

import androidx.compose.runtime.Immutable

@Immutable
internal data class CronDeliveryTargetOption(
    val id: String,
    val name: String,
    val homeTargetSet: Boolean,
)

@Immutable
internal data class SafeCronBlueprintPrefill(
    val key: String,
    val title: String,
    val description: String,
    val name: String,
    val prompt: String,
    val scheduleInput: CronScheduleInput,
    val timezone: String? = null,
)

internal enum class CronScheduleKind {
    ONCE,
    DAILY,
    WEEKLY,
    MONTHLY,
    INTERVAL,
}

internal enum class CronIntervalUnit(
    val wireSuffix: String,
    val label: String,
) {
    MINUTES("m", "分钟"),
    HOURS("h", "小时"),
    DAYS("d", "天"),
}

@Immutable
internal data class CronScheduleInput(
    val kind: CronScheduleKind,
    val hour: Int = 9,
    val minute: Int = 0,
    val onceEpochMillis: Long? = null,
    // ISO 1=周一 .. 7=周日
    val weekdays: Set<Int> = setOf(1),
    // 1..31
    val dayOfMonth: Int = 1,
    val intervalValue: Int = 30,
    val intervalUnit: CronIntervalUnit = CronIntervalUnit.MINUTES,
)

@Immutable
internal data class CronTaskWriteInput(
    val name: String,
    val prompt: String,
    // null 仅当 preserveOriginal == true 时保持原计划
    val schedule: CronScheduleInput?,
    val timezone: String? = null,
    val deliver: String? = null,
)

internal sealed interface CronCancelOutcome {
    data object Cancelled : CronCancelOutcome

    data object NotRunning : CronCancelOutcome

    data object Unsupported : CronCancelOutcome

    data class Uncertain(
        val reason: String,
    ) : CronCancelOutcome

    data class Rejected(
        val reason: String,
    ) : CronCancelOutcome
}

@Immutable
internal data class RoutinesInboxItem(
    val sessionId: String,
    val profile: String,
    val jobId: String,
    val jobName: String,
    val deliveredAtEpochSec: Long,
    val preview: String,
    val unread: Boolean,
    val running: Boolean,
)

@Immutable
internal data class RoutinesInboxSnapshot(
    val supported: Boolean = false,
    val items: List<RoutinesInboxItem> = emptyList(),
    val unreadCount: Int = 0,
    val loading: Boolean = false,
    val error: String? = null,
)
