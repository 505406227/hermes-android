package app.hermes.android.gateway

import okio.BufferedSink
import okio.buffer
import okio.sink
import okio.source
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Protocol constants for the strictly local embedded-gateway calendar bridge.
 *
 * Channel isolation invariant: this channel is independent from `CONNECTOR_V2` and is never
 * registered as a remote connector capability. System Calendar is the single owner of events
 * and reminders (never double-written to `AlarmManager`).
 */
internal object LocalCalendarBridgeProtocol {
    const val CHANNEL = "LOCAL_CALENDAR_BRIDGE"
    const val REMINDER_OWNER = "system_calendar"
    const val BRIDGE_PATH = "/phone/calendar"
    const val PORT_ENV = "PHONE_CALENDAR_PORT"
    const val GRANT_ENV = "PHONE_CALENDAR_GRANT"
    const val MAX_REQUEST_BYTES = 65_536L
    const val MAX_TITLE_LEN = 1_000
    const val MAX_NOTES_LEN = 4_000
    const val MAX_LOCATION_LEN = 1_000
    const val MAX_QUERY_LEN = 200
    const val MAX_RRULE_LEN = 512
    const val MAX_REMINDER_MINUTES = 40_320
    const val MAX_REMINDERS_COUNT = 16
    const val MAX_CALENDAR_IDS = 50
    const val MAX_LIST_LIMIT = 200

    val GRANT_REGEX = Regex("[a-f0-9]{64}")
    val ISO_TZ_REGEX = Regex(
        "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}(?::\\d{2}(?:\\.\\d{1,9})?)?(?:Z|[+-]\\d{2}:\\d{2})",
    )
    val VALID_ACTIONS = setOf(
        "list_calendars",
        "list",
        "find",
        "create",
        "reschedule",
        "update",
        "delete",
    )
    val ACTION_ALLOWED_KEYS: Map<String, Set<String>> = mapOf(
        "list_calendars" to setOf("action", "channel"),
        "list" to setOf("action", "channel", "start", "end", "calendar_ids", "query", "limit"),
        "find" to setOf("action", "channel", "query", "start", "end", "calendar_ids", "limit"),
        "create" to setOf(
            "action",
            "channel",
            "title",
            "start",
            "end",
            "calendar_id",
            "timezone",
            "all_day",
            "notes",
            "location",
            "rrule",
            "reminder_minutes",
        ),
        "reschedule" to setOf(
            "action",
            "channel",
            "event_id",
            "query",
            "window_start",
            "window_end",
            "calendar_ids",
            "new_start",
            "new_end",
            "timezone",
            "reminder_minutes",
            "recurrence_scope",
            "instance_start",
        ),
        "update" to setOf(
            "action",
            "channel",
            "event_id",
            "query",
            "window_start",
            "window_end",
            "calendar_ids",
            "title",
            "start",
            "end",
            "calendar_id",
            "timezone",
            "all_day",
            "notes",
            "clear_notes",
            "location",
            "clear_location",
            "rrule",
            "clear_rrule",
            "reminder_minutes",
            "recurrence_scope",
            "instance_start",
        ),
        "delete" to setOf(
            "action",
            "channel",
            "event_id",
            "query",
            "window_start",
            "window_end",
            "calendar_ids",
            "recurrence_scope",
            "instance_start",
        ),
    )
    val MUTABLE_UPDATE_FIELDS = setOf(
        "title",
        "start",
        "end",
        "calendar_id",
        "timezone",
        "all_day",
        "notes",
        "location",
        "rrule",
        "reminder_minutes",
    )
    val RRULE_FREQUENCIES = setOf("DAILY", "WEEKLY", "MONTHLY", "YEARLY")
    val RRULE_DAYS = setOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")
    val FORBIDDEN_PROXY_HEADERS = setOf(
        "origin",
        "sec-fetch-site",
        "referer",
        "x-forwarded-for",
        "forwarded",
        "x-real-ip",
    )
    val ALERT_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX")
}

internal enum class LocalCalendarOperation {
    READ,
    CREATE,
    UPDATE,
    DELETE,
}

internal enum class LocalCalendarRecurringScope(
    val wireValue: String,
) {
    THIS_ONLY("this_only"),
    FOLLOWING("following"),
    ALL("all"),
    ;

    companion object {
        fun fromWire(value: String): LocalCalendarRecurringScope? = entries.firstOrNull { it.wireValue == value }
    }
}

internal data class LocalCalendarInfo(
    val id: String,
    val title: String,
    val accountName: String = "",
    val accountType: String = "",
    val writable: Boolean,
    val primary: Boolean = false,
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("title", title)
            .put("account_name", accountName)
            .put("account_type", accountType)
            .put("writable", writable)
            .put("primary", primary)
}

internal data class LocalCalendarEvent(
    val id: String,
    val calendarId: String,
    val title: String,
    val start: Instant,
    val end: Instant,
    val allDay: Boolean = false,
    val notes: String? = null,
    val location: String? = null,
    val timezone: String,
    val rrule: String? = null,
    val reminderMinutes: List<Int> = emptyList(),
    val availability: String = "busy",
    val status: String = "confirmed",
) {
    val isRecurring: Boolean get() = !rrule.isNullOrBlank()

    fun resolvedZone(): ZoneId = runCatching { ZoneId.of(timezone) }.getOrDefault(ZoneOffset.UTC)

    fun normalizedReminders(): List<Int> =
        reminderMinutes
            .filter { it in 0..LocalCalendarBridgeProtocol.MAX_REMINDER_MINUTES }
            .distinct()
            .sorted()

    fun alertInstants(anchorStart: Instant = start): List<Pair<Instant, String>> {
        val zone = resolvedZone()
        return normalizedReminders().map { minutes ->
            val at = anchorStart.minusSeconds(minutes.toLong() * 60L)
            at to LocalCalendarBridgeProtocol.ALERT_FORMATTER.format(at.atZone(zone))
        }
    }

    fun toJson(): JSONObject {
        val zone = resolvedZone()
        val alerts = alertInstants().map { it.second }
        return JSONObject()
            .put("id", id)
            .put("calendar_id", calendarId)
            .put("title", title)
            .put("start", LocalCalendarBridgeProtocol.ALERT_FORMATTER.format(start.atZone(zone)))
            .put("end", LocalCalendarBridgeProtocol.ALERT_FORMATTER.format(end.atZone(zone)))
            .put("all_day", allDay)
            .put("timezone", timezone)
            .put("recurring", isRecurring)
            .put("reminder_minutes", JSONArray(normalizedReminders()))
            .put("alert_times", JSONArray(alerts))
            .put("availability", availability)
            .put("status", status)
            .put("reminder_owner", LocalCalendarBridgeProtocol.REMINDER_OWNER)
            .apply {
                if (!notes.isNullOrEmpty()) put("notes", notes)
                if (!location.isNullOrEmpty()) put("location", location)
                if (!rrule.isNullOrEmpty()) put("rrule", rrule)
            }
    }

    fun toCandidateJson(): JSONObject {
        val zone = resolvedZone()
        return JSONObject()
            .put("id", id)
            .put("calendar_id", calendarId)
            .put("title", title)
            .put("start", LocalCalendarBridgeProtocol.ALERT_FORMATTER.format(start.atZone(zone)))
            .put("end", LocalCalendarBridgeProtocol.ALERT_FORMATTER.format(end.atZone(zone)))
            .put("timezone", timezone)
            .put("recurring", isRecurring)
            .put("reminder_minutes", JSONArray(normalizedReminders()))
    }
}

