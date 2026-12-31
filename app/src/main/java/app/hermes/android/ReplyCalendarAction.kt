package app.hermes.android

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun isCalendarLanguage(info: String): Boolean =
    info
        .trim()
        .takeWhile { !it.isWhitespace() }
        .substringBefore(';')
        .lowercase(Locale.ROOT) in
        setOf("ics", "ical", "icalendar", "text/calendar", "vcalendar")

internal fun String.startsWithCalendar(): Boolean {
    val first =
        trimStart()
            .removePrefix("\uFEFF")
            .lineSequence()
            .firstOrNull()
            ?.trim()
    return first.equals("BEGIN:VCALENDAR", true) || first.equals("BEGIN:VEVENT", true)
}

internal fun calendarFence(
    language: String,
    body: String,
    zone: ZoneId,
): ReplyCalendar? {
    if (!isCalendarLanguage(language) && !(language.isBlank() && body.startsWithCalendar())) return null
    return parseReplyCalendar(body, zone)
}

private val timeOnly = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
private val weekday = DateTimeFormatter.ofPattern("EEEE", Locale.SIMPLIFIED_CHINESE)
private val monthDay = DateTimeFormatter.ofPattern("M月d日", Locale.SIMPLIFIED_CHINESE)
private val fullDay = DateTimeFormatter.ofPattern("uuuu年M月d日", Locale.SIMPLIFIED_CHINESE)

internal data class CalendarLabel(
    val day: LocalDate,
    val time: String,
) {
    fun spoken(event: ReplyCalendarEvent): String {
        val parts = listOfNotNull(event.title, fullDay.format(day), time, event.location)
        return parts.joinToString("，")
    }
}

/** Timed events are presented on the phone's clock. All-day end dates are exclusive. */
internal fun ReplyCalendarEvent.labelIn(localZone: ZoneId): CalendarLabel {
    val clock = if (start.allDay) ZoneOffset.UTC else localZone
    val from = Instant.ofEpochMilli(start.millis).atZone(clock)
    val until = Instant.ofEpochMilli(end.millis).atZone(clock)
    val date = from.toLocalDate()
    val last = until.toLocalDate().let { if (start.allDay) it.minusDays(1) else it }
    val endDate = (if (date.year == last.year) monthDay else fullDay).format(last)
    val span =
        when {
            start.allDay && date == last -> "全天"
            start.allDay -> "至$endDate · 全天"
            end.millis == start.millis -> timeOnly.format(from)
            date == last -> "${timeOnly.format(from)}–${timeOnly.format(until)}"
            else -> "${timeOnly.format(from)} 至 $endDate ${timeOnly.format(until)}"
        }
    val local = !start.allDay && from.offset != from.withZoneSameInstant(start.zone).offset
    val time =
        buildString {
            append(weekday.format(date))
            append("  ")
            append(span)
            if (local) append(" · 本地时间")
            if (recurrenceRule != null) append(" · 重复")
        }
    return CalendarLabel(date, time)
}

internal fun String.calendarFile(): ByteArray {
    val calendar =
        removePrefix("\uFEFF")
            .trimIndent()
            .trim()
            .lineSequence()
            .joinToString("\r\n")
    val complete =
        if (calendar.startsWith("BEGIN:VEVENT", ignoreCase = true)) {
            "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Hermes Android//Calendar//ZH\r\n$calendar\r\nEND:VCALENDAR"
        } else {
            calendar
        }
    return "$complete\r\n".toByteArray(Charsets.UTF_8)
}

