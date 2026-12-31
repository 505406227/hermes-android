package app.hermes.android

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID
import java.util.concurrent.CancellationException

class MobileReminderRetirementTest {
    @get:Rule val files = TemporaryFolder()
    private val account = "home"
    private val site = "https://example.invalid"
    private val now = 1_800_000_000_000L
    private val names = listOf("rose", "lily")
    private val storage = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
    private val roster = MobileReminderRoster(storage, account)
    private val removed = MobileProfileExit(site, account) { it == "rose" }

    private fun plan(
        profile: String = "rose",
        owner: String = account,
        timer: Boolean = false,
        weekly: Boolean = false,
    ) = MobileReminder(
        owner = mobileReminderOwner(owner, profile),
        id = UUID.randomUUID().toString(),
        label = "散步",
        alarm = !timer,
        due = if (timer) 600_000L else now,
        boot = 1,
        planned = if (timer) now else null,
        profile = profile,
        weekdays = if (weekly) setOf("mon") else emptySet(),
        localTime = if (weekly) "19:00" else null,
    )

    @Test fun removingABotCancelsOnlyItsPendingPlansAndDoesNotRemoveHistory() {
        val scheduled = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val own = listOf(plan(), plan(timer = true), plan(weekly = true))
        val kept = listOf(plan("lily"), plan(owner = "away"))
        val history = "recent:" + own.first().id
        val edit = scheduled.edit().putString(history, "past")
        for (entry in own + kept) edit.putString(entry.id, entry.encode())
        edit.apply()
        val cancelled = mutableListOf<String>()
        repeat(2) {
            roster.retire(removed, scheduled) { id ->
                assertTrue(Thread.holdsLock(scheduled))
                assertFalse(scheduled.contains(id))
                cancelled.add(id)
            }
        }
        assertEquals(own.map { it.id }.sorted(), cancelled.sorted())
        assertEquals(kept.map { it.id }.toSet() + history, scheduled.all.keys)
        roster.retire(MobileProfileExit(site, account) { true }, scheduled) { cancelled.add(it) }
        assertEquals(setOf(kept.last().id, history), scheduled.all.keys)
        assertEquals("past", scheduled.getString(history, null))
    }

    @Test fun failedCancellationDoesNotReturnWithANewLoginOrAffectANewAlarm() {
        val old = plan(weekly = true)
        val scheduled = ChatReadingPositionStoreTest.InMemoryReadingPrefs { false }
        scheduled.edit().putString(old.id, old.encode()).apply()
        val cancelled = mutableListOf<String>()
        assertTrue(roster.record(names, true))
        val failure =
            assertThrows(IllegalStateException::class.java) {
                roster.retire(removed, scheduled) { cancelled.add(it) }
            }
        assertFalse(failure is ReminderCancellationNotSaved)
        assertEquals(listOf(old.id), cancelled)
        val reopened = MobileReminderRoster(storage, account)
        val fresh = plan(weekly = true)
        assertTrue(reopened.record(names, true))
        assertEquals(false, reopened.permits(old.owner, old.id))
        assertEquals(true, reopened.permits(fresh.owner, fresh.id))
        val restarted = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        restarted
            .edit()
            .putString(old.id, old.encode())
            .putString(fresh.id, fresh.encode())
            .apply()
        reopened.retire(MobileProfileExit(site, account) { false }, restarted) { cancelled.add(it) }
        assertEquals(listOf(old.id, old.id), cancelled)
        assertEquals(setOf(fresh.id), restarted.all.keys)
        assertEquals(setOf("confirmed_v1"), storage.all.keys)
    }

    @Test fun failedDeletionAndFailedFallbackWarnWithoutCancellingOtherOwners() {
        val old = plan(weekly = true)
        val other = plan("lily")
        var writable = true
        val roster = MobileReminderRoster(ChatReadingPositionStoreTest.InMemoryReadingPrefs { writable }, account)
        assertTrue(roster.record(names, true))
        val scheduled = ChatReadingPositionStoreTest.InMemoryReadingPrefs { false }
        scheduled
            .edit()
            .putString(old.id, old.encode())
            .putString(other.id, other.encode())
            .apply()
        val cancelled = mutableListOf<String>()
        writable = false
        assertThrows(ReminderCancellationNotSaved::class.java) {
            roster.retire(removed, scheduled) { cancelled.add(it) }
        }
        assertEquals(listOf(old.id), cancelled)
        assertEquals(false, roster.permits(old.owner, old.id))
        assertTrue(roster.needsCancellationReview())
        assertEquals(true, roster.permits(other.owner, other.id))
        assertFalse(scheduled.contains(old.id))
        assertEquals(other.encode(), scheduled.getString(other.id, null))
    }

