package app.hermes.android

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AutoArchivePolicyTest {
    @Test
    fun presetsMatchUpstreamAndPreserveArbitraryCustomValues() {
        assertEquals(listOf(1, 3, 7, 14, 30, 90), AUTO_ARCHIVE_PRESET_DAYS)
        val presetPolicy = AutoArchivePolicy(enabled = true, inactiveDays = 14)
        assertFalse(presetPolicy.isCustomDays)
        assertEquals(listOf(1, 3, 7, 14, 30, 90), presetPolicy.selectableDaysOptions())

        val customMiddle = AutoArchivePolicy(enabled = true, inactiveDays = 21)
        assertTrue(customMiddle.isCustomDays)
        assertEquals(listOf(1, 3, 7, 14, 21, 30, 90), customMiddle.selectableDaysOptions())

        val customLarge = AutoArchivePolicy(enabled = true, inactiveDays = 180)
        assertTrue(customLarge.isCustomDays)
        assertEquals(listOf(1, 3, 7, 14, 30, 90, 180), customLarge.selectableDaysOptions())
    }

    @Test
    fun staleEvaluationHonorsPinnedRunningArchivedAndExactDayThreshold() {
        val now = 1_750_000_000L
        val policy = AutoArchivePolicy(enabled = true, inactiveDays = 7, exemptPinned = true)

        assertFalse(policy.isStale(lastActiveAtSec = now - 7L * 86_400L + 1L, nowEpochSec = now, pinned = false, alreadyArchived = false))
        // persistence/sqlite/housekeeping/maintenance.py selects last_active < cutoff.
        assertFalse(policy.isStale(lastActiveAtSec = now - 7L * 86_400L, nowEpochSec = now, pinned = false, alreadyArchived = false))
        assertTrue(policy.isStale(lastActiveAtSec = now - 7L * 86_400L - 1L, nowEpochSec = now, pinned = false, alreadyArchived = false))
        // Pinned sessions are ALWAYS exempt.
        assertFalse(policy.isStale(lastActiveAtSec = now - 365L * 86_400L, nowEpochSec = now, pinned = true, alreadyArchived = false))
        // Running or already-archived sessions are never re-archived.
        assertFalse(
            policy.isStale(
                lastActiveAtSec = now - 30L * 86_400L,
                nowEpochSec = now,
                pinned = false,
                alreadyArchived = false,
                running = true,
            ),
        )
        assertFalse(policy.isStale(lastActiveAtSec = now - 30L * 86_400L, nowEpochSec = now, pinned = false, alreadyArchived = true))
        assertFalse(
            policy
                .copy(
                    enabled = false,
                ).isStale(lastActiveAtSec = now - 30L * 86_400L, nowEpochSec = now, pinned = false, alreadyArchived = false),
        )
    }

    @Test
    fun previewCountsEligiblePinnedExemptAndRunningSessions() {
        val now = 1_750_000_000L
        val oldTime = (now - 10L * 86_400L) * 1000L
        val recentTime = (now - 2L * 86_400L) * 1000L
        val sessions =
            listOf(
                DirectorySession(
                    "alpha:s1",
                    setOf("alpha:s1"),
                    "旧会话1",
                    oldTime,
                    running = false,
                    lastActiveAt = oldTime,
                    pinned = false,
                    archived = false,
                ),
                DirectorySession(
                    "alpha:s2",
                    setOf("alpha:s2"),
                    "置顶旧会话",
                    oldTime,
                    running = false,
                    lastActiveAt = oldTime,
                    pinned = true,
                    archived = false,
                ),
                DirectorySession(
                    "alpha:s3",
                    setOf("alpha:s3"),
                    "运行中旧会话",
                    oldTime,
                    running = true,
                    lastActiveAt = oldTime,
                    pinned = false,
                    archived = false,
                ),
                DirectorySession(
                    "alpha:s4",
                    setOf("alpha:s4"),
                    "已归档",
                    oldTime,
                    running = false,
                    lastActiveAt = oldTime,
                    pinned = false,
                    archived = true,
                ),
                DirectorySession(
                    "alpha:s5",
                    setOf("alpha:s5"),
                    "近期活跃",
                    recentTime,
                    running = false,
                    lastActiveAt = recentTime,
                    pinned = false,
                    archived = false,
                ),
            )
        val preview = AutoArchivePolicy(enabled = true, inactiveDays = 7).previewEligibleSessions(sessions, now)
        assertEquals(listOf("alpha:s1"), preview.eligibleSessionIds)
        assertEquals(1, preview.eligibleCount)
        assertEquals(1, preview.pinnedExemptCount)
        assertEquals(1, preview.runningExemptCount)
    }

    @Test
    fun configCodecMatchesUpstreamSparsePatchAndReadsCustomValues() {
        val serverConfig =
            JSONObject()
                .put(
                    "sessions",
                    JSONObject()
                        .put("auto_archive", true)
                        .put("auto_archive_days", 45),
                ).put("model", JSONObject().put("default", "gpt-5"))

        val parsed = parseAutoArchiveFromConfig(serverConfig)
        assertTrue(parsed.enabled)
        assertEquals(45, parsed.inactiveDays)
        assertTrue(parsed.exemptPinned)
        assertEquals(AutoArchiveConfigSource.ServerShared, parsed.source)

        // Fallback when auto_archive_days is missing or invalid -> default 3 days.
        val missing =
            parseAutoArchiveFromConfig(JSONObject().put("sessions", JSONObject().put("auto_archive", false).put("auto_archive_days", 0)))
        assertFalse(missing.enabled)
        assertEquals(DEFAULT_AUTO_ARCHIVE_DAYS, missing.inactiveDays)

        // Sparse patch MUST only contain config.sessions.{auto_archive, auto_archive_days} (+ optional profile).
        val patch = buildAutoArchivePatchBody(parsed, profile = "alpha")
        assertEquals("alpha", patch.getString("profile"))
        val configObj = patch.getJSONObject("config")
        assertEquals(1, configObj.length())
        val sessionsObj = configObj.getJSONObject("sessions")
        assertEquals(2, sessionsObj.length())
        assertTrue(sessionsObj.getBoolean("auto_archive"))
        assertEquals(45, sessionsObj.getInt("auto_archive_days"))
    }

    @Test
    fun controllerRollsBackFailedSaveAndIgnoresStaleSlowRefresh() =
        runBlocking {
            val storage = InMemoryAutoArchiveStorage()
            val store = AutoArchivePolicyStore(storage)
            var failSaves = false
            var slowReadDelayMs = 0L
            var serverState = AutoArchivePolicy(enabled = false, inactiveDays = 7, source = AutoArchiveConfigSource.ServerShared)
            val gateway =
                object : AutoArchiveConfigGateway {
                    override suspend fun read(profile: String?): AutoArchivePolicy {
                        if (slowReadDelayMs > 0L) delay(slowReadDelayMs)
                        return serverState
                    }

                    override suspend fun save(
                        policy: AutoArchivePolicy,
                        profile: String?,
                    ): AutoArchivePolicy {
                        if (failSaves) throw ApiException("服务器配置由管理员托管，当前为只读", 409)
                        serverState = policy.copy(source = AutoArchiveConfigSource.ServerShared)
                        return serverState
                    }
                }

            val controller = AutoArchivePolicyController(store, gateway, profile = "alpha")
            controller.refresh()
            assertEquals(7, controller.state.policy.inactiveDays)
            assertFalse(controller.state.policy.enabled)

            // Failed save (409 read-only) must roll back optimistic state.
            failSaves = true
            val ok = controller.update(enabled = true, inactiveDays = 30)
            assertFalse(ok)
            assertFalse(controller.state.policy.enabled)
            assertEquals(7, controller.state.policy.inactiveDays)
            assertTrue(controller.state.readOnly)

            // Slow refresh must NOT overwrite a newer successful user update.
            failSaves = false
            slowReadDelayMs = 80L
            val slowRefresh = async { controller.refresh() }
            delay(15L)
            assertTrue(controller.update(enabled = true, inactiveDays = 14))
            slowRefresh.await()
            assertTrue(controller.state.policy.enabled)
            assertEquals(14, controller.state.policy.inactiveDays)
            assertEquals(14, store.load("alpha")?.inactiveDays)
        }

    @Test
    fun rejectsNegativeAcknowledgementWrongProfileOrFailedReadback() =
        runBlocking {
            MockWebServer().use { server ->
                fun body(json: String) {
                    server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(json))
                }
                body("""{"ok":false}""")
                body("""{}""")
                body("""{"ok":true,"profile":"beta"}""")
                body("""{"ok":true}""")
                body("""{"sessions":{"auto_archive":true,"auto_archive_days":22}}""")
                body("""{"sessions":{"auto_archive":true,"auto_archive_days":1.5}}""")
                server.start()
                val client =
                    AutoArchiveConfigClient(server.url("/"), OkHttpClient(), { NativeAccountIdentity(userId = "u1", provider = "local") })
                repeat(4) {
                    try {
                        client.save(AutoArchivePolicy(true, 14), "alpha")
                        fail("negative or mismatched receipt")
                    } catch (failure: ApiException) {
                        assertTrue(failure.maybeAccepted)
                    }
                }
                try {
                    client.read("alpha")
                    fail("rounded someone else's setting")
                } catch (failure: ApiException) {
                    assertEquals(502, failure.httpCode)
                }
                assertEquals(6, server.requestCount)
            }
        }

    @Test
    fun validatesReviewedSettingsAndKeepsOtherBotsOutOfPreview() =
        runBlocking {
            fun row(
                profile: String,
                id: String,
            ) = DirectorySession(profileSessionKey(profile, id), emptySet(), "sample", 1L, false)
            val rows = listOf(row("alpha", "same"), row("beta", "same"), row("alpha", "forbidden"))
            assertEquals(listOf(rows.first()), rows.autoArchiveFor("alpha") { it != "forbidden" })
            var original = AutoArchivePolicy(false, 14, source = AutoArchiveConfigSource.ServerShared)
            var saves = 0
            val controller =
                AutoArchivePolicyController(
                    AutoArchivePolicyStore(InMemoryAutoArchiveStorage()),
                    object : AutoArchiveConfigGateway {
                        override suspend fun read(profile: String?) = original

                        override suspend fun save(
                            policy: AutoArchivePolicy,
                            profile: String?,
                        ): AutoArchivePolicy {
                            saves++
                            return policy
                        }
                    },
                    "alpha",
                )
            assertFalse(controller.update(true, 14))
            controller.refresh()
            original = original.copy(inactiveDays = 20)
            assertFalse(controller.update(true, 14))
            assertEquals(0, saves)
            assertFalse(controller.state.saving)
            assertEquals(14, controller.state.policy.inactiveDays)
            controller.refresh()
            assertEquals(20, controller.state.policy.inactiveDays)
        }

    @Test
    fun configClientReadsAndWritesSparseUpstreamConfigPatch() =
        runBlocking {
            MockWebServer().use { server ->
                val initialConfig =
                    JSONObject()
                        .put("sessions", JSONObject().put("auto_archive", false).put("auto_archive_days", 21))
                        .put("model", JSONObject().put("default", "gpt-5"))
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody(initialConfig.toString()),
                )
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""{"ok":true}"""),
                )
                server.enqueue(
                    MockResponse()
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"sessions":{"auto_archive":true,"auto_archive_days":45}}"""),
                )
                server.enqueue(
                    MockResponse()
                        .setResponseCode(409)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""{"detail":"managed config"}"""),
                )
                server.start()

                val client =
                    AutoArchiveConfigClient(
                        base = server.url("/"),
                        client =
                            OkHttpClient
                                .Builder()
                                .addInterceptor { chain ->
                                    verifyNativeWriteGuard(chain.request())
                                    chain.proceed(chain.request())
                                }.build(),
                        identity = { NativeAccountIdentity(userId = "u1", provider = "local") },
                    )

                val read = client.read(profile = "alpha")
                assertFalse(read.enabled)
                assertEquals(21, read.inactiveDays)
                assertEquals(AutoArchiveConfigSource.ServerShared, read.source)
                val req1 = server.takeRequest()
                assertEquals("GET", req1.method)
                assertEquals("/api/config?include_defaults=true&profile=alpha", req1.path)

                val saved = client.save(AutoArchivePolicy(enabled = true, inactiveDays = 45), profile = "alpha")
                assertTrue(saved.enabled)
                assertEquals(45, saved.inactiveDays)
                assertEquals(AutoArchiveConfigSource.ServerShared, saved.source)
                val req2 = server.takeRequest()
                assertEquals("PUT", req2.method)
                assertEquals("/api/config?preserve_language=true&profile=alpha", req2.path)
                val verify = server.takeRequest()
                assertEquals("GET", verify.method)
                assertEquals("/api/config?include_defaults=true&profile=alpha", verify.path)
                val sentJson = JSONObject(req2.body.readUtf8())
                assertEquals("alpha", sentJson.getString("profile"))
                assertEquals(1, sentJson.getJSONObject("config").length())
                val sentSessions = sentJson.getJSONObject("config").getJSONObject("sessions")
                assertTrue(sentSessions.getBoolean("auto_archive"))
                assertEquals(45, sentSessions.getInt("auto_archive_days"))

                try {
                    client.save(AutoArchivePolicy(enabled = false, inactiveDays = 7), profile = "alpha")
                    fail("Expected 409 ApiException")
                } catch (expected: ApiException) {
                    assertEquals(409, expected.httpCode)
                }

                // NativeWriteGuard aborts PUT cleanly before network send if auth generation changes in flight.
                var currentGen = 1L
                val guardedClient =
                    AutoArchiveConfigClient(
                        base = server.url("/"),
                        client =
                            OkHttpClient
                                .Builder()
                                .addInterceptor { chain ->
                                    currentGen = 2L
                                    verifyNativeWriteGuard(chain.request())
                                    chain.proceed(chain.request())
                                }.build(),
                        identity = { NativeAccountIdentity(userId = "u1", provider = "local") },
                        generation = { currentGen },
                    )
                val countBeforeAbort = server.requestCount
                try {
                    guardedClient.save(AutoArchivePolicy(enabled = true, inactiveDays = 14), profile = "alpha")
                    fail("Expected NativeWriteGuard abort 401")
                } catch (expected: ApiException) {
                    assertEquals(401, expected.httpCode)
                }
                assertEquals(countBeforeAbort, server.requestCount)
            }
        }
}
