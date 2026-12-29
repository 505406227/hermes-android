package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.tabular
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId

internal val CRON_WORKDAYS: Set<Int> = setOf(1, 2, 3, 4, 5)
internal val CRON_WEEKEND: Set<Int> = setOf(6, 7)

internal val CRON_ROOM_DELIVER_PATTERN: Regex =
    Regex("^room:[A-Za-z0-9][A-Za-z0-9._:-]*@[a-z0-9][a-z0-9_-]{0,63}$")

internal val CRON_GRACE_MINUTE_PRESETS: List<Int> = listOf(15, 30, 60, 180, 1440)
internal val CRON_REPEAT_PRESETS: List<Int> = listOf(3, 5, 10)

internal val CRON_PERMANENT_FORBIDDEN_FIELDS: Set<String> =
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
internal data class CronRoomDeliveryOption(
    val roomId: String,
    val hostProfile: String,
    val roomName: String,
) {
    val wireTarget: String get() = "room:$roomId@$hostProfile"
}

internal fun isValidCronRoomDeliveryTarget(target: String): Boolean = CRON_ROOM_DELIVER_PATTERN.matches(target.trim())

internal fun shouldShowCronReasoningEffortField(
    isEditingExisting: Boolean,
    allowEdit: Boolean,
): Boolean = allowEdit

internal val ISO_WEEKDAY_SHORT_LABELS: Map<Int, String> =
    mapOf(
        1 to "一",
        2 to "二",
        3 to "三",
        4 to "四",
        5 to "五",
        6 to "六",
        7 to "日",
    )

internal val ISO_WEEKDAY_FULL_LABELS: Map<Int, String> =
    mapOf(
        1 to "周一",
        2 to "周二",
        3 to "周三",
        4 to "周四",
        5 to "周五",
        6 to "周六",
        7 to "周日",
    )

internal val COMMON_IANA_TIMEZONES: List<String> =
    listOf(
        "Asia/Shanghai",
        "Asia/Hong_Kong",
        "Asia/Taipei",
        "Asia/Tokyo",
        "Asia/Singapore",
        "Asia/Seoul",
        "UTC",
        "America/New_York",
        "America/Chicago",
        "America/Denver",
        "America/Los_Angeles",
        "Europe/London",
        "Europe/Berlin",
        "Europe/Paris",
        "Australia/Sydney",
    )

private val cronIntervalPattern = Regex("^(?:every\\s+)?(\\d+)\\s*([mhd])$", RegexOption.IGNORE_CASE)

private val cronWeekdayTokenMap: Map<String, Int> =
    mapOf(
        "0" to 7,
        "7" to 7,
        "sun" to 7,
        "1" to 1,
        "mon" to 1,
        "2" to 2,
        "tue" to 2,
        "3" to 3,
        "wed" to 3,
        "4" to 4,
        "thu" to 4,
        "5" to 5,
        "fri" to 5,
        "6" to 6,
        "sat" to 6,
    )

internal fun CronScheduleKind.displayLabel(): String =
    when (this) {
        CronScheduleKind.ONCE -> "一次"
        CronScheduleKind.DAILY -> "每天"
        CronScheduleKind.WEEKLY -> "每周"
        CronScheduleKind.MONTHLY -> "每月"
        CronScheduleKind.INTERVAL -> "间隔"
    }

internal fun cronIntervalRange(unit: CronIntervalUnit): IntRange =
    when (unit) {
        CronIntervalUnit.MINUTES -> 1..1440
        CronIntervalUnit.HOURS -> 1..720
        CronIntervalUnit.DAYS -> 1..365
    }

internal fun monthlyDayHint(dayOfMonth: Int): String? = if (dayOfMonth in 29..31) "小月没有这一天时会跳过当月执行" else null

internal const val CRON_DELIVER_LOCAL: String = "local"

internal fun normalizeCronDeliverSelection(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }

internal fun isLocalCronDeliver(raw: String?): Boolean {
    val normalized = normalizeCronDeliverSelection(raw)
    return normalized == null || normalized.equals(CRON_DELIVER_LOCAL, ignoreCase = true)
}

internal fun isExplicitLocalCronDeliver(raw: String?): Boolean =
    normalizeCronDeliverSelection(raw)?.equals(CRON_DELIVER_LOCAL, ignoreCase = true) == true

internal fun isDeliveryTargetSelectable(option: CronDeliveryTargetOption): Boolean = option.homeTargetSet

internal fun shouldConfirmBlueprintOverwrite(
    currentName: String,
    currentPrompt: String,
): Boolean = currentName.isNotBlank() || currentPrompt.isNotBlank()

internal fun resolveOnceInstant(
    date: LocalDate,
    time: LocalTime,
    zone: ZoneId,
    now: Instant,
): Instant {
    val local = LocalDateTime.of(date, time)
    val offsets = zone.rules.getValidOffsets(local)
    require(offsets.isNotEmpty()) { "所选时间遇到夏令时跳时，请选择其他时间" }
    require(offsets.size == 1) { "所选时间遇到夏令时重叠，请选择其他时间" }
    val instant = local.toInstant(offsets.single())
    require(instant > now) { "请选择未来的执行时间" }
    return instant
}

