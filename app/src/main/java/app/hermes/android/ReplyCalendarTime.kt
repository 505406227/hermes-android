package app.hermes.android

import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

internal data class CalendarMoment(
    val millis: Long,
    val zone: ZoneId,
    val allDay: Boolean,
)

private val eventDate = DateTimeFormatter.BASIC_ISO_DATE
private val eventTime =
    DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
private val dateParameter = Regex(""";(TZID|VALUE)=(?:"([^"]+)"|([^;"]+))""", RegexOption.IGNORE_CASE)

internal fun CalendarProperty.moment(localZone: ZoneId): CalendarMoment? {
    val parameters = mutableMapOf<String, String>()
    var offset = name.length
    while (offset < header.length) {
        val match = dateParameter.matchAt(header, offset) ?: return null
        val key = match.groupValues[1].uppercase()
        val parameter = match.groupValues[2].ifEmpty { match.groupValues[3] }
        if (parameters.put(key, parameter) != null) return null
        offset = match.range.last + 1
    }
    val raw = value.trim()
    if (raw.startsWith("0000")) return null
    val type = parameters["VALUE"]?.uppercase()
    val zoneName = parameters["TZID"]
    return try {
        if (type == "DATE" || (type == null && raw.length == 8)) {
            if (raw.length != 8 || zoneName != null) return null
            val instant = LocalDate.parse(raw, eventDate).atStartOfDay(ZoneOffset.UTC).toInstant()
            CalendarMoment(instant.toEpochMilli(), ZoneOffset.UTC, allDay = true)
        } else {
            if (type != null && type != "DATE-TIME") return null
            val utc = raw.endsWith("Z", ignoreCase = true)
            if (utc && zoneName != null) return null
            val zone = if (utc) ZoneOffset.UTC else zoneName?.let(ZoneId::of) ?: localZone
            val time = if (utc) raw.dropLast(1) else raw
            if (time.length != 15) return null
            val local = LocalDateTime.parse(time.uppercase(), eventTime)
            val instant = local.atZone(zone).toInstant()
            CalendarMoment(instant.toEpochMilli(), zone, allDay = false)
        }
    } catch (_: DateTimeException) {
        null
    }
}

private val weekdays = setOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")
private val standardFrequencies = setOf("DAILY", "WEEKLY", "MONTHLY", "YEARLY")

private fun String.validWeekday(frequency: String): Boolean {
    if (this in weekdays) return true
    if (frequency != "MONTHLY" && frequency != "YEARLY") return false
    if (length !in 3..5 || takeLast(2) !in weekdays) return false
    return dropLast(2).validPosition(if (frequency == "MONTHLY") 5 else 53)
}

private fun String.validUntil(
    field: CalendarProperty,
    start: CalendarMoment,
): Boolean {
    val utc = field.value.trim().endsWith("Z", true) || field.header.contains(";TZID=", true)
    if (endsWith('Z') != utc) return false
    val end = CalendarProperty("UNTIL", "UNTIL", this).moment(start.zone) ?: return false
    return end.allDay == start.allDay && end.millis >= start.millis
}

/** Normalize ordinary recurrences for the editor. Preserve other rules in the source file only. */
internal fun String.calendarRule(
    field: CalendarProperty,
    start: CalendarMoment,
): String? {
    val parts = linkedMapOf<String, String>()
    for (part in trim().uppercase().splitToSequence(';')) {
        val key = part.substringBefore('=')
        val value = part.substringAfter('=', "")
        if (value.isBlank() || parts.put(key, value) != null) return null
    }
    val frequency = parts.remove("FREQ") ?: return null
    if (frequency !in standardFrequencies || ("COUNT" in parts && "UNTIL" in parts)) return null
    for ((key, value) in parts) {
        val valid =
            when (key) {
                "INTERVAL", "COUNT" -> value.all { it in '0'..'9' } && (value.toIntOrNull() ?: 0) > 0
                "UNTIL" -> value.validUntil(field, start)
                "WKST" -> value in weekdays
                "BYDAY" -> value.splitToSequence(',').all { it.validWeekday(frequency) }
                "BYMONTH" -> value.splitToSequence(',').all { it.length <= 2 && (it.toIntOrNull() ?: 0) in 1..12 }
                "BYMONTHDAY" -> frequency != "WEEKLY" && value.splitToSequence(',').all { it.validPosition(31) }
                "BYSETPOS" ->
                    parts.keys.any { it.startsWith("BY") && it != key } &&
                        value.splitToSequence(',').all { it.validPosition(366) }
                else -> false
            }
        if (!valid) return null
    }
    return buildString {
        append("FREQ=").append(frequency)
        for ((key, value) in parts) append(';').append(key).append('=').append(value)
    }
}

private fun String.validPosition(limit: Int): Boolean {
    val value = toIntOrNull() ?: return false
    return value != 0 && value in -limit..limit
}

private val eventDuration = Regex("""\+?P(?:(\d+)W|(?:(\d+)D)?(T(?:\d+H)?(?:\d+M)?(?:\d+S)?)?)""")

internal fun CalendarMoment.plusCalendarDuration(raw: String): CalendarMoment? {
    val match = eventDuration.matchEntire(raw.trim().uppercase()) ?: return null
    val (weeks, days, clock) = match.destructured
    if ((allDay && clock.isNotEmpty()) || (weeks.isEmpty() && days.isEmpty() && clock.isEmpty())) return null
    return try {
        val wholeDays = if (weeks.isEmpty()) days.ifEmpty { "0" }.toLong() else Math.multiplyExact(weeks.toLong(), 7L)
        val start = Instant.ofEpochMilli(millis).atZone(zone)
        val end = start.plusDays(wholeDays).plus(if (clock.isEmpty()) Duration.ZERO else Duration.parse("P$clock"))
        copy(millis = end.toInstant().toEpochMilli()).takeIf { it.millis > millis }
    } catch (_: DateTimeException) {
        null
    } catch (_: ArithmeticException) {
        null
    } catch (_: NumberFormatException) {
        null
    }
}