    @Test fun unreadableCancellationListCannotAuthorizeDeliveryOrBlockAnExplicitExit() {
        val old = plan()
        val other = plan("lily")
        val scheduled = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        scheduled
            .edit()
            .putString(old.id, old.encode())
            .putString(other.id, other.encode())
            .apply()
        assertTrue(roster.record(names, true))
        storage.edit().putString("unconfirmed_cancellations", "broken").apply()
        assertNull(roster.permits(old.owner, old.id))
        assertEquals(true, roster.permits(other.owner))
        val unreadable =
            object : SharedPreferences by storage {
                override fun getStringSet(
                    key: String?,
                    defValues: MutableSet<String>?,
                ): MutableSet<String>? {
                    if (key == "unconfirmed_cancellations") throw ClassCastException()
                    return storage.getStringSet(key, defValues)
                }
            }
        val reopened = MobileReminderRoster(unreadable, account)
        assertNull(reopened.permits(old.owner, old.id))
        val cancelled = mutableListOf<String>()
        reopened.retire(removed, scheduled) { cancelled.add(it) }
        assertEquals(listOf(old.id), cancelled)
        assertEquals(setOf(other.id), scheduled.all.keys)
        assertTrue(roster.record(listOf("lily"), true))
        assertEquals(false, reopened.permits(old.owner, old.id))
    }

    @Test fun aReviewMarkerAloneNeverMeansThereWereNoCancellations() {
        val device = DeliveryPersistenceTest.Device(files.root)
        val prefs = device.accountPreferences("mobile_reminder_roster", account)
        prefs.edit().putBoolean("cancellation_not_saved", true).apply()
        val restored = MobileReminderRoster(device.reboot(), account)
        assertNull(restored.cancelledIds())
        assertTrue(restored.needsCancellationReview())
    }

    @Test fun aFailedIndexMarkerKeepsTheDenialAndFlagsTheUnconfirmedMigration() {
        val device = DeliveryPersistenceTest.Device(files.root)
        val old = plan()
        val prefs = device.accountPreferences("mobile_reminder_roster", account)
        prefs.edit().putStringSet("unconfirmed_cancellations", setOf(old.id)).apply()
        val saved = MobileReminderRoster(device, account)
        device.failures = 2
        assertEquals(setOf(old.id), saved.cancelledIds())
        assertTrue(saved.needsCancellationReview())
        val reopened = MobileReminderRoster(device.reboot(), account)
        assertTrue(reopened.needsCancellationReview())
        assertEquals(setOf(old.id), reopened.cancelledIds())
    }

    @Test fun aDurableRemovalStillFinishesWhenTheObsoleteDenialNeedsReview() {
        val old = plan()
        val failed = ChatReadingPositionStoreTest.InMemoryReadingPrefs { false }
        failed.edit().putStringSet("unconfirmed_cancellations", mutableSetOf(old.id)).apply()
        val scheduled = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        scheduled.edit().putString(old.id, old.encode()).apply()
        val cancelled = mutableListOf<String>()
        val saved = MobileReminderRoster(failed, account)
        saved.retire(removed, scheduled) { cancelled.add(it) }
        assertEquals(listOf(old.id), cancelled)
        assertFalse(scheduled.contains(old.id))
        assertTrue(saved.needsCancellationReview())
        assertNull(saved.cancelledIds())
    }

