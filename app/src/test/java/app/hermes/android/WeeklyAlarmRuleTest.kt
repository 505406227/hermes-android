package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CancellationException

class WeeklyAlarmRuleTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")
    private val before = Instant.parse("2027-01-31T01:00:00Z")
    private val owner = "a".repeat(64)

    private fun monday() =
        JSONObject()
            .put("time", "09:00")
            .put("weekdays", JSONArray(listOf("monday")))
            .put("skip_holidays", true)
            .put("holiday_region", "zh-CN")

    private fun parse(
        args: JSONObject,
        now: Instant = before,
    ) = (parseScopedAlarm(args, now, shanghai)?.action as? MobileScopedAction.AlarmCreate)?.alarm

    private fun plan(
        alarm: MobileAction.Alarm,
        actor: String = owner,
    ) = MobileReminder(
        actor,
        UUID.randomUUID().toString(),
        "提交周报",
        true,
        alarm.whenDue.toEpochMilli(),
        1,
        "rose",
        weekdays = alarm.weekdays,
        localTime = alarm.localTime,
        zoneId = alarm.zoneId,
        skipHolidays = alarm.skipHolidays,
        holidayRegion = alarm.holidayRegion,
    )

    @Test fun weeklyRuleIsPreservedOnDeliveryAndTheHolidayNeverFires() {
        val item = plan(requireNotNull(parse(monday())))
        val first = Instant.parse("2027-02-01T01:00:00Z").toEpochMilli()
        val holiday = Instant.parse("2027-02-08T01:00:00Z").toEpochMilli()
        val following = Instant.parse("2027-02-15T01:00:00Z").toEpochMilli()
        assertEquals(first, item.due)
        assertEquals(following, parse(monday(), Instant.ofEpochMilli(first))?.whenDue?.toEpochMilli())
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        prefs.edit().putString(item.id, item.encode()).apply()
        val scheduled = mutableListOf<Long>()
        val posted = mutableListOf<Long>()

        fun fire(now: Long) =
            synchronized(prefs) {
                val row = requireNotNull(MobileReminder.decode(item.id, requireNotNull(prefs.getString(item.id, null))))
                prefs.consumeDueMobileReminder(
                    row,
                    now,
                    0,
                    1,
                    blocked = { null },
                    schedule = { scheduled.add(it) },
                    cancel = { error("still recurring") },
                    submit = {
                        posted.add(it.due)
                        MobileReminderOutcome.Submitted
                    },
                )
            }

        fire(first)
        fire(holiday)
        assertEquals(listOf(following), scheduled)
        val restored = prefs.readMobileReminderSnapshot(owner, holiday, 0, 1) { true }.active.single()
        for (row in listOf(item, restored)) {
            val receipt = row.result(holiday, 0)
            assertEquals("09:00", receipt.getString("time"))
            assertEquals("monday", receipt.getJSONArray("weekdays").getString(0))
            assertEquals("Asia/Shanghai", receipt.getString("timezone"))
            assertTrue(receipt.getBoolean("skip_holidays"))
            assertEquals("CN", receipt.getString("holiday_region"))
            assertEquals("2027-12-31", receipt.getString("holiday_calendar_through"))
            assertTrue(row.summary(shanghai, holiday, 0).contains("跳过法定节假日"))
        }
        fire(following)
        assertEquals(listOf(first, following), posted)
        assertEquals(Instant.parse("2027-02-22T01:00:00Z").toEpochMilli(), scheduled.last())
    }

    @Test fun acceptsEquivalentWeeklyRulesButNeverLosesAConstraint() {
        val rule = "FREQ=WEEKLY;BYDAY=MO"
        val args = JSONObject().put("time", "09:00").put("rrule", rule).put("timezone", shanghai.id)
        val parsed = requireNotNull(parseScopedAlarm(args, before, ZoneId.of("UTC")))
        val alarm = (parsed.action as MobileScopedAction.AlarmCreate).alarm
        assertTrue(parsed.requestedRecurringReminder)
        assertEquals(setOf("monday"), alarm.weekdays)
        assertEquals(Instant.parse("2027-02-01T01:00:00Z"), alarm.whenDue)
        val defaultRegion = monday().apply { remove("holiday_region") }.put("recurrence", "RRULE:$rule;INTERVAL=1")
        assertEquals("CN", parse(defaultRegion)?.holidayRegion)
        for (bad in listOf(
            "FREQ=DAILY",
            "$rule;INTERVAL=2",
            "$rule;COUNT=3",
            "$rule;BYMONTH=2",
            "$rule;BYDAY=MO",
            "FREQ=WEEKLY;BYDAY=TU",
        )) {
            assertNull(bad, parse(monday().put("rrule", bad)))
        }
        for (bad in listOf(
            JSONObject().put("time", "09:00").put("recurrence", "weekly"),
            JSONObject().put("time", "09:00").put("skip_holidays", true),
            JSONObject().put("time", "09:00").put("frequency", "weekly"),
            monday().put("weekdays", JSONArray()),
            monday().put("weekdays", JSONArray(listOf("monday", "noday"))),
            monday().put("skip_holidays", "yes"),
            monday().put("holiday_region", "ZZ"),
            monday().put("region", "US"),
            monday().put("timezone", "bad-zone"),
        )) {
            assertNull(bad.toString(), parse(bad))
        }
    }

    @Test fun onlyOmittedOptionsUseDeviceDefaults() {
        for (invalid in listOf(JSONObject.NULL, "", " ", 8, false, JSONObject())) {
            assertNull(parse(monday().put("timezone", invalid)))
            assertNull(parse(JSONObject().put("time", "08:00").put("timezone", invalid)))
        }
        for (invalid in listOf(JSONObject.NULL, "", "true", "false", 0, 1, JSONObject())) {
            assertNull(parse(monday().put("system_clock", invalid)))
        }
        for (key in listOf("rrule", "recurrence", "weekdays")) {
            assertNull(parse(JSONObject().put("time", "09:00").put(key, JSONObject.NULL)))
        }
        for (key in listOf("holiday_region", "region")) {
            for (invalid in listOf(JSONObject.NULL, "", "  ", 1, "ZZ")) {
                assertNull(parse(monday().put(key, invalid)))
                assertNull(parse(monday().put("skip_holidays", false).put(key, invalid)))
            }
        }
        assertNull(parse(monday().put("skip_holidays", false).put("region", "US")))
        val utc = monday().put("timezone", "UTC").put("system_clock", true)
        val parsed = requireNotNull(parseScopedAlarm(utc, before, shanghai))
        assertTrue(parsed.requestedSystemReminder)
        assertEquals(Instant.parse("2027-02-01T09:00:00Z"), parse(utc)?.whenDue)
        assertFalse(requireNotNull(parseScopedAlarm(monday().put("system_clock", false), before, shanghai)).requestedSystemReminder)
        assertEquals(shanghai.id, parse(monday())?.zoneId)
    }

    @Test fun cancellationAndFatalErrorsAreNotBadAlarmRequestsOrMissingRenewals() {
        for (failure in listOf(CancellationException(), AssertionError())) {
            val arguments =
                object : JSONObject() {
                    override fun has(key: String?): Boolean = throw failure
                }
            assertThrows(failure.javaClass) { parseScopedAlarm(arguments, before, shanghai) }
            val task = MobileTask("request", "lease", "alarms.create", arguments)
            assertThrows(failure.javaClass) { task.parseScopedAction(before, shanghai) }
            val broken =
                object : Set<String> by setOf("monday") {
                    override fun iterator(): Iterator<String> = throw failure
                }
            val item =
                MobileReminder(
                    owner,
                    UUID.randomUUID().toString(),
                    "周报",
                    true,
                    before.toEpochMilli(),
                    1,
                    weekdays = broken,
                    localTime = "09:00",
                    zoneId = shanghai.id,
                    skipHolidays = true,
                )
            assertThrows(failure.javaClass) { item.nextWeeklyDue(item.due) }
        }
    }

    @Test fun ordinaryAlarmsAndTimersDoNotAcquireHolidayRules() {
        val single = plan(requireNotNull(parse(JSONObject().put("at", "2027-02-08T09:00:00+08:00"))))
        val timer = MobileReminder(owner, UUID.randomUUID().toString(), "倒计时", false, 5000, 1, "rose")
        for (item in listOf(single, timer)) {
            val result = item.result(0, 0)
            for (key in listOf("weekdays", "time", "timezone", "holiday_region", "skip_holidays")) {
                assertFalse(result.has(key))
            }
        }
        val after = Instant.parse("2027-12-27T02:00:00Z")
        assertNull(parse(monday(), after))
        assertNotNull(parse(monday().put("skip_holidays", false), after))
        assertNotNull(parse(monday().put("holiday_region", "US"), after))
        val override =
            DefaultRegionalHolidayCalendar().withOverride(
                "CN",
                HolidayDateOverride(LocalDate.of(2028, 1, 3), HolidayOverrideKind.WORKING_DAY),
            )
        val explicit = nextWeeklyAlarmInstant("09:00", setOf("monday"), after, shanghai, true, "CN", override)
        assertEquals(Instant.parse("2028-01-03T01:00:00Z"), explicit.instant)
    }

    @Test fun endOfAnnualTableLeavesACancellableGroupAtDeliveryOrBoot() {
        val item = plan(requireNotNull(parse(monday(), Instant.parse("2027-12-26T03:00:00Z"))))
        val other = plan(requireNotNull(parse(monday().put("skip_holidays", false), Instant.ofEpochMilli(item.due))), "b".repeat(64))
        for (reboot in listOf(false, true)) {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            prefs
                .edit()
                .putString(item.id, item.encode())
                .putString(other.id, other.encode())
                .apply()
            val alarms = mutableListOf<String>()
            if (!reboot) {
                synchronized(prefs) {
                    prefs.consumeDueMobileReminder(
                        item,
                        item.due,
                        0,
                        1,
                        blocked = { null },
                        schedule = { error("unknown next holiday") },
                        cancel = {},
                        submit = { MobileReminderOutcome.Submitted },
                    )
                }
            }
            rescheduleMobileRemindersAfterBoot(
                prefs,
                item.due + 1,
                0,
                2,
                true,
                scheduler = { id, _, _ -> alarms.add(id) },
                renewalCheck = { { null } },
            )
            assertEquals(listOf(other.id), alarms)

            fun snapshot(actor: String) = prefs.readMobileReminderSnapshot(actor, item.due + 1, 0, 2) { false }
            val paused = snapshot(owner).cancellable.single()
            val receipt = paused.result(item.due + 1, 0)
            assertEquals("paused", receipt.getString("state"))
            assertEquals("holiday_calendar_unavailable", receipt.getString("pause_reason"))
            assertTrue(paused.summary(shanghai, item.due + 1, 0).contains(PAUSED_HOLIDAY_REMINDER))
            assertTrue(prefs.cancelMobileReminder(owner, item.id, ::snapshot, {}) {})
            assertTrue(prefs.contains(other.id))
        }
    }

    @Test fun unsafeLegacyFiltersStayCancellableEvenIfSystemCancellationFails() {
        val item = plan(requireNotNull(parse(monday())))
        val other = plan(requireNotNull(parse(monday().put("skip_holidays", false))))
        val holiday = Instant.parse("2027-02-08T01:00:00Z").toEpochMilli()
        for (orphaned in listOf(false, true)) {
            val raw = JSONObject(item.encode()).put("due", holiday)
            if (orphaned) raw.remove("weekdays") else raw.put("holiday_region", "ZZ")
            val normal = other.weeklyOccurrence(holiday + 1)
            for (path in listOf("boot", "snapshot", "delivery")) {
                val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
                prefs
                    .edit()
                    .putString(item.id, raw.toString())
                    .putString(normal.id, normal.encode())
                    .apply()
                val boot = if (path == "boot") 2 else 1
                val alarms = mutableListOf<String>()
                val cancelled = mutableListOf<String>()

                fun cancel(id: String) {
                    cancelled.add(id)
                    error("System cancellation failed")
                }
                when (path) {
                    "boot" ->
                        rescheduleMobileRemindersAfterBoot(
                            prefs,
                            holiday - 1,
                            0,
                            boot,
                            true,
                            scheduler = { id, _, _ -> alarms.add(id) },
                            cancelExisting = ::cancel,
                        )
                    "delivery" ->
                        synchronized(prefs) {
                            prefs.consumeDueMobileReminder(
                                requireNotNull(MobileReminder.decode(item.id, raw.toString())),
                                holiday,
                                0,
                                boot,
                                blocked = { null },
                                schedule = { error("Unexpected renewal") },
                                cancel = { cancel(item.id) },
                                submit = { error("Unexpected delivery") },
                            )
                        }
                }

                fun snapshot(actor: String) =
                    prefs.readMobileReminderSnapshot(actor, holiday - 1, 0, boot, cancelExpired = ::cancel) { true }
                val rows = snapshot(owner)
                assertEquals(if (path == "boot") listOf(normal.id) else emptyList(), alarms)
                assertEquals(listOf(item.id), cancelled)
                assertEquals(normal.id, rows.active.single().id)
                val paused = rows.cancellable.single { it.id == item.id }
                val receipt = paused.result(holiday, 0)
                assertEquals("paused", receipt.getString("state"))
                if (orphaned) {
                    assertFalse(receipt.has("weekdays"))
                    assertEquals("holiday_rule_incomplete", receipt.getString("pause_reason"))
                    val summary = paused.summary(shanghai, holiday, 0)
                    assertFalse(summary.contains("单次"))
                    assertTrue(summary.contains("09:00"))
                    assertTrue(summary.contains("Asia/Shanghai"))
                    assertTrue(summary.contains("跳过法定节假日（CN）"))
                    assertTrue(summary.contains("2027-12-31"))
                } else {
                    assertEquals("holiday_calendar_unavailable", receipt.getString("pause_reason"))
                }
                assertTrue(prefs.cancelMobileReminder(owner, item.id, ::snapshot, {}) {})
                assertTrue(prefs.contains(other.id))
            }
        }
    }
}
