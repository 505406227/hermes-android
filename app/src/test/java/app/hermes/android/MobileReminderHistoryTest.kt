package app.hermes.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.util.UUID

class MobileReminderHistoryTest {
    private val owner = "a".repeat(64)
    private val other = "b".repeat(64)
    private val clock = 1_800_000_000_000L
    private val timer = item("开会")
    private val grant = PhoneProfileAccess()
    private val account = Any()
    private var current: MobileReminderRecipient? =
        MobileReminderRecipient(account, owner, grant, true)
    private var allowed = true
    private var sent = 0
    private var removed = 0

    private fun item(
        label: String,
        actor: String = owner,
    ) = MobileReminder(actor, UUID.randomUUID().toString(), label, false, 30_000L, 2, "rose", clock)

    private fun send(onPost: () -> Unit = {}) =
        deliverMobileReminder(
            timer,
            current = { current },
            notificationsAllowed = { allowed },
            post = {
                sent++
                onPost()
            },
            retract = { removed++ },
        )

    @Test fun notificationRequiresTheExactLoginOwnerGrantAndNotificationPermission() {
        assertEquals(MobileReminderOutcome.Submitted, send())
        current = MobileReminderRecipient(Any(), other, PhoneProfileAccess(), true)
        assertEquals(MobileReminderOutcome.Inactive, send())
        current = null
        assertEquals(MobileReminderOutcome.Inactive, send())
        current = MobileReminderRecipient(account, owner, grant, true)
        allowed = false
        assertEquals(MobileReminderOutcome.Blocked, send())
        allowed = true
        grant.revoke()
        assertEquals(MobileReminderOutcome.Revoked, send())
        assertEquals(1, sent)
        assertEquals(0, removed)
    }

    @Test fun accountSwitchOrRapidRegrantDuringSubmissionRetractsTheNotice() {
        assertEquals(
            MobileReminderOutcome.Inactive,
            send {
                current =
                    MobileReminderRecipient(Any(), owner, grant, true)
            },
        )
        current = MobileReminderRecipient(account, owner, grant, true)
        assertEquals(
            MobileReminderOutcome.Revoked,
            send {
                grant.revoke()
                current = MobileReminderRecipient(account, owner, PhoneProfileAccess(), true)
            },
        )
        assertEquals(MobileReminderOutcome.Blocked, send { allowed = false })
        allowed = true
        assertEquals(MobileReminderOutcome.Unknown, send { error("unknown delivery") })
        assertEquals(4, removed)
    }

    @Test fun offlineProcessCannotReviveARemovedBotOrRestoreItOnAPartialDirectory() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val identity = "test-account"
        val rose = mobileReminderOwner(identity, "rose")
        val lily = mobileReminderOwner(identity, "lily")
        val reminder = item("开会", rose)
        val roster = MobileReminderRoster(prefs, identity)

        fun coldStart(onPost: () -> Unit = {}): MobileReminderOutcome {
            val reopened = MobileReminderRoster(prefs, identity)
            val freshGrants = PhoneProfileGrants()
            return deliverMobileReminder(
                reminder,
                current = {
                    MobileReminderRecipient(
                        account,
                        rose,
                        freshGrants.capture("rose"),
                        reopened.permits(rose),
                    )
                },
                notificationsAllowed = { true },
                post = {
                    sent++
                    onPost()
                },
                retract = { removed++ },
            )
        }

