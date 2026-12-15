package app.hermes.android

import java.time.ZoneId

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

private fun String.calendarProperty(): CalendarProperty? {
    var quoted = false
    for ((index, char) in withIndex()) {
        if (char == '"') quoted = !quoted
        if (char == ':' && !quoted) {
            val header = substring(0, index)
            return CalendarProperty(header.substringBefore(';').uppercase(), header, substring(index + 1))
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
): List<ReplyCalendarEvent> {
    if (!body.contains("BEGIN:VEVENT", ignoreCase = true)) return emptyList()
    val events = mutableListOf<ReplyCalendarEvent>()
    var fields: MutableMap<String, CalendarProperty>? = null
    var nested = 0
    for (line in unfoldedCalendarLines(body)) {
        when {
            line.equals("BEGIN:VEVENT", true) -> {
                fields = mutableMapOf()
                nested = 0
            }
            fields == null -> continue
            line.equals("END:VEVENT", true) -> {
                if (nested == 0) decodeCalendarEvent(fields, localZone)?.let(events::add)
                fields = null
            }
            line.startsWith("BEGIN:", true) -> nested++
            line.startsWith("END:", true) -> if (nested > 0) nested--
            nested == 0 -> {
                val property = line.calendarProperty() ?: continue
                fields[property.name] = property
            }
        }
    }
    return events.distinct()
}

private fun decodeCalendarEvent(
    fields: Map<String, CalendarProperty>,
    localZone: ZoneId,
): ReplyCalendarEvent? {
    if (fields["STATUS"]?.value.equals("CANCELLED", true)) return null
    val title = fields["SUMMARY"]?.value?.calendarText()?.takeIf { it.isNotBlank() } ?: return null
    val start = fields["DTSTART"]?.moment(localZone) ?: return null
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
        recurrenceRule = fields["RRULE"]?.value?.takeIf { it.startsWith("FREQ=", ignoreCase = true) },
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
