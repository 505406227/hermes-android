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
internal const val REMINDER_CHECK_UNAVAILABLE = "暂时无法核对本机提醒，请稍后重试"
private const val REMINDER_ACTION = "app.hermes.android.MOBILE_REMINDER"
private const val MAX_REMINDERS = 32

internal enum class ReminderRefusal(
    val detail: String,
) {
    CAPACITY("此 Bot 的本机提醒已达 $MAX_REMINDERS 条。请等待到点通知处理完成，或取消不再需要的提醒。"),
    PERMISSION("请检查本应用的通知和精确闹钟权限。"),
    STALE("原定提醒时间已过，未创建提醒（不会自动顺延到明天）"),
    INVALID_RULE("无法核对重复规则或节假日，未创建提醒"),
    UNAVAILABLE(REMINDER_CHECK_UNAVAILABLE),
}

internal class ReminderScheduleRefused(
    val reason: ReminderRefusal,
) : PreWriteRefusalException(reason.detail)

internal fun reminderCancellationWarning(
    context: Context,
    locale: HermesLocale,
): String = context.forHermesLocale(locale).resources.getString(R.string.sys_misc_reminder_cancel_warning)

internal fun reminderCancellationWarning(locale: HermesLocale): String =
    when (locale) {
        HermesLocale.ZH_CN -> "取消可能未保存，旧提醒仍可能响起。重启后请核对，仍列出的可按编号取消。"
        HermesLocale.JA -> "取り消しが保存されず、以前の通知が届く場合があります。再起動後に確認し、残っていれば番号で取り消せます。"
        HermesLocale.KO -> "취소가 저장되지 않아 이전 알림이 울릴 수 있습니다. 재시작 후 목록에 남은 알림은 번호로 취소할 수 있습니다."
        HermesLocale.DE -> "Stornierung unbestätigt. Alte Erinnerungen können klingeln. Nach Neustart prüfen und ggf. per ID stornieren."
        HermesLocale.FR -> "Annulation incertaine. Les rappels peuvent sonner. Après redémarrage, vérifiez et annulez-les par ID."
        HermesLocale.ES -> "Cancelación sin confirmar. Los avisos podrían sonar. Tras reiniciar, revisa la lista y cancélalos por ID."
        HermesLocale.PT_BR -> "Cancelamento incerto. Alertas podem tocar. Após reiniciar, verifique a lista e cancele-os pelo ID."
        HermesLocale.AR -> "الإلغاء غير مؤكد. قد تستمر التنبيهات. بعد إعادة التشغيل، راجع القائمة وألغِ ما تبقى حسب المعرّف."
        HermesLocale.EN, HermesLocale.SYSTEM ->
            "Cancellation may not be saved. Old reminders may still sound. After restart, check the list and cancel by ID."
    }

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
    unverified: Boolean = false,
): MobileReminderCancelPresentation {
    val isRecurring = weekdays.isNotEmpty()
    val buttonLabel = if (isRecurring) "取消整组重复提醒" else "取消这条提醒"
    val dialogTitle = if (isRecurring) "取消整组重复提醒？" else "取消这条提醒？"
    val waiting = awaitingDelivery(now, elapsed)
    val status =
        when {
            unverified -> "暂时无法核对取消状态"
            hold == WeeklyReminderHold.HolidayCalendar && !weekly -> PAUSED_HOLIDAY_RULE
            hold == WeeklyReminderHold.HolidayCalendar -> PAUSED_HOLIDAY_REMINDER
            hold == WeeklyReminderHold.Paused -> PAUSED_WEEKLY_REMINDER
            missedAt != null -> "本次已过期，后续提醒尚未排定"
            waiting -> "已到时间，通知待处理"
            else -> "待提醒"
        }
    val caveat = if (waiting) "取消不会撤回已提交的通知。\n" else ""
    return if (revealed && !unverified) {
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
            } else if (hold == WeeklyReminderHold.HolidayCalendar) {
                "$rowText\n取消后不会再通知。"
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

internal const val HOLIDAY_RULE_INCOMPLETE = "holiday_rule_incomplete"
internal const val PAUSED_HOLIDAY_RULE = "未保存完整的重复规则，提醒已暂停"
internal const val HOLIDAY_CALENDAR_UNAVAILABLE = "holiday_calendar_unavailable"
internal const val PAUSED_HOLIDAY_REMINDER = "无法核对节假日，后续提醒已暂停"
internal const val PAUSED_WEEKLY_REMINDER = "未能核实原授权，后续提醒已停止"

/** A list can only wait for the boot receiver. A lost identity at delivery cannot be replaced by a later login. */
internal enum class WeeklyReminderHold { AwaitingBoot, AwaitingAccount, Paused, HolidayCalendar }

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
    val phoneLogin: String? = null,
) {
    val weekly = alarm && weekdays.isNotEmpty() && !localTime.isNullOrBlank()

    init {
        val orphanedFilter = hold == WeeklyReminderHold.HolidayCalendar && alarm && skipHolidays
        require(hold == null || ((weekly || orphanedFilter) && missedAt != null && !renewalPending))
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
        zoneId = if (hold == WeeklyReminderHold.HolidayCalendar) zoneId else zoneId ?: ZoneId.systemDefault().id,
        skipHolidays = skipHolidays,
        holidayRegion = holidayRegion,
        missedAt = missed,
        hold = hold,
        phoneLogin = phoneLogin,
    )

    // A previous version could persist an unverified future date. Keep it cancellable without firing it.
    fun needsHolidayData(): Boolean {
        if (!alarm || !skipHolidays || hold != null || renewalPending) return false
        // Older builds could store a one-off date after dropping the only recurrence rule.
        if (!weekly) return true
        return try {
            val zone = zoneId?.let(ZoneId::of) ?: ZoneId.systemDefault()
            !hasWeeklyHolidayData(Instant.ofEpochMilli(due).atZone(zone).toLocalDate(), holidayRegion ?: "CN")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: RuntimeException) {
            true
        }
    }

    fun nextWeeklyDue(now: Long): Long? {
        if (!weekly) return null
        return try {
            val zone = zoneId?.let(ZoneId::of) ?: ZoneId.systemDefault()
            nextWeeklyAlarmInstant(
                time = requireNotNull(localTime),
                weekdays = weekdays,
                after = Instant.ofEpochMilli(maxOf(due, now, missedAt ?: now)),
                zone = zone,
                skipHolidays = skipHolidays,
                holidayRegion = holidayRegion,
            ).instant.toEpochMilli()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: RuntimeException) {
            null
        }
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
            .put("phone_login", phoneLogin)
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
                hold == WeeklyReminderHold.Paused || hold == WeeklyReminderHold.HolidayCalendar -> "paused"
                missedAt != null -> "missed"
                awaitingDelivery(now, elapsed) -> "awaiting_delivery"
                else -> "scheduled"
            },
        ).put("fire_at", Instant.ofEpochMilli(atMillis(now, elapsed)).toString())
        .put("delivery", "app_notification")
        .apply {
            if (weekly || hold == WeeklyReminderHold.HolidayCalendar) {
                if (weekdays.isNotEmpty()) put("weekdays", JSONArray(weekdays.sorted()))
                put("time", localTime)
                put("timezone", zoneId)
                put("skip_holidays", skipHolidays)
                if (skipHolidays) {
                    val region = normalizeHolidayRegion(holidayRegion ?: "CN")
                    put("holiday_region", region)
                    weeklyHolidayYears(region)?.let { put("holiday_calendar_through", "${it.last}-12-31") }
                }
                if (hold == WeeklyReminderHold.HolidayCalendar) {
                    put("pause_reason", if (weekly) HOLIDAY_CALENDAR_UNAVAILABLE else HOLIDAY_RULE_INCOMPLETE)
                }
            }
        }

    companion object {
        fun decode(
            key: String,
            serialized: String,
        ): MobileReminder? =
            try {
                val json = StrictJsonReader(serialized, maxDepth = 3, maxKeys = 17).read() as JSONObject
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
                    phoneLogin = if (json.has("phone_login")) json.getString("phone_login") else null,
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
    }
}

internal class MobileReminderSnapshot(
    val active: List<MobileReminder> = emptyList(),
    val recent: List<MobileReminderRecord> = emptyList(),
    val awaitingDelivery: List<MobileReminder> = emptyList(),
    missed: List<MobileReminder> = emptyList(),
    val unverified: List<MobileReminder> = emptyList(),
) {
    val cancellable = awaitingDelivery + active + missed + unverified

    fun verifiedReminders(): List<MobileReminder> {
        if (unverified.isNotEmpty()) throw PreWriteRefusalException(REMINDER_CHECK_UNAVAILABLE)
        return cancellable
    }

    // A queued delivery or missed group still owns its slot until consumed or cancelled.
    fun requireCapacity() {
        if (verifiedReminders().size >= MAX_REMINDERS) {
            throw ReminderScheduleRefused(ReminderRefusal.CAPACITY)
        }
    }
}

internal fun readReminderBootCount(read: () -> Int): Int =
    try {
        read()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: RuntimeException) {
        -1
    }

internal fun SharedPreferences.readMobileReminderSnapshot(
    owner: String,
    now: Long,
    elapsed: Long,
    generation: Int,
    renewalBlocked: (MobileReminder) -> MobileReminderOutcome? = { MobileReminderOutcome.Unverified },
    cancelExpired: (String) -> Unit = {},
    cancelled: (MobileReminder) -> Boolean? = { false },
    available: (String) -> Boolean,
): MobileReminderSnapshot =
    synchronized(this) {
        // Missing system information cannot prove a reboot, expiry or loss of the original token.
        if (generation < 0) throw PreWriteRefusalException(REMINDER_CHECK_UNAVAILABLE)
        val active = mutableListOf<MobileReminder>()
        val awaiting = mutableListOf<MobileReminder>()
        val missed = mutableListOf<MobileReminder>()
        val unverified = mutableListOf<MobileReminder>()
        val stale = mutableMapOf<String, Any?>()
        val ended = mutableListOf<MobileReminderRecord>()
        val raw = all
        for ((key, data) in raw) {
            if (key.length != 36) continue
            val reminder = MobileReminder.decode(key, data as? String ?: continue) ?: continue
            if (reminder.owner != owner) continue
            when (cancelled(reminder)) {
                true -> {
                    withReminderStorageCheck { cancelExpired(key) }
                    stale[key] = null
                    continue
                }
                null -> {
                    unverified.add(reminder)
                    continue
                }
                false -> Unit
            }
            if (reminder.hold == WeeklyReminderHold.HolidayCalendar || reminder.needsHolidayData()) {
                val paused = reminder.held(now, WeeklyReminderHold.HolidayCalendar)
                if (reminder.hold == null) {
                    withReminderStorageCheck { cancelExpired(key) }
                    stale[key] = paused.encode()
                }
                missed.add(paused)
                continue
            }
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
        for (record in ended) withReminderStorageCheck { cancelExpired(record.item.id) }
        MobileReminderSnapshot(
            active = active.sortedBy { it.atMillis(now, elapsed) },
            recent = history.forOwner(owner),
            awaitingDelivery = awaiting.sortedBy { it.atMillis(now, elapsed) },
            missed = missed.sortedBy { it.due },
            unverified = unverified,
        )
    }

internal fun SharedPreferences.cancelMobileReminder(
    owner: String,
    id: String,
    snapshot: (String) -> MobileReminderSnapshot,
    verify: () -> Unit,
    review: MobileReminderRoster? = null,
    cancelPending: (String) -> Unit,
): Boolean =
    synchronized(this) {
        // Read under the same lock as fire(), including any next occurrence it has just installed.
        val entry = snapshot(owner).cancellable.singleOrNull { it.owner == owner && it.id == id } ?: return@synchronized false
        verify()
        if (!commitOrRestore(mapOf(entry.id to null))) return@synchronized false
        if (review == null) {
            cancelPending(entry.id)
        } else {
            // fire() requires the durable record. Losing the system token cleanup cannot undo this deletion.
            try {
                withReminderStorageCheck { cancelPending(entry.id) }
            } finally {
                withReminderStorageCheck { review.confirmRemoval(entry, this) }
            }
        }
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
    if (generation < 0) return
    if (entry.renewalPending) {
        try {
            cancel()
        } finally {
            finishFailedReminders(listOf(entry.finish(MobileReminderOutcome.Interrupted, now, elapsed, generation)), now)
        }
        return
    }
    if (entry.boot != generation || entry.hold != null || entry.pending(now, elapsed, generation)) return
    if (entry.needsHolidayData()) {
        withReminderStorageCheck { cancel() }
        check(commitOrRestore(mapOf(entry.id to entry.held(now, WeeklyReminderHold.HolidayCalendar).encode())))
        return
    }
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
        when {
            entry.weekly && denied.pausesWeeklyPlan() -> entry.held(now, WeeklyReminderHold.Paused).encode()
            entry.weekly && entry.skipHolidays && denied == null && next == null ->
                entry.held(now, WeeklyReminderHold.HolidayCalendar).encode()
            else -> renewal?.encode(renewalPending = true)
        }
    if (!commitOrRestore(updates) || renewal == null) {
        withReminderStorageCheck { cancel() }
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

/** Wait for the constructor to publish its account on the IO worker, outside the reminders lock. */
internal fun restoreWeeklyRemindersAfterAccountLoad(
    context: Context,
    account: DashboardAccount,
) {
    try {
        if (DashboardSessions.currentAccount() === account && account.signedInForReminders()) {
            MobileReminders(context).restoreAfterBoot(resumedAccount = account)
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        // A storage or system service failure cannot block login or grant a replacement identity.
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
    private val boot get() = readReminderBootCount { Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1) }

    fun exactAllowed() = alarms.canScheduleExactAlarms()

    fun permitted() = scheduleRefusal() == null

    fun scheduleRefusal(): ReminderRefusal? =
        when {
            !exactAllowed() || !notificationAvailable(app, MOBILE_REMINDER_CHANNEL) -> ReminderRefusal.PERMISSION
            boot < 0 -> ReminderRefusal.UNAVAILABLE
            else -> null
        }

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

    fun current(owner: String) = snapshot(owner).verifiedReminders()

    fun retire(exit: MobileProfileExit) {
        try {
            MobileReminderRoster(app, exit.owner).retire(exit, prefs, ::cancelPending)
        } catch (failure: ReminderCancellationNotSaved) {
            app.mainExecutor.execute {
                PhoneAssist.notice(app, reminderCancellationWarning(app, resolveTakeoverLocale(app)))
            }
            throw failure
        }
    }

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
        resumedAccount: DashboardAccount? = null,
    ): () -> MobileReminderOutcome? {
        val access = MobileReminderNotifications.renewalAccess(app, entry)
        val sameBoot = entry.boot == generation && entry.hold != WeeklyReminderHold.Paused
        val existing = if (sameBoot) intent(entry.id, false) else null
        return {
            when {
                !exactAllowed() || (sameBoot && (existing == null || existing != intent(entry.id, false))) ->
                    MobileReminderOutcome.Interrupted
                resumedAccount != null && DashboardSessions.publishedReminderAccount !== resumedAccount -> MobileReminderOutcome.Inactive
                else -> access.unavailable()
            }
        }
    }

    fun restoreAfterBoot(
        previousBootOwner: String? = null,
        clock: Long = System.currentTimeMillis(),
        elapsed: Long = SystemClock.elapsedRealtime(),
        generation: Int = boot,
        resumedAccount: DashboardAccount? = null,
    ) = rescheduleMobileRemindersAfterBoot(
        prefs = prefs,
        currentWallMs = clock,
        currentElapsedMs = elapsed,
        currentBootCount = generation,
        canScheduleExactAlarms = exactAllowed(),
        previousBootOwner = previousBootOwner,
        accountLoaded = DashboardSessions.publishedReminderAccount != null,
        resumedIdentity = resumedAccount?.storage?.identity,
        cancelled = app.reminderCancellationCheck(),
        renewalCheck = { renewalCheck(it, generation, resumedAccount) },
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
                        entry.owner == owner && entry.boot != generation && entry.hold != WeeklyReminderHold.HolidayCalendar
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
                cancelled = app.reminderCancellationCheck(),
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
            val generation = boot
            if (generation < 0) throw PreWriteRefusalException(REMINDER_CHECK_UNAVAILABLE)
            scheduleRefusal()?.let { throw ReminderScheduleRefused(it) }
            snapshot(owner).requireCapacity()
            prepareChannel()
            val now = System.currentTimeMillis()
            val elapsed = SystemClock.elapsedRealtime()
            val id = UUID.randomUUID().toString()
            val phoneLogin = DashboardSessions.publishedPhoneReminderLogin()?.takeIf { it.owns(owner, profile) }?.epoch
            val entry =
                when (action) {
                    is MobileAction.Timer ->
                        MobileReminder(
                            owner,
                            id,
                            action.label,
                            false,
                            elapsed + action.seconds * 1000L,
                            generation,
                            profile,
                            now + action.seconds * 1000L,
                            phoneLogin = phoneLogin,
                        )
                    is MobileAction.Alarm ->
                        MobileReminder(
                            owner = owner,
                            id = id,
                            label = action.label,
                            alarm = true,
                            due = action.whenDue.toEpochMilli(),
                            boot = generation,
                            profile = profile,
                            weekdays = action.weekdays,
                            localTime = action.localTime,
                            zoneId = action.zoneId,
                            skipHolidays = action.skipHolidays,
                            holidayRegion = action.holidayRegion,
                            phoneLogin = phoneLogin,
                        )
                    else -> error("unsupported")
                }
            if (action is MobileAction.Alarm) {
                val repeats = action.weekdays.isNotEmpty() || action.recurrenceRule != null || action.skipHolidays
                if ((repeats && !entry.weekly) || entry.needsHolidayData()) {
                    throw ReminderScheduleRefused(ReminderRefusal.INVALID_RULE)
                }
            }
            if (!entry.pending(now, elapsed, generation)) {
                throw ReminderScheduleRefused(ReminderRefusal.STALE)
            }
            if (app.reminderCancellationCheck()(entry) != false) throw PreWriteRefusalException(REMINDER_CHECK_UNAVAILABLE)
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
    ) = prefs.cancelMobileReminder(owner, id, ::snapshot, verify, cancelPending = ::cancelPending)

    fun retryCancellationReview(
        review: MobileReminderRoster,
        verify: () -> Unit,
    ): Boolean = review.retryCancellationReview(prefs, verify)

    fun cancelFromList(
        owner: String,
        id: String,
        review: MobileReminderRoster,
        verify: () -> Unit,
    ) = prefs.cancelMobileReminder(owner, id, ::snapshot, verify, review, ::cancelPending)

    fun fire(
        id: String,
        dashboard: DashboardSessions? = null,
        submit: ((MobileReminder) -> MobileReminderOutcome)? = null,
    ) = synchronized(prefs) {
        require((dashboard == null) != (submit == null))
        val raw = prefs.getString(id, null) ?: return@synchronized
        val entry = MobileReminder.decode(id, raw) ?: return@synchronized
        val generation = boot
        val eligible = generation >= 0 && entry.boot == generation && entry.hold == null && !entry.renewalPending
        // Pin one login, Bot grant and system token across notify and both sides of renewal.
        val delivery =
            if (dashboard != null && eligible) {
                val token = intent(id, false)
                MobileReminderNotifications.deliveryAccess(app, dashboard, entry) {
                    token != null && exactAllowed() && token == intent(id, false)
                }
            } else {
                null
            }
        val renewal =
            if (entry.weekly && eligible) {
                if (delivery != null) delivery::unavailable else renewalCheck(entry, generation)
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
            submit = submit ?: { MobileReminderNotifications.submit(app, it, requireNotNull(delivery)) },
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
                MobileReminders(context).fire(id, dashboard)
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
