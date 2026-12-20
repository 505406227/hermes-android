package app.hermes.android

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject

internal const val MOBILE_REMINDER_CHANNEL = "hermes_mobile_reminders"
private const val REMINDER_ACTION = "app.hermes.android.MOBILE_REMINDER"
private const val MAX_REMINDERS = 32

internal fun mobileReminderOwner(account: DashboardAccount, profile: String) =
    phoneTextDigest("${account.storage.identity}\u0000$profile")

internal class MobileReminder(
    val owner: String,
    val id: String,
    val label: String,
    val alarm: Boolean,
    val due: Long,
    val boot: Int
) {
    fun atMillis(now: Long, elapsed: Long): Long = if (alarm) due else now + (due - elapsed)
    fun pending(now: Long, elapsed: Long, generation: Int) =
        generation == boot && due > if (alarm) now else elapsed

    fun encode(): String = JSONObject().put("owner", owner).put("id", id).put("label", label)
        .put("alarm", alarm).put("due", due).put("boot", boot).toString()

    fun summary(zone: ZoneId, now: Long, elapsed: Long): String {
        val time = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss XXX").withZone(zone)
        return "${if (alarm) "提醒" else "倒计时"} · $label\n${time.format(
            Instant.ofEpochMilli(atMillis(now, elapsed))
        )}\n$id"
    }

    fun result(now: Long, elapsed: Long) = JSONObject()
        .put("id", id)
        .put("label", label)
        .put("kind", if (alarm) "alarm" else "timer")
        .put("state", "scheduled")
        .put("fire_at", Instant.ofEpochMilli(atMillis(now, elapsed)).toString())
        .put("delivery", "app_notification")

    companion object {
        fun decode(key: String, serialized: String): MobileReminder? = runCatching {
            val json = StrictJsonReader(serialized, maxDepth = 2, maxKeys = 6).read() as JSONObject
            val owner = json.nativeText("owner")
            val id = json.nativeText("id")
            val label = json.nativeText("label")
            require(
                owner.matches(Regex("[0-9a-f]{64}")) &&
                    id == key &&
                    UUID.fromString(id).toString() == id
            )
            require(label.length in 1..100 && label.none(Char::isISOControl))
            MobileReminder(
                owner,
                id,
                label,
                json.get("alarm") as Boolean,
                requireNotNull(json.nativeInteger("due")),
                json.get("boot") as Int
            )
        }.getOrNull()
    }
}

/** The device's system Clock is never enumerated, changed or cancelled. */
internal class MobileReminders(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("mobile-reminders-v1", Context.MODE_PRIVATE)
    private val alarms = app.getSystemService(AlarmManager::class.java)
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private val boot get() = Settings.Global.getInt(
        app.contentResolver,
        Settings.Global.BOOT_COUNT,
        -1
    )

    fun exactAllowed() = alarms.canScheduleExactAlarms()
    fun permitted() =
        exactAllowed() && notificationAvailable(app, MOBILE_REMINDER_CHANNEL) && boot >= 0

    fun prepareChannel() {
        notifications.createNotificationChannel(
            NotificationChannel(
                MOBILE_REMINDER_CHANNEL,
                "应用计时与提醒",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
        )
    }

    private fun intent(id: String, create: Boolean): PendingIntent? = PendingIntent.getBroadcast(
        app,
        0,
        Intent(
            app,
            MobileReminderReceiver::class.java
        ).setAction(REMINDER_ACTION).setData(Uri.fromParts("hermes-alarm", id, null)),
        PendingIntent.FLAG_IMMUTABLE or
            (if (create) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_NO_CREATE)
    )

    fun current(owner: String): List<MobileReminder> = synchronized(prefs) {
        val clock = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val generation = boot
        val active = mutableListOf<MobileReminder>()
        val stale = mutableMapOf<String, Any?>()
        for ((key, data) in prefs.all) {
            val reminder = MobileReminder.decode(key, data as? String ?: continue) ?: continue
            if (reminder.owner != owner) continue
            if (reminder.pending(clock, elapsed, generation) &&
                exactAllowed() &&
                intent(key, false) != null
            ) {
                active.add(reminder)
            } else if (reminder.boot != generation ||
                !exactAllowed() ||
                intent(key, false) == null
            ) {
                stale[key] = null
            }
        }
        if (stale.isNotEmpty()) prefs.commitOrRestore(stale)
        active.sortedBy { it.atMillis(clock, elapsed) }
    }

    fun schedule(owner: String, action: MobileAction, verify: () -> Unit): JSONObject =
        synchronized(prefs) {
            check(permitted() && current(owner).size < MAX_REMINDERS)
            prepareChannel()
            val now = System.currentTimeMillis()
            val elapsed = SystemClock.elapsedRealtime()
            val id = UUID.randomUUID().toString()
            val entry = when (action) {
                is MobileAction.Timer -> MobileReminder(
                    owner,
                    id,
                    action.label,
                    false,
                    elapsed + action.seconds * 1000L,
                    boot
                )
                is MobileAction.Alarm -> MobileReminder(
                    owner,
                    id,
                    action.label,
                    true,
                    action.whenDue.toEpochMilli(),
                    boot
                )
                else -> error("unsupported")
            }
            val pending = requireNotNull(intent(id, true))
            try {
                verify()
                check(
                    entry.pending(now, elapsed, boot) &&
                        prefs.commitOrRestore(mapOf(id to entry.encode()))
                )
                verify()
                val type = if (entry.alarm) {
                    AlarmManager.RTC_WAKEUP
                } else {
                    AlarmManager.ELAPSED_REALTIME_WAKEUP
                }
                check(alarms.canScheduleExactAlarms())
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

    fun cancel(owner: String, id: String, verify: () -> Unit) = synchronized(prefs) {
        val entry = current(owner).singleOrNull { it.id == id } ?: return@synchronized false
        val pending = intent(entry.id, false) ?: return@synchronized false
        verify()
        if (!prefs.commitOrRestore(mapOf(entry.id to null))) return@synchronized false
        alarms.cancel(pending)
        pending.cancel()
        true
    }

    fun fire(id: String) = synchronized(prefs) {
        val raw = prefs.getString(id, null) ?: return@synchronized
        val entry = MobileReminder.decode(id, raw) ?: return@synchronized
        if (entry.boot != boot ||
            entry.pending(System.currentTimeMillis(), SystemClock.elapsedRealtime(), boot)
        ) {
            return@synchronized
        }
        if (!prefs.commitOrRestore(mapOf(id to null))) return@synchronized
        intent(id, false)?.cancel()
        if (app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED ||
            !notificationAvailable(app, MOBILE_REMINDER_CHANNEL)
        ) {
            return@synchronized
        }
        val notification = Notification.Builder(app, MOBILE_REMINDER_CHANNEL)
            .setSmallIcon(R.drawable.ic_comment)
            .setContentTitle(if (entry.alarm) "定时提醒" else "倒计时结束")
            .setContentText("你确认的应用提醒已到时间")
            .setCategory(
                if (entry.alarm) Notification.CATEGORY_ALARM else Notification.CATEGORY_REMINDER
            )
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .build()
        notifications.notify("mobile:$id", 1, notification)
    }
}

class MobileReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != REMINDER_ACTION || intent.data?.scheme != "hermes-alarm") return
        val id = intent.data?.schemeSpecificPart ?: return
        val result = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                MobileReminders(context).fire(id)
            } catch (_: Exception) {
                // The app can lose permission between scheduling and delivery.
            } finally {
                result.finish()
            }
        }
    }
}
