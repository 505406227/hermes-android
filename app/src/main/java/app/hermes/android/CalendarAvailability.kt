package app.hermes.android

import android.content.ContentResolver
import android.content.ContentUris
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters

internal data class DeviceCalendar(
    val id: Long,
    val name: String,
)

internal data class CalendarInterval(
    val start: Long,
    val end: Long,
)

internal data class AvailabilityRequest(
    val date: LocalDate,
    val minutes: Int,
    val title: String,
)

private val weekdayPattern = Regex("([下本这]?)(?:周|星期)([一二三四五六日天])")
private val lengthPattern = Regex("(?:半(?:个)?小时|半个钟头|([0-9]+(?:\\.[0-9]+)?|[一二两三四五六七八九十]+)\\s*(?:个)?(分钟|小时))")
private val datePattern = Regex("\\d{4}-\\d{2}-\\d{2}")

private fun chineseQuantity(value: String): Double? {
    value.toDoubleOrNull()?.let { return it }

    fun digit(part: String): Int? = if (part == "两") 2 else "零一二三四五六七八九".indexOf(part).takeIf { part.length == 1 && it >= 0 }
    if ('十' !in value) return digit(value)?.toDouble()
    val tens = value.substringBefore('十').let { if (it.isEmpty()) 1 else digit(it) } ?: return null
    val ones = value.substringAfter('十').let { if (it.isEmpty()) 0 else digit(it) } ?: return null
    return (tens * 10 + ones).toDouble()
}

internal fun isCalendarAvailabilityRequest(text: String): Boolean =
    text.length <= 160 &&
        '\n' !in text &&
        (
            Regex("(?:找|查|看看|查看|有没有|有无).{0,16}(?:空档|空闲)").containsMatchIn(text) ||
                Regex("(?:找|腾出|空出|留出).{0,6}(?:半个?小时|[0-9一二两三四五六七八九十]+\\s*(?:个?小时|分钟))").containsMatchIn(text)
        )

internal fun calendarAvailabilityRequest(
    text: String,
    today: LocalDate,
): AvailabilityRequest {
    val day = weekdayPattern.find(text)
    val exact = datePattern.find(text)?.value?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    val date =
        when {
            exact != null -> exact
            "后天" in text -> today.plusDays(2)
            "明天" in text -> today.plusDays(1)
            day != null -> {
                val weekday = DayOfWeek.of(("一二三四五六日".indexOf(day.groupValues[2].replace('天', '日')) + 1))
                when (day.groupValues[1]) {
                    "下" -> today.plusWeeks(1).with(weekday)
                    "本", "这" -> today.with(weekday)
                    else -> today.with(TemporalAdjusters.nextOrSame(weekday))
                }
            }
            else -> today
        }
    val length = lengthPattern.find(text)
    val minutes =
        length?.let {
            if (it.value.startsWith('半')) {
                30
            } else {
                chineseQuantity(it.groupValues[1])
                    ?.times(
                        if (it.groupValues[2] ==
                            "小时"
                        ) {
                            60
                        } else {
                            1
                        },
                    )?.toInt()
            }
        }
    val title =
        length?.let {
            text
                .substring(it.range.last + 1)
                .trim(' ', '，', '、', '。', '？', '?')
                .removePrefix("的空档")
                .removePrefix("来")
        }
    return AvailabilityRequest(date, minutes?.takeIf { it in 1..1440 } ?: 30, title.orEmpty().ifBlank { "预留时间" })
}

internal fun ContentResolver.availableCalendars(): List<DeviceCalendar> =
    requireNotNull(
        query(
            Calendars.CONTENT_URI,
            arrayOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME),
            "${Calendars.VISIBLE} = 1 AND ${Calendars.CALENDAR_ACCESS_LEVEL} >= ?",
            arrayOf(Calendars.CAL_ACCESS_FREEBUSY.toString()),
            Calendars.CALENDAR_DISPLAY_NAME,
        ),
    ) { "日历暂时无法读取" }.use { cursor ->
        buildList { while (cursor.moveToNext()) add(DeviceCalendar(cursor.getLong(0), cursor.getString(1).orEmpty().ifBlank { "日历" })) }
    }

internal fun ContentResolver.calendarBusyIntervals(
    ids: Set<Long>,
    date: LocalDate,
    zone: ZoneId,
    lastDate: LocalDate = date,
): List<CalendarInterval> {
    require(ids.isNotEmpty())
    val uri = Instances.CONTENT_URI.buildUpon()
    ContentUris.appendId(
        uri,
        date
            .minusDays(1)
            .atStartOfDay(zone)
            .toInstant()
            .toEpochMilli(),
    )
    ContentUris.appendId(
        uri,
        lastDate
            .plusDays(2)
            .atStartOfDay(zone)
            .toInstant()
            .toEpochMilli(),
    )
    val selection = "${Instances.CALENDAR_ID} IN (${ids.joinToString { "?" }})"
    val projection =
        arrayOf(Instances.BEGIN, Instances.END, Instances.ALL_DAY, Instances.AVAILABILITY, Instances.STATUS, Instances.SELF_ATTENDEE_STATUS)
    return requireNotNull(
        query(uri.build(), projection, selection, ids.map(Long::toString).toTypedArray(), null),
    ) { "日历暂时无法读取" }.use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                if (cursor.getInt(3) == Events.AVAILABILITY_FREE ||
                    cursor.getInt(4) == Events.STATUS_CANCELED ||
                    cursor.getInt(5) == Attendees.ATTENDEE_STATUS_DECLINED
                ) {
                    continue
                }

                fun endpoint(column: Int): Long {
                    val millis = cursor.getLong(column)
                    if (cursor.getInt(2) == 0) return millis
                    return Instant
                        .ofEpochMilli(millis)
                        .atZone(ZoneOffset.UTC)
                        .toLocalDate()
                        .atStartOfDay(zone)
                        .toInstant()
                        .toEpochMilli()
                }
                add(CalendarInterval(endpoint(0), endpoint(1)))
            }
        }
    }
}

internal fun availableCalendarSlots(
    date: LocalDate,
    from: LocalTime,
    until: LocalTime,
    minutes: Int,
    busy: List<CalendarInterval>,
    now: Instant,
    zone: ZoneId,
): List<CalendarInterval> {
    if (minutes !in 1..1440 || until <= from) return emptyList()
    val start =
        maxOf(
            date
                .atTime(from)
                .atZone(zone)
                .toInstant()
                .toEpochMilli(),
            now.toEpochMilli(),
        )
    val end =
        date
            .atTime(until)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
    val duration = Duration.ofMinutes(minutes.toLong()).toMillis()
    val minute = 60_000L
    return buildList {
        var next = start

        fun addGap(limit: Long) {
            var slot = Math.floorDiv(next + minute - 1, minute) * minute
            while (slot + duration <= limit) {
                add(CalendarInterval(slot, slot + duration))
                slot += minOf(duration, 15L * minute)
            }
        }
        for (interval in busy.sortedBy { it.start }) {
            if (interval.end <= next || interval.end <= interval.start || interval.start >= end) continue
            addGap(interval.start)
            next = maxOf(next, interval.end)
        }
        addGap(end)
    }
}
