package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

class PausedCronTest {
    @Test
    fun confirmationUsesTheExplicitScheduleTimezone() {
        val daily = TaskSchedule("cron", "5 9 * * *", "")
        val utc = ZoneId.of("UTC")
        assertEquals("每日 09:05 · 服务端时区", daily.label(utc))
        assertEquals("每日 09:05 · Asia/Shanghai", daily.label(utc, "Asia/Shanghai"))
        assertEquals("每周一 09:05 · Europe/Paris", daily.copy(value = "5 9 * * 1").label(utc, "Europe/Paris"))
        val once = TaskSchedule("once", "2034-12-30T09:00:00+08:00", "")
        assertEquals("一次 · 2034-12-30 09:00 +08:00", once.label(utc, "Asia/Shanghai"))
    }

    private val install = "a".repeat(32)
    private val draftId = UUID.fromString("13c91ebe-c99a-4a48-b161-8a2ade158280")
    private val id = "1234567890ab"
    private val input =
        JSONObject(
            """{"name":"Daily","prompt":"Summarize","schedule":"0 8 * * *","deliver":"local"}""",
        )
    private val target = """{"install_id":"$install","profile":"rose"}"""
    private val job = """{"id":"$id","profile":"rose","profile_name":"rose","name":"Daily","prompt":"Summarize",
        "deliver":"local","schedule":{"kind":"cron","expr":"0 8 * * *"},"enabled":false,"state":"paused",
        "next_run_at":null,"last_run_at":null,"paused_draft":{"id":"$draftId","digest":"${"a".repeat(
        64,
    )}"}}"""

