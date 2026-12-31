package app.hermes.android

import android.Manifest
import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import android.provider.CalendarContract.Reminders
import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

internal enum class CalendarRecurrenceFrequency(
    val rruleToken: String,
) {
    DAILY("DAILY"),
    WEEKLY("WEEKLY"),
    MONTHLY("MONTHLY"),
    YEARLY("YEARLY"),
    ;

    companion object {
        fun fromToken(token: String): CalendarRecurrenceFrequency? =
            entries.firstOrNull { it.rruleToken.equals(token.trim(), ignoreCase = true) }
    }
}

internal data class CalendarRecurrenceRule(
    val frequency: CalendarRecurrenceFrequency,
    val interval: Int = 1,
    val byDay: Set<DayOfWeek> = emptySet(),
    val count: Int? = null,
    val until: Instant? = null,
) {
    init {
        require(interval in 1..365) { "Recurrence interval must be 1..365" }
        require(count == null || count in 1..1000) { "Recurrence count must be 1..1000" }
        require(count == null || until == null) { "Recurrence cannot specify both COUNT and UNTIL" }
    }

    fun toRRule(): String =
        buildList {
            add("FREQ=${frequency.rruleToken}")
            if (interval > 1) add("INTERVAL=$interval")
            if (byDay.isNotEmpty()) {
                val ordered = DayOfWeek.entries.filter { it in byDay }.joinToString(",") { it.toRRuleCode() }
                add("BYDAY=$ordered")
            }
            if (count != null) add("COUNT=$count")
            if (until != null) add("UNTIL=${rruleUntilFormatter.format(until.atOffset(ZoneOffset.UTC))}")
        }.joinToString(";")

    companion object {
        private val rruleUntilFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")

        fun parse(rrule: String): CalendarRecurrenceRule {
            val cleaned = rrule.trim().removePrefix("RRULE:")
            val parts =
                cleaned
                    .split(';')
                    .filter { it.isNotBlank() }
                    .associate { token ->
                        val eq = token.indexOf('=')
                        require(eq > 0 && eq < token.lastIndex) { "Malformed RRULE segment: $token" }
                        token.substring(0, eq).uppercase() to token.substring(eq + 1)
                    }
            val freq =
                CalendarRecurrenceFrequency.fromToken(requireNotNull(parts["FREQ"]) { "RRULE missing FREQ" })
                    ?: throw IllegalArgumentException("Unsupported FREQ: ${parts["FREQ"]}")
            val interval = parts["INTERVAL"]?.toInt() ?: 1
            val byDay =
                parts["BYDAY"]
                    ?.split(',')
                    ?.filter { it.isNotBlank() }
                    ?.map { dayFromRRuleCode(it) }
                    ?.toSet()
                    .orEmpty()
            val count = parts["COUNT"]?.toInt()
            val until = parts["UNTIL"]?.let { parseRRuleUntil(it) }
            return CalendarRecurrenceRule(freq, interval, byDay, count, until)
        }

        private fun DayOfWeek.toRRuleCode(): String =
            when (this) {
                DayOfWeek.MONDAY -> "MO"
                DayOfWeek.TUESDAY -> "TU"
                DayOfWeek.WEDNESDAY -> "WE"
                DayOfWeek.THURSDAY -> "TH"
                DayOfWeek.FRIDAY -> "FR"
                DayOfWeek.SATURDAY -> "SA"
                DayOfWeek.SUNDAY -> "SU"
            }

        private fun dayFromRRuleCode(code: String): DayOfWeek =
            when (code.trim().uppercase()) {
                "MO" -> DayOfWeek.MONDAY
                "TU" -> DayOfWeek.TUESDAY
                "WE" -> DayOfWeek.WEDNESDAY
                "TH" -> DayOfWeek.THURSDAY
                "FR" -> DayOfWeek.FRIDAY
                "SA" -> DayOfWeek.SATURDAY
                "SU" -> DayOfWeek.SUNDAY
                else -> throw IllegalArgumentException("Invalid BYDAY token: $code")
            }

        private fun parseRRuleUntil(raw: String): Instant =
            when {
                raw.endsWith("Z") && raw.length == 16 ->
                    Instant.from(
                        DateTimeFormatter
                            .ofPattern("yyyyMMdd'T'HHmmssX")
                            .parse(raw),
                    )
                raw.length == 8 ->
                    LocalDate
                        .parse(raw, DateTimeFormatter.BASIC_ISO_DATE)
                        .atStartOfDay(ZoneOffset.UTC)
                        .toInstant()
                else -> Instant.parse(raw)
            }
    }
}

internal val UPSTREAM_CALENDAR_CREATE_FIELDS = setOf("title", "start", "end", "notes", "calendar_id")

internal data class ParsedCalendarCreateFields(
    val title: String,
    val start: Instant,
    val end: Instant,
    val notes: String?,
    val requestedCalendarId: String?,
)

private fun parseCalendarOptionalStringField(
    arguments: JSONObject,
    key: String,
    allowNewline: Boolean,
): String? {
    if (!arguments.has(key) || arguments.isNull(key)) return null
    val raw =
        arguments.opt(key) as? String
            ?: throw IllegalArgumentException("$key must be a string")
    require(raw.none { it.isISOControl() && !(allowNewline && (it == '\n' || it == '\r')) }) {
        "$key contains invalid control characters"
    }
    return raw
}

internal fun parseCalendarCreateArguments(arguments: JSONObject): ParsedCalendarCreateFields {
    val keys = arguments.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        if (key !in UPSTREAM_CALENDAR_CREATE_FIELDS && !arguments.isNull(key)) {
            throw IllegalArgumentException("Unsupported calendar.create field: $key")
        }
    }
    val titleRaw =
        arguments.opt("title") as? String
            ?: throw IllegalArgumentException("Event title is required (1..1000 chars)")
    val title = titleRaw.trim()
    require(title.isNotEmpty() && title.length <= 1000 && title.none(Char::isISOControl)) {
        "Event title is required (1..1000 chars)"
    }
    val startRaw =
        arguments.opt("start") as? String
            ?: throw IllegalArgumentException("start is an ISO 8601 date and time with timezone")
    val endRaw =
        arguments.opt("end") as? String
            ?: throw IllegalArgumentException("end is an ISO 8601 date and time with timezone")
    val start = parseIsoInstantWithTimezone(startRaw, "start")
    val end = parseIsoInstantWithTimezone(endRaw, "end")
    require(end.isAfter(start)) { "end must be after start" }
    val notes = parseCalendarOptionalStringField(arguments, "notes", allowNewline = true)
    val requestedCalendarId =
        parseCalendarOptionalStringField(arguments, "calendar_id", allowNewline = false)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    return ParsedCalendarCreateFields(
        title = title,
        start = start,
        end = end,
        notes = notes,
        requestedCalendarId = requestedCalendarId,
    )
}

internal fun reliableSinglePrimaryCalendar(calendars: List<MobileCalendarInfo>): MobileCalendarInfo? {
    if (calendars.size == 1) return calendars.single()
    if (calendars.size > 1) {
        val sameAccount = calendars.map { it.accountName to it.accountType }.distinct().size == 1
        return if (sameAccount) calendars.singleOrNull { it.primary } else null
    }
    return null
}

internal data class MobileCalendarTargetOption(
    val id: String,
    val title: String,
    val accountName: String,
    val accountType: String,
    val primary: Boolean,
    val fingerprint: String,
    val displayLabel: String,
    val syncConsequence: String,
)

internal sealed interface MobileCalendarTargetPreflight {
    data class Resolved(
        val target: MobileCalendarTargetOption,
        val candidates: List<MobileCalendarTargetOption> = listOf(target),
    ) : MobileCalendarTargetPreflight

    data class Ambiguous(
        val candidates: List<MobileCalendarTargetOption>,
        val defaultTarget: MobileCalendarTargetOption? = null,
    ) : MobileCalendarTargetPreflight

    data class Unavailable(
        val reason: String,
    ) : MobileCalendarTargetPreflight
}

