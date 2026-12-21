package app.hermes.android

import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

internal enum class TaskFrequency(
    val label: String,
) {
    ONCE("一次"),
    DAILY("每日"),
    WEEKLY("每周"),
    ORIGINAL("保留原计划"),
}

internal val weekDayNames = listOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")

internal data class TaskSchedule(
    val kind: String,
    val value: String,
    val display: String,
    val preserveOriginal: Boolean = false,
) {
    fun form(zone: ZoneId): TaskTime? {
        if (preserveOriginal) return null
        if (kind == "once") {
            val local = taskInstant(value)?.atZone(zone) ?: return null
            if (local.second != 0 || local.nano != 0 || zone.rules.getValidOffsets(local.toLocalDateTime()).size != 1) return null
            return TaskTime(
                TaskFrequency.ONCE,
                local.toLocalDate(),
                local.toLocalTime().withSecond(0).withNano(0),
                local.dayOfWeek.value % 7,
            )
        }
        if (kind != "cron") return null
        val parts = value.trim().split(Regex("\\s+"))
        if (parts.size != 5 || parts[2] != "*" || parts[3] != "*") return null
        val hour = parts[1].toIntOrNull()?.takeIf { it in 0..23 } ?: return null
        val minute = parts[0].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
        val day = if (parts[4] == "*") null else parts[4].toIntOrNull()?.takeIf { it in 0..7 } ?: return null
        return TaskTime(
            if (day ==
                null
            ) {
                TaskFrequency.DAILY
            } else {
                TaskFrequency.WEEKLY
            },
            LocalDate.now(zone),
            LocalTime.of(hour, minute),
            (day ?: 1) % 7,
        )
    }

    fun label(
        zone: ZoneId = ZoneId.systemDefault(),
        timezone: String? = null,
    ): String {
        val explicitZone = timezone?.trim()?.takeIf(String::isNotBlank)
        val shownZone = explicitZone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: zone
        val suffix = explicitZone ?: "服务端时区"
        val fallback = display.ifBlank { value.ifBlank { "已有计划" } }
        val time = form(shownZone) ?: return explicitZone?.let { "$fallback · $it" } ?: fallback
        return when (time.frequency) {
            TaskFrequency.ONCE -> "一次 · ${taskTimestamp(value, shownZone)}"
            TaskFrequency.DAILY -> "每日 ${time.time} · $suffix"
            TaskFrequency.WEEKLY -> "每${weekDayNames[time.weekDay]} ${time.time} · $suffix"
            TaskFrequency.ORIGINAL -> display
        }
    }

    companion object {
        fun decode(job: JSONObject): TaskSchedule {
            val spec = job.optJSONObject("schedule")
            val kind = spec?.text("kind").orEmpty()
            val display = job.text("schedule_display").ifBlank { spec?.text("display").orEmpty().ifBlank { job.text("schedule") } }
            val (value, fields, malformed) =
                when (kind) {
                    "once" -> Triple(spec?.text("run_at").orEmpty(), setOf("kind", "display", "run_at"), false)
                    "interval" -> {
                        val rawExpr = spec?.text("expr").orEmpty().trim()
                        val hasMinutes = spec != null && spec.has("minutes") && !spec.isNull("minutes")
                        val minutes = if (hasMinutes) spec.nativeInteger("minutes")?.takeIf { it in 1L..Int.MAX_VALUE.toLong() } else null
                        val invalidMinutes = hasMinutes && minutes == null
                        val resolved =
                            when {
                                rawExpr.isNotEmpty() -> rawExpr
                                minutes != null -> formatIntervalMinutesWire(minutes.toInt())
                                else -> ""
                            }
                        Triple(resolved, setOf("kind", "display", "minutes", "expr"), invalidMinutes)
                    }
                    else -> Triple(spec?.text("expr").orEmpty(), setOf("kind", "display", "expr"), false)
                }
            val preserve =
                job.optBoolean("schedule_form_locked") ||
                    malformed ||
                    spec?.keys()?.asSequence()?.any { it !in fields } == true
            return TaskSchedule(kind, value, display, preserve)
        }

        private fun formatIntervalMinutesWire(minutes: Int): String =
            when {
                minutes <= 1440 -> "every ${minutes}m"
                minutes % 1440 == 0 && minutes / 1440 in 1..365 -> "every ${minutes / 1440}d"
                minutes % 60 == 0 && minutes / 60 in 1..168 -> "every ${minutes / 60}h"
                else -> "every ${minutes}m"
            }
    }
}

