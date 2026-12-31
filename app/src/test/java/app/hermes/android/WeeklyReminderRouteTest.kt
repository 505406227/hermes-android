package app.hermes.android

import app.hermes.android.gateway.InMemoryLocalCalendarReceiptStorage
import app.hermes.android.gateway.LocalCalendarOwnership
import app.hermes.android.gateway.LocalCalendarReceiptStorage
import app.hermes.android.gateway.LocalCalendarResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class WeeklyReminderRouteTest {
    private val enrolled = MobileGrantSubject("https://example.invalid", "local-account", "phone-a", "rose")
    private val task = PhoneCallScope("chat", "epoch-one", NativeAdmission("admitted", 1L))
    private val receipts = InMemoryLocalCalendarReceiptStorage()
    private val arguments =
        JSONObject()
            .put("time", "09:00")
            .put("label", "private weekly note")
            .put("weekdays", JSONArray().put("monday").put("tuesday"))
            .put("skip_holidays", true)
            .put("holiday_region", "CN")
    private val envelope =
        JSONObject()
            .put("channel", "LOCAL_WEEKLY_REMINDER")
            .put("call_id", "call-one")
            .put("idempotency_key", "b".repeat(64))
            .put("request", arguments)

    private val snapshot = WeeklyReminderAccess(enrolled, 1L, 2L, null, GrantTransferGeneration("", 3L, 4L), setOf("initial"))
    private var current: WeeklyReminderAccess? = snapshot
    private var writes = 0
    private var handler: suspend (JSONObject, () -> Unit) -> LocalCalendarResponse = ::write
    private val executor =
        object : WeeklyReminderExecutor {
            override fun access() = current

            override suspend fun create(
                access: WeeklyReminderAccess,
                owner: LocalCalendarOwnership,
                request: JSONObject,
                isCancelled: () -> Boolean,
                beforeWrite: () -> Unit,
            ): LocalCalendarResponse {
                assertEquals(snapshot, access)
                assertTrue(enrolled.matches(owner.subject))
                assertEquals(task.session, owner.sessionId)
                assertEquals(task.run.id, owner.taskId)
                assertEquals(WeeklyReminderProtocol.CHANNEL, owner.channel)
                return handler(request, beforeWrite)
            }
        }

    private fun route(store: LocalCalendarReceiptStorage = receipts) =
        WeeklyReminderRoute(executor, weeklyReminderLedger(store), { true }, { true })

    private fun write(
        request: JSONObject,
        beforeWrite: () -> Unit,
    ): LocalCalendarResponse {
        val now = Instant.parse("2027-01-31T00:00:00Z")
        val plan = requireNotNull(parseScopedAlarm(request, now, ZoneId.of("Asia/Shanghai")))
        val alarm = (plan.action as MobileScopedAction.AlarmCreate).alarm
        val reminder =
            MobileReminder(
                owner = "b".repeat(64),
                id = "dc511ce3-56ea-4559-960f-e8fe087fc5ea",
                label = alarm.label,
                alarm = true,
                due = alarm.whenDue.toEpochMilli(),
                boot = 5,
                profile = "rose",
                weekdays = alarm.weekdays,
                localTime = alarm.localTime,
                zoneId = alarm.zoneId,
                skipHolidays = alarm.skipHolidays,
                holidayRegion = alarm.holidayRegion,
            )
        beforeWrite()
        writes++
        val saved = requireNotNull(MobileReminder.decode(reminder.id, reminder.encode()))
        return LocalCalendarResponse(200, saved.result(now.toEpochMilli(), 0), committed = true)
    }

    private suspend fun execute(
        payload: JSONObject = envelope,
        scope: PhoneCallScope = task,
    ) = route().execute(snapshot, scope, payload) { false }

    @Test fun restartsAndReorderedWeekdaysReuseTheSameReceiptWithoutSavingTheLabel() =
        runBlocking {
            val created = execute()
            assertTrue(created.committed)
            assertFalse(created.body.has("request_digest"))
            arguments.put("weekdays", JSONArray().put("tuesday").put("monday"))
            val replay = execute(scope = task.copy(epoch = "epoch-two"))
            assertTrue(replay.body.getBoolean("replayed"))
            assertEquals(created.body.getString("id"), replay.body.getString("id"))
            assertFalse(replay.body.has("label"))
            assertFalse(replay.body.has("request_digest"))
            assertFalse(receipts.readAll().toString().contains("private weekly note"))
            arguments.put("time", "09:01")
            assertEquals("call_conflict", execute().body.getString("code"))
            assertEquals(1, writes)
        }

    @Test fun malformedDatesNeverBecomeSuccessfulReceiptsOrRepeatTheWrite() =
        runBlocking {
            val through = "holiday_calendar_through"
            val cases =
                listOf(
                    through to JSONObject.NULL,
                    through to 20271231,
                    through to "2027-02-29",
                    through to "0000-01-01",
                    through to "20270201",
                    through to "2027-W01-1",
                    "fire_at" to "2027-02-01T24:00:00Z",
                    "fire_at" to "2027-02-01T23:59:60Z",
                    "fire_at" to "2027-02-01T01:00:00+00:00",
                    "fire_at" to "0000-01-01T09:00:00Z",
                )
            for ((index, error) in cases.withIndex()) {
                envelope.put("call_id", "bad-date-$index")
                handler = { request, before ->
                    write(request, before).also { it.body.put(error.first, error.second) }
                }
                repeat(2) { assertEquals("outcome_unknown", execute().body.getString("code")) }
            }
            assertEquals(cases.size, writes)
        }

    @Test fun onlyBoundedRegionalCalendarsMayIncludeACoverageDate() =
        runBlocking {
            arguments.put("holiday_region", "US")
            handler = { request, before ->
                write(request, before).also { it.body.put("holiday_calendar_through", "2028-02-29") }
            }
            assertEquals("outcome_unknown", execute().body.getString("code"))
            envelope.put("call_id", "bounded")
            arguments.put("holiday_region", "SG")
            assertTrue(execute().committed)
            assertEquals("2028-02-29", execute().body.getString("holiday_calendar_through"))
            assertEquals(2, writes)
        }

    @Test fun anotherCallCannotCreateASecondReminderWhileTheFirstIsWaiting() =
        runBlocking {
            val waiting = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            handler = { request, before ->
                waiting.complete(Unit)
                release.await()
                write(request, before)
            }
            withTimeout(5_000) {
                val first = async { execute() }
                waiting.await()
                try {
                    assertEquals("outcome_unknown", execute().body.getString("code"))
                    assertEquals(0, writes)
                } finally {
                    release.complete(Unit)
                }
                assertTrue(first.await().committed)
            }
            assertEquals(1, writes)
        }

    @Test fun stopOrLostReplyAfterTheWriteCannotReplayIt() =
        runBlocking {
            handler = { request, before ->
                write(request, before)
                throw CancellationException("stopped after writing")
            }
            try {
                execute()
                throw AssertionError("Cancellation did not propagate")
            } catch (_: CancellationException) {
                assertEquals(1, writes)
            }
            assertEquals("outcome_unknown", execute().body.getString("code"))
            assertEquals(1, writes)
        }

    @Test fun decliningBeforeTheWriteReleasesTheClaimButAnUncertainResultDoesNot() =
        runBlocking {
            handler = { _, _ -> LocalCalendarResponse(403, JSONObject().put("code", "user_cancelled")) }
            assertEquals("user_cancelled", execute().body.getString("code"))
            assertTrue(receipts.readAll().isEmpty())
            handler = { request, begin ->
                write(request, begin)
                LocalCalendarResponse(200, JSONObject(), committed = true)
            }
            assertEquals("outcome_unknown", execute().body.getString("code"))
            assertEquals("outcome_unknown", execute().body.getString("code"))
            assertEquals(1, writes)
        }

    @Test fun aOneTimeGrantCanReturnTheReceiptButNoOtherAccountCanReadIt() =
        runBlocking {
            handler = { request, begin ->
                current = null
                write(request, begin).copy(onceConsumedBySelf = true)
            }
            val result = execute()
            assertTrue(result.committed && result.onceConsumedBySelf)
            assertEquals("authorization_revoked", execute().body.getString("code"))
            current = snapshot.copy(subject = enrolled.copy(accountIdentity = "other"))
            assertEquals("authorization_revoked", execute().body.getString("code"))
            assertEquals(1, writes)
        }

    @Test fun malformedPlansNeverFallBackToAnOrdinaryOneTimeAlarm() =
        runBlocking {
            for ((name, value) in listOf(
                "label" to "",
                "time" to "25:00",
                "label" to "unreadable\u202e",
                "weekdays" to JSONArray(),
                "weekdays" to JSONArray().put("monday").put("monday"),
                "skip_holidays" to "true",
                "holiday_region" to "ZZ",
                "system_clock" to true,
            )) {
                val payload = JSONObject(envelope.toString())
                payload.getJSONObject("request").put(name, value)
                assertEquals("invalid_request", execute(payload).body.getString("code"))
            }
            arguments.remove("holiday_region")
            assertEquals("invalid_request", execute().body.getString("code"))
            assertEquals(0, writes)
            assertTrue(receipts.readAll().isEmpty())
        }

    @Test fun aNewGrantCannotAuthorizeARequestThatWasWaitingForStorage() =
        runBlocking {
            for (next in listOf(
                snapshot.copy(grantIds = setOf("replacement")),
                snapshot.copy(generation = snapshot.generation.copy(capability = 5L)),
                snapshot.copy(registrationEpoch = 6L),
                snapshot.copy(sessionEpoch = 7L),
                snapshot.copy(scopeGeneration = 8L),
            )) {
                current = snapshot
                val changing =
                    object : LocalCalendarReceiptStorage by receipts {
                        override fun writeEntry(
                            key: String,
                            value: String?,
                        ): Boolean {
                            if (value != null) current = next
                            return receipts.writeEntry(key, value)
                        }
                    }
                val result = route(changing).execute(snapshot, task, envelope) { false }
                assertEquals("authorization_revoked", result.body.getString("code"))
                assertTrue(receipts.readAll().isEmpty())
            }
            assertEquals(0, writes)
        }

    @Test fun noStorageForTheReceiptMeansNoReminderIsCreated() =
        runBlocking {
            val broken =
                object : LocalCalendarReceiptStorage by receipts {
                    override fun writeEntry(
                        key: String,
                        value: String?,
                    ) = false
                }
            val result = route(broken).execute(snapshot, task, envelope) { false }
            assertEquals("storage_unavailable", result.body.getString("code"))
            assertEquals(0, writes)
        }

    @Test fun aDamagedReceiptOrUnclearResponseDoesNotPermitAnotherWrite() =
        runBlocking {
            handler = { _, _ -> LocalCalendarResponse(409, JSONObject().put("code", "outcome_unknown")) }
            assertEquals("outcome_unknown", execute().body.getString("code"))
            val key = receipts.readAll().keys.single()
            receipts.writeEntry(key, "")
            handler = ::write
            assertEquals("outcome_unknown", execute().body.getString("code"))
            assertEquals(0, writes)
        }

    @Test fun aShortEmojiLabelIsNotCountedAsTwoCharactersPerEmoji() =
        runBlocking {
            arguments.put("label", "🌤".repeat(100))
            assertTrue(execute().committed)
            arguments.put("label", "🌤".repeat(101))
            assertEquals("invalid_request", execute().body.getString("code"))
            assertEquals(1, writes)
        }

    @Test fun availabilityChangingBeforeTheDeviceWriteAbortsWithoutWriting() =
        runBlocking {
            var stopped = false
            handler = { request, before ->
                stopped = true
                write(request, before)
            }
            try {
                route().execute(snapshot, task, envelope) { stopped }
                throw AssertionError("The write should have been cancelled")
            } catch (_: CancellationException) {
                assertEquals(0, writes)
                assertTrue(receipts.readAll().isEmpty())
            }
        }
}