internal fun mobileCalendarIdentityFingerprint(info: MobileCalendarInfo): String {
    val stableId: Any = if (info.providerId > 0L) info.providerId else info.id
    val normalizedTitle = info.title.ifBlank { "日历" }
    return phoneTextDigest(JSONArray(listOf(stableId, normalizedTitle, info.accountName, info.accountType)).toString())
}

internal fun formatCalendarSyncConsequenceZh(
    accountName: String,
    accountType: String,
): String {
    val isLocal = accountType.isBlank() || accountType.contains("local", ignoreCase = true)
    return if (isLocal) {
        "仅保存在本机日历，不会自动同步到云端账号。"
    } else {
        "将写入「${accountName.ifBlank { accountType }}」同步日历，并按系统日历设置同步到该账号。"
    }
}

internal fun formatCalendarTargetDisplayLabelZh(
    info: MobileCalendarInfo,
    allWritable: List<MobileCalendarInfo>,
): String {
    val title = info.title.ifBlank { "未命名日历" }
    val acct = info.accountName.ifBlank { "本机日历" }
    val duplicateTitle = allWritable.count { it.title.ifBlank { "未命名日历" }.equals(title, ignoreCase = true) } > 1
    val multipleLocal = info.accountName.isBlank() && allWritable.count { it.accountName.isBlank() } > 1
    val primarySuffix = if (info.primary) " · 主日历" else ""
    return if (duplicateTitle || multipleLocal) {
        "$title（$acct · #${info.id}$primarySuffix）"
    } else {
        "$title（$acct$primarySuffix）"
    }
}

internal data class MobileCalendarInfo(
    val id: String,
    val providerId: Long,
    val title: String,
    val accountName: String,
    val accountType: String,
    val writable: Boolean,
    val primary: Boolean = false,
    val color: Int? = null,
) {
    fun toScopeEntry(): MobileDeviceCalendarScope = MobileDeviceCalendarScope(id = id, title = title, writable = writable)
}

internal data class MobileCalendarEventRecord(
    val id: String,
    val calendarId: String,
    val title: String,
    val start: Instant,
    val end: Instant,
    val allDay: Boolean = false,
    val notes: String? = null,
    val location: String? = null,
    val timezone: String = ZoneId.systemDefault().id,
    val rrule: String? = null,
    val reminderMinutes: List<Int> = emptyList(),
    val availability: String = "busy",
    val status: String = "confirmed",
    val rawAlertReminderMinutes: List<Int> = reminderMinutes,
) {
    fun toWireJson(): JSONObject =
        JSONObject().apply {
            put("id", id)
            put("calendar_id", calendarId)
            put("title", title)
            put("start", start.toString())
            put("end", end.toString())
            put("all_day", allDay)
            if (!notes.isNullOrEmpty()) put("notes", notes)
            if (!location.isNullOrEmpty()) put("location", location)
            put("timezone", timezone)
            if (!rrule.isNullOrEmpty()) put("rrule", rrule)
            if (reminderMinutes.isNotEmpty()) put("reminder_minutes", JSONArray(reminderMinutes.sorted()))
            put("availability", availability)
            put("status", status)
        }
}

internal data class MobileCalendarCreateInput(
    val title: String,
    val start: Instant,
    val end: Instant,
    val notes: String? = null,
    val location: String? = null,
    val calendarId: String? = null,
    val allDay: Boolean = false,
    val timezone: ZoneId = ZoneId.systemDefault(),
    val rrule: String? = null,
    val reminderMinutes: List<Int> = emptyList(),
)

internal enum class CalendarRecurrenceScope {
    SINGLE_INSTANCE,
    THIS_AND_FOLLOWING,
    ALL_EVENTS,
}

internal const val CALENDAR_REMINDER_METHOD_ALERT = Reminders.METHOD_ALERT

internal sealed interface CalendarBatchOperation {
    data class InsertEvent(
        val calendarId: Long,
        val title: String,
        val notes: String?,
        val location: String?,
        val dtStartMs: Long,
        val dtEndMs: Long?,
        val allDay: Boolean,
        val eventTimezone: String,
        val rrule: String?,
        val duration: String?,
    ) : CalendarBatchOperation

    data class UpdateEvent(
        val eventId: Long,
        val calendarId: Long? = null,
        val title: String? = null,
        val notes: String? = null,
        val clearNotes: Boolean = false,
        val location: String? = null,
        val clearLocation: Boolean = false,
        val allDay: Boolean? = null,
        val eventTimezone: String? = null,
        val dtStartMs: Long? = null,
        val dtEndMs: Long? = null,
        val clearDtEnd: Boolean = false,
        val rrule: String? = null,
        val clearRrule: Boolean = false,
        val duration: String? = null,
        val clearDuration: Boolean = false,
    ) : CalendarBatchOperation {
        val hasFieldChanges: Boolean
            get() =
                calendarId != null ||
                    title != null ||
                    notes != null ||
                    clearNotes ||
                    location != null ||
                    clearLocation ||
                    allDay != null ||
                    eventTimezone != null ||
                    dtStartMs != null ||
                    dtEndMs != null ||
                    clearDtEnd ||
                    rrule != null ||
                    clearRrule ||
                    duration != null ||
                    clearDuration
    }

    data class DeleteAlertReminders(
        val eventId: Long,
    ) : CalendarBatchOperation

    data class InsertAlertReminder(
        val eventId: Long?,
        val eventBackRefIndex: Int?,
        val minutes: Int,
        val method: Int,
    ) : CalendarBatchOperation
}

internal fun ZoneId.toCalendarProviderTimezoneId(): String {
    val trimmed = id.trim()
    return when {
        this == ZoneOffset.UTC ||
            trimmed.equals("Z", ignoreCase = true) ||
            trimmed == "+00:00" ||
            trimmed == "-00:00" -> "UTC"
        else -> trimmed
    }
}

internal fun mapCalendarEventStatus(rawStatus: Int?): String =
    when (rawStatus) {
        null -> "unspecified"
        Events.STATUS_TENTATIVE -> "tentative"
        Events.STATUS_CONFIRMED -> "confirmed"
        Events.STATUS_CANCELED -> "canceled"
        else -> "unspecified"
    }

internal fun resolveCalendarEventZone(
    rawTimezone: String?,
    fallbackZone: ZoneId,
): ZoneId {
    val trimmed = rawTimezone?.trim().orEmpty()
    if (trimmed.isEmpty()) return fallbackZone
    if (trimmed.equals("Z", ignoreCase = true) || trimmed == "+00:00" || trimmed == "-00:00") {
        return ZoneId.of("UTC")
    }
    return runCatching { ZoneId.of(trimmed) }.getOrElse { fallbackZone }
}

internal fun validateRecurringScope(
    existing: MobileCalendarEventRecord,
    recurrenceScope: CalendarRecurrenceScope?,
    instanceStart: Instant?,
    masterOnlyBackend: Boolean,
) {
    if (existing.rrule.isNullOrBlank()) return
    if (recurrenceScope == null) {
        throw IllegalArgumentException(
            "Recurring event '${existing.id}' requires an explicit recurrenceScope " +
                "(ALL_EVENTS, SINGLE_INSTANCE, or THIS_AND_FOLLOWING) to avoid overwriting the entire series",
        )
    }
    if (recurrenceScope != CalendarRecurrenceScope.ALL_EVENTS) {
        require(instanceStart != null) {
            "instanceStart is required when recurrenceScope is $recurrenceScope"
        }
        if (masterOnlyBackend) {
            throw UnsupportedOperationException(
                "Recurring scope $recurrenceScope is not yet supported by AndroidCalendarProviderBackend; " +
                    "use ALL_EVENTS to modify the entire series",
            )
        }
    }
}

internal fun formatCalendarProviderDuration(
    dtStartMs: Long,
    dtEndMs: Long,
    allDay: Boolean,
): String {
    val seconds = maxOf(60L, (dtEndMs - dtStartMs) / 1000L)
    return if (allDay) {
        val days = maxOf(1L, seconds / 86_400L)
        "P${days}D"
    } else {
        "PT${seconds}S"
    }
}