internal data class TaskTime(
    val frequency: TaskFrequency,
    val date: LocalDate,
    val time: LocalTime,
    val weekDay: Int,
) {
    fun nextAt(
        zone: ZoneId,
        now: Instant,
    ): Instant? {
        if (frequency == TaskFrequency.ORIGINAL) return null
        if (frequency == TaskFrequency.ONCE) return runCatching { Instant.parse(expression(zone, now)) }.getOrNull()
        val weekly = frequency == TaskFrequency.WEEKLY
        val period = if (weekly) 7L else 1L
        var candidate = now.atZone(zone).toLocalDate()
        if (weekly) {
            val day = DayOfWeek.of(if (weekDay == 0) 7 else weekDay)
            candidate = candidate.with(TemporalAdjusters.nextOrSame(day))
        }
        while (true) {
            val local = LocalDateTime.of(candidate, time)
            zone.rules
                .getValidOffsets(local)
                .map { local.toInstant(it) }
                .firstOrNull { it > now }
                ?.let { return it }
            candidate = candidate.plusDays(period)
        }
    }

    fun expression(
        zone: ZoneId,
        now: Instant,
    ): String =
        when (frequency) {
            TaskFrequency.DAILY -> "${time.minute} ${time.hour} * * *"
            TaskFrequency.WEEKLY -> "${time.minute} ${time.hour} * * $weekDay"
            TaskFrequency.ONCE -> {
                val local = LocalDateTime.of(date, time)
                val offsets = zone.rules.getValidOffsets(local)
                require(offsets.isNotEmpty()) { "所选时间遇到夏令时跳时，请选择其他时间" }
                require(offsets.size == 1) { "所选时间遇到夏令时重叠，请选择其他时间" }
                val instant = local.toInstant(offsets.single())
                require(instant > now) { "请选择未来的执行时间" }
                instant.toString()
            }
            TaskFrequency.ORIGINAL -> error("原计划无需生成新表达式")
        }

    fun sameSchedule(other: TaskTime?): Boolean =
        other != null &&
            frequency == other.frequency &&
            time == other.time &&
            (frequency != TaskFrequency.ONCE || date == other.date) &&
            (frequency != TaskFrequency.WEEKLY || weekDay == other.weekDay)
}

internal fun taskNameFromPrompt(prompt: String): String {
    val line =
        prompt
            .lineSequence()
            .map(String::trim)
            .firstOrNull(String::isNotEmpty)
            .orEmpty()
    return line.substring(0, line.offsetByCodePoints(0, line.codePointCount(0, line.length).coerceAtMost(40)))
}

internal fun scheduledTaskPayload(
    original: ScheduledTask?,
    name: String,
    prompt: String,
    time: TaskTime,
    zone: ZoneId = ZoneId.systemDefault(),
    now: Instant = Instant.now(),
): JSONObject {
    val cleanName = if (original?.name == name) name else name.trim()
    if (original?.name != cleanName) {
        require(cleanName.isNotEmpty() && cleanName.codePointCount(0, cleanName.length) <= 200) { "请填写 1 至 200 字的任务名称" }
    }
    if (original?.prompt != prompt) require(prompt.codePointCount(0, prompt.length) <= 5000) { "任务内容最多 5000 字" }
    require(original != null || prompt.isNotBlank()) { "请填写任务内容" }
    return JSONObject().apply {
        if (original?.name != cleanName) put("name", cleanName)
        if (original?.prompt != prompt) put("prompt", prompt)
        val originalTime = original?.schedule?.form(zone)
        if ((original == null || originalTime != null) && time.frequency != TaskFrequency.ORIGINAL && !time.sameSchedule(originalTime)) {
            put("schedule", time.expression(zone, now))
        }
        require(original != null || has("schedule")) { "请选择执行时间" }
    }
}

private val intervalWirePattern = Regex("""^every\s+([1-9][0-9]*)\s*([mhd])$""", RegexOption.IGNORE_CASE)
private val cronWeekdayNames =
    mapOf(
        "SUN" to 7,
        "MON" to 1,
        "TUE" to 2,
        "WED" to 3,
        "THU" to 4,
        "FRI" to 5,
        "SAT" to 6,
    )

