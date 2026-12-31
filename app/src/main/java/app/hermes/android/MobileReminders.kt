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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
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
    val status =
        when {
            hold == WeeklyReminderHold.Paused -> PAUSED_WEEKLY_REMINDER
            missedAt != null -> "本次已过期，后续提醒尚未排定"
            waiting -> "已到时间，通知待处理"
            else -> "待提醒"
        }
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
        MobileReminderCancelPresentation(rowText, buttonLabel, dialogTitle, caveat + dialogImpact)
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

internal const val PAUSED_WEEKLY_REMINDER = "未能核实原授权，后续提醒已停止"

/** A list can only wait for the boot receiver. A lost identity at delivery cannot be replaced by a later login. */
internal enum class WeeklyReminderHold { AwaitingBoot, AwaitingAccount, Paused }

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
    // A read may retire a missed occurrence, but only its broadcast may renew the group.
    val missedAt: Long? = null,
    // A crash before the renewed system alarm was verified must not turn it into a new first alarm.
    val renewalPending: Boolean = false,
    val hold: WeeklyReminderHold? = null,
) {
    val weekly = alarm && weekdays.isNotEmpty() && !localTime.isNullOrBlank()

    init {
        require(hold == null || (weekly && missedAt != null && !renewalPending))
    }

    fun held(
        now: Long,
        reason: WeeklyReminderHold,
    ) = weeklyOccurrence(due, missedAt ?: now, reason)

    fun weeklyOccurrence(
        at: Long,
        missed: Long? = null,
        hold: WeeklyReminderHold? = null,
    ) = MobileReminder(
        owner = owner,
        id = id,
        label = label,
        alarm = true,
        due = at,
        boot = boot,
        profile = profile,
        weekdays = weekdays,
        localTime = localTime,
        zoneId = zoneId ?: ZoneId.systemDefault().id,
        skipHolidays = skipHolidays,
        holidayRegion = holidayRegion,
        missedAt = missed,
        hold = hold,
    )

    fun nextWeeklyDue(now: Long): Long? {
        if (!weekly) return null
        val zone = runCatching { ZoneId.of(zoneId ?: ZoneId.systemDefault().id) }.getOrElse { ZoneId.systemDefault() }
        return runCatching {
            nextWeeklyAlarmInstant(
                time = requireNotNull(localTime),
                weekdays = weekdays,
                after = Instant.ofEpochMilli(maxOf(due, now, missedAt ?: now)),
                zone = zone,
                skipHolidays = skipHolidays,
                holidayRegion = holidayRegion,
            ).instant.toEpochMilli()
        }.getOrNull()
    }

    fun atMillis(
        now: Long,
        elapsed: Long,
    ): Long = if (alarm) due else now + (due - elapsed)

    fun pending(
        now: Long,
        elapsed: Long,
        generation: Int,
    ) = generation == boot && missedAt == null && due > if (alarm) now else elapsed

    fun awaitingDelivery(
        now: Long,
        elapsed: Long,
    ): Boolean {
        val clock = if (alarm) now else elapsed
        return missedAt == null && due <= clock && due > clock - MOBILE_REMINDER_RETENTION
    }

    fun encode(renewalPending: Boolean = this.renewalPending): String =
        JSONObject()
            .put("owner", owner)
            .put("id", id)
            .put("label", label)
            .put("alarm", alarm)
            .put("due", due)
            .put("boot", boot)
            .put("profile", profile)
            .put("planned", planned)
            .put("missed_at", missedAt)
            .put("weekly_hold", hold?.name)
            .apply {
                if (renewalPending) put("renewal_pending", true)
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
        val summary = formatAlarmReviewSummaryZh(result(now, elapsed), zone, showSeconds = true)
        return "${if (alarm) "提醒" else "倒计时"} · $summary\n$id"
    }

    fun result(
        now: Long,
        elapsed: Long,
    ) = JSONObject()
        .put("id", id)
        .put("label", label)
        .put("kind", if (alarm) "alarm" else "timer")
        .put(
            "state",
            when {
                hold == WeeklyReminderHold.Paused -> "paused"
                missedAt != null -> "missed"
                awaitingDelivery(now, elapsed) -> "awaiting_delivery"
                else -> "scheduled"
            },
        ).put("fire_at", Instant.ofEpochMilli(atMillis(now, elapsed)).toString())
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
                    missedAt = json.nativeInteger("missed_at"),
                    renewalPending = if (json.has("renewal_pending")) json.get("renewal_pending") as Boolean else false,
                    hold = if (json.has("weekly_hold")) WeeklyReminderHold.valueOf(json.getString("weekly_hold")) else null,
                )
            }.getOrNull()
    }
}

