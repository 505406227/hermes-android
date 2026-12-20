package app.hermes.android

import java.net.InetAddress
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID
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

class PausedCronTest {
    private val install = "a".repeat(32)
    private val draftId = UUID.fromString("13c91ebe-c99a-4a48-b161-8a2ade158280")
    private val id = "1234567890ab"
    private val input = JSONObject("""{"name":"Daily","prompt":"Summarize","schedule":"0 8 * * *","deliver":"local"}""")
    private val target = """{"install_id":"$install","profile":"rose"}"""
    private val job = """{"id":"$id","profile":"rose","profile_name":"rose","name":"Daily","prompt":"Summarize",
        "deliver":"local","schedule":{"kind":"cron","expr":"0 8 * * *"},"enabled":false,"state":"paused",
        "next_run_at":null,"last_run_at":null,"paused_draft":{"id":"$draftId","digest":"${"a".repeat(64)}"}}"""
    private fun json(text: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(text)
    private fun client(server: MockWebServer, profile: String = "rose", guard: () -> Unit = {}) =
        ScheduledTaskClient(server.url("/"), OkHttpClient(), profile, writeGuard = NativeWriteGuard(guard))

    @Test fun pausedCreationBindsDraftProfileInstallAndNeverEnablesTheJob() = runBlocking {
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

    @Test fun incompatibleOrUntrustedPreflightNeverFallsBackToOrdinaryCreation() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getLoopbackAddress(), 0)
            val api = client(server)
            val cases = listOf(
                MockResponse().setResponseCode(404), MockResponse().setResponseCode(403),
                MockResponse().setResponseCode(307).setHeader("Location", server.url("/api/cron/jobs")),
                json(target.replace("rose", "other")), json(target.replace(install, "")),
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
            assertTrue(runCatching { api.create(JSONObject(input.toString()).put("paused", true)) }.isFailure)
            assertEquals(cases.size, server.requestCount)
        }
    }

