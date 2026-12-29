package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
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
import java.util.concurrent.TimeUnit

class ScheduledTaskFullParityTest {
    private val jobId = "aabbccddeeff"

    private fun json(
        body: String,
        code: Int = 200,
    ): MockResponse =
        MockResponse()
            .setResponseCode(code)
            .setHeader("Content-Type", "application/json")
            .setBody(body)

    private fun fullJobJson(
        profile: String = "rose",
        state: String = "scheduled",
        enabled: Boolean = true,
    ): JSONObject =
        JSONObject()
            .put("id", jobId)
            .put("profile", profile)
            .put("profile_name", profile)
            .put("name", "Full Parity Job")
            .put("prompt", "Check system metrics")
            .put("schedule", JSONObject().put("kind", "cron").put("expr", "*/15 9-17 * * 1-5"))
            .put("schedule_display", "Every 15m business hours")
            .put("enabled", enabled)
            .put("state", state)
            .put("deliver", "local")
            .put("failure_deliver", "push")
            .put("skills", JSONArray().put("ops").put("alerts"))
            .put("skill", "ops")
            .put("model", "claude-sonnet-4-6")
            .put("provider", "anthropic")
            .put("base_url", "https://api.anthropic.com")
            .put("reasoning_effort", "high")
            .put("script", "echo ok")
            .put("no_agent", false)
            .put("monitor_script", "curl -sf http://localhost/health")
            .put("monitor_url", "https://status.example.com/api")
            .put("context_from", JSONArray().put("sess-prev-1"))
            .put("origin", JSONObject().put("platform", "telegram").put("chat_name", "Ops"))
            .put("enabled_toolsets", JSONArray().put("terminal").put("web"))
            .put("workdir", "/srv/app")
            .put("attach_to_session", true)
            .put("timezone", "Asia/Shanghai")
            .put("grace_minutes", 30)
            .put("jitter_seconds", 45)
            .put("catch_up", true)
            .put("wrap_response", false)
            .put("repeat", 5)
            .put("notepad", "Remember to verify disk threshold after migration.")
            .put(
                "incidents",
                JSONArray().put(
                    JSONObject()
                        .put("id", "inc-1")
                        .put("status", "open")
                        .put("summary", "Health check returned 503")
                        .put("started_at", "2026-12-20T09:00:00Z")
                        .put("count", 2),
                ),
            )

    @Test
    fun killSwitchRemovedAndFullCrudLifecycleWorksByDefault() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val client = ScheduledTaskClient(server.url("/"), OkHttpClient(), "rose")
                assertTrue("allowItemWrites must default to true", client.allowItemWrites)

                val createdJson = fullJobJson(profile = "rose")
                // 1. Create with POST-native + PUT-only follow-up fields
                server.enqueue(json(createdJson.toString()))
                server.enqueue(json(createdJson.toString()))
                val created =
                    client.create(
                        JSONObject()
                            .put("name", "Full Parity Job")
                            .put("prompt", "Check system metrics")
                            .put("schedule", "*/15 9-17 * * 1-5")
                            .put("deliver", "local")
                            .put("script", "echo ok")
                            .put("no_agent", false)
                            .put("skills", JSONArray().put("ops").put("alerts"))
                            .put("context_from", JSONArray().put("sess-prev-1"))
                            .put("enabled_toolsets", JSONArray().put("terminal").put("web"))
                            .put("workdir", "/srv/app")
                            .put("base_url", "https://api.anthropic.com")
                            .put("wrap_response", false)
                            .put("reasoning_effort", "high")
                            .put("failure_deliver", "push")
                            .put("monitor_script", "curl -sf http://localhost/health")
                            .put("monitor_url", "https://status.example.com/api")
                            .put("jitter_seconds", 45)
                            .put("attach_to_session", true),
                    )
                assertEquals(jobId, created.id)
                assertEquals(true, created.attachToSession)
                assertEquals(listOf("ops", "alerts"), created.skills)
                assertEquals("echo ok", created.script)
                assertEquals("https://status.example.com/api", created.monitorUrl)
                assertEquals("push", created.failureDeliver)
                assertEquals(45, created.jitterSeconds)
                assertEquals("high", created.reasoningEffort)
                assertEquals("Remember to verify disk threshold after migration.", created.notepad)
                assertEquals(1, created.incidents.size)
                assertEquals("Health check returned 503", created.incidents.single().message)
                assertEquals(2, created.incidents.single().count)

                val postReq = server.takeRequest()
                assertEquals("POST", postReq.method)
                assertEquals("/api/cron/jobs?profile=rose", postReq.path)
                val postBody = JSONObject(postReq.body.readUtf8())
                assertEquals("*/15 9-17 * * 1-5", postBody.getString("schedule"))
                assertFalse("PUT-only fields must split out of POST", postBody.has("reasoning_effort"))
                assertFalse("PUT-only fields must split out of POST", postBody.has("jitter_seconds"))

                val followUpPut = server.takeRequest()
                assertEquals("PUT", followUpPut.method)
                assertEquals("/api/cron/jobs/$jobId?profile=rose", followUpPut.path)
                val followUpUpdates = JSONObject(followUpPut.body.readUtf8()).getJSONObject("updates")
                assertEquals("high", followUpUpdates.getString("reasoning_effort"))
                assertEquals(45, followUpUpdates.getInt("jitter_seconds"))
                assertEquals("push", followUpUpdates.getString("failure_deliver"))
                assertEquals("https://status.example.com/api", followUpUpdates.getString("monitor_url"))

                // 2. PUT edit
                server.enqueue(json(JSONArray().put(createdJson).toString()))
                server.enqueue(json(fullJobJson().put("jitter_seconds", 90).toString()))
                val edited = client.edit(jobId, JSONObject().put("jitter_seconds", 90).put("reasoning_effort", "xhigh"))
                assertEquals(90, edited.jitterSeconds)
                server.takeRequest() // refresh list
                val editReq = server.takeRequest()
                assertEquals("PUT", editReq.method)

                // 3. Pause, Resume, Trigger
                for (action in listOf(TaskAction.PAUSE, TaskAction.RESUME, TaskAction.TRIGGER)) {
                    server.enqueue(json(JSONArray().put(createdJson).toString()))
                    server.enqueue(json(fullJobJson(state = if (action == TaskAction.PAUSE) "paused" else "scheduled").toString()))
                    client.act(jobId, action)
                    server.takeRequest() // list
                    val actReq = server.takeRequest()
                    assertEquals("POST", actReq.method)
                    assertEquals("/api/cron/jobs/$jobId/${action.path}?profile=rose", actReq.path)
                }

                // 4. Cancel Run (requires live_execution.id)
                val runningWithId =
                    JSONObject(createdJson.toString())
                        .put("live_execution", JSONObject().put("id", "exec-1").put("status", "running"))
                server.enqueue(json(JSONArray().put(runningWithId).toString()))
                server.enqueue(
                    json(
                        JSONObject()
                            .put("job_id", jobId)
                            .put("execution_id", "exec-1")
                            .put("cancelled", true)
                            .put("profile", "rose")
                            .toString(),
                    ),
                )
                assertEquals(CronCancelOutcome.Cancelled, client.cancelRun(jobId))
                server.takeRequest() // list
                val cancelReq = server.takeRequest()
                assertEquals("POST", cancelReq.method)
                assertEquals("/api/cron/jobs/$jobId/cancel?profile=rose", cancelReq.path)