internal data class LocalCalendarCreateCommand(
    val title: String,
    val start: Instant,
    val end: Instant,
    val calendarId: String,
    val timezone: ZoneId,
    val allDay: Boolean = false,
    val notes: String? = null,
    val location: String? = null,
    val rrule: String? = null,
    val reminderMinutes: List<Int> = emptyList(),
)

internal data class LocalCalendarUpdateCommand(
    val eventId: String,
    val scope: LocalCalendarRecurringScope? = null,
    val instanceStart: Instant? = null,
    val title: String? = null,
    val start: Instant? = null,
    val end: Instant? = null,
    val calendarId: String? = null,
    val timezone: ZoneId? = null,
    val allDay: Boolean? = null,
    val notes: String? = null,
    val clearNotes: Boolean = false,
    val location: String? = null,
    val clearLocation: Boolean = false,
    val rrule: String? = null,
    val clearRrule: Boolean = false,
    val reminderMinutes: List<Int>? = null,
)

internal data class LocalCalendarAuthRequest(
    val operation: LocalCalendarOperation,
    val calendarIds: Set<String> = emptySet(),
    val eventId: String? = null,
    val action: String = "",
)

internal data class LocalCalendarAuthDecision(
    val allowed: Boolean,
    val allowedCalendarIds: Set<String> = emptySet(),
    val writableCalendarIds: Set<String> = emptySet(),
    val code: String = "authorization_required",
    val reason: String = "Calendar authorization is required.",
)

/**
 * Policy seam wired in Stage 4 to `MobileGrantStore` / `MobileGrantPolicy` without coupling
 * this bridge to UI or connector code.
 */
internal interface LocalCalendarAuthorizer {
    fun authorize(request: LocalCalendarAuthRequest): LocalCalendarAuthDecision

    fun isActive(): Boolean = true
}

/**
 * Minimal adapter seam wired in Stage 4 to `MobileCalendarExecutor` / `CalendarProviderBackend`.
 *
 * Implementations MUST write events and reminders solely to the system Calendar provider (never
 * double-writing `AlarmManager`), and MUST throw [UnsupportedOperationException] if a recurring
 * scope (`this_only` / `following`) cannot be safely split without clobbering the master series.
 */
internal interface LocalCalendarAdapter {
    fun hasReadPermission(): Boolean

    fun hasWritePermission(): Boolean

    fun listCalendars(includeReadOnly: Boolean = true): List<LocalCalendarInfo>

    fun queryEvents(
        calendarIds: Set<String>,
        start: Instant,
        end: Instant,
    ): List<LocalCalendarEvent>

    fun findEvents(
        calendarIds: Set<String>,
        query: String?,
        start: Instant?,
        end: Instant?,
    ): List<LocalCalendarEvent>

    fun getEventById(eventId: String): LocalCalendarEvent?

    fun createEvent(
        command: LocalCalendarCreateCommand,
        beforeCommit: () -> Unit,
    ): LocalCalendarEvent

    fun updateEvent(
        command: LocalCalendarUpdateCommand,
        beforeCommit: () -> Unit,
    ): LocalCalendarEvent

    fun deleteEvent(
        eventId: String,
        scope: LocalCalendarRecurringScope?,
        instanceStart: Instant?,
        beforeCommit: () -> Unit,
    ): Boolean
}

internal class LocalCalendarBridgeException(
    val status: Int,
    val code: String,
    override val message: String,
    val candidates: List<LocalCalendarEvent> = emptyList(),
) : RuntimeException(message)

/**
 * Pure request validator and lifecycle coordinator for `phone_calendar` over
 * `LOCAL_CALENDAR_BRIDGE`. Fails closed on missing/revoked authorization, ambiguous matches,
 * missing/invalid timezones, invalid reminder offsets, and unscoped recurring mutations.
 */
