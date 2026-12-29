package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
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
internal fun formatContactSearchSummaryZh(
    limit: Int,
    requestedFields: Set<String>,
    grantFields: Set<String>? = null,
): String {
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
            ).map(::contactFieldLabelZh)
            .distinct()
    val fields = listOf("姓名") + extraLabels
    val fieldSummary =
        when (fields.size) {
            1 -> fields.single()
            2 -> "${fields[0]}和${fields[1]}"
            else -> fields.dropLast(1).joinToString("、") + "和" + fields.last()
        }
    return "最多 $limit 人，$fieldSummary"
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
): String {
    val label = row.optString("label").ifBlank { "提醒" }
    val rawFireAt = row.optString("fire_at")
    val formattedTime =
        runCatching {
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm XXX").withZone(zone).format(Instant.parse(rawFireAt))
        }.getOrDefault(rawFireAt)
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
        } else {
            "（单次提醒）"
        }
    return "$label · $formattedTime$suffix"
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

    data class CalendarUpdate(
        val eventId: String,
        val calendarId: String?,
        val title: String?,
        val start: Instant?,
        val end: Instant?,
        val notes: String?,
        val location: String?,
        val allDay: Boolean?,
        val recurrenceRule: String?,
        val reminderMinutes: List<Int>?,
        val requestedFields: Set<String>,
        val extraFields: Map<String, Any?> = emptyMap(),
    ) : MobileScopedAction {
        override val capability = MobileCapability.CALENDAR
        override val operation = MobileOperationType.UPDATE
    }

    data class CalendarDelete(
        val eventId: String,
        val calendarId: String?,
        val deleteSeries: Boolean = false,
    ) : MobileScopedAction {
        override val capability = MobileCapability.CALENDAR
        override val operation = MobileOperationType.DELETE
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

    data class ReminderDelete(
        val id: String,
    ) : MobileScopedAction {
        override val capability = MobileCapability.REMINDERS
        override val operation = MobileOperationType.DELETE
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

internal data class LocalAlarmResolution(
    val instant: Instant,
    val ambiguity: String? = null,
)

private fun localAlarm(
    time: String,
    now: Instant,
    zone: ZoneId,
): Instant {
    require(time.matches(Regex("[0-2][0-9]:[0-5][0-9]")))
    val clock = LocalTime.parse(time)
    val phone = now.atZone(zone)
    val date =
        if (clock > phone.toLocalTime()) {
            phone.toLocalDate()
        } else {
            phone.toLocalDate().plusDays(1)
        }
    val local = date.atTime(clock)
    // Ask for an absolute time when the local clock skips or repeats the requested minute.
    return local.toInstant(zone.rules.getValidOffsets(local).single())
}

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
    val days = weekdays.mapNotNull(::weekdayTokenToDayOfWeek).toSet()
    require(days.isNotEmpty()) { "At least one valid weekday is required" }
    val clock = LocalTime.parse(time)
    val phone = after.atZone(zone)
    val region = holidayRegion?.takeIf { it.isNotBlank() } ?: "CN"
    val candidateDate = phone.toLocalDate()
    val maxLookahead = if (skipHolidays) 366 else 8
    val chosen =
        run {
            var found: java.time.LocalDate? = null
            for (offset in 0..maxLookahead) {
                val date = candidateDate.plusDays(offset.toLong())
                if (date.dayOfWeek !in days) continue
                if (offset == 0 && clock <= phone.toLocalTime()) continue
                if (skipHolidays && holidayCalendar.isHoliday(date, region)) continue
                found = date
                break
            }
            requireNotNull(found) { "No matching future weekday found for alarm" }
        }
    val local = chosen.atTime(clock)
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
        else ->
            LocalAlarmResolution(
                local.toInstant(offsets.first()),
                "当地时间 $time 在时区 ${zone.id} 因夏令时回拨出现两次，需确认具体时刻。",
            )
    }
}

