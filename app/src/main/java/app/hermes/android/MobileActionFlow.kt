package app.hermes.android

import android.content.res.Resources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import org.json.JSONObject
import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

internal enum class MobileActionGrant { Calendar, Reminders }

internal class WritableCalendar(
    val id: Long,
    val label: String,
    val fingerprint: String,
    val upstreamTitle: String = "指定日历",
)

internal class MobileActionScope(
    val calendar: WritableCalendar? = null,
) {
    val grant = if (calendar == null) MobileActionGrant.Reminders else MobileActionGrant.Calendar
    val label = calendar?.let { "仅申请向「${it.label}」添加日程" } ?: "仅管理本应用为此 Bot 设置的应用提醒与倒计时"

    fun requiredCapability(): MobileCapability = if (calendar != null) MobileCapability.CALENDAR else MobileCapability.REMINDERS
}

internal sealed interface MobileAction {
    class Event(
        val title: String,
        val start: Instant,
        val end: Instant,
        val notes: String?,
        val calendarId: String? = null,
        val location: String? = null,
        val allDay: Boolean = false,
        val recurrenceRule: String? = null,
        val reminderMinutes: List<Int> = emptyList(),
        val attendees: List<String> = emptyList(),
        val extraFields: Map<String, Any?> = emptyMap(),
    ) : MobileAction

    class Timer(
        val seconds: Long,
        val label: String,
    ) : MobileAction

    class Alarm(
        val whenDue: Instant,
        val label: String,
        val weekdays: Set<String> = emptySet(),
        val recurrenceRule: String? = null,
        val skipHolidays: Boolean = false,
        val holidayRegion: String? = null,
        val localTime: String? = null,
        val zoneId: String? = null,
    ) : MobileAction

    class Cancel(
        val id: String,
    ) : MobileAction

    data object ListReminders : MobileAction
}

/**
 * Full V.2 scoped action model covering multi-calendar CRUD (including update & delete),
 * reminders, recurring alarms, timers, location, contacts, health, and file operations
 * without artificial 5-key, 31-day, or 86400s client caps.
 */
internal fun formatContactSearchSummary(
    limit: Int,
    requestedFields: Set<String>,
    locale: HermesLocale,
    resources: Resources,
    grantFields: Set<String>? = null,
): String {
    val labels = MobileGrantPolicyLabels(locale, resources)
    val rawExtras =
        when {
            requestedFields.isNotEmpty() -> requestedFields
            grantFields != null -> grantFields
            else -> emptySet()
        }
    val extraOrder = listOf("phone", "email", "birthday", "address")
    val extraLabels =
        rawExtras
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() && it != "name" && it != "id" }
            .distinct()
            .sortedWith(
                compareBy<String>({ field ->
                    val idx = extraOrder.indexOf(field)
                    if (idx >= 0) idx else extraOrder.size
                }, { it }),
            ).map { field -> labels.contactFieldLabel(field) }
            .distinct()
    val fields = listOf(resources.getString(R.string.grants_contact_field_name)) + extraLabels
    val fieldSummary =
        when (fields.size) {
            1 -> fields.single()
            2 -> resources.getString(R.string.grants_list_pair_and, fields[0], fields[1])
            else ->
                resources.getString(
                    R.string.grants_list_pair_and,
                    fields.dropLast(1).joinToString(labels.listSeparator),
                    fields.last(),
                )
        }
    return resources.getQuantityString(R.plurals.grants_contact_search_summary, limit, limit, fieldSummary)
}

internal fun formatWeekdaysZh(weekdays: Collection<String>): List<String> {
    val order = listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")
    val normalized =
        weekdays
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .map { day ->
                when (day) {
                    "mon" -> "monday"
                    "tue" -> "tuesday"
                    "wed" -> "wednesday"
                    "thu" -> "thursday"
                    "fri" -> "friday"
                    "sat" -> "saturday"
                    "sun" -> "sunday"
                    else -> day
                }
            }.distinct()
            .sortedWith(
                compareBy<String>({ day ->
                    val idx = order.indexOf(day)
                    if (idx >= 0) idx else order.size
                }, { it }),
            )
    return normalized.map { day ->
        when (day) {
            "monday" -> "周一"
            "tuesday" -> "周二"
            "wednesday" -> "周三"
            "thursday" -> "周四"
            "friday" -> "周五"
            "saturday" -> "周六"
            "sunday" -> "周日"
            else -> day
        }
    }
}

internal fun formatAlarmReviewSummaryZh(
    row: JSONObject,
    zone: ZoneId = ZoneId.systemDefault(),
    showSeconds: Boolean = false,
): String {
    val label = row.optString("label").ifBlank { "提醒" }
    val rawFireAt = row.optString("fire_at")
    val formattedTime =
        try {
            val pattern = if (showSeconds) "uuuu-MM-dd HH:mm:ss XXX" else "uuuu-MM-dd HH:mm XXX"
            DateTimeFormatter.ofPattern(pattern).withZone(zone).format(Instant.parse(rawFireAt))
        } catch (_: DateTimeException) {
            rawFireAt
        }
    val weekdaysArr = row.optJSONArray("weekdays")
    val weekdayLabels =
        if (weekdaysArr != null && weekdaysArr.length() > 0) {
            formatWeekdaysZh(List(weekdaysArr.length()) { weekdaysArr.optString(it) })
        } else {
            emptyList()
        }
    val suffix =
        if (weekdayLabels.isNotEmpty()) {
            " · 每${weekdayLabels.joinToString("、")}（取消将停用整组重复提醒）"
        } else if (row.optString("pause_reason") == HOLIDAY_RULE_INCOMPLETE) {
            ""
        } else {
            "（单次提醒）"
        }
    val status =
        when (row.optString("state")) {
            "paused" ->
                when (row.optString("pause_reason")) {
                    HOLIDAY_CALENDAR_UNAVAILABLE -> "$PAUSED_HOLIDAY_REMINDER · "
                    HOLIDAY_RULE_INCOMPLETE -> "$PAUSED_HOLIDAY_RULE · "
                    else -> "$PAUSED_WEEKLY_REMINDER · "
                }
            "missed" -> "本次已过期，后续提醒尚未排定 · "
            "awaiting_delivery" -> "已到时间，通知待处理 · "
            else -> ""
        }
    val rule =
        buildString {
            if (weekdayLabels.isEmpty() && row.optString("pause_reason") != HOLIDAY_RULE_INCOMPLETE) return@buildString
            for (field in listOf("time", "timezone")) {
                row.nativeText(field).takeIf { it.isNotBlank() }?.let { append(" · $it") }
            }
            if (row.optBoolean("skip_holidays")) {
                append(" · 跳过法定节假日")
                row.nativeText("holiday_region").takeIf { it.isNotBlank() }?.let { append("（$it）") }
                row.nativeText("holiday_calendar_through").takeIf { it.isNotBlank() }?.let { append("，年表至 $it") }
            }
        }
    return "$status$label · $formattedTime$suffix$rule"
}

