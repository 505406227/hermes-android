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

class ScheduledTaskFullParityTest {
    private val jobId = "aabbccddeeff"

    private fun json(body: String, code: Int = 200): MockResponse =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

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
            .put("attach_to_session", "sess-attach-1")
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
                            .put("attach_to_session", "sess-attach-1"),
                    )
                assertEquals(jobId, created.id)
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

                // 4. Cancel Run
                server.enqueue(json(JSONArray().put(createdJson).toString()))
                server.enqueue(json(JSONObject().put("job_id", jobId).put("cancelled", true).put("profile", "rose").toString()))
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
                assertEquals("topic", catalog.single().fields.single().name)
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
        assertTrue("Clearing enabled_toolsets must emit explicit null", preserved.has("enabled_toolsets") && preserved.isNull("enabled_toolsets"))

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
}
