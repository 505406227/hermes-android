package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

class MobileActionFlowTest {
    private val now = Instant.parse("2026-03-08T06:00:00Z")
    private val zone = ZoneId.of("America/New_York")
    private val calendar = MobileActionScope(WritableCalendar(7, "本地测试", "private"))
    private val reminders = MobileActionScope()
    private val event =
        """{"calendar_id":"opaque","title":"演练","notes":"第一行\n第二行",""" +
            """"start":"2026-03-08T07:00:00Z","end":"2026-03-08T08:00:00Z"}"""

    private fun task(
        operation: String,
        args: String,
        expires: Double = now.epochSecond + 300.0,
        lease: String = "test",
    ) = MobileTask("request", lease, operation, JSONObject(args), expires)

    @Test fun onlyOneCalendarAndAllDisplayedFieldsAreBound() {
        val request = task("calendar.create", event)
        val action = requireNotNull(request.action(calendar.grant, "opaque", now, zone))
        val review = requireNotNull(action.review(calendar, zone, 25_000, null))
        for (text in listOf(
            "本地测试",
            "演练",
            "第一行\n第二行",
            "America/New_York",
            "03:00:00 -04:00",
            "04:00:00 -04:00",
        )) {
            assertTrue(text, text in review.details)
        }
        assertFalse("private" in review.details)
        assertNull(request.action(calendar.grant, null, now, zone))
        assertNull(request.action(calendar.grant, "other", now, zone))
        assertNull(request.action(reminders.grant, null, now, zone))
        for (args in listOf(
            event.replace("07:00:00Z", "08:00:00Z"),
            event.replace("08:00:00Z", "08:00:00"),
            event.replace("演练", "\u202e隐藏"),
            event.replace("演练", "x".repeat(201)),
            JSONObject(event).put("attendees", "elsewhere").toString(),
            event.replace("2026-03-08", "2025-03-08"),
        )) {
            assertNull(task("calendar.create", args).action(calendar.grant, "opaque", now, zone))
        }
    }

    @Test fun noUnexpectedRepetitionAndNoGuessingAcrossClockChanges() {
        fun alarm(
            args: String,
            clock: Instant = now,
        ) = task("alarms.create", args).action(reminders.grant, null, clock, zone)
        assertNull(alarm("""{"time":"02:30"}"""))
        assertNull(alarm("""{"time":"01:30"}""", Instant.parse("2026-11-01T04:00:00Z")))
        assertNull(alarm("""{"time":"10:30","weekdays":["monday"]}"""))
        assertNull(alarm("""{"at":"2026-03-08T16:00:00Z","time":"10:30"}"""))
        assertNull(alarm("""{"at":"2026-03-08T05:00:00Z"}"""))
        assertEquals(
            Instant.parse("2026-03-08T14:30:00Z"),
            (alarm("""{"time":"10:30"}""") as MobileAction.Alarm).whenDue,
        )
        assertEquals(
            Instant.parse("2026-03-09T04:10:00Z"),
            (alarm("""{"time":"00:10"}""") as MobileAction.Alarm).whenDue,
        )
        for (value in listOf("0", "-2", "2.5", "86401", "true", "\"10\"")) {
            assertNull(
                task(
                    "timers.start",
                    """{"duration_seconds":$value}""",
                ).action(reminders.grant, null, now, zone),
            )
        }
        assertNull(task("alarms.list", """{"all":true}""").action(reminders.grant, null, now, zone))
        assertNull(
            task(
                "alarms.cancel",
                """{"id":"system-clock"}""",
            ).action(reminders.grant, null, now, zone),
        )
        assertNull(task("contacts.search", "{}").action(reminders.grant, null, now, zone))
    }