internal fun buildCalendarCreateOperations(
    input: MobileCalendarCreateInput,
    calendarId: Long,
): List<CalendarBatchOperation> {
    val (dtStartMs, dtEndMs) =
        if (input.allDay) {
            toCalendarProviderAllDayRange(input.start, input.end, input.timezone)
        } else {
            input.start.toEpochMilli() to input.end.toEpochMilli()
        }
    val hasRrule = !input.rrule.isNullOrEmpty()
    val eventOp =
        CalendarBatchOperation.InsertEvent(
            calendarId = calendarId,
            title = input.title,
            notes = input.notes,
            location = input.location,
            dtStartMs = dtStartMs,
            dtEndMs = if (hasRrule) null else dtEndMs,
            allDay = input.allDay,
            eventTimezone = if (input.allDay) "UTC" else input.timezone.toCalendarProviderTimezoneId(),
            rrule = input.rrule?.takeIf { it.isNotEmpty() },
            duration = if (hasRrule) formatCalendarProviderDuration(dtStartMs, dtEndMs, input.allDay) else null,
        )
    val reminderOps =
        input.reminderMinutes
            .distinct()
            .sorted()
            .map { minutes ->
                CalendarBatchOperation.InsertAlertReminder(
                    eventId = null,
                    eventBackRefIndex = 0,
                    minutes = minutes,
                    method = CALENDAR_REMINDER_METHOD_ALERT,
                )
            }
    return listOf(eventOp) + reminderOps
}

internal fun buildCalendarUpdateOperations(
    input: MobileCalendarUpdateInput,
    existing: MobileCalendarEventRecord,
    eventId: Long,
    fallbackZone: ZoneId,
): List<CalendarBatchOperation> {
    val nextAllDay = input.allDay ?: existing.allDay
    val nextZone = input.timezone ?: resolveCalendarEventZone(existing.timezone, fallbackZone)
    val nextStart = input.start ?: existing.start
    val nextEnd = input.end ?: existing.end
    val nextRrule =
        when {
            input.clearRrule -> null
            input.rrule != null -> input.rrule
            else -> existing.rrule
        }
    val timeChanged =
        input.start != null ||
            input.end != null ||
            input.allDay != null ||
            input.rrule != null ||
            input.clearRrule
    val (dtStartMs, dtEndMs) =
        if (timeChanged) {
            if (nextAllDay) {
                if (existing.allDay && input.start == null && input.end == null) {
                    val existingZone = resolveCalendarEventZone(existing.timezone, fallbackZone)
                    toCalendarProviderAllDayRange(existing.start, existing.end, existingZone)
                } else if (existing.allDay && input.start == null && input.end != null) {
                    val existingZone = resolveCalendarEventZone(existing.timezone, fallbackZone)
                    val (existingStartUtcMs, _) =
                        toCalendarProviderAllDayRange(existing.start, existing.end, existingZone)
                    val startDate =
                        Instant
                            .ofEpochMilli(existingStartUtcMs)
                            .atZone(ZoneOffset.UTC)
                            .toLocalDate()
                    val endZoned = nextEnd.atZone(nextZone)
                    val exclusiveEndDate =
                        if (endZoned.toLocalTime() == LocalTime.MIDNIGHT && endZoned.toLocalDate().isAfter(startDate)) {
                            endZoned.toLocalDate()
                        } else {
                            maxOf(startDate.plusDays(1), endZoned.toLocalDate().plusDays(1))
                        }
                    val endUtcMs =
                        exclusiveEndDate
                            .atStartOfDay(ZoneOffset.UTC)
                            .toInstant()
                            .toEpochMilli()
                    existingStartUtcMs to endUtcMs
                } else {
                    toCalendarProviderAllDayRange(nextStart, nextEnd, nextZone)
                }
            } else {
                nextStart.toEpochMilli() to nextEnd.toEpochMilli()
            }
        } else {
            null to null
        }
    val hasRrule = !nextRrule.isNullOrEmpty()
    val eventOp =
        CalendarBatchOperation.UpdateEvent(
            eventId = eventId,
            calendarId = input.calendarId?.toLongOrNull(),
            title = input.title,
            notes = input.notes,
            clearNotes = input.clearNotes,
            location = input.location,
            clearLocation = input.clearLocation,
            allDay = if (input.allDay != null) nextAllDay else null,
            eventTimezone =
                if (input.allDay != null || input.timezone != null) {
                    if (nextAllDay) "UTC" else nextZone.toCalendarProviderTimezoneId()
                } else {
                    null
                },
            dtStartMs = dtStartMs,
            dtEndMs = if (timeChanged && !hasRrule) dtEndMs else null,
            clearDtEnd = timeChanged && hasRrule,
            rrule = if (timeChanged && hasRrule) nextRrule else null,
            clearRrule = timeChanged && !hasRrule,
            duration =
                if (timeChanged && hasRrule && dtStartMs != null && dtEndMs != null) {
                    formatCalendarProviderDuration(dtStartMs, dtEndMs, nextAllDay)
                } else {
                    null
                },
            clearDuration = timeChanged && !hasRrule,
        )
    return buildList {
        if (eventOp.hasFieldChanges) add(eventOp)
        if (input.reminderMinutes != null) {
            add(CalendarBatchOperation.DeleteAlertReminders(eventId))
            for (minutes in input.reminderMinutes.distinct().sorted()) {
                add(
                    CalendarBatchOperation.InsertAlertReminder(
                        eventId = eventId,
                        eventBackRefIndex = null,
                        minutes = minutes,
                        method = CALENDAR_REMINDER_METHOD_ALERT,
                    ),
                )
            }
        }
    }
}

internal fun normalizeAlertReminderMinutes(rawAlertMinutes: List<Int>): List<Int> = rawAlertMinutes.filter { it >= 0 }.distinct().sorted()

internal fun <R> executeCalendarBatchWithOrdering(
    operations: List<CalendarBatchOperation>,
    beforeCommit: () -> Unit,
    applyBatch: (List<CalendarBatchOperation>) -> R,
    didCommit: (R) -> Boolean,
    onCommitted: () -> Unit,
): R? {
    if (operations.isEmpty()) return null
    beforeCommit()
    val result = applyBatch(operations)
    if (didCommit(result)) {
        onCommitted()
    }
    return result
}

internal data class MobileCalendarUpdateInput(
    val eventId: String,
    val title: String? = null,
    val start: Instant? = null,
    val end: Instant? = null,
    val notes: String? = null,
    val clearNotes: Boolean = false,
    val location: String? = null,
    val clearLocation: Boolean = false,
    val calendarId: String? = null,
    val allDay: Boolean? = null,
    val timezone: ZoneId? = null,
    val rrule: String? = null,
    val clearRrule: Boolean = false,
    val reminderMinutes: List<Int>? = null,
    val recurrenceScope: CalendarRecurrenceScope? = null,
    val instanceStart: Instant? = null,
)

internal data class CalendarConflictPair(
    val first: MobileCalendarEventRecord,
    val second: MobileCalendarEventRecord,
    val overlapStart: Instant,
    val overlapEnd: Instant,
)

internal data class CalendarFreeSlot(
    val start: Instant,
    val end: Instant,
) {
    val durationMinutes: Long get() = Duration.between(start, end).toMinutes()
}

internal interface CalendarProviderBackend {
    fun hasReadPermission(): Boolean

    fun hasWritePermission(): Boolean

    fun listCalendars(includeReadOnly: Boolean = true): List<MobileCalendarInfo>

    fun queryEvents(
        calendarIds: Set<String>,
        start: Instant,
        end: Instant,
        zone: ZoneId,
    ): List<MobileCalendarEventRecord>

    fun getEventById(eventId: String): MobileCalendarEventRecord?

    fun createEvent(input: MobileCalendarCreateInput): MobileCalendarEventRecord

    fun createEvent(
        input: MobileCalendarCreateInput,
        beforeCommit: () -> Unit,
    ): MobileCalendarEventRecord {
        beforeCommit()
        return createEvent(input)
    }

    fun createEvent(
        input: MobileCalendarCreateInput,
        beforeCommit: () -> Unit,
        onCommitted: () -> Unit,
    ): MobileCalendarEventRecord {
        val created = createEvent(input, beforeCommit)
        onCommitted()
        return created
    }

    fun updateEvent(input: MobileCalendarUpdateInput): MobileCalendarEventRecord