    @Test fun revokedOrReplacedClientCannotUseAnExistingTarget() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getLoopbackAddress(), 0)
            var current = true
            val api = client(server) { check(current) }
            server.enqueue(json(target))
            val verified = api.pausedTarget(draftId)
            assertTrue(runCatching { client(server).createPaused(input, verified) }.isFailure)
            assertTrue(runCatching { client(server, "lily").createPaused(input, verified) }.isFailure)
            current = false
            assertTrue(runCatching { api.createPaused(input, verified) }.isFailure)
            assertTrue(runCatching { api.pausedTarget(draftId) }.isFailure)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun receiptMustProveTheSamePausedDraftWithNoPastOrScheduledRun() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getLoopbackAddress(), 0)
            val api = client(server)
            server.enqueue(json(target))
            val verified = api.pausedTarget(draftId)
            val cases = listOf(
                JSONObject(job).put("enabled", true), JSONObject(job).put("enabled", "false"),
                JSONObject(job).put("state", "scheduled"), JSONObject(job).put("next_run_at", "2035-01-01"),
                JSONObject(job).put("last_run_at", "2020-01-01"), JSONObject(job).put("profile", "other"),
                JSONObject(job).put("install_id", "b".repeat(32)), JSONObject(job).put("prompt", "different"),
                JSONObject(job).apply { remove("paused_draft") },
                JSONObject(job).apply { getJSONObject("paused_draft").put("id", UUID.randomUUID().toString()) },
                JSONObject(job).apply { getJSONObject("paused_draft").put("digest", "wrong") },
                JSONObject(job).put("deliver", "email"), JSONObject(job).put("schedule", JSONObject()),
                JSONObject(job).apply { getJSONObject("schedule").put("expr", "0 9 * * *") },
            )
            for (response in cases) {
                server.enqueue(json(response.toString()))
                val failure = runCatching { api.createPaused(input, verified) }.exceptionOrNull()
                assertTrue(failure is ApiException && failure.maybeAccepted)
            }
            server.enqueue(MockResponse().setResponseCode(409))
            assertEquals(409, (runCatching { api.createPaused(input, verified) }.exceptionOrNull() as ApiException).httpCode)
            assertEquals(cases.size + 2, server.requestCount)
            repeat(server.requestCount) { assertTrue(server.takeRequest().path.orEmpty().startsWith("/api/cron/jobs/paused/")) }
        }
    }

    @Test fun verifyEquivalentNativeIntervalsAndOneShotOffsetsWithoutAcceptingDifferentSchedules() {
        val interval = TaskSchedule("interval", "every 120m", "")
        assertTrue(interval.matchesPausedRequest("every 2h"))
        assertFalse(interval.matchesPausedRequest("every 2d"))
        assertFalse(interval.matchesPausedRequest("0 2 * * *"))
        val once = TaskSchedule("once", "2034-12-30T09:00:00+08:00", "")
        assertTrue(once.matchesPausedRequest("2034-12-30T01:00:00Z"))
        assertFalse(once.matchesPausedRequest("2034-12-30T09:00:00Z"))
        assertFalse(once.matchesPausedRequest("invalid"))
    }

    @Test fun hiddenDateAndWeekdayChangesCannotEvadeTheSamePendingJobAcrossSurfaces() {
        val store = ScheduledDraftStore()
        val client = ScheduledTaskClient(okhttp3.HttpUrl.Builder().scheme("http").host("localhost").build(), OkHttpClient(), "rose")
        val slot = store.open("rose", false, null)
        val form = ScheduledDraft(
            "rose", " Daily ", "Summarize", CronScheduleKind.DAILY,
            LocalDate.of(2034, 5, 8), LocalTime.of(8, 0), timezone = "Asia/Shanghai", pausedInstall = install,
        )
        assertTrue(slot.edit(form))
        val route = PausedCronTarget(client, slot.draftId, "rose", install)
        val fields = JSONObject(input.toString()).put("timezone", "Asia/Shanghai")
        assertTrue(slot.reserve("rose", route, fields))
        val hidden = form.copy(
            title = "Daily", date = form.date.plusDays(1), day = 15, weekdays = setOf(3, 4),
            grace = 90, interval = 45, pausedInstall = null, deliver = "local", phoneZone = "Europe/Paris",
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
        val form = ScheduledDraft(
            "rose", "Daily", "Summarize", CronScheduleKind.INTERVAL,
            LocalDate.of(2034, 5, 8), LocalTime.of(8, 0), interval = 2, unit = CronIntervalUnit.HOURS,
        )
        assertTrue(first.edit(form))
        assertTrue(first.reserve("rose"))
        val second = store.open("rose", true, null)
        assertTrue(second.edit(form.copy(interval = 120, unit = CronIntervalUnit.MINUTES, catchUp = true)))
        assertFalse(second.reserve("rose"))
    }

    @Test fun draftIdAndPausedChoicePersistAcrossReopenButCannotTransferOrBecomeAnOrdinaryWrite() {
        val store = ScheduledDraftStore()
        val client = ScheduledTaskClient(okhttp3.HttpUrl.Builder().scheme("http").host("localhost").build(), OkHttpClient(), "rose")
        val slot = store.open("rose", false, null)
        val draft = ScheduledDraft("rose", "Daily", "Summarize", CronScheduleKind.ONCE,
            LocalDate.of(2034, 5, 8), LocalTime.of(8, 0), pausedInstall = install)
        assertTrue(slot.edit(draft))
        val restored = store.open("rose", false, null)
        assertEquals(slot.draftId, restored.draftId)
        assertEquals(install, restored.draft?.pausedInstall)
        assertFalse(restored.reserve("rose"))
        assertFalse(restored.reserve("rose", PausedCronTarget(client, UUID.randomUUID(), "rose", install)))
        assertFalse(restored.reserve("rose", PausedCronTarget(client, slot.draftId, "rose", "b".repeat(32))))
        assertTrue(restored.reserve("rose", PausedCronTarget(client, slot.draftId, "rose", install)))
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
