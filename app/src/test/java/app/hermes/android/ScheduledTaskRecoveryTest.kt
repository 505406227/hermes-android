package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

class ScheduledTaskRecoveryTest {
    private val jobId = "aabbccddeeff"

    private fun json(
        body: String,
        code: Int = 200,
    ): MockResponse =
        MockResponse()
            .setResponseCode(code)
            .setHeader("Content-Type", "application/json")
            .setBody(body)

    private fun jobJson(
        profile: String = "rose",
        enabled: Boolean = true,
        state: String = "scheduled",
        last: String? = null,
    ): JSONObject =
        JSONObject()
            .put("id", jobId)
            .put("profile", profile)
            .put("profile_name", profile)
            .put("name", "Daily Check")
            .put("prompt", "Check cluster health")
            .put("schedule", JSONObject().put("kind", "cron").put("expr", "0 9 * * *"))
            .put("schedule_display", "0 9 * * *")
            .put("enabled", enabled)
            .put("state", state)
            .put("deliver", "local")
            .put("next_run_at", if (enabled) "2035-01-01T09:00:00Z" else JSONObject.NULL)
            .put("last_run_at", last ?: JSONObject.NULL)

    @Test
    fun followUpPutRejectionAfterPostThrowsRetryForbiddenWithSavedIdAndBlocksDuplicateDraft() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val client = ScheduledTaskClient(server.url("/"), OkHttpClient(), "rose", allowItemWrites = true)
                // Upstream v1.0.8 accepts POST (creating & enabling the job) then rejects unsupported PUT field with 400.
                server.enqueue(json(jobJson(profile = "rose").toString(), code = 200))
                server.enqueue(
                    json(
                        JSONObject().put("detail", "Cron job field(s) cannot be updated: jitter_seconds").toString(),
                        code = 400,
                    ),
                )

                val payload =
                    JSONObject()
                        .put("name", "Daily Check")
                        .put("prompt", "Check cluster health")
                        .put("schedule", "0 9 * * *")
                        .put("deliver", "local")
                        .put("catch_up", false)
                        .put("grace_minutes", 0)
                        .put("jitter_seconds", 30)

                val failure = runCatching { client.create(payload) }.exceptionOrNull()
                assertTrue(failure is ScheduledCreateRetryForbidden)
                val forbidden = failure as ScheduledCreateRetryForbidden
                assertEquals(400, forbidden.httpCode)
                assertEquals(jobId, forbidden.savedId)
                assertTrue(forbidden.followUpFailed)
                assertEquals(listOf("jitter_seconds"), forbidden.failedFields)

                val notice = scheduledFailure(forbidden, ScheduledOperation.CREATE)
                assertTrue(notice.contains("已创建"))
                assertTrue(notice.contains("核对"))
                assertFalse(notice.contains("再试"))

                val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
                val store = ScheduledDraftStore(prefs)
                val slot = store.open("rose", overview = false, initialPrompt = null)
                val draft =
                    ScheduledDraft(
                        target = "rose",
                        title = "Daily Check",
                        prompt = "Check cluster health",
                        kind = CronScheduleKind.DAILY,
                        date = LocalDate.of(2026, 12, 24),
                        time = LocalTime.of(9, 0),
                        deliver = "local",
                    )
                assertTrue(slot.edit(draft))
                assertTrue(slot.reserve("rose", payload = payload))
                assertTrue(slot.recordId(jobId, partial = true, followUpFailed = true))

