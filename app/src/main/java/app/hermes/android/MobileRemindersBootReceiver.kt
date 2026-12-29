package app.hermes.android

import android.app.AlarmManager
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
import java.time.Instant
import java.time.ZoneId

private const val BOOT_REMINDER_PREFS: String = "mobile-reminders-v1"
private const val BOOT_REMINDER_ACTION: String = "app.hermes.android.MOBILE_REMINDER"

internal data class BootRescheduleSummary(
    val rescheduledCount: Int,
    val expiredArchivedCount: Int,
    val revokedArchivedCount: Int,
    val skippedAlreadyCurrentCount: Int,
)

internal fun interface BootAlarmScheduler {
    fun scheduleExact(
        id: String,
        isAlarm: Boolean,
        triggerAtMillis: Long,
    )
}

/**
 * Pure JVM-testable rescheduler restoring still-pending app-local alarms and countdown timers
 * stored in `"mobile-reminders-v1"` after device reboot (`BOOT_COMPLETED`) or app update
 * (`MY_PACKAGE_REPLACED`).
 *
 * - Wall-clock alarms (`alarm == true`) retain their epoch `due` and advance `boot` to [currentBootCount].
 * - Countdown timers (`alarm == false`) recalculate `due = currentElapsedMs + (planned - currentWallMs)`
 *   because `SystemClock.elapsedRealtime()` resets across reboot.
 * - Items whose target time already passed while powered off are cleanly archived in
 *   [MobileReminderHistory] with [MobileReminderOutcome.Rebooted] (never silently dropped).
 * - If exact alarm permission was revoked (`!canScheduleExactAlarms`), nothing is scheduled and
 *   affected items are archived with [MobileReminderOutcome.Interrupted].
 */
internal fun rescheduleMobileRemindersAfterBoot(
    prefs: SharedPreferences,
    currentWallMs: Long,
    currentElapsedMs: Long,
    currentBootCount: Int,
    canScheduleExactAlarms: Boolean,
    scheduler: BootAlarmScheduler,
    cancelExisting: (id: String) -> Unit = {},
): BootRescheduleSummary =
    synchronized(prefs) {
        if (currentBootCount < 0) {
            return@synchronized BootRescheduleSummary(0, 0, 0, 0)
        }
        val all = prefs.all
        val updates = mutableMapOf<String, Any?>()
        val ended = mutableListOf<MobileReminderRecord>()
        var rescheduled = 0
        var expiredArchived = 0
        var revokedArchived = 0
        var alreadyCurrent = 0

        for ((key, raw) in all) {
            if (key.length != 36) continue
            val entry = MobileReminder.decode(key, raw as? String ?: continue) ?: continue
            val sameBootTimer = !entry.alarm && entry.boot == currentBootCount
            val isWeeklyAlarm = entry.alarm && entry.weekdays.isNotEmpty() && !entry.localTime.isNullOrBlank()
            val targetWallMs: Long? =
                if (entry.alarm) {
                    entry.due
                } else {
                    entry.planned
                }
            val passedWhileStopped =
                if (sameBootTimer) {
                    entry.due <= currentElapsedMs
                } else {
                    targetWallMs == null || targetWallMs <= currentWallMs
                }

            if (passedWhileStopped && !isWeeklyAlarm) {
                cancelExisting(entry.id)
                updates[key] = null
                ended.add(entry.finish(MobileReminderOutcome.Rebooted, currentWallMs, currentElapsedMs, currentBootCount))
                expiredArchived++
                continue
            }

            if (!canScheduleExactAlarms) {
                cancelExisting(entry.id)
                updates[key] = null
                ended.add(entry.finish(MobileReminderOutcome.Interrupted, currentWallMs, currentElapsedMs, currentBootCount))
                revokedArchived++
                continue
            }

            val nextAlarmDue =
                if (passedWhileStopped && isWeeklyAlarm) {
                    ended.add(entry.finish(MobileReminderOutcome.Rebooted, currentWallMs, currentElapsedMs, currentBootCount))
                    expiredArchived++
                    val zone =
                        runCatching { ZoneId.of(entry.zoneId ?: ZoneId.systemDefault().id) }
                            .getOrElse { ZoneId.systemDefault() }
                    runCatching {
                        nextWeeklyAlarmInstant(
                            time = requireNotNull(entry.localTime),
                            weekdays = entry.weekdays,
                            after = Instant.ofEpochMilli(currentWallMs),
                            zone = zone,
                            skipHolidays = entry.skipHolidays,
                            holidayRegion = entry.holidayRegion,
                        ).instant.toEpochMilli()
                    }.getOrNull() ?: run {
                        cancelExisting(entry.id)
                        updates[key] = null
                        continue
                    }
                } else {
                    targetWallMs ?: continue
                }

            val newDue =
                when {
                    entry.alarm -> nextAlarmDue
                    sameBootTimer -> entry.due
                    else -> currentElapsedMs + (requireNotNull(targetWallMs) - currentWallMs)
                }
            val newPlanned =
                when {
                    entry.alarm -> entry.planned
                    sameBootTimer -> currentWallMs + (entry.due - currentElapsedMs)
                    else -> targetWallMs
                }

            val updatedEntry =
                MobileReminder(
                    owner = entry.owner,
                    id = entry.id,
                    label = entry.label,
                    alarm = entry.alarm,
                    due = newDue,
                    boot = currentBootCount,
                    profile = entry.profile,
                    planned = newPlanned,
                    weekdays = entry.weekdays,
                    localTime = entry.localTime,
                    zoneId = entry.zoneId,
                    skipHolidays = entry.skipHolidays,
                    holidayRegion = entry.holidayRegion,
                )

            val scheduled =
                runCatching {
                    scheduler.scheduleExact(updatedEntry.id, updatedEntry.alarm, updatedEntry.due)
                }.isSuccess

            if (scheduled) {
                if (entry.boot == currentBootCount && entry.due == newDue && entry.planned == newPlanned) {
                    alreadyCurrent++
                } else {
                    updates[key] = updatedEntry.encode()
                    rescheduled++
                }
            } else {
                cancelExisting(entry.id)
                updates[key] = null
                ended.add(entry.finish(MobileReminderOutcome.Interrupted, currentWallMs, currentElapsedMs, currentBootCount))
                revokedArchived++
            }
        }

        if (ended.isNotEmpty()) {
            val history = MobileReminderHistory(all, currentWallMs, ended)
            updates.putAll(history.changes)
        }
        if (updates.isNotEmpty()) {
            prefs.commitOrRestore(updates)
        }

        BootRescheduleSummary(
            rescheduledCount = rescheduled,
            expiredArchivedCount = expiredArchived,
            revokedArchivedCount = revokedArchived,
            skippedAlreadyCurrentCount = alreadyCurrent,
        )
    }