internal sealed interface MobileScopedAction {
    val capability: MobileCapability
    val operation: MobileOperationType

    data class CalendarRead(
        val calendarIds: Set<String>,
        val start: Instant,
        val end: Instant,
        val detailLevel: CalendarDetailLevel?,
        val query: String? = null,
    ) : MobileScopedAction {
        override val capability = MobileCapability.CALENDAR
        override val operation = MobileOperationType.READ
    }

    data class CalendarCreate(
        val event: MobileAction.Event,
        val requestedFields: Set<String>,
    ) : MobileScopedAction {
        override val capability = MobileCapability.CALENDAR
        override val operation = MobileOperationType.CREATE
    }

    data class RemindersList(
        val status: String?,
        val query: String?,
        val listIds: Set<String>,
        val limit: Int?,
        val offset: Int?,
    ) : MobileScopedAction {
        override val capability = MobileCapability.REMINDERS
        override val operation = MobileOperationType.READ
    }

    data class ReminderCreate(
        val title: String,
        val due: Instant?,
        val dueDate: String?,
        val notes: String?,
        val listId: String?,
        val priority: String?,
        val recurrenceRule: String? = null,
        val skipHolidays: Boolean = false,
        val holidayRegion: String? = null,
        val recurrenceJson: JSONObject? = null,
    ) : MobileScopedAction {
        override val capability = MobileCapability.REMINDERS
        override val operation = MobileOperationType.CREATE
    }

    data class ReminderUpdate(
        val id: String,
        val fields: Map<String, Any?>,
    ) : MobileScopedAction {
        override val capability = MobileCapability.REMINDERS
        override val operation = MobileOperationType.UPDATE
    }

    data class ReminderComplete(
        val id: String,
    ) : MobileScopedAction {
        override val capability = MobileCapability.REMINDERS
        override val operation = MobileOperationType.UPDATE
    }

    data class AlarmCreate(
        val alarm: MobileAction.Alarm,
        val systemClock: Boolean = false,
    ) : MobileScopedAction {
        override val capability = MobileCapability.REMINDERS
        override val operation = MobileOperationType.CREATE
    }

    data class TimerStart(
        val timer: MobileAction.Timer,
    ) : MobileScopedAction {
        override val capability = MobileCapability.REMINDERS
        override val operation = MobileOperationType.CREATE
    }

    data class AlarmCancel(
        val id: String,
    ) : MobileScopedAction {
        override val capability = MobileCapability.REMINDERS
        override val operation = MobileOperationType.DELETE
    }

    data object AlarmsList : MobileScopedAction {
        override val capability = MobileCapability.REMINDERS
        override val operation = MobileOperationType.READ
    }

    data class LocationRead(
        val requestedPrecision: LocationScopePrecision?,
    ) : MobileScopedAction {
        override val capability = MobileCapability.LOCATION
        override val operation = MobileOperationType.READ
    }

    data class ContactsSearch(
        val query: String,
        val limit: Int,
        val fields: Set<String>,
    ) : MobileScopedAction {
        override val capability = MobileCapability.CONTACTS
        override val operation = MobileOperationType.READ
    }

    data class HealthSummary(
        val start: Instant,
        val end: Instant,
        val metrics: Set<String>,
        val interval: String?,
    ) : MobileScopedAction {
        override val capability = MobileCapability.HEALTH
        override val operation = MobileOperationType.READ
    }

    data class HealthLogEntryReview(
        val metric: String,
        val value: Double,
        val date: Instant? = null,
        val food: String? = null,
    )

    data class HealthLog(
        val entries: List<Pair<String, Double>>,
        val date: Instant?,
        val food: String?,
        val entryDetails: List<HealthLogEntryReview> = emptyList(),
    ) : MobileScopedAction {
        override val capability = MobileCapability.HEALTH
        override val operation = MobileOperationType.CREATE
    }

    data class Generic(
        override val capability: MobileCapability,
        override val operation: MobileOperationType,
        val rawOperation: String,
        val arguments: JSONObject,
    ) : MobileScopedAction
}

internal data class ParsedScopedAction(
    val action: MobileScopedAction,
    val requestedCalendarIds: Set<String> = emptySet(),
    val requestedCalendarDetails: CalendarDetailLevel? = null,
    val requestedWindowDays: Double? = null,
    val requestedFields: Set<String> = emptySet(),
    val requestedLocationPrecision: LocationScopePrecision? = null,
    val requestedRecurringReminder: Boolean = false,
    val requestedSystemReminder: Boolean = false,
    val requestedReminderListIds: Set<String> = emptySet(),
    val requestedContactFields: Set<String> = emptySet(),
    val requestedHealthMetrics: Set<String> = emptySet(),
    val substantiveAmbiguity: String? = null,
    val scopeSummary: String = "",
) {
    fun toAccessRequest(
        subject: MobileGrantSubject,
        task: MobileTask,
        nowWallMs: Long,
        taskId: String? = null,
        sessionId: String? = null,
        inForeground: Boolean = true,
        screenUnlocked: Boolean = true,
        osPermissionGranted: Boolean = true,
        osMandatesInteractiveConsent: Boolean = false,
        extraAmbiguity: String? = null,
    ): MobileActionAccessRequest =
        MobileActionAccessRequest(
            subject = subject,
            capability = action.capability,
            operation = action.operation,
            actionName = task.operation,
            requestId = task.id,
            nowWallMs = nowWallMs,
            taskId = taskId,
            sessionId = sessionId,
            requestedCalendarIds = requestedCalendarIds,
            requestedCalendarDetails = requestedCalendarDetails,
            requestedWindowDays = requestedWindowDays,
            requestedFields = requestedFields,
            requestedLocationPrecision = requestedLocationPrecision,
            requestedRecurringReminder = requestedRecurringReminder,
            requestedSystemReminder = requestedSystemReminder,
            requestedReminderListIds = requestedReminderListIds,
            requestedContactFields = requestedContactFields,
            requestedHealthMetrics = requestedHealthMetrics,
            inForeground = inForeground,
            screenUnlocked = screenUnlocked,
            osPermissionGranted = osPermissionGranted,
            osMandatesInteractiveConsent = osMandatesInteractiveConsent,
            substantiveAmbiguity = extraAmbiguity ?: substantiveAmbiguity,
        )
}

private val directionControl = Regex("[\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]")
private val validWeekdays = setOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")

private fun JSONObject.allowed(vararg fields: String) = keys().asSequence().all { it in fields }

private fun JSONObject.input(
    key: String,
    limit: Int,
    default: String? = null,
): String {
    if (!has(key) && default != null) return default
    val value = get(key) as String
    if (value.isEmpty() && default != null) return default
    require(value.length in 1..limit && value.isNotBlank() && directionControl.find(value) == null)
    require(value.none { it.isISOControl() && !(key == "notes" && it == '\n') })
    return value
}