internal fun serializeCronSchedule(
    input: CronScheduleInput,
    zone: ZoneId = ZoneId.systemDefault(),
    now: Instant = Instant.now(),
    onceDate: LocalDate? = null,
): String =
    when (input.kind) {
        CronScheduleKind.ONCE -> {
            val instant =
                if (onceDate != null) {
                    require(input.hour in 0..23 && input.minute in 0..59) { "请选择有效的时间" }
                    resolveOnceInstant(onceDate, LocalTime.of(input.hour, input.minute), zone, now)
                } else {
                    val millis = requireNotNull(input.onceEpochMillis) { "请选择执行日期与时间" }
                    Instant.ofEpochMilli(millis).also {
                        require(it > now) { "请选择未来的执行时间" }
                    }
                }
            instant.toString()
        }
        CronScheduleKind.DAILY -> {
            require(input.hour in 0..23 && input.minute in 0..59) { "请选择有效的时间" }
            "${input.minute} ${input.hour} * * *"
        }
        CronScheduleKind.WEEKLY -> {
            require(input.hour in 0..23 && input.minute in 0..59) { "请选择有效的时间" }
            require(input.weekdays.isNotEmpty()) { "请至少选择 1 天" }
            require(input.weekdays.all { it in 1..7 }) { "所选星期无效" }
            val dowField =
                if (input.weekdays == CRON_WORKDAYS) {
                    "1-5"
                } else {
                    input.weekdays
                        .map { iso -> iso % 7 }
                        .distinct()
                        .sorted()
                        .joinToString(",")
                }
            "${input.minute} ${input.hour} * * $dowField"
        }
        CronScheduleKind.MONTHLY -> {
            require(input.hour in 0..23 && input.minute in 0..59) { "请选择有效的时间" }
            require(input.dayOfMonth in 1..31) { "每月日期需在 1 至 31 日之间" }
            "${input.minute} ${input.hour} ${input.dayOfMonth} * *"
        }
        CronScheduleKind.INTERVAL -> {
            val range = cronIntervalRange(input.intervalUnit)
            require(input.intervalValue in range) {
                "间隔${input.intervalUnit.label}需在 ${range.first} 至 ${range.last} 之间"
            }
            "every ${input.intervalValue}${input.intervalUnit.wireSuffix}"
        }
    }

private fun parseCronWeekdaySpec(raw: String): Set<Int>? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed == "*") return null
    val result = linkedSetOf<Int>()
    for (segment in trimmed.split(",")) {
        val part = segment.trim()
        if (part.isEmpty()) return null
        if ('-' in part) {
            val bounds = part.split("-")
            if (bounds.size != 2) return null
            val startRaw = bounds[0].trim().lowercase()
            val endRaw = bounds[1].trim().lowercase()
            val start = cronWeekdayTokenMap[startRaw] ?: return null
            val end = cronWeekdayTokenMap[endRaw] ?: return null
            if (startRaw == "0" || startRaw == "sun") {
                val startNum = 0
                val endNum = if (endRaw == "7") 7 else end % 7
                if (endNum < startNum) return null
                for (d in startNum..endNum) {
                    result.add(if (d == 0 || d == 7) 7 else d)
                }
            } else {
                if (end < start) return null
                for (d in start..end) {
                    result.add(d)
                }
            }
        } else {
            val day = cronWeekdayTokenMap[part.lowercase()] ?: return null
            result.add(day)
        }
    }
    return result.takeIf { it.isNotEmpty() }
}

internal fun parseCronScheduleInput(
    schedule: TaskSchedule,
    zone: ZoneId = ZoneId.systemDefault(),
): CronScheduleInput? {
    if (schedule.preserveOriginal) return null
    when (schedule.kind.lowercase()) {
        "once" -> {
            val instant = taskInstant(schedule.value) ?: return null
            val local = instant.atZone(zone)
            if (local.second != 0 || local.nano != 0 || zone.rules.getValidOffsets(local.toLocalDateTime()).size != 1) {
                return null
            }
            return CronScheduleInput(
                kind = CronScheduleKind.ONCE,
                hour = local.hour,
                minute = local.minute,
                onceEpochMillis = instant.toEpochMilli(),
            )
        }
        "interval" -> {
            val match = cronIntervalPattern.matchEntire(schedule.value.trim()) ?: return null
            val amount = match.groupValues[1].toIntOrNull() ?: return null
            val unit =
                when (match.groupValues[2].lowercase()) {
                    "m" -> CronIntervalUnit.MINUTES
                    "h" -> CronIntervalUnit.HOURS
                    "d" -> CronIntervalUnit.DAYS
                    else -> return null
                }
            if (amount !in cronIntervalRange(unit)) return null
            return CronScheduleInput(
                kind = CronScheduleKind.INTERVAL,
                intervalValue = amount,
                intervalUnit = unit,
            )
        }
        "cron" -> {
            val parts = schedule.value.trim().split(Regex("\\s+"))
            if (parts.size != 5 || parts[3] != "*") return null
            val minute = parts[0].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
            val hour = parts[1].toIntOrNull()?.takeIf { it in 0..23 } ?: return null
            val dom = parts[2]
            val dow = parts[4]
            return when {
                dom == "*" && dow == "*" ->
                    CronScheduleInput(
                        kind = CronScheduleKind.DAILY,
                        hour = hour,
                        minute = minute,
                    )
                dom == "*" && dow != "*" -> {
                    val weekdays = parseCronWeekdaySpec(dow) ?: return null
                    CronScheduleInput(
                        kind = CronScheduleKind.WEEKLY,
                        hour = hour,
                        minute = minute,
                        weekdays = weekdays,
                    )
                }
                dom != "*" && dow == "*" -> {
                    val day = dom.toIntOrNull()?.takeIf { it in 1..31 } ?: return null
                    CronScheduleInput(
                        kind = CronScheduleKind.MONTHLY,
                        hour = hour,
                        minute = minute,
                        dayOfMonth = day,
                    )
                }
                else -> null
            }
        }
        else -> return null
    }
}

