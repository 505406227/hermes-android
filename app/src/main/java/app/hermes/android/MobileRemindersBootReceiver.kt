package app.hermes.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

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

private class BootReminderPlan(
    val original: MobileReminder,
    val updated: MobileReminder,
    val blocked: () -> MobileReminderOutcome?,
) {
    val isRenewal = original.weekly && updated.due != original.due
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
    previousBootOwner: String? = null,
    accountLoaded: Boolean = true,
    resumedIdentity: String? = null,
    cancelled: (MobileReminder) -> Boolean? = { false },
    renewalCheck: (MobileReminder) -> (() -> MobileReminderOutcome?) = { { MobileReminderOutcome.Unverified } },
): BootRescheduleSummary =
    synchronized(prefs) {
        require(previousBootOwner == null || resumedIdentity == null)
        if (currentBootCount < 0) {
            return@synchronized BootRescheduleSummary(0, 0, 0, 0)
        }
        val all = prefs.all
        val updates = mutableMapOf<String, Any?>()
        val ended = mutableListOf<MobileReminderRecord>()
        val plans = mutableListOf<BootReminderPlan>()
        var expiredArchived = 0
        var revokedArchived = 0
        var alreadyCurrent = 0

        for ((key, raw) in all) {
            if (key.length != 36) continue
            val entry = MobileReminder.decode(key, raw as? String ?: continue) ?: continue
            // The fallback used by a list request can only restore this owner's older boot.
            if (previousBootOwner != null && (entry.owner != previousBootOwner || entry.boot == currentBootCount)) continue
            if (resumedIdentity != null) {
                if (entry.hold != WeeklyReminderHold.AwaitingAccount) continue
                val profile = entry.profile ?: continue
                if (entry.owner != mobileReminderOwner(resumedIdentity, profile)) continue
            }
            when (cancelled(entry)) {
                true -> {
                    withReminderStorageCheck { cancelExisting(key) }
                    updates[key] = null
                    continue
                }
                null -> continue
                false -> Unit
            }
            if (entry.hold == WeeklyReminderHold.HolidayCalendar) continue
            if (entry.needsHolidayData()) {
                withReminderStorageCheck { cancelExisting(entry.id) }
                updates[key] = entry.held(currentWallMs, WeeklyReminderHold.HolidayCalendar).encode()
                continue
            }
            val sameBootTimer = !entry.alarm && entry.boot == currentBootCount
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
                    entry.missedAt != null || targetWallMs == null || targetWallMs <= currentWallMs
                }

            if (passedWhileStopped && !entry.weekly && !entry.renewalPending) {
                withReminderStorageCheck { cancelExisting(entry.id) }
                updates[key] = null
                ended.add(entry.finish(MobileReminderOutcome.Rebooted, currentWallMs, currentElapsedMs, currentBootCount))
                expiredArchived++
                continue
            }

            val checkRenewal: () -> MobileReminderOutcome? =
                when {
                    !canScheduleExactAlarms || entry.renewalPending -> ({ MobileReminderOutcome.Interrupted })
                    passedWhileStopped -> renewalCheck(entry)
                    else -> ({ null })
                }
            val unavailable = checkRenewal()
            val blocked = unavailable.weeklyDenial()
            if (entry.weekly && passedWhileStopped && (blocked == null || blocked.pausesWeeklyPlan())) {
                if (entry.hold == WeeklyReminderHold.Paused) continue
                if (entry.hold == WeeklyReminderHold.AwaitingAccount &&
                    (resumedIdentity == null || blocked == MobileReminderOutcome.Inactive)
                ) {
                    continue
                }
                if (previousBootOwner != null) {
                    // A list may beat BOOT_COMPLETED. Freeze the missed occurrence even if the clock rolls back.
                    if (entry.hold == null) updates[key] = entry.held(currentWallMs, WeeklyReminderHold.AwaitingBoot).encode()
                    continue
                }
                if (!accountLoaded && unavailable == MobileReminderOutcome.Inactive) {
                    // A cold worker cannot manufacture a login. Keep the old identity and any same-boot token.
                    updates[key] = entry.held(currentWallMs, WeeklyReminderHold.AwaitingAccount).encode()
                    continue
                }
                if (resumedIdentity == null && entry.boot == currentBootCount && unavailable != null) {
                    // MY_PACKAGE_REPLACED may race a queued alarm. A blocked update must not consume its token.
                    if (entry.missedAt == null) updates[key] = entry.weeklyOccurrence(entry.due, currentWallMs).encode()
                    continue
                }
                if (blocked != null) {
                    withReminderStorageCheck { cancelExisting(entry.id) }
                    updates[key] = entry.held(currentWallMs, WeeklyReminderHold.Paused).encode()
                    ended.add(entry.finish(blocked, currentWallMs, currentElapsedMs, currentBootCount))
                    expiredArchived++
                    continue
                }
            }
            if (blocked != null) {
                withReminderStorageCheck { cancelExisting(entry.id) }
                updates[key] = null
                ended.add(entry.finish(blocked, currentWallMs, currentElapsedMs, currentBootCount))
                revokedArchived++
                continue
            }

            val nextAlarmDue =
                if (passedWhileStopped && entry.weekly) {
                    ended.add(entry.finish(MobileReminderOutcome.Rebooted, currentWallMs, currentElapsedMs, currentBootCount))
                    expiredArchived++
                    entry.nextWeeklyDue(currentWallMs) ?: run {
                        withReminderStorageCheck { cancelExisting(entry.id) }
                        updates[key] =
                            if (entry.skipHolidays) entry.held(currentWallMs, WeeklyReminderHold.HolidayCalendar).encode() else null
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
                    phoneLogin = entry.phoneLogin,
                )

            val plan = BootReminderPlan(entry, updatedEntry, checkRenewal)
            if (entry.boot != currentBootCount || entry.due != newDue || entry.planned != newPlanned) {
                updates[key] = updatedEntry.encode(renewalPending = plan.isRenewal)
            }
            plans += plan
        }

        if (ended.isNotEmpty()) {
            val history = MobileReminderHistory(all, currentWallMs, ended)
            updates.putAll(history.changes)
        }
        // Never create a system alarm before its matching generation and due time are durable.
        if (updates.isNotEmpty()) check(prefs.commitOrRestore(updates))
        var rescheduled = 0
        val failures = mutableListOf<MobileReminderRecord>()
        var cleanupFailure: RuntimeException? = null
        try {
            for (plan in plans) {
                val entry = plan.updated
                var failure: MobileReminderOutcome? = MobileReminderOutcome.Interrupted
                try {
                    failure =
                        prefs.scheduleCheckedReminder(entry.takeIf { plan.isRenewal }, plan.blocked) {
                            scheduler.scheduleExact(entry.id, entry.alarm, entry.due)
                        }
                } finally {
                    if (failure != null) {
                        failures.add(plan.original.finish(failure, currentWallMs, currentElapsedMs, currentBootCount))
                        try {
                            cancelExisting(entry.id)
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (problem: RuntimeException) {
                            // Report a failed rollback after letting other accounts finish restoring.
                            if (cleanupFailure == null) cleanupFailure = problem
                        }
                    }
                }
                if (failure != null) {
                    if (!failure.pausesWeeklyPlan()) {
                        if (plan.isRenewal) expiredArchived--
                        revokedArchived++
                    }
                } else if (entry.id in updates) {
                    rescheduled++
                } else {
                    alreadyCurrent++
                }
            }
        } finally {
            prefs.finishFailedReminders(failures, currentWallMs)
        }

        cleanupFailure?.let { throw it }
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
                MobileReminders(app).restoreAfterBoot()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Fail-closed if storage or AlarmManager is unavailable during early boot.
            } finally {
                pendingResult.finish()
            }
        }
    }
}