internal fun isValidIanaTimezone(value: String): Boolean {
    if (value.isEmpty() || value != value.trim() || value.any(Char::isWhitespace)) return false
    if (value != "UTC" && '/' !in value) return false
    return value in ZoneId.getAvailableZoneIds() && runCatching { ZoneId.of(value) }.isSuccess
}

internal fun CronScheduleInput.toWireExpression(
    zone: ZoneId = ZoneId.systemDefault(),
    now: Instant = Instant.now(),
): String =
    when (kind) {
        CronScheduleKind.ONCE -> {
            val epochMs = requireNotNull(onceEpochMillis) { "请选择一次性执行时间" }
            val instant = Instant.ofEpochMilli(epochMs)
            require(instant > now) { "请选择未来的执行时间" }
            val local = instant.atZone(zone).toLocalDateTime()
            val offsets = zone.rules.getValidOffsets(local)
            require(offsets.size == 1) { "所选时间遇到夏令时跳时或重叠，请选择其他时间" }
            instant.toString()
        }
        CronScheduleKind.DAILY -> {
            require(hour in 0..23 && minute in 0..59) { "请输入合法的时分" }
            "$minute $hour * * *"
        }
        CronScheduleKind.WEEKLY -> {
            require(hour in 0..23 && minute in 0..59) { "请输入合法的时分" }
            require(weekdays.isNotEmpty() && weekdays.all { it in 1..7 }) { "请至少选择一个星期" }
            val dowField =
                when (weekdays) {
                    setOf(1, 2, 3, 4, 5) -> "1-5"
                    else ->
                        weekdays
                            .map { it % 7 }
                            .distinct()
                            .sorted()
                            .joinToString(",")
                }
            "$minute $hour * * $dowField"
        }
        CronScheduleKind.MONTHLY -> {
            require(hour in 0..23 && minute in 0..59) { "请输入合法的时分" }
            require(dayOfMonth in 1..31) { "请选择 1 至 31 日" }
            "$minute $hour $dayOfMonth * *"
        }
        CronScheduleKind.INTERVAL -> {
            val maxValue =
                when (intervalUnit) {
                    CronIntervalUnit.MINUTES -> 10_080
                    CronIntervalUnit.HOURS -> 168
                    CronIntervalUnit.DAYS -> 365
                }
            require(intervalValue in 1..maxValue) { "间隔数值超出允许范围" }
            "every $intervalValue${intervalUnit.wireSuffix}"
        }
    }

internal fun parseCronScheduleExpression(
    kind: String,
    expr: String,
    zone: ZoneId = ZoneId.systemDefault(),
): CronScheduleInput? {
    val trimmed = expr.trim()
    if (trimmed.isEmpty()) return null
    if (kind == "once") {
        val instant = taskInstant(trimmed) ?: return null
        val zoned = instant.atZone(zone)
        if (zoned.second != 0 || zoned.nano != 0) return null
        if (zone.rules.getValidOffsets(zoned.toLocalDateTime()).size != 1) return null
        return CronScheduleInput(
            kind = CronScheduleKind.ONCE,
            hour = zoned.hour,
            minute = zoned.minute,
            onceEpochMillis = instant.toEpochMilli(),
        )
    }
    intervalWirePattern.matchEntire(trimmed)?.let { match ->
        val value = match.groupValues[1].toIntOrNull() ?: return null
        val unit =
            when (match.groupValues[2].lowercase()) {
                "m" -> CronIntervalUnit.MINUTES
                "h" -> CronIntervalUnit.HOURS
                "d" -> CronIntervalUnit.DAYS
                else -> return null
            }
        val maxValue =
            when (unit) {
                CronIntervalUnit.MINUTES -> 10_080
                CronIntervalUnit.HOURS -> 168
                CronIntervalUnit.DAYS -> 365
            }
        if (value !in 1..maxValue) return null
        return CronScheduleInput(
            kind = CronScheduleKind.INTERVAL,
            intervalValue = value,
            intervalUnit = unit,
        )
    }
    if (kind != "cron" && kind.isNotEmpty()) return null
    val parts = trimmed.split(Regex("\\s+"))
    if (parts.size != 5 || parts[3] != "*") return null
    val minute = parts[0].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
    val hour = parts[1].toIntOrNull()?.takeIf { it in 0..23 } ?: return null
    val dom = parts[2]
    val dow = parts[4]
    if (dom == "*" && dow == "*") {
        return CronScheduleInput(kind = CronScheduleKind.DAILY, hour = hour, minute = minute)
    }
    if (dom != "*" && dow == "*") {
        val day = dom.toIntOrNull()?.takeIf { it in 1..31 } ?: return null
        return CronScheduleInput(kind = CronScheduleKind.MONTHLY, hour = hour, minute = minute, dayOfMonth = day)
    }
    if (dom == "*" && dow != "*") {
        val weekdays = parseCronWeekdays(dow) ?: return null
        return CronScheduleInput(kind = CronScheduleKind.WEEKLY, hour = hour, minute = minute, weekdays = weekdays)
    }
    return null
}