private fun JSONObject.optionalText(
    key: String,
    limit: Int,
    allowNewline: Boolean = false,
): String? {
    if (!has(key) || isNull(key)) return null
    val value = get(key) as String
    if (value.isBlank()) return null
    require(value.length <= limit && directionControl.find(value) == null)
    require(value.none { it.isISOControl() && !(allowNewline && it == '\n') })
    return value
}

private fun JSONObject.instant(key: String): Instant =
    OffsetDateTime.parse(input(key, 64)).toInstant().also {
        require(it.nano % 1_000_000 == 0)
        it.toEpochMilli()
    }

private fun JSONObject.optionalInstant(key: String): Instant? {
    if (!has(key) || isNull(key)) return null
    return instant(key)
}

private fun JSONObject.optionalIntList(key: String): List<Int>? {
    if (!has(key) || isNull(key)) return null
    val arr = getJSONArray(key)
    return List(arr.length()) { idx ->
        val num = (arr.get(idx) as Number).toDouble()
        require(num >= 0.0 && num == num.toInt().toDouble())
        num.toInt()
    }
}

private fun JSONObject.optionalStringList(
    key: String,
    maxItemLen: Int = 300,
): List<String> {
    if (!has(key) || isNull(key)) return emptyList()
    val arr = getJSONArray(key)
    return List(arr.length()) { idx ->
        val item = arr.get(idx) as String
        require(item.length in 1..maxItemLen && item.isNotBlank() && directionControl.find(item) == null)
        require(item.none { it.isISOControl() })
        item
    }
}

/** Only accept recurrence that can be represented by a weekly phone alarm without losing a constraint. */
private fun JSONObject.alarmWeekdays(): Set<String> {
    val listed = optionalStringList("weekdays", 16).map { it.lowercase() }.toSet()
    require(!has("weekdays") || listed.isNotEmpty())
    require(listed.all { it in validWeekdays })
    val rules =
        listOf("recurrence", "rrule")
            .filter { has(it) }
            .map { input(it, 500).trim().uppercase().removePrefix("RRULE:") }
            .distinct()
    if (rules.isEmpty()) return listed
    val rule = rules.single()
    // The calendar parser accepts extra fields and duplicate keys. Do not drop a limit or exception.
    val parts = rule.split(';')
    val keys = parts.map { it.substringBefore('=') }
    require(keys.distinct().size == parts.size && keys.all { it in setOf("FREQ", "BYDAY", "INTERVAL") })
    require(parts.all { field -> field.substringAfter('=').split(',').none { it.isBlank() } })
    val parsed = CalendarRecurrenceRule.parse(rule)
    require(parsed.frequency == CalendarRecurrenceFrequency.WEEKLY && parsed.interval == 1)
    val days = parsed.byDay.map { it.name.lowercase() }.toSet()
    require(listed.isEmpty() || days.isEmpty() || days == listed)
    return days.ifEmpty { listed }.also { require(it.isNotEmpty()) }
}

// CN and SG use the annual tables in DefaultRegionalHolidayCalendar.
internal fun weeklyHolidayYears(region: String): IntRange? =
    when (normalizeHolidayRegion(region)) {
        "CN", "SG" -> 2025..2027
        else -> null
    }

internal fun hasWeeklyHolidayData(
    date: LocalDate,
    region: String,
): Boolean {
    val code = normalizeHolidayRegion(region)
    return SUPPORTED_HOLIDAY_REGIONS.any { it.code == code } && weeklyHolidayYears(code)?.contains(date.year) != false
}

internal fun parseScopedAlarm(
    args: JSONObject,
    now: Instant,
    zone: ZoneId,
): ParsedScopedAction? =
    try {
        require(
            args.allowed(
                "at",
                "time",
                "label",
                "weekdays",
                "rrule",
                "recurrence",
                "skip_holidays",
                "holiday_region",
                "region",
                "system_clock",
                "timezone",
            ),
        )
        require(args.has("at") != args.has("time"))
        val weekdays = args.alarmWeekdays()
        val localTime = if (args.has("time")) args.input("time", 5) else null
        if (weekdays.isNotEmpty()) require(localTime != null)
        val alarmZone = if (args.has("timezone")) ZoneId.of(args.input("timezone", 128)) else zone
        val skipHolidays = if (args.has("skip_holidays")) args.get("skip_holidays") as Boolean else false
        val regions =
            listOf("holiday_region", "region")
                .filter { args.has(it) }
                .map { normalizeHolidayRegion(args.input(it, 64)) }
                .distinct()
        require(regions.size <= 1 && regions.all { code -> SUPPORTED_HOLIDAY_REGIONS.any { it.code == code } })
        require(!skipHolidays || weekdays.isNotEmpty())
        val region = if (skipHolidays) regions.singleOrNull() ?: "CN" else null
        val systemClock = if (args.has("system_clock")) args.get("system_clock") as Boolean else false
        val resolution =
            if (args.has("at")) {
                val instant = args.instant("at")
                require(instant > now)
                LocalAlarmResolution(instant)
            } else if (weekdays.isNotEmpty()) {
                nextWeeklyAlarmInstant(
                    time = requireNotNull(localTime),
                    weekdays = weekdays,
                    after = now,
                    zone = alarmZone,
                    skipHolidays = skipHolidays,
                    holidayRegion = region,
                )
            } else {
                resolveLocalAlarmWithAmbiguity(requireNotNull(localTime), now, alarmZone)
            }
        val label = args.input("label", 200, "定时提醒")
        val alarm =
            MobileAction.Alarm(
                whenDue = resolution.instant,
                label = label,
                weekdays = weekdays,
                skipHolidays = skipHolidays,
                holidayRegion = region,
                localTime = localTime,
                zoneId = if (localTime != null) alarmZone.id else null,
            )
        ParsedScopedAction(
            action = MobileScopedAction.AlarmCreate(alarm, systemClock),
            requestedRecurringReminder = weekdays.isNotEmpty(),
            requestedSystemReminder = systemClock,
            substantiveAmbiguity = resolution.ambiguity,
            scopeSummary = "设置提醒「$label」",
        )
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: JSONException) {
        null
    } catch (_: RuntimeException) {
        null
    }

internal data class LocalAlarmResolution(
    val instant: Instant,
    val ambiguity: String? = null,
)

private fun weekdayTokenToDayOfWeek(token: String): DayOfWeek? =
    when (token.trim().lowercase()) {
        "monday" -> DayOfWeek.MONDAY
        "tuesday" -> DayOfWeek.TUESDAY
        "wednesday" -> DayOfWeek.WEDNESDAY
        "thursday" -> DayOfWeek.THURSDAY
        "friday" -> DayOfWeek.FRIDAY
        "saturday" -> DayOfWeek.SATURDAY
        "sunday" -> DayOfWeek.SUNDAY
        else -> null
    }

