package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class ColdStartPollAndAnalyticsGuardTest {
    @get:Rule val files = TemporaryFolder()

    @Before fun setMain() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @After fun resetMain() {
        Dispatchers.resetMain()
    }

    private val wifi = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true)

    private class TestContext(
        private val device: DeliveryPersistenceTest.Device,
        private val cache: File,
    ) : ContextWrapper(device) {
        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = device.filesDir

        override fun getCacheDir(): File = cache

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences = device.getSharedPreferences(name, mode)
    }

    private class NoOpRecorder : VoiceAudioRecorderBackend {
        override fun startRecording(): Result<File> = Result.failure(UnsupportedOperationException())

        override fun stopRecording(): File? = null

        override fun cancelAndDelete() {}

        override fun currentAmplitudeNormalized(): Float = 0f
    }

    @Test
    fun pollWorkspaceReadsBacksOffToIntervalOn403And404And405() =
        runTest {
            for (code in listOf(403, 404, 405)) {
                val services = ServiceAvailability(routes = MutableStateFlow(wifi), elapsed = { testScheduler.currentTime })
                var calls = 0
                val job =
                    launch {
                        pollWorkspaceReads(
                            startAfterMs = 0L,
                            intervalMs = 60_000L,
                            onUnauthorized = { error("unexpected 401 for $code") },
                            services = services,
                            targets = { emptyList() },
                        ) {
                            calls++
                            throw ApiException("blocked", code)
                        }
                    }
                runCurrent()
                assertEquals("initial read for $code", 1, calls)
                advanceTimeBy(3_000L)
                runCurrent()
                assertEquals("must not retry at 3s for $code", 1, calls)
                advanceTimeBy(56_999L)
                runCurrent()
                assertEquals("must wait full interval for $code", 1, calls)
                advanceTimeBy(1L)
                runCurrent()
                assertEquals("must retry at interval for $code", 2, calls)
                job.cancelAndJoin()
                services.retire()
            }
        }

    @Test
    fun pollWorkspaceReadsKeeps3sBackoffOn503AndStopsOn401() =
        runTest {
            val transientServices = ServiceAvailability(routes = MutableStateFlow(wifi), elapsed = { testScheduler.currentTime })
            var transientCalls = 0
            val transientJob =
                launch {
                    pollWorkspaceReads(
                        startAfterMs = 0L,
                        intervalMs = 60_000L,
                        onUnauthorized = { error("unexpected 401 for 503") },
                        services = transientServices,
                        targets = { emptyList() },
                    ) {
                        transientCalls++
                        if (transientCalls <= 2) throw ApiException("unavailable", 503)
                    }
                }
            runCurrent()
            assertEquals(1, transientCalls)
            advanceTimeBy(2_999L)
            runCurrent()
            assertEquals(1, transientCalls)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(2, transientCalls)
            advanceTimeBy(5_999L)
            runCurrent()
            assertEquals(2, transientCalls)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(3, transientCalls)
            advanceTimeBy(59_999L)
            runCurrent()
            assertEquals(3, transientCalls)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(4, transientCalls)
            transientJob.cancelAndJoin()
            transientServices.retire()

            val authServices = ServiceAvailability(routes = MutableStateFlow(wifi), elapsed = { testScheduler.currentTime })
            var authCalls = 0
            var unauthorizedCount = 0
            val authJob =
                launch {
                    pollWorkspaceReads(
                        startAfterMs = 0L,
                        intervalMs = 60_000L,
                        onUnauthorized = { unauthorizedCount++ },
                        services = authServices,
                        targets = { emptyList() },
                    ) {
                        authCalls++
                        throw ApiException("expired", 401)
                    }
                }
            runCurrent()
            assertEquals(1, authCalls)
            assertEquals(1, unauthorizedCount)
            assertTrue(authJob.isCompleted)
            advanceTimeBy(120_000L)
            runCurrent()
            assertEquals(1, authCalls)
            authServices.retire()
        }

    @Test
    fun pollWorkspaceReads404LocksRetryToIntervalUntil200ResetsBackoff() =
        runTest {
            val services = ServiceAvailability(routes = MutableStateFlow(wifi), elapsed = { testScheduler.currentTime })
            var calls = 0
            val job =
                launch {
                    pollWorkspaceReads(
                        startAfterMs = 0L,
                        intervalMs = 60_000L,
                        onUnauthorized = { error("unexpected 401") },
                        services = services,
                        targets = { emptyList() },
                    ) {
                        when (++calls) {
                            1 -> throw ApiException("missing", 404)
                            2 -> throw ApiException("unavailable", 503)
                            3 -> Unit
                            4 -> throw ApiException("unavailable", 503)
                            else -> Unit
                        }
                    }
                }
            runCurrent()
            assertEquals(1, calls)
            advanceTimeBy(59_999L)
            runCurrent()
            assertEquals(1, calls)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(2, calls)
            // After 404 locked retryMs to intervalMs, a subsequent 503 still waits full intervalMs instead of fast-looping.
            advanceTimeBy(3_000L)
            runCurrent()
            assertEquals(2, calls)
            advanceTimeBy(56_999L)
            runCurrent()
            assertEquals(2, calls)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(3, calls)
            // Call 3 returns 200, waiting intervalMs and resetting retryMs back to 3_000ms.
            advanceTimeBy(59_999L)
            runCurrent()
            assertEquals(3, calls)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(4, calls)
            advanceTimeBy(2_999L)
            runCurrent()
            assertEquals(4, calls)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(5, calls)
            job.cancelAndJoin()
            services.retire()
        }

    @Test
    fun probeWorkspaceCapabilitiesSkipsAnalyticsPrefetchAndKeepsOnDemandReadsWorking() =
        runBlocking {
            val root = files.newFolder()
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val context = TestContext(DeliveryPersistenceTest.Device(root), cacheDir)
            val kanbanProbed = CountDownLatch(1)
            val usageRequests = AtomicInteger(0)
            val requestedDays = ConcurrentHashMap.newKeySet<Int>()

            withDashboardTestApi { server, api ->
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                            return when (url.encodedPath) {
                                "/api/plugins/kanban/boards" -> {
                                    kanbanProbed.countDown()
                                    MockResponse().setResponseCode(404)
                                }
                                "/api/analytics/usage" -> {
                                    val days = url.queryParameter("days")?.toInt() ?: 0
                                    val profile = url.queryParameter("profile").orEmpty()
                                    requestedDays.add(days)
                                    usageRequests.incrementAndGet()
                                    MockResponse()
                                        .setResponseCode(200)
                                        .setHeader("Content-Type", "application/json")
                                        .setBody(
                                            """{"period_days":$days,"profile":"$profile",""" +
                                                """"totals":{"total_input":${days * 100L},"total_output":0,""" +
                                                """"total_estimated_cost":0.1,"total_sessions":1},"models":[]}""",
                                        )
                                }
                                "/api/analytics/models" ->
                                    MockResponse()
                                        .setResponseCode(200)
                                        .setHeader("Content-Type", "application/json")
                                        .setBody("""{"period_days":${url.queryParameter("days")},"profile":"alpha","models":[]}""")
                                else -> MockResponse().setResponseCode(404)
                            }
                        }
                    }

                val singleThreadDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
                val controllerScope = CoroutineScope(Job() + singleThreadDispatcher)
                try {
                    val sprint =
                        SprintWorkspaceController(
                            context = context,
                            api = api,
                            accountKey = "acct-1",
                            scope = controllerScope,
                            currentAuthGeneration = { 1 },
                            isLogged = { true },
                            isProfileAllowed = { it == "alpha" },
                        )
                    val wave2 =
                        Wave2WorkspaceController(
                            context = context,
                            api = api,
                            sprint = sprint,
                            accountKey = "acct-1",
                            scope = controllerScope,
                            currentAuthGeneration = { 1 },
                            isLogged = { true },
                            isProfileAllowed = { it == "alpha" },
                            directoryGrant = { 1L },
                            recorder = NoOpRecorder(),
                        )
                    withTimeout(10_000L) {
                        wave2.probeWorkspaceCapabilities(
                            profile = "alpha",
                            authGen = 1,
                            isSessionAuthority = true,
                        )
                        assertTrue(kanbanProbed.await(5, TimeUnit.SECONDS))
                        awaitActiveChildren(controllerScope)
                        assertEquals(0, usageRequests.get())
                        assertTrue(wave2.workspaceFeatureAvailability(profile = "alpha", authGen = 1).analyticsAvailable)

                        val owner = requireNotNull(wave2.analyticsOwner("alpha", 1))
                        wave2.usage.prepare(owner, online = true)
                        awaitActiveChildren(controllerScope)
                        assertEquals(ANALYTICS_PERIOD_DAYS.toSet(), requestedDays.toSet())
                        assertEquals(ANALYTICS_PERIOD_DAYS.size, usageRequests.get())
                        for (days in ANALYTICS_PERIOD_DAYS) {
                            wave2.usage.select(owner, days)
                            val snap = wave2.usage.forOwner(owner)
                            assertTrue("period $days must be confirmed", snap.confirmed)
                            assertEquals(days * 100L, snap.totalTokens)
                        }
                        assertTrue(wave2.workspaceFeatureAvailability(profile = "alpha", authGen = 1).analyticsAvailable)
                    }
                } finally {
                    withContext(NonCancellable) {
                        controllerScope.coroutineContext[Job]?.cancelAndJoin()
                    }
                    singleThreadDispatcher.close()
                }
            }
        }

    private suspend fun awaitActiveChildren(scope: CoroutineScope) {
        while (true) {
            val active =
                scope.coroutineContext[Job]
                    ?.children
                    ?.filter { it.isActive }
                    ?.toList()
                    .orEmpty()
            if (active.isEmpty()) break
            active.forEach { it.join() }
        }
    }
}
