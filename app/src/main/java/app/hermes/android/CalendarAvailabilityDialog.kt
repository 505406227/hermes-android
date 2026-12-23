package app.hermes.android

import android.Manifest
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun CalendarAvailabilityDialog(
    input: String,
    onDraft: (String) -> Boolean,
    onDismiss: () -> Unit,
    onSendOriginal: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val zone = ZoneId.systemDefault()
    val initial = remember { calendarAvailabilityRequest(input, LocalDate.now(zone)) }
    val permission = Manifest.permission.READ_CALENDAR
    var granted by remember { mutableStateOf(context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    var date by remember { mutableStateOf(initial.date) }
    var start by remember { mutableStateOf(LocalTime.of(9, 0)) }
    var end by remember { mutableStateOf(LocalTime.of(18, 0)) }
    var minutes by remember { mutableStateOf(initial.minutes.toString()) }
    var title by remember { mutableStateOf(initial.title) }
    var calendars by remember(granted) { mutableStateOf<List<DeviceCalendar>?>(null) }
    var ids by remember(granted) { mutableStateOf(emptySet<Long>()) }
    var retry by remember { mutableIntStateOf(0) }
    var error by remember(granted, ids, date, retry) { mutableStateOf("") }
    var busy by remember(granted, ids, date, retry) { mutableStateOf<List<CalendarInterval>?>(null) }
    LaunchedEffect(granted, retry) {
        if (granted) {
            try {
                calendars = withContext(Dispatchers.IO) { context.contentResolver.availableCalendars() }
                ids = ids.intersect(calendars.orEmpty().mapTo(mutableSetOf()) { it.id })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SecurityException) {
                granted = false
            } catch (_: Exception) {
                error = "未能读取手机日历"
            }
        }
    }
    LaunchedEffect(granted, ids, date, zone, retry) {
        if (granted && ids.isNotEmpty()) {
            val selectedIds = ids
            val selectedDate = date
            try {
                busy = withContext(Dispatchers.IO) { context.contentResolver.calendarBusyIntervals(selectedIds, selectedDate, zone) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SecurityException) {
                granted = false
            } catch (_: Exception) {
                error = "未能读取所选日历的忙闲记录"
            }
        }
    }
    val slots =
        remember(busy, date, start, end, minutes, zone) {
            busy?.let { availableCalendarSlots(date, start, end, minutes.toIntOrNull() ?: 0, it, Instant.now(), zone) }.orEmpty()
        }
    var chosen by remember(slots, ids, date) { mutableStateOf<CalendarInterval?>(null) }
    val clock = DateTimeFormatter.ofPattern("HH:mm").withZone(zone)

    fun times(slot: CalendarInterval) = clock.format(Instant.ofEpochMilli(slot.start)) + "–" + clock.format(Instant.ofEpochMilli(slot.end))

    fun chooseTime(
        value: LocalTime,
        apply: (LocalTime) -> Unit,
    ) {
        TimePickerDialog(context, { _, hour, minute -> apply(LocalTime.of(hour, minute)) }, value.hour, value.minute, true).show()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = scheme.surfaceContainerHigh,
        title = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_reply_calendar),
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = scheme.primary,
                )
                Text("找日历空档", color = scheme.onSurface)
            }
        },
        text = {
            LazyColumn(
                Modifier.heightIn(max = 440.dp).testTag("calendar-availability"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (onSendOriginal != null) {
                    item(key = "send-original") {
                        TextButton(onClick = onSendOriginal) { Text("仅向 Bot 发送原问题") }
                    }
                }
                if (!granted) {
                    item(key = "permission") {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SettingsNoticeCard(
                                text = "允许读取日历后，可选择用于计算空档的日历。",
                                tone = HermesBadgeTone.Neutral,
                                iconRes = R.drawable.ic_reply_calendar,
                            )
                            FilledTonalButton(onClick = { request.launch(permission) }) { Text("允许读取日历") }
                        }
                    }
                } else {
                    item(key = "calendars-header") { SettingsSectionHeader("选择日历") }
                    val calendarList = calendars.orEmpty()
                    itemsIndexed(calendarList, key = { _, cal -> "calendar:${cal.id}" }) { index, calendar ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = index, count = calendarList.size)
                                .heightIn(min = 48.dp)
                                .clickable { ids = if (calendar.id in ids) ids - calendar.id else ids + calendar.id }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(calendar.id in ids, onCheckedChange = null)
                            Text(calendar.name, color = scheme.onSurface, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    if (calendars?.isEmpty() == true) {
                        item(key = "no-calendars") {
                            SettingsNoticeCard(text = "手机上没有可读取的日历", tone = HermesBadgeTone.Neutral)
                        }
                    }
                    item(key = "controls") {
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .hermesSegmentedCard(index = 0, count = 1)
                                    .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    DatePickerDialog(
                                        context,
                                        { _, year, month, day -> date = LocalDate.of(year, month + 1, day) },
                                        date.year,
                                        date.monthValue - 1,
                                        date.dayOfMonth,
                                    ).show()
                                },
                            ) { Text("日期  $date", style = MaterialTheme.typography.labelLarge.tabular()) }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedButton(onClick = { chooseTime(start) { start = it } }) {
                                    Text(start.toString(), style = MaterialTheme.typography.labelLarge.tabular())
                                }
                                Text("至", color = scheme.onSurfaceVariant)
                                OutlinedButton(onClick = { chooseTime(end) { end = it } }) {
                                    Text(end.toString(), style = MaterialTheme.typography.labelLarge.tabular())
                                }
                            }
                            OutlinedTextField(
                                value = minutes,
                                onValueChange = { minutes = it },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("时长（分钟）") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                shape = MaterialTheme.shapes.medium,
                            )
                            OutlinedTextField(
                                value = title,
                                onValueChange = { title = it },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("日程名称") },
                                singleLine = true,
                                shape = MaterialTheme.shapes.medium,
                            )
                        }
                    }
                    if (error.isNotBlank()) {
                        item(key = "error") {
                            TextButton(onClick = { retry++ }) { Text("$error · 重试") }
                        }
                    }
                    if (ids.isNotEmpty() && error.isEmpty()) {
                        item(key = "slots-header") {
                            Text(
                                text =
                                    when {
                                        start >= end -> "结束时间须晚于开始时间"
                                        minutes.toIntOrNull() !in 1..1440 -> "请填写 1 至 1440 分钟"
                                        busy == null -> "正在计算空档…"
                                        slots.isEmpty() -> "所选范围没有足够长的空档"
                                        else -> "候选时间"
                                    },
                                color = scheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                    itemsIndexed(slots, key = { _, slot -> slot.start }) { index, slot ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = index, count = slots.size)
                                .heightIn(min = 48.dp)
                                .clickable { chosen = slot }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(chosen == slot, onClick = { chosen = slot })
                            Text(
                                text = times(slot),
                                color = scheme.onSurface,
                                style = MaterialTheme.typography.bodyMedium.tabular(),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = chosen != null && title.isNotBlank(),
                onClick = {
                    chosen?.let { if (onDraft("已确认的空档：${title.trim()}，$date ${times(it)}（${zone.id}）")) onDismiss() }
                },
            ) { Text("加入草稿") }
        },
        dismissButton = {
            Row {
                chosen?.takeIf { title.isNotBlank() }?.let { slot ->
                    TextButton(
                        onClick = {
                            openCalendarDraft(
                                context,
                                ReplyCalendarEvent(
                                    title.trim(),
                                    CalendarMoment(slot.start, zone, false),
                                    CalendarMoment(slot.end, zone, false),
                                    null,
                                    null,
                                    null,
                                ),
                            )
                        },
                    ) { Text("加入系统日历") }
                }
                TextButton(onClick = onDismiss) { Text("关闭") }
            }
        },
    )
}