internal fun nextWeeklyAlarmInstant(
    time: String,
    weekdays: Set<String>,
    after: Instant,
    zone: ZoneId,
    skipHolidays: Boolean = false,
    holidayRegion: String? = null,
    holidayCalendar: RegionalHolidayCalendar = DefaultRegionalHolidayCalendar(),
): LocalAlarmResolution {
    require(time.matches(Regex("[0-2][0-9]:[0-5][0-9]")))
    val days = weekdays.map { requireNotNull(weekdayTokenToDayOfWeek(it)) }.toSet()
    require(days.isNotEmpty()) { "At least one valid weekday is required" }
    val clock = LocalTime.parse(time)
    val region = normalizeHolidayRegion(holidayRegion ?: "CN")
    val candidateDate = after.atZone(zone).toLocalDate()
    val maxLookahead = if (skipHolidays) 366 else 8
    for (offset in 0..maxLookahead) {
        val date = candidateDate.plusDays(offset.toLong())
        if (date.dayOfWeek !in days) continue
        val candidate = resolveAlarmMinute(date.atTime(clock), zone)
        // During a fall-back the first occurrence can be past even when the clock reads an earlier minute.
        if (candidate.instant <= after) continue
        if (skipHolidays) {
            if (holidayCalendar is DefaultRegionalHolidayCalendar && !hasWeeklyHolidayData(date, region)) {
                // An explicit override or imported entry is authoritative for that date only.
                require(!holidayCalendar.evaluateDay(date, region).source.startsWith("builtin:"))
            }
            if (holidayCalendar.isHoliday(date, region)) continue
        }
        return candidate
    }
    throw IllegalArgumentException("No matching future weekday found for alarm")
}

private fun resolveAlarmMinute(
    local: LocalDateTime,
    zone: ZoneId,
    oneShotAfter: Instant? = null,
): LocalAlarmResolution {
    val time = local.toLocalTime()
    val offsets = zone.rules.getValidOffsets(local)
    return when (offsets.size) {
        1 -> LocalAlarmResolution(local.toInstant(offsets.single()))
        0 -> {
            val transition = zone.rules.getTransition(local)
            val shifted = transition?.instant ?: local.atZone(zone).toInstant()
            LocalAlarmResolution(
                shifted,
                "当地时间 $time 在时区 ${zone.id} 因夏令时切换被跳过，需确认实际提醒时刻。",
            )
        }
        else -> {
            // Weekly alarms ring only once per date. A new one-shot can still use a later occurrence after review.
            val offset = offsets.firstOrNull { oneShotAfter == null || local.toInstant(it) > oneShotAfter } ?: offsets.first()
            LocalAlarmResolution(
                local.toInstant(offset),
                "当地时间 $time 在时区 ${zone.id} 因夏令时回拨出现两次，需确认具体时刻。",
            )
        }
    }
}

private fun resolveLocalAlarmWithAmbiguity(
    time: String,
    now: Instant,
    zone: ZoneId,
): LocalAlarmResolution {
    require(time.matches(Regex("[0-2][0-9]:[0-5][0-9]")))
    val local = now.atZone(zone).toLocalDate().atTime(LocalTime.parse(time))
    val today = resolveAlarmMinute(local, zone, oneShotAfter = now)
    if (today.instant > now) return today
    return resolveAlarmMinute(local.plusDays(1), zone, oneShotAfter = now).also { require(it.instant > now) }
}

/** Legacy strict parser kept for existing single-scope v1 callers and regression tests. */
internal fun MobileTask.action(
    grant: MobileActionGrant,
    alias: String?,
    now: Instant,
    zone: ZoneId,
): MobileAction? =
    runCatching {
        val args = arguments
        if (grant == MobileActionGrant.Calendar) {
            require(operation == "calendar.create" && alias != null && alias.isNotBlank())
            require(args.allowed("calendar_id", "title", "start", "end", "notes"))
            require(!args.has("calendar_id") || args.opt("calendar_id") == alias)
            val start = args.instant("start")
            val end = args.instant("end")
            require(start < end && end > now && end <= start.plusSeconds(31L * 86_400L))
            MobileAction.Event(
                args.input("title", 200),
                start,
                end,
                args.input("notes", 1200, "").ifBlank {
                    null
                },
            )
        } else {
            require(alias == null)
            when (operation) {
                "timers.start" -> {
                    require(args.allowed("duration_seconds", "label"))
                    val seconds = (args.get("duration_seconds") as Number).toDouble()
                    require(seconds in 1.0..86_400.0 && seconds == seconds.toLong().toDouble())
                    MobileAction.Timer(seconds.toLong(), args.input("label", 100, "倒计时"))
                }
                "alarms.create" -> {
                    require(
                        args.allowed("at", "time", "label") && args.has("at") != args.has("time"),
                    )
                    val target =
                        if (args.has("at")) {
                            args.instant("at")
                        } else {
                            val resolution = resolveLocalAlarmWithAmbiguity(args.input("time", 5), now, zone)
                            // The strict parser cannot present a choice of offsets. Require an explicit "at".
                            require(resolution.ambiguity == null)
                            resolution.instant
                        }
                    require(target > now)
                    MobileAction.Alarm(target, args.input("label", 100, "定时提醒"))
                }
                "alarms.cancel" -> {
                    require(args.allowed("id"))
                    val id = args.input("id", 36)
                    require(UUID.fromString(id).toString() == id)
                    MobileAction.Cancel(id)
                }
                "alarms.list" -> {
                    require(args.length() == 0)
                    MobileAction.ListReminders
                }
                else -> error("unsupported")
            }
        }
    }.getOrNull()

/**
 * V.2 scoped parser supporting full calendar CRUD, multi-calendar reads, full fields,
 * recurring alarms, reminders, location, contacts, and health without artificial client caps.
 */
