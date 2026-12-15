package app.hermes.android

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
internal fun ReplyCalendarAction(body: String) {
    val zone = ZoneId.systemDefault()
    val events = remember(body, zone) { replyCalendarEvents(body, zone) }
    if (events.isEmpty()) return
    val context = LocalContext.current
    var choosing by remember(body) { mutableStateOf(false) }
    IconButton(
        onClick = {
            if (events.size == 1) openCalendarDraft(context, events.first()) else choosing = true
        },
        modifier = Modifier.size(48.dp),
    ) {
        Icon(painterResource(R.drawable.ic_reply_calendar), "加入系统日历", Modifier.size(18.dp), tint = LocalPalette.current.ink2)
    }
    if (choosing) {
        AlertDialog(
            onDismissRequest = { choosing = false },
            title = { Text("选择日程") },
            text = {
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(events) { event ->
                        CalendarEventChoice(event) {
                            choosing = false
                            openCalendarDraft(context, event)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { choosing = false }) { Text("取消") } },
        )
    }
}

private val choiceTime = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm z", Locale.SIMPLIFIED_CHINESE)

@Composable
private fun CalendarEventChoice(
    event: ReplyCalendarEvent,
    onClick: () -> Unit,
) {
    val start = Instant.ofEpochMilli(event.start.millis).atZone(event.start.zone)
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 8.dp)) {
        Text(event.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(if (event.start.allDay) "${start.toLocalDate()} · 全天" else choiceTime.format(start), color = LocalPalette.current.ink2)
    }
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
    } catch (_: SecurityException) {
        CalendarDraftOutcome.Denied
    }
}

private fun ZoneId.calendarZoneName(): String = if (id == "Z") "UTC" else id