    fun updateEvent(
        input: MobileCalendarUpdateInput,
        beforeCommit: () -> Unit,
    ): MobileCalendarEventRecord {
        beforeCommit()
        return updateEvent(input)
    }

    fun updateEvent(
        input: MobileCalendarUpdateInput,
        beforeCommit: () -> Unit,
        onCommitted: () -> Unit,
    ): MobileCalendarEventRecord {
        val updated = updateEvent(input, beforeCommit)
        onCommitted()
        return updated
    }

    fun deleteEvent(eventId: String): Boolean

    fun deleteEvent(
        eventId: String,
        beforeCommit: () -> Unit,
    ): Boolean {
        beforeCommit()
        return deleteEvent(eventId)
    }

    fun deleteEvent(
        eventId: String,
        beforeCommit: () -> Unit,
        onCommitted: () -> Unit,
    ): Boolean {
        val deleted = deleteEvent(eventId, beforeCommit)
        if (deleted) onCommitted()
        return deleted
    }

    fun deleteEvent(
        eventId: String,
        recurrenceScope: CalendarRecurrenceScope?,
        instanceStart: Instant?,
        beforeCommit: () -> Unit,
        onCommitted: () -> Unit,
    ): Boolean {
        if (recurrenceScope != null && recurrenceScope != CalendarRecurrenceScope.ALL_EVENTS) {
            throw UnsupportedOperationException("Recurring delete scope $recurrenceScope is not supported by this backend")
        }
        return deleteEvent(eventId, beforeCommit, onCommitted)
    }
}

internal data class ValidatedCalendarReadRequest(
    val start: Instant,
    val end: Instant,
    val calendarIds: Set<String>,
)

/**
 * Full Android `CalendarContract` read/create/update/delete + reminders/recurrence executor.
 *
 * Returns real event titles, notes, locations, times, alarms, and recurrence rules (no busy-only
 * downgrade or artificial 50-interval cap) while enforcing explicit per-calendar scope boundaries.
 */
