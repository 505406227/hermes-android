package app.hermes.android

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

internal fun Context.canWriteMobileCalendar() =
    canReadMobileCalendar() &&
        checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED

/** Display names stay on the device. Revalidate even a reused provider id against its original account. */
internal fun Context.writableMobileCalendars(): List<WritableCalendar> {
    check(canWriteMobileCalendar())
    return checkNotNull(
        contentResolver.query(
            Calendars.CONTENT_URI,
            arrayOf(
                Calendars._ID,
                Calendars.CALENDAR_DISPLAY_NAME,
                Calendars.ACCOUNT_NAME,
                Calendars.ACCOUNT_TYPE,
                Calendars.IS_PRIMARY,
            ),
            "${Calendars.VISIBLE} = 1 AND ${Calendars.CALENDAR_ACCESS_LEVEL} >= ?",
            arrayOf(Calendars.CAL_ACCESS_CONTRIBUTOR.toString()),
            Calendars.CALENDAR_DISPLAY_NAME,
        ),
    ).use { rows ->
        val raw =
            buildList {
                while (rows.moveToNext()) {
                    val id = rows.getLong(0)
                    val name = rows.getString(1).orEmpty().ifBlank { "日历" }
                    val account = rows.getString(2).orEmpty()
                    val type = rows.getString(3).orEmpty()
                    val primary = !rows.isNull(4) && rows.getInt(4) == 1
                    if (id <= 0 || name.any(Char::isISOControl)) continue
                    val info =
                        MobileCalendarInfo(
                            id = id.toString(),
                            providerId = id,
                            title = name,
                            accountName = account,
                            accountType = type,
                            writable = true,
                            primary = primary,
                        )
                    add(info)
                }
            }
        raw.map { info ->
            val identity =
                phoneTextDigest(
                    JSONArray(listOf(info.providerId, info.title, info.accountName, info.accountType)).toString(),
                )
            WritableCalendar(
                id = info.providerId,
                label = formatCalendarTargetDisplayLabelZh(info, raw),
                fingerprint = identity,
                upstreamTitle = info.title.ifBlank { "指定日历" },
            )
        }
    }
}

private fun Context.addMobileEvent(
    calendar: WritableCalendar,
    event: MobileAction.Event,
    zone: ZoneId,
    verify: () -> Unit,
): JSONObject {
    verify()
    val active = writableMobileCalendars().singleOrNull { it.id == calendar.id }
    check(active?.fingerprint == calendar.fingerprint && event.end > Instant.now())
    val values =
        ContentValues().apply {
            put(Events.CALENDAR_ID, calendar.id)
            put(Events.TITLE, event.title)
            event.notes?.let { put(Events.DESCRIPTION, it) }
            put(Events.DTSTART, event.start.toEpochMilli())
            put(Events.DTEND, event.end.toEpochMilli())
            put(Events.EVENT_TIMEZONE, zone.toCalendarProviderTimezoneId())
        }
    verify()
    val uri = checkNotNull(contentResolver.insert(Events.CONTENT_URI, values))
    verify()
    val id = ContentUris.parseId(uri)
    check(id > 0 && uri == ContentUris.withAppendedId(Events.CONTENT_URI, id))
    val columns =
        arrayOf(
            Events.CALENDAR_ID,
            Events.DTSTART,
            Events.DTEND,
            Events.TITLE,
            Events.DESCRIPTION,
            Events.DELETED,
        )
    checkNotNull(contentResolver.query(uri, columns, null, null, null)).use { rows ->
        check(
            rows.count == 1 &&
                rows.moveToFirst() &&
                rows.getLong(0) == calendar.id &&
                rows.getLong(1) == event.start.toEpochMilli() &&
                rows.getLong(2) == event.end.toEpochMilli() &&
                rows.getString(3) == event.title &&
                rows.getString(4).orEmpty() == event.notes.orEmpty() &&
                rows.getInt(5) == 0,
        )
    }
    verify()
    return JSONObject()
        .put("created", true)
        .put("start", event.start.toString())
        .put("end", event.end.toString())
        .put("zone", zone.id)
}