    @Test fun cancelledFutureAlarmsDoNotReturnAfterBootOrOnListBeforeLogin() {
        val old = listOf(plan(), plan(weekly = true), plan(timer = true))
        val fresh = plan()
        val other = plan(owner = "other")
        val everyone = old + fresh + other
        val denied = old.mapTo(mutableSetOf()) { it.id }
        storage.edit().putStringSet("unconfirmed_cancellations", denied).apply()

        fun reopen() =
            ChatReadingPositionStoreTest.InMemoryReadingPrefs().apply {
                everyone.forEach { edit().putString(it.id, it.encode()).apply() }
            }

        for (active in listOf(null, account, "other")) {
            var loads = 0
            val cancelled =
                reminderCancellationCheck(active, { listOf("other", account) }) {
                    loads++
                    if (it == account) roster.cancelledIds() else setOf(fresh.id)
                }
            val alarms = mutableSetOf<String>()
            val removedIds = mutableSetOf<String>()
            val boot = reopen()
            rescheduleMobileRemindersAfterBoot(
                boot,
                now - 60_000,
                1000,
                2,
                true,
                scheduler = { id, _, _ -> alarms.add(id) },
                cancelExisting = { removedIds.add(it) },
                accountLoaded = false,
                cancelled = cancelled,
            )
            assertEquals(denied, removedIds)
            assertEquals(setOf(fresh.id, other.id), alarms)
            assertEquals(alarms, boot.all.keys)
            assertEquals(2, loads)
            removedIds.clear()
            val original = reopen()
            val snapshot =
                original.readMobileReminderSnapshot(
                    fresh.owner,
                    now - 60_000,
                    1000,
                    1,
                    cancelExpired = { removedIds.add(it) },
                    cancelled = cancelled,
                ) { true }
            assertEquals(listOf(fresh.id), snapshot.active.map { it.id })
            assertEquals(denied, removedIds)
            assertEquals(setOf(fresh.id, other.id), original.all.keys)
        }
    }

    @Test fun cleanupKeepsCancellationRecordsForRowsThatCouldNotBeRead() {
        val current = plan()
        val unreadable = plan()
        val denied = mutableSetOf(current.id, unreadable.id)
        storage.edit().putStringSet("unconfirmed_cancellations", denied).apply()
        val scheduled = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        scheduled
            .edit()
            .putString(current.id, current.encode())
            .putString(unreadable.id, "incomplete")
            .apply()
        roster.retire(removed, scheduled) {}
        assertEquals(setOf(unreadable.id), roster.cancelledIds())
        assertEquals(setOf(unreadable.id), scheduled.all.keys)
    }

    @Test fun aSecondFailedDeletionCannotReplaceAnUnreadableCancellationList() {
        val old = plan("lily")
        val current = plan()
        val scheduled = ChatReadingPositionStoreTest.InMemoryReadingPrefs { false }
        scheduled
            .edit()
            .putString(old.id, old.encode())
            .putString(current.id, current.encode())
            .apply()
        assertTrue(roster.record(names, true))
        storage.edit().putString("unconfirmed_cancellations", "damaged").apply()
        val cancelled = mutableListOf<String>()
        assertThrows(ReminderCancellationNotSaved::class.java) {
            roster.retire(removed, scheduled) { cancelled.add(it) }
        }
        assertEquals(listOf(current.id), cancelled)
        assertEquals("damaged", storage.getString("unconfirmed_cancellations", null))
        assertNull(roster.permits(old.owner, old.id))
        assertNull(roster.permits(current.owner, current.id))
    }

    @Test fun missingCancellationEvidenceNeverMeansAnActiveAlarmOrADeletedOne() {
        val old = plan()
        val other = plan(owner = "other")
        val scheduled = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        scheduled
            .edit()
            .putString(old.id, old.encode())
            .putString(other.id, other.encode())
            .apply()
        storage.edit().putStringSet("unconfirmed_cancellations", mutableSetOf("broken")).apply()

        fun lookup() =
            reminderCancellationCheck(null, { listOf(account, "other") }) {
                if (it == account) roster.cancelledIds() else emptySet()
            }

        val alarms = mutableListOf<String>()

        fun restore() =
            rescheduleMobileRemindersAfterBoot(
                scheduled,
                now - 60_000,
                1000,
                2,
                true,
                scheduler = { id, _, _ -> alarms.add(id) },
                cancelExisting = { throw AssertionError(it) },
                cancelled = lookup(),
            )

        restore()
        assertEquals(listOf(other.id), alarms)
        val snapshot = scheduled.readMobileReminderSnapshot(old.owner, now - 60_000, 1000, 2, cancelled = lookup()) { false }
        assertTrue(snapshot.active.isEmpty())
        assertEquals(listOf(old.id), snapshot.unverified.map { it.id })
        assertEquals(listOf(old.id), snapshot.cancellable.map { it.id })
        assertThrows(PreWriteRefusalException::class.java) { snapshot.verifiedReminders() }
        assertThrows(PreWriteRefusalException::class.java) { snapshot.requireCapacity() }
        assertEquals(old.encode(), scheduled.getString(old.id, null))
        storage.edit().putStringSet("unconfirmed_cancellations", emptySet()).apply()
        alarms.clear()
        restore()
        assertEquals(setOf(old.id, other.id), alarms.toSet())
    }