internal class MobileCalendarExecutor(
    private val backend: CalendarProviderBackend,
    private val clock: () -> Instant = Instant::now,
    private val zoneProvider: () -> ZoneId = ZoneId::systemDefault,
) {
    fun listCalendars(includeReadOnly: Boolean = true): List<MobileCalendarInfo> {
        check(backend.hasReadPermission()) { "Calendar read permission not granted" }
        return backend.listCalendars(includeReadOnly)
    }

    fun writableCalendarIds(): Set<String> =
        if (!backend.hasWritePermission()) {
            emptySet()
        } else {
            runCatching { backend.listCalendars(includeReadOnly = false).mapTo(hashSetOf()) { it.id } }
                .getOrDefault(emptySet())
        }

    fun findWritableCalendar(calendarId: String): MobileCalendarInfo? =
        if (!backend.hasWritePermission()) {
            null
        } else {
            runCatching { backend.listCalendars(includeReadOnly = false).singleOrNull { it.id == calendarId } }.getOrNull()
        }

    fun preflightCreateTarget(
        arguments: JSONObject,
        writableCalendarIds: Set<String>,
        defaultCalendarId: String? = null,
        fingerprintFor: (MobileCalendarInfo) -> String = ::mobileCalendarIdentityFingerprint,
    ): MobileCalendarTargetPreflight {
        if (!backend.hasWritePermission()) {
            return MobileCalendarTargetPreflight.Unavailable("缺少日历写入权限")
        }
        val realWritable =
            runCatching { backend.listCalendars(includeReadOnly = false) }
                .getOrElse { return MobileCalendarTargetPreflight.Unavailable("无法读取本机可写日历") }
        val effective = realWritable.filter { it.id in writableCalendarIds }
        if (effective.isEmpty()) {
            return MobileCalendarTargetPreflight.Unavailable("没有可写日历已授权给此 Bot")
        }

        fun toOption(info: MobileCalendarInfo) =
            MobileCalendarTargetOption(
                id = info.id,
                title = info.title.ifBlank { "未命名日历" },
                accountName = info.accountName,
                accountType = info.accountType,
                primary = info.primary,
                fingerprint = fingerprintFor(info),
                displayLabel = formatCalendarTargetDisplayLabelZh(info, realWritable),
                syncConsequence = formatCalendarSyncConsequenceZh(info.accountName, info.accountType),
            )
        val requested =
            try {
                parseOptionalStringField(arguments, "calendar_id", allowNewline = false)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            } catch (bad: IllegalArgumentException) {
                return MobileCalendarTargetPreflight.Unavailable(bad.message ?: "目标日历参数无效")
            }
        if (requested != null) {
            val match = effective.singleOrNull { it.id == requested }
            return if (match != null) {
                MobileCalendarTargetPreflight.Resolved(toOption(match))
            } else {
                MobileCalendarTargetPreflight.Unavailable("日历「$requested」未授权写入或已不可用")
            }
        }
        if (defaultCalendarId != null) {
            val match = effective.singleOrNull { it.id == defaultCalendarId }
            return if (match != null) {
                MobileCalendarTargetPreflight.Resolved(toOption(match))
            } else {
                MobileCalendarTargetPreflight.Unavailable("所选目标日历已不可用，未执行")
            }
        }
        if (effective.size == 1) {
            return MobileCalendarTargetPreflight.Resolved(toOption(effective.single()))
        }
        val primary = reliableSinglePrimaryCalendar(effective)
        return MobileCalendarTargetPreflight.Ambiguous(
            candidates = effective.map(::toOption),
            defaultTarget = primary?.let(::toOption),
        )
    }

    fun findEventCalendarId(eventId: String): String? =
        if (eventId.isBlank() || !backend.hasWritePermission()) {
            null
        } else {
            runCatching { backend.getEventById(eventId)?.calendarId }.getOrNull()
        }

    fun preflightWireEvents(
        arguments: JSONObject,
        allowedCalendarIds: Set<String>,
        maxWindowDays: Int? = null,
    ): ValidatedCalendarReadRequest {
        check(backend.hasReadPermission()) { "Calendar read permission not granted" }
        require(allowedCalendarIds.isNotEmpty()) { "No calendars are shared with this agent" }
        val startRaw =
            arguments.opt("start") as? String
                ?: throw IllegalArgumentException("start is an ISO 8601 date and time with timezone")
        val endRaw =
            arguments.opt("end") as? String
                ?: throw IllegalArgumentException("end is an ISO 8601 date and time with timezone")
        val start = parseIsoInstantWithTimezone(startRaw, "start")
        val end = parseIsoInstantWithTimezone(endRaw, "end")
        require(end.isAfter(start)) { "end must be after start" }
        if (maxWindowDays != null) {
            require(maxWindowDays > 0 && Duration.between(start, end) <= Duration.ofDays(maxWindowDays.toLong())) {
                "Calendar query window exceeds limit ($maxWindowDays days)"
            }
        }
        val readableIds = backend.listCalendars(includeReadOnly = true).mapTo(hashSetOf()) { it.id }
        val effectiveAllowed = allowedCalendarIds.intersect(readableIds)
        require(effectiveAllowed.isNotEmpty()) { "No shared calendars are available on this device" }
        val requestedIds = parseRequestedCalendarIds(arguments, effectiveAllowed)
        return ValidatedCalendarReadRequest(start = start, end = end, calendarIds = requestedIds)
    }

    /** Executes v2.0.4 `calendar.events` wire request with full event metadata. */
    fun executeWireEvents(
        arguments: JSONObject,
        allowedCalendarIds: Set<String>,
        maxEvents: Int? = null,
        maxWindowDays: Int? = null,
        checkActive: () -> Unit = {},
    ): JSONObject {
        val validated = preflightWireEvents(arguments, allowedCalendarIds, maxWindowDays)
        checkActive()
        val events =
            backend
                .queryEvents(validated.calendarIds, validated.start, validated.end, zoneProvider())
                .filter { it.end.isAfter(validated.start) && it.start.isBefore(validated.end) }
                .sortedWith(compareBy<MobileCalendarEventRecord> { it.start }.thenBy { it.end }.thenBy { it.id })
        checkActive()
        val bounded = if (maxEvents != null && maxEvents > 0) events.take(maxEvents) else events
        return JSONObject()
            .put("events", JSONArray(bounded.map { it.toWireJson() }))
            .put("count", bounded.size)
            .put("total", events.size)
            .put("start", validated.start.toString())
            .put("end", validated.end.toString())
            .put("calendar_ids", JSONArray(validated.calendarIds.sorted()))
    }

    /** Executes busy-only `calendar.events` view: strips free events, merges overlaps, never leaks titles/notes. */
    fun executeWireBusy(
        arguments: JSONObject,
        allowedCalendarIds: Set<String>,
        maxWindowDays: Int? = null,
        maxIntervals: Int? = null,
        checkActive: () -> Unit = {},
    ): JSONObject {
        val validated = preflightWireEvents(arguments, allowedCalendarIds, maxWindowDays)
        checkActive()
        val events =
            backend
                .queryEvents(validated.calendarIds, validated.start, validated.end, zoneProvider())
                .filter {
                    it.availability != "free" &&
                        it.status != "canceled" &&
                        it.end.isAfter(validated.start) &&
                        it.start.isBefore(validated.end)
                }.sortedBy { it.start }
        checkActive()
        val merged = mutableListOf<Pair<Instant, Instant>>()
        for (event in events) {
            val from = maxOf(event.start, validated.start)
            val until = minOf(event.end, validated.end)
            if (!until.isAfter(from)) continue
            val last = merged.lastOrNull()
            if (last == null || last.second.isBefore(from)) {
                if (maxIntervals != null && merged.size >= maxIntervals) {
                    throw IllegalStateException("Merged busy intervals exceed configured limit ($maxIntervals)")
                }
                merged.add(from to until)
            } else if (until.isAfter(last.second)) {
                merged[merged.lastIndex] = last.first to until
            }
        }
        val busy = JSONArray()
        for ((from, until) in merged) {
            busy.put(JSONObject().put("start", from.toString()).put("end", until.toString()))
        }
        return JSONObject()
            .put("coverage", "busy_only")
            .put("zone", zoneProvider().id)
            .put("busy", busy)
            .put("count", busy.length())
            .put("start", validated.start.toString())
            .put("end", validated.end.toString())
            .put("calendar_ids", JSONArray(validated.calendarIds.sorted()))
            .put("truncated", false)
    }

    fun preflightWireCreate(
        arguments: JSONObject,
        writableCalendarIds: Set<String>,
        defaultCalendarId: String? = null,
        pinnedCalendarId: String? = null,
    ): MobileCalendarCreateInput {
        check(backend.hasWritePermission()) { "Calendar write permission not granted" }
        require(writableCalendarIds.isNotEmpty()) { "No writable calendars are shared with this agent" }
        val fields = parseCalendarCreateArguments(arguments)
        val targetCalendarId =
            resolveTargetWritableCalendar(
                requested = fields.requestedCalendarId,
                writableCalendarIds = writableCalendarIds,
                defaultCalendarId = defaultCalendarId,
                pinnedCalendarId = pinnedCalendarId,
            )
        return MobileCalendarCreateInput(
            title = fields.title,
            start = fields.start,
            end = fields.end,
            notes = fields.notes,
            calendarId = targetCalendarId,
            timezone = zoneProvider(),
        )
    }

    /** Executes upstream v2.0.4 `calendar.create` with only declared wire fields. */
    fun executeWireCreate(
        arguments: JSONObject,
        writableCalendarIds: Set<String>,
        defaultCalendarId: String? = null,
        pinnedCalendarId: String? = null,
        beforeCommit: () -> Unit = {},
        onCommitted: () -> Unit = {},
    ): JSONObject {
        val input = preflightWireCreate(arguments, writableCalendarIds, defaultCalendarId, pinnedCalendarId)
        val created = backend.createEvent(input, beforeCommit, onCommitted)
        return created.toWireJson().put("created", true)
    }

    fun updateEvent(
        input: MobileCalendarUpdateInput,
        writableCalendarIds: Set<String>,
        beforeCommit: () -> Unit = {},
        onCommitted: () -> Unit = {},
    ): MobileCalendarEventRecord {
        check(backend.hasWritePermission()) { "Calendar write permission not granted" }
        require(input.eventId.isNotBlank()) { "eventId is required" }
        val effectiveWritable = resolveAuthorizedWritableIds(writableCalendarIds)
        val existing = requireNotNull(backend.getEventById(input.eventId)) { "Event not found: ${input.eventId}" }
        require(existing.calendarId in effectiveWritable) {
            "Calendar ${existing.calendarId} is not shared for writing"
        }
        if (input.calendarId != null) {
            require(input.calendarId in effectiveWritable) {
                "Destination calendar ${input.calendarId} is not shared for writing"
            }
        }
        val nextStart = input.start ?: existing.start
        val nextEnd = input.end ?: existing.end
        require(nextEnd.isAfter(nextStart)) { "end must be after start" }
        if (input.title != null) {
            require(input.title.trim().isNotEmpty() && input.title.length <= 1000 && input.title.none(Char::isISOControl)) {
                "Invalid event title"
            }
        }
        if (input.rrule != null) {
            CalendarRecurrenceRule.parse(input.rrule)
        }
        input.reminderMinutes?.forEach { minutes ->
            require(minutes in 0..40_320) { "Reminder minutes out of range: $minutes" }
        }
        validateRecurringScope(existing, input.recurrenceScope, input.instanceStart, masterOnlyBackend = false)
        return backend.updateEvent(input, beforeCommit, onCommitted)
    }

    fun deleteEvent(
        eventId: String,
        writableCalendarIds: Set<String>,
        beforeCommit: () -> Unit = {},
        onCommitted: () -> Unit = {},
        recurrenceScope: CalendarRecurrenceScope? = null,
        instanceStart: Instant? = null,
    ): Boolean {
        check(backend.hasWritePermission()) { "Calendar write permission not granted" }
        require(eventId.isNotBlank()) { "eventId is required" }
        val effectiveWritable = resolveAuthorizedWritableIds(writableCalendarIds)
        val existing = requireNotNull(backend.getEventById(eventId)) { "Event not found: $eventId" }
        require(existing.calendarId in effectiveWritable) {
            "Calendar ${existing.calendarId} is not shared for deletion"
        }
        validateRecurringScope(existing, recurrenceScope, instanceStart, masterOnlyBackend = false)
        return backend.deleteEvent(eventId, recurrenceScope, instanceStart, beforeCommit, onCommitted)
    }

    /** Finds all overlapping non-canceled busy event pairs. */
    fun findConflicts(events: List<MobileCalendarEventRecord>): List<CalendarConflictPair> {
        val active =
            events
                .filter { it.availability != "free" && it.status != "canceled" && it.end.isAfter(it.start) }
                .sortedWith(compareBy<MobileCalendarEventRecord> { it.start }.thenBy { it.end })
        val conflicts = mutableListOf<CalendarConflictPair>()
        for (i in active.indices) {
            val a = active[i]
            for (j in i + 1 until active.size) {
                val b = active[j]
                if (!b.start.isBefore(a.end)) break
                val overlapStart = maxOf(a.start, b.start)
                val overlapEnd = minOf(a.end, b.end)
                if (overlapEnd.isAfter(overlapStart)) {
                    conflicts.add(CalendarConflictPair(a, b, overlapStart, overlapEnd))
                }
            }
        }
        return conflicts
    }

    /** Finds contiguous free gaps of at least [minDuration] inside [windowStart]..[windowEnd]. */
    fun findFreeSlots(
        events: List<MobileCalendarEventRecord>,
        windowStart: Instant,
        windowEnd: Instant,
        minDuration: Duration,
    ): List<CalendarFreeSlot> {
        require(windowEnd.isAfter(windowStart)) { "windowEnd must be after windowStart" }
        require(!minDuration.isZero && !minDuration.isNegative) { "minDuration must be positive" }
        val busy =
            events
                .filter { it.availability != "free" && it.status != "canceled" }
                .mapNotNull { event ->
                    val s = maxOf(event.start, windowStart)
                    val e = minOf(event.end, windowEnd)
                    if (e.isAfter(s)) s to e else null
                }.sortedBy { it.first }
        val slots = mutableListOf<CalendarFreeSlot>()
        var cursor = windowStart
        for ((busyStart, busyEnd) in busy) {
            if (busyStart.isAfter(cursor) && Duration.between(cursor, busyStart) >= minDuration) {
                slots.add(CalendarFreeSlot(cursor, busyStart))
            }
            if (busyEnd.isAfter(cursor)) cursor = busyEnd
        }
        if (windowEnd.isAfter(cursor) && Duration.between(cursor, windowEnd) >= minDuration) {
            slots.add(CalendarFreeSlot(cursor, windowEnd))
        }
        return slots
    }

    private fun parseOptionalStringField(
        arguments: JSONObject,
        key: String,
        allowNewline: Boolean,
    ): String? = parseCalendarOptionalStringField(arguments, key, allowNewline)

    private fun parseRequestedCalendarIds(
        arguments: JSONObject,
        allowedCalendarIds: Set<String>,
    ): Set<String> {
        if (!arguments.has("calendar_ids") || arguments.isNull("calendar_ids")) {
            return allowedCalendarIds
        }
        val array =
            arguments.opt("calendar_ids") as? JSONArray
                ?: throw IllegalArgumentException("calendar_ids must be an array")
        if (array.length() == 0) return allowedCalendarIds
        val selected = mutableSetOf<String>()
        for (i in 0 until array.length()) {
            val raw =
                array.opt(i) as? String
                    ?: throw IllegalArgumentException("calendar_ids must contain strings")
            val id = raw.trim()
            require(id.isNotEmpty() && id in allowedCalendarIds) {
                "Calendar '$id' is not shared with this agent"
            }
            selected.add(id)
        }
        return selected
    }

    private fun resolveAuthorizedWritableIds(writableCalendarIds: Set<String>): Set<String> {
        val realWritableIds = backend.listCalendars(includeReadOnly = false).mapTo(hashSetOf()) { it.id }
        val effective = writableCalendarIds.intersect(realWritableIds)
        require(effective.isNotEmpty()) { "No writable calendars are shared with this agent" }
        return effective
    }

    private fun resolveTargetWritableCalendar(
        requested: String?,
        writableCalendarIds: Set<String>,
        defaultCalendarId: String?,
        pinnedCalendarId: String? = null,
    ): String {
        val realWritable = backend.listCalendars(includeReadOnly = false)
        val realWritableIds = realWritable.mapTo(hashSetOf()) { it.id }
        val effectiveWritable = writableCalendarIds.intersect(realWritableIds)
        require(effectiveWritable.isNotEmpty()) { "No writable calendars are shared with this agent" }
        if (pinnedCalendarId != null) {
            if (requested != null && requested != pinnedCalendarId) {
                throw PreWriteRefusalException("请求的目标日历与已确认目标不一致，未写入")
            }
            if (pinnedCalendarId !in effectiveWritable) {
                throw PreWriteRefusalException("已确认的目标日历已不可用，未写入其他日历")
            }
            return pinnedCalendarId
        }
        if (requested != null) {
            require(requested in effectiveWritable) {
                "Calendar '$requested' is not shared for writing"
            }
            return requested
        }
        if (defaultCalendarId != null && defaultCalendarId in effectiveWritable) {
            return defaultCalendarId
        }
        if (effectiveWritable.size == 1) {
            return effectiveWritable.first()
        }
        val effectiveCalendars = realWritable.filter { it.id in effectiveWritable }
        val primary = reliableSinglePrimaryCalendar(effectiveCalendars)
        if (primary != null) return primary.id
        throw IllegalArgumentException(
            "Multiple writable calendars are shared; pass calendar_id from mobile_devices",
        )
    }
}

