package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class PausedCronActivationTest {
    private val id = "abcde1234567"
    private val install = "a".repeat(32)
    private val draft = UUID.fromString("568801a8-1cec-4957-9206-2ae92478aabb")
    private val created = "2026-01-03T04:05:06Z"
    private val next = "2038-01-04T08:00:00Z"
    private val prompt = "🌏".repeat(101)
    private val fields =
        JSONObject()
            .put("name", "同名计划")
            .put("prompt", prompt)
            .put("deliver", "local")
            .put("schedule", "0 8 * * *")

    private inner class Lab(
        val prefs: ChatReadingPositionStoreTest.InMemoryReadingPrefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs(),
    ) : PausedCronGateway {
        var dashboardInstall = install
        var gatewayInstall = install
        var scoped: String? = "rose"
        var authorized = true
        var beforeWrite: () -> Unit = {}
        var changeRow: (JSONObject) -> Unit = {}
        var changeRpc: (JSONObject) -> Unit = {}
        var changeReceipt: (JSONObject) -> Unit = {}
        val attempts = AtomicInteger()
        val posts = AtomicInteger()
        val enabledBots =
            java.util.concurrent.ConcurrentHashMap
                .newKeySet<String>()

        fun row(bot: String): JSONObject {
            val enabled = bot in enabledBots
            return JSONObject(fields.toString())
                .put("id", id)
                .put("profile", bot)
                .put("profile_name", bot)
                .put("schedule_display", fields.getString("schedule"))
                .put("schedule", JSONObject().put("kind", "cron").put("expr", fields.getString("schedule")))
                .put("repeat", JSONObject().put("times", JSONObject.NULL).put("completed", 0))
                .put("created_at", created)
                .put("paused_at", if (enabled) JSONObject.NULL else created)
                .put("state", if (enabled) "scheduled" else "paused")
                .put("enabled", enabled)
                .put("last_run_at", JSONObject.NULL)
                .put("next_run_at", if (enabled) next else JSONObject.NULL)
                .put("paused_draft", JSONObject().put("id", draft.toString()).put("digest", "1".repeat(64)))
                .put("skills", JSONArray())
                .put("no_agent", false)
                .apply(changeRow)
        }

        private fun rpcRow(bot: String): JSONObject =
            row(bot)
                .put("job_id", id)
                .put("prompt_preview", "🌏".repeat(100) + "...")
                .put("schedule", fields.getString("schedule"))
                .put("repeat", "forever")
                .apply {
                    for (name in listOf("paused_draft", "prompt", "profile", "profile_name", "id")) remove(name)
                }

        fun client(bot: String = "rose"): ScheduledTaskClient {
            val http =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val request = chain.request()
                        val path = request.url.encodedPath
                        check(request.url.queryParameter("profile") == bot)
                        val body =
                            when {
                                request.method == "GET" && path == "/api/cron/jobs/paused/$draft" ->
                                    JSONObject().put("profile", bot).put("install_id", dashboardInstall).toString()
                                request.method == "GET" && path == "/api/cron/jobs" -> JSONArray().put(row(bot)).toString()
                                request.method == "POST" && path == "/api/cron/jobs/paused/$draft" -> {
                                    check(request.url.queryParameter("expected_profile") == bot)
                                    check(request.url.queryParameter("expected_install") == install)
                                    posts.incrementAndGet()
                                    row(bot).toString()
                                }
                                else -> error("Unexpected HTTP write or read")
                            }
                        Response
                            .Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .message("test")
                            .code(200)
                            .body(body.toResponseBody())
                            .build()
                    }.build()
            return ScheduledTaskClient(
                "https://test.invalid/".toHttpUrl(),
                http,
                bot,
                allowItemWrites = false,
                writeGuard = NativeWriteGuard { check(authorized) },
                activation = PausedCronActivation(prefs, this),
            )
        }

        suspend fun save(client: ScheduledTaskClient): ScheduledTask = client.createPaused(fields, client.pausedTarget(draft))

        override suspend fun use(
            profile: String,
            resumeId: String?,
            block: suspend (PausedCronConnection) -> Unit,
        ) {
            val channel =
                object : PausedCronConnection {
                    override suspend fun profiles() =
                        JSONObject()
                            .put("install_id", gatewayInstall)
                            .put("profiles", JSONArray().put(JSONObject().put("name", "rose")).put(JSONObject().put("name", "lily")))

                    override suspend fun jobs() =
                        JSONObject()
                            .put("scoped", scoped)
                            .put("success", true)
                            .put("count", 1)
                            .put("jobs", JSONArray().put(rpcRow(profile)))
                            .apply(changeRpc)

                    override suspend fun resume(beforeSend: () -> Unit): JSONObject {
                        check(resumeId == id)
                        beforeWrite()
                        beforeSend()
                        attempts.incrementAndGet()
                        enabledBots.add(profile)
                        return JSONObject().put("success", true).put("job", rpcRow(profile)).apply(changeReceipt)
                    }
                }
            block(channel)
        }
    }

    @Test
    fun aServerListAloneDoesNotAuthorizeAnActivationAndOnlyTheReviewedBotCanEnableIt() =
        runBlocking {
            val lab = Lab()
            val client = lab.client()
            val paused = lab.save(client)
            val other = lab.client("lily")
            assertTrue(runCatching { other.reviewPausedTask(ScheduledTask.decode(lab.row("lily"))) }.isFailure)
            val review = client.reviewPausedTask(paused)
            assertTrue(runCatching { other.enablePausedTask(review) }.isFailure)
            assertTrue(runCatching { lab.client().enablePausedTask(review) }.isFailure)
            assertTrue(runCatching { client.act(id, TaskAction.RESUME) }.isFailure)
            assertEquals(0, lab.attempts.get())
            val enabled = client.enablePausedTask(review)
            assertTrue(enabled.scheduleEnabled)
            assertEquals(next, enabled.next)
            assertEquals(setOf("rose"), lab.enabledBots)
            assertFalse(lab.row("lily").getBoolean("enabled"))
            assertEquals(1, lab.attempts.get())
            assertEquals(1, lab.posts.get())
            assertFalse(
                lab.prefs.all
                    .toString()
                    .contains(prompt),
            )
        }

    @Test
    fun oldGatewayOrAnyReplacementBetweenReviewAndConfirmationBlocksTheOnlyWrite() =
        runBlocking {
            val cases: List<Lab.() -> Unit> =
                listOf(
                    { scoped = null },
                    { scoped = "lily" },
                    { gatewayInstall = "c".repeat(32) },
                    { dashboardInstall = "b".repeat(32) },
                    { changeRow = { it.put("profile", "lily") } },
                    { changeRow = { it.put("id", "0123456789ab") } },
                    { changeRow = { it.put("prompt", prompt + "changed") } },
                    { changeRow = { it.put("script", "changed") } },
                    { changeRow = { it.put("enabled_toolsets", JSONArray().put("modified")) } },
                    { changeRow = { it.put("deliver", "room:other") } },
                    { changeRow = { it.put("paused_at", "2027-01-01T01:02:03Z") } },
                    { changeRow = { it.getJSONObject("paused_draft").put("digest", "b".repeat(64)) } },
                    { changeRow = { it.getJSONObject("paused_draft").put("id", UUID.randomUUID().toString()) } },
                    { changeRpc = { it.put("count", 0) } },
                    { changeRpc = { it.getJSONArray("jobs").getJSONObject(0).put("job_id", "111111222222") } },
                    { changeRpc = { it.getJSONArray("jobs").getJSONObject(0).put("prompt_preview", "wrong") } },
                    {
                        changeRpc = {
                            it.put("count", 2)
                            it.getJSONArray("jobs").put(JSONObject().put("job_id", "111111222222").put("name", id.uppercase()))
                        }
                    },
                    { authorized = false },
                    { beforeWrite = { authorized = false } },
                )
            for ((index, invalidate) in cases.withIndex()) {
                val lab = Lab()
                val client = lab.client()
                val review = client.reviewPausedTask(lab.save(client))
                lab.invalidate()
                assertTrue("case $index", runCatching { client.enablePausedTask(review) }.isFailure)
                assertEquals("case $index", 0, lab.attempts.get())
                assertEquals(1, lab.posts.get())
            }
        }

    @Test
    fun duplicateConfirmationsEvenAcrossClientsSpendOnlyOneTicket() =
        runBlocking {
            val lab = Lab()
            val one = lab.client()
            val two = lab.client()
            val paused = lab.save(one)
            val reviews = listOf(one.reviewPausedTask(paused), two.reviewPausedTask(paused))
            val results =
                reviews
                    .map { review -> async { runCatching { review.client.enablePausedTask(review) } } }
                    .awaitAll()
            assertEquals(1, results.count { it.isSuccess })
            assertEquals(1, lab.attempts.get())
            assertEquals(1, lab.posts.get())
        }

    @Test
    fun aTailEditMadeWhileOpeningTheGatewayIsCaughtByTheFinalFullRead() =
        runBlocking {
            val lab = Lab()
            val client = lab.client()
            val review = client.reviewPausedTask(lab.save(client))
            lab.changeRpc = {
                // The preview and creation digest remain identical.
                lab.changeRow = { it.put("prompt", "🌏".repeat(100) + "X") }
            }
            val failure = runCatching { client.enablePausedTask(review) }.exceptionOrNull()
            assertTrue(failure is ApiException && !failure.maybeAccepted)
            assertEquals(0, lab.attempts.get())
        }

    @Test
    fun aTailEditAfterTheLastReadCannotShowSuccessOrTriggerCompensation() =
        runBlocking {
            val lab = Lab()
            val client = lab.client()
            val paused = lab.save(client)
            val review = client.reviewPausedTask(paused)
            lab.beforeWrite = { lab.changeRow = { it.put("prompt", "🌏".repeat(100) + "X") } }
            val failure = runCatching { client.enablePausedTask(review) }.exceptionOrNull()
            assertTrue(failure is ApiException && failure.maybeAccepted)
            assertEquals(setOf("rose"), lab.enabledBots)
            assertTrue(runCatching { lab.client().reviewPausedTask(paused) }.isFailure)
            assertEquals(1, lab.attempts.get())
        }

    @Test
    fun offlineSchedulerAndProfileRejectionAreReportedSeparately() =
        runBlocking {
            val lab = Lab()
            val client = lab.client()
            val paused = lab.save(client)
            lab.changeRpc = { it.put("gateway_running", false) }
            assertEquals(false, client.reviewPausedTask(paused).schedulerRunning)
            lab.changeRpc = { throw NativeGatewayRpcException(4001, "profile_mismatch") }
            val failure = runCatching { client.reviewPausedTask(paused) }.exceptionOrNull()
            assertTrue(failure is CronActivationProblem && !failure.retryCheck && failure.message.orEmpty().contains("原 Bot"))
            assertEquals(0, lab.attempts.get())
        }

    @Test
    fun anUnknownOrWrongReceiptBlocksReplayAcrossRecreationEvenIfTheJobLooksPausedAgain() =
        runBlocking {
            val failures: List<(JSONObject) -> Unit> =
                listOf(
                    { throw ApiException("lost") },
                    { it.put("success", false) },
                    { it.getJSONObject("job").put("job_id", "bbbbbbbbbbbb") },
                    { it.getJSONObject("job").put("enabled", false) },
                    { it.getJSONObject("job").put("profile", "lily") },
                )
            for (fail in failures) {
                val lab = Lab()
                val client = lab.client()
                val paused = lab.save(client)
                val review = client.reviewPausedTask(paused)
                lab.changeReceipt = fail
                val error = runCatching { client.enablePausedTask(review) }.exceptionOrNull()
                assertTrue(error is ApiException && error.maybeAccepted)
                lab.enabledBots.clear()
                assertTrue(runCatching { lab.client().reviewPausedTask(paused) }.isFailure)
                assertTrue(runCatching { client.enablePausedTask(review) }.isFailure)
                assertEquals(1, lab.attempts.get())
            }
        }

    @Test
    fun aDisconnectBeforeTheSocketCallbackRestoresOnlyANewManualReview() =
        runBlocking {
            for (failure in listOf(ApiException("offline"), CancellationException("left screen"))) {
                val lab = Lab()
                val client = lab.client()
                val other = lab.client()
                val paused = lab.save(client)
                val first = client.reviewPausedTask(paused)
                val sibling = other.reviewPausedTask(paused)
                lab.beforeWrite = { throw failure }
                val problem = runCatching { client.enablePausedTask(first) }.exceptionOrNull()
                if (failure is CancellationException) {
                    assertTrue(problem is CancellationException)
                } else {
                    assertTrue(problem is CronActivationProblem && problem.retryCheck && !problem.maybeAccepted)
                }
                lab.beforeWrite = {}
                assertTrue(runCatching { client.enablePausedTask(first) }.isFailure)
                assertTrue(runCatching { other.enablePausedTask(sibling) }.isFailure)
                val restored = lab.client()
                val reviewed = restored.reviewPausedTask(paused)
                assertEquals(0, lab.attempts.get())
                assertTrue(restored.enablePausedTask(reviewed).scheduleEnabled)
                assertEquals(1, lab.attempts.get())
                assertEquals(1, lab.posts.get())
            }
        }

    @Test
    fun anUnsentFailureCannotRestoreOverADifferentReservation() =
        runBlocking {
            val lab = Lab()
            val client = lab.client()
            val paused = lab.save(client)
            val review = client.reviewPausedTask(paused)
            val replacement = "sent:${UUID.randomUUID()}"
            lab.beforeWrite = {
                lab.prefs
                    .edit()
                    .putString(review.ticket.key, replacement)
                    .commit()
                throw ApiException("stale transport")
            }
            assertTrue(runCatching { client.enablePausedTask(review) }.isFailure)
            assertEquals(replacement, lab.prefs.getString(review.ticket.key, null))
            assertTrue(runCatching { lab.client().reviewPausedTask(paused) }.isFailure)
            assertEquals(0, lab.attempts.get())
        }

    @Test
    fun enteringTheCallbackConsumesApprovalEvenWhenTheFinalGuardRejects() =
        runBlocking {
            val lab = Lab()
            val client = lab.client()
            val paused = lab.save(client)
            val review = client.reviewPausedTask(paused)
            lab.beforeWrite = { lab.authorized = false }
            val problem = runCatching { client.enablePausedTask(review) }.exceptionOrNull()
            assertTrue(problem is ApiException && problem.maybeAccepted)
            lab.authorized = true
            lab.beforeWrite = {}
            assertTrue(runCatching { lab.client().reviewPausedTask(paused) }.isFailure)
            assertTrue(runCatching { client.enablePausedTask(review) }.isFailure)
            assertEquals(0, lab.attempts.get())
        }

    @Test
    fun failureToPersistTheAttemptDoesNotIssueTheResume() =
        runBlocking {
            var durable = true
            val lab = Lab(ChatReadingPositionStoreTest.InMemoryReadingPrefs { durable })
            val client = lab.client()
            val review = client.reviewPausedTask(lab.save(client))
            durable = false
            assertTrue(runCatching { client.enablePausedTask(review) }.isFailure)
            assertEquals(0, lab.attempts.get())
        }

    @Test
    fun onlyTheDedicatedSocketLeaseCanSendTheReviewedNumericIdAndBoundProfile() =
        runBlocking {
            val f = AuthoritySocketFixture()
            val chat = f.attach()
            val read = NativeWorkspaceAccess.PausedCron("default", null)
            val reviewed = NativeWorkspaceAccess.PausedCron("default", id)
            val access = f.socket.acquire(false, workspace = reviewed)
            val fields = JSONObject().put("action", "resume").put("name", id)
            try {
                assertFalse(read.allows("cron.manage", fields))
                assertFalse(NativeWorkspaceAccess.Profile("default").allows("cron.manage", fields))
                assertTrue(runCatching { chat.call("cron.manage", fields) }.isFailure)
                for (invalid in listOf(
                    JSONObject(fields.toString()).put("name", "111111222222"),
                    JSONObject(fields.toString()).put("profile", "lily"),
                    JSONObject(fields.toString()).put("action", "add"),
                    JSONObject(fields.toString()).put("action", "pause"),
                    JSONObject(fields.toString()).put("session_id", "sid"),
                    JSONObject(fields.toString()).put("extra", true),
                )) {
                    assertTrue(runCatching { access.call("cron.manage", invalid) }.isFailure)
                }
                access.call("cron.manage", fields)
                val sent = f.frames.single { it.getString("method") == "cron.manage" }.getJSONObject("params")
                assertEquals(3, sent.length())
                assertEquals("default", sent.getString("profile"))
                assertEquals(id, sent.getString("name"))
                assertEquals("resume", sent.getString("action"))
            } finally {
                access.close()
                chat.close()
            }
        }

    @Test
    fun pausedDraftAllowsAddingLocalFailureDeliverAndReSealingAfterReadbackButRejectsExternalFailureDeliver() =
        runBlocking {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            var storedFailureDeliver: String? = null
            var enabled = false
            val gateway =
                object : PausedCronGateway {
                    override suspend fun use(
                        profile: String,
                        resumeId: String?,
                        block: suspend (PausedCronConnection) -> Unit,
                    ) {
                        block(
                            object : PausedCronConnection {
                                override suspend fun profiles() =
                                    JSONObject()
                                        .put("install_id", install)
                                        .put("profiles", JSONArray().put(JSONObject().put("name", "rose")))

                                override suspend fun jobs(): JSONObject {
                                    val rpcRow =
                                        JSONObject()
                                            .put("job_id", id)
                                            .put("name", fields.getString("name"))
                                            .put("prompt_preview", "🌏".repeat(100) + "...")
                                            .put("schedule", fields.getString("schedule"))
                                            .put("deliver", "local")
                                            .put("repeat", "forever")
                                            .put("enabled", enabled)
                                            .put("state", if (enabled) "scheduled" else "paused")
                                            .put("paused_at", if (enabled) JSONObject.NULL else created)
                                            .put("next_run_at", if (enabled) next else JSONObject.NULL)
                                            .put("last_run_at", JSONObject.NULL)
                                    if (storedFailureDeliver != null) rpcRow.put("failure_deliver", storedFailureDeliver)
                                    return JSONObject()
                                        .put("scoped", "rose")
                                        .put("success", true)
                                        .put("count", 1)
                                        .put("jobs", JSONArray().put(rpcRow))
                                }

                                override suspend fun resume(beforeSend: () -> Unit): JSONObject {
                                    beforeSend()
                                    enabled = true
                                    return JSONObject()
                                        .put("success", true)
                                        .put("job", jobs().getJSONArray("jobs").getJSONObject(0))
                                }
                            },
                        )
                    }
                }
            val activation = PausedCronActivation(prefs, gateway)

            fun currentRow(): JSONObject =
                JSONObject(fields.toString())
                    .put("id", id)
                    .put("profile", "rose")
                    .put("profile_name", "rose")
                    .put("schedule_display", fields.getString("schedule"))
                    .put("schedule", JSONObject().put("kind", "cron").put("expr", fields.getString("schedule")))
                    .put("repeat", JSONObject().put("times", JSONObject.NULL).put("completed", 0))
                    .put("created_at", created)
                    .put("paused_at", if (enabled) JSONObject.NULL else created)
                    .put("state", if (enabled) "scheduled" else "paused")
                    .put("enabled", enabled)
                    .put("last_run_at", JSONObject.NULL)
                    .put("next_run_at", if (enabled) next else JSONObject.NULL)
                    .put("paused_draft", JSONObject().put("id", draft.toString()).put("digest", "1".repeat(64)))
                    .put("skills", JSONArray())
                    .put("no_agent", false)
                    .apply { if (storedFailureDeliver != null) put("failure_deliver", storedFailureDeliver) }

            val http =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        val path = req.url.encodedPath
                        val body =
                            when {
                                req.method == "GET" && path == "/api/cron/jobs/paused/$draft" ->
                                    JSONObject().put("profile", "rose").put("install_id", install).toString()
                                req.method == "GET" && path == "/api/cron/jobs" ->
                                    JSONArray().put(currentRow()).toString()
                                req.method == "POST" && path == "/api/cron/jobs/paused/$draft" ->
                                    currentRow().toString()
                                req.method == "PUT" && path == "/api/cron/jobs/$id" -> {
                                    val buffer = okio.Buffer()
                                    req.body?.writeTo(buffer)
                                    val updates = JSONObject(buffer.readUtf8()).getJSONObject("updates")
                                    storedFailureDeliver =
                                        if (updates.isNull("failure_deliver")) null else updates.getString("failure_deliver")
                                    currentRow().toString()
                                }
                                else -> error("Unexpected ${req.method} $path")
                            }
                        Response
                            .Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .message("ok")
                            .code(200)
                            .body(body.toResponseBody())
                            .build()
                    }.build()
            val editableClient =
                ScheduledTaskClient(
                    "https://test.invalid/".toHttpUrl(),
                    http,
                    "rose",
                    allowItemWrites = true,
                    writeGuard = NativeWriteGuard {},
                    activation = activation,
                )
            val paused = editableClient.createPaused(fields, editableClient.pausedTarget(draft))
            assertNull(paused.failureDeliver)

            val edited = editableClient.edit(id, JSONObject().put("failure_deliver", "local"))
            assertEquals("local", edited.failureDeliver)
            assertTrue(edited.pausedDraft?.plain == true)
            val review = editableClient.reviewPausedTask(edited)
            val activated = editableClient.enablePausedTask(review)
            assertTrue(activated.scheduleEnabled)
            assertEquals("local", activated.failureDeliver)

            // External failure_deliver MUST remain rejected by isPlainCronPlan and activation.
            assertFalse(currentRow().put("failure_deliver", "telegram:123").isPlainCronPlan())
            assertFalse(currentRow().put("failure_deliver", "room:r1@rose").isPlainCronPlan())
            assertFalse(currentRow().put("failure_deliver", "").isPlainCronPlan())
            assertTrue(currentRow().put("failure_deliver", "local").isPlainCronPlan())
            assertTrue(currentRow().put("failure_deliver", JSONObject.NULL).isPlainCronPlan())
        }

    @Test
    fun safePausedFailureDeliverEditFailsBeforePutWhenLocalTicketDoesNotMatchAndMarksPostPutMismatchUncertain() =
        runBlocking {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val putCount =
                java.util.concurrent.atomic
                    .AtomicInteger(0)
            var mutateAfterPut = false
            val activation =
                PausedCronActivation(
                    prefs,
                    object : PausedCronGateway {
                        override suspend fun use(
                            profile: String,
                            resumeId: String?,
                            block: suspend (PausedCronConnection) -> Unit,
                        ) = Unit
                    },
                )

            fun row(name: String = fields.getString("name")): JSONObject =
                JSONObject(fields.toString())
                    .put("id", id)
                    .put("profile", "rose")
                    .put("profile_name", "rose")
                    .put("name", name)
                    .put("schedule_display", fields.getString("schedule"))
                    .put("schedule", JSONObject().put("kind", "cron").put("expr", fields.getString("schedule")))
                    .put("repeat", JSONObject().put("times", JSONObject.NULL).put("completed", 0))
                    .put("created_at", created)
                    .put("paused_at", created)
                    .put("state", "paused")
                    .put("enabled", false)
                    .put("last_run_at", JSONObject.NULL)
                    .put("next_run_at", JSONObject.NULL)
                    .put("paused_draft", JSONObject().put("id", draft.toString()).put("digest", "1".repeat(64)))
                    .put("skills", JSONArray())
                    .put("no_agent", false)

            val http =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        val path = req.url.encodedPath
                        val body =
                            when {
                                req.method == "GET" && path == "/api/cron/jobs/paused/$draft" ->
                                    JSONObject().put("profile", "rose").put("install_id", install).toString()
                                req.method == "GET" && path == "/api/cron/jobs" ->
                                    JSONArray()
                                        .put(
                                            row(name = if (mutateAfterPut) "Tampered" else fields.getString("name"))
                                                .apply { if (mutateAfterPut) put("failure_deliver", "local") },
                                        ).toString()
                                req.method == "POST" && path == "/api/cron/jobs/paused/$draft" ->
                                    row().toString()
                                req.method == "PUT" && path == "/api/cron/jobs/$id" -> {
                                    putCount.incrementAndGet()
                                    mutateAfterPut = true
                                    row().put("failure_deliver", "local").toString()
                                }
                                else -> error("Unexpected ${req.method} $path")
                            }
                        Response
                            .Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .message("ok")
                            .code(200)
                            .body(body.toResponseBody())
                            .build()
                    }.build()
            val editableClient =
                ScheduledTaskClient(
                    "https://test.invalid/".toHttpUrl(),
                    http,
                    "rose",
                    allowItemWrites = true,
                    writeGuard = NativeWriteGuard {},
                    activation = activation,
                )
            // 1. Missing ticket MUST fail BEFORE PUT (0 PUT requests).
            val missingTicketErr =
                runCatching { editableClient.edit(id, JSONObject().put("failure_deliver", "local")) }.exceptionOrNull()
            assertTrue(missingTicketErr is CronActivationProblem && !missingTicketErr.maybeAccepted)
            assertEquals(0, putCount.get())

            // 2. Post-PUT readback mismatch MUST surface maybeAccepted = true.
            editableClient.createPaused(fields, editableClient.pausedTarget(draft))
            val mismatchErr =
                runCatching { editableClient.edit(id, JSONObject().put("failure_deliver", "local")) }.exceptionOrNull()
            assertEquals(1, putCount.get())
            assertTrue(mismatchErr is CronActivationProblem && mismatchErr.maybeAccepted)
        }
}
