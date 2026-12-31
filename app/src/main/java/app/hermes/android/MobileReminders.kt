package app.hermes.android

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

internal const val MOBILE_REMINDER_CHANNEL = "hermes_mobile_reminders"
private const val REMINDER_ACTION = "app.hermes.android.MOBILE_REMINDER"
private const val MAX_REMINDERS = 32

internal data class MobileReminderCancelPresentation(
    val rowText: String,
    val buttonLabel: String,
    val dialogTitle: String,
    val dialogImpact: String,
)

internal fun MobileReminder.cancelPresentation(
    revealed: Boolean,
    zone: ZoneId,
    now: Long,
    elapsed: Long,
): MobileReminderCancelPresentation {
    val isRecurring = weekdays.isNotEmpty()
    val buttonLabel = if (isRecurring) "取消整组重复提醒" else "取消这条提醒"
    val dialogTitle = if (isRecurring) "取消整组重复提醒？" else "取消这条提醒？"
    val waiting = awaitingDelivery(now, elapsed)
    val status = if (waiting) "已到时间，通知待处理" else "待提醒"
    val caveat = if (waiting) "取消不会撤回已提交的通知。\n" else ""
    return if (revealed) {
        val summaryZh = formatAlarmReviewSummaryZh(result(now, elapsed), zone)
        val rowText =
            if (isRecurring) {
                "$summaryZh\n通知方式 · 本应用通知\n$id"
            } else {
                summary(zone, now, elapsed)
            }
        val dialogImpact =
            if (isRecurring) {
                "$summaryZh\n按编号整组取消，会停用该组后续所有周期提醒，无法仅跳过其中一次。\n编号 · $id"
            } else {
                "$summaryZh\n编号 · $id"
            }
        val summary = if (waiting) "$status\n$rowText" else rowText
        MobileReminderCancelPresentation(summary, buttonLabel, dialogTitle, caveat + dialogImpact)
    } else {
        val rowText = if (isRecurring) "$status（重复组） · $id" else "$status · $id"
        val dialogImpact =
            if (isRecurring) {
                "$rowText\n取消将停用整组重复提醒，无法仅跳过其中一次。"
            } else if (waiting) {
                "$rowText\n取消仅对尚未提交的通知生效。"
            } else {
                "$rowText\n单次提醒，取消后不会再通知。"
            }
        val impact = if (isRecurring) caveat + dialogImpact else dialogImpact
        MobileReminderCancelPresentation(rowText, buttonLabel, dialogTitle, impact)
    }
}

internal fun mobileReminderOwner(
    account: DashboardAccount,
    profile: String,
) = mobileReminderOwner(account.storage.identity, profile)

internal fun mobileReminderOwner(
    identity: String,
    profile: String,
) = phoneTextDigest("$identity\u0000$profile")