    @Test fun oneUnreadableStoreDoesNotPreventAnotherAccountFromRestoringReminders() {
        val accessible = plan(owner = "other")
        val unrelated = plan()
        for (indexFailed in listOf(true, false)) {
            val check =
                reminderCancellationCheck(
                    active = "other",
                    registered = { if (indexFailed) error("storage index unavailable") else listOf(account) },
                    load = { if (it == account) error("cannot open preferences") else emptySet() },
                )
            assertNull(check(unrelated))
            assertEquals(false, check(accessible))
            assertNull(check(unrelated))
        }
        val cancelled = reminderCancellationCheck(null, { throw java.util.concurrent.CancellationException() }) { emptySet() }
        assertThrows(java.util.concurrent.CancellationException::class.java) { cancelled(unrelated) }
    }

    @Test fun legacyEmptyAndNonEmptyListsSurviveUpgradeButLossAfterInitializationIsUnknown() {
        val device = DeliveryPersistenceTest.Device(files.root)
        val old = plan()
        val data = device.accountPreferences("mobile_reminder_roster", account)
        data.edit().putStringSet("confirmed_v1", setOf(old.owner)).apply()
        val existing = MobileReminderRoster(device, account)
        assertEquals(emptySet<String>(), existing.cancelledIds())
        assertEquals(emptySet<String>(), MobileReminderRoster(device, "other").cancelledIds())
        data.edit().putStringSet("unconfirmed_cancellations", setOf(old.id)).apply()
        assertEquals(setOf(old.id), existing.cancelledIds())
        val restart = device.reboot()
        assertEquals(setOf(old.id), MobileReminderRoster(restart, account).cancelledIds())
        restart
            .accountPreferences("mobile_reminder_roster", account)
            .edit()
            .clear()
            .apply()
        val missing = MobileReminderRoster(restart.reboot(), account)
        assertNull(missing.cancelledIds())
        assertTrue(missing.needsCancellationReview())
        assertTrue(missing.record(names, true))
        assertNull(missing.permits(old.owner, old.id))
        assertEquals(emptySet<String>(), MobileReminderRoster(restart, "other").cancelledIds())
    }

    @Test fun staleRosterAfterTwoFailedWritesCannotReactivateTheNewlyCancelledId() {
        val device = DeliveryPersistenceTest.Device(files.root)
        val stale = plan("lily")
        val old = plan(weekly = true)
        val scheduled = device.getSharedPreferences("scheduled", 0)
        scheduled.edit().putString(old.id, old.encode()).apply()
        val data = device.accountPreferences("mobile_reminder_roster", account)
        data.edit().putStringSet("unconfirmed_cancellations", setOf(stale.id)).apply()
        val existing = MobileReminderRoster(device, account)
        assertTrue(existing.record(names, true))
        device.failures = 10
        assertThrows(ReminderCancellationNotSaved::class.java) { existing.retire(removed, scheduled) {} }
        assertTrue(MobileReminderRoster(device, account).needsCancellationReview())
        assertFalse(MobileReminderRoster(device, "other").needsCancellationReview())
        assertEquals(false, existing.permits(old.owner, old.id))
        val cold = device.reboot()
        val recovered = MobileReminderRoster(cold, account)
        assertTrue(cold.getSharedPreferences("scheduled", 0).contains(old.id))
        assertNull(recovered.cancelledIds())
        assertTrue(recovered.needsCancellationReview())
        assertNull(recovered.permits(old.owner, old.id))
        val untouched = mutableListOf<String>()
        rescheduleMobileRemindersAfterBoot(
            cold.getSharedPreferences("scheduled", 0),
            now - 60_000,
            1000,
            2,
            true,
            scheduler = { id, _, _ -> untouched.add(id) },
            cancelled = reminderCancellationCheck(account, { emptyList() }) { recovered.cancelledIds() },
        )
        assertTrue(untouched.isEmpty())
    }