    @Test fun oneShotAlarmReviewsTheNextFutureOccurrenceDuringFallBack() {
        val request = task("alarms.create", """{"time":"01:30"}""")
        for ((at, due, offset) in listOf(
            Triple("05:10", "05:30", "-04:00"),
            Triple("05:30", "06:30", "-05:00"),
            Triple("05:40", "06:30", "-05:00"),
            Triple("06:10", "06:30", "-05:00"),
        )) {
            val clock = Instant.parse("2026-11-01T$at:00Z")
            val parsed = requireNotNull(request.parseScopedAction(clock, zone))
            val alarm = (parsed.action as MobileScopedAction.AlarmCreate).alarm
            assertEquals(at, Instant.parse("2026-11-01T$due:00Z"), alarm.whenDue)
            assertFalse(parsed.requestedRecurringReminder)
            val ambiguity = requireNotNull(parsed.substantiveAmbiguity)
            val review =
                parsed.action.review(
                    zone,
                    25_000,
                    ConfirmationReason.SUBSTANTIVE_AMBIGUITY,
                    ambiguity,
                    null,
                    resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
                )
            assertTrue("2026-11-01 01:30:00 $offset" in review.details)
            assertNull(request.action(reminders.grant, null, clock, zone))
        }
        val last = Instant.parse("2026-11-01T06:30:00Z")
        val tomorrow = requireNotNull(request.parseScopedAction(last, zone))
        assertEquals(Instant.parse("2026-11-02T06:30:00Z"), (tomorrow.action as MobileScopedAction.AlarmCreate).alarm.whenDue)
        assertNull(tomorrow.substantiveAmbiguity)
    }

    @Test fun oneShotAlarmHonorsExplicitOffsetsAndKeepsGapConfirmation() {
        val clock = Instant.parse("2026-11-01T05:40:00Z")
        val past = task("alarms.create", """{"at":"2026-11-01T01:30:00-04:00"}""")
        assertNull(past.parseScopedAction(clock, zone))
        for (at in listOf("2026-11-01T01:30:00-05:00", "2026-11-01T12:15:00+05:45")) {
            val request = task("alarms.create", """{"at":"$at"}""")
            val parsed = requireNotNull(request.parseScopedAction(clock, zone))
            assertNull(parsed.substantiveAmbiguity)
            val due = Instant.parse("2026-11-01T06:30:00Z")
            assertEquals(due, (parsed.action as MobileScopedAction.AlarmCreate).alarm.whenDue)
            assertEquals(due, (request.action(reminders.grant, null, clock, zone) as MobileAction.Alarm).whenDue)
        }
        val gap = requireNotNull(task("alarms.create", """{"time":"02:30"}""").parseScopedAction(now, zone))
        assertEquals(Instant.parse("2026-03-08T07:00:00Z"), (gap.action as MobileScopedAction.AlarmCreate).alarm.whenDue)
        assertFalse(gap.substantiveAmbiguity.isNullOrBlank())
    }

    @Test fun oneShotAlarmUsesTheActualHalfHourOverlapOnLordHowe() {
        val island = ZoneId.of("Australia/Lord_Howe")
        val clock = Instant.parse("2026-04-04T14:50:00Z")
        val request = task("alarms.create", """{"time":"01:45"}""")
        val parsed = requireNotNull(request.parseScopedAction(clock, island))
        val alarm = (parsed.action as MobileScopedAction.AlarmCreate).alarm
        assertEquals(Instant.parse("2026-04-04T15:15:00Z"), alarm.whenDue)
        assertFalse(parsed.substantiveAmbiguity.isNullOrBlank())
        assertNull(request.action(reminders.grant, null, clock, island))
    }

    @Test fun weeklyAlarmUsesTheFirstOccurrenceOnlyAcrossFallBack() {
        val sunday = setOf("sunday")
        val first = nextWeeklyAlarmInstant("01:30", sunday, Instant.parse("2026-11-01T05:10:00Z"), zone)
        assertEquals(Instant.parse("2026-11-01T05:30:00Z"), first.instant)
        assertFalse(first.ambiguity.isNullOrBlank())

        // At 06:10Z the display reads 01:10 again, but this Sunday's 01:30 alarm has already passed.
        for (after in listOf(first.instant, Instant.parse("2026-11-01T06:10:00Z"), Instant.parse("2026-11-01T06:30:00Z"))) {
            val next = nextWeeklyAlarmInstant("01:30", sunday, after, zone)
            assertEquals(after.toString(), Instant.parse("2026-11-08T06:30:00Z"), next.instant)
            assertNull(next.ambiguity)
        }
    }

    @Test fun weeklyAlarmStillResolvesSpringGapAndTheNextSelectedWeekday() {
        val days = setOf("sunday", "monday")
        val gap = nextWeeklyAlarmInstant("02:30", days, now, zone)
        assertEquals(Instant.parse("2026-03-08T07:00:00Z"), gap.instant)
        assertFalse(gap.ambiguity.isNullOrBlank())
        val monday = nextWeeklyAlarmInstant("02:30", days, gap.instant, zone)
        assertEquals(Instant.parse("2026-03-09T06:30:00Z"), monday.instant)
        assertNull(monday.ambiguity)
    }