internal fun sameCronSchedule(
    a: CronScheduleInput?,
    b: CronScheduleInput?,
): Boolean {
    if (a == null || b == null || a.kind != b.kind) return false
    return when (a.kind) {
        CronScheduleKind.ONCE -> a.onceEpochMillis != null && a.onceEpochMillis == b.onceEpochMillis
        CronScheduleKind.DAILY -> a.hour == b.hour && a.minute == b.minute
        CronScheduleKind.WEEKLY -> a.hour == b.hour && a.minute == b.minute && a.weekdays == b.weekdays
        CronScheduleKind.MONTHLY -> a.hour == b.hour && a.minute == b.minute && a.dayOfMonth == b.dayOfMonth
        CronScheduleKind.INTERVAL -> a.intervalValue == b.intervalValue && a.intervalUnit == b.intervalUnit
    }
}

internal fun nextCronRunAt(
    input: CronScheduleInput,
    zone: ZoneId,
    now: Instant = Instant.now(),
    onceDate: LocalDate? = null,
): Instant? =
    when (input.kind) {
        CronScheduleKind.ONCE ->
            runCatching {
                Instant.parse(serializeCronSchedule(input, zone, now, onceDate))
            }.getOrNull()
        CronScheduleKind.DAILY -> {
            if (input.hour !in 0..23 || input.minute !in 0..59) return null
            val time = LocalTime.of(input.hour, input.minute)
            var candidate = now.atZone(zone).toLocalDate()
            repeat(8) {
                val local = LocalDateTime.of(candidate, time)
                zone.rules
                    .getValidOffsets(local)
                    .map { local.toInstant(it) }
                    .firstOrNull { it > now }
                    ?.let { return it }
                candidate = candidate.plusDays(1)
            }
            null
        }
        CronScheduleKind.WEEKLY -> {
            if (input.hour !in 0..23 || input.minute !in 0..59 || input.weekdays.isEmpty()) return null
            val time = LocalTime.of(input.hour, input.minute)
            val targetDays = input.weekdays.mapNotNull { runCatching { DayOfWeek.of(it) }.getOrNull() }.toSet()
            if (targetDays.isEmpty()) return null
            var candidate = now.atZone(zone).toLocalDate()
            repeat(15) {
                if (candidate.dayOfWeek in targetDays) {
                    val local = LocalDateTime.of(candidate, time)
                    zone.rules
                        .getValidOffsets(local)
                        .map { local.toInstant(it) }
                        .firstOrNull { it > now }
                        ?.let { return it }
                }
                candidate = candidate.plusDays(1)
            }
            null
        }
        CronScheduleKind.MONTHLY -> {
            if (input.hour !in 0..23 || input.minute !in 0..59 || input.dayOfMonth !in 1..31) return null
            val time = LocalTime.of(input.hour, input.minute)
            var ym = YearMonth.from(now.atZone(zone).toLocalDate())
            repeat(49) {
                if (input.dayOfMonth <= ym.lengthOfMonth()) {
                    val local = LocalDateTime.of(ym.atDay(input.dayOfMonth), time)
                    zone.rules
                        .getValidOffsets(local)
                        .map { local.toInstant(it) }
                        .firstOrNull { it > now }
                        ?.let { return it }
                }
                ym = ym.plusMonths(1)
            }
            null
        }
        CronScheduleKind.INTERVAL -> {
            if (input.intervalValue !in cronIntervalRange(input.intervalUnit)) return null
            val duration =
                when (input.intervalUnit) {
                    CronIntervalUnit.MINUTES -> Duration.ofMinutes(input.intervalValue.toLong())
                    CronIntervalUnit.HOURS -> Duration.ofHours(input.intervalValue.toLong())
                    CronIntervalUnit.DAYS -> Duration.ofDays(input.intervalValue.toLong())
                }
            now.plus(duration)
        }
    }

internal fun cronSchedulePreview(
    input: CronScheduleInput,
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    val timeText = "%02d:%02d".format(input.hour.coerceIn(0, 23), input.minute.coerceIn(0, 59))
    return when (input.kind) {
        CronScheduleKind.ONCE -> {
            val timestamp =
                input.onceEpochMillis?.let { taskTimestamp(Instant.ofEpochMilli(it).toString(), zone) }
                    ?: timeText
            "一次 · $timestamp"
        }
        CronScheduleKind.DAILY -> "每天 $timeText"
        CronScheduleKind.WEEKLY -> {
            val daysLabel =
                when (input.weekdays) {
                    CRON_WORKDAYS -> "工作日（周一至周五）"
                    CRON_WEEKEND -> "周末（周六、周日）"
                    else ->
                        input.weekdays
                            .sorted()
                            .mapNotNull { ISO_WEEKDAY_FULL_LABELS[it] }
                            .joinToString("、")
                }
            "$daysLabel $timeText"
        }
        CronScheduleKind.MONTHLY -> "每月 ${input.dayOfMonth} 日 $timeText"
        CronScheduleKind.INTERVAL -> "每 ${input.intervalValue} ${input.intervalUnit.label}执行一次"
    }
}