private fun parseCronWeekdays(field: String): Set<Int>? {
    val result = LinkedHashSet<Int>()
    for (token in field.split(',')) {
        val part = token.trim().uppercase()
        if (part.isEmpty()) return null
        if ('-' in part) {
            val bounds = part.split('-')
            if (bounds.size != 2) return null
            val start = parseSingleCronWeekday(bounds[0]) ?: return null
            val end = parseSingleCronWeekday(bounds[1]) ?: return null
            if (start > end) return null
            for (day in start..end) result.add(day)
        } else {
            result.add(parseSingleCronWeekday(part) ?: return null)
        }
    }
    return result.takeIf { it.isNotEmpty() }
}

private fun parseSingleCronWeekday(token: String): Int? {
    cronWeekdayNames[token]?.let { return it }
    val num = token.toIntOrNull() ?: return null
    return when (num) {
        0, 7 -> 7
        in 1..6 -> num
        else -> null
    }
}

internal val CRON_ROOM_DELIVERY_PATTERN: Regex =
    Regex("""^room:[A-Za-z0-9][A-Za-z0-9._:-]*@[a-z0-9][a-z0-9_-]{0,63}$""")

internal fun isValidCronRoomDelivery(
    target: String,
    authorizedRoomTargets: Set<String>? = null,
): Boolean {
    if (!CRON_ROOM_DELIVERY_PATTERN.matches(target)) return false
    return authorizedRoomTargets == null || target in authorizedRoomTargets
}

internal fun formatCronRoomDeliveryTarget(
    roomId: String,
    hostProfile: String,
): String? {
    val candidate = "room:${roomId.trim()}@${hostProfile.trim()}"
    return candidate.takeIf(CRON_ROOM_DELIVERY_PATTERN::matches)
}