internal fun parseIsoInstantWithTimezone(
    raw: String,
    fieldName: String,
): Instant {
    val trimmed = raw.trim()
    require(trimmed.isNotEmpty()) { "$fieldName is an ISO 8601 date and time with timezone" }
    return try {
        OffsetDateTime.parse(trimmed).toInstant()
    } catch (_: Exception) {
        throw IllegalArgumentException("$fieldName is an ISO 8601 date and time with timezone")
    }
}

private val rfc2445DurationRegex =
    Regex("^P(?:(\\d+)W)?(?:(\\d+)D)?(?:T?(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?)?$", RegexOption.IGNORE_CASE)

/**
 * Parses both ISO-8601 (`PT3600S`, `P1DT2H`) and Android CalendarProvider RFC 2445 (`P3600S`,
 * `P1D`, `P2W`) duration strings into positive milliseconds.
 */
internal fun parseCalendarProviderDurationMillis(raw: String?): Long? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    runCatching { Duration.parse(trimmed).toMillis() }.getOrNull()?.takeIf { it > 0L }?.let { return it }
    val match = rfc2445DurationRegex.matchEntire(trimmed) ?: return null
    val weeks = match.groupValues[1].toLongOrNull() ?: 0L
    val days = match.groupValues[2].toLongOrNull() ?: 0L
    val hours = match.groupValues[3].toLongOrNull() ?: 0L
    val minutes = match.groupValues[4].toLongOrNull() ?: 0L
    val seconds = match.groupValues[5].toLongOrNull() ?: 0L
    val hasAnyPart = match.groupValues.drop(1).any { it.isNotEmpty() }
    if (!hasAnyPart) return null
    val totalSeconds =
        weeks * 7L * 86_400L +
            days * 86_400L +
            hours * 3_600L +
            minutes * 60L +
            seconds
    return (totalSeconds * 1000L).takeIf { it > 0L }
}

/**
 * Converts a local-timezone all-day range to the UTC-midnight `[dtstart, dtend]` millisecond
 * timestamps required by Android `CalendarContract.Events` when `ALL_DAY = 1`.
 */
internal fun toCalendarProviderAllDayRange(
    start: Instant,
    end: Instant,
    zone: ZoneId,
): Pair<Long, Long> {
    val startDate = start.atZone(zone).toLocalDate()
    val endZoned = end.atZone(zone)
    val exclusiveEndDate =
        if (endZoned.toLocalTime() == LocalTime.MIDNIGHT && endZoned.toLocalDate().isAfter(startDate)) {
            endZoned.toLocalDate()
        } else {
            maxOf(startDate.plusDays(1), endZoned.toLocalDate().plusDays(1))
        }
    val utcStartMs = startDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    val utcEndMs = exclusiveEndDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    return utcStartMs to utcEndMs
}

internal fun normalizeCalendarInstanceTime(
    millis: Long,
    allDay: Boolean,
    zone: ZoneId,
): Long {
    if (!allDay) return millis
    return Instant
        .ofEpochMilli(millis)
        .atZone(ZoneOffset.UTC)
        .toLocalDate()
        .atStartOfDay(zone)
        .toInstant()
        .toEpochMilli()
}

