package app.hermes.android

import java.time.ZoneId

internal data class ReplyCalendar(
    val events: List<ReplyCalendarEvent>,
    val exportOnly: Boolean = false,
)

internal data class ReplyCalendarEvent(
    val title: String,
    val start: CalendarMoment,
    val end: CalendarMoment,
    val location: String?,
    val description: String?,
    val recurrenceRule: String?,
)

internal data class CalendarProperty(
    val name: String,
    val header: String,
    val value: String,
)

private val calendarName = Regex("[A-Za-z0-9-]+")

private fun String.calendarProperty(): CalendarProperty? {
    var quoted = false
    for ((index, char) in withIndex()) {
        if (char == '"') quoted = !quoted
        if (char == ':' && !quoted) {
            val header = substring(0, index)
            val name = header.substringBefore(';')
            if (!name.matches(calendarName)) return null
            return CalendarProperty(name.uppercase(), header, substring(index + 1))
        }
    }
    return null
}

// RFC 5545 continuation lines remove one leading space or tab before fields are decoded.
private fun unfoldedCalendarLines(body: String): Sequence<String> =
    sequence {
        var pending = StringBuilder()
        for (line in body.lineSequence()) {
            if (line.startsWith(' ') || line.startsWith('\t')) {
                pending.append(line, 1, line.length)
            } else {
                if (pending.isNotEmpty()) yield(pending.toString())
                pending = StringBuilder(line)
            }
        }
        if (pending.isNotEmpty()) yield(pending.toString())
    }

internal fun replyCalendarEvents(
    body: String,
    localZone: ZoneId = ZoneId.systemDefault(),
): List<ReplyCalendarEvent> = parseReplyCalendar(body, localZone)?.events.orEmpty()

// A draft can represent just one ordinary event. Keep the original file available instead
// when the calendar includes alarms, exceptions, invitations or unrepresentable siblings.
private val exportFields =
    setOf("EXDATE", "EXRULE", "RDATE", "RECURRENCE-ID", "ATTACH", "ATTENDEE", "ORGANIZER", "RELATED-TO", "URL")
private val uniqueFields = setOf("SUMMARY", "DTSTART", "DTEND", "DURATION", "STATUS", "UID")

private fun CalendarProperty.needsOriginalFile(): Boolean =
    when (name) {
        "CLASS" -> !value.trim().equals("PUBLIC", true)
        "STATUS" -> !value.trim().equals("CONFIRMED", true)
        "TRANSP" -> !value.trim().equals("OPAQUE", true)
        "RRULE" -> ';' in header
        else -> name in exportFields
    }

internal fun parseReplyCalendar(
    body: String,
    localZone: ZoneId = ZoneId.systemDefault(),
): ReplyCalendar? {
    if (!body.contains("BEGIN:", ignoreCase = true)) return null
    val events = linkedSetOf<ReplyCalendarEvent>()
    val ids = mutableSetOf<String>()
    val components = ArrayDeque<String>()
    val fields = mutableMapOf<String, CalendarProperty>()
    var eventParent: String? = null
    var started = false
    var invalid = false
    var exportOnly = false
    for (line in unfoldedCalendarLines(body.trimIndent().removePrefix("\uFEFF"))) {
        if (line.isBlank()) continue
        val property = line.calendarProperty()
        val parent = components.lastOrNull()
        if (property == null) {
            if (parent != "VEVENT") return null
            invalid = true
            continue
        }
        when {
            property.name == "BEGIN" -> {
                val kind = property.value.trimEnd().uppercase()
                if (';' in property.header || !kind.matches(calendarName)) return null
                when (kind) {
                    "VCALENDAR" -> {
                        if (started || eventParent != null) return null
                        eventParent = kind
                    }
                    "VEVENT" -> {
                        if (parent != eventParent) return null
                        started = true
                        invalid = false
                        fields.clear()
                    }
                    else -> {
                        if (parent == null) return null
                        exportOnly = true
                    }
                }
                components.addLast(kind)
            }
            property.name == "END" -> {
                if (';' in property.header || parent != property.value.trimEnd().uppercase()) return null
                components.removeLast()
                if (parent != "VEVENT") continue
                val event = if (invalid) null else decodeCalendarEvent(fields, localZone)
                if (event == null) {
                    exportOnly = true
                    continue
                }
                if ("RRULE" in fields && event.recurrenceRule == null) exportOnly = true
                val uid = fields["UID"]?.value
                if (uid != null && !ids.add(uid)) exportOnly = true
                events.add(event)
            }
            parent == null -> return null
            parent == "VCALENDAR" -> {
                when (property.name) {
                    "METHOD" ->
                        when (property.value.trim().uppercase()) {
                            "CANCEL" -> return null
                            "PUBLISH" -> Unit
                            else -> exportOnly = true
                        }
                    "CALSCALE" -> if (!property.value.equals("GREGORIAN", true)) return null
                    "VERSION" -> if (property.value.trim() != "2.0") return null
                }
            }
            parent == "VEVENT" -> {
                if (property.needsOriginalFile()) exportOnly = true
                if (fields.put(property.name, property) != null) {
                    if (property.name in uniqueFields) invalid = true
                    exportOnly = true
                }
            }
        }
    }
    if (components.isNotEmpty() || events.isEmpty()) return null
    return ReplyCalendar(events.toList(), exportOnly)
}

private fun decodeCalendarEvent(
    fields: Map<String, CalendarProperty>,
    localZone: ZoneId,
): ReplyCalendarEvent? {
    if (fields["STATUS"]?.value?.trim().equals("CANCELLED", true)) return null
    val title = fields["SUMMARY"]?.value?.calendarText()?.takeIf { it.isNotBlank() } ?: return null
    val startField = fields["DTSTART"] ?: return null
    val start = startField.moment(localZone) ?: return null
    val endField = fields["DTEND"]
    val duration = fields["DURATION"]
    if (endField != null && duration != null) return null
    val end =
        when {
            endField != null -> endField.moment(localZone)
            duration != null -> start.plusCalendarDuration(duration.value)
            start.allDay -> start.plusCalendarDuration("P1D")
            else -> start
        } ?: return null
    if (end.allDay != start.allDay || (endField != null && end.millis <= start.millis)) return null
    return ReplyCalendarEvent(
        title = title,
        start = start,
        end = end,
        location = fields["LOCATION"]?.value?.calendarText()?.takeIf { it.isNotBlank() },
        description = fields["DESCRIPTION"]?.value?.calendarText()?.takeIf { it.isNotBlank() },
        recurrenceRule = fields["RRULE"]?.value?.calendarRule(startField, start),
    )
}

private fun String.calendarText(): String =
    buildString {
        var index = 0
        while (index < this@calendarText.length) {
            val ch = this@calendarText[index++]
            if (ch == '\\' && index < this@calendarText.length) {
                val escaped = this@calendarText[index++]
                append(if (escaped == 'n' || escaped == 'N') '\n' else escaped)
            } else {
                append(ch)
            }
        }
    }.trim()