internal class MobileReminderSnapshot(
    val active: List<MobileReminder> = emptyList(),
    val recent: List<MobileReminderRecord> = emptyList(),
    val awaitingDelivery: List<MobileReminder> = emptyList(),
    missed: List<MobileReminder> = emptyList(),
) {
    val cancellable = awaitingDelivery + active + missed

    // A queued delivery or missed group still owns its slot until consumed or cancelled.
    fun requireCapacity() {
        if (cancellable.size >= MAX_REMINDERS) {
            throw PreWriteRefusalException("此 Bot 的本机提醒已达 $MAX_REMINDERS 条。请等待到点通知处理完成，或取消不再需要的提醒。")
        }
    }
}

internal fun SharedPreferences.readMobileReminderSnapshot(
    owner: String,
    now: Long,
    elapsed: Long,
    generation: Int,
    renewalBlocked: (MobileReminder) -> MobileReminderOutcome? = { MobileReminderOutcome.Unverified },
    cancelExpired: (String) -> Unit = {},
    available: (String) -> Boolean,
): MobileReminderSnapshot =
    synchronized(this) {
        val active = mutableListOf<MobileReminder>()
        val awaiting = mutableListOf<MobileReminder>()
        val missed = mutableListOf<MobileReminder>()
        val stale = mutableMapOf<String, Any?>()
        val ended = mutableListOf<MobileReminderRecord>()
        val raw = all
        for ((key, data) in raw) {
            if (key.length != 36) continue
            val reminder = MobileReminder.decode(key, data as? String ?: continue) ?: continue
            if (reminder.owner != owner) continue
            val expired =
                when {
                    reminder.renewalPending -> MobileReminderOutcome.Interrupted
                    reminder.hold == null && reminder.boot != generation -> MobileReminderOutcome.Rebooted
                    reminder.boot == generation && reminder.hold != WeeklyReminderHold.Paused && !available(key) ->
                        MobileReminderOutcome.Interrupted
                    reminder.pending(now, elapsed, generation) -> {
                        active.add(reminder)
                        continue
                    }
                    // The receiver takes this same lock before consuming a queued broadcast.
                    reminder.awaitingDelivery(now, elapsed) -> {
                        awaiting.add(reminder)
                        continue
                    }
                    reminder.weekly -> {
                        val blocked = renewalBlocked(reminder).weeklyDenial()
                        // A temporary delivery block leaves the original group available for cancellation only.
                        if (blocked == null || blocked.pausesWeeklyPlan()) {
                            // Never schedule on a list request or let a wall-clock rollback revive this slot.
                            val retired =
                                if (reminder.missedAt == null) {
                                    reminder.weeklyOccurrence(reminder.due, now).also { stale[key] = it.encode() }
                                } else {
                                    reminder
                                }
                            missed.add(retired)
                            continue
                        }
                        blocked
                    }
                    else -> MobileReminderOutcome.Expired
                }
            stale[key] = null
            ended.add(reminder.finish(expired, now, elapsed, generation))
        }
        val history = MobileReminderHistory(raw, now, ended)
        stale.putAll(history.changes)
        if (stale.isNotEmpty()) check(commitOrRestore(stale))
        for (record in ended) cancelExpired(record.item.id)
        MobileReminderSnapshot(
            active = active.sortedBy { it.atMillis(now, elapsed) },
            recent = history.forOwner(owner),
            awaitingDelivery = awaiting.sortedBy { it.atMillis(now, elapsed) },
            missed = missed.sortedBy { it.due },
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

/** Use the same login, grant and system permission on both sides of the AlarmManager call. */
internal fun SharedPreferences.scheduleCheckedReminder(
    renewal: MobileReminder?,
    blocked: () -> MobileReminderOutcome?,
    schedule: () -> Unit,
): MobileReminderOutcome? =
    try {
        blocked().weeklyDenial() ?: run {
            schedule()
            blocked().weeklyDenial() ?: if (renewal != null && !commitOrRestore(mapOf(renewal.id to renewal.encode()))) {
                MobileReminderOutcome.Interrupted
            } else {
                null
            }
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        MobileReminderOutcome.Interrupted
    }

/** A failed renewal can never be mistaken for a future first alarm, even if cancellation itself failed. */
internal fun SharedPreferences.finishFailedReminders(
    failures: List<MobileReminderRecord>,
    now: Long,
    preserveDelivery: Boolean = false,
) {
    if (failures.isEmpty()) return
    val changes = if (preserveDelivery) emptyMap() else MobileReminderHistory(all, now, failures).changes
    check(
        commitRevocation {
            for (record in failures) {
                val item = record.item
                if (item.weekly && record.outcome.pausesWeeklyPlan()) {
                    putString(item.id, item.held(now, WeeklyReminderHold.Paused).encode())
                } else {
                    remove(item.id)
                }
            }
            for ((key, encoded) in changes) putString(key, encoded as String?)
        },
    )
}

/** A consumed occurrence is never posted twice. Its delivery result and the future plan are independent. */
internal fun SharedPreferences.consumeDueMobileReminder(
    entry: MobileReminder,
    now: Long,
    elapsed: Long,
    generation: Int,
    blocked: () -> MobileReminderOutcome?,
    schedule: (Long) -> Unit,
    cancel: () -> Unit,
    submit: (MobileReminder) -> MobileReminderOutcome,
) {
    check(Thread.holdsLock(this))
    if (entry.renewalPending) {
        try {
            cancel()
        } finally {
            finishFailedReminders(listOf(entry.finish(MobileReminderOutcome.Interrupted, now, elapsed, generation)), now)
        }
        return
    }
    if (entry.boot != generation || entry.hold != null || entry.pending(now, elapsed, generation)) return
    val delivery =
        if (entry.awaitingDelivery(now, elapsed)) {
            val record = entry.finish(MobileReminderOutcome.Unknown, now, elapsed, generation)
            val changes = MobileReminderHistory(all, now, listOf(record)).changes
            changes[entry.id] = null
            if (!commitOrRestore(changes) || !contains(record.key)) {
                cancel()
                return
            }
            if (entry.weekly) blocked() ?: submit(entry) else submit(entry)
        } else {
            null
        }
    val unavailable = if (entry.weekly) blocked().weeklyDenial() else null
    val denied =
        when {
            unavailable != null && !unavailable.pausesWeeklyPlan() -> unavailable
            delivery == null || delivery == MobileReminderOutcome.Submitted || delivery == MobileReminderOutcome.Unknown -> unavailable
            else -> delivery.weeklyDenial() ?: unavailable
        }
    val next = if (denied == null) entry.nextWeeklyDue(now) else null
    val outcome =
        when {
            delivery != null -> delivery
            denied != null -> denied
            entry.weekly && next == null -> MobileReminderOutcome.Interrupted
            else -> MobileReminderOutcome.Expired
        }
    val record = entry.finish(outcome, now, elapsed, generation)
    val updates = MobileReminderHistory(all, now, listOf(record)).changes
    val renewal = next?.let { entry.weeklyOccurrence(it) }
    updates[entry.id] =
        if (entry.weekly && denied.pausesWeeklyPlan()) {
            entry.held(now, WeeklyReminderHold.Paused).encode()
        } else {
            renewal?.encode(renewalPending = true)
        }
    if (!commitOrRestore(updates) || renewal == null) {
        cancel()
        return
    }
    var failure: MobileReminderOutcome? = MobileReminderOutcome.Interrupted
    try {
        failure = scheduleCheckedReminder(renewal, blocked) { schedule(renewal.due) }
    } finally {
        if (failure != null) {
            try {
                cancel()
            } finally {
                val failed = entry.finish(failure, now, elapsed, generation)
                finishFailedReminders(listOf(failed), now, preserveDelivery = delivery != null)
            }
        }
    }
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

    internal fun cancelPending(id: String) {
        intent(id, false)?.let { pending ->
            try {
                alarms.cancel(pending)
            } finally {
                pending.cancel()
            }
        }
    }

    private fun renewalCheck(
        entry: MobileReminder,
        generation: Int,
    ): () -> MobileReminderOutcome? {
        val access = MobileReminderNotifications.renewalAccess(app, entry)
        val sameBoot = entry.boot == generation && entry.hold != WeeklyReminderHold.Paused
        val existing = if (sameBoot) intent(entry.id, false) else null
        return {
            if (!exactAllowed() || (sameBoot && (existing == null || existing != intent(entry.id, false)))) {
                MobileReminderOutcome.Interrupted
            } else {
                access.unavailable()
            }
        }
    }

    fun restoreAfterBoot(
        previousBootOwner: String? = null,
        clock: Long = System.currentTimeMillis(),
        elapsed: Long = SystemClock.elapsedRealtime(),
        generation: Int = boot,
    ) = rescheduleMobileRemindersAfterBoot(
        prefs = prefs,
        currentWallMs = clock,
        currentElapsedMs = elapsed,
        currentBootCount = generation,
        canScheduleExactAlarms = exactAllowed(),
        previousBootOwner = previousBootOwner,
        accountLoaded = DashboardSessions.currentAccount() != null,
        renewalCheck = { renewalCheck(it, generation) },
        scheduler = { id, isAlarm, triggerAt ->
            val pending = requireNotNull(intent(id, true))
            val type = if (isAlarm) AlarmManager.RTC_WAKEUP else AlarmManager.ELAPSED_REALTIME_WAKEUP
            alarms.setExactAndAllowWhileIdle(type, triggerAt, pending)
        },
        cancelExisting = ::cancelPending,
    )

    fun snapshot(owner: String): MobileReminderSnapshot =
        synchronized(prefs) {
            val clock = System.currentTimeMillis()
            val elapsed = SystemClock.elapsedRealtime()
            val generation = boot
            val hasBootDrift =
                generation >= 0 &&
                    prefs.all.any { (key, data) ->
                        if (key.length != 36) return@any false
                        val entry = MobileReminder.decode(key, data as? String ?: return@any false) ?: return@any false
                        entry.owner == owner && entry.boot != generation
                    }
            if (hasBootDrift) {
                restoreAfterBoot(owner, clock, elapsed, generation)
            }
            prefs.readMobileReminderSnapshot(
                owner,
                clock,
                elapsed,
                generation,
                renewalBlocked = {
                    if (!exactAllowed()) {
                        MobileReminderOutcome.Interrupted
                    } else {
                        MobileReminderNotifications
                            .renewalAccess(
                                app,
                                it,
                            ).unavailable()
                    }
                },
                cancelExpired = ::cancelPending,
                available = { id -> exactAllowed() && intent(id, false) != null },
            )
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
            check(permitted())
            snapshot(owner).requireCapacity()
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
        val renewal =
            if (entry.weekly && entry.boot == generation && entry.hold == null && !entry.renewalPending) {
                renewalCheck(entry, generation)
            } else {
                null
            }
        prefs.consumeDueMobileReminder(
            entry,
            System.currentTimeMillis(),
            SystemClock.elapsedRealtime(),
            generation,
            blocked = { renewal?.invoke() },
            schedule = { due ->
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, due, requireNotNull(intent(id, false)))
            },
            cancel = { cancelPending(id) },
            submit = submit,
        )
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
                // Only a real alarm delivery may resolve the saved login for offline checks after process death.
                val dashboard = DashboardSessions.get(context)
                MobileReminders(context).fire(id) {
                    MobileReminderNotifications.submit(context, dashboard, it)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // The app can lose permission between scheduling and delivery.
            } finally {
                result.finish()
            }
        }
    }
}