    @Test fun retryFlushesBothStoresEvenWhenTheWarningCouldNotBeWritten() {
        val device = DeliveryPersistenceTest.Device(files.root)
        val scheduled = device.getSharedPreferences("scheduled", 0)
        val own = plan(weekly = true)
        val other = plan(owner = "away")
        scheduled
            .edit()
            .putString(own.id, own.encode())
            .putString(other.id, other.encode())
            .apply()
        val prefs = device.accountPreferences("mobile_reminder_roster", account)
        var writable = false
        val unavailable =
            object : SharedPreferences by prefs {
                override fun edit(): SharedPreferences.Editor {
                    check(writable)
                    return prefs.edit()
                }
            }
        val saved = MobileReminderRoster(unavailable, account)
        device.failures = 2
        assertThrows(ReminderCancellationNotSaved::class.java) { saved.retire(removed, scheduled) {} }
        assertFalse(saved.needsCancellationReview())
        assertFalse(scheduled.contains(own.id))
        assertFalse(saved.retryCancellationReview(scheduled) { error("locked") })
        device.failures = 2
        assertFalse(saved.retryCancellationReview(scheduled) {})
        assertTrue(device.reboot().getSharedPreferences("scheduled", 0).contains(own.id))
        assertFalse(saved.retryCancellationReview(scheduled) {})
        assertFalse(saved.needsCancellationReview())
        writable = true
        assertTrue(saved.retryCancellationReview(scheduled) {})
        val cold = device.reboot()
        assertEquals(setOf(other.id, "delivery-revision"), cold.getSharedPreferences("scheduled", 0).all.keys)
        assertTrue(cold.accountPreferences("mobile_reminder_roster", account).contains("delivery-revision"))
    }

    @Test fun retryWithUnreadableRosterFlushesTheRemovalEvenWhenNoIdRemainsInMemory() {
        val device = DeliveryPersistenceTest.Device(files.root)
        val old = plan()
        val scheduled = device.getSharedPreferences("scheduled", 0)
        scheduled.edit().putString(old.id, old.encode()).apply()
        device
            .accountPreferences("mobile_reminder_roster", account)
            .edit()
            .putString("unconfirmed_cancellations", "bad")
            .apply()
        val saved = MobileReminderRoster(device, account)
        device.failures = 10
        assertThrows(ReminderCancellationNotSaved::class.java) { saved.retire(removed, scheduled) {} }
        assertFalse(scheduled.contains(old.id))
        assertTrue(device.reboot().getSharedPreferences("scheduled", 0).contains(old.id))
        device.failures = 0
        saved.retire(removed, scheduled) { error("already removed") }
        val cold = device.reboot().getSharedPreferences("scheduled", 0)
        assertFalse(cold.contains(old.id))
        assertTrue(cold.contains("delivery-revision"))
    }

    @Test fun cleanupOfOneBrokenAlarmCannotPreventRestoringAnotherOrReadingTheList() {
        val old = plan()
        val other = plan(owner = "other")
        val scheduled = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        scheduled
            .edit()
            .putString(old.id, old.encode())
            .putString(other.id, other.encode())
            .apply()
        val restored = mutableListOf<String>()
        rescheduleMobileRemindersAfterBoot(
            scheduled,
            now - 60_000,
            1000,
            2,
            true,
            scheduler = { id, _, _ -> restored.add(id) },
            cancelExisting = { throw SecurityException() },
            cancelled = { it.id == old.id },
        )
        assertEquals(listOf(other.id), restored)
        assertFalse(scheduled.contains(old.id))
        val fresh = plan()
        scheduled
            .edit()
            .putString(old.id, old.encode())
            .putString(fresh.id, fresh.encode())
            .apply()
        val current =
            scheduled.readMobileReminderSnapshot(
                old.owner,
                now - 60_000,
                1000,
                1,
                cancelExpired = { throw SecurityException() },
                cancelled = { it.id == old.id },
            ) { true }
        assertEquals(listOf(fresh.id), current.active.map { it.id })
        assertFalse(scheduled.contains(old.id))
    }