internal fun buildCronTaskPayload(
    original: ScheduledTask?,
    input: CronTaskWriteInput,
    deliveryTargets: List<CronDeliveryTargetOption> = emptyList(),
    zone: ZoneId = ZoneId.systemDefault(),
    now: Instant = Instant.now(),
    onceDate: LocalDate? = null,
    originalTimezone: String? = original?.timezone,
    originalDeliver: String? = original?.deliver,
    advancedOptions: CronAdvancedOptionsInput? = null,
    originalAdvancedOptions: CronAdvancedOptionsInput? = null,
    allowedRoomTargets: Set<String> = emptySet(),
    allowReasoningEffortWrite: Boolean = true,
    extendedOptions: CronExtendedFieldsInput? = null,
    replacePreservedSchedule: Boolean = false,
    clearRepeat: Boolean = false,
): JSONObject {
    val scriptOnly = extendedOptions?.noAgent == true && !extendedOptions.script.isNullOrBlank()
    require(original != null || input.prompt.isNotBlank() || scriptOnly) { "请填写任务内容或脚本命令" }
    val cleanName =
        when {
            original == null && input.name.isBlank() ->
                taskNameFromPrompt(input.prompt.ifBlank { extendedOptions?.script.orEmpty() })
            original?.name == input.name -> input.name
            else -> input.name.trim()
        }
    if (original?.name != cleanName) {
        require(cleanName.isNotEmpty() && cleanName.codePointCount(0, cleanName.length) <= 200) {
            "请填写 1 至 200 字的任务名称"
        }
    }
    if (original?.prompt != input.prompt) {
        require(input.prompt.codePointCount(0, input.prompt.length) <= 5000) { "任务内容最多 5000 字" }
    }

    val cleanTimezone = input.timezone?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanTimezone != null) {
        require(isValidIanaTimezone(cleanTimezone)) { "请重新选择时区" }
    }
    val effectiveZone = cleanTimezone?.let { ZoneId.of(it) } ?: zone

    val rawDeliver =
        normalizeCronDeliverSelection(input.deliver)
            ?: normalizeCronDeliverSelection(advancedOptions?.roomDeliveryTarget)
    val cleanDeliver =
        when {
            rawDeliver == null -> null
            rawDeliver.equals(CRON_DELIVER_LOCAL, ignoreCase = true) -> CRON_DELIVER_LOCAL
            else -> rawDeliver
        }
    val cleanOriginalDeliver = normalizeCronDeliverSelection(originalDeliver)
    val deliverChanged =
        when {
            cleanDeliver == null -> false
            original == null -> true
            cleanDeliver == CRON_DELIVER_LOCAL -> !isLocalCronDeliver(cleanOriginalDeliver)
            else -> cleanDeliver != cleanOriginalDeliver
        }
    if (cleanDeliver != null && cleanDeliver != CRON_DELIVER_LOCAL) {
        require(cleanDeliver.none { it == '/' || it == '\\' || it.isISOControl() }) { "请重新选择发送目标" }
        if (cleanDeliver.startsWith("room:")) {
            require(isValidCronRoomDeliveryTarget(cleanDeliver)) { "请重新选择群聊" }
            if (deliverChanged) {
                require(cleanDeliver in allowedRoomTargets) { "当前账号无法使用此群聊" }
            }
        } else if (deliverChanged) {
            val matched = deliveryTargets.firstOrNull { it.id == cleanDeliver }
            require(matched != null && isDeliveryTargetSelectable(matched)) {
                "请重新选择发送目标"
            }
        }
    }

    val cleanOriginalTimezone = originalTimezone?.trim()?.takeIf { it.isNotEmpty() }
    val originalZone = cleanOriginalTimezone?.takeIf(::isValidIanaTimezone)?.let(ZoneId::of) ?: zone
    val preserveOriginal = original?.schedule?.preserveOriginal == true
    val originalParsed = original?.let { parseCronScheduleInput(it.schedule, originalZone) }
    val hasRawSchedule = !extendedOptions?.rawScheduleExpr.isNullOrBlank()
    val effectivelyPreserved =
        original != null &&
            (preserveOriginal || originalParsed == null) &&
            !replacePreservedSchedule &&
            !hasRawSchedule

    val cleanModel = advancedOptions?.model?.trim()?.takeIf(String::isNotEmpty)
    if (cleanModel != null) {
        require(cleanModel.length <= 160 && cleanModel.none(Char::isISOControl)) { "模型名称格式无效" }
    }
    val cleanProvider = advancedOptions?.provider?.trim()?.takeIf(String::isNotEmpty)
    if (cleanProvider != null) {
        require(cleanProvider.length <= 64 && cleanProvider.none { it == '/' || it == '\\' || it.isISOControl() }) {
            "服务商名称格式无效"
        }
    }
    val isRecurring =
        if (hasRawSchedule) {
            effectiveScheduleIsRecurring(true, extendedOptions?.rawScheduleExpr.orEmpty(), CronScheduleKind.ONCE)
        } else if (original != null && input.schedule == null) {
            original.schedule.kind != "once"
        } else {
            !effectivelyPreserved && input.schedule?.kind != CronScheduleKind.ONCE
        }
    val cleanRepeat = if (isRecurring && (hasRawSchedule || !effectivelyPreserved)) advancedOptions?.repeat else null
    if (cleanRepeat != null) {
        require(cleanRepeat >= 1) { "重复次数须为正整数" }
    }
    val rawUsesCronClock =
        !hasRawSchedule ||
            effectiveScheduleUsesCronClock(
                useRawSchedule = true,
                rawScheduleExpr = extendedOptions?.rawScheduleExpr.orEmpty(),
                visualKind = CronScheduleKind.ONCE,
            )
    val cleanCatchUp = if (!effectivelyPreserved && rawUsesCronClock) advancedOptions?.catchUp else null
    val cleanGrace = if (!effectivelyPreserved && rawUsesCronClock && cleanCatchUp != true) advancedOptions?.graceMinutes else null
    if (cleanGrace != null) {
        require(cleanGrace in 0..1440) { "宽限时间须在 0 至 1440 分钟之间" }
    }
    val cleanReasoning =
        if (allowReasoningEffortWrite) {
            advancedOptions?.reasoningEffort?.trim()?.takeIf(String::isNotEmpty)
        } else {
            null
        }
    if (cleanReasoning != null) {
        require(cleanReasoning in sessionReasoningEfforts) { "请重新选择思考等级" }
    }

    return JSONObject().apply {
        if (original?.name != cleanName) put("name", cleanName)
        if (original?.prompt != input.prompt) put("prompt", input.prompt)

        val shouldWriteSchedule =
            !hasRawSchedule &&
                when {
                    original == null -> {
                        requireNotNull(input.schedule) { "请选择执行时间" }
                        true
                    }
                    input.schedule == null -> false
                    preserveOriginal || originalParsed == null -> replacePreservedSchedule
                    else -> !sameCronSchedule(input.schedule, originalParsed)
                }
        if (shouldWriteSchedule && input.schedule != null) {
            put("schedule", serializeCronSchedule(input.schedule, effectiveZone, now, onceDate))
        }
        if (cleanTimezone != null && cleanTimezone != cleanOriginalTimezone) {
            put("timezone", cleanTimezone)
        }
        if (deliverChanged && cleanDeliver != null) {
            put("deliver", cleanDeliver)
        }
        val canClear = original != null && advancedOptions != null
        val origModel = originalAdvancedOptions?.model?.trim()?.takeIf(String::isNotEmpty)
        val origProvider = originalAdvancedOptions?.provider?.trim()?.takeIf(String::isNotEmpty)
        if (cleanModel != null && cleanProvider != null) {
            if (cleanModel != origModel || cleanProvider != origProvider) {
                put("model", cleanModel)
                put("provider", cleanProvider)
            }
        } else if (cleanModel != null || cleanProvider != null) {
            require(cleanModel != null && cleanProvider != null) { "指定定时任务模型时必须同时指定 provider" }
        } else if (canClear && (!original.model.isNullOrBlank() || !original.provider.isNullOrBlank())) {
            put("model", JSONObject.NULL)
            put("provider", JSONObject.NULL)
        }
        if (cleanRepeat != null) {
            if (cleanRepeat != originalAdvancedOptions?.repeat) {
                put("repeat", cleanRepeat)
            }
        } else if (clearRepeat && canClear && isRecurring && original.repeat != null) {
            put("repeat", JSONObject.NULL)
        }
        val turningOffCatchUp = cleanCatchUp == false && cleanGrace == 0
        if (cleanCatchUp != null &&
            (
                cleanCatchUp != originalAdvancedOptions?.catchUp ||
                    (turningOffCatchUp && original != null && originalAdvancedOptions?.graceMinutes != 0)
            )
        ) {
            put("catch_up", cleanCatchUp)
        }
        // Per upstream cron/missed_runs.py: catch_up=true means unlimited catch-up;
        // catch_up=false + grace_minutes=N (1..1440) means time-limited catch-up;
        // catch_up=false + grace_minutes=0 explicitly disables catch-up (null inherits server default).
        if (cleanCatchUp == true) {
            if (canClear && !effectivelyPreserved && original.graceMinutes != null) {
                put("grace_minutes", JSONObject.NULL)
            }
        } else if (cleanGrace != null) {
            if (cleanGrace != originalAdvancedOptions?.graceMinutes) {
                put("grace_minutes", cleanGrace)
            }
        } else if (turningOffCatchUp && (original == null || originalAdvancedOptions?.graceMinutes != 0)) {
            put("grace_minutes", 0)
        }
        if (cleanReasoning != null) {
            if (cleanReasoning != originalAdvancedOptions?.reasoningEffort?.trim()?.takeIf(String::isNotEmpty)) {
                put("reasoning_effort", cleanReasoning)
            }
        } else if (allowReasoningEffortWrite && canClear && !original.reasoningEffort.isNullOrBlank()) {
            put("reasoning_effort", JSONObject.NULL)
        }
        applyCronExtendedFieldsToPayload(this, original, extendedOptions, creating = original == null)
        require(original != null || has("schedule")) { "请选择执行时间" }
    }
}

