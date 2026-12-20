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
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

internal const val MOBILE_REMINDER_CHANNEL = "hermes_mobile_reminders"
private const val REMINDER_ACTION = "app.hermes.android.MOBILE_REMINDER"
private const val MAX_REMINDERS = 32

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
            .toString()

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
        .put("state", "scheduled")
        .put("fire_at", Instant.ofEpochMilli(atMillis(now, elapsed)).toString())
        .put("delivery", "app_notification")

    companion object {
        fun decode(
            key: String,
            serialized: String,
        ): MobileReminder? =
            runCatching {
                val json = StrictJsonReader(serialized, maxDepth = 2, maxKeys = 8).read() as JSONObject
                val owner = json.nativeText("owner")
                val id = json.nativeText("id")
                val label = json.nativeText("label")
                require(
                    owner.matches(Regex("[0-9a-f]{64}")) &&
                        id == key &&
                        UUID.fromString(id).toString() == id,
                )
                require(label.length in 1..100 && label.none(Char::isISOControl))
                val profile = if (json.has("profile")) json.get("profile") as String else null
                require(
                    profile == null ||
                        nativeProfileName.matches(profile) &&
                        profile !in setOf("all", "current"),
                )
                MobileReminder(
                    owner,
                    id,
                    label,
                    json.get("alarm") as Boolean,
                    requireNotNull(json.nativeInteger("due")),
                    json.get("boot") as Int,
                    profile,
                    json.nativeInteger("planned"),
                )
            }.getOrNull()
    }
}

internal class MobileReminderSnapshot(
    val active: List<MobileReminder> = emptyList(),
    val recent: List<MobileReminderRecord> = emptyList(),
)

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

    fun current(owner: String) = snapshot(owner).active

    fun snapshot(owner: String): MobileReminderSnapshot =
        synchronized(prefs) {
            val clock = System.currentTimeMillis()
            val elapsed = SystemClock.elapsedRealtime()
            val generation = boot
            val active = mutableListOf<MobileReminder>()
            val stale = mutableMapOf<String, Any?>()
            val ended = mutableListOf<MobileReminderRecord>()
            val all = prefs.all
            for ((key, data) in all) {
                if (key.length != 36) continue
                val reminder = MobileReminder.decode(key, data as? String ?: continue) ?: continue
                if (reminder.owner != owner) continue
                val expired =
                    when {
                        reminder.boot != generation -> MobileReminderOutcome.Rebooted
                        !exactAllowed() || intent(key, false) == null -> MobileReminderOutcome.Interrupted
                        reminder.pending(clock, elapsed, generation) -> {
                            active.add(reminder)
                            continue
                        }
                        // A broadcast may be queued. Leave ownership with the receiver until its lateness
                        // exceeds the entire review period.
                        reminder.atMillis(
                            clock,
                            elapsed,
                        ) <= clock - MOBILE_REMINDER_RETENTION -> MobileReminderOutcome.Unknown
                        else -> continue
                    }
                stale[key] = null
                ended.add(reminder.finish(expired, clock, elapsed, generation))
            }
            val history = MobileReminderHistory(all, clock, ended)
            stale.putAll(history.changes)
            if (stale.isNotEmpty()) prefs.commitOrRestore(stale)
            MobileReminderSnapshot(
                active.sortedBy {
                    it.atMillis(clock, elapsed)
                },
                history.forOwner(owner),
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
            check(permitted() && current(owner).size < MAX_REMINDERS)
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
                            owner,
                            id,
                            action.label,
                            true,
                            action.whenDue.toEpochMilli(),
                            boot,
                            profile,
                        )
                    else -> error("unsupported")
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
    ) = synchronized(prefs) {
        val entry = current(owner).singleOrNull { it.id == id } ?: return@synchronized false
        val pending = intent(entry.id, false) ?: return@synchronized false
        verify()
        if (!prefs.commitOrRestore(mapOf(entry.id to null))) return@synchronized false
        alarms.cancel(pending)
        pending.cancel()
        true
    }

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