    @Test fun rosterReadAndTokenCleanupPropagateCancellationAndFatalErrors() {
        for (failure in listOf(CancellationException(), AssertionError())) {
            val broken =
                object : SharedPreferences by storage {
                    override fun contains(key: String?): Boolean = throw failure
                }
            assertThrows(failure.javaClass) { MobileReminderRoster(broken, account).cancelledIds() }
            val old = plan()
            val scheduled = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            scheduled.edit().putString(old.id, old.encode()).apply()
            assertThrows(failure.javaClass) { roster.retire(removed, scheduled) { throw failure } }
        }
    }

    @Test fun losingOnlyTheMarkerAfterMigrationDoesNotResetCancellations() {
        val device = DeliveryPersistenceTest.Device(files.root)
        val old = plan()
        val data = device.accountPreferences("mobile_reminder_roster", account)
        data.edit().putStringSet("unconfirmed_cancellations", setOf(old.id)).apply()
        val existing = MobileReminderRoster(device, account)
        assertEquals(setOf(old.id), existing.cancelledIds())
        val evidence = DeliveryEvidence(device, account, "reminder-owners")
        assertTrue(evidence.revoke("unconfirmed_cancellations"))
        val restarted = MobileReminderRoster(device.reboot(), account)
        assertNull(restarted.cancelledIds())
        assertTrue(restarted.needsCancellationReview())
    }

    @Test fun durableFallbackAndKnownEmptyCleanupRemainDistinguishableAfterRestart() {
        val device = DeliveryPersistenceTest.Device(files.root)
        val old = plan()
        val scheduled = device.getSharedPreferences("scheduled", 0)
        scheduled.edit().putString(old.id, old.encode()).apply()
        val existing = MobileReminderRoster(device, account)
        assertTrue(existing.record(names, true))
        device.failures = 2
        val failure = assertThrows(IllegalStateException::class.java) { existing.retire(removed, scheduled) {} }
        assertFalse(failure is ReminderCancellationNotSaved)
        val cold = device.reboot()
        val reopened = MobileReminderRoster(cold, account)
        assertEquals(setOf(old.id), reopened.cancelledIds())
        assertFalse(reopened.needsCancellationReview())
        reopened.retire(removed, cold.getSharedPreferences("scheduled", 0)) {}
        val after = MobileReminderRoster(cold.reboot(), account)
        assertEquals(emptySet<String>(), after.cancelledIds())
        assertFalse(after.needsCancellationReview())
    }

    @Test fun aFailedRollbackReportsAfterAnUnrelatedAccountIsRestored() {
        val old = plan()
        val other = plan(owner = "other")
        val scheduled = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        scheduled
            .edit()
            .putString(old.id, old.encode())
            .putString(other.id, other.encode())
            .apply()
        val restored = mutableListOf<String>()
        val failure = IllegalStateException("alarm service unavailable")
        val thrown =
            assertThrows(IllegalStateException::class.java) {
                rescheduleMobileRemindersAfterBoot(
                    scheduled,
                    now - 60_000,
                    1000,
                    2,
                    true,
                    scheduler = { id, _, _ -> if (id == old.id) throw SecurityException() else restored.add(id) },
                    cancelExisting = { throw failure },
                )
            }
        assertEquals(failure, thrown)
        assertEquals(listOf(other.id), restored)
        assertFalse(scheduled.contains(old.id))
        assertTrue(scheduled.contains(other.id))
    }