internal class LocalCalendarBridgeHandler(
    private val adapter: LocalCalendarAdapter,
    private val authorizer: LocalCalendarAuthorizer,
) {
    data class Response(
        val status: Int,
        val body: JSONObject,
    )

    private data class ParsedTimestamp(
        val instant: Instant,
        val offset: ZoneOffset,
    )

    private data class ResolvedTarget(
        val event: LocalCalendarEvent,
        val scope: LocalCalendarRecurringScope?,
        val instanceStart: Instant?,
        val appliedScope: String,
    )

    fun handle(
        rawBody: String,
        isCancelled: () -> Boolean = { false },
    ): Response =
        try {
            if (isCancelled()) throw LocalCalendarBridgeException(409, "cancelled", "Request cancelled.")
            val json = parseRequestObject(rawBody)
            val action = requireString(json, "action", 32)
            if (action !in LocalCalendarBridgeProtocol.VALID_ACTIONS) {
                throw LocalCalendarBridgeException(400, "invalid_request", "Unsupported calendar action.")
            }
            validateAllowedKeys(json, action)
            val result =
                when (action) {
                    "list_calendars" -> handleListCalendars(isCancelled)
                    "list" -> handleList(json, isCancelled)
                    "find" -> handleFind(json, isCancelled)
                    "create" -> handleCreate(json, isCancelled)
                    "reschedule" -> handleReschedule(json, isCancelled)
                    "update" -> handleUpdate(json, isCancelled)
                    "delete" -> handleDelete(json, isCancelled)
                    else -> throw LocalCalendarBridgeException(400, "invalid_request", "Unsupported calendar action.")
                }
            result
                .put("channel", LocalCalendarBridgeProtocol.CHANNEL)
                .put("reminder_owner", LocalCalendarBridgeProtocol.REMINDER_OWNER)
            Response(200, result)
        } catch (err: LocalCalendarBridgeException) {
            errorResponse(err.status, err.code, err.message, err.candidates)
        } catch (_: UnsupportedOperationException) {
            errorResponse(
                501,
                "unsupported_recurrence_scope",
                "Requested recurrence scope is not supported without modifying the master series.",
            )
        } catch (_: IllegalStateException) {
            errorResponse(403, "authorization_required", "Calendar permission or authorization is unavailable.")
        } catch (_: Exception) {
            errorResponse(400, "invalid_request", "Invalid calendar request.")
        }

    private fun handleListCalendars(isCancelled: () -> Boolean): JSONObject {
        checkNotCancelled(isCancelled)
        val auth = requireAuthorized(LocalCalendarOperation.READ, emptySet(), null, "list_calendars")
        if (!adapter.hasReadPermission()) {
            throw LocalCalendarBridgeException(403, "authorization_required", "Calendar read permission is not granted.")
        }
        val visible = adapter.listCalendars(includeReadOnly = true).filter { it.id in auth.allowedCalendarIds }
        return JSONObject().put("calendars", JSONArray(visible.map { it.toJson() }))
    }

    private fun handleList(
        json: JSONObject,
        isCancelled: () -> Boolean,
    ): JSONObject {
        val start = parseTimestamp(json, "start")
        val end = parseTimestamp(json, "end")
        if (!end.instant.isAfter(start.instant)) {
            throw LocalCalendarBridgeException(400, "invalid_request", "end must be after start.")
        }
        val requestedIds = optionalCalendarIds(json)
        val query = optionalString(json, "query", LocalCalendarBridgeProtocol.MAX_QUERY_LEN, allowNewline = false)
        val limit = optionalLimit(json)
        val effectiveIds = resolveReadableCalendarIds(requestedIds, "list", isCancelled)
        val matches =
            adapter
                .queryEvents(effectiveIds, start.instant, end.instant)
                .filter { it.end.isAfter(start.instant) && it.start.isBefore(end.instant) }
                .filter { matchesQuery(it, query) }
                .sortedWith(compareBy<LocalCalendarEvent> { it.start }.thenBy { it.end }.thenBy { it.id })
        checkNotCancelled(isCancelled)
        val bounded = if (limit != null) matches.take(limit) else matches
        return JSONObject()
            .put("events", JSONArray(bounded.map { it.toJson() }))
            .put("count", bounded.size)
            .put("total", matches.size)
            .put("calendar_ids", JSONArray(effectiveIds.sorted()))
    }

    private fun handleFind(
        json: JSONObject,
        isCancelled: () -> Boolean,
    ): JSONObject {
        val query = optionalString(json, "query", LocalCalendarBridgeProtocol.MAX_QUERY_LEN, allowNewline = false)
        val (start, end) = optionalRange(json, "start", "end")
        if (query == null && start == null) {
            throw LocalCalendarBridgeException(400, "invalid_request", "find requires query or both start and end.")
        }
        val requestedIds = optionalCalendarIds(json)
        val limit = optionalLimit(json)
        val effectiveIds = resolveReadableCalendarIds(requestedIds, "find", isCancelled)
        val matches =
            adapter
                .findEvents(effectiveIds, query, start?.instant, end?.instant)
                .sortedWith(compareBy<LocalCalendarEvent> { it.start }.thenBy { it.end }.thenBy { it.id })
        checkNotCancelled(isCancelled)
        val bounded = if (limit != null) matches.take(limit) else matches
        return JSONObject()
            .put("events", JSONArray(bounded.map { it.toJson() }))
            .put("count", bounded.size)
            .put("total", matches.size)
            .put("calendar_ids", JSONArray(effectiveIds.sorted()))
    }

    private fun handleCreate(
        json: JSONObject,
        isCancelled: () -> Boolean,
    ): JSONObject {
        val title = requireString(json, "title", LocalCalendarBridgeProtocol.MAX_TITLE_LEN)
        val start = parseTimestamp(json, "start")
        val end = parseTimestamp(json, "end")
        if (!end.instant.isAfter(start.instant)) {
            throw LocalCalendarBridgeException(400, "invalid_request", "end must be after start.")
        }
        val requestedCalId = optionalString(json, "calendar_id", 128, allowNewline = false)
        val explicitZone = optionalTimezone(json)
        val allDay = optionalBoolean(json, "all_day") ?: false
        val notes = optionalString(json, "notes", LocalCalendarBridgeProtocol.MAX_NOTES_LEN, allowNewline = true)
        val location = optionalString(json, "location", LocalCalendarBridgeProtocol.MAX_LOCATION_LEN, allowNewline = false)
        val rrule = optionalRrule(json)
        if (rrule != null && explicitZone == null) {
            throw LocalCalendarBridgeException(400, "missing_timezone", "timezone is required for recurring events.")
        }
        val reminderMinutes = optionalReminderMinutes(json) ?: emptyList()
        val effectiveZone = explicitZone ?: start.offset
        checkNotCancelled(isCancelled)
        val requestedSet = if (requestedCalId != null) setOf(requestedCalId) else emptySet()
        val auth = requireAuthorized(LocalCalendarOperation.CREATE, requestedSet, null, "create")
        if (!adapter.hasWritePermission()) {
            throw LocalCalendarBridgeException(403, "authorization_required", "Calendar write permission is not granted.")
        }
        val targetCalendarId = resolveTargetWritableCalendar(requestedCalId, auth.writableCalendarIds)
        val command =
            LocalCalendarCreateCommand(
                title = title,
                start = start.instant,
                end = end.instant,
                calendarId = targetCalendarId,
                timezone = effectiveZone,
                allDay = allDay,
                notes = notes,
                location = location,
                rrule = rrule,
                reminderMinutes = reminderMinutes,
            )
        val created =
            adapter.createEvent(command) {
                recheckWriteAuthorization(LocalCalendarOperation.CREATE, targetCalendarId, null, "create", isCancelled)
            }
        val activeAlerts = created.alertInstants().map { it.second }
        return JSONObject()
            .put("created", true)
            .put("event", created.toJson())
            .put("active_alert_times", JSONArray(activeAlerts))
    }

    private fun handleReschedule(
        json: JSONObject,
        isCancelled: () -> Boolean,
    ): JSONObject {
        val newStart = parseTimestamp(json, "new_start")
        val newEnd =
            if (json.has("new_end") && !json.isNull("new_end")) {
                parseTimestamp(json, "new_end").also {
                    if (!it.instant.isAfter(newStart.instant)) {
                        throw LocalCalendarBridgeException(400, "invalid_request", "new_end must be after new_start.")
                    }
                }
            } else {
                null
            }
        val explicitZone = optionalTimezone(json)
        val requestedReminders = optionalReminderMinutes(json)
        val target = resolveMutationTarget(json, LocalCalendarOperation.UPDATE, "reschedule", isCancelled)
        val existing = target.event
        val baseStart = target.instanceStart ?: existing.start
        val baseDuration =
            Duration.between(existing.start, existing.end).takeIf { !it.isNegative && !it.isZero }
                ?: Duration.ofHours(1)
        val targetEnd = newEnd?.instant ?: newStart.instant.plus(baseDuration)
        val previousReminders = existing.normalizedReminders()
        val nextReminders = requestedReminders ?: previousReminders
        val previousZone = existing.resolvedZone()
        val previousAlerts = existing.alertInstants(baseStart)
        val command =
            LocalCalendarUpdateCommand(
                eventId = existing.id,
                scope = target.scope,
                instanceStart = target.instanceStart,
                start = newStart.instant,
                end = targetEnd,
                timezone = explicitZone,
                reminderMinutes = nextReminders,
            )
        val updated =
            adapter.updateEvent(command) {
                recheckWriteAuthorization(
                    LocalCalendarOperation.UPDATE,
                    existing.calendarId,
                    existing.id,
                    "reschedule",
                    isCancelled,
                )
            }
        val activeAlerts = updated.alertInstants()
        val activeInstants = activeAlerts.mapTo(hashSetOf()) { it.first }
        val silencedAlerts = previousAlerts.filter { it.first !in activeInstants }.map { it.second }
        return JSONObject()
            .put("updated", true)
            .put("event", updated.toJson())
            .put("previous_start", LocalCalendarBridgeProtocol.ALERT_FORMATTER.format(baseStart.atZone(previousZone)))
            .put(
                "previous_end",
                LocalCalendarBridgeProtocol.ALERT_FORMATTER.format(baseStart.plus(baseDuration).atZone(previousZone)),
            )
            .put("previous_reminder_minutes", JSONArray(previousReminders))
            .put("previous_alert_times", JSONArray(previousAlerts.map { it.second }))
            .put("active_alert_times", JSONArray(activeAlerts.map { it.second }))
            .put("silenced_alert_times", JSONArray(silencedAlerts))
            .put("applied_scope", target.appliedScope)
    }

    private fun handleUpdate(
        json: JSONObject,
        isCancelled: () -> Boolean,
    ): JSONObject {
        val clearNotes = optionalBoolean(json, "clear_notes") ?: false
        val clearLocation = optionalBoolean(json, "clear_location") ?: false
        val clearRrule = optionalBoolean(json, "clear_rrule") ?: false
        val hasMutation =
            clearNotes ||
                clearLocation ||
                clearRrule ||
                LocalCalendarBridgeProtocol.MUTABLE_UPDATE_FIELDS.any { json.has(it) && !json.isNull(it) }
        if (!hasMutation) {
            throw LocalCalendarBridgeException(400, "invalid_request", "update requires at least one mutable field.")
        }
        val title = optionalString(json, "title", LocalCalendarBridgeProtocol.MAX_TITLE_LEN, allowNewline = false)
        val (start, end) = optionalRange(json, "start", "end")
        val targetCalId = optionalString(json, "calendar_id", 128, allowNewline = false)
        val explicitZone = optionalTimezone(json)
        val allDay = optionalBoolean(json, "all_day")
        val notes = optionalString(json, "notes", LocalCalendarBridgeProtocol.MAX_NOTES_LEN, allowNewline = true)
        if (clearNotes && notes != null) {
            throw LocalCalendarBridgeException(400, "invalid_request", "Cannot specify both notes and clear_notes.")
        }
        val location =
            optionalString(
                json,
                "location",
                LocalCalendarBridgeProtocol.MAX_LOCATION_LEN,
                allowNewline = false,
            )
        if (clearLocation && location != null) {
            throw LocalCalendarBridgeException(
                400,
                "invalid_request",
                "Cannot specify both location and clear_location.",
            )
        }
        val rrule = optionalRrule(json)
        if (clearRrule && rrule != null) {
            throw LocalCalendarBridgeException(400, "invalid_request", "Cannot specify both rrule and clear_rrule.")
        }
        if (rrule != null && explicitZone == null) {
            throw LocalCalendarBridgeException(400, "missing_timezone", "timezone is required when setting rrule.")
        }
        val reminderMinutes = optionalReminderMinutes(json)
        val target = resolveMutationTarget(json, LocalCalendarOperation.UPDATE, "update", isCancelled)
        val existing = target.event
        if (targetCalId != null) {
            val destAuth = requireAuthorized(LocalCalendarOperation.UPDATE, setOf(targetCalId), existing.id, "update")
            if (targetCalId !in destAuth.writableCalendarIds) {
                throw LocalCalendarBridgeException(
                    403,
                    "calendar_not_authorized",
                    "Destination calendar is not authorized for writing.",
                )
            }
        }
        val baseStart = target.instanceStart ?: existing.start
        val previousAlerts = existing.alertInstants(baseStart)
        val previousReminders = existing.normalizedReminders()
        val command =
            LocalCalendarUpdateCommand(
                eventId = existing.id,
                scope = target.scope,
                instanceStart = target.instanceStart,
                title = title,
                start = start?.instant,
                end = end?.instant,
                calendarId = targetCalId,
                timezone = explicitZone,
                allDay = allDay,
                notes = notes,
                clearNotes = clearNotes,
                location = location,
                clearLocation = clearLocation,
                rrule = rrule,
                clearRrule = clearRrule,
                reminderMinutes = reminderMinutes,
            )
        val updated =
            adapter.updateEvent(command) {
                recheckWriteAuthorization(
                    LocalCalendarOperation.UPDATE,
                    existing.calendarId,
                    existing.id,
                    "update",
                    isCancelled,
                )
                if (targetCalId != null && targetCalId != existing.calendarId) {
                    recheckWriteAuthorization(
                        LocalCalendarOperation.UPDATE,
                        targetCalId,
                        existing.id,
                        "update",
                        isCancelled,
                    )
                }
            }
        val activeAlerts = updated.alertInstants()
        val activeInstants = activeAlerts.mapTo(hashSetOf()) { it.first }
        val silencedAlerts = previousAlerts.filter { it.first !in activeInstants }.map { it.second }
        return JSONObject()
            .put("updated", true)
            .put("event", updated.toJson())
            .put("previous_reminder_minutes", JSONArray(previousReminders))
            .put("previous_alert_times", JSONArray(previousAlerts.map { it.second }))
            .put("active_alert_times", JSONArray(activeAlerts.map { it.second }))
            .put("silenced_alert_times", JSONArray(silencedAlerts))
            .put("applied_scope", target.appliedScope)
    }

    private fun handleDelete(
        json: JSONObject,
        isCancelled: () -> Boolean,
    ): JSONObject {
        val target = resolveMutationTarget(json, LocalCalendarOperation.DELETE, "delete", isCancelled)
        val existing = target.event
        val baseStart = target.instanceStart ?: existing.start
        val silencedAlerts = existing.alertInstants(baseStart).map { it.second }
        val deleted =
            adapter.deleteEvent(existing.id, target.scope, target.instanceStart) {
                recheckWriteAuthorization(
                    LocalCalendarOperation.DELETE,
                    existing.calendarId,
                    existing.id,
                    "delete",
                    isCancelled,
                )
            }
        if (!deleted) {
            throw LocalCalendarBridgeException(404, "event_not_found", "Target calendar event was not found.")
        }
        return JSONObject()
            .put("deleted", true)
            .put("silent", true)
            .put("event_id", existing.id)
            .put("calendar_id", existing.calendarId)
            .put("applied_scope", target.appliedScope)
            .put("active_alert_times", JSONArray())
            .put("silenced_alert_times", JSONArray(silencedAlerts))
    }

    private fun resolveReadableCalendarIds(
        requestedIds: Set<String>,
        action: String,
        isCancelled: () -> Boolean,
    ): Set<String> {
        checkNotCancelled(isCancelled)
        val auth = requireAuthorized(LocalCalendarOperation.READ, requestedIds, null, action)
        if (!adapter.hasReadPermission()) {
            throw LocalCalendarBridgeException(403, "authorization_required", "Calendar read permission is not granted.")
        }
        val realIds = adapter.listCalendars(includeReadOnly = true).mapTo(hashSetOf()) { it.id }
        val allowed = auth.allowedCalendarIds.intersect(realIds)
        if (allowed.isEmpty()) {
            throw LocalCalendarBridgeException(403, "calendar_not_authorized", "No authorized calendars are available.")
        }
        if (requestedIds.isNotEmpty()) {
            if (!allowed.containsAll(requestedIds)) {
                throw LocalCalendarBridgeException(
                    403,
                    "calendar_not_authorized",
                    "Requested calendar is not authorized.",
                )
            }
            return requestedIds
        }
        return allowed
    }

    private fun resolveTargetWritableCalendar(
        requestedId: String?,
        authorizedWritableIds: Set<String>,
    ): String {
        val realWritable = adapter.listCalendars(includeReadOnly = false).filter { it.writable }
        val effective = realWritable.filter { it.id in authorizedWritableIds }
        if (effective.isEmpty()) {
            throw LocalCalendarBridgeException(403, "calendar_not_authorized", "No writable calendars are authorized.")
        }
        if (requestedId != null) {
            return effective.singleOrNull { it.id == requestedId }?.id
                ?: throw LocalCalendarBridgeException(
                    403,
                    "calendar_not_authorized",
                    "Requested calendar is not authorized for writing.",
                )
        }
        if (effective.size == 1) return effective.single().id
        val sameAccount = effective.map { it.accountName to it.accountType }.distinct().size == 1
        val primary = if (sameAccount) effective.singleOrNull { it.primary } else null
        return primary?.id
            ?: throw LocalCalendarBridgeException(
                409,
                "ambiguous_calendar_target",
                "Multiple writable calendars are authorized; specify calendar_id.",
            )
    }

    private fun resolveMutationTarget(
        json: JSONObject,
        operation: LocalCalendarOperation,
        action: String,
        isCancelled: () -> Boolean,
    ): ResolvedTarget {
        val eventId = optionalString(json, "event_id", 256, allowNewline = false)
        val query = optionalString(json, "query", LocalCalendarBridgeProtocol.MAX_QUERY_LEN, allowNewline = false)
        if (eventId == null && query == null) {
            throw LocalCalendarBridgeException(400, "invalid_request", "Either event_id or query is required.")
        }
        val (windowStart, windowEnd) = optionalRange(json, "window_start", "window_end")
        val requestedIds = optionalCalendarIds(json)
        val scope = optionalRecurrenceScope(json)
        val instanceStart =
            if (json.has("instance_start") && !json.isNull("instance_start")) {
                parseTimestamp(json, "instance_start").instant
            } else {
                null
            }
        val needsInstanceStart =
            scope == LocalCalendarRecurringScope.THIS_ONLY ||
                scope == LocalCalendarRecurringScope.FOLLOWING
        if (needsInstanceStart && instanceStart == null) {
            throw LocalCalendarBridgeException(
                400,
                "instance_start_required",
                "instance_start with explicit timezone is required for this_only or following.",
            )
        }
        checkNotCancelled(isCancelled)
        val auth = requireAuthorized(operation, requestedIds, eventId, action)
        if (!adapter.hasWritePermission()) {
            throw LocalCalendarBridgeException(403, "authorization_required", "Calendar write permission is not granted.")
        }
        val realWritableIds =
            adapter
                .listCalendars(includeReadOnly = false)
                .filter { it.writable }
                .mapTo(hashSetOf()) { it.id }
        val writableAllowed = auth.writableCalendarIds.intersect(realWritableIds)
        if (writableAllowed.isEmpty()) {
            throw LocalCalendarBridgeException(403, "calendar_not_authorized", "No writable calendars are authorized.")
        }
        val searchCalendars =
            if (requestedIds.isNotEmpty()) {
                if (!writableAllowed.containsAll(requestedIds)) {
                    throw LocalCalendarBridgeException(
                        403,
                        "calendar_not_authorized",
                        "Requested calendar is not authorized for writing.",
                    )
                }
                requestedIds
            } else {
                writableAllowed
            }
        val matched =
            if (eventId != null) {
                val event =
                    adapter.getEventById(eventId)
                        ?: throw LocalCalendarBridgeException(
                            404,
                            "event_not_found",
                            "Target calendar event was not found.",
                        )
                if (event.calendarId !in searchCalendars) {
                    throw LocalCalendarBridgeException(
                        403,
                        "calendar_not_authorized",
                        "Target event calendar is not authorized for writing.",
                    )
                }
                if (query != null && !event.title.contains(query, ignoreCase = true)) {
                    throw LocalCalendarBridgeException(
                        409,
                        "event_target_mismatch",
                        "event_id does not match the supplied query.",
                    )
                }
                event
            } else {
                val candidates = adapter.findEvents(searchCalendars, query, windowStart?.instant, windowEnd?.instant)
                when {
                    candidates.isEmpty() ->
                        throw LocalCalendarBridgeException(404, "event_not_found", "No matching calendar event found.")
                    candidates.size > 1 ->
                        throw LocalCalendarBridgeException(
                            409,
                            "ambiguous_event_match",
                            "Multiple events match query; specify event_id or narrow the window.",
                            candidates.take(20),
                        )
                    else -> candidates.single()
                }
            }
        if (matched.isRecurring && scope == null) {
            throw LocalCalendarBridgeException(
                409,
                "recurrence_scope_required",
                "Target event is recurring; specify recurrence_scope (this_only, following, or all).",
                listOf(matched),
            )
        }
        val appliedScope = if (matched.isRecurring) scope!!.wireValue else "single"
        return ResolvedTarget(
            event = matched,
            scope = if (matched.isRecurring) scope else null,
            instanceStart = if (matched.isRecurring) instanceStart else null,
            appliedScope = appliedScope,
        )
    }

    private fun requireAuthorized(
        operation: LocalCalendarOperation,
        calendarIds: Set<String>,
        eventId: String?,
        action: String,
    ): LocalCalendarAuthDecision {
        if (!authorizer.isActive()) {
            throw LocalCalendarBridgeException(403, "authorization_revoked", "Calendar authorization has been revoked.")
        }
        val decision = authorizer.authorize(LocalCalendarAuthRequest(operation, calendarIds, eventId, action))
        if (!decision.allowed) {
            throw LocalCalendarBridgeException(403, decision.code, decision.reason)
        }
        return decision
    }

    private fun recheckWriteAuthorization(
        operation: LocalCalendarOperation,
        calendarId: String,
        eventId: String?,
        action: String,
        isCancelled: () -> Boolean,
    ) {
        checkNotCancelled(isCancelled)
        if (!authorizer.isActive()) {
            throw LocalCalendarBridgeException(403, "authorization_revoked", "Calendar authorization has been revoked.")
        }
        val decision = authorizer.authorize(LocalCalendarAuthRequest(operation, setOf(calendarId), eventId, action))
        if (!decision.allowed || calendarId !in decision.writableCalendarIds) {
            throw LocalCalendarBridgeException(403, "authorization_revoked", "Calendar authorization has been revoked.")
        }
    }

    private fun checkNotCancelled(isCancelled: () -> Boolean) {
        if (isCancelled()) throw LocalCalendarBridgeException(409, "cancelled", "Request cancelled.")
    }

    private fun parseRequestObject(rawBody: String): JSONObject =
        try {
            val trimmed = rawBody.trim()
            if (!trimmed.startsWith("{")) {
                throw LocalCalendarBridgeException(400, "invalid_request", "Request body must be a JSON object.")
            }
            JSONObject(trimmed)
        } catch (err: LocalCalendarBridgeException) {
            throw err
        } catch (_: JSONException) {
            throw LocalCalendarBridgeException(400, "invalid_request", "Malformed JSON request.")
        }

    private fun validateAllowedKeys(
        json: JSONObject,
        action: String,
    ) {
        val allowed = LocalCalendarBridgeProtocol.ACTION_ALLOWED_KEYS.getValue(action)
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key !in allowed) {
                throw LocalCalendarBridgeException(400, "invalid_request", "Unsupported parameter for this action.")
            }
        }
        if (json.has("channel") && !json.isNull("channel")) {
            val channel = requireString(json, "channel", 64)
            if (channel != LocalCalendarBridgeProtocol.CHANNEL) {
                throw LocalCalendarBridgeException(403, "origin_forbidden", "Unsupported calendar bridge channel.")
            }
        }
    }

    private fun requireString(
        json: JSONObject,
        key: String,
        maxLen: Int,
        allowNewline: Boolean = false,
    ): String {
        if (!json.has(key) || json.isNull(key)) {
            throw LocalCalendarBridgeException(400, "invalid_request", "$key is required.")
        }
        val raw =
            json.opt(key) as? String
                ?: throw LocalCalendarBridgeException(400, "invalid_request", "$key must be a string.")
        if (raw.any { it.isISOControl() && !(allowNewline && (it == '\n' || it == '\r')) }) {
            throw LocalCalendarBridgeException(400, "invalid_request", "$key contains invalid control characters.")
        }
        val result = if (allowNewline) raw else raw.trim()
        if (result.isBlank() || result.length > maxLen) {
            throw LocalCalendarBridgeException(400, "invalid_request", "$key length must be 1..$maxLen.")
        }
        return result
    }

    private fun optionalString(
        json: JSONObject,
        key: String,
        maxLen: Int,
        allowNewline: Boolean,
    ): String? {
        if (!json.has(key) || json.isNull(key)) return null
        return requireString(json, key, maxLen, allowNewline)
    }

    private fun parseTimestamp(
        json: JSONObject,
        key: String,
    ): ParsedTimestamp {
        if (!json.has(key) || json.isNull(key)) {
            throw LocalCalendarBridgeException(
                400,
                "missing_timezone",
                "$key must be an ISO-8601 date-time with timezone.",
            )
        }
        val raw =
            (json.opt(key) as? String)?.trim()
                ?: throw LocalCalendarBridgeException(
                    400,
                    "missing_timezone",
                    "$key must be an ISO-8601 date-time with timezone.",
                )
        if (!LocalCalendarBridgeProtocol.ISO_TZ_REGEX.matches(raw)) {
            throw LocalCalendarBridgeException(
                400,
                "missing_timezone",
                "$key requires an explicit timezone offset (Z or +/-HH:MM).",
            )
        }
        return try {
            val odt = OffsetDateTime.parse(raw)
            ParsedTimestamp(odt.toInstant(), odt.offset)
        } catch (_: Exception) {
            throw LocalCalendarBridgeException(400, "invalid_request", "$key is not a valid ISO-8601 date-time.")
        }
    }

    private fun optionalRange(
        json: JSONObject,
        startKey: String,
        endKey: String,
    ): Pair<ParsedTimestamp?, ParsedTimestamp?> {
        val hasStart = json.has(startKey) && !json.isNull(startKey)
        val hasEnd = json.has(endKey) && !json.isNull(endKey)
        if (hasStart != hasEnd) {
            throw LocalCalendarBridgeException(
                400,
                "invalid_request",
                "$startKey and $endKey must be supplied together.",
            )
        }
        if (!hasStart) return null to null
        val start = parseTimestamp(json, startKey)
        val end = parseTimestamp(json, endKey)
        if (!end.instant.isAfter(start.instant)) {
            throw LocalCalendarBridgeException(400, "invalid_request", "$endKey must be after $startKey.")
        }
        return start to end
    }

    private fun optionalTimezone(json: JSONObject): ZoneId? {
        if (!json.has("timezone") || json.isNull("timezone")) return null
        val raw =
            (json.opt("timezone") as? String)?.trim()
                ?: throw LocalCalendarBridgeException(400, "invalid_timezone", "timezone must be an IANA timezone ID.")
        if (raw.isEmpty() || raw.contains("..") || raw.startsWith("/")) {
            throw LocalCalendarBridgeException(400, "invalid_timezone", "timezone must be an IANA timezone ID.")
        }
        return try {
            ZoneId.of(raw)
        } catch (_: Exception) {
            throw LocalCalendarBridgeException(400, "invalid_timezone", "timezone must be an IANA timezone ID.")
        }
    }

    private fun optionalReminderMinutes(json: JSONObject): List<Int>? {
        if (!json.has("reminder_minutes") || json.isNull("reminder_minutes")) return null
        val array =
            json.opt("reminder_minutes") as? JSONArray
                ?: throw LocalCalendarBridgeException(
                    400,
                    "invalid_reminder_offset",
                    "reminder_minutes must be an array of integers.",
                )
        if (array.length() > LocalCalendarBridgeProtocol.MAX_REMINDERS_COUNT) {
            throw LocalCalendarBridgeException(
                400,
                "invalid_reminder_offset",
                "reminder_minutes cannot exceed ${LocalCalendarBridgeProtocol.MAX_REMINDERS_COUNT} entries.",
            )
        }
        val result = sortedSetOf<Int>()
        for (i in 0 until array.length()) {
            val value = array.opt(i)
            val minutes =
                when (value) {
                    is Int -> value
                    is Long ->
                        if (value in 0L..LocalCalendarBridgeProtocol.MAX_REMINDER_MINUTES.toLong()) {
                            value.toInt()
                        } else {
                            throw LocalCalendarBridgeException(
                                400,
                                "invalid_reminder_offset",
                                "reminder_minutes entries must be integers in 0..40320.",
                            )
                        }
                    else ->
                        throw LocalCalendarBridgeException(
                            400,
                            "invalid_reminder_offset",
                            "reminder_minutes entries must be integers in 0..40320.",
                        )
                }
            if (minutes !in 0..LocalCalendarBridgeProtocol.MAX_REMINDER_MINUTES) {
                throw LocalCalendarBridgeException(
                    400,
                    "invalid_reminder_offset",
                    "reminder_minutes entries must be integers in 0..40320.",
                )
            }
            result.add(minutes)
        }
        return result.toList()
    }

    private fun optionalRrule(json: JSONObject): String? {
        val raw =
            optionalString(
                json,
                "rrule",
                LocalCalendarBridgeProtocol.MAX_RRULE_LEN,
                allowNewline = false,
            ) ?: return null
        val cleaned = if (raw.startsWith("RRULE:", ignoreCase = true)) raw.substring(6) else raw
        if (cleaned.isEmpty()) {
            throw LocalCalendarBridgeException(400, "invalid_rrule", "rrule cannot be empty.")
        }
        val parts = linkedMapOf<String, String>()
        for (segment in cleaned.split(';')) {
            if (segment.isEmpty()) continue
            val eq = segment.indexOf('=')
            if (eq <= 0 || eq == segment.lastIndex) {
                throw LocalCalendarBridgeException(400, "invalid_rrule", "Malformed rrule segment.")
            }
            val key = segment.substring(0, eq).trim().uppercase()
            val value = segment.substring(eq + 1).trim()
            if (key in parts || value.isEmpty()) {
                throw LocalCalendarBridgeException(400, "invalid_rrule", "Malformed or duplicate rrule key.")
            }
            parts[key] = value
        }
        val freq = parts["FREQ"]?.uppercase()
        if (freq == null || freq !in LocalCalendarBridgeProtocol.RRULE_FREQUENCIES) {
            throw LocalCalendarBridgeException(400, "invalid_rrule", "Unsupported rrule FREQ.")
        }
        if ((parts.keys - setOf("FREQ", "INTERVAL", "BYDAY", "COUNT", "UNTIL")).isNotEmpty()) {
            throw LocalCalendarBridgeException(400, "invalid_rrule", "Unsupported rrule parameter.")
        }
        parts["INTERVAL"]?.let {
            val n = it.toIntOrNull()
            if (n == null || n !in 1..365) {
                throw LocalCalendarBridgeException(400, "invalid_rrule", "rrule INTERVAL must be 1..365.")
            }
        }
        if ("COUNT" in parts && "UNTIL" in parts) {
            throw LocalCalendarBridgeException(400, "invalid_rrule", "rrule cannot specify both COUNT and UNTIL.")
        }
        parts["COUNT"]?.let {
            val n = it.toIntOrNull()
            if (n == null || n !in 1..1000) {
                throw LocalCalendarBridgeException(400, "invalid_rrule", "rrule COUNT must be 1..1000.")
            }
        }
        parts["BYDAY"]?.let { rawDays ->
            val days = rawDays.split(',').map { it.trim().uppercase() }.filter { it.isNotEmpty() }
            if (days.isEmpty() || days.any { it !in LocalCalendarBridgeProtocol.RRULE_DAYS }) {
                throw LocalCalendarBridgeException(400, "invalid_rrule", "Invalid rrule BYDAY token.")
            }
        }
        parts["UNTIL"]?.let { until ->
            if (!Regex("\\d{8}T\\d{6}Z|\\d{8}").matches(until)) {
                throw LocalCalendarBridgeException(400, "invalid_rrule", "Invalid rrule UNTIL format.")
            }
        }
        return cleaned
    }

    private fun optionalCalendarIds(json: JSONObject): Set<String> {
        if (!json.has("calendar_ids") || json.isNull("calendar_ids")) return emptySet()
        val array =
            json.opt("calendar_ids") as? JSONArray
                ?: throw LocalCalendarBridgeException(400, "invalid_request", "calendar_ids must be an array.")
        if (array.length() == 0 || array.length() > LocalCalendarBridgeProtocol.MAX_CALENDAR_IDS) {
            throw LocalCalendarBridgeException(400, "invalid_request", "calendar_ids must contain 1..50 entries.")
        }
        val ids = linkedSetOf<String>()
        for (i in 0 until array.length()) {
            val item =
                (array.opt(i) as? String)?.trim()
                    ?: throw LocalCalendarBridgeException(400, "invalid_request", "calendar_ids must contain strings.")
            if (item.isEmpty() || item.length > 128 || item.any(Char::isISOControl)) {
                throw LocalCalendarBridgeException(400, "invalid_request", "Invalid calendar_ids entry.")
            }
            ids.add(item)
        }
        return ids
    }

    private fun optionalBoolean(
        json: JSONObject,
        key: String,
    ): Boolean? {
        if (!json.has(key) || json.isNull(key)) return null
        return json.opt(key) as? Boolean
            ?: throw LocalCalendarBridgeException(400, "invalid_request", "$key must be a boolean.")
    }

    private fun optionalLimit(json: JSONObject): Int? {
        if (!json.has("limit") || json.isNull("limit")) return null
        val value = json.opt("limit")
        val limit =
            when (value) {
                is Int -> value
                is Long -> if (value in 1L..LocalCalendarBridgeProtocol.MAX_LIST_LIMIT.toLong()) value.toInt() else -1
                else -> -1
            }
        if (limit !in 1..LocalCalendarBridgeProtocol.MAX_LIST_LIMIT) {
            throw LocalCalendarBridgeException(400, "invalid_request", "limit must be an integer in 1..200.")
        }
        return limit
    }

    private fun optionalRecurrenceScope(json: JSONObject): LocalCalendarRecurringScope? {
        if (!json.has("recurrence_scope") || json.isNull("recurrence_scope")) return null
        val raw =
            json.opt("recurrence_scope") as? String
                ?: throw LocalCalendarBridgeException(
                    400,
                    "invalid_recurrence_scope",
                    "recurrence_scope must be one of: this_only, following, all.",
                )
        return LocalCalendarRecurringScope.fromWire(raw)
            ?: throw LocalCalendarBridgeException(
                400,
                "invalid_recurrence_scope",
                "recurrence_scope must be one of: this_only, following, all.",
            )
    }

    private fun matchesQuery(
        event: LocalCalendarEvent,
        query: String?,
    ): Boolean {
        if (query == null) return true
        return event.title.contains(query, ignoreCase = true) ||
            event.notes.orEmpty().contains(query, ignoreCase = true) ||
            event.location.orEmpty().contains(query, ignoreCase = true)
    }

    private fun errorResponse(
        status: Int,
        code: String,
        message: String,
        candidates: List<LocalCalendarEvent> = emptyList(),
    ): Response {
        val body =
            JSONObject()
                .put("error", message)
                .put("code", code)
                .put("channel", LocalCalendarBridgeProtocol.CHANNEL)
        if (candidates.isNotEmpty()) {
            body.put("candidates", JSONArray(candidates.map { it.toCandidateJson() }))
        }
        return Response(status, body)
    }
}