        assertEquals(MobileReminderOutcome.Unverified, coldStart())
        roster.record(listOf("rose", "lily"), complete = true)
        assertEquals(MobileReminderOutcome.Submitted, coldStart())
        assertFalse(prefs.all.toString().contains("rose"))
        assertFalse(prefs.all.toString().contains("test-account"))
        assertEquals(false, roster.permits(mobileReminderOwner("another-account", "rose")))
        roster.record(listOf("lily"), complete = false)
        assertEquals(MobileReminderOutcome.Revoked, coldStart())
        assertEquals(true, MobileReminderRoster(prefs, identity).permits(lily))
        roster.record(listOf("rose", "lily"), complete = false)
        assertEquals(MobileReminderOutcome.Revoked, coldStart())
        roster.record(listOf("rose", "lily"), complete = true)
        assertEquals(MobileReminderOutcome.Submitted, coldStart())
        assertEquals(
            MobileReminderOutcome.Revoked,
            coldStart {
                roster.record(emptyList(), complete = true)
            },
        )
        assertEquals(false, MobileReminderRoster(prefs, identity).permits(lily))
        assertEquals(MobileReminderOutcome.Revoked, coldStart())
        assertEquals(3, sent)
        assertEquals(1, removed)
    }

    @Test fun storageFailureNeverRestoresThePreviousPermissionInMemory() {
        var writable = true
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs { writable }
        val roster = MobileReminderRoster(prefs, "test")
        val owner = mobileReminderOwner("test", "rose")
        roster.record(listOf("rose"), complete = true)
        writable = false
        roster.record(emptyList(), complete = false)
        assertNull(MobileReminderRoster(prefs, "test").permits(owner))
        assertEquals(
            MobileReminderOutcome.Unverified,
            send {
                current = MobileReminderRecipient(account, timer.owner, grant, null)
            },
        )
        assertEquals(1, removed)
    }

    @Test fun recentRowsRetainDistinctLabelsAndOutcomesOnlyForTheirOwner() {
        val first = timer.finish(MobileReminderOutcome.Submitted, clock, 30_000, 2)
        val second = item("读书").finish(MobileReminderOutcome.Blocked, clock + 1000, 30_000, 2)
        val failed = item("检查").finish(MobileReminderOutcome.Inactive, clock + 2000, 30_000, 2)
        val old =
            item("已过期").finish(
                MobileReminderOutcome.Unknown,
                clock - MOBILE_REMINDER_RETENTION,
                30_000,
                2,
            )
        val foreign = item("另一个账号", other).finish(MobileReminderOutcome.Submitted, clock, 30_000, 2)
        val raw = listOf(first, second, failed, old, foreign).associate { it.key to it.encode() }
        val history = MobileReminderHistory(raw, clock + 2_000)
        val mine = history.forOwner(owner)
        assertEquals(listOf("检查", "读书", "开会"), mine.map { it.item.label })
        assertEquals(listOf(failed.outcome, second.outcome, first.outcome), mine.map { it.outcome })
        assertEquals(1, history.forOwner(other).size)
        assertEquals(setOf(old.key), history.changes.keys)
        assertTrue(mine.first().summary(ZoneId.of("Asia/Shanghai")).contains("未通知"))
        assertTrue(first.summary(ZoneId.of("Asia/Shanghai")).contains("Asia/Shanghai"))
        assertFalse(first.recent(clock + MOBILE_REMINDER_RETENTION))
        assertFalse(first.recent(clock - 1))
        assertNull(MobileReminderRecord.decode(first.key, second.encode()))
        val tampered = JSONObject(second.encode()).put("outcome", "delivered")
        assertNull(MobileReminderRecord.decode(second.key, tampered.toString()))
        assertFalse(timer.result(clock, 30_000).has("profile"))
        assertFalse(timer.result(clock, 30_000).has("owner"))
    }

    @Test fun rebootKeepsOriginalProjectedTimeAndEachBotHasItsOwnBound() {
        val rows =
            List(40) { index ->
                item("提醒 $index").finish(MobileReminderOutcome.Rebooted, clock + index, 50_000_000, 4)
            }
        val otherRow = item("其他", other).finish(MobileReminderOutcome.Interrupted, clock, 0, 3)
        val archive =
            MobileReminderHistory(emptyMap<String, String>(), clock + 50L, rows + otherRow)
        assertEquals(32, archive.forOwner(owner).size)
        assertEquals(1, archive.forOwner(other).size)
        assertTrue(archive.forOwner(owner).all { it.dueAt == clock })
        assertEquals(
            "提醒 39",
            archive
                .forOwner(owner)
                .first()
                .item.label,
        )
        assertEquals(
            "提醒 8",
            archive
                .forOwner(owner)
                .last()
                .item.label,
        )
        assertEquals(8, archive.changes.values.count { it == null })
    }
}