internal fun cronMissedRunWithinLimit(
    catchUp: Boolean?,
    graceMinutes: Int?,
    missedAgeSeconds: Long,
): Boolean {
    if (missedAgeSeconds < 0L) return false
    if (catchUp == true) return true
    val limitMinutes = graceMinutes ?: return false
    if (limitMinutes <= 0) return false
    return missedAgeSeconds <= limitMinutes.toLong() * 60L
}

internal fun cronRepeatAllowsNextRun(
    repeatLimit: Int?,
    completedRuns: Int,
): Boolean = repeatLimit == null || completedRuns < repeatLimit

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CronWeeklyDaySelector(
    weekdays: Set<Int>,
    enabled: Boolean,
    onChange: (Set<Int>) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    var minDayHint by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            HermesFilterChip(
                label = "工作日（一~五）",
                selected = weekdays == CRON_WORKDAYS,
                enabled = enabled,
                onClick = {
                    minDayHint = false
                    onChange(CRON_WORKDAYS)
                },
            )
            HermesFilterChip(
                label = "周末（六、日）",
                selected = weekdays == CRON_WEEKEND,
                enabled = enabled,
                onClick = {
                    minDayHint = false
                    onChange(CRON_WEEKEND)
                },
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (iso in 1..7) {
                val selected = iso in weekdays
                val shortLabel = ISO_WEEKDAY_SHORT_LABELS[iso].orEmpty()
                val fullLabel = ISO_WEEKDAY_FULL_LABELS[iso].orEmpty()
                val container = if (selected) scheme.primaryContainer else scheme.surfaceContainerHigh
                val content = if (selected) scheme.onPrimaryContainer else scheme.onSurfaceVariant
                Box(
                    modifier =
                        Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(container, CircleShape)
                            .toggleable(
                                value = selected,
                                enabled = enabled,
                                role = Role.Checkbox,
                                onValueChange = { nextChecked ->
                                    if (!nextChecked && weekdays.size <= 1) {
                                        minDayHint = true
                                    } else {
                                        minDayHint = false
                                        onChange(if (nextChecked) weekdays + iso else weekdays - iso)
                                    }
                                },
                            ).semantics {
                                contentDescription = "每$fullLabel"
                                stateDescription = if (selected) "已选" else "未选"
                            },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = shortLabel,
                        color = content,
                        style = typography.labelLarge,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    )
                }
            }
        }
        if (minDayHint) {
            Text(
                text = "至少选择 1 天",
                color = scheme.error,
                style = typography.bodySmall,
            )
        }
    }
}

