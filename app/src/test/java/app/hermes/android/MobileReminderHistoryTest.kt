package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.runtime.MutableState
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CancellationException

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

    private fun alarm(
        weekly: Boolean = false,
        id: String = UUID.randomUUID().toString(),
        due: Long = clock,
    ) = MobileReminder(
        owner = owner,
        id = id,
        label = "周报",
        alarm = true,
        due = due,
        boot = 2,
        profile = "rose",
        weekdays = if (weekly) setOf("monday") else emptySet(),
        localTime = if (weekly) "09:00" else null,
        zoneId = "UTC",
    )

    @Test fun dueAlarmTimerAndWeeklyGroupRemainCancellableUntilConsumed() {
        for (entry in listOf(alarm(), timer, alarm(weekly = true))) {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            prefs.edit().putString(entry.id, entry.encode()).apply()

            fun snapshot(actor: String) = prefs.readMobileReminderSnapshot(actor, clock + 1000L, 30_000L, 2) { true }
            val waiting = snapshot(owner)
            assertTrue(waiting.active.isEmpty())
            assertTrue(waiting.recent.isEmpty())
            val row = waiting.cancellable.single()
            assertEquals(entry.id, row.id)
            assertEquals("awaiting_delivery", row.result(clock + 1000L, 30_000L).getString("state"))
            val hidden = row.cancelPresentation(false, ZoneId.of("UTC"), clock + 1000L, 30_000L)
            assertTrue(hidden.rowText.contains("通知待处理"))
            assertFalse(hidden.rowText.contains(entry.label))
            assertFalse(hidden.dialogImpact.contains(entry.label))
            assertFalse(prefs.cancelMobileReminder(other, entry.id, ::snapshot, { error("foreign") }) { error("foreign") })

            var verified = false
            val cancelled =
                prefs.cancelMobileReminder(owner, entry.id, ::snapshot, { verified = true }) { id ->
                    assertTrue(Thread.holdsLock(prefs))
                    assertTrue(verified)
                    assertEquals(entry.id, id)
                    assertFalse(prefs.contains(id))
                }
            assertTrue(cancelled)
            assertTrue(snapshot(owner).cancellable.isEmpty())
            assertFalse(prefs.cancelMobileReminder(owner, entry.id, ::snapshot, { error("duplicate") }) { error("duplicate") })
        }
    }

    @Test fun timerUsesElapsedTimeAndExpiredOrInterruptedRowsNeverReturnToTheQueue() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val once = alarm()
        prefs
            .edit()
            .putString(timer.id, timer.encode())
            .putString(once.id, once.encode())
            .apply()
        val jump = clock + MOBILE_REMINDER_RETENTION
        val forward = prefs.readMobileReminderSnapshot(owner, jump, 29_999L, 2) { true }
        assertEquals(timer.id, forward.active.single().id)
        assertEquals(MobileReminderOutcome.Expired, forward.recent.single().outcome)
        val backward = prefs.readMobileReminderSnapshot(owner, clock - 1, 30_000L, 2) { true }
        assertEquals(timer.id, backward.awaitingDelivery.single().id)
        assertFalse(prefs.contains(once.id))
        val expired = prefs.readMobileReminderSnapshot(owner, clock, 30_000L + MOBILE_REMINDER_RETENTION, 2) { true }
        assertTrue(expired.cancellable.isEmpty())
        assertEquals(MobileReminderOutcome.Expired, expired.recent.single().outcome)

        for (generation in listOf(2, 3)) {
            val fresh = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            fresh.edit().putString(once.id, once.encode()).apply()
            val snapshot = fresh.readMobileReminderSnapshot(owner, clock, 30_000L, generation) { false }
            assertTrue(snapshot.cancellable.isEmpty())
            val expected = if (generation == 2) MobileReminderOutcome.Interrupted else MobileReminderOutcome.Rebooted
            assertEquals(expected, snapshot.recent.single().outcome)
            assertTrue(fresh.readMobileReminderSnapshot(owner, clock, 30_000L, 2) { true }.cancellable.isEmpty())
        }
    }

    @Test fun anUnknownBootCountRefusesReadsAndCancellationWithoutDroppingRecordsOrTokens() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val entries =
            listOf(
                alarm(weekly = true, due = clock + 2),
                timer,
                alarm(due = clock),
                alarm(weekly = true).held(clock, WeeklyReminderHold.AwaitingAccount),
            )
        for (entry in entries) prefs.edit().putString(entry.id, entry.encode()).apply()
        val original = prefs.all
        var generation = -1
        var cancellations = 0

        fun read(actor: String) =
            prefs.readMobileReminderSnapshot(
                actor,
                clock,
                0,
                generation,
                { null },
                { cancellations++ },
            ) { true }

        val refusal = assertThrows(PreWriteRefusalException::class.java) { read(owner) }
        assertEquals(REMINDER_CHECK_UNAVAILABLE, refusal.message)
        assertThrows(PreWriteRefusalException::class.java) {
            prefs.cancelMobileReminder(owner, timer.id, ::read, { error("not verified") }) { cancellations++ }
        }
        assertEquals(original, prefs.all)
        assertEquals(0, cancellations)
        generation = 2
        assertEquals(entries.map { it.id }.toSet(), read(owner).cancellable.map { it.id }.toSet())
        assertTrue(prefs.cancelMobileReminder(owner, timer.id, ::read, {}) { cancellations++ })
        assertEquals(1, cancellations)
    }

    @Test fun bootCountProviderFailureIsTemporaryAndCannotConsumeAQueuedBroadcast() {
        assertEquals(2, readReminderBootCount { 2 })
        assertEquals(-1, readReminderBootCount { throw SecurityException() })
        assertThrows(CancellationException::class.java) { readReminderBootCount { throw CancellationException() } }
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val entry = alarm(weekly = true)
        val pending = requireNotNull(MobileReminder.decode(entry.id, entry.encode(renewalPending = true)))
        for (row in listOf(entry, pending)) {
            prefs.edit().putString(row.id, row.encode()).apply()
            synchronized(prefs) {
                prefs.consumeDueMobileReminder(
                    row,
                    clock,
                    0,
                    -1,
                    blocked = { error("unknown boot") },
                    schedule = { error("unknown boot") },
                    cancel = { error("unknown boot") },
                    submit = { error("unknown boot") },
                )
            }
            assertEquals(row.encode(), prefs.getString(row.id, null))
        }
    }

    @Test fun cancellationAfterWeeklyDeliveryOnlyRemovesTheNextOccurrence() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val first = alarm(weekly = true)
        val sent = first.finish(MobileReminderOutcome.Submitted, clock, 30_000L, 2)
        val next = alarm(weekly = true, id = first.id, due = clock + 7 * 86_400_000L)
        prefs
            .edit()
            .putString(sent.key, sent.encode())
            .putString(next.id, next.encode())
            .apply()

        fun snapshot(actor: String) = prefs.readMobileReminderSnapshot(actor, clock, 30_000L, 2) { true }
        assertTrue(prefs.cancelMobileReminder(owner, first.id, ::snapshot, {}) {})
        assertTrue(snapshot(owner).cancellable.isEmpty())
        assertEquals(MobileReminderOutcome.Submitted, snapshot(owner).recent.single().outcome)
    }

    @Test fun verificationOrCommitFailureCannotCancelAQueuedReminder() {
        var writable = true
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs { writable }
        prefs.edit().putString(timer.id, timer.encode()).apply()

        fun snapshot(actor: String) = prefs.readMobileReminderSnapshot(actor, clock, 30_000L, 2) { true }
        assertThrows(SecurityException::class.java) {
            prefs.cancelMobileReminder(owner, timer.id, ::snapshot, { throw SecurityException() }) { error("revoked") }
        }
        writable = false
        assertFalse(prefs.cancelMobileReminder(owner, timer.id, ::snapshot, {}) { error("commit failed") })
        assertEquals(timer.id, snapshot(owner).cancellable.single().id)
    }

    @Test fun receiverExpiresExactlyAtTheReviewBoundaryUsingTheAlarmOrTimerClock() {
        for (entry in listOf(alarm(), timer)) {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            prefs.edit().putString(entry.id, entry.encode()).apply()
            var cancelled = 0

            fun consume(late: Long) =
                synchronized(prefs) {
                    prefs.consumeDueMobileReminder(
                        entry,
                        now = if (entry.alarm) clock + late else clock - 1,
                        elapsed = if (entry.alarm) 0 else entry.due + late,
                        generation = 2,
                        blocked = { error("not recurring") },
                        schedule = { error("expired") },
                        cancel = { cancelled++ },
                        submit = { error("expired") },
                    )
                }
            val before = entry.due + MOBILE_REMINDER_RETENTION - 1
            assertTrue(entry.awaitingDelivery(before, before))
            consume(MOBILE_REMINDER_RETENTION)
            assertEquals(1, cancelled)
            assertFalse(prefs.contains(entry.id))
            val now = if (entry.alarm) clock + MOBILE_REMINDER_RETENTION else clock - 1
            val closed = MobileReminderHistory(prefs.all, now).forOwner(owner).single()
            assertEquals(MobileReminderOutcome.Expired, closed.outcome)
            assertEquals(now - MOBILE_REMINDER_RETENTION, closed.dueAt)
        }
    }

    @Test fun missedWeekDoesNotReviveOnClockRollbackAndOnlyTheReceiverSchedulesTheFuture() {
        val late = clock + MOBILE_REMINDER_RETENTION
        val weekly = alarm(weekly = true)
        for (readFirst in listOf(false, true)) {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            prefs.edit().putString(weekly.id, weekly.encode()).apply()

            fun read(now: Long) = prefs.readMobileReminderSnapshot(owner, now, 0, 2, { null }) { true }
            if (readFirst) {
                val snapshot = read(late)
                assertTrue(snapshot.active.isEmpty())
                assertTrue(snapshot.awaitingDelivery.isEmpty())
                val missed = snapshot.cancellable.single()
                assertEquals("missed", missed.result(late, 0).getString("state"))
                assertFalse(missed.cancelPresentation(false, ZoneId.of("UTC"), late, 0).rowText.contains(weekly.label))
                assertEquals(late, read(clock - 1).cancellable.single().missedAt)
            }
            val entry = requireNotNull(MobileReminder.decode(weekly.id, requireNotNull(prefs.getString(weekly.id, null))))
            val now = if (readFirst) clock - 1 else late
            val scheduled = mutableListOf<Long>()
            synchronized(prefs) {
                prefs.consumeDueMobileReminder(
                    entry,
                    now,
                    0,
                    2,
                    blocked = { null },
                    schedule = { scheduled.add(it) },
                    cancel = { error("authorized weekly reminder") },
                    submit = { error("missed") },
                )
            }
            val future = read(now).active.single()
            assertEquals(weekly.id, future.id)
            assertNull(future.missedAt)
            assertTrue(future.due > late)
            assertEquals(listOf(future.due), scheduled)
            assertEquals(MobileReminderOutcome.Expired, read(now).recent.single().outcome)
            assertTrue(prefs.cancelMobileReminder(owner, future.id, { read(now) }, {}) {})
            assertTrue(read(now).cancellable.isEmpty())
        }
    }

    @Test fun mutedNotificationsKeepTheMissedGroupCancellable() = checkMissedGroup(MobileReminderOutcome.Blocked)

    @Test fun anUnverifiedRosterKeepsTheMissedGroupCancellable() = checkMissedGroup(MobileReminderOutcome.Unverified)

    @Test fun aTemporaryAccountSwitchKeepsTheOriginalOwnersMissedGroupCancellable() = checkMissedGroup(MobileReminderOutcome.Inactive)

    private fun checkMissedGroup(reason: MobileReminderOutcome) {
        val late = clock + MOBILE_REMINDER_RETENTION
        val weekly = alarm(weekly = true)
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        prefs.edit().putString(weekly.id, weekly.encode()).apply()
        val cancelled = mutableListOf<String>()
        val recipient =
            when (reason) {
                MobileReminderOutcome.Unverified -> MobileReminderRecipient(account, owner, grant, null)
                MobileReminderOutcome.Inactive -> MobileReminderRecipient(Any(), other, PhoneProfileAccess(), true)
                else -> current
            }
        val access = MobileReminderAccess(weekly, { recipient }, { reason != MobileReminderOutcome.Blocked })
        assertEquals(reason, access.unavailable())
        var now = late

        fun read(actor: String) =
            prefs.readMobileReminderSnapshot(
                actor,
                now,
                0,
                2,
                renewalBlocked = { access.unavailable() },
                cancelExpired = { cancelled.add(it) },
                available = { true },
            )
        assertTrue(read(other).cancellable.isEmpty())
        val missed = read(owner)
        assertEquals(reason.name, listOf(weekly.id), missed.cancellable.map { it.id })
        assertTrue(missed.active.isEmpty() && missed.awaitingDelivery.isEmpty() && missed.recent.isEmpty())
        val row = missed.cancellable.single()
        assertEquals("missed", row.result(now, 0).getString("state"))
        val saved = prefs.getString(weekly.id, null)
        now = clock - 1
        assertEquals(late, read(owner).cancellable.single().missedAt)
        val restored = prefs.readMobileReminderSnapshot(owner, now, 0, 2, { null }) { true }
        assertTrue(restored.active.isEmpty() && restored.awaitingDelivery.isEmpty())
        assertEquals(saved, prefs.getString(weekly.id, null))
        assertTrue(cancelled.isEmpty())
        assertFalse(prefs.cancelMobileReminder(other, weekly.id, ::read, { error("foreign owner") }) { error("foreign owner") })
        assertTrue(prefs.cancelMobileReminder(owner, weekly.id, ::read, {}) { cancelled.add(it) })
        assertEquals(listOf(weekly.id), cancelled)
        assertFalse(prefs.contains(weekly.id))
    }

    @Test fun aMissedWeeklyGroupStillEndsOnRevocationTokenLossOrReboot() {
        val late = clock + MOBILE_REMINDER_RETENTION
        for (reason in listOf(MobileReminderOutcome.Revoked, MobileReminderOutcome.Interrupted, MobileReminderOutcome.Rebooted)) {
            val weekly = alarm(weekly = true).weeklyOccurrence(clock, late)
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            prefs.edit().putString(weekly.id, weekly.encode()).apply()
            val cancelled = mutableListOf<String>()
            val snapshot =
                prefs.readMobileReminderSnapshot(
                    owner,
                    late,
                    0,
                    if (reason == MobileReminderOutcome.Rebooted) 3 else 2,
                    renewalBlocked = { if (reason == MobileReminderOutcome.Revoked) reason else MobileReminderOutcome.Unverified },
                    cancelExpired = { cancelled.add(it) },
                    available = { reason != MobileReminderOutcome.Interrupted },
                )
            assertTrue(snapshot.cancellable.isEmpty())
            assertEquals(reason, snapshot.recent.single().outcome)
            assertEquals(listOf(weekly.id), cancelled)
            assertFalse(prefs.contains(weekly.id))
        }
    }

    @Test fun missedWeeklyCanBeCancelledButNeverRenewsWithoutItsTokenAndOriginalGrant() {
        val late = clock + MOBILE_REMINDER_RETENTION
        val weekly = alarm(weekly = true)
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()

        fun restore() = prefs.edit().putString(weekly.id, weekly.encode()).apply()

        fun read(actor: String) = prefs.readMobileReminderSnapshot(actor, late, 0, 2, { null }) { true }
        restore()
        assertTrue(prefs.cancelMobileReminder(owner, weekly.id, ::read, {}) {})
        assertFalse(prefs.contains(weekly.id))
        restore()
        assertTrue(prefs.readMobileReminderSnapshot(owner, late, 0, 2, { null }) { false }.cancellable.isEmpty())
        assertTrue(read(owner).cancellable.isEmpty())
        restore()
        val revoked = prefs.readMobileReminderSnapshot(owner, late, 0, 2, { MobileReminderOutcome.Revoked }) { true }
        assertTrue(revoked.cancellable.isEmpty())
        assertTrue(read(owner).cancellable.isEmpty())
        restore()
        val access = MobileReminderAccess(weekly, { current }, { allowed })
        var cancelled = false
        synchronized(prefs) {
            prefs.consumeDueMobileReminder(
                weekly,
                late,
                0,
                2,
                blocked = access::unavailable,
                schedule = {
                    grant.revoke()
                    current = MobileReminderRecipient(account, owner, PhoneProfileAccess(), true)
                },
                cancel = { cancelled = true },
                submit = { error("missed") },
            )
        }
        assertTrue(cancelled)
        assertTrue(read(owner).cancellable.isEmpty())
        assertEquals(MobileReminderOutcome.Revoked, read(owner).recent.single().outcome)
    }

    @Test fun failedWriteOrFailedSchedulerNeverReportsTheNextWeekAsScheduled() {
        val weekly = alarm(weekly = true)
        val late = clock + MOBILE_REMINDER_RETENTION
        for (writeFails in listOf(false, true)) {
            var writable = true
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs { writable }
            prefs.edit().putString(weekly.id, weekly.encode()).apply()
            writable = !writeFails
            if (writeFails) {
                assertThrows(IllegalStateException::class.java) {
                    prefs.readMobileReminderSnapshot(owner, late, 0, 2, { null }) { true }
                }
            }
            var token = true
            var attempts = 0
            synchronized(prefs) {
                prefs.consumeDueMobileReminder(
                    weekly,
                    late,
                    0,
                    2,
                    blocked = { null },
                    schedule = {
                        attempts++
                        throw SecurityException()
                    },
                    cancel = { token = false },
                    submit = { error("missed") },
                )
            }
            assertEquals(if (writeFails) 0 else 1, attempts)
            assertFalse(token)
            writable = true
            val snapshot = prefs.readMobileReminderSnapshot(owner, late, 0, 2, { null }) { token }
            assertTrue(snapshot.cancellable.isEmpty())
            assertEquals(MobileReminderOutcome.Interrupted, snapshot.recent.single().outcome)
        }
    }

    @Test fun aListCanRestoreFutureSlotsButOnlyBootCanRenewAMissedGroup() {
        val late = clock + MOBILE_REMINDER_RETENTION
        val weekly = alarm(weekly = true).weeklyOccurrence(clock, late)
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val queued = MobileReminder(owner, UUID.randomUUID().toString(), "queued", true, clock - 1, 3, "rose")
        val foreign = MobileReminder(other, UUID.randomUUID().toString(), "foreign", true, clock - 2, 2, "other")
        val future = alarm(weekly = true, due = clock + 60_000L)
        prefs
            .edit()
            .putString(
                weekly.id,
                weekly.encode(),
            ).putString(queued.id, queued.encode())
            .putString(foreign.id, foreign.encode())
            .putString(future.id, future.encode())
            .apply()
        val scheduled = mutableListOf<Long>()

        fun restore(actor: String?) =
            rescheduleMobileRemindersAfterBoot(
                prefs,
                clock - 1,
                0,
                3,
                canScheduleExactAlarms = true,
                scheduler = { _, _, due -> scheduled.add(due) },
                previousBootOwner = actor,
                renewalCheck = { { null } },
            )

        assertEquals(1, restore(owner).rescheduledCount)
        assertEquals(0, restore(owner).rescheduledCount)
        assertEquals(listOf(future.due), scheduled)
        val snapshot = prefs.readMobileReminderSnapshot(owner, clock - 1, 0, 3, { null }) { it != weekly.id }
        val missed = snapshot.cancellable.single { it.id == weekly.id }
        assertEquals("missed", missed.result(clock - 1, 0).getString("state"))
        assertEquals(late, missed.missedAt)
        assertEquals(queued.encode(), prefs.getString(queued.id, null))
        assertEquals(foreign.encode(), prefs.getString(foreign.id, null))
        restore(null)
        assertEquals(1, scheduled.count { it > late })
    }

    @Test fun cancelBetweenAListAndBootCannotRecreateTheMissedGroupOnRollback() {
        val weekly = alarm(weekly = true)
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        prefs.edit().putString(weekly.id, weekly.encode()).apply()

        fun restore(actor: String?) =
            rescheduleMobileRemindersAfterBoot(
                prefs,
                if (actor == null) clock - 1 else clock + 1,
                0,
                3,
                true,
                scheduler = { _, _, _ -> error("a list or cancelled group must not schedule") },
                previousBootOwner = actor,
                renewalCheck = { { null } },
            )
        restore(owner)

        fun read(actor: String) = prefs.readMobileReminderSnapshot(actor, clock - 1, 0, 3, { null }) { false }
        assertEquals(clock + 1, read(owner).cancellable.single().missedAt)
        assertTrue(prefs.cancelMobileReminder(owner, weekly.id, ::read, {}) {})
        assertEquals(0, restore(null).rescheduledCount)
    }

    @Test fun aMutedChannelDoesNotCancelTheNextAuthorizedWeekOnBootOrLateDelivery() {
        for (boot in listOf(true, false)) {
            val weekly = alarm(weekly = true)
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            prefs.edit().putString(weekly.id, weekly.encode()).apply()
            val late = clock + MOBILE_REMINDER_RETENTION
            val scheduled = mutableListOf<Long>()
            val access = MobileReminderAccess(weekly, { current }, { false })
            if (boot) {
                rescheduleMobileRemindersAfterBoot(
                    prefs,
                    late,
                    0,
                    3,
                    true,
                    { _, _, due -> scheduled.add(due) },
                    renewalCheck = { access::unavailable },
                )
            } else {
                synchronized(prefs) {
                    prefs.consumeDueMobileReminder(weekly, late, 0, 2, access::unavailable, { scheduled.add(it) }, {}) { error("muted") }
                }
            }
            assertEquals(listOf(weekly.nextWeeklyDue(late)), scheduled)
            val restored = requireNotNull(MobileReminder.decode(weekly.id, requireNotNull(prefs.getString(weekly.id, null))))
            assertEquals(scheduled.single(), restored.due)
        }
    }

    @Test fun lostIdentityAtBootOrDeliveryLeavesACancellableGroupThatCannotResumeOnNewAccess() {
        for (reason in listOf(MobileReminderOutcome.Unverified, MobileReminderOutcome.Inactive)) {
            for (boot in listOf(true, false)) {
                val weekly = alarm(weekly = true)
                val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
                prefs.edit().putString(weekly.id, weekly.encode()).apply()
                val late = clock + MOBILE_REMINDER_RETENTION
                val generation = if (boot) 3 else 2

                fun bootWith(denied: MobileReminderOutcome?) =
                    rescheduleMobileRemindersAfterBoot(
                        prefs,
                        if (denied == null) clock - 1 else late,
                        0,
                        generation + if (denied == null) 1 else 0,
                        true,
                        { _, _, _ -> error("no new grant may resume the group") },
                        renewalCheck = { { denied } },
                    )
                if (boot) {
                    bootWith(reason)
                } else {
                    synchronized(prefs) {
                        prefs.consumeDueMobileReminder(
                            weekly,
                            late,
                            0,
                            2,
                            { reason },
                            { error("no identity") },
                            {},
                        ) { error("no identity") }
                    }
                }

                fun read(actor: String) = prefs.readMobileReminderSnapshot(actor, late, 0, generation, { null }) { false }
                val held = read(owner)
                assertTrue(held.active.isEmpty() && held.awaitingDelivery.isEmpty())
                assertTrue(read(other).cancellable.isEmpty())
                assertEquals(
                    "paused",
                    held.cancellable
                        .single()
                        .result(late, 0)
                        .getString("state"),
                )
                assertEquals(reason, held.recent.single().outcome)
                bootWith(null)
                assertTrue(prefs.cancelMobileReminder(owner, weekly.id, ::read, {}) {})
                assertFalse(prefs.contains(weekly.id))
            }
        }
    }

    @Test fun packageReplacementKeepsTheMissedGroupAndItsTokenWithoutLoadingAnAccount() {
        val weekly = alarm(weekly = true)
        for (reason in listOf(MobileReminderOutcome.Blocked, MobileReminderOutcome.Inactive, MobileReminderOutcome.Unverified)) {
            for (late in listOf(1L, MOBILE_REMINDER_RETENTION)) {
                val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
                prefs.edit().putString(weekly.id, weekly.encode()).apply()
                val scheduled = mutableListOf<Long>()
                val cancelled = mutableListOf<String>()

                fun replace(now: Long) =
                    rescheduleMobileRemindersAfterBoot(
                        prefs,
                        now,
                        0,
                        2,
                        true,
                        { _, _, due -> scheduled.add(due) },
                        { cancelled.add(it) },
                        accountLoaded = reason != MobileReminderOutcome.Inactive,
                        renewalCheck = { { reason } },
                    )
                replace(clock + late)
                replace(clock - 1)
                assertTrue(scheduled.isEmpty() && cancelled.isEmpty())

                fun read(actor: String) = prefs.readMobileReminderSnapshot(actor, clock - 1, 0, 2, { null }) { true }
                val held = read(owner).cancellable.single()
                assertEquals(clock + late, held.missedAt)
                assertEquals("missed", held.result(clock - 1, 0).getString("state"))
                assertTrue(prefs.cancelMobileReminder(owner, weekly.id, ::read, {}) { cancelled.add(it) })
                assertEquals(listOf(weekly.id), cancelled)
            }
        }
    }

    @Test fun aColdBootKeepsTheOriginalWeeklyPlanWithoutAssumingTheLoginWasRestored() {
        val weekly = alarm(weekly = true)
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        prefs.edit().putString(weekly.id, weekly.encode()).apply()
        val late = clock + 1
        val summary =
            rescheduleMobileRemindersAfterBoot(
                prefs,
                late,
                0,
                3,
                true,
                scheduler = { _, _, _ -> throw AssertionError("account unavailable") },
                accountLoaded = false,
                renewalCheck = { { MobileReminderOutcome.Inactive } },
            )
        assertEquals(0, summary.rescheduledCount)
        assertEquals(0, summary.revokedArchivedCount)
        val snapshot = prefs.readMobileReminderSnapshot(owner, clock - 1, 0, 3, { null }) { false }
        val missed = snapshot.cancellable.single()
        assertEquals(WeeklyReminderHold.AwaitingAccount, missed.hold)
        assertEquals(late, missed.missedAt)
        assertTrue(snapshot.active.isEmpty() && snapshot.awaitingDelivery.isEmpty())
        val revoked = prefs.readMobileReminderSnapshot(owner, late, 0, 3, { MobileReminderOutcome.Revoked }) { false }
        assertTrue(revoked.cancellable.isEmpty())
        assertEquals(MobileReminderOutcome.Revoked, revoked.recent.single().outcome)
    }

    @Test fun anInvalidRenewalMarkerCannotMasqueradeAsAnOriginalAlarm() {
        val weekly = alarm(weekly = true)
        for (invalid in listOf("false", "true", 1, JSONObject.NULL)) {
            val encoded = JSONObject(weekly.encode()).put("renewal_pending", invalid).toString()
            assertNull(MobileReminder.decode(weekly.id, encoded))
        }
    }

    @Test fun aSecondBootCannotPromoteAGroupThatWasWaitingForTheOriginalAccount() {
        val weekly = alarm(weekly = true).held(clock + 1, WeeklyReminderHold.AwaitingAccount)
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        prefs.edit().putString(weekly.id, weekly.encode()).apply()
        for (generation in listOf(2, 3)) {
            rescheduleMobileRemindersAfterBoot(
                prefs,
                clock - 1,
                0,
                generation,
                true,
                { _, _, _ -> throw AssertionError("a new active account is not proof of continuity") },
                renewalCheck = { { null } },
            )
        }
        assertEquals(weekly.encode(), prefs.getString(weekly.id, null))
    }

    private fun waitingForAccount(
        identity: String,
        hold: WeeklyReminderHold = WeeklyReminderHold.AwaitingAccount,
    ) = MobileReminder(
        owner = mobileReminderOwner(identity, "rose"),
        id = UUID.randomUUID().toString(),
        label = "周报",
        alarm = true,
        due = clock,
        boot = 2,
        profile = "rose",
        weekdays = setOf("monday"),
        localTime = "09:00",
        zoneId = "UTC",
        missedAt = clock + MOBILE_REMINDER_RETENTION,
        hold = hold,
    )

    @Test fun accountLoadRestoresOnlyTheMatchingHeldGroupToAStrictlyFutureOccurrenceOnce() {
        val group = waitingForAccount("original")
        val foreign = waitingForAccount("other")
        val paused = waitingForAccount("original", WeeklyReminderHold.Paused)
        val beforeBoot = waitingForAccount("original", WeeklyReminderHold.AwaitingBoot)
        val active = alarm(weekly = true, due = clock + 100)
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val untouched = listOf(foreign, paused, beforeBoot, active, timer)
        for (entry in untouched + group) prefs.edit().putString(entry.id, entry.encode()).apply()
        val scheduled = mutableListOf<Pair<String, Long>>()

        fun restore() =
            rescheduleMobileRemindersAfterBoot(
                prefs,
                clock - 1,
                0,
                3,
                true,
                { id, _, due -> scheduled.add(id to due) },
                resumedIdentity = "original",
                renewalCheck = { entry ->
                    val recipient = MobileReminderRecipient(account, group.owner, grant, true)
                    MobileReminderAccess(entry, { recipient }, { false })::unavailable
                },
            )
        assertEquals(1, restore().rescheduledCount)
        assertEquals(0, restore().rescheduledCount)
        val saved = requireNotNull(MobileReminder.decode(group.id, requireNotNull(prefs.getString(group.id, null))))
        assertEquals(listOf(group.id to saved.due), scheduled)
        assertTrue(saved.due > requireNotNull(group.missedAt))
        assertNull(saved.hold)
        assertNull(saved.missedAt)
        assertFalse(saved.renewalPending)
        for (entry in untouched) assertEquals(entry.encode(), prefs.getString(entry.id, null))
    }

    @Test fun accountLoadCannotReuseAnUnverifiedReplacedOrCancelledGrant() {
        for (reason in listOf("unverified", "revoked", "replaced", "cancelled", "token")) {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val group = waitingForAccount("original")
            val access = PhoneProfileAccess()
            var actor = MobileReminderRecipient(account, group.owner, access, if (reason == "unverified") null else true)
            prefs.edit().putString(group.id, group.encode()).apply()
            if (reason == "revoked") access.revoke()
            if (reason == "cancelled") {
                fun read(owner: String) = prefs.readMobileReminderSnapshot(owner, clock, 0, 2, { null }) { true }
                assertTrue(prefs.cancelMobileReminder(group.owner, group.id, ::read, {}) {})
            }
            val cancelled = mutableListOf<String>()
            var attempts = 0

            fun restore() =
                rescheduleMobileRemindersAfterBoot(
                    prefs,
                    clock,
                    0,
                    2,
                    true,
                    scheduler = { _, _, _ ->
                        attempts++
                        access.revoke()
                        actor = MobileReminderRecipient(account, group.owner, PhoneProfileAccess(), true)
                    },
                    cancelExisting = { cancelled.add(it) },
                    resumedIdentity = "original",
                    renewalCheck = {
                        if (reason == "token") {
                            { MobileReminderOutcome.Interrupted }
                        } else {
                            MobileReminderAccess(it, { actor }, { true })::unavailable
                        }
                    },
                )
            assertEquals(0, restore().rescheduledCount)
            actor = MobileReminderRecipient(account, group.owner, PhoneProfileAccess(), true)
            assertEquals(0, restore().rescheduledCount)
            assertEquals(if (reason == "replaced") 1 else 0, attempts)
            assertEquals(if (reason == "cancelled") emptyList() else listOf(group.id), cancelled)
            if (reason == "unverified") {
                val held = requireNotNull(MobileReminder.decode(group.id, requireNotNull(prefs.getString(group.id, null))))
                assertEquals(WeeklyReminderHold.Paused, held.hold)
            } else {
                assertFalse(prefs.contains(group.id))
            }
        }
    }

    @Test fun aNewLoginWithTheSameBotCannotRestoreAnOldGroupAfterRetirementFailedToPersist() {
        val identity = "original"
        val old = waitingForAccount(identity)
        val fresh = waitingForAccount(identity)
        val storage = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val roster = MobileReminderRoster(storage, identity)
        assertTrue(roster.record(listOf("rose"), complete = true))
        val broken = ChatReadingPositionStoreTest.InMemoryReadingPrefs { false }
        broken.edit().putString(old.id, old.encode()).apply()
        assertThrows(IllegalStateException::class.java) {
            roster.retire(MobileProfileExit("https://example.invalid", identity) { true }, broken) {}
        }

        val reopened = MobileReminderRoster(storage, identity)
        assertTrue(reopened.record(listOf("rose"), complete = true))
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        prefs
            .edit()
            .putString(old.id, old.encode())
            .putString(fresh.id, fresh.encode())
            .apply()
        val scheduled = mutableListOf<String>()
        rescheduleMobileRemindersAfterBoot(
            prefs,
            clock,
            0,
            3,
            true,
            { id, _, _ -> scheduled.add(id) },
            resumedIdentity = identity,
            renewalCheck = { entry ->
                val recipient = MobileReminderRecipient(account, entry.owner, grant, reopened.permits(entry.owner, entry.id))
                MobileReminderAccess(entry, { recipient }, { true })::unavailable
            },
        )
        assertEquals(listOf(fresh.id), scheduled)
        assertFalse(prefs.contains(old.id))
        assertTrue(prefs.contains(fresh.id))
    }

    @Test fun bootCleanupSurvivesAThrowingCancelAndPropagatesCancellation() {
        for (cancellation in listOf(false, true)) {
            val weekly = alarm(weekly = true)
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            prefs.edit().putString(weekly.id, weekly.encode()).apply()
            val expected = if (cancellation) CancellationException("stop") else IllegalStateException("cancel")
            val result =
                assertThrows(Exception::class.java) {
                    rescheduleMobileRemindersAfterBoot(
                        prefs,
                        clock + 1,
                        0,
                        3,
                        true,
                        { _, _, _ -> if (cancellation) throw expected else throw SecurityException() },
                        { if (!cancellation) throw expected },
                        renewalCheck = { { null } },
                    )
                }
            assertEquals(expected, result)
            assertFalse(prefs.contains(weekly.id))
            assertEquals(MobileReminderOutcome.Interrupted, MobileReminderHistory(prefs.all, clock + 1).forOwner(owner).single().outcome)
        }
    }

    @Test fun realDeliverySeparatesNotificationPermissionFromTheOriginalWeeklyGrant() {
        val weekly = alarm(weekly = true)
        for (denied in listOf(
            null,
            MobileReminderOutcome.Blocked,
            MobileReminderOutcome.Inactive,
            MobileReminderOutcome.Unverified,
            MobileReminderOutcome.Revoked,
        )) {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            prefs.edit().putString(weekly.id, weekly.encode()).apply()
            val scheduled = mutableListOf<Long>()
            var posts = 0
            synchronized(prefs) {
                prefs.consumeDueMobileReminder(
                    weekly,
                    clock,
                    0,
                    2,
                    blocked = { denied },
                    schedule = { scheduled.add(it) },
                    cancel = {},
                    submit = {
                        posts++
                        MobileReminderOutcome.Submitted
                    },
                )
            }
            assertEquals(if (denied == null) 1 else 0, posts)
            val renewed = denied == null || denied == MobileReminderOutcome.Blocked
            assertEquals(if (renewed) listOf(weekly.nextWeeklyDue(clock)) else emptyList(), scheduled)
            val result = prefs.readMobileReminderSnapshot(owner, clock, 0, 2, { null }) { renewed }
            assertEquals(denied ?: MobileReminderOutcome.Submitted, result.recent.single().outcome)
            assertEquals(denied == MobileReminderOutcome.Revoked, result.cancellable.isEmpty())
            if (denied.pausesWeeklyPlan()) {
                val row = result.cancellable.single()
                assertTrue(row.cancelPresentation(false, ZoneId.of("UTC"), clock, 0).rowText.contains(PAUSED_WEEKLY_REMINDER))
                assertTrue(row.summary(ZoneId.of("UTC"), clock, 0).contains(PAUSED_WEEKLY_REMINDER))
            }
        }
    }

    @Test fun completedDeliveryStaysRecordedIfSystemTokenCleanupFails() {
        val entry = alarm()
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        prefs.edit().putString(entry.id, entry.encode()).apply()
        var cancelled = false
        synchronized(prefs) {
            prefs.consumeDueMobileReminder(
                entry,
                clock,
                0,
                2,
                blocked = { null },
                schedule = { error("one occurrence") },
                cancel = {
                    cancelled = true
                    throw SecurityException()
                },
                submit = { MobileReminderOutcome.Submitted },
            )
        }
        assertTrue(cancelled)
        assertFalse(prefs.contains(entry.id))
        assertEquals(MobileReminderOutcome.Submitted, MobileReminderHistory(prefs.all, clock).forOwner(owner).single().outcome)
    }

    @Test fun pendingRenewalIsArchivedEvenWhenItsSystemAlarmCannotBeCancelled() {
        val weekly = alarm(weekly = true, due = clock + 2)
        val raw = weekly.encode(renewalPending = true)
        val entry = requireNotNull(MobileReminder.decode(weekly.id, raw))
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        prefs.edit().putString(weekly.id, raw).apply()
        assertThrows(SecurityException::class.java) {
            synchronized(prefs) {
                prefs.consumeDueMobileReminder(
                    entry,
                    clock,
                    0,
                    2,
                    blocked = { error("uncommitted") },
                    schedule = { error("uncommitted") },
                    cancel = { throw SecurityException() },
                    submit = { error("uncommitted") },
                )
            }
        }
        assertFalse(prefs.contains(weekly.id))
        assertEquals(MobileReminderOutcome.Interrupted, MobileReminderHistory(prefs.all, clock).forOwner(owner).single().outcome)
    }

    @Test fun pendingAndMissedOccurrencesUseTheExistingPerOwnerLimitUntilReleased() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val waiting = alarm()
        val missed = alarm(weekly = true, due = clock - MOBILE_REMINDER_RETENTION)
        val expired = alarm(due = clock - MOBILE_REMINDER_RETENTION)
        val foreign = item("Foreign", other)
        val entries = List(30) { alarm(due = clock + 5000L) } + listOf(waiting, missed, expired, foreign)
        val editor = prefs.edit()
        for (entry in entries) editor.putString(entry.id, entry.encode())
        editor.apply()
        val removedIds = mutableListOf<String>()

        fun snapshot(actor: String) =
            prefs.readMobileReminderSnapshot(actor, clock, 0, 2, { null }, { id ->
                assertFalse(prefs.contains(id))
                removedIds.add(id)
            }) { true }

        val full = snapshot(owner)
        assertEquals(30, full.active.size)
        assertEquals(1, full.awaitingDelivery.size)
        assertEquals(32, full.cancellable.size)
        assertEquals(listOf(expired.id), removedIds)
        assertThrows(PreWriteRefusalException::class.java) { full.requireCapacity() }
        assertTrue(prefs.cancelMobileReminder(owner, waiting.id, ::snapshot, {}) {})
        snapshot(owner).requireCapacity()
        assertTrue(prefs.contains(foreign.id))
        assertTrue(prefs.contains(missed.id))
        assertEquals(listOf(expired.id), removedIds)
        val zone = ZoneId.of("UTC")
        val row = full.cancellable.single { it.id == missed.id }
        assertTrue(formatAlarmReviewSummaryZh(row.result(clock, 0), zone).contains("本次已过期"))
        assertTrue(formatAlarmReviewSummaryZh(waiting.result(clock, 0), zone).contains("通知待处理"))
        assertTrue(row.summary(zone, clock, 0).contains("本次已过期"))
        assertTrue(row.summary(zone, clock, 0).contains("整组重复提醒"))
        assertTrue(waiting.summary(zone, clock, 0).contains("通知待处理"))
    }

    @Test fun bootChecksOneGrantAcrossBothRecentAndExpiredWeeklyRenewals() {
        for (late in listOf(1L, MOBILE_REMINDER_RETENTION)) {
            for (revokeAt in listOf("before", "commit", "schedule")) {
                val weekly = alarm(weekly = true)
                val first = PhoneProfileAccess()
                var actor = MobileReminderRecipient(account, owner, first, true)

                fun revoke() {
                    first.revoke()
                    actor = MobileReminderRecipient(account, owner, PhoneProfileAccess(), true)
                }

                var initialized = false
                val prefs =
                    ChatReadingPositionStoreTest.InMemoryReadingPrefs {
                        if (initialized && revokeAt == "commit") revoke()
                        true
                    }
                prefs.edit().putString(weekly.id, weekly.encode()).apply()
                initialized = true
                val scheduled = mutableListOf<String>()
                val cancelled = mutableListOf<String>()
                var captures = 0
                val result =
                    rescheduleMobileRemindersAfterBoot(
                        prefs,
                        clock + late,
                        0,
                        3,
                        canScheduleExactAlarms = true,
                        renewalCheck = { entry ->
                            captures++
                            val access = MobileReminderAccess(entry, { actor }, { true })
                            if (revokeAt == "before") revoke()
                            access::unavailable
                        },
                        scheduler = { id, _, _ ->
                            scheduled.add(id)
                            if (revokeAt == "schedule") revoke()
                        },
                        cancelExisting = { cancelled.add(it) },
                    )
                assertEquals(1, captures)
                assertEquals(if (revokeAt == "schedule") listOf(weekly.id) else emptyList(), scheduled)
                assertEquals(listOf(weekly.id), cancelled)
                assertEquals(0, result.rescheduledCount)
                assertEquals(1, result.revokedArchivedCount)
                assertEquals(0, result.expiredArchivedCount)
                assertFalse(prefs.contains(weekly.id))
                assertEquals(MobileReminderOutcome.Revoked, MobileReminderHistory(prefs.all, clock + late).forOwner(owner).single().outcome)
            }
        }
    }

    @Test fun bootNeverSchedulesAReplacementWhoseGenerationWasNotCommitted() {
        val weekly = alarm(weekly = true)
        val otherAlarm = alarm(due = clock + 60_000L)
        var writable = true
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs { writable }
        prefs
            .edit()
            .putString(weekly.id, weekly.encode())
            .putString(otherAlarm.id, otherAlarm.encode())
            .apply()
        writable = false
        val schedules = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            rescheduleMobileRemindersAfterBoot(
                prefs,
                clock + 1L,
                0,
                3,
                canScheduleExactAlarms = true,
                renewalCheck = { { null } },
                scheduler = { id, _, _ -> schedules.add(id) },
            )
        }
        assertTrue(schedules.isEmpty())
        assertEquals(weekly.encode(), prefs.getString(weekly.id, null))
        assertEquals(otherAlarm.encode(), prefs.getString(otherAlarm.id, null))
        assertTrue(MobileReminderHistory(prefs.all, clock + 1L).forOwner(owner).isEmpty())
    }

    @Test fun interruptedRenewalCannotBecomeAFirstAlarmWhenCleanupAlsoFails() {
        val weekly = alarm(weekly = true)
        val late = clock + MOBILE_REMINDER_RETENTION
        for (boot in listOf(false, true)) {
            for (revoke in listOf(false, true)) {
                var writable = true
                var saved = ""
                var denied = false
                var cancelled = false
                val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs { writable }
                prefs.edit().putString(weekly.id, weekly.encode()).apply()

                fun schedule() {
                    // Simulate the last durable row surviving process death while later writes all fail.
                    saved = requireNotNull(prefs.getString(weekly.id, null))
                    writable = false
                    denied = revoke
                }

                fun blocked() = if (denied) MobileReminderOutcome.Revoked else null
                assertThrows(IllegalStateException::class.java) {
                    if (boot) {
                        rescheduleMobileRemindersAfterBoot(
                            prefs,
                            late,
                            0,
                            3,
                            canScheduleExactAlarms = true,
                            renewalCheck = { ::blocked },
                            scheduler = { _, _, _ -> schedule() },
                            cancelExisting = { cancelled = true },
                        )
                    } else {
                        synchronized(prefs) {
                            prefs.consumeDueMobileReminder(
                                weekly,
                                late,
                                0,
                                2,
                                ::blocked,
                                { schedule() },
                                { cancelled = true },
                            ) { error("missed") }
                        }
                    }
                }
                assertTrue(cancelled)
                val pending = requireNotNull(MobileReminder.decode(weekly.id, saved))
                assertTrue(pending.renewalPending)
                assertTrue(pending.due > late)
                for (generation in listOf(pending.boot, pending.boot + 1)) {
                    val restarted = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
                    restarted.edit().putString(weekly.id, saved).apply()
                    val summary =
                        rescheduleMobileRemindersAfterBoot(
                            restarted,
                            late,
                            0,
                            generation,
                            canScheduleExactAlarms = true,
                            renewalCheck = { { null } },
                            scheduler = { _, _, _ -> throw AssertionError("stale renewal") },
                        )
                    assertEquals(0, summary.rescheduledCount)
                    assertEquals(0, summary.skippedAlreadyCurrentCount)
                    assertFalse(restarted.contains(weekly.id))
                    restarted.edit().putString(weekly.id, saved).apply()
                    assertTrue(restarted.readMobileReminderSnapshot(owner, late, 0, generation) { true }.cancellable.isEmpty())
                    assertFalse(restarted.contains(weekly.id))
                }
            }
        }
    }

    @Test fun restoringAnUnexpiredFirstAlarmDoesNotRequireSwitchingAccounts() {
        val weekly = alarm(weekly = true, due = clock + 100_000L)
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        prefs.edit().putString(weekly.id, weekly.encode()).apply()
        val schedules = mutableListOf<Long>()
        val result =
            rescheduleMobileRemindersAfterBoot(
                prefs,
                clock,
                0,
                3,
                canScheduleExactAlarms = true,
                renewalCheck = { error("not a renewal") },
                scheduler = { _, _, due -> schedules.add(due) },
            )
        assertEquals(listOf(weekly.due), schedules)
        assertEquals(1, result.rescheduledCount)
        val restored = requireNotNull(MobileReminder.decode(weekly.id, requireNotNull(prefs.getString(weekly.id, null))))
        assertEquals(3, restored.boot)
        assertFalse(restored.renewalPending)
    }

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

    @Test fun deliveryAccessForAliveNonWeeklyReminderHonorsUnscheduledTokenCheck() {
        val tempDir = Files.createTempDirectory("hermes-reminder-access").toFile()
        try {
            val device = DeliveryPersistenceTest.Device(tempDir)
            val ctx =
                object : ContextWrapper(device) {
                    override fun getApplicationContext(): Context = this

                    override fun getFilesDir(): File = device.filesDir

                    override fun getSharedPreferences(
                        name: String,
                        mode: Int,
                    ): SharedPreferences = device.getSharedPreferences(name, mode)

                    override fun getSystemService(name: String): Any? = null

                    override fun getSystemServiceName(serviceClass: Class<*>): String? = null
                }
            val url = "https://hermes.invalid".toHttpUrl()
            val client = OkHttpClient()
            val creds =
                object : NativeCredentialStore {
                    override fun read(): NativeCredentials? = null

                    override fun write(credentials: NativeCredentials?) = Unit
                }
            val api = Api(url, client, HermesNativeAuth(url, client, creds))
            val dashboard = DashboardSessions(ctx, createApi = { _, _ -> api })
            val delegateField =
                DashboardSessions::class.java
                    .getDeclaredField("account\$delegate")
                    .apply { isAccessible = true }

            @Suppress("UNCHECKED_CAST")
            val accountState = delegateField.get(dashboard) as MutableState<DashboardAccount?>
            accountState.value =
                DashboardAccount(
                    api,
                    AccountStorageScope.beforeProviders(url, "acct-reminder"),
                    "acct-reminder",
                )

            for (entry in listOf(alarm(weekly = false), timer)) {
                var posted = false
                var retracted = false
                val access = MobileReminderNotifications.deliveryAccess(ctx, dashboard, entry) { false }
                assertEquals(MobileReminderOutcome.Interrupted, access.unavailable())
                assertEquals(
                    MobileReminderOutcome.Interrupted,
                    access.deliver(
                        post = { posted = true },
                        retract = { retracted = true },
                    ),
                )
                assertFalse(posted)
                assertFalse(retracted)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