internal class MobileReminder(
    val owner: String,
    val id: String,
    val label: String,
    val alarm: Boolean,
    val due: Long,
    val boot: Int,
    val profile: String? = null,
    val planned: Long? = null,
    val weekdays: Set<String> = emptySet(),
    val localTime: String? = null,
    val zoneId: String? = null,
    val skipHolidays: Boolean = false,
    val holidayRegion: String? = null,
) {
    fun atMillis(
        now: Long,
        elapsed: Long,
    ): Long = if (alarm) due else now + (due - elapsed)

    fun pending(
        now: Long,
        elapsed: Long,
        generation: Int,
    ) = generation == boot && due > if (alarm) now else elapsed

    fun awaitingDelivery(
        now: Long,
        elapsed: Long,
    ): Boolean {
        val clock = if (alarm) now else elapsed
        return due <= clock && due > clock - MOBILE_REMINDER_RETENTION
    }

    fun encode(): String =
        JSONObject()
            .put("owner", owner)
            .put("id", id)
            .put("label", label)
            .put("alarm", alarm)
            .put("due", due)
            .put("boot", boot)
            .put("profile", profile)
            .put("planned", planned)
            .apply {
                if (weekdays.isNotEmpty()) put("weekdays", JSONArray(weekdays.sorted()))
                if (!localTime.isNullOrBlank()) put("local_time", localTime)
                if (!zoneId.isNullOrBlank()) put("zone_id", zoneId)
                if (skipHolidays) put("skip_holidays", true)
                if (!holidayRegion.isNullOrBlank()) put("holiday_region", holidayRegion)
            }.toString()

    fun finish(
        outcome: MobileReminderOutcome,
        now: Long,
        elapsed: Long,
        generation: Int,
    ): MobileReminderRecord {
        val at = if (alarm || generation == boot) atMillis(now, elapsed) else planned
        return MobileReminderRecord(this, outcome, at, now)
    }

    fun summary(
        zone: ZoneId,
        now: Long,
        elapsed: Long,
    ): String {
        val time = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss XXX").withZone(zone)
        return "${if (alarm) "提醒" else "倒计时"} · $label\n${time.format(
            Instant.ofEpochMilli(atMillis(now, elapsed)),
        )}\n$id"
    }

    fun result(
        now: Long,
        elapsed: Long,
    ) = JSONObject()
        .put("id", id)
        .put("label", label)
        .put("kind", if (alarm) "alarm" else "timer")
        .put("state", if (awaitingDelivery(now, elapsed)) "awaiting_delivery" else "scheduled")
        .put("fire_at", Instant.ofEpochMilli(atMillis(now, elapsed)).toString())
        .put("delivery", "app_notification")
        .apply {
            if (weekdays.isNotEmpty()) put("weekdays", JSONArray(weekdays.sorted()))
        }

    companion object {
        fun decode(
            key: String,
            serialized: String,
        ): MobileReminder? =
            runCatching {
                val json = StrictJsonReader(serialized, maxDepth = 3, maxKeys = 16).read() as JSONObject
                val owner = json.nativeText("owner")
                val id = json.nativeText("id")
                val label = json.nativeText("label")
                require(
                    owner.matches(Regex("[0-9a-f]{64}")) &&
                        id == key &&
                        UUID.fromString(id).toString() == id,
                )
                require(label.length in 1..200 && label.none(Char::isISOControl))
                val profile = if (json.has("profile")) json.get("profile") as String else null
                require(
                    profile == null ||
                        nativeProfileName.matches(profile) &&
                        profile !in setOf("all", "current"),
                )
                val weekdays =
                    buildSet {
                        json.optJSONArray("weekdays")?.let { arr ->
                            for (i in 0 until arr.length()) {
                                val day = (arr.opt(i) as? String)?.trim()?.lowercase()
                                if (!day.isNullOrEmpty()) add(day)
                            }
                        }
                    }
                MobileReminder(
                    owner,
                    id,
                    label,
                    json.get("alarm") as Boolean,
                    requireNotNull(json.nativeInteger("due")),
                    json.get("boot") as Int,
                    profile,
                    json.nativeInteger("planned"),
                    weekdays = weekdays,
                    localTime = json.optString("local_time").takeIf { it.isNotBlank() },
                    zoneId = json.optString("zone_id").takeIf { it.isNotBlank() },
                    skipHolidays = json.optBoolean("skip_holidays", false),
                    holidayRegion = json.optString("holiday_region").takeIf { it.isNotBlank() },
                )
            }.getOrNull()
    }
}

internal class MobileReminderSnapshot(
    val active: List<MobileReminder> = emptyList(),
    val recent: List<MobileReminderRecord> = emptyList(),
    val awaitingDelivery: List<MobileReminder> = emptyList(),
) {
    val cancellable = awaitingDelivery + active
}

internal fun SharedPreferences.readMobileReminderSnapshot(
    owner: String,
    now: Long,
    elapsed: Long,
    generation: Int,
    available: (String) -> Boolean,
): MobileReminderSnapshot =
    synchronized(this) {
        val active = mutableListOf<MobileReminder>()
        val awaiting = mutableListOf<MobileReminder>()
        val stale = mutableMapOf<String, Any?>()
        val ended = mutableListOf<MobileReminderRecord>()
        val raw = all
        for ((key, data) in raw) {
            if (key.length != 36) continue
            val reminder = MobileReminder.decode(key, data as? String ?: continue) ?: continue
            if (reminder.owner != owner) continue
            val expired =
                when {
                    reminder.boot != generation -> MobileReminderOutcome.Rebooted
                    !available(key) -> MobileReminderOutcome.Interrupted
                    reminder.pending(now, elapsed, generation) -> {
                        active.add(reminder)
                        continue
                    }
                    // The receiver takes this same lock before consuming a queued broadcast.
                    reminder.awaitingDelivery(now, elapsed) -> {
                        awaiting.add(reminder)
                        continue
                    }
                    else -> MobileReminderOutcome.Unknown
                }
            stale[key] = null
            ended.add(reminder.finish(expired, now, elapsed, generation))
        }
        val history = MobileReminderHistory(raw, now, ended)
        stale.putAll(history.changes)
        if (stale.isNotEmpty()) commitOrRestore(stale)
        MobileReminderSnapshot(
            active = active.sortedBy { it.atMillis(now, elapsed) },
            recent = history.forOwner(owner),
            awaitingDelivery = awaiting.sortedBy { it.atMillis(now, elapsed) },
        )
    }