    @Test fun onlyExplicitLastRemovalCanRebuildAKnownEmptyCancellationList() {
        for (hasMalformedRow in listOf(false, true)) {
            val device = DeliveryPersistenceTest.Device(files.newFolder())
            val first = plan()
            val second = plan("lily")
            val foreign = plan(owner = "other")
            val old = listOf(first, second, foreign)
            val installed = device.getSharedPreferences("scheduled", 0)
            for (item in old) installed.edit().putString(item.id, item.encode()).apply()
            if (hasMalformedRow) installed.edit().putString(UUID.randomUUID().toString(), "broken").apply()
            val data = device.accountPreferences("mobile_reminder_roster", account)
            data.edit().putStringSet("unconfirmed_cancellations", setOf(first.id)).apply()
            assertEquals(setOf(first.id), MobileReminderRoster(device, account).cancelledIds())
            data.edit().clear().apply()
            val cold = device.reboot()
            val saved = MobileReminderRoster(cold, account)
            val scheduled = cold.getSharedPreferences("scheduled", 0)
            assertTrue(saved.record(names, true))
            assertTrue(saved.needsCancellationReview())

            fun snapshot(owner: String) = scheduled.readMobileReminderSnapshot(owner, now - 60_000, 1000, 1, cancelled = { null }) { true }

            fun cancel(item: MobileReminder) = scheduled.cancelMobileReminder(item.owner, item.id, ::snapshot, {}, saved) {}

            cold.failures = 1
            assertFalse(cancel(first))
            assertNull(saved.cancelledIds())
            cold.failures = 0
            assertTrue(cancel(first))
            assertFalse(saved.retryCancellationReview(scheduled) {})
            assertNull(saved.cancelledIds())
            assertTrue(cancel(second))
            assertTrue(scheduled.contains(foreign.id))
            val reopened = MobileReminderRoster(cold.reboot(), account)
            if (hasMalformedRow) {
                assertNull(reopened.cancelledIds())
                assertTrue(reopened.needsCancellationReview())
            } else {
                assertEquals(emptySet<String>(), reopened.cancelledIds())
                assertFalse(reopened.needsCancellationReview())
                val fresh = plan()
                assertEquals(true, reopened.permits(fresh.owner, fresh.id))
            }
        }
    }

    @Test fun failedEmptyListRepairNeverClaimsRecoveryBeforeRestart() {
        val device = DeliveryPersistenceTest.Device(files.root)
        val old = plan()
        val data = device.accountPreferences("mobile_reminder_roster", account)
        data.edit().putStringSet("unconfirmed_cancellations", setOf(old.id)).apply()
        val saved = MobileReminderRoster(device, account)
        assertEquals(setOf(old.id), saved.cancelledIds())
        data.edit().clear().apply()
        val scheduled = device.getSharedPreferences("scheduled", 0)
        scheduled.edit().putString(old.id, old.encode()).apply()

        fun snapshot(owner: String) = scheduled.readMobileReminderSnapshot(owner, now - 60_000, 1000, 1, cancelled = { null }) { true }

        device.onCommitted = { device.failures = 2 }
        assertTrue(scheduled.cancelMobileReminder(old.owner, old.id, ::snapshot, {}, saved) {})
        val cold = device.reboot()
        assertFalse(cold.getSharedPreferences("scheduled", 0).contains(old.id))
        for (view in listOf(saved, MobileReminderRoster(cold, account))) {
            assertNull(view.cancelledIds())
            assertTrue(view.needsCancellationReview())
        }
        val recovered = MobileReminderRoster(cold, account)
        val cleared = cold.getSharedPreferences("scheduled", 0)
        assertFalse(recovered.retryCancellationReview(cleared) { error("switched account") })
        assertTrue(recovered.needsCancellationReview())
        cold.failures = 2
        assertFalse(recovered.retryCancellationReview(cleared) {})
        assertTrue(recovered.needsCancellationReview())
        assertTrue(recovered.retryCancellationReview(cleared) {})
        assertEquals(emptySet<String>(), MobileReminderRoster(cold.reboot(), account).cancelledIds())
    }

    @Test fun systemTokenFailureAfterDurableRemovalDoesNotStrandAnEmptyAccount() {
        for (cancel in listOf(false, true)) {
            val device = DeliveryPersistenceTest.Device(files.newFolder())
            val old = plan()
            val data = device.accountPreferences("mobile_reminder_roster", account)
            data.edit().putString("unconfirmed_cancellations", "damaged").apply()
            val saved = MobileReminderRoster(device, account)
            val scheduled = device.getSharedPreferences("scheduled", 0)
            scheduled.edit().putString(old.id, old.encode()).apply()

            fun snapshot(owner: String) = scheduled.readMobileReminderSnapshot(owner, now - 60_000, 1000, 1, cancelled = { null }) { true }

            fun remove() =
                scheduled.cancelMobileReminder(old.owner, old.id, ::snapshot, {}, saved) {
                    if (cancel) throw CancellationException()
                    throw SecurityException()
                }

            if (cancel) assertThrows(CancellationException::class.java) { remove() } else assertTrue(remove())
            val cold = device.reboot()
            assertFalse(cold.getSharedPreferences("scheduled", 0).contains(old.id))
            val reopened = MobileReminderRoster(cold, account)
            assertFalse(reopened.needsCancellationReview())
            assertEquals(emptySet<String>(), reopened.cancelledIds())
        }
    }
}