internal fun MobileTask.parseScopedAction(
    now: Instant,
    zone: ZoneId,
    defaultCalendarDetail: CalendarDetailLevel? = null,
    defaultLocationPrecision: LocationScopePrecision? = null,
): ParsedScopedAction? =
    try {
        val args = arguments
        when (operation) {
            "calendar.events", "calendar.list" -> {
                val start = args.instant("start")
                val end = args.instant("end")
                require(start < end)
                val calIds = args.optionalStringList("calendar_ids").toSet()
                val detail =
                    when (args.optString("detail_level").ifBlank { args.optString("coverage") }) {
                        "busy_only" -> CalendarDetailLevel.BUSY_ONLY
                        "full_details", "full" -> CalendarDetailLevel.FULL_DETAILS
                        else ->
                            if (args.has("include_details")) {
                                if (args.getBoolean("include_details")) {
                                    CalendarDetailLevel.FULL_DETAILS
                                } else {
                                    CalendarDetailLevel.BUSY_ONLY
                                }
                            } else {
                                defaultCalendarDetail
                            }
                    }
                val query = args.optionalText("query", 200)
                val windowDays = (end.toEpochMilli() - start.toEpochMilli()) / 86_400_000.0
                val detailLabel = detail?.label ?: "按授权详情级别"
                ParsedScopedAction(
                    action = MobileScopedAction.CalendarRead(calIds, start, end, detail, query),
                    requestedCalendarIds = calIds,
                    requestedCalendarDetails = detail,
                    requestedWindowDays = windowDays,
                    scopeSummary =
                        if (calIds.isEmpty()) "全部已授权日历 · $detailLabel" else "${calIds.joinToString(", ")} · $detailLabel",
                )
            }
            "calendar.create" -> {
                val parsed = parseCalendarCreateArguments(args)
                val allKeys = args.keys().asSequence().toSet()
                val windowDays = (parsed.end.toEpochMilli() - parsed.start.toEpochMilli()) / 86_400_000.0
                val event =
                    MobileAction.Event(
                        title = parsed.title,
                        start = parsed.start,
                        end = parsed.end,
                        notes = parsed.notes,
                        calendarId = parsed.requestedCalendarId,
                    )
                ParsedScopedAction(
                    action = MobileScopedAction.CalendarCreate(event, allKeys),
                    requestedCalendarIds = setOfNotNull(parsed.requestedCalendarId),
                    requestedWindowDays = windowDays,
                    requestedFields = allKeys,
                    scopeSummary = "创建日程「${parsed.title}」",
                )
            }
            "reminders.list" -> {
                val status = args.optionalText("status", 32)
                val query = args.optionalText("query", 200)
                val listIds = args.optionalStringList("list_ids", 256).toSet()
                val limit = if (args.has("limit") && !args.isNull("limit")) args.getInt("limit").also { require(it > 0) } else null
                val offset = if (args.has("offset") && !args.isNull("offset")) args.getInt("offset").also { require(it >= 0) } else null
                ParsedScopedAction(
                    action = MobileScopedAction.RemindersList(status, query, listIds, limit, offset),
                    requestedReminderListIds = listIds,
                    scopeSummary = "读取提醒列表",
                )
            }
            "reminders.create" -> {
                val title = args.input("title", 1000)
                val due = args.optionalInstant("due")
                val dueDate = args.optionalText("due_date", 32)
                val notes = args.optionalText("notes", 4000, allowNewline = true)
                val listId = args.optionalText("list_id", 256) ?: args.optionalText("list", 300)
                val priority = args.optionalText("priority", 32)
                val recurrenceObj = args.optJSONObject("recurrence")
                val recurrence =
                    recurrenceObj?.toString()
                        ?: args.optionalText("recurrence", 500)
                        ?: args.optionalText("rrule", 500)
                val skipHolidays =
                    args.optBoolean("skip_holidays", false) ||
                        recurrenceObj?.optBoolean("skip_holidays", false) == true
                val holidayRegion =
                    args.optionalText("holiday_region", 64)
                        ?: recurrenceObj?.optionalText("holiday_region", 64)
                ParsedScopedAction(
                    action =
                        MobileScopedAction.ReminderCreate(
                            title = title,
                            due = due,
                            dueDate = dueDate,
                            notes = notes,
                            listId = listId,
                            priority = priority,
                            recurrenceRule = recurrence,
                            skipHolidays = skipHolidays,
                            holidayRegion = holidayRegion,
                            recurrenceJson = recurrenceObj,
                        ),
                    requestedRecurringReminder = recurrence != null,
                    requestedReminderListIds = setOfNotNull(listId),
                    scopeSummary = "创建提醒「$title」",
                )
            }
            "reminders.update" -> {
                val id = args.input("id", 256)
                val fields = linkedMapOf<String, Any?>()
                args.keys().forEach { key -> if (key != "id") fields[key] = args.opt(key) }
                require(fields.isNotEmpty())
                val listId = args.optionalText("list_id", 256) ?: args.optionalText("list", 300)
                val hasRecurring = args.has("recurrence") && !args.isNull("recurrence")
                ParsedScopedAction(
                    action = MobileScopedAction.ReminderUpdate(id, fields),
                    requestedRecurringReminder = hasRecurring,
                    requestedReminderListIds = setOfNotNull(listId),
                    scopeSummary = "修改提醒 #$id",
                )
            }
            "reminders.complete" -> {
                val id = args.input("id", 256)
                ParsedScopedAction(
                    action = MobileScopedAction.ReminderComplete(id),
                    scopeSummary = "完成提醒 #$id",
                )
            }
            "timers.start" -> {
                val seconds = (args.get("duration_seconds") as Number).toDouble()
                require(seconds >= 1.0 && seconds.isFinite() && seconds == seconds.toLong().toDouble())
                val label = args.input("label", 200, "倒计时")
                ParsedScopedAction(
                    action = MobileScopedAction.TimerStart(MobileAction.Timer(seconds.toLong(), label)),
                    scopeSummary = "倒计时「$label」(${seconds.toLong()}秒)",
                )
            }
            "alarms.create" -> parseScopedAlarm(args, now, zone)
            "alarms.cancel" -> {
                val id = args.input("id", 128).trim()
                ParsedScopedAction(
                    action = MobileScopedAction.AlarmCancel(id),
                    scopeSummary = "取消提醒 #$id",
                )
            }
            "alarms.list" ->
                ParsedScopedAction(
                    action = MobileScopedAction.AlarmsList,
                    scopeSummary = "查看提醒与倒计时列表",
                )
            "location.current" -> {
                val precision =
                    when (args.optString("precision").lowercase()) {
                        "city", "approximate", "coarse" -> LocationScopePrecision.APPROXIMATE
                        "precise", "fine", "exact" -> LocationScopePrecision.PRECISE
                        else -> defaultLocationPrecision
                    }
                ParsedScopedAction(
                    action = MobileScopedAction.LocationRead(precision),
                    requestedLocationPrecision = precision,
                    scopeSummary = "读取位置 · ${precision?.label ?: "按授权精度"}",
                )
            }
            "contacts.search" -> {
                val query = args.input("query", 200)
                val limit = if (args.has("limit") && !args.isNull("limit")) args.getInt("limit").also { require(it > 0) } else 5
                val fields = args.optionalStringList("fields", 32).toSet()
                ParsedScopedAction(
                    action = MobileScopedAction.ContactsSearch(query, limit, fields),
                    requestedContactFields = fields,
                    scopeSummary = "搜索联系人「$query」",
                )
            }
            "health.summary" -> {
                val start = args.instant("start")
                val end = args.instant("end")
                require(start < end)
                val metrics = args.optionalStringList("metrics", 64).toSet()
                val interval = args.optionalText("interval", 16)
                ParsedScopedAction(
                    action = MobileScopedAction.HealthSummary(start, end, metrics, interval),
                    requestedHealthMetrics = metrics,
                    scopeSummary = "读取健康汇总",
                )
            }
            "health.log" -> {
                val arr = args.getJSONArray("entries")
                require(arr.length() > 0)
                val entries =
                    List(arr.length()) { idx ->
                        val row = arr.getJSONObject(idx)
                        val metric = row.input("metric", 64)
                        val value = (row.get("value") as Number).toDouble()
                        require(value.isFinite() && value > 0.0)
                        metric to value
                    }
                val date = args.optionalInstant("date")
                val food = args.optionalText("food", 300)
                val entryDetails =
                    List(arr.length()) { idx ->
                        val row = arr.getJSONObject(idx)
                        val metric = row.input("metric", 64)
                        val value = (row.get("value") as Number).toDouble()
                        MobileScopedAction.HealthLogEntryReview(
                            metric = metric,
                            value = value,
                            date = row.optionalInstant("date") ?: date,
                            food = row.optionalText("food", 300) ?: food,
                        )
                    }
                ParsedScopedAction(
                    action = MobileScopedAction.HealthLog(entries, date, food, entryDetails),
                    requestedHealthMetrics = entries.mapTo(linkedSetOf()) { it.first },
                    scopeSummary = "记录健康数据（${entries.size} 项）",
                )
            }
            else -> null
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

internal class MobileActionReview(
    val title: String,
    val details: String,
    val deadline: Long,
    val reason: ConfirmationReason? = null,
    val calendarTargets: List<MobileCalendarTargetOption> = emptyList(),
    val preselectedCalendarId: String? = null,
    val baseDetailsWithoutTarget: String? = null,
)

internal fun MobileAction.review(
    scope: MobileActionScope,
    zone: ZoneId,
    deadline: Long,
    existing: String?,
    existingWeekdays: List<String> = emptyList(),
): MobileActionReview? {
    val fmt = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss XXX").withZone(zone)

    fun display(instant: Instant) =
        if (instant.nano == 0) {
            fmt.format(instant)
        } else {
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS XXX").withZone(zone).format(instant)
        }
    val whenText = "时区 · ${zone.id}"
    return when (this) {
        is MobileAction.Event ->
            MobileActionReview(
                "添加这条日程？",
                "目标日历 · ${scope.calendar?.label ?: return null}\n$whenText" +
                    "\n${display(start)}\n至 ${display(end)}" +
                    "\n标题 · $title" + (notes?.let { "\n备注 · $it" } ?: "") +
                    "\n\n日历可能会同步到其他设备。仅向 Bot 回报是否写入和请求的时间。",
                deadline,
            )
        is MobileAction.Timer ->
            MobileActionReview(
                "开始本应用倒计时？",
                "$label\n确认后开始 · $seconds 秒\n$whenText\n结束时发送应用通知。",
                deadline,
            )
        is MobileAction.Alarm -> {
            val zhDays = formatWeekdaysZh(weekdays)
            val repeatText =
                if (zhDays.isNotEmpty()) {
                    "每${zhDays.joinToString("、")}${localTime?.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()} 重复提醒"
                } else {
                    "仅提醒一次"
                }
            MobileActionReview(
                if (zhDays.isNotEmpty()) "设置重复应用提醒？" else "设置本应用提醒？",
                "$label\n首次提醒 · ${display(whenDue)}\n$whenText\n$repeatText\n通知方式 · 本应用通知（不更改系统闹钟）",
                deadline,
            )
        }
        is MobileAction.Cancel -> {
            val isRecurring = existingWeekdays.any { it.isNotBlank() }
            MobileActionReview(
                if (isRecurring) "取消整组重复提醒？" else "取消这条提醒？",
                existing ?: return null,
                deadline,
            )
        }
        MobileAction.ListReminders ->
            MobileActionReview(
                "共享这些应用提醒？",
                "仅发送此 Bot 在本应用设置的提醒编号、标题和时间。\n${existing ?: "暂无提醒"}",
                deadline,
            )
    }
}

internal fun MobileScopedAction.review(
    zone: ZoneId,
    deadline: Long,
    reason: ConfirmationReason,
    reasonDetail: String,
    existing: String?,
    existingWeekdays: List<String> = emptyList(),
    locale: HermesLocale = HermesLocale.ZH_CN,
    resources: Resources,
): MobileActionReview {
    val fmt = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss XXX").withZone(zone)

    fun display(instant: Instant) = fmt.format(instant)
    val header = "确认原因 · $reasonDetail\n时区 · ${zone.id}"
    return when (this) {
        is MobileScopedAction.CalendarRead ->
            MobileActionReview(
                "读取日历日程？",
                "$header\n范围 · ${display(start)} 至 ${display(end)}\n内容 · ${detailLevel?.label ?: "按授权详情级别"}",
                deadline,
                reason,
            )
        is MobileScopedAction.CalendarCreate ->
            MobileActionReview(
                "创建日程？",
                "$header\n标题 · ${event.title}\n${display(event.start)} 至 ${display(event.end)}" +
                    (event.notes?.let { "\n备注 · $it" } ?: "") +
                    (existing?.takeIf { it.isNotBlank() }?.let { "\n$it" } ?: ""),
                deadline,
                reason,
            )
        is MobileScopedAction.RemindersList ->
            MobileActionReview("读取提醒事项？", "$header\n${existing ?: "按当前筛选条件返回提醒列表"}", deadline, reason)
        is MobileScopedAction.ReminderCreate ->
            MobileActionReview("创建提醒事项？", "$header\n标题 · $title", deadline, reason)
        is MobileScopedAction.ReminderUpdate -> {
            val changes =
                fields.entries.joinToString("\n") { (key, value) ->
                    val rendered =
                        when {
                            value == null || value === JSONObject.NULL -> "清除"
                            key == "clear_due" && value == true -> "清除"
                            else -> value.toString()
                        }
                    "• $key -> $rendered"
                }
            val existingLine = existing?.takeIf { it.isNotBlank() }?.let { "\n原提醒 · $it" }.orEmpty()
            MobileActionReview(
                "修改提醒事项？",
                "$header\n编号 · $id$existingLine\n变更内容：\n$changes",
                deadline,
                reason,
            )
        }
        is MobileScopedAction.ReminderComplete ->
            MobileActionReview("标记提醒完成？", "$header\n编号 · $id", deadline, reason)
        is MobileScopedAction.AlarmCreate -> {
            val zhDays = formatWeekdaysZh(alarm.weekdays)
            val repeatLine =
                if (zhDays.isNotEmpty()) {
                    "\n重复 · 每${zhDays.joinToString("、")}${alarm.localTime?.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()}"
                } else {
                    "\n频次 · 单次提醒"
                }
            val holidayLine =
                if (alarm.skipHolidays) {
                    val region = alarm.holidayRegion ?: "CN"
                    val through = weeklyHolidayYears(region)?.let { "（年表至 ${it.last} 年，超出后暂停）" }.orEmpty()
                    "\n节假日 · 跳过（$region）法定节假日$through"
                } else {
                    ""
                }
            MobileActionReview(
                if (zhDays.isNotEmpty()) "设置重复定时提醒？" else "设置定时提醒？",
                "$header\n${alarm.label}\n首次提醒 · ${display(alarm.whenDue)}" +
                    repeatLine +
                    (if (zhDays.isNotEmpty()) alarm.zoneId?.let { " · $it" }.orEmpty() else "") +
                    holidayLine +
                    "\n通知方式 · 本应用通知（不更改系统闹钟）",
                deadline,
                reason,
            )
        }
        is MobileScopedAction.TimerStart ->
            MobileActionReview("开始倒计时？", "$header\n${timer.label} · ${timer.seconds} 秒", deadline, reason)
        is MobileScopedAction.AlarmCancel -> {
            val isRecurring = existingWeekdays.any { it.isNotBlank() }
            MobileActionReview(
                if (isRecurring) "取消整组重复提醒？" else "取消提醒？",
                "$header\n${existing ?: id}",
                deadline,
                reason,
            )
        }
        MobileScopedAction.AlarmsList ->
            MobileActionReview("读取提醒列表？", "$header\n${existing ?: "暂无提醒"}", deadline, reason)
        is MobileScopedAction.LocationRead ->
            MobileActionReview("共享当前位置？", "$header\n精度 · ${requestedPrecision?.label ?: "按授权精度"}", deadline, reason)
        is MobileScopedAction.ContactsSearch -> {
            val summary =
                existing?.takeIf { it.isNotBlank() }
                    ?: formatContactSearchSummary(limit, fields, locale, resources)
            MobileActionReview(
                "查询联系人？",
                "$header\n关键词 · $query\n返回范围 · $summary",
                deadline,
                reason,
            )
        }
        is MobileScopedAction.HealthSummary ->
            MobileActionReview(
                "读取健康数据？",
                "$header\n范围 · ${display(start)} 至 ${display(end)}\n" +
                    "指标 · ${
                        existing?.takeIf { it.isNotBlank() }
                            ?: formatHealthMetricsSummary(metrics, locale, resources)
                    }",
                deadline,
                reason,
            )
        is MobileScopedAction.HealthLog -> {
            val rows =
                if (entryDetails.isNotEmpty()) {
                    entryDetails
                } else {
                    entries.map { (metric, value) ->
                        MobileScopedAction.HealthLogEntryReview(metric, value, date, food)
                    }
                }
            val formatted =
                rows.joinToString("\n") { entry ->
                    val unit = healthMetricUnit(entry.metric)?.let { " $it" }.orEmpty()
                    val whenLabel = entry.date?.let(::display) ?: "当前时间"
                    val foodSuffix =
                        entry.food
                            ?.takeIf { it.isNotBlank() }
                            ?.let { " · 食物 $it" }
                            .orEmpty()
                    "• ${entry.metric}：${entry.value}$unit（$whenLabel$foodSuffix）"
                }
            MobileActionReview(
                "写入健康记录？",
                "$header\n条目：\n$formatted",
                deadline,
                reason,
            )
        }
        is MobileScopedAction.Generic ->
            MobileActionReview(
                "确认执行 ${capability.label} 操作？",
                "$header\n操作 · $rawOperation",
                deadline,
                reason,
            )
    }
}

internal data class MobileActionDescription(
    val summary: String?,
    val weekdays: List<String> = emptyList(),
)

internal interface MobileActionDevice {
    fun permitted(): Boolean

    suspend fun describe(
        action: MobileAction,
        zone: ZoneId,
    ): String?

    suspend fun describeWeekdays(action: MobileAction): List<String> = emptyList()

    suspend fun describeSnapshot(
        action: MobileAction,
        zone: ZoneId,
    ): MobileActionDescription =
        MobileActionDescription(
            summary = describe(action, zone),
            weekdays = if (action is MobileAction.Cancel) describeWeekdays(action) else emptyList(),
        )

    suspend fun reserve(task: MobileTask): Boolean

    suspend fun execute(
        action: MobileAction,
        zone: ZoneId,
        shown: String?,
        verify: () -> Unit,
    ): JSONObject
}

internal class MobileActionFlow(
    private val scope: MobileActionScope,
    private val device: MobileActionDevice,
    private val confirm: suspend (MobileActionReview) -> Boolean,
    private val millis: () -> Long,
    private val now: () -> Instant = Instant::now,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val expires: Long = Long.MAX_VALUE,
    private val policyEngine: MobileGrantPolicyEngine? = null,
    private val subject: MobileGrantSubject? = null,
    private val coordinator: MobileExecutionCoordinator? = null,
    private val inForeground: () -> Boolean = { true },
    private val screenUnlocked: () -> Boolean = { true },
    private val taskId: () -> String? = { null },
    private val sessionId: () -> String? = { null },
    private val confirmationBudgetMillis: Long = 25_000L,
    private val osMandatesInteractiveConsent: (MobileAction) -> Boolean = { false },
    private val substantiveAmbiguity: (MobileAction) -> String? = { null },
) {
    suspend fun process(
        task: MobileTask,
        alias: String?,
        started: Long,
        access: () -> Unit,
        verifyRemote: suspend () -> Unit,
    ): JSONObject {
        val currentZone = zone()
        val owner = currentCoroutineContext()
        val nowInstant = now()
        val nowWallMs = nowInstant.toEpochMilli()

        fun reject(reason: String) = mobileResult("unavailable").put("error", reason)

        owner.ensureActive()
        access()

        val engine = policyEngine
        val activeSubject = subject
        val legacyDeadline = minOf(started + confirmationBudgetMillis, expires)

        fun withinLifetime(enforceDecisionDeadline: Boolean): Boolean {
            val currentMillis = millis()
            val ceiling = if (enforceDecisionDeadline) legacyDeadline else expires
            return device.permitted() &&
                currentMillis >= started &&
                currentMillis < ceiling &&
                zone() == currentZone &&
                task.expiresAt.isFinite() &&
                now().toEpochMilli() < task.expiresAt * 1000
        }

        if (engine == null || activeSubject == null) {
            fun checkAccess() {
                owner.ensureActive()
                access()
                check(withinLifetime(enforceDecisionDeadline = true))
            }
            if (!withinLifetime(enforceDecisionDeadline = true)) return reject("请求已过期或系统权限不可用")
            val action =
                task.action(scope.grant, alias, nowInstant, currentZone)
                    ?: return reject("请求超出本次选择的范围。仅支持单条日程、单次提醒和整数秒倒计时")
            val snapshot =
                try {
                    device.describeSnapshot(action, currentZone)
                } catch (refusal: PreWriteRefusalException) {
                    return reject(refusal.message ?: REMINDER_CHECK_UNAVAILABLE)
                }
            val shown = snapshot.summary
            val existingWeekdays = snapshot.weekdays
            checkAccess()
            val review =
                action.review(scope, currentZone, legacyDeadline, shown, existingWeekdays)
                    ?: return reject("没有找到此 Bot 的提醒")
            val budget = legacyDeadline - millis()
            if (budget < 1000 || withTimeoutOrNull(budget) { confirm(review) } != true || !withinLifetime(true)) {
                return reject("未获得本次确认")
            }
            checkAccess()
            verifyRemote()
            checkAccess()
            if (action != MobileAction.ListReminders && !device.reserve(task)) {
                return reject("此请求已处理或结果待核对，未重复执行")
            }
            checkAccess()
            return try {
                val data = device.execute(action, currentZone, shown, ::checkAccess)
                owner.ensureActive()
                access()
                mobileResult("succeeded").put("data", data)
            } catch (stop: CancellationException) {
                throw stop
            } catch (refusal: PreWriteRefusalException) {
                reject(refusal.message ?: REMINDER_CHECK_UNAVAILABLE)
            } catch (_: Exception) {
                mobileResult("failed").put("error", "操作结果未确认，设备上可能已有变化")
            }
        }

        val action =
            task.action(scope.grant, alias, nowInstant, currentZone)
                ?: return reject("请求参数无效或不支持当前操作")
        val capability =
            if (scope.grant == MobileActionGrant.Calendar) MobileCapability.CALENDAR else MobileCapability.REMINDERS
        val operation =
            when (action) {
                is MobileAction.Event, is MobileAction.Timer, is MobileAction.Alarm -> MobileOperationType.CREATE
                is MobileAction.Cancel -> MobileOperationType.DELETE
                MobileAction.ListReminders -> MobileOperationType.READ
            }
        val request =
            MobileActionAccessRequest(
                subject = activeSubject,
                capability = capability,
                operation = operation,
                actionName = task.operation,
                requestId = task.id,
                nowWallMs = nowWallMs,
                taskId = taskId(),
                sessionId = sessionId(),
                requestedCalendarIds = setOfNotNull(alias),
                inForeground = inForeground(),
                screenUnlocked = screenUnlocked(),
                osPermissionGranted = device.permitted(),
                osMandatesInteractiveConsent = osMandatesInteractiveConsent(action),
                substantiveAmbiguity = substantiveAmbiguity(action),
            )
        val decision = engine.evaluate(request)
        if (decision is MobileGrantDecision.Deny) {
            coordinator?.recordStandalone(
                request = request,
                grantId = null,
                autonomous = false,
                scopeSummary = scope.label,
                status =
                    if (decision.reason == DenialReason.REVOKED) {
                        MobileExecutionStatus.CANCELLED_BY_REVOCATION
                    } else {
                        MobileExecutionStatus.DENIED
                    },
                error = decision.detail,
            )
            return reject(decision.detail)
        }

        val activeCapRequiresConfirmation = coordinator?.hasSessionCapRequiringConfirmation(activeSubject) == true
        val autonomous = decision is MobileGrantDecision.AllowAutonomous && !activeCapRequiresConfirmation
        val matchedGrant =
            when (decision) {
                is MobileGrantDecision.AllowAutonomous -> decision.grant
                is MobileGrantDecision.RequireConfirmation -> decision.grant
            }
        val job = owner[Job]
        val handle =
            coordinator?.begin(
                request = request,
                grant = matchedGrant,
                autonomous = autonomous,
                scopeSummary = scope.label,
                initialStatus =
                    if (autonomous) MobileExecutionStatus.RUNNING else MobileExecutionStatus.AWAITING_CONFIRMATION,
                expectedSubjectGeneration =
                    if (decision is MobileGrantDecision.AllowAutonomous) decision.subjectGeneration else null,
                expectedCapabilityGeneration =
                    if (decision is MobileGrantDecision.AllowAutonomous) decision.generation else null,
                expectedGrant = matchedGrant,
                onCancel = { job?.cancel(CancellationException("revoked")) },
            )
        if (coordinator != null && handle == null) {
            return reject("授权已撤销，操作已停止")
        }

        fun checkPolicyAccess(enforceDecisionDeadline: Boolean) {
            owner.ensureActive()
            access()
            if (handle != null && coordinator?.isHandleValid(handle, now().toEpochMilli()) != true) {
                throw CancellationException("revoked")
            }
            check(withinLifetime(enforceDecisionDeadline))
        }

        try {
            checkPolicyAccess(enforceDecisionDeadline = !autonomous)
            val snapshot = device.describeSnapshot(action, currentZone)
            val shown = snapshot.summary
            val existingWeekdays = snapshot.weekdays
            checkPolicyAccess(enforceDecisionDeadline = !autonomous)
            if (!autonomous) {
                val review =
                    action.review(scope, currentZone, legacyDeadline, shown, existingWeekdays)
                        ?: run {
                            handle?.let { coordinator?.completeFailed(it, "没有找到此 Bot 的提醒", MobileExecutionStatus.FAILED) }
                            return reject("没有找到此 Bot 的提醒")
                        }
                val budget = legacyDeadline - millis()
                if (budget < 1000 || withTimeoutOrNull(budget) { confirm(review) } != true || !withinLifetime(true)) {
                    handle?.let { coordinator?.completeFailed(it, "未获得本次确认", MobileExecutionStatus.DENIED) }
                    return reject("未获得本次确认")
                }
                if (handle != null && coordinator?.markRunning(handle) != true) {
                    return reject("授权已撤销，操作已停止")
                }
            }
            checkPolicyAccess(enforceDecisionDeadline = !autonomous)
            verifyRemote()
            checkPolicyAccess(enforceDecisionDeadline = !autonomous)
            val activeCoordinator = coordinator
            if (handle != null && activeCoordinator != null && !activeCoordinator.consumeOnceGrantIfNeeded(handle, now().toEpochMilli())) {
                activeCoordinator.completeFailed(handle, "单次授权已使用或已撤销", MobileExecutionStatus.CANCELLED_BY_REVOCATION)
                return reject("单次授权已使用或已撤销")
            }
            checkPolicyAccess(enforceDecisionDeadline = !autonomous)
            if (operation.isMutating && !device.reserve(task)) {
                handle?.let { coordinator?.completeFailed(it, "此请求已处理或结果待核对", MobileExecutionStatus.FAILED) }
                return reject("此请求已处理或结果待核对，未重复执行")
            }
            checkPolicyAccess(enforceDecisionDeadline = !autonomous)
            val data = device.execute(action, currentZone, shown) { checkPolicyAccess(!autonomous) }
            owner.ensureActive()
            access()
            if (handle != null && coordinator?.isHandleValid(handle, now().toEpochMilli()) != true) {
                throw CancellationException("revoked")
            }
            handle?.let { coordinator?.completeSucceeded(it, "已执行 ${task.operation}", now().toEpochMilli()) }
            return mobileResult("succeeded").put("data", data)
        } catch (stop: CancellationException) {
            if (handle != null && !handle.isCancelled) {
                coordinator?.completeFailed(handle, "操作已取消", MobileExecutionStatus.CANCELLED_BY_USER, now().toEpochMilli())
            }
            throw stop
        } catch (refusal: PreWriteRefusalException) {
            val reason = refusal.message ?: REMINDER_CHECK_UNAVAILABLE
            handle?.let { coordinator?.completeFailed(it, reason, MobileExecutionStatus.DENIED, now().toEpochMilli()) }
            return reject(reason)
        } catch (_: Exception) {
            handle?.let {
                coordinator?.completeFailed(it, "操作结果未确认，设备上可能已有变化", MobileExecutionStatus.FAILED, now().toEpochMilli())
            }
            return mobileResult("failed").put("error", "操作结果未确认，设备上可能已有变化")
        }
    }
}