internal fun SharedPreferences.cancelMobileReminder(
    owner: String,
    id: String,
    snapshot: (String) -> MobileReminderSnapshot,
    verify: () -> Unit,
    cancelPending: (String) -> Unit,
): Boolean =
    synchronized(this) {
        // Read under the same lock as fire(), including any next occurrence it has just installed.
        val entry = snapshot(owner).cancellable.singleOrNull { it.owner == owner && it.id == id } ?: return@synchronized false
        verify()
        if (!commitOrRestore(mapOf(entry.id to null))) return@synchronized false
        cancelPending(entry.id)
        true
    }

/** The device's system Clock is never enumerated, changed or cancelled. */
internal class MobileReminders(
    context: Context,
) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("mobile-reminders-v1", Context.MODE_PRIVATE)
    private val alarms = app.getSystemService(AlarmManager::class.java)
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private val boot get() =
        Settings.Global.getInt(
            app.contentResolver,
            Settings.Global.BOOT_COUNT,
            -1,
        )

    fun exactAllowed() = alarms.canScheduleExactAlarms()

    fun permitted() = exactAllowed() && notificationAvailable(app, MOBILE_REMINDER_CHANNEL) && boot >= 0

    fun prepareChannel() {
        notifications.createNotificationChannel(
            NotificationChannel(
                MOBILE_REMINDER_CHANNEL,
                "应用计时与提醒",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            },
        )
    }

    private fun intent(
        id: String,
        create: Boolean,
    ): PendingIntent? =
        PendingIntent.getBroadcast(
            app,
            0,
            Intent(
                app,
                MobileReminderReceiver::class.java,
            ).setAction(REMINDER_ACTION).setData(Uri.fromParts("hermes-alarm", id, null)),
            PendingIntent.FLAG_IMMUTABLE or
                (if (create) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_NO_CREATE),
        )

    fun observe(changed: () -> Unit): AutoCloseable {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> changed() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return AutoCloseable { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun current(owner: String) = snapshot(owner).cancellable

    private fun cancelPending(id: String) {
        intent(id, false)?.let { pending ->
            alarms.cancel(pending)
            pending.cancel()
        }
    }

    fun snapshot(owner: String): MobileReminderSnapshot =
        synchronized(prefs) {
            val clock = System.currentTimeMillis()
            val elapsed = SystemClock.elapsedRealtime()
            val generation = boot
            val hasBootDrift =
                generation >= 0 &&
                    prefs.all.any { (key, data) ->
                        key.length == 36 &&
                            (MobileReminder.decode(key, data as? String ?: return@any false) ?: return@any false).boot != generation
                    }
            if (hasBootDrift) {
                rescheduleMobileRemindersAfterBoot(
                    prefs = prefs,
                    currentWallMs = clock,
                    currentElapsedMs = elapsed,
                    currentBootCount = generation,
                    canScheduleExactAlarms = exactAllowed(),
                    scheduler = { id, isAlarm, triggerAt ->
                        val pending = requireNotNull(intent(id, true))
                        val type = if (isAlarm) AlarmManager.RTC_WAKEUP else AlarmManager.ELAPSED_REALTIME_WAKEUP
                        alarms.setExactAndAllowWhileIdle(type, triggerAt, pending)
                    },
                    cancelExisting = ::cancelPending,
                )
            }
            prefs.readMobileReminderSnapshot(owner, clock, elapsed, generation) { id ->
                exactAllowed() && intent(id, false) != null
            }
        }

    fun review(id: String): MobileReminderRecord? =
        synchronized(prefs) {
            val key = MobileReminderRecord.key(id)
            val raw = prefs.getString(key, null) ?: return@synchronized null
            MobileReminderRecord.decode(key, raw)?.takeIf { it.recent(System.currentTimeMillis()) }
        }

    fun schedule(
        owner: String,
        profile: String,
        action: MobileAction,
        verify: () -> Unit,
    ): JSONObject =
        synchronized(prefs) {
            require(nativeProfileName.matches(profile) && profile !in setOf("all", "current"))
            check(permitted() && snapshot(owner).active.size < MAX_REMINDERS)
            prepareChannel()
            val now = System.currentTimeMillis()
            val elapsed = SystemClock.elapsedRealtime()
            val id = UUID.randomUUID().toString()
            val entry =
                when (action) {
                    is MobileAction.Timer ->
                        MobileReminder(
                            owner,
                            id,
                            action.label,
                            false,
                            elapsed + action.seconds * 1000L,
                            boot,
                            profile,
                            now + action.seconds * 1000L,
                        )
                    is MobileAction.Alarm ->
                        MobileReminder(
                            owner = owner,
                            id = id,
                            label = action.label,
                            alarm = true,
                            due = action.whenDue.toEpochMilli(),
                            boot = boot,
                            profile = profile,
                            weekdays = action.weekdays,
                            localTime = action.localTime,
                            zoneId = action.zoneId,
                            skipHolidays = action.skipHolidays,
                            holidayRegion = action.holidayRegion,
                        )
                    else -> error("unsupported")
                }
            if (!entry.pending(now, elapsed, boot)) {
                throw PreWriteRefusalException("原定提醒时间已过，未创建提醒（不会自动顺延到明天）")
            }
            val pending = requireNotNull(intent(id, true))
            try {
                verify()
                check(
                    entry.pending(now, elapsed, boot) &&
                        prefs.commitOrRestore(mapOf(id to entry.encode())),
                )
                verify()
                val type =
                    if (entry.alarm) {
                        AlarmManager.RTC_WAKEUP
                    } else {
                        AlarmManager.ELAPSED_REALTIME_WAKEUP
                    }
                check(alarms.canScheduleExactAlarms())
                verify()
                alarms.setExactAndAllowWhileIdle(type, entry.due, pending)
                check(permitted())
                entry.result(now, elapsed)
            } catch (error: Exception) {
                alarms.cancel(pending)
                pending.cancel()
                prefs.commitOrRestore(mapOf(id to null))
                throw error
            }
        }

    fun cancel(
        owner: String,
        id: String,
        verify: () -> Unit,
    ) = prefs.cancelMobileReminder(owner, id, ::snapshot, verify, ::cancelPending)

    fun fire(
        id: String,
        submit: (MobileReminder) -> MobileReminderOutcome,
    ) = synchronized(prefs) {
        val raw = prefs.getString(id, null) ?: return@synchronized
        val entry = MobileReminder.decode(id, raw) ?: return@synchronized
        val generation = boot
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        if (entry.pending(now, elapsed, generation)) return@synchronized
        val initial =
            if (entry.boot ==
                generation
            ) {
                MobileReminderOutcome.Unknown
            } else {
                MobileReminderOutcome.Rebooted
            }
        val record = entry.finish(initial, now, elapsed, generation)
        val updates = MobileReminderHistory(prefs.all, now, listOf(record)).changes
        updates[id] = null
        // A duplicate broadcast or process death cannot repost an already consumed alarm.
        if (!prefs.commitOrRestore(updates)) return@synchronized
        intent(id, false)?.cancel()
        if (initial == MobileReminderOutcome.Rebooted ||
            !prefs.contains(record.key)
        ) {
            return@synchronized
        }
        val result = submit(entry)
        prefs.commitOrRestore(
            mapOf(
                record.key to entry.finish(result, now, elapsed, generation).encode(),
            ),
        )
        if (entry.alarm &&
            entry.weekdays.isNotEmpty() &&
            !entry.localTime.isNullOrBlank() &&
            entry.boot == generation &&
            result != MobileReminderOutcome.Revoked &&
            exactAllowed()
        ) {
            val zone = runCatching { ZoneId.of(entry.zoneId ?: ZoneId.systemDefault().id) }.getOrElse { ZoneId.systemDefault() }
            val nextDue =
                runCatching {
                    nextWeeklyAlarmInstant(
                        time = entry.localTime,
                        weekdays = entry.weekdays,
                        after = Instant.ofEpochMilli(maxOf(entry.due, now)),
                        zone = zone,
                        skipHolidays = entry.skipHolidays,
                        holidayRegion = entry.holidayRegion,
                    ).instant
                }.getOrNull()
            val nextPending = if (nextDue != null) intent(id, true) else null
            if (nextDue != null && nextPending != null) {
                val nextEntry =
                    MobileReminder(
                        owner = entry.owner,
                        id = entry.id,
                        label = entry.label,
                        alarm = true,
                        due = nextDue.toEpochMilli(),
                        boot = generation,
                        profile = entry.profile,
                        weekdays = entry.weekdays,
                        localTime = entry.localTime,
                        zoneId = zone.id,
                        skipHolidays = entry.skipHolidays,
                        holidayRegion = entry.holidayRegion,
                    )
                if (prefs.commitOrRestore(mapOf(id to nextEntry.encode()))) {
                    try {
                        alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextEntry.due, nextPending)
                    } catch (_: Exception) {
                        alarms.cancel(nextPending)
                        nextPending.cancel()
                        prefs.commitOrRestore(mapOf(id to null))
                    }
                }
            }
        }
        Unit
    }
}

class MobileReminderReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != REMINDER_ACTION || intent.data?.scheme != "hermes-alarm") return
        val id = intent.data?.schemeSpecificPart ?: return
        val result = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val dashboard = DashboardSessions.get(context)
                MobileReminders(context).fire(id) {
                    MobileReminderNotifications.submit(context, dashboard, it)
                }
            } catch (_: Exception) {
                // The app can lose permission between scheduling and delivery.
            } finally {
                result.finish()
            }
        }
    }
}