                // Reopen after process exit: savedId & followUpFailed persist and prevent duplicate POST.
                val reopened = ScheduledDraftStore(prefs).open("rose", overview = false, initialPrompt = null)
                assertTrue(reopened.submitted)
                assertEquals(jobId, reopened.savedId)
                assertTrue(reopened.partialSave)
                assertTrue(reopened.followUpFailed)
                assertFalse(reopened.reserve("rose", payload = payload))
            }
        }

    @Test
    fun historyWithholdsProfilelessOutputLedgerAndSessionsEvenForAListedJob() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val client = ScheduledTaskClient(server.url("/"), OkHttpClient(), "rose")

                val runsPayload =
                    JSONObject()
                        .put("limit", 20)
                        .put(
                            "runs",
                            JSONArray()
                                .put(
                                    JSONObject()
                                        .put("id", "cron_${jobId}_1766400000")
                                        .put("profile", "rose")
                                        .put("source", "cron")
                                        .put("cron_job_id", jobId)
                                        .put("title", "Agent run")
                                        .put("preview", "All healthy")
                                        .put("started_at", 1_766_400_000.0)
                                        .put("ended_at", 1_766_400_020.0)
                                        .put("is_active", false)
                                        .put("scheduler_owned", false),
                                ).put(
                                    // Upstream v1.0.8 script-only output doc omits `profile`.
                                    JSONObject()
                                        .put("id", "cron_output:$jobId:2026-12-23_09-00-00")
                                        .put("source", "cron_output")
                                        .put("title", "COMPLETED · disk ok")
                                        .put("preview", "disk ok")
                                        .put("started_at", 1_766_403_600.0)
                                        .put("ended_at", 1_766_403_600.0)
                                        .put("is_active", false),
                                ).put(
                                    // Upstream v1.0.8 failed ledger row omits `profile`.
                                    JSONObject()
                                        .put("id", "cron_output:$jobId:exec:1")
                                        .put("source", "cron_output")
                                        .put("title", "FAILED · exit code 1")
                                        .put("preview", "exit code 1")
                                        .put("started_at", 1_766_407_200.0)
                                        .put("ended_at", 1_766_407_200.0)
                                        .put("is_active", false),
                                ).put(
                                    // Agent session row missing `profile` MUST remain strictly withheld.
                                    JSONObject()
                                        .put("id", "cron_${jobId}_1766410800")
                                        .put("source", "cron")
                                        .put("cron_job_id", jobId)
                                        .put("title", "Unscoped session")
                                        .put("started_at", 1_766_410_800.0)
                                        .put("ended_at", 1_766_410_820.0)
                                        .put("is_active", false)
                                        .put("scheduler_owned", false),
                                ),
                        )

                server.enqueue(json(JSONArray().put(jobJson("rose")).toString()))
                server.enqueue(json(runsPayload.toString()))
                val history = client.history(jobId, limit = 20)

                assertEquals(1, history.rows?.size)
                assertEquals("cron_${jobId}_1766400000", history.rows?.single()?.id)
                assertTrue(history.withheld)
                assertEquals(history.rows, history.displayRuns("rose"))
                assertTrue(history.displayRuns("lily").isEmpty())
                assertFalse(history.toString().contains("exit code 1"))
                assertFalse(history.toString().contains("disk ok"))

                // A stale cache may contain both earlier raw rows and a separate output list.
                val cache = WorkspaceReadCache(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
                val rawRows = runsPayload.getJSONArray("runs")
                val rawOutput = rawRows.getJSONObject(1)
                cache.read("tasks/item/$jobId/history/page/20", force = true) {
                    JSONObject().put("runs", rawRows).put("unscoped_outputs", JSONArray().put(rawOutput)).toString()
                }
                val restored = requireNotNull(cache.cachedRuns(jobId, 20, "rose"))
                assertEquals(history, restored)

                // A verified script output remains readable, without creating a session or inquiry.
                val verified = JSONObject(rawOutput.toString()).put("profile", "rose")
                server.enqueue(json(JSONArray().put(jobJson("rose")).toString()))
                server.enqueue(json(JSONObject().put("runs", JSONArray().put(verified)).toString()))
                val outputRun = client.history(jobId, limit = 20).displayRuns("rose").single()
                assertEquals("disk ok", outputRun.preview)
                val requestCountBefore = server.requestCount
                val replyErr = runCatching { client.runReply(outputRun) }.exceptionOrNull()
                assertTrue(replyErr is ApiException && replyErr.httpCode == 403)
                assertEquals(requestCountBefore, server.requestCount)
                assertNull(outputRun.inquiry("rose", jobId, "Daily Check"))

                // Any explicit foreign profile mismatch still fails closed with 403.
                server.enqueue(json(JSONArray().put(jobJson("rose")).toString()))
                server.enqueue(
                    json(
                        JSONObject()
                            .put("limit", 20)
                            .put(
                                "runs",
                                JSONArray().put(
                                    JSONObject()
                                        .put("id", "cron_output:$jobId:2026-12-23_10-00-00")
                                        .put("profile", "lily")
                                        .put("source", "cron_output")
                                        .put("title", "Foreign output")
                                        .put("started_at", 1_766_410_000.0),
                                ),
                            ).toString(),
                    ),
                )
                val crossBotErr = runCatching { client.history(jobId, limit = 20) }.exceptionOrNull()
                assertTrue(crossBotErr is ApiException && crossBotErr.httpCode == 403)
            }
        }

    @Test
    fun pendingActionLockPersistsAcrossReopenAndBotSwitchAndReconcilesReadOnly() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val store = ScheduledDraftStore(prefs)
        val task = ScheduledTask.decode(jobJson("rose", enabled = true, state = "scheduled", last = "2026-12-23T08:00:00Z"))

        // Reserve BEFORE send -> duplicate trigger immediately refused.
        val reserved = store.reserveAction("rose", task, ScheduledOperation.RUN, nowMs = 1_766_480_000_000L)
        assertNotNull(reserved)
        assertNull(store.reserveAction("rose", task, ScheduledOperation.RUN, nowMs = 1_766_480_001_000L))

        // Simulate exit/offline/reopen with a brand-new store instance sharing prefs.
        val reopened = ScheduledDraftStore(prefs)
        val pending = reopened.pendingAction("rose", jobId)
        assertNotNull(pending)
        assertTrue(pending!!.uncertain)
        assertEquals(ScheduledOperation.RUN, pending.operation)
        assertEquals("2026-12-23T08:00:00Z", pending.baselineLastRun)

        // Switching to another Bot does not inherit rose's pending lock.
        assertNull(reopened.pendingAction("lily", jobId))
        assertTrue(reopened.pendingActionsForProfiles(setOf("lily")).isEmpty())
        assertEquals(1, reopened.pendingActionsForProfiles(setOf("rose", "lily")).size)

        // Unchanged server state or missing fields keep lock active; explicit execution id or advanced last_run_at confirms read-only.
        assertFalse(pending.isConfirmedBy(task))
        assertFalse(pending.isConfirmedBy(task.copy(liveRunning = true)))
        assertFalse(pending.isConfirmedBy(task.copy(last = "")))
        assertFalse(pending.isConfirmedBy(task.copy(state = "completed", hasExplicitState = false)))
        assertTrue(pending.isConfirmedBy(task.copy(liveRunning = true, liveExecutionId = "exec-1")))
        assertTrue(pending.isConfirmedBy(task.copy(last = "2026-12-23T09:05:00Z")))
        assertTrue(pending.isConfirmedBy(task.copy(state = "completed", enabled = false)))

        // Pause / Resume / Cancel confirmation semantics require explicit server fields.
        val pausePending = pending.copy(operation = ScheduledOperation.PAUSE)
        assertFalse(pausePending.isConfirmedBy(task))
        assertFalse(pausePending.isConfirmedBy(task.copy(enabled = false, state = "paused", hasExplicitState = false)))
        assertFalse(pausePending.isConfirmedBy(task.copy(enabled = false, state = "paused", hasExplicitEnabled = false)))
        assertTrue(pausePending.isConfirmedBy(task.copy(enabled = false, state = "paused")))
        val resumePending = pending.copy(operation = ScheduledOperation.RESUME)
        assertFalse(resumePending.isConfirmedBy(task.copy(enabled = false, state = "paused")))
        assertFalse(resumePending.isConfirmedBy(task.copy(hasExplicitState = false)))
        assertTrue(resumePending.isConfirmedBy(task))
        val cancelPending = pending.copy(operation = ScheduledOperation.CANCEL)
        assertFalse(cancelPending.isConfirmedBy(task.copy(liveRunning = null, state = "", hasExplicitState = false)))
        assertTrue(cancelPending.isConfirmedBy(task.copy(liveRunning = false)))

        // Explicit unlock clears the local lock without mutating server state.
        assertTrue(reopened.clearPendingAction("rose", jobId))
        assertNull(ScheduledDraftStore(prefs).pendingAction("rose", jobId))
    }

    @Test
    fun blueprintDedupLockBlocksDuplicateInstantiationAcrossReopenAndIsolatesBots() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val store = ScheduledDraftStore(prefs)
        val valuesA = linkedMapOf<String, Any?>("topic" to "AI", "deliver" to "local")
        val valuesReordered = linkedMapOf<String, Any?>("deliver" to "local", "topic" to "AI")

        val reserved = store.reserveBlueprint("rose", "morning-brief", "Morning Brief", valuesA, nowMs = 1_000L)
        assertNotNull(reserved)
        // Same blueprint + same values (even reordered) blocked immediately and after reopen.
        assertNull(store.reserveBlueprint("rose", "morning-brief", "Morning Brief", valuesReordered, nowMs = 2_000L))
        val reopened = ScheduledDraftStore(prefs)
        assertNotNull(reopened.pendingBlueprintMatch("rose", "morning-brief", valuesReordered))
        assertNull(reopened.pendingBlueprintMatch("lily", "morning-brief", valuesReordered))

        // Different Bot can still instantiate independently.
        assertNotNull(reopened.reserveBlueprint("lily", "morning-brief", "Morning Brief", valuesA, nowMs = 3_000L))

        // Recording partial/saved ID persists and explicit release removes only rose's record.
        val recorded = reopened.recordBlueprintCreated(reserved!!, jobId, partial = true)
        assertNotNull(recorded)
        assertEquals(jobId, reopened.pendingBlueprints(setOf("rose")).single().savedId)
        assertTrue(reopened.releaseBlueprint(recorded!!))
        assertTrue(ScheduledDraftStore(prefs).pendingBlueprints(setOf("rose")).isEmpty())
        assertEquals(1, ScheduledDraftStore(prefs).pendingBlueprints(setOf("lily")).size)
    }

    @Test
    fun crossBotRoomDeliveryRespectsOwnerPermissionsWithoutClearingOrOverwritingCurrentBot() {
        val roomRose = CronRoomDeliveryOption(roomId = "r1", hostProfile = "rose", roomName = "玫瑰群")
        val roomLily = CronRoomDeliveryOption(roomId = "r2", hostProfile = "lily", roomName = "百合群")
        val allRooms = listOf(roomRose, roomLily)
        val allWires = allRooms.mapTo(mutableSetOf()) { it.wireTarget }

        // Cross-Bot edit for "lily" preserves authorized rooms instead of clearing when owner != initial client profile.
        val lilyRooms =
            resolveCronRoomDeliveryTargets(
                targetProfile = "lily",
                authorizedOwners = setOf("rose", "lily"),
                hostedGroupTargets = allRooms,
                clientAuthorizedRooms = allWires,
            )
        assertEquals(listOf("room:r1@rose", "room:r2@lily"), lilyRooms.map { it.wireTarget })

        // Un-granted cross-Bot client fails closed.
        assertTrue(
            resolveCronRoomDeliveryTargets(
                targetProfile = "lily",
                authorizedOwners = setOf("rose", "lily"),
                hostedGroupTargets = allRooms,
                clientAuthorizedRooms = emptySet(),
            ).isEmpty(),
        )

        // Revoked Bot loses room targets cleanly.
        assertTrue(
            resolveCronRoomDeliveryTargets(
                targetProfile = "lily",
                authorizedOwners = setOf("rose"),
                hostedGroupTargets = allRooms,
                clientAuthorizedRooms = allWires,
            ).isEmpty(),
        )
        assertEquals(
            listOf("room:r1@rose"),
            resolveCronRoomDeliveryTargets(
                targetProfile = "rose",
                authorizedOwners = setOf("rose"),
                hostedGroupTargets = allRooms,
                clientAuthorizedRooms = allWires,
            ).map { it.wireTarget },
        )

        // Room delivery labels preserve the actual host profile, never substituting the current Bot.
        assertEquals("群聊 · 百合群（lily）", formatCronDeliverLabel("room:r2@lily", allRooms))
        assertEquals("托管群聊（归属 lily）", formatCronDeliverLabel("room:r2@lily", emptyList()))
    }

    @Test
    fun scriptOnlyDraftRoundTripsExtendedFieldsAndReservesCleanly() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val store = ScheduledDraftStore(prefs)
        val slot = store.open("rose", overview = false, initialPrompt = null)
        val draft =
            ScheduledDraft(
                target = "rose",
                title = "Disk Probe",
                prompt = "",
                kind = CronScheduleKind.DAILY,
                date = LocalDate.of(2026, 12, 24),
                time = LocalTime.of(8, 0),
                deliver = "local",
                script = "df -h",
                noAgent = true,
                skillsCsv = "ops, alerts",
                failureDeliver = "push",
                wrapResponse = false,
            )
        assertTrue(slot.edit(draft))

        val reopened = ScheduledDraftStore(prefs).open("rose", overview = false, initialPrompt = null)
        assertEquals(draft, reopened.draft)

        val payload =
            buildCronTaskPayload(
                original = null,
                input =
                    CronTaskWriteInput(
                        name = "Disk Probe",
                        prompt = "",
                        schedule = CronScheduleInput(CronScheduleKind.DAILY, hour = 8, minute = 0),
                        deliver = "local",
                    ),
                advancedOptions = CronAdvancedOptionsInput(catchUp = false, graceMinutes = 0),
                extendedOptions =
                    CronExtendedFieldsInput(
                        script = "df -h",
                        noAgent = true,
                        skills = listOf("ops", "alerts"),
                        failureDeliver = "push",
                        wrapResponse = false,
                    ),
            )
        assertTrue(reopened.reserve("rose", payload = payload))
        assertTrue(ScheduledDraftStore(prefs).open("rose", overview = false, initialPrompt = null).submitted)
    }

    @Test
    fun cacheJsonRoundTripPreservesExtendedFieldsNotepadIncidentsAndPristinePausedDraft() {
        val draftId = UUID.fromString("13c91ebe-c99a-4a48-b161-8a2ade158280")
        val raw =
            jobJson("rose", enabled = false, state = "paused")
                .put("model", "claude-sonnet-4-6")
                .put("provider", "anthropic")
                .put("reasoning_effort", "high")
                .put("repeat", 5)
                .put("catch_up", true)
                .put("grace_minutes", 30)
                .put("skills", JSONArray().put("ops"))
                .put("script", "echo ok")
                .put("no_agent", true)
                .put("failure_deliver", "push")
                .put("jitter_seconds", 45)
                .put("wrap_response", false)
                .put("notepad", "Check threshold")
                .put(
                    "incidents",
                    JSONArray().put(
                        JSONObject()
                            .put("id", "inc-1")
                            .put("status", "open")
                            .put("summary", "503 error")
                            .put("started_at", "2026-12-20T09:00:00Z")
                            .put("count", 2),
                    ),
                ).put("created_at", "2026-12-20T08:00:00Z")
                .put("paused_at", "2026-12-20T08:00:00Z")
                .put("paused_draft", JSONObject().put("id", draftId.toString()).put("digest", "a".repeat(64)))

        val original = ScheduledTask.decode(raw)
        val roundTripped = ScheduledTask.decode(original.toCacheJson())

        assertEquals(original.model, roundTripped.model)
        assertEquals(original.provider, roundTripped.provider)
        assertEquals(original.reasoningEffort, roundTripped.reasoningEffort)
        assertEquals(original.repeat, roundTripped.repeat)
        assertEquals(original.catchUp, roundTripped.catchUp)
        assertEquals(original.graceMinutes, roundTripped.graceMinutes)
        assertEquals(original.skills, roundTripped.skills)
        assertEquals(original.script, roundTripped.script)
        assertEquals(original.noAgent, roundTripped.noAgent)
        assertEquals(original.failureDeliver, roundTripped.failureDeliver)
        assertEquals(original.jitterSeconds, roundTripped.jitterSeconds)
        assertEquals(original.wrapResponse, roundTripped.wrapResponse)
        assertEquals(original.notepad, roundTripped.notepad)
        assertEquals(original.incidents, roundTripped.incidents)
        assertNotNull(roundTripped.pausedDraft)
        assertEquals(draftId, roundTripped.pausedDraft?.id)
        assertTrue(roundTripped.pausedDraft?.pristine == true)
        assertTrue(roundTripped.pausedDraft?.unchanged == true)
    }

    @Test
    fun crossBotSameIdDeletionRemovesOnlyTheOwnerRowAndPreservesOtherBot() =
        runBlocking {
            val roseTask = ScheduledTask.decode(jobJson("rose"))
            val lilyTask = ScheduledTask.decode(jobJson("lily"))
            val roseMulti = MultiBotCronJobItem("rose", "Rose", roseTask)
            val lilyMulti = MultiBotCronJobItem("lily", "Lily", lilyTask)

            // Deleting lily's task with the same ID must NOT remove rose's row from jobs or multiBotJobs.
            val (jobsAfterLilyDelete, multiAfterLilyDelete) =
                removeScheduledTaskRows(
                    taskId = jobId,
                    ownerProfile = "lily",
                    currentProfile = "rose",
                    jobs = listOf(roseTask),
                    multiBotJobs = listOf(roseMulti, lilyMulti),
                )
            assertEquals(listOf(roseTask), jobsAfterLilyDelete)
            assertEquals(listOf(roseMulti), multiAfterLilyDelete)

            // Deleting rose's task removes ONLY rose's row and preserves lily's row.
            val (jobsAfterRoseDelete, multiAfterRoseDelete) =
                removeScheduledTaskRows(
                    taskId = jobId,
                    ownerProfile = "rose",
                    currentProfile = "rose",
                    jobs = listOf(roseTask, lilyTask),
                    multiBotJobs = listOf(roseMulti, lilyMulti),
                )
            assertEquals(listOf(lilyTask), jobsAfterRoseDelete)
            assertEquals(listOf(lilyMulti), multiAfterRoseDelete)

            // Cache removal scoped by ownerProfile preserves another Bot's same-ID task and detail.
            val cache = WorkspaceReadCache(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
            cache.read("tasks/list", force = true) {
                JSONArray().put(roseTask.toCacheJson()).put(lilyTask.toCacheJson()).toString()
            }
            cache.read("tasks/item/$jobId/detail", force = true) {
                lilyTask.toCacheJson().toString()
            }
            cache.removeCachedJob(jobId, ownerProfile = "rose")
            val remainingJobs = requireNotNull(cache.cachedJobs())
            assertEquals(listOf("lily"), remainingJobs.map { it.profile })
            assertEquals("lily", cache.cachedJob(jobId)?.profile)

            // Removing lily's task clears lily's row and its matching detail.
            cache.removeCachedJob(jobId, ownerProfile = "lily")
            assertTrue(requireNotNull(cache.cachedJobs()).isEmpty())
            assertNull(cache.cachedJob(jobId))
        }

    @Test
    fun jitterUpperBoundPausedReasonPutAndReadOnlyWriteGatesFailBeforeWire() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val writable = ScheduledTaskClient(server.url("/"), OkHttpClient(), "rose", allowItemWrites = true)
                val readOnly = ScheduledTaskClient(server.url("/"), OkHttpClient(), "rose", allowItemWrites = false)

                // Upstream v1.0.8 MAX_JITTER_SECONDS is 3600 (1 hour); >3600 must fail locally before any request.
                val overJitterErr =
                    runCatching {
                        writable.edit(jobId, JSONObject().put("jitter_seconds", 3_601))
                    }.exceptionOrNull()
                assertTrue(overJitterErr is IllegalArgumentException)

                // paused_reason is POST-only in upstream v1.0.8; PUT must fail locally before any request.
                val pausedReasonPutErr =
                    runCatching {
                        writable.edit(jobId, JSONObject().put("paused_reason", "manual"))
                    }.exceptionOrNull()
                assertTrue(pausedReasonPutErr is IllegalArgumentException)

                // Read-only client (!allowItemWrites) must fail closed on all single-item mutations with 0 wire calls.
                assertTrue(runCatching { readOnly.edit(jobId, JSONObject().put("name", "Updated")) }.exceptionOrNull() is ApiException)
                assertTrue(runCatching { readOnly.act(jobId, TaskAction.PAUSE) }.exceptionOrNull() is ApiException)
                assertTrue(runCatching { readOnly.deleteJob(jobId) }.exceptionOrNull() is ApiException)
                assertTrue(readOnly.cancelRun(jobId) is CronCancelOutcome.Rejected)
                assertTrue(
                    runCatching {
                        readOnly.create(
                            JSONObject()
                                .put("name", "Daily")
                                .put("prompt", "Check")
                                .put("schedule", "0 9 * * *")
                                .put("reasoning_effort", "high"),
                        )
                    }.exceptionOrNull() is ApiException,
                )
                assertEquals(0, server.requestCount)
            }
        }

    @Test
    fun legacyStringAttachToSessionDraftLoadsWithoutClassCastException() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val legacyJson =
            JSONObject()
                .put("version", 1)
                .put("revision", UUID.randomUUID().toString())
                .put("draftId", UUID.randomUUID().toString())
                .put("submitted", false)
                .put("target", "rose")
                .put("title", "Legacy Draft")
                .put("prompt", "Check logs")
                .put("kind", CronScheduleKind.DAILY.name)
                .put("date", LocalDate.of(2026, 12, 24).toString())
                .put("time", LocalTime.of(9, 0).toString())
                .put("weekdays", "1")
                .put("day", 1)
                .put("interval", 30)
                .put("unit", CronIntervalUnit.MINUTES.name)
                .put("repeat", "")
                .put("catchUp", false)
                .put("grace", 60)
                .put("attachToSession", "legacy-session-id")
                .toString()
        prefs.edit().putString("draft:rose:false:blank", legacyJson).commit()

        val reopened = ScheduledDraftStore(prefs).open("rose", overview = false, initialPrompt = null)
        assertFalse(reopened.invalid)
        assertEquals("Legacy Draft", reopened.draft?.title)
        assertNull(reopened.draft?.attachToSession)
    }

    @Test
    fun draftRoundTripsCatchUpUnlimitedAndCatchUpOffFlagsAndProducesExpectedPayload() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val store = ScheduledDraftStore(prefs)
        val original =
            ScheduledTask.decode(
                jobJson("rose", enabled = true, state = "scheduled")
                    .put("catch_up", false)
                    .put("grace_minutes", 15),
            )
        val origAdv = resolveCronEditorInitialAdvancedOptions(original, null)
        val input = CronTaskWriteInput(name = original.name, prompt = original.prompt, schedule = null, deliver = "local")

        // 1. Draft saved after selecting "不限时间" restores catchUpUnlimited=true, catchUpTouched=true.
        val unlimitedSlot = store.open("rose", overview = false, initialPrompt = null)
        val unlimitedDraft =
            ScheduledDraft(
                target = "rose",
                title = original.name,
                prompt = original.prompt,
                kind = CronScheduleKind.DAILY,
                date = LocalDate.of(2026, 12, 24),
                time = LocalTime.of(9, 0),
                catchUp = true,
                catchUpUnlimited = true,
                catchUpTouched = true,
                grace = 15,
            )
        assertTrue(unlimitedSlot.edit(unlimitedDraft))
        val restoredUnlimited = requireNotNull(ScheduledDraftStore(prefs).open("rose", overview = false, initialPrompt = null).draft)
        assertTrue(restoredUnlimited.catchUp)
        assertTrue(restoredUnlimited.catchUpUnlimited)
        assertTrue(restoredUnlimited.catchUpTouched)
        val (uCatchUp, uGrace) =
            resolveEditorCatchUpFields(
                original = origAdv,
                preserveUnedited = false,
                usesCronClock = true,
                catchUpEnabled = restoredUnlimited.catchUp,
                catchUpUnlimited = restoredUnlimited.catchUpUnlimited,
                catchUpTouched = restoredUnlimited.catchUpTouched,
                graceMinutes = restoredUnlimited.grace,
            )
        val unlimitedPayload =
            buildCronTaskPayload(
                original = original,
                input = input,
                advancedOptions = origAdv?.copy(catchUp = uCatchUp, graceMinutes = uGrace),
                originalAdvancedOptions = origAdv,
            )
        assertEquals(true, unlimitedPayload.getBoolean("catch_up"))
        assertTrue(unlimitedPayload.has("grace_minutes") && unlimitedPayload.isNull("grace_minutes"))

        // 2. Draft saved after turning catch-up OFF restores catchUp=false, catchUpTouched=true and clears grace_minutes.
        val offSlot = ScheduledDraftStore(prefs).open("rose", overview = false, initialPrompt = null)
        assertTrue(offSlot.edit(unlimitedDraft.copy(catchUp = false, catchUpUnlimited = false, catchUpTouched = true)))
        val restoredOff = requireNotNull(ScheduledDraftStore(prefs).open("rose", overview = false, initialPrompt = null).draft)
        assertFalse(restoredOff.catchUp)
        assertFalse(restoredOff.catchUpUnlimited)
        assertTrue(restoredOff.catchUpTouched)
        val (oCatchUp, oGrace) =
            resolveEditorCatchUpFields(
                original = origAdv,
                preserveUnedited = false,
                usesCronClock = true,
                catchUpEnabled = restoredOff.catchUp,
                catchUpUnlimited = restoredOff.catchUpUnlimited,
                catchUpTouched = restoredOff.catchUpTouched,
                graceMinutes = restoredOff.grace,
            )
        val offPayload =
            buildCronTaskPayload(
                original = original,
                input = input,
                advancedOptions = origAdv?.copy(catchUp = oCatchUp, graceMinutes = oGrace),
                originalAdvancedOptions = origAdv,
            )
        assertEquals(false, offPayload.getBoolean("catch_up"))
        assertEquals(0, offPayload.getInt("grace_minutes"))
    }
}