/** Separate from server receipts. An interrupted operation is never automatically attempted again. */
internal class MobileEffectLedger(
    context: Context,
    scope: AccountStorageScope,
    private val profile: String,
) {
    private val prefs =
        context.applicationContext.accountPreferences(
            "mobile_effects",
            scope.identity,
        )
    private val pending = "pending:$profile"
    val unconfirmed: String? get() = prefs.getString(pending, null)

    fun canReserve(
        binding: MobileBinding,
        task: MobileTask,
    ): Boolean =
        synchronized(prefs) {
            val key = binding.effectKey(profile, task)
            unconfirmed == null && !prefs.contains(key)
        }

    fun reserve(
        binding: MobileBinding,
        task: MobileTask,
    ) = synchronized(prefs) {
        val key = binding.effectKey(profile, task)
        if (unconfirmed != null || prefs.contains(key)) return@synchronized false
        val now = System.currentTimeMillis()
        val updates = mutableMapOf<String, Any?>(key to now.toString(), pending to key)
        // Requests expire within a day. Keep the opaque id longer than the plugin's spent keys.
        prefs.all.forEach { (old, value) ->
            if (!old.startsWith("pending:") &&
                value is String &&
                value.toLongOrNull()?.let { now - it > 31L * 86_400_000L } == true
            ) {
                updates[old] = null
            }
        }
        prefs.commitOrRestore(updates)
    }

    /** Clears pending slot strictly when an executor definitely failed/refused before any OS/store write. */
    fun releaseDefinitelyNotWritten(expected: String): Boolean =
        synchronized(prefs) {
            expected == unconfirmed && prefs.commitOrRestore(mapOf(pending to null, expected to null))
        }

    fun settle(expected: String) =
        synchronized(prefs) {
            expected == unconfirmed && prefs.commitOrRestore(mapOf(pending to null))
        }
}

internal class LocalMobileActionDevice(
    context: Context,
    account: DashboardAccount,
    private val profile: String,
    private val binding: MobileBinding,
    private val selection: MobileActionScope,
) : MobileActionDevice {
    private val app = context.applicationContext
    private val ledger = MobileEffectLedger(app, account.storage, profile)
    private val reminders = MobileReminders(app)
    private val owner = mobileReminderOwner(account, profile)

    override fun permitted() =
        when (selection.grant) {
            MobileActionGrant.Calendar -> app.canWriteMobileCalendar()
            MobileActionGrant.Reminders -> reminders.permitted()
        }

    override suspend fun reserve(task: MobileTask) =
        withContext(Dispatchers.IO) {
            ledger.reserve(binding, task)
        }

    private fun entries(action: MobileAction) =
        reminders
            .current(owner)
            .filter { action !is MobileAction.Cancel || it.id == action.id }

    private fun description(
        items: List<MobileReminder>,
        zone: ZoneId,
    ): String? {
        if (items.isEmpty()) return null
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        return items.joinToString("\n") { it.summary(zone, now, elapsed) }
    }

    override suspend fun describeSnapshot(
        action: MobileAction,
        zone: ZoneId,
    ): MobileActionDescription =
        withContext(Dispatchers.IO) {
            when (action) {
                is MobileAction.Cancel -> {
                    val items = entries(action)
                    MobileActionDescription(
                        summary = description(items, zone),
                        weekdays =
                            items
                                .firstOrNull()
                                ?.weekdays
                                .orEmpty()
                                .toList(),
                    )
                }
                MobileAction.ListReminders ->
                    MobileActionDescription(summary = description(entries(action), zone))
                else -> MobileActionDescription(summary = null)
            }
        }

    override suspend fun describeWeekdays(action: MobileAction): List<String> =
        withContext(Dispatchers.IO) {
            if (action is MobileAction.Cancel) {
                entries(action)
                    .firstOrNull()
                    ?.weekdays
                    .orEmpty()
                    .toList()
            } else {
                emptyList()
            }
        }

    override suspend fun describe(
        action: MobileAction,
        zone: ZoneId,
    ) = withContext(Dispatchers.IO) {
        when (action) {
            is MobileAction.Cancel, MobileAction.ListReminders ->
                description(
                    entries(action),
                    zone,
                )
            else -> null
        }
    }

    override suspend fun execute(
        action: MobileAction,
        zone: ZoneId,
        shown: String?,
        verify: () -> Unit,
    ) = withContext(Dispatchers.IO) {
        verify()
        check(
            permitted() &&
                (selection.grant == MobileActionGrant.Calendar) == (action is MobileAction.Event),
        )
        when (action) {
            is MobileAction.Event ->
                app.addMobileEvent(
                    requireNotNull(selection.calendar),
                    action,
                    zone,
                    verify,
                )
            is MobileAction.Timer, is MobileAction.Alarm ->
                reminders.schedule(
                    owner,
                    profile,
                    action,
                    verify,
                )
            is MobileAction.Cancel -> {
                check(shown != null && description(entries(action), zone) == shown)
                check(reminders.cancel(owner, action.id, verify))
                JSONObject().put("id", action.id).put("cancelled", true)
            }
            MobileAction.ListReminders -> {
                val rows = entries(action)
                check(description(rows, zone) == shown)
                val now = System.currentTimeMillis()
                val elapsed = SystemClock.elapsedRealtime()
                verify()
                JSONObject().put("alarms", JSONArray(rows.map { it.result(now, elapsed) }))
            }
        }
    }
}
