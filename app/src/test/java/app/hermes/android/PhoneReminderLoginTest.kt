package app.hermes.android

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant
import java.util.UUID

class PhoneReminderLoginTest {
    @get:Rule val files = TemporaryFolder()
    private val home = "a".repeat(32)
    private val identity = requireNotNull(phoneReminderIdentity(home))
    private val bot = "rose"
    private val owner = mobileReminderOwner(identity, bot)
    private val due = Instant.parse("2026-12-21T09:00:00Z").toEpochMilli()

    private fun Context.phonePrefs() = getSharedPreferences("phone_entry", Context.MODE_PRIVATE)

    private fun login(device: Context): PhoneReminderLogin {
        val login = PhoneReminderLogin(home, identity)
        login.issue(device)
        val prefs = device.phonePrefs()
        check(
            prefs
                .edit()
                .putString("active", home)
                .putString(PHONE_REMINDER_LOGIN, login.epoch)
                .commit(),
        )
        check(MobileReminderRoster(device, identity).record(listOf(bot), complete = true))
        return login
    }

    private fun alarm(login: String?) =
        MobileReminder(
            owner,
            UUID.randomUUID().toString(),
            "weekly",
            true,
            due,
            2,
            bot,
            weekdays = setOf("monday"),
            localTime = "09:00",
            zoneId = "UTC",
            phoneLogin = login,
        )

    @Test fun twoProcessDeathsKeepTheVerifiedWeeklyLoginWithoutPublishingAnAccount() {
        var device = DeliveryPersistenceTest.Device(files.newFolder())
        val login = login(device)
        val first = alarm(login.epoch)
        val key = first.id
        device
            .getSharedPreferences("alarms", 0)
            .edit()
            .putString(key, first.encode())
            .apply()
        repeat(2) { week ->
            device = device.reboot()
            val alarms = device.getSharedPreferences("alarms", 0)
            val phone = device.phonePrefs()
            val restored = requireNotNull(phone.savedPhoneEntry().login)
            val item = requireNotNull(MobileReminder.decode(key, requireNotNull(alarms.getString(key, null))))
            val current = { restored.recipient(device, phone, item) }
            val access = MobileReminderAccess(item, current, { true }, { true })
            var sent = 0
            var scheduled = 0L
            synchronized(alarms) {
                alarms.consumeDueMobileReminder(
                    item,
                    item.due,
                    123L,
                    2,
                    access::unavailable,
                    schedule = { scheduled = it },
                    cancel = { error("unexpected cancellation") },
                    submit = { access.deliver({ sent++ }, { error("unexpected retraction") }) },
                )
            }
            assertEquals(1, sent)
            assertEquals(due + (week + 1) * 604800000L, scheduled)
            assertEquals(login.epoch, item.phoneLogin)
            assertFalse(item.result(item.due, 123).toString().contains(login.epoch))
        }
    }

    @Test fun staleXmlAndSameHomeReentryCannotAuthorizeOldAlarms() {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val previous = login(device)
        val old = alarm(previous.epoch)
        previous.end(device, device.phonePrefs())
        val cold = device.reboot()
        val prefs = cold.phonePrefs()
        val stale = requireNotNull(prefs.savedPhoneEntry().login)
        assertNull(stale.recipient(cold, prefs, old))
        val next = login(cold)
        assertNull(next.recipient(cold, prefs, old))
        assertNull(next.recipient(cold, prefs, alarm(null)))
        assertTrue(next.confirmed(cold, prefs))
    }

    @Test fun invalidPhoneEntryDoesNotResumeOrModifyTheSelection() {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        login(device)
        val prefs = device.phonePrefs()
        prefs.edit().putInt("setup_local", 1).apply()
        assertNull(prefs.savedPhoneEntry().home)
        assertEquals(1, prefs.all["setup_local"])
        prefs
            .edit()
            .remove("setup_local")
            .putBoolean("active", true)
            .apply()
        assertNull(prefs.savedPhoneEntry().login)
        assertEquals(true, prefs.all["active"])
        prefs.edit().putString("active", "not-a-home").apply()
        assertNull(prefs.savedPhoneEntry().home)
        assertEquals("not-a-home", prefs.all["active"])
    }

    @Test fun aWithdrawnTokenOrBotRetractsTheNotificationAndPreventsRenewal() {
        for (withdrawToken in listOf(false, true)) {
            val device = DeliveryPersistenceTest.Device(files.newFolder())
            val login = login(device)
            val entry = alarm(login.epoch)
            var token = true
            val current = { login.recipient(device, device.phonePrefs(), entry) }
            val access = MobileReminderAccess(entry, current, { true }, { token })
            var retracted = false
            val outcome =
                access.deliver(
                    post = {
                        if (withdrawToken) token = false else check(MobileReminderRoster(device, identity).record(emptyList(), false))
                    },
                    retract = { retracted = true },
                )
            assertEquals(if (withdrawToken) MobileReminderOutcome.Interrupted else MobileReminderOutcome.Revoked, outcome)
            assertTrue(retracted)
            assertEquals(outcome, access.unavailable())
        }
    }
}
