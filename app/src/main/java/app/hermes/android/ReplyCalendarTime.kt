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
private val dateParameter = Regex("""(?:^|;)(TZID|VALUE)=(?:"([^"]+)"|([^;]+))""", RegexOption.IGNORE_CASE)

internal fun CalendarProperty.moment(localZone: ZoneId): CalendarMoment? {
    val parameters =
        dateParameter.findAll(header).associate { match ->
            match.groupValues[1].uppercase() to match.groupValues[2].ifEmpty { match.groupValues[3] }
        }
    val raw = value.trim()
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
            val local = LocalDateTime.parse(if (utc) raw.dropLast(1) else raw, eventTime)
            val instant = local.atZone(zone).toInstant()
            CalendarMoment(instant.toEpochMilli(), zone, allDay = false)
        }
    } catch (_: DateTimeException) {
        null
    }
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