                // 5. Delete
                server.enqueue(json(JSONArray().put(createdJson).toString()))
                server.enqueue(json(JSONObject().put("ok", true).toString()))
                client.deleteJob(jobId)
                server.takeRequest() // list
                val delReq = server.takeRequest()
                assertEquals("DELETE", delReq.method)
                assertEquals("/api/cron/jobs/$jobId?profile=rose", delReq.path)
            }
        }

    @Test
    fun blueprintsCatalogAndInstantiateEndpointWorkAndEnforceCrossBotOwnership() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val roseClient = ScheduledTaskClient(server.url("/"), OkHttpClient(), "rose")
                val blueprintCatalog =
                    JSONObject().put(
                        "blueprints",
                        JSONArray().put(
                            JSONObject()
                                .put("key", "morning-brief")
                                .put("title", "Morning Brief")
                                .put("description", "Daily summary")
                                .put("source", "plugin")
                                .put("plugin", "briefing")
                                .put("schedule", "0 8 * * *")
                                .put(
                                    "fields",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("name", "topic")
                                            .put("label", "Topic")
                                            .put("required", true)
                                            .put("default", "tech"),
                                    ),
                                ),
                        ),
                    )
                server.enqueue(json(blueprintCatalog.toString()))
                val catalog = roseClient.blueprints()
                assertEquals(1, catalog.size)
                assertEquals("morning-brief", catalog.single().key)
                assertEquals("briefing", catalog.single().plugin)
                assertEquals(
                    "topic",
                    catalog
                        .single()
                        .fields
                        .single()
                        .name,
                )
                server.takeRequest()

                // Instantiate succeeds when returned job belongs to active profile ("rose")
                server.enqueue(json(fullJobJson(profile = "rose").toString()))
                val created = roseClient.instantiateBlueprint("morning-brief", mapOf("topic" to "AI"))
                assertEquals("rose", created.profile)
                val instReq = server.takeRequest()
                assertEquals("POST", instReq.method)
                assertEquals("/api/cron/blueprints/instantiate?profile=rose", instReq.path)
                val instBody = JSONObject(instReq.body.readUtf8())
                assertEquals("morning-brief", instBody.getString("blueprint"))
                assertEquals("AI", instBody.getJSONObject("values").getString("topic"))

                // Cross-bot isolation: if server returns a job belonging to "lily" while client is "rose", fail closed with 403!
                server.enqueue(json(fullJobJson(profile = "lily").toString()))
                val crossBot = runCatching { roseClient.instantiateBlueprint("morning-brief", mapOf("topic" to "AI")) }.exceptionOrNull()
                assertTrue(crossBot is ApiException && crossBot.httpCode == 403)
            }
        }

    @Test
    fun scriptOnlyNoAgentTaskAllowsEmptyPromptAndRawCronExpression() {
        val payload =
            buildCronTaskPayload(
                original = null,
                input = CronTaskWriteInput(name = "Disk Check", prompt = "", schedule = null, deliver = "local"),
                extendedOptions =
                    CronExtendedFieldsInput(
                        rawScheduleExpr = "*/10 * * * *",
                        script = "df -h",
                        noAgent = true,
                        jitterSeconds = 15,
                    ),
            )
        assertEquals("*/10 * * * *", payload.getString("schedule"))
        assertEquals("df -h", payload.getString("script"))
        assertEquals(true, payload.getBoolean("no_agent"))
        assertEquals(15, payload.getInt("jitter_seconds"))
    }

    @Test
    fun createWithOptionalReasoningSendsSinglePutAndPreservesPartialFailureWarning() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val client = ScheduledTaskClient(server.url("/"), OkHttpClient(), "rose", allowItemWrites = true)
                val input =
                    CronTaskWriteInput(
                        name = "Morning Brief",
                        prompt = "Summarize overnight alerts",
                        schedule = CronScheduleInput(CronScheduleKind.DAILY, hour = 8, minute = 30),
                        deliver = "local",
                    )
                val advanced = CronAdvancedOptionsInput(reasoningEffort = "high")

                // Case 1: Single POST (without reasoning_effort) + single list refresh + single PUT (with reasoning_effort)
                server.enqueue(json(fullJobJson(profile = "rose").toString()))
                server.enqueue(json(JSONArray().put(fullJobJson(profile = "rose")).toString()))
                server.enqueue(json(fullJobJson(profile = "rose").toString()))
                val ok = client.createWithOptionalReasoning(input, advanced)
                assertTrue(ok.reasoningApplied)
                assertNull(ok.warning)
                assertEquals(3, server.requestCount)
                val postReq = server.takeRequest()
                assertEquals("POST", postReq.method)
                assertFalse(JSONObject(postReq.body.readUtf8()).has("reasoning_effort"))
                assertEquals("GET", server.takeRequest().method) // writableJob list refresh
                val putReq = server.takeRequest()
                assertEquals("PUT", putReq.method)
                assertEquals("high", JSONObject(putReq.body.readUtf8()).getJSONObject("updates").getString("reasoning_effort"))

                // Case 2: Follow-up PUT fails -> does NOT throw; returns created task + non-null warning
                server.enqueue(json(fullJobJson(profile = "rose").toString()))
                server.enqueue(json(JSONArray().put(fullJobJson(profile = "rose")).toString()))
                server.enqueue(json("""{"detail":"server error"}""", code = 500))
                val partial = client.createWithOptionalReasoning(input, advanced)
                assertFalse(partial.reasoningApplied)
                assertNotNull(partial.warning)
                server.takeRequest()
                server.takeRequest()
                server.takeRequest()

                // Case 3: Read-only client (!allowItemWrites) sends ONLY POST and returns warning; visibility gated on allowEdit
                assertFalse(shouldShowCronReasoningEffortField(isEditingExisting = false, allowEdit = false))
                assertTrue(shouldShowCronReasoningEffortField(isEditingExisting = false, allowEdit = true))
                val readOnly = ScheduledTaskClient(server.url("/"), OkHttpClient(), "rose", allowItemWrites = false)
                server.enqueue(json(fullJobJson(profile = "rose").toString()))
                val restricted = readOnly.createWithOptionalReasoning(input, advanced)
                assertFalse(restricted.reasoningApplied)
                assertNotNull(restricted.warning)
                assertEquals("POST", server.takeRequest().method)
            }
        }

    @Test
    fun submitCreationFailsClosedWhenPutOnlyFieldsUsedWithPausedOrReadOnlyClient() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val readOnly = ScheduledTaskClient(server.url("/"), OkHttpClient(), "rose", allowItemWrites = false)
                val payloadWithPutOnly =
                    JSONObject()
                        .put("name", "Guarded Task")
                        .put("prompt", "Check health")
                        .put("schedule", "0 9 * * *")
                        .put("deliver", "local")
                        .put("jitter_seconds", 30)
                val err = runCatching { readOnly.create(payloadWithPutOnly) }.exceptionOrNull()
                assertTrue(err is ApiException && err.httpCode == 403)
                assertEquals("Read-only client must fail closed with 0 outbound HTTP calls", 0, server.requestCount)

                // Paused draft creation must also fail closed upfront before POSTing PUT-only fields
                val draftId = UUID.randomUUID()
                val installId = "1".repeat(32)
                server.enqueue(
                    json(
                        JSONObject()
                            .put("profile", "rose")
                            .put("install_id", installId)
                            .toString(),
                    ),
                )
                val target = readOnly.pausedTarget(draftId)
                assertEquals(1, server.requestCount)
                val pausedErr = runCatching { readOnly.createPaused(payloadWithPutOnly, target) }.exceptionOrNull()
                assertTrue(pausedErr is ApiException && pausedErr.httpCode == 400)
                assertEquals("Paused create must reject PUT-only fields before POST", 1, server.requestCount)
            }
        }

    @Test
    fun buildCronTaskPayloadPreservesComplexScheduleUnlessExplicitlyReplacedAndClearsToolsets() {
        val original =
            ScheduledTask(
                id = jobId,
                name = "Complex Job",
                prompt = "Run report",
                schedule =
                    TaskSchedule(
                        kind = "cron",
                        value = "*/15 9-17 * * 1-5",
                        display = "Every 15m business hours",
                        preserveOriginal = true,
                    ),
                enabled = true,
                state = "scheduled",
                next = "",
                last = "",
                lastStatus = "",
                lastError = "",
                deliveryError = "",
                profile = "rose",
                deliver = "local",
                enabledToolsets = listOf("terminal", "web"),
            )
        val visualInput =
            CronTaskWriteInput(
                name = "Complex Job",
                prompt = "Updated prompt",
                schedule = CronScheduleInput(CronScheduleKind.DAILY, hour = 9, minute = 0),
                deliver = "local",
            )
        // Default replacePreservedSchedule = false MUST preserve the complex schedule
        val preserved =
            buildCronTaskPayload(
                original = original,
                input = visualInput,
                extendedOptions = CronExtendedFieldsInput(enabledToolsets = emptyList()),
            )
        assertFalse("Preserved schedule must not be overwritten implicitly", preserved.has("schedule"))
        assertEquals("Updated prompt", preserved.getString("prompt"))
        assertTrue(
            "Clearing enabled_toolsets must emit explicit null",
            preserved.has("enabled_toolsets") &&
                preserved.isNull("enabled_toolsets"),
        )

        // Explicit replacePreservedSchedule = true replaces the schedule
        val replaced =
            buildCronTaskPayload(
                original = original,
                input = visualInput,
                replacePreservedSchedule = true,
            )
        assertTrue(replaced.has("schedule"))
    }

    @Test
    fun scheduledDraftStoreRoundTripsRawScheduleExprAndBlueprintValidationEnforcesRequiredFields() {
        val store = ScheduledDraftStore()
        val slot = store.open(profile = "rose", overview = false, initialPrompt = null)
        val draft =
            ScheduledDraft(
                target = "rose",
                title = "Raw Cron Draft",
                prompt = "Check cluster",
                kind = CronScheduleKind.DAILY,
                date = LocalDate.of(2026, 12, 25),
                time = LocalTime.of(9, 0),
                rawScheduleExpr = "*/15 9-17 * * 1-5",
            )
        assertTrue(slot.edit(draft))
        val reopened = store.open(profile = "rose", overview = false, initialPrompt = null)
        assertEquals("*/15 9-17 * * 1-5", reopened.draft?.rawScheduleExpr)
        assertEquals("*/15 9-17 * * 1-5", reopened.draft?.creationFields()?.getString("schedule"))

        val blueprint =
            CronBlueprintItem(
                key = "ops-alert",
                title = "Ops Alert",
                fields =
                    listOf(
                        CronBlueprintField(name = "channel", label = "通知频道", required = true),
                        CronBlueprintField(name = "note", label = "备注", required = false),
                    ),
            )
        val missingError = validateBlueprintInstantiateValues(blueprint, mapOf("channel" to "   ", "note" to ""))
        assertNotNull(missingError)
        assertTrue(missingError.orEmpty().contains("通知频道"))
        assertNull(validateBlueprintInstantiateValues(blueprint, mapOf("channel" to "#ops", "note" to "")))
    }

    @Test
    fun buildCronTaskPayloadClearsModelRepeatReasoningAndHandlesCatchUpAndGraceSemantics() {
        // Simple parseable daily schedule allows editing repeat/catch_up/grace_minutes directly.
        val original =
            ScheduledTask.decode(
                fullJobJson(profile = "rose")
                    .put("schedule", JSONObject().put("kind", "cron").put("expr", "0 9 * * *"))
                    .put("schedule_display", "Daily at 09:00")
                    .put("catch_up", false)
                    .put("grace_minutes", 15),
            )
        assertFalse(original.schedule.preserveOriginal)
        val input =
            CronTaskWriteInput(
                name = "Full Parity Job",
                prompt = "Check system metrics",
                schedule = null,
                deliver = "local",
            )
        val origAdv =
            CronAdvancedOptionsInput(
                model = original.model,
                provider = original.provider,
                reasoningEffort = original.reasoningEffort,
                repeat = original.repeat,
                catchUp = original.catchUp,
                graceMinutes = original.graceMinutes,
            )
        val cleared =
            buildCronTaskPayload(
                original = original,
                input = input,
                advancedOptions =
                    CronAdvancedOptionsInput(
                        model = null,
                        provider = null,
                        reasoningEffort = null,
                        repeat = null,
                        catchUp = false,
                        graceMinutes = 0,
                    ),
                originalAdvancedOptions = origAdv,
                extendedOptions = CronExtendedFieldsInput(attachToSession = null),
                clearRepeat = true,
            )
        assertTrue(cleared.has("model") && cleared.isNull("model"))
        assertTrue(cleared.has("provider") && cleared.isNull("provider"))
        assertTrue(cleared.has("repeat") && cleared.isNull("repeat"))
        assertTrue(cleared.has("reasoning_effort") && cleared.isNull("reasoning_effort"))
        assertTrue(cleared.has("attach_to_session") && cleared.isNull("attach_to_session"))
        assertEquals(false, cleared.getBoolean("catch_up"))
        assertEquals(0, cleared.getInt("grace_minutes"))

        // Readback of grace_minutes=0 + catch_up=false: late 10 min does NOT catch up.
        val readbackOff =
            ScheduledTask.decode(
                fullJobJson()
                    .put("schedule", JSONObject().put("kind", "cron").put("expr", "0 9 * * *"))
                    .put("catch_up", false)
                    .put("grace_minutes", 0),
            )
        assertEquals(false, readbackOff.catchUp)
        assertEquals(0, readbackOff.graceMinutes)
        assertEquals(0, readbackOff.toAdvancedOptions().graceMinutes)
        assertFalse(cronMissedRunWithinLimit(readbackOff.catchUp, readbackOff.graceMinutes, 600L))

        // Existing false + 60 turned OFF via editor emits explicit catch_up=false + grace_minutes=0.
        val orig60 = original.copy(catchUp = false, graceMinutes = 60)
        val orig60Adv = orig60.toAdvancedOptions()
        val (offCatchUp, offGrace) =
            resolveEditorCatchUpFields(
                original = orig60Adv,
                preserveUnedited = false,
                usesCronClock = true,
                catchUpEnabled = false,
                catchUpUnlimited = false,
                catchUpTouched = true,
                graceMinutes = 60,
            )
        val off60Payload =
            buildCronTaskPayload(
                original = orig60,
                input = input,
                advancedOptions = orig60Adv.copy(catchUp = offCatchUp, graceMinutes = offGrace),
                originalAdvancedOptions = orig60Adv,
            )
        assertEquals(false, off60Payload.getBoolean("catch_up"))
        assertEquals(0, off60Payload.getInt("grace_minutes"))

        // New task with default OFF emits explicit catch_up=false + grace_minutes=0.
        val (newOffCatchUp, newOffGrace) =
            resolveEditorCatchUpFields(
                original = null,
                preserveUnedited = false,
                usesCronClock = true,
                catchUpEnabled = false,
                catchUpUnlimited = false,
                catchUpTouched = false,
                graceMinutes = 60,
            )
        val newOffPayload =
            buildCronTaskPayload(
                original = null,
                input =
                    CronTaskWriteInput(
                        name = "New Default Off",
                        prompt = "Check metrics",
                        schedule = CronScheduleInput(CronScheduleKind.DAILY, hour = 9, minute = 0),
                        deliver = "local",
                    ),
                advancedOptions = CronAdvancedOptionsInput(catchUp = newOffCatchUp, graceMinutes = newOffGrace),
            )
        assertEquals(false, newOffPayload.getBoolean("catch_up"))
        assertEquals(0, newOffPayload.getInt("grace_minutes"))

        // Untouched editor preserves catch_up=false and grace_minutes=15 without emitting either field.
        val (keptCatchUp, keptGrace) =
            resolveEditorCatchUpFields(
                original = origAdv,
                preserveUnedited = false,
                usesCronClock = true,
                catchUpEnabled = true,
                catchUpUnlimited = false,
                catchUpTouched = false,
                graceMinutes = 15,
            )
        val untouched =
            buildCronTaskPayload(
                original = original,
                input = input.copy(name = "Renamed Only"),
                advancedOptions = origAdv.copy(catchUp = keptCatchUp, graceMinutes = keptGrace),
                originalAdvancedOptions = origAdv,
            )
        assertFalse(untouched.has("grace_minutes"))
        assertFalse(untouched.has("catch_up"))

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
        val validated = client.validateWriteFields(cleared, creating = false)
        assertTrue(validated.isNull("model") && validated.isNull("provider") && validated.isNull("repeat"))
        assertTrue(validated.isNull("attach_to_session"))

        // Switching to time-limited 15-minute catch-up emits catch_up=false + grace_minutes=15.
        val (limitedCatchUp, limitedGrace) =
            resolveEditorCatchUpFields(
                original = origAdv.copy(catchUp = true, graceMinutes = null),
                preserveUnedited = false,
                usesCronClock = true,
                catchUpEnabled = true,
                catchUpUnlimited = false,
                catchUpTouched = true,
                graceMinutes = 15,
            )
        assertEquals(false, limitedCatchUp)
        assertEquals(15, limitedGrace)
        val limitedPayload =
            buildCronTaskPayload(
                original = original.copy(catchUp = true, graceMinutes = null),
                input = input,
                advancedOptions = origAdv.copy(catchUp = limitedCatchUp, graceMinutes = limitedGrace),
                originalAdvancedOptions = origAdv.copy(catchUp = true, graceMinutes = null),
            )
        assertEquals(false, limitedPayload.getBoolean("catch_up"))
        assertEquals(15, limitedPayload.getInt("grace_minutes"))

        // Only switching to unlimited catch-up emits catch_up=true and clears grace_minutes.
        val (unlimitedCatchUp, unlimitedGrace) =
            resolveEditorCatchUpFields(
                original = origAdv,
                preserveUnedited = false,
                usesCronClock = true,
                catchUpEnabled = true,
                catchUpUnlimited = true,
                catchUpTouched = true,
                graceMinutes = 15,
            )
        assertEquals(true, unlimitedCatchUp)
        assertNull(unlimitedGrace)
        val unlimitedPayload =
            buildCronTaskPayload(
                original = original,
                input = input,
                advancedOptions = origAdv.copy(catchUp = unlimitedCatchUp, graceMinutes = unlimitedGrace),
                originalAdvancedOptions = origAdv,
            )
        assertEquals(true, unlimitedPayload.getBoolean("catch_up"))
        assertTrue(unlimitedPayload.has("grace_minutes") && unlimitedPayload.isNull("grace_minutes"))

        // Verify repeat 4th-run and 899/900/901s missed-run grace boundaries.
        assertTrue(cronRepeatAllowsNextRun(repeatLimit = 3, completedRuns = 0))
        assertTrue(cronRepeatAllowsNextRun(repeatLimit = 3, completedRuns = 2))
        assertFalse(cronRepeatAllowsNextRun(repeatLimit = 3, completedRuns = 3))
        assertTrue(cronMissedRunWithinLimit(catchUp = false, graceMinutes = 15, missedAgeSeconds = 899L))
        assertTrue(cronMissedRunWithinLimit(catchUp = false, graceMinutes = 15, missedAgeSeconds = 900L))
        assertFalse(cronMissedRunWithinLimit(catchUp = false, graceMinutes = 15, missedAgeSeconds = 901L))
        assertTrue(cronMissedRunWithinLimit(catchUp = true, graceMinutes = null, missedAgeSeconds = 901L))

        // attach_to_session validates strictly as Boolean?
        assertEquals(false, ScheduledTask.decode(fullJobJson().put("attach_to_session", false)).attachToSession)
        assertNull(ScheduledTask.decode(fullJobJson().put("attach_to_session", JSONObject.NULL)).attachToSession)
        assertNull(ScheduledTask.decode(fullJobJson().put("attach_to_session", "legacy-sid")).attachToSession)
        assertTrue(
            runCatching {
                client.validateWriteFields(JSONObject().put("attach_to_session", "not-bool"), creating = false)
            }.exceptionOrNull() is IllegalArgumentException,
        )
    }

    @Test
    fun upstreamThreeFieldMultiHourSchedulePreservesHiddenRepeatAndGraceOnNameOnlyEdit() {
        // Real upstream decode (no manual preserveOriginal): 3-field cron schedule with 0 9,10 * * 1,
        // repeat.times=3, grace_minutes=15, and no catch_up key.
        val upstreamJson =
            JSONObject()
                .put("id", jobId)
                .put("profile", "rose")
                .put("name", "Original Name")
                .put("prompt", "Check metrics")
                .put(
                    "schedule",
                    JSONObject()
                        .put("kind", "cron")
                        .put("expr", "0 9,10 * * 1")
                        .put("display", "Mondays at 09:00 and 10:00"),
                ).put("enabled", true)
                .put("state", "scheduled")
                .put("deliver", "local")
                .put("repeat", JSONObject().put("times", 3).put("completed", 0))
                .put("grace_minutes", 15)
        val decoded = ScheduledTask.decode(upstreamJson)
        assertTrue("TaskSchedule.decode must preserve unparsed multi-hour cron", decoded.schedule.preserveOriginal)
        assertEquals(3, decoded.repeat)
        assertEquals(15, decoded.graceMinutes)
        assertNull(decoded.catchUp)

        val origAdv = resolveCronEditorInitialAdvancedOptions(decoded, null)
        val (keptCatchUp, keptGrace) =
            resolveEditorCatchUpFields(
                original = origAdv,
                preserveUnedited = true,
                usesCronClock = false,
                catchUpEnabled = false,
                catchUpUnlimited = false,
                catchUpTouched = false,
                graceMinutes = 60,
            )
        val nameOnlyPayload =
            buildCronTaskPayload(
                original = decoded,
                input = CronTaskWriteInput(name = "Renamed Task", prompt = "Check metrics", schedule = null, deliver = "local"),
                advancedOptions = origAdv?.copy(repeat = null, catchUp = keptCatchUp, graceMinutes = keptGrace),
                originalAdvancedOptions = origAdv,
            )
        assertEquals(listOf("name"), nameOnlyPayload.keys().asSequence().toList())
        assertEquals("Renamed Task", nameOnlyPayload.getString("name"))
        assertFalse(nameOnlyPayload.has("repeat"))
        assertFalse(nameOnlyPayload.has("grace_minutes"))
        assertFalse(nameOnlyPayload.has("catch_up"))
        assertFalse(nameOnlyPayload.has("schedule"))
    }

    @Test
    fun rawScheduleExpressionDrivesCatchUpUiAndPayloadInsteadOfPreviousVisualKind() {
        // Switching visual DAILY -> raw "every 30m": catch-up disabled, emits neither catch_up nor grace_minutes=0.
        val intervalUsesCron = effectiveScheduleUsesCronClock(true, "every 30m", CronScheduleKind.DAILY)
        assertFalse(intervalUsesCron)
        val (iCatchUp, iGrace) =
            resolveEditorCatchUpFields(
                original = null,
                preserveUnedited = false,
                usesCronClock = intervalUsesCron,
                catchUpEnabled = false,
                catchUpUnlimited = false,
                catchUpTouched = true,
                graceMinutes = 60,
            )
        assertNull(iCatchUp)
        assertNull(iGrace)
        val intervalPayload =
            buildCronTaskPayload(
                original = null,
                input = CronTaskWriteInput(name = "Interval Raw", prompt = "Check", schedule = null, deliver = "local"),
                advancedOptions = CronAdvancedOptionsInput(catchUp = false, graceMinutes = 0),
                extendedOptions = CronExtendedFieldsInput(rawScheduleExpr = "every 30m"),
            )
        assertEquals("every 30m", intervalPayload.getString("schedule"))
        assertFalse("Interval payload must not emit grace_minutes", intervalPayload.has("grace_minutes"))
        assertFalse("Interval payload must not emit catch_up", intervalPayload.has("catch_up"))

        // Starting as visual ONCE -> raw "0 9 * * *": catch-up UI enabled, default OFF emits false + 0.
        val cronUsesClock = effectiveScheduleUsesCronClock(true, "0 9 * * *", CronScheduleKind.ONCE)
        assertTrue(cronUsesClock)
        val (cCatchUp, cGrace) =
            resolveEditorCatchUpFields(
                original = null,
                preserveUnedited = false,
                usesCronClock = cronUsesClock,
                catchUpEnabled = false,
                catchUpUnlimited = false,
                catchUpTouched = false,
                graceMinutes = 60,
            )
        val cronPayload =
            buildCronTaskPayload(
                original = null,
                input = CronTaskWriteInput(name = "Cron Raw", prompt = "Check", schedule = null, deliver = "local"),
                advancedOptions = CronAdvancedOptionsInput(catchUp = cCatchUp, graceMinutes = cGrace),
                extendedOptions = CronExtendedFieldsInput(rawScheduleExpr = "0 9 * * *"),
            )
        assertEquals("0 9 * * *", cronPayload.getString("schedule"))
        assertEquals(false, cronPayload.getBoolean("catch_up"))
        assertEquals(0, cronPayload.getInt("grace_minutes"))
    }

    @Test
    fun editingMultiHourCronInRawModePreservesRepeatUnlessExplicitlyClearedToUnlimited() {
        val original =
            ScheduledTask.decode(
                JSONObject()
                    .put("id", jobId)
                    .put("profile", "rose")
                    .put("name", "Monday Check")
                    .put("prompt", "Check status")
                    .put("schedule", JSONObject().put("kind", "cron").put("expr", "0 9,17 * * 1"))
                    .put("enabled", true)
                    .put("state", "scheduled")
                    .put("deliver", "local")
                    .put("repeat", JSONObject().put("times", 4).put("completed", 1)),
            )
        assertEquals(4, original.repeat)
        val origAdv = resolveCronEditorInitialAdvancedOptions(original, null)

        // 1. Rename only via raw mode without touching repeat -> repeat=4 preserved (omitted).
        val (renameRepeat, renameClear) =
            resolveEditorRepeatField(
                original = origAdv,
                preserveUnedited = false,
                isRecurring = effectiveScheduleIsRecurring(true, "0 9,17 * * 1", CronScheduleKind.ONCE),
                repeatTouched = false,
                repeatLimitText = "4",
            )
        assertEquals(4, renameRepeat)
        assertFalse(renameClear)
        val renamePayload =
            buildCronTaskPayload(
                original = original,
                input = CronTaskWriteInput(name = "Monday Renamed", prompt = "Check status", schedule = null, deliver = "local"),
                advancedOptions = origAdv?.copy(repeat = renameRepeat),
                originalAdvancedOptions = origAdv,
                extendedOptions = CronExtendedFieldsInput(rawScheduleExpr = "0 9,17 * * 1"),
                clearRepeat = renameClear,
            )
        assertEquals("Monday Renamed", renamePayload.getString("name"))
        assertFalse(renamePayload.has("repeat"))

        // 2. Change Monday -> Tuesday (0 9,17 * * 2) via raw mode with repeat=null, clearRepeat=false -> repeat=4 preserved.
        val tuesdayPayload =
            buildCronTaskPayload(
                original = original,
                input = CronTaskWriteInput(name = "Monday Check", prompt = "Check status", schedule = null, deliver = "local"),
                advancedOptions = CronAdvancedOptionsInput(repeat = null),
                originalAdvancedOptions = origAdv,
                extendedOptions = CronExtendedFieldsInput(rawScheduleExpr = "0 9,17 * * 2"),
                clearRepeat = false,
            )
        assertEquals("0 9,17 * * 2", tuesdayPayload.getString("schedule"))
        assertFalse("Changing day without explicitly choosing unlimited must preserve repeat=4", tuesdayPayload.has("repeat"))

        // 3. Explicit user choice of unlimited clears repeat to null.
        val (unlimitedRepeat, unlimitedClear) =
            resolveEditorRepeatField(
                original = origAdv,
                preserveUnedited = false,
                isRecurring = effectiveScheduleIsRecurring(true, "0 9,17 * * 2", CronScheduleKind.ONCE),
                repeatTouched = true,
                repeatLimitText = "",
            )
        assertNull(unlimitedRepeat)
        assertTrue(unlimitedClear)
        val unlimitedPayload =
            buildCronTaskPayload(
                original = original,
                input = CronTaskWriteInput(name = "Monday Check", prompt = "Check status", schedule = null, deliver = "local"),
                advancedOptions = origAdv?.copy(repeat = unlimitedRepeat),
                originalAdvancedOptions = origAdv,
                extendedOptions = CronExtendedFieldsInput(rawScheduleExpr = "0 9,17 * * 2"),
                clearRepeat = unlimitedClear,
            )
        assertTrue(unlimitedPayload.has("repeat") && unlimitedPayload.isNull("repeat"))
    }

    @Test
    fun cancelRequiresLiveExecutionIdAndMatchingRunIdAndTriggerRefusesPausedJobWithoutExplicitConfirm() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val client = ScheduledTaskClient(server.url("/"), OkHttpClient(), "rose", allowItemWrites = true)

                val runningNoId =
                    fullJobJson()
                        .put("state", "running")
                        .put("live_execution", JSONObject().put("status", "running"))
                assertFalse(ScheduledTask.decode(runningNoId).canCancelLiveExecution)
                assertFalse(canCancelScheduledRun(ScheduledTask.decode(runningNoId), true, true, true))
                server.enqueue(json(JSONArray().put(runningNoId).toString()))
                assertEquals(CronCancelOutcome.NotRunning, client.cancelRun(jobId))
                assertEquals(1, server.requestCount)
                assertEquals("GET", server.takeRequest().method)

                // Run changed from exec-A to exec-B -> 0 POST requests.
                val runningB =
                    fullJobJson()
                        .put("state", "running")
                        .put("live_execution", JSONObject().put("id", "exec-B").put("status", "running"))
                server.enqueue(json(JSONArray().put(runningB).toString()))
                val mismatch = client.cancelRun(jobId, expectedExecutionId = "exec-A")
                assertTrue("Expected Rejected on run ID mismatch, got $mismatch", mismatch is CronCancelOutcome.Rejected)
                assertEquals(2, server.requestCount)
                assertEquals("GET", server.takeRequest().method)

                // POST receipt missing execution_id -> Uncertain (keep pending, do not claim cancelled).
                val runningA =
                    fullJobJson()
                        .put("state", "running")
                        .put("live_execution", JSONObject().put("id", "exec-A").put("status", "running"))
                server.enqueue(json(JSONArray().put(runningA).toString()))
                server.enqueue(
                    json(
                        JSONObject()
                            .put("job_id", jobId)
                            .put("cancelled", true)
                            .put("profile", "rose")
                            .toString(),
                    ),
                )
                assertTrue(client.cancelRun(jobId, expectedExecutionId = "exec-A") is CronCancelOutcome.Uncertain)
                assertEquals("GET", server.takeRequest().method)
                assertEquals("POST", server.takeRequest().method)

                // POST receipt returning mismatched execution_id B -> Uncertain.
                server.enqueue(json(JSONArray().put(runningA).toString()))
                server.enqueue(
                    json(
                        JSONObject()
                            .put("job_id", jobId)
                            .put("execution_id", "exec-B")
                            .put("cancelled", true)
                            .put("profile", "rose")
                            .toString(),
                    ),
                )
                assertTrue(client.cancelRun(jobId, expectedExecutionId = "exec-A") is CronCancelOutcome.Uncertain)
                assertEquals("GET", server.takeRequest().method)
                assertEquals("POST", server.takeRequest().method)

                // Matching run ID and matching receipt execution_id -> Cancelled (request sent/accepted).
                server.enqueue(json(JSONArray().put(runningA).toString()))
                server.enqueue(
                    json(
                        JSONObject()
                            .put("job_id", jobId)
                            .put("execution_id", "exec-A")
                            .put("cancelled", true)
                            .put("profile", "rose")
                            .toString(),
                    ),
                )
                assertEquals(CronCancelOutcome.Cancelled, client.cancelRun(jobId, expectedExecutionId = "exec-A"))
                assertEquals("GET", server.takeRequest().method)
                assertEquals("POST", server.takeRequest().method)

                val pausedJob = fullJobJson(state = "paused", enabled = false)
                server.enqueue(json(JSONArray().put(pausedJob).toString()))
                val err = runCatching { client.act(jobId, TaskAction.TRIGGER) }.exceptionOrNull()
                assertTrue(err is ScheduledTaskPausedException && err.httpCode == 409 && !err.maybeAccepted)
                val pausedNotice = scheduledFailure(err as ApiException, ScheduledOperation.RUN)
                assertEquals("该任务当前已暂停，请先确认启用后再立即执行", pausedNotice)
                assertFalse(pausedNotice.contains("正在运行"))
                assertEquals(9, server.requestCount)
                assertEquals("GET", server.takeRequest().method)

                server.enqueue(json(JSONArray().put(pausedJob).toString()))
                server.enqueue(json(fullJobJson(state = "scheduled", enabled = true).toString()))
                val triggered = client.act(jobId, TaskAction.TRIGGER, allowPausedTrigger = true)
                assertTrue(triggered.enabled)
                assertEquals("GET", server.takeRequest().method)
                assertEquals("POST", server.takeRequest().method)
            }
        }

    @Test
    fun preMigrationClientContractPreservesGuardMappingDeleteBlankBodyMalformedWriteOversizeAndReadAccess() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                // 1. Wire-time writeGuard throwing non-ApiException -> 403 taskOwnerChanged with 0 wire writes
                //    on both request() and requestStrict().
                var allow = true
                val guardedClient =
                    ScheduledTaskClient(
                        server.url("/"),
                        OkHttpClient(),
                        "rose",
                        allowItemWrites = true,
                        writeGuard = NativeWriteGuard { if (!allow) throw IllegalStateException("owner lost") },
                    )
                server.enqueue(
                    json(
                        JSONArray()
                            .put(
                                fullJobJson().put(
                                    "live_execution",
                                    JSONObject().put("id", "exec-1").put("status", "running"),
                                ),
                            ).toString(),
                    ),
                )
                assertEquals(1, guardedClient.list().size)
                server.takeRequest()
                val reqCountBefore = server.requestCount
                allow = false
                val createErr =
                    runCatching {
                        guardedClient.create(
                            JSONObject()
                                .put("name", "Guarded")
                                .put("prompt", "Check")
                                .put("schedule", "0 9 * * *")
                                .put("deliver", "local"),
                        )
                    }.exceptionOrNull()
                assertTrue(createErr is ApiException && createErr.httpCode == 403)
                assertTrue(guardedClient.cancelRun(jobId) is CronCancelOutcome.Rejected)
                assertEquals("Guarded cancelRun must send 0 GET/POST requests", reqCountBefore, server.requestCount)
                assertNull(server.takeRequest(100, java.util.concurrent.TimeUnit.MILLISECONDS))

                // Wire-level guard abort during enqueue (interceptor runs after checkRequestOwner!)
                var calls = 0
                val wireGuardClient =
                    ScheduledTaskClient(
                        server.url("/"),
                        OkHttpClient
                            .Builder()
                            .addInterceptor { chain ->
                                val tag = chain.request().tag(NativeWriteGuard::class.java)
                                if (tag != null && chain.request().method != "GET") {
                                    throw NativeWriteGuardAbortedException(IllegalStateException("wire abort"))
                                }
                                calls++
                                chain.proceed(chain.request())
                            }.build(),
                        "rose",
                        allowItemWrites = true,
                        writeGuard = NativeWriteGuard { },
                    )
                val wireCreateErr =
                    runCatching {
                        wireGuardClient.create(
                            JSONObject()
                                .put("name", "Wire")
                                .put("prompt", "Check")
                                .put("schedule", "0 9 * * *")
                                .put("deliver", "local"),
                        )
                    }.exceptionOrNull()
                assertTrue(wireCreateErr is ApiException && wireCreateErr.httpCode == 403)
                assertEquals(0, calls)

                server.enqueue(
                    json(
                        JSONArray()
                            .put(
                                fullJobJson().put(
                                    "live_execution",
                                    JSONObject().put("id", "exec-1").put("status", "running"),
                                ),
                            ).toString(),
                    ),
                )
                val wireCancel = wireGuardClient.cancelRun(jobId)
                assertTrue(wireCancel is CronCancelOutcome.Rejected)
                assertEquals(1, calls) // only the GET list ran; POST was aborted on wire
                server.takeRequest()

                val plainClient = ScheduledTaskClient(server.url("/"), OkHttpClient(), "rose", allowItemWrites = true)
                // 2. DELETE 200 blank body -> maybeAccepted=true; DELETE 204 blank body -> succeeds.
                server.enqueue(json(JSONArray().put(fullJobJson()).toString()))
                server.enqueue(MockResponse().setResponseCode(200).setBody("   "))
                val del200Err = runCatching { plainClient.deleteJob(jobId) }.exceptionOrNull()
                assertTrue(del200Err is ApiException && del200Err.maybeAccepted)
                server.takeRequest()
                server.takeRequest()

                server.enqueue(json(JSONArray().put(fullJobJson()).toString()))
                server.enqueue(MockResponse().setResponseCode(204))
                plainClient.deleteJob(jobId)
                server.takeRequest()
                server.takeRequest()

                // 3. Write 200 malformed body -> retryable=false, maybeAccepted=true.
                server.enqueue(json(JSONArray().put(fullJobJson()).toString()))
                server.enqueue(MockResponse().setResponseCode(200).setBody("{not-json"))
                val malformedWriteErr =
                    runCatching { plainClient.edit(jobId, JSONObject().put("name", "Broken")) }.exceptionOrNull()
                assertTrue(malformedWriteErr is ApiException && !malformedWriteErr.retryable && malformedWriteErr.maybeAccepted)
                server.takeRequest()
                server.takeRequest()

                // 4. requestStrict() > 1 MiB: GET -> 503 retryable=true; write -> Uncertain (maybeAccepted=true).
                val oversize = "x".repeat(1_048_577)
                server.enqueue(MockResponse().setResponseCode(200).setBody(oversize))
                val overGetErr = runCatching { plainClient.deliveryTargets() }.exceptionOrNull()
                assertTrue(overGetErr is ApiException && overGetErr.httpCode == 503 && overGetErr.retryable)
                server.takeRequest()

                server.enqueue(
                    json(
                        JSONArray()
                            .put(
                                fullJobJson().put(
                                    "live_execution",
                                    JSONObject().put("id", "exec-1").put("status", "running"),
                                ),
                            ).toString(),
                    ),
                )
                server.enqueue(MockResponse().setResponseCode(200).setBody(oversize))
                val overCancel = plainClient.cancelRun(jobId)
                assertTrue(overCancel is CronCancelOutcome.Uncertain)
                server.takeRequest()
                server.takeRequest()

                // 5. automaticReadAccess verify() runs pre- and post-decode; CancellationException propagates unswallowed.
                val cert =
                    okhttp3.tls.HeldCertificate
                        .Builder()
                        .addSubjectAlternativeName("localhost")
                        .build()
                val serverKeys =
                    okhttp3.tls.HandshakeCertificates
                        .Builder()
                        .heldCertificate(cert)
                        .build()
                val clientTrust =
                    okhttp3.tls.HandshakeCertificates
                        .Builder()
                        .addTrustedCertificate(cert.certificate)
                        .build()
                val loopback = InetAddress.getLoopbackAddress()
                val tlsHttp =
                    OkHttpClient
                        .Builder()
                        .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                        .proxy(java.net.Proxy.NO_PROXY)
                        .dns(
                            object : okhttp3.Dns {
                                override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
                            },
                        ).build()
                MockWebServer().use { tlsServer ->
                    tlsServer.useHttps(serverKeys.sslSocketFactory(), false)
                    tlsServer.start(loopback, 0)
                    val origin =
                        tlsServer
                            .url("/")
                            .newBuilder()
                            .host("localhost")
                            .build()
                    val memStore =
                        object : NativeCredentialStore {
                            private var saved: NativeCredentials? =
                                NativeCredentials(
                                    accessToken = "tok",
                                    refreshToken = "ref",
                                    expiresAtSeconds = System.currentTimeMillis() / 1000L + 3600L,
                                    userId = "user-1",
                                    provider = "nous",
                                )

                            override fun read(): NativeCredentials? = saved

                            override fun write(credentials: NativeCredentials?) {
                                saved = credentials
                            }
                        }
                    val auth = HermesNativeAuth(origin, tlsHttp, memStore)
                    val api = Api(origin, tlsHttp, auth, photoContext = null, phone = null)
                    api.nativeGateway.activatePhoneAccess(true)
                    val access = WorkspaceReadAccess(api, "rose")
                    val readClient =
                        ScheduledTaskClient(origin, tlsHttp, "rose", automaticReadAccess = access)
                    tlsServer.enqueue(json(JSONArray().put(fullJobJson()).toString()))
                    assertEquals(1, readClient.list().size)

                    // Revoking access mid-flight must throw CancellationException unswallowed (not mapped to generic error).
                    val cancelClient =
                        ScheduledTaskClient(
                            origin,
                            tlsHttp
                                .newBuilder()
                                .addInterceptor { chain ->
                                    val resp = chain.proceed(chain.request())
                                    api.deactivate()
                                    resp
                                }.build(),
                            "rose",
                            automaticReadAccess = access,
                        )
                    tlsServer.enqueue(json(JSONArray().put(fullJobJson()).toString()))
                    val propagated = runCatching { cancelClient.list() }.exceptionOrNull()
                    assertTrue(propagated is kotlinx.coroutines.CancellationException)
                    api.deactivate()
                    tlsHttp.dispatcher.executorService.shutdown()
                    tlsHttp.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun backoffFailureMessageAndBlueprintUnresolvedClassification() {
        val backoff = AuthRefreshBackoffApiException(AuthRefreshBackoffException(503, 12_000L, "Hermes 暂时无法续期登录，请稍后重试"))
        assertEquals("Hermes 暂时无法续期登录，请稍后重试", scheduledFailure(backoff))
        assertEquals("Hermes 暂时无法续期登录，请稍后重试", scheduledFailure(backoff, ScheduledOperation.CREATE))
        assertFalse(isBlueprintInstantiateUnresolved(postAttempted = false, ApiException("boom", 503, maybeAccepted = true)))
        assertFalse(isBlueprintInstantiateUnresolved(postAttempted = true, backoff))
        assertFalse(isBlueprintInstantiateUnresolved(postAttempted = true, ServiceReadDeferred(ServiceIssue.SERVER, 5_000L)))
        assertTrue(isBlueprintInstantiateUnresolved(postAttempted = true, ApiException("uncertain", 503, maybeAccepted = true)))
        assertTrue(isBlueprintInstantiateUnresolved(postAttempted = true, ApiException("failed dep", 424, maybeAccepted = false)))
        assertFalse(isBlueprintInstantiateUnresolved(postAttempted = true, ApiException("bad req", 400, maybeAccepted = false)))
    }

    @Test
    fun sharedAccountPrefsBlockDuplicateActionsAcrossMainAndSplitViewsAndPreReadCancelReleasesNothing() {
        val data = LinkedHashMap<String, Any?>()
        val prefs =
            object : android.content.SharedPreferences {
                override fun getAll(): MutableMap<String, *> = HashMap(data)

                override fun getString(
                    key: String?,
                    defValue: String?,
                ): String? = data[key] as? String ?: defValue

                override fun getStringSet(
                    key: String?,
                    defValues: MutableSet<String>?,
                ): MutableSet<String>? = defValues

                override fun getInt(
                    key: String?,
                    defValue: Int,
                ): Int = defValue

                override fun getLong(
                    key: String?,
                    defValue: Long,
                ): Long = defValue

                override fun getFloat(
                    key: String?,
                    defValue: Float,
                ): Float = defValue

                override fun getBoolean(
                    key: String?,
                    defValue: Boolean,
                ): Boolean = defValue

                override fun contains(key: String?): Boolean = data.containsKey(key)

                override fun edit(): android.content.SharedPreferences.Editor =
                    object : android.content.SharedPreferences.Editor {
                        private val pending = LinkedHashMap<String, Any?>()
                        private val removed = mutableSetOf<String>()
                        private var clear = false

                        override fun putString(
                            key: String,
                            value: String?,
                        ): android.content.SharedPreferences.Editor =
                            apply {
                                if (value == null) removed += key else pending[key] = value
                            }

                        override fun putStringSet(
                            key: String,
                            values: MutableSet<String>?,
                        ): android.content.SharedPreferences.Editor = this

                        override fun putInt(
                            key: String,
                            value: Int,
                        ): android.content.SharedPreferences.Editor = this

                        override fun putLong(
                            key: String,
                            value: Long,
                        ): android.content.SharedPreferences.Editor = this

                        override fun putFloat(
                            key: String,
                            value: Float,
                        ): android.content.SharedPreferences.Editor = this

                        override fun putBoolean(
                            key: String,
                            value: Boolean,
                        ): android.content.SharedPreferences.Editor = this

                        override fun remove(key: String): android.content.SharedPreferences.Editor = apply { removed += key }

                        override fun clear(): android.content.SharedPreferences.Editor = apply { clear = true }

                        override fun commit(): Boolean {
                            if (clear) data.clear()
                            removed.forEach { data.remove(it) }
                            data.putAll(pending)
                            return true
                        }

                        override fun apply() {
                            commit()
                        }
                    }

                override fun registerOnSharedPreferenceChangeListener(
                    listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?,
                ) = Unit

                override fun unregisterOnSharedPreferenceChangeListener(
                    listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?,
                ) = Unit
            }
        val mainStore = ScheduledDraftStore(prefs)
        val splitStore = ScheduledDraftStore(prefs)
        val job = ScheduledTask.decode(fullJobJson())
        val runReceipt = splitStore.reserveAction("rose", job, ScheduledOperation.RUN)
        assertTrue(runReceipt != null)
        assertEquals(ScheduledOperation.RUN, mainStore.pendingAction("rose", job.id)?.operation)
        assertTrue(mainStore.reserveAction("rose", job, ScheduledOperation.RUN) == null)
        assertTrue(mainStore.clearPendingAction("rose", job.id))
        val cancelReceipt = mainStore.reserveAction("rose", job, ScheduledOperation.CANCEL)
        assertTrue(cancelReceipt != null)
        assertEquals(ScheduledOperation.CANCEL, splitStore.pendingAction("rose", job.id)?.operation)
        assertTrue(splitStore.reserveAction("rose", job, ScheduledOperation.CANCEL) == null)
        assertTrue(splitStore.clearPendingAction("rose", job.id))
        assertTrue(mainStore.pendingBlueprints(setOf("rose")).isEmpty())
    }

    @Test(timeout = 10_000L)
    fun cancelRunRejectsPreSendBackoffAndDeferredWhilePostSend503OrDisconnectIsUncertain() =
        runBlocking {
            val runningPayload =
                JSONArray()
                    .put(
                        fullJobJson()
                            .put("state", "running")
                            .put("live_execution", JSONObject().put("id", "exec-A").put("status", "running")),
                    ).toString()

            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                var preSendPostError: java.io.IOException? = null
                val interceptedHttp =
                    OkHttpClient
                        .Builder()
                        .addInterceptor { chain ->
                            val error = preSendPostError
                            if (error != null && chain.request().method == "POST") {
                                throw error
                            }
                            chain.proceed(chain.request())
                        }.build()
                val interceptedClient = ScheduledTaskClient(server.url("/"), interceptedHttp, "rose", allowItemWrites = true)

                // Pre-send refresh 503 backoff on POST -> Rejected (definitely NOT sent, never Uncertain).
                preSendPostError = AuthRefreshBackoffIOException(AuthRefreshBackoffException(503, 15_000L))
                server.enqueue(json(runningPayload))
                val backoffOutcome = interceptedClient.cancelRun(jobId, expectedExecutionId = "exec-A")
                assertTrue("Expected Rejected on pre-send 503 backoff, got $backoffOutcome", backoffOutcome is CronCancelOutcome.Rejected)
                assertEquals(1, server.requestCount)
                val backoffListReq = server.takeRequest(5, TimeUnit.SECONDS)
                assertNotNull(backoffListReq)
                assertEquals("GET", backoffListReq!!.method)
                assertEquals("/api/cron/jobs?profile=rose", backoffListReq.path)

                // Pre-send ServiceReadDeferred (httpCode=0) on POST -> Rejected (definitely NOT sent, never Uncertain).
                preSendPostError = DeferredServiceReadIOException(ServiceReadDeferred(ServiceIssue.SERVER, 12_345L))
                server.enqueue(json(runningPayload))
                val deferredOutcome = interceptedClient.cancelRun(jobId, expectedExecutionId = "exec-A")
                assertTrue("Expected Rejected on pre-send deferred, got $deferredOutcome", deferredOutcome is CronCancelOutcome.Rejected)
                assertEquals(2, server.requestCount)
                val deferredListReq = server.takeRequest(5, TimeUnit.SECONDS)
                assertNotNull(deferredListReq)
                assertEquals("GET", deferredListReq!!.method)
                assertEquals("/api/cron/jobs?profile=rose", deferredListReq.path)

                interceptedHttp.dispatcher.executorService.shutdown()
                interceptedHttp.connectionPool.evictAll()

                // Post-send HTTP 503 -> Uncertain.
                val plainClient = ScheduledTaskClient(server.url("/"), OkHttpClient(), "rose", allowItemWrites = true)
                server.enqueue(json(runningPayload))
                server.enqueue(MockResponse().setResponseCode(503))
                val http503Outcome = plainClient.cancelRun(jobId, expectedExecutionId = "exec-A")
                assertTrue("Expected Uncertain on post-send HTTP 503, got $http503Outcome", http503Outcome is CronCancelOutcome.Uncertain)
                val list503Req = server.takeRequest(5, TimeUnit.SECONDS)
                assertNotNull(list503Req)
                assertEquals("GET", list503Req!!.method)
                assertEquals("/api/cron/jobs?profile=rose", list503Req.path)
                val cancel503Req = server.takeRequest(5, TimeUnit.SECONDS)
                assertNotNull(cancel503Req)
                assertEquals("POST", cancel503Req!!.method)
                assertEquals("/api/cron/jobs/$jobId/cancel?profile=rose", cancel503Req.path)

                // Post-send disconnect -> Uncertain (single write, no retry).
                server.enqueue(json(runningPayload))
                server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
                val disconnectOutcome = plainClient.cancelRun(jobId, expectedExecutionId = "exec-A")
                assertTrue(
                    "Expected Uncertain on post-send disconnect, got $disconnectOutcome",
                    disconnectOutcome is CronCancelOutcome.Uncertain,
                )
                val listDisconnectReq = server.takeRequest(5, TimeUnit.SECONDS)
                assertNotNull(listDisconnectReq)
                assertEquals("GET", listDisconnectReq!!.method)
                assertEquals("/api/cron/jobs?profile=rose", listDisconnectReq.path)
                val cancelDisconnectReq = server.takeRequest(5, TimeUnit.SECONDS)
                assertNotNull(cancelDisconnectReq)
                assertEquals("POST", cancelDisconnectReq!!.method)
                assertEquals("/api/cron/jobs/$jobId/cancel?profile=rose", cancelDisconnectReq.path)
                assertNull("Expected single cancel POST after disconnect", server.takeRequest(100, TimeUnit.MILLISECONDS))
            }
        }

    @Test
    fun parseCronBlueprintsEnforcesAllSafePrefillAllowlistsWhileKeepingCatalogEntries() {
        val validPrefill =
            JSONObject()
                .put("name", "Daily Check")
                .put("prompt", "Summarize status")
                .put("schedule", "0 9 * * *")
                .put("timezone", "Asia/Shanghai")
                .put("deliver", "local")
        val payload =
            JSONObject()
                .put("profile", "rose")
                .put(
                    "blueprints",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("key", "safe-builtin")
                                .put("title", "Safe Builtin")
                                .put("source", "builtin")
                                .put("prefill", validPrefill),
                        ).put(
                            JSONObject()
                                .put("key", "plugin-bp")
                                .put("title", "Plugin BP")
                                .put("source", "plugin")
                                .put("plugin", "briefing")
                                .put("prefill", validPrefill),
                        ).put(
                            JSONObject()
                                .put("key", "outer-cmd")
                                .put("title", "Command BP")
                                .put("source", "builtin")
                                .put("command", "rm -rf /")
                                .put("prefill", validPrefill),
                        ).put(
                            JSONObject()
                                .put("key", "inner-unknown")
                                .put("title", "Unknown Key BP")
                                .put("source", "builtin")
                                .put("prefill", JSONObject(validPrefill.toString()).put("script", "echo hi")),
                        ).put(
                            JSONObject()
                                .put("key", "non-local-deliver")
                                .put("title", "Remote Deliver BP")
                                .put("source", "builtin")
                                .put("prefill", JSONObject(validPrefill.toString()).put("deliver", "telegram:123")),
                        ).put(
                            JSONObject()
                                .put("key", "bad-tz")
                                .put("title", "Bad TZ BP")
                                .put("source", "builtin")
                                .put("prefill", JSONObject(validPrefill.toString()).put("timezone", "Not/A_Zone")),
                        ).put(
                            JSONObject()
                                .put("key", "oversized-name")
                                .put("title", "Big Name BP")
                                .put("source", "builtin")
                                .put("prefill", JSONObject(validPrefill.toString()).put("name", "a".repeat(201))),
                        ).put(
                            JSONObject()
                                .put("key", "oversized-prompt")
                                .put("title", "Big Prompt BP")
                                .put("source", "builtin")
                                .put("prefill", JSONObject(validPrefill.toString()).put("prompt", "p".repeat(5001))),
                        ),
                )
        val parsed = parseCronBlueprints(payload.toString(), expectedProfile = "rose").associateBy { it.key }
        assertEquals(8, parsed.size)
        assertNotNull(parsed["safe-builtin"]?.prefill)
        assertEquals("Asia/Shanghai", parsed["safe-builtin"]?.prefill?.timezone)
        assertNull(parsed["plugin-bp"]?.prefill)
        assertNull(parsed["outer-cmd"]?.prefill)
        assertNull(parsed["inner-unknown"]?.prefill)
        assertNull(parsed["non-local-deliver"]?.prefill)
        assertNull(parsed["bad-tz"]?.prefill)
        assertNull(parsed["oversized-name"]?.prefill)
        assertNull(parsed["oversized-prompt"]?.prefill)

        val nullProfileErr =
            runCatching {
                parseCronBlueprints("""{"profile":null,"blueprints":[]}""", expectedProfile = "rose")
            }.exceptionOrNull() as? ApiException
        assertEquals(403, nullProfileErr?.httpCode)
    }
}