internal fun buildCronWritePayload(
    original: ScheduledTask?,
    input: CronTaskWriteInput,
    allowedDeliverTargets: Set<String>? = null,
    zone: ZoneId = ZoneId.systemDefault(),
    now: Instant = Instant.now(),
    advanced: CronAdvancedOptionsInput? = null,
    authorizedRoomDeliveries: Set<String>? = null,
    creating: Boolean = original == null,
): JSONObject {
    val cleanName = if (original?.name == input.name) input.name else input.name.trim()
    if (original?.name != cleanName) {
        require(cleanName.isNotEmpty() && cleanName.codePointCount(0, cleanName.length) <= 200) { "请填写 1 至 200 字的任务名称" }
    }
    if (original?.prompt != input.prompt) {
        require(input.prompt.codePointCount(0, input.prompt.length) <= 5000) { "任务内容最多 5000 字" }
    }
    require(original != null || input.prompt.isNotBlank()) { "请填写任务内容" }
    val cleanTz = input.timezone?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanTz != null) {
        require(isValidIanaTimezone(cleanTz)) { "请重新选择时区" }
    }
    val rawDeliverInput =
        advanced?.roomDeliveryTarget?.trim()?.takeIf { it.isNotEmpty() }
            ?: input.deliver?.trim()?.takeIf { it.isNotEmpty() }
    val normalizedDeliver =
        when {
            rawDeliverInput == null -> null
            rawDeliverInput.equals(CRON_DELIVER_LOCAL, ignoreCase = true) -> CRON_DELIVER_LOCAL
            else -> rawDeliverInput
        }
    val originalDeliver = original?.deliver?.trim()?.takeIf { it.isNotEmpty() }
    val deliverChanged =
        when {
            normalizedDeliver == null -> false
            original == null -> true
            normalizedDeliver == CRON_DELIVER_LOCAL -> !isLocalCronDeliver(originalDeliver)
            else -> normalizedDeliver != originalDeliver
        }
    if (normalizedDeliver != null && normalizedDeliver != CRON_DELIVER_LOCAL) {
        if (normalizedDeliver.startsWith("room:", ignoreCase = true)) {
            require(isValidCronRoomDelivery(normalizedDeliver, authorizedRoomDeliveries)) {
                "请重新选择群聊"
            }
        } else {
            require(normalizedDeliver.none { it == '/' || it == '\\' || it.isISOControl() }) { "无效的投递目标" }
            if (deliverChanged && allowedDeliverTargets != null) {
                require(normalizedDeliver in allowedDeliverTargets) { "请重新选择发送目标" }
            }
        }
    }
    val cleanModel = advanced?.model?.trim()?.takeIf { it.isNotEmpty() }
    val cleanProvider = advanced?.provider?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanModel != null || cleanProvider != null) {
        require(cleanModel != null && cleanProvider != null) { "指定定时任务模型时须同时提供模型与服务商" }
        require(cleanModel.codePointCount(0, cleanModel.length) <= 200 && cleanModel.none { it.isISOControl() }) { "无效的模型名称" }
        require(
            cleanProvider.codePointCount(0, cleanProvider.length) <= 100 &&
                cleanProvider.none { it == '/' || it == '\\' || it.isISOControl() },
        ) { "无效的服务商名称" }
    }
    val cleanRepeat = advanced?.repeat
    if (cleanRepeat != null) {
        require(cleanRepeat >= 1) { "重复次数须为正整数" }
    }
    val cleanGrace = advanced?.graceMinutes
    if (cleanGrace != null) {
        require(cleanGrace in 1..1440) { "补跑宽限分钟数须在 1 至 1440 之间" }
    }
    val cleanReasoning = advanced?.reasoningEffort?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanReasoning != null) {
        require(cleanReasoning in allowedReasoningEfforts) { "请重新选择思考等级" }
    }
    return JSONObject().apply {
        if (original?.name != cleanName) put("name", cleanName)
        if (original?.prompt != input.prompt) put("prompt", input.prompt)
        val allowScheduleWrite = original == null || !original.schedule.preserveOriginal
        if (allowScheduleWrite && input.schedule != null) {
            val expr = input.schedule.toWireExpression(zone, now)
            if (original == null || expr != original.schedule.value) {
                put("schedule", expr)
            }
        }
        if (cleanTz != null && cleanTz != original?.timezone) {
            put("timezone", cleanTz)
        }
        if (deliverChanged && normalizedDeliver != null) {
            put("deliver", normalizedDeliver)
        }
        val canClearOverrides = !creating && original != null && advanced != null
        if (cleanModel != null && cleanProvider != null) {
            if (cleanModel != original?.model || cleanProvider != original?.provider) {
                put("model", cleanModel)
                put("provider", cleanProvider)
            }
        } else if (canClearOverrides && (!original.model.isNullOrBlank() || !original.provider.isNullOrBlank())) {
            put("model", JSONObject.NULL)
            put("provider", JSONObject.NULL)
        }
        if (cleanRepeat != null) {
            if (cleanRepeat != original?.repeat) {
                put("repeat", cleanRepeat)
            }
        } else if (canClearOverrides && original.repeat != null) {
            put("repeat", JSONObject.NULL)
        }
        if (advanced?.catchUp != null && advanced.catchUp != original?.catchUp) {
            put("catch_up", advanced.catchUp)
        }
        if (cleanGrace != null) {
            if (cleanGrace != original?.graceMinutes) {
                put("grace_minutes", cleanGrace)
            }
        } else if (canClearOverrides && original.graceMinutes != null) {
            put("grace_minutes", JSONObject.NULL)
        }
        // Upstream CronJobCreate (POST /api/cron/jobs) does NOT support `reasoning_effort`; only PUT accepts it.
        if (!creating) {
            if (cleanReasoning != null) {
                if (cleanReasoning != original?.reasoningEffort) {
                    put("reasoning_effort", cleanReasoning)
                }
            } else if (canClearOverrides && !original.reasoningEffort.isNullOrBlank()) {
                put("reasoning_effort", JSONObject.NULL)
            }
        }
        require(original != null || has("schedule")) { "请选择执行时间" }
    }
}