@Composable
internal fun CronMonthlyDaySelector(
    dayOfMonth: Int,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    var showPicker by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(
            onClick = { showPicker = true },
            enabled = enabled,
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            Text(
                text = "每月日期  $dayOfMonth 日",
                style = typography.labelLarge.tabular(),
            )
        }
        monthlyDayHint(dayOfMonth)?.let { hint ->
            Text(
                text = hint,
                color = scheme.onSurfaceVariant,
                style = typography.bodySmall,
            )
        }
    }

    if (showPicker) {
        CronMonthlyDaySheet(
            selectedDay = dayOfMonth,
            onSelect = { day ->
                onSelect(day)
                showPicker = false
            },
            onDismiss = { showPicker = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CronMonthlyDaySheet(
    selectedDay: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = scheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "若选择 29、30 或 31 日，小月没有这一天时会跳过当月执行。",
                color = scheme.onSurfaceVariant,
                style = typography.bodySmall,
            )
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (rowStart in 1..31 step 7) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (offset in 0 until 7) {
                            val day = rowStart + offset
                            if (day <= 31) {
                                val selected = day == selectedDay
                                Box(
                                    modifier =
                                        Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(
                                                if (selected) scheme.primaryContainer else scheme.surfaceContainerLow,
                                                RoundedCornerShape(12.dp),
                                            ).clickable(role = Role.Button) { onSelect(day) }
                                            .semantics {
                                                contentDescription = "每月 $day 日"
                                                stateDescription = if (selected) "已选" else "未选"
                                            },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = day.toString(),
                                        color = if (selected) scheme.onPrimaryContainer else scheme.onSurface,
                                        style = typography.labelLarge.tabular(),
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                    )
                                }
                            } else {
                                Box(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun CronIntervalSelector(
    intervalValue: Int,
    intervalUnit: CronIntervalUnit,
    enabled: Boolean,
    onValueChange: (Int) -> Unit,
    onUnitChange: (CronIntervalUnit) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val range = cronIntervalRange(intervalUnit)
    var rawText by remember(intervalValue) { mutableStateOf(intervalValue.toString()) }
    val units = CronIntervalUnit.entries

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("每", color = scheme.onSurface, style = typography.bodyLarge)
            FilledTonalButton(
                onClick = {
                    val next = (intervalValue - 1).coerceAtLeast(range.first)
                    rawText = next.toString()
                    onValueChange(next)
                },
                enabled = enabled && intervalValue > range.first,
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("−") }
            OutlinedTextField(
                value = rawText,
                onValueChange = { nextText ->
                    val digits = nextText.filter(Char::isDigit).take(4)
                    rawText = digits
                    digits.toIntOrNull()?.let { parsed ->
                        onValueChange(parsed)
                    }
                },
                enabled = enabled,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                textStyle = typography.bodyLarge.tabular(),
                isError = intervalValue !in range,
                modifier = Modifier.widthIn(min = 84.dp).weight(1f),
                shape = MaterialTheme.shapes.medium,
            )
            FilledTonalButton(
                onClick = {
                    val next = (intervalValue + 1).coerceAtMost(range.last)
                    rawText = next.toString()
                    onValueChange(next)
                },
                enabled = enabled && intervalValue < range.last,
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("+") }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
        ) {
            units.forEachIndexed { index, unit ->
                val checked = unit == intervalUnit
                val shapes =
                    when (index) {
                        0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                        units.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                        else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                    }
                FilledTonalToggleButton(
                    checked = checked,
                    onCheckedChange = {
                        if (it) {
                            onUnitChange(unit)
                            val clamped = intervalValue.coerceIn(cronIntervalRange(unit))
                            if (clamped != intervalValue) onValueChange(clamped)
                        }
                    },
                    enabled = enabled,
                    shapes = shapes,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                ) {
                    Text(unit.label, style = typography.labelLarge)
                }
            }
        }

        val valid = intervalValue in range
        Text(
            text =
                if (valid) {
                    "每 $intervalValue ${intervalUnit.label}执行一次"
                } else {
                    "间隔${intervalUnit.label}需在 ${range.first} 至 ${range.last} 之间"
                },
            color = if (valid) scheme.onSurfaceVariant else scheme.error,
            style = typography.bodySmall.tabular(),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun CronTimezonePickerSheet(
    selectedTimezone: String?,
    deviceTimezone: String,
    allowServerDefault: Boolean = true,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var query by rememberSaveable { mutableStateOf("") }
    val allZones =
        remember(deviceTimezone) {
            buildList {
                if (isValidIanaTimezone(deviceTimezone)) add(deviceTimezone)
                addAll(COMMON_IANA_TIMEZONES)
            }.distinct()
        }
    val filtered =
        remember(allZones, query) {
            val q = query.trim()
            if (q.isEmpty()) {
                allZones
            } else {
                val base = allZones.filter { it.contains(q, ignoreCase = true) }
                if (base.isNotEmpty()) {
                    base
                } else {
                    ZoneId
                        .getAvailableZoneIds()
                        .asSequence()
                        .filter { isValidIanaTimezone(it) && it.contains(q, ignoreCase = true) }
                        .sorted()
                        .take(30)
                        .toList()
                }
            }
        }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = scheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                singleLine = true,
                placeholder = { Text("搜索时区，如 Asia/Shanghai") },
                leadingIcon = {
                    Icon(
                        painter = painterResource(R.drawable.ic_session_search),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }, modifier = Modifier.size(48.dp)) {
                            Icon(
                                painter = painterResource(R.drawable.ic_session_search_clear),
                                contentDescription = "清空时区搜索",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                },
                shape = CircleShape,
            )
            val showServerDefault = allowServerDefault && query.isBlank()
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
            ) {
                if (showServerDefault) {
                    item(key = "server-default") {
                        val isSelected = selectedTimezone.isNullOrBlank()
                        val contentColor = if (isSelected) scheme.onPrimaryContainer else scheme.onSurface
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .hermesSegmentedCard(
                                        index = 0,
                                        count = filtered.size + 1,
                                        containerColor = if (isSelected) scheme.primaryContainer else scheme.surfaceContainerLow,
                                    ).heightIn(min = 52.dp)
                                    .clickable(role = Role.RadioButton) { onSelect(null) }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("跟随服务器时区", color = contentColor, style = typography.titleSmallEmphasized)
                            }
                            RadioButton(
                                selected = isSelected,
                                onClick = null,
                                colors =
                                    RadioButtonDefaults.colors(
                                        selectedColor = scheme.onPrimaryContainer,
                                        unselectedColor = scheme.onSurfaceVariant,
                                    ),
                            )
                        }
                    }
                }
                itemsIndexed(filtered, key = { _, tz -> tz }) { index, tz ->
                    val offset = if (showServerDefault) 1 else 0
                    val total = filtered.size + offset
                    val isSelected = selectedTimezone == tz
                    val contentColor = if (isSelected) scheme.onPrimaryContainer else scheme.onSurface
                    val subColor = if (isSelected) scheme.onPrimaryContainer.copy(alpha = 0.8f) else scheme.onSurfaceVariant
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(
                                    index = index + offset,
                                    count = total,
                                    containerColor = if (isSelected) scheme.primaryContainer else scheme.surfaceContainerLow,
                                ).heightIn(min = 52.dp)
                                .clickable(role = Role.RadioButton) { onSelect(tz) }
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(tz, color = contentColor, style = typography.titleSmallEmphasized)
                            if (tz == deviceTimezone) {
                                Text("手机当前时区", color = subColor, style = typography.bodySmall)
                            }
                        }
                        RadioButton(
                            selected = isSelected,
                            onClick = null,
                            colors =
                                RadioButtonDefaults.colors(
                                    selectedColor = scheme.onPrimaryContainer,
                                    unselectedColor = scheme.onSurfaceVariant,
                                ),
                        )
                    }
                }
                if (filtered.isEmpty()) {
                    item(key = "empty-tz") {
                        SettingsNoticeCard(text = "没有匹配的时区", tone = HermesBadgeTone.Neutral)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun CronDeliveryTargetSheet(
    targets: List<CronDeliveryTargetOption>,
    selectedTargetId: String?,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit,
    roomTargets: List<CronRoomDeliveryOption> = emptyList(),
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val externalTargets =
        remember(targets) {
            targets.filterNot { it.id.equals(CRON_DELIVER_LOCAL, ignoreCase = true) }
        }
    val validRooms =
        remember(roomTargets) {
            roomTargets.filter { isValidCronRoomDeliveryTarget(it.wireTarget) }
        }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = scheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                item(key = "group:default") {
                    Text("默认", fontSize = 11.sp, color = scheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp))
                }
                item(key = "default-deliver") {
                    val isSelected = isLocalCronDeliver(selectedTargetId)
                    HermesListRow(
                        title = "仅保存到服务器",
                        icon = AppIconName.Inbox,
                        selected = isSelected,
                        trailingContent =
                            if (isSelected) {
                                { AppIcon(AppIconName.Check, size = 18.dp, tint = scheme.onPrimaryContainer) }
                            } else {
                                null
                            },
                        onClick = { onSelect(CRON_DELIVER_LOCAL) },
                    )
                }

                if (validRooms.isNotEmpty()) {
                    item(key = "group:rooms") {
                        Text(
                            text = "托管群聊",
                            fontSize = 11.sp,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 4.dp, top = 6.dp),
                        )
                    }
                    itemsIndexed(validRooms, key = { _, room -> room.wireTarget }) { _, room ->
                        val isSelected = selectedTargetId == room.wireTarget
                        HermesListRow(
                            title = room.roomName.ifBlank { "托管群" },
                            subtitle = "归属 ${room.hostProfile}",
                            icon = AppIconName.Group,
                            selected = isSelected,
                            trailingContent =
                                if (isSelected) {
                                    { AppIcon(AppIconName.Check, size = 18.dp, tint = scheme.onPrimaryContainer) }
                                } else {
                                    null
                                },
                            onClick = { onSelect(room.wireTarget) },
                        )
                    }
                }

                if (externalTargets.isNotEmpty()) {
                    item(key = "group:external") {
                        Text(
                            text = "外部渠道",
                            fontSize = 11.sp,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 4.dp, top = 6.dp),
                        )
                    }
                    itemsIndexed(externalTargets, key = { _, option -> option.id }) { _, option ->
                        val selectable = isDeliveryTargetSelectable(option)
                        val isSelected = selectable && selectedTargetId == option.id
                        HermesListRow(
                            title = option.name.ifBlank { option.id },
                            subtitle = if (option.homeTargetSet) null else "未设置接收人",
                            icon = AppIconName.Cloud,
                            selected = isSelected,
                            enabled = selectable,
                            trailingContent =
                                if (isSelected) {
                                    { AppIcon(AppIconName.Check, size = 18.dp, tint = scheme.onPrimaryContainer) }
                                } else {
                                    null
                                },
                            onClick = { if (selectable) onSelect(option.id) },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CronModelPickerSheet(
    catalog: ModelCatalogSnapshot?,
    selectedModel: String?,
    selectedProvider: String?,
    onSelect: (model: String?, provider: String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var query by rememberSaveable { mutableStateOf("") }
    val providers =
        remember(catalog, query) {
            if (catalog == null) emptyList() else filterModelCatalogProviders(catalog, query)
        }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = scheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            CatalogSearchBar(
                query = query,
                onQueryChange = { query = it },
                placeholder = "搜索专用模型或服务商",
            )
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (query.isBlank()) {
                    item(key = "follow-default") {
                        val isDefault = selectedModel.isNullOrBlank()
                        HermesListRow(
                            title = "跟随默认模型",
                            selected = isDefault,
                            trailingContent =
                                if (isDefault) {
                                    { AppIcon(AppIconName.Check, size = 18.dp, tint = scheme.onPrimaryContainer) }
                                } else {
                                    null
                                },
                            onClick = { onSelect(null, null) },
                        )
                    }
                }
                providers.forEach { provider ->
                    item(key = "provider:${provider.slug}") {
                        Text(
                            text = provider.name.ifBlank { provider.slug },
                            fontSize = 11.sp,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 6.dp, top = 6.dp),
                        )
                    }
                    itemsIndexed(provider.models, key = { _, model -> "${provider.slug}/$model" }) { _, model ->
                        val isSelected = selectedModel == model && (selectedProvider == null || selectedProvider == provider.slug)
                        HermesListRow(
                            title = shortModelDisplayName(model),
                            subtitle = if (shortModelDisplayName(model) != model) model else null,
                            selected = isSelected,
                            trailingContent =
                                if (isSelected) {
                                    { AppIcon(AppIconName.Check, size = 18.dp, tint = scheme.onPrimaryContainer) }
                                } else {
                                    null
                                },
                            onClick = { onSelect(model, provider.slug) },
                        )
                    }
                }
                if (providers.isEmpty() && query.isNotBlank()) {
                    item(key = "empty-models") {
                        SettingsNoticeCard(text = "未找到匹配的模型。", tone = HermesBadgeTone.Neutral)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun CronBlueprintPickerSheet(
    blueprints: List<SafeCronBlueprintPrefill>,
    zone: ZoneId,
    onSelect: (SafeCronBlueprintPrefill) -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = scheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (blueprints.isEmpty()) {
                Text("暂无可用模板", color = scheme.onSurfaceVariant)
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
                ) {
                    itemsIndexed(blueprints, key = { _, item -> item.key }) { index, item ->
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .hermesSegmentedCard(index = index, count = blueprints.size)
                                    .clickable(role = Role.Button) { onSelect(item) }
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = item.title.ifBlank { item.name },
                                    modifier = Modifier.weight(1f),
                                    color = scheme.onSurface,
                                    style = typography.titleSmallEmphasized,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                HermesTonalBadge(
                                    text = cronSchedulePreview(item.scheduleInput, zone),
                                    tone = HermesBadgeTone.Secondary,
                                    tabular = true,
                                )
                            }
                            if (item.description.isNotBlank()) {
                                Text(
                                    text = item.description,
                                    color = scheme.onSurfaceVariant,
                                    style = typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("取消")
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun CronFullBlueprintPickerSheet(
    blueprints: List<CronBlueprintItem>,
    onSelect: (CronBlueprintItem) -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = scheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "选用任务模板",
                style = typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            if (blueprints.isEmpty()) {
                Text("暂无可用模板", color = scheme.onSurfaceVariant)
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
                ) {
                    itemsIndexed(blueprints, key = { _, bp -> bp.key }) { index, bp ->
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .hermesSegmentedCard(index = index, count = blueprints.size)
                                    .clickable(role = Role.Button) { onSelect(bp) }
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = bp.title,
                                style = typography.titleSmallEmphasized,
                                color = scheme.onSurface,
                            )
                            if (bp.description.isNotBlank()) {
                                Text(
                                    text = bp.description,
                                    style = typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            val subtitle =
                                listOfNotNull(
                                    bp.scheduleHuman.ifBlank { bp.schedule }.takeIf(String::isNotBlank),
                                    bp.plugin?.let { "插件：$it" },
                                    if (bp.fields.isNotEmpty()) "${bp.fields.size} 个参数" else null,
                                ).joinToString(" · ")
                            if (subtitle.isNotBlank()) {
                                Text(subtitle, style = typography.labelSmall, color = scheme.primary)
                            }
                        }
                    }
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("取消")
                }
            }
        }
    }
}