/**
 * Reschedules active app-local alarms/timers across `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED`
 * so `MobileReminders` entries are not lost when Android increments `BOOT_COUNT` on reboot.
 * Never auto-reschedules previously revoked permissions.
 */
class MobileRemindersBootReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val alarms = app.getSystemService(AlarmManager::class.java) ?: return@launch
                val prefs = app.getSharedPreferences(BOOT_REMINDER_PREFS, Context.MODE_PRIVATE)
                val bootCount = Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
                val nowWall = System.currentTimeMillis()
                val nowElapsed = SystemClock.elapsedRealtime()
                val exactAllowed = alarms.canScheduleExactAlarms()
                rescheduleMobileRemindersAfterBoot(
                    prefs = prefs,
                    currentWallMs = nowWall,
                    currentElapsedMs = nowElapsed,
                    currentBootCount = bootCount,
                    canScheduleExactAlarms = exactAllowed,
                    scheduler = { id, isAlarm, triggerAtMillis ->
                        val pending =
                            buildReminderBroadcastPendingIntent(app, id, create = true)
                                ?: error("PendingIntent unavailable")
                        val type =
                            if (isAlarm) {
                                AlarmManager.RTC_WAKEUP
                            } else {
                                AlarmManager.ELAPSED_REALTIME_WAKEUP
                            }
                        alarms.setExactAndAllowWhileIdle(type, triggerAtMillis, pending)
                    },
                    cancelExisting = { id ->
                        buildReminderBroadcastPendingIntent(app, id, create = false)?.let { existing ->
                            alarms.cancel(existing)
                            existing.cancel()
                        }
                    },
                )
            } catch (_: Exception) {
                // Fail-closed if storage or AlarmManager is unavailable during early boot.
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun buildReminderBroadcastPendingIntent(
        context: Context,
        id: String,
        create: Boolean,
    ): PendingIntent? =
        PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, MobileReminderReceiver::class.java)
                .setAction(BOOT_REMINDER_ACTION)
                .setData(Uri.fromParts("hermes-alarm", id, null)),
            PendingIntent.FLAG_IMMUTABLE or
                (if (create) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_NO_CREATE),
        )
}
