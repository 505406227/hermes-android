package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant
import java.util.UUID

class ColdReminderRosterTest {
    @get:Rule val files = TemporaryFolder()
    private val home = "b".repeat(32)
    private val login = NativeAccountIdentity(home, "device")
    private val local = AccountStorageScope.forAccount(phoneOrigin, login).identity
    private val remote = AccountStorageScope.forAccount("https://example.invalid/".toHttpUrl(), login).identity
    private val due = Instant.parse("2027-01-04T09:00:00Z").toEpochMilli()

    private fun plan(
        account: String = local,
        weekly: Boolean = false,
        timer: Boolean = false,
    ) = MobileReminder(
        owner = mobileReminderOwner(account, "rose"),
        id = UUID.randomUUID().toString(),
        label = "test",
        alarm = !timer,
        due = if (timer) 90_000L else due,
        boot = 1,
        profile = "rose",
        planned = if (timer) due else null,
        weekdays = if (weekly) setOf("monday") else emptySet(),
        localTime = if (weekly) "09:00" else null,
        zoneId = if (weekly) "UTC" else null,
    )

    private fun Context.rows() = getSharedPreferences("mobile-reminders-v1", Context.MODE_PRIVATE)

    private fun cold(vararg plans: MobileReminder): DeliveryPersistenceTest.Device {
        val device = DeliveryPersistenceTest.Device(files.root)
        device
            .getSharedPreferences("phone_entry", 0)
            .edit()
            .putString("active", home)
            .apply()
        val edit = device.rows().edit()
        for (entry in plans) edit.putString(entry.id, entry.encode())
        edit.apply()
        return device.reboot()
    }

    private fun restore(
        context: Context,
        now: Long = due - 60_000L,
        resumed: String? = null,
        unavailable: MobileReminderOutcome? = MobileReminderOutcome.Inactive,
    ): Map<String, Long> {
        val scheduled = mutableMapOf<String, Long>()
        rescheduleMobileRemindersAfterBoot(
            prefs = context.rows(),
            currentWallMs = now,
            currentElapsedMs = 5_000L,
            currentBootCount = 2,
            canScheduleExactAlarms = true,
            scheduler = { id, _, at -> check(scheduled.put(id, at) == null) },
            accountLoaded = resumed != null,
            resumedIdentity = resumed,
            cancelled = context.reminderCancellationCheck(),
            renewalCheck = { { unavailable } },
        )
        return scheduled
    }

    @Test fun activeHomeFindsTheCancellationListWithoutGrantingDelivery() {
        val alarm = plan()
        val timer = plan(timer = true)
        val week = plan(weekly = true)
        val paused = plan(weekly = true).held(due - 90_000L, WeeklyReminderHold.Paused)
        val other = plan(remote)
        val device = cold(alarm, timer, week, paused, other)
        assertEquals(mapOf(alarm.id to due, week.id to due, timer.id to 65_000L), restore(device))
        assertNull(MobileReminderRoster(device, local).permits(week.owner, week.id))
        assertTrue(device.rows().contains(paused.id))
        assertTrue(device.rows().contains(other.id))
        assertTrue(device.getSharedPreferences("mo_dashboard_local_spaces", 0).all.isEmpty())
    }

    @Test fun missedWeekWaitsForItsOwnAccountAndNeverRepostsTheMissedOccurrence() {
        val week = plan(weekly = true)
        val device = cold(week)
        val now = due + 1_000L
        assertTrue(restore(device, now).isEmpty())
        val next = device.reboot()
        val saved = requireNotNull(next.rows().getString(week.id, null))
        assertEquals(WeeklyReminderHold.AwaitingAccount, MobileReminder.decode(week.id, saved)?.hold)
        assertTrue(restore(next, now, remote, null).isEmpty())
        assertTrue(restore(next, now, local, MobileReminderOutcome.Inactive).isEmpty())
        val nextWeek = Instant.parse("2027-01-11T09:00:00Z").toEpochMilli()
        assertEquals(mapOf(week.id to nextWeek), restore(next, now, local, null))
        assertTrue(restore(next, now, local, null).isEmpty())
    }

    @Test fun invalidSwitchedAndUnverifiedOwnersCannotBeRescheduled() {
        val week = plan(weekly = true)
        val device = cold(week)
        val phone = device.getSharedPreferences("phone_entry", 0)
        for (id in listOf(null, "", " $home", home.uppercase(), home.drop(1), "a".repeat(32))) {
            phone.edit().putString("active", id).apply()
            assertNull(device.reminderCancellationCheck()(week))
            assertTrue(restore(device).isEmpty())
        }
        phone.edit().putString("active", home).apply()
        device
            .accountPreferences("mobile_reminder_roster", local)
            .edit()
            .putBoolean("cancellation_not_saved", true)
            .apply()
        assertTrue(restore(device.reboot()).isEmpty())
    }

    @Test fun failedRemovalStillHonorsTheOriginalCancellationAfterReboot() {
        val alarm = plan()
        val device = cold(alarm)
        val roster = MobileReminderRoster(device, local)
        val rows = device.rows()
        device.failures = 2
        assertThrows(IllegalStateException::class.java) {
            roster.retire(MobileProfileExit(phoneOrigin.toString(), local) { true }, rows) {}
        }
        val next = device.reboot()
        assertTrue(next.rows().contains(alarm.id))
        assertEquals(true, next.reminderCancellationCheck()(alarm))
        assertTrue(restore(next).isEmpty())
        assertFalse(next.rows().contains(alarm.id))
    }

    @Test fun unreadableIndexesDoNotHideEachOtherOrLoseAnotherValidAccount() {
        val phone = plan()
        val server = plan(remote)
        val device = cold(phone, server)
        val spaces = "mo_dashboard_local_spaces"
        device
            .getSharedPreferences(spaces, 0)
            .edit()
            .putString("account-bad", "")
            .putString(remote, "")
            .apply()

        fun without(index: String) =
            object : ContextWrapper(null) {
                override fun getApplicationContext(): Context = this

                override fun getFilesDir() = device.filesDir

                override fun getSharedPreferences(
                    name: String,
                    mode: Int,
                ): SharedPreferences {
                    check(name != index)
                    return device.getSharedPreferences(name, mode)
                }
            }
        assertEquals(false, without(spaces).reminderCancellationCheck()(phone))
        assertEquals(false, without("phone_entry").reminderCancellationCheck()(server))
        assertEquals(mapOf(phone.id to due, server.id to due), restore(device))
    }
}