    private fun json(text: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(text)

    private fun client(
        server: MockWebServer,
        profile: String = "rose",
        guard: () -> Unit = {},
    ) = ScheduledTaskClient(
        server.url("/"),
        OkHttpClient(),
        profile,
        allowItemWrites = false,
        writeGuard = NativeWriteGuard(guard),
    )

    @Test fun pausedCreationBindsDraftProfileInstallAndNeverEnablesTheJob() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                server.enqueue(json(target))
                server.enqueue(json(job))
                val api = client(server)
                val verified = api.pausedTarget(draftId)
                val path = "/api/cron/jobs/paused/$draftId"
                val preflight = server.takeRequest()
                assertEquals("GET", preflight.method)
                assertEquals("$path?profile=rose", preflight.path)
                val result = api.createPaused(input, verified)
                assertEquals(id, result.id)
                assertTrue(result.paused)
                assertFalse(result.scheduleEnabled)
                assertFalse(result.enabled)
                val post = server.takeRequest()
                assertEquals("POST", post.method)
                val url = requireNotNull(post.requestUrl)
                assertEquals(path, url.encodedPath)
                assertEquals(listOf("rose"), url.queryParameterValues("profile"))
                assertEquals("rose", url.queryParameter("expected_profile"))
                assertEquals(install, url.queryParameter("expected_install"))
                assertEquals(true, JSONObject(post.body.readUtf8()).get("paused"))
                assertFalse(input.has("paused"))
                assertTrue(runCatching { api.act(id, TaskAction.RESUME) }.isFailure)
                assertEquals(2, server.requestCount)
            }
        }

    @Test fun incompatibleOrUntrustedPreflightNeverFallsBackToOrdinaryCreation() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val api = client(server)
                val cases =
                    listOf(
                        MockResponse().setResponseCode(404),
                        MockResponse().setResponseCode(403),
                        MockResponse()
                            .setResponseCode(
                                307,
                            ).setHeader("Location", server.url("/api/cron/jobs")),
                        json(target.replace("rose", "other")),
                        json(target.replace(install, "")),
                        json(target.dropLast(1) + ",\"profile\":\"rose\"}"),
                        json(target.dropLast(1) + ",\"error\":\"denied\"}"),
                    )
                for (response in cases) {
                    server.enqueue(response)
                    assertTrue(runCatching { api.pausedTarget(draftId) }.isFailure)
                    val read = server.takeRequest()
                    assertEquals("GET", read.method)
                    assertTrue(read.path.orEmpty().startsWith("/api/cron/jobs/paused/"))
                }
                assertTrue(
                    runCatching {
                        api.create(JSONObject(input.toString()).put("paused", true))
                    }.isFailure,
                )
                assertEquals(cases.size, server.requestCount)
            }
        }

    @Test fun revokedOrReplacedClientCannotUseAnExistingTarget() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                var current = true
                val api = client(server) { check(current) }
                server.enqueue(json(target))
                val verified = api.pausedTarget(draftId)
                assertTrue(runCatching { client(server).createPaused(input, verified) }.isFailure)
                assertTrue(
                    runCatching {
                        client(server, "lily").createPaused(input, verified)
                    }.isFailure,
                )
                current = false
                assertTrue(runCatching { api.createPaused(input, verified) }.isFailure)
                assertTrue(runCatching { api.pausedTarget(draftId) }.isFailure)
                assertEquals(1, server.requestCount)
            }
        }

    @Test fun receiptMustProveTheSamePausedDraftWithNoPastOrScheduledRun() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val api = client(server)
                server.enqueue(json(target))
                val verified = api.pausedTarget(draftId)
                val cases =
                    listOf(
                        JSONObject(job).put("enabled", true),
                        JSONObject(job).put("enabled", "false"),
                        JSONObject(
                            job,
                        ).put("state", "scheduled"),
                        JSONObject(job).put("next_run_at", "2035-01-01"),
                        JSONObject(
                            job,
                        ).put("last_run_at", "2020-01-01"),
                        JSONObject(job).put("profile", "other"),
                        JSONObject(
                            job,
                        ).put("install_id", "b".repeat(32)),
                        JSONObject(job).put("prompt", "different"),
                        JSONObject(job).apply { remove("paused_draft") },
                        JSONObject(job).apply {
                            getJSONObject("paused_draft").put("id", UUID.randomUUID().toString())
                        },
                        JSONObject(job).apply { getJSONObject("paused_draft").put("digest", "wrong") },
                        JSONObject(
                            job,
                        ).put("deliver", "email"),
                        JSONObject(job).put("schedule", JSONObject()),
                        JSONObject(job).apply { getJSONObject("schedule").put("expr", "0 9 * * *") },
                    )
                for (response in cases) {
                    server.enqueue(json(response.toString()))
                    val failure = runCatching { api.createPaused(input, verified) }.exceptionOrNull()
                    assertTrue(failure is ApiException && failure.maybeAccepted)
                }
                server.enqueue(MockResponse().setResponseCode(409))
                assertEquals(
                    409,
                    (
                        runCatching {
                            api.createPaused(input, verified)
                        }.exceptionOrNull() as ApiException
                    ).httpCode,
                )
                assertEquals(cases.size + 2, server.requestCount)
                repeat(server.requestCount) {
                    assertTrue(
                        server
                            .takeRequest()
                            .path
                            .orEmpty()
                            .startsWith("/api/cron/jobs/paused/"),
                    )
                }
            }
        }

    @Test fun restoredSubmissionNeedsTheExactDraftInstallationAndEffectiveFields() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val api = client(server)
                val store = ScheduledDraftStore()
                val slot = store.open("rose", false, null)
                val form =
                    ScheduledDraft(
                        "rose",
                        "Daily",
                        "Summarize",
                        CronScheduleKind.DAILY,
                        LocalDate.of(2034, 5, 8),
                        LocalTime.of(8, 0),
                        timezone = "Asia/Shanghai",
                        model = "test-model",
                        provider = "test-provider",
                        repeat = "3",
                        catchUp = true,
                        grace = 60,
                        pausedInstall = install,
                    )
                assertTrue(slot.edit(form))
                val fields = form.creationFields()
                val bound = PausedCronTarget(api, slot.draftId, "rose", install)
                assertTrue(slot.reserve("rose", bound, fields))
                val restored = store.open("rose", false, null)
                val native =
                    JSONObject(job.replace(draftId.toString(), restored.draftId.toString()))
                        .put(
                            "timezone",
                            "Asia/Shanghai",
                        ).put("model", "test-model")
                        .put("provider", "test-provider")
                        .put(
                            "repeat",
                            JSONObject().put("times", 3).put("completed", 0),
                        ).put("catch_up", false)
                        .put("grace_minutes", 60)

                fun replies(
                    rows: String,
                    after: String = target,
                ) {
                    server.enqueue(json(target))
                    server.enqueue(json(rows))
                    server.enqueue(json(after))
                }
                replies("[$native]")
                assertEquals(id, (api.recoverPaused(restored) as PausedDraftLookup.Matched).task.id)
                val mismatches =
                    listOf(
                        "timezone" to "Europe/Paris",
                        "model" to "other",
                        "provider" to "other",
                        "repeat" to 2,
                        "repeat" to JSONObject().put("times", 3).put("completed", 1),
                        "catch_up" to true,
                        "grace_minutes" to 90,
                        "enabled" to true,
                    )
                for ((key, value) in mismatches) {
                    val changed = JSONObject(native.toString()).put(key, value)
                    replies("[$changed]")
                    assertEquals(key, PausedDraftLookup.Changed, api.recoverPaused(restored))
                }
                replies("[]")
                assertEquals(PausedDraftLookup.Unknown, api.recoverPaused(restored))
                replies("[$native]".replace(restored.draftId.toString(), UUID.randomUUID().toString()))
                assertEquals(PausedDraftLookup.Unknown, api.recoverPaused(restored))
                replies("[$native,${JSONObject(native.toString()).put("id", "abcdefabcdef")}]")
                assertEquals(PausedDraftLookup.Changed, api.recoverPaused(restored))
                replies("[$native]", target.replace(install, "b".repeat(32)))
                assertEquals(PausedDraftLookup.TargetChanged, api.recoverPaused(restored))
                server.enqueue(json(target))
                server.enqueue(MockResponse().setResponseCode(503))
                assertTrue(runCatching { api.recoverPaused(restored) }.isFailure)
                repeat(server.requestCount) { assertEquals("GET", server.takeRequest().method) }
                assertTrue(restored.stillPending(bound.draftId))
                server.enqueue(
                    json(JSONObject(native.toString()).put("timezone", "Europe/Paris").toString()),
                )
                val error = runCatching { api.createPaused(fields, bound) }.exceptionOrNull()
                assertTrue(error is ApiException && error.maybeAccepted)
                assertEquals("POST", server.takeRequest().method)
                assertFalse(restored.keepAsDraft("lily"))
                assertTrue(restored.keepAsDraft("rose"))
                assertFalse(slot.stillPending(bound.draftId))
                assertFalse(slot.closeReview("rose"))
                val fresh = store.open("rose", false, null)
                assertNotEquals(bound.draftId, fresh.draftId)
                assertEquals(form, fresh.draft)
                assertFalse(fresh.submitted)
            }
        }

    @Test fun targetChangedIsDistinctFromAnExistingOrPartiallySavedDraft() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val api = client(server)
                val bound = PausedCronTarget(api, draftId, "rose", install)

                suspend fun submit(
                    code: Int,
                    detail: Any,
                ): Throwable? {
                    server.enqueue(
                        json(JSONObject().put("detail", detail).toString()).setResponseCode(code),
                    )
                    return runCatching { api.createPaused(input, bound) }.exceptionOrNull()
                }
                val prewrite = submit(409, "The target machine or profile has changed.")
                assertTrue(prewrite is ScheduledTargetChanged && !prewrite.maybeAccepted)
                val store = ScheduledDraftStore()
                val slot = store.open("rose", false, null)
                val form =
                    ScheduledDraft(
                        "rose",
                        "Daily",
                        "Summarize",
                        CronScheduleKind.DAILY,
                        LocalDate.of(2034, 5, 8),
                        LocalTime.of(8, 0),
                        pausedInstall = install,
                    )
                assertTrue(slot.edit(form))
                assertTrue(slot.reserve("rose", PausedCronTarget(api, slot.draftId, "rose", install)))
                assertTrue(slot.reject())
                val returned = store.open("rose", false, null)
                assertEquals(form, returned.draft)
                assertFalse(returned.submitted)
                assertFalse(
                    returned.reserve(
                        "rose",
                        PausedCronTarget(api, returned.draftId, "rose", "b".repeat(32)),
                    ),
                )
                val conflict = submit(409, "This draft already exists.")
                assertTrue(conflict is ScheduledDraftConflict && conflict.maybeAccepted)
                assertNull((submit(424, "unknown") as ScheduledCreateRetryForbidden).savedId)
                val saved =
                    JSONObject()
                        .put(
                            "job_id",
                            id,
                        ).put("job_saved", true)
                        .put("retry_create", false)
                        .put("scheduler_registered", false)
                        .put("profile", "rose")
                assertEquals(id, (submit(424, saved) as ScheduledCreateRetryForbidden).savedId)
                assertNull(
                    (submit(424, saved.put("profile", "lily")) as ScheduledCreateRetryForbidden).savedId,
                )
                assertEquals(5, server.requestCount)
            }
        }

    @Test fun verifyEquivalentNativeIntervalsAndOneShotOffsetsWithoutAcceptingDifferentSchedules() {
        val interval = TaskSchedule("interval", "every 120m", "")
        assertTrue(interval.matchesPausedRequest("every 2h"))
        assertTrue(TaskSchedule("interval", "every 43200m", "").matchesPausedRequest("every 720h"))
        assertFalse(interval.matchesPausedRequest("every 2d"))
        assertFalse(interval.matchesPausedRequest("0 2 * * *"))
        val once = TaskSchedule("once", "2034-12-30T09:00:00+08:00", "")
        assertTrue(once.matchesPausedRequest("2034-12-30T01:00:00Z"))
        assertFalse(once.matchesPausedRequest("2034-12-30T09:00:00Z"))
        assertFalse(once.matchesPausedRequest("invalid"))
    }

    @Test fun hiddenDateAndWeekdayChangesCannotEvadeTheSamePendingJobAcrossSurfaces() {
        val store = ScheduledDraftStore()
        val client =
            ScheduledTaskClient(
                okhttp3.HttpUrl
                    .Builder()
                    .scheme("http")
                    .host("localhost")
                    .build(),
                OkHttpClient(),
                "rose",
            )
        val slot = store.open("rose", false, null)
        val form =
            ScheduledDraft(
                "rose",
                " Daily ",
                "Summarize",
                CronScheduleKind.DAILY,
                LocalDate.of(2034, 5, 8),
                LocalTime.of(8, 0),
                timezone = "Asia/Shanghai",
                pausedInstall = install,
            )
        assertTrue(slot.edit(form))
        val route = PausedCronTarget(client, slot.draftId, "rose", install)
        val fields =
            JSONObject(input.toString())
                .put("timezone", "Asia/Shanghai")
                .put("catch_up", false)
                .put("grace_minutes", 0)
        assertTrue(slot.reserve("rose", route, fields))
        val hidden =
            form.copy(
                title = "Daily",
                date = form.date.plusDays(1),
                day = 15,
                weekdays = setOf(3, 4),
                grace = 90,
                interval = 45,
                pausedInstall = null,
                deliver = "local",
                phoneZone = "Europe/Paris",
            )
        val all = store.open("rose", true, "seed")
        assertTrue(all.edit(hidden))
        assertEquals(slot.draftId, all.pendingMatch()?.draftId)
        assertFalse(all.reserve("rose", payload = fields, install = install))
        assertFalse(all.reserve("rose", payload = fields))
        assertTrue(all.reserve("rose", payload = fields, install = "b".repeat(32)))
        val otherZone = store.open("rose", true, "zone")
        assertTrue(otherZone.edit(hidden.copy(timezone = "Europe/Paris")))
        assertTrue(otherZone.reserve("rose", install = install))
        val otherBot = store.open("lily", false, null)
        assertTrue(otherBot.edit(hidden.copy(target = "lily")))
        assertTrue(otherBot.reserve("lily", install = install))
    }

    @Test fun intervalUnitsAndDisabledCatchUpAreComparedByEffectiveSubmission() {
        val store = ScheduledDraftStore()
        val first = store.open("rose", false, null)
        val form =
            ScheduledDraft(
                "rose",
                "Daily",
                "Summarize",
                CronScheduleKind.INTERVAL,
                LocalDate.of(2034, 5, 8),
                LocalTime.of(8, 0),
                interval = 2,
                unit = CronIntervalUnit.HOURS,
            )
        assertTrue(first.edit(form))
        assertTrue(first.reserve("rose"))
        val second = store.open("rose", true, null)
        assertTrue(
            second.edit(form.copy(interval = 120, unit = CronIntervalUnit.MINUTES, catchUp = true)),
        )
        assertFalse(second.reserve("rose"))
    }

    @Test fun allThreeCatchUpModesReserveReopenAndSubmitPausedMondayDraftOnce() =
        runBlocking {
            val modes =
                listOf(
                    Triple(false, false, false to 0),
                    Triple(true, false, false to 15),
                    Triple(true, true, true to null),
                )
            for ((enabled, unlimited, expectedWire) in modes) {
                val (expectedCatchUp, expectedGrace) = expectedWire
                MockWebServer().use { server ->
                    server.start(InetAddress.getLoopbackAddress(), 0)
                    val api = client(server)
                    val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
                    val store = ScheduledDraftStore(prefs)
                    val slot = store.open("rose", false, null)
                    val form =
                        ScheduledDraft(
                            target = "rose",
                            title = "Monday Brief",
                            prompt = "Summarize weekly plan",
                            kind = CronScheduleKind.WEEKLY,
                            date = LocalDate.of(2034, 5, 8),
                            time = LocalTime.of(9, 0),
                            weekdays = setOf(1),
                            catchUp = enabled,
                            catchUpUnlimited = unlimited,
                            grace = 15,
                            deliver = "local",
                            pausedInstall = install,
                        )
                    assertTrue(slot.edit(form))

                    val (editorCatchUp, editorGrace) =
                        resolveEditorCatchUpFields(
                            original = null,
                            preserveUnedited = false,
                            usesCronClock = true,
                            catchUpEnabled = enabled,
                            catchUpUnlimited = unlimited,
                            catchUpTouched = true,
                            graceMinutes = 15,
                        )
                    assertEquals(expectedCatchUp, editorCatchUp)
                    assertEquals(expectedGrace, editorGrace)
                    val payload =
                        buildCronTaskPayload(
                            original = null,
                            input =
                                CronTaskWriteInput(
                                    name = "Monday Brief",
                                    prompt = "Summarize weekly plan",
                                    schedule = CronScheduleInput(CronScheduleKind.WEEKLY, hour = 9, minute = 0, weekdays = setOf(1)),
                                    deliver = "local",
                                ),
                            advancedOptions = CronAdvancedOptionsInput(catchUp = editorCatchUp, graceMinutes = editorGrace),
                        )
                    assertEquals(ScheduledCreation.from(form.creationFields()), ScheduledCreation.from(payload))

                    val targetObj = PausedCronTarget(api, slot.draftId, "rose", install)
                    assertTrue("Reserve must succeed for mode=$expectedWire", slot.reserve("rose", targetObj, payload))

                    // Reopen from persisted prefs: duplicate reserve blocked, single paused POST matches receipt.
                    val reopened = ScheduledDraftStore(prefs).open("rose", false, null)
                    assertTrue(reopened.submitted)
                    assertFalse(reopened.reserve("rose", targetObj, payload))

                    val receipt =
                        JSONObject(job)
                            .put("name", "Monday Brief")
                            .put("prompt", "Summarize weekly plan")
                            .put("schedule", JSONObject().put("kind", "cron").put("expr", "0 9 * * 1"))
                            .put("catch_up", expectedCatchUp)
                            .apply {
                                if (expectedGrace != null) put("grace_minutes", expectedGrace)
                                put("paused_draft", JSONObject().put("id", slot.draftId.toString()).put("digest", "a".repeat(64)))
                            }
                    server.enqueue(json(receipt.toString()))
                    val created = api.createPaused(payload, targetObj)
                    assertEquals(expectedCatchUp, created.catchUp)
                    assertEquals(expectedGrace, created.graceMinutes)
                    assertEquals(1, server.requestCount)
                }
            }
        }

    @Test fun draftIdAndPausedChoicePersistAcrossReopenButCannotTransferOrBecomeAnOrdinaryWrite() {
        val store = ScheduledDraftStore()
        val client =
            ScheduledTaskClient(
                okhttp3.HttpUrl
                    .Builder()
                    .scheme("http")
                    .host("localhost")
                    .build(),
                OkHttpClient(),
                "rose",
            )
        val slot = store.open("rose", false, null)
        val draft =
            ScheduledDraft(
                "rose",
                "Daily",
                "Summarize",
                CronScheduleKind.ONCE,
                LocalDate.of(2034, 5, 8),
                LocalTime.of(8, 0),
                pausedInstall = install,
            )
        assertTrue(slot.edit(draft))
        val restored = store.open("rose", false, null)
        assertEquals(slot.draftId, restored.draftId)
        assertEquals(install, restored.draft?.pausedInstall)
        assertFalse(restored.reserve("rose"))
        assertFalse(
            restored.reserve("rose", PausedCronTarget(client, UUID.randomUUID(), "rose", install)),
        )
        assertFalse(
            restored.reserve("rose", PausedCronTarget(client, slot.draftId, "rose", "b".repeat(32))),
        )
        assertTrue(
            restored.reserve("rose", PausedCronTarget(client, slot.draftId, "rose", install)),
        )
        assertTrue(store.open("rose", false, null).submitted)
        assertFalse(slot.edit(draft.copy(pausedInstall = null)))
        val overview = store.open("rose", true, null)
        assertTrue(overview.edit(draft.copy(pausedInstall = null)))
        assertFalse(overview.reserve("rose"))
        assertTrue(restored.recordId(id, false))
        assertTrue(restored.closeReview("rose"))
        val fresh = store.open("rose", false, null)
        assertNull(fresh.draft)
        assertNotEquals(slot.draftId, fresh.draftId)
    }
}
