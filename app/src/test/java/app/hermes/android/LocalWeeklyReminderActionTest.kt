package app.hermes.android

import app.hermes.android.gateway.LocalCalendarBridgeProtocol
import app.hermes.android.gateway.LocalCalendarConfirmationRequest
import app.hermes.android.gateway.LocalCalendarConfirmationResult
import app.hermes.android.gateway.LocalCalendarConfirmer
import app.hermes.android.gateway.LocalCalendarOwnership
import app.hermes.android.gateway.LocalCalendarResponse
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class LocalWeeklyReminderActionTest {
    private class Fixture :
        MobileAlarmRequestHandler,
        LocalCalendarConfirmer {
        val subject = MobileGrantSubject("http://127.0.0.1", "account", "phone", "planner")
        val owner = LocalCalendarOwnership(subject, "session", "run", "call", "key", WeeklyReminderProtocol.CHANNEL)
        var now = Instant.parse("2025-12-31T12:00:00Z").toEpochMilli()
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
        val coordinator = MobileExecutionCoordinator(store) { now }
        var registration: RegisteredReminderDevice? = RegisteredReminderDevice(subject, 1)
        var foreground = true
        var unlocked = true
        var cancelled = false
        var permission = true
        var language = HermesLocale.ZH_CN
        var approve = true
        var duringPrompt: () -> Unit = {}
        var beforeSchedule: () -> Unit = {}
        var zoneId: ZoneId = ZoneId.of("Asia/Shanghai")
        var duringSchedule: () -> Unit = {}
        var afterSchedule: () -> Unit = {}
        var prompt: LocalCalendarConfirmationRequest? = null
        var writes = 0
        var alarm: MobileAction.Alarm? = null
        val receipt = JSONObject().put("id", "scheduled")
        val arguments =
            JSONObject()
                .put("label", "例会")
                .put("time", "09:00")
                .put("weekdays", JSONArray().put("thursday"))
                .put("skip_holidays", true)
                .put("holiday_region", "CN")
        val grant =
            MobileCapabilityGrant(
                subject = subject,
                capability = MobileCapability.REMINDERS,
                allowedOperations = setOf(MobileOperationType.CREATE),
                dataScope = MobileDataScope(allowRecurringReminders = true),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = now,
            )
        val action =
            LocalWeeklyReminderAction(
                store = store,
                registration = { registration },
                alarms = {
                    assertEquals(subject, it)
                    this
                },
                inForeground = { foreground },
                unlocked = { unlocked },
                locale = { language },
                confirmer = this,
                now = { now },
                zone = { zoneId },
                context = TestXmlResources.multiLocaleContext { language },
            )

        suspend fun execute(
            asOwner: LocalCalendarOwnership = owner,
            captured: WeeklyReminderAccess =
                action.access()
                    ?: WeeklyReminderAccess(subject, 1L, 0L, null, GrantTransferGeneration("", 0L, 0L), setOf(grant.grantId)),
        ): LocalCalendarResponse =
            action.create(captured, asOwner, arguments, { cancelled }) { writes++ }.also {
                assertEquals(0, coordinator.activeCount())
            }

        override suspend fun confirm(
            request: LocalCalendarConfirmationRequest,
            isCancelled: () -> Boolean,
        ): LocalCalendarConfirmationResult {
            assertFalse(isCancelled())
            prompt = request
            duringPrompt()
            return LocalCalendarConfirmationResult(approve, reasonCode = if (approve) null else "user_cancelled")
        }

        override fun createAlarm(
            action: MobileAction.Alarm,
            verify: () -> Unit,
        ): JSONObject {
            beforeSchedule()
            verify()
            duringSchedule()
            verify()
            verify()
            alarm = action
            afterSchedule()
            return receipt
        }

        override fun permitted() = permission

        override fun createAlarm(action: MobileAction.Alarm): JSONObject = error("Missing write guard")

        override fun listAlarms(): JSONObject = error("Unexpected read")

        override fun startTimer(action: MobileAction.Timer): JSONObject = error("Unexpected timer")

        override fun cancelAlarm(id: String): JSONObject = error("Unexpected cancellation")
    }

    @Test
    fun authorizedWeeklyNotificationSkipsNewYearWithoutAnotherPrompt() =
        runTest {
            with(Fixture()) {
                store.upsert(grant)
                assertEquals(subject, action.access()?.subject)
                val result = execute()
                assertSame(receipt, result.body)
                assertTrue(result.committed)
                assertFalse(result.onceConsumedBySelf)
                assertEquals(Instant.parse("2026-01-08T01:00:00Z"), alarm?.whenDue)
                assertNull(prompt)
                assertEquals(1, writes)
                val entry = coordinator.entriesFor(subject).single()
                assertEquals(MobileExecutionStatus.SUCCEEDED, entry.status)
                assertEquals("alarms.create", entry.actionName)
                assertFalse(entry.scopeSummary.contains("例会"))
            }
        }

    @Test
    fun aReplacementGrantForTheSamePhoneCannotBeUsedByAnEarlierCall() =
        runTest {
            with(Fixture()) {
                store.upsert(grant)
                val previous = checkNotNull(action.access())
                coordinator.revokeCapability(subject, MobileCapability.REMINDERS)
                val next = grant.copy(grantId = "replacement", duration = MobileGrantDuration.ONCE)
                store.upsert(next)
                assertEquals("authorization_revoked", execute(captured = previous).body.getString("code"))
                val current = checkNotNull(action.access())
                assertEquals(setOf(next.grantId), current.grantIds)
                assertFalse(execute(captured = current.copy(grantIds = previous.grantIds)).committed)
                assertFalse(store.grantById(subject, next.grantId)?.isConsumed == true)
                assertEquals(0, writes)
                assertTrue(execute().committed)
                assertEquals(1, writes)
            }
        }

    @Test
    fun onceIsConsumedOnlyForApprovedWriteNotForDeclineOrEachPlatformCheck() =
        runTest {
            with(Fixture()) {
                store.upsert(grant.copy(duration = MobileGrantDuration.ONCE, confirmationMode = MobileConfirmationMode.ALWAYS_ASK))
                approve = false
                assertEquals("user_cancelled", execute().body.getString("code"))
                assertEquals(0, writes)
                assertEquals(subject, action.access()?.subject)
                val review = requireNotNull(prompt)
                assertEquals(owner, review.ownership)
                assertEquals(MobileCapability.REMINDERS, review.requireConfirmation.grant?.capability)
                assertTrue(listOf("例会", "周四", "09:00", "CN", "法定节假日", "本应用通知").all { it in review.review.details })
                approve = true
                val result = execute()
                assertTrue(result.committed && result.onceConsumedBySelf)
                assertNull(action.access())
                assertFalse(execute().committed)
                assertEquals(1, writes)
            }
        }

    @Test
    fun onlyCurrentDeviceAndAnApplicableReminderGrantExposeTheAction() =
        runTest {
            with(Fixture()) {
                assertNull(action.access())
                for (invalid in listOf(
                    grant.copy(capability = MobileCapability.CALENDAR),
                    grant.copy(allowedOperations = setOf(MobileOperationType.READ)),
                    grant.copy(dataScope = MobileDataScope()),
                    grant.copy(dataScope = grant.dataScope.copy(extraConstraints = mapOf("scope" to "other"))),
                    grant.copy(dataScope = grant.dataScope.copy(allReminders = false, reminderListIds = setOf("work"))),
                    grant.copy(duration = MobileGrantDuration.TIMED_CUSTOM, createdAtWallMs = now - 100, expiresAtWallMs = now),
                    grant.copy(duration = MobileGrantDuration.DENY),
                )) {
                    store.upsert(invalid)
                    assertNull(action.access())
                    assertFalse(execute().committed)
                }
                store.upsert(grant)
                assertFalse(execute(owner.copy(subject = subject.copy(botProfile = "other"))).committed)
                assertFalse(execute(owner.copy(channel = LocalCalendarBridgeProtocol.CHANNEL)).committed)
                registration = null
                assertNull(action.access())
                assertFalse(execute().committed)
                assertNull(prompt)
                assertEquals(0, writes)
            }
        }

    @Test
    fun confirmationCannotOverrideChangedAuthorizationStopOrAbsoluteDeadline() =
        runTest {
            val changes =
                listOf<Fixture.() -> Unit>(
                    { cancelled = true },
                    { registration = null },
                    { registration = RegisteredReminderDevice(subject, 2) },
                    { store.bumpSessionEpoch(subject) },
                    { coordinator.stopExecution(coordinator.activeEntriesFor(subject).single().entryId) },
                    { coordinator.revokeCapability(subject, MobileCapability.REMINDERS) },
                    { unlocked = false },
                    { foreground = false },
                    { permission = false },
                    { now += 165_000L },
                )
            for (change in changes) {
                with(Fixture()) {
                    store.upsert(grant.copy(duration = MobileGrantDuration.ONCE, confirmationMode = MobileConfirmationMode.ALWAYS_ASK))
                    duringPrompt = { change() }
                    assertFalse(execute().committed)
                    assertTrue(prompt != null)
                    assertEquals(0, writes)
                    assertFalse(store.grantById(subject, grant.grantId)?.isConsumed == true)
                }
            }
        }

    @Test
    fun nonweeklyAndSystemClockRequestsNeverReachTheHandler() =
        runTest {
            with(Fixture()) {
                store.upsert(grant)
                arguments.put("system_clock", true)
                assertEquals("invalid_request", execute().body.getString("code"))
                arguments.remove("system_clock")
                arguments.remove("weekdays")
                assertEquals("invalid_request", execute().body.getString("code"))
                assertEquals(0, writes)
                assertNull(prompt)
            }
        }

    @Test
    fun sessionLimitsCanNarrowTheGrantAndRequireForegroundReview() =
        runTest {
            with(Fixture()) {
                store.upsert(grant)
                val cap =
                    MobileSessionScopeCap(allowedOperations = setOf("alarms.list"), allowedCapabilities = setOf(MobileCapability.REMINDERS))
                store.activateSessionScopeCap(subject, cap)
                assertNull(action.access())
                assertFalse(execute().committed)
                store.activateSessionScopeCap(subject, cap.copy(allowedOperations = setOf("alarms.create")))
                assertTrue(execute().committed)
                assertTrue(prompt != null)
                assertEquals(1, writes)
            }
        }

    @Test
    fun backgroundAndLockedRequireExplicitGrantAndSystemPermissionStillApplies() =
        runTest {
            with(Fixture()) {
                store.upsert(grant)
                foreground = false
                unlocked = false
                assertFalse(execute().committed)
                store.upsert(grant.copy(allowBackground = true))
                assertFalse(execute().committed)
                store.upsert(grant.copy(allowBackground = true, allowScreenLocked = true))
                permission = false
                assertEquals("permission_required", execute().body.getString("code"))
                permission = true
                assertTrue(execute().committed)
                assertEquals(1, writes)
                assertNull(prompt)
            }
        }

    @Test
    fun localApprovalAndHistoryUseTheAppLanguageWhileErrorsStayEnglish() =
        runTest {
            val days = mapOf(HermesLocale.ZH_CN to "周四", HermesLocale.EN to "Thursday", HermesLocale.AR to "الخميس")
            for ((locale, day) in days) {
                with(Fixture()) {
                    language = locale
                    arguments.put("label", "Team sync")
                    store.upsert(grant.copy(confirmationMode = MobileConfirmationMode.ALWAYS_ASK))
                    approve = false
                    val refusal = execute()
                    assertEquals("user_cancelled", refusal.body.getString("code"))
                    assertEquals("The user declined to create the reminder.", refusal.body.getString("error"))
                    val approval = requireNotNull(prompt)
                    val details = approval.review.details
                    val year = if (locale == HermesLocale.AR) "٢٠٢٧" else "2027"
                    assertTrue(listOf(day, "Team sync", "2026-01-08", "09:00", "Asia/Shanghai", "CN", year).all { it in details })
                    if (locale == HermesLocale.AR) assertTrue("\u2068Team sync\u2069" in details)
                    val denied = coordinator.entriesFor(subject).single()
                    val localText =
                        details + approval.requireConfirmation.detail + approval.review.title + denied.error + denied.scopeSummary
                    if (locale != HermesLocale.ZH_CN) assertFalse(localText.any { it in '\u4e00'..'\u9fff' })
                    assertFalse("Team sync" in denied.scopeSummary)
                    approve = true
                    assertTrue(execute().committed)
                    val created = coordinator.entriesFor(subject).single { it.status == MobileExecutionStatus.SUCCEEDED }
                    val expected =
                        when (locale) {
                            HermesLocale.ZH_CN -> "已创建"
                            HermesLocale.AR -> "تم إنشاء"
                            else -> "created"
                        }
                    assertTrue(expected in created.summary)
                    assertFalse("Team sync" in created.summary)
                }
            }
        }

    @Test
    fun clockChangesShowTheActualFirstOccurrenceAndDoNotScheduleWithoutApproval() =
        runTest {
            for ((start, requested, expected) in listOf(
                Triple("2026-03-07T17:00:00Z", "02:30", "03:00:00 -04:00"),
                Triple("2026-10-31T16:00:00Z", "01:30", "01:30:00 -04:00"),
            )) {
                with(Fixture()) {
                    language = HermesLocale.EN
                    now = Instant.parse(start).toEpochMilli()
                    zoneId = ZoneId.of("America/New_York")
                    arguments
                        .put("label", "Morning")
                        .put("weekdays", JSONArray().put("sunday"))
                        .put("time", requested)
                        .put("skip_holidays", false)
                        .remove("holiday_region")
                    store.upsert(grant)
                    approve = false
                    assertEquals("user_cancelled", execute().body.getString("code"))
                    val review = requireNotNull(prompt).review
                    assertEquals(ConfirmationReason.SUBSTANTIVE_AMBIGUITY, review.reason)
                    assertTrue(expected in review.details && requested in review.details)
                    assertTrue("Check the first reminder time" in review.details)
                    assertEquals(0, writes)
                }
            }
        }

    @Test
    fun schedulingRefusalsAreTypedAndPreserveOneTimeAccessBeforeWriting() =
        runTest {
            val cases =
                mapOf(
                    ReminderRefusal.CAPACITY to "capacity_reached",
                    ReminderRefusal.PERMISSION to "permission_required",
                    ReminderRefusal.STALE to "stale_schedule",
                    ReminderRefusal.INVALID_RULE to "invalid_request",
                    ReminderRefusal.UNAVAILABLE to "check_unavailable",
                )
            for ((reason, code) in cases) {
                with(Fixture()) {
                    store.upsert(grant.copy(duration = MobileGrantDuration.ONCE))
                    beforeSchedule = {
                        if (reason == ReminderRefusal.CAPACITY) {
                            val full = List(32) { MobileReminder("owner", it.toString(), "busy", true, now + 1000, 1) }
                            MobileReminderSnapshot(active = full).requireCapacity()
                        } else {
                            throw ReminderScheduleRefused(reason)
                        }
                    }
                    val response = execute()
                    assertEquals(code, response.body.getString("code"))
                    assertTrue(response.body.getString("error").all { it.code in 32..126 })
                    assertFalse(response.committed || response.onceConsumedBySelf)
                    assertEquals(0, writes)
                    assertTrue(action.access() != null)
                }
            }
            with(Fixture()) {
                store.upsert(grant)
                beforeSchedule = { throw PreWriteRefusalException(ReminderRefusal.CAPACITY.detail) }
                assertEquals("check_unavailable", execute().body.getString("code"))
                assertEquals(0, writes)
            }
        }

    @Test
    fun aStaleApprovalIsDefiniteButAnExceptionAfterTheWriteGuardIsNot() =
        runTest {
            with(Fixture()) {
                store.upsert(grant.copy(confirmationMode = MobileConfirmationMode.ALWAYS_ASK))
                duringPrompt = { zoneId = ZoneId.of("UTC") }
                assertEquals("stale_schedule", execute().body.getString("code"))
                assertEquals(0, writes)
            }
            with(Fixture()) {
                language = HermesLocale.AR
                store.upsert(grant.copy(duration = MobileGrantDuration.ONCE))
                duringSchedule = { throw ReminderScheduleRefused(ReminderRefusal.PERMISSION) }
                val result = execute()
                assertEquals("outcome_unknown", result.body.getString("code"))
                assertTrue(result.onceConsumedBySelf)
                assertTrue("Could not confirm" in result.body.getString("error"))
                assertTrue("تعذّر تأكيد" in requireNotNull(coordinator.entriesFor(subject).single().error))
                assertEquals(1, writes)
            }
        }

    @Test
    fun stoppingDuringThePlatformWriteKeepsTheActualLocalOutcome() =
        runTest {
            for (revoked in listOf(false, true)) {
                with(Fixture()) {
                    store.upsert(grant)
                    afterSchedule = {
                        if (revoked) {
                            coordinator.revokeCapability(subject, MobileCapability.REMINDERS)
                        } else {
                            coordinator.stopExecution(coordinator.activeEntriesFor(subject).single().entryId)
                        }
                    }
                    assertTrue(execute().committed)
                    val entry = coordinator.entriesFor(subject).single()
                    val expected = if (revoked) MobileExecutionStatus.CANCELLED_BY_REVOCATION else MobileExecutionStatus.CANCELLED_BY_USER
                    assertEquals(expected, entry.status)
                    assertTrue(entry.summary.contains("已创建"))
                    assertNull(entry.error)
                    assertEquals(1, writes)
                }
            }
            with(Fixture()) {
                store.upsert(grant)
                duringSchedule = { coordinator.stopExecution(coordinator.activeEntriesFor(subject).single().entryId) }
                assertEquals("outcome_unknown", execute().body.getString("code"))
                val entry = coordinator.entriesFor(subject).single()
                assertEquals(MobileExecutionStatus.CANCELLED_BY_USER, entry.status)
                assertTrue(entry.summary.contains("未能确认"))
                assertNull(entry.error)
                assertNull(alarm)
            }
        }

    @Test
    fun stopBeforeWriteDuringSchedulingAndAfterConfirmedSchedulingRemainDistinct() =
        runTest {
            with(Fixture()) {
                store.upsert(grant)
                cancelled = true
                assertEquals("cancelled", execute().body.getString("code"))
                assertEquals(0, writes)
                cancelled = false
                duringSchedule = { cancelled = true }
                assertEquals("outcome_unknown", execute().body.getString("code"))
                assertNull(alarm)
                assertEquals(1, writes)
            }
            with(Fixture()) {
                store.upsert(grant)
                afterSchedule = { cancelled = true }
                assertTrue(execute().committed)
                assertEquals(1, writes)
            }
        }
}