    @Test fun rebootDuringRepeatedHourArchivesMissedAlarmOnceAndSchedulesOnlyFutureOccurrences() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val id = UUID.randomUUID().toString()
        val missed =
            MobileReminder(
                owner = "a".repeat(64),
                id = id,
                label = "Weekly",
                alarm = true,
                due = Instant.parse("2026-11-01T05:30:00Z").toEpochMilli(),
                boot = 1,
                profile = "lab",
                weekdays = setOf("sunday"),
                localTime = "01:30",
                zoneId = zone.id,
            )
        prefs.edit().putString(id, missed.encode()).apply()
        val restart = Instant.parse("2026-11-01T06:10:00Z").toEpochMilli()
        val next = Instant.parse("2026-11-08T06:30:00Z").toEpochMilli()
        val scheduled = mutableListOf<Long>()

        fun restore() =
            rescheduleMobileRemindersAfterBoot(
                prefs = prefs,
                currentWallMs = restart,
                currentElapsedMs = 15_000L,
                currentBootCount = 2,
                canScheduleExactAlarms = true,
                renewalCheck = { { null } },
                scheduler = { _, _, due -> scheduled.add(due) },
            )

        assertEquals(1, restore().expiredArchivedCount)
        assertEquals(listOf(next), scheduled)
        assertEquals(0, restore().expiredArchivedCount)
        assertEquals(setOf(next), scheduled.toSet())
        val active = requireNotNull(MobileReminder.decode(id, requireNotNull(prefs.getString(id, null))))
        assertEquals(2, active.boot)
        assertEquals(next, active.due)
        val history = MobileReminderHistory(prefs.all, restart).forOwner(missed.owner).single()
        assertEquals(MobileReminderOutcome.Rebooted, history.outcome)
        assertEquals(missed.due, history.dueAt)
    }

    private class FakeDevice : MobileActionDevice {
        var allowed = true
        var attempts = 0
        var executing: () -> Unit = {}
        var existing: String? = null
        var describeFailure: Exception? = null
        val reserved = mutableSetOf<String>()

        override fun permitted() = allowed

        override suspend fun describe(
            action: MobileAction,
            zone: ZoneId,
        ) = describeFailure?.let { throw it } ?: existing

        override suspend fun reserve(task: MobileTask) = reserved.add(task.id)

        override suspend fun execute(
            action: MobileAction,
            zone: ZoneId,
            shown: String?,
            verify: () -> Unit,
        ): JSONObject {
            executing()
            verify()
            attempts++
            return JSONObject().put("created", true)
        }
    }

    private val device = FakeDevice()
    private var elapsed = 0L
    private var currentZone = zone
    private val timer = task("timers.start", """{"duration_seconds":60,"label":"检查"}""")

    private fun flow(confirm: suspend (MobileActionReview) -> Boolean) =
        MobileActionFlow(reminders, device, confirm, { elapsed }, { now }, { currentZone })

    @Test fun foregroundWindowIncludesRegistrationAndCannotResumeAfterLeavingOrRegrant() {
        val grants = PhoneProfileGrants()
        grants.retain(listOf("a", "b"))
        var sameChat = true
        val access = grants.capture("a")
        val first = MobileActionWindow(access, 10_000L) { sameChat }
        assertEquals(290_000L, first.remaining(20_000L))
        assertEquals(1L, first.remaining(309_999L))
        assertEquals(0L, first.remaining(310_000L))
        assertEquals(0L, first.remaining(20_000L))
        val second = MobileActionWindow(access, 10_000L) { sameChat }
        sameChat = false
        assertEquals(0L, second.remaining(10_010L))
        sameChat = true
        assertEquals(0L, second.remaining(10_011L))
        val third = MobileActionWindow(access, 10_000L) { sameChat }
        grants.retain(listOf("b"))
        grants.retain(listOf("a", "b"))
        assertEquals(0L, third.remaining(10_012L))
        val last = MobileActionWindow(grants.capture("a"), 10_013L) { true }
        assertEquals(300_000L, last.remaining(10_013L))
        last.close()
        assertEquals(0L, last.remaining(10_014L))
    }

    @Test fun discoveryNoticeNeverClaimsToolFoundOrEnforcesThirtySecondWait() {
        val grant = MobileActionWindow(PhoneProfileAccess(), 10_000L) { true }
        val registered = 28_400L
        assertEquals(251_600L, grant.remaining(registered + 30_000))
        val connecting = mobileDiscoveryNotice(persistentRegistration = false, receiverReady = false)
        val tempReady = mobileDiscoveryNotice(persistentRegistration = false, receiverReady = true)
        val persistentReady = mobileDiscoveryNotice(persistentRegistration = true, receiverReady = true)
        assertTrue(connecting.contains("连接"))
        assertTrue(tempReady.contains("已登记"))
        assertTrue(persistentReady.contains("持续登记"))
        for (notice in listOf(connecting, tempReady, persistentReady)) {
            assertFalse("30 秒" in notice)
            assertFalse("等待服务更新工具列表" in notice)
            assertFalse("手动发送" in notice)
            assertFalse("已就绪" in notice)
        }
    }

    @Test fun aLateApprovalCannotOutliveTheRemainingForegroundSeconds() =
        runBlocking {
            elapsed = 297_000L
            val processor =
                MobileActionFlow(
                    reminders,
                    device,
                    confirm = {
                        assertEquals(300_000L, it.deadline)
                        elapsed = it.deadline
                        true
                    },
                    millis = { elapsed },
                    now = { now },
                    zone = { zone },
                    expires = 300_000L,
                )
            val result = processor.process(timer, null, elapsed, {}) { error("expired") }
            assertEquals("unavailable", result.getString("status"))
            assertEquals(0, device.attempts)
            assertTrue(device.reserved.isEmpty())
        }

    @Test fun reviewThenRecheckAndNeverStartTheSameTimerTwice() =
        runBlocking {
            var consented = false
            val processor =
                flow {
                    assertTrue("检查" in it.details && "60 秒" in it.details && zone.id in it.details)
                    assertEquals(25_000, it.deadline)
                    consented = true
                    true
                }
            val result =
                processor.process(timer, null, 0, {}) {
                    check(
                        consented && device.reserved.isEmpty(),
                    )
                }
            assertEquals("succeeded", result.get("status"))
            val retry = task(timer.operation, timer.arguments.toString(), lease = "rotated")
            val binding = MobileBinding("device", "s".repeat(40))
            assertEquals(binding.effectKey("bot", timer), binding.effectKey("bot", retry))
            assertTrue(binding.effectKey("other", timer) != binding.effectKey("bot", timer))
            assertEquals("unavailable", processor.process(retry, null, 0, {}) {}.get("status"))
            assertEquals(1, device.attempts)
        }

    @Test fun busyRangeReportsItsCurrentCapacityWithoutClaimingAPartialResult() {
        val intervals = List(51) { CalendarInterval(it * 2L, it * 2L + 1) }
        val range = MobileRange(0, 200, zone)
        val within = range.answer(intervals.take(50))
        assertEquals(50, within.getJSONObject("data").getJSONArray("busy").length())
        val exceeded = range.answer(intervals)
        assertEquals("unavailable", exceeded.getString("status"))
        assertEquals("合并后的忙闲区间超过本机当前可返回的 50 段", exceeded.getString("error"))
        assertFalse(exceeded.has("data"))
    }

    @Test fun unknownOutcomeIsReportedAndAnExistingReservationStillPreventsAnotherWrite() =
        runBlocking {
            device.executing = { error("device state unknown") }
            val processor = flow { true }
            val outcome = processor.process(timer, null, 0, {}) {}
            assertEquals("failed", outcome.getString("status"))
            assertEquals("操作结果未确认，设备上可能已有变化", outcome.getString("error"))
            assertFalse(outcome.has("data"))
            val duplicate = processor.process(timer, null, 0, {}) {}
            assertEquals("unavailable", duplicate.getString("status"))
            assertEquals("此请求已处理或结果待核对，未重复执行", duplicate.getString("error"))
            assertEquals(0, device.attempts)
        }

    @Test fun expiredDeniedUnauthorizedOrChangedRequestsNeverReachMutation() =
        runBlocking {
            val expired =
                task(timer.operation, timer.arguments.toString(), expires = now.epochSecond.toDouble())
            assertEquals(
                "unavailable",
                flow {
                    error("expired")
                }.process(expired, null, 0, {}) {}.get("status"),
            )
            assertEquals(
                "unavailable",
                flow {
                    false
                }.process(timer, null, 0, {}) { error("denied") }.get("status"),
            )
            assertEquals(
                "unavailable",
                flow {
                    elapsed = 25_000
                    true
                }.process(timer, null, 0, {}) {}.get("status"),
            )
            elapsed = 0
            assertEquals(
                "unavailable",
                flow {
                    device.allowed = false
                    true
                }.process(timer, null, 0, {}) {}.get("status"),
            )
            device.allowed = true
            assertEquals(
                "unavailable",
                flow {
                    currentZone = ZoneId.of("UTC")
                    true
                }.process(timer, null, 0, {}) {}.get("status"),
            )
            currentZone = zone
            assertTrue(
                runCatching {
                    flow { true }.process(timer, null, 0, {}) { error("wrong bot") }
                }.isFailure,
            )
            assertTrue(
                runCatching {
                    flow { true }.process(timer, null, 0, {}) { throw CancellationException("locked") }
                }.exceptionOrNull() is CancellationException,
            )
            assertTrue(device.reserved.isEmpty())
            assertEquals(0, device.attempts)
        }

    @Test fun lostPermissionOrUnconfirmedDeviceResultNeverClaimsSuccess() =
        runBlocking {
            device.executing = { device.allowed = false }
            val result = flow { true }.process(timer, null, 0, {}) {}
            assertEquals("failed", result.get("status"))
            assertFalse(result.has("data"))
            assertEquals(0, device.attempts)
            assertEquals(setOf("request"), device.reserved)
        }

    @Test fun cancellationNeedsAnOwnedEntryAndListRequiresAnExplicitReview() =
        runBlocking {
            val id = UUID.randomUUID().toString()
            val cancel = task("alarms.cancel", """{"id":"$id"}""")
            assertEquals(
                "unavailable",
                flow {
                    error("foreign")
                }.process(cancel, null, 0, {}) {}.get("status"),
            )
            device.existing = "检查 · $id"
            val list = task("alarms.list", "{}")
            assertEquals(
                "unavailable",
                flow {
                    check(id in it.details)
                    false
                }.process(list, null, 0, {}) {}.get("status"),
            )
            assertTrue(device.reserved.isEmpty())
            assertEquals(
                "succeeded",
                flow {
                    id in it.details
                }.process(cancel, null, 0, {}) {}.get("status"),
            )
        }

    @Test fun anUnreadableReminderPreviewDoesNotAskForConsentOrClaimAnEmptyList() =
        runBlocking {
            device.describeFailure = PreWriteRefusalException(REMINDER_CHECK_UNAVAILABLE)
            val id = UUID.randomUUID().toString()
            for (request in listOf(task("alarms.list", "{}"), task("alarms.cancel", """{"id":"$id"}"""))) {
                val result = flow { error("no preview") }.process(request, null, 0, {}) { error("unavailable") }
                assertEquals("unavailable", result.getString("status"))
                assertEquals(REMINDER_CHECK_UNAVAILABLE, result.getString("error"))
            }
            assertTrue(device.reserved.isEmpty())
            assertEquals(0, device.attempts)
        }

    @Test fun appReminderStorageSurvivesProcessDeathButDoesNotReviveAfterBoot() {
        val id = UUID.randomUUID().toString()
        val timer = MobileReminder("a".repeat(64), id, "测试", false, 20_000, 2)
        val restored = requireNotNull(MobileReminder.decode(id, timer.encode()))
        assertTrue(restored.pending(11_000_000, 10_000, 2))
        assertFalse(restored.pending(11_000_000, 10_000, 3))
        assertFalse(restored.pending(11_000_000, 20_000, 2))
        assertEquals(11_010_000, restored.atMillis(11_000_000, 10_000))
        assertEquals("app_notification", restored.result(11_000_000, 10_000).get("delivery"))
        assertNull(MobileReminder.decode(UUID.randomUUID().toString(), timer.encode()))
        assertNull(MobileReminder.decode(id, timer.encode().replace("测试", "")))
    }

    @Test fun describeSnapshotReadsOnceAndLegacyPathCatchesRefusalFromSnapshot() =
        runBlocking {
            var describeCalls = 0
            var weekdayCalls = 0
            var snapshotCalls = 0
            val snapshotDevice =
                object : MobileActionDevice {
                    override fun permitted() = true

                    override suspend fun describe(
                        action: MobileAction,
                        zone: ZoneId,
                    ): String? {
                        describeCalls++
                        return "stale summary"
                    }

                    override suspend fun describeWeekdays(action: MobileAction): List<String> {
                        weekdayCalls++
                        return emptyList()
                    }

                    override suspend fun describeSnapshot(
                        action: MobileAction,
                        zone: ZoneId,
                    ): MobileActionDescription {
                        snapshotCalls++
                        return MobileActionDescription("weekly summary", listOf("mon", "wed"))
                    }

                    override suspend fun reserve(task: MobileTask) = true

                    override suspend fun execute(
                        action: MobileAction,
                        zone: ZoneId,
                        shown: String?,
                        verify: () -> Unit,
                    ) = JSONObject().put("cancelled", true)
                }
            val id = UUID.randomUUID().toString()
            val cancel = task("alarms.cancel", """{"id":"$id"}""")
            var reviewTitle: String? = null
            var reviewDetails: String? = null
            val okFlow =
                MobileActionFlow(
                    reminders,
                    snapshotDevice,
                    {
                        reviewTitle = it.title
                        reviewDetails = it.details
                        false
                    },
                    { elapsed },
                    { now },
                    { currentZone },
                )
            val cancelled = okFlow.process(cancel, null, 0, {}) {}
            assertEquals("unavailable", cancelled.getString("status"))
            assertEquals(1, snapshotCalls)
            assertEquals(0, describeCalls)
            assertEquals(0, weekdayCalls)
            assertEquals("取消整组重复提醒？", reviewTitle)
            assertEquals("weekly summary", reviewDetails)

            val refusalDevice =
                object : MobileActionDevice {
                    override fun permitted() = true

                    override suspend fun describe(
                        action: MobileAction,
                        zone: ZoneId,
                    ): String? = "summary"

                    override suspend fun describeWeekdays(action: MobileAction): List<String> =
                        throw PreWriteRefusalException(REMINDER_CHECK_UNAVAILABLE)

                    override suspend fun reserve(task: MobileTask) = false

                    override suspend fun execute(
                        action: MobileAction,
                        zone: ZoneId,
                        shown: String?,
                        verify: () -> Unit,
                    ) = JSONObject()
                }
            val refusalFlow =
                MobileActionFlow(
                    reminders,
                    refusalDevice,
                    { error("no prompt") },
                    { elapsed },
                    { now },
                    { currentZone },
                )
            val refused = refusalFlow.process(cancel, null, 0, {}) { error("unavailable") }
            assertEquals("unavailable", refused.getString("status"))
            assertEquals(REMINDER_CHECK_UNAVAILABLE, refused.getString("error"))
        }

    @Test fun parseScopedActionTrimsAlarmCancelIdToMatchExecution() {
        val id = UUID.randomUUID().toString()
        val parsed =
            requireNotNull(
                task("alarms.cancel", """{"id":"  $id  "}""").parseScopedAction(now, zone),
            )
        val cancel = parsed.action as MobileScopedAction.AlarmCancel
        assertEquals(id, cancel.id)
    }

    @Test fun hasNoBlockingMobileModalAndNoticeGuardRespectEveryFlag() {
        assertTrue(
            hasNoBlockingMobileModal(
                paletteVisible = false,
                hasReview = false,
                hasStopRequest = false,
                showResults = false,
                hasOpenResult = false,
            ),
        )
        assertFalse(hasNoBlockingMobileModal(true, false, false, false, false))
        assertFalse(hasNoBlockingMobileModal(false, true, false, false, false))
        assertFalse(hasNoBlockingMobileModal(false, false, true, false, false))
        assertFalse(hasNoBlockingMobileModal(false, false, false, true, false))
        assertFalse(hasNoBlockingMobileModal(false, false, false, false, true))

        @OptIn(ExperimentalCoroutinesApi::class)
        run {
            Dispatchers.setMain(UnconfinedTestDispatcher())
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val state = ChatState(ComposerDraftStore(prefs))
            try {
                state.logged = false
                showMobileActionNoticeIfLogged(state, "不应显示")
                assertNull(state.hint)

                state.logged = true
                showMobileActionNoticeIfLogged(state, "已切换会话")
                assertEquals("已切换会话", state.hint)
            } finally {
                state.appScope.cancel()
                Dispatchers.resetMain()
            }
        }
    }
}