@Composable
internal fun ReplyCalendarCard(
    p: Palette,
    calendar: ReplyCalendar,
    raw: String,
    localZone: ZoneId,
    interactive: Boolean,
) {
    val events = calendar.events
    if (events.isEmpty()) return
    val context = LocalContext.current
    val typography = MaterialTheme.typography
    val accent = LocalActionAccent.current
    val saver = currentDeliverySaver()?.takeIf { interactive }
    var visibleCount by remember(raw) { mutableIntStateOf(3) }
    var copied by remember(raw) { mutableStateOf(false) }
    var showSource by remember(raw) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1200)
            copied = false
        }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(p.surface)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (events.size == 1) "日程" else "${events.size} 项日程",
                Modifier.weight(1f).padding(start = 4.dp),
                style = typography.labelLarge,
                color = p.ink2,
            )
            DisableSelection {
                if (interactive) {
                    HermesIconButton(
                        if (copied) AppIconName.Check else AppIconName.Copy,
                        if (copied) "日历原文已复制" else "复制日历原文",
                        onClick = { copied = copyCode(context, raw) },
                        compact = true,
                        tint = if (copied) accent else p.ink2,
                    )
                }
                if (saver != null) {
                    HermesIconButton(
                        AppIconName.Download,
                        "保存日历文件",
                        onClick = {
                            val day = events.first().labelIn(localZone).day
                            saver("日程-$day.ics", "text/calendar") { raw.calendarFile() }
                        },
                        compact = true,
                        tint = p.ink2,
                    )
                }
            }
        }
        for (event in events.take(visibleCount)) {
            val label = remember(event, localZone) { event.labelIn(localZone) }
            val add = interactive && !calendar.exportOnly
            val action =
                if (add) {
                    Modifier.clickable(
                        role = Role.Button,
                        onClickLabel = "加入系统日历",
                        onClick = { openCalendarDraft(context, event) },
                    )
                } else {
                    Modifier
                }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .then(action)
                    .padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    Modifier
                        .widthIn(min = 64.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(p.accentSoft)
                        .padding(horizontal = 7.dp, vertical = 7.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("${label.day.year}.${label.day.monthValue}", style = typography.labelSmall, color = p.accentInk)
                    Text(
                        label.day.dayOfMonth.toString(),
                        style = typography.headlineSmall,
                        color = p.accentInk,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(event.title, style = typography.titleMedium, color = p.ink, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Text(label.time, style = typography.bodyMedium, color = p.ink2)
                    event.location?.let {
                        Text(it, style = typography.bodyMedium, color = p.ink2, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (add) {
                    AppIcon(
                        name = AppIconName.Add,
                        tint = accent,
                        size = 20.dp,
                        contentDescription = "加入系统日历",
                        modifier = Modifier.padding(end = 6.dp),
                    )
                }
            }
        }
        if (events.size > 3 || calendar.exportOnly) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                if (events.size > 3) {
                    val more = visibleCount < events.size
                    CalendarLink(if (more) "另有 ${events.size - visibleCount} 项" else "收起") {
                        visibleCount = if (more) visibleCount + 20 else 3
                    }
                }
                if (calendar.exportOnly) {
                    CalendarLink(if (showSource) "收起原文" else "查看日历原文") { showSource = !showSource }
                }
            }
        }
        if (showSource && calendar.exportOnly) AssistantFencedCode(p, "ics", raw)
    }
}

@Composable
private fun CalendarLink(
    text: String,
    action: () -> Unit,
) {
    androidx.compose.material3.TextButton(onClick = action) { Text(text) }
}

internal enum class CalendarDraftOutcome {
    EditorRequested,
    Missing,
    Denied,
}

internal fun openCalendarDraft(
    context: Context,
    event: ReplyCalendarEvent,
) {
    val message =
        when (requestCalendarEditor(context, event)) {
            CalendarDraftOutcome.EditorRequested -> return
            CalendarDraftOutcome.Missing -> "手机上没有可添加事件的日历应用"
            CalendarDraftOutcome.Denied -> "系统日历暂时无法打开"
        }
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}

/** ACTION_INSERT is a handoff. Only the calendar app knows whether the user saved an event. */
internal fun requestCalendarEditor(
    context: Context,
    event: ReplyCalendarEvent,
): CalendarDraftOutcome {
    val intent =
        Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI).apply {
            putExtra(CalendarContract.Events.TITLE, event.title)
            putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, event.start.millis)
            putExtra(CalendarContract.EXTRA_EVENT_END_TIME, event.end.millis)
            putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, event.start.allDay)
            putExtra(CalendarContract.Events.EVENT_TIMEZONE, event.start.zone.calendarZoneName())
            putExtra(CalendarContract.Events.EVENT_END_TIMEZONE, event.end.zone.calendarZoneName())
            event.location?.let { putExtra(CalendarContract.Events.EVENT_LOCATION, it) }
            event.description?.let { putExtra(CalendarContract.Events.DESCRIPTION, it) }
            event.recurrenceRule?.let { putExtra(CalendarContract.Events.RRULE, it) }
        }
    return try {
        context.startActivity(intent)
        CalendarDraftOutcome.EditorRequested
    } catch (_: ActivityNotFoundException) {
        CalendarDraftOutcome.Missing
    } catch (_: RuntimeException) {
        CalendarDraftOutcome.Denied
    }
}

private fun ZoneId.calendarZoneName(): String = toCalendarProviderTimezoneId()