private fun resolveLocalAlarmWithAmbiguity(
    time: String,
    now: Instant,
    zone: ZoneId,
): LocalAlarmResolution {
    require(time.matches(Regex("[0-2][0-9]:[0-5][0-9]")))
    val clock = LocalTime.parse(time)
    val phone = now.atZone(zone)
    val date =
        if (clock > phone.toLocalTime()) {
            phone.toLocalDate()
        } else {
            phone.toLocalDate().plusDays(1)
        }
    val local = date.atTime(clock)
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
        else ->
            LocalAlarmResolution(
                local.toInstant(offsets.first()),
                "当地时间 $time 在时区 ${zone.id} 因夏令时回拨出现两次，需确认具体时刻。",
            )
    }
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
                            localAlarm(args.input("time", 5), now, zone)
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
    runCatching {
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
                val attendees = args.optionalStringList("attendees")
                val known =
                    setOf(
                        "calendar_id",
                        "title",
                        "start",
                        "end",
                        "notes",
                        "location",
                        "all_day",
                        "recurrence",
                        "rrule",
                        "reminder_minutes",
                        "alarms",
                        "attendees",
                    )
                val extras = linkedMapOf<String, Any?>()
                val allKeys = linkedSetOf<String>()
                args.keys().forEach { key ->
                    allKeys.add(key)
                    if (key !in known) extras[key] = args.opt(key)
                }
                val windowDays = (parsed.end.toEpochMilli() - parsed.start.toEpochMilli()) / 86_400_000.0
                val event =
                    MobileAction.Event(
                        title = parsed.title,
                        start = parsed.start,
                        end = parsed.end,
                        notes = parsed.notes,
                        calendarId = parsed.requestedCalendarId,
                        location = parsed.location,
                        allDay = parsed.allDay,
                        recurrenceRule = parsed.rrule,
                        reminderMinutes = parsed.reminderMinutes,
                        attendees = attendees,
                        extraFields = extras,
                    )
                ParsedScopedAction(
                    action = MobileScopedAction.CalendarCreate(event, allKeys),
                    requestedCalendarIds = setOfNotNull(parsed.requestedCalendarId),
                    requestedWindowDays = windowDays,
                    requestedFields = allKeys,
                    scopeSummary = "创建日程「${parsed.title}」",
                )
            }
            "calendar.update" -> {
                val eventId = args.input("event_id", 256)
                val calendarId = args.optionalText("calendar_id", 256)
                val start = args.optionalInstant("start")
                val end = args.optionalInstant("end")
                if (start != null && end != null) require(start < end)
                val title = args.optionalText("title", 500)
                val notes = args.optionalText("notes", 8000, allowNewline = true)
                val location = args.optionalText("location", 500)
                val allDay = if (args.has("all_day") && !args.isNull("all_day")) args.getBoolean("all_day") else null
                val recurrence = args.optionalText("recurrence", 500) ?: args.optionalText("rrule", 500)
                val reminders = args.optionalIntList("reminder_minutes") ?: args.optionalIntList("alarms")
                val known =
                    setOf(
                        "event_id",
                        "calendar_id",
                        "title",
                        "start",
                        "end",
                        "notes",
                        "location",
                        "all_day",
                        "recurrence",
                        "rrule",
                        "reminder_minutes",
                        "alarms",
                    )
                val extras = linkedMapOf<String, Any?>()
                val fieldKeys = linkedSetOf<String>()
                args.keys().forEach { key ->
                    if (key != "event_id" && key != "calendar_id") fieldKeys.add(key)
                    if (key !in known) extras[key] = args.opt(key)
                }
                require(fieldKeys.isNotEmpty())
                val windowDays =
                    if (start != null && end != null) {
                        (end.toEpochMilli() - start.toEpochMilli()) / 86_400_000.0
                    } else {
                        null
                    }
                ParsedScopedAction(
                    action =
                        MobileScopedAction.CalendarUpdate(
                            eventId = eventId,
                            calendarId = calendarId,
                            title = title,
                            start = start,
                            end = end,
                            notes = notes,
                            location = location,
                            allDay = allDay,
                            recurrenceRule = recurrence,
                            reminderMinutes = reminders,
                            requestedFields = fieldKeys,
                            extraFields = extras,
                        ),
                    requestedCalendarIds = setOfNotNull(calendarId),
                    requestedWindowDays = windowDays,
                    requestedFields = fieldKeys,
                    scopeSummary = "修改日程 #$eventId",
                )
            }
            "calendar.delete" -> {
                val eventId = args.input("event_id", 256)
                val calendarId = args.optionalText("calendar_id", 256)
                val deleteSeries = args.optBoolean("delete_series", false) || args.optString("scope") == "series"
                ParsedScopedAction(
                    action = MobileScopedAction.CalendarDelete(eventId, calendarId, deleteSeries),
                    requestedCalendarIds = setOfNotNull(calendarId),
                    scopeSummary = if (deleteSeries) "删除重复日程系列 #$eventId" else "删除日程 #$eventId",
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
            "reminders.delete" -> {
                val id = args.input("id", 256)
                ParsedScopedAction(
                    action = MobileScopedAction.ReminderDelete(id),
                    scopeSummary = "删除提醒 #$id",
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
            "alarms.create" -> {
                require(args.has("at") != args.has("time"))
                val weekdays = args.optionalStringList("weekdays", 16).map { it.lowercase() }.toSet()
                require(weekdays.all { it in validWeekdays })
                if (weekdays.isNotEmpty()) require(args.has("time"))
                val recurrence = args.optionalText("recurrence", 500) ?: args.optionalText("rrule", 500)
                val skipHolidays = args.optBoolean("skip_holidays", false)
                val region = args.optionalText("holiday_region", 64) ?: args.optionalText("region", 64)
                val systemClock = args.optBoolean("system_clock", false)
                val localTime = if (args.has("time")) args.input("time", 5) else null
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
                            zone = zone,
                            skipHolidays = skipHolidays,
                            holidayRegion = region,
                        )
                    } else {
                        resolveLocalAlarmWithAmbiguity(requireNotNull(localTime), now, zone)
                    }
                val label = args.input("label", 200, "定时提醒")
                val alarm =
                    MobileAction.Alarm(
                        whenDue = resolution.instant,
                        label = label,
                        weekdays = weekdays,
                        recurrenceRule = recurrence,
                        skipHolidays = skipHolidays,
                        holidayRegion = region,
                        localTime = localTime,
                        zoneId = if (localTime != null) zone.id else null,
                    )
                ParsedScopedAction(
                    action = MobileScopedAction.AlarmCreate(alarm, systemClock),
                    requestedRecurringReminder = weekdays.isNotEmpty() || recurrence != null,
                    requestedSystemReminder = systemClock,
                    substantiveAmbiguity = resolution.ambiguity,
                    scopeSummary = "设置提醒「$label」",
                )
            }
            "alarms.cancel" -> {
                val id = args.input("id", 128)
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
    }.getOrNull()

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
        is MobileAction.Cancel ->
            MobileActionReview(
                if (existing?.contains("整组重复提醒") == true) "取消整组重复提醒？" else "取消这条提醒？",
                existing ?: return null,
                deadline,
            )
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
                    (if (event.allDay) "\n全天日程" else "") +
                    (event.location?.let { "\n地点 · $it" } ?: "") +
                    (event.notes?.let { "\n备注 · $it" } ?: "") +
                    (event.recurrenceRule?.takeIf { it.isNotBlank() }?.let { "\n重复 · $it" } ?: "") +
                    (
                        if (event.reminderMinutes.isNotEmpty()) {
                            "\n提醒 · 提前 ${event.reminderMinutes.joinToString("、")} 分钟"
                        } else {
                            ""
                        }
                    ) +
                    (existing?.takeIf { it.isNotBlank() }?.let { "\n$it" } ?: ""),
                deadline,
                reason,
            )
        is MobileScopedAction.CalendarUpdate ->
            MobileActionReview(
                "修改日程？",
                "$header\n日程编号 · $eventId\n修改字段 · ${requestedFields.joinToString("、")}" +
                    (existing?.let { "\n$it" } ?: ""),
                deadline,
                reason,
            )
        is MobileScopedAction.CalendarDelete ->
            MobileActionReview(
                if (deleteSeries) "删除重复日程系列？" else "删除日程？",
                "$header\n日程编号 · $eventId" + (existing?.let { "\n$it" } ?: ""),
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
        is MobileScopedAction.ReminderDelete ->
            MobileActionReview("删除提醒事项？", "$header\n编号 · $id", deadline, reason)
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
                    "\n节假日 · 跳过${alarm.holidayRegion?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()}法定节假日"
                } else {
                    ""
                }
            MobileActionReview(
                if (zhDays.isNotEmpty()) "设置重复定时提醒？" else "设置定时提醒？",
                "$header\n${alarm.label}\n首次提醒 · ${display(alarm.whenDue)}" +
                    repeatLine +
                    holidayLine +
                    "\n通知方式 · 本应用通知（不更改系统闹钟）",
                deadline,
                reason,
            )
        }
        is MobileScopedAction.TimerStart ->
            MobileActionReview("开始倒计时？", "$header\n${timer.label} · ${timer.seconds} 秒", deadline, reason)
        is MobileScopedAction.AlarmCancel ->
            MobileActionReview(
                if (existing?.contains("整组重复提醒") == true) "取消整组重复提醒？" else "取消提醒？",
                "$header\n${existing ?: id}",
                deadline,
                reason,
            )
        MobileScopedAction.AlarmsList ->
            MobileActionReview("读取提醒列表？", "$header\n${existing ?: "暂无提醒"}", deadline, reason)
        is MobileScopedAction.LocationRead ->
            MobileActionReview("共享当前位置？", "$header\n精度 · ${requestedPrecision?.label ?: "按授权精度"}", deadline, reason)
        is MobileScopedAction.ContactsSearch -> {
            val summary = existing?.takeIf { it.isNotBlank() } ?: formatContactSearchSummaryZh(limit, fields)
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
                    "指标 · ${existing?.takeIf { it.isNotBlank() } ?: formatHealthMetricsSummaryZh(metrics)}",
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

internal interface MobileActionDevice {
    fun permitted(): Boolean

    suspend fun describe(
        action: MobileAction,
        zone: ZoneId,
    ): String?

    suspend fun reserve(task: MobileTask): Boolean

    suspend fun execute(
        action: MobileAction,
        zone: ZoneId,
        shown: String?,
        verify: () -> Unit,
    ): JSONObject
}

internal interface MobileScopedActionDevice {
    fun permitted(
        capability: MobileCapability,
        operation: MobileOperationType,
    ): Boolean

    suspend fun describe(
        action: MobileScopedAction,
        zone: ZoneId,
    ): String?

    suspend fun reserve(task: MobileTask): Boolean

    suspend fun execute(
        action: MobileScopedAction,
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
            val shown = device.describe(action, currentZone)
            checkAccess()
            val review =
                action.review(scope, currentZone, legacyDeadline, shown) ?: return reject("没有找到此 Bot 的提醒")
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
            val shown = device.describe(action, currentZone)
            checkPolicyAccess(enforceDecisionDeadline = !autonomous)
            if (!autonomous) {
                val review =
                    action.review(scope, currentZone, legacyDeadline, shown)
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
            if (operation.isMutating && !device.reserve(task)) {
                handle?.let { coordinator?.completeFailed(it, "此请求已处理或结果待核对", MobileExecutionStatus.FAILED) }
                return reject("此请求已处理或结果待核对，未重复执行")
            }
            val activeCoordinator = coordinator
            if (handle != null && activeCoordinator != null && !activeCoordinator.consumeOnceGrantIfNeeded(handle, now().toEpochMilli())) {
                activeCoordinator.completeFailed(handle, "单次授权已使用或已撤销", MobileExecutionStatus.CANCELLED_BY_REVOCATION)
                return reject("单次授权已使用或已撤销")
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
        } catch (_: Exception) {
            handle?.let {
                coordinator?.completeFailed(it, "操作结果未确认，设备上可能已有变化", MobileExecutionStatus.FAILED, now().toEpochMilli())
            }
            return mobileResult("failed").put("error", "操作结果未确认，设备上可能已有变化")
        }
    }
}

/**
 * Full V.2 multi-step autonomous action flow supporting unlimited sequential reads/writes/deletes
 * with 0 confirmation prompts when granted in scope, immediate revocation fencing, and live ledger tracking.
 */
internal class MobileScopedActionFlow(
    private val subject: MobileGrantSubject,
    private val policyEngine: MobileGrantPolicyEngine,
    private val coordinator: MobileExecutionCoordinator,
    private val device: MobileScopedActionDevice,
    private val confirm: suspend (MobileActionReview) -> Boolean,
    private val millis: () -> Long,
    private val now: () -> Instant = Instant::now,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val expires: () -> Long = { Long.MAX_VALUE },
    private val inForeground: () -> Boolean = { true },
    private val screenUnlocked: () -> Boolean = { true },
    private val taskId: () -> String? = { null },
    private val sessionId: () -> String? = { null },
    private val confirmationBudgetMillis: Long = 25_000L,
    private val osMandatesInteractiveConsent: (MobileScopedAction) -> Boolean = { false },
    private val extraAmbiguity: (MobileScopedAction) -> String? = { null },
) {
    suspend fun process(
        task: MobileTask,
        started: Long,
        access: () -> Unit = {},
        verifyRemote: suspend () -> Unit = {},
    ): JSONObject {
        val currentZone = zone()
        val owner = currentCoroutineContext()
        val nowInstant = now()
        val nowWallMs = nowInstant.toEpochMilli()

        fun reject(reason: String) = mobileResult("unavailable").put("error", reason)

        owner.ensureActive()
        access()

        if (!task.expiresAt.isFinite() || nowWallMs >= task.expiresAt * 1000.0) {
            return reject("请求已过期")
        }
        val parsed =
            task.parseScopedAction(nowInstant, currentZone)
                ?: return reject("请求参数无效或当前不支持该操作：${task.operation}")
        val action = parsed.action
        val osAllowed = device.permitted(action.capability, action.operation)
        val request =
            parsed.toAccessRequest(
                subject = subject,
                task = task,
                nowWallMs = nowWallMs,
                taskId = taskId(),
                sessionId = sessionId(),
                inForeground = inForeground(),
                screenUnlocked = screenUnlocked(),
                osPermissionGranted = osAllowed,
                osMandatesInteractiveConsent = osMandatesInteractiveConsent(action),
                extraAmbiguity = extraAmbiguity(action),
            )
        val decision = policyEngine.evaluate(request)
        if (decision is MobileGrantDecision.Deny) {
            coordinator.recordStandalone(
                request = request,
                grantId = null,
                autonomous = false,
                scopeSummary = parsed.scopeSummary,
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

        val activeCapRequiresConfirmation = coordinator.hasSessionCapRequiringConfirmation(subject)
        val autonomous = decision is MobileGrantDecision.AllowAutonomous && !activeCapRequiresConfirmation
        val matchedGrant =
            when (decision) {
                is MobileGrantDecision.AllowAutonomous -> decision.grant
                is MobileGrantDecision.RequireConfirmation -> decision.grant
            }
        val job = owner[Job]
        val handle =
            coordinator.begin(
                request = request,
                grant = matchedGrant,
                autonomous = autonomous,
                scopeSummary = parsed.scopeSummary,
                initialStatus =
                    if (autonomous) MobileExecutionStatus.RUNNING else MobileExecutionStatus.AWAITING_CONFIRMATION,
                onCancel = { job?.cancel(CancellationException("revoked")) },
            ) ?: return reject("授权已撤销，操作已停止")

        fun withinLifetime(enforceConfirmBudget: Boolean): Boolean {
            val currentMillis = millis()
            val windowExpiry = expires()
            val ceiling =
                if (enforceConfirmBudget) {
                    minOf(started + confirmationBudgetMillis, windowExpiry)
                } else {
                    windowExpiry
                }
            return device.permitted(action.capability, action.operation) &&
                currentMillis >= started &&
                currentMillis < ceiling &&
                zone() == currentZone &&
                task.expiresAt.isFinite() &&
                now().toEpochMilli() < task.expiresAt * 1000.0
        }

        fun verifyLive(enforceConfirmBudget: Boolean) {
            owner.ensureActive()
            access()
            if (!coordinator.isHandleValid(handle, now().toEpochMilli())) {
                throw CancellationException("revoked")
            }
            check(withinLifetime(enforceConfirmBudget))
        }

        try {
            verifyLive(enforceConfirmBudget = !autonomous)
            val shown = device.describe(action, currentZone)
            verifyLive(enforceConfirmBudget = !autonomous)

            if (decision is MobileGrantDecision.RequireConfirmation) {
                val confirmDeadline = minOf(started + confirmationBudgetMillis, expires())
                val review = action.review(currentZone, confirmDeadline, decision.reason, decision.detail, shown)
                val budget = confirmDeadline - millis()
                val approved =
                    budget >= 1_000L &&
                        withTimeoutOrNull(budget) { confirm(review) } == true &&
                        withinLifetime(enforceConfirmBudget = true)
                if (!approved) {
                    val status = if (budget < 1_000L) MobileExecutionStatus.TIMED_OUT else MobileExecutionStatus.DENIED
                    coordinator.completeFailed(handle, "未获得本次确认", status, now().toEpochMilli())
                    return reject("未获得本次确认")
                }
                if (!coordinator.markRunning(handle)) {
                    return reject("授权已撤销，操作已停止")
                }
            }

            verifyLive(enforceConfirmBudget = !autonomous)
            verifyRemote()
            verifyLive(enforceConfirmBudget = !autonomous)

            if (action.operation.isMutating && !device.reserve(task)) {
                coordinator.completeFailed(handle, "此请求已处理或结果待核对，未重复执行", MobileExecutionStatus.FAILED, now().toEpochMilli())
                return reject("此请求已处理或结果待核对，未重复执行")
            }

            if (matchedGrant?.duration == MobileGrantDuration.ONCE &&
                !coordinator.consumeOnceGrantIfNeeded(handle, now().toEpochMilli())
            ) {
                coordinator.completeFailed(handle, "单次授权已失效或已被使用", MobileExecutionStatus.CANCELLED_BY_REVOCATION, now().toEpochMilli())
                return reject("单次授权已失效或已被使用")
            }

            verifyLive(enforceConfirmBudget = !autonomous)
            val effectiveAction =
                when (action) {
                    is MobileScopedAction.CalendarRead -> {
                        val grantedIds =
                            if (action.calendarIds.isEmpty() && matchedGrant != null && !matchedGrant.dataScope.allCalendars) {
                                matchedGrant.dataScope.calendarIds
                            } else {
                                action.calendarIds
                            }
                        val resolvedDetail =
                            action.detailLevel ?: matchedGrant?.dataScope?.calendarDetailLevel ?: CalendarDetailLevel.BUSY_ONLY
                        action.copy(calendarIds = grantedIds, detailLevel = resolvedDetail)
                    }
                    is MobileScopedAction.LocationRead -> {
                        val resolvedPrecision =
                            action.requestedPrecision ?: matchedGrant?.dataScope?.locationPrecision ?: LocationScopePrecision.APPROXIMATE
                        action.copy(requestedPrecision = resolvedPrecision)
                    }
                    is MobileScopedAction.RemindersList -> {
                        val grantedLists =
                            if (action.listIds.isEmpty() && matchedGrant != null && !matchedGrant.dataScope.allReminders) {
                                matchedGrant.dataScope.reminderListIds
                            } else {
                                action.listIds
                            }
                        action.copy(listIds = grantedLists)
                    }
                    else -> action
                }
            val data = device.execute(effectiveAction, currentZone, shown) { verifyLive(!autonomous) }
            owner.ensureActive()
            access()
            if (!coordinator.isHandleValid(handle, now().toEpochMilli())) {
                throw CancellationException("revoked")
            }
            coordinator.completeSucceeded(handle, parsed.scopeSummary.ifBlank { task.operation }, now().toEpochMilli())
            return mobileResult("succeeded").put("data", data)
        } catch (stop: CancellationException) {
            if (!handle.isCancelled) {
                coordinator.completeFailed(handle, "操作已取消", MobileExecutionStatus.CANCELLED_BY_USER, now().toEpochMilli())
            }
            throw stop
        } catch (_: Exception) {
            coordinator.completeFailed(handle, "操作结果未确认，设备上可能已有变化", MobileExecutionStatus.FAILED, now().toEpochMilli())
            return mobileResult("failed").put("error", "操作结果未确认，设备上可能已有变化")
        }
    }
}