internal class AndroidCalendarProviderBackend(
    context: Context,
    private val zoneProvider: () -> ZoneId = ZoneId::systemDefault,
) : CalendarProviderBackend {
    private val app = context.applicationContext
    private val resolver = app.contentResolver

    override fun hasReadPermission(): Boolean =
        app.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    override fun hasWritePermission(): Boolean =
        hasReadPermission() &&
            app.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED

    override fun listCalendars(includeReadOnly: Boolean): List<MobileCalendarInfo> =
        wrapCalendarPermission {
            check(hasReadPermission()) { "READ_CALENDAR not granted" }
            val minLevel =
                if (includeReadOnly) Calendars.CAL_ACCESS_READ else Calendars.CAL_ACCESS_CONTRIBUTOR
            val projection =
                arrayOf(
                    Calendars._ID,
                    Calendars.CALENDAR_DISPLAY_NAME,
                    Calendars.ACCOUNT_NAME,
                    Calendars.ACCOUNT_TYPE,
                    Calendars.CALENDAR_ACCESS_LEVEL,
                    Calendars.IS_PRIMARY,
                    Calendars.CALENDAR_COLOR,
                )
            checkNotNull(
                resolver.query(
                    Calendars.CONTENT_URI,
                    projection,
                    "${Calendars.VISIBLE} = 1 AND ${Calendars.CALENDAR_ACCESS_LEVEL} >= ?",
                    arrayOf(minLevel.toString()),
                    Calendars.CALENDAR_DISPLAY_NAME,
                ),
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(0)
                        if (id <= 0L) continue
                        val title = cursor.getString(1).orEmpty().ifBlank { "日历" }
                        val access = cursor.getInt(4)
                        add(
                            MobileCalendarInfo(
                                id = id.toString(),
                                providerId = id,
                                title = title,
                                accountName = cursor.getString(2).orEmpty(),
                                accountType = cursor.getString(3).orEmpty(),
                                writable = access >= Calendars.CAL_ACCESS_CONTRIBUTOR,
                                primary = !cursor.isNull(5) && cursor.getInt(5) == 1,
                                color = if (cursor.isNull(6)) null else cursor.getInt(6),
                            ),
                        )
                    }
                }
            }
        }

    override fun queryEvents(
        calendarIds: Set<String>,
        start: Instant,
        end: Instant,
        zone: ZoneId,
    ): List<MobileCalendarEventRecord> =
        wrapCalendarPermission {
            check(hasReadPermission()) { "READ_CALENDAR not granted" }
            val numericIds = calendarIds.mapNotNull { it.toLongOrNull() }
            if (numericIds.isEmpty()) return@wrapCalendarPermission emptyList()
            val uriBuilder = Instances.CONTENT_URI.buildUpon()
            ContentUris.appendId(uriBuilder, start.minusSeconds(86_400).toEpochMilli())
            ContentUris.appendId(uriBuilder, end.plusSeconds(86_400).toEpochMilli())
            val placeholders = numericIds.joinToString(",") { "?" }
            val projection =
                arrayOf(
                    Instances.EVENT_ID,
                    Instances.CALENDAR_ID,
                    Instances.TITLE,
                    Instances.DESCRIPTION,
                    Instances.EVENT_LOCATION,
                    Instances.BEGIN,
                    Instances.END,
                    Instances.ALL_DAY,
                    Instances.EVENT_TIMEZONE,
                    Instances.RRULE,
                    Instances.AVAILABILITY,
                    Instances.STATUS,
                    Instances.SELF_ATTENDEE_STATUS,
                )
            checkNotNull(
                resolver.query(
                    uriBuilder.build(),
                    projection,
                    "${Instances.CALENDAR_ID} IN ($placeholders)",
                    numericIds.map(Long::toString).toTypedArray(),
                    "${Instances.BEGIN} ASC",
                ),
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        if ((!cursor.isNull(11) && cursor.getInt(11) == Events.STATUS_CANCELED) ||
                            cursor.getInt(12) == Attendees.ATTENDEE_STATUS_DECLINED
                        ) {
                            continue
                        }
                        val eventId = cursor.getLong(0)
                        val calId = cursor.getLong(1)
                        val allDay = cursor.getInt(7) != 0
                        val eventZone = resolveCalendarEventZone(cursor.getString(8), zone)
                        val beginMs = normalizeCalendarInstanceTime(cursor.getLong(5), allDay, eventZone)
                        val endMs = normalizeCalendarInstanceTime(cursor.getLong(6), allDay, eventZone)
                        val rawReminders = queryEventRemindersRaw(eventId)
                        add(
                            MobileCalendarEventRecord(
                                id = eventId.toString(),
                                calendarId = calId.toString(),
                                title = cursor.getString(2).orEmpty(),
                                start = Instant.ofEpochMilli(beginMs),
                                end = Instant.ofEpochMilli(maxOf(endMs, beginMs)),
                                allDay = allDay,
                                notes = cursor.getString(3)?.takeIf { it.isNotEmpty() },
                                location = cursor.getString(4)?.takeIf { it.isNotEmpty() },
                                timezone = eventZone.id,
                                rrule = cursor.getString(9)?.takeIf { it.isNotEmpty() },
                                reminderMinutes = normalizeAlertReminderMinutes(rawReminders),
                                availability = mapAvailability(cursor.getInt(10)),
                                status = mapCalendarEventStatus(if (cursor.isNull(11)) null else cursor.getInt(11)),
                                rawAlertReminderMinutes = rawReminders,
                            ),
                        )
                    }
                }
            }
        }

    override fun getEventById(eventId: String): MobileCalendarEventRecord? =
        wrapCalendarPermission {
            check(hasReadPermission()) { "READ_CALENDAR not granted" }
            val numericId = eventId.toLongOrNull() ?: return@wrapCalendarPermission null
            val uri = ContentUris.withAppendedId(Events.CONTENT_URI, numericId)
            val projection =
                arrayOf(
                    Events._ID,
                    Events.CALENDAR_ID,
                    Events.TITLE,
                    Events.DESCRIPTION,
                    Events.EVENT_LOCATION,
                    Events.DTSTART,
                    Events.DTEND,
                    Events.ALL_DAY,
                    Events.EVENT_TIMEZONE,
                    Events.RRULE,
                    Events.AVAILABILITY,
                    Events.STATUS,
                    Events.DELETED,
                    Events.DURATION,
                )
            resolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst() || cursor.getInt(12) != 0) return@use null
                val allDay = cursor.getInt(7) != 0
                val eventZone = resolveCalendarEventZone(cursor.getString(8), zoneProvider())
                val rawStartMs = cursor.getLong(5)
                val rawEndMs =
                    if (!cursor.isNull(6)) {
                        cursor.getLong(6)
                    } else {
                        val durationMs = parseCalendarProviderDurationMillis(cursor.getString(13)) ?: 0L
                        rawStartMs + durationMs
                    }
                val startMs = normalizeCalendarInstanceTime(rawStartMs, allDay, eventZone)
                val endMs = normalizeCalendarInstanceTime(rawEndMs, allDay, eventZone)
                val rawReminders = queryEventRemindersRaw(numericId)
                MobileCalendarEventRecord(
                    id = cursor.getLong(0).toString(),
                    calendarId = cursor.getLong(1).toString(),
                    title = cursor.getString(2).orEmpty(),
                    start = Instant.ofEpochMilli(startMs),
                    end = Instant.ofEpochMilli(maxOf(endMs, startMs)),
                    allDay = allDay,
                    notes = cursor.getString(3)?.takeIf { it.isNotEmpty() },
                    location = cursor.getString(4)?.takeIf { it.isNotEmpty() },
                    timezone = eventZone.id,
                    rrule = cursor.getString(9)?.takeIf { it.isNotEmpty() },
                    reminderMinutes = normalizeAlertReminderMinutes(rawReminders),
                    availability = mapAvailability(cursor.getInt(10)),
                    status = mapCalendarEventStatus(if (cursor.isNull(11)) null else cursor.getInt(11)),
                    rawAlertReminderMinutes = rawReminders,
                )
            }
        }

    override fun createEvent(input: MobileCalendarCreateInput): MobileCalendarEventRecord = createEvent(input, {}, {})

    override fun createEvent(
        input: MobileCalendarCreateInput,
        beforeCommit: () -> Unit,
    ): MobileCalendarEventRecord = createEvent(input, beforeCommit) {}

    override fun createEvent(
        input: MobileCalendarCreateInput,
        beforeCommit: () -> Unit,
        onCommitted: () -> Unit,
    ): MobileCalendarEventRecord {
        check(hasWritePermission()) { "WRITE_CALENDAR not granted" }
        val calId = requireNotNull(input.calendarId?.toLongOrNull()) { "Numeric calendarId required" }
        val batchOps = buildCalendarCreateOperations(input, calId)
        val results =
            checkNotNull(
                executeCalendarBatchWithOrdering(
                    operations = batchOps,
                    beforeCommit = beforeCommit,
                    applyBatch = { ops ->
                        wrapCalendarPermission {
                            resolver.applyBatch(CalendarContract.AUTHORITY, toAndroidBatchOperations(ops))
                        }
                    },
                    didCommit = { it.firstOrNull()?.uri != null },
                    onCommitted = onCommitted,
                ),
            ) { "Failed to insert event" }
        val uri = checkNotNull(results.firstOrNull()?.uri) { "Failed to insert event" }
        val eventId = ContentUris.parseId(uri)
        check(eventId > 0L) { "Invalid inserted event id" }
        val created = checkNotNull(getEventById(eventId.toString())) { "Failed to read back created event" }
        check(created.calendarId == calId.toString() && created.title == input.title) {
            "Created event verification mismatch"
        }
        return created
    }

    override fun updateEvent(input: MobileCalendarUpdateInput): MobileCalendarEventRecord = updateEvent(input, {}, {})

    override fun updateEvent(
        input: MobileCalendarUpdateInput,
        beforeCommit: () -> Unit,
    ): MobileCalendarEventRecord = updateEvent(input, beforeCommit) {}

    override fun updateEvent(
        input: MobileCalendarUpdateInput,
        beforeCommit: () -> Unit,
        onCommitted: () -> Unit,
    ): MobileCalendarEventRecord {
        check(hasWritePermission()) { "WRITE_CALENDAR not granted" }
        val eventId = requireNotNull(input.eventId.toLongOrNull()) { "Numeric eventId required" }
        val existing = requireNotNull(getEventById(input.eventId)) { "Event not found" }
        validateRecurringScope(existing, input.recurrenceScope, input.instanceStart, masterOnlyBackend = true)
        val batchOps = buildCalendarUpdateOperations(input, existing, eventId, zoneProvider())
        val hasEventUpdate = batchOps.firstOrNull() is CalendarBatchOperation.UpdateEvent
        val results =
            executeCalendarBatchWithOrdering(
                operations = batchOps,
                beforeCommit = beforeCommit,
                applyBatch = { ops ->
                    wrapCalendarPermission {
                        resolver.applyBatch(CalendarContract.AUTHORITY, toAndroidBatchOperations(ops))
                    }
                },
                didCommit = { res -> !hasEventUpdate || (res.firstOrNull()?.count ?: 0) > 0 },
                onCommitted = onCommitted,
            )
        if (hasEventUpdate) {
            check((results?.firstOrNull()?.count ?: 0) > 0) {
                "Calendar provider did not update event $eventId"
            }
        }
        return checkNotNull(getEventById(input.eventId)) { "Failed to read back updated event" }
    }

    override fun deleteEvent(eventId: String): Boolean = deleteEvent(eventId, {}, {})

    override fun deleteEvent(
        eventId: String,
        beforeCommit: () -> Unit,
    ): Boolean = deleteEvent(eventId, beforeCommit) {}

    override fun deleteEvent(
        eventId: String,
        beforeCommit: () -> Unit,
        onCommitted: () -> Unit,
    ): Boolean = deleteEvent(eventId, null, null, beforeCommit, onCommitted)

    override fun deleteEvent(
        eventId: String,
        recurrenceScope: CalendarRecurrenceScope?,
        instanceStart: Instant?,
        beforeCommit: () -> Unit,
        onCommitted: () -> Unit,
    ): Boolean =
        wrapCalendarPermission {
            check(hasWritePermission()) { "WRITE_CALENDAR not granted" }
            val numericId = eventId.toLongOrNull() ?: return@wrapCalendarPermission false
            val existing = getEventById(eventId) ?: return@wrapCalendarPermission false
            validateRecurringScope(existing, recurrenceScope, instanceStart, masterOnlyBackend = true)
            beforeCommit()
            val uri = ContentUris.withAppendedId(Events.CONTENT_URI, numericId)
            val deleted = resolver.delete(uri, null, null) > 0
            if (deleted) onCommitted()
            deleted
        }

    private fun toAndroidBatchOperations(operations: List<CalendarBatchOperation>): ArrayList<ContentProviderOperation> =
        ArrayList(operations.map(::toAndroidBatchOperation))

    private fun toAndroidBatchOperation(operation: CalendarBatchOperation): ContentProviderOperation =
        when (operation) {
            is CalendarBatchOperation.InsertEvent -> {
                val values =
                    ContentValues().apply {
                        put(Events.CALENDAR_ID, operation.calendarId)
                        put(Events.TITLE, operation.title)
                        if (operation.notes != null) put(Events.DESCRIPTION, operation.notes)
                        if (operation.location != null) put(Events.EVENT_LOCATION, operation.location)
                        put(Events.DTSTART, operation.dtStartMs)
                        if (operation.dtEndMs != null) put(Events.DTEND, operation.dtEndMs)
                        put(Events.ALL_DAY, if (operation.allDay) 1 else 0)
                        put(Events.EVENT_TIMEZONE, operation.eventTimezone)
                        if (!operation.rrule.isNullOrEmpty()) put(Events.RRULE, operation.rrule)
                        if (!operation.duration.isNullOrEmpty()) put(Events.DURATION, operation.duration)
                    }
                ContentProviderOperation
                    .newInsert(Events.CONTENT_URI)
                    .withValues(values)
                    .build()
            }
            is CalendarBatchOperation.UpdateEvent -> {
                val values =
                    ContentValues().apply {
                        operation.calendarId?.let { put(Events.CALENDAR_ID, it) }
                        operation.title?.let { put(Events.TITLE, it) }
                        when {
                            operation.clearNotes -> putNull(Events.DESCRIPTION)
                            operation.notes != null -> put(Events.DESCRIPTION, operation.notes)
                        }
                        when {
                            operation.clearLocation -> putNull(Events.EVENT_LOCATION)
                            operation.location != null -> put(Events.EVENT_LOCATION, operation.location)
                        }
                        operation.allDay?.let { put(Events.ALL_DAY, if (it) 1 else 0) }
                        operation.eventTimezone?.let { put(Events.EVENT_TIMEZONE, it) }
                        operation.dtStartMs?.let { put(Events.DTSTART, it) }
                        when {
                            operation.clearDtEnd -> putNull(Events.DTEND)
                            operation.dtEndMs != null -> put(Events.DTEND, operation.dtEndMs)
                        }
                        when {
                            operation.clearRrule -> putNull(Events.RRULE)
                            operation.rrule != null -> put(Events.RRULE, operation.rrule)
                        }
                        when {
                            operation.clearDuration -> putNull(Events.DURATION)
                            operation.duration != null -> put(Events.DURATION, operation.duration)
                        }
                    }
                val uri = ContentUris.withAppendedId(Events.CONTENT_URI, operation.eventId)
                ContentProviderOperation
                    .newUpdate(uri)
                    .withValues(values)
                    .withExpectedCount(1)
                    .build()
            }
            is CalendarBatchOperation.DeleteAlertReminders ->
                ContentProviderOperation
                    .newDelete(Reminders.CONTENT_URI)
                    .withSelection(
                        "${Reminders.EVENT_ID} = ? AND ${Reminders.METHOD} = ?",
                        arrayOf(operation.eventId.toString(), Reminders.METHOD_ALERT.toString()),
                    ).build()
            is CalendarBatchOperation.InsertAlertReminder -> {
                val builder =
                    ContentProviderOperation
                        .newInsert(Reminders.CONTENT_URI)
                        .withValue(Reminders.MINUTES, operation.minutes)
                        .withValue(Reminders.METHOD, operation.method)
                if (operation.eventBackRefIndex != null) {
                    builder.withValueBackReference(Reminders.EVENT_ID, operation.eventBackRefIndex)
                } else {
                    builder.withValue(Reminders.EVENT_ID, checkNotNull(operation.eventId))
                }
                builder.build()
            }
        }

    private inline fun <T> wrapCalendarPermission(block: () -> T): T =
        try {
            block()
        } catch (error: SecurityException) {
            throw IllegalStateException("Calendar permission not granted", error)
        }

    private fun queryEventRemindersRaw(eventId: Long): List<Int> =
        resolver
            .query(
                Reminders.CONTENT_URI,
                arrayOf(Reminders.MINUTES),
                "${Reminders.EVENT_ID} = ? AND ${Reminders.METHOD} = ?",
                arrayOf(eventId.toString(), Reminders.METHOD_ALERT.toString()),
                "${Reminders.MINUTES} ASC",
            )?.use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        add(cursor.getInt(0))
                    }
                }
            }.orEmpty()

    private fun mapAvailability(value: Int): String =
        when (value) {
            Events.AVAILABILITY_FREE -> "free"
            Events.AVAILABILITY_TENTATIVE -> "tentative"
            else -> "busy"
        }
}