/**
 * Strictly local loopback HTTP server exposing `POST /phone/calendar` with an ephemeral
 * 256-bit bearer token, strict `Host` check, and explicit origin/proxy header rejection.
 */
internal class LocalCalendarBridge(
    private val handler: LocalCalendarBridgeHandler,
    val grant: String = generateGrant(),
) : Closeable {
    init {
        require(LocalCalendarBridgeProtocol.GRANT_REGEX.matches(grant)) { "Invalid ephemeral calendar grant" }
    }

    private val listener =
        ServerSocket().apply {
            reuseAddress = true
            try {
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8)
            } catch (error: IOException) {
                close()
                throw error
            }
        }

    val port: Int get() = listener.localPort
    val channel: String get() = LocalCalendarBridgeProtocol.CHANNEL

    private val expected = "Bearer $grant".toByteArray(Charsets.UTF_8)
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val permits = Semaphore(4)
    private val pool = Executors.newCachedThreadPool()

    @Volatile
    private var acceptFuture: Future<*>? = null

    init {
        acceptFuture =
            pool.submit {
                while (!listener.isClosed) {
                    val peer =
                        try {
                            listener.accept()
                        } catch (_: SocketException) {
                            break
                        } catch (_: IOException) {
                            break
                        }
                    if (!peer.inetAddress.isLoopbackAddress || !permits.tryAcquire()) {
                        runCatching { peer.close() }
                        continue
                    }
                    sockets.add(peer)
                    try {
                        pool.execute {
                            try {
                                peer.use(::serve)
                            } catch (_: Exception) {
                                // A malformed request or client abort ends only this connection.
                            } finally {
                                sockets.remove(peer)
                                permits.release()
                            }
                        }
                    } catch (_: RejectedExecutionException) {
                        runCatching { peer.close() }
                        sockets.remove(peer)
                        permits.release()
                    }
                }
            }
    }

    fun environment(): Map<String, String> =
        mapOf(
            LocalCalendarBridgeProtocol.PORT_ENV to port.toString(),
            LocalCalendarBridgeProtocol.GRANT_ENV to grant,
        )

    private fun serve(peer: Socket) {
        peer.soTimeout = 15_000
        val source = peer.source().buffer()
        val sink = peer.sink().buffer()
        val requestLine = source.readUtf8LineStrict(128)
        if (requestLine != "POST ${LocalCalendarBridgeProtocol.BRIDGE_PATH} HTTP/1.1") {
            return sink.writeJson(404, "invalid_request", "Not found.")
        }
        val headers = mutableMapOf<String, String>()
        var headerBytes = 0
        while (true) {
            val line = source.readUtf8LineStrict(8_192)
            if (line.isEmpty()) break
            headerBytes += line.length
            if (headerBytes > 32_768 || headers.size >= 64 || ':' !in line) {
                return sink.writeJson(400, "invalid_request", "Malformed HTTP headers.")
            }
            val key = line.substringBefore(':').lowercase()
            if (headers.put(key, line.substringAfter(':').trim()) != null) {
                return sink.writeJson(400, "invalid_request", "Duplicate HTTP header.")
            }
        }
        if (headers["host"] != "127.0.0.1:$port" || "transfer-encoding" in headers) {
            return sink.writeJson(400, "invalid_request", "Invalid loopback host or transfer encoding.")
        }
        if (LocalCalendarBridgeProtocol.FORBIDDEN_PROXY_HEADERS.any { it in headers }) {
            return sink.writeJson(403, "origin_forbidden", "Cross-origin or proxied requests are forbidden.")
        }
        if ("x-api-key" in headers) {
            return sink.writeJson(401, "unauthorized", "Invalid bearer authorization.")
        }
        val authBytes = headers["authorization"].orEmpty().toByteArray(Charsets.UTF_8)
        if (!MessageDigest.isEqual(expected, authBytes)) {
            return sink.writeJson(401, "unauthorized", "Invalid bearer authorization.")
        }
        val contentType = headers["content-type"].orEmpty().substringBefore(';').trim().lowercase()
        if (contentType != "application/json") {
            return sink.writeJson(415, "unsupported_media_type", "Content-Type must be application/json.")
        }
        val size =
            headers["content-length"]?.toLongOrNull()
                ?: return sink.writeJson(411, "invalid_request", "Content-Length is required.")
        if (size !in 2L..LocalCalendarBridgeProtocol.MAX_REQUEST_BYTES) {
            return sink.writeJson(413, "payload_too_large", "Request body exceeds size limit.")
        }
        val rawBytes = source.readByteArray(size)
        val rawBody =
            try {
                Charsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(rawBytes))
                    .toString()
            } catch (_: CharacterCodingException) {
                return sink.writeJson(400, "invalid_request", "Request body must be valid UTF-8.")
            }
        val cancelled = AtomicBoolean(false)
        val done = AtomicBoolean(false)
        peer.soTimeout = 0
        val watcher =
            runCatching {
                pool.submit {
                    try {
                        val input = peer.getInputStream()
                        while (!done.get()) {
                            if (input.read() == -1) {
                                if (!done.get()) cancelled.set(true)
                                break
                            }
                        }
                    } catch (_: IOException) {
                        if (!done.get()) cancelled.set(true)
                    }
                }
            }.getOrNull()
        try {
            val response = handler.handle(rawBody, cancelled::get)
            if (cancelled.get()) return
            sink.writePayload(response.status, response.body.toString().toByteArray(Charsets.UTF_8))
        } finally {
            done.set(true)
            runCatching { peer.close() }
            watcher?.cancel(false)
        }
    }

    private fun BufferedSink.writeJson(
        status: Int,
        code: String,
        message: String,
    ) {
        val body =
            JSONObject()
                .put("error", message)
                .put("code", code)
                .put("channel", LocalCalendarBridgeProtocol.CHANNEL)
                .toString()
                .toByteArray(Charsets.UTF_8)
        writePayload(status, body)
    }

    private fun BufferedSink.writePayload(
        status: Int,
        bytes: ByteArray,
    ) {
        val reason = if (status == 200) "OK" else "Error"
        writeUtf8(
            "HTTP/1.1 $status $reason\r\n" +
                "Connection: close\r\n" +
                "Cache-Control: no-store\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n\r\n",
        )
        write(bytes).flush()
    }

    override fun close() {
        runCatching { listener.close() }
        acceptFuture?.let { future ->
            try {
                future.get(1L, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: Exception) {
                // Timeout, cancellation, or execution failure must not block cleanup.
            }
        }
        sockets.forEach { runCatching { it.close() } }
        pool.shutdownNow()
        expected.fill(0)
    }

    companion object {
        fun generateGrant(): String =
            ByteArray(32)
                .also { SecureRandom().nextBytes(it) }
                .joinToString("") { "%02x".format(it) }
    }
}
